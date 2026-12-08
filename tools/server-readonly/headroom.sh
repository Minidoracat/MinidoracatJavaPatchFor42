# 主執行緒餘裕：/proc 每執行緒 CPU 時間 60 秒（只讀，不 attach、不送訊號給 JVM）＋本場 safepoint 停頓。經 run_payload 送，不用參數。
set +e +u
pid=$(pgrep -f '^(\./|/[^ ]*/)?[P]rojectZomboid64 -servername pzserver( |$)')
printf 'pid=%s nproc=%s loadavg=%s\n' "$pid" "$(nproc)" "$(cut -d' ' -f1-3 /proc/loadavg)"
python3 - "$pid" <<'EOF'
import os, sys, time
pid = sys.argv[1]
hz = os.sysconf("SC_CLK_TCK")
def snap():
    out = {}
    for tid in os.listdir("/proc/%s/task" % pid):
        try:
            st = open("/proc/%s/task/%s/stat" % (pid, tid)).read()
            f = st[st.rindex(")") + 2:].split()
            out[tid] = (st[st.index("(") + 1:st.rindex(")")], int(f[11]) + int(f[12]))  # utime+stime
        except Exception:
            pass
    return out
a = snap(); t0 = time.time(); time.sleep(60); b = snap(); dt = time.time() - t0
rows = sorted(((b[t][1] - a[t][1]) / hz / dt * 100, t, b[t][0]) for t in b if t in a)[::-1]
print("threads=%d process_cpu=%.0f%%(one core=100) window=%.0fs" % (len(b), sum(r[0] for r in rows), dt))
for pct, tid, comm in rows[:10]:
    print("%6.1f%%  tid=%s  %s" % (pct, tid, comm))
EOF
python3 - <<'EOF'
import re
tot = []
for line in open("/home/pzserver/Zomboid/gc.log", errors="replace"):
    m = re.search(r"Total: (\d+) ns", line)
    if m: tot.append(int(m.group(1)) / 1e6)
tot.sort()
if tot:
    print("safepoints=%d p99=%.1fms max=%.1fms >100ms=%d >500ms=%d" % (len(tot), tot[int(len(tot) * 0.99) - 1], tot[-1], sum(t > 100 for t in tot), sum(t > 500 for t in tot)))
EOF
