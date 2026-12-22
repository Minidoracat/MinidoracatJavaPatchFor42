# TIS 回報：一台車超過 10 顆燈時，編號大 1 的那台車大燈全暗或明滅（未送出）

- 狀態：不送出（2026-12-23 決定：原版車最多 4 顆燈，正常玩碰不到，要有超過 10 顆燈的 MOD 車才會發生；重現步驟裡的 12 顆燈是用主控台加上去的。官方的回報指南不收有裝 MOD 的回報，類似的 [103855](https://theindiestone.com/forums/topic/103855-42222-adding-or-removing-an-object-on-a-tile-with-more-than-8-surface-heights-throws-arrayindexoutofboundsexception-isogridsquaresurface_offsets-has-8-slots/) 也以「原版沒問題」結束）。原版出現超過 10 顆燈的車時，照新版本重跑一次步驟再發。JavaPatch 的處理：W126 把每台車的光源編號間隔 10 改成 100（[docs/patches.md 2ej](../patches.md#2ej)），客戶端修補包 0.3.19 起的標準版與省記憶體版。
- 事件：[issue #10](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/10)。調查玩家回報的大燈閃爍時，在原版 42.23.0 重現的引擎問題；玩家那一例沒有對上這個原因。
- 資料來源：42.23.0 jar（sha256 `88987df1…`）的 javap、42.23.0 反編譯快照（下文只寫類別與方法名稱，不貼原始碼）、9950X3D 單人與多人實跑。
- 已確認：(1) javap：`LightingJNI.checkLights()V` offset 1541–1558 以 `4096 + vehicleId * 10 + 序號` 呼叫 `checkTorch(VehiclePart, I)`，方法內恰一個 `bipush 10`。(2) `checkTorch` 對亮著的燈呼叫 `updateTorch`、對沒亮的燈用同一個編號呼叫 `removeTorch`。(3) 車燈清單 `BaseVehicle.lights` 在 `createPhysics` 由每個有燈的零件組成，沒有數量上限；原版車最多 4 顆（前後大燈）。
- 貼文指令原樣跑過：2026-12-23，9950X3D，原版 42.23.0 `bda9fe80f6`，沒有裝 JavaPatch、沒有載入任何 MOD（連測試 MOD 都沒有），兩個全新的單人存檔（`jpi10-con-a`、`jpi10-con-c`），以 `-debug` 開遊戲，把三段 Lua 逐字貼進遊戲內的 Lua 主控台執行，兩次都是亮、暗、再亮。
- 多人對照：2026-12-23，專用伺服器（原版）加一個客戶端，受測車是原版警車，旁邊是 12 顆燈的 MOD 廂型車（編號小 1），每段 5 秒。原版客戶端 16 段沒有一段全程亮（全暗 11、明滅 5，`jpi10-mp-van-b`）；修補版客戶端 16 段全亮（`jpi10-mp-fix-b`）。

**Bug Reports** — https://theindiestone.com/forums/forum/85-bug-reports/?do=add
tags：singleplayer, multiplayer, vehicles, lighting

### Title

```text
[42.23.0] A vehicle with more than 10 lights turns off another vehicle's headlights (light ID clash in LightingJNI.checkLights)
```

### Body

本文照 `scripts/tis_forum_html.py` 的寫法：欄位頭與小標用 `**…**`，程式縮排 5 格並前後空行。

```text
**Branch:** Stable

**Version:** 42.23.0 (bda9fe80f6)

**Mode:** Single player and multiplayer (dedicated server)

**Mods:** None in the reproduction below

**Save:** New save

**Summary**

When a vehicle has more than 10 lights, the headlights of the vehicle whose ID is one higher go dark or flicker, although they are switched on. Vanilla vehicles have at most 4 lights, so in normal play this needs a modded vehicle: some vehicle mods add roof lamps and interior lights and reach 12. The steps below reproduce it without any mods, from the debug console.

**Reproduction steps**

1. Start a new single-player game with -debug (we used Basic Debug Scenario from the SCENARIOS list in the main menu). Stand outdoors on open ground with free space to the east and no zombies around. The Command Console is at the bottom left of the screen; the backtick key (left of 1) shows and hides it. Keep the game unpaused.
2. Paste this into the Lua Command Line box at the bottom of the console and press Enter. It sets the time to 2:00, turns your character to the east, spawns two vanilla police cars with neighbouring IDs side by side and turns on the headlights of CAR_A, the one with the higher ID.

     getGameTime():setTimeOfDay(2)
     getPlayer():faceDirection(IsoDirections.E)
     local x, y = math.floor(getPlayer():getX()), math.floor(getPlayer():getY())
     local function spawn(dy)
         return addVehicleDebug("Base.CarLightsPolice", IsoDirections.E, nil, getCell():getGridSquare(x + 4, y + dy, 0))
     end
     -- find two neighbouring vehicle IDs, then free them so that the next two cars get them
     local cars, high = {}, nil
     repeat
         local car = spawn(0)
         local id = car:getId()
         cars[id] = car
         high = cars[id + 1] and id + 1 or cars[id - 1] and id
     until high
     for id, car in pairs(cars) do
         if id ~= high and id ~= high - 1 then car:permanentlyRemove() end
     end
     cars[high - 1]:permanentlyRemove()
     cars[high]:permanentlyRemove()
     CAR_A = spawn(-3)
     CAR_B = spawn(3)
     CAR_A:setHeadlightsOn(true)
     CAR_A:updateParts()
     print("ids " .. CAR_A:getId() .. " " .. CAR_B:getId() .. " lights " .. CAR_A:getLightCount() .. " " .. CAR_B:getLightCount())

   CAR_A is the upper right car on the screen. Zoom out until you can see the ground to its lower right (east): it is lit, starting a few tiles ahead of the car. The console prints a line like "ids 228 227 lights 4 4", where the first ID is one higher than the second.

3. Paste this the same way. It gives CAR_B 8 extra lights that are off, so it has 12 lights, like a modded vehicle with its extra lights switched off. The console prints "lights 4 12".

     local added = 0
     for i = 0, CAR_B:getPartCount() - 1 do
         local part = CAR_B:getPartByIndex(i)
         if added < 8 and not part:getLight() then
             part:createSpotLight(0, 0, 1, 0, 0, 0)
             added = added + 1
         end
     end
     CAR_B:scriptReloaded()
     print("lights " .. CAR_A:getLightCount() .. " " .. CAR_B:getLightCount())

4. Look at the ground in front of CAR_A.
5. Remove CAR_B with this and look again.

     CAR_B:permanentlyRemove()

**Expected**

The headlights of CAR_A keep lighting the ground in steps 2 to 5.

**Actual**

In step 4 the ground in front of CAR_A is dark, although its headlight parts are still active (VehicleLight.getActive() returns true) and the lamps on the car model stay white. At lower frame rates it may flicker instead (see the 60 fps results below). In step 5 the ground is lit again, without touching the switch.

**How we tested**

We pasted the three snippets above into the console in two new single-player saves on 42.23.0, with no mods loaded, at 244 fps. A separate script, pasted the same way, read the light level (red + green + blue) of the square 8 tiles in front of CAR_A in every frame. We removed nearby zombies and turned on god mode and invisible, so that nothing interrupted the test.

- First save: 2.678 in step 2 (5 seconds), 0.553 in step 4 (10 seconds), 2.678 in step 5 (5 seconds).
- Second save: 2.604 in step 2 (5 seconds), 0.553 in step 4 (10 seconds), 2.604 in step 5 (5 seconds).

The value did not change within any of these periods. With the headlights switched off it was 0.553 in both saves.

We first saw it with a van from a vehicle mod that has 12 lights, parked next to a vanilla police car or a modded car, with the ID of the van one lower. We measured that case with the vehicle mods and our own test mod loaded, in segments of 5 seconds, half of them at 60 fps and half at 244 fps. The ground was never lit for a whole segment:

- Single player, 244 fps: 56 segments, 49 dark from start to end, 7 lit only part of the time.
- Single player, 60 fps: 56 segments, 22 dark from start to end, 34 lit only part of the time.
- Multiplayer (dedicated server, one client), 244 fps: 8 segments, all dark from start to end.
- Multiplayer, 60 fps: 8 segments, 3 dark from start to end, 5 flickering (32 to 52 changes between lit and dark in 5 seconds).

**Cause (from the code)**

1. LightingJNI.checkLights() numbers every vehicle light 4096 + vehicleId * 10 + index and passes it to checkTorch(VehiclePart, int). That leaves 10 numbers per vehicle, but nothing limits how many lights a vehicle has. The 11th and 12th lights of vehicle N get the same numbers as the first two lights of vehicle N + 1, which are its headlights.
2. For a light that is on, checkTorch() calls updateTorch() with that number. For a light that is off, it looks for an entry with that number in the torches list and calls removeTorch() for it. So an 11th or 12th light that is off removes a headlight of the other vehicle, and this happens again on every lighting update.

**Suggested fix**

Give each vehicle more numbers, for example vehicleId * 100, or give each vehicle light its own unique number that does not change. updateTorch() and removeTorch() in Lighting64.dll seem to only compare the number, so larger values look safe. With vehicleId * 100 on the client, the ground stayed lit in the same van test: 192 of 192 segments in single player and 16 of 16 in multiplayer.

**In our client patch (from 0.3.19):** the stride changed from 10 to 100 (W126) https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/patches.en.md#2ej
```

### 繁體中文翻譯

給作者核對用，不貼到論壇。指令和上面英文稿相同，這裡不重複。

```text
標題：[42.23.0] 一台車超過 10 顆燈時，會關掉另一台車的大燈（LightingJNI.checkLights 的燈光編號相撞）

**分支：** Stable

**版本：** 42.23.0 (bda9fe80f6)

**模式：** 單人與多人（專用伺服器）

**MOD：** 下面的重現不用任何 MOD

**存檔：** 新存檔

**摘要**

一台車超過 10 顆燈時，編號比它大 1 的那台車，大燈明明開著，卻會全暗或忽亮忽暗。原版的車最多 4 顆燈，所以平常玩要有 MOD 車才會發生：有些車輛 MOD 會加車頂燈和車內燈，加起來有 12 顆。下面的步驟用除錯主控台，不需要任何 MOD 就能重現。

**重現步驟**

1. 用 -debug 開一個新的單人遊戲（我們用主選單 SCENARIOS 清單裡的 Basic Debug Scenario）。站在戶外空曠、東邊有空位、附近沒有殭屍的地上。主控台（Command Console）在畫面左下角，按數字 1 左邊的反引號鍵可以開關。遊戲不要暫停。
2. 把第一段指令貼進主控台最下面的 Lua Command Line 輸入列，按 Enter。它把時間設成 2:00，讓角色面向東邊，並排生成兩台編號相鄰的原版警車，再打開 CAR_A（編號較大的那台）的大燈。CAR_A 是畫面右上那台。把畫面拉遠，直到看得到它右下方（東邊）的地面：從車頭前幾格開始是亮的。主控台會印出像「ids 228 227 lights 4 4」的一行，第一個編號比第二個大 1。
3. 用同樣方式貼上第二段指令。它在 CAR_B 上加 8 顆關著的燈，CAR_B 就有 12 顆燈，等於一台多出來的燈都關著的 MOD 車。主控台會印出「lights 4 12」。
4. 看 CAR_A 前方的地面。
5. 用第三段指令移除 CAR_B，再看一次。

**預期**

從步驟 2 到步驟 5，CAR_A 的大燈都一直照亮地面。

**實際**

步驟 4 時，CAR_A 前方的地面是暗的，但它的大燈零件仍然是開啟狀態（VehicleLight.getActive() 回 true），車子模型上的燈也還是白的。每秒張數較低時，可能變成忽亮忽暗（看下面 60 fps 的結果）。到了步驟 5，沒有碰開關，地面又亮了。

**我們怎麼測**

我們在 42.23.0 開了兩個全新的單人存檔，不載入任何 MOD，在 244 fps 下把上面三段指令貼進主控台執行。另一段用同樣方式貼上的指令，每一幀讀 CAR_A 前方 8 格那一格的亮度（紅＋綠＋藍）。我們先清掉附近的殭屍，並開啟無敵與隱形，避免測試被打斷。

- 第一個存檔：步驟 2 是 2.678（5 秒），步驟 4 是 0.553（10 秒），步驟 5 是 2.678（5 秒）。
- 第二個存檔：步驟 2 是 2.604（5 秒），步驟 4 是 0.553（10 秒），步驟 5 是 2.604（5 秒）。

每一段時間內數值都沒有變動。兩個存檔關掉大燈時都是 0.553。

我們最早是在某個車輛 MOD 的廂型車上看到的，它有 12 顆燈，停在原版警車或 MOD 車旁邊，編號剛好小 1。這個情況是載入那些車輛 MOD 和我們自己的測試 MOD 量的，每段 5 秒，60 與 244 fps 各一半。地面沒有一段是全程亮的：

- 單人、244 fps：56 段，49 段從頭到尾全暗，7 段只有部分時間亮。
- 單人、60 fps：56 段，22 段從頭到尾全暗，34 段只有部分時間亮。
- 多人（專用伺服器，一個客戶端）、244 fps：8 段，全部從頭到尾全暗。
- 多人、60 fps：8 段，3 段從頭到尾全暗，5 段忽亮忽暗（5 秒內亮暗切換 32 到 52 次）。

**原因（看程式）**

1. LightingJNI.checkLights() 把每顆車燈編成 4096 + vehicleId * 10 + 序號，再交給 checkTorch(VehiclePart, int)。這樣每台車只有 10 個號碼，但一台車有幾顆燈沒有上限。第 N 台車的第 11、12 顆燈，和第 N + 1 台車的前兩顆燈號碼相同，那兩顆正是它的大燈。
2. 燈亮著時，checkTorch() 用這個號碼呼叫 updateTorch()；燈沒亮時，它在 torches 清單裡找同號碼的項目，找到就呼叫 removeTorch()。所以第 11 或第 12 顆燈沒亮時，會移除另一台車的一顆大燈，而且每次光照更新都會再發生一次。

**建議的修法**

給每台車多一點號碼，例如 vehicleId * 100，或給每顆車燈一個固定不變、不重複的號碼。Lighting64.dll 裡的 updateTorch() 和 removeTorch() 看起來只拿號碼來比對，所以號碼變大應該沒有問題。客戶端改成 vehicleId * 100 之後，同樣的廂型車測試地面都一直亮著：單人 192 段全亮，多人 16 段全亮。

**我們的客戶端修補包（0.3.19 起）：** 間隔從 10 改成 100（W126） https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/patches.en.md#2ej
```
