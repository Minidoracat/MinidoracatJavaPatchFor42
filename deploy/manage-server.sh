#!/usr/bin/env bash
# manage-server.sh — 服主選單：安裝或更新、停用、檢查伺服器修補（與 install.sh、uninstall.sh、agent jar、
# mdc-i18n-server.tsv 同目錄執行）。
#
# 只呼叫現有腳本：[1] MDC_UPDATE=1 bash install.sh（三道閘照跑，已安裝時一步更新、失敗搬回舊包）、
# [2] bash uninstall.sh（整個目錄搬到 patch-disabled-*，不刪檔）、[3] 唯讀狀態。不改 JVM 參數、不切 -Dmdc.*、
# 不重啟伺服器。沒有終端機時印用法就結束。install.sh／uninstall.sh 照舊可以不經選單執行。
#
#   bash manage-server.sh [--lang CODE]
#
# 路徑：PZ_SERVERFILES（同 install.sh，預設 /home/pzserver/serverfiles）、PFG_ROOT（同 run-with-pfguard.sh；
# start-server.sh 沒寫明啟動閘路徑時才用，預設 <serverfiles 上一層>/scripts/pfguard）、MDC_CONSOLE_LOG
# （LinuxGSM console log，預設 <serverfiles 上一層>/log/console/pzserver-console.log）、MDC_PROC_ROOT（預設 /proc）。
set -uo pipefail

HERE="$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")"
CODES="CH CN EN JP KO RU ES PTBR TR FR PL DE"
CR=$'\r'   # "$(… "${v%$'\r'}" …)" 裡的 $'\r' 不會展開，改用變數
COLOR=0
LANG_ARG=""      # --lang 的值（空＝沒指定）
CUR_LANG=EN
LANG_MODE=auto   # arg｜saved｜auto
LANG_SKIP_SAVED=0  # [A] 刪不掉記住檔時，本次仍跟隨系統
declare -A MSG=()

# ---- 字串 ------------------------------------------------------------------------------------------

# 先載 EN 再疊所選語言；值裡的 \n、\\ 用 printf %b 還原。檔案讀不到時每句都顯示 [鍵名]（main 一開始就擋下這種情況）。
srv_load_lang() {
    local want code key val langs=(EN)
    MSG=()
    [ "$1" = EN ] || langs+=("$1")
    [ -r "$HERE/mdc-i18n-server.tsv" ] || return 0
    for want in "${langs[@]}"; do
        while IFS=$'\t' read -r code key val; do
            [ "$code" = "$want" ] || continue
            printf -v "MSG[$key]" '%b' "${val%"$CR"}"
        done <"$HERE/mdc-i18n-server.tsv"
    done
}

# t 鍵 [名稱 值]...：由左到右掃一次代換 {名稱}，代入的值不再被代換（值裡有 {new} 之類的字照原樣印）
t() {
    local s="${MSG[$1]-[$1]}" out="" tok
    local -A val=()
    shift
    while [ $# -ge 2 ]; do
        val["$1"]="$2"
        shift 2
    done
    while [[ "$s" == *"{"* ]]; do
        out+="${s%%"{"*}"
        s="${s#*"{"}"
        tok="${s%%"}"*}"
        if [[ "$s" == *"}"* && -n "$tok" && -n "${val[$tok]+x}" ]]; then
            out+="${val[$tok]}"
            s="${s#*"}"}"
        else
            out+="{"
        fi
    done
    printf '%s\n' "$out$s"
}

srv_mark() {  # srv_mark 變數 OK|!|X|i
    local c
    case "$2" in OK) c=32 ;; '!') c=33 ;; X) c=31 ;; *) c=36 ;; esac
    if [ "$COLOR" = 1 ]; then printf -v "$1" '\033[%sm[%s]\033[0m' "$c" "$2"; else printf -v "$1" '[%s]' "$2"; fi
}

# say 縮排 標記 文字：多行文字的續行對齊到標記後面
say() {
    local ind="$1" mark="$2" text="$3" head="$1" pad="$1" line m
    if [ -n "$mark" ]; then
        srv_mark m "$mark"
        head="$ind$m "
        printf -v pad '%*s' $((${#ind} + ${#mark} + 3)) ''
    fi
    while IFS= read -r line; do
        printf '%s%s\n' "$head" "$line"
        head="$pad"
    done <<<"$text"
}

srv_lang_name() {
    case "$1" in
        CH) t 'lang.name.ch' ;; CN) t 'lang.name.cn' ;; EN) t 'lang.name.en' ;; JP) t 'lang.name.jp' ;;
        KO) t 'lang.name.ko' ;; RU) t 'lang.name.ru' ;; ES) t 'lang.name.es' ;; PTBR) t 'lang.name.ptbr' ;;
        TR) t 'lang.name.tr' ;; FR) t 'lang.name.fr' ;; PL) t 'lang.name.pl' ;; DE) t 'lang.name.de' ;;
    esac
}

# ---- 語言偵測 ---------------------------------------------------------------------------------------
# shortcut: Linux 偵測與 deploy-client/sh/lang.sh 重複約 20 行——伺服器只拿 dist/，不帶客戶端腳本；兩邊都跑
#           i18n/installer/detect-cases.tsv，改規則時兩邊一起改。伺服器不看遊戲設定，「只知道是中文」一律 CH。

