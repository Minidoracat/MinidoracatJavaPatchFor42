#!/bin/bash
# 密集 thread dump 取樣（預設每 5 秒一份、60 份）：每次跑之前要服主當次同意；經 ssh-remote 的 run_payload 送。測試在 test/run-tests.sh（要 Linux）。
# 對遊戲 JVM 送 SIGQUIT（和 fps-dip-sampler 同一機制，dump 落在 LinuxGSM console log）。
# 每份之後讀 gc.log 的 PrintThreads safepoint 時間；任一條件成立就停：
#   safepoint >= MAXMS、5 秒內等不到 safepoint 行、出現主迴圈凍結、遊戲程序換了、開始重啟倒數、更新檢查器跑超過 20 秒（倒數中）。
set -u
N=${N:-60}; GAP=${GAP:-5}; MAXMS=${MAXMS:-50}
GC=${GC:-/home/pzserver/Zomboid/gc.log}
C=${C:-/home/pzserver/Zomboid/server-console.txt}
L=${L:-/home/pzserver/log/console/pzserver-console.log}
PAT=${PAT:-'^(\./|/[^ ]*/)?[P]rojectZomboid64 -servername pzserver( |$)'}

spcount() { grep -a -c 'Safepoint "PrintThreads"' "$GC"; }
wdcount() { grep -a -c '主迴圈已凍結' "$C"; }
busycount() { grep -a -c 'too busy' "$C"; }
dumpcount() { grep -a -c '^Full thread dump' "$L"; }
ticks() { awk '{print $22}' "/proc/$1/stat" 2>/dev/null; }
frame() { tac "$C" | grep -aoE -m1 'f:[0-9]+ st:[0-9,]+' | tr -d , | sed 's/f://; s/st://'; }
checker_running() { pgrep -f '[m]od-update-checker.sh' >/dev/null; }

pids=$(pgrep -f "$PAT")
[ "$(printf '%s\n' "$pids" | grep -c .)" = 1 ] || { echo "ABORT game pid count != 1: [$pids]"; exit 2; }
pid=$pids; t0=$(ticks "$pid")
pgrep -f '[r]estart-countdown.sh' >/dev/null && { echo "ABORT restart-countdown running"; exit 3; }
for _ in 1 2 3 4 5 6; do checker_running || break; sleep 5; done
checker_running && { echo "ABORT mod-update-checker still running after 30s (countdown?)"; exit 3; }

sp0=$(spcount); wd0=$(wdcount); busy0=$(busycount); d0=$(dumpcount); size0=$(stat -c %s "$L")
read -r f0 s0 <<< "$(frame)"
echo "START $(date '+%F %T') pid=$pid ticks=$t0 N=$N GAP=$GAP MAXMS=$MAXMS sp0=$sp0 watchdog0=$wd0 busy0=$busy0 dumps0=$d0"
sent=0; reason="done"; mslist=""; chk=0
for i in $(seq 1 "$N"); do
    [ "$(ticks "$pid")" = "$t0" ] || { reason="game process changed"; break; }
    pgrep -f '[r]estart-countdown.sh' >/dev/null && { reason="restart-countdown started"; break; }
    if checker_running; then chk=$((chk + 1)); else chk=0; fi
    [ "$chk" -ge 4 ] && { reason="mod-update-checker running >20s (countdown?)"; break; }
    before=$(spcount)
    kill -QUIT "$pid" || { reason="kill failed"; break; }
    sent=$((sent + 1))
    got=""
    for _ in $(seq 1 50); do
        sleep 0.1
        [ "$(spcount)" -gt "$before" ] && { got=1; break; }
    done
    [ -n "$got" ] || { reason="no PrintThreads safepoint line within 5s"; break; }
    ns=$(grep -a 'Safepoint "PrintThreads"' "$GC" | tail -1 | sed -E 's/.*Total: ([0-9]+) ns.*/\1/')
    ms=$(awk -v n="$ns" 'BEGIN{printf "%.1f", n/1e6}')
    mslist="$mslist $ms"
    echo "$(date +%T) dump $i/$N safepoint ${ms}ms"
    awk -v m="$ms" -v lim="$MAXMS" 'BEGIN{exit !(m+0 >= lim+0)}' && { reason="safepoint ${ms}ms >= ${MAXMS}ms"; break; }
    [ "$(wdcount)" -gt "$wd0" ] && { reason="main loop stall logged by MainLoopWatchdog"; break; }
    [ "$i" -lt "$N" ] && sleep "$((GAP - 1))"
done
read -r f1 s1 <<< "$(frame)"
echo "END $(date '+%F %T') reason=$reason sent=$sent"
echo "safepoint_ms:$mslist" | awk '{n=0; s=0; mx=0; for (i=2; i<=NF; i++) {n++; s+=$i; if ($i>mx) mx=$i} printf "safepoints n=%d sum=%.1fms max=%.1fms\n", n, s, mx}'
echo "watchdog_stalls_delta=$(( $(wdcount) - wd0 )) too_busy_delta=$(( $(busycount) - busy0 )) full_dumps_delta=$(( $(dumpcount) - d0 )) console_log_growth_kb=$(( ($(stat -c %s "$L") - size0) / 1024 ))"
awk -v f0="$f0" -v s0="$s0" -v f1="$f1" -v s1="$s1" 'BEGIN{ if (s1 > s0) printf "fps_during_window=%.1f over %.0fs\n", (f1-f0)/((s1-s0)/1000), (s1-s0)/1000 }'
[ "$reason" = "done" ]
