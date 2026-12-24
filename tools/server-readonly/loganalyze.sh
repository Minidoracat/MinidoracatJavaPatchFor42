#!/usr/bin/env bash
# 正式服日誌彙整（唯讀；只讀 DebugLog-server，不碰 JVM）：各場摘要、10 分鐘窗 FPS／人數、錯誤分類、Lua 錯誤、JavaPatch 記錄行與心跳。
# 用法：loganalyze.sh <YYYY-MM-DD>...   輸出已把數字、引號內容、玩家欄位換掉。
# 寫滿留下的段檔（<檔名>.1、.2…，W130）接在目前的檔前面一起讀；有段檔的場次多印 segs=，段號不連續、或留不成而清空過時標（缺段）。
set +e +u
nice -n 19 ionice -c3 python3 - "$@" <<'EOF'
import glob, os, re, sys, collections
Z = "/home/pzserver/Zomboid/Logs"
runs = collections.defaultdict(dict)  # 目前檔的路徑 → {段號: 路徑}；0 是目前的檔
for d in sys.argv[1:]:
    for f in glob.glob("%s/logs_*/%s_*_DebugLog-server.txt*" % (Z, d)) + glob.glob("%s/%s_*_DebugLog-server.txt*" % (Z, d)):
        m = re.fullmatch(r"(.*_DebugLog-server\.txt)(?:\.(\d+))?", f)
        if m: runs[m[1]][int(m[2] or 0)] = f
files = sorted(runs, key=os.path.basename)
def read(run):  # .1 最舊，目前的檔最新
    for n in sorted(run, key=lambda n: n or float("inf")):
        with open(run[n], "r", errors="replace") as fh:
            yield from fh
ts = re.compile(r"^\[(\d\d-\d\d-\d\d) (\d\d):(\d)\d:\d\d\.\d+\] (\w+) *: (\w+) +f:(\d+) st:([\d,]+)(?: at ([^>]*?))? *> ?(.*)")
num = re.compile(r"\d+(?:[.,]\d+)*")
red = re.compile(r"\b((?!players=)(?:player|maxPlayer|username|user|steamId|guid|owner|name|char|door|obj|first|connection)\w*[=:] ?)(\"[^\"]*\"|\S+)", re.I)
xy = re.compile(r"\b(square|at|target|pos|position)=\S+")
quo = re.compile(r"\"[^\"]{0,80}\"|'[^']{0,80}'")
exc = re.compile(r"\b([A-Za-z_][\w.$]*(?:Exception|Error))\b")
luaf = re.compile(r"Lua\((.*?)\)\.(\w+)\((\S+?:\d+)\)|zombie\.[\w.$]+\([\w.]+:\d+\)")
exh = re.compile(r"^\s*((?:java|zombie|se)\.[\w.$]+(?:Exception|Error)): ?(.{0,70})")
jp = re.compile(r"\[MinidoracatJavaPatch\]\[(\w+)\] ?(.*)")
pl = re.compile(r" players=(\d+)")
def norm(s, n=120):
    return num.sub("N", quo.sub("<q>", red.sub(r"\1<x>", s)))[:n]
def mask(s, n=900):
    return re.sub(r"\b\d{3,5},\d{3,5}(,-?\d+)?\b", "<xy>", xy.sub(r"\1=<xy>", red.sub(r"\1<x>", s)))[:n]
