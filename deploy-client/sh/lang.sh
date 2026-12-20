# Language detection for the Mac/Linux launchers and one-line installers (bash 3.2; defines functions only).
# Order: --lang > remembered language (written by the installer's [L] menu) > system language > EN.
# build-client.ps1 inserts this file at the LANG_SH marker line of install-online.sh and ships it as mdc-lang.sh.
# The same rules and i18n/installer/detect-cases.tsv apply to Manage-Patches.ps1 and deploy/manage-server.sh.

# 12-language code (or ZH = only known to be Chinese) for one system tag; prints nothing when it matches none.
mdc_lang_tag() {
    _mdc_g="$(printf '%s' "$1" | sed -e 's/[.@].*//' -e 'y/_ABCDEFGHIJKLMNOPQRSTUVWXYZ/-abcdefghijklmnopqrstuvwxyz/')"
    case "$_mdc_g" in
        zh-hant | zh-hant-* | zh-tw | zh-tw-* | zh-hk | zh-hk-* | zh-mo | zh-mo-*) echo CH ;;
        zh-hans | zh-hans-* | zh-cn | zh-cn-* | zh-sg | zh-sg-*) echo CN ;;
        zh | zh-*) echo ZH ;;
        en | en-*) echo EN ;;
        ja | ja-*) echo JP ;;
        ko | ko-*) echo KO ;;
        ru | ru-*) echo RU ;;
        es | es-*) echo ES ;;
        pt | pt-*) echo PTBR ;;
        tr | tr-*) echo TR ;;
        fr | fr-*) echo FR ;;
        pl | pl-*) echo PL ;;
        de | de-*) echo DE ;;
    esac
}

# First tag that matches; "only Chinese" asks the game's options.ini; nothing matches -> EN.
mdc_lang_pick() {
    _mdc_c=
    for _mdc_t in "$@"; do
        _mdc_c="$(mdc_lang_tag "$_mdc_t")"
        [ -n "$_mdc_c" ] && break
    done
    case "$_mdc_c" in
        '') echo EN ;;
        ZH)
            _mdc_o="$(sed -n 's/^language=//p' "$HOME/Zomboid/options.ini" 2> /dev/null | tr -d '\r ' | head -n 1)"
            case "$_mdc_o" in CN) echo CN ;; *) echo CH ;; esac
            ;;
        *) echo "$_mdc_c" ;;
    esac
}

mdc_system_lang() {
    # The tag lists are split unquoted on purpose; turn globbing off so "*" in LANGUAGE stays a word,
    # and put it back afterwards (this file is sourced into the one-line installer).
    _mdc_nf=
    case "$-" in *f*) ;; *) _mdc_nf=1; set -f ;; esac
    if [ "$(uname -s 2> /dev/null)" = Darwin ]; then
        # "(", "    \"zh-Hant-TW\",", ..., ")" -> one tag per word
        mdc_lang_pick $(defaults read -g AppleLanguages 2> /dev/null | tr -d '"(),\r')
    else
        _mdc_l="${LC_ALL:-${LC_MESSAGES:-${LANG:-}}}"
        # C / POSIX (with or without .charset or @modifier) or empty -> EN, LANGUAGE is not looked at
        case "${_mdc_l%%[.@]*}" in
            '' | C | POSIX) echo EN ;;
            *) mdc_lang_pick $(printf '%s' "${LANGUAGE:-}" | tr ':' ' ') "$_mdc_l" ;;
        esac
    fi
    [ -z "$_mdc_nf" ] || set +f
}

# Where the [L] menu remembers the language (one line, a 12-language code).
mdc_lang_file() {
    if [ "$(uname -s 2> /dev/null)" = Darwin ]; then
        echo "$HOME/Library/Application Support/MinidoracatPatches/lang"
    else
        echo "${XDG_CONFIG_HOME:-$HOME/.config}/minidoracat-patches/lang"
    fi
}

# A 12-language code (any case, old zh/en too) -> the code; anything else (auto, empty, junk) -> nothing.
mdc_lang_code() {
    _mdc_u="$(printf '%s' "$1" | tr 'abcdefghijklmnopqrstuvwxyz' 'ABCDEFGHIJKLMNOPQRSTUVWXYZ')"
    case "$_mdc_u" in
        CH | CN | EN | JP | KO | RU | ES | PTBR | TR | FR | PL | DE) echo "$_mdc_u" ;;
        ZH) echo CH ;;
    esac
}

# mdc_resolve_lang <value of --lang, or empty>: prints the language to use.
mdc_resolve_lang() {
    _mdc_r="$(mdc_lang_code "$1")"
    [ -n "$_mdc_r" ] || _mdc_r="$(mdc_lang_code "$(head -n 1 "$(mdc_lang_file)" 2> /dev/null | tr -d '\r ')")"
    [ -n "$_mdc_r" ] || _mdc_r="$(mdc_system_lang)"
    echo "$_mdc_r"
}
