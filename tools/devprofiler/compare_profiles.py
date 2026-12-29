# -*- coding: utf-8 -*-
"""DevProfiler 錄製的離線報表：看懂一份錄製、比較兩份，或從 capture.jfr 找出 Java 引擎在忙什麼。
English: run `python compare_profiles.py --help --lang en`, or read README.md.

用法：
    python compare_profiles.py <錄製>                      看一份：條件、Lua 合計、依 MOD／檔案／來源排行
    python compare_profiles.py <錄製一> <錄製二>            比兩份：MOD 與檔案的每秒成本差多少
    python compare_profiles.py --jfr <錄製> [第二份]        讀 capture.jfr：引擎熱點、GC、停頓
    選項：--lang zh|en   --top 25   --sort exclusive|inclusive|calls   --jfr-tool <jfr 執行檔>   --thread-id <執行緒 id>

<錄製> 是錄製資料夾（內含 summary.csv、metadata.json、capture.jfr），也可以直接指向裡面的檔案。預設位置：
    <PZ 快取目錄>/Lua/MinidoracatDevProfiler/captures/<錄製編號>/

只用 Python 3 標準庫，不連網。只有 --jfr 需要遊戲自帶的 jfr 執行檔；其他模式不需要遊戲或 JDK，
收到別人給的錄製也能在任何機器上看。報表不印本機路徑，指定的錄製只印資料夾名。

【語言】給使用者看的文字全部在 TEXT，一個鍵一組（繁中, 英文），用語和遊戲內視窗的 UI.json 相同。
沒給 --lang 時中文系統印繁中，其他印英文。被別的腳本 import 時（perf.py）固定是繁中，main() 才會切換。

【為什麼是「每秒」】兩次錄製的長度幾乎不會一樣（60 秒 vs 提早停在 23 秒），直接比總 ms 只是在比
誰錄得久。全部除以 metadata 的 durationSeconds（**實際**錄製時長，不是設定值 requestedSeconds）
之後才能比。

【兩份錄製用「MOD＋檔案」配對，不是 captureId】captureId 是單次錄製的身分，拿它配對永遠對不起來；
行號與函式名會隨改版漂移。具名區段依標籤分列；找不到來源或同名的區段不計差值。

【metadata】schemaVersion 必須是 1，其他值一律拒絕，不猜欄位。缺 durationSeconds／complete 視為格式
缺損而中止。其餘欄位「沒有」和「值不對」分開處理：沒有就標成無法確認，照樣出報表；有寫卻是錯的型別、
負數、null、倒過來的起訖時間，或和別的欄位矛盾，整份拒絕。

【Lua 合計要有資格才印】有缺漏、限定錄製，或無法確認完整的那一份，不印 Lua 合計、占比與總差，只印
「已收錄列小計」：沒收齊的合計拿去比，看起來就像變快了。資格判斷只有 total_blocker 一處。

【pzVersion 拆兩段比】42.22 起尾端多一段完整性摘要（integrity=pending，或 jar=…／classpath=N／agents=N
以逗號相連）。版本號＋revision 不同才算「PZ 版本不同」；版本相同而摘要不同另列一條（兩邊載入的 Java agent
或 classpath 上的 class 不一樣）。任一邊是 integrity=pending（遊戲剛啟動、報告還沒算完）就不比摘要。

【CSV 嚴格解析】數字只收核心會寫的樣子：次數是整數，ms 是小數點後六位。缺值、其他寫法，或同一列互相
矛盾（自身大於總計、例外多於次數等）都當資料損毀中止；缺的值不補 0——補 0 就是把「缺失的成本」寫成
「改善」。metadata 有 rowsWritten 時必須與實際列數相符；沒有這個欄位時照樣讀，但會說明無法確認列數。

【引擎摘要】engine.csv 是新版核心在錄完時算好的 Java 方法取樣排行，核對方式照核心的 MdcProfilerJfr：
每個樣本恰好有一個自身方法，檔案最多收 100 個方法。它壞掉只影響引擎那一段，Lua 報表照出。

【--jfr】用參數陣列直接執行 jfr（不經 shell），只要求 JFR_EVENTS 列的五種事件。核心 0.3.19 以前錄的 capture.jfr
另外還含環境變數、系統程序與 JVM 啟動參數，本工具不要求也不輸出，但那種原檔不要公開分享。
"""
import argparse
import csv
import datetime
import json
import math
import os
import re
import subprocess
import sys
import unicodedata
from collections import Counter
from types import SimpleNamespace

CSV_NAME = "summary.csv"
META_NAME = "metadata.json"
ENGINE_NAME = "engine.csv"
JFR_NAME = "capture.jfr"
SCHEMA_VERSION = 1
SUM_FIELDS = ("calls", "inclusive_ms", "exclusive_ms", "thrown")
SORT_KEYS = {"inclusive": "inclusive_ms", "exclusive": "exclusive_ms", "calls": "calls"}
SORT_COLUMNS = {"inclusive": "col_total", "exclusive": "col_self", "calls": "col_calls"}  # TEXT 的鍵
# CSV 必要欄位（缺一個就無法彙總）
CSV_FIELDS = ("mod", "file", "calls", "inclusive_ms", "exclusive_ms", "max_ms", "thrown")
# 核心寫數字的方式：次數是整數，其他欄位是小數點後六位的毫秒；位數上限來自 Java 的 long
INT_FIELDS = ("line", "calls", "thrown")
COUNT = re.compile(r"[0-9]{1,19}")
MILLIS = re.compile(r"[0-9]{1,13}\.[0-9]{6}")
LONGEST_ROWS = 10  # 「單次最久」最多列幾個
ENGINE_FIELDS = ["method", "self_samples", "total_samples"]
ENGINE_COUNTS = ("engineSamples", "engineMethodsTotal", "engineRowsWritten", "engineMissingStacks",
                 "engineTruncatedStacks")
ENGINE_FILE_ROWS = 100  # 核心的 MdcProfilerJfr.FILE_ROWS：engine.csv 最多收錄的方法數
ENGINE_ERRORS = ("unavailable", "read", "parse", "write")
# 缺了仍能比，但結果要打折看
CONTEXT_FIELDS = ("captureId", "side", "pzVersion", "jvmVersion", "startUtc", "filter", "dropped")
# 兩側都有值但不同就不該直接對照的欄位（pzVersion 拆兩段另外比，見 split_pz_version）
COMPARABLE_FIELDS = ("filter", "jvmVersion", "side")
# 完整性報告還沒算完時的摘要（42.22.2 IntegrityReport.currentSummary）
INTEGRITY_PENDING = "integrity=pending"
SIDES = ("client", "server", "single")
KINDS = ("vanilla", "named", "other")

JFR_SAMPLE = "jdk.ExecutionSample"
JFR_GC = "jdk.GarbageCollection"
JFR_VM_EVENTS = (JFR_GC, "jdk.GCPhasePause", "jdk.RetransformClasses", "jdk.SafepointBegin")
JFR_EVENTS = (JFR_SAMPLE, *JFR_VM_EVENTS)
JFR_CHUNK = 1 << 20
JFR_EVENT_LIMIT = 64 << 20  # 單一事件的文字上限；2048 層堆疊約 3 MiB
EDGE_NS = 10 ** 9  # 開始後、結束前 1 秒內算啟停附近
# 客戶端（含單人）的遊戲邏輯跑在 GameWindow 建立的 MainThread，那裡的 main 是繪圖執行緒；專服跑在 main。
MAIN_THREADS = {"client": "MainThread", "single": "MainThread", "server": "main"}

LOCAL_PATH = re.compile(r"(?:(?<![A-Za-z])[A-Za-z]:[\\/]|\\\\|(?<![\w.>])/(?=[^/\s][^/\n:]*/))(?:[^:\n]|:(?! ))*")
# 檔案欄的絕對路徑：/ 開頭（含 //伺服器）、磁碟機，或 file: 之類的網址
ABSOLUTE = re.compile(r"\s*(?:[/\\~]|[A-Za-z][\w+.-]*:)")

