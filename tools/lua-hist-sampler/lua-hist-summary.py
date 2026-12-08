"""彙整 lua-hist TSV：Lua 佔主執行緒比例、依事件、依 MOD、ROOT（事件 callback）與 LEAF（正在執行的函式）前幾名。
用法：python3 lua-hist-summary.py <tsv>
"""
import collections, sys

path = sys.argv[1]
roots, leaves, header = [], [], ""
for line in open(path, encoding="utf-8", errors="replace"):
    p = line.rstrip("\n").split("\t")
    if p[0] == "SAMPLER":
        header = line.strip()
    elif p[0] in ("ROOT", "LEAF") and len(p) >= 6:
        (roots if p[0] == "ROOT" else leaves).append((int(p[1]), p[2], p[3], p[4], p[5]))


def mod_of(f):
    parts = f.split("/")
    if "mods" in parts:
        return parts[parts.index("mods") + 1]
    return "vanilla" if "/serverfiles/media/" in f else f


kv = dict(x.split("=", 1) for x in header.split("\t") if "=" in x)
samples, nolua = int(kv["samples"]), int(kv["noLua"])
tot = sum(r[0] for r in roots)
print(header)
print(f"Lua share of main-thread samples: {100 * (samples - nolua) / samples:.1f}%  (root-attributed {100 * tot / samples:.1f}%)")
ev, mods = collections.Counter(), collections.Counter()
for n, f, ln, fn, e in roots:
    ev[e.split("#")[0]] += n
    mods[mod_of(f)] += n
print("\nby event (% of main thread):")
for e, n in ev.most_common(10):
    print(f"  {100 * n / samples:5.1f}%  {e}")
print("\nby mod (root, % of main thread):")
for m, n in mods.most_common(15):
    print(f"  {100 * n / samples:5.1f}%  {m}")
for kind, rows in (("ROOT", roots), ("LEAF", leaves)):
    print(f"\ntop {kind} (% of main thread):")
    for n, f, ln, fn, e in sorted(rows, reverse=True)[:25]:
        print(f"  {100 * n / samples:5.2f}%  {mod_of(f)[:30]:30s} {f.split('/')[-1][:36]:36s} {ln:>5} {fn[:34]:34s} {e}")
