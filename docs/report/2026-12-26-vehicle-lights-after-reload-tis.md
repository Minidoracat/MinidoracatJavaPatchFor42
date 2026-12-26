# TIS 回覆稿：車從背景回來後，大燈開關管不到地面的光（兩則，都已送出）

- 狀態：**兩則都已回覆 2026-12-26**（作者核准後照稿送出）。
  - 稿 A（台北 10:54:01，附下面兩張圖，圖說前加了 Picture 1／2）：
    https://theindiestone.com/forums/topic/100379-42-stable-bug-with-headlights/?do=findComment&comment=501177
  - 稿 B（台北 10:54:53）：
    https://theindiestone.com/forums/topic/99519-42202-vehicle-state-reloading-with-engine-on/?do=findComment&comment=501179
- 稿 A 回在既有主題「42 Stable Bug with headlights」，那串已有玩家寫出和這裡相同的步驟：
  https://theindiestone.com/forums/topic/100379-42-stable-bug-with-headlights/
- 稿 B 回「Vehicle state reloading with engine on」裡 12-14 問大燈是不是也一起修了的那位（RockinPodunk，comment 500401）：
  https://theindiestone.com/forums/topic/99519-42202-vehicle-state-reloading-with-engine-on/
- 送出前 2026-12-26 重讀兩串：稿 A 那串最後一則是 08-28，沒有官方說已修；稿 B 那則還沒有人回。
- 先送稿 A 再送稿 B，稿 B 請對方看稿 A。
- 事件：[issue #14](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/14)。JavaPatch 的處理：W135（[docs/patches.md 2er](../patches.md#2er)）。送出時 W135 還沒發布，所以稿裡只寫「測過的修法」，沒寫玩家已經可以裝。
- 資料來源：42.23.0 jar（sha256 `88987df1…`）的 javap、42.23.0 反編譯快照（下文只寫類別與方法名稱，不貼原始碼）、9950X3D 實跑。
- 貼文指令原樣跑過（2026-12-26，9950X3D，42.23.0 `bda9fe80f6`，單人，`-debug`，主選單的 Basic Debug Scenario，沒有載入任何 MOD）：兩個全新存檔，四段 Lua 逐字貼進遊戲內的 Lua 主控台。`jpi14-con-v` 是沒有裝 JavaPatch 的原版，`jpi14-con-f` 另外裝還沒發布的測試包（`be8afd1` 標準版，版號仍標 0.3.18），其他步驟相同。第二、三段後面各多接一行 `print` 當完成記號；回來後先清掉附近殭屍，再讀數。
- 「和測試 MOD 一起跑的自動輪」計數（一趟＝讓車留在背景、走到車消失、再回來）：
  - 原版 22 趟全壞：2026-12-25 的 `CarNormal` 引擎開 8 趟、警車引擎開 6 趟、警車警笛開 3 趟、`CarNormal` 警報響 1 趟，加 2026-12-26 的 `jpi14-v1` 4 趟。
  - 修補版 15 趟全正常：`jpi14-f1` 6 趟（引擎 4、警笛 1、警報 1）、`jpi14-f2` 5 趟、`jpi14-f3` 4 趟。
  - 原版熄火走遠 7 趟全正常；原版多人（專用伺服器加一個客戶端）引擎開走遠 4 趟全正常。

## 稿 A：回覆 topic 100379

### Body

本文照 `scripts/tis_forum_html.py` 的寫法：小標用 `**…**`，程式縮排 5 格並前後空行。

```text
**Version:** 42.23.0 (bda9fe80f6)

**Mode:** Single player

**Mods:** None

This still happens in 42.23.0. The steps from aliazri above are correct, and both symptoms have the same cause. We found it and tested a fix.

**Quick way to see both symptoms at once**

1. Start a new single-player game with -debug (we used Basic Debug Scenario from the SCENARIOS list in the main menu). Stand outdoors on open ground with about 15 free tiles to the east and no zombies around. The Command Console is at the bottom left of the screen; the backtick key (left of 1) shows and hides it. Keep the game unpaused.
2. Paste this into the Lua Command Line box at the bottom of the console and press Enter. It sets the time to 2:00 and spawns two vanilla cars with the engine running: the upper one with the headlights off, the lower one with the headlights on.

     getGameTime():setTimeOfDay(2)
     getPlayer():faceDirection(IsoDirections.E)
     HOME_X, HOME_Y = math.floor(getPlayer():getX()), math.floor(getPlayer():getY())
     function carAt(dy)
         return getCell():getGridSquare(HOME_X + 4, HOME_Y + dy, 0):getVehicleContainer()
     end
     function setLights(car, on)
         car:setHeadlightsOn(on)
         car:updateParts()
     end
     for _, dy in ipairs({ -7, 7 }) do
         local car = addVehicleDebug("Base.CarNormal", IsoDirections.E, nil, getCell():getGridSquare(HOME_X + 4, HOME_Y + dy, 0))
         car:repair()
         car:engineDoRunning()
         setLights(car, dy == 7)
         print("engine running: " .. tostring(car:isEngineRunning()))
     end

3. Move 150 tiles away and wait about 20 seconds, so that both cars unload.

     getPlayer():teleportTo(HOME_X - 150, HOME_Y, 0)

4. Come back and wait until both cars are visible again.

     getPlayer():teleportTo(HOME_X, HOME_Y, 0)
     getPlayer():faceDirection(IsoDirections.E)

5. Switch the headlights: upper car on, lower car off.

     setLights(carAt(-7), true)
     setLights(carAt(7), false)
     for _, dy in ipairs({ -7, 7 }) do
         local light = carAt(dy):getLightByIndex(0)
         print("light list uses the current part: " .. tostring(light == carAt(dy):getPartById(light:getId())))
     end

**Expected**

The ground in front of the upper car is lit, and the ground in front of the lower car is dark. The console prints "light list uses the current part: true" twice.

**Actual**

It is the other way round, as in the first picture: the upper car does not light the ground, and the lower car still lights it. The console prints "false" twice.

**What we measured**

We pasted the four snippets above into the console in two new single-player saves on 42.23.0, with no mods loaded: one on the unmodified game, one with the fix below installed as a Java patch. A separate script, pasted the same way, read the light level (red + green + blue) of the square 8 tiles in front of each car in every frame, for about 3 to 7 seconds each time. We removed nearby zombies and turned on god mode and invisible, so that nothing interrupted the test.

- Before leaving, in both saves: 2.678 with the headlights on, 0.553 with them off. The switch worked on both cars, in both directions.
- After step 5, unmodified game: upper car (switched on) 0.553, lower car (switched off) 2.678.
- After step 5, with the fix: upper car (switched on) 2.678, lower car (switched off) 0.553.

The value did not change within any of these periods.

We also ran many trips with a script (single player, vanilla cars and police cars, only our own test mod loaded). At 1920x1080 the car was still loaded when the character was 77.5 tiles away, and gone at 85.5 tiles.

- Unmodified game, engine, siren or alarm on when leaving: the switch did not control the light on the ground after 22 of 22 trips.
- With the fix, same conditions: the switch worked after 15 of 15 trips.
- Unmodified game, engine off when leaving: the switch worked after 7 of 7 trips.
- Unmodified game in multiplayer (dedicated server, one client), engine on when leaving: the switch worked after 4 of 4 trips.

**Cause (from the code)**

1. BaseVehicle.createPhysics() fills BaseVehicle.lights with the vehicle's own parts that have a light. LightingJNI.checkLights() reads the vehicle lights only from this list, through getLightByIndex().
2. While the engine is running, or a siren or an alarm is on, a vehicle that unloads is kept as a VirtualVehicle. When its chunk loads again, BaseVehicle.addToWorld() first calls createPhysics() and then VirtualVehicle.removeFromMeta(). That calls BaseVehicle.adoptParts(), which replaces all parts of the vehicle with the parts of the VirtualVehicle.
3. Nothing updates lights after that, so the list still has the replaced parts. The headlight switch changes the current parts, but the lighting keeps using the old ones, which stay the way they were when the vehicle loaded.

With the engine, siren and alarm off, there is no VirtualVehicle, so adoptParts() is not called and the headlights work. That is why turning the engine off before leaving avoids it.

The part models had the same problem (topic 99519), and that one no longer happens in 42.23.0. The list of lights was not included.

**Suggested fix**

After adoptParts() has replaced the parts, clear lights and fill it again from the current parts, with the same loop as in createPhysics().

All results "with the fix" above are from this change, installed as a Java patch in the client: right after adoptParts() returns in VirtualVehicle.removeFromMeta(), it rebuilds lights, and only if the vehicle really got a different set of parts. The police lightbar behaved the same with and without the fix.
```

### 附圖

圖檔不進版控，在主 checkout 的 `temp/issue14/tis/`（1250×720，從遊戲內截圖裁下，兩張同角度、同步驟；圖上沒有角色名稱與本機路徑）。圖一放在「Actual」後面，圖二放在「What we measured」後面。

1. `1-vanilla-after-coming-back.png` — caption：`Unmodified 42.23.0, after step 5. The upper car is switched on but does not light the ground. The lower car is switched off but still lights it.`（中文：原版，步驟 5 之後：上面那台開了燈，地面不亮；下面那台關了燈，地面還亮。）
2. `2-with-fix-same-steps.png` — caption：`Same steps with the fix. The upper car lights the ground, the lower car does not. The two dark cars were already parked there in this save.`（中文：同樣步驟、裝了修法：上面那台照亮地面，下面那台不亮。另外兩台深色的車是這個存檔原本就停在那裡的。）

### 繁體中文翻譯

給作者核對用，不貼到論壇。指令和上面英文稿相同，這裡不重複。

```text
**版本：** 42.23.0 (bda9fe80f6)

**模式：** 單人

**MOD：** 無

42.23.0 還是會發生。上面 aliazri 寫的步驟是對的，兩種症狀是同一個原因。我們找到原因，也測過一個修法。

**一次看到兩種症狀的快速做法**

1. 用 -debug 開一個新的單人遊戲（我們用主選單 SCENARIOS 清單裡的 Basic Debug Scenario）。站在戶外空曠的地上，東邊要有大約 15 格空位，附近沒有殭屍。主控台（Command Console）在畫面左下角，按數字 1 左邊的反引號鍵可以開關。遊戲不要暫停。
2. 把第一段指令貼進主控台最下面的 Lua Command Line 輸入列，按 Enter。它把時間設成 2:00，生成兩台引擎運轉中的原版車：上面那台大燈關著，下面那台大燈開著。
3. 移動到 150 格外，等大約 20 秒，讓兩台車都卸載。
4. 回來，等到兩台車都重新出現。
5. 切換大燈：上面那台打開，下面那台關掉。

**預期**

上面那台車前方的地面是亮的，下面那台車前方的地面是暗的。主控台印出兩次「light list uses the current part: true」。

**實際**

剛好相反，如第一張圖：上面那台照不亮地面，下面那台還照著地面。主控台印出兩次「false」。

**我們量到的**

我們在 42.23.0 開了兩個全新的單人存檔，沒有載入任何 MOD，把上面四段指令貼進主控台執行：一個是沒改過的遊戲，另一個把下面的修法做成 Java 修補裝上去。另一段用同樣方式貼上的指令，每一幀讀兩台車前方 8 格那一格的亮度（紅＋綠＋藍），每次大約 3 到 7 秒。我們先清掉附近的殭屍，並開啟無敵與隱形，避免測試被打斷。

- 離開前，兩個存檔都一樣：大燈開著 2.678，關掉 0.553。兩台車的開關，開和關都有用。
- 步驟 5 之後，沒改過的遊戲：上面那台（開燈）0.553，下面那台（關燈）2.678。
- 步驟 5 之後，裝了修法：上面那台（開燈）2.678，下面那台（關燈）0.553。

每一段時間內數值都沒有變動。

我們也用腳本跑了很多趟（單人，原版轎車與警車，只載入我們自己的測試 MOD）。在 1920x1080 下，角色離車 77.5 格時車還在，85.5 格時車已經消失。

- 沒改過的遊戲，離開時引擎、警笛或警報開著：22 趟中 22 趟，開關管不到地面的光。
- 裝了修法，同樣條件：15 趟中 15 趟，開關都有用。
- 沒改過的遊戲，離開時引擎關著：7 趟中 7 趟，開關都有用。
- 沒改過的遊戲、多人（專用伺服器，一個客戶端），離開時引擎開著：4 趟中 4 趟，開關都有用。

**原因（看程式）**

1. BaseVehicle.createPhysics() 把這台車自己有燈的零件填進 BaseVehicle.lights。LightingJNI.checkLights() 只從這份清單讀車燈，用的是 getLightByIndex()。
2. 引擎運轉中，或警笛、警報開著時，卸載的車會以 VirtualVehicle 的形式留在背景。那塊區域再載入時，BaseVehicle.addToWorld() 先呼叫 createPhysics()，再呼叫 VirtualVehicle.removeFromMeta()。後者呼叫 BaseVehicle.adoptParts()，把整台車的零件換成 VirtualVehicle 的那一份。
3. 之後沒有任何地方更新 lights，所以清單裡還是被換掉的零件。大燈開關改的是現在的零件，照明卻一直讀舊的那些，它們停在車載入那一刻的狀態。

引擎、警笛、警報都關著時沒有 VirtualVehicle，不會呼叫 adoptParts()，大燈就正常。所以離開前先熄火就不會遇到。

車子的零件模型以前也有同樣的問題（topic 99519），那個在 42.23.0 已經不會發生。車燈清單沒有一起處理到。

**建議的修法**

adoptParts() 換好零件之後，清空 lights，再用和 createPhysics() 相同的迴圈，從現在的零件重新填一次。

上面所有「裝了修法」的結果都來自這個改法，做成客戶端的 Java 修補：VirtualVehicle.removeFromMeta() 裡 adoptParts() 一返回就重建 lights，而且只在這台車真的換了一份零件時才做。警車的警示燈，裝不裝修法都一樣。
```

## 稿 B：回覆 topic 99519 的 RockinPodunk

### Body

```text
@RockinPodunk No, the headlight problem still happens in 42.23.0, but you are right that it is related. When a car with a running engine comes back, the game replaces all of its parts. In 42.23.0 the part models follow the new parts, but the list that the lighting reads does not, so the headlight switch no longer controls the light on the ground.

I posted the details, steps and a tested fix in the headlight topic: https://theindiestone.com/forums/topic/100379-42-stable-bug-with-headlights/

Until it is fixed, turn off the engine (and any siren or alarm) before you walk away. If a car is already affected, turn the engine off, walk away until the car is gone, and come back.
```

### 繁體中文翻譯

```text
@RockinPodunk 沒有，大燈的問題在 42.23.0 還在，不過你說得對，兩者有關。馬達開著的車回來時，遊戲會把它的零件整組換掉。42.23.0 裡車門那些零件模型已經會跟著換，但光照讀的那份車燈清單沒有跟著換，所以大燈開關就管不到地面的光。

細節、步驟和測過的修法我貼在大燈那一串：https://theindiestone.com/forums/topic/100379-42-stable-bug-with-headlights/

修好之前，走遠前先熄火（警笛、警報也要關）。車已經壞掉的話，熄火、走到車不見，再走回來就會好。
```
