# -*- coding: utf-8 -*-
"""compare_profiles 的資料防線自檢：損毀的 capture 必須被拒絕，不能變成一份看起來
正常的比較表。

    python test_compare_profiles.py     （和 compare_profiles.py 放在同一個資料夾，從哪裡執行都可以）

只用標準庫，不需要遊戲、JDK 或測試框架。每個情境都對真檔案跑真函式。
"""
import contextlib
import importlib.util
import io
import json
import os
import re
import shutil
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "cmp_profiles", os.path.join(HERE, "compare_profiles.py"))
cp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(cp)


def row(mod, file, line, name, calls, total, own, longest, thrown=0):
    """summary.csv 的一列，數字照核心的寫法：ms 固定六位小數。"""
    return "%s,%s,%d,%s,%d,%.6f,%.6f,%.6f,%d\n" % (mod, file, line, name, calls, total, own, longest, thrown)


def without(meta, *keys):
    return {key: value for key, value in meta.items() if key not in keys}


HEADER = "mod,file,line,name,calls,inclusive_ms,exclusive_ms,max_ms,thrown\n"
ROW = row("MiniMap", "media/lua/client/MiniMap.lua", 10, "draw", 120, 48.5, 31.25, 2.5)
ROW2 = row("MiniMap", "media/lua/client/MiniMap.lua", 44, "tick", 30, 1.5, 1.5, 0.5, 1)
META = {"schemaVersion": 1, "durationSeconds": 60.0, "complete": True,
        "captureId": "cap-1", "rowsWritten": 2}

failures = 0


def check(ok, label):
    global failures
    if ok:
        print("  PASS  " + label)
    else:
        failures += 1
        print("  FAIL  " + label)


def rejects(label, fn):
    """fn 必須以 exit code 2 中止；回傳它寫到 stderr 的說明。"""
    err = io.StringIO()
    try:
        with contextlib.redirect_stderr(err):
            fn()
    except SystemExit as stop:
        check(stop.code == 2, label)
        return err.getvalue()
    check(False, label + "（沒有中止，等於默默接受了損毀資料）")
    return ""


