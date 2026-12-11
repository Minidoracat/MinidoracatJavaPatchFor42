#!/usr/bin/env bash
# fps-dip-sampler.sh — FPS 低谷觸發 thread dump 採樣（2026-07-30）
# 原理：每 30s 用遊戲 console 的 f:/st: 計數器差分算 FPS；連續 2 次 < 門檻
# 即對 PZ JVM 發 SIGQUIT ×3（dump 落在 LinuxGSM console log，遊戲不中斷）。
# 停止：pkill -f fps-dip-sampler
C=/home/pzserver/Zomboid/server-console.txt
LOGD=/home/pzserver/scripts/fps-dip-sampler
LOG="$LOGD/sampler.log"
THRESH=7        # FPS 門檻（整數比較，<7 即 6.x 以下）
CONSEC=2        # 連續低於門檻的 30s 取樣數
BURST=3         # 每次觸發抓幾份 dump
BURST_GAP=10    # 份與份之間秒數
COOLDOWN=900    # 觸發後冷卻（秒）
DAILY_CAP=24    # 每日觸發上限（2026-08-02 調高：12 次在 15:37 用盡，晚間高峰漏錄）

mkdir -p "$LOGD"
exec 9>"$LOGD/lock"
flock -n 9 || exit 1   # 防重複執行

sample() {
    tac "$C" 2>/dev/null | grep -aoE -m1 'f:[0-9]+ st:[0-9,]+' | tr -d ',' | sed 's/f://; s/st://'
}

echo "[$(date '+%F %T')] sampler 啟動 THRESH=$THRESH CONSEC=$CONSEC BURST=$BURST COOLDOWN=$COOLDOWN" >> "$LOG"
low=0; last=0; day=""; count=0
while :; do
    s1=$(sample); sleep 30; s2=$(sample)
    if [ -z "$s1" ] || [ -z "$s2" ]; then low=0; continue; fi
    read -r f1 t1 <<< "$s1"
    read -r f2 t2 <<< "$s2"
    df=$((f2 - f1)); dt=$((t2 - t1))
    # 重啟 / log rotation / 計數倒退防呆
    if [ "$df" -le 0 ] || [ "$dt" -le 0 ] || [ "$dt" -gt 600000 ]; then low=0; continue; fi
    fps=$((df * 1000 / dt))
    if [ "$fps" -lt "$THRESH" ]; then low=$((low + 1)); else low=0; fi
    now=$(date +%s); today=$(date +%F)
    if [ "$today" != "$day" ]; then day=$today; count=0; fi
    if [ "$low" -ge "$CONSEC" ] && [ $((now - last)) -ge "$COOLDOWN" ] && [ "$count" -lt "$DAILY_CAP" ]; then
        # 只認命令列開頭就是遊戲本體（2026-12-09）：沒錨定時，命令列含這個字的其他程序 PID 較小就會被 head -1 選到
        pid=$(pgrep -f '^(\./|/[^ ]*/)?[P]rojectZomboid64 -servername pzserver( |$)' | head -1 || true)
        if [ -n "$pid" ]; then
            echo "[$(date '+%F %T')] FPS=$fps (df=$df dt=${dt}ms) 觸發 dump x$BURST pid=$pid (今日第 $((count+1)) 次)" >> "$LOG"
            for _ in $(seq 1 "$BURST"); do kill -3 "$pid" 2>/dev/null || break; sleep "$BURST_GAP"; done
            last=$now; count=$((count + 1)); low=0
        fi
    fi
done