LANGS = ("zh", "en")
LANG = "zh"
# 鍵: (繁中, 英文)。佔位符兩邊要相同；英文只用 ASCII，任何主控台編碼都印得出來。
TEXT = {
    # 共用
    "path_hidden": ("（本機路徑略）", "(local path hidden)"),
    "file_hidden": ("（本機路徑略 #%(n)d）", "(local path hidden #%(n)d)"),
    "this_capture": ("這份錄製", "This capture"),
    "title_name": ("%(tag)s：%(name)s", "%(tag)s: %(name)s"),
    "none": ("沒有", "none"),
    "missing": ("（缺）", "(missing)"),
    "not_recorded": ("沒有記錄", "not recorded"),
    "comma": ("，", ", "),
    "semicolon": ("；", "; "),
    "and": ("、", " and "),

    # 讀檔與格式錯誤
    "not_found": ("找不到：%(name)s", "Not found: %(name)s"),
    "read_failed": ("讀取錄製失敗：%(why)s", "The capture could not be read: %(why)s"),
    "not_utf8": ("檔案不是 UTF-8 文字", "a file is not UTF-8 text"),
    "bad_csv": ("summary.csv 格式不對，引號沒有關好或含無效字元",
                "summary.csv is malformed (an unclosed quote or an invalid character)"),
    "meta_missing": ("%(tag)s：缺 metadata.json（%(name)s）", "%(tag)s: metadata.json is missing (%(name)s)"),
    "meta_missing_why": ("沒有 metadata 就沒有實際錄製時長，無法換算每秒成本。請提供完整的錄製資料夾。",
                         "Without it the actual length is unknown and nothing can be converted to a per-second cost. "
                         "Use the complete capture folder."),
    "meta_json": ("%(tag)s：metadata.json 不是有效的 JSON，檔案可能被截短", "%(tag)s: metadata.json is not valid JSON; "
                  "the file may be cut off"),
    "meta_object": ("%(tag)s：metadata.json 的內容不是物件（%(name)s）",
                    "%(tag)s: metadata.json does not contain an object (%(name)s)"),
    "meta_schema": ("%(tag)s：metadata schemaVersion=%(found)s，本工具只支援 %(want)d。",
                    "%(tag)s: metadata schemaVersion=%(found)s, but this tool only supports %(want)d."),
    "invalid": ("（值不對）", "(invalid)"),
    "meta_schema_why": ("這是不相容的格式，拒絕讀取。請用產生該檔案的版本，或重新錄一次。",
                        "This format is not compatible, so it is not read. "
                        "Use the tool version that belongs to the capture, or record again."),
    "meta_defects": ("%(tag)s：metadata（schemaVersion=1）格式缺損：",
                     "%(tag)s: metadata (schemaVersion=1) is damaged:"),
    "meta_rows": ("  - rowsWritten 比 sourceLimit 大，但核心最多只收 sourceLimit 列",
                  "  - rowsWritten is larger than sourceLimit, although the core never keeps more rows than that"),
    "meta_duration": ("  - durationSeconds 不是有限正數（實際錄製時長，每秒成本全靠它）",
                      "  - durationSeconds is not a finite positive number (the actual length, needed for every "
                      "per-second value)"),
    "meta_complete": ("  - complete 缺漏或不是布林值（無法判斷錄製是否正常收尾）",
                      "  - complete is missing or not true/false (cannot tell whether the capture finished normally)"),
    "meta_field": ("  - %(key)s 應該是%(want)s", "  - %(key)s should be %(want)s"),
    "want_text": ("文字", "text"),
    "want_whole": (" 0 以上的整數", "a whole number of 0 or more"),
    "want_count": (" 1 以上的整數", "a whole number of 1 or more"),
    "want_seconds": ("大於 0 的秒數", "a number of seconds above 0"),
    "want_error": ("錯誤說明或 null", "an error message or null"),
    "want_time": ("帶時區的時間", "a time with a time zone"),
    "want_ms": ("小數點後六位的毫秒數", "milliseconds with six decimals"),
    "meta_window": ("  - endUtc 沒有晚於 startUtc", "  - endUtc is not later than startUtc"),
    "meta_unfinished": ("  - unfinished 比 dropped 大，但前者是後者的一部分",
                        "  - unfinished is larger than dropped, although it is a part of it"),
    "meta_conflict": ("  - complete 和 dropped、error 互相矛盾", "  - complete contradicts dropped and error"),
    "meta_defects_why": ("這份資料壞了或被改過，不出報表，免得把錯的數字當結論。",
                         "The data is damaged or was changed, so no report is printed: wrong numbers must not be "
                         "mistaken for a result."),
    "cell_where": ("%(file)s 第 %(line)d 行的 %(field)s", "%(file)s line %(line)d, %(field)s"),
    "cell_empty": ("%(where)s 沒有值。", "%(where)s: no value."),
    "cell_empty_why": ("CSV 被截短或欄位錯位。缺的數值不會補 0：補 0 等於把缺失的成本寫成改善。",
                       "The CSV is cut off or its columns are shifted. Missing values are not filled with 0, because "
                       "that would make missing cost look like an improvement."),
    "cell_format": ("%(where)s 應該是%(want)s。", "%(where)s should be %(want)s."),
    "row_order": ("%(file)s 第 %(line)d 行的數字互相矛盾（應為：次數 ≥ 1、例外 ≤ 次數、自身 ≤ 總計、最久 ≤ 總計 ≤ 次數 × 最久）。",
                  "%(file)s line %(line)d contradicts itself (expected: calls >= 1, thrown <= calls, "
                  "self <= total, max <= total <= calls x max)."),
    "csv_broken": ("這份 summary.csv 已被改過或寫壞了，拒絕讀取。",
                   "This summary.csv was changed or damaged, so it is not read."),
    "csv_missing": ("找不到 summary.csv：%(file)s", "summary.csv not found: %(file)s"),
    "csv_header": ("summary.csv 欄名重複或無效：%(file)s", "summary.csv has duplicate or invalid column names: %(file)s"),
    "csv_fields": ("summary.csv 欄位不符（缺 %(fields)s）：%(file)s", "summary.csv lacks columns (%(fields)s): %(file)s"),
    "csv_extra": ("%(file)s 第 %(line)d 行多出 %(count)d 個欄位。", "%(file)s line %(line)d: extra fields: %(count)d."),
    "csv_extra_why": ("欄位錯位的列無法可靠歸屬，拒絕讀取。",
                      "A row with shifted columns cannot be assigned reliably, so the file is not read."),
    "rows_mismatch": ("%(tag)s：metadata 說寫出 %(written)d 列，%(file)s 實際只有 %(actual)d 列資料。",
                      "%(tag)s: metadata says %(written)d rows were written, but %(file)s has %(actual)d."),
    "rows_mismatch_why": ("檔案被截短或改過，拒絕讀取；少掉的列不會被當成 0 成本。",
                          "The file was cut off or changed, so it is not read. Missing rows are never treated as zero "
                          "cost."),

    # 表格欄名與分類
    "col_mod": ("MOD", "MOD"),
    "col_file": ("檔案", "File"),
    "col_source": ("來源（檔案:行 函式）", "Source (file:line fn)"),
    "col_sources": ("來源數", "Sources"),
    "col_self": ("自身 ms/s", "Self ms/s"),
    "col_total": ("總計 ms/s", "Total ms/s"),
    "col_calls": ("次/秒", "Calls/s"),
    "col_max": ("最久 ms", "Max ms"),
    "col_share": ("占比", "Share"),
    "col_diff": ("差", "Diff"),
    "col_method": ("方法", "Method"),
    "col_eself": ("自身占比", "Self share"),
    "col_etotal": ("含呼叫占比", "Share with calls"),
    "col_ediff": ("差（百分點）", "Diff (points)"),
    "col_samples": ("樣本數", "Samples"),
    "kind_vanilla": ("原版", "Vanilla"),
    "kind_named": ("具名區段", "Named sections"),
    "kind_other": ("其他來源（找不到檔案）", "Other sources (no file)"),
    "delta_new": ("新增", "new"),
    "delta_gone": ("未出現", "not seen"),
    "delta_unlisted": ("未列入", "not listed"),
    "more_mod": ("  共 %(count)d 個 MOD，只列前 %(top)d 個；用 --top 調整。",
                 "  %(count)d MODs in total, first %(top)d shown; change with --top."),
    "more_file": ("  共 %(count)d 個檔案，只列前 %(top)d 個；用 --top 調整。",
                  "  %(count)d files in total, first %(top)d shown; change with --top."),
    "more_source": ("  共 %(count)d 個來源，只列前 %(top)d 個；用 --top 調整。",
                    "  %(count)d sources in total, first %(top)d shown; change with --top."),
    "more_method": ("  共 %(count)d 個方法，只列前 %(top)d 個；用 --top 調整。",
                    "  %(count)d methods in total, first %(top)d shown; change with --top."),

    # 錄製條件
    "cond_id": ("錄製編號", "Capture ID"),
    "cond_version": ("遊戲版本", "Game version"),
    "cond_side": ("錄的是", "Recorded"),
    "cond_length": ("實錄", "Length"),
    "cond_rows": ("列數", "Rows"),
    "cond_gap": ("缺漏", "Missing data"),
    "cond_filter": ("篩選", "Filter"),
    "version_extra": ("（%(items)s）", " (%(items)s)"),
    "version_core": ("分析器核心 %(value)s", "profiler core %(value)s"),
    "side_client": ("多人連線的客戶端", "multiplayer client"),
    "side_server": ("專用伺服器", "dedicated server"),
    "side_single": ("單人遊戲", "single player"),
    "length": ("%(seconds).1f 秒", "%(seconds).1f s"),
    "length_set": ("（設定 %(seconds)g 秒）", " (set to %(seconds)g s)"),
    "rows_checked": ("%(count)d 列，和錄製時記下的列數相符", "%(count)d, matches the count in metadata.json"),
    "rows_unchecked": ("%(count)d 列；這份沒有記下總列數，無法確認 CSV 是否被截短",
                       "%(count)d; no row count was recorded, so a cut-off CSV would go unnoticed"),
    "rows_full": ("；已收滿 %(limit)d 個來源的上限，之後才出現的來源沒有收錄",
                  "; the limit of %(limit)d sources was reached, later ones were not recorded"),
    "rows_limit": ("；最多可收 %(limit)d 個來源", "; the limit is %(limit)d sources"),
    "filter_on": ("只收路徑、函式或具名標籤含「%(text)s」的來源",
                  "only sources whose path, function or named label contains \"%(text)s\""),
    "gap_error": ("分析器回報錯誤：%(error)s", "the profiler reported an error: %(error)s"),
    "gap_dropped": ("%(count)d 次呼叫沒有收錄", "calls not recorded: %(count)d"),
    "gap_unfinished": ("（其中 %(count)d 次是停止時還沒跑完）", " (still running at stop: %(count)d)"),
    "gap_unknown": ("無法確認，這份沒有記錄缺漏數", "unknown, the number of missed calls was not recorded"),
    "gap_unclean": ("沒有正常收尾", "the capture did not finish normally"),

    # 單份報表
    "lua_total": ("Lua 合計：%(text)s", "Lua total: %(text)s"),
    "lua_total_title": ("Lua 合計", "Lua total"),
    "total_hidden": ("不顯示 Lua 合計與占比：%(why)s。", "Lua total and Share are not shown: %(why)s."),
    "subtotal": ("已收錄列小計：%(rate)s ms/s（只加總有收錄到的列，不是 Lua 合計，不要拿去和別份比）",
                 "Subtotal of recorded rows: %(rate)s ms/s (only the rows that were recorded; not the Lua total, "
                 "so do not compare it with other captures)"),
    "side_hidden": ("不顯示：%(why)s", "not shown: %(why)s"),
    "side_subtotal": ("；已收錄列小計 %(rate)s ms/s，不是 Lua 合計",
                      "; subtotal of recorded rows %(rate)s ms/s, not the Lua total"),
    "side_why": ("%(tag)s %(why)s", "%(tag)s (%(why)s)"),
    "no_diff": ("無法比較：%(why)s", "cannot be compared: %(why)s"),
    "total_nothreads": ("%(rate)s ms/s（這份沒有執行緒數，不換算成百分比）",
                        "%(rate)s ms/s (no thread count in this capture, so no percentage)"),
    "total_single": ("%(rate)s ms/s（單執行緒，相當於每秒 %(share)s 的時間）",
                     "%(rate)s ms/s (single thread, %(share)s of each second)"),
    "total_threads": ("%(rate)s ms/s（%(threads)d 條執行緒加總，不換算成百分比）",
                      "%(rate)s ms/s (sum of %(threads)d threads, so no percentage)"),
    "total_note": ("  這是實際經過的時間（含等待），不是 CPU 使用率；只含分析器量得到的 Lua，不是遊戲全部的 Lua。",
                   "  This is elapsed time including waits, not CPU usage. "
                   "It covers the Lua the profiler can measure, not all Lua in the game."),
    "note_thrown": ("  有 %(count)d 次呼叫執行中出過錯（MOD 自己接住的多半也算），工作可能沒做完，數字可能偏低。",
                    "  Calls that hit an error: %(count)d (including most errors the mod caught itself). Their work may be "
                    "unfinished, so the numbers can be too low."),
    "note_unattributed": ("  另有 %(count)s 次呼叫量不到（不是 Lua 函式，只計次、不計時，不影響下表）。",
                          "  Unattributed calls: %(count)s (not Lua functions; counted but not timed; "
                          "the tables below are not affected)."),
    "columns_note": ("自身＝總計扣掉期間又被叫進來的其他列，要找真正花時間的地方看這欄；"
                     "總計＝沒扣的完整時間，各列不能相加；最久＝單次最久。",
                     "Self = Total minus other rows called in the meantime; read it to find where the time goes. "
                     "Total = the full time; do not add rows up. Max = the longest single call."),
    "share_note": ("占比＝自身占 Lua 合計（含原版）的比例。", "Share = Self as a part of the Lua total (vanilla included)."),
    "blocked_gap": ("這份有缺漏", "data incomplete"),
    "blocked_unknown": ("這份沒有記錄缺漏數，無法確認有沒有收齊",
                        "the number of missed calls was not recorded, so it may be incomplete"),
    "blocked_filtered": ("這份是限定錄製，只收部分來源", "filtered capture, only some sources were recorded"),
    "blocked_nofilter": ("這份沒有記錄篩選條件，無法確認有沒有收全部來源",
                         "the filter setting was not recorded, so some sources may be left out"),
    "blocked_norows": ("這份沒有記下總列數，無法確認 CSV 是完整的",
                       "no row count was recorded, so the CSV cannot be confirmed complete"),
    "by_mod": ("依 MOD", "By MOD"),
    "by_file": ("依檔案", "By file"),
    "by_source": ("依來源", "By source"),
    "rank_title": ("%(by)s（%(sort)s 由大到小）", "%(by)s (highest %(sort)s first)"),
    "no_rows": ("這份沒有收錄到任何 Lua 來源。", "No Lua sources were recorded in this capture."),
    "longest_title": ("單次最久（偶爾停一下時看這張表）", "Longest single calls (read this for occasional freezes)"),
    "longest_note": ("  一直掉幀：看 Lua 合計與自身 ms/s。偶爾停一下：看這張表。60 秒裡只卡一次 180 ms，平均才 3 ms/s，"
                     "但玩的時候很明顯，\n  所以合計很低不能排除這種停頓。最久含它叫出去的 Lua，不一定是這個函式本身慢。",
                     "  Constantly low FPS: read the Lua total and Self ms/s. Occasional freezes: read this table. "
                     "One 180 ms freeze in 60 seconds\n  averages only 3 ms/s but is easy to notice, so a low total "
                     "does not rule it out. Max includes the Lua it calls, so this function itself may be fast."),

    # 兩份對照
    "metric_note": ("下表指標：%(sort)s（--sort 可換）。差＝candidate 減 baseline，正數是變多、負數是變少。",
                    "The tables show %(sort)s (change with --sort). Diff = candidate minus baseline: "
                    "positive is more, negative is less."),
    "absent_note": ("「新增」「未出現」只代表另一份沒有收錄到，不代表成本是零；「-」是沒有收錄、找不到來源或同名無法區分。",
                    "\"new\" and \"not seen\" only mean the other capture did not record it, not that the cost was zero. "
                    "\"-\" means not recorded, no known source, or a name used more than once."),
    "only_in": ("  只出現在 baseline：%(a)d 個檔案；只出現在 candidate：%(b)d 個檔案",
                "  Files only in baseline: %(a)d; only in candidate: %(b)d"),
    "one_engine": ("只有 %(tag)s 有可用的引擎摘要，無法並列；兩份都有 capture.jfr 時可用 --jfr 對照。",
                   "Only %(tag)s has a usable engine summary, so there is nothing to compare. "
                   "If both folders contain capture.jfr, use --jfr."),
    "notes": ("附註：", "Notes:"),
    "warnings": ("警告：", "Warnings:"),
    "warnings_end": ("僅供診斷，不能據此判定改善。", "For diagnosis only. This does not prove an improvement."),
    "banner": ("!! %(tags)s 的錄製不完整（沒有正常收尾、有呼叫沒收錄，或有錯誤）："
               "以下對照只能當線索，不能當成已證實的改善。",
               "!! Incomplete capture: %(tags)s (it did not finish normally, missed calls, or had errors). "
               "Treat this comparison as a clue, not as proof of an improvement."),
    "field_captureId": ("錄製編號", "capture ID"),
    "field_side": ("執行側", "recorded side"),
    "field_pzVersion": ("PZ 版本", "game version"),
    "field_jvmVersion": ("JVM 版本", "JVM version"),
    "field_startUtc": ("開始時間", "start time"),
    "field_filter": ("篩選條件", "filter"),
    "field_dropped": ("沒有收錄的次數", "missed calls"),
    "warn_field": ("%(tag)s：metadata 缺 %(key)s（%(label)s），格式不完整",
                   "%(tag)s: metadata lacks %(key)s (%(label)s)"),
    "warn_incomplete": ("%(tag)s：complete 不是 true（沒有正常收尾），這份對照不能當成已證實的改善",
                        "%(tag)s: complete is not true (the capture did not finish normally), so this comparison is not "
                        "proof of an improvement"),
    "warn_dropped": ("%(tag)s：有 %(count)s 次呼叫沒有收錄，來源排行可能不完整",
                     "%(tag)s: calls not recorded: %(count)s; the ranking may be incomplete"),
    "warn_unfinished": ("%(tag)s：有 %(count)s 次呼叫在停止時還沒跑完", "%(tag)s: calls still running at stop: %(count)s"),
    "warn_error": ("%(tag)s：分析器回報錯誤：%(error)s", "%(tag)s: the profiler reported an error: %(error)s"),
    "warn_early": ("%(tag)s：提早結束（設定 %(want)s 秒、實際 %(got).1f 秒），已用實際時長換算，但錄到的時間較短",
                   "%(tag)s: stopped early (set to %(want)s s, actual %(got).1f s); the actual length is used, but it "
                   "covers less time"),
    "warn_thrown": ("%(tag)s：有 %(count)d 次呼叫執行中出過錯，工作可能沒有執行完畢",
                    "%(tag)s: calls that hit an error: %(count)d; their work may be unfinished"),
    "warn_differs": ("%(label)s不同（baseline=%(a)s / candidate=%(b)s），比較結果不可直接採信",
                     "different %(label)s (baseline=%(a)s / candidate=%(b)s); do not take the comparison at face value"),
    "warn_integrity": ("完整性摘要不同（baseline=%(a)s / candidate=%(b)s）：兩邊載入的 Java agent 或 classpath 上的 class "
                       "不一樣，成本差異可能來自這裡",
                       "different integrity summary (baseline=%(a)s / candidate=%(b)s): the two games loaded different "
                       "Java agents or classes, which may explain the difference"),
    "warn_length": ("兩次錄製長度差一倍以上（%(a).1f 秒、%(b).1f 秒），短的那次代表性較差",
                    "one capture is at least twice as long as the other (%(a).1f s, %(b).1f s); the short one is less "
                    "representative"),
    "pair_unattributed": ("%(tag)s：有 %(count)s 次呼叫量不到（不是 Lua 函式，只計次、不計時，不影響上表）",
                          "%(tag)s: unattributed calls: %(count)s (not Lua functions; counted but not timed; "
                          "the tables above are not affected)"),

    # 引擎
    "engine_unavailable": ("拿不到錄製內容", "the recording was not available"),
    "engine_read": ("讀不了 capture.jfr", "capture.jfr could not be read"),
    "engine_parse": ("看不懂 capture.jfr 的內容", "capture.jfr could not be understood"),
    "engine_write": ("寫不出 engine.csv", "engine.csv could not be written"),
    "engine_unknown": ("原因不明", "unknown reason"),
    "engine_int": ("%(where)s 的 %(key)s 不是 0 以上的整數", "%(where)s: %(key)s is not a whole number of 0 or more"),
    "engine_line": ("engine.csv 第 %(line)d 行", "engine.csv line %(line)d"),
    "engine_orphan": ("有 engine.csv，但 metadata.json 沒有引擎欄位可以核對",
                      "there is an engine.csv, but metadata.json has no engine fields to check it against"),
    "engine_failed": ("錄製當下沒有算成功（%(why)s）", "it was not produced at recording time (%(why)s)"),
    "engine_status": ("不認得的 engineStatus", "unknown engineStatus"),
    "engine_gone": ("metadata.json 說有引擎摘要，資料夾裡卻沒有 engine.csv",
                    "metadata.json says there is an engine summary, but the folder has no engine.csv"),
    "engine_head": ("engine.csv 的表頭不對，應該是 %(want)s", "engine.csv has the wrong header, expected %(want)s"),
    "engine_row": ("%(where)s欄位錯位、缺方法名或方法重複",
                   "%(where)s: shifted columns, no method name, or a repeated method"),
    "engine_order": ("%(where)s的計數不合理（應為自身 ≤ 含呼叫 ≤ 樣本數 %(samples)d，且含呼叫至少 1）",
                     "%(where)s: impossible counts (expected self <= with calls <= %(samples)d samples, "
                     "and with calls >= 1)"),
    "engine_rows": ("metadata.json 說全部 %(all)d 個方法、寫出 %(written)d 個，engine.csv 實際有 %(actual)d 個，"
                    "對不起來（最多寫 %(limit)d 個）",
                    "metadata.json says %(all)d methods and %(written)d written, engine.csv has %(actual)d; "
                    "these do not fit (at most %(limit)d are written)"),
    "engine_sum": ("樣本數和 engineStatus、被截斷的樣本數或 engine.csv 的自身合計對不上",
                   "the sample count does not match engineStatus, the cut-off samples or the self counts in engine.csv"),
    "engine_unreadable": ("engine.csv 讀不了", "engine.csv could not be read"),
    "engine_bad": ("%(tag)s：引擎摘要不能用，%(why)s。Lua 報表不受影響；錄製資料夾裡有 capture.jfr 時可改用 --jfr 看。",
                   "%(tag)s: the engine summary cannot be used, %(why)s. The Lua report is not affected. "
                   "If the folder contains capture.jfr, try --jfr."),
    "engine_none": ("%(tag)s：引擎摘要沒有取到樣本，不代表引擎沒花時間。",
                    "%(tag)s: the engine summary has no samples. That does not mean the engine took no time."),
    "engine_title": ("引擎熱點（%(count)d 個樣本，%(sort)s由大到小）",
                     "Engine hot spots (%(count)d samples, highest %(sort)s first)"),
    "engine_note_1": ("  Java 引擎取樣：每隔一小段時間看一次遊戲主執行緒正在跑哪個方法。看比例，不是精確計時，也不分 MOD。",
                      "  Java engine sampling: which method the game's main thread was running at regular moments. "
                      "Read the shares, not exact timings; not split by MOD."),
    "engine_note_thread": ("  Java 引擎取樣：每隔一小段時間看一次你指定的執行緒正在跑哪個方法。看比例，不是精確計時，也不分 MOD。",
                           "  Java engine sampling: which method the thread you chose was running at regular moments. "
                           "Read the shares, not exact timings; not split by MOD."),
    "engine_note_2": ("  等待與原生程式碼（顯示卡驅動、檔案讀寫）大多取不到，所以這不是整段時間的占比，也不能排除偶爾的停頓。",
                      "  Waiting and native code (graphics driver, file access) are mostly missed, so these are not "
                      "shares of the whole recording and do not rule out occasional freezes."),
    "engine_note_3": ("  自身占比＝當下正在跑這個方法；含呼叫占比＝它在呼叫堆疊裡，含它叫出去的方法，各列不能相加。",
                      "  Self share = this method itself was running. Share with calls = it was on the call stack, "
                      "including the methods it calls; do not add rows up."),
    "engine_partial": ("  有 %(missing)d 次取樣沒有堆疊（不計入），%(cut)d 個樣本的堆疊不完整。",
                       "  Samples without a stack (not counted): %(missing)d. Samples with a cut-off stack: %(cut)d."),
    "engine_kept": ("  這份摘要只收錄 %(rows)d 個方法（實際 %(all)d 個）；沒列出的不代表零。",
                    "  This summary keeps %(rows)d of %(all)d methods; a method that is not listed is not zero."),
    "engine_diff": ("引擎熱點對照（比%(sort)s，差距大的在前；--sort %(other)s 改比%(other_name)s）",
                    "Engine hot spots compared (by %(sort)s, largest difference first; "
                    "--sort %(other)s compares %(other_name)s)"),
    "engine_counts": ("  樣本數：baseline %(a)d、candidate %(b)d。樣本少時占比會上下跳，差幾個百分點不代表真的變快或變慢。",
                      "  Samples: baseline %(a)d, candidate %(b)d. With few samples the shares jump around; "
                      "a few points do not prove a real change."),
    "engine_unlisted": ("  「未列入」＝那一份的摘要只收錄部分方法，不能當成零。",
                        "  \"not listed\" = that capture's summary keeps only some methods; it is not zero."),

    # --jfr
    "tool_missing": ("--jfr-tool 指定的檔案不存在：%(file)s", "The file given with --jfr-tool does not exist: %(file)s"),
    "tool_missing_hint": ("要指向執行檔本身，例如遊戲資料夾裡的 jre64/bin/%(tool)s。",
                          "Point to the program itself, for example jre64/bin/%(tool)s in the game folder."),
    "tool_unknown": ("找不到 jfr 執行檔。遊戲自帶一個，在遊戲資料夾的 jre64/bin/%(tool)s，請這樣指定：",
                     "The jfr program was not found. The game ships one as jre64/bin/%(tool)s in the game folder. "
                     "Point to it like this:"),
    "tool_usage": ("    python compare_profiles.py --jfr <錄製> --jfr-tool \"<遊戲資料夾>/jre64/bin/%(tool)s\"",
                   "    python compare_profiles.py --jfr <capture> --jfr-tool \"<game folder>/jre64/bin/%(tool)s\""),
    "tool_optional": ("沒有 jfr 也能用：不加 --jfr 就會讀 summary.csv；新版核心的錄製另有 engine.csv，會一起列出引擎熱點。",
                      "You can also go without jfr: leave out --jfr to read summary.csv. Captures from newer cores also "
                      "have engine.csv, and the report then lists the engine hot spots."),
    "jfr_start": ("執行不了 jfr（%(why)s）。", "jfr could not be started (%(why)s)."),
    "jfr_start_hint": ("用 --jfr-tool 指定遊戲自帶的 jre64/bin/jfr。",
                       "Use --jfr-tool to point to the game's own jre64/bin/jfr."),
    "jfr_failed": ("jfr 沒能讀完 %(file)s（結束碼 %(code)s）。", "jfr could not read all of %(file)s (exit code %(code)s)."),
    "jfr_failed_hint": ("檔案可能不完整（例如遊戲在保存中關掉），或這個 jfr 太舊；請用遊戲自帶的 jre64/bin/jfr。",
                        "The file may be incomplete (for example, the game was closed while saving), or this jfr is too "
                        "old. Use the game's own jre64/bin/jfr."),
    "jfr_time": ("看不懂 capture.jfr 裡的時間", "a time in capture.jfr could not be understood"),
    "jfr_odd": ("看不懂 %(file)s 的事件內容。", "The events in %(file)s could not be understood."),
    "jfr_missing": ("%(name)s 裡沒有 capture.jfr。", "%(name)s has no capture.jfr."),
    "jfr_reading": ("正在讀取 %(name)s（300 秒的錄製大約要 10–30 秒）…",
                    "Reading %(name)s (a 300-second capture takes about 10-30 seconds)..."),
    "thread_unclear": ("分不出哪一條是遊戲主執行緒，請用 --thread-id 指定。這份 JFR 有樣本的執行緒：",
                       "Cannot tell which thread is the game's main thread; choose one with --thread-id. "
                       "Threads with samples:"),
    "thread_absent": ("這份 JFR 沒有執行緒 %(id)d 的樣本。有樣本的執行緒：",
                      "This JFR has no samples for thread %(id)d. Threads with samples:"),
    "thread_row": ("  --thread-id %(id)s  %(name)s（%(count)d 個樣本）", "  --thread-id %(id)s  %(name)s (samples: %(count)d)"),
    "thread_hint": ("客戶端與單人的遊戲主執行緒通常叫 MainThread，專用伺服器通常叫 main。",
                    "The game's main thread is usually MainThread on a client or in single player, "
                    "and main on a dedicated server."),
    "thread_arg": ("--thread-id 指定", "set with --thread-id"),
    "thread_meta": ("metadata 記錄的主執行緒", "recorded in metadata"),
    "thread_name": ("依執行緒名稱判定", "chosen by thread name"),
    "thread_line": ("執行緒：%(name)s（id %(id)s，%(source)s），%(count)d 個樣本",
                    "Thread: %(name)s (id %(id)s, %(source)s), samples: %(count)d"),
    "jfr_nometa": ("  沒有 metadata.json，不知道遊戲版本與錄製條件。",
                   "  No metadata.json, so the game version and capture settings are unknown."),
    "jfr_nosamples": ("沒有任何執行緒樣本。", "There are no thread samples."),
    "jfr_window": ("  只算正式錄製的那段時間；開始前與停止後的 %(count)d 個樣本不算。",
                   "  Only the recorded period counts; samples before the start or after the stop: %(count)d."),
    "jfr_whole": ("  整份 JFR 範圍：沒有起訖時間可以對照，包含啟動與停止錄製本身的工作。",
                  "  Whole JFR file: there is no start and end time to go by, so the work of starting and stopping the "
                  "recording is included."),
    "lua_title": ("取樣當下是不是在跑 Lua（看堆疊裡有沒有遊戲的 Lua 執行器 Kahlua；不等於 Lua 報表的精確時間）",
                  "Was Lua running when sampled? (Looks for Kahlua, the game's Lua interpreter, on the call stack; "
                  "not the exact times of the Lua report.)"),
    "lua_ratio": ("比例", "Share"),
    "lua_verdict": ("判定", "Result"),
    "lua_yes": ("看得到 Lua 執行路徑", "Lua on the call stack"),
    "lua_no": ("沒看到 Lua", "no Lua on the call stack"),
    "lua_cut": ("堆疊被截斷，無法判定", "stack cut off, cannot tell"),
    "vm_title": ("遊戲程序的停頓（整份 JFR、不限執行緒）", "Pauses of the game process (whole JFR file, all threads)"),
    "vm_count": ("次數", "Count"),
    "vm_max": ("最長 ms", "Longest ms"),
    "vm_sum": ("合計 ms", "Sum ms"),
    "vm_near": ("其中在啟停附近", "Near start/stop"),
    "vm_event": ("事件", "Event"),
    "vm_near_cell": ("%(count)d 次，最長 %(ms)s ms", "%(count)d, longest %(ms)s ms"),
    "vm_near_none": ("0 次", "0"),
    "jdk.GarbageCollection": ("垃圾回收（GC），看單次最長停頓", "garbage collection (GC), longest single pause"),
    "jdk.GCPhasePause": ("GC 的停頓階段", "GC pause phases"),
    "jdk.RetransformClasses": ("類別重轉換（改寫已載入的 class）", "class retransformation (rewriting loaded classes)"),
    "jdk.SafepointBegin": ("進入安全點（等所有執行緒停下）", "entering a safepoint (waiting for all threads to stop)"),
    "vm_edges": ("  啟停附近＝開始後或結束前 1 秒內（或之外），多半是錄製本身造成的。",
                 "  Near start/stop = within 1 second after the start or before the end (or outside); "
                 "mostly caused by the recording itself."),
    "vm_edges_guess": ("  啟停附近＝開始後或結束前 1 秒內，多半是錄製本身造成的；這份沒有起訖時間，以最早與最晚的事件估計。",
                       "  Near start/stop = within 1 second after the start or before the end; mostly caused by the "
                       "recording itself. This file has no start and end time, so the first and last events are used."),
    "vm_note": ("  兩列 GC 會重疊，不能相加。很短的事件 JFR 不記錄，0 次不代表沒發生。",
                "  The two GC rows overlap, so do not add them up. JFR skips very short events; "
                "0 does not mean it never happened."),
    "jfr_nodiff": ("至少有一份沒有樣本，無法對照引擎熱點。",
                   "At least one capture has no samples, so the engine hot spots cannot be compared."),

    # 命令列
    "about": ("DevProfiler 錄製的離線報表：看一份、比兩份，或用 --jfr 看 Java 引擎熱點",
              "Offline reports for DevProfiler captures: read one, compare two, or see Java engine hot spots with --jfr"),
    "arg_capture": ("錄製", "CAPTURE"),
    "arg_file": ("檔案", "FILE"),
    "help_capture": ("錄製資料夾，或裡面的 summary.csv；給兩份就是比較",
                     "capture folder, or the summary.csv inside it; give two to compare them"),
    "help_lang": ("報表語言：zh 繁體中文、en 英文；沒給時中文系統用 zh，其他用 en",
                  "report language: zh for Traditional Chinese, en for English (default: zh on a Chinese system, "
                  "otherwise en)"),
    "help_jfr": ("改讀 capture.jfr：引擎熱點、GC、停頓（需要遊戲自帶的 jfr）",
                 "read capture.jfr instead: engine hot spots, GC and pauses (needs the game's own jfr)"),
    "help_tool": ("jfr 執行檔；沒給就找 Steam 常見位置與 PATH",
                  "the jfr program; by default the usual Steam folders and PATH are searched"),
    "help_thread": ("--jfr 要看的執行緒 id；兩份不同時依序給兩次",
                    "thread id to read with --jfr; give it twice, in order, if the two captures differ"),
    "help_top": ("每張表列前 N 個（預設 25）", "rows per table (default 25)"),
    "help_sort": ("exclusive＝自身、inclusive＝總計（含呼叫）、calls＝次數；預設：比兩份的 Lua 表用 inclusive，"
                  "其他（含引擎表）用 exclusive",
                  "exclusive = Self, inclusive = Total (with calls), calls = call count; default: inclusive for the "
                  "Lua tables when comparing two, exclusive for everything else (engine tables included)"),
    "bad_positive": ("要大於 0 的整數", "expected a whole number above 0"),
    "bad_unknown": ("不認得的參數：%(names)s", "unrecognized arguments: %(names)s"),
    "bad_captures": ("最多給兩份錄製", "give at most two captures"),
    "bad_jfr_only": ("--jfr-tool 與 --thread-id 要和 --jfr 一起用", "--jfr-tool and --thread-id only work with --jfr"),
    "bad_jfr_sort": ("--jfr 沒有呼叫次數，--sort 只能用 exclusive 或 inclusive",
                     "--jfr has no call counts; use --sort exclusive or inclusive"),
    "bad_threads": ("--thread-id 給得比錄製多", "more --thread-id values than captures"),
    "bad_jfr_file": ("%(file)s 是 JFR 原始檔，請加 --jfr。", "%(file)s is a raw JFR file; add --jfr."),
    # argparse 自己的句子（見 ARGPARSE）。%.0r 是收下使用者打的內容但不印出來：裡面可能是本機路徑
    "argparse_usage": ("用法：", "usage: "),
    "argparse_positional": ("位置參數", "positional arguments"),
    "argparse_options": ("選項", "options"),
    "argparse_options_old": ("選項", "optional arguments"),
    "argparse_help": ("顯示這份說明後結束", "show this help message and exit"),
    "argparse_error": ("%(prog)s：參數錯誤：%(message)s\n", "%(prog)s: error: %(message)s\n"),
    "argparse_argument": ("參數 %(argument_name)s：%(message)s", "argument %(argument_name)s: %(message)s"),
    "argparse_required": ("少了必要的參數：%s", "the following arguments are required: %s"),
    "argparse_one": ("後面要接一個值", "expected one argument"),
    "argparse_choice": ("只能用這幾個：%(choices)s", "invalid choice (choose from %(choices)s)"),
    "argparse_explicit": ("後面不接值%.0r", "does not take a value%.0r"),
}
# argparse 的原文 → TEXT 的鍵
ARGPARSE = {
    "usage: ": "argparse_usage",
    "positional arguments": "argparse_positional",
    "options": "argparse_options",
    "optional arguments": "argparse_options_old",
    "show this help message and exit": "argparse_help",
    "%(prog)s: error: %(message)s\n": "argparse_error",
    "argument %(argument_name)s: %(message)s": "argparse_argument",
    "the following arguments are required: %s": "argparse_required",
    "expected one argument": "argparse_one",
    "invalid choice: %(value)r (choose from %(choices)s)": "argparse_choice",
    "ignored explicit argument %r": "argparse_explicit",
}


