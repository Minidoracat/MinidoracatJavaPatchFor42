#!/bin/bash
# Install-Patches.sh 與 install-online.sh 的 Git Bash / Linux 測試：
# - 啟動腳本段：default-root、steam-symlink-root、flatpak-root、snap-root、vdf-second-library、
#   pz-dir-env（兩種層級）、proton-only、native-and-proton、pasted-path、cancel、no-jre、
#   missing-jar、root、ram-gb、args-passthrough、lang-matrix（系統語言、--lang 原樣交出、記住的語言）。
# - bootstrap 段：curl-ok、shasum-fallback、wget-fallback、no-downloader、truncated、download-fail、
#   half-script、temp-removed、args-forwarded、darwin、stdin-not-tty。
# 用法（工作目錄建議用 work/lt，測試只清它底下的 linux-test/）：
#   bash patcher/tests-installer-java/linux-test.sh <工作資料夾> <pkg-linux 資料夾> <install-linux.sh> <Linux tar.gz>
# 路徑一律用 pwd -P：Git Bash 從父行程繼承到 D:/… 形式的 PWD 時，pwd 會回 D:/…，放進 PATH 會被冒號切開。
# 輸入用 here-string（<<<）餵給 run_launch，不用管線：管線右邊在子 shell 跑，FAILS 的累加會遺失。
set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd -P)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd -P)"

W="$1/linux-test"
PKG_ARG="${2:-}"
BOOT_ARG="${3:-}"
TAR_ARG="${4:-}"
# 測試者自己設的 PZ_DIR 會讓案例找到真的遊戲並裝進去；XDG_CONFIG_HOME 會改變記住語言檔的位置
unset PZ_DIR XDG_CONFIG_HOME

rm -rf "$W"
mkdir -p "$W"
W="$(cd "$W" && pwd -P)"

ARGS_OUT="$W/args.txt"
export ARGS_OUT
CASES=0
CHECKS=0
FAILS=0

fail() {
    echo "FAIL [$CURRENT_CASE]: $*"
    FAILS=$((FAILS + 1))
}

pass_check() {
    CHECKS=$((CHECKS + 1))
}

begin_case() {
    CURRENT_CASE="$1"
    CASES=$((CASES + 1))
}

# 測試套件目錄、bootstrap 與 tar.gz 都由建置產生（bootstrap 要先展開 I18N_SH／LANG_SH 標記）
[ -n "$TAR_ARG" ] || { echo "usage: linux-test.sh <work> <pkg-linux> <install-linux.sh> <Linux tar.gz>"; exit 2; }
PKG_SRC="$(cd "$PKG_ARG" && pwd -P)"

