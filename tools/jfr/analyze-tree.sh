#!/usr/bin/env bash
# 正式服唯讀：JFR 主執行緒的呼叫樹展開（錨點的直接 callee）、連續忙碌段、self 熱點的呼叫者。$1=.jfr  $2=輸出檔  其餘＝錨點
# 只讀既有錄影檔、nice 19；不 attach JVM。
set -e
JFR=${JFR:-/home/pzserver/serverfiles/jre64/bin/jfr}; PY=${PY:-python3}  # 拉回本機分析時改指本機的 jfr 與 python
F=$1; OUT=$2; shift 2
nice -n 19 "$JFR" print \
  --events jdk.ExecutionSample,jdk.NativeMethodSample,jdk.ObjectAllocationSample --stack-depth 192 "$F" |
nice -n 19 "$PY" -c '
import sys, re, collections
C = collections.Counter
def secs(t):
    h, m, s = t.split(":"); return int(h) * 3600 + int(m) * 60 + float(s)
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
thr = lambda e, k: (e.get(k, "").split("\"") + ["", ""])[1]
meth = lambda x: re.sub(r" line: \d+$", "", x)
short = lambda x: meth(x).replace("zombie.", "")
hh = lambda b: "%02d:%02d:%06.3f" % (int(b // 3600), int(b % 3600 // 60), b % 60)
S = []
for name in ("ExecutionSample", "NativeMethodSample"):
    for e in ev[name]:
        if "st" in e and thr(e, "sampledThread") == "main": S.append((secs(e["startTime"].split()[0]), e["st"]))
S.sort(key=lambda x: x[0]); n = len(S)
print("# main samples=%d" % n)

print("\n== T. call-tree expansion: direct callees of each anchor (outermost match)  [%anchor | %main | samples]")
for anchor in sys.argv[1:]:
    c = C(); hit = 0
    for t, st in S:
        idx = [i for i, y in enumerate(st) if anchor in y]
        if not idx: continue
        hit += 1; i = idx[-1]
        c[short(st[i - 1]) if i > 0 else "(self)"] += 1
    print("\n-- %s  samples=%d (%.2f%% of main)" % (anchor, hit, 100.0 * hit / n))
    for k, v in c.most_common(16): print("%5.1f %5.2f %6d  %s" % (100.0 * v / max(hit, 1), 100.0 * v / n, v, k[:160]))

print("\n== P. packets: frame directly above PacketTypes$PacketType.onServerPacket  [%main | samples | maxRun ms]")
c = C(); ts = collections.defaultdict(list)
for t, st in S:
    idx = [i for i, y in enumerate(st) if "PacketTypes$PacketType.onServerPacket" in y]
    if idx:
        k = short(st[idx[-1] - 1]) if idx[-1] > 0 else "(self)"; c[k] += 1; ts[k].append(t)
def maxrun(v):
    m = 0; a = b = v[0]
    for t in v[1:]:
        if t - b > 0.035: m = max(m, b - a); a = t
        b = t
    return (max(m, b - a)) * 1000 + 10
for k, v in c.most_common(25): print("%5.2f %6d %6.0f  %s" % (100.0 * v / n, v, maxrun(ts[k]), k[:160]))

print("\n== U. callers of hot JDK self frames (first zombie frame with line + its caller)")
for hot in ("java.util.HashMap.getNode(", "java.util.ArrayList.indexOfRange(", "jdk.internal.reflect.DirectMethodHandleAccessor.invoke(", "java.util.HashMap$HashIterator.nextNode("):
    c = C(); tot = 0
    for t, st in S:
        if st[0].startswith(hot):
            tot += 1; z = [y for y in st if y.startswith("zombie.")]
            c[" < ".join(x.replace("zombie.", "") for x in z[:2])] += 1
    print("-- %s self=%d (%.2f%% of main)" % (hot, tot, 100.0 * tot / n))
    for k, v in c.most_common(10): print("%6d  %s" % (v, k[:200]))

print("\n== V. continuous busy runs of main (samples <=25 ms apart): how long main works without a pause")
def sect(st):
    for i in range(len(st) - 1, -1, -1):
        if "IngameState.updateInternal(" in st[i]: return " > ".join(short(y).split("(")[0] for y in reversed(st[max(i - 3, 0):i]))
    for i in range(len(st) - 1, -1, -1):
        if "GameServer.main(" in st[i]: return " > ".join(short(y).split("(")[0] for y in reversed(st[max(i - 3, 0):i])) or "GameServer.main"
    return short(st[-1])
runs = []; a = 0
for i in range(1, n + 1):
    if i == n or S[i][0] - S[i - 1][0] > 0.025:
        runs.append((a, i - 1)); a = i
d = sorted((S[j][0] - S[i][0]) * 1000 + 10 for i, j in runs)
q = lambda p: d[min(int(len(d) * p), len(d) - 1)]
print("runs=%d  ms: p50=%.0f p90=%.0f p99=%.0f max=%.0f   >=100ms=%d >=150ms=%d >=250ms=%d >=500ms=%d >=1000ms=%d" % (len(d), q(.5), q(.9), q(.99), d[-1], sum(1 for y in d if y >= 100), sum(1 for y in d if y >= 150), sum(1 for y in d if y >= 250), sum(1 for y in d if y >= 500), sum(1 for y in d if y >= 1000)))
print("time: all=%.1fs  in runs>=150ms=%.1fs  >=250ms=%.1fs  >=500ms=%.1fs" % (sum(d) / 1000, sum(y for y in d if y >= 150) / 1000, sum(y for y in d if y >= 250) / 1000, sum(y for y in d if y >= 500) / 1000))
big = sorted(((S[j][0] - S[i][0]) * 1000 + 10, i, j) for i, j in runs if (S[j][0] - S[i][0]) >= 0.14)
print("-- what fills the long runs (>=150ms): share of samples by section, all long runs together")
c = C(); tot = 0
for L, i, j in big:
    for k in range(i, j + 1): c[sect(S[k][1])] += 1; tot += 1
for k, v in c.most_common(30): print("%5.1f%% %6d  %s" % (100.0 * v / max(tot, 1), v, k[:170]))
print("-- same, but EXCESS over normal: section share in long runs minus its share in all samples (top +)")
call = C(sect(st) for t, st in S)
ex = sorted(((100.0 * c[k] / max(tot, 1) - 100.0 * call[k] / n), k) for k in c)[::-1]
for v, k in ex[:22]: print("%+5.1f pt  long=%5.1f%% all=%5.1f%%  %s" % (v, 100.0 * c[k] / max(tot, 1), 100.0 * call[k] / n, k[:150]))
print("-- 45 longest runs [start | ms | top sections]")
for L, i, j in big[::-1][:45]:
    cc = C(sect(S[k][1]) for k in range(i, j + 1))
    print("%s %5.0f  %s" % (hh(S[i][0]), L, "; ".join("%s x%d" % (k.split(" > ", 1)[-1][:60] if k.count(" > ") else k[:60], v) for k, v in cc.most_common(4))))

print("\n== K2. allocation samples on main: by EVENT COUNT (weight is unreliable here)")
al = [e for e in ev["ObjectAllocationSample"] if thr(e, "eventThread") == "main" and "st" in e]
c = C(" < ".join(short(y) for y in [z for z in e["st"] if z.startswith("zombie.")][:3]) for e in al)
print("events=%d" % len(al))
for k, v in c.most_common(25): print("%5.1f%% %6d  %s" % (100.0 * v / max(len(al), 1), v, k[:190]))
c = C(e.get("objectClass", "?").split(" (")[0] for e in al)
print("by class: " + "; ".join("%s %.1f%%" % (k, 100.0 * v / len(al)) for k, v in c.most_common(12)))
' "$@" > "$OUT"
echo "DONE bytes=$(stat -c %s "$OUT") lines=$(wc -l < "$OUT")"
