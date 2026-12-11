#!/bin/bash
# 正式服 JFR 錄製：每次錄之前要服主當次同意。只取樣：不插樁、不重啟、不改設定。
# 用法（經 ssh-remote 的 run_payload 送，遠端不留這份腳本）：
#   jfr-record.sh probe                      只讀 log：最近 5／10 分鐘 too busy 次數與守門狀態（不 attach）
#   jfr-record.sh record <秒> [pid] [輸出目錄]  守門 → JFR.start（duration＝秒）→ 每 10 秒看守門、出事就 JFR.stop → 等檔案落地
# 第 3、4 個引數只給排練用（對一個假 JVM 跑同一條路；假 JVM 是同目錄的 Busy.java，`javac --release 21` 後以 pzserver 身分跑 `java -cp <目錄> Busy <秒>`）。錄影有 duration，這支腳本中途斷線也會自己結束。
set -u
MODE=${1:-probe}; SECS=${2:-600}
JCMD=/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd
C=/home/pzserver/Zomboid/server-console.txt
PAT='^(\./|/[^ ]*/)?[P]rojectZomboid64 -servername pzserver( |$)'
NAME=mdcjfr

busy() {  # 最近 $1 秒 DebugLog 的 too busy 行數；找不到檔案印 -1
    local f
    f=$(ls -t /home/pzserver/Zomboid/Logs/*_DebugLog-server.txt 2>/dev/null | head -1)
    [ -n "$f" ] || { echo -1; return; }
    tail -c 4000000 "$f" | grep -a 'Server is too busy' | python3 -c '
import sys, re, datetime
lim = datetime.datetime.now() - datetime.timedelta(seconds=int(sys.argv[1])); n = 0
for l in sys.stdin:
    m = re.match(r"\[(\d\d)-(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)", l)
    if m and datetime.datetime(2000 + int(m[3]), int(m[2]), int(m[1]), int(m[4]), int(m[5]), int(m[6])) >= lim: n += 1
print(n)' "$1"
}
blocked() {  # 不該開始（或該提前停）的原因；沒事不印
    pgrep -f '[r]estart-countdown.sh' >/dev/null && { echo "restart-countdown running"; return; }
    local i
    for i in 1 2 3 4 5 6; do pgrep -f '[m]od-update-checker.sh' >/dev/null || return; sleep 5; done
    echo "mod-update-checker running >30s (countdown?)"
}
wdcount() { grep -a -c '主迴圈已凍結' "$C"; }
ticks() { awk '{print $22}' "/proc/$1/stat" 2>/dev/null; }

if [ "$MODE" = probe ]; then
    pids=$(pgrep -f "$PAT")
    echo "PROBE $(date '+%F %T') pid=[$(echo $pids)] busy5=$(busy 300) busy10=$(busy 600) blocked=[$(blocked)] free_kb=$(df -k --output=avail /home/pzserver/log/script | tail -1 | tr -d ' ')"
    exit 0
fi
[ "$MODE" = record ] || { echo "ABORT unknown mode $MODE"; exit 2; }

pid=${3:-$(pgrep -f "$PAT")}; OUTDIR=${4:-/home/pzserver/log/script}
[ "$(printf '%s\n' "$pid" | grep -c .)" = 1 ] || { echo "ABORT game pid count != 1: [$pid]"; exit 2; }
why=$(blocked); [ -z "$why" ] || { echo "ABORT $why"; exit 3; }
[ "$(df -k --output=avail "$OUTDIR" | tail -1 | tr -d ' ')" -ge 5000000 ] || { echo "ABORT free space < 5 GB"; exit 2; }
out=$OUTDIR/jfr-$(date +%Y%m%d-%H%M%S).jfr
[ -e "$out" ] && { echo "ABORT output exists"; exit 2; }
J() { runuser -u pzserver -- "$JCMD" "$pid" "$@" 2>&1; }
# stackdepth 只在這個 JVM 第一次用 JFR 之前設得進去，所以排在 JFR.check 前面；設不進去就照預設 64 層。
echo "JFR.configure: $(J JFR.configure stackdepth=192 | grep -a -i 'stack depth' | tr '\n' ' ')"
chk=$(J JFR.check); echo "JFR.check before: $(echo "$chk" | tail -n +2 | tr '\n' ' ')"
echo "$chk" | grep -q 'No available recordings' || { echo "ABORT a recording already exists (or attach failed)"; exit 4; }
t0=$(ticks "$pid"); wd0=$(wdcount); b0=$(busy 86400)
echo "BASE $(date '+%F %T') pid=$pid ticks=$t0 secs=$SECS out=$out watchdog0=$wd0 busyToday0=$b0"
# default.jfc 加密取樣：主迴圈一幀約 100 ms，10 ms 取樣一幀約 10 個；ThreadSleep 給出每幀邊界。
J JFR.start name=$NAME settings=default duration=${SECS}s filename="$out" dumponexit=true maxsize=400m \
    'jdk.ExecutionSample#period=10ms' 'jdk.NativeMethodSample#period=10ms' \
    'jdk.JavaMonitorEnter#threshold=10ms' 'jdk.ThreadPark#threshold=10ms' 'jdk.ThreadSleep#threshold=10ms' \
    'jdk.ExecuteVMOperation#threshold=5ms' | tail -n +2
J JFR.check | grep -q "name=$NAME" || { echo "ABORT recording did not start"; exit 4; }
echo "STARTED $(date '+%F %T')"

end=$(( $(date +%s) + SECS + 90 )); reason=done
while J JFR.check | grep -q "name=$NAME"; do
    sleep 10
    [ "$(ticks "$pid")" = "$t0" ] || { reason="game process changed"; break; }
    stop=""
    [ "$(wdcount)" -gt "$wd0" ] && stop="main loop stall logged by MainLoopWatchdog"
    pgrep -f '[r]estart-countdown.sh' >/dev/null && stop="restart-countdown started"
    [ "$(date +%s)" -gt "$end" ] && stop="timeout"
    if [ -n "$stop" ]; then reason=$stop; J JFR.stop name=$NAME | tail -n +2; break; fi
done
sleep 2
echo "END $(date '+%F %T') reason=$reason watchdog_delta=$(( $(wdcount) - wd0 )) busy_delta=$(( $(busy 86400) - b0 ))"
if [ -s "$out" ]; then echo "RESULT OK file=$out bytes=$(stat -c %s "$out") reason=$reason"; else echo "RESULT NOFILE file=$out reason=$reason"; exit 5; fi
