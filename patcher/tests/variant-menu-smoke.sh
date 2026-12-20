#!/usr/bin/env bash
# 分析器變體資料夾附的服主選單（manage-server.sh）在暫存 serverfiles 上能用：
# 變體選單 [1] 首次安裝 → 正式包選單 [1] 換回正式包 → 變體選單 [1] 再換成變體 → [2] 停用。
# 只碰 mktemp 的暫存目錄；確認與「按 Enter 繼續」換成直接通過。
set -u
R="$(cd "$(dirname "$0")/../.." && pwd)"
PROD="$R/dist"
VAR="${MDC_DIST_DIR:-$R/dist-server-profiler}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
SF="$TMP/serverfiles"
mkdir -p "$SF/java" "$TMP/proc"
cp "$R/work/projectzomboid.jar" "$SF/java/"
export PZ_SERVERFILES="$SF" XDG_CONFIG_HOME="$TMP/cfg" MDC_PROC_ROOT="$TMP/proc" MDC_CONSOLE_LOG="$TMP/console.log"
unset PFG_ROOT MDC_UPDATE MDC_EXPECT_OLD

fail() { echo "FAIL variant-menu: $*"; sed 's/^/    /' "$TMP/out.txt" 2>/dev/null; exit 1; }
menu() ( source "$1/manage-server.sh"; srv_load_lang EN; srv_confirm() { return 0; }; srv_pause() { :; }; srv_scan_menu() { srv_scan; srv_render_menu; }; "$2" ) >"$TMP/out.txt" 2>&1
installed_is() { cmp -s "$1/agent-manifest.txt" "$SF/mdc-javapatch/agent-manifest.txt"; }

for f in manage-server.sh mdc-i18n-server.tsv install.sh uninstall.sh; do [ -s "$VAR/$f" ] || fail "$VAR 少了 $f"; done
menu "$VAR" srv_do_install; installed_is "$VAR" || fail "變體選單首次安裝後不是變體"
menu "$PROD" srv_do_install; installed_is "$PROD" || fail "正式包選單沒換回正式包"
menu "$VAR" srv_do_install; installed_is "$VAR" || fail "變體選單沒從正式包換成變體"
ls -d "$TMP"/patch-disabled-* >/dev/null 2>&1 || fail "換包時舊包沒搬到 patch-disabled-*"
menu "$VAR" srv_scan_menu; grep -qF "$(awk -F'\t' '$1 == "version" { print $2 }' "$VAR/agent-manifest.txt")" "$TMP/out.txt" || fail "主選單沒顯示裝著的變體版本"
menu "$VAR" srv_do_disable; [ ! -e "$SF/mdc-javapatch" ] || fail "變體選單停用後安裝目錄還在"
echo "variant-menu OK  變體資料夾的選單能首次安裝、和正式包互換、主選單顯示變體版本、停用"