def t(key, /, **values):
    return TEXT[key][LANGS.index(LANG)] % values


def windows_is_chinese():
    import ctypes
    return ctypes.windll.kernel32.GetUserDefaultUILanguage() & 0x3FF == 4  # LANG_CHINESE


def system_language():
    """先看環境變數。Git Bash 會給不代表語言的 C.UTF-8，這時和沒設一樣，Windows 改問系統的顯示語言。"""
    name = next((os.environ[key] for key in ("LC_ALL", "LC_MESSAGES", "LANG") if os.environ.get(key)), "")
    if os.name == "nt" and name.split(".")[0] in ("", "C", "POSIX"):
        return "zh" if windows_is_chinese() else "en"
    return "zh" if name.lower().startswith("zh") else "en"


def set_language(lang):
    """argparse 的句子寫死在標準庫、不能傳入，只能換掉它查翻譯用的 _；沒列到的句子照印英文。"""
    global LANG
    LANG = lang
    argparse._ = lambda text: TEXT[ARGPARSE[text]][LANGS.index(lang)] if text in ARGPARSE else text


class Unreadable(ValueError):
    """訊息已經是給使用者看的文字，可以直接印。"""


HIDDEN = {}  # 遮掉的檔案 → 這次報表裡的編號：不同檔案遮成同一段字就會併成一列


