#!/bin/bash
# Minidoracat client patches for Linux: finds native Project Zomboid and runs the installer with the game's own Java.
# Usage: bash Install-Patches.sh [menu|status|install|quick|uninstall] [--memory-mb N] [--lang EN] ...

DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALLER="$DIR/mdc-installer.jar"

if [ ! -f "$DIR/mdc-i18n.sh" ] || [ ! -f "$DIR/mdc-lang.sh" ]; then
    echo "[X] mdc-i18n.sh or mdc-lang.sh is missing next to this file. Extract the whole tar.gz again and keep the files together."
    exit 6
fi
. "$DIR/mdc-i18n.sh"
. "$DIR/mdc-lang.sh"

HAS_ARGS=
[ $# -gt 0 ] && HAS_ARGS=1

REQ=
PREV=
for A in "$@"; do
    if [ "$PREV" = --lang ]; then REQ="$A"; fi
    PREV="$A"
done
# Java does not detect the language: it gets --sys-lang (this detection) and --lang-file and applies --lang > file > system
MDC_LANG="$(mdc_resolve_lang "$REQ")"
SYS_LANG="$(mdc_system_lang)"

fail() {
    # $1 exit code, then a message key and its name/value pairs
    local code="$1"
    shift
    echo
    # 目錄文字用 \n 預先斷行；續行對齊 "[X] " 之後的文字
    mdc_t 'boot.error' detail "$(mdc_t "$@" | sed '2,$s/^/    /')"
    if [ -t 0 ] && [ -z "$HAS_ARGS" ]; then
        read -r -p "$(mdc_t 'nix.sh.press-close' key Enter) " _
    fi
    exit "$code"
}

if [ "$(id -u 2>/dev/null)" = "0" ]; then
    fail 7 'nix.sh.root'
fi

if [ ! -f "$INSTALLER" ]; then
    fail 6 'nix.sh.jar-missing' archive tar.gz
fi

is_native() {
    [ -f "$1/projectzomboid.jar" ] && [ -f "$1/ProjectZomboid64.json" ] && [ -f "$1/ProjectZomboid64" ]
}

GAME_DIR=""
FALLBACK_GAME_DIR=""
PROTON_DIR=""

try_dir() {
    local d="$1"
    while [ "${d%/}" != "$d" ] && [ "$d" != "/" ]; do
        d="${d%/}"
    done
    [ -z "$d" ] && return
    if [ -z "$GAME_DIR" ]; then
        if is_native "$d"; then
            GAME_DIR="$d"
        elif is_native "$d/projectzomboid"; then
            GAME_DIR="$d/projectzomboid"
        elif [ -z "$PROTON_DIR" ] && [ -f "$d/ProjectZomboid64.exe" ]; then
            PROTON_DIR="$d"
        fi
    fi
}

try_steam_lib() {
    local lib="$1"
    while [ "${lib%/}" != "$lib" ] && [ "$lib" != "/" ]; do
        lib="${lib%/}"
    done
    [ -z "$lib" ] && return
    local cand=""
    local d="$lib/steamapps/common/ProjectZomboid"
    if is_native "$d"; then
        cand="$d"
    elif is_native "$d/projectzomboid"; then
        cand="$d/projectzomboid"
    elif [ -z "$PROTON_DIR" ] && [ -f "$d/ProjectZomboid64.exe" ]; then
        PROTON_DIR="$d"
    fi
    if [ -n "$cand" ] && [ -z "$GAME_DIR" ]; then
        if [ -f "$lib/steamapps/appmanifest_108600.acf" ]; then
            GAME_DIR="$cand"
        elif [ -z "$FALLBACK_GAME_DIR" ]; then
            FALLBACK_GAME_DIR="$cand"
        fi
    fi
}

if [ -n "${PZ_DIR:-}" ]; then
    try_dir "$PZ_DIR"
fi

if [ -z "$GAME_DIR" ]; then
    for STEAM_ROOT in \
        "$HOME/.local/share/Steam" \
        "$HOME/.steam/steam" \
        "$HOME/.steam/root" \
        "$HOME/.steam/debian-installation" \
        "$HOME/.var/app/com.valvesoftware.Steam/.local/share/Steam" \
        "$HOME/.var/app/com.valvesoftware.Steam/data/Steam" \
        "$HOME/snap/steam/common/.local/share/Steam"
    do
        [ -n "$GAME_DIR" ] && break
        try_steam_lib "$STEAM_ROOT"
        VDF="$STEAM_ROOT/steamapps/libraryfolders.vdf"
        if [ -z "$GAME_DIR" ] && [ -f "$VDF" ]; then
            # 一次還原 \" 與 \\；先存進變數再用 here-string，反斜線不會再被 here-document 處理一次
            LIBS="$(tr -d '\r' < "$VDF" | sed -n 's/^[[:space:]]*"path"[[:space:]]*"\(.*\)"[[:space:]]*$/\1/p' | sed 's/\\\(["\\]\)/\1/g')"
            while IFS= read -r LIB; do
                [ -z "$LIB" ] && continue
                try_steam_lib "$LIB"
            done <<< "$LIBS"
        fi
    done
    [ -z "$GAME_DIR" ] && GAME_DIR="$FALLBACK_GAME_DIR"
