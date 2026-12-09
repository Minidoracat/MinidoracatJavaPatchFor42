# TIS 回報：同一格超過 8 種檯面高度時，放上或拿走物件丟 ArrayIndexOutOfBoundsException（已送出 #103855）

- 狀態：2026-12-06 20:28（台北時間）發到 Bug Reports，新串 [#103855](https://theindiestone.com/forums/topic/103855-42222-adding-or-removing-an-object-on-a-tile-with-more-than-8-surface-heights-throws-arrayindexoutofboundsexception-isogridsquaresurface_offsets-has-8-slots/)；訪客讀回全文與下方本文逐字相同（2 個程式區塊、1 個連結、沒有斜體）。JavaPatch 的處理：W116 讓這個方法的緩衝區照物件數長大（[docs/patches.md 2dx](../patches.md#2dx)），伺服器 agent 與客戶端修補包 0.3.10 都有。12-06 21:18 版主問不用主控台能不能疊出這麼多箱子；12-09 11:13 用第 8 行兩輪實跑的結果回覆並更正本文的高度數字（[回覆](https://theindiestone.com/forums/topic/103855-42222-adding-or-removing-an-object-on-a-tile-with-more-than-8-surface-heights-throws-arrayindexoutofboundsexception-isogridsquaresurface_offsets-has-8-slots/#comment-500039)），訪客讀回逐字相同。
- 事件：正式服 2026-12-05～06 三份 log 共 66 次 `ArrayIndexOutOfBoundsException: Index 8 out of bounds for length 8`，都在 `IsoGridSquare.fixPlacedItemRenderOffsets` ← `AddSpecialObject`，共 17 格。這些格子都疊了地圖 MOD 圖塊裡的矮箱（Surface 7、ItemHeight 7）9～13 層，是玩家用建造 MOD 放的；該 MOD 照原版搬家具的 96 總高上限擋第 14 層。
- 資料來源：42.22.2 jar（sha256 `3c4a7c5f…`）的 javap、42.22.2 反編譯快照（下文只寫類別與方法名稱，不貼原始碼）、正式服 DebugLog、9950X3D 原版 42.22.2 單人實跑（不裝修補，只載測試探針與 UI 函式庫兩個測試用 MOD，都不碰圖塊）。
- 已確認：(1) javap：`SURFACE_OFFSETS` 是 `private static final int[]`，`<clinit>` 是 `bipush 8; newarray int`；`fixPlacedItemRenderOffsets()` 把每件物件 `roundToInt(getSurfaceOffsetNoTable())` 的不同正值依序寫進去，沒有檢查長度。(2) `getSurfaceOffsetNoTable()` 是 Surface＋ItemHeight＋`renderYOffset`。(3) 三個呼叫端（`AddSpecialObject`、`AddTileObject`、`RemoveTileObject`）都在物件加進／移出格子之後才呼叫，丟出後跳過後面的碰撞、尋路、區域、照明更新與 `OnTileRemoved`（實跑只看到 `OnTileRemoved` 那一項，其他是讀碼）。(4) 原版實跑（family 庫情境 `e2e/MinidoracatJavaPatchFor42/scenarios/surface-offsets-sp`，輪次 `jpw116-van-1206b`，`RESULT PASS steps=6 checks=13`）：原版軍用箱 sprite（Surface 32），每層 `renderYOffset` 加 8，同一格放 10 件：前 8 件 0 個例外，第 9、10 件各 1 個；拿掉最上面那件（剩 9 種高度）再 1 個，經 `IsoObjectUtils.safelyRemoveTileObjectFromSquare`；箱子照樣加上、拿掉；對照格（2 件）拿掉時 `OnTileRemoved` 有觸發，這格沒有。Kahlua 把例外記成錯誤後繼續執行，`pcall` 回 true。(5) 42.23.0 RC1、RC2 反編譯快照：`SURFACE_OFFSETS` 仍是 `new int[8]`，RC2 的 `fixPlacedItemRenderOffsets()` 和 42.22.2 逐行相同。
- 貼文指令原樣跑過：是。輪次 `jpw116-van-1206c`（同情境 `--define snippet=1`，`RESULT PASS steps=2 checks=5`）用 `loadstring` 原樣執行重現步驟第 2 步那段 Lua（不包 `pcall`）：錯誤 6 筆（3 個例外，每個記兩筆），格上物件 10 件（地板＋9 個箱子，最上面那個已拿掉），`OnTileRemoved` 0 次。兩輪都是 `--sp --no-debug`；Lua console 本身要 `-debug` 才開得到，`-debug` 下沒有跑過。
- 原版放置路徑實跑（2026-12-09 補；family 庫情境 `e2e/MinidoracatJavaPatchFor42/scenarios/surface-stack-sp`，9950X3D 原版 42.22.2 單人 `--no-debug`、不裝修補、不作弊）：輪次 `jpw116-stk-van-1209b`（`RESULT PASS steps=25`）遊戲內可搬的 `IsStackable` 圖塊 21 個，Surface 19、22、32、33、34（ItemHeight 都 0）；用原版搬家具的放置動作（`ISMoveablesAction` 的 `place`）各自疊到放置檢查拒絕：Surface 19 疊 5 件、22 疊 4、32 疊 3、33 與 34 疊 2；最矮的可搬桌（Surface 13）墊底再疊 Surface 19 也是 5 種高度；整輪 0 個例外。輪次 `jpw116-stk-daisy-1209b`（同條件，另載 Daisy County 圖塊）：`daisy_furniture_01_80`（Surface 7、ItemHeight 7）用同一個放置動作疊 13 件、13 種高度，第 9～13 件各丟 1 次（Lua 堆疊從 `ISMoveablesAction.complete` 經 `placeMoveable` 到 `AddSpecialObject`），13 件都留在格上，第 14 件被拒。更正：下方英文本文寫的「Vanilla stackable furniture is 32 or 33 high」是錯的（原本依據 Builder 目錄的 9 種，同一格最多 3 層），實跑最矮是 Surface 19、最多 5 種高度。正式服那 17 格是建造 MOD 放的。
- 玩家可用的避開方法：用搬家具從最上面拿走，拿到剩 8 種高度以下就恢復。

**Bug Reports** — https://theindiestone.com/forums/forum/85-bug-reports/?do=add
tags：multiplayer, singleplayer, furniture, exception

### Title

```text
[42.22.2] Adding or removing an object on a tile with more than 8 surface heights throws ArrayIndexOutOfBoundsException (IsoGridSquare.SURFACE_OFFSETS has 8 slots)
```

### Body

本文照 `scripts/tis_forum_html.py` 的寫法：欄位頭與小標用 `**…**`，程式與 log 縮排 5 格並前後空行；格式照 12-06 效能類新串（`.omc/artifacts/tis-report-plan-20261201/jp-tis-perf-1206b.src.html`）。

```text
**Branch:** Stable

**Version:** 42.22.2 (3d39148846). The same code is in 42.23.0 RC1 and RC2.

**Mode:** Single player, multiplayer client and dedicated server

**Mods:** None in our reproduction runs, except our test automation mods, which do not touch tiles.

**Save:** New save

**Summary**

When AddSpecialObject(), AddTileObject() or RemoveTileObject() leaves a tile with objects at more than 8 different surface heights, the call throws ArrayIndexOutOfBoundsException. The object is still added or removed, but the rest of the method does not run. For example, OnTileRemoved does not fire.

**Reproduction steps**

1. Start a new single-player game with -debug.
2. In the Lua console, run this. It puts 10 vanilla military crates on the tile 2 tiles east of you, each one 8 pixels higher than the one below it (renderYOffset 0, 8, ... 72, as stacked furniture does), and then removes the top crate.

     local p = getPlayer()
     local sq = getCell():getGridSquare(math.floor(p:getX()) + 2, math.floor(p:getY()), math.floor(p:getZ()))
     local top
     for i = 0, 9 do
         top = IsoObject.new(getCell(), sq, "location_military_generic_01_0")
         top:setRenderYOffset(i * 8)
         sq:AddSpecialObject(top)
     end
     sq:RemoveTileObject(top)

3. Look at the console log.

**Expected**

No errors.

**Actual**

The first 8 crates (surface heights 32, 40, ... 88) give no error. The 9th placement, the 10th placement and the removal each log this exception:

     java.lang.ArrayIndexOutOfBoundsException: Index 8 out of bounds for length 8
          at zombie.iso.IsoGridSquare.fixPlacedItemRenderOffsets(IsoGridSquare.java:10043)
          at zombie.iso.IsoGridSquare.AddSpecialObject(IsoGridSquare.java:5919)
          at zombie.iso.IsoGridSquare.AddSpecialObject(IsoGridSquare.java:5889)

The removal throws from RemoveTileObject (IsoGridSquare.java:5862, called from IsoObjectUtils.safelyRemoveTileObjectFromSquare). The top crate is removed, but OnTileRemoved does not fire for it.

**How we tested**

On unmodded 42.22.2 single player, automated: our test mod ran the snippet above unchanged with loadstring, without -debug. Result: 3 exceptions, 9 crates left on the tile, OnTileRemoved did not fire. A second run placed the crates one at a time: no exception for the first 8. In the same run, OnTileRemoved fired when we removed a crate from another tile with 2 crates.

We found it on our dedicated server (with mods). Players used a building mod to stack low stackable crates from a map tileset (Surface 7, ItemHeight 7), up to 13 on one tile (the stack height limit of 96 stops the 14th). The server logged the exception above 66 times on 17 tiles in two days. Vanilla stackable furniture is 32 or 33 high, so without tile mods we could not stack 9 layers in normal play.

**Cause (from the code)**

1. fixPlacedItemRenderOffsets() writes the rounded getSurfaceOffsetNoTable() (Surface + ItemHeight + renderYOffset) of each object on the tile into the static array SURFACE_OFFSETS. It keeps only positive values that it did not see yet. SURFACE_OFFSETS has 8 slots (bipush 8, newarray int in the static initializer), and nothing checks the index, so the ninth different height throws.
2. AddSpecialObject(), AddTileObject() and RemoveTileObject() call the method after the object is already added or removed, so the exception skips the rest of those methods. When adding, that is the LOS cache, the lighting recalculation and the MapCollisionData, PolygonalMap2 and IsoRegions updates (and invalidateRenderChunkLevel in AddSpecialObject). When removing, it is MapCollisionData, the OnTileRemoved event, PolygonalMap2 and IsoRegions. Floor items on the tile are not moved to the surfaces either. We saw only the OnTileRemoved part in game.
3. So while a tile holds nine or more heights, every add or remove of an object other than a floor item on that tile throws again, until removals bring it down to 8. In multiplayer, clients run the same code when the server removes an object there (RemoveItemFromSquarePacket calls RemoveTileObject on the client).

**Suggested fix**

The method never needs more slots than objects.size(), so the buffer can grow to that size when it is too small (or be a local array). The rest of the method can stay as it is.

**What we run on our server:** a buffer that grows (W116) https://github.com/Minidoracat/MinidoracatJavaPatchFor42/blob/main/docs/patches.en.md#2dx
```
