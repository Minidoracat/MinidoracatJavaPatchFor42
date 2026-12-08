#!/usr/bin/env bash
# 正式服唯讀：彙總 JFR 主執行緒樣本，對齊 too busy 時戳前 $3 ms 的視窗與基準比。$1=.jfr $2=DebugLog-server $3=視窗毫秒
set -e
JFR=${JFR:-/home/pzserver/serverfiles/jre64/bin/jfr}; PY=${PY:-python3}  # 拉回本機分析時改指本機的 jfr 與 python
F=$1; L=$2; W=${3:-600}
nice -n 19 "$JFR" print --events jdk.ExecutionSample,jdk.NativeMethodSample --stack-depth 192 "$F" |
nice -n 19 "$PY" -c '
import sys, re, collections
log, win = sys.argv[1], int(sys.argv[2]) / 1000.0
def secs(t):
    h, m, s = t.split(":"); return int(h) * 3600 + int(m) * 60 + float(s)
samples = []   # (t, kind, [frames top→bottom])
kind = t = thr = None; st = None
for line in sys.stdin:
    s = line.strip()
    if s.startswith("jdk.") and s.endswith("{"):
        kind = "N" if "Native" in s else "J"; t = thr = None; st = None
    elif s.startswith("startTime ="):
        t = secs(s.split()[2])
    elif s.startswith("sampledThread ="):
        thr = s.split("\"")[1]
    elif s.startswith("stackTrace ="):
        st = []
    elif s == "]" and st is not None:
        if thr == "main": samples.append((t, kind, st))
        st = None
    elif st is not None and s != "...":
        st.append(s)
t0, t1 = samples[0][0], samples[-1][0]
busy = []
for line in open(log, errors="replace"):
    if "too busy" in line:
        m = re.match(r"\[\d\d-\d\d-\d\d (\d\d:\d\d:\d\d\.\d+)\]", line)
        if m and t0 <= secs(m.group(1)) <= t1 + 1: busy.append(secs(m.group(1)))
def inwin(t): return any(b - win <= t <= b for b in busy)
A = [x for x in samples if inwin(x[0])]; B = [x for x in samples if not inwin(x[0])]
print("main samples=%d (J=%d N=%d) span=%.0fs busy=%d inWindow=%d baseline=%d" % (
    len(samples), sum(1 for x in samples if x[1] == "J"), sum(1 for x in samples if x[1] == "N"), t1 - t0, len(busy), len(A), len(B)))
meth = lambda f: re.sub(r" line: \d+$", "", f)
def phase(st, up):
    for i in range(len(st) - 1, -1, -1):
        if "GameServer.main(" in st[i]:
            return meth(st[max(i - up, 0)])
    return "(no GameServer.main) " + meth(st[-1])
def table(title, key, n=14):
    ca, cb = collections.Counter(), collections.Counter()
    for x in A:
        for k in key(x): ca[k] += 1
    for x in B:
        for k in key(x): cb[k] += 1
    print("\n== " + title + "  [window% | baseline% | ratio]")
    for k, v in ca.most_common(n):
        pa, pb = 100.0 * v / max(len(A), 1), 100.0 * cb[k] / max(len(B), 1)
        print("%5.1f %5.1f %5s  %s" % (pa, pb, ("%.1f" % (pa / pb)) if pb else "inf", k[:150]))
table("phase: callee of GameServer.main", lambda x: [phase(x[2], 1)])
table("phase2: two below GameServer.main", lambda x: [phase(x[2], 1) .split("(")[0].split(".")[-1] + " > " + phase(x[2], 2)], 18)
table("inclusive zombie/mdc methods", lambda x: set(meth(f) for f in x[2] if f.startswith("zombie.")), 45)
table("top-of-stack (self) with line", lambda x: [("[N] " if x[1] == "N" else "") + x[2][0]], 25)
def firstz(st):
    z = [meth(f) for f in st if f.startswith("zombie.")]
    return " < ".join(z[:5]) if z else meth(st[0])
table("leaf zombie path (5 frames)", lambda x: [firstz(x[2])], 22)
print("\n== per too-busy event: samples in window, top phase2")
for b in busy:
    w = [x for x in samples if b - win <= x[0] <= b]
    c = collections.Counter(phase(x[2], 2) for x in w)
    hh = "%02d:%02d:%06.3f" % (int(b // 3600), int(b % 3600 // 60), b % 60)
    print(hh, len(w), "; ".join("%s x%d" % (k.split("(")[0].replace("zombie.", ""), v) for k, v in c.most_common(3)))
print("\n== ratio outliers (window>=4 samples, ratio>=2.5), inclusive")
ca, cb = collections.Counter(), collections.Counter()
for x in A:
    for k in set(meth(f) for f in x[2]): ca[k] += 1
for x in B:
    for k in set(meth(f) for f in x[2]): cb[k] += 1
out = []
for k, v in ca.items():
    pa, pb = v / max(len(A), 1), cb[k] / max(len(B), 1)
    if v >= 4 and (pb == 0 or pa / pb >= 2.5): out.append((pa / pb if pb else 999, v, cb[k], k))
for r, v, b, k in sorted(out, reverse=True)[:40]:
    print("%6.1f  win=%d base=%d  %s" % (r, v, b, k[:150]))
' "$L" "$W"
