# DevProfiler capture reports

[繁體中文](README.zh-TW.md)

Turns a DevProfiler capture folder into a readable report: how many milliseconds per second each MOD, file and function costs, what changed between two captures, and what the Java engine was busy with.

## When to use it

- The frame rate is low all the time and you want to know which MOD or function takes the time: read the Lua total and Self. If the total is low and the frame rate still is too, look at the engine part next.
- The game freezes now and then: read "Longest single calls". Such a freeze averages out to very little, so it can happen even when the Lua total is low.
- You recorded a dedicated server, where there is no in-game window to read the result.
- You changed some code and want to compare a capture from before with one from after.
- Someone sent you a capture and you do not have the game installed.

## What you need

- Python 3.8 or newer. No extra packages, no network access.
- A capture folder containing `summary.csv` and `metadata.json`. Default locations:
  - Game: `Zomboid/Lua/MinidoracatDevProfiler/captures/<capture id>/`
  - Dedicated server: the same `Lua/MinidoracatDevProfiler/captures/<capture id>/` under the server's own cache folder
- Only `--jfr` also needs `capture.jfr` and the `jfr` program that ships with the game.

The report is in English, or in Traditional Chinese on a Chinese system. Use `--lang en` or `--lang zh` to choose.

The MOD names and numbers in sections 1 and 2 are made-up sample data. Section 3 is a real capture.

## 1. Read one capture

```
python compare_profiles.py <capture folder> --top 3
```

An excerpt:

```
  Game version  42.23.0 bda9fe80f6 (Java 25.0.5.1+2-LTS, profiler core 0.3.18)
  Recorded      multiplayer client
  Length        60.0 s (set to 60 s)
  Rows          8, matches the count in metadata.json; the limit is 2048 sources
  Missing data  none
  Filter        none

Lua total: 283 ms/s (single thread, 28.3% of each second)

By MOD (highest Self ms/s first)
  Self ms/s  Share  Total ms/s  Calls/s  Max ms  Sources  MOD
  ---------  -----  ----------  -------  ------  -------  -------------------
        161  56.8%         161      116   18.42        2  ExampleMapMod
      81.59  28.8%       84.55     9438    4.05        3  Vanilla
      37.86  13.4%       40.88      424    3.62        2  ExampleInventoryMod
```

Lua took 283 ms of every second, and more than half of that was ExampleMapMod.
Two more tables follow, by file and by source. The second one names the function to look at:

```
  Self ms/s  Share  Total ms/s  Calls/s  Max ms  MOD                  Source (file:line fn)
  ---------  -----  ----------  -------  ------  -------------------  ----------------------------------------------------------
        145  51.3%         145    58.00   18.42  ExampleMapMod        42/media/lua/client/ExampleMap_Markers.lua:413 drawMarkers
```

The last table, "Longest single calls", is for a game that freezes now and then:

```
Longest single calls (read this for occasional freezes)
  Max ms  Total ms/s  Calls/s  MOD               Source (file:line fn)
  ------  ----------  -------  ----------------  -----------------------------------------------------------
     180        3.01     0.02  ExampleTraderMod  42/media/lua/client/ExampleTrader_Stock.lua:35 rebuildStock
   18.42         145    58.00  ExampleMapMod     42/media/lua/client/ExampleMap_Markers.lua:413 drawMarkers
```

`rebuildStock` ran once in 60 seconds, and that one call froze the game for 180 ms. On average that is only 3 ms per second, so it barely shows in the other tables.
This table has at most 10 rows and is only printed when you read one capture.

Captures from Java core 0.3.18 or newer also contain `engine.csv`. The report then ends with the engine hot spots, and `jfr` is not needed.

## 2. Compare two captures

```
python compare_profiles.py <folder before> <folder after> --top 4
```

The first capture is called baseline, the second candidate. The difference is candidate minus baseline, so a negative number means it got cheaper (excerpt):

```
Lua total
  baseline   283 ms/s (single thread, 28.3% of each second)
  candidate  162 ms/s (single thread, 16.2% of each second)
  Diff       -121 ms/s

By MOD
  baseline  candidate   Diff  baseline Calls/s  candidate Calls/s  MOD
  --------  ---------  -----  ----------------  -----------------  -------------------
       161      35.72   -125               116                118  ExampleMapMod
     84.55      87.09  +2.54              9438               9438  Vanilla
     40.88      42.11  +1.23               424                424  ExampleInventoryMod

By file
  baseline  candidate   Diff  baseline Calls/s  candidate Calls/s  MOD                  File
  --------  ---------  -----  ----------------  -----------------  -------------------  ---------------------------------------------
       145      18.42   -127             58.00              58.50  ExampleMapMod        42/media/lua/client/ExampleMap_Markers.lua
         -       1.61    new                 -               1.00  ExampleMapMod        42/media/lua/client/ExampleMap_Cache.lua
```

If the game version, filter or recording length differs, the report ends with a list of warnings.

If either capture has gaps, is filtered, or cannot be confirmed complete, the difference between the totals is not printed. The report says "cannot be compared" and why: a capture that missed some rows looks faster when it is not.

When both captures have an engine summary, the engine hot spots are compared by Self share, largest difference first. Add `--sort inclusive` to compare Share with calls instead.

## 3. Look at the Java engine (`--jfr`)

