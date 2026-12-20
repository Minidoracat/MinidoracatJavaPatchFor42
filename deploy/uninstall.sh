#!/usr/bin/env bash
# uninstall.sh — 移除修補（42.22 起是 <serverfiles>/mdc-javapatch/ 的 agent jar）
#
# 整個目錄原子搬到 <serverfiles 的上一層>/patch-disabled-<UTC>-uninstall/（不刪檔）。下次開服啟動閘找不到
# agent，以原版啟動。執行中的 JVM 不受影響：agent jar 在開服時就由 JVM 開著，搬走後已開的檔案照常可讀，
# 沒有 loose class 時代「刪檔後冷路徑 NoClassDefFoundError」的問題，不必為此立刻重啟。
#
# MDC_RESULT_FILE=<檔>（manage-server.sh 用）：附加寫入「鍵<TAB>值」的 parked 與（最後寫的）code；沒設時輸出和以前相同。
# 有 flock 時鎖住 <serverfiles> 資料夾本身（唯讀開啟，不留鎖檔）和 install.sh 互斥，另一個還在跑就中止（code busy）。
set -euo pipefail
SF="${PZ_SERVERFILES:-/home/pzserver/serverfiles}"
DEST="$SF/mdc-javapatch"
result() { [ -z "${MDC_RESULT_FILE:-}" ] || printf '%s\t%s\n' "$1" "$2" 2>/dev/null >>"$MDC_RESULT_FILE" || true; }
if command -v flock >/dev/null 2>&1 && [ -d "$SF" ]; then
    exec 9<"$SF" || { echo "[中止] 無法開啟 $SF 上鎖" >&2; exit 1; }
    flock -n 9 || { result code busy; echo "[中止] 另一個安裝或停用正在進行（鎖在 $SF）——等它結束再試，沒有改動任何檔案" >&2; exit 1; }
fi
[ -d "$DEST" ] || { result code not-installed; echo "[中止] 找不到 $DEST（未安裝？）" >&2; exit 1; }

base="$(dirname "$SF")"
# rename(2) 只在同一個檔案系統內原子；不同就留在 serverfiles 底下
[ "$(stat -c %d "$base" 2>/dev/null)" = "$(stat -c %d "$SF")" ] || base="$SF"
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
park="$base/patch-disabled-$stamp-uninstall"
n=0
while [ -e "$park" ] || [ -L "$park" ]; do
    n=$((n + 1))
    park="$base/patch-disabled-$stamp-uninstall.$n"
done
mv -T "$DEST" "$park"
result parked "$park"
result code uninstalled
echo "已移除：$DEST → $park；下次開服恢復原版"
