#!/usr/bin/env python3
"""動物存檔快滿或存不進去時，發 Discord 卡片（排程每 10 分鐘跑一次）。

一格 cell 的動物寫進固定 10 MiB 的緩衝，超過就整格存不進去，重啟後退回舊檔。
同一個檔同一種問題一天只發一次。卡片玩家看得到，不寫檔名：檔名就是牧場位置；
檔名只印在 stdout（排程記錄）。
"""
import argparse
import datetime
import json
import os
from pathlib import Path
import re
import sys
import urllib.request

LIMIT = 8 * 1024 * 1024
FAILED = re.compile(rb"\[AnimalCellSave\] serialize failed.*?(apop_-?\d+_-?\d+\.bin)")
WEBHOOK = re.compile(r"^\s*DISCORD_WEBHOOK=[\"']?([^\"'\s]+)", re.M)


def find_problems(console, apop_dir):
    found = {f"size:{p.name}" for p in Path(apop_dir).glob("apop_*.bin") if p.stat().st_size >= LIMIT}
    with open(console, "rb") as fh:
        found |= {f"failed:{m[1].decode()}" for m in map(FAILED.search, fh) if m}
    return found


def card(problems):
    failed = any(p.startswith("failed:") for p in problems)
    zh = ("有牧場的動物多到存不進存檔，那一帶的動物在伺服器重啟後會退回先前的狀態。" if failed
          else "有牧場的動物太多，動物存檔快滿了；再增加下去，那一帶的動物會存不進去。")
    en = ("A ranch has too many animals to save. Animals around it will roll back after a restart." if failed
          else "A ranch has so many animals that its save file is almost full.")
    return {"embeds": [{
        "title": "動物存檔需要處理 / Animal save needs attention",
        "description": f"{zh}\n可以照常遊玩，管理員會處理。\n\n{en}\nYou can keep playing; an admin will handle it.",
        "color": 0xE67E22,
    }]}


def send(config, payload):
    url = WEBHOOK.search(Path(config).read_text("utf-8-sig"))[1]
    request = urllib.request.Request(url, json.dumps(payload).encode(), {
        "Content-Type": "application/json",
        "User-Agent": "DiscordBot (https://github.com/Minidoracat, 1.0)",
    })
    urllib.request.urlopen(request, timeout=15).close()


def main(argv=None, send=send, today=None):
    ap = argparse.ArgumentParser(description=__doc__)
    for name in ("console", "apop-dir", "webhook-config", "state"):
        ap.add_argument("--" + name, required=True)
    ap.add_argument("--dry-run", action="store_true", help="只印卡片，不送出也不寫 state")
    args = ap.parse_args(argv)
    today = today or datetime.date.today().isoformat()

    state = Path(args.state)
    sent = json.loads(state.read_text()) if state.exists() else {}
    new = sorted(p for p in find_problems(args.console, args.apop_dir) if sent.get(p) != today)
    if not new:
        return 0
    print("動物存檔問題：", ", ".join(new))
    if args.dry_run:
        print(json.dumps(card(new), ensure_ascii=False))
        return 0
    try:
        send(args.webhook_config, card(new))
    except Exception as exc:
        # 只印類別：urllib 的例外訊息可能帶完整網址，token 在網址裡
        print("發卡失敗，下次重試：", type(exc).__name__)
        return 1
    sent = {k: v for k, v in sent.items() if v == today} | dict.fromkeys(new, today)
    tmp = state.with_suffix(".tmp")
    tmp.write_text(json.dumps(sent))
    os.replace(tmp, state)
    return 0


if __name__ == "__main__":
    sys.exit(main())
