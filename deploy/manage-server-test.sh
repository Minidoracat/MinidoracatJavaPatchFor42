#!/usr/bin/env bash
# manage-server.sh 的行為驗證（改動 manage-server.sh 或 i18n/installer/server 後跑）。
#
# 在暫存目錄搭假的套件（dist\ 的 agent jar 與 agent-manifest.txt＋deploy\ 的腳本＋字串表）、假的 serverfiles、
# 假的 /proc（MDC_PROC_ROOT）、假的 console log 與 start-server.sh／啟動閘，測：語言偵測（跑
# i18n/installer/detect-cases.tsv 中伺服器適用的列）、記住的語言、字串表載入、磁碟／啟動方式／這次開服的判斷、
# 選單輸入流程（安裝、更新、停用、狀態、換語言）、結果代號的翻譯、沒有終端機時印用法。
#
#   bash deploy/manage-server-test.sh
#
# 字串表：MDC_TEST_TSV 指定的檔；沒指定就用 pwsh scripts/i18n.ps1 export-tsv 產生；沒有 pwsh 再用 dist\mdc-i18n-server.tsv。
set -u
unset MDC_UPDATE MDC_RESULT_FILE MDC_EXPECT_OLD NO_COLOR
# 選單測試預期英文：不受執行者的語系影響（要測系統語言的地方各自設 LANG）
unset LC_ALL LC_MESSAGES LANGUAGE; export LANG=C
R="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
TMP="${TMPDIR:-/tmp}/pzpatch-manage-server-test"
export MSYS=winsymlinks:lnk   # Git Bash：ln -s 做出 readlink 讀得到的連結（Linux 無作用）
pass=0; fail=0

check() {  # check "名稱" 期望值 實際值
    if [ "$2" = "$3" ]; then echo "PASS  $1"; pass=$((pass+1))
    else echo "FAIL  $1（期望 $2，實際 $3）"; fail=$((fail+1)); fi
}
has() {  # has "名稱" 檔案 字串：檔案含有字串
    if grep -qF -- "$3" "$2"; then echo "PASS  $1"; pass=$((pass+1))
    else echo "FAIL  $1（找不到「$3」）"; sed 's/^/      | /' "$2" | head -40; fail=$((fail+1)); fi
}
sha() { sha256sum <"$1" 2>/dev/null | cut -d' ' -f1; }

[ -f "$R/dist/mdc-javapatch-agent.jar" ] || { echo "[中止] 找不到 $R/dist/mdc-javapatch-agent.jar——請先跑 build.ps1" >&2; exit 1; }
[ -f "$R/work/projectzomboid.jar" ] || { echo "[中止] 找不到 $R/work/projectzomboid.jar" >&2; exit 1; }

rm -rf "$TMP"; mkdir -p "$TMP/pkg" "$TMP/root/serverfiles/java" "$TMP/cfg"
P="$TMP/pkg"
SF="$TMP/root/serverfiles"
cp "$R/dist/mdc-javapatch-agent.jar" "$R/dist/agent-manifest.txt" "$P/"
cp "$R/deploy/install.sh" "$R/deploy/uninstall.sh" "$R/deploy/manage-server.sh" "$P/"
cp "$R/work/projectzomboid.jar" "$SF/java/"
if [ -n "${MDC_TEST_TSV:-}" ]; then cp "$MDC_TEST_TSV" "$P/mdc-i18n-server.tsv"
elif command -v pwsh >/dev/null 2>&1; then
    pwsh -NoProfile -File "$R/scripts/i18n.ps1" export-tsv -Prefix server.,lang.,common. -Out "$P/mdc-i18n-server.tsv" >/dev/null
else cp "$R/dist/mdc-i18n-server.tsv" "$P/mdc-i18n-server.tsv" 2>/dev/null
fi
[ -s "$P/mdc-i18n-server.tsv" ] || { echo "[中止] 做不出字串表（設 MDC_TEST_TSV，或先讓 scripts/i18n.ps1 check 通過）" >&2; exit 1; }

export PZ_SERVERFILES="$SF" XDG_CONFIG_HOME="$TMP/cfg" MDC_PROC_ROOT="$TMP/proc" MDC_CONSOLE_LOG="$TMP/console.log"
unset PFG_ROOT
mkdir -p "$MDC_PROC_ROOT"
O="$TMP/out.txt"
ver="$(awk -F'\t' '$1 == "version" { print $2 }' "$P/agent-manifest.txt")"
# 在子殼載入 manage-server.sh 再呼叫裡面的函式（不跑 main）
ms() ( source "$P/manage-server.sh"; "$@" )
tx() ( source "$P/manage-server.sh"; srv_load_lang "${2:-EN}"; t "$1" )

echo "== 語言偵測（detect-cases.tsv，options 欄是 - 的列）=="
while IFS=$'\t' read -r kind input opt want; do
    case "$kind" in tag | list | env) ;; *) continue ;; esac
    [ "$opt" = - ] || continue
    case "$kind" in
        tag) got="$(ms srv_tag_lang "$input")"; [ -n "$got" ] || got=- ;;
        list) IFS=, read -r -a l <<<"$input"; got="$(ms srv_list_lang "${l[@]}")" ;;
        env) got="$(unset LC_ALL LC_MESSAGES LANG LANGUAGE
                    IFS=';' read -r -a kv <<<"$input"; for a in "${kv[@]}"; do export "$a"; done
                    ms srv_system_lang)" ;;
    esac
    check "$kind $input" "$want" "$got"
done <"$R/i18n/installer/detect-cases.tsv"

