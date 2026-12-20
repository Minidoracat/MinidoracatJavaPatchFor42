#!/bin/bash
# Minidoracat client patches for Linux, one-line installer: downloads this release's package, checks its SHA-256 and opens
# the installer's menu (install, remove, status, memory limit; [L] switches the language):
#   bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-linux.sh)"
# Words after the closing parenthesis go to the installer instead (status, uninstall --all, --lang en).
# build-client.ps1 fills in the @...@ values and replaces the I18N_SH marker line with mdc_t and the boot.* messages of
# i18n/installer/boot in all 12 languages; the tar.gz and this script come from the same build.
# Everything is inside main and only the last line calls it, so a download cut off halfway runs nothing.
main() {
# @I18N_SH@
    # bash -c "$(curl ...)" status puts the first word in $0 (also an option such as --lang)
    case "$0" in -* | menu | status | install | uninstall | quick) set -- "$0" "$@" ;; esac
    HAD_ARGS=
    if [ $# -eq 0 ]; then
        set -- menu
    else
        HAD_ARGS=1
    fi
    # same language as the installer: --lang > the language remembered by [L] > LC_ALL/LC_MESSAGES/LANG and LANGUAGE > EN
# @LANG_SH@
    REQ=
    PREV=
    for A in "$@"; do
        if [ "$PREV" = --lang ]; then REQ="$A"; fi
        PREV="$A"
    done
    MDC_LANG="$(mdc_resolve_lang "$REQ")"
    VERSION='@PACKAGE_VERSION@'
    ARCHIVE='@ZIP_NAME@'
    SHA='@ZIP_SHA256@'
    URL="https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/download/client-v$VERSION/$ARCHIVE"
    # fail <exit code> <message key> [name value]...
    fail() { _code="$1"; shift; echo; mdc_t 'boot.error' detail "$(mdc_t "$@")"; exit "$_code"; }
    echo "Minidoracat Client Patches $VERSION (Project Zomboid @GAME_VERSION@)"
    if [ "$(uname -s 2>/dev/null)" = "Darwin" ]; then
        fail 3 'boot.linux-is-mac' command '/bin/bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)"'
    fi
    T="$(mktemp -d)" || fail 6 'boot.tmpdir-failed'
    trap '[ -n "${T:-}" ] && rm -rf "$T"' EXIT
    mdc_t 'boot.downloading' file "$ARCHIVE"
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL -o "$T/$ARCHIVE" "$URL" || fail 6 'boot.download-failed'
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "$T/$ARCHIVE" "$URL" || fail 6 'boot.download-failed'
    else
        fail 6 'boot.linux-no-downloader'
    fi
    GOT=""
    if command -v sha256sum >/dev/null 2>&1; then
        GOT="$(sha256sum "$T/$ARCHIVE" 2>/dev/null | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
        GOT="$(shasum -a 256 "$T/$ARCHIVE" 2>/dev/null | awk '{print $1}')"
    fi
    [ -n "$GOT" ] || fail 6 'boot.linux-no-sha'
    [ "$GOT" = "$SHA" ] || fail 6 'boot.sha-mismatch' got "$GOT" want "$SHA"
    mkdir -p "$T/pkg" || fail 6 'boot.tmpdir-failed'
    tar -xzf - -C "$T/pkg" < "$T/$ARCHIVE" || fail 6 'boot.extract-failed'
    if [ ! -t 0 ] && [ -z "$HAD_ARGS" ]; then
        if ( : < /dev/tty ) 2>/dev/null; then
            exec < /dev/tty
        fi
    fi
    bash "$T/pkg/Install-Patches.sh" "$@"
    exit $?
}
main "$@"