class Parser(argparse.ArgumentParser):
    def error(self, message):
        super().error(clean(message))


def clean(text):
    """錄製可能來自別人：控制字元換成 ?，本機路徑拿掉。"""
    return LOCAL_PATH.sub(t("path_hidden"), "".join(c if c.isprintable() else "?" for c in str(text)))


def out(text=""):
    print(clean(text))


def die(*lines):
    for line in lines:
        print(clean(line), file=sys.stderr)
    sys.exit(2)


def error_name(err):
    """系統給的錯誤說明會跟著作業系統的語言走，還可能帶路徑，所以只印錯誤種類。"""
    code = getattr(err, "winerror", None)
    return "WinError %d" % code if type(err) is OSError and code else type(err).__name__


def shown(path):
    """指定的錄製只印資料夾名；檔名不是預設的那幾個時印檔名。"""
    full = os.path.abspath(path)
    base = os.path.basename(full)
    if base in (CSV_NAME, META_NAME, ENGINE_NAME, JFR_NAME) and not os.path.isdir(full):
        return os.path.basename(os.path.dirname(full)) or base
    return base


def shown_file(path):
    base = os.path.basename(path)
    return base if shown(path) == base else "%s/%s" % (shown(path), base)


def resolve(path):
    """接受錄製資料夾或 summary.csv，回傳 (csv 路徑, metadata 路徑)。"""
    if os.path.isdir(path):
        return os.path.join(path, CSV_NAME), os.path.join(path, META_NAME)
    return path, os.path.join(os.path.dirname(os.path.abspath(path)), META_NAME)