fi

if [ -z "$GAME_DIR" ] && [ -n "$PROTON_DIR" ]; then
    fail 3 'nix.sh.proton' dir "$PROTON_DIR"
fi

while [ -z "$GAME_DIR" ]; do
    echo
    mdc_t 'nix.sh.linux-not-found'
    mdc_t 'nix.sh.env-hint' var PZ_DIR
    # stdin 讀到底（非互動執行）時 read 失敗 → 結束代碼 3
    read -r INPUT || exit 3
    [ -z "$INPUT" ] && exit 3
    # 貼上的路徑可能帶有前後空白、引號或反斜線跳脫空白
    INPUT="$(printf '%s' "$INPUT" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e "s/^'\(.*\)'\$/\1/" -e 's/^"\(.*\)"$/\1/' -e 's/\\\(.\)/\1/g')"
    try_dir "$INPUT"
    if [ -z "$GAME_DIR" ] && [ -n "$PROTON_DIR" ]; then
        fail 3 'nix.sh.proton' dir "$PROTON_DIR"
    fi
    if [ -z "$GAME_DIR" ]; then
        mdc_t 'nix.sh.linux-not-native' path "$INPUT"
    fi
done

JAVA="$GAME_DIR/jre64/bin/java"
if [ ! -x "$JAVA" ] || ! "$JAVA" -version >/dev/null 2>&1; then
    case "$MDC_LANG" in
        CH | CN) GUIDE=client.md ;;
        *) GUIDE=client.en.md ;;
    esac
    fail 3 'nix.sh.linux-no-java' url "https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/$GUIDE#linux"
fi

# shortcut: round /proc/meminfo MemTotal (KiB) up to GiB so reserved RAM does not drop just below a recommendation tier; a machine with large iGPU carve-out may still land below its nominal stick size.
RAM_GB=0
if [ -r /proc/meminfo ]; then
    MEM_KB="$(awk '/^MemTotal:/ { print $2; exit }' /proc/meminfo 2>/dev/null)"
    case "$MEM_KB" in
        '' | *[!0-9]*) ;;
        *) [ "$MEM_KB" -gt 0 ] && RAM_GB=$(( (MEM_KB + 1048575) / 1048576 )) ;;
    esac
fi

# Java converts file-name arguments with the locale's charset: under C/POSIX a non-ASCII game path throws InvalidPathException.
# Only switch when C.UTF-8 exists (older systems lack it; a broken LC_ALL would be worse than the current charset).
# SYS_LANG was read above, so this does not change the installer's language.
case "$(locale charmap 2> /dev/null)" in
    UTF-8) ;;
    *) [ "$({ LC_ALL=C.UTF-8 locale charmap; } 2> /dev/null)" = UTF-8 ] && export LC_ALL=C.UTF-8 ;;
esac

exec "$JAVA" -jar "$INSTALLER" --game-dir "$GAME_DIR" --package-dir "$DIR" --ram-gb "$RAM_GB" \
    --sys-lang "$SYS_LANG" --lang-file "$(mdc_lang_file)" "$@"
