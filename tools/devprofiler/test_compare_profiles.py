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

HEADER = "mod,file,line,name,calls,inclusive_ms,exclusive_ms,max_ms,thrown\n"
ROW = "MiniMap,media/lua/client/MiniMap.lua,10,draw,120,48.5,31.25,2.5,0\n"
ROW2 = "MiniMap,media/lua/client/MiniMap.lua,44,tick,30,1.5,1.5,0.5,1\n"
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


def run_main(*argv):
    """照命令列跑一次繁中，回傳 (結束碼, stdout, stderr)。同樣的參數先跑一次英文：結束碼要相同、
    該有的輸出都要有，而且只有 ASCII（樣本的 MOD 名與檔名都是 ASCII，出現別的字就是混進了中文）。"""
    english, result = run_once(*argv, "--lang", "en"), run_once(*argv, "--lang", "zh")
    if english[0] != result[0] or [bool(text) for text in english[1:]] != [bool(text) for text in result[1:]] \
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
    named = 'named,<named>,0,Map:draw,10,3,2,1,0\n'
    mixed = capture_dir(tmp, "sections", HEADER + named + named + named.replace("draw", "load"),
                        dict(META, rowsWritten=3))
    rows, _ = cp.load_rows(os.path.join(mixed, "summary.csv"))
    check(set(rows) == {("named", "Map:draw"), ("named", "Map:load")}, "按具名標籤分列")
    check(not cp.identifiable(("named", "Map:draw"), rows[("named", "Map:draw")]), "同名衝突不對照")
    code, text, _ = run_main(good, mixed, "--sort", "calls")
    check(code == 0 and "1 次例外" in text, "兩份對照明示例外")
    check(cells(text, "media/lua/client/MiniMap.lua")[:3] == ["2.50", "-", "未出現"]
          and cells(text, "Map:load")[:3] == ["-", "0.17", "新增"], "單側缺席寫新增／未出現，不補零")
    check(cells(text, "Map:draw")[:3] == ["-", "0.33", "-"], "同名衝突沒有差值")

    print("情境二：CSV 承重數值損毀一律中止，不補 0")
    truncated = capture_dir(tmp, "truncated", HEADER + ROW +
                            "MiniMap,media/lua/client/MiniMap.lua,44,tick,30\n", META)
    out = rejects("被截短的最後一列 → 中止",
                  lambda: cp.load_rows(os.path.join(truncated, "summary.csv")))
    check("補 0" in out, "訊息點名「不補 0」的理由")
    for name, bad, label in (
            ("nonnum", "MiniMap,f.lua,1,draw,30,n/a,1.0,1.0,0\n", "非數字 → 中止"),
            ("nan", "MiniMap,f.lua,1,draw,30,NaN,1.0,1.0,0\n", "NaN → 中止"),
            ("inf", "MiniMap,f.lua,1,draw,30,Infinity,1.0,1.0,0\n", "Infinity → 中止"),
            ("neg", "MiniMap,f.lua,1,draw,30,-5.0,1.0,1.0,0\n", "負數 ms → 中止"),
            ("frac", "MiniMap,f.lua,1,draw,3.5,5.0,1.0,1.0,0\n", "非整數 calls → 中止")):
        broken = capture_dir(tmp, name, HEADER + bad, META)
        rejects(label, lambda p=broken: cp.load_rows(os.path.join(p, "summary.csv")))

    print("情境三：rowsWritten 與實際列數不符 → 中止")
    meta_short = dict(META, rowsWritten=5)
    rejects("rowsWritten=5 但只有 2 列 → 中止",
            lambda: cp.check_row_count("baseline", "summary.csv", meta_short, 2))
    cp.check_row_count("baseline", "summary.csv", META, 2)
    check(True, "對得上時不中止")

    print("情境四：metadata 的 durationSeconds 必須是有限正數")
    for name, duration, label in (("inf_dur", float("inf"), "Infinity → 中止"),
                                  ("nan_dur", float("nan"), "NaN → 中止"),
                                  ("zero_dur", 0, "0 秒 → 中止")):
        bad = capture_dir(tmp, name, HEADER + ROW,
                          dict(META, durationSeconds=duration, rowsWritten=1))
        rejects(label, lambda p=bad: cp.load_meta("baseline", os.path.join(p, "metadata.json")))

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
    tail = ",476,prerender,10,5.0,5.0,1.0,0\n"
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
           + "vanilla,D:/Games/ProjectZomboid/media/lua/client/ISUI/ISButton.lua,112,prerender,600,700,600,9,0\n"
           + "MiniMap,42/media/lua/client/MiniMap.lua,10,draw,120,200,200,2.5,0\n"
           + "MiniMap,42/media/lua/client/Tiny.lua,3,tick,1,0.03,0.03,0.03,0\n"
           + "MiniMap,42/media/lua/client/Zero.lua,4,none,1,0,0,0,0\n"
           + "named,<named>,0,Map:draw,60,60,60,1,0\n"
           + "?,<unknown>,0,lost,6,40,40,1,0\n")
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
        check(code == 0 and "占比不顯示：" + reason in text and "66.7%" not in text, "占比不顯示：" + reason)
    code, text, _ = run_main(capture_dir(tmp, "full", LUA, dict(FULL, sourceLimit=6)))
    check("已收滿 6 個來源的上限" in text, "來源收滿時說明")
    legacy = {key: META[key] for key in ("schemaVersion", "durationSeconds", "complete", "captureId")}
    code, text, _ = run_main(capture_dir(tmp, "legacy", LUA, legacy))
    check(code == 0 and "沒有核對 CSV 是否被截短" in text and "占比不顯示" in text and "這份沒有執行緒數" in text,
          "舊檔沒有 rowsWritten：可讀，說明沒有核對")
    code, text, err = run_main(capture_dir(tmp, "short", LUA, dict(FULL, rowsWritten=7)))
    check(code == 2 and not text and "7 列" in err, "列數對不上：不出報表")

    print("情境九：兩份對照的 MOD 差異與合計")
    OTHER = LUA.replace("120,200,200", "120,320,320").replace("named,<named>,0,Map:draw", "NewMod,42/media/lua/N.lua,1,x")
    second = capture_dir(tmp, "second", OTHER, FULL)
    code, text, _ = run_main(single, second)
    check(code == 0 and "+2.00 ms/s" in text, "兩邊的 Lua 合計與差")
    check(cells(text, "  MiniMap")[:3] == ["3.33", "5.33", "+2.00"], "MOD 差異帶正負號")
    check(cells(text, "  NewMod")[:3] == ["-", "1.00", "新增"]
          and cells(text, "  具名區段")[:3] == ["1.00", "-", "未出現"], "MOD 單側缺席不補零")
    check(cells(text, "其他來源（找不到檔案）")[2] == "-", "找不到來源的不計差值")

    print("情境十：引擎摘要 engine.csv")
    ENGINE = ("method,self_samples,total_samples\njava.util.HashMap.getNode,40,50\n"
              "se.krka.kahlua.vm.KahluaThread.luaMainloop,20,90\nzombie.GameWindow.run,0,200\n")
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
            ("e_over", ENGINE.replace("0,200", "0,201"), {}, "計數不合理"),
            ("e_nan", ENGINE.replace("40,50", "NaN,50"), {}, "不是非負整數"),
            ("e_twice", ENGINE + "zombie.GameWindow.run,0,1\n", {"engineRowsWritten": 4, "engineMethodsTotal": 4}, "重複"),
            ("e_short", ENGINE[:ENGINE.index("zombie")], {}, "engine.csv 實際有 2 個"),
            ("e_gone", None, {}, "卻沒有 engine.csv"),
            ("e_sum", ENGINE, {"engineSamples": True}, "engineSamples 不是非負整數"),
            ("e_new", ENGINE, {"engineStatus": "partial"}, "不認得"),
            ("e_error", None, {"engineStatus": "error", "engineError": "parse"}, "看不懂 capture.jfr")):
        code, text, _ = run_main(engine_dir(name, broken, **change))
        check(code == 0 and reason in text and "引擎熱點" not in text and "依來源" in text,
              "只拒絕引擎部分，Lua 報表照出：" + reason)
    orphan = capture_dir(tmp, "orphan", LUA, FULL)
    with open(os.path.join(orphan, "engine.csv"), "w", encoding="utf-8") as f:
        f.write(ENGINE)
    check("沒有引擎欄位可以核對" in run_main(orphan)[1], "metadata 沒有引擎欄位：不採用旁邊的 engine.csv")
    empty = engine_dir("e_none", ENGINE[:ENGINE.index("java")], engineStatus="no_samples", engineSamples=0,
                       engineMethodsTotal=0, engineRowsWritten=0)
    code, text, _ = run_main(empty)
    check(code == 0 and "沒有取到樣本，不代表引擎沒花時間" in text, "沒有樣本：不說成零成本")

    cut = engine_dir("e_cut", ENGINE.replace("java.util.HashMap.getNode,40,50", "zombie.New.tick,60,60"),
                     engineMethodsTotal=500)
    code, text, _ = run_main(whole, cut)
    check(code == 0 and cells(text, "java.util.HashMap.getNode")[:3] == ["20.0%", "-", "未列入"]
          and cells(text, "zombie.New.tick")[:3] == ["-", "30.0%", "新增"], "只收錄部分方法的那份：缺席寫未列入，不當成零")
    check(cells(text, "se.krka.kahlua.vm.KahluaThread.luaMainloop")[:3] == ["10.0%", "10.0%", "0.0%"], "兩份並列比例")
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
    check([key for key, (zh, en) in cp.TEXT.items() if zh != en and not re.search("[\u4e00-\u9fff、，；：（）]", zh)]
          == [], "繁中欄沒有漏翻")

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
        "truncated", "nonnum", "nan", "inf", "neg", "frac", "inf_dur", "zero_dur")]
    refused += [(path,) for path in (
        no_csv, no_meta, damaged("schema", meta={"schemaVersion": 2}), damaged("noschema", meta={}),
        damaged("fields", meta={"schemaVersion": 1}), damaged("list", raw_meta=b"[]"), damaged("cut", raw_meta=b'{"a'),
        damaged("bytes", raw_meta=b'{"a": "\xff"}'), damaged("huge", meta=dict(META, durationSeconds=10 ** 400)),
        damaged("quote", HEADER + ROW + '"MiniMap'), damaged("header", HEADER.replace("line", "file") + ROW),
        damaged("column", HEADER.replace("thrown", "errors") + ROW), damaged("extra", HEADER + ROW.strip() + ",1\n"),
        damaged("sum", HEADER + "A,f.lua,1,x,1,1e308,1,1,0\n" * 2), damaged("written", meta=dict(META, rowsWritten="2")),
        os.path.join(no_meta, "capture.jfr"))]
    refused += [("--jfr", lone, "--jfr-tool", sys.executable, "--thread-id", "0"), ("--top", "0", single), (),
                (single,) * 3, (single, "--thread-id", "3"), ("--jfr", single, "--sort", "calls"), (single, "--sort", "x"),
                ("--jfr", single, "--thread-id", "1", "--thread-id", "2"), (single, "--nope"), (single, "--top"),
                (single, "--t", "3"), (single, "--jfr=1")]
    results = [run_main(*argv) for argv in refused]
    check([refused[n] for n, (code, text, err) in enumerate(results) if code != 2 or text or not err] == [],
          "損毀的檔案與錯誤的參數：一律中止，不出報表")
    leftover = re.compile("usage|error|argument|required|expected|invalid|choose|show this")
    code, text, _ = run_main("--help")
    check(code == 0 and not leftover.search("".join([text] + [err for _, _, err in results[len(refused) - 11:]])),
          "繁中的說明與參數錯誤沒有混進 argparse 的英文")
    odd = capture_dir(tmp, "odd", HEADER, dict(FULL, rowsWritten=0, threads=None, side="?", durationSeconds=30, unattributed=5,
                                               pzVersion="42.22.0 aaaa", complete=False, dropped=2, unfinished=1, error="x"))
    rebuilt = capture_dir(tmp, "rebuilt", LUA, dict(FULL, pzVersion="42.23.0 bda9fe80f6", unattributed=5, filter=None))
    for argv in ((odd,), (odd, single), (single, rebuilt), (single, odd, "--sort", "calls"), (rebuilt,),
                 (whole, cut, "--sort", "inclusive"), (good, mixed)):
        check(run_main(*argv)[0] == 0, "照樣出報表：" + " ".join(map(os.path.basename, argv)))
    check(not_english == [], "英文輸出沒有混進中文，結束碼與繁中相同" + "".join("；" + argv for argv in not_english))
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
