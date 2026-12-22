# TIS 回報：一台車超過 10 顆燈時，編號大 1 的那台車大燈全暗或明滅（草稿，未送出）

- 狀態：草稿，未送出；發不發由作者決定。JavaPatch 的處理：W126 把每台車的光源編號間隔 10 改成 100（[docs/patches.md 2ej](../patches.md#2ej)），客戶端修補包 0.3.19 起的標準版與省記憶體版。
- 事件：[issue #10](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/10)。調查玩家回報的大燈閃爍時，在原版 42.23.0 重現的引擎問題；玩家那一例沒有對上這個原因。
- 資料來源：42.23.0 jar（sha256 `88987df1…`）的 javap、42.23.0 反編譯快照（下文只寫類別與方法名稱，不貼原始碼）、9950X3D 單人實跑。
- 已確認：(1) javap：`LightingJNI.checkLights()V` offset 1541–1558 以 `4096 + vehicleId * 10 + 序號` 呼叫 `checkTorch(VehiclePart, I)`，方法內恰一個 `bipush 10`。(2) `checkTorch` 對亮著的燈呼叫 `updateTorch`、對沒亮的燈用同一個編號呼叫 `removeTorch`。(3) 車燈清單 `BaseVehicle.lights` 在 `createPhysics` 由每個有燈的零件組成，沒有數量上限；原版車最多 4 顆（前後大燈）。
- 貼文指令原樣跑過：2026-12-23，9950X3D，原版 42.23.0 `bda9fe80f6` 單人，沒有裝 JavaPatch，只載自動測試 MOD 與介面函式庫，`jpi10-tis-c` 一輪通過（三段 Lua 以 `loadstring` 原樣執行）。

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

**Mode:** Single player. Multiplayer clients run the same code, but we did not test it there.

**Mods:** None in the run below, except our test automation mod and our UI library, which do not touch vehicles or lights.

**Save:** New save

**Summary**

When a vehicle has more than 10 lights, the headlights of the vehicle whose ID is one higher go dark or flicker, although they are switched on. Vanilla vehicles have at most 4 lights, so this needs a modded vehicle. Some vehicle mods add roof lamps and interior lights and reach 12.

**Reproduction steps**

1. Start a new single-player game with -debug and stand on open ground.
2. In the Lua console, run this. It sets the time to 2:00, spawns two vanilla police cars with neighbouring IDs side by side and turns on the headlights of CAR_A, the one with the higher ID.

     getGameTime():setTimeOfDay(2)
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

   The ground in front of CAR_A is lit. The first number in the printed line is one higher than the second.

3. Run this. It adds 8 lights to CAR_B that are never switched on, as a vehicle mod would, so CAR_B has 12 lights.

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
5. Remove CAR_B and look again.

     CAR_B:permanentlyRemove()

**Expected**

The headlights of CAR_A keep lighting the ground in steps 2 to 5.

**Actual**

In step 4 the ground in front of CAR_A is dark, although its headlight parts are still active (VehicleLight.getActive() returns true). In step 5 it is lit again, without touching the switch.

**How we tested**

On 42.23.0 single player without vehicle mods, automated: our test mod ran the three snippets above unchanged and read the light level (red + green + blue) of the square 8 tiles in front of CAR_A in every frame. With the headlights off it was 0.553. Step 2: 2.678 for 5 seconds. Step 4: 0.553 for 10 seconds. Step 5: 2.678 for 5 seconds.

We first saw it with a van from a vehicle mod that has 12 lights, parked next to a vanilla police car or a modded car. In 112 test segments of 5 seconds (two cars, 60 and 244 fps), with the ID of the van one lower, the headlights never stayed on for a whole segment: they were dark for the whole segment in 71 and flickered in 41.

**Cause (from the code)**

1. LightingJNI.checkLights() numbers every vehicle light 4096 + vehicleId * 10 + index and passes it to checkTorch(VehiclePart, int). That leaves 10 numbers per vehicle, but nothing limits how many lights a vehicle has. The 11th light of vehicle N gets the same number as the first light of vehicle N + 1, which is a headlight, and the 12th light gets the number of its second light.
2. checkTorch() calls updateTorch() for a light that is on and removeTorch() for a light that is off, both with that number. So an 11th or 12th light that is off removes the headlight of the other vehicle on every lighting update.

**Suggested fix**

Give each vehicle more numbers, for example vehicleId * 100, or number the lights with a running counter. updateTorch() and removeTorch() in Lighting64.dll seem to only compare the number, so larger values look safe.

**What we ship in our client patch:** the stride changed from 10 to 100 (W126) https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/patches.en.md#2ej
```

### 繁體中文翻譯

給作者核對用，不貼到論壇。指令和上面英文稿相同，這裡不重複。

```text
標題：[42.23.0] 一台車超過 10 顆燈時，會關掉另一台車的大燈（LightingJNI.checkLights 的燈光編號相撞）

**分支：** Stable

**版本：** 42.23.0 (bda9fe80f6)

**模式：** 單人。多人的客戶端跑的是同一段程式，但我們沒有在多人測過。

**MOD：** 下面這次實跑只載入我們的自動測試 MOD 和介面函式庫，它們不碰車輛也不碰燈光。

**存檔：** 新存檔

**摘要**

一台車超過 10 顆燈時，編號比它大 1 的那台車，大燈明明開著，卻會全暗或忽亮忽暗。原版的車最多 4 顆燈，所以要有 MOD 車才會發生。有些車輛 MOD 會加車頂燈和車內燈，加起來有 12 顆。

**重現步驟**

1. 用 -debug 開一個新的單人遊戲，站在空曠的地上。
2. 在 Lua 主控台執行第一段指令。它把時間設成 2:00，並排生成兩台編號相鄰的原版警車，再打開 CAR_A（編號較大的那台）的大燈。CAR_A 前方的地面是亮的。印出來的第一個數字比第二個大 1。
3. 執行第二段指令。它像車輛 MOD 那樣，在 CAR_B 上加 8 顆從來不開的燈，CAR_B 就有 12 顆燈。
4. 看 CAR_A 前方的地面。
5. 移除 CAR_B 再看一次。

**預期**

從步驟 2 到步驟 5，CAR_A 的大燈都一直照亮地面。

**實際**

步驟 4 時，CAR_A 前方的地面是暗的，但它的大燈零件仍然是開啟狀態（VehicleLight.getActive() 回 true）。到了步驟 5，沒有碰開關，地面又亮了。

**我們怎麼測**

42.23.0 單人，沒有車輛 MOD，自動執行：測試 MOD 原樣跑上面三段指令，每一幀讀 CAR_A 前方 8 格那一格的亮度（紅＋綠＋藍）。大燈關著時是 0.553。步驟 2：5 秒都是 2.678。步驟 4：10 秒都是 0.553。步驟 5：5 秒都是 2.678。

我們最早是在某個車輛 MOD 的廂型車上看到的，它有 12 顆燈，停在原版警車或 MOD 車旁邊。測了 112 段、每段 5 秒（兩種車，60 與 244 fps），廂型車的編號都剛好小 1，大燈沒有一段是全程亮的：71 段整段全暗，41 段忽亮忽暗。

**原因（看程式）**

1. LightingJNI.checkLights() 把每顆車燈編成 4096 + vehicleId * 10 + 序號，再交給 checkTorch(VehiclePart, int)。這樣每台車只有 10 個號碼，但一台車有幾顆燈沒有上限。第 N 台車的第 11 顆燈，和第 N + 1 台車的第 1 顆燈號碼相同，那顆正是大燈；第 12 顆則和它的第 2 顆燈相同。
2. checkTorch() 用這個號碼，對亮著的燈呼叫 updateTorch()，對沒亮的燈呼叫 removeTorch()。所以第 11 或第 12 顆燈沒亮時，每次光照更新都會移除另一台車的大燈。

**建議的修法**

給每台車多一點號碼，例如 vehicleId * 100，或改用連續的計數器替燈編號。Lighting64.dll 裡的 updateTorch() 和 removeTorch() 看起來只拿號碼來比對，所以號碼變大應該沒有問題。

**我們的客戶端修補包怎麼做：** 間隔從 10 改成 100（W126） https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/patches.en.md#2ej
```
