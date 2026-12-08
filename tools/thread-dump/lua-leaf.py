"""列出主執行緒 Lua 樣本的觸發點（triggerEvent 的呼叫者）與 Lua 當下呼叫的 Java 方法（最上層 kahlua frame 之上的 frame）。
用法：python3 lua-leaf.py --since ... --until ... <console.log>
"""
import argparse, collections, re

CTRL = re.compile(r"[\x00-\x08\x0b-\x1f\x7f]|\x1b\[[0-9;?]*[A-Za-z]")
STAMP = re.compile(r"(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\s*$")
FRAME = re.compile(r"^\s*at ([\w.$/<>\[\]]+)\(")
INTERNAL = ("se.krka.kahlua.", "jdk.internal.reflect.", "java.lang.invoke.", "java.lang.reflect.")

ap = argparse.ArgumentParser()
ap.add_argument("log")
ap.add_argument("--since", default="")
ap.add_argument("--until", default="")
a = ap.parse_args()
lines = [CTRL.sub("", l) for l in open(a.log, encoding="utf-8", errors="replace").read().split("\n")]
by_event, leaf = collections.Counter(), collections.Counter()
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
            frames.append(f.group(1))
    if "zombie.Lua.LuaEventManager.triggerEvent" not in frames:
        continue
    k = frames.index("zombie.Lua.LuaEventManager.triggerEvent")
    caller = next((f for f in frames[k + 1:] if not f.startswith("zombie.Lua.")), "?")
    top_internal = next((n for n, f in enumerate(frames) if f.startswith(INTERNAL)), None)
    above = frames[:top_internal] if top_internal else []
    by_event[caller] += 1
    leaf[(caller, " < ".join(above[:4]) if above else "(in Kahlua interpreter: " + frames[0] + ")")] += 1
print("Lua samples by trigger caller:", by_event.most_common())
for (caller, what), c in leaf.most_common(40):
    print(f"{c:3d}  {caller.split('.')[-1]:24s} {what}")