def capture_dir(tmp, name, csv_text, meta):
    path = os.path.join(tmp, name)
    os.makedirs(path)
    with open(os.path.join(path, "summary.csv"), "w", encoding="utf-8") as f:
        f.write(csv_text)
    with open(os.path.join(path, "metadata.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f)
    return path


def run_once(*argv):
    out, err, saved, code = io.StringIO(), io.StringIO(), sys.argv, 0
    try:
        sys.argv = ["compare_profiles.py", *argv]
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            cp.run()
    except SystemExit as stop:
        code = stop.code
    finally:
        sys.argv = saved
    return code, out.getvalue(), err.getvalue()


not_english = []
NUMBER = re.compile(r"\d+(?:\.\d+)*")


def run_main(*argv):
    """照命令列跑一次繁中，回傳 (結束碼, stdout, stderr)。同樣的參數先跑一次英文：結束碼要相同、
    該有的輸出都要有、報表裡的數字一個不差，而且只有 ASCII（樣本的 MOD 名與檔名都是 ASCII，出現別的字
    就是混進了中文）。"""
    english, result = run_once(*argv, "--lang", "en"), run_once(*argv, "--lang", "zh")
    if english[0] != result[0] or [bool(text) for text in english[1:]] != [bool(text) for text in result[1:]] \
            or sorted(NUMBER.findall(english[1])) != sorted(NUMBER.findall(result[1])) \
            or not "".join(english[1:]).isascii():
        not_english.append(" ".join(os.path.basename(arg) for arg in argv))
    return result


def cells(text, tail):
    """表格裡以 tail 結尾的第一列，切成欄位；找不到回空清單。"""
    return next((line.split() for line in text.splitlines() if line.endswith(tail)), [])


# ===== jfr print --json 的固定樣本：照 JDK 25 的實際排版縮寫 =====

def jfr_frame(owner, name):
    return """{
            "method": {
              "type": {
                "classLoader": {
                  "type": null, 
                  "name": "app"
                }, 
                "name": "%s", 
                "modifiers": 1, 
                "hidden": false
              }, 
              "name": "%s", 
              "descriptor": "(Ljava\\/lang\\/Object;)V", 
              "hidden": false
            }, 
            "lineNumber": 12, 
            "bytecodeIndex": 3, 
            "type": "Inlined"
          }""" % (owner, name)


def jfr_event(kind, values):
    return """{
      "type": "%s", 
      "values": {
        %s
      }
    }""" % (kind, ", \n        ".join(values))


def jfr_sample(time, tid, thread, frames, truncated=False):
    stack = "null" if frames is None else """{
          "truncated": %s, 
          "frames": [%s]
        }""" % (str(truncated).lower(), ", ".join(jfr_frame(*frame) for frame in frames))
    return jfr_event("jdk.ExecutionSample", [
        '"startTime": "%s"' % time,
        """"sampledThread": {
          "osName": "%s", 
          "osThreadId": 9, 
          "javaName": "%s", 
          "javaThreadId": %d, 
          "virtual": false
        }""" % (thread, thread, tid),
        '"stackTrace": ' + stack, '"state": "STATE_RUNNABLE"'])


def jfr_text(*events):
    return '{\n  "recording": {\n    "events": [%s]\n  }\n}' % ", ".join(events)


with tempfile.TemporaryDirectory() as tmp:
    check("缺 metadata.json" in rejects("沒有 metadata.json → 中止", lambda: cp.load_meta("perf", os.path.join(tmp, "x"))),
          "被別的腳本 import 時訊息是繁中")

    print("情境一：正常的 capture 照樣讀得出來")
    good = capture_dir(tmp, "good", HEADER + ROW + ROW2, META)
    agg, count = cp.load_rows(os.path.join(good, "summary.csv"))
    check(count == 2, "資料列數回報 2")
    slot = agg[("MiniMap", "media/lua/client/MiniMap.lua")]
    check(slot["calls"] == 150 and slot["inclusive_ms"] == 50.0, "同檔案合併加總")
    check(slot["max_ms"] == 2.5, "max_ms 取最大值而非相加")
    full, _ = cp.load_rows(os.path.join(good, "summary.csv"), details=True)
    check([r["line"] for r in full[("MiniMap", "media/lua/client/MiniMap.lua")]["entries"]]
          == ["10", "44"], "入口保留各自行號")
    named = row("named", "<named>", 0, "Map:draw", 10, 3, 2, 1)
    mixed = capture_dir(tmp, "sections", HEADER + named + named + named.replace("draw", "load"),
                        dict(META, rowsWritten=3))
    rows, _ = cp.load_rows(os.path.join(mixed, "summary.csv"))
    check(set(rows) == {("named", "Map:draw"), ("named", "Map:load")}, "按具名標籤分列")
    check(not cp.identifiable(("named", "Map:draw"), rows[("named", "Map:draw")]), "同名衝突不對照")
    code, text, _ = run_main(good, mixed, "--sort", "calls")
    check(code == 0 and "1 次呼叫執行中出過錯" in text, "兩份對照明示出過錯的呼叫")
    check(cells(text, "media/lua/client/MiniMap.lua")[:3] == ["2.50", "-", "未出現"]
          and cells(text, "Map:load")[:3] == ["-", "0.17", "新增"], "單側缺席寫新增／未出現，不補零")
    check(cells(text, "Map:draw")[:3] == ["-", "0.33", "-"], "同名衝突沒有差值")

    print("情境二：CSV 數值損毀一律中止，不補 0")
    truncated = capture_dir(tmp, "truncated", HEADER + ROW +
                            "MiniMap,media/lua/client/MiniMap.lua,44,tick,30\n", META)
    out = rejects("被截短的最後一列 → 中止",
                  lambda: cp.load_rows(os.path.join(truncated, "summary.csv")))
    check("補 0" in out, "訊息點名「不補 0」的理由")
    FINE = row("MiniMap", "f.lua", 1, "draw", 30, 5, 4, 2)
    for name, old, new, label in (
            ("nonnum", "5.000000", "n/a", "非數字 → 中止"),
            ("nan", "5.000000", "NaN", "NaN → 中止"),
            ("inf", "5.000000", "Infinity", "Infinity → 中止"),
            ("neg", "5.000000", "-5.000000", "負數 ms → 中止"),
            ("frac", ",30,", ",3.5,", "非整數 calls → 中止"),
            ("score", ",30,", ",3_0,", "3_0：Python 看得懂，但核心不會這樣寫 → 中止"),
            ("wide", ",30,", ",３０,", "全形數字 → 中止"),
            ("tiny", "2.000000", "1e-999", "1e-999 會變成 0 → 中止"),
            ("digits", "5.000000", "5.0", "ms 不是六位小數 → 中止"),
            ("long", "5.000000", "9" * 400 + ".000000", "大到不是毫秒 → 中止"),
            ("lineno", ",1,draw", ",x,draw", "行號不是整數 → 中止"),
            ("never", ",30,", ",0,", "呼叫 0 次卻有一列 → 中止"),
            ("throws", ",0\n", ",31\n", "例外比次數多 → 中止"),
            ("own", "4.000000", "5.000001", "自身比總計大 → 中止"),
            ("nolongest", "2.000000", "0.000000", "有總計但最久是 0 → 中止"),
            ("peak", "2.000000", "0.166666", "每次都最久也湊不到總計 → 中止"),
            ("longest", "2.000000", "5.000001", "最久比總計大 → 中止")):
        broken = capture_dir(tmp, name, HEADER + FINE.replace(old, new), dict(META, rowsWritten=1))
        out = rejects(label, lambda p=broken: cp.load_rows(os.path.join(p, "summary.csv")))
        check("第 2 行" in out and (new.strip(",\n") not in out or len(new) < 5), "訊息指出哪一行，不印原值")
    edge = capture_dir(tmp, "edge", HEADER + row("MiniMap", "f.lua", 0, "x", 1, 5, 5, 5, 1), dict(META, rowsWritten=1))
    check(cp.load_rows(os.path.join(edge, "summary.csv"))[1] == 1, "剛好相等的邊界值照收")

    print("情境三：rowsWritten 與實際列數不符 → 中止")
    meta_short = dict(META, rowsWritten=5)
    rejects("rowsWritten=5 但只有 2 列 → 中止",
            lambda: cp.check_row_count("baseline", "summary.csv", meta_short, 2))
    cp.check_row_count("baseline", "summary.csv", META, 2)
    check(True, "對得上時不中止")

    print("情境四：metadata 的 durationSeconds 必須是有限正數")
    for name, duration, label in (("inf_dur", float("inf"), "Infinity → 中止"),
                                  ("nan_dur", float("nan"), "NaN → 中止"),
                                  ("tiny_dur", 1e-320, "小到除出來是無限大 → 中止"),
                                  ("zero_dur", 0, "0 秒 → 中止")):
        bad = capture_dir(tmp, name, HEADER + ROW,
                          dict(META, durationSeconds=duration, rowsWritten=1))
        rejects(label, lambda p=bad: cp.load_meta("baseline", os.path.join(p, "metadata.json")))
    # 有寫卻不對的值：整份拒絕，不能當成「沒寫」。真實錄製的 error 沒有錯誤時就是 null，照收
    WRITTEN = dict(META, side="client", pzVersion="42.23.0 aaaa", jvmVersion="25", patchVersion="1", filter="", dropped=0,
                   unfinished=0, unattributed=0, threads=1, sourceLimit=2048, requestedSeconds=60, error=None,
                   engineThreadId=3, startUtc="2026-12-20T20:58:32.1Z", endUtc="2026-12-20T20:59:32.1Z")

    def meta_of(name, meta):
        path = capture_dir(tmp, name, HEADER + ROW + ROW2, meta)
        return cp.load_meta("baseline", os.path.join(path, "metadata.json"))

    check(meta_of("m_fine", WRITTEN) == WRITTEN, "核心寫的 metadata 照收")
    for n, key in enumerate(without(WRITTEN, *META)):
        check(key not in meta_of("m_no%d" % n, without(WRITTEN, key)), "沒有 %s：照樣讀" % key)
    n = 0
    for keys, values in ((("dropped", "unfinished", "unattributed", "rowsWritten", "threads", "sourceLimit",
                           "engineThreadId"), ("oops", "2", -2, 1.5, True, None, [], 10 ** 400)),
                         (("sourceLimit", "engineThreadId"), (0,)),
                         (("requestedSeconds",), ("60", 0, -1, 1e-320, None, float("nan"), float("inf"), 10 ** 400)),
                         (("captureId", "side", "pzVersion", "jvmVersion", "patchVersion", "filter"), ([], {}, 5, None)),
                         (("startUtc", "endUtc"), ("oops", "", 5, None, "2026-13-20T20:58:32Z", "2026-12-20T25:58:32Z",
                                                   "2026-12-20T20:58:32", "2026-12-20T20:58:32Z\n")),
                         (("error",), ("", 5, False, []))):
        accepted = []
        for key in keys:
            for value in values:
                n += 1
                err = io.StringIO()
                try:
                    with contextlib.redirect_stderr(err):
                        meta_of("m_bad%d" % n, dict(WRITTEN, **{key: value}))
                    accepted.append((key, value))
                except SystemExit as stop:
                    if stop.code != 2 or "- %s 應該是" % key not in err.getvalue() or "oops" in err.getvalue():
                        accepted.append((key, value))
        check(accepted == [], "值不對就拒絕並點名欄位：" + "、".join(keys) + "".join("；漏了 %s=%.30r" % item for item in accepted))
    for name, change, reason in (
            ("conflict", {"dropped": 3}, "complete 和 dropped、error 互相矛盾"),
            ("conflict_error", {"error": "disk full"}, "互相矛盾"),
            ("conflict_open", {"unfinished": 1}, "unfinished 比 dropped 大"),
            ("conflict_none", {"complete": False}, "互相矛盾"),
            ("backwards", {"endUtc": "2026-12-20T20:58:31Z"}, "endUtc 沒有晚於 startUtc"),
            ("same_time", {"endUtc": WRITTEN["startUtc"]}, "endUtc 沒有晚於 startUtc")):
        check(reason in rejects("互相矛盾 → 中止：" + name, lambda n=name, c=change: meta_of("m_" + n, dict(WRITTEN, **c))),
              "說明原因：" + reason)
    check(meta_of("m_lost", dict(WRITTEN, complete=False, dropped=3, unfinished=1))["dropped"] == 3, "有缺漏但前後一致：照收")

    print("情境五：complete=false 必須明確告警，不能被當成已證實的改善")
    incomplete = dict(META, complete=False, dropped=7)
    check(cp.incomplete_sides(META, incomplete) == ["candidate"], "點名不完整的那一側")
    check(cp.incomplete_sides(META, META) == [], "兩側都完整時不誤報")
    warnings = cp.collect_warnings(META, incomplete)
    check(any("已證實" in w for w in warnings), "警告文字否定「已證實的改善」")
    check(any("沒有收錄" in w for w in warnings), "沒收錄的呼叫另外列一條警告")
    counted_only = dict(META, unattributed=785)
    check(cp.collect_warnings(META, counted_only) == cp.collect_warnings(META, META),
          "只有量不到的呼叫：不多出警告（不會變成僅供診斷）")
    check(cp.collect_notes(META, counted_only) == [
        "candidate：有 785 次呼叫量不到（不是 Lua 函式，只計次、不計時，不影響上表）"], "量不到的次數改列附註")

    print("情境六：pzVersion 拆成版本與完整性摘要（42.22 起尾端多一段）")
    armed = "42.22.2 3d39148846 agents=1"

    def pz_warnings(a, b):
        return [w for w in cp.collect_warnings(dict(META, pzVersion=a), dict(META, pzVersion=b))
                if "PZ 版本" in w or "完整性摘要" in w]

    check(pz_warnings(armed, armed) == [], "完全相同：不警告")
    check(pz_warnings(armed, "42.22.2 3d39148846 integrity=pending") == [],
          "同版本、一側報告還沒算完：不警告")
    for other, label in (("42.22.2 3d39148846 classpath=3,agents=2", "同版本、摘要不同：只列完整性摘要"),
                         ("42.22.2 3d39148846", "同版本、一側沒有摘要：只列完整性摘要")):
        found = pz_warnings(armed, other)
        check(len(found) == 1 and "完整性摘要" in found[0], label)
    found = pz_warnings("42.21.0 4a0e9546ec", armed)
    check(len(found) == 1 and "PZ 版本" in found[0] and "agents" not in found[0],
          "版本不同：只列 PZ 版本，不帶摘要")

    print("情境七：原版檔的完整路徑不帶遊戲安裝位置進主鍵")
    tail = ",476,prerender,10,5.000000,5.000000,1.000000,0\n"
    keys = []
    for name, root in (("install_d", "D:/Games/ProjectZomboid"), ("install_e", "E:/Other/ProjectZomboid")):
        path = capture_dir(tmp, name, HEADER + "vanilla," + root + "/media/lua/client/ISUI/ISButton.lua" + tail
                           + "SomeMod,42/media/lua/client/A.lua" + tail, dict(META, rowsWritten=2))
        keys.append(sorted(cp.load_rows(os.path.join(path, "summary.csv"))[0]))
    check(keys[0] == keys[1], "遊戲裝在不同位置：原版的列主鍵相同")
    check(("vanilla", "media/lua/client/ISUI/ISButton.lua") in keys[0], "原版檔切到 media/lua/ 起")
    check(("SomeMod", "42/media/lua/client/A.lua") in keys[0], "MOD 的相對路徑原樣保留")

    print("情境八：單份報表")
    FULL = dict(META, side="client", pzVersion="42.23.0 bda9fe80f6 agents=1", jvmVersion="25.0.5.1", filter="",
                dropped=0, unfinished=0, threads=1, requestedSeconds=60, sourceLimit=2048, rowsWritten=6)
    LUA = (HEADER
           + row("vanilla", "D:/Games/ProjectZomboid/media/lua/client/ISUI/ISButton.lua", 112, "prerender", 600, 700, 600, 9)
           + row("MiniMap", "42/media/lua/client/MiniMap.lua", 10, "draw", 120, 200, 200, 2.5)
           + row("MiniMap", "42/media/lua/client/Tiny.lua", 3, "tick", 1, 0.03, 0.03, 0.03)
           + row("MiniMap", "42/media/lua/client/Zero.lua", 4, "none", 1, 0, 0, 0)
           + row("named", "<named>", 0, "Map:draw", 60, 60, 60, 1)
           + row("?", "<unknown>", 0, "lost", 40, 40, 40, 1))
    single = capture_dir(tmp, "single", LUA, FULL)
    code, text, _ = run_main(single)
    check(code == 0 and "42.23.0 bda9fe80f6（Java 25.0.5.1）" in text and "多人連線的客戶端" in text
          and "60.0 秒" in text and "6 列，和錄製時記下的列數相符；最多可收 2048 個來源" in text, "先印錄製條件")
    check("Lua 合計：15.00 ms/s（單執行緒，相當於每秒 1.5% 的時間）" in text, "單執行緒換算成每秒占比")
    check(cells(text, "  原版") == ["10.00", "66.7%", "11.67", "10.00", "9.00", "1", "原版"], "依 MOD：原版一組")
    check(cells(text, "  MiniMap")[-2:] == ["3", "MiniMap"], "依 MOD：同一個 MOD 的檔案合併")
    check(cells(text, "其他來源（找不到檔案）")[-2] == "1" and cells(text, "  具名區段")[-2] == "1",
          "依 MOD：找不到來源與具名區段各自一組")
    check(cells(text, "media/lua/client/ISUI/ISButton.lua")[-2:] == ["原版", "media/lua/client/ISUI/ISButton.lua"],
          "依檔案：原版只留 media/lua/ 以後")
    check(cells(text, "42/media/lua/client/MiniMap.lua:10 draw")[0] == "3.33", "依來源：檔案:行 函式")
    check(cells(text, "Tiny.lua")[:3] == ["<0.01", "<0.1%", "<0.01"] and cells(text, "Zero.lua")[:2] == ["0.00", "0.0%"],
          "太小的正數印 <0.01、<0.1%，真的零才印零")
    check("引擎" not in text, "沒有 engine.csv 的舊檔不提引擎")
    order = [line.split()[-1] for line in run_main(single, "--sort", "calls", "--top", "2")[1].splitlines()
             if line.endswith(("  原版", "  MiniMap", "  具名區段"))]
    check(order == ["原版", "MiniMap"], "--sort 與 --top 有作用")

    code, text, _ = run_main(capture_dir(tmp, "server", LUA, dict(FULL, side="server", threads=2)))
    check(code == 0 and "專用伺服器" in text and "15.00 ms/s（2 條執行緒加總，不換算成百分比）" in text,
          "專服：多執行緒只印 ms/s 與執行緒數")
    for name, change, reason in (("filtered", {"filter": "Map"}, "這份是限定錄製，只收部分來源"),
                                 ("lossy", {"dropped": 3, "unfinished": 1, "complete": False}, "這份有缺漏")):
        code, text, _ = run_main(capture_dir(tmp, name, LUA, dict(FULL, **change)))
        check(code == 0 and "不顯示 Lua 合計與占比：" + reason in text and "Lua 合計：" not in text and "%" not in text,
              "不顯示合計、每秒占比與各列占比：" + reason)
        check("已收錄列小計：15.00 ms/s" in text and "不是 Lua 合計" in text and cells(text, "  MiniMap")[0] == "3.33",
              "小計標明不是 Lua 合計，各列照印")
    lost = capture_dir(tmp, "lost", HEADER, dict(FULL, rowsWritten=0, dropped=1, complete=False))
    code, text, _ = run_main(lost)
    check(code == 0 and "不顯示 Lua 合計與占比：這份有缺漏" in text and "0.00" not in text and "小計" not in text,
          "有缺漏又一列都沒有：不印成 0.00")
    code, text, _ = run_main(capture_dir(tmp, "full", LUA, dict(FULL, sourceLimit=6)))
    check("已收滿 6 個來源的上限" in text, "來源收滿時說明")
    code, text, _ = run_main(capture_dir(tmp, "legacy", LUA, without(META, "rowsWritten")))
    check(code == 0 and "無法確認 CSV 是否被截短" in text and "無法確認，這份沒有記錄缺漏數" in text
          and "不顯示 Lua 合計與占比" in text, "少了欄位：可讀，標明無法確認，不印合計")
    for key, reason in (("dropped", "無法確認有沒有收齊"), ("filter", "無法確認有沒有收全部來源"),
                        ("rowsWritten", "無法確認 CSV 是完整的")):
        text = run_main(capture_dir(tmp, "no_" + key, LUA, without(FULL, key)))[1]
        check(reason in text and "Lua 合計：" not in text and "%" not in text, "沒有 %s：%s，不印合計" % (key, reason))
    check("這份沒有執行緒數" in run_main(capture_dir(tmp, "no_threads", LUA, without(FULL, "threads")))[1],
          "沒有執行緒數：印合計，不換算成百分比")
    code, text, err = run_main(capture_dir(tmp, "short", LUA, dict(FULL, rowsWritten=7)))
    check(code == 2 and not text and "7 列" in err, "列數對不上：不出報表")

    # 60 秒只卡一次 180 ms：平均 3 ms/s，依 ms/s 排的表看不出來
    spiky = capture_dir(tmp, "spiky", LUA + row("MiniMap", "42/media/lua/client/Spike.lua", 9, "load", 1, 180, 10, 180),
                        dict(FULL, rowsWritten=7))

    def longest(text):
        return [line.split() for line in text[text.index("單次最久（"):].splitlines()[3:] if "media/lua" in line or "Map:draw" in line]

    code, text, _ = run_main(spiky)
    check(code == 0 and longest(text)[0] == ["180", "3.00", "0.02", "MiniMap", "42/media/lua/client/Spike.lua:9", "load"]
          and longest(text)[1][0] == "9.00", "單次最久的排最前面，和 --sort 無關")
    check("合計很低不能排除" in text and "平均才 3 ms/s" in text, "說明合計低不能排除偶爾的停頓")
    check(len(longest(run_main(spiky, "--top", "2", "--sort", "calls")[1])) == 2, "--top 也管得到單次最久")

    print("情境九：兩份對照的 MOD 差異與合計")
    OTHER = LUA.replace("120,200.000000,200.000000,2.5", "120,320.000000,320.000000,3.0") \
        .replace("named,<named>,0,Map:draw", "NewMod,42/media/lua/N.lua,1,x")
    second = capture_dir(tmp, "second", OTHER, FULL)
    code, text, _ = run_main(single, second)
    check(code == 0 and "+2.00 ms/s" in text, "兩邊的 Lua 合計與差")
    check(cells(text, "  MiniMap")[:3] == ["3.33", "5.33", "+2.00"], "MOD 差異帶正負號")
    check(cells(text, "  NewMod")[:3] == ["-", "1.00", "新增"]
          and cells(text, "  具名區段")[:3] == ["1.00", "-", "未出現"], "MOD 單側缺席不補零")
    check(cells(text, "其他來源（找不到檔案）")[2] == "-", "找不到來源的不計差值")
    # 只要一邊沒收齊就不能相減：少收的那份看起來會像變快
    text = run_main(single, lost)[1]
    check("無法比較：candidate 這份有缺漏" in text and "-15.00" not in text and "0.00 ms/s" not in text
          and "15.00 ms/s（單執行緒" in text, "candidate 有缺漏又沒有資料：不印 0.00 與總差")
    check(cells(text, "  MiniMap")[:3] == ["3.33", "-", "未出現"], "有缺漏那邊沒有的列寫未出現，不補零")
    text = run_main(os.path.join(tmp, "filtered"), os.path.join(tmp, "lossy"))[1]
    check("無法比較：baseline 這份是限定錄製，只收部分來源；candidate 這份有缺漏" in text
          and text.count("已收錄列小計 15.00 ms/s，不是 Lua 合計") == 2, "兩邊都不合格：兩個原因都寫，小計標明不是合計")
    check(cells(text, "  MiniMap")[:3] == ["3.33", "3.33", "0.00"], "兩邊都收錄到的列照樣比")

    print("情境十：引擎摘要 engine.csv")
    ENGINE = ("method,self_samples,total_samples\nzombie.GameWindow.run,140,200\njava.util.HashMap.getNode,40,50\n"
              "se.krka.kahlua.vm.KahluaThread.luaMainloop,20,90\n")
    STATUS = dict(FULL, engineStatus="ok", engineError=None, engineSamples=200, engineMissingStacks=2,
                  engineTruncatedStacks=1, engineMethodsTotal=3, engineRowsWritten=3, engineThreadId=79)

    def engine_dir(name, text, **change):
        path = capture_dir(tmp, name, LUA, dict(STATUS, **change))
        if text is not None:
            with open(os.path.join(path, "engine.csv"), "w", encoding="utf-8", newline="") as f:
                f.write(text)
        return path

    whole = engine_dir("engine", ENGINE)
    code, text, _ = run_main(whole)
    check(code == 0 and cells(text, "java.util.HashMap.getNode") == ["20.0%", "25.0%", "java.util.HashMap.getNode"]
          and "200 個樣本" in text and "2 次取樣沒有堆疊" in text, "占比的分母是 engineSamples")
    for name, broken, change, reason in (
            ("e_head", ENGINE.replace("self_samples", "self"), {}, "表頭不對"),
            ("e_order", ENGINE.replace("40,50", "50,40"), {}, "計數不合理"),
            ("e_over", ENGINE.replace("140,200", "140,201"), {}, "計數不合理"),
            ("e_never", ENGINE + "a.B.c,0,0\n", {"engineRowsWritten": 4, "engineMethodsTotal": 4}, "計數不合理"),
            ("e_nan", ENGINE.replace("40,50", "NaN,50"), {}, "不是 0 以上的整數"),
            ("e_score", ENGINE.replace("40,50", "4_0,50"), {}, "不是 0 以上的整數"),
            ("e_twice", ENGINE + "zombie.GameWindow.run,0,1\n", {"engineRowsWritten": 4, "engineMethodsTotal": 4}, "重複"),
            ("e_blank", ENGINE.replace("java.util.HashMap.getNode", " "), {}, "缺方法名"),
            ("e_short", ENGINE[:ENGINE.index("se.krka")], {}, "engine.csv 實際有 2 個"),
            ("e_kept", ENGINE, {"engineMethodsTotal": 500}, "最多寫 100 個"),
            ("e_gone", None, {}, "卻沒有 engine.csv"),
            ("e_bool", ENGINE, {"engineSamples": True}, "engineSamples 不是 0 以上的整數"),
            ("e_text", ENGINE, {"engineSamples": "200"}, "engineSamples 不是 0 以上的整數"),
            ("e_absent", ENGINE, {"engineRowsWritten": None}, "engineRowsWritten 不是 0 以上的整數"),
            ("e_minus", ENGINE, {"engineMissingStacks": -5}, "engineMissingStacks 不是 0 以上的整數"),
            ("e_stacks", ENGINE, {"engineTruncatedStacks": 201}, "對不上"),
            ("e_less", ENGINE.replace("140,200", "139,200"), {}, "對不上"),
            ("e_more", ENGINE.replace("140,200", "141,200"), {}, "對不上"),
            ("e_quiet", ENGINE, {"engineStatus": "no_samples"}, "對不上"),
            ("e_new", ENGINE, {"engineStatus": "partial"}, "不認得"),
            ("e_null", ENGINE, {"engineStatus": None}, "不認得"),
            ("e_error", None, {"engineStatus": "error", "engineError": "parse"}, "看不懂 capture.jfr")):
        code, text, _ = run_main(engine_dir(name, broken, **change))
        check(code == 0 and reason in text and "引擎熱點" not in text and "依來源" in text,
              "只拒絕引擎部分，Lua 報表照出：" + reason)
    orphan = capture_dir(tmp, "orphan", LUA, FULL)
    with open(os.path.join(orphan, "engine.csv"), "w", encoding="utf-8") as f:
        f.write(ENGINE)
    check("沒有引擎欄位可以核對" in run_main(orphan)[1], "metadata 沒有引擎欄位：不採用旁邊的 engine.csv")
    empty = engine_dir("e_none", ENGINE[:ENGINE.index("zombie")], engineStatus="no_samples", engineSamples=0,
                       engineMethodsTotal=0, engineRowsWritten=0, engineTruncatedStacks=0)
    code, text, _ = run_main(empty)
    check(code == 0 and "沒有取到樣本，不代表引擎沒花時間" in text, "沒有樣本：不說成零成本")

    cut = engine_dir("e_cut", "method,self_samples,total_samples\nzombie.New.tick,60,60\n"
                              "se.krka.kahlua.vm.KahluaThread.luaMainloop,20,90\n"
                     + "".join("zombie.Other%02d.tick,1,1\n" % n for n in range(98)),
                     engineMethodsTotal=110, engineRowsWritten=100)
    code, text, _ = run_main(whole, cut, "--top", "200")
    check(code == 0 and cells(text, "java.util.HashMap.getNode")[:3] == ["20.0%", "-", "未列入"]
          and cells(text, "zombie.New.tick")[:3] == ["-", "30.0%", "新增"], "只收錄部分方法的那份：缺席寫未列入，不當成零")
    check(cells(text, "se.krka.kahlua.vm.KahluaThread.luaMainloop")[:3] == ["10.0%", "10.0%", "0.0%"], "兩份並列比例")
    check("引擎熱點對照（比自身占比，差距大的在前；--sort inclusive 改比含呼叫占比）" in text
          and "引擎熱點對照（比含呼叫占比" in run_main(whole, cut, "--sort", "inclusive")[1], "標題寫明比哪一欄、怎麼換")
    check("只有 baseline 有可用的引擎摘要" in run_main(whole, single)[1], "只有一份有引擎摘要：說明，不並列")

    print("情境十一：jfr print --json 的解析")
    GAME, LUAVM = ("zombie\\/GameWindow", "run"), ("se\\/krka\\/kahlua\\/vm\\/KahluaThread", "luaMainloop")
    at = "2026-12-21T04:58:%s+08:00"
    SECRET = jfr_event("jdk.InitialEnvironmentVariable", [
        '"startTime": "%s"' % (at % "31.900000000"), '"key": "API_TOKEN"', '"value": "hunter2 D:\\\\/Games\\\\/x"'])
    JFR = jfr_text(
        SECRET,
        jfr_event("jdk.RetransformClasses", ['"startTime": "%s"' % (at % "32.093874400"), '"duration": "PT0.0682738S"',
                                             '"eventThread": null', '"stackTrace": null', '"classCount": 17']),
        jfr_sample(at % "31.950000000", 79, "MainThread", [("early\\/Only", "x"), GAME]),
        jfr_sample(at % "40.541180900", 79, "MainThread", [("java\\/util\\/HashMap", "getNode"), LUAVM, LUAVM, GAME]),
        jfr_sample(at % "41", 79, "MainThread", [LUAVM, ("zombie\\/GameWindow$$Lambda\\/0x000000000a2d0e88", "run"), GAME]),
        jfr_sample(at % "42", 79, "MainThread", [("zombie\\/GameWindow$$Lambda+0x00000000ffff0e88", "run")], truncated=True),
        jfr_sample(at % "43", 79, "MainThread", [("zombie\\/iso\\/IsoWorld$Inner", "update"), GAME]),
        jfr_sample(at % "44", 79, "MainThread", None),
        jfr_sample(at % "45", 3, "main", [("zombie\\/core\\/Render", "loop")]),
        jfr_event("jdk.GarbageCollection", ['"startTime": "%s"' % (at % "42.5"), '"duration": "PT0.186S"', '"gcId": 1',
                                            '"sumOfPauses": "PT0.00003S"', '"longestPause": "PT0.0125S"']),
        jfr_event("jdk.GCPhasePause", ['"startTime": "%s"' % (at % "42.5"), '"duration": "PT1M2.5S"', '"gcId": 1']))
    CLIENT = dict(FULL, startUtc="2026-12-20T20:58:32.100Z", endUtc="2026-12-20T20:58:52.100Z")

    def parse(text, **meta):
        return cp.analyze_jfr(cp.jfr_events(io.BytesIO(text.encode("utf-8"))), meta or None, None)

    result = parse(JFR, **CLIENT)
    check((result.samples, result.outside, result.stat.missing, result.stat.cut) == (4, 1, 1, 1),
          "只算起訖時間內、有堆疊的取樣")
    check(result.rows["java.util.HashMap.getNode"] == (1, 1)
          and result.rows["se.krka.kahlua.vm.KahluaThread.luaMainloop"] == (1, 2), "自身只算最上層；同堆疊重複只算一次")
    check(result.rows["zombie.GameWindow$$Lambda.run"] == (1, 2)
          and result.rows["zombie.iso.IsoWorld$Inner.update"] == (1, 1), "類別名改點號；lambda 尾端的記憶體位址去掉")
    check((result.stat.lua, result.stat.unknown) == (2, 1), "看得到 Lua、沒看到、被截斷分開算")
    check([ms for *_, ms in result.vm["jdk.GarbageCollection"]] == [12.5]
          and [ms for *_, ms in result.vm["jdk.GCPhasePause"]] == [62500.0], "GC 看最長停頓；時間長度換成 ms")
    check(parse(JFR.replace("\n", "\r\n"), **CLIENT).rows == result.rows, "Windows 換行也一樣")
    chunk, cp.JFR_CHUNK = cp.JFR_CHUNK, 61
    check(parse(JFR, **CLIENT).rows == result.rows, "事件跨讀取區塊也一樣")
    cp.JFR_CHUNK = chunk
    check(parse(jfr_text(), **CLIENT).samples == 0, "沒有任何事件")
    whole_file = parse(JFR)
    check(whole_file.window is None and whole_file.thread == 79 and whole_file.samples == 5
          and "early.Only.x" in whole_file.rows, "沒有 metadata：整份 JFR 範圍")
    server = parse(JFR, **dict(CLIENT, side="server"))
    check(server.thread == 3 and list(server.rows) == ["zombie.core.Render.loop"], "專服看 main")
    check(parse(JFR, **dict(CLIENT, engineThreadId=3)).thread == 3, "metadata 的 engineThreadId 優先於名稱")
    for text, label in ((JFR[:len(JFR) // 2], "中斷的輸出"), (JFR[:-12], "少了結尾"), ("not json", "不是 JSON"),
                        (JFR.replace('"lineNumber"', '"line"'), "堆疊格式變了")):
        try:
            parse(text, **CLIENT)
            check(False, "拒絕：" + label)
        except ValueError:
            check(True, "拒絕：" + label)
    twins = jfr_text(jfr_sample(at % "40", 3, "main", [GAME]), jfr_sample(at % "41", 8, "main", [GAME]))
    err = rejects("兩條同名執行緒：不猜，中止", lambda: parse(twins, **dict(CLIENT, side="server")))
    check("--thread-id 3  main（1 個樣本）" in err and "--thread-id 8  main（1 個樣本）" in err, "列出候選執行緒")

    print("情境十二：--jfr 報表與隱私")
    raw = capture_dir(tmp, "raw", LUA, CLIENT)
    lone = os.path.join(tmp, "lone")
    os.makedirs(lone)
    for folder in (raw, lone):
        with open(os.path.join(folder, "capture.jfr"), "wb") as f:
            f.write(b"FLR")
    real = cp.find_jfr, cp.run_jfr
    cp.find_jfr = lambda given: "jfr"
    cp.run_jfr = lambda tool, path: cp.jfr_events(io.BytesIO(JFR.encode("utf-8")))
    code, jfr_out, jfr_err = run_main("--jfr", raw)
    check(code == 0 and cells(jfr_out, "java.util.HashMap.getNode")[:2] == ["25.0%", "25.0%"]
          and cells(jfr_out, "看得到 Lua 執行路徑")[:2] == ["50.0%", "2"], "熱點與 Lua 比例")
    check("1 次，最長 68.27 ms" in jfr_out, "啟停附近的類別重轉換有標出來")
    code, lone_out, lone_err = run_main("--jfr", os.path.join(lone, "capture.jfr"))
    check(code == 0 and "整份 JFR 範圍" in lone_out and "沒有 metadata.json" in lone_out, "只有 JFR：標明範圍")
    code, pair_out, pair_err = run_main("--jfr", raw, raw)
    check(code == 0 and "引擎熱點對照" in pair_out, "兩份 JFR 並列")
    check(run_main("--jfr", raw, "--thread-id", "999")[0] == 2, "指定的執行緒沒有樣本：中止")
    text = run_main("--jfr", raw, "--thread-id", "3")[1]
    check("你指定的執行緒正在跑" in text and "主執行緒" not in text and "遊戲主執行緒正在跑" in jfr_out,
          "用 --thread-id 選的執行緒不說成遊戲主執行緒")
    cp.run_jfr = lambda tool, path: iter([("jdk.ExecutionSample", {"startTime": at % "41", "sampledThread": 5}, [])])
    code, text, err = run_main("--jfr", raw)
    check(code == 2 and not text and "看不懂 raw/capture.jfr 的事件內容" in err, "事件的型別不對：中止並說明，不噴程式錯誤")
    cp.run_jfr = lambda tool, path: cp.jfr_events(io.BytesIO(twins.encode("utf-8")))
    check(run_main("--jfr", os.path.join(lone, "capture.jfr"))[0] == 2, "分不出主執行緒：中止")
    cp.run_jfr = lambda tool, path: cp.jfr_events(io.BytesIO(jfr_text().encode("utf-8")))
    check("無法對照" in run_main("--jfr", raw, raw)[1], "沒有樣本：不並列")
    cp.find_jfr, cp.run_jfr = lambda given: sys.executable, real[1]
    code, text, err = run_main("--jfr", raw)
    check(code == 2 and "jfr 沒能讀完 raw/capture.jfr" in err, "jfr 失敗：中止")
    cp.find_jfr = lambda given: os.path.join(raw, "capture.jfr")
    code, text, err = run_main("--jfr", raw)
    check(code == 2 and "執行不了 jfr" in err, "執行檔不能執行：中止")
    cp.find_jfr = real[0]
    shown = "".join((jfr_out, jfr_err, lone_out, lone_err, pair_out, pair_err))
    check(not re.search("API_TOKEN|hunter2|InitialEnvironment", shown), "環境變數之類的事件不輸出")
    check("jdk.InitialEnvironmentVariable" not in cp.JFR_EVENTS and len(cp.JFR_EVENTS) == 5, "只向 jfr 要求五種事件")

    leaky = capture_dir(tmp, "leaky", LUA.replace("42/media/lua/client/Tiny.lua", "/home/someone/Zomboid/x.txt"),
                        dict(FULL, error="open C:\\Users\\someone\\capture.jfr failed", complete=False))
    # 檔案欄先看是不是絕對路徑：切得出 media/lua/ 就只留後面，切不出來整欄遮掉
    for n, (mod, path) in enumerate((mod, path) for mod in ("vanilla", "MiniMap") for path in (
            "/private.lua", "/My Private/dir/x.lua", "//private/share/x.lua", "\\\\private\\share\\x.lua", "D:/private.lua",
            "D:private.lua", "file:///private/x.lua", "~/private/x.lua", " /private/x.lua")):
        code, text, err = run_main(capture_dir(tmp, "abs%d" % n, HEADER + row(mod, path, 1, "f", 1, 5, 5, 5),
                                               dict(FULL, rowsWritten=1)))
        check(code == 0 and "rivate" not in text + err and len(re.findall(r"（本機路徑略 #\d+）", text)) == 3,
              "%s 的 %s：整欄遮掉" % (mod, path))
        path = capture_dir(tmp, "cut%d" % n, HEADER + row(mod, path.replace("x.lua", "media/lua/My UI.lua"), 1, "f", 1, 5, 5, 5),
                           dict(FULL, rowsWritten=1))
        if "media" in open(os.path.join(path, "summary.csv"), encoding="utf-8").read():
            text = run_main(path)[1] + run_main(path, path)[1]
            check("rivate" not in text and "  media/lua/My UI.lua" in text, "切得出 media/lua/ 的只留後面")
    # 遮掉名稱後仍是兩個檔案：各自一列、編號不同；兩份比較時同一個檔案對得上
    twofold = capture_dir(tmp, "twofold", HEADER + row("MiniMap", "/My Games/Example/Alpha.lua", 1, "Add", 1, 180, 180, 180)
                          + row("MiniMap", "/My Games/Example/Beta.lua", 1, "Add", 1, 100, 100, 100), dict(FULL, rowsWritten=2))
    text = run_main(twofold)[1]
    marks = re.findall(r"（本機路徑略 #\d+）", text)
    check(len(set(marks)) == 2 and len(marks) == 6 and "Example" not in text, "遮掉的不同檔案不併成一列")
    check(len(set(re.findall(r"（本機路徑略 #\d+）", run_main(twofold, twofold)[1]))) == 2, "兩份比較：同一個遮掉的檔案是同一列")
    labels = capture_dir(tmp, "labels", HEADER + row("named", "<named>", 0, "Map:draw", 1, 5, 5, 5)
                         + row("SomeMod", "42/media/lua/client/B.lua", 1, "C:x", 1, 5, 5, 5), dict(FULL, rowsWritten=2))
    check("本機路徑略" not in run_main(labels)[1] + run_main(labels, labels)[1], "標籤與函式名裡的冒號不當成路徑")
    everything = [shown]
    for argv in ((single,), (leaky,), (leaky, single), (os.path.join(tmp, "nowhere"),),
                 (os.path.join(tmp, "short"),), ("--jfr", single), ("--jfr", raw, "--jfr-tool", os.path.join(tmp, "no", "jfr"))):
        everything += run_main(*argv)[1:]
    everything = "".join(everything)
    check(not re.search(r"(?<![A-Za-z])[A-Za-z]:[\\/]|/home/|someone|Games", everything)
          and os.path.basename(tmp) not in everything, "任何輸出都沒有本機絕對路徑")

    path, os.environ["PATH"] = os.environ.get("PATH", ""), os.pathsep.join((".", "", "bin", tmp))
    found = list(cp.jfr_candidates("jfr"))
    os.environ["PATH"] = path
    check(all(os.path.isabs(item) for item in found) and found[-1] == os.path.join(tmp, "jfr"),
          "找 jfr 只看絕對路徑，不執行目前目錄裡的檔案")
    candidates, cp.jfr_candidates = cp.jfr_candidates, lambda name: iter(())
    code, text, err = run_main("--jfr", raw)
    cp.jfr_candidates = candidates
    check(code == 2 and not text and "--jfr-tool \"<遊戲資料夾>/jre64/bin/jfr" in err and "summary.csv" in err,
          "找不到 jfr：說明怎麼指定，並提示不用 jfr 也能看")

    print("情境十三：兩種語言")
    holder = re.compile(r"%(?:\(\w+\))?[-+.\d]*[a-zA-Z%]")
    check(all(len(pair) == 2 and all(pair) for pair in cp.TEXT.values()), "每個鍵都有繁中與英文")
    check([key for key, (zh, en) in cp.TEXT.items() if sorted(holder.findall(zh)) != sorted(holder.findall(en))] == [],
          "兩種語言的佔位符相同")
    check([key for key, (zh, en) in cp.TEXT.items() if not en.isascii()] == [], "英文欄只有 ASCII")
    check([key for key, (zh, en) in cp.TEXT.items() if zh != en and re.search("[A-Za-z]", holder.sub("", zh))
           and not re.search("[\u4e00-\u9fff]", zh)] == [], "繁中欄沒有漏翻")

    def damaged(name, csv_text=HEADER + ROW + ROW2, meta=META, raw_meta=None):
        path = capture_dir(tmp, "d_" + name, csv_text, meta)
        if raw_meta is not None:
            with open(os.path.join(path, "metadata.json"), "wb") as f:
                f.write(raw_meta)
        return path

    no_csv, no_meta = damaged("no_csv"), damaged("no_meta")
    os.remove(os.path.join(no_csv, "summary.csv"))
    os.remove(os.path.join(no_meta, "metadata.json"))
    shutil.copy(os.path.join(raw, "capture.jfr"), no_meta)
    refused = [(os.path.join(tmp, name),) for name in (
        "truncated", "nonnum", "nan", "inf", "neg", "frac", "wide", "tiny", "long", "own", "inf_dur", "zero_dur")]
    refused += [(path,) for path in (
        no_csv, no_meta, damaged("schema", meta={"schemaVersion": 2}), damaged("noschema", meta={}),
        damaged("fields", meta={"schemaVersion": 1}), damaged("list", raw_meta=b"[]"), damaged("cut", raw_meta=b'{"a'),
        damaged("bytes", raw_meta=b'{"a": "\xff"}'), damaged("huge", meta=dict(META, durationSeconds=10 ** 400)),
        damaged("quote", HEADER + ROW + '"MiniMap'), damaged("header", HEADER.replace("line", "file") + ROW),
        damaged("column", HEADER.replace("thrown", "errors") + ROW), damaged("extra", HEADER + ROW.strip() + ",1\n"),
        damaged("written", meta=dict(META, rowsWritten="2")), damaged("side", meta=dict(META, side=[])),
        damaged("scheme", meta=dict(META, schemaVersion=[1])), damaged("deep", raw_meta=b"[" * 200000),
        os.path.join(no_meta, "capture.jfr"))]
    jfr_odd = damaged("jfr_odd", meta=dict(META, side=[]))
    shutil.copy(os.path.join(raw, "capture.jfr"), jfr_odd)
    refused.append(("--jfr", jfr_odd, "--jfr-tool", sys.executable))
    SECRET = "C:/Users/someone/secret"
    wrong = [("--jfr", lone, "--jfr-tool", sys.executable, "--thread-id", "0"), ("--top", "0", single), (),
             (single,) * 3, (single, "--thread-id", "3"), ("--jfr", single, "--sort", "calls"), (single, "--sort", "x"),
             ("--jfr", single, "--thread-id", "1", "--thread-id", "2"), (single, "--nope"), (single, "--top"),
             (single, "--t", "3"), (single, "--jfr=1"), (single, "--top", "9" * 5000), (single, "--top", SECRET),
             (single, "--top=" + SECRET), (single, "--sort", SECRET), (single, "--lang", SECRET), (single, "--thread-id", SECRET),
             (single, "--jfr=secret folder"), (single, "--nope=" + SECRET), (single, "-x" + SECRET)]
    results = [run_main(*argv) for argv in refused + wrong]
    check([(refused + wrong)[n] for n, (code, text, err) in enumerate(results) if code != 2 or text or not err] == [],
          "損毀的檔案與錯誤的參數：一律中止，不出報表")
    leftover = re.compile("usage|error|argument|required|expected|invalid|choose|show this")
    code, text, _ = run_main("--help")
    messages = "".join(err for _, _, err in results[len(refused):])
    check(code == 0 and not leftover.search(text + messages), "繁中的說明與參數錯誤沒有混進 argparse 的英文")
    check("someone" not in messages and "secret folder" not in messages and "不認得的參數：--nope\n" in messages,
          "參數錯誤只點名選項，不重印打進去的內容")
    odd = capture_dir(tmp, "odd", HEADER, dict(without(FULL, "threads"), rowsWritten=0, side="?", durationSeconds=30,
                                               unattributed=5, pzVersion="42.22.0 aaaa", complete=False, dropped=2,
                                               unfinished=1, error="x"))
    rebuilt = capture_dir(tmp, "rebuilt", LUA, dict(without(FULL, "filter"), pzVersion="42.23.0 bda9fe80f6", unattributed=5))
    for argv in ((odd,), (odd, single), (single, rebuilt), (single, odd, "--sort", "calls"), (rebuilt,),
                 (whole, cut, "--sort", "inclusive"), (good, mixed)):
        check(run_main(*argv)[0] == 0, "照樣出報表：" + " ".join(map(os.path.basename, argv)))
    check(not_english == [], "兩種語言的結束碼與每個數字都相同，英文沒有混進中文" + "".join("；" + argv for argv in not_english))
    chinese = capture_dir(tmp, "chinese", HEADER + ROW.replace("MiniMap,", "小地圖,", 1), dict(META, rowsWritten=1))
    check("小地圖" in run_once(chinese, "--lang", "en")[1], "MOD 名照原樣印")

    names, windows = ("LC_ALL", "LC_MESSAGES", "LANG"), cp.windows_is_chinese
    before = {name: os.environ.pop(name, None) for name in names}
    cp.windows_is_chinese = lambda: True
    for values, want in ((("zh_TW.UTF-8", "", "en_US.UTF-8"), "zh"), (("en_US.UTF-8", "", "zh_TW.UTF-8"), "en"),
                         (("", "zh_CN", "en_US"), "zh"), (("", "", "ja_JP.UTF-8"), "en"),
                         (("", "", "C.UTF-8"), "zh" if os.name == "nt" else "en"), (("", "", ""), "zh" if os.name == "nt" else "en")):
        os.environ.update(zip(names, values))
        check(cp.system_language() == want, "系統語言 %s → %s" % ("/".join(values), want))
    os.environ.update(zip(names, ("en_US.UTF-8", "", "")))
    check(run_once(single)[1].isascii() and "Lua total" in run_once(single)[1], "沒給 --lang：照系統語言")
    for name in names:
        del os.environ[name]
    os.environ.update({name: value for name, value in before.items() if value is not None})
    cp.windows_is_chinese = windows

print()
if failures:
    print("%d 項失敗" % failures)
    sys.exit(1)
print("全部通過")
