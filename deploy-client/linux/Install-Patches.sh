#!/bin/bash
# Minidoracat client patches for Linux: finds native Project Zomboid and runs the installer with the game's own Java.
# Usage: bash Install-Patches.sh [menu|status|install|quick|uninstall] [--memory-mb N] [--lang zh|en] ...

DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALLER="$DIR/mdc-installer.jar"

HAS_ARGS=
[ $# -gt 0 ] && HAS_ARGS=1

LOC="${LC_ALL:-${LC_MESSAGES:-${LANG:-}}}"
ZH=
case "$LOC" in zh*) ZH=1 ;; esac
case "${LANGUAGE:-}" in zh*) ZH=1 ;; esac
ENV_ZH="$ZH"
USER_LANG=
PREV=
ARGS=()
for A in "$@"; do
    if [ "$PREV" = --lang ]; then
        USER_LANG=1
        case "$A" in
            zh) ZH=1 ;;
            en) ZH= ;;
            # auto 用上面的環境規則定下來，Java 的 Locale 不看 LANGUAGE、會和這裡選的不同
            auto) ZH="$ENV_ZH"; if [ -n "$ENV_ZH" ]; then A=zh; else A=en; fi ;;
        esac
    fi
    ARGS+=("$A")
    PREV="$A"
done
set -- ${ARGS[@]+"${ARGS[@]}"}

say() {
    if [ -n "$ZH" ]; then
        printf '%s\n' "$1"
    else
        printf '%s\n' "$2"
    fi
}

fail() {
    # $1 exit code, $2 Chinese, $3 English
    echo
    say "[錯誤] $2" "[Error] $3"
    if [ -t 0 ] && [ -z "$HAS_ARGS" ]; then
        if [ -n "$ZH" ]; then
            read -r -p "按 Enter 關閉 " _
        else
            read -r -p "Press Enter to close " _
        fi
    fi
    exit "$1"
}

if [ "$(id -u 2>/dev/null)" = "0" ]; then
    fail 7 \
        "請不要使用 root 或 sudo 執行這個安裝器：檔案會變成 root 擁有，之後 Steam 會無法更新遊戲。請改用一般使用者帳號執行。" \
        "Do not run this installer as root or with sudo: the files would become owned by root and Steam would not be able to update the game later. Run it as your normal user instead."
fi

if [ ! -f "$INSTALLER" ]; then
    fail 6 \
        "這個檔案旁邊找不到 mdc-installer.jar。請把整個 tar.gz 重新解壓，檔案放在一起。" \
        "mdc-installer.jar is missing next to this file. Extract the whole tar.gz again and keep the files together."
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
    fail 3 \
        "找到的是 Windows 版（Proton）的 Project Zomboid（$PROTON_DIR），這個安裝器只支援 Linux 原生版。請在 Steam 對遊戲按右鍵 → 內容 → 相容性 → 取消勾選「強制使用特定 Steam Play 相容性工具」，等 Steam 下載 Linux 版後再執行一次。" \
        "Found the Windows (Proton) version of Project Zomboid ($PROTON_DIR). This installer only supports the native Linux build. In Steam, right-click the game -> Properties -> Compatibility -> uncheck \"Force the use of a specific Steam Play compatibility tool\", wait for Steam to download the Linux version, then run this again."
fi

while [ -z "$GAME_DIR" ]; do
    echo
    say \
        "找不到 Linux 原生版遊戲。請貼上 ProjectZomboid 資料夾路徑，再按 Enter；直接按 Enter 離開。" \
        "The native Linux game was not found. Paste the path to the ProjectZomboid folder and press Enter; press Enter alone to quit."
    say \
        "（也可以用 PZ_DIR 環境變數指定）" \
        "(or set PZ_DIR to its path)"
    # stdin 讀到底（非互動執行）時 read 失敗 → 結束代碼 3
    read -r INPUT || exit 3
    [ -z "$INPUT" ] && exit 3
    # 貼上的路徑可能帶有前後空白、引號或反斜線跳脫空白
    INPUT="$(printf '%s' "$INPUT" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e "s/^'\(.*\)'\$/\1/" -e 's/^"\(.*\)"$/\1/' -e 's/\\\(.\)/\1/g')"
    try_dir "$INPUT"
    if [ -z "$GAME_DIR" ] && [ -n "$PROTON_DIR" ]; then
        fail 3 \
            "找到的是 Windows 版（Proton）的 Project Zomboid（$PROTON_DIR），這個安裝器只支援 Linux 原生版。請在 Steam 對遊戲按右鍵 → 內容 → 相容性 → 取消勾選「強制使用特定 Steam Play 相容性工具」，等 Steam 下載 Linux 版後再執行一次。" \
            "Found the Windows (Proton) version of Project Zomboid ($PROTON_DIR). This installer only supports the native Linux build. In Steam, right-click the game -> Properties -> Compatibility -> uncheck \"Force the use of a specific Steam Play compatibility tool\", wait for Steam to download the Linux version, then run this again."
    fi
    if [ -z "$GAME_DIR" ]; then
        say \
            "這裡不是 Linux 原生版 Project Zomboid：$INPUT" \
            "Not a native Linux Project Zomboid folder: $INPUT"
    fi
done

JAVA="$GAME_DIR/jre64/bin/java"
if [ ! -x "$JAVA" ] || ! "$JAVA" -version >/dev/null 2>&1; then
    fail 3 \
        "遊戲裡找不到能執行的 Java（jre64/bin/java）。請用 Steam 驗證遊戲檔案的完整性後再試；還是不行（例如 NixOS），改照安裝說明的手動步驟：https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/client.md#linux" \
        "No working Java was found in the game (jre64/bin/java). Verify the game files with Steam and try again; if it still fails (for example on NixOS), follow the manual steps in the install guide: https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/client.en.md#linux"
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
# --lang is always passed below, so this does not change the installer's language.
case "$(locale charmap 2> /dev/null)" in
    UTF-8) ;;
    *) [ "$({ LC_ALL=C.UTF-8 locale charmap; } 2> /dev/null)" = UTF-8 ] && export LC_ALL=C.UTF-8 ;;
esac

if [ -n "$USER_LANG" ]; then
    exec "$JAVA" -jar "$INSTALLER" --game-dir "$GAME_DIR" --package-dir "$DIR" --ram-gb "$RAM_GB" "$@"
fi
if [ -n "$ZH" ]; then
    exec "$JAVA" -jar "$INSTALLER" --game-dir "$GAME_DIR" --package-dir "$DIR" --ram-gb "$RAM_GB" --lang zh "$@"
fi
exec "$JAVA" -jar "$INSTALLER" --game-dir "$GAME_DIR" --package-dir "$DIR" --ram-gb "$RAM_GB" --lang en "$@"
