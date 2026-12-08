#!/usr/bin/env bash
# 正式服唯讀：整份 JFR 的主執行緒彙總（不靠 too busy 視窗）。$1=.jfr  $2=輸出檔
# 只讀既有錄影檔、nice 19；不 attach JVM。
set -e
JFR=${JFR:-/home/pzserver/serverfiles/jre64/bin/jfr}; PY=${PY:-python3}  # 拉回本機分析時改指本機的 jfr 與 python
F=$1; OUT=$2
nice -n 19 "$JFR" print \
  --events jdk.ExecutionSample,jdk.NativeMethodSample,jdk.ThreadSleep,jdk.ThreadPark,jdk.JavaMonitorEnter,jdk.ExecuteVMOperation,jdk.GarbageCollection,jdk.ObjectAllocationSample \
  --stack-depth 192 "$F" |
nice -n 19 "$PY" -c '
import sys, re, collections
C = collections.Counter
def secs(t):
    h, m, s = t.split(":"); return int(h) * 3600 + int(m) * 60 + float(s)
def dur(v):
    m = re.match(r"([\d.,]+)\s*(ns|us|\xb5s|ms|s|m|h)\b", v)
    if not m: return 0.0
    return float(m.group(1).replace(",", "")) * {"ns": 1e-6, "us": 1e-3, "\xb5s": 1e-3, "ms": 1.0, "s": 1e3, "m": 6e4, "h": 3.6e6}[m.group(2)]
def size(v):
    m = re.match(r"([\d.,]+)\s*(bytes|kB|MB|GB)", v)
    if not m: return 0.0
    return float(m.group(1).replace(",", "")) * {"bytes": 1, "kB": 1e3, "MB": 1e6, "GB": 1e9}[m.group(2)]
ev = collections.defaultdict(list)
typ = None; f = None; st = None
for line in sys.stdin:
    s = line.strip()
    if st is not None:
        if s == "]": f["st"] = st; st = None
        elif s != "...": st.append(s)
    elif s.startswith("jdk.") and s.endswith("{"):
        typ = s[4:-1].strip(); f = {}
    elif s == "}" and typ:
        ev[typ].append(f); typ = None
    elif typ and " = " in s:
        k, v = s.split(" = ", 1)
        if k == "stackTrace": st = []
        else: f[k] = v
