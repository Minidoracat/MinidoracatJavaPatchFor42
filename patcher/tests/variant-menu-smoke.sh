#!/usr/bin/env bash
# 分析器變體資料夾附的服主選單（manage-server.sh）在暫存 serverfiles 上能用：
# 變體選單 [1] 首次安裝 → 正式包選單 [1] 換回正式包 → 變體選單 [1] 再換成變體 → [2] 停用。
# 只碰 mktemp 的暫存目錄；確認與「按 Enter 繼續」換成直接通過。
set -u
R="$(cd "$(dirname "$0")/../.." && pwd)"
PROD="$R/dist"
VAR="${MDC_DIST_DIR:-$R/dist-server-profiler}"
# 暫存目錄沒建成就停：否則後面的路徑會落到 /serverfiles、/out.txt
TMP="$(mktemp -d)" && [ -n "$TMP" ] && [ -d "$TMP" ] || { echo "FAIL variant-menu: mktemp -d 失敗" >&2; exit 1; }
trap 'rm -rf "$TMP"' EXIT
SF="$TMP/serverfiles"
mkdir -p "$SF/java" "$TMP/proc" && cp "$R/work/projectzomboid.jar" "$SF/java/" || { echo "FAIL variant-menu: 暫存 serverfiles 建不起來" >&2; exit 1; }
export PZ_SERVERFILES="$SF" XDG_CONFIG_HOME="$TMP/cfg" MDC_PROC_ROOT="$TMP/proc" MDC_CONSOLE_LOG="$TMP/console.log"
unset PFG_ROOT MDC_UPDATE MDC_EXPECT_OLD

fail() { echo "FAIL variant-menu: $*"; sed 's/^/    /' "$TMP/out.txt" 2>/dev/null; exit 1; }
menu() ( source "$1/manage-server.sh"; srv_load_lang EN; srv_confirm() { return 0; }; srv_pause() { :; }; srv_scan_menu() { srv_scan; srv_render_menu; }; "$2" ) >"$TMP/out.txt" 2>&1
installed_is() { cmp -s "$1/agent-manifest.txt" "$SF/mdc-javapatch/agent-manifest.txt"; }
parked_with() { local d n=0; for d in "$TMP"/patch-disabled-*; do cmp -s "$1/agent-manifest.txt" "$d/agent-manifest.txt" && n=$((n + 1)); done; echo "$n"; }

for f in manage-server.sh mdc-i18n-server.tsv install.sh uninstall.sh; do [ -s "$VAR/$f" ] || fail "$VAR 少了 $f"; done
ver="$(awk -F'\t' '$1 == "version" { print $2 }' "$VAR/agent-manifest.txt")"
case "$ver" in *+profiler | *+profiler-only) ;; *) fail "變體版本不是 <commit>+profiler 或 +profiler-only：'$ver'" ;; esac
menu "$VAR" srv_do_install; installed_is "$VAR" || fail "變體選單首次安裝後不是變體"
menu "$PROD" srv_do_install; installed_is "$PROD" || fail "正式包選單沒換回正式包"
menu "$VAR" srv_do_install; installed_is "$VAR" || fail "變體選單沒從正式包換成變體"
[ "$(parked_with "$VAR")" = 1 ] && [ "$(parked_with "$PROD")" = 1 ] || fail "兩次換包後 patch-disabled-* 不是各留一份變體與正式包"
# 從正式包資料夾看：主選單的磁碟狀態要顯示裝著的是變體版本（不是目前資料夾的版本）
menu "$PROD" srv_scan_menu; grep -qF "$ver" "$TMP/out.txt" || fail "主選單沒顯示裝著的變體版本"
menu "$VAR" srv_do_disable; [ ! -e "$SF/mdc-javapatch" ] || fail "變體選單停用後安裝目錄還在"
echo "variant-menu OK  變體資料夾的選單能首次安裝、和正式包互換（舊包各留一份）、主選單顯示裝著的變體版本、停用"
