#!/bin/bash
# Minidoracat client patches for macOS: finds Project Zomboid.app and runs the installer with the game's own Java.
# Usage (Terminal): bash <drag this file here> [menu|status|install|quick|uninstall] [--memory-mb N] [--lang EN] ...
# bash 3.2 (macOS default): no associative arrays, mapfile or ${x,,}.

DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALLER="$DIR/mdc-installer.jar"
STEAM="$HOME/Library/Application Support/Steam"

if [ ! -f "$DIR/mdc-i18n.sh" ] || [ ! -f "$DIR/mdc-lang.sh" ]; then
    echo "[X] mdc-i18n.sh or mdc-lang.sh is missing next to this file. Extract the whole zip again and keep the files together."
    exit 6
fi
. "$DIR/mdc-i18n.sh"
. "$DIR/mdc-lang.sh"
REQ=
PREV=
for A in "$@"; do
    if [ "$PREV" = --lang ]; then REQ="$A"; fi
    PREV="$A"
done
MDC_LANG="$(mdc_resolve_lang "$REQ")"

fail() {
    # $1 exit code, then a message key and its name/value pairs
    local code="$1"
    shift
    echo
    # 目錄文字用 \n 預先斷行；續行對齊 "[X] " 之後的文字
    mdc_t 'boot.error' detail "$(mdc_t "$@" | sed '2,$s/^/    /')"
    if [ -t 0 ] && [ -z "$HAS_ARGS" ]; then
        read -r -p "$(mdc_t 'nix.sh.press-close' key Return) " _
    fi
    exit "$code"
}

[ $# -gt 0 ] && HAS_ARGS=1

if [ ! -f "$INSTALLER" ]; then
    fail 6 'nix.sh.jar-missing' archive zip
fi

is_app() {
    [ -f "$1/Contents/Java/projectzomboid.jar" ] && [ -f "$1/Contents/Info.plist" ]
}

APP=""
FALLBACK_APP=""
try_app() {
    if [ -z "$APP" ] && is_app "$1"; then APP="$1"; fi
}
try_steam_lib() {
    local cand="$1/steamapps/common/ProjectZomboid/Project Zomboid.app"
    if [ -z "$APP" ] && is_app "$cand"; then
        if [ -f "$1/steamapps/appmanifest_108600.acf" ]; then
            APP="$cand"
        elif [ -z "$FALLBACK_APP" ]; then
            FALLBACK_APP="$cand"
        fi
    fi
}

if [ -n "$PZ_APP" ]; then
    try_app "$PZ_APP"
    try_app "$PZ_APP/Project Zomboid.app"
fi
if [ -z "$APP" ]; then
    try_steam_lib "$STEAM"
    VDF="$STEAM/steamapps/libraryfolders.vdf"
    if [ -z "$APP" ] && [ -f "$VDF" ]; then
        while IFS= read -r LIB; do
            [ -z "$LIB" ] && continue
            try_steam_lib "$LIB"
        done <<EOF
$(sed -n 's/^[[:space:]]*"path"[[:space:]]*"\(.*\)"[[:space:]]*$/\1/p' "$VDF" | sed 's/\\\\/\\/g')
EOF
    fi
    [ -z "$APP" ] && APP="$FALLBACK_APP"
fi

while [ -z "$APP" ]; do
    echo
    mdc_t 'nix.sh.mac-not-found'
    mdc_t 'nix.sh.env-hint' var PZ_APP
    # stdin 讀到底（非互動執行）時 read 失敗 → 結束代碼 3
    read -r INPUT || exit 3
    [ -z "$INPUT" ] && exit 3
    # 拖進來的路徑會把空白等字元加上反斜線，也可能帶引號與結尾空白
    INPUT="$(printf '%s' "$INPUT" | sed -e 's/[[:space:]]*$//' -e "s/^'\(.*\)'\$/\1/" -e 's/^"\(.*\)"$/\1/' -e 's/\\\(.\)/\1/g')"
    try_app "$INPUT"
    try_app "$INPUT/Project Zomboid.app"
    [ -z "$APP" ] && mdc_t 'nix.sh.mac-not-app' path "$INPUT"
done

JAVA=""
for ARCH in aarch64 x86_64; do
    CANDIDATE="$APP/Contents/PlugIns/jre-$ARCH/Contents/Home/bin/java"
    if [ -z "$JAVA" ] && [ -x "$CANDIDATE" ] && "$CANDIDATE" -version >/dev/null 2>&1; then
        JAVA="$CANDIDATE"
    fi
done
if [ -z "$JAVA" ]; then
    fail 3 'nix.sh.mac-no-java'
fi

RAM_GB=0
MEM="$(sysctl -n hw.memsize 2>/dev/null)"
[ -n "$MEM" ] && RAM_GB=$((MEM / 1073741824))

exec "$JAVA" -jar "$INSTALLER" --app "$APP" --package-dir "$DIR" --ram-gb "$RAM_GB" \
    --sys-lang "$(mdc_system_lang)" --lang-file "$(mdc_lang_file)" "$@"