echo "== 記住的語言、--lang =="
LF="$TMP/cfg/minidoracat-patches/lang"
mode() ( source "$P/manage-server.sh"; LANG_ARG="${1:-}"; srv_apply_lang; echo "$CUR_LANG $LANG_MODE" )
sys() ( unset LC_ALL LC_MESSAGES LANGUAGE; export LANG=zh_TW.UTF-8; mode "$@" )
check "沒記住時跟隨系統" "CH auto" "$(sys)"
mkdir -p "${LF%/*}"; echo jp >"$LF"
check "記住的語言（小寫也收）" "JP saved" "$(sys)"
printf 'DE' >"$LF"
check "記住檔沒有換行也讀得到" "DE saved" "$(sys)"
printf 'zh\r\n' >"$LF"
check "舊值 zh 與 CRLF" "CH saved" "$(sys)"
echo xx >"$LF"
check "無效內容就跟隨系統" "CH auto" "$(sys)"
echo jp >"$LF"
check "--lang 蓋過記住的語言" "EN arg" "$(sys en)"
check "--lang auto 等於沒指定" "JP saved" "$(sys auto)"
ms srv_lang_set FR >/dev/null; check "[L] 選語言寫進記住檔" FR "$(cat "$LF")"
ms srv_lang_auto >/dev/null; check "[A] 刪掉記住檔" 0 "$([ -e "$LF" ] && echo 1 || echo 0)"
FRM="$TMP/fake-rm"; mkdir -p "$FRM"; printf '#!/bin/sh\nexit 1\n' >"$FRM/rm"; chmod +x "$FRM/rm"
echo jp >"$LF"
check "[A] 刪不掉記住檔時本次仍跟隨系統" "CH auto" "$(unset LC_ALL LC_MESSAGES LANGUAGE; export LANG=zh_TW.UTF-8
    source "$P/manage-server.sh"; srv_apply_lang; PATH="$FRM:$PATH"; srv_lang_auto; echo "$CUR_LANG $LANG_MODE")"
check "[A] 刪不掉時記住檔還在（假 rm）" jp "$(cat "$LF")"
check "[A] 之後再選語言就用選的" "FR arg" "$(source "$P/manage-server.sh"; srv_apply_lang; PATH="$FRM:$PATH" srv_lang_auto
    srv_lang_set FR; srv_apply_lang; echo "$CUR_LANG $LANG_MODE")"
rm -f "$LF"

