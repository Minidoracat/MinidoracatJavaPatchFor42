#!/usr/bin/env bash
# install.sh — 在 PZ 伺服器安裝修補（與 mdc-javapatch-agent.jar、agent-manifest.txt 同目錄執行）
#
# 42.22 起 projectzomboid.jar 簽章，修補不再是 java/ 底下的 loose class（同一個 package 的 class 簽章者不同，
# JVM 丟 SecurityException）。整包修補是一個 Java agent jar，裝到 <serverfiles>/mdc-javapatch/；開服時啟動閘
# （run-with-pfguard.sh）驗過 SHA 才以 -javaagent 帶進遊戲 JVM，agent 在官方 class 載入時換成手術後的 bytes。
#
# 三道閘（全過才動正式目錄，fail-closed）：
#   1) payload：agent jar 的 SHA256 與 agent-manifest.txt 一致
#   2) 同源：伺服器 jar 的 SHA256 等於建置基準——遊戲更新過即拒裝
#   3) 衝突：已有安裝（升級請先 uninstall.sh）、舊版 loose class 安裝還在、或 java/ 底下有不明 loose class 即拒裝
# 生效時機：下次開服（console 印 [mdc-javagate] AGENT ARMED 與 [mdc-agent] ARMED）。移除：uninstall.sh。
#
# 環境變數模式（manage-server.sh 用；沒設時行為與輸出和以前相同）：
#   MDC_UPDATE=1        一步更新：三道閘照跑，只略過「已有安裝」；新包先寫到暫存目錄，舊包 mv -T 到
#                       patch-disabled-<UTC>-update/、新包 mv -T 就位；任一步失敗或中斷就把舊包搬回。已是同一版就不搬。
#   MDC_EXPECT_OLD=<sha256|none|unreadable> 使用者確認更新時看到的已安裝 agent jar（編碼見 jar_id）：取得鎖後
#                       $DEST 不是一般資料夾或 jar 不是這一份就中止（code changed），免得換掉別人在確認後改過的安裝。
#   MDC_RESULT_FILE=<檔> 附加寫入「鍵<TAB>值」：搬動的路徑（parked、old、new）先寫，code（結果代號）最後寫。
# 有 flock 時鎖住 <serverfiles> 資料夾本身（唯讀開啟，不留鎖檔）和 uninstall.sh 互斥，另一個還在跑就中止（code busy）。
set -euo pipefail
SF="${PZ_SERVERFILES:-/home/pzserver/serverfiles}"
HERE="$(dirname "$(readlink -f "$0")")"
JAR="$SF/java/projectzomboid.jar"
DEST="$SF/mdc-javapatch"
AGENT="$HERE/mdc-javapatch-agent.jar"
AMF="$HERE/agent-manifest.txt"

# 結果檔：輔助欄位（parked、old、new）先寫，code 最後寫——讀到 code 就代表前面的欄位都在
result() { [ -z "${MDC_RESULT_FILE:-}" ] || printf '%s\t%s\n' "$1" "$2" 2>/dev/null >>"$MDC_RESULT_FILE" || true; }
abort() { result code "$1"; shift; echo "[中止] $*" >&2; exit 1; }
field() { awk -F'\t' -v k="$1" '$1 == k { sub(/\r$/, "", $2); print $2; exit }' "${2:-$AMF}"; }   # 只給顯示用（version、patched）
# agent jar 的身分（manage-server.sh 的 srv_jar_id 同一規則）：不存在且不是連結 → none；不是可讀的一般檔或算不出
# sha256 → unreadable；否則 64 位 hex
jar_id() {
    local s
    if [ ! -e "$1" ] && [ ! -L "$1" ]; then echo none; return; fi
    if [ -f "$1" ] && [ -r "$1" ] && s="$(sha256sum <"$1" 2>/dev/null)" && [[ "${s%% *}" =~ ^[0-9a-f]{64}$ ]]; then
        echo "${s%% *}"
    else
        echo unreadable
    fi
}
# 讀 agent-manifest.txt 的方式和啟動閘（run-with-pfguard.sh 的 agentgate_verify）完全相同：逐行 IFS=tab read、
# 去掉 CR、同名鍵取最後一筆。另數 agent、jar 各出現幾次。結果放在 gm_agent gm_jar gm_n_agent gm_n_jar。
gate_manifest() {
    local key value
    gm_agent=""; gm_jar=""; gm_n_agent=0; gm_n_jar=0
    while IFS=$'\t' read -r key value || [[ -n "${key}" ]]; do
        value="${value%$'\r'}"
        case "${key}" in
            agent) gm_agent="${value}"; gm_n_agent=$((gm_n_agent + 1)) ;;
            jar) gm_jar="${value}"; gm_n_jar=$((gm_n_jar + 1)) ;;
        esac
    done <"$1"
}
# 預檢與就位前共用的欄位條件：agent、jar 各剛好一列，值是 64 位小寫 hex
gate_manifest_ok() {
    gate_manifest "$1" && [ "$gm_n_agent" = 1 ] && [ "$gm_n_jar" = 1 ] \
        && [[ "$gm_agent" =~ ^[0-9a-f]{64}$ && "$gm_jar" =~ ^[0-9a-f]{64}$ ]]
}

