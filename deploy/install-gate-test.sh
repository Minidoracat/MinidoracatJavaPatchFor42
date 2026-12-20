#!/usr/bin/env bash
# install.sh / uninstall.sh 的閘門行為驗證（改動這兩個腳本後必跑）。
#
# 用 dist\ 的產物（mdc-javapatch-agent.jar、agent-manifest.txt）配上 deploy\ 的 install.sh、uninstall.sh，
# 與 work\projectzomboid.jar 在暫存目錄搭一個假的 serverfiles，跑這些情境：
#   A–G：乾淨安裝、uninstall 搬走不刪、遊戲更新後拒裝、payload 損壞拒裝、重複安裝拒裝、舊版 loose class 殘留拒裝
#        （ALLOW_FOREIGN_LOOSE=1 明示放行；java/zombie/mdc 底下的不放行）、42.21 以前的安裝紀錄還在時一律拒裝。
#   H：MDC_UPDATE=1 一步更新（manage-server.sh 用）：未安裝等於安裝、同一版不搬、更新成功、閘沒過舊包不動、
#      換上失敗搬回、搬回也失敗時印出兩條路徑、中斷時搬回；MDC_RESULT_FILE 的結果代號；鎖（假 flock）、
#      MDC_EXPECT_OLD、暫存副本重驗、manifest 重複鍵。
#   I：沒設環境變數時，輸出和最近一個沒有環境變數模式的 git 版本逐位元組相同（本機部署工具會解析這些中文輸出）。
#
#   bash deploy/install-gate-test.sh
#
# 需要 sha256sum（Git Bash 與 WSL 皆有）。先跑過 build.ps1 產生 dist\。
set -u
unset MDC_UPDATE MDC_RESULT_FILE MDC_EXPECT_OLD
R="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
TMP="${TMPDIR:-/tmp}/pzpatch-install-gate-test"
pass=0; fail=0

check() {  # check "名稱" 期望值 實際值
    if [ "$2" = "$3" ]; then echo "PASS  $1"; pass=$((pass+1))
    else echo "FAIL  $1（期望 $2，實際 $3）"; fail=$((fail+1)); fi
}
installed() { [ -f "$SF/mdc-javapatch/mdc-javapatch-agent.jar" ] && echo 1 || echo 0; }
sha() { sha256sum <"$1" 2>/dev/null | cut -d' ' -f1; }

[ -f "$R/dist/mdc-javapatch-agent.jar" ] || { echo "[中止] 找不到 $R/dist/mdc-javapatch-agent.jar——請先跑 build.ps1" >&2; exit 1; }
[ -f "$R/work/projectzomboid.jar" ] || { echo "[中止] 找不到 $R/work/projectzomboid.jar" >&2; exit 1; }

rm -rf "$TMP"; mkdir -p "$TMP/serverfiles/java" "$TMP/pkg"
SF="$TMP/serverfiles"
P="$TMP/pkg"
cp "$R/dist/mdc-javapatch-agent.jar" "$R/dist/agent-manifest.txt" "$P/"
[ ! -f "$R/dist/manifest.txt" ] || cp "$R/dist/manifest.txt" "$P/"
cp "$R/deploy/install.sh" "$R/deploy/uninstall.sh" "$P/"
cp "$R/work/projectzomboid.jar" "$SF/java/projectzomboid.jar"
export PZ_SERVERFILES="$SF"
agent_sha="$(awk -F'\t' '$1 == "agent" { print $2 }' "$P/agent-manifest.txt")"

echo "== A) 乾淨安裝 =="
bash "$P/install.sh" >/dev/null 2>&1; check "乾淨安裝成功" 0 $?
check "agent jar 安裝後 SHA＝agent-manifest" "$agent_sha" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
check "java/ 底下沒有放任何 loose class" 0 "$(find "$SF/java" -name '*.class' | wc -l)"

echo "== B) uninstall 整個目錄搬走、不刪 =="
bash "$P/uninstall.sh" >/dev/null 2>&1; check "uninstall 成功" 0 $?
check "uninstall 後沒有安裝目錄" 0 "$(installed)"
check "agent jar 搬到 patch-disabled-*-uninstall" 1 \
      "$(find "$TMP" -path '*patch-disabled-*-uninstall*/mdc-javapatch-agent.jar' | wc -l)"