echo "== 字串表 =="
check "EN 取字串" "Minidoracat server patches" "$(tx 'server.title')"
check "CH 取字串" "Minidoracat 伺服器修補" "$(tx 'server.title' CH)"
check "{名稱} 代換、& 照字面" "Server: a&b\\c" "$(ms bash -c 'source "$1"; srv_load_lang EN; t "server.menu.server" path "a&b\\c"' _ "$P/manage-server.sh")"
check "代入的值不再被代換" "Update the patch {new} -> 9." "$(ms bash -c 'source "$1"; srv_load_lang EN; t "server.confirm.update" old "{new}" new 9 | head -1' _ "$P/manage-server.sh")"
check "沒給值的 {名稱} 與單獨的 { 照原樣" "a {x} { b" "$(ms bash -c 'source "$1"; MSG[k]="a {x} { b"; t k y 1' _ "$P/manage-server.sh")"
mkdir -p "$TMP/tsv"; cp "$P/manage-server.sh" "$TMP/tsv/"
printf 'EN\tserver.title\tOne\\nTwo\nEN\tserver.footer\ta\\\\nb\r\nCH\tserver.title\t甲\n' >"$TMP/tsv/mdc-i18n-server.tsv"
tt() ( source "$TMP/tsv/manage-server.sh"; srv_load_lang "$2"; t "$1" )
check "\\n 還原成換行" "One
Two" "$(tt 'server.title' EN)"
check "\\\\ 還原成反斜線、去掉 CR" 'a\nb' "$(tt 'server.footer' EN)"
check "CH 缺的鍵退回 EN" 'a\nb' "$(tt 'server.footer' CH)"
check "EN 也缺時顯示 [鍵名]" "[server.prompt]" "$(tt 'server.prompt' CH)"
rm "$TMP/tsv/mdc-i18n-server.tsv"
check "字串表不在時顯示 [鍵名]" "[server.title]" "$(tt 'server.title' EN)"

echo "== 輸出格式 =="
check "續行對齊到標記後面" "  [OK] a
       b" "$(ms say "  " OK $'a\nb')"
check "有顏色時標記上色" $'\033[32m[OK]\033[0m' "$(ms bash -c 'source "$1"; COLOR=1; srv_mark m OK; printf %s "$m"' _ "$P/manage-server.sh")"
check "沒顏色時選項照字印" "[1] a [Y] b" "$(ms srv_keys "[1] a [Y] b" 1)"
check "按鍵上青色、建議的上綠色、其他括號不動" $'\033[32m[1]\033[0m a \033[36m[Y]\033[0m b [ok] [abc]' "$(ms bash -c 'source "$1"; COLOR=1; srv_keys "[1] a [Y] b [ok] [abc]" 1' _ "$P/manage-server.sh")"

echo "== 磁碟狀態 =="
scan() ( source "$P/manage-server.sh"; srv_scan; echo "$DISK $NEXT" )
GATE="$TMP/gate/run-with-pfguard.sh"
mkdir -p "${GATE%/*}"; printf '#!/bin/bash\nagent="$PFG_AGENT_DIR/mdc-javapatch-agent.jar"\n' >"$GATE"
printf '#!/bin/bash\nexec "%s" "$@"\n' "$GATE" >"$SF/start-server.sh"
check "尚未安裝" "none install" "$(scan)"
bash "$P/install.sh" >/dev/null 2>&1
check "已安裝且啟動閘正常" "active none" "$(scan)"
cp "$SF/mdc-javapatch/mdc-javapatch-agent.jar" "$TMP/agent.bak"; printf 'x' >>"$SF/mdc-javapatch/mdc-javapatch-agent.jar"
check "agent 被改過" "broken repair" "$(scan)"
cp "$TMP/agent.bak" "$SF/mdc-javapatch/mdc-javapatch-agent.jar"
printf 'x' >>"$SF/java/projectzomboid.jar"
check "遊戲更新、這包也不合" "game-changed rebuild" "$(scan)"
cp "$R/work/projectzomboid.jar" "$SF/java/"
: >"$SF/java/patch-manifest.txt"
check "42.21 以前的安裝紀錄" "legacy legacy" "$(scan)"
rm "$SF/java/patch-manifest.txt"; mkdir -p "$SF/java/zombie"; : >"$SF/java/zombie/X.class"
check "java/ 底下有 loose class" "legacy legacy" "$(scan)"
rm -rf "$SF/java/zombie"
FFD="$TMP/fake-find"; mkdir -p "$FFD"; printf '#!/bin/sh\nexit 1\n' >"$FFD/find"; chmod +x "$FFD/find"
check "java/ 讀不完整時是自己的狀態" "scan-failed scan-failed" "$(PATH="$FFD:$PATH" scan)"
( source "$P/manage-server.sh"; srv_load_lang EN; PATH="$FFD:$PATH"; srv_render_menu ) >"$O" 2>&1
has "java/ 讀不完整時主選單狀態" "$O" "[X] $(tx server.disk.scan-failed)"
has "java/ 讀不完整時主選單下一步" "$O" "$(tx server.next.scan-failed)"
check "java/ 讀不完整時主選單不說有舊檔" 0 "$(grep -cF "$(tx server.disk.legacy)" "$O")"
( source "$P/manage-server.sh"; srv_load_lang EN; PATH="$FFD:$PATH"; srv_status ) >"$O" 2>&1
has "java/ 讀不完整時狀態畫面說明" "$O" "$(ms bash -c 'source "$1"; srv_load_lang EN; t server.status.loose-unknown path "$2"' _ "$P/manage-server.sh" "$SF/java")"
check "java/ 讀不完整時不說沒有 loose class" 0 "$(grep -cF "$(tx server.status.loose-ok)" "$O")"
mkpkg() {  # mkpkg 目錄 built：做一包 agent 不同、建置時間指定的套件
    cp -r "$P" "$1"; printf '%s' "$2" >>"$1/mdc-javapatch-agent.jar"
    local s; s="$(sha "$1/mdc-javapatch-agent.jar")"
    sed -i "s/^agent\t.*/agent\t$s/; s/^version\t.*/version\tv$2/; s/^built\t.*/built\t$2/" "$1/agent-manifest.txt"
}
mkpkg "$TMP/pkg-old" 2000-01-01T00:00; mkpkg "$TMP/pkg-new" 2999-01-01T00:00
bash "$P/uninstall.sh" >/dev/null 2>&1; bash "$TMP/pkg-old/install.sh" >/dev/null 2>&1
check "已裝較舊的建置" "outdated update" "$(scan)"
confirm_no() { ( source "$P/manage-server.sh"; srv_load_lang EN; srv_confirm() { return 1; }; srv_pause() { :; }; srv_do_install ) >"$O" 2>&1; }
confirm_no
check "新包較新時確認畫面不提換回舊建置" 0 "$(grep -cF "$(tx server.confirm.downgrade | sed 's/{.*//')" "$O")"
ms bash -c 'source "$1"; srv_load_lang EN; srv_scan; srv_disk_text' _ "$P/manage-server.sh" >"$O"
has "新建置顯示新舊版本" "$O" "New build ready (v2000-01-01T00:00 -> $ver)"
bash "$P/uninstall.sh" >/dev/null 2>&1; bash "$TMP/pkg-new/install.sh" >/dev/null 2>&1
check "已裝的比這包新" "older older" "$(scan)"
confirm_no
has "已裝的比這包新時確認畫面提醒換回舊建置" "$O" "[!] $(ms bash -c 'source "$1"; srv_load_lang EN; t server.confirm.downgrade old v2999-01-01T00:00 new "$2"' _ "$P/manage-server.sh" "$ver")"
bash "$P/uninstall.sh" >/dev/null 2>&1
mv "$SF/java/projectzomboid.jar" "$TMP/jar.bak"
check "找不到遊戲 jar" "no-jar no-jar" "$(scan)"
mv "$TMP/jar.bak" "$SF/java/projectzomboid.jar"
rm -rf "$TMP"/root/patch-disabled-*

echo "== 啟動方式 =="
launch() ( source "$P/manage-server.sh"; srv_scan; echo "$LAUNCH $GATE" )
check "start-server.sh 直接 exec 啟動閘" "ok $GATE" "$(launch)"
printf '#!/bin/bash\n# exec %s\ncd "$(dirname "$0")" && exec ./ProjectZomboid64 "$@"\n' "$GATE" >"$SF/start-server.sh"
check "註解裡的啟動閘不算、直接開遊戲" "bypass " "$(launch)"
printf '#!/bin/bash\nexec python3 %s/core-launch.py "$@"\n' "$TMP/gate" >"$SF/start-server.sh"
printf 'CONFIG = {\n    "wrapper": "%s",\n}\n' "$GATE" >"$TMP/gate/core-launch.py"
check "經 core-launch.py 的 wrapper" "ok $GATE" "$(launch)"
printf 'CONFIG = {}\n' >"$TMP/gate/core-launch.py"
check "core-launch.py 沒寫 wrapper 時用 PFG_ROOT" "ok $GATE" "$(PFG_ROOT="$TMP/gate" launch)"
check "預設 PFG_ROOT 找不到啟動閘" "no-gate $TMP/root/scripts/pfguard/run-with-pfguard.sh" "$(launch)"
# 路徑含變數或指令代換：不接成 serverfiles 底下的路徑，改看預設位置；預設也沒有就說看不出來
cat >"$SF/start-server.sh" <<'EOF'
#!/bin/bash
exec "${PFG_ROOT}/run-with-pfguard.sh" "$@"
EOF
check "啟動閘路徑寫成 \${PFG_ROOT}：預設位置有就用它" "ok $GATE" "$(PFG_ROOT="$TMP/gate" launch)"
check "啟動閘路徑寫成 \${PFG_ROOT}：預設位置也沒有就說看不出來" "unknown $TMP/root/scripts/pfguard/run-with-pfguard.sh" "$(launch)"
cat >"$SF/start-server.sh" <<'EOF'
#!/bin/bash
exec "$(dirname "$0")/../scripts/pfguard/run-with-pfguard.sh" "$@"
EOF
check "啟動閘路徑寫成 \$(dirname \"\$0\")/..：看不出來" "unknown $TMP/root/scripts/pfguard/run-with-pfguard.sh" "$(launch)"
( source "$P/manage-server.sh"; srv_load_lang EN; srv_render_menu ) >"$O" 2>&1
has "看不出啟動閘時主選單標 [!]" "$O" "[!] $(tx server.launch.unknown)"
( source "$P/manage-server.sh"; srv_load_lang EN; srv_status ) >"$O" 2>&1
has "看不出啟動閘時狀態畫面附上擷取到的原文" "$O" ')/../scripts/pfguard/run-with-pfguard.sh'
printf '#!/bin/bash\nexec "%s" "$@"\n' "$GATE" >"$SF/start-server.sh"
printf '#!/bin/bash\nexec ./ProjectZomboid64\n' >"$GATE"
check "啟動閘太舊（沒有 agent 閘）" "old-gate $GATE" "$(launch)"
printf '#!/bin/bash\nagent="$PFG_AGENT_DIR/mdc-javapatch-agent.jar"\n' >"$GATE"
rm "$SF/start-server.sh"
check "找不到 start-server.sh" "no-launcher " "$(launch)"
printf '#!/bin/bash\nexec "%s" "$@"\n' "$GATE" >"$SF/start-server.sh"
bash "$P/install.sh" >/dev/null 2>&1
check "啟動閘不在時下一步是看啟動方式" "active launch" "$(mv "$GATE" "$GATE.bak"; scan; mv "$GATE.bak" "$GATE")"
check "下一步是看啟動方式時 [3] 上綠色、[1] 青色" "1 1" "$(mv "$GATE" "$GATE.bak"
    m="$( ( source "$P/manage-server.sh"; srv_load_lang EN; COLOR=1; srv_render_menu ) 2>&1)"; mv "$GATE.bak" "$GATE"
    echo "$(grep -c $'\033\\[32m\\[3\\]' <<<"$m") $(grep -c $'\033\\[36m\\[1\\]' <<<"$m")")"