```
python compare_profiles.py --jfr <capture folder> --top 4
python compare_profiles.py --jfr <folder before> <folder after>
```

An excerpt from a 20-second capture:

```
Thread: MainThread (id 79, chosen by thread name), samples: 462

  Share  Samples  Result
  -----  -------  --------------------------
  41.1%      190  Lua on the call stack
  58.9%      272  no Lua on the call stack

  Self share  Share with calls  Method
  ----------  ----------------  ------------------------------------------
       17.1%             19.5%  java.util.HashMap.getNode
        6.3%             39.0%  se.krka.kahlua.vm.KahluaThread.luaMainloop
```

The game's main thread was sampled 462 times, and Lua was running in 41.1% of the samples. Names starting with `se.krka.kahlua` are the Lua interpreter itself.

The report also counts garbage collections, class retransformations and safepoints, and marks the ones that happened just after the recording started or just before it stopped.

The tool looks for `jfr` in the usual Steam folders, then on `PATH`. If it is not found, point to it:

```
python compare_profiles.py --jfr <capture folder> --jfr-tool "<game folder>/jre64/bin/jfr.exe"
```

- The Windows, Linux and macOS versions of the game all ship `jfr`, and the tool finds it when the game is in Steam's default location (42.23.0; run on real Linux and Apple silicon Mac machines).
- The Linux dedicated server ships it too, as `jre64/bin/jfr` in the server folder. Servers are often installed elsewhere: if the search fails, point to it with `--jfr-tool`, or copy the capture to a computer that has the game.
- A 300-second capture takes about 10–30 seconds to read. The tool uses about 40 MB of memory, plus about 230 MB for `jfr`.
- `capture.jfr` without `metadata.json` works too, but then the whole file is counted, including the work of starting and stopping the recording.
- If the tool cannot tell which thread is the game's main thread, it prints a list. Pick one with `--thread-id <id>`.

## Other options

| Option | Effect |
|---|---|
| `--lang en`, `--lang zh` | Report language |
| `--top N` | Rows per table, default 25 |
| `--sort exclusive` | Sort by Self; default for one capture, for `--jfr` and for engine hot spots |
| `--sort inclusive` | Sort by Total, or by Share with calls for engine hot spots; default for Lua when comparing two |
| `--sort calls` | Sort by calls per second; not available with `--jfr` |

Type option names in full; short forms are not accepted. "Longest single calls" is always sorted by Max, whatever `--sort` says.

## How to read the numbers

The names are the same as in the in-game window.

- **ms/s**: milliseconds spent per recorded second. At 60 FPS a frame has 16.7 ms; a whole second has 1000.
- **Self**: Total minus other rows called in the meantime. Look here to find where the time really goes.
- **Total**: the full time, nothing subtracted. Rows overlap, so do not add them up.
- **Share**: Self as a part of the Lua total, not of the whole game.
- **Subtotal of recorded rows**: printed instead of the Lua total and Share when the capture is filtered, has gaps, or cannot be confirmed complete. It only adds up what was recorded, so do not read it as the total or compare it with other captures.
- **Max**: the longest single call, including the Lua it calls. A low average with a high Max means an occasional hitch.
- **Sources**: how many functions of that MOD were measured.
- **Vanilla**: the base game's own Lua.
- **Named sections**: parts of the code a MOD author marked for measuring.
- **Other sources**: the game gave no file name, so the owner is unknown.
- `<0.01` is a small but real cost; `0.00` is zero.
- "new" and "not seen" mean the other capture did not record it. "not listed" means that capture's engine summary keeps only some methods. None of the three means zero.

## What the numbers do not tell you

- Times are elapsed time, including waiting. They are not CPU usage.
- A row is a function the game calls. Any Lua it calls in turn is charged to it, so the first row in the list is not always slow code itself.
- Lua the profiler cannot measure is not in the total, so the total is not all Lua in the game.
- Engine hot spots are shares of periodic samples, not exact timings, and cannot tell which MOD caused the work.
- Sampling mostly misses waiting and native code such as the graphics driver, so the shares are not shares of the whole recording.
- A low Lua total or normal-looking engine hot spots do not rule out occasional freezes.
- Two captures are only a clue. A different place, player count or scene gives different numbers. Record several runs under the same conditions before drawing a conclusion.

## Before you share anything

**Do not publish a `capture.jfr`.** One recorded by Java core 0.3.19 or older holds your environment variables, launch arguments, running programs and local paths besides the performance data.
Newer cores ask Java only for the five kinds of performance events this tool reads, plus the Lua totals. If another Java recording runs at the same time, what that one asked for ends up in the file too.
Whatever the version, the file shows where the game is installed and the names of regions mods mark. This tool prints no environment variables, launch arguments or running programs and masks local paths; region names do appear in its reports, so look a report over before you post it.

`summary.csv` lists base game files with their full path, which shows where the game is installed.
The report contains no local paths, so share the report instead.

If `summary.csv` or `metadata.json` does not add up (saved again by Excel, or only half copied, for example), the tool says what is wrong and stops without printing any numbers. If only `engine.csv` is wrong, the Lua report is still printed and the engine part gives the reason instead.

## Self-check

```
python test_compare_profiles.py
```

Neither the game nor `jfr` is needed. The test prints Traditional Chinese; the tool is fine if the last line reads `全部通過` (all passed).
