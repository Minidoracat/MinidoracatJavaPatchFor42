"""GameProfiler 錄製彙整：指定 span 的每幀總和（W84 的血跡用 --span Blood）。
整份錄製的逐 span 摘要與有／無 MOD 差分（--compare）用 pz-performance-profiling 技能的 analyze_profile.py。

用法：python span_profile.py <collect 目錄> [...] --span Items [--span GameWindow.logic ...]
每個 collect 目錄的 Recording/ 裡，每組含指定 span 的錄製各印一行／span：
  幀數、每幀總和 ms 平均／中位數／p95、單一 span ms 中位數、每幀 span 數、幀時間 ms 中位數／p95。
CSV 單位 100ns；span 檔每行＝一幀：frame,(key,depth,start,length)×N。
"""
import csv
import statistics
import sys
from pathlib import Path


def pct(v, q):
    s = sorted(v)
    if not s:
        return float("nan")
    pos = (len(s) - 1) * q
    lo, hi = int(pos), min(int(pos) + 1, len(s) - 1)
    return s[lo] + (s[hi] - s[lo]) * (pos - lo)


def names(header):
    out, table = {}, False
    for line in header.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if line == "KeyNamesTable":
            table = True
            continue
        if table and line and line != "Index,Name":
            i, _, n = line.partition(",")
            if i.isdigit():
                out[int(i)] = n
    return out


def analyse(header, span):
    keys = {k for k, n in names(header).items() if n == span}
    if not keys:
        return None
    stem = header.name[: -len("_header.csv")]
    per_frame, counts, each = [], [], []
    for seg in sorted(header.parent.glob(f"{stem}_times_[0-9][0-9][0-9][0-9].csv")):
        with seg.open(encoding="utf-8", errors="replace", newline="") as fh:
            for row in csv.reader(fh):
                cells = row[1:]
                total, n = 0, 0
                for i in range(0, len(cells) - 3, 4):
                    k, _d, _s, length = cells[i:i + 4]
                    if k.strip().isdigit() and int(k) in keys:
                        total += int(length)
                        each.append(int(length) * 100 / 1e6)
                        n += 1
                per_frame.append(total * 100 / 1e6)
                counts.append(n)
    frames = []
    times = header.parent / f"{stem}_times.csv"
    if times.exists():
        with times.open(encoding="utf-8", errors="replace", newline="") as fh:
            for row in csv.reader(fh):
                if len(row) >= 3 and row[1].strip().lstrip("-").isdigit():
                    frames.append((int(row[2]) - int(row[1])) * 100 / 1e6)
    return per_frame, counts, each, frames


def main():
    args = sys.argv[1:]
    spans = [args[i + 1] for i, a in enumerate(args) if a == "--span"]
    dirs = [a for i, a in enumerate(args) if a != "--span" and (i == 0 or args[i - 1] != "--span")]
    for d in dirs:
        for span in spans:
            found = False
            for header in sorted((Path(d) / "Recording").rglob("*_header.csv")):
                r = analyse(header, span)
                if not r or not r[0]:
                    continue
                found = True
                pf, cnt, each, fr = r
                print(f"{Path(d).name}\t{span}\t{header.name[:40]}\tframes={len(pf)}"
                      f"\tms/frame mean={statistics.fmean(pf):.4f} p50={pct(pf, .5):.4f} p95={pct(pf, .95):.4f}"
                      f"\tper-span p50={pct(each, .5):.4f}\tspans/frame={statistics.fmean(cnt):.2f}"
                      f"\tframe_ms p50={pct(fr, .5):.2f} p95={pct(fr, .95):.2f}")
            if not found:
                print(f"{Path(d).name}\t{span}\t找不到含此 span 的錄製")


if __name__ == "__main__":
    main()