echo "== 這次開服 =="
run() ( source "$P/manage-server.sh"; srv_scan; srv_run_scan; echo "$RUN $RUN_PID" )
PR="$MDC_PROC_ROOT"
check "沒有 /proc 資料、沒有 log" "unknown " "$(run)"
mkdir -p "$PR/100"; echo bash >"$PR/100/comm"
check "有其他程序但沒有遊戲" "not-running " "$(run)"
mkdir -p "$PR/200/fd"; echo ProjectZomboid6 >"$PR/200/comm"
ln -s "$(readlink -f "$SF")" "$PR/200/cwd"
printf 'HOME=/x\0JAVA_TOOL_OPTIONS=-javaagent:%s/mdc-javapatch/mdc-javapatch-agent.jar\0' "$SF" >"$PR/200/environ"
check "環境變數帶了 agent" "loaded 200" "$(run)"
printf 'HOME=/x\0' >"$PR/200/environ"
check "環境變數沒有 agent" "without 200" "$(run)"
rm "$PR/200/environ"; ln -s "$SF/mdc-javapatch/mdc-javapatch-agent.jar" "$PR/200/fd/7"
check "讀不到環境變數、fd 開著 agent" "loaded 200" "$(run)"
rm "$PR/200/fd/7"
printf '[mdc-javagate] AGENT DISARMED: old\r\n\033[0m[mdc-javagate] AGENT ARMED: /x/mdc-javapatch-agent.jar (jar sha256 0c969e5d)\033[0m\r\n' >"$MDC_CONSOLE_LOG"
check "讀不到環境變數時看 console log（ARMED）" "log-armed 200" "$(run)"
printf '[mdc-javagate] AGENT DISARMED: game jar sha mismatch -- launching VANILLA Java\r\n' >>"$MDC_CONSOLE_LOG"
check "console log 最後一次是 DISARMED" "log-disarmed 200" "$(run)"
ms bash -c 'source "$1"; srv_scan; srv_run_scan; echo "$RUN_DETAIL"' _ "$P/manage-server.sh" >"$O"
has "DISARMED 附上原因" "$O" "AGENT DISARMED: game jar sha mismatch -- launching VANILLA Java"
# 每次開服：javagate 行（有安裝才有）→ pfguard 行（STARTUP DISARMED 會 stdout、stderr 各印一行）→ JVM 內 agent 行
logrun() {  # logrun printf 格式：寫 console log 後印「RUN|RUN_DETAIL」
    printf "$1" >"$MDC_CONSOLE_LOG"
    ( source "$P/manage-server.sh"; srv_scan; srv_run_scan; echo "$RUN|$RUN_DETAIL" )
}
JA='[mdc-javagate] AGENT ARMED: /x/mdc-javapatch-agent.jar (jar sha256 0c969e5d)'
PASS='[mdc-pfguard] startup gate PASS: preloading /x/libmdcpfguard.so (tuning entries: 0)'
check "上一次 DISARMED、這次 ARMED" "log-armed|" \
    "$(logrun "[mdc-javagate] AGENT DISARMED: old\n$PASS\nLOG  : General  game\n$JA\n$PASS\n[mdc-agent] ARMED: 5 patched classes\n")"