# 互斥：同一個 serverfiles 一次只跑一個 install／uninstall（有 flock 才鎖；Linux 的 util-linux 有）。
# 鎖 serverfiles 資料夾本身、唯讀開啟：不留鎖檔，換一個管理帳號跑也不會因鎖檔權限打不開。
if command -v flock >/dev/null 2>&1 && [ -d "$SF" ]; then
    exec 9<"$SF" || { echo "[中止] 無法開啟 $SF 上鎖" >&2; exit 1; }
    flock -n 9 || abort busy "另一個安裝或停用正在進行（鎖在 $SF）——等它結束再試，沒有改動任何檔案"
fi
if [ -n "${MDC_EXPECT_OLD:-}" ]; then
    { [ -d "$DEST" ] && [ ! -L "$DEST" ] && [ "$(jar_id "$DEST/mdc-javapatch-agent.jar")" = "$MDC_EXPECT_OLD" ]; } \
        || abort changed "$DEST 和確認時不同——別人在確認後換掉或停用了已安裝的包，沒有改動任何檔案"
fi

[ -f "$JAR" ] || abort jar-missing "找不到 $JAR"
[ -f "$AGENT" ] || abort package-missing "找不到 $AGENT"
[ -f "$AMF" ] || abort package-missing "找不到 $AMF"
gate_manifest_ok "$AMF" || abort manifest-bad "$AMF 格式不符"
agent_sha="$gm_agent"
base_sha="$gm_jar"

echo "== 1/3 payload preflight（產物完整性）=="
live="$(sha256sum <"$AGENT" | cut -d' ' -f1)"
[ "$live" = "$agent_sha" ] || abort agent-sha "agent jar SHA 與 agent-manifest.txt 不符（傳輸損壞／混用 build？）"
echo "OK  mdc-javapatch-agent.jar ${agent_sha:0:8}"

echo "== 2/3 同源驗證（伺服器 jar 等於建置基準）=="
live="$(sha256sum <"$JAR" | cut -d' ' -f1)"
[ "$live" = "$base_sha" ] || abort game-jar "伺服器 jar ${live:0:8} 與修補建置基準 ${base_sha:0:8} 不同（遊戲已更新？）——請重新建置修補"
echo "OK  projectzomboid.jar ${base_sha:0:8}"

echo "== 3/3 衝突檢查 =="
update=0
if [ "${MDC_UPDATE:-0}" = 1 ] && [ -d "$DEST" ] && [ ! -L "$DEST" ]; then
    update=1
else
    { [ -e "$DEST" ] || [ -L "$DEST" ]; } && abort exists "已有安裝 $DEST——升級請先 bash uninstall.sh"
fi
[ -e "$SF/java/patch-manifest.txt" ] && abort legacy "42.21 以前的 loose class 安裝還在（java/patch-manifest.txt）——先用那一版的 uninstall.sh 移除"
# 不明 loose class（fail-closed）：簽章 jar 之下，遊戲 package 裡的 loose class 會讓 JVM 丟 SecurityException；
# 確認來源無害時以 ALLOW_FOREIGN_LOOSE=1 明示放行。java/zombie/mdc/ 底下的不放行：那是我方舊版的 helper，classpath
# 上 java/. 排在 agent jar 前面，會蓋掉新 helper，agent 開服時看到就整包不啟用。
# find 失敗（權限等）不能當成零個：讀不完整就中止
foreign="$(find "$SF/java" -name '*.class' | sed "s|^$SF/java/||")" \
    || abort loose-check "無法完整讀取 $SF/java 檢查 loose class（權限？）——沒有改動任何檔案"
if [ -n "$foreign" ]; then
    echo "[中止] java/ 底下有 loose class：" >&2
    echo "$foreign" | head -20 | sed 's/^/    /' >&2
    if echo "$foreign" | grep -q '^zombie/mdc/'; then
        echo "       java/zombie/mdc/ 底下是我方舊版殘留，agent 看到就整包不啟用（ALLOW_FOREIGN_LOOSE 不放行）→ 用該版的 uninstall.sh 移除，或確認後搬走，再重試" >&2
        result code loose-mdc
        exit 1
    fi
    if [ "${ALLOW_FOREIGN_LOOSE:-0}" != "1" ]; then
        echo "       我方舊版殘留 → 用該版的 uninstall.sh 移除後重試；確認無害 → ALLOW_FOREIGN_LOOSE=1 bash install.sh" >&2
        result code loose-foreign
        exit 1
    fi
    echo "[警告] ALLOW_FOREIGN_LOOSE=1 已明示放行（其中若有與修補的 class 同名的檔，agent 開服時仍會整包不啟用）" >&2
fi
echo "OK  無衝突"

