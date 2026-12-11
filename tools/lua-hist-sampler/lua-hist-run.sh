#!/bin/bash
# 正式服唯讀 Lua 直方圖取樣（預設 600 秒）：每次附著前要服主當次同意；經 ssh-remote 的 run_payload 送，遠端不留這份腳本。
# 前置：jar 已放在 $JAR（sha256 2e5b49fc…，與 2026-09-28／09-29 正式服用的同一份；原始碼在同目錄的 src/）。
# jar 放 scripts/ 底下，不放 log/script/：LinuxGSM logdays=7 會刪 log/script/ 裡 7 天前的檔（core_logs.sh:55）。
# 附著後在背景監控：每 30 秒讀主迴圈凍結（MainLoopWatchdog）與 too busy；出現凍結就寫 .stop 讓取樣器提前結束。
set -u
JAR=/home/pzserver/scripts/lua-hist-sampler/lua-hist-sampler-20260928.jar
SECS=${SECS:-600}
C=/home/pzserver/Zomboid/server-console.txt
JCMD=/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd
PAT='^(\./|/[^ ]*/)?[P]rojectZomboid64 -servername pzserver( |$)'

[ "$(sha256sum "$JAR" | cut -c1-64)" = "2e5b49fc9734cef098d3ec8359c4caeb19bc827371f64a1c18577653dfb731a6" ] || { echo "ABORT jar sha mismatch"; exit 2; }
pids=$(pgrep -f "$PAT")
[ "$(printf '%s\n' "$pids" | grep -c .)" = 1 ] || { echo "ABORT game pid count != 1: [$pids]"; exit 2; }
pid=$pids
pgrep -f '[r]estart-countdown.sh' >/dev/null && { echo "ABORT restart-countdown running"; exit 3; }
pgrep -f '[m]od-update-checker.sh' >/dev/null && { echo "ABORT mod-update-checker running (retry in a minute)"; exit 3; }
out=/home/pzserver/log/script/lua-hist-$(date +%Y%m%d-%H%M).tsv
[ -e "$out" ] && { echo "ABORT output exists"; exit 2; }
mon=$out.monitor.log
wd0=$(grep -a -c '主迴圈已凍結' "$C"); busy0=$(grep -a -c 'too busy' "$C")
echo "BASE $(date '+%F %T') pid=$pid ticks=$(awk '{print $22}' /proc/$pid/stat) out=$out watchdog0=$wd0 busy0=$busy0" | tee "$mon"
runuser -u pzserver -- "$JCMD" "$pid" JVMTI.agent_load "$JAR" "$out|$SECS" 2>&1 | tee -a "$mon"
echo "JCMD_RC=${PIPESTATUS[0]}" | tee -a "$mon"
sleep 2
tid=$(grep -l '^MdcLuaHistSampl' /proc/"$pid"/task/*/comm 2>/dev/null | head -1 | cut -d/ -f5)
echo "sampler tid=${tid:-none}" | tee -a "$mon"
[ -n "$tid" ] || { echo "ABORT sampler thread not found"; exit 4; }

nohup bash -c '
pid=$1; out=$2; secs=$3; C=$4; wd0=$5; busy0=$6; tid=$7
end=$(( $(date +%s) + secs + 90 ))
while :; do
    sleep 30
    wd=$(grep -a -c "主迴圈已凍結" "$C"); busy=$(grep -a -c "too busy" "$C")
    if [ -r /proc/$pid/task/$tid/stat ]; then ticks=$(awk "{print \$14+\$15}" /proc/$pid/task/$tid/stat); else ticks=gone; fi
    echo "$(date +%T) stalls=$((wd - wd0)) busy=$((busy - busy0)) samplerTicks=$ticks out=$([ -e "$out" ] && echo yes || echo no)"
    if [ $((wd - wd0)) -gt 0 ] && [ ! -e "$out.stop" ]; then touch "$out.stop"; echo "STOP main loop stall -> stop file written"; fi
    [ -e "$out" ] && [ "$ticks" = gone ] && { echo "DONE"; break; }
    [ "$(date +%s)" -gt "$end" ] && { touch "$out.stop"; echo "TIMEOUT -> stop file written"; break; }
done' _ "$pid" "$out" "$SECS" "$C" "$wd0" "$busy0" "$tid" >> "$mon" 2>&1 &
echo "MONITOR started pid=$! log=$mon"