check "上一次 ARMED、這次沒安裝（沒有 javagate 行）就不算 ARMED" "log-disarmed|" \
    "$(logrun "$JA\n$PASS\nLOG  : General  game\n[mdc-pfguard] STARTUP DISARMED: SHA mismatch\n[mdc-pfguard] STARTUP DISARMED: SHA mismatch\n")"
check "javagate ARMED 但 JVM 內 agent DISARMED" "log-disarmed|[mdc-agent] DISARMED: helper define failed -- running VANILLA Java" \
    "$(logrun "$JA\n$PASS\n\033[0m[mdc-agent] DISARMED: helper define failed -- running VANILLA Java\033[0m\r\n")"
PZEXE='[mdc-agent] DISARMED: projectzomboid.jar not found on java.class.path -- running VANILLA Java'
check "pzexe 小 JVM DISARMED、遊戲 JVM ARMED → 已帶修補" "log-armed|" \
    "$(logrun "$JA\n$PASS\n$PZEXE\nLOG  : General  boot\n[mdc-agent] ARMED: 120 patched classes, 40 helpers defined\n")"
check "pzexe DISARMED、遊戲 JVM 也 DISARMED → 原因是遊戲那行" "log-disarmed|[mdc-agent] DISARMED: helper define failed -- running VANILLA Java" \
    "$(logrun "$JA\n$PASS\n$PZEXE\n[mdc-agent] DISARMED: helper define failed -- running VANILLA Java\n")"
check "kill switch OFF → 沒帶" "log-disarmed|[mdc-agent] OFF (-Dmdc.agent=off) -- running VANILLA Java" \
    "$(logrun "$JA\n$PASS\n$PZEXE\n[mdc-agent] OFF (-Dmdc.agent=off) -- running VANILLA Java\n")"
check "FATAL → 沒帶" "log-disarmed|[mdc-agent] FATAL: defining helpers failed" \
    "$(logrun "$JA\n$PASS\n$PZEXE\n[mdc-agent] FATAL: defining helpers failed\n")"
check "沒有 pfguard 的 log：javagate ARMED 後接 agent DISARMED → 沒帶" "log-disarmed|[mdc-agent] DISARMED: x -- running VANILLA Java" \
    "$(logrun "$JA\n[mdc-agent] DISARMED: x -- running VANILLA Java\n")"
check "沒有 pfguard 的 log：pzexe DISARMED 後遊戲 ARMED → 已帶" "log-armed|" \
    "$(logrun "$JA\n$PZEXE\n[mdc-agent] ARMED: 120 patched classes\n")"
check "開服瞬間 pfguard 之後只有 pzexe 那行時照 javagate（已帶）" "log-armed|" "$(logrun "$JA\n$PASS\n$PZEXE\n")"
check "IGNORED 夾在中間不影響" "log-armed|" \
    "$(logrun "$JA\n$PASS\n$PZEXE\n[mdc-agent] ARMED: 120 patched classes\n[mdc-agent] IGNORED: this agent is in the JVM options more than once\n")"
check "上一次 agent DISARMED 不影響這次" "log-armed|" \
    "$(logrun "$JA\n$PASS\n[mdc-agent] DISARMED: x -- running VANILLA Java\n$JA\n$PASS\n")"
check "javagate 與 pfguard 的 DISARMED 各重複兩行仍算同一次" \
    "log-disarmed|[mdc-javagate] AGENT DISARMED: game jar differs" \
    "$(logrun "$JA\n$PASS\n[mdc-javagate] AGENT DISARMED: game jar differs\r\n[mdc-javagate] AGENT DISARMED: game jar differs\r\n[mdc-pfguard] STARTUP DISARMED: SHA mismatch\r\n[mdc-pfguard] STARTUP DISARMED: SHA mismatch\r\n")"
check "只有一次開服" "log-armed|" "$(logrun "\033[0m$JA\033[0m\r\n$PASS\r\n")"
logrun "$JA\n$PASS\n[mdc-pfguard] STARTUP DISARMED: SHA mismatch\n" >/dev/null
( source "$P/manage-server.sh"; srv_load_lang EN; srv_status ) >"$O" 2>&1
check "沒有原因時不印空白行" "" "$(awk -v p="$MDC_CONSOLE_LOG" 'f { if ($0 ~ /^[[:space:]]+$/) print "blank"; exit } index($0, p) { f = 1 }' "$O")"
has "沒有原因時仍說這次以原版開服" "$O" "$MDC_CONSOLE_LOG"
# FATAL：agent 拒絕半套修補、以 78 結束——狀態歸「沒載入修補」，文案不能說成以原版執行
FATAL='[mdc-agent] FATAL: defining helpers failed (java.lang.LinkageError: x) and restoring the swapped classes failed (java.lang.IllegalStateException: restored 1 of 2): [zombie.Foo] -- refusing to run half patched (exit 78); start without the agent (-Dmdc.agent=off or uninstall.sh)'
logrun "$JA\n$PASS\n$FATAL\n" >/dev/null
( source "$P/manage-server.sh"; srv_load_lang EN; srv_status ) >"$O" 2>&1
has "FATAL 時說上次開服沒載入修補" "$O" "$(ms bash -c 'source "$1"; srv_load_lang EN; t server.status.run-log-disarmed path "$2"' _ "$P/manage-server.sh" "$MDC_CONSOLE_LOG")"
has "FATAL 時附上 FATAL 那行" "$O" "$FATAL"
check "FATAL 時不說以原版執行" 0 "$(grep -ci 'ran without' "$O")"
# /proc 說帶了 agent，但這次開服的 log 說 agent 自己沒啟用：以 log 為準
printf 'HOME=/x\0JAVA_TOOL_OPTIONS=-javaagent:%s/mdc-javapatch/mdc-javapatch-agent.jar\0' "$SF" >"$PR/200/environ"
printf '%s\n%s\n%s\n%s\n' "$JA" "$PASS" "$PZEXE" '[mdc-agent] OFF (-Dmdc.agent=off) -- running VANILLA Java' >"$MDC_CONSOLE_LOG"
check "帶了 agent 但 log 說 OFF 時算沒載入" "log-disarmed 200" "$(run)"
printf '%s\n%s\n%s\n%s\n' "$JA" "$PASS" "$PZEXE" '[mdc-agent] ARMED: 120 patched classes' >"$MDC_CONSOLE_LOG"
check "帶了 agent 且 log 是 ARMED 時算帶了" "loaded 200" "$(run)"
rm "$PR/200/environ"
rm "$PR/200/cwd"; ln -s "$TMP/elsewhere" "$PR/200/cwd"
check "cwd 是別的伺服器就不算" "not-running " "$(run)"
rm -rf "$PR"/* "$MDC_CONSOLE_LOG"

echo "== 選單流程 =="
menu() { ( source "$P/manage-server.sh"; srv_apply_lang; srv_menu ) >"$O" 2>&1; }
bash "$P/uninstall.sh" >/dev/null 2>&1
printf '3\nD\n0\n0\n' | menu; check "狀態與詳細資料後離開" 0 $?
has "主選單顯示下一步" "$O" "Next:   Enter 1 to install"
has "狀態畫面" "$O" "Server patch status"
has "詳細資料印出遊戲 jar 的 SHA-256" "$O" "sha256 $(sha "$SF/java/projectzomboid.jar")"
printf '0\n' | ( source "$P/manage-server.sh"; srv_apply_lang; COLOR=1; srv_menu ) >"$O" 2>&1
has "有顏色時建議的 [1] 上綠色" "$O" $'\033[32m[1]\033[0m Install or update'
check "不用淡色字" 0 "$(grep -c $'\033\\[2m' "$O")"
printf '1\nn\n0\n' | menu
has "取消安裝" "$O" "Cancelled. Nothing was changed."
check "取消後沒有安裝" 0 "$([ -d "$SF/mdc-javapatch" ] && echo 1 || echo 0)"
printf '1\nY\n\n0\n' | menu
has "安裝結果" "$O" "Installed $ver. It loads at the next server start."
check "選單安裝後 agent 就位" "$(sha "$P/mdc-javapatch-agent.jar")" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
printf '1\ny\n\n0\n' | menu
has "同一版不搬" "$O" "This build is already installed. Nothing was moved."
cp "$TMP/pkg-new/mdc-javapatch-agent.jar" "$TMP/pkg-new/agent-manifest.txt" "$P/"
printf '1\nY\n\n0\n' | menu
has "更新確認寫出新舊版本" "$O" "Update the patch $ver -> v2999-01-01T00:00."
has "更新結果" "$O" "Updated to v2999-01-01T00:00."
has "更新結果附上舊包位置" "$O" "Old package moved to: $TMP/root/patch-disabled-"
cp "$R/dist/mdc-javapatch-agent.jar" "$R/dist/agent-manifest.txt" "$P/"
printf 'x' >>"$SF/java/projectzomboid.jar"
printf '1\nY\n\n0\n' | menu
has "閘沒過時翻成玩家語言" "$O" "This package was built for another game jar (game updated?)."
cp "$R/work/projectzomboid.jar" "$SF/java/"
printf '2\nY\n\n0\n' | menu
has "停用結果" "$O" "Disabled. The next server start runs without the patch."
check "停用後沒有安裝目錄" 0 "$([ -d "$SF/mdc-javapatch" ] && echo 1 || echo 0)"
printf '2\n\n0\n' | menu
has "未安裝時停用" "$O" "The patch is not installed; there is nothing to disable."
printf 'x\n0\n' | menu
has "無效輸入" "$O" "Not a choice on the list: x"
printf 'L\n1\n0\n' | menu
has "換成繁中後主選單用繁中" "$O" "Minidoracat 伺服器修補"
check "換語言寫進記住檔" CH "$(cat "$LF")"
printf 'L\nA\n0\n' | (unset LC_ALL LC_MESSAGES LANGUAGE; export LANG=en_US.UTF-8; menu)
check "語言畫面標出記住的目前語言（不是跟隨系統）" 1 "$(grep -cx '目前：繁體中文' "$O")"
check "[A] 刪掉記住檔" 0 "$([ -e "$LF" ] && echo 1 || echo 0)"
: | menu; check "輸入結束（EOF）就離開" 0 $?
printf 'L\n99999999999999999999\n0\n' | menu
check "語言畫面輸入超長數字不印整數錯誤" 0 "$(grep -ci 'integer' "$O")"
has "語言畫面輸入超長數字算無效選項" "$O" "Not a choice on the list: 99999999999999999999"
mkdir -p "$TMP/no-tsv"; cp "$P/manage-server.sh" "$TMP/no-tsv/"
bash "$TMP/no-tsv/manage-server.sh" </dev/null >"$O" 2>&1; check "字串表不在旁邊時結束碼 2" 2 $?
has "字串表不在旁邊時說要重新複製" "$O" "mdc-i18n-server.tsv is missing next to manage-server.sh; copy the whole dist/ folder again."
check "字串表不在旁邊時不印 [鍵名]" 0 "$(grep -c '\[server\.' "$O")"
rm -rf "$TMP/no-tsv"

echo "== 結果代號翻譯 =="
RF="$TMP/rf.txt"
printf 'code\trollback-failed\nold\t/a/patch-disabled-1-update\nnew\t/a/serverfiles/.mdc-javapatch.tmp.9\n' >"$RF"
rep() ( source "$P/manage-server.sh"; srv_load_lang EN; srv_scan; srv_report "$1" "$RF" "$2" "${3:-0}" )
rep rollback-failed /dev/null >"$O"
has "搬回失敗印出舊包位置" "$O" "Old package: /a/patch-disabled-1-update"
has "搬回失敗印出要搬回哪裡" "$O" "Move it back to: $SF/mdc-javapatch"
has "搬回失敗印出新包位置" "$O" "New package: /a/serverfiles/.mdc-javapatch.tmp.9"
rep park-failed /dev/null >"$O"
has "舊包搬不開時說舊包還在原位" "$O" "The installed patch could not be moved aside for the update."
mkdir -p "$SF"; rm -rf "$SF/mdc-javapatch"; : >"$SF/mdc-javapatch"
printf '1\nY\n\n0\n' | menu
has "安裝位置被檔案佔住時報錯，不是報成功" "$O" "[X] "
check "安裝位置被檔案佔住時不印安裝成功" 0 "$(grep -c '^\[OK\] Installed' "$O")"
rm -f "$SF/mdc-javapatch"
echo "boom" >"$TMP/log.txt"; rep "" "$TMP/log.txt" >"$O"
has "沒有結果代號時附上原始輸出" "$O" "    boom"
check "rollback-failed 欄位齊全時不附原始輸出" 0 "$(printf 'old\t/a\nnew\t/b\ncode\trollback-failed\n' >"$RF"; rep rollback-failed "$TMP/log.txt" 1 | grep -c boom)"
check "rollback-failed 缺 new 時附原始輸出" 1 "$(printf 'old\t/a\ncode\trollback-failed\n' >"$RF"; rep rollback-failed "$TMP/log.txt" 1 | grep -c boom)"
check "uninstalled 有 parked、退出碼 0 時不附原始輸出" 0 "$(printf 'parked\t/a\ncode\tuninstalled\n' >"$RF"; rep uninstalled "$TMP/log.txt" 0 | grep -c boom)"
printf 'parked\t/a/patch-disabled-2-uninstall\ncode\tuninstalled\n' >"$RF"; rep uninstalled "$TMP/log.txt" 1 >"$O"
check "成功代號但退出碼不是 0 時附原始輸出" 1 "$(grep -c boom "$O")"
check "成功代號但退出碼不是 0 時不印 [OK]" 0 "$(grep -cF '[OK]' "$O")"
has "成功代號但退出碼不是 0 時說沒能確認" "$O" "[!] $(tx server.result.unconfirmed | head -1)"
has "成功代號但退出碼不是 0 時仍印搬到哪裡" "$O" "/a/patch-disabled-2-uninstall"
check "updated 缺 parked 時附原始輸出" 1 "$(printf 'code\tupdated\n' >"$RF"; rep updated "$TMP/log.txt" 0 | grep -c boom)"
: >"$RF"
rep busy /dev/null >"$O"
has "busy 翻成玩家語言" "$O" "$(tx server.abort.busy)"
rep loose-check /dev/null >"$O"
has "loose-check 翻成玩家語言" "$O" "$(ms bash -c 'source "$1"; srv_load_lang EN; t server.abort.loose-check path "$2"' _ "$P/manage-server.sh" "$SF/java")"

echo "== 確認後安裝被別人改動 =="
bash "$TMP/pkg-new/install.sh" >/dev/null 2>&1
( export MDC_UPDATE=1; source "$P/manage-server.sh"; srv_load_lang EN; srv_scan; srv_run_script install ) >"$O" 2>&1
check "首次安裝（環境繼承 MDC_UPDATE=1）時別人先裝好就中止" 1 $?
check "別人先裝好的包沒被換掉" "$(sha "$TMP/pkg-new/mdc-javapatch-agent.jar")" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
has "別人先裝好時翻成玩家語言" "$O" "$(tx server.abort.installed-meanwhile)"
bash "$P/uninstall.sh" >/dev/null 2>&1
printf 'x' >"$SF/mdc-javapatch"; : >"$RF"
rep exists /dev/null >"$O"
has "安裝位置被檔案佔住時說被佔住" "$O" "Something that is not an install folder is in the way:"
rm -f "$SF/mdc-javapatch"
# srv_confirm 換成「確認的同時別人動了安裝」：測 srv_do_install 真正傳出去的 MDC_EXPECT_OLD
upd_race() {  # upd_race 動作：裝好 pkg-old 後走 [1] 更新，確認當下執行動作
    bash "$TMP/pkg-old/install.sh" >/dev/null 2>&1
    ( source "$P/manage-server.sh"; srv_load_lang EN
      RACE="$1"; srv_confirm() { eval "$RACE"; }; srv_pause() { :; }
      srv_do_install ) >"$O" 2>&1
}
upd_race 'bash "$P/uninstall.sh" >/dev/null 2>&1; bash "$TMP/pkg-new/install.sh" >/dev/null 2>&1'
has "確認後被別人換成另一包時中止" "$O" "$(tx server.abort.changed | head -1)"
check "確認後被別人換上的包沒被換掉" "$(sha "$TMP/pkg-new/mdc-javapatch-agent.jar")" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
bash "$P/uninstall.sh" >/dev/null 2>&1
upd_race 'bash "$P/uninstall.sh" >/dev/null 2>&1'
has "確認後被別人停用時中止" "$O" "$(tx server.abort.changed | head -1)"
check "確認後被別人停用時不說有人裝好" 0 "$(grep -cF "$(tx server.abort.installed-meanwhile | head -1)" "$O")"
check "確認後被別人停用時沒有裝回去" 0 "$([ -e "$SF/mdc-javapatch" ] && echo 1 || echo 0)"
upd_race ':'
has "確認後沒人動時照常更新" "$O" "Updated to $ver."
bash "$P/uninstall.sh" >/dev/null 2>&1
# 已安裝的 agent jar 讀不到（這裡換成資料夾）：選單與 install.sh 都記成 unreadable，[1] 修復要能成功
upd_race 'rm -f "$SF/mdc-javapatch/mdc-javapatch-agent.jar"; mkdir "$SF/mdc-javapatch/mdc-javapatch-agent.jar"'
check "jar 讀不到時確認後被換成資料夾也算 changed" 1 "$(grep -cF "$(tx server.abort.changed | head -1)" "$O")"
bash "$P/uninstall.sh" >/dev/null 2>&1
bash "$TMP/pkg-old/install.sh" >/dev/null 2>&1
rm -f "$SF/mdc-javapatch/mdc-javapatch-agent.jar"; mkdir "$SF/mdc-javapatch/mdc-javapatch-agent.jar"
( source "$P/manage-server.sh"; srv_load_lang EN; srv_confirm() { :; }; srv_pause() { :; }; srv_do_install ) >"$O" 2>&1
has "jar 讀不到時 [1] 修復能成功" "$O" "Updated to $ver."
check "修復後 jar 是新包那一份" "$(sha "$P/mdc-javapatch-agent.jar")" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
bash "$P/uninstall.sh" >/dev/null 2>&1
# 安裝位置是指向資料夾的連結：不算已安裝，走首次安裝，由 install.sh 說位置被佔住
mkdir -p "$TMP/linked-dir"; ln -s "$TMP/linked-dir" "$SF/mdc-javapatch"
( source "$P/manage-server.sh"; srv_load_lang EN; srv_scan; echo "$INSTALLED" ) >"$O" 2>&1
check "安裝位置是連結時不算已安裝" 0 "$(tail -1 "$O")"
( source "$P/manage-server.sh"; srv_load_lang EN; srv_confirm() { :; }; srv_pause() { :; }; srv_do_install ) >"$O" 2>&1
has "安裝位置是連結時說被佔住" "$O" "Something that is not an install folder is in the way:"
check "安裝位置是連結時不說被換掉" 0 "$(grep -cF "$(tx server.abort.changed | head -1)" "$O")"
check "連結指向的資料夾沒被動到" 0 "$(ls -A "$TMP/linked-dir" | wc -l | tr -d ' ')"
rm -f "$SF/mdc-javapatch"; rm -rf "$TMP/linked-dir"
printf '1\nY\n\n0\n' | ( PATH="$FFD:$PATH"; menu )
check "java/ 讀不完整時 [1] 也擋下（沒有安裝）" 0 "$([ -e "$SF/mdc-javapatch" ] && echo 1 || echo 0)"
has "java/ 讀不完整時 [1] 說明原因" "$O" "$(ms bash -c 'source "$1"; srv_load_lang EN; t server.abort.loose-check path "$2"' _ "$P/manage-server.sh" "$SF/java" | head -1)"

echo "== 沒有終端機、參數 =="
bash "$P/manage-server.sh" </dev/null >"$O" 2>&1; check "沒有終端機時結束碼 2" 2 $?
has "沒有終端機時印用法" "$O" "bash manage-server.sh [--lang CODE]"
bash "$P/manage-server.sh" --lang ch </dev/null >"$O" 2>&1
has "--lang ch 用繁中" "$O" "請在終端機執行"
bash "$P/manage-server.sh" --lang xx </dev/null >"$O" 2>&1; check "不認得的語言結束碼 2" 2 $?
has "不認得的語言" "$O" "Unknown language: xx"
bash "$P/manage-server.sh" --help >"$O" 2>&1; check "--help 結束碼 0" 0 $?
bash "$P/manage-server.sh" --help --lang ch >"$O" 2>&1; check "--help 在 --lang 前面結束碼 0" 0 $?
has "--help 在 --lang 前面也用繁中" "$O" "請在終端機執行"
bash "$P/manage-server.sh" --lang ch --help >"$O" 2>&1
has "--help 在 --lang 後面用繁中" "$O" "請在終端機執行"
bash "$P/manage-server.sh" --lang </dev/null >"$O" 2>&1; check "--lang 沒給值結束碼 2" 2 $?
bash "$P/manage-server.sh" --lang= </dev/null >"$O" 2>&1; check "--lang= 空值結束碼 2" 2 $?
bash "$P/manage-server.sh" --lang --help </dev/null >"$O" 2>&1; check "--lang 後面直接接選項算沒給值" 2 $?

rm -rf "$TMP"
echo "---- $pass passed, $fail failed ----"
[ "$fail" -eq 0 ]
