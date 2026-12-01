#!/bin/bash
# Minidoracat client patches for Linux, one-line installer: downloads this release's package, checks its SHA-256 and opens
# the installer's menu (install, remove, status, memory limit; [L] switches the language):
#   bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-linux.sh)"
# Words after the closing parenthesis go to the installer instead (status, uninstall --all, --lang en).
# build-client.ps1 fills in the @...@ values; the tar.gz and this script come from the same build.
# Everything is inside main and only the last line calls it, so a download cut off halfway runs nothing.
main() {
    # bash -c "$(curl ...)" status puts the first word in $0 (also an option such as --lang)
    case "$0" in -* | menu | status | install | uninstall | quick) set -- "$0" "$@" ;; esac
    HAD_ARGS=
    if [ $# -eq 0 ]; then
        set -- menu
    else
        HAD_ARGS=1
    fi
    LOC="${LC_ALL:-${LC_MESSAGES:-${LANG:-}}}"
    ZH=
    case "$LOC" in zh*) ZH=1 ;; esac
    case "${LANGUAGE:-}" in zh*) ZH=1 ;; esac
    PREV=
    for A in "$@"; do
        if [ "$PREV" = --lang ]; then
            case "$A" in
                zh) ZH=1 ;;
                en) ZH= ;;
            esac
        fi
        PREV="$A"
    done
    say() { if [ -n "$ZH" ]; then printf '%s\n' "$1"; else printf '%s\n' "$2"; fi; }
    VERSION='@PACKAGE_VERSION@'
    ARCHIVE='@ZIP_NAME@'
    SHA='@ZIP_SHA256@'
    URL="https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/download/client-v$VERSION/$ARCHIVE"
    fail() { echo; say "[錯誤] $1" "[Error] $2"; exit "${3:-6}"; }
    echo "Minidoracat Client Patches $VERSION (Project Zomboid @GAME_VERSION@)"
    if [ "$(uname -s 2>/dev/null)" = "Darwin" ]; then
        fail \
            "這裡是 macOS，請改用 macOS 的一行指令（install-mac.sh）：/bin/bash -c \"\$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)\"" \
            "This is macOS. Use the macOS one-line command (install-mac.sh) instead: /bin/bash -c \"\$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)\"" \
            3
    fi
    T="$(mktemp -d)" || fail "無法建立暫存資料夾。" "Cannot create a temporary folder."
    trap '[ -n "${T:-}" ] && rm -rf "$T"' EXIT
    say "下載中：$ARCHIVE" "Downloading $ARCHIVE"
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL -o "$T/$ARCHIVE" "$URL" || fail \
            "下載失敗，請檢查網路後再貼一次指令。" \
            "Download failed. Check your connection and paste the command again."
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "$T/$ARCHIVE" "$URL" || fail \
            "下載失敗，請檢查網路後再貼一次指令。" \
            "Download failed. Check your connection and paste the command again."
    else
        fail \
            "這台電腦沒有 curl 或 wget，無法下載。請改用發布頁的 tar.gz 安裝。" \
            "Neither curl nor wget is installed, so the package cannot be downloaded. Use the tar.gz from the release page instead."
    fi
    GOT=""
    if command -v sha256sum >/dev/null 2>&1; then
        GOT="$(sha256sum "$T/$ARCHIVE" 2>/dev/null | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
        GOT="$(shasum -a 256 "$T/$ARCHIVE" 2>/dev/null | awk '{print $1}')"
    fi
    [ -n "$GOT" ] || fail \
        "這台電腦沒有 sha256sum 或 shasum，無法檢查下載的檔案。請改用發布頁的 tar.gz 安裝。" \
        "Neither sha256sum nor shasum is installed, so the download cannot be checked. Use the tar.gz from the release page instead."
    [ "$GOT" = "$SHA" ] || fail \
        "下載的檔案不完整或和這一版不符（SHA-256 $GOT，應為 $SHA）。過幾分鐘再試一次。" \
        "The download is incomplete or does not belong to this release (SHA-256 $GOT, expected $SHA). Try again in a few minutes."
    mkdir -p "$T/pkg" || fail "無法建立暫存資料夾。" "Cannot create a temporary folder."
    tar -xzf - -C "$T/pkg" < "$T/$ARCHIVE" || fail "解壓失敗。" "Cannot extract the package."
    if [ ! -t 0 ] && [ -z "$HAD_ARGS" ]; then
        if ( : < /dev/tty ) 2>/dev/null; then
            exec < /dev/tty
        fi
    fi
    bash "$T/pkg/Install-Patches.sh" "$@"
    exit $?
}
main "$@"