thr = lambda e, k: (e.get(k, "") .split("\"") + ["", ""])[1]
meth = lambda x: re.sub(r" line: \d+$", "", x)
hh = lambda b: "%02d:%02d:%06.3f" % (int(b // 3600), int(b % 3600 // 60), b % 60)
allS = []
for kind, name in (("J", "ExecutionSample"), ("N", "NativeMethodSample")):
    for e in ev[name]:
        if "st" in e and "startTime" in e: allS.append((secs(e["startTime"].split()[0]), kind, e["st"], thr(e, "sampledThread")))
allS.sort(key=lambda x: x[0])
S = [x for x in allS if x[3] == "main"]
n = len(S); t0, t1 = S[0][0], S[-1][0]
print("# JFR %s-%s span=%.0fs  main samples=%d (J=%d N=%d) -> main busy ~%.1f%% of wall (10 ms/sample)" % (hh(t0), hh(t1), t1 - t0, n, sum(1 for x in S if x[1] == "J"), sum(1 for x in S if x[1] == "N"), 100.0 * n * 0.01 / (t1 - t0)))
print("# event counts: " + ", ".join("%s=%d" % (k, len(v)) for k, v in sorted(ev.items())))
print("\n== A. samples per thread (all sampled threads)")
tc = C(x[3] for x in allS)
for k, v in tc.most_common(14): print("%7d  %5.1f%% of wall  %s" % (v, 100.0 * v * 0.01 / (t1 - t0), k))
def runs(ts, gap=0.035):
    r = []; a = b = ts[0]
    for t in ts[1:]:
        if t - b > gap: r.append((a, b)); a = t
        b = t
    r.append((a, b)); return r
def phase(st, up):
    for i in range(len(st) - 1, -1, -1):
        if "GameServer.main(" in st[i]: return st[i] if up == 0 else meth(st[max(i - up, 0)])
    return "(no GameServer.main) " + meth(st[-1])
def table(title, key, top, withruns=True):
    c = C(); ts = collections.defaultdict(list)
    for x in S:
        for k in key(x): c[k] += 1; ts[k].append(x[0])
    print("\n== " + title + "   [%main | samples | runs>=70ms | maxRun ms]")
    for k, v in c.most_common(top):
        r = runs(ts[k]); d = [(b - a) * 1000 + 10 for a, b in r]
        print("%5.2f %6d %4d %6.0f  %s" % (100.0 * v / n, v, sum(1 for y in d if y >= 70), max(d), k[:170]))
table("B. main-loop section: GameServer.main line", lambda x: [phase(x[2], 0).split("GameServer.")[-1] + " -> " + phase(x[2], 1).replace("zombie.", "")], 40)
table("C. two frames below GameServer.main", lambda x: [phase(x[2], 1).split("(")[0].split(".")[-1] + " > " + phase(x[2], 2).replace("zombie.", "")], 45)
table("D. inclusive zombie.* methods", lambda x: set(meth(y) for y in x[2] if y.startswith("zombie.")), 150)
table("E. self (top frame, with line)", lambda x: [("[N] " if x[1] == "N" else "") + x[2][0]], 60)
def firstz(st, k=5):
    z = [meth(y).replace("zombie.", "") for y in st if y.startswith("zombie.")]
    return " < ".join(z[:k]) if z else meth(st[0])
table("F. leaf zombie path (5 frames)", lambda x: [firstz(x[2])], 60)
def luaentry(st):
    idx = [i for i, y in enumerate(st) if "kahlua" in y or "zombie.Lua." in y]
    if not idx: return []
    i = idx[-1]
    j = idx[-1]
    return [("Lua entered from: " + " <- ".join(st[i + 1:i + 3])).replace("zombie.", "")]
table("G. Lua entry points (caller of the outermost Lua frame, with line)", lambda x: luaentry(x[2]), 40)
lua = [x for x in S if any("KahluaThread.luaMainloop" in y for y in x[2])]
selfk = sum(1 for x in lua if x[2][0].startswith("se.krka.kahlua.vm."))
print("Lua inclusive (luaMainloop on stack): %.2f%% of main; top frame inside kahlua.vm: %.2f%%" % (100.0 * len(lua) / n, 100.0 * selfk / n))
table("G2. Java called from Lua: first zombie.* frame above the innermost luaMainloop", lambda x: ([meth(next((y for y in reversed(x[2][: [i for i, y in enumerate(x[2]) if "KahluaThread.luaMainloop" in y][0]]) if y.startswith("zombie.")), "(pure Lua / stdlib)"))] if any("KahluaThread.luaMainloop" in y for y in x[2]) else []), 40)

print("\n== H. main-thread work segments (between idle >=10ms: ThreadSleep/ThreadPark on main)")
idle = []
for name in ("ThreadSleep", "ThreadPark"):
    for e in ev[name]:
        if thr(e, "eventThread") == "main" and "startTime" in e:
            a = secs(e["startTime"].split()[0]); idle.append((a, a + dur(e.get("duration", "0 ms")) / 1000.0, name, e.get("st", ["?"])))
idle.sort(key=lambda x: x[0])
print("idle events on main: %d (sleep=%d park=%d) total idle=%.1fs" % (len(idle), sum(1 for x in idle if x[2] == "ThreadSleep"), sum(1 for x in idle if x[2] == "ThreadPark"), sum(b - a for a, b, _, _ in idle)))
ic = C(x[2] + " @ " + " < ".join(meth(y) for y in x[3][:4]) for x in idle)
for k, v in ic.most_common(5): print("  %6d  %s" % (v, k[:200]))
seg = [(idle[i][1], idle[i + 1][0]) for i in range(len(idle) - 1) if idle[i + 1][0] > idle[i][1]]
d = sorted((b - a) * 1000 for a, b in seg)
if d:
    q = lambda p: d[min(int(len(d) * p), len(d) - 1)]
    print("segments=%d  ms: p50=%.0f p90=%.0f p99=%.0f p99.9=%.0f max=%.0f   >=100ms=%d >=150ms=%d >=250ms=%d >=500ms=%d >=1000ms=%d" % (
        len(d), q(.5), q(.9), q(.99), q(.999), d[-1], sum(1 for y in d if y >= 100), sum(1 for y in d if y >= 150), sum(1 for y in d if y >= 250), sum(1 for y in d if y >= 500), sum(1 for y in d if y >= 1000)))
    print("time in segments: total=%.1fs  in>=150ms=%.1fs  in>=250ms=%.1fs" % (sum(d) / 1000, sum(y for y in d if y >= 150) / 1000, sum(y for y in d if y >= 250) / 1000))
    import bisect
    T = [x[0] for x in S]
    def inseg(a, b): return S[bisect.bisect_left(T, a):bisect.bisect_right(T, b)]
    cause = C(); causems = C(); rows = []
    for a, b in seg:
        L = (b - a) * 1000
        if L < 150: continue
        w = inseg(a, b)
        c = C(phase(x[2], 2).replace("zombie.", "").split("(")[0] for x in w)
        top = c.most_common(1)[0][0] if c else "(no samples)"
        cause[top] += 1; causems[top] += L
        rows.append((L, a, len(w), c))
    print("-- slow segments (>=150ms) by dominant section [count | total ms | section]")
    for k, v in cause.most_common(25): print("%5d %8.0f  %s" % (v, causems[k], k[:150]))
    print("-- 40 longest segments [start | ms | samples | top sections]")
    for L, a, k, c in sorted(rows, reverse=True)[:40]:
        print("%s %6.0f %4d  %s" % (hh(a), L, k, "; ".join("%s x%d" % (kk[:70], v) for kk, v in c.most_common(4))))

print("\n== I. VM operations >=5ms / GC")
vo = collections.defaultdict(list)
for e in ev["ExecuteVMOperation"]: vo[e.get("operation", "?")].append(dur(e.get("duration", "0 ms")))
for k, v in sorted(vo.items(), key=lambda kv: -sum(kv[1])): print("%5d  total=%8.0fms max=%6.0fms  %s" % (len(v), sum(v), max(v), k))
gc = collections.defaultdict(list)
for e in ev["GarbageCollection"]: gc[e.get("name", "?") + " / " + e.get("cause", "?")].append((dur(e.get("sumOfPauses", "0 ms")), dur(e.get("longestPause", "0 ms")), dur(e.get("duration", "0 ms"))))
for k, v in sorted(gc.items(), key=lambda kv: -len(kv[1])): print("%5d  pauses total=%7.1fms longest=%6.1fms  gcDuration total=%8.0fms  %s" % (len(v), sum(x[0] for x in v), max(x[1] for x in v), sum(x[2] for x in v), k))

print("\n== J. main blocked on monitors >=10ms")
mon = [e for e in ev["JavaMonitorEnter"] if thr(e, "eventThread") == "main"]
print("events=%d total=%.0fms" % (len(mon), sum(dur(e.get("duration", "0 ms")) for e in mon)))
mc = C(); mm = C()
for e in mon:
    k = e.get("monitorClass", "?").split(" (")[0] + " prevOwner=" + thr(e, "previousOwner") + " @ " + " < ".join(meth(y) for y in e.get("st", ["?"])[:3])
    mc[k] += 1; mm[k] += dur(e.get("duration", "0 ms"))
for k, v in mm.most_common(12): print("%5d %8.0fms  %s" % (mc[k], v, k[:220]))

print("\n== K. allocation samples on main (weight = estimated bytes)")
al = [e for e in ev["ObjectAllocationSample"] if thr(e, "eventThread") == "main" and "st" in e]
tot = sum(size(e.get("weight", "0 bytes")) for e in al)
allw = sum(size(e.get("weight", "0 bytes")) for e in ev["ObjectAllocationSample"])
print("events=%d  main weight=%.1f GB of all threads %.1f GB  (~%.1f MB/s on main)" % (len(al), tot / 1e9, allw / 1e9, tot / 1e6 / (t1 - t0)))
bt = C()
for e in ev["ObjectAllocationSample"]: bt[thr(e, "eventThread")] += size(e.get("weight", "0 bytes"))
print("by thread: " + "; ".join("%s %.1fGB" % (k, v / 1e9) for k, v in bt.most_common(8)))
def atable(title, key, top):
    c = C()
    for e in al:
        for k in key(e): c[k] += size(e.get("weight", "0 bytes"))
    print("-- " + title + " [%main alloc | GB]")
    for k, v in c.most_common(top): print("%5.1f %6.2f  %s" % (100.0 * v / max(tot, 1), v / 1e9, k[:170]))
atable("by class", lambda e: [e.get("objectClass", "?").split(" (")[0]], 15)
atable("by leaf zombie path (4 frames)", lambda e: [firstz(e["st"], 4)], 30)
atable("by main-loop section (two below GameServer.main)", lambda e: [phase(e["st"], 2).replace("zombie.", "")], 20)
atable("Lua vs not", lambda e: ["Lua on stack" if any("KahluaThread.luaMainloop" in y for y in e["st"]) else "no Lua"], 2)

print("\n== L. other threads: leaf zombie path (4 frames) [samples]")
for name, _ in tc.most_common(9):
    if name == "main": continue
    c = C(firstz(x[2], 4) for x in allS if x[3] == name)
    print("-- %s (%d)" % (name, tc[name]))
    for k, v in c.most_common(7): print("%7d  %s" % (v, k[:170]))
' > "$OUT"
echo "DONE bytes=$(stat -c %s "$OUT") lines=$(wc -l < "$OUT")"