def is_text(value):
    return isinstance(value, str)


def is_whole(value):
    return type(value) is int and 0 <= value < 2 ** 63  # Java 的 long；bool 也是 int，要排除


def is_count(value):
    return is_whole(value) and value > 0


def is_seconds(value):
    # json 會把 NaN／Infinity 解析成 float，整數也可能大到不能換成 float；NaN 和誰比都是 False
    return type(value) in (int, float) and 1e-9 <= value <= sys.float_info.max  # 核心以奈秒計時


def is_error(value):
    return value is None or isinstance(value, str) and value != ""


def is_time(value):
    try:
        instant(value)
    except ValueError:
        return False
    return True


# 可以沒有，有寫就要合格的欄位。引擎的計數不在這裡：那些壞掉只影響引擎那一段（load_engine）
META_FIELDS = (
    (is_text, "want_text", ("captureId", "side", "pzVersion", "jvmVersion", "patchVersion", "filter")),
    (is_whole, "want_whole", ("dropped", "unfinished", "unattributed", "rowsWritten", "threads")),
    (is_count, "want_count", ("sourceLimit", "engineThreadId")),
    (is_seconds, "want_seconds", ("requestedSeconds",)),
    (is_error, "want_error", ("error",)),
    (is_time, "want_time", ("startUtc", "endUtc")),
)


def meta_defects(data):
    """metadata 哪裡不合格。欄位各自合格之後，才核對彼此的關係。"""
    found = []
    if not is_seconds(data.get("durationSeconds")):
        found.append(t("meta_duration"))
    if not isinstance(data.get("complete"), bool):
        found.append(t("meta_complete"))
    for valid, want, keys in META_FIELDS:
        found += [t("meta_field", key=key, want=t(want)) for key in keys if key in data and not valid(data[key])]
    if found:
        return found
    if "startUtc" in data and "endUtc" in data and instant(data["startUtc"]) >= instant(data["endUtc"]):
        found.append(t("meta_window"))
    if "dropped" in data and data["dropped"] < data.get("unfinished", 0):
        found.append(t("meta_unfinished"))
    if "sourceLimit" in data and data.get("rowsWritten", 0) > data["sourceLimit"]:
        found.append(t("meta_rows"))
    # 核心：complete = dropped == 0 && error == null，而 dropped 已含 unfinished
    lost = bool(data.get("dropped") or data.get("unfinished") or data.get("error"))
    if data["complete"] == lost and (lost or "dropped" in data and "error" in data):
        found.append(t("meta_conflict"))
    return found


def load_meta(tag, path):
    """讀 metadata 並驗 schema 與欄位；不合格一律中止，不降級成「照樣比」。"""
    if not os.path.isfile(path):
        die(t("meta_missing", tag=tag, name=shown(path)), t("meta_missing_why"))
    with open(path, encoding="utf-8") as f:
        try:
            data = json.load(f)
        except (ValueError, RecursionError):
            die(t("meta_json", tag=tag))
    if not isinstance(data, dict):
        die(t("meta_object", tag=tag, name=shown(path)))

    schema = data.get("schemaVersion")
    if type(schema) is not int or schema != SCHEMA_VERSION:
        found = schema if type(schema) is int else t("invalid" if "schemaVersion" in data else "missing")
        die(t("meta_schema", tag=tag, found=found, want=SCHEMA_VERSION), t("meta_schema_why"))

    defects = meta_defects(data)
    if defects:
        die(t("meta_defects", tag=tag), *defects, t("meta_defects_why"))
    return data


def cell(csv_path, lineno, field, raw):
    """CSV 承重數值的嚴格解析：不是核心會寫的樣子就中止，絕不補 0。"""
    whole = field in INT_FIELDS
    if raw and (COUNT if whole else MILLIS).fullmatch(raw):
        return float(raw)
    where = t("cell_where", file=shown_file(csv_path), line=lineno, field=field)
    if raw is None or raw.strip() == "":
        die(t("cell_empty", where=where), t("cell_empty_why"))
    die(t("cell_format", where=where, want=t("want_whole" if whole else "want_ms")), t("csv_broken"))


def file_key(mod, file):
    """原版檔在 CSV 裡是含遊戲安裝位置的完整路徑（核心只把 MOD 的檔切成相對路徑）：
    切到 media/lua/ 起再當主鍵，兩次錄製的遊戲裝在不同位置時原版的列才對得上。"""
    cut = file.rfind("/media/lua/") if mod == "vanilla" or ABSOLUTE.match(file) else -1
    return file[cut + 1:] if cut >= 0 else file


def load_rows(csv_path, *, details=False):
    """回傳來源合計及實際列數。逐列明細只供單輪下鑽，不作跨版主鍵。"""
    file = shown_file(csv_path)
    if not os.path.isfile(csv_path):
        die(t("csv_missing", file=file))
    agg = {}
    total = 0
    with open(csv_path, encoding="utf-8", newline="") as f:
        reader = csv.DictReader(f, restkey="__extra__", strict=True)
        fields = reader.fieldnames or []
        if len(fields) != len(set(fields)) or "__extra__" in fields:
            die(t("csv_header", file=file))
        missing = [c for c in CSV_FIELDS if c not in fields]
        if missing:
            die(t("csv_fields", fields=",".join(missing), file=file))
        for row in reader:
            lineno = reader.line_num
            if row.get("__extra__"):
                die(t("csv_extra", file=file, line=lineno, count=len(row["__extra__"])), t("csv_extra_why"))
            mod, path = row["mod"], row["file"]
            if mod == "named" and path == "<named>":
                key = ("named", row.get("name") or "?")
            elif not mod or not path or mod in ("?", "unknown", "named") or path.startswith("<"):
                key = ("?", "?")
            else:
                key = (mod, file_key(mod, path.replace("\\", "/")))
            total += 1
            slot = agg.get(key)
            if slot is None:
                slot = dict.fromkeys(SUM_FIELDS, 0)
                slot.update(max_ms=0.0, lines=0)
                if details:
                    slot["entries"] = []
                agg[key] = slot
            values = {k: cell(csv_path, lineno, k, row[k]) for k in (*SUM_FIELDS, "max_ms")}
            if "line" in fields:
                cell(csv_path, lineno, "line", row["line"])
            if values["calls"] < 1 or values["thrown"] > values["calls"] \
                    or max(values["exclusive_ms"], values["max_ms"]) > values["inclusive_ms"] \
                    or values["inclusive_ms"] > values["calls"] * values["max_ms"] + 5e-7:  # 差半奈秒以內是捨入
                die(t("row_order", file=file, line=lineno), t("csv_broken"))
            for field in SUM_FIELDS:
                slot[field] += values[field]
            slot["max_ms"] = max(slot["max_ms"], values["max_ms"])
            slot["lines"] += 1
            if details:
                slot["entries"].append(dict(values, line=row.get("line"), name=row.get("name"),
                                            mod=mod, file=(path or "").replace("\\", "/")))
    return agg, total


def identifiable(key, slot):
    return "?" not in key and (key[0] != "named" or slot["lines"] == 1)


def check_row_count(tag, csv_path, meta, actual):
    """metadata 有 rowsWritten 就必須對得上：截短的 CSV 不能靜靜少幾列。"""
    if meta.get("rowsWritten", actual) != actual:
        die(t("rows_mismatch", tag=tag, written=meta["rowsWritten"], file=shown_file(csv_path), actual=actual),
            t("rows_mismatch_why"))


def load_capture(tag, path):
    csv_path, meta_path = resolve(path)
    meta = load_meta(tag, meta_path)
    rows, count = load_rows(csv_path, details=True)
    check_row_count(tag, csv_path, meta, count)
    return SimpleNamespace(tag=tag, name=shown(path), folder=os.path.dirname(csv_path), meta=meta, rows=rows,
                           count=count, seconds=float(meta["durationSeconds"]),
                           entries=[row for slot in rows.values() for row in slot["entries"]])


# ===== 顯示 =====

def number(value, spec, floor, signed):
    """正數小到顯示精度以下時印「<最小刻度」，不印成零；真的零才印零。"""
    text = spec % abs(value)
    if value and float(text) == 0:
        text = "<" + floor
    return ("-" if value < 0 else "+" if signed and value > 0 else "") + text


def fmt(value, signed=False):
    if value is None:
        return "-"
    return number(value, "%.0f" if abs(value) >= 100 else "%.2f", "0.01", signed)


def pct(part, whole, signed=False):
    return number(100 * part / whole, "%.1f", "0.1", signed) + "%"


def width(text):
    return sum(2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in text)


def print_table(head, rows, texts=1):
    """數字欄靠右；最後 texts 欄是文字，靠左。"""
    lines = [[clean(c) for c in row] for row in (head, *rows)]
    wide = [max(width(line[i]) for line in lines) for i in range(len(head))]
    for n, line in enumerate(lines):
        cells = []
        for i, text in enumerate(line):
            pad = " " * (wide[i] - width(text))
            cells.append(text + pad if i >= len(line) - texts else pad + text)
        print(("  " + "  ".join(cells)).rstrip())
        if n == 0:
            print("  " + "  ".join("-" * w for w in wide))


def print_more(unit, count, top):
    if count > top:
        out(t("more_" + unit, count=count, top=top))


def group_kind(row):
    """和遊戲內視窗同一套分類（View.lua 的 V.groupKind）：具名 > 找不到來源 > 原版 > MOD。"""
    if row["mod"] == "named" or row["file"] == "<named>":
        return "named"
    if row["file"] in ("", "<unknown>"):
        return "other"
    return "vanilla" if row["mod"] == "vanilla" else "mod"


def show_file(mod, file):
    """遊戲安裝位置不印：絕對路徑只留 media/lua/ 以後，切不出來就整欄遮掉，只留編號。"""
    file = file_key(mod, file)
    return t("file_hidden", n=HIDDEN.setdefault(file, len(HIDDEN) + 1)) if ABSOLUTE.match(file) else file


def by_mod(row):
    kind = group_kind(row)
    return kind, row["mod"] if kind == "mod" else ""


def by_file(row):
    kind, mod = by_mod(row)
    return kind, mod, {"named": row["name"] or "?", "other": "-"}.get(kind) or show_file(row["mod"], row["file"])


def by_source(row):
    kind, mod, file = by_file(row)
    name = row["name"] or ""
    if kind in ("named", "other"):
        return kind, mod, name or "?"
    return kind, mod, ("%s:%s %s" % (file, row["line"], name) if row["line"] else "%s %s" % (file, name)).rstrip()


def rollup(rows, key):
    groups = {}
    for row in rows:
        slot = groups.setdefault(key(row), dict.fromkeys((*SUM_FIELDS, "max_ms", "lines"), 0))
        for field in SUM_FIELDS:
            slot[field] += row[field]
        slot["max_ms"] = max(slot["max_ms"], row["max_ms"])
        slot["lines"] += 1
    return groups


def mod_name(kind, mod):
    return t("kind_" + kind) if kind in KINDS else mod


# ===== 一份錄製的條件 =====

def gap_text(meta):
    """這份少收了什麼；空字串＝沒有缺漏。"""
    parts = []
    if meta.get("error"):
        parts.append(t("gap_error", error=clean(meta["error"])))
    if meta.get("dropped"):
        parts.append(t("gap_dropped", count=meta["dropped"])
                     + (t("gap_unfinished", count=meta["unfinished"]) if meta.get("unfinished") else ""))
    if not meta["complete"] and not parts:
        parts.append(t("gap_unclean"))
    if "dropped" not in meta:
        parts.append(t("gap_unknown"))
    return t("semicolon").join(parts)