if [ "$update" = 1 ] && cmp -s "$AMF" "$DEST/agent-manifest.txt" \
    && [ "$(sha256sum <"$DEST/mdc-javapatch-agent.jar" 2>/dev/null | cut -d' ' -f1)" = "$agent_sha" ]; then
    result code same
    echo "已是同一版（版本 $(field version)），沒有搬動任何檔案"
    exit 0
fi

# 先寫到同一個檔案系統的暫存目錄，再一次改名成 $DEST：啟動閘不會看到裝到一半的目錄
tmp="$SF/.mdc-javapatch.tmp.$$"
if [ "$update" = 1 ]; then
    base="$(dirname "$SF")"
    # rename(2) 只在同一個檔案系統內原子；不同就留在 serverfiles 底下（同 uninstall.sh）
    [ "$(stat -c %d "$base" 2>/dev/null)" = "$(stat -c %d "$SF")" ] || base="$SF"
    stamp="$(date -u +%Y%m%dT%H%M%SZ)"
    park="$base/patch-disabled-$stamp-update"
    n=0
    while [ -e "$park" ] || [ -L "$park" ]; do
        n=$((n + 1))
        park="$base/patch-disabled-$stamp-update.$n"
    done
    echo "== 更新（舊包搬到 $park，新包換上）=="
    # upd_state：0＝舊包在原位，1＝舊包已搬走、新包還沒就位，2＝新包已就位
    upd_state=0
    upd_why=copy-failed
    upd_exit() {
        trap '' INT TERM HUP   # 復原期間忽略訊號，免得搬回做到一半又被打斷
        trap - EXIT
        set +e
        # 訊號在 mv 完成後、記錄狀態前到：依實際檔案補正狀態
        if [ "$upd_state" = 0 ] && [ ! -e "$DEST" ] && [ -d "$park" ]; then upd_state=1; fi
        if [ "$upd_state" = 1 ] && [ ! -e "$tmp" ] && [ -d "$DEST" ]; then upd_state=2; fi
        case "$upd_state" in
            0)
                rm -rf "$tmp" || true
                result code "$upd_why"
                echo "[中止] 更新失敗（$upd_why）：舊包沒有動，仍在 $DEST" >&2
                ;;
            1)
                if [ ! -e "$DEST" ] && [ ! -L "$DEST" ] && mv -T "$park" "$DEST"; then
                    rm -rf "$tmp" || true
                    result code "$upd_why"
                    echo "[中止] 新包換不上（$upd_why）：舊包已搬回 $DEST" >&2
                else
                    result old "$park"
                    result new "$tmp"
                    result code rollback-failed
                    echo "[中止] 新包換不上（$upd_why），舊包也搬不回去；下次開服會以原版啟動，要人工處理：" >&2
                    echo "       舊包：$park → 搬回 $DEST" >&2
                    echo "       新包：$tmp" >&2
                fi
                ;;
            2)
                result parked "$park"
                result code updated
                echo "舊包：$park"
                exit 0
                ;;
        esac
        exit 1
    }
    trap upd_exit EXIT
    trap 'upd_why=interrupted; exit 1' INT TERM HUP
else
    echo "== 安裝 =="
fi
rm -rf "$tmp"
mkdir "$tmp"
cp "$AGENT" "$AMF" "$tmp/"
[ ! -f "$HERE/manifest.txt" ] || cp "$HERE/manifest.txt" "$tmp/"
# 就位前用同一套讀法與條件重驗暫存目錄裡的副本：複製途中被截斷或寫壞的包不換上去
if [ "$(jar_id "$tmp/mdc-javapatch-agent.jar")" != "$agent_sha" ] \
    || ! gate_manifest_ok "$tmp/agent-manifest.txt" || [ "$gm_agent" != "$agent_sha" ] || [ "$gm_jar" != "$base_sha" ]; then
    if [ "$update" = 1 ]; then
        upd_why=copy-failed
        exit 1
    fi
    rm -rf "$tmp"
    abort copy-failed "暫存目錄 $tmp 裡的 agent jar 或 agent-manifest.txt 和原檔不符（複製失敗？）——沒有改動任何檔案"
fi
chmod 755 "$tmp"
chmod 644 "$tmp"/*
chown -R pzserver:pzserver "$tmp" 2>/dev/null || true
if [ "$update" = 1 ]; then
    upd_why=park-failed
    mv -T "$DEST" "$park" || exit 1
    upd_state=1
    upd_why=swap-failed
    mv -T "$tmp" "$DEST" || exit 1
    upd_state=2
    trap - EXIT INT TERM HUP
    result parked "$park"
    result code updated
    echo "已更新：$(field patched) 個修補 class 的 agent（版本 $(field version)）；下次開服生效"
    echo "舊包：$park"
    exit 0
fi
mv -T "$tmp" "$DEST"
result code installed

echo "已安裝：$(field patched) 個修補 class 的 agent（版本 $(field version)）；下次開服生效"
echo "移除：bash uninstall.sh（$DEST 整個搬走）"
