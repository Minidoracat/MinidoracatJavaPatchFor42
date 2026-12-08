#!/usr/bin/env bash
# 正式服唯讀：對每個錨點（堆疊裡含這段字的樣本）看「錨點以上」Lua 呼叫到的 Java／stdlib 與連續樣本的區段長度。$1=.jfr，其餘＝錨點
set -e
JFR=${JFR:-/home/pzserver/serverfiles/jre64/bin/jfr}; PY=${PY:-python3}  # 拉回本機分析時改指本機的 jfr 與 python
F=$1; shift
nice -n 19 "$JFR" print --events jdk.ExecutionSample,jdk.NativeMethodSample --stack-depth 192 "$F" |
nice -n 19 "$PY" -c '
import sys, re, collections
def secs(t):
    h, m, s = t.split(":"); return int(h) * 3600 + int(m) * 60 + float(s)
samples = []; t = thr = None; st = None
for line in sys.stdin:
    s = line.strip()
    if s.startswith("jdk.") and s.endswith("{"): t = thr = None; st = None
    elif s.startswith("startTime ="): t = secs(s.split()[2])
    elif s.startswith("sampledThread ="): thr = s.split("\"")[1]
    elif s.startswith("stackTrace ="): st = []
    elif s == "]" and st is not None:
        if thr == "main": samples.append((t, st))
        st = None
    elif st is not None and s != "...": st.append(s)
meth = lambda f: re.sub(r" line: \d+$", "", f)
hh = lambda b: "%02d:%02d:%06.3f" % (int(b // 3600), int(b % 3600 // 60), b % 60)
for anchor in sys.argv[1:]:
    hit = []
    for t, st in samples:
        idx = [i for i, f in enumerate(st) if anchor in f]
        if idx: hit.append((t, st, idx[0]))
    print("\n######## anchor=%s samples=%d (%.1f%% of main)" % (anchor, len(hit), 100.0 * len(hit) / len(samples)))
    if not hit: continue
    runs = []; a = b = hit[0][0]
    for t, _, _ in hit[1:]:
        if t - b > 0.035: runs.append((a, b)); a = t
        b = t
    runs.append((a, b))
    d = sorted((y - x) * 1000 + 10 for x, y in runs)
    span = samples[-1][0] - samples[0][0]
    print("runs=%d per_min=%.1f dur_ms median=%.0f p90=%.0f p99=%.0f max=%.0f  runs>=70ms=%d >=200ms=%d" % (
        len(d), 60.0 * len(d) / span, d[len(d) // 2], d[int(len(d) * .9)], d[int(len(d) * .99)], d[-1],
        sum(1 for x in d if x >= 70), sum(1 for x in d if x >= 200)))
    big = sorted(runs, key=lambda r: r[0] - r[1])[:12]
    print("longest runs:", "; ".join("%s %.0fms" % (hh(x), (y - x) * 1000 + 10) for x, y in sorted(big)))
    below = collections.Counter(); above = collections.Counter()
    for t, st, i in hit:
        below[" <- ".join(st[i:i + 4])] += 1
        for f in set(meth(x) for x in st[:i]):
            if not f.startswith(("se.krka.kahlua.vm.", "java.util.", "java.lang.Double", "java.lang.Object", "se.krka.kahlua.j2se.KahluaTableImpl", "se.krka.kahlua.integration", "jdk.internal", "java.lang.invoke", "java.lang.reflect")):
                above[f] += 1
    print("-- callers (with line):")
    for k, v in below.most_common(6): print("%6d  %s" % (v, k[:330]))
    print("-- above anchor (Lua stdlib / Java called from Lua), inclusive %:")
    for k, v in above.most_common(34): print("%5.1f  %s" % (100.0 * v / len(hit), k[:140]))
' "$@"