echo "== C) 遊戲更新（jar 不同）後拒裝 =="
cp "$R/work/projectzomboid.jar" "$SF/java/projectzomboid.jar"; printf 'x' >>"$SF/java/projectzomboid.jar"
bash "$P/install.sh" >/dev/null 2>&1; check "jar 與建置基準不同時中止" 1 $?
check "中止後沒有安裝目錄" 0 "$(installed)"
cp "$R/work/projectzomboid.jar" "$SF/java/projectzomboid.jar"

echo "== D) payload 損壞拒裝 =="
cp -r "$P" "$TMP/dist-bad"; printf 'x' >>"$TMP/dist-bad/mdc-javapatch-agent.jar"
bash "$TMP/dist-bad/install.sh" >/dev/null 2>&1; check "agent jar SHA 不符時中止" 1 $?
check "中止後沒有安裝目錄" 0 "$(installed)"

echo "== E) 已安裝時再裝一次拒裝（升級要先 uninstall）=="
bash "$P/install.sh" >/dev/null 2>&1; check "第一次安裝成功" 0 $?
bash "$P/install.sh" >/dev/null 2>&1; check "重複安裝中止" 1 $?
bash "$P/uninstall.sh" >/dev/null 2>&1

echo "== F) 舊版 loose class 殘留（fail-closed，ALLOW_FOREIGN_LOOSE=1 明示放行）=="
mkdir -p "$SF/java/zombie/iso"
echo "stale-redirected-caller" >"$SF/java/zombie/iso/IsoGridSquare.class"
bash "$P/install.sh" >/dev/null 2>&1; check "殘留 loose class 時中止" 1 $?
check "中止後沒有安裝目錄" 0 "$(installed)"
ALLOW_FOREIGN_LOOSE=1 bash "$P/install.sh" >/dev/null 2>&1; check "明示放行後安裝成功" 0 $?
bash "$P/uninstall.sh" >/dev/null 2>&1
rm -rf "$SF/java/zombie"

echo "== F2) java/zombie/mdc 的舊 helper 殘留：ALLOW_FOREIGN_LOOSE=1 也不放行（會蓋掉 agent jar 的 helper）=="
mkdir -p "$SF/java/zombie/mdc"
echo "stale-helper" >"$SF/java/zombie/mdc/LogFilter.class"
ALLOW_FOREIGN_LOOSE=1 bash "$P/install.sh" >/dev/null 2>&1; check "zombie/mdc 殘留時明示放行也中止" 1 $?
check "中止後沒有安裝目錄" 0 "$(installed)"
rm -rf "$SF/java/zombie"

echo "== G) 42.21 以前的安裝紀錄還在時一律拒裝 =="
printf 'zombie/mdc/LogFilter.class\t-\t%064d\t0hits\n' 0 >"$SF/java/patch-manifest.txt"
ALLOW_FOREIGN_LOOSE=1 bash "$P/install.sh" >/dev/null 2>&1; check "java/patch-manifest.txt 在時中止" 1 $?
check "中止後沒有安裝目錄" 0 "$(installed)"
rm -f "$SF/java/patch-manifest.txt"

echo "== H) MDC_UPDATE=1 一步更新 =="
RF="$TMP/result.txt"
OUT="$TMP/out.txt"
rf() { awk -F'\t' -v k="$1" '$1 == k { v = $2 } END { print v }' "$RF"; }
parks() { find "$TMP" -maxdepth 1 -name 'patch-disabled-*-update*' | wc -l | tr -d ' '; }
tmps() { find "$SF" -maxdepth 1 -name '.mdc-javapatch.tmp.*' | wc -l | tr -d ' '; }
upd() {  # upd 套件目錄
    : >"$RF"
    MDC_UPDATE=1 MDC_RESULT_FILE="$RF" bash "$1/install.sh" >"$OUT" 2>&1
}

upd "$P"; check "未安裝時 MDC_UPDATE=1 等於安裝" 0 $?
check "結果代號 installed" installed "$(rf code)"
upd "$P"; check "已是同一版時成功結束" 0 $?
check "結果代號 same" same "$(rf code)"
check "同一版時沒有搬動（沒有 park 目錄）" 0 "$(parks)"

