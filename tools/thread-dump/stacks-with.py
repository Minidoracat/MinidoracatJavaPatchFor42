"""印出主執行緒堆疊中含指定方法的樣本（上層 N 個 frame）。
用法：python3 stacks-with.py --since ... --until ... --top 12 <console.log> <方法子字串> [...]
"""
import argparse, re

CTRL = re.compile(r"[\x00-\x08\x0b-\x1f\x7f]|\x1b\[[0-9;?]*[A-Za-z]")
STAMP = re.compile(r"(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\s*$")
FRAME = re.compile(r"^\s*at ([\w.$/<>\[\]]+)\(([^)]*)\)")

ap = argparse.ArgumentParser()
ap.add_argument("log")
ap.add_argument("needles", nargs="+")
ap.add_argument("--since", default="")
ap.add_argument("--until", default="")
ap.add_argument("--top", type=int, default=12)
a = ap.parse_args()
lines = [CTRL.sub("", l) for l in open(a.log, encoding="utf-8", errors="replace").read().split("\n")]
for i, l in enumerate(lines):
    if not l.startswith("Full thread dump"):
        continue
    m = STAMP.search(lines[i - 1]) if i else None
    stamp = m.group(1) if m else ""
    if (a.since and stamp < a.since) or (a.until and stamp > a.until):
        continue
    j = i
    while j < len(lines) and not lines[j].startswith('"main"'):
        j += 1
    frames = []
    for l2 in lines[j + 1:]:
        if not l2.strip():
            break
        f = FRAME.match(l2)
        if f:
            frames.append(f.group(1) + "(" + f.group(2) + ")")
    for nd in a.needles:
        if any(nd in f for f in frames):
            print(f"--- {stamp} [{nd}]")
            for f in frames[:a.top]:
                print("    ", f)
            break