def total_blocker(meta):
    """收齊了全部 Lua 才能談合計：Lua 合計、占比、單執行緒百分比與兩份的總差都看這裡。不合格就回傳原因。"""
    if not meta["complete"]:
        return t("blocked_gap")
    if "dropped" not in meta:
        return t("blocked_unknown")
    if "filter" not in meta:
        return t("blocked_nofilter")
    if meta["filter"]:
        return t("blocked_filtered")
    return "" if "rowsWritten" in meta else t("blocked_norows")


def print_conditions(tag, name, meta, count=None):
    out(t("title_name", tag=tag, name=name))
    lines = []
    if meta.get("captureId") not in (None, name):
        lines.append(("cond_id", meta["captureId"]))
    extra = ["Java %s" % meta["jvmVersion"]] if meta.get("jvmVersion") else []
    if meta.get("patchVersion"):
        extra.append(t("version_core", value=meta["patchVersion"]))
    version = split_pz_version(meta["pzVersion"])[0] if "pzVersion" in meta else t("not_recorded")
    lines.append(("cond_version", version + (t("version_extra", items=t("comma").join(extra)) if extra else "")))
    side = meta.get("side")
    lines.append(("cond_side", t("side_" + side) if side in SIDES else side or t("not_recorded")))
    lines.append(("cond_length", t("length", seconds=meta["durationSeconds"])
                  + (t("length_set", seconds=meta["requestedSeconds"]) if "requestedSeconds" in meta else "")))
    if count is not None:
        limit = meta.get("sourceLimit")
        text = t("rows_checked" if "rowsWritten" in meta else "rows_unchecked", count=count)
        if limit:
            text += t("rows_full" if count >= limit else "rows_limit", limit=limit)
        lines.append(("cond_rows", text))
    lines.append(("cond_gap", gap_text(meta) or t("none")))
    chosen = meta.get("filter")
    lines.append(("cond_filter", t("not_recorded") if chosen is None else t("filter_on", text=clean(chosen)) if chosen
                  else t("none")))
    wide = max(width(t(label)) for label, _ in lines)
    for label, text in lines:
        out("  %s%s  %s" % (t(label), " " * (wide - width(t(label))), text))


def recorded_total(cap):
    """有收錄到的列加總；total_blocker 沒有意見時才等於 Lua 合計。"""
    return math.fsum(slot["exclusive_ms"] for slot in cap.rows.values()) / cap.seconds


def total_text(cap):
    total, threads = recorded_total(cap), cap.meta.get("threads")
    if not threads:
        return t("total_nothreads", rate=fmt(total))
    if threads == 1:
        return t("total_single", rate=fmt(total), share=pct(total, 1000))
    return t("total_threads", rate=fmt(total), threads=threads)


# ===== 單份 =====

def print_ranking(unit, groups, seconds, sort, share_of, top):
    out()
    out(t("rank_title", by=t("by_" + unit), sort=t(SORT_COLUMNS[sort])))
    order = sorted(groups.items(), key=lambda item: (-item[1][SORT_KEYS[sort]], item[0]))
    rows = []
    for (kind, mod, *rest), slot in order[:top]:
        row = [fmt(slot["exclusive_ms"] / seconds), fmt(slot["inclusive_ms"] / seconds),
               fmt(slot["calls"] / seconds), fmt(slot["max_ms"])]
        if share_of:
            row.insert(1, pct(slot["exclusive_ms"], share_of))
        rows.append(row + ([] if rest else [str(slot["lines"])]) + [mod_name(kind, mod), *rest])
    heads = ["col_self", "col_total", "col_calls", "col_max"]
    if share_of:
        heads.insert(1, "col_share")
    heads += ["col_sources", "col_mod"] if unit == "mod" else ["col_mod", "col_" + unit]
    print_table([t(head) for head in heads], rows, texts=1 if unit == "mod" else 2)
    print_more(unit, len(order), top)


def print_longest(groups, seconds, top):
    """單次停頓平均下來很小，前面依 ms/s 排的表看不出來。"""
    order = sorted(groups.items(), key=lambda item: (-item[1]["max_ms"], item[0]))
    out()
    out(t("longest_title"))
    print_table([t(head) for head in ("col_max", "col_total", "col_calls", "col_mod", "col_source")],
                [[fmt(slot["max_ms"]), fmt(slot["inclusive_ms"] / seconds), fmt(slot["calls"] / seconds),
                  mod_name(kind, mod), source] for (kind, mod, source), slot in order[:min(top, LONGEST_ROWS)]], texts=2)
    for line in t("longest_note").split("\n"):
        out(line)


def report_one(cap, args):
    sort = args.sort or "exclusive"
    blocker = total_blocker(cap.meta)
    print_conditions(cap.tag, cap.name, cap.meta, cap.count)
    out()
    if not blocker:
        out(t("lua_total", text=total_text(cap)))
    else:
        out(t("total_hidden", why=blocker))
        if cap.count:
            out(t("subtotal", rate=fmt(recorded_total(cap))))
    out(t("total_note"))
    thrown = sum(slot["thrown"] for slot in cap.rows.values())
    if thrown:
        out(t("note_thrown", count=thrown))
    if cap.meta.get("unattributed"):
        out(t("note_unattributed", count=cap.meta["unattributed"]))
    out()
    if cap.count:
        share_of = 0 if blocker else math.fsum(slot["exclusive_ms"] for slot in cap.rows.values())
        out(t("columns_note"))
        if share_of:
            out(t("share_note"))
        for unit, key in (("mod", by_mod), ("file", by_file), ("source", by_source)):
            groups = rollup(cap.entries, key)
            print_ranking(unit, groups, cap.seconds, sort, share_of, args.top)
        print_longest(groups, cap.seconds, args.top)
    else:
        out(t("no_rows"))
    engine = read_engine(cap)
    if engine:
        out()
        print_engine(engine, args)


# ===== 兩份 =====

def incomplete_sides(meta_a, meta_b):
    """回傳完整性為 false 的那幾側；空的才代表兩次錄製都正常收尾。"""
    return [tag for tag, meta in (("baseline", meta_a), ("candidate", meta_b))
            if meta.get("complete") is not True]


def split_pz_version(value):
    """pzVersion → (版本號＋revision, 完整性摘要)；42.21 以前與沒有發現時摘要是空字串。"""
    parts = str(value).split()
    return " ".join(parts[:2]), " ".join(parts[2:])


def collect_warnings(meta_a, meta_b):
    found = []
    for tag, meta in (("baseline", meta_a), ("candidate", meta_b)):
        for key in CONTEXT_FIELDS:
            if key not in meta:
                found.append(t("warn_field", tag=tag, key=key, label=t("field_" + key)))
        if meta.get("complete") is not True:
            found.append(t("warn_incomplete", tag=tag))
        if meta.get("dropped"):
            found.append(t("warn_dropped", tag=tag, count=meta["dropped"]))
        if meta.get("unfinished"):
            found.append(t("warn_unfinished", tag=tag, count=meta["unfinished"]))
        if meta.get("error"):
            found.append(t("warn_error", tag=tag, error=clean(meta["error"])))
        requested, actual = meta.get("requestedSeconds", 0), meta["durationSeconds"]
        if actual < requested * 0.95:
            found.append(t("warn_early", tag=tag, want=requested, got=actual))

    for key in COMPARABLE_FIELDS:
        if key in meta_a and key in meta_b and meta_a[key] != meta_b[key]:
            found.append(t("warn_differs", label=t("field_" + key), a=clean(meta_a[key]), b=clean(meta_b[key])))

    if "pzVersion" in meta_a and "pzVersion" in meta_b:
        (ver_a, tail_a), (ver_b, tail_b) = (split_pz_version(m["pzVersion"]) for m in (meta_a, meta_b))
        if ver_a != ver_b:
            found.append(t("warn_differs", label=t("field_pzVersion"), a=ver_a, b=ver_b))
        elif tail_a != tail_b and INTEGRITY_PENDING not in (tail_a, tail_b):
            found.append(t("warn_integrity", a=tail_a or t("none"), b=tail_b or t("none")))

    sa, sb = float(meta_a["durationSeconds"]), float(meta_b["durationSeconds"])
    if (max(sa, sb) / min(sa, sb)) >= 2:
        found.append(t("warn_length", a=sa, b=sb))
    return found


def collect_notes(meta_a, meta_b):
    """不影響比較的附註。unattributed 是遊戲拿非 Lua 函式（Java 函式或 nil）當 callback，
    只計次、不計時，Lua 的列沒有少算，所以不進警告、不讓整份比較變成「僅供診斷」。"""
    return [t("pair_unattributed", tag=tag, count=meta["unattributed"])
            for tag, meta in (("baseline", meta_a), ("candidate", meta_b))
            if meta.get("unattributed")]


def print_banner(meta_a, meta_b):
    # 完整性先講：報表往下滾就看不到了，所以 stdout／stderr 各說一次
    incomplete = incomplete_sides(meta_a, meta_b)
    if incomplete:
        banner = t("banner", tags=t("and").join(incomplete))
        out(banner)
        print(banner, file=sys.stderr)


def print_warnings(warnings):
    if warnings:
        out()
        out(t("warnings"))
        for line in warnings:
            out("  - " + line)
        out(t("warnings_end"))


def print_diff(unit, a, b, field, comparable, top, heads, label):
    """a、b 是 (依主鍵彙總的 dict, 秒數)。只在一邊出現的不補零：差值寫新增／未出現，照那一邊的大小排。"""
    (rows_a, sec_a), (rows_b, sec_b) = a, b
    table = []
    for key in sorted(rows_a.keys() | rows_b.keys()):
        left, right = rows_a.get(key), rows_b.get(key)
        rate_a = left[field] / sec_a if left else None
        rate_b = right[field] / sec_b if right else None
        if not all(comparable(key, slot) for slot in (left, right) if slot):
            weight, delta = -1, "-"
        elif left is None:
            weight, delta = rate_b, t("delta_new")
        elif right is None:
            weight, delta = rate_a, t("delta_gone")
        else:
            weight, delta = abs(rate_b - rate_a), fmt(rate_b - rate_a, signed=True)
        row = [fmt(rate_a), fmt(rate_b), delta]
        if field != "calls":
            row += [fmt(left["calls"] / sec_a if left else None), fmt(right["calls"] / sec_b if right else None)]
        table.append((weight, row + list(label(key))))
    table.sort(key=lambda item: item[0], reverse=True)
    out()
    out(t("by_" + unit))
    numbers = ["baseline", "candidate", t("col_diff")]
    if field != "calls":
        numbers += ["baseline " + t("col_calls"), "candidate " + t("col_calls")]
    print_table(numbers + [t(head) for head in heads], [row for _, row in table[:top]], texts=len(heads))
    print_more(unit, len(table), top)


def file_label(key):
    mod, file = key
    if key == ("?", "?"):
        return t("kind_other"), "-"
    if mod == "named":
        return t("kind_named"), file
    return mod_name("vanilla" if mod == "vanilla" else "mod", mod), show_file(mod, file)


def print_pair_totals(a, b):
    """只要一份沒收齊，兩邊的合計就不能相減：少收的那份看起來會像變快。"""
    out(t("lua_total_title"))
    blocked = []
    for cap in (a, b):
        why = total_blocker(cap.meta)
        if why:
            blocked.append(t("side_why", tag=cap.tag, why=why))
            text = t("side_hidden", why=why) \
                + (t("side_subtotal", rate=fmt(recorded_total(cap))) if cap.count else "")
        else:
            text = total_text(cap)
        out("  %-9s  %s" % (cap.tag, text))
    diff = t("no_diff", why=t("semicolon").join(blocked)) if blocked \
        else fmt(recorded_total(b) - recorded_total(a), signed=True) + " ms/s"
    out("  %s%s  %s" % (t("col_diff"), " " * (9 - width(t("col_diff"))), diff))
    out(t("total_note"))


