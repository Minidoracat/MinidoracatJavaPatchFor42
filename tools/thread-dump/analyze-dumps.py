"""彙整 LinuxGSM console log 裡的 HotSpot thread dump：主執行緒呼叫樹、inclusive／self 熱點、其他忙碌執行緒的 self frame。
用法：python3 analyze-dumps.py --since "2026-10-24 18:30:00" [--until ...] [--min-pct 3] <console.log> [...]
"""
import argparse, collections, re

CTRL = re.compile(r"[\x00-\x08\x0b-\x1f\x7f]|\x1b\[[0-9;?]*[A-Za-z]")
STAMP = re.compile(r"(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\s*$")
FRAME = re.compile(r"^\s*at ([\w.$/<>\[\]]+)\(")
THREAD = re.compile(r'^"([^"]+)"')
REFLECT = ("jdk.internal.reflect.", "java.lang.invoke.", "java.lang.reflect.")
OTHER = re.compile(r"Pathfind|RecalcAll|LOS|LoadChunk|WorldReuser|SaveChunk|ServerP|MapColl|IPC")


def load(paths, since, until):
    dumps = []
    for path in paths:
        lines = [CTRL.sub("", l) for l in open(path, encoding="utf-8", errors="replace").read().split("\n")]
        for i, l in enumerate(lines):
            if not l.startswith("Full thread dump"):
                continue
            m = STAMP.search(lines[i - 1]) if i else None
            stamp = m.group(1) if m else ""
            if (since and stamp < since) or (until and stamp > until):
                continue
            threads, name, state, frames = {}, None, "", []
            for l2 in lines[i + 1:]:
                if l2.startswith("Full thread dump") or l2.startswith("JNI global refs"):
                    break
                t = THREAD.match(l2)
                if t:
                    if name:
                        threads[name] = (state, frames)
                    name, state, frames = t.group(1), "", []
                    continue
                if name is None:
                    continue
                if "java.lang.Thread.State:" in l2:
                    state = l2.split("State:")[1].strip()
                f = FRAME.match(l2)
                if f:
                    frames.append(f.group(1))
            if name:
                threads[name] = (state, frames)
            dumps.append((stamp, threads))
    return dumps


def collapse(frames):
    """top→bottom 的 frame 列表；把 Kahlua／反射內部連續 frame 收成一個節點。"""
    out = []
    for f in frames:
        if f.startswith("se.krka.kahlua.") or f.startswith(REFLECT):
            node = "[kahlua/reflect]"
            if out and out[-1] == node:
                continue
            out.append(node)
        else:
            out.append(f)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("logs", nargs="+")
    ap.add_argument("--since", default="")
    ap.add_argument("--until", default="")
    ap.add_argument("--min-pct", type=float, default=3.0)
    a = ap.parse_args()
    dumps = load(a.logs, a.since, a.until)
    mains = [(s, th["main"]) for s, th in dumps if "main" in th]
    n = len(mains)
    print(f"dumps={len(dumps)} with main={n} first={mains[0][0] if mains else '-'} last={mains[-1][0] if mains else '-'}")
    if not n:
        return
    states = collections.Counter("sleeping" if fr and fr[0].startswith("java.lang.Thread.sleep") else st.split(" ")[0] for _, (st, fr) in mains)
    print("main states:", dict(states))

    tree = {}
    incl, self_ = collections.Counter(), collections.Counter()
    for _, (st, frames) in mains:
        c = collapse(frames)
        for m in set(c):
            incl[m] += 1
        game = [f for f in frames if not f.startswith(("java.", "jdk.", "sun."))]
        self_[game[0] if game else (frames[0] if frames else "?")] += 1
        node = tree
        for f in reversed(c):
            node = node.setdefault(f, [0, {}])
            node[0] += 1
            node = node[1]
    lim = max(2, n * a.min_pct / 100)

    print(f"\n--- main call tree (bottom-up, nodes >= {lim:.0f} samples) ---")

    def walk(node, depth):
        for k, (cnt, kids) in sorted(node.items(), key=lambda kv: -kv[1][0]):
            if cnt < lim:
                continue
            # 單一子節點且同數量的鏈條壓成一行，減少縮排
            chain = [k]
            while len(kids) == 1 and list(kids.values())[0][0] == cnt:
                (k2, (c2, kids2)), = kids.items()
                chain.append(k2)
                kids = kids2
            label = chain[0] if len(chain) == 1 else chain[0] + " > … > " + chain[-1] if len(chain) > 3 else " > ".join(chain)
            print(f"{'  ' * depth}{cnt:3d} {100 * cnt / n:5.1f}%  {label}")
            walk(kids, depth + 1)

    walk(tree, 0)
    print("\n--- inclusive (method on stack) top 40 ---")
    for m, c in incl.most_common(40):
        print(f"{c:3d} {100 * c / n:5.1f}%  {m}")
    print("\n--- self (top non-JDK frame) top 25 ---")
    for m, c in self_.most_common(25):
        print(f"{c:3d} {100 * c / n:5.1f}%  {m}")

    print("\n--- other busy threads: RUNNABLE share and top self frames ---")
    names = collections.Counter()
    for _, th in dumps:
        for nm in th:
            if OTHER.search(nm):
                names[nm] += 1
    for nm, _ in names.most_common():
        st = collections.Counter()
        top = collections.Counter()
        for _, th in dumps:
            if nm not in th:
                continue
            s, fr = th[nm]
            st[s.split(" ")[0]] += 1
            game = [f for f in fr if not f.startswith(("java.", "jdk.", "sun."))]
            if s.startswith("RUNNABLE"):
                top[game[0] if game else (fr[0] if fr else "?")] += 1
        tot = sum(st.values())
        print(f"{nm}: RUNNABLE {st['RUNNABLE']}/{tot}; top: " + "; ".join(f"{m} {c}" for m, c in top.most_common(4)))


if __name__ == "__main__":
    main()