errs = collections.Counter(); errfiles = collections.defaultdict(set)
excs = collections.Counter(); luas = collections.Counter(); jplines = collections.Counter()
allbeats = {}
print("== 各場 ==")
wins = []
for f in files:
    base = os.path.basename(f)
    n = 0; first = last = None; banner = "-"; c = collections.Counter(); win = {}; beats = {}; wd = []; saves = []
    pmax = 0; pend = ""; pn = 0
    for line in read(runs[f]):
        n += 1
        m = ts.match(line)
        if pn > 0:
            pn -= 1
            lm = luaf.search(line)
            if lm:
                luas[(pend, lm.group(0)[:90])] += 1; pn = 0
        eh = None if m else exh.search(line)
        if eh:
            pend = eh.group(1).split(".")[-1] + ": " + norm(eh.group(2), 60); pn = 14
        if "STACK TRACE" in line:
            c["stack"] += 1
        if not m:
            for e in exc.findall(line): excs[e] += 1
            continue
        day, hh, m10, lvl, cat, fr, st, at, msg = m.groups()
        t = "%s %s:%s0" % (day, hh, m10)
        if first is None: first = line[1:18]
        last = line[1:18]
        fr = int(fr); st = int(st.replace(",", ""))
        w = win.setdefault(t, [fr, st, fr, st, 0, 0]); w[2] = fr; w[3] = st
        j = jp.search(msg)
        if j:
            tag, rest = j.groups()
            if rest.startswith("beat") or " beat " in rest[:40]:
                beats[tag] = line[1:18] + " [" + tag + "] " + rest
                if tag == "VehicleSoundPrefilter":
                    p = re.search(r"connAvg=([\d.]+)", rest)
                    if p:
                        on = round(float(p.group(1))); w[5] = max(w[5], on); pmax = max(pmax, on)
            else:
                jplines[(tag, norm(rest, 70))] += 1
                if tag == "LogRotate" and "_DebugLog-server.txt emptied after" in rest: c["lost"] += 1
            if tag == "MainLoopWatchdog" and not rest.startswith("beat"): wd.append(line[1:18] + " " + mask(rest, 220))
            continue
        if "server patch " in msg and banner == "-":
            b = re.search(r"server patch (\S+)", msg); banner = b.group(1) if b else "-"
        low = msg.lower()
        if "too busy" in low: c["busy"] += 1; w[4] += 1
        if "Saving took" in msg: saves.append(num.findall(msg)[-1] if num.findall(msg) else "?")
        if lvl in ("ERROR", "WARN") or "ERROR:" in msg or "Exception" in msg:
            k = (lvl, cat, (at or "").strip(), norm(msg)); errs[k] += 1; errfiles[k].add(base); c[lvl] += 1
        for e in exc.findall(msg): excs[e] += 1
    kept = sorted(k for k in runs[f] if k)
    whole = 0 in runs[f] and kept == list(range(1, len(kept) + 1)) and not c["lost"]
    segs = " segs=%d%s" % (len(kept), "" if whole else "(缺段)") if kept or c["lost"] else ""
    fps = sorted((w[2] - w[0]) / ((w[3] - w[1]) / 1000.0) for w in win.values() if w[3] - w[1] >= 120000)
    print("%s | %s → %s | lines=%d patch=%s ERROR=%d WARN=%d stack=%d busy=%d watchdog=%d playersMax=%d fps(min/med)=%s saveMs=%s" % (
        base[:16], first, last, n, banner, c["ERROR"], c["WARN"], c["stack"], c["busy"], len(wd), pmax,
        ("%.1f/%.1f" % (fps[0], fps[len(fps) // 2])) if fps else "-", ",".join(saves[-4:]) or "-") + segs)
    for x in wd[-3:]: print("    WD " + x)
    for t, w in win.items():
        if w[3] - w[1] >= 120000: wins.append((t, (w[2] - w[0]) / ((w[3] - w[1]) / 1000.0), w[5], w[4]))
    allbeats[base] = (pmax, beats)
print("\n== 10 分鐘窗：時間 fps players tooBusy ==")
print(" ".join("%s=%.1f/%d/%d" % (t[9:], f, p, b) for t, f, p, b in wins))
print("\n== ERROR／WARN／含 Exception 的行，前 70 類（次數｜場數｜級別｜分類｜at｜訊息）==")
for k, v in errs.most_common(70): print("%6d | %d | %s | %s | %s | %s" % (v, len(errfiles[k]), k[0], k[1], k[2][:44], k[3]))
print("\n== 例外類別前 30 ==")
for k, v in excs.most_common(30): print("%6d %s" % (v, k))
print("\n== 例外（單獨成行的例外標頭）依第一個 Lua／zombie frame 分類，前 40：次數 例外 | frame ==")
for k, v in luas.most_common(40): print("%6d %s | %s" % (v, k[0], k[1]))
print("\n== JavaPatch 非心跳行前 70（次數 tag 內容）==")
for k, v in jplines.most_common(70): print("%6d [%s] %s" % (v, k[0], k[1]))
if allbeats:
    names = list(allbeats)
    peak = max(names, key=lambda b: allbeats[b][0])
    for label, b in (("人數最多的那場", peak), ("目前這場", names[-1])):
        print("\n== 各刀最後一個心跳：%s %s（playersMax=%d）==" % (label, b[:16], allbeats[b][0]))
        for tag in sorted(allbeats[b][1]): print(mask(allbeats[b][1][tag]))
        if peak == names[-1]: break
print("ANALYZE_DONE")
EOF
