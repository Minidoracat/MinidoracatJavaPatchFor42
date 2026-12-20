#!/bin/bash
# Install-Patches.command 在假的 HOME、Steam 資料庫與 .app 上跑（路徑含空白、括號、中文）：
# 找遊戲的順序（PZ_APP → Steam 預設 → libraryfolders.vdf → 拖進視窗）、Java 選擇（aarch64 跑不動就換 x86_64）、
# 交給安裝器的參數，以及缺檔、找不到遊戲、找不到 Java 的結束代碼。假 java 只記下收到的參數。
# 給了第 3、4 個參數時，再測一行指令的 install-mac.sh（假 curl 交出那個 zip）：網址、SHA 檢查、參數、暫存清理、半份腳本。
# 用法：bash command-test.sh <pkg-mac 資料夾> <工作資料夾> [install-mac.sh <macOS zip>]
set -u
PKG="$1"
W="$2"
BOOT="${3:-}"
ZIPF="${4:-}"
rm -rf "$W"
mkdir -p "$W"
W="$(cd "$W" && pwd)" # 從 pwsh 呼叫時是 D:\...，反斜線會被當成拖曳路徑的跳脫字元
P="$W/下載 (zip)/pkg"
mkdir -p "$P"
cp "$PKG"/* "$P/"
P="$(cd "$P" && pwd)" # 啟動腳本用 pwd 算自己的資料夾（Git Bash 下是 /d/... 形式）
ARGS_OUT="$W/args.txt"
export ARGS_OUT
FAILS=0

fail() { echo "FAIL: $*"; FAILS=$((FAILS + 1)); }

# 假 uname（Darwin）與 defaults：只回答 read -g AppleLanguages；FAKE_LANGS 以空白分隔、照偏好順序（空白＝讀不到）
FB="$W/fakebin"
mkdir -p "$FB"
printf '%s\n' '#!/bin/bash' 'echo Darwin' > "$FB/uname"
printf '%s\n' '#!/bin/bash' '[ "$*" = "read -g AppleLanguages" ] && [ -n "$FAKE_LANGS" ] || exit 1' \
    'echo "("; for l in $FAKE_LANGS; do echo "    \"$l\","; done; echo ")"' > "$FB/defaults"
chmod +x "$FB/uname" "$FB/defaults"
export FAKE_LANGS=

make_app() { # $1 .app 路徑、$2 aarch64 能不能跑
    mkdir -p "$1/Contents/Java" "$1/Contents/PlugIns/jre-aarch64/Contents/Home/bin" "$1/Contents/PlugIns/jre-x86_64/Contents/Home/bin"
    : > "$1/Contents/Java/projectzomboid.jar"
    : > "$1/Contents/Info.plist"
    for ARCH in aarch64 x86_64; do
        J="$1/Contents/PlugIns/jre-$ARCH/Contents/Home/bin/java"
        if [ "$ARCH" = aarch64 ] && [ "$2" = no ]; then
            printf '#!/bin/bash\nexit 1\n' > "$J"
        else
            printf '#!/bin/bash\n[ "$1" = -version ] && exit 0\nprintf "%%s\\n" "$0" "$@" > "$ARGS_OUT"\nexit ${FAKE_JAVA_EXIT:-0}\n' > "$J"
        fi
        chmod +x "$J"
    done
}

run() { # $1 期望的結束代碼，其餘是 HOME 與參數；stdin 由呼叫端給
    local want="$1" home="$2"
    shift 2
    rm -f "$ARGS_OUT"
    HOME="$home" PATH="$FB:$PATH" bash "$P/Install-Patches.command" "$@" > "$W/out.txt" 2>&1
    local got=$?
    [ "$got" = "$want" ] || { fail "exit $got != $want for $*"; cat "$W/out.txt"; }
}

expect_args() { # 期望交給 java 的參數（逐行）
    [ -f "$ARGS_OUT" ] || { fail "java not called"; return; }
    printf '%s\n' "$@" > "$W/want.txt"
    # --ram-gb 後面固定接 --sys-lang <代碼> --lang-file <路徑>：拿出來給 expect_sys，其餘照原樣比
    tail -n +2 "$ARGS_OUT" > "$W/got.raw"
    SYS_GOT="$(sed -n '10p' "$W/got.raw")"
    LANG_FILE_GOT="$(sed -n '12p' "$W/got.raw")"
    [ "$(sed -n '9p;11p' "$W/got.raw" | tr '\n' ' ')" = "--sys-lang --lang-file " ] || fail "--sys-lang/--lang-file missing after --ram-gb"
    sed '9,12d' "$W/got.raw" > "$W/got.txt"
    cmp -s "$W/got.txt" "$W/want.txt" || { fail "java args differ"; diff "$W/got.txt" "$W/want.txt"; }
}

# 1) 遊戲在 libraryfolders.vdf 列的第二個資料庫；aarch64 的 java 跑不動 → 用 x86_64
H="$W/home 家"
LIB="$W/Steam Lib (外接)"
APP="$LIB/steamapps/common/ProjectZomboid/Project Zomboid.app"
make_app "$APP" no
mkdir -p "$H/Library/Application Support/Steam/steamapps"
printf '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n\t"1"\n\t{\n\t\t"path"\t\t"%s"\n\t\t"label"\t\t""\n\t}\n}\n' \
    "$W/nowhere" "$LIB" > "$H/Library/Application Support/Steam/steamapps/libraryfolders.vdf"
run 0 "$H" status --lang en < /dev/null
RAM="$(sed -n '9p' "$ARGS_OUT")"
expect_args -jar "$P/mdc-installer.jar" --app "$APP" --package-dir "$P" --ram-gb "$RAM" status --lang en
case "$RAM" in '' | *[!0-9]*) fail "ram-gb not a number: $RAM" ;; esac
grep -q 'jre-x86_64' "$ARGS_OUT" || fail "x86_64 java not chosen"
[ "$SYS_GOT" = EN ] || fail "no preferred language should pass --sys-lang EN, got $SYS_GOT"
[ "$LANG_FILE_GOT" = "$H/Library/Application Support/MinidoracatPatches/lang" ] || fail "lang file path: $LANG_FILE_GOT"
FAKE_LANGS='it-IT ja-JP en-US' run 0 "$H" status < /dev/null
expect_args -jar "$P/mdc-installer.jar" --app "$APP" --package-dir "$P" --ram-gb "$RAM" status
[ "$SYS_GOT" = JP ] || fail "first matching preferred language should pass --sys-lang JP, got $SYS_GOT"

# 2) PZ_APP（遊戲資料夾）優先於 Steam；aarch64 可用時先用它
OTHER="$W/other place/ProjectZomboid"
make_app "$OTHER/Project Zomboid.app" yes
PZ_APP="$OTHER" run 0 "$H" < /dev/null
expect_args -jar "$P/mdc-installer.jar" --app "$OTHER/Project Zomboid.app" --package-dir "$P" --ram-gb "$RAM"
grep -q 'jre-aarch64' "$ARGS_OUT" || fail "aarch64 java not chosen"

# 3) 找不到遊戲：拖進視窗（Terminal 會加反斜線與結尾空白）；空輸入或讀到底 → 3
EMPTY="$W/empty home"
mkdir -p "$EMPTY"
ESCAPED="$(printf '%s' "$OTHER/Project Zomboid.app" | sed 's/[ ()]/\\&/g') "
printf 'not/a/game\n%s\n' "$ESCAPED" | run 0 "$EMPTY" install
expect_args -jar "$P/mdc-installer.jar" --app "$OTHER/Project Zomboid.app" --package-dir "$P" --ram-gb "$RAM" install
grep -q 'Not Project Zomboid.app: not/a/game' "$W/out.txt" || fail "bad drag input not reported"
printf "'%s'\n" "$OTHER" | run 0 "$EMPTY"
expect_args -jar "$P/mdc-installer.jar" --app "$OTHER/Project Zomboid.app" --package-dir "$P" --ram-gb "$RAM"
printf '\n' | run 3 "$EMPTY"
run 3 "$EMPTY" < /dev/null

# 4) 遊戲裡沒有能跑的 Java → 3
BROKEN="$W/broken/Project Zomboid.app"
make_app "$BROKEN" no
printf '#!/bin/bash\nexit 1\n' > "$BROKEN/Contents/PlugIns/jre-x86_64/Contents/Home/bin/java"
PZ_APP="$BROKEN" run 3 "$H" status < /dev/null
grep -q 'No working Java' "$W/out.txt" || fail "no-java message should follow the English system"
# 記住的語言（[L] 寫的檔）決定啟動腳本自己的訊息；--lang 又比它優先
mkdir -p "$H/Library/Application Support/MinidoracatPatches"
echo CH > "$H/Library/Application Support/MinidoracatPatches/lang"
PZ_APP="$BROKEN" run 3 "$H" status < /dev/null
grep -q '遊戲裡找不到能執行的 Java' "$W/out.txt" || fail "remembered CH should switch the launcher's messages"
PZ_APP="$BROKEN" run 3 "$H" status --lang en < /dev/null
grep -q 'No working Java' "$W/out.txt" && ! grep -q '遊戲裡' "$W/out.txt" || fail "--lang en should win over the remembered language"
rm "$H/Library/Application Support/MinidoracatPatches/lang"

# 5) 安裝器 jar 不在旁邊 → 6
rm "$P/mdc-installer.jar"
run 6 "$H" status < /dev/null

# 6) 一行指令（install-mac.sh）：假 curl 交出建置出來的 zip
if [ -n "$BOOT" ]; then
    CURL_OUT="$W/curl-args.txt"
    export CURL_OUT FAKE_ZIP="$ZIPF"
    printf '%s\n' '#!/bin/bash' 'printf "%s\n" "$@" > "$CURL_OUT"' 'o=""; prev=""' \
        'for a in "$@"; do [ "$prev" = -o ] && o="$a"; prev="$a"; done' \
        'case "${FAKE_CURL:-ok}" in' \
        '  fail) echo "curl: (22) The requested URL returned error: 404" >&2; exit 22 ;;' \
        '  trunc) head -c 1000 "$FAKE_ZIP" > "$o" ;;' \
        '  *) cp "$FAKE_ZIP" "$o" ;;' 'esac' > "$FB/curl"
    chmod +x "$FB/curl"
    ZIPNAME="$(basename "$ZIPF")"
    VER="$(printf '%s' "$ZIPNAME" | sed -n 's/^MinidoracatClientPatches-[^-]*-\(.*\)-macOS\.zip$/\1/p')"
    URL="https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/download/client-v$VER/$ZIPNAME"
    boot() { # $1 期望的結束代碼（any＝不檢查），其餘交給 bash；FAKE_CURL／FAKE_JAVA_EXIT 由呼叫端設
        local want="$1"
        shift
        rm -f "$ARGS_OUT" "$CURL_OUT"
        HOME="$H" PZ_APP="$OTHER" PATH="$FB:$PATH" bash "$@" > "$W/out.txt" 2>&1 < /dev/null
        local got=$?
        [ "$want" = any ] || [ "$got" = "$want" ] || { fail "bootstrap exit $got != $want for $*"; cat "$W/out.txt"; }
    }
    last_args() { tail -n +14 "$ARGS_OUT" | tr '\n' ' '; } # 跳過 --sys-lang／--lang-file 兩對
    boot 0 -c "$(cat "$BOOT")"
    grep -qx -- "$URL" "$CURL_OUT" || fail "bootstrap URL is not $URL"
    [ "$(last_args)" = "menu " ] || fail "no args should open the menu, got: $(last_args)"
    PKGDIR="$(sed -n '/^--package-dir$/{n;p;}' "$ARGS_OUT")"
    [ -n "$PKGDIR" ] && [ ! -e "$PKGDIR" ] || fail "temporary package folder left behind: $PKGDIR"
    grep -q "^Downloading $ZIPNAME" "$W/out.txt" && ! grep -q '下載中' "$W/out.txt" || fail "no preferred language should print English only"
    FAKE_LANGS=zh-Hant-TW boot 0 -c "$(cat "$BOOT")"
    grep -q "^下載中：$ZIPNAME" "$W/out.txt" && ! grep -q 'Downloading' "$W/out.txt" || fail "zh-Hant-TW should print Chinese only"
    FAKE_LANGS='en-US zh-Hant-TW' boot 0 -c "$(cat "$BOOT")"
    grep -q "^Downloading $ZIPNAME" "$W/out.txt" && ! grep -q '下載中' "$W/out.txt" || fail "only the first preferred language counts"
    FAKE_LANGS=zh-Hant-TW boot 0 -c "$(cat "$BOOT")" status --lang en
    [ "$(last_args)" = "status --lang en " ] || fail "bash -c ... status --lang en should pass all words, got: $(last_args)"
    grep -q "^Downloading $ZIPNAME" "$W/out.txt" || fail "--lang en should win over a Chinese system"
    FAKE_LANGS=en-US boot 0 -c "$(cat "$BOOT")" --lang zh
    [ "$(last_args)" = "--lang zh " ] || fail "bash -c ... --lang zh should pass both words, got: $(last_args)"
    grep -q "^下載中：$ZIPNAME" "$W/out.txt" || fail "--lang zh should win over an English system"
    boot 0 "$BOOT" uninstall --all
    [ "$(last_args)" = "uninstall --all " ] || fail "file form should pass args, got: $(last_args)"
    FAKE_JAVA_EXIT=7 boot 7 -c "$(cat "$BOOT")"
    FAKE_CURL=trunc boot 6 -c "$(cat "$BOOT")"
    [ ! -f "$ARGS_OUT" ] || fail "installer ran with a truncated zip"
    grep -q 'SHA-256' "$W/out.txt" || fail "no SHA-256 message for a truncated zip"
    FAKE_CURL=fail boot 6 -c "$(cat "$BOOT")"
    [ ! -f "$ARGS_OUT" ] || fail "installer ran after a failed download"
    SIZE="$(wc -c < "$BOOT")"
    boot any -c "$(head -c $((SIZE / 2)) "$BOOT")"
    [ ! -f "$CURL_OUT" ] && [ ! -f "$ARGS_OUT" ] || fail "half a script ran something"
fi

if [ "$FAILS" -ne 0 ]; then
    echo "command-test: $FAILS failure(s)"
    exit 1
fi
echo "command-test OK"
