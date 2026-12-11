"""client 端 Lua 取樣接力（Windows）：對自己正在跑的 PZ client 連續附著 LuaHistSampler，一窗接一窗。
每窗開頭記整台 CPU／可用記憶體、各 PZ 程序的 CPU，以及 client console 從上一窗以來的 `Server is too busy` 次數。
不必重開遊戲；`jcmd -l` 列不出遊戲 client，PID 從工作管理員找（ProjectZomboid64.exe）。

用法：python tools/lua-hist-sampler/client_chain.py <pid> <檔名前綴> <窗數> <每窗秒數 1..900>
      [--out 目錄] [--jar lua-hist-sampler.jar] [--jcmd jcmd.exe] [--console console.txt]
預設：--out＝repo 的 work/lua-hist-client，--jar＝build.ps1 的輸出，--jcmd＝scoop 的 temurin25-jdk，
      --console＝%USERPROFILE%/Zomboid/console.txt。
輸出：<out>/<前綴>-<n>-lua.tsv（每窗一份）與 <out>/<前綴>-chain.log。需要 psutil。
"""
import argparse
import datetime
import os
import pathlib
import re
import subprocess
import time

import psutil

REPO = pathlib.Path(__file__).resolve().parents[2]
HOME = pathlib.Path(os.environ["USERPROFILE"])

ap = argparse.ArgumentParser(description="client 端 Lua 取樣接力")
ap.add_argument("pid", type=int)
ap.add_argument("tag")
ap.add_argument("windows", type=int)
ap.add_argument("seconds", type=int)
ap.add_argument("--out", type=pathlib.Path, default=REPO / "work" / "lua-hist-client")
ap.add_argument("--jar", type=pathlib.Path, default=REPO / "work" / "lua-hist-sampler" / "lua-hist-sampler.jar")
ap.add_argument("--jcmd", type=pathlib.Path, default=HOME / "scoop" / "apps" / "temurin25-jdk" / "current" / "bin" / "jcmd.exe")
ap.add_argument("--console", type=pathlib.Path, default=HOME / "Zomboid" / "console.txt")
a = ap.parse_args()
if not 1 <= a.seconds <= 900:
    ap.error("每窗秒數要在 1..900（取樣器自己的上限）")
for f in (a.jar, a.jcmd, a.console):
    if not f.is_file():
        ap.error(f"找不到 {f}" + ("（先跑 tools/lua-hist-sampler/build.ps1）" if f == a.jar else ""))
if not psutil.pid_exists(a.pid):
    ap.error(f"PID {a.pid} 不存在")
out = a.out.resolve()
tsvs = [out / f"{a.tag}-{i}-lua.tsv" for i in range(1, a.windows + 1)]
if any(t.exists() for t in tsvs):
    ap.error("輸出檔已存在（取樣器只寫新檔），換一個檔名前綴")
out.mkdir(parents=True, exist_ok=True)
log = open(out / f"{a.tag}-chain.log", "a", encoding="utf-8")


def say(*parts):
    s = datetime.datetime.now().strftime("%H:%M:%S") + " " + " ".join(map(str, parts))
    print(s, flush=True)
    log.write(s + "\n")
    log.flush()


def snap():
    ps = []
    for p in psutil.process_iter(["pid", "name"]):
        if (p.info["name"] or "").lower() in ("projectzomboid64.exe", "java.exe"):
            try:
                p.cpu_percent(None)
                ps.append(p)
            except psutil.Error:
                pass
    psutil.cpu_percent(None)
    time.sleep(2)
    vm = psutil.virtual_memory()
    parts = [f"system={psutil.cpu_percent(None):.0f}%", f"ramAvail={vm.available / 2**30:.1f}G"]
    e2e = 0.0
    for p in ps:
        try:
            c, cl = p.cpu_percent(None), " ".join(p.cmdline())
        except psutil.Error:
            continue
        m = re.search(r"Zomboid_e2e\\([^\\]+)\\(\w+)", cl)
        if p.pid == a.pid:
            parts.append(f"user={c:.0f}%")
        elif m:
            e2e += c
            parts.append(f"{m.group(1)}/{m.group(2)}={c:.0f}%")
        else:
            parts.append(f"{p.pid}?={c:.0f}%")
    parts.insert(2, f"e2eTotal={e2e:.0f}%")
    return " ".join(parts)


def busy_since(offset):
    with open(a.console, "rb") as fh:
        fh.seek(offset)
        data = fh.read()
    return data.count(b"Server is too busy"), offset + len(data)


offset = os.path.getsize(a.console)
for i, tsv in enumerate(tsvs, 1):
    if not psutil.pid_exists(a.pid):
        say("client exited; stop")
        break
    n, offset = busy_since(offset)
    # 給 jcmd 的路徑一律用 /：寫成 \ 會被吃掉，檔案落到遊戲目錄、agent 回 return code: 100
    r = subprocess.run([str(a.jcmd), str(a.pid), "JVMTI.agent_load", a.jar.resolve().as_posix(),
                        f"{tsv.as_posix()}|{a.seconds}"], capture_output=True, text=True, timeout=60)
    res = r.stdout.strip().splitlines()[-1] if r.stdout.strip() else r.stderr.strip()
    say(f"window{i} start rc={r.returncode} {res} | tooBusySincePrev={n} |", snap())
    time.sleep(a.seconds + 2)
n, offset = busy_since(offset)
say(f"windows done | tooBusySincePrev={n} |", snap())