N="$TMP/pkg-new"
cp -r "$P" "$N"; printf 'y' >>"$N/mdc-javapatch-agent.jar"
new_sha="$(sha "$N/mdc-javapatch-agent.jar")"
sed -i "s/^agent\t.*/agent\t$new_sha/; s/^version\t.*/version\tnewbuild/" "$N/agent-manifest.txt"

upd "$N"; check "舊包更新到新包成功" 0 $?
check "結果代號 updated" updated "$(rf code)"
check "安裝的是新包" "$new_sha" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
check "舊包搬到結果檔記的 parked 位置" "$agent_sha" "$(sha "$(rf parked)/mdc-javapatch-agent.jar")"
check "park 目錄名是 patch-disabled-*-update" 1 "$(parks)"
check "沒有留下暫存目錄" 0 "$(tmps)"
check "結果檔先寫 parked、最後一行才是 code" "parked code" "$(cut -f1 "$RF" | tr '\n' ' ' | sed 's/ $//')"

printf 'x' >>"$SF/java/projectzomboid.jar"
upd "$P"; check "遊戲 jar 不符時更新中止" 1 $?
check "結果代號 game-jar" game-jar "$(rf code)"
check "閘沒過時已安裝的新包原封不動" "$new_sha" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
check "閘沒過時沒有搬動" 1 "$(parks)"
cp "$R/work/projectzomboid.jar" "$SF/java/projectzomboid.jar"

# 假指令（PATH 最前面）：沒設對應的 FAKE_* 時轉給真的指令。
#   FAKE_MV_MODE  park＝舊包搬走失敗；swap＝暫存目錄換上失敗；both＝換上與搬回都失敗；term＝換上前送 SIGTERM
#   FAKE_CP=corrupt  複製到暫存目錄後把 agent jar 寫壞；FAKE_CP=manifest 只把暫存 manifest 的 jar 值換成另一個合法 hex
#   FAKE_FIND=fail   find 失敗（讀不完整）
#   FAKE_FLOCK       flock 的退出碼（預設 0＝取得鎖）；FAKE_FLOCK_LOG=<檔> 記下 fd 9 開的是什麼
FB="$TMP/fakebin"; mkdir -p "$FB"
cat >"$FB/mv" <<'EOF'
#!/usr/bin/env bash
src="" dst=""
for a in "$@"; do case "$a" in -*) ;; *) if [ -z "$src" ]; then src="$a"; else dst="$a"; fi ;; esac; done
case "${FAKE_MV_MODE:-}" in
    park) case "$src" in */mdc-javapatch) exit 1 ;; esac ;;
    swap) case "$src" in *.mdc-javapatch.tmp.*) exit 1 ;; esac ;;
    both) case "$src" in *.mdc-javapatch.tmp.*) exit 1 ;; esac
          case "$src" in *patch-disabled-*) exit 1 ;; esac ;;
    term) case "$src" in *.mdc-javapatch.tmp.*) kill -TERM "$PPID"; exit 1 ;; esac ;;
esac
exec "$REAL_MV" "$@"
EOF
cat >"$FB/cp" <<'EOF'
#!/usr/bin/env bash
"$REAL_CP" "$@" || exit
dst="${!#}"
if [ -f "$dst/mdc-javapatch-agent.jar" ] && [[ "$dst" == *.mdc-javapatch.tmp.* ]]; then
    case "${FAKE_CP:-}" in
        corrupt) printf 'z' >>"$dst/mdc-javapatch-agent.jar" ;;
        manifest) sed -i "s/^jar\t.*/jar\t$(printf '%064d' 0)/" "$dst/agent-manifest.txt" ;;
    esac