# 單一標籤 → 12 語代碼；ZH＝只知道是中文；對不到印空字串
srv_tag_lang() {
    local tag="${1%%[.@]*}"
    tag="${tag//_/-}"
    case "${tag,,}" in
        zh-hant | zh-hant-* | zh-tw | zh-tw-* | zh-hk | zh-hk-* | zh-mo | zh-mo-*) echo CH ;;
        zh-hans | zh-hans-* | zh-cn | zh-cn-* | zh-sg | zh-sg-*) echo CN ;;
        zh | zh-*) echo ZH ;;
        en | en-*) echo EN ;; ja | ja-*) echo JP ;; ko | ko-*) echo KO ;; ru | ru-*) echo RU ;;
        es | es-*) echo ES ;; pt | pt-*) echo PTBR ;; tr | tr-*) echo TR ;; fr | fr-*) echo FR ;;
        pl | pl-*) echo PL ;; de | de-*) echo DE ;;
    esac
}

# 依序的標籤清單 → 第一個對得到的代碼（ZH→CH），整串都對不到 → EN
srv_list_lang() {
    local tag c
    for tag in "$@"; do
        c="$(srv_tag_lang "$tag")"
        [ -n "$c" ] || continue
        [ "$c" != ZH ] || c=CH
        echo "$c"
        return
    done
    echo EN
}

# LC_ALL、LC_MESSAGES、LANG 第一個非空值；C／POSIX／空 → EN（不看 LANGUAGE）；否則 LANGUAGE 清單再接那個值
srv_system_lang() {
    local v="${LC_ALL:-}" list=()
    [ -n "$v" ] || v="${LC_MESSAGES:-}"
    [ -n "$v" ] || v="${LANG:-}"
    case "${v%%[.@]*}" in '' | C | POSIX) echo EN; return ;; esac
    [ -z "${LANGUAGE:-}" ] || IFS=: read -r -a list <<<"$LANGUAGE"
    srv_list_lang ${list[@]+"${list[@]}"} "$v"
}

srv_lang_file() { printf '%s\n' "${XDG_CONFIG_HOME:-${HOME:-}/.config}/minidoracat-patches/lang"; }

# 參數值或記住檔的內容 → 代碼；zh／en 是舊值；無效回 1
srv_norm_code() {
    local c="${1^^}"
    case "$c" in ZH) c=CH ;; esac
    case " $CODES " in *" $c "*) echo "$c" ;; *) return 1 ;; esac
}

# --lang ＞ 記住的語言 ＞ 系統 ＞ EN；設定 CUR_LANG、LANG_MODE 並載入字串
srv_apply_lang() {
    local c="" saved=""
    if [ -n "$LANG_ARG" ] && [ "${LANG_ARG,,}" != auto ] && c="$(srv_norm_code "$LANG_ARG")"; then
        LANG_MODE=arg
    elif [ "$LANG_SKIP_SAVED" != 1 ] && [ -r "$(srv_lang_file)" ] && { IFS= read -r saved <"$(srv_lang_file)" || [ -n "$saved" ]; } \
        && c="$(srv_norm_code "${saved%"$CR"}")"; then
        LANG_MODE=saved
    else
        c="$(srv_system_lang)"
        LANG_MODE=auto
    fi
    CUR_LANG="$c"
    srv_load_lang "$c"
}

# [L] 選了語言：寫進記住檔（寫不進去就只在本次有效）
srv_lang_set() {
    local f
    f="$(srv_lang_file)"
    mkdir -p "$(dirname "$f")" 2>/dev/null && printf '%s\n' "$1" 2>/dev/null >"$f"
    LANG_ARG="$1"
    LANG_SKIP_SAVED=0
    srv_apply_lang
}

# [A] 跟隨系統：刪掉記住檔；刪不掉就只在本次略過它
srv_lang_auto() {
    local f
    f="$(srv_lang_file)"
    rm -f "$f" 2>/dev/null
    if [ -e "$f" ] || [ -L "$f" ]; then LANG_SKIP_SAVED=1; fi
    LANG_ARG=""
    srv_apply_lang
}

# ---- 判斷（主選單與 [3] 共用；只讀）------------------------------------------------------------------

sha_of() { [ -r "$1" ] && sha256sum <"$1" 2>/dev/null | cut -d' ' -f1; }
# agent jar 的身分（install.sh 的 jar_id 同一規則，更新時當 MDC_EXPECT_OLD 傳過去）：不存在且不是連結 → none；
# 不是可讀的一般檔或算不出 sha256 → unreadable；否則 64 位 hex
srv_jar_id() {
    local s
    if [ ! -e "$1" ] && [ ! -L "$1" ]; then echo none; return; fi
    if [ -f "$1" ] && [ -r "$1" ] && s="$(sha256sum <"$1" 2>/dev/null)" && [[ "${s%% *}" =~ ^[0-9a-f]{64}$ ]]; then
        echo "${s%% *}"
    else
        echo unreadable
    fi
}
field_of() { [ -r "$2" ] && awk -F'\t' -v k="$1" '$1 == k { sub(/\r$/, "", $2); print $2; exit }' "$2"; }