P="$W/下載 (tar)/pkg"
mkdir -p "$P"
cp "$PKG_SRC"/* "$P/"
P="$(cd "$P" && pwd -P)"

TAR_DIR="$(cd "$(dirname "$TAR_ARG")" && pwd -P)"
TARF="$TAR_DIR/$(basename "$TAR_ARG")"

TARNAME="$(basename "$TARF")"
TARSHA="$(sha256sum "$TARF" | awk '{print $1}')"

BOOT_DIR="$(cd "$(dirname "$BOOT_ARG")" && pwd -P)"
BOOT="$BOOT_DIR/$(basename "$BOOT_ARG")"

VER="$(printf '%s' "$TARNAME" | sed -n 's/^MinidoracatClientPatches-[^-]*-\(.*\)-Linux\.tar\.gz$/\1/p')"
[ -n "$VER" ] || { echo "FAIL: invalid tar.gz name: $TARNAME"; exit 1; }
URL="https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/download/client-v$VER/$TARNAME"

# 建立隔離 PATH（避免測 wget-fallback / no-downloader / shasum-fallback 時吃到系統的 curl 或 sha256sum）
COREBIN="$W/corebin"
COREBIN_NOSHA="$W/corebin-nosha"
mkdir -p "$COREBIN" "$COREBIN_NOSHA"
for CMD in bash sh dirname id tr sed awk mktemp rm mkdir tar gzip uname cat cp head wc sha256sum; do
    BIN="$(command -v "$CMD" 2>/dev/null || true)"
    if [ -n "$BIN" ]; then
        printf '#!/bin/bash\nexec "%s" "$@"\n' "$BIN" > "$COREBIN/$CMD"
        chmod +x "$COREBIN/$CMD"
        if [ "$CMD" != "sha256sum" ]; then
            printf '#!/bin/bash\nexec "%s" "$@"\n' "$BIN" > "$COREBIN_NOSHA/$CMD"
            chmod +x "$COREBIN_NOSHA/$CMD"
        fi
    fi
done

make_native() { # $1: ProjectZomboid/projectzomboid 路徑, $2: jre 狀態 (ok|bad|missing)
    local root="$1"
    local jre="${2:-ok}"
    mkdir -p "$root"
    : > "$root/projectzomboid.jar"
    printf '{"vmArgs":["-Xmx3072m"]}\n' > "$root/ProjectZomboid64.json"
    : > "$root/ProjectZomboid64"
    if [ "$jre" != "missing" ]; then
        mkdir -p "$root/jre64/bin"
        local j="$root/jre64/bin/java"
        if [ "$jre" = "bad" ]; then
            printf '#!/bin/bash\nexit 1\n' > "$j"
        else
            printf '#!/bin/bash\n[ "$1" = -version ] && exit 0\nprintf "%%s\\n" "$0" "$@" > "$ARGS_OUT"\nprintf "%%s\\n" "${LC_ALL-}" > "$ARGS_OUT.lc"\nexit ${FAKE_JAVA_EXIT:-0}\n' > "$j"
        fi
        chmod +x "$j"
    fi
}

make_proton() { # $1: ProjectZomboid 資料夾
    mkdir -p "$1"
    : > "$1/ProjectZomboid64.exe"
}

run_launch() { # $1: 預期退出碼, $2: HOME, 其餘參數給 Install-Patches.sh
    local want="$1"
    local home="$2"
    shift 2
    rm -f "$ARGS_OUT"
    HOME="$home" LC_ALL='' LC_MESSAGES='' LANG='' LANGUAGE='' \
        bash "$P/Install-Patches.sh" "$@" > "$W/out.txt" 2>&1
    local got=$?
    if [ "$got" = "$want" ]; then
        pass_check
    else
        fail "exit $got != $want for $*"
        cat "$W/out.txt"
    fi
}

expect_args() {
    if [ ! -f "$ARGS_OUT" ]; then
        fail "java was not called"
        return
    fi
    printf '%s\n' "$@" > "$W/want.txt"
    # 啟動腳本在 --ram-gb 後面固定接 --sys-lang <代碼> --lang-file <路徑>：拿出來給 expect_sys，其餘照原樣比
    tail -n +2 "$ARGS_OUT" > "$W/got.raw"
    SYS_GOT="$(sed -n '10p' "$W/got.raw")"
    LANG_FILE_GOT="$(sed -n '12p' "$W/got.raw")"
    if [ "$(sed -n '9p;11p' "$W/got.raw" | tr '\n' ' ')" != "--sys-lang --lang-file " ]; then
        fail "--sys-lang/--lang-file missing after --ram-gb"
    fi
    sed '9,12d' "$W/got.raw" > "$W/got.txt"
    if cmp -s "$W/got.txt" "$W/want.txt"; then
        pass_check
    else
        fail "java args differ"
        diff "$W/got.txt" "$W/want.txt" || true
    fi
}

expect_sys() { # $1: 啟動腳本偵測到的系統語言（上一個 expect_args 拿到的 --sys-lang）
    if [ "$SYS_GOT" = "$1" ]; then
        pass_check
    else
        fail "--sys-lang $SYS_GOT != $1"
    fi
}

assert_no_java() {
    if [ ! -f "$ARGS_OUT" ]; then
        pass_check
    else
        fail "java should not have been called"
    fi
}

assert_grep() { # $1: pattern, $2: file, $3: message
    if grep -q -- "$1" "$2"; then
        pass_check
    else
        fail "$3 (missing '$1' in $2)"
        cat "$2"
    fi
}

assert_not_grep() { # $1: pattern, $2: file, $3: message
    if ! grep -q -- "$1" "$2"; then
        pass_check
    else
        fail "$3 (unexpected '$1' in $2)"
        cat "$2"
    fi
}

# ------------------------------------------------------------------ 啟動腳本段
# 1) default-root (~/.local/share/Steam)
begin_case "default-root"
H1="$W/h-default"
G1="$H1/.local/share/Steam/steamapps/common/ProjectZomboid/projectzomboid"
make_native "$G1" ok
run_launch 0 "$H1" status --lang en < /dev/null
RAM="$(sed -n '9p' "$ARGS_OUT")"
case "$RAM" in
    '' | *[!0-9]*) fail "ram-gb is not numeric: $RAM" ;;
    *) [ "$RAM" -gt 0 ] && pass_check || fail "ram-gb <= 0: $RAM" ;;
esac
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status --lang en
[ "$LANG_FILE_GOT" = "$H1/.config/minidoracat-patches/lang" ] && pass_check || fail "lang file path: $LANG_FILE_GOT"

# 2) steam-symlink-root (~/.steam/steam)
begin_case "steam-symlink-root"
H2="$W/h-symlink"
REAL2="$W/real-steam-target"
make_native "$REAL2/steamapps/common/ProjectZomboid/projectzomboid" ok
mkdir -p "$H2/.steam"
if ln -s "$REAL2" "$H2/.steam/steam" 2>/dev/null; then
    pass_check
else
    # Windows 無開發者模式／管理員權限時 ln -s 會建複本或失敗；若失敗則建實體目錄以繼續測 ~/.steam/steam 路徑
    mkdir -p "$H2/.steam/steam"
    cp -r "$REAL2/." "$H2/.steam/steam/"
fi
G2="$H2/.steam/steam/steamapps/common/ProjectZomboid/projectzomboid"
run_launch 0 "$H2" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G2" --package-dir "$P" --ram-gb "$RAM" status --lang en

# 3) flatpak-root (.local/share/Steam 與 data/Steam)
begin_case "flatpak-root"
H3A="$W/h-flatpak-a"
G3A="$H3A/.var/app/com.valvesoftware.Steam/.local/share/Steam/steamapps/common/ProjectZomboid/projectzomboid"
make_native "$G3A" ok
run_launch 0 "$H3A" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G3A" --package-dir "$P" --ram-gb "$RAM" status --lang en

H3B="$W/h-flatpak-b"
G3B="$H3B/.var/app/com.valvesoftware.Steam/data/Steam/steamapps/common/ProjectZomboid/projectzomboid"
make_native "$G3B" ok
run_launch 0 "$H3B" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G3B" --package-dir "$P" --ram-gb "$RAM" status --lang en

# 4) snap-root (~/snap/steam/common/.local/share/Steam)
begin_case "snap-root"
H4="$W/h-snap"
G4="$H4/snap/steam/common/.local/share/Steam/steamapps/common/ProjectZomboid/projectzomboid"
make_native "$G4" ok
run_launch 0 "$H4" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G4" --package-dir "$P" --ram-gb "$RAM" status --lang en

# 5) vdf-second-library（路徑含空白、括號與中文）
begin_case "vdf-second-library"
H5="$W/h-vdf 家"
LIB5="$W/Steam Lib (外接 中文)"
G5="$LIB5/steamapps/common/ProjectZomboid/projectzomboid"
make_native "$G5" ok
mkdir -p "$H5/.local/share/Steam/steamapps"
printf '"libraryfolders"\r\n{\r\n\t"0"\r\n\t{\r\n\t\t"path"\t\t"%s"\r\n\t}\r\n\t"1"\r\n\t{\r\n\t\t"path"\t\t"%s"\r\n\t\t"label"\t\t""\r\n\t}\r\n}\r\n' \
    "$W/nowhere" "$LIB5" > "$H5/.local/share/Steam/steamapps/libraryfolders.vdf"
run_launch 0 "$H5" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G5" --package-dir "$P" --ram-gb "$RAM" status --lang en

# 5b) vdf-escapes：路徑含字面 " 與 \（VDF 存成 \" 與 \\；檔案系統建不了這種名稱就略過）
LIB5B="$W/lib \"q\" \\b"
if mkdir -p "$LIB5B" 2>/dev/null && [ -d "$LIB5B" ]; then
    begin_case "vdf-escapes"
    H5B="$W/h-vdf-escapes"
    make_native "$LIB5B/steamapps/common/ProjectZomboid/projectzomboid" ok
    mkdir -p "$H5B/.local/share/Steam/steamapps"
    printf '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n}\n' \
        "$(printf '%s' "$LIB5B" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g')" > "$H5B/.local/share/Steam/steamapps/libraryfolders.vdf"
    run_launch 0 "$H5B" status --lang en < /dev/null
    expect_args -jar "$P/mdc-installer.jar" --game-dir "$LIB5B/steamapps/common/ProjectZomboid/projectzomboid" --package-dir "$P" --ram-gb "$RAM" status --lang en
else
    echo "SKIP vdf-escapes: this file system cannot hold \" or \\ in a folder name"
fi

# 6) pz-dir-env（兩種層級：ProjectZomboid 與 ProjectZomboid/projectzomboid）
begin_case "pz-dir-env"
OTHER_PARENT="$W/other place/ProjectZomboid"
OTHER_ROOT="$OTHER_PARENT/projectzomboid"
make_native "$OTHER_ROOT" ok
PZ_DIR="$OTHER_PARENT" run_launch 0 "$H1" --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$OTHER_ROOT" --package-dir "$P" --ram-gb "$RAM" --lang en
PZ_DIR="$OTHER_ROOT/" run_launch 0 "$H1" --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$OTHER_ROOT" --package-dir "$P" --ram-gb "$RAM" --lang en

# 7) proton-only → 3（不進互動貼路徑迴圈）
begin_case "proton-only"
HP="$W/h-proton"
PROT_ONLY="$HP/.local/share/Steam/steamapps/common/ProjectZomboid"
make_proton "$PROT_ONLY"
run_launch 3 "$HP" status --lang en <<< "$OTHER_PARENT"
assert_no_java
assert_grep "Proton" "$W/out.txt" "proton rejection message missing"
assert_grep "Compatibility" "$W/out.txt" "Steam compatibility guidance missing"

# 8) native-and-proton → 選原生（同資料夾＋跨庫兩情境）
begin_case "native-and-proton"
H_BOTH="$W/h-native-proton"
BOTH_PARENT="$H_BOTH/.local/share/Steam/steamapps/common/ProjectZomboid"
make_proton "$BOTH_PARENT"
make_native "$BOTH_PARENT/projectzomboid" ok
run_launch 0 "$H_BOTH" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$BOTH_PARENT/projectzomboid" --package-dir "$P" --ram-gb "$RAM" status --lang en

H_CROSS="$W/h-cross-proton-native"
make_proton "$H_CROSS/.local/share/Steam/steamapps/common/ProjectZomboid"
LIB_NATIVE="$W/native-second-lib"
make_native "$LIB_NATIVE/steamapps/common/ProjectZomboid/projectzomboid" ok
printf '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n}\n' \
    "$LIB_NATIVE" > "$H_CROSS/.local/share/Steam/steamapps/libraryfolders.vdf"
run_launch 0 "$H_CROSS" status --lang en < /dev/null
expect_args -jar "$P/mdc-installer.jar" --game-dir "$LIB_NATIVE/steamapps/common/ProjectZomboid/projectzomboid" --package-dir "$P" --ram-gb "$RAM" status --lang en

# 9) pasted-path（壞路徑、反斜線跳脫＋尾空白、單引號＋尾空白、雙引號＋尾空白、Proton 路徑）
begin_case "pasted-path"
EMPTY="$W/empty-home"
mkdir -p "$EMPTY"
ESCAPED="$(printf '%s' "$OTHER_ROOT" | sed 's/[ ()]/\\&/g')  "
run_launch 0 "$EMPTY" install --lang en <<< "not/a/game"$'\n'"$ESCAPED"
expect_args -jar "$P/mdc-installer.jar" --game-dir "$OTHER_ROOT" --package-dir "$P" --ram-gb "$RAM" install --lang en
assert_grep "Not a native Linux Project Zomboid folder: not/a/game" "$W/out.txt" "bad pasted path message missing"

run_launch 0 "$EMPTY" --lang en <<< "'$OTHER_PARENT' "
expect_args -jar "$P/mdc-installer.jar" --game-dir "$OTHER_ROOT" --package-dir "$P" --ram-gb "$RAM" --lang en

run_launch 0 "$EMPTY" --lang en <<< "\"$OTHER_ROOT\"  "
expect_args -jar "$P/mdc-installer.jar" --game-dir "$OTHER_ROOT" --package-dir "$P" --ram-gb "$RAM" --lang en

run_launch 3 "$EMPTY" --lang en <<< "$PROT_ONLY"
assert_no_java
assert_grep "Proton" "$W/out.txt" "pasted proton path should fail with Proton message"

# 10) cancel → 3
begin_case "cancel"
run_launch 3 "$EMPTY" --lang en <<< ""
assert_no_java
run_launch 3 "$EMPTY" --lang en < /dev/null
assert_no_java

# 11) no-jre → 3
begin_case "no-jre"
BROKEN_BAD="$W/broken-bad/projectzomboid"
make_native "$BROKEN_BAD" bad
PZ_DIR="$BROKEN_BAD" run_launch 3 "$EMPTY" status --lang en < /dev/null
assert_no_java
assert_grep "jre64/bin/java" "$W/out.txt" "no-jre message missing"

BROKEN_MISSING="$W/broken-missing/projectzomboid"
make_native "$BROKEN_MISSING" missing
PZ_DIR="$BROKEN_MISSING" run_launch 3 "$EMPTY" status --lang en < /dev/null
assert_no_java
assert_grep "jre64/bin/java" "$W/out.txt" "missing-jre message missing"

# 12) missing-jar → 6
begin_case "missing-jar"
P_NOJAR="$W/pkg-nojar"
mkdir -p "$P_NOJAR"
cp "$P/Install-Patches.sh" "$P"/mdc-*.sh "$P_NOJAR/"
rm -f "$ARGS_OUT"
HOME="$H1" LC_ALL='' LC_MESSAGES='' LANG=en_US.UTF-8 LANGUAGE='' \
    bash "$P_NOJAR/Install-Patches.sh" status > "$W/out.txt" 2>&1 < /dev/null
[ $? -eq 6 ] && pass_check || fail "missing-jar en should exit 6"
assert_no_java
assert_grep "mdc-installer.jar is missing" "$W/out.txt" "missing-jar English message missing"

HOME="$H1" LC_ALL='' LC_MESSAGES='' LANG=zh_TW.UTF-8 LANGUAGE='' \
    bash "$P_NOJAR/Install-Patches.sh" status > "$W/out.txt" 2>&1 < /dev/null
[ $? -eq 6 ] && pass_check || fail "missing-jar zh should exit 6"
assert_grep "找不到 mdc-installer.jar" "$W/out.txt" "missing-jar Chinese message missing"

# 13) root → 拒絕 (PATH 放假 id)
begin_case "root"
ROOTBIN="$W/rootbin"
mkdir -p "$ROOTBIN"
printf '#!/bin/bash\n[ "$1" = "-u" ] && echo 0 || echo 0\n' > "$ROOTBIN/id"
chmod +x "$ROOTBIN/id"
rm -f "$ARGS_OUT"
HOME="$H1" PATH="$ROOTBIN:$COREBIN" LC_ALL='' LC_MESSAGES='' LANG=en_US.UTF-8 LANGUAGE='' \
    bash "$P/Install-Patches.sh" status > "$W/out.txt" 2>&1 < /dev/null
GOT_ROOT=$?
[ "$GOT_ROOT" -eq 7 ] && pass_check || fail "root check should exit 7, got $GOT_ROOT"
assert_no_java
assert_grep "root or with sudo" "$W/out.txt" "root rejection message missing"

# 14) ram-gb 正整數 + 15) args-passthrough
begin_case "ram-gb-and-args-passthrough"
rm -f "$ARGS_OUT"
HOME="$H1" LC_ALL='' LC_MESSAGES='' LANG=en_US.UTF-8 LANGUAGE='' \
    bash "$P/Install-Patches.sh" install --non-interactive --modules "core,client-fixes-standard" --memory-mb 6144 > "$W/out.txt" 2>&1 < /dev/null
[ $? -eq 0 ] && pass_check || fail "args-passthrough exit != 0"
RAM_PASS="$(sed -n '9p' "$ARGS_OUT")"
case "$RAM_PASS" in
    '' | *[!0-9]*) fail "ram-gb not integer: $RAM_PASS" ;;
    *) [ "$RAM_PASS" -gt 0 ] && pass_check || fail "ram-gb <= 0: $RAM_PASS" ;;
esac
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM_PASS" install --non-interactive --modules "core,client-fixes-standard" --memory-mb 6144

rm -f "$ARGS_OUT"
FAKE_JAVA_EXIT=7 HOME="$H1" LC_ALL='' LC_MESSAGES='' LANG=en_US.UTF-8 LANGUAGE='' \
    bash "$P/Install-Patches.sh" quick > "$W/out.txt" 2>&1 < /dev/null
[ $? -eq 7 ] && pass_check || fail "installer exit code 7 not propagated"

# 16) lang-matrix（五種）
begin_case "lang-matrix"
check_lang_matrix() {
    local lc_all="$1" lc_msg="$2" lang="$3" language="$4"
    shift 4
    rm -f "$ARGS_OUT" "$ARGS_OUT.lc"
    HOME="$H1" LC_ALL="$lc_all" LC_MESSAGES="$lc_msg" LANG="$lang" LANGUAGE="$language" \
        bash "$P/Install-Patches.sh" "$@" > "$W/out.txt" 2>&1 < /dev/null
    local got=$?
    [ "$got" -eq 0 ] && pass_check || { fail "lang-matrix exit $got != 0"; cat "$W/out.txt"; }
}
check_lang_matrix_fail() { # 同上，但遊戲沒有能跑的 Java → 3
    local lc_all="$1" lc_msg="$2" lang="$3" language="$4"
    shift 4
    HOME="$H1" LC_ALL="$lc_all" LC_MESSAGES="$lc_msg" LANG="$lang" LANGUAGE="$language" \
        bash "$P/Install-Patches.sh" "$@" > "$W/out.txt" 2>&1 < /dev/null
    local got=$?
    [ "$got" -eq 3 ] && pass_check || { fail "lang-matrix exit $got != 3"; cat "$W/out.txt"; }
}
# 16a: LANG=zh_TW.UTF-8 -> --sys-lang CH；使用者的參數原樣交出，不再補 --lang
check_lang_matrix "" "" "zh_TW.UTF-8" "" status
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status
expect_sys CH
# 16b: LANG=en_US.UTF-8 -> EN；LANG=ja_JP -> JP（12 語）
check_lang_matrix "" "" "en_US.UTF-8" "" status
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status
expect_sys EN
check_lang_matrix "" "" "ja_JP.UTF-8" "" status
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status
expect_sys JP
# 16c: LC_ALL=C overrides LANG=zh_TW -> EN
check_lang_matrix "C" "" "zh_TW.UTF-8" "" status
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status
expect_sys EN
# 16d: LANGUAGE 排在 LANG 前面
check_lang_matrix "" "" "en_US.UTF-8" "zh_TW:en" status
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status
expect_sys CH
# 16e: 使用者給的 --lang 原樣交給 Java（Java 做 --lang ＞ 記住檔 ＞ --sys-lang）
check_lang_matrix "" "" "zh_TW.UTF-8" "" status --lang en
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status --lang en
expect_sys CH
# 16f: --lang auto 也原樣交出；C 語系不看 LANGUAGE
check_lang_matrix "C" "" "" "zh_TW:en" status --lang auto
expect_args -jar "$P/mdc-installer.jar" --game-dir "$G1" --package-dir "$P" --ram-gb "$RAM" status --lang auto
expect_sys EN
# 16i: 記住的語言（[L] 寫的檔）決定啟動腳本自己的訊息，--lang 又比它優先
mkdir -p "$H1/.config/minidoracat-patches"
echo CH > "$H1/.config/minidoracat-patches/lang"
PZ_DIR="$BROKEN_MISSING" check_lang_matrix_fail "" "" "en_US.UTF-8" "" status
assert_grep "遊戲裡找不到能執行的 Java" "$W/out.txt" "remembered CH should switch the launcher's messages"
PZ_DIR="$BROKEN_MISSING" check_lang_matrix_fail "" "" "en_US.UTF-8" "" status --lang en
assert_grep "No working Java" "$W/out.txt" "--lang en should win over the remembered language"
rm -f "$H1/.config/minidoracat-patches/lang"
# 16g: 字元集不是 UTF-8 時 Java 拿到 LC_ALL=C.UTF-8（C／POSIX 下非 ASCII 的遊戲路徑會讓 Java 丟 InvalidPathException）；已是 UTF-8 就不動
check_lang_matrix "C" "" "" "" status
[ "$(cat "$ARGS_OUT.lc" 2> /dev/null)" = "C.UTF-8" ] && pass_check || fail "LC_ALL for java under C: '$(cat "$ARGS_OUT.lc" 2> /dev/null)'"
check_lang_matrix "" "" "en_US.UTF-8" "" status
[ -f "$ARGS_OUT.lc" ] && [ -z "$(cat "$ARGS_OUT.lc")" ] && pass_check || fail "LC_ALL for java under en_US.UTF-8 should stay unset"
# 16h: 系統沒有 C.UTF-8（假 locale 一律回 ANSI）→ 不設 LC_ALL，照原本的環境執行
NO_CUTF8="$W/no-c-utf8"
mkdir -p "$NO_CUTF8"
printf '#!/bin/bash\necho ANSI_X3.4-1968\n' > "$NO_CUTF8/locale"
chmod +x "$NO_CUTF8/locale"
rm -f "$ARGS_OUT" "$ARGS_OUT.lc"
HOME="$H1" PATH="$NO_CUTF8:$PATH" LC_ALL='' LC_MESSAGES='' LANG=C LANGUAGE='' \
    bash "$P/Install-Patches.sh" status > "$W/out.txt" 2>&1 < /dev/null
[ $? -eq 0 ] && pass_check || { fail "no C.UTF-8: exit != 0"; cat "$W/out.txt"; }
[ -f "$ARGS_OUT.lc" ] && [ -z "$(cat "$ARGS_OUT.lc")" ] && pass_check || fail "LC_ALL for java without C.UTF-8 should stay unset: '$(cat "$ARGS_OUT.lc" 2> /dev/null)'"

# ------------------------------------------------------------------ bootstrap 段
FB_CURL="$W/fb-curl"
FB_WGET="$W/fb-wget"
FB_SHASUM="$W/fb-shasum"
FB_DARWIN="$W/fb-darwin"
mkdir -p "$FB_CURL" "$FB_WGET" "$FB_SHASUM" "$FB_DARWIN"

CURL_OUT="$W/curl-args.txt"
WGET_OUT="$W/wget-args.txt"
export CURL_OUT WGET_OUT FAKE_TAR="$TARF"

printf '%s\n' '#!/bin/bash' 'printf "%s\n" "$@" > "$CURL_OUT"' \
    'o=""; prev=""' \
    'for a in "$@"; do [ "$prev" = -o ] && o="$a"; prev="$a"; done' \
    'case "${FAKE_CURL:-ok}" in' \
    '  fail) echo "curl: (22) The requested URL returned error: 404" >&2; exit 22 ;;' \
    '  trunc) head -c 200 "$FAKE_TAR" > "$o" ;;' \
    '  *) cp "$FAKE_TAR" "$o" ;;' \
    'esac' > "$FB_CURL/curl"
chmod +x "$FB_CURL/curl"

printf '%s\n' '#!/bin/bash' 'printf "%s\n" "$@" > "$WGET_OUT"' \
    'o=""; prev=""' \
    'for a in "$@"; do [ "$prev" = -O ] && o="$a"; prev="$a"; done' \
    'cp "$FAKE_TAR" "$o"' > "$FB_WGET/wget"
chmod +x "$FB_WGET/wget"

printf '%s\n' '#!/bin/bash' \
    'printf "%s  %s\n" "'"$TARSHA"'" "$3"' > "$FB_SHASUM/shasum"
chmod +x "$FB_SHASUM/shasum"

printf '%s\n' '#!/bin/bash' 'echo Darwin' > "$FB_DARWIN/uname"
chmod +x "$FB_DARWIN/uname"

boot_run() { # $1: 預期退出碼 (any=不檢查), $2: PATH, $3: LANG, $4: LC_ALL, $5: LANGUAGE, 其餘交給 bash
    local want="$1" pth="$2" lg="$3" lca="$4" lgs="$5"
    shift 5
    rm -f "$ARGS_OUT" "$CURL_OUT" "$WGET_OUT"
    HOME="$H1" PZ_DIR="$OTHER_PARENT" PATH="$pth" LC_ALL="$lca" LC_MESSAGES='' LANG="$lg" LANGUAGE="$lgs" \
        bash "$@" > "$W/out.txt" 2>&1 < /dev/null
    local got=$?
    if [ "$want" = any ] || [ "$got" = "$want" ]; then
        pass_check
    else
        fail "bootstrap exit $got != $want for $*"
        cat "$W/out.txt"
    fi
}

last_args() { # --ram-gb 之後跳過 --sys-lang／--lang-file 兩對
    tail -n +14 "$ARGS_OUT" | tr '\n' ' '
}

# 17) curl-ok + 語言輸出 + 無 x 位可跑 + 24) temp-removed + 27) stdin-not-tty
begin_case "curl-ok-temp-removed-stdin-not-tty"
boot_run 0 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
assert_grep "$URL" "$CURL_OUT" "bootstrap URL mismatch"
[ "$(last_args)" = "menu " ] && pass_check || fail "no args should pass menu, got: $(last_args)"
[ "$(sed -n 11p "$ARGS_OUT")" = EN ] && pass_check || fail "bootstrap --sys-lang should be EN"
PKGDIR="$(sed -n '/^--package-dir$/{n;p;}' "$ARGS_OUT")"
[ -n "$PKGDIR" ] && [ ! -e "$PKGDIR" ] && pass_check || fail "temporary package folder left behind: $PKGDIR"
assert_grep "^Downloading $TARNAME" "$W/out.txt" "English downloading banner missing"
assert_not_grep '下載中' "$W/out.txt" "Chinese text leaked into English run"
assert_not_grep '/dev/tty' "$W/out.txt" "stdin-not-tty should not emit /dev/tty errors"

boot_run 0 "$FB_CURL:$COREBIN" "zh_TW.UTF-8" "" "" -c "$(cat "$BOOT")"
assert_grep "^下載中：$TARNAME" "$W/out.txt" "Chinese downloading banner missing"
assert_not_grep 'Downloading' "$W/out.txt" "English text leaked into Chinese run"
[ "$(last_args)" = "menu " ] && pass_check || fail "zh env should pass menu, got: $(last_args)"
[ "$(sed -n 11p "$ARGS_OUT")" = CH ] && pass_check || fail "bootstrap --sys-lang should be CH"

boot_run 0 "$FB_CURL:$COREBIN" "zh_TW.UTF-8" "C" "" -c "$(cat "$BOOT")"
assert_grep "^Downloading $TARNAME" "$W/out.txt" "LC_ALL=C should override LANG=zh_TW"

boot_run 0 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "zh_TW:en" -c "$(cat "$BOOT")"
assert_grep "^下載中：$TARNAME" "$W/out.txt" "LANGUAGE=zh_TW:en should switch to Chinese"

# 18) shasum-fallback（沒有 sha256sum 時改用 shasum -a 256）
begin_case "shasum-fallback"
boot_run 0 "$FB_CURL:$FB_SHASUM:$COREBIN_NOSHA" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
[ -f "$ARGS_OUT" ] && pass_check || fail "shasum-fallback did not invoke java"

# 19) wget-fallback（沒有 curl 時改用 wget）
begin_case "wget-fallback"
boot_run 0 "$FB_WGET:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
assert_grep "$URL" "$WGET_OUT" "wget URL mismatch"
[ -f "$ARGS_OUT" ] && pass_check || fail "wget-fallback did not invoke java"

# 20) no-downloader → 6
begin_case "no-downloader"
boot_run 6 "$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
assert_no_java
assert_grep "Neither curl nor wget" "$W/out.txt" "no-downloader message missing"

# 21) truncated → 6
begin_case "truncated"
FAKE_CURL=trunc boot_run 6 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
assert_no_java
assert_grep "SHA-256" "$W/out.txt" "truncated archive missing SHA-256 message"

# 22) download-fail → 6
begin_case "download-fail"
FAKE_CURL=fail boot_run 6 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
assert_no_java
assert_grep "Download failed" "$W/out.txt" "download-fail message missing"

# 23) half-script（切一半不下載、不執行）
begin_case "half-script"
SIZE="$(wc -c < "$BOOT")"
boot_run any "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(head -c $((SIZE / 2)) "$BOOT")"
[ ! -f "$CURL_OUT" ] && [ ! -f "$WGET_OUT" ] && [ ! -f "$ARGS_OUT" ] && pass_check || fail "half-script executed download or installer"

# 25) args-forwarded（bash -c 帶參數、帶 --lang 切換與檔案執行模式）
begin_case "args-forwarded"
boot_run 0 "$FB_CURL:$COREBIN" "zh_TW.UTF-8" "" "" -c "$(cat "$BOOT")" status --lang en
[ "$(last_args)" = "status --lang en " ] && pass_check || fail "args-forwarded mismatch: $(last_args)"
assert_grep "^Downloading $TARNAME" "$W/out.txt" "--lang en should override Chinese locale"

boot_run 0 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")" --lang zh
[ "$(last_args)" = "--lang zh " ] && pass_check || fail "args-forwarded --lang zh mismatch: $(last_args)"
assert_grep "^下載中：$TARNAME" "$W/out.txt" "--lang zh should override English locale"

boot_run 0 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" "$BOOT" uninstall --all
[ "$(last_args)" = "uninstall --all " ] && pass_check || fail "file invocation args mismatch: $(last_args)"

FAKE_JAVA_EXIT=7 boot_run 7 "$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"

# 26) darwin → 3（不下載）
begin_case "darwin"
boot_run 3 "$FB_DARWIN:$FB_CURL:$COREBIN" "en_US.UTF-8" "" "" -c "$(cat "$BOOT")"
[ ! -f "$CURL_OUT" ] && [ ! -f "$ARGS_OUT" ] && pass_check || fail "darwin downloaded or ran installer"
assert_grep "install-mac.sh" "$W/out.txt" "darwin should point to install-mac.sh"

if [ "$FAILS" -ne 0 ]; then
    echo "linux-test: $FAILS failure(s) ($CASES cases, $CHECKS checks)"
    exit 1
fi
echo "linux-test OK ($CASES cases, $CHECKS checks)"
