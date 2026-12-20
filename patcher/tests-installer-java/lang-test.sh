#!/bin/bash
# deploy-client/sh/lang.sh 對 i18n/installer/detect-cases.tsv 每一列（tag／list／env），外加記住檔與 --lang 的優先序。
# 用法：bash patcher/tests-installer-java/lang-test.sh <工作資料夾>
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd -P)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd -P)"
W="$1/lang-test"
rm -rf "$W"
mkdir -p "$W"
W="$(cd "$W" && pwd -P)"
. "$REPO_ROOT/deploy-client/sh/lang.sh"
FAILS=0
N=0
fail() { echo "FAIL: $*"; FAILS=$((FAILS + 1)); }

# 假 uname／defaults：list 列走 macOS 分支（AppleLanguages 的輸出格式），其他走 Linux 分支
FB="$W/fakebin"
mkdir -p "$FB"
printf '%s\n' '#!/bin/bash' 'echo "${FAKE_UNAME:-Linux}"' > "$FB/uname"
printf '%s\n' '#!/bin/bash' 'set -f' '[ "$*" = "read -g AppleLanguages" ] && [ -n "$FAKE_LANGS" ] || exit 1' \
    'echo "("; for l in $FAKE_LANGS; do printf "    \"%s\",\r\n" "$l"; done; echo ")"' > "$FB/defaults"
chmod +x "$FB/uname" "$FB/defaults"
PATH="$FB:$PATH"

home_with() { # $1: options.ini 的 language=（- 表示沒有檔）→ 印出 HOME
    local h="$W/home-$N"
    mkdir -p "$h"
    if [ "$1" != - ]; then
        mkdir -p "$h/Zomboid"
        printf 'version=1\r\nlanguage=%s\r\n' "$1" > "$h/Zomboid/options.ini"
    fi
    echo "$h"
}

TAB="$(printf '\t')"
while IFS="$TAB" read -r KIND INPUT OPTS WANT; do
    case "$KIND" in '' | '#'*) continue ;; esac
    N=$((N + 1))
    H="$(home_with "$OPTS")"
    case "$KIND" in
        tag)
            GOT="$(HOME="$H" mdc_lang_tag "$INPUT")"
            [ -n "$GOT" ] || GOT=-
            ;;
        list)
            GOT="$(HOME="$H" FAKE_UNAME=Darwin FAKE_LANGS="$(printf '%s' "$INPUT" | tr ',' ' ')" mdc_system_lang)"
            ;;
        env)
            GOT="$(
                unset LC_ALL LC_MESSAGES LANG LANGUAGE
                OLDIFS="$IFS"; IFS=';'; set -- $INPUT; IFS="$OLDIFS"
                for KV in "$@"; do export "$KV"; done
                HOME="$H" mdc_system_lang
            )"
            ;;
        *) fail "unknown kind $KIND"; continue ;;
    esac
    [ "$GOT" = "$WANT" ] || fail "$KIND '$INPUT' (options $OPTS): got $GOT, want $WANT"
done < "$REPO_ROOT/i18n/installer/detect-cases.tsv"
[ "$N" -gt 40 ] || fail "only $N rows read from detect-cases.tsv"

# 優先序：--lang（12 語不分大小寫、舊 zh/en）＞ 記住檔 ＞ 系統；auto 與無效值當沒指定
resolve() { # $1 --lang 值、$2 記住檔內容（- 表示沒有檔）、$3 期望
    local h="$W/home-r$N"
    N=$((N + 1))
    mkdir -p "$h"
    if [ "$2" != - ]; then
        mkdir -p "$h/cfg/minidoracat-patches"
        printf '%s\n' "$2" > "$h/cfg/minidoracat-patches/lang"
    fi
    local got
    got="$(HOME="$h" XDG_CONFIG_HOME="$h/cfg" LC_ALL='' LC_MESSAGES='' LANGUAGE='' LANG=ja_JP.UTF-8 mdc_resolve_lang "$1")"
    [ "$got" = "$3" ] || fail "resolve --lang '$1' file '$2': got $got, want $3"
}
resolve '' - JP
resolve auto - JP
resolve '' FR FR
resolve '' 'ko' KO
resolve '' 'junk' JP
resolve ptbr FR PTBR
resolve zh FR CH
resolve en - EN
resolve auto DE DE
resolve xx DE DE
[ "$(HOME=/h FAKE_UNAME=Darwin mdc_lang_file)" = "/h/Library/Application Support/MinidoracatPatches/lang" ] || fail "macOS lang file path"
[ "$(HOME=/h XDG_CONFIG_HOME='' mdc_lang_file)" = "/h/.config/minidoracat-patches/lang" ] || fail "Linux lang file path"

# "*" 在 LANGUAGE 或 AppleLanguages 裡不得展開成目前資料夾的檔名（這裡放一個叫 fr 的檔）；跑完 globbing 狀態照舊
mkdir -p "$W/globdir"
: > "$W/globdir/fr"
GOT="$(cd "$W/globdir" && unset LC_ALL LC_MESSAGES && LANGUAGE='*' LANG=ja_JP.UTF-8 HOME="$W/globdir" mdc_system_lang)"
[ "$GOT" = JP ] || fail "LANGUAGE='*' expanded as a glob: got $GOT, want JP"
GOT="$(cd "$W/globdir" && HOME="$W/globdir" FAKE_UNAME=Darwin FAKE_LANGS='* ko' mdc_system_lang)"
[ "$GOT" = KO ] || fail "AppleLanguages '*' expanded as a glob: got $GOT, want KO"
N=$((N + 2))
set +f
mdc_system_lang > /dev/null
case "$-" in *f*) fail "mdc_system_lang left globbing off" ;; esac
set -f
mdc_system_lang > /dev/null
case "$-" in *f*) ;; *) fail "mdc_system_lang turned globbing back on" ;; esac
set +f

if [ "$FAILS" -ne 0 ]; then
    echo "lang-test: $FAILS failure(s)"
    exit 1
fi
echo "lang-test OK ($N cases)"
