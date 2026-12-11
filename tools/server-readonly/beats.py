# 遠端唯讀：W83 [PlayerLosFilter]、W85 [PathfindVehicleScope]、W74 [PathfindProbe]、W86 [WorldMapVisibilityIndex] 的 beat 逐行轉 JSON，
# 附牆鐘時間、開服第幾分鐘（age）、在線人數（最近一次 online=）、兩個 W74 beat 之間的 FPS；
# 每份 log 最後再印一行 kind=S 的摘要（橫幅、javagate、首次生效、停用／例外／linkage／STACK TRACE 計數）。
# 用法：python3 beats.py <log>...（正式服沒有這個檔：用 heredoc 包成 `python3 - <log> <<'EOF'` 經 run_payload 送）
import json
import os
import re
import sys
import time

rx = re.compile(rb"f:(\d+) st:([\d,]+)")
on_rx = re.compile(rb"online=(\d+)")
kv_rx = re.compile(r"([A-Za-z@0-9/\[]+?)=([^\s\]]+)")
ansi = re.compile(r"[\x00-\x1f]|\x1b\[[0-9;]*[A-Za-z]")
KINDS = ((b"[PlayerLosFilter] beat", "L"), (b"[PathfindVehicleScope] beat", "V"), (b"[PathfindProbe] beat", "P"),
         (b"[WorldMapVisibilityIndex] beat", "M"))
COUNT = {
    "stack": re.compile(rb"STACK TRACE"),
    # 別人取的 thread dump 會帶 JDK 內部的 NoSuchMethodError 建構堆疊，堆疊行（at／- locked）不算
    "linkage": re.compile(rb"^(?![ \t]+(?:at |- locked)).*(NoClassDefFoundError|LinkageError|VerifyError|NoSuchMethodError|NoSuchFieldError)"),
    "losOff": re.compile(rb"\[PlayerLosFilter\] \xe5\x81\x9c\xe7\x94\xa8"),  # 停用
    "scopeOff": re.compile(rb"\[PathfindVehicleScope\] (\xe5\x9b\x9e\xe5\x8e\x9f\xe7\x89\x88|\xe4\xbe\x8b\xe5\xa4\x96)"),  # 回原版|例外
    "mapOff": re.compile(rb"\[WorldMapVisibilityIndex\] \xe5\x81\x9c\xe7\x94\xa8"),  # 停用
    "helperFrames": re.compile(rb"at zombie\.mdc\.(PlayerLosFilter|WorldMapVisibilityIndex)|at zombie\.pathfind\.nativeCode\.MdcPathfind"),
}
for path in sys.argv[1:]:
    live = path.endswith("pzserver-console.log")
    end_epoch = time.time() if live else os.stat(path).st_mtime
    st0 = last = None
    on = -1
    rows = []
    summ = {k: 0 for k in COUNT}
    summ.update(banner="", javagate="", losFirst="", scopeFirst="", mapFirst="")
    with open(path, "rb") as fh:
        for line in fh:
            m = rx.search(line)
            if m:
                last = int(m.group(2).replace(b",", b""))
                if st0 is None:
                    st0 = last
            o = on_rx.search(line)
            if o:
                on = int(o.group(1))
            for key, pat in COUNT.items():
                if pat.search(line):
                    summ[key] += 1
            if b"server patch " in line and not summ["banner"]:
                summ["banner"] = ansi.sub(" ", line.decode("utf-8", "replace")).strip()[-120:]
            if b"[mdc-javagate] OK" in line:
                summ["javagate"] = ansi.sub(" ", line.decode("utf-8", "replace")).strip()[-120:]
            if b"[PlayerLosFilter] \xe9\xa6\x96\xe6\xac\xa1\xe7\x94\x9f\xe6\x95\x88" in line and not summ["losFirst"]:  # 首次生效
                summ["losFirst"] = ansi.sub(" ", line.decode("utf-8", "replace")).strip()[-300:]
            if b"[PathfindVehicleScope] \xe9\xa6\x96\xe6\xac\xa1\xe7\x94\x9f\xe6\x95\x88" in line and not summ["scopeFirst"]:
                summ["scopeFirst"] = ansi.sub(" ", line.decode("utf-8", "replace")).strip()[-300:]
            if b"[WorldMapVisibilityIndex] \xe9\xa6\x96\xe6\xac\xa1\xe7\x94\x9f\xe6\x95\x88" in line and not summ["mapFirst"]:
                summ["mapFirst"] = ansi.sub(" ", line.decode("utf-8", "replace")).strip()[-300:]
            if not m:
                continue
            for tag, kind in KINDS:
                if tag in line:
                    s = ansi.sub(" ", line[line.index(b"beat") + 5:].decode("utf-8", "replace"))
                    rows.append((last, int(m.group(1)), on, kind, dict(kv_rx.findall(s))))
    name = "live" if live else os.path.basename(path)[17:36]
    prev = None
    for st, frame, on, kind, d in rows:
        rec = {"log": name, "kind": kind, "on": on,
               "t": time.strftime("%m-%d %H:%M", time.localtime(end_epoch - (last - st) / 1000.0)),
               "age": round((st - st0) / 60000, 1), "left": round((last - st) / 60000, 1)}
        if kind == "P":
            rec["fps"] = round((frame - prev[1]) / ((st - prev[0]) / 1000.0), 2) if prev and st > prev[0] else None
            prev = (st, frame)
        rec.update(d)
        print(json.dumps(rec, ensure_ascii=False))
    summ.update(log=name, kind="S", end=time.strftime("%m-%d %H:%M", time.localtime(end_epoch)),
                minutes=round((last - st0) / 60000, 1) if st0 else 0)
    print(json.dumps(summ, ensure_ascii=False))
