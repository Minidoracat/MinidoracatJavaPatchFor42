#!/bin/bash
# Minidoracat client patches for macOS, one-line installer: downloads this release's package, checks its SHA-256 and opens
# the installer's menu (install, remove, status, memory limit; [L] switches the language):
#   /bin/bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)"
# Words after the closing parenthesis go to the installer instead (status, uninstall --all, --lang en).
# build-client.ps1 fills in the @...@ values and replaces the I18N_SH marker line with mdc_t and the boot.* messages of
# i18n/installer/boot in all 12 languages; the zip and this script come from the same build.
# Everything is inside main and only the last line calls it, so a download cut off halfway runs nothing.
main() {
# @I18N_SH@
    # /bin/bash -c "$(curl ...)" status puts the first word in $0 (also an option such as --lang)
    case "$0" in -* | menu | status | install | uninstall | quick) set -- "$0" "$@" ;; esac
    HAD_ARGS=
    if [ $# -eq 0 ]; then
        set -- menu
    else
        HAD_ARGS=1
    fi
    # same language as the installer: --lang > the language remembered by [L] > macOS preferred languages > EN
# @LANG_SH@
    REQ=
    PREV=
    for A in "$@"; do
        if [ "$PREV" = --lang ]; then REQ="$A"; fi
        PREV="$A"
    done
    MDC_LANG="$(mdc_resolve_lang "$REQ")"
    VERSION='@PACKAGE_VERSION@'
    ZIP='@ZIP_NAME@'
    SHA='@ZIP_SHA256@'
    URL="https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/download/client-v$VERSION/$ZIP"
    fail() { echo; mdc_t 'boot.error' detail "$(mdc_t "$@")"; exit 6; }
    echo "Minidoracat Client Patches $VERSION (Project Zomboid @GAME_VERSION@)"
    T="$(mktemp -d)" || fail 'boot.tmpdir-failed'
    trap 'rm -rf "$T"' EXIT
    mdc_t 'boot.downloading' file "$ZIP"
    curl -fsSL -o "$T/$ZIP" "$URL" || fail 'boot.download-failed'
    if command -v shasum > /dev/null 2>&1; then GOT="$(shasum -a 256 "$T/$ZIP" | awk '{print $1}')"
    else GOT="$(sha256sum "$T/$ZIP" 2> /dev/null | awk '{print $1}')"; fi
    [ -n "$GOT" ] || fail 'boot.mac-no-sha'
    [ "$GOT" = "$SHA" ] || fail 'boot.sha-mismatch' got "$GOT" want "$SHA"
    unzip -q "$T/$ZIP" -d "$T/pkg" || fail 'boot.extract-failed'
    if [ ! -t 0 ] && [ -z "$HAD_ARGS" ]; then
        if ( : < /dev/tty ) 2>/dev/null; then
            exec < /dev/tty
        fi
    fi
    bash "$T/pkg/Install-Patches.command" "$@"
    exit $?
}
main "$@"