def report_two(a, b, args):
    sort = args.sort or "inclusive"
    field = SORT_KEYS[sort]
    print_banner(a.meta, b.meta)
    for cap in (a, b):
        print_conditions(cap.tag, cap.name, cap.meta, cap.count)
        out()
    print_pair_totals(a, b)
    out()
    out(t("metric_note", sort=t(SORT_COLUMNS[sort])))
    out(t("absent_note"))
    print_diff("mod", (rollup(a.entries, by_mod), a.seconds), (rollup(b.entries, by_mod), b.seconds), field,
               lambda key, slot: key[0] != "other", args.top, ["col_mod"], lambda key: [mod_name(*key)])
    print_diff("file", (a.rows, a.seconds), (b.rows, b.seconds), field, identifiable, args.top,
               ["col_mod", "col_file"], file_label)
    only_a, only_b = len(a.rows.keys() - b.rows.keys()), len(b.rows.keys() - a.rows.keys())
    if only_a or only_b:
        out(t("only_in", a=only_a, b=only_b))

    engines = [read_engine(cap) for cap in (a, b)]
    if all(engines):
        print_engine_diff(*engines, args)
    elif any(engines):
        out()
        out(t("one_engine", tag=(a if engines[0] else b).tag))

    notes = collect_notes(a.meta, b.meta)
    if notes:
        out()
        out(t("notes"))
        for line in notes:
            out("  - " + line)
    warnings = collect_warnings(a.meta, b.meta)
    for cap in (a, b):
        thrown = sum(slot["thrown"] for slot in cap.rows.values())
        if thrown:
            warnings.append(t("warn_thrown", tag=cap.tag, count=thrown))
    print_warnings(warnings)


# ===== 引擎摘要（engine.csv）=====

def load_engine(folder, meta):
    """回傳 None（舊檔沒有引擎摘要）或 samples／methods／rows；有任何一處對不上就丟 Unreadable。"""
    path = os.path.join(folder, ENGINE_NAME)
    if "engineStatus" not in meta:
        if os.path.isfile(path):
            raise Unreadable(t("engine_orphan"))
        return None
    status = meta["engineStatus"]
    if status == "error":
        code = meta.get("engineError")
        raise Unreadable(t("engine_failed", why=t("engine_" + (code if code in ENGINE_ERRORS else "unknown"))))
    if status not in ("ok", "no_samples"):
        raise Unreadable(t("engine_status"))
    for key in ENGINE_COUNTS:
        if not is_whole(meta.get(key)):
            raise Unreadable(t("engine_int", where=META_NAME, key=key))
    samples, methods, written, missing, cut = (meta[key] for key in ENGINE_COUNTS)
    if not os.path.isfile(path):
        raise Unreadable(t("engine_gone"))
    rows = {}
    with open(path, encoding="utf-8", newline="") as f:
        reader = csv.DictReader(f, restkey="__extra__", strict=True)
        if reader.fieldnames != ENGINE_FIELDS:
            raise Unreadable(t("engine_head", want=",".join(ENGINE_FIELDS)))
        for row in reader:
            where = t("engine_line", line=reader.line_num)
            if row.get("__extra__") or not row["method"].strip() or row["method"] in rows:
                raise Unreadable(t("engine_row", where=where))
            for key in ENGINE_FIELDS[1:]:
                if not COUNT.fullmatch(row[key] or ""):
                    raise Unreadable(t("engine_int", where=where, key=key))
            own, total = int(row["self_samples"]), int(row["total_samples"])
            if not own <= total <= samples or total < 1:
                raise Unreadable(t("engine_order", where=where, samples=samples))
            rows[row["method"]] = (own, total)
    if len(rows) != written or written != min(methods, ENGINE_FILE_ROWS):
        raise Unreadable(t("engine_rows", written=written, all=methods, actual=len(rows), limit=ENGINE_FILE_ROWS))
    # 每個樣本恰好算在一個方法的自身：方法全部列出時要剛好等於樣本數，只列一部分時不能超過
    own = sum(own for own, _ in rows.values())
    if (status == "ok") != (samples > 0) or cut > samples or own > samples or written == methods and own != samples:
        raise Unreadable(t("engine_sum"))
    return SimpleNamespace(samples=samples, methods=methods, rows=rows, missing=missing, cut=cut)


def read_engine(cap):
    """引擎摘要不能用時說明原因並回 None，不影響 Lua 報表。"""
    try:
        engine = load_engine(cap.folder, cap.meta)
    except (OSError, ValueError, csv.Error) as err:
        out()
        out(t("engine_bad", tag=cap.tag, why=err if isinstance(err, Unreadable) else t("engine_unreadable")))
        return None
    if engine and not engine.samples:
        out()
        out(t("engine_none", tag=cap.tag))
        return None
    return engine


def print_engine_notes(args):
    # --thread-id 可以選任何一條，不一定是遊戲主執行緒
    for key in ("engine_note_thread" if args.thread_id else "engine_note_1", "engine_note_2", "engine_note_3"):
        out(t(key))


def print_methods(samples, rows, args):
    """標題、說明與排行表；引擎摘要和 --jfr 共用。"""
    first = args.sort == "inclusive"
    out(t("engine_title", count=samples, sort=t("col_etotal" if first else "col_eself")))
    print_engine_notes(args)
    order = sorted(rows.items(), key=lambda item: (-item[1][first], -item[1][not first], item[0]))
    print_table([t("col_eself"), t("col_etotal"), t("col_method")],
                [[pct(own, samples), pct(total, samples), name] for name, (own, total) in order[:args.top]])
    print_more("method", len(order), args.top)


def print_engine(engine, args):
    print_methods(engine.samples, engine.rows, args)
    if engine.missing or engine.cut:
        out(t("engine_partial", missing=engine.missing, cut=engine.cut))
    if engine.methods > len(engine.rows):
        out(t("engine_kept", rows=len(engine.rows), all=engine.methods))


def print_engine_diff(a, b, args):
    """a、b 有 samples、methods、rows。那一邊只收錄部分方法時，沒列到的寫「未列入」，不推算成 0。"""
    pick = 1 if args.sort == "inclusive" else 0
    table = []
    for name in sorted(a.rows.keys() | b.rows.keys()):
        left, right = a.rows.get(name), b.rows.get(name)
        share_a = left[pick] / a.samples if left else None
        share_b = right[pick] / b.samples if right else None
        if left is None:
            weight, delta = share_b, t("delta_unlisted" if a.methods > len(a.rows) else "delta_new")
        elif right is None:
            weight, delta = share_a, t("delta_unlisted" if b.methods > len(b.rows) else "delta_gone")
        else:
            weight, delta = abs(share_b - share_a), pct(share_b - share_a, 1, signed=True)
        cells = [pct(side[i], total) if side else "-"
                 for i in (0, 1) for side, total in ((left, a.samples), (right, b.samples))]
        table.append((weight, [*cells[:2], *([delta] if pick == 0 else []), *cells[2:],
                               *([delta] if pick else []), name]))
    table.sort(key=lambda item: item[0], reverse=True)
    heads = ["%s %s" % (tag, t(head)) for head in ("col_eself", "col_etotal") for tag in ("baseline", "candidate")]
    heads.insert(4 if pick else 2, t("col_ediff"))
    names = ("col_eself", "col_etotal")
    out()
    out(t("engine_diff", sort=t(names[pick]), other="exclusive" if pick else "inclusive", other_name=t(names[1 - pick])))
    print_engine_notes(args)
    out(t("engine_counts", a=a.samples, b=b.samples))
    print_table([*heads, t("col_method")], [row for _, row in table[:args.top]])
    print_more("method", len(table), args.top)
    if a.methods > len(a.rows) or b.methods > len(b.rows):
        out(t("engine_unlisted"))


# ===== 原始 JFR =====

def jfr_candidates(name):
    """遊戲自帶 jfr 的常見位置，再來是 PATH。只看絕對路徑：錄製資料夾或目前目錄裡的程式不執行。"""
    home = os.path.expanduser("~")
    if os.name == "nt":
        steams = [os.path.join(os.environ[key], "Steam") for key in ("ProgramFiles(x86)", "ProgramFiles")
                  if os.environ.get(key)]
        steams += ["%s:\\%s" % (drive, folder) for drive in "CDEFGH" for folder in ("SteamLibrary", "Steam")]
    elif sys.platform == "darwin":
        steams = [home + "/Library/Application Support/Steam"]
    else:
        steams = [home + tail for tail in (
            "/.local/share/Steam", "/.steam/steam", "/Steam",
            "/.var/app/com.valvesoftware.Steam/.local/share/Steam", "/snap/steam/common/.local/share/Steam")]
    for steam in steams:
        common = os.path.join(steam, "steamapps", "common")
        for game in ("ProjectZomboid", "ProjectZomboid/projectzomboid", "Project Zomboid Dedicated Server"):
            yield os.path.join(common, game, "jre64", "bin", name)
        for arch in ("aarch64", "x86_64"):
            yield os.path.join(common, "ProjectZomboid", "Project Zomboid.app", "Contents", "PlugIns",
                               "jre-" + arch, "Contents", "Home", "bin", name)
    for folder in os.environ.get("PATH", "").split(os.pathsep):
        if os.path.isabs(folder):
            yield os.path.join(folder, name)


def find_jfr(given):
    name = "jfr.exe" if os.name == "nt" else "jfr"
    if given:
        if not os.path.isfile(given):
            die(t("tool_missing", file=os.path.basename(given)), t("tool_missing_hint", tool=name))
        return os.path.abspath(given)
    for path in jfr_candidates(name):
        if os.path.isfile(path):
            return path
    die(t("tool_unknown", tool=name), t("tool_usage", tool=name), t("tool_optional"))


def method_name(method):
    """類別＋方法名，不分參數。lambda 這類隱藏類別的名稱尾端是記憶體位址，每次都不同，去掉才對得起來。"""
    if not method or not method.get("type"):
        return ""
    owner = re.sub(r"[./+]0x[0-9a-f]+$", "", method["type"]["name"]).replace("/", ".")
    return "%s.%s" % (owner, method["name"])


def jfr_event(text, methods):
    """一個事件的原文 → (事件名, 欄位, 堆疊方法名)。一格堆疊約 1.3 KB 且大量重複，方法那段查表就好；
    300 秒的錄製展開後近 1 GB，逐格 json.loads 要慢好幾倍。"""
    head, found, tail = text.partition(b'"frames": [{')
    event = json.loads(b'{"type"' + (head + b'"frames": []}}}' if found else text + b"}"))
    names = []
    # 每格固定是 "method"、"lineNumber"…；字串裡的引號會跳脫，不會誤切。最後一段是收尾，不是一格
    for frame in tail.split(b'"lineNumber"')[:-1]:
        key = frame[frame.index(b'"method"'):]
        if key not in methods:
            methods[key] = method_name(json.loads(b"{" + key.rstrip().rstrip(b",") + b"}")["method"])
        if methods[key]:
            names.append(methods[key])
    if found and not names:
        raise ValueError("stack layout")
    return event["type"], event["values"], names


def jfr_events(stream):
    """逐事件讀 `jfr print --json` 的輸出（位元組串流），一次只留一個事件；排版不是預期的樣子就丟 ValueError，
    不會默默少算。"""
    methods = {}
    rest = b""
    started = False
    for chunk in iter(lambda: stream.read(JFR_CHUNK), b""):
        rest = (rest + chunk).replace(b"\r\n", b"\n")
        if not started:
            _, started, rest = rest.partition(b'"events": [')
            if not started:
                raise ValueError("not jfr json")
            rest = rest.replace(b'{\n      "type"', b"", 1)
        *events, rest = rest.split(b'}, {\n      "type"')
        for text in events:
            yield jfr_event(text, methods)
        if len(rest) > JFR_EVENT_LIMIT:
            raise ValueError("event too large")
    last, closed, _ = rest.rpartition(b"\n    }]\n  }\n}")
    if closed:
        yield jfr_event(last, methods)
    elif not started or not rest.startswith(b"]"):
        raise ValueError("output cut off")