fi
EOF
cat >"$FB/find" <<'EOF'
#!/usr/bin/env bash
[ "${FAKE_FIND:-}" != fail ] || { echo "find: Permission denied" >&2; exit 1; }
exec "$REAL_FIND" "$@"
EOF
cat >"$FB/flock" <<'EOF'
#!/usr/bin/env bash
[ -z "${FAKE_FLOCK_LOG:-}" ] || { echo "$*"; readlink -f "/proc/$$/fd/9"; } >"$FAKE_FLOCK_LOG"
exit "${FAKE_FLOCK:-0}"
EOF
chmod +x "$FB"/*
REAL_MV="$(command -v mv)"; REAL_CP="$(command -v cp)"; REAL_FIND="$(command -v find)"
fake_run() {  # fake_run [--pkg 套件目錄] [--plain] 腳本 VAR=值...：在假指令下跑（預設 MDC_UPDATE=1、套件 $P）
    local pkg="$P" upd=1 script
    [ "$1" != --pkg ] || { pkg="$2"; shift 2; }
    [ "$1" != --plain ] || { upd=; shift; }
    script="$1"; shift
    : >"$RF"
    ( export PATH="$FB:$PATH" REAL_MV REAL_CP REAL_FIND "$@"
      MDC_UPDATE="$upd" MDC_RESULT_FILE="$RF" bash "$pkg/$script" >"$OUT" 2>&1 )
}
fake_upd() { fake_run install.sh FAKE_MV_MODE="$1"; }
same_old() { check "$1：舊包原封不動" "$new_sha" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"; }

fake_run install.sh FAKE_FLOCK=1; check "另一個安裝還在跑時中止" 1 $?
check "結果代號 busy" busy "$(rf code)"
same_old "busy"
check "busy 時沒有搬動" 1 "$(parks)"
fake_run uninstall.sh FAKE_FLOCK=1; check "另一個安裝還在跑時 uninstall 中止" 1 $?
check "uninstall 結果代號 busy" busy "$(rf code)"
same_old "uninstall busy"
fake_run --pkg "$N" install.sh FAKE_FLOCK=0 FAKE_FLOCK_LOG="$TMP/flock.log"; check "取得鎖時照常跑（同一版）" 0 $?
check "取得鎖時結果代號 same" same "$(rf code)"
check "鎖的是唯讀開啟的 serverfiles 資料夾本身（flock -n 9）" "-n 9 $(readlink -f "$SF")" "$(tr '\n' ' ' <"$TMP/flock.log" | sed 's/ $//')"
check "上鎖不留鎖檔" 0 "$(find "$SF" -maxdepth 1 -name '*.lock' | wc -l | tr -d ' ')"
if command -v flock >/dev/null 2>&1; then
    # 子殼持鎖、在裡面跑待測腳本：子殼結束就放鎖，不留背景程序
    ( exec 8<"$SF"; flock -n 8 || exit 99; : >"$RF"
      MDC_UPDATE=1 MDC_RESULT_FILE="$RF" bash "$N/install.sh" >"$OUT" 2>&1 ); check "真的 flock：另一個程序持有鎖時 install 中止" 1 $?
    check "真的 flock：install 結果代號 busy" busy "$(rf code)"
    ( exec 8<"$SF"; flock -n 8 || exit 99; : >"$RF"
      MDC_RESULT_FILE="$RF" bash "$N/uninstall.sh" >"$OUT" 2>&1 ); check "真的 flock：另一個程序持有鎖時 uninstall 中止" 1 $?
    check "真的 flock：uninstall 結果代號 busy" busy "$(rf code)"
    same_old "真的 flock busy"
else
    echo "SKIP  真的 flock 持有鎖時 busy（這台沒有 flock；Linux 上會跑）"
fi

fake_run --pkg "$N" install.sh MDC_EXPECT_OLD="$new_sha"; check "MDC_EXPECT_OLD 相符時照常跑" 0 $?
check "MDC_EXPECT_OLD 相符時結果代號 same" same "$(rf code)"
fake_run install.sh MDC_EXPECT_OLD="$agent_sha"; check "已安裝的不是確認時那一份時中止" 1 $?
check "結果代號 changed" changed "$(rf code)"
same_old "changed"
check "changed 時沒有搬動" 1 "$(parks)"

fake_run install.sh FAKE_CP=manifest; check "只有暫存 manifest 的 jar 值被改（仍是合法 hex）時更新中止" 1 $?
check "暫存 manifest 被改時結果代號 copy-failed" copy-failed "$(rf code)"
same_old "暫存 manifest 被改"
check "暫存 manifest 被改時沒有留下暫存目錄" 0 "$(tmps)"

D="$TMP/pkg-dup"
cp -r "$P" "$D"; printf 'jar\t%s\n' "$(awk -F'\t' '$1 == "jar" { print $2 }' "$P/agent-manifest.txt")" >>"$D/agent-manifest.txt"
fake_run --pkg "$D" install.sh; check "來源 manifest 的 jar 重複時中止" 1 $?
check "jar 重複時結果代號 manifest-bad" manifest-bad "$(rf code)"
same_old "manifest 重複鍵"
cp "$P/agent-manifest.txt" "$D/"; printf 'agent\t%s\n' "$agent_sha" >>"$D/agent-manifest.txt"
fake_run --pkg "$D" install.sh; check "來源 manifest 的 agent 重複時中止" 1 $?
check "agent 重複時結果代號 manifest-bad" manifest-bad "$(rf code)"
# 啟動閘用 IFS=tab read：多的欄位併進值、開頭的 tab 被略過——兩種都要擋
cp "$P/agent-manifest.txt" "$D/"; sed -i 's/^\(jar\t.*\)$/\1\textra/' "$D/agent-manifest.txt"
fake_run --pkg "$D" install.sh; check "jar 列後多一個 tab 欄位時中止" 1 $?
check "jar 列多欄位時結果代號 manifest-bad" manifest-bad "$(rf code)"
cp "$P/agent-manifest.txt" "$D/"; printf '\tjar\t%064d\n' 0 >>"$D/agent-manifest.txt"
fake_run --pkg "$D" install.sh; check "多一列以 tab 開頭的不同 jar 時中止" 1 $?
check "tab 開頭的 jar 列時結果代號 manifest-bad" manifest-bad "$(rf code)"
same_old "manifest 欄位不合"
rm -rf "$D"

fake_run install.sh FAKE_CP=corrupt; check "暫存副本寫壞時更新中止" 1 $?
check "結果代號 copy-failed" copy-failed "$(rf code)"
same_old "copy-failed"
check "copy-failed 時沒有搬動" 1 "$(parks)"
check "copy-failed 時沒有留下暫存目錄" 0 "$(tmps)"

fake_upd park; check "舊包搬不走時更新中止" 1 $?
check "結果代號 park-failed" park-failed "$(rf code)"
same_old "park-failed"
check "park-failed 時沒有留下暫存目錄" 0 "$(tmps)"

fake_run install.sh FAKE_FIND=fail; check "java/ 讀不完整時中止" 1 $?
check "結果代號 loose-check" loose-check "$(rf code)"
same_old "loose-check"
check "loose-check 時保留 find 的錯誤訊息" 1 "$(grep -c 'Permission denied' "$OUT")"

fake_upd swap; check "換上失敗時更新中止" 1 $?
check "結果代號 swap-failed" swap-failed "$(rf code)"
check "換上失敗時舊包已搬回" "$new_sha" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
check "換上失敗時沒有留下 park 目錄" 1 "$(parks)"
check "換上失敗時沒有留下暫存目錄" 0 "$(tmps)"

fake_upd term; check "中斷時更新中止" 1 $?
check "結果代號 interrupted" interrupted "$(rf code)"
check "中斷時舊包已搬回" "$new_sha" "$(sha "$SF/mdc-javapatch/mdc-javapatch-agent.jar")"
check "中斷時沒有留下暫存目錄" 0 "$(tmps)"

fake_upd both; check "換上與搬回都失敗時中止" 1 $?
check "結果代號 rollback-failed" rollback-failed "$(rf code)"
old_at="$(rf old)"; new_at="$(rf new)"
check "印出舊包路徑" 1 "$(grep -cF "舊包：$old_at" "$OUT")"
check "印出新包路徑" 1 "$(grep -cF "新包：$new_at" "$OUT")"
check "舊包在印出的位置" "$new_sha" "$(sha "$old_at/mdc-javapatch-agent.jar")"
check "新包在印出的位置" "$agent_sha" "$(sha "$new_at/mdc-javapatch-agent.jar")"
check "結果檔先寫 old、new，最後一行才是 code" "old new code" "$(cut -f1 "$RF" | tr '\n' ' ' | sed 's/ $//')"
mv -T "$old_at" "$SF/mdc-javapatch"; rm -rf "$new_at"

echo "== H2) 一般模式：暫存副本寫壞時中止、不留安裝目錄 =="
bash "$P/uninstall.sh" >/dev/null 2>&1; check "H2 前先停用成功" 0 $?
fake_run --plain install.sh FAKE_CP=corrupt; check "一般模式暫存副本寫壞時中止" 1 $?
check "一般模式結果代號 copy-failed" copy-failed "$(rf code)"
check "一般模式中止後沒有安裝目錄" 0 "$(installed)"
check "一般模式沒有留下暫存目錄" 0 "$(tmps)"

echo "== I) 沒設環境變數時輸出和舊版逐位元組相同 =="
# 基準：最近一個還沒有 MDC_RESULT_FILE 的 git 版本（commit 後仍比得到；不依賴特定 sha）
old_rev() {
    local h
    for h in $(git -C "$R" log --format=%H -- "deploy/$1" 2>/dev/null); do
        git -C "$R" show "$h:deploy/$1" 2>/dev/null | grep -q MDC_RESULT_FILE || { echo "$h"; return; }
    done
}
ri="$(old_rev install.sh)"; ru="$(old_rev uninstall.sh)"
if [ -z "$ri" ] || [ -z "$ru" ]; then
    check "找得到 install.sh／uninstall.sh 的舊版（要 git）" 1 0
else
    OLD="$TMP/old"; C="$TMP/cmp"; mkdir -p "$OLD"
    git -C "$R" show "$ri:deploy/install.sh" >"$OLD/install.sh"
    git -C "$R" show "$ru:deploy/uninstall.sh" >"$OLD/uninstall.sh"
    cp -r "$P" "$C"
    reset_sf() {
        rm -rf "$SF/mdc-javapatch" "$TMP"/patch-disabled-* "$SF"/patch-disabled-*
        cp "$R/work/projectzomboid.jar" "$SF/java/projectzomboid.jar"
    }
    run_v() {  # run_v new|old 腳本 情境名：同一個目錄執行，訊息裡的路徑才相同
        if [ "$1" = new ]; then cp "$R/deploy/$2" "$C/$2"; else cp "$OLD/$2" "$C/$2"; fi
        bash "$C/$2" >"$TMP/$3.$1.out" 2>"$TMP/$3.$1.err"
        echo "exit $?" >>"$TMP/$3.$1.out"
        sed -i 's/patch-disabled-[0-9TZ]*-uninstall/patch-disabled-STAMP-uninstall/g' "$TMP/$3.$1.out" "$TMP/$3.$1.err"
    }
    same() { cmp -s "$TMP/$1.new.out" "$TMP/$1.old.out" && cmp -s "$TMP/$1.new.err" "$TMP/$1.old.err"; check "預設輸出逐位元組相同：$2" 0 $?; }
    for v in new old; do reset_sf; run_v $v install.sh i1; done; same i1 "乾淨安裝"
    for v in new old; do reset_sf; bash "$P/install.sh" >/dev/null 2>&1; run_v $v install.sh i2; done; same i2 "重複安裝中止"
    for v in new old; do reset_sf; printf 'x' >>"$SF/java/projectzomboid.jar"; run_v $v install.sh i3; done; same i3 "遊戲 jar 不符"
    for v in new old; do
        reset_sf; mv "$C/mdc-javapatch-agent.jar" "$TMP/agent.bak"; run_v $v install.sh i4; mv "$TMP/agent.bak" "$C/mdc-javapatch-agent.jar"
    done; same i4 "缺 agent jar"
    for v in new old; do reset_sf; mkdir -p "$SF/java/zombie/iso"; : >"$SF/java/zombie/iso/X.class"; run_v $v install.sh i5; rm -rf "$SF/java/zombie"; done
    same i5 "loose class 中止"
    for v in new old; do reset_sf; bash "$P/install.sh" >/dev/null 2>&1; run_v $v uninstall.sh u1; done; same u1 "uninstall 成功"
    for v in new old; do reset_sf; run_v $v uninstall.sh u2; done; same u2 "uninstall 未安裝"
    check "uninstall 成功訊息仍可被 deploy.sh 的 sed 解析" 1 \
          "$(sed -n 's/^已移除：.* → \(.*\)；下次開服恢復原版$/\1/p' "$TMP/u1.new.out" | grep -c 'patch-disabled-STAMP-uninstall')"
fi

rm -rf "$TMP"
echo "---- $pass passed, $fail failed ----"
[ "$fail" -eq 0 ]