# 設定：SF DEST JAR GAME_SHA PKG_* INST_* LEGACY LOOSE DISK DISK_MARK LAUNCH LAUNCH_MARK GATE LAUNCHER CORE NEXT
srv_scan() {
    SF="${PZ_SERVERFILES:-/home/pzserver/serverfiles}"
    DEST="$SF/mdc-javapatch"
    JAR="$SF/java/projectzomboid.jar"
    GAME_SHA="$(sha_of "$JAR")"

    PKG_AMF="$HERE/agent-manifest.txt"
    PKG_VER="$(field_of version "$PKG_AMF")"
    PKG_BUILT="$(field_of built "$PKG_AMF")"
    PKG_AGENT="$(field_of agent "$PKG_AMF")"
    PKG_BASE="$(field_of jar "$PKG_AMF")"
    PKG_OK=0
    [[ "$PKG_AGENT" =~ ^[0-9a-f]{64}$ ]] && [ "$(sha_of "$HERE/mdc-javapatch-agent.jar")" = "$PKG_AGENT" ] && PKG_OK=1

    INSTALLED=0
    [ -d "$DEST" ] && [ ! -L "$DEST" ] && INSTALLED=1   # 和 install.sh 相同：連結不算安裝（由 install.sh 報位置被佔住）
    INST_AMF="$DEST/agent-manifest.txt"
    INST_VER="$(field_of version "$INST_AMF")"
    INST_BUILT="$(field_of built "$INST_AMF")"
    INST_AGENT="$(field_of agent "$INST_AMF")"
    INST_BASE="$(field_of jar "$INST_AMF")"
    INST_JAR_ID="$(srv_jar_id "$DEST/mdc-javapatch-agent.jar")"   # 畫面上的版本和更新時要求的舊包出自這一次掃描
    INST_OK=0
    [[ "$INST_AGENT" =~ ^[0-9a-f]{64}$ ]] && [ "$INST_JAR_ID" = "$INST_AGENT" ] && INST_OK=1

    LEGACY=0
    [ -e "$SF/java/patch-manifest.txt" ] && LEGACY=1
    # find 讀不完整（權限等）不能當成零個：LOOSE=unknown，和有 loose class 一樣擋下
    local list
    LOOSE=0
    if [ -d "$SF/java" ]; then
        if list="$(find "$SF/java" -name '*.class' 2>/dev/null)"; then
            [ -z "$list" ] || LOOSE="$(printf '%s\n' "$list" | wc -l | tr -d ' ')"
        else
            LOOSE=unknown
        fi
    fi

    if [ -z "$GAME_SHA" ]; then DISK=no-jar; DISK_MARK=X
    elif [ "$LEGACY" = 1 ] || { [ "$LOOSE" != unknown ] && [ "$LOOSE" != 0 ]; }; then DISK=legacy; DISK_MARK=X
    elif [ "$LOOSE" = unknown ]; then DISK=scan-failed; DISK_MARK=X
    elif [ "$INSTALLED" = 0 ]; then DISK=none; DISK_MARK=i
    elif [ "$INST_OK" = 0 ]; then DISK=broken; DISK_MARK=X
    elif [ "$GAME_SHA" != "$INST_BASE" ]; then DISK=game-changed; DISK_MARK='!'
    elif [ "$PKG_OK" = 1 ] && [ "$PKG_AGENT" != "$INST_AGENT" ] && [ "$PKG_BASE" = "$GAME_SHA" ]; then
        # built 是 ISO 時間，字串比較就是新舊；任一邊沒有就當作新包
        if [ -n "$PKG_BUILT" ] && [ -n "$INST_BUILT" ] && [[ "$PKG_BUILT" < "$INST_BUILT" ]]; then DISK=older; DISK_MARK=OK
        else DISK=outdated; DISK_MARK='!'; fi
    else DISK=active; DISK_MARK=OK
    fi

    srv_launch_scan

    local fits=0
    [ "$PKG_OK" = 1 ] && [ "$PKG_BASE" = "$GAME_SHA" ] && fits=1
    case "$DISK" in
        no-jar) NEXT=no-jar ;;
        legacy) NEXT=legacy ;;
        scan-failed) NEXT=scan-failed ;;
        none | broken | game-changed)
            if [ "$fits" = 1 ]; then
                case "$DISK" in none) NEXT=install ;; broken) NEXT=repair ;; *) NEXT=update ;; esac
            elif [ "$PKG_OK" = 0 ]; then NEXT=package-bad
            else NEXT=rebuild
            fi ;;
        outdated) NEXT=update ;;
        *)
            if [ "$LAUNCH_MARK" != OK ]; then NEXT=launch
            elif [ "$DISK" = older ]; then NEXT=older
            elif [ "$PKG_OK" = 1 ] && [ "$PKG_BASE" != "$GAME_SHA" ]; then NEXT=other-game
            else NEXT=none
            fi ;;
    esac
}