def run_jfr(tool, path):
    args = [tool, "-J-Dstdout.encoding=UTF-8", "print", "--json", "--events", ",".join(JFR_EVENTS),
            "--stack-depth", "2048", os.path.abspath(path)]
    try:
        # stderr 不轉述：可能帶本機路徑或 JAVA_TOOL_OPTIONS 的內容
        proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    except OSError as err:
        die(t("jfr_start", why=error_name(err)), t("jfr_start_hint"))
    problem = None
    with proc:
        try:
            yield from jfr_events(proc.stdout)
        except (ValueError, KeyError, TypeError) as err:
            problem = err
        finally:
            if problem or sys.exc_info()[0]:
                proc.kill()
    if problem or proc.returncode:
        die(t("jfr_failed", file=shown_file(path), code=proc.returncode), t("jfr_failed_hint"))


def instant(text):
    """JFR 與 metadata 的時間（奈秒精度、帶時區）→ UTC 奈秒整數。"""
    found = re.fullmatch(r"(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d)(?::(\d\d)(?:\.(\d{1,9}))?)?(?:Z|([+-])(\d\d):(\d\d))",
                         str(text), re.ASCII)
    if not found:
        raise Unreadable(t("jfr_time"))
    *stamp, fraction, sign, hours, minutes = found.groups()
    try:
        since = datetime.datetime(*(int(part or 0) for part in stamp)) - datetime.datetime(1970, 1, 1)
    except ValueError:
        raise Unreadable(t("jfr_time")) from None
    seconds = since.days * 86400 + since.seconds
    if sign:
        seconds -= int(sign + "1") * (int(hours) * 3600 + int(minutes) * 60)
    return seconds * 10 ** 9 + int((fraction or "").ljust(9, "0"))


def span_ms(text):
    """ISO-8601 時間長度（PT0.0682738S）→ ms；沒有值回 None。"""
    found = re.match(r"PT(?=\d)(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$", str(text))
    if not found:
        return None
    hours, minutes, seconds = (float(part or 0) for part in found.groups())
    return (hours * 3600 + minutes * 60 + seconds) * 1000


def analyze_jfr(events, meta, thread_id):
    """meta 是 None 時用整份 JFR。執行緒先看指定值、再看 metadata，最後才照名稱找；不挑樣本最多的那條。"""
    meta = meta or {}
    window = (instant(meta["startUtc"]), instant(meta["endUtc"])) if "startUtc" in meta and "endUtc" in meta else None
    wanted = thread_id or meta.get("engineThreadId")
    threads, outside, stats = {}, Counter(), {}
    vm = {name: [] for name in JFR_VM_EVENTS}
    first = last = None
    for kind, values, names in events:
        if kind not in JFR_EVENTS:
            continue
        start, took = instant(values["startTime"]), span_ms(values.get("duration"))
        end = start + int((took or 0) * 10 ** 6)
        first, last = min(first or start, start), max(last or end, end)
        if kind != JFR_SAMPLE:
            vm[kind].append((start, end, span_ms(values.get("longestPause")) if kind == JFR_GC else took))
            continue
        thread = values.get("sampledThread") or {}
        tid, name = thread.get("javaThreadId"), thread.get("javaName") or thread.get("osName") or "?"
        if window and not window[0] <= start < window[1]:
            outside[tid] += 1
            continue
        threads.setdefault(tid, [name, 0])[1] += 1
        if tid != wanted if wanted else name not in MAIN_THREADS.values():
            continue
        if tid not in stats:
            stats[tid] = SimpleNamespace(samples=0, missing=0, cut=0, lua=0, unknown=0, own=Counter(), total=Counter())
        stat = stats[tid]
        if not names:
            stat.missing += 1
            continue
        truncated = values["stackTrace"].get("truncated") is True
        stat.samples += 1
        stat.cut += truncated
        stat.own[names[0]] += 1
        stat.total.update(set(names))
        if any(name.startswith("se.krka.kahlua.") for name in names):
            stat.lua += 1
        elif truncated:
            stat.unknown += 1

    source = "thread_arg" if thread_id else "thread_meta" if wanted else "thread_name"
    if not wanted:
        name = MAIN_THREADS.get(meta.get("side"))
        if name is None:  # 只有客戶端會建立 MainThread，專服沒有；兩個名稱都在時不是歧義
            name = "MainThread" if any(name == "MainThread" for name, _ in threads.values()) else "main"
        found = [tid for tid, (label, _) in threads.items() if label == name]
        wanted = found[0] if len(found) == 1 else None
    if threads and wanted not in threads and source != "thread_meta":
        order = sorted(threads.items(), key=lambda item: -item[1][1])
        die(t("thread_absent", id=thread_id) if thread_id else t("thread_unclear"),
            *[t("thread_row", id=tid, name=label, count=count) for tid, (label, count) in order[:15]],
            t("thread_hint"))
    stat = stats.get(wanted) or SimpleNamespace(samples=0, missing=0, cut=0, lua=0, unknown=0, own=Counter(),
                                                total=Counter())
    return SimpleNamespace(
        window=window, thread=wanted, thread_name=threads.get(wanted, ["?"])[0], source=source,
        outside=outside[wanted], vm=vm, edges=window or (first, last), stat=stat, samples=stat.samples,
        rows={name: (stat.own[name], total) for name, total in stat.total.items()}, methods=len(stat.total))


def print_jfr(tag, name, meta, result):
    if meta:
        print_conditions(tag, name, meta)
    else:
        out(t("title_name", tag=tag, name=name))
        out(t("jfr_nometa"))
    out()
    stat = result.stat
    if result.thread is None:
        out(t("jfr_nosamples"))
    else:
        out(t("thread_line", name=result.thread_name, id=result.thread, source=t(result.source), count=stat.samples))
    out(t("jfr_window", count=result.outside) if result.window else t("jfr_whole"))
    if stat.missing or stat.cut:
        out(t("engine_partial", missing=stat.missing, cut=stat.cut))
    if stat.samples:
        out()
        out(t("lua_title"))
        print_table([t("lua_ratio"), t("col_samples"), t("lua_verdict")],
                    [[pct(count, stat.samples), str(count), t(label)] for count, label in (
                        (stat.lua, "lua_yes"), (stat.samples - stat.lua - stat.unknown, "lua_no"),
                        (stat.unknown, "lua_cut"))])
    out()
    out(t("vm_title"))
    rows = []
    for kind in JFR_VM_EVENTS:
        events = result.vm[kind]
        spans = [ms for _, _, ms in events if ms is not None]
        near = [ms or 0 for start, end, ms in events
                if start < result.edges[0] + EDGE_NS or end > result.edges[1] - EDGE_NS]
        rows.append([str(len(events)), fmt(max(spans, default=None)),
                     "-" if kind == JFR_GC or not spans else fmt(math.fsum(spans)),
                     t("vm_near_cell", count=len(near), ms=fmt(max(near))) if near
                     else t("vm_near_none") if events else "-", t(kind)])
    print_table([t(head) for head in ("vm_count", "vm_max", "vm_sum", "vm_near", "vm_event")], rows)
    out(t("vm_edges" if result.window else "vm_edges_guess"))
    out(t("vm_note"))


def report_jfr(paths, args):
    tool = find_jfr(args.jfr_tool)
    ids = args.thread_id * len(paths) if len(args.thread_id) == 1 else args.thread_id or [None] * len(paths)
    sides = []
    for path in paths:
        folder = path if os.path.isdir(path) else os.path.dirname(os.path.abspath(path))
        file = os.path.join(path, JFR_NAME) if os.path.isdir(path) else path
        if not os.path.isfile(file):
            die(t("jfr_missing", name=shown(path)))
        # 改過名的 JFR 不套用旁邊的 metadata：那可能是另一份錄製的
        meta_path = os.path.join(folder, META_NAME)
        meta = load_meta(shown(path), meta_path) \
            if os.path.basename(file) == JFR_NAME and os.path.isfile(meta_path) else None
        sides.append((path, file, meta))
    results = []
    for (path, file, meta), thread_id in zip(sides, ids):
        print(clean(t("jfr_reading", name=shown(path))), file=sys.stderr)
        try:
            results.append(analyze_jfr(run_jfr(tool, file), meta, thread_id))
        except (LookupError, TypeError, AttributeError):  # 是 JSON，但事件少了欄位或型別不對
            die(t("jfr_odd", file=shown_file(file)), t("jfr_failed_hint"))
    metas = [meta for _, _, meta in sides]
    if len(paths) == 2 and all(metas):
        print_banner(*metas)
    tags = ("baseline", "candidate") if len(paths) == 2 else (t("this_capture"),)
    for tag, (path, _, meta), result in zip(tags, sides, results):
        if tag == "candidate":
            out()
        print_jfr(tag, shown(path), meta, result)
    if len(paths) == 1:
        if results[0].samples:
            out()
            print_methods(results[0].samples, results[0].rows, args)
    elif all(result.samples for result in results):
        print_engine_diff(*results, args)
    else:
        out()
        out(t("jfr_nodiff"))
    if len(paths) == 2 and all(metas):
        print_warnings(collect_warnings(*metas))


def positive(text):
    if not re.fullmatch(r"0*[1-9][0-9]{0,17}", text):
        raise argparse.ArgumentTypeError(t("bad_positive"))
    return int(text)


def main():
    # --help 與參數錯誤也要用對的語言，所以先只認 --lang
    early = argparse.ArgumentParser(add_help=False, allow_abbrev=False)
    early.add_argument("--lang", nargs="?")
    chosen = early.parse_known_args()[0].lang
    set_language(chosen if chosen in LANGS else system_language())
    ap = Parser(description=t("about"), allow_abbrev=False)
    ap.add_argument("captures", nargs="+", metavar=t("arg_capture"), help=t("help_capture"))
    ap.add_argument("--lang", choices=LANGS, help=t("help_lang"))
    ap.add_argument("--jfr", action="store_true", help=t("help_jfr"))
    ap.add_argument("--jfr-tool", metavar=t("arg_file"), help=t("help_tool"))
    ap.add_argument("--thread-id", type=positive, action="append", default=[], metavar="ID", help=t("help_thread"))
    ap.add_argument("--top", type=positive, default=25, metavar="N", help=t("help_top"))
    ap.add_argument("--sort", choices=sorted(SORT_KEYS), help=t("help_sort"))
    args, extra = ap.parse_known_intermixed_args()
    if extra:  # 只印選項名稱，後面接的內容可能是本機路徑
        names = [found.group() for found in (re.match(r"--?[A-Za-z][\w-]*", text) for text in extra) if found]
        ap.error(t("bad_unknown", names=" ".join(names) or "-"))
    if len(args.captures) > 2:
        ap.error(t("bad_captures"))
    if not args.jfr and (args.jfr_tool or args.thread_id):
        ap.error(t("bad_jfr_only"))
    if args.jfr and args.sort == "calls":
        ap.error(t("bad_jfr_sort"))
    if len(args.thread_id) > len(args.captures):
        ap.error(t("bad_threads"))
    for path in args.captures:
        if not os.path.exists(path):
            die(t("not_found", name=shown(path)))
        if not args.jfr and path.lower().endswith(".jfr"):
            die(t("bad_jfr_file", file=shown_file(path)))
    if args.jfr:
        report_jfr(args.captures, args)
    elif len(args.captures) == 1:
        report_one(load_capture(t("this_capture"), args.captures[0]), args)
    else:
        report_two(load_capture("baseline", args.captures[0]), load_capture("candidate", args.captures[1]), args)


def run():
    """main() 加上讀檔時才會冒出來的例外；一律說明後以結束碼 2 中止。"""
    try:
        main()
    except OSError as exc:
        die(t("read_failed", why=error_name(exc)))
    except UnicodeDecodeError:
        die(t("read_failed", why=t("not_utf8")))
    except csv.Error:
        die(t("read_failed", why=t("bad_csv")))
    except (ValueError, OverflowError) as exc:
        die(t("read_failed", why=exc if isinstance(exc, Unreadable) else error_name(exc)))


if __name__ == "__main__":
    for _stream in (sys.stdout, sys.stderr):
        # 導到檔案或管線時，非中文 Windows 的預設編碼印不出中文（MOD 名也可能是中文）：換成 UTF-8；印得出的照舊
        try:
            "錄製…".encode(_stream.encoding)
            _stream.reconfigure(errors="replace")
        except UnicodeEncodeError:
            _stream.reconfigure(encoding="utf-8", errors="replace")
    run()