# 啟動方式：LinuxGSM 執行 <serverfiles>/start-server.sh；正式服它 exec run-with-pfguard.sh，或經 core-launch.py
# （CONFIG 的 "wrapper"）再 exec 它。只有含 agent 閘（mdc-javapatch-agent）的啟動閘才會帶 -javaagent。
srv_launch_scan() {
    local body path
    LAUNCHER="$SF/start-server.sh"
    CORE=""
    GATE=""
    LAUNCH_RAW=""
    if [ ! -r "$LAUNCHER" ]; then LAUNCH=no-launcher; LAUNCH_MARK='!'; return; fi
    body="$(grep -v '^[[:space:]]*#' "$LAUNCHER")"
    path="$(grep -o '[^[:space:]"'\''=]*run-with-pfguard\.sh' <<<"$body" | head -1)"
    if [ -z "$path" ]; then
        CORE="$(grep -o '[^[:space:]"'\''=]*core-launch\.py' <<<"$body" | head -1)"
        if [ -z "$CORE" ]; then LAUNCH=bypass; LAUNCH_MARK=X; return; fi
        [ "${CORE:0:1}" = / ] || CORE="$SF/$CORE"
        path="$( { grep -o '"wrapper":[[:space:]]*"[^"]*"' "$CORE" 2>/dev/null || true; } | head -1 | sed 's/.*"\([^"]*\)"$/\1/')"
    fi
    # 路徑裡有變數或指令代換（$、括號、反引號）就算不出來：改看預設位置，那裡也沒有就說看不出來
    if [[ "$path" == *[\$\(\)\`]* ]]; then LAUNCH_RAW="$path"; path=""; fi
    [ -n "$path" ] || path="${PFG_ROOT:-$(dirname "$SF")/scripts/pfguard}/run-with-pfguard.sh"
    [ "${path:0:1}" = / ] || path="$SF/$path"
    GATE="$path"
    if [ ! -r "$GATE" ] && [ -n "$LAUNCH_RAW" ]; then LAUNCH=unknown; LAUNCH_MARK='!'
    elif [ ! -r "$GATE" ]; then LAUNCH=no-gate; LAUNCH_MARK=X
    elif ! grep -q 'mdc-javapatch-agent' "$GATE"; then LAUNCH=old-gate; LAUNCH_MARK=X
    else LAUNCH=ok; LAUNCH_MARK=OK
    fi
}

# 這次開服：/proc/<pid>/environ 的 JAVA_TOOL_OPTIONS、fd 與 maps 有沒有 agent jar；讀不到才看 console log 的
# [mdc-javagate] AGENT ARMED|DISARMED（run-with-pfguard.sh 印的）；都讀不到就說無法確認。設定 RUN RUN_PID RUN_DETAIL RUN_LOG
srv_run_scan() {
    local proc="${MDC_PROC_ROOT:-/proc}" d comm cwd sf_real env_ok=0 jto="" open=0 any=0 f line
    RUN=unknown
    RUN_PID=""
    RUN_DETAIL=""
    RUN_LOG="${MDC_CONSOLE_LOG:-$(dirname "$SF")/log/console/pzserver-console.log}"
    sf_real="$(readlink -f "$SF" 2>/dev/null || echo "$SF")"
    for d in "$proc"/[0-9]*; do
        [ -d "$d" ] || continue
        any=1
        comm=""
        IFS= read -r comm <"$d/comm" 2>/dev/null || continue
        [ "$comm" = ProjectZomboid6 ] || continue
        # 遊戲由啟動閘 cd 到 serverfiles 再 exec：cwd 讀得到又不是這個 serverfiles 的，是別的伺服器
        cwd="$(readlink "$d/cwd" 2>/dev/null)" && [ -n "$cwd" ] && [ "$cwd" != "$sf_real" ] && continue
        RUN_PID="${d##*/}"
        break
    done
    if [ -n "$RUN_PID" ]; then
        d="$proc/$RUN_PID"
        if [ -r "$d/environ" ] && jto="$(tr '\0' '\n' <"$d/environ" 2>/dev/null)"; then
            env_ok=1
            jto="$(grep -m1 '^JAVA_TOOL_OPTIONS=' <<<"$jto")"
        fi
        for f in "$d"/fd/*; do
            [[ "$(readlink "$f" 2>/dev/null)" == *mdc-javapatch-agent.jar* ]] && { open=1; break; }
        done
        [ "$open" = 1 ] || { grep -q 'mdc-javapatch-agent\.jar' "$d/maps" 2>/dev/null && open=1; }
        if [[ "$jto" == *-javaagent:*mdc-javapatch-agent.jar* ]] || [ "$open" = 1 ]; then
            # /proc 只證明 agent 被帶進 JVM；這次開服的 log 說 agent 自己沒啟用（DISARMED／OFF／FATAL）就以 log 為準
            RUN=loaded
            if [ -r "$RUN_LOG" ]; then
                line="$(srv_log_last_start "$RUN_LOG")"
                if [[ "$line" == "[mdc-agent] "* ]]; then RUN=log-disarmed; RUN_DETAIL="$line"; fi
            fi
            return
        fi
        if [ "$env_ok" = 1 ]; then RUN=without; return; fi
    elif [ "$any" = 1 ]; then
        RUN=not-running
        return
    fi
    if [ -r "$RUN_LOG" ]; then
        line="$(srv_log_last_start "$RUN_LOG")"
        case "$line" in
            '') ;;
            NOGATE) RUN=log-disarmed ;;
            "[mdc-javagate] AGENT ARMED"*) RUN=log-armed ;;
            *) RUN=log-disarmed; RUN_DETAIL="$line" ;;   # javagate DISARMED，或 agent DISARMED／OFF／FATAL
        esac
    fi
}

# console log 裡最後一次開服的結果。每次經啟動閘開服：先印 [mdc-javagate] AGENT ARMED|DISARMED（有安裝才印），
# 再印 [mdc-pfguard] startup gate PASS 或 STARTUP DISARMED（後者 stdout、stderr 各一行，相鄰重複的算一行），
# 之後 JVM 內的 agent 印 [mdc-agent] ARMED|DISARMED|OFF|FATAL（IGNORED 不算）。正式服每次開服都先有一行 pzexe
# 小 JVM 的 DISARMED（找不到 projectzomboid.jar）：那行不算 agent 行（開服瞬間只有它時不能說成沒載入）。
#   以最後一行 pfguard 為界：前一行 pfguard 之後、最後一行 pfguard 之前的最後一行 javagate → 這次的閘門結果；
#     沒有 → 印 NOGATE（沒裝就開服）；整份 log 沒有 pfguard 行 → 改用最後一行 javagate
#   javagate DISARMED → 印它；ARMED → 看它（有 pfguard 時看最後一行 pfguard）之後的最後一筆 agent 行：
#     ARMED 或沒有 → 印 javagate 那行；DISARMED／OFF／FATAL → 印 agent 那行
# 印出的是從標籤開始的那段文字（去掉 CR 與 ANSI 色碼）；什麼都沒有就不印。
srv_log_last_start() {
    tr -d '\r' <"$1" | awk -v esc=$'\033' '
        { gsub(esc "\\[[0-9;]*[A-Za-z]", "") }
        match($0, /\[mdc-pfguard\] (startup gate PASS|STARTUP DISARMED)/) {
            s = substr($0, RSTART)
            if (n > 0 && t[n] == "P" && x[n] == s && last == NR - 1) { last = NR; next }
            n++; t[n] = "P"; x[n] = s; last = NR; next
        }
        match($0, /\[mdc-javagate\] AGENT (ARMED|DISARMED).*/) { n++; t[n] = "G"; x[n] = substr($0, RSTART); next }
        index($0, "projectzomboid.jar not found on java.class.path") { next }
        match($0, /\[mdc-agent\] (ARMED|DISARMED|OFF|FATAL).*/) { n++; t[n] = "A"; x[n] = substr($0, RSTART); next }
        END {
            lp = 0; pp = 0; g = 0
            for (i = n; i >= 1; i--) if (t[i] == "P") { if (lp == 0) lp = i; else { pp = i; break } }
            if (lp == 0) {
                for (i = n; i >= 1; i--) if (t[i] == "G") { g = i; break }
                if (g == 0) exit
                from = g
            } else {
                for (i = pp + 1; i < lp; i++) if (t[i] == "G") g = i
                if (g == 0) { print "NOGATE"; exit }
                from = lp
            }
            if (x[g] ~ /AGENT DISARMED/) { print x[g]; exit }
            a = 0
            for (i = from + 1; i <= n; i++) if (t[i] == "A") a = i
            if (a > 0 && x[a] !~ /^\[mdc-agent\] ARMED/) { print x[a]; exit }
            print x[g]
        }'
}

srv_disk_text() {
    case "$DISK" in
        no-jar) t 'server.disk.no-jar' ;;
        legacy) t 'server.disk.legacy' ;;
        scan-failed) t 'server.disk.scan-failed' ;;
        none) t 'server.disk.none' ;;
        broken) t 'server.disk.broken' ;;
        game-changed) t 'server.disk.game-changed' ;;
        outdated) t 'server.disk.outdated' old "$INST_VER" new "$PKG_VER" ;;
        older) t 'server.disk.older' old "$INST_VER" new "$PKG_VER" ;;
        active) t 'server.disk.active' version "$INST_VER" ;;
    esac
}

srv_launch_text() {
    case "$LAUNCH" in
        ok) t 'server.launch.ok' ;;
        no-launcher) t 'server.launch.no-launcher' ;;
        bypass) t 'server.launch.bypass' ;;
        no-gate) t 'server.launch.no-gate' ;;
        old-gate) t 'server.launch.old-gate' ;;
        unknown) t 'server.launch.unknown' ;;
    esac
}

srv_next_text() {
    case "$NEXT" in
        install) t 'server.next.install' ;;
        update) t 'server.next.update' ;;
        repair) t 'server.next.repair' ;;
        legacy) t 'server.next.legacy' ;;
        scan-failed) t 'server.next.scan-failed' ;;
        rebuild) t 'server.next.rebuild' ;;
        package-bad) t 'server.next.package-bad' ;;
        launch) t 'server.next.launch' ;;
        older) t 'server.next.older' ;;
        other-game) t 'server.next.other-game' ;;
        no-jar) t 'server.next.no-jar' ;;
        none) t 'server.next.none' ;;
    esac
}

# ---- 畫面 ------------------------------------------------------------------------------------------

# 三個平台同一張顏色表（Windows 的 $UI_COLOR）：36 標題與按鍵、32 建議的按鍵與 [OK]、33 [!]、31 [X]、90 SHA-256。
# 不用淡色字（\033[2m）：Git Bash 等終端機上幾乎看不見
srv_paint() {  # srv_paint 色碼 文字：印一行
    if [ "$COLOR" = 1 ]; then printf '\033[%sm%s\033[0m\n' "$1" "$2"; else printf '%s\n' "$2"; fi
}
srv_title() { srv_paint 36 "$1"; }
srv_prompt() { printf '%s ' "$1"; }

# srv_keys 文字 [建議的按鍵]：印一行選項，[1]、[Y] 這類按鍵（1–2 個英數字，12 語都寫在字串裡）上青色，建議的那個上綠色
srv_keys() {
    local s="$1" out="" k c re='\[[0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ]{1,2}\]'
    if [ "$COLOR" = 1 ]; then
        while [[ $s =~ $re ]]; do
            k="${BASH_REMATCH[0]}"
            c=36
            [ "$k" != "[${2:-}]" ] || c=32
            out+="${s%%"$k"*}"$'\033['"${c}m$k"$'\033[0m'
            s="${s#*"$k"}"
        done
    fi
    printf '%s\n' "$out$s"
}

srv_next_key() {  # 「下一步」對應的主選單按鍵（上綠色）；不需要按鍵的回空字串
    case "$NEXT" in
        install | update | repair) echo 1 ;;
        launch | legacy | scan-failed) echo 3 ;;
    esac
}

srv_render_menu() {
    local m name next
    srv_scan
    echo
    srv_title "$(t 'server.title')"
    t 'server.menu.server' path "$SF"
    srv_mark m "$DISK_MARK"
    t 'server.menu.disk' state "$m $(srv_disk_text)"
    srv_mark m "$LAUNCH_MARK"
    t 'server.menu.launch' state "$m $(srv_launch_text)"
    t 'server.menu.next' next "$(srv_next_text)"
    echo
    next="$(srv_next_key)"
    srv_keys "$(t 'server.item-1')" "$next"
    srv_keys "$(t 'server.item-2')" "$next"
    srv_keys "$(t 'server.item-3')" "$next"
    name="$(srv_lang_name "$CUR_LANG")"
    srv_keys "$(t 'server.item-l' name "$name")" "$next"
    srv_keys "$(t 'server.item-0')" "$next"
    t 'server.footer'
}

srv_menu() {
    local choice
    while :; do
        srv_render_menu
        srv_prompt "$(t 'server.prompt')"
        IFS= read -r choice || { echo; return 0; }
        case "${choice//[[:space:]]/}" in
            1) srv_do_install ;;
            2) srv_do_disable ;;
            3) srv_status_screen ;;
            l | L) srv_lang_screen ;;
            0) return 0 ;;
            '') ;;
            *) say "" X "$(t 'common.invalid-choice' input "$choice")" ;;
        esac
    done
}

srv_confirm() {  # 印計畫後問 Y；回 0＝繼續
    local ans
    srv_keys "$(t 'server.key-y')"
    srv_keys "$(t 'server.key-n')"
    srv_prompt "$(t 'server.confirm.prompt')"
    IFS= read -r ans || return 1
    case "${ans//[[:space:]]/}" in y | Y) return 0 ;; esac
    say "" i "$(t 'server.result.cancelled')"
    return 1
}

srv_pause() {
    local _
    srv_prompt "$(t 'common.enter-back' key Enter)"
    IFS= read -r _ || true
}

# 執行 install.sh／uninstall.sh，把結果代號翻成所選語言；沒有代號時附上腳本的原始輸出。
# install＝首次安裝（明確 MDC_UPDATE=0：別人剛好先裝好時得到 exists，不會被換掉）；
# update＝確認畫面已判定是更新，第二個參數是確認畫面那次掃描的已安裝 agent jar（srv_jar_id），換掉了就得到 changed
srv_run_script() {  # srv_run_script install|update|uninstall [確認時的 srv_jar_id]
    local rf log rc code
    rf="$(mktemp)" || { say "" X "$(t 'server.abort.unknown')"; return 1; }
    log="$(mktemp)" || { rm -f "$rf"; say "" X "$(t 'server.abort.unknown')"; return 1; }
    case "$1" in
        install) PZ_SERVERFILES="$SF" MDC_UPDATE=0 MDC_EXPECT_OLD= MDC_RESULT_FILE="$rf" bash "$HERE/install.sh" >"$log" 2>&1 ;;
        update) PZ_SERVERFILES="$SF" MDC_UPDATE=1 MDC_EXPECT_OLD="${2:-none}" MDC_RESULT_FILE="$rf" \
            bash "$HERE/install.sh" >"$log" 2>&1 ;;
        *) PZ_SERVERFILES="$SF" MDC_RESULT_FILE="$rf" bash "$HERE/uninstall.sh" >"$log" 2>&1 ;;
    esac
    rc=$?
    code="$(field_of code "$rf")"
    srv_report "$code" "$rf" "$log" "$rc"
    rm -f "$rf" "$log"
    return "$rc"
}

# 成功代號但退出碼不是 0：不說成功，改說「沒能確認」並附原始輸出，已拿到的搬動路徑照印。
# 缺搬動路徑時照常印訊息後再附原始輸出，恢復路徑不會不見
srv_report() {  # srv_report 代號 結果檔 原始輸出檔 退出碼
    local code="$1" rf="$2" log="$3" rc="${4:-0}" raw=0 parked old new
    parked="$(field_of parked "$rf")"
    old="$(field_of old "$rf")"
    new="$(field_of new "$rf")"
    case "$code" in
        installed | updated | same | uninstalled)
            if [ "$rc" != 0 ]; then
                say "" '!' "$(t 'server.result.unconfirmed')"
                sed 's/^/    /' "$log"
                if [ -n "$parked" ]; then
                    case "$code" in
                        updated) say "     " "" "$(t 'server.result.old-at' path "$parked")" ;;
                        uninstalled) say "     " "" "$(t 'server.result.moved-to' path "$parked")" ;;
                    esac
                fi
                return 0
            fi ;;
    esac
    case "$code" in
        changed) say "" X "$(t 'server.abort.changed')" ;;
        installed) say "" OK "$(t 'server.result.installed' version "$(field_of version "$DEST/agent-manifest.txt")")" ;;
        updated)
            [ -n "$parked" ] || raw=1
            say "" OK "$(t 'server.result.updated' version "$(field_of version "$DEST/agent-manifest.txt")")"
            say "     " "" "$(t 'server.result.old-at' path "$parked")" ;;
        same) say "" OK "$(t 'server.result.same')" ;;
        uninstalled)
            [ -n "$parked" ] || raw=1
            say "" OK "$(t 'server.result.uninstalled')"
            say "     " "" "$(t 'server.result.moved-to' path "$parked")" ;;
        busy) say "" X "$(t 'server.abort.busy')" ;;
        loose-check) say "" X "$(t 'server.abort.loose-check' path "$SF/java")" ;;
        jar-missing) say "" X "$(t 'server.abort.jar-missing' path "$JAR")" ;;
        package-missing) say "" X "$(t 'server.abort.package-missing' path "$HERE")" ;;
        manifest-bad) say "" X "$(t 'server.abort.manifest-bad' path "$HERE/agent-manifest.txt")" ;;
        agent-sha) say "" X "$(t 'server.abort.agent-sha')" ;;
        game-jar) say "" X "$(t 'server.abort.game-jar')" ;;
        exists)
            # 確認之後才被別人裝好的，是一個正常的安裝資料夾；其餘是檔案或符號連結佔住位置
            if [ -d "$DEST" ] && [ ! -L "$DEST" ]; then say "" X "$(t 'server.abort.installed-meanwhile')"
            else say "" X "$(t 'server.abort.installed' path "$DEST")"
            fi ;;
        legacy) say "" X "$(t 'server.abort.legacy')" ;;
        loose-mdc) say "" X "$(t 'server.abort.loose-mdc')" ;;
        loose-foreign) say "" X "$(t 'server.abort.loose-foreign' command 'ALLOW_FOREIGN_LOOSE=1 bash install.sh')" ;;
        copy-failed) say "" X "$(t 'server.abort.copy-failed')" ;;
        park-failed) say "" X "$(t 'server.abort.park-failed')" ;;
        swap-failed) say "" X "$(t 'server.abort.swap-failed')" ;;
        interrupted) say "" X "$(t 'server.abort.interrupted')" ;;
        rollback-failed)
            { [ -n "$old" ] && [ -n "$new" ]; } || raw=1
            say "" X "$(t 'server.abort.rollback-failed')"
            say "    " "" "$(t 'server.abort.old-at' path "$old")"
            say "    " "" "$(t 'server.abort.move-back' path "$DEST")"
            say "    " "" "$(t 'server.abort.new-at' path "$new")" ;;
        not-installed) say "" i "$(t 'server.abort.not-installed')" ;;
        *)
            say "" X "$(t 'server.abort.unknown')"
            raw=1 ;;
    esac
    [ "$raw" = 0 ] || sed 's/^/    /' "$log"
}

srv_do_install() {
    srv_scan
    echo
    if [ "$INSTALLED" = 1 ]; then
        say "" i "$(t 'server.confirm.update' old "${INST_VER:-?}" new "${PKG_VER:-?}")"
        [ "$DISK" != older ] || say "" '!' "$(t 'server.confirm.downgrade' old "${INST_VER:-?}" new "${PKG_VER:-?}")"
    else
        say "" i "$(t 'server.confirm.install' version "${PKG_VER:-?}")"
    fi
    srv_confirm || return 0
    if [ "$INSTALLED" = 1 ]; then srv_run_script update "$INST_JAR_ID"; else srv_run_script install; fi
    srv_pause
}

srv_do_disable() {
    srv_scan
    echo
    if [ "$INSTALLED" = 0 ]; then
        say "" i "$(t 'server.abort.not-installed')"
        srv_pause
        return 0
    fi
    say "" i "$(t 'server.confirm.disable')"
    srv_confirm || return 0
    srv_run_script uninstall
    srv_pause
}

srv_status() {  # 唯讀
    srv_scan
    srv_run_scan
    echo
    srv_title "$(t 'server.status.title')"
    t 'server.status.disk'
    if [ -z "$GAME_SHA" ]; then
        say "  " X "$(t 'server.status.jar-missing' path "$JAR")"
    fi
    if [ "$INSTALLED" = 1 ]; then
        if [ "$INST_OK" = 1 ]; then say "  " OK "$(t 'server.status.agent-ok')"
        else say "  " X "$(t 'server.status.agent-bad')"; fi
        if [ -n "$GAME_SHA" ]; then
            if [ "$GAME_SHA" = "$INST_BASE" ]; then say "  " OK "$(t 'server.status.jar-ok')"
            else say "  " '!' "$(t 'server.status.jar-changed' game "${GAME_SHA:0:8}" base "${INST_BASE:0:8}")"; fi
        fi
    else
        say "  " i "$(t 'server.status.not-installed' path "$DEST")"
    fi
    if [ "$PKG_OK" = 0 ]; then say "  " '!' "$(t 'server.status.package-bad' path "$HERE")"
    elif [ -n "$GAME_SHA" ] && [ "$PKG_BASE" != "$GAME_SHA" ]; then
        say "  " i "$(t 'server.status.package-other' version "$PKG_VER" base "${PKG_BASE:0:8}")"
    fi
    if [ "$LEGACY" = 1 ]; then say "  " X "$(t 'server.status.legacy' path "$SF/java/patch-manifest.txt")"; fi
    if [ "$LOOSE" = unknown ]; then say "  " X "$(t 'server.status.loose-unknown' path "$SF/java")"
    elif [ "$LOOSE" != 0 ]; then say "  " X "$(t 'server.status.loose' count "$LOOSE" path "$SF/java")"; fi
    if [ "$LEGACY" = 0 ] && [ "$LOOSE" = 0 ]; then say "  " OK "$(t 'server.status.loose-ok')"; fi

    t 'server.status.launch'
    case "$LAUNCH" in
        ok) say "  " OK "$(t 'server.status.gate-ok' path "$GATE")" ;;
        no-launcher) say "  " '!' "$(t 'server.status.no-launcher' path "$LAUNCHER")" ;;
        bypass) say "  " X "$(t 'server.status.bypass' path "$LAUNCHER")" ;;
        no-gate) say "  " X "$(t 'server.status.no-gate' path "$GATE")" ;;
        old-gate) say "  " X "$(t 'server.status.old-gate' path "$GATE")" ;;
        unknown)
            say "  " '!' "$(t 'server.launch.unknown')"
            say "      " "" "$LAUNCH_RAW" ;;
    esac

    t 'server.status.run'
    case "$RUN" in
        loaded) say "  " OK "$(t 'server.status.run-loaded' pid "$RUN_PID")" ;;
        without)
            say "  " X "$(t 'server.status.run-without' pid "$RUN_PID")"
            say "  " i "$(t 'server.status.run-next-start')" ;;
        not-running) say "  " i "$(t 'server.status.run-not-running')" ;;
        log-armed) say "  " OK "$(t 'server.status.run-log-armed' path "$RUN_LOG")" ;;
        log-disarmed)
            say "  " X "$(t 'server.status.run-log-disarmed' path "$RUN_LOG")"
            [ -z "$RUN_DETAIL" ] || say "      " "" "$RUN_DETAIL" ;;
        *)
            say "  " '!' "$(t 'server.status.run-unknown')"
            say "      " "" '[mdc-javagate] AGENT ARMED' ;;
    esac
}

srv_details() {
    echo
    srv_title "$(t 'server.detail.title')"
    t 'server.detail.serverfiles'
    printf '    %s\n' "$SF"
    t 'server.detail.game-jar'
    srv_detail_path "$JAR"
    t 'server.detail.agent'
    srv_detail_path "$DEST/mdc-javapatch-agent.jar"
    t 'server.detail.manifest'
    srv_detail_path "$INST_AMF"
    [ ! -r "$INST_AMF" ] || srv_paint 90 "$(printf '    version %s  agent %s\n    jar %s' "${INST_VER:--}" "${INST_AGENT:--}" "${INST_BASE:--}")"
    t 'server.detail.package'
    srv_detail_path "$HERE/mdc-javapatch-agent.jar"
    [ ! -r "$PKG_AMF" ] || srv_paint 90 "$(printf '    version %s  agent %s\n    jar %s' "${PKG_VER:--}" "${PKG_AGENT:--}" "${PKG_BASE:--}")"
    t 'server.detail.launcher'
    srv_detail_path "$LAUNCHER"
    if [ -n "$CORE" ]; then srv_detail_path "$CORE"; fi
    t 'server.detail.gate'
    if [ -n "$GATE" ]; then srv_detail_path "$GATE"; else printf '    -\n'; fi
    t 'server.detail.log'
    printf '    %s\n' "$RUN_LOG"
    t 'server.detail.pid'
    printf '    %s\n' "${RUN_PID:--}"
}

srv_detail_path() {
    local sha
    printf '    %s\n' "$1"
    sha="$(sha_of "$1")"
    if [ -n "$sha" ]; then srv_paint 90 "    sha256 $sha"; else printf '    %s\n' "$(t 'server.detail.missing')"; fi
}

srv_status_screen() {
    local choice
    srv_status
    while :; do
        echo
        srv_keys "$(t 'server.status.key-d')"
        srv_keys "$(t 'server.status.key-0')"
        srv_prompt "$(t 'server.prompt')"
        IFS= read -r choice || return 0
        case "${choice//[[:space:]]/}" in
            d | D) srv_details ;;
            0 | '') return 0 ;;
            *) say "" X "$(t 'common.invalid-choice' input "$choice")" ;;
        esac
    done
}

srv_lang_screen() {
    local i=0 c n choice name cur
    echo
    srv_title "$(t 'lang.title')"
    cur="$(srv_lang_name "$CUR_LANG")"
    if [ "$LANG_MODE" = auto ]; then t 'lang.current-auto' name "$cur"; else t 'lang.current' name "$cur"; fi
    echo
    for c in $CODES; do
        i=$((i + 1))
        name="$(srv_lang_name "$c")"
        srv_keys "$(printf '%4s %-5s %s' "[$i]" "$c" "$name")"
    done
    srv_keys " $(t 'lang.auto')"
    srv_keys " $(t 'lang.back')"
    srv_prompt "$(t 'lang.prompt')"
    IFS= read -r choice || return 0
    choice="${choice//[[:space:]]/}"
    case "$choice" in
        '' | 0) return 0 ;;
        a | A) srv_lang_auto; return 0 ;;
    esac
    # 最多兩位數才當編號（超長數字給 [ -ge ] 會印整數錯誤），其餘當語言代碼或無效選項
    if [[ "$choice" =~ ^[0-9]{1,2}$ ]] && n=$((10#$choice)) && [ "$n" -ge 1 ] && [ "$n" -le 12 ]; then
        set -- $CODES
        srv_lang_set "${!n}"
    elif c="$(srv_norm_code "$choice")"; then
        srv_lang_set "$c"
    else
        say "" X "$(t 'common.invalid-choice' input "$choice")"
    fi
}

srv_usage() { t 'server.usage'; }

main() {
    local req="" help=0 bad=0
    # 字串表不在旁邊時整個選單只剩 [鍵名]：寫死英文說明後結束（Windows 版同情況結束碼 6）
    if [ ! -r "$HERE/mdc-i18n-server.tsv" ]; then
        echo "mdc-i18n-server.tsv is missing next to manage-server.sh; copy the whole dist/ folder again." >&2
        return 2
    fi
    # 先解析完全部參數：--help 不論在 --lang 前後都用指定的語言
    while [ $# -gt 0 ]; do
        case "$1" in
            --lang)
                if [ $# -lt 2 ] || [ -z "$2" ] || [ "${2:0:1}" = - ]; then bad=1; shift
                else req="$2"; shift 2; fi ;;
            --lang=*) req="${1#*=}"; [ -n "$req" ] || bad=1; shift ;;
            -h | --help) help=1; shift ;;
            *) bad=1; shift ;;
        esac
    done
    if [ -n "$req" ] && [ "${req,,}" != auto ] && ! srv_norm_code "$req" >/dev/null; then
        srv_apply_lang
        say "" X "$(t 'server.bad-lang' input "$req")" >&2
        srv_usage >&2
        return 2
    fi
    LANG_ARG="$req"
    srv_apply_lang
    if [ "$bad" = 1 ]; then srv_usage >&2; return 2; fi
    if [ "$help" = 1 ]; then srv_usage; return 0; fi
    # 沒有終端機時印用法就結束，不等輸入
    if [ ! -t 0 ] || [ ! -t 1 ]; then
        srv_usage
        return 2
    fi
    [ -n "${NO_COLOR:-}" ] || [ "${TERM:-dumb}" = dumb ] || COLOR=1
    srv_menu
}

[ "${BASH_SOURCE[0]}" = "$0" ] && main "$@"
