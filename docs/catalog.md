# 修補目錄

[English](catalog.en.md) | **繁體中文** · [回到 README](../README.zh-TW.md)

本 repo 的所有修補，依類別分表：原版哪裡出錯、修補做什麼、有沒有回報給 TIS。第一欄的連結會開啟那項修補在 [patches.md](patches.md) 的技術說明（附 bytecode 證據的根因、安全論證、檢查、實測結果）。42.22.2 的伺服器修補共 90 個 patched class、281 個命中點、119 個 helper class。


狀態欄以 42.22.2 的預設值為準。每項伺服器修補都有 `-Dmdc.*` 開關可回原版（見各節）。**TIS** 欄：編號連到我們的論壇回報；「草稿」表示回報已寫好但還沒發；「未回報」表示還沒寫。42.22.2 由官方修掉而退役的修補移到[官方已修](#官方已修)。

## 穩定性：凍結、活鎖與崩潰

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| W6 地圖格載入捕手（[2r](patches.md#2r)） | `IsoChunk.doLoadGridsquare` 裡的 `IsoObject.addToWorld` 丟出 "Entity is already registered"，該格一直留在待載入佇列，每 0.1 秒重撞一次：活鎖 114 分鐘。 | 在兩處 `addToWorld` 攔截，記下座標與 sprite 後跳過該物件。殘留的重複登記每天仍有幾次，但不會再讓伺服器凍結。 | [#100893](https://theindiestone.com/forums/topic/100893/) |
| W11 動物聲音排序（[2y](patches.md#2y)） | `BaseAnimalSoundManager` 排序用的比較器會即時重算距離，遇到 NaN 就違反比較契約；TimSort 丟例外、`clear()` 被跳過，陳舊清單每幀都失敗：全服卡讀條、時間停止。 | 攔下例外，該幀跳過排序讓 `clear()` 照常執行，並記錄 NaN 來源。 | [#100897](https://theindiestone.com/forums/topic/100897/) |
| W37 動物半建構物件（[2az](patches.md#2az)） | `IsoAnimal` 建構子的檢查失敗時，物件已經放進 cell，`adef`／`data` 為 null，之後每個 tick 都丟例外（遊戲時間凍結約 65 分鐘）。存檔先開 `apop_*.bin` 才序列化，一失敗就留下 0 bytes 檔、動物全失。把動物放到水格時，原版又把建構失敗的物件放回格子；那個 cell 卸載時每個 tick 都丟例外，之後的 cell 全部卸不掉，約 1 小時 heap 用盡。有些岸邊格看起來是草地、人也站得上去，地板卻是水，玩家在那裡放下動物不會發覺。 | 建構子返回前撤出失敗的物件；先序列化，成功才寫檔。放到水格的動物改在旁邊第一格能走、沒有被牆或圍欄隔開的陸地建好，也告訴客戶端那一格；找不到才把建構失敗的動物移出世界、不送給客戶端；chunk 卸載只吞這種動物的例外。 | [#103663](https://theindiestone.com/forums/topic/103663/)、[#103665](https://theindiestone.com/forums/topic/103665/) |
| W40／W41 `processItems`（[2bc](patches.md#2bc)、[2bd](patches.md#2bd)） | 載車的背景執行緒直接寫 `IsoCell.processItems`，混進 null 後 `ProcessItems` 每 5 秒丟例外、清單不再縮減，chunk 載入時的線性 `contains` 讓伺服器凍結 5–16 秒（FPS 9.8 → 2–3）。 | W40 同一幀略過並移除 null；W41 把非主執行緒的登記排入佇列，由主執行緒補登記。 | [#103599](https://theindiestone.com/forums/topic/103599-42222-mp-dedicated-serverplayersvehicles-adds-the-ignition-key-to-isocellprocessitems-while-the-main-thread-uses-the-list-one-null-entry-then-breaks-processitems-until-restart/) |
| hit 封包 null 守衛（[2c](patches.md#2c)） | `hit/Zombie.process` 與 `hit/Fall.process` 會解參考損壞封包留下的 null 欄位。 | 在呼叫 super 之前加 null 守衛。 | 未回報 |
| W15 主迴圈看門狗（[2ac](patches.md#2ac)） | 凍結當下沒有任何 stack 可查。 | 純觀測：超過 5 秒沒有新的一幀就對主執行緒拍 stack。結果顯示剩下的凍結都來自同步的 `QueuedSaveAll`。 | 建議 [#100925](https://theindiestone.com/forums/topic/100925/) |
| W70 Bandit Raid 劇情無限迴圈（[2cf](patches.md#2cf)） | 死亡倖存者劇情 Bandit Raid 的內層放屍體迴圈重用外層的計數器，沒探索過、50–100 間房的建築抽到時外層永遠跑不完：主執行緒卡在載入那個 cell，一直生殭屍和屍體直到 heap 用盡（本服加新地圖後凍結 10 分鐘，關機存檔存下數萬隻殭屍和大量屍體）。 | 輪數上限改成 4（原版迴圈會結束的最大值），這些建築改照 40–49 間房的方式跑；更小的建築行為不變。 | [#98271](https://theindiestone.com/forums/topic/98271-42200-critical-server-main-thread-hangs-forever-when-a-short-typed-objectid-space-playerzombiedeadbodyvehicle-runs-out-of-free-ids-infinite-loop/) |
| W75 非主執行緒的每幀更新清單移除（[2cj](patches.md#2cj)） | 拖車裡有動物的車在 `ServerPlayersVehicles` 執行緒載入時，`IsoObject.removeFromWorld` 在那條執行緒呼叫 `IsoCell.addToProcessIsoObjectRemove`，讀寫主執行緒每幀在 `ProcessIsoObject` 改動的兩個 `HashSet`（本服 50 分鐘 20 次）。 | 把這些呼叫排隊，下一次 `ProcessIsoObject` 頭部在主執行緒、原版移除步驟之前執行，移除在同一輪生效；主執行緒加回同一物件時取消待移除，與原版加入時的行為相同。 | 未回報 |
| W75-2 非主執行緒的每幀更新清單加入（[2ck](patches.md#2ck)） | `LoadChunk` 執行緒讀 chunk 檔時，屠宰鉤的建構子在那條執行緒呼叫 `IsoCell.addToProcessIsoObject`，寫入主執行緒每幀使用的清單與集合（本服重啟後 50 分鐘 81 次）。 | 與 W75 共用同一條 FIFO 佇列（加入與移除保留先後），下一次 `ProcessIsoObject` 頭部在主執行緒執行；直接移除同一物件時取消待加入，任何先後順序的結果都與原版相同。 | 未回報 |
| W105 非主執行緒的 engine 登記／移除（[2dm](patches.md#2dm)） | 42.22.2 的 `GameEntityManager.UnregisterEntity` 不看是否登記過就呼叫 `engine.removeEntity`，拖車裡有動物的車在 `ServerPlayersVehicles` 執行緒載入時，就在那條執行緒寫 engine 的待處理佇列與非執行緒安全的操作物件池。池的 `free` 先放回再 reset，兩條執行緒交錯時佇列留下 entity 為 null 的移除，之後每個 tick 都在 `GameEntityManager.Update` 拋 `key cannot be null`、略過那個 tick 剩下的工作（搬物品與各種動作全部卡住，直到重啟；本服一次）。 | 非主執行緒的 engine 加入／移除排進 FIFO，主執行緒在自己呼叫 engine 之前、每個 tick `engine.update()` 之前、`Save` 之前依序執行；只延後 engine 那一步，ID 表照原版即時處理。 | [#103601](https://theindiestone.com/forums/topic/103601-42222-mp-dedicated-loading-a-trailer-with-animals-writes-the-entity-engine-from-the-serverplayersvehicles-thread-a-null-pending-remove-then-breaks-every-server-tick/) |
| W106 待處理佇列單筆壞資料不再卡死主迴圈（[2dn](patches.md#2dn)） | `EngineEntityManager.processPendingOperations` 在清空佇列之前拋例外，一筆壞資料（entity 為 null、已登記又被加入、listener 拋例外）就一直留著、每個 tick 重拋。 | entity 為 null 的那筆略過並記錄；單筆拋 `RuntimeException` 時收好那個 entity 的旗標、記錄後繼續，迴圈照原版清空佇列。`Error` 照常外拋。 | 未回報 |
| W107 背景載車時的拖車動物（[2do](patches.md#2do)） | 車在 `ServerPlayersVehicles` 執行緒載入時，在那條執行緒把存檔裡的動物放進拖車：把動物移出世界（engine、cell 清單、雞舍、動物區域），並寫主迴圈在用的動物同步表。這是 W105 背景呼叫的已知來源。 | `BaseVehicle.load` 的兩個 `addAnimalInTrailer` 在非主執行緒時排隊，在主執行緒、那個 chunk 的 `processMain` 開頭（車加進世界之前）執行，結果與原版相同。 | 未回報 |

## 資料完整性：chunk、動物與車輛遺失

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| W8 chunk 寫入閘（[2t](patches.md#2t)） | 43 個玩家建造的 chunk 在 `SANITY CHECK FAIL` 後被抹除；鑑識證明檔案寫入時就已帶錯誤或為 0 的 CRC。 | 在 `SafeWrite` 截斷舊檔之前先驗長度與 CRC，損毀就擋下、保留舊檔並記錄 stack。42.22.2 起載入也會直接拿存檔佇列裡的資料：佇列裡那份損毀時不拿它載入，改讀磁碟上一版，不抹除重生。上線第一晚擋下 8 筆損毀寫入，零損失。 | [#100901](https://theindiestone.com/forums/topic/100901/) |
| W9 存檔管線隔離（[2u](patches.md#2u)） | 存檔執行緒共用 `CRC32` 實例而產生競態（W8 損毀 header 的根因），存檔管線還和發送執行緒共用全域 chunk 池。 | CRC 部分已在 42.21.0 由官方修掉並退役；存檔管線的私有 chunk 池保留。修正後 290 萬次寫入零攔截。 | [#100901](https://theindiestone.com/forums/topic/100901/)（部分已修） |
| W38 畜牧區補算一次（[2ba](patches.md#2ba)） | 42.21：離線補算迴圈用索引走 `zone.animals`，補算過程又把動物移到清單尾端，有的補算兩次、有的被跳過；加倍的飢渴與年齡是多數異常死亡的主因。42.22.2 原版改走複本，但幼體迴圈對每隻幼體補算 N 次（N＝畜牧區動物數）。 | 同一次補算中每隻動物只補一次。 | 草稿 |
| W42 補算時數上限（[2be](patches.md#2be)） | 離線時數取自圈區上次離開串流的時間；大圍場只有部分重載時這個時間是陳舊的，動物被多補算好幾天（某 session 38 隻死亡中有 25 隻發生在補算後 60 秒內）。 | 補算不超過動物自身的離線時間，動物活著時每小時更新自身時鐘。 | 草稿 |
| W49 動物離線補算根治（[2bm](patches.md#2bm)） | 同一群動物的懷孕與成長只有遊戲時間的五到六成：存檔的時鐘欄位寫存檔當下，重啟前的離線時間永遠補不回來；開機後首次載入的動物補 0 小時；每次補算丟掉最多 23 小時的累積；補算按午夜、載入中按 24 小時兩種成長語意混用。 | 以動物自身時鐘補算（已卸載的動物把時鐘存進存檔，載入中與雞舍內每小時刷新），成長與載入中一樣每累積 24 小時一次；一次離線最多補 168 遊戲小時（可調）；掛鉤屠體不補算。 | 未回報 |
| W50 掛鉤屠體存檔（[2bn](patches.md#2bn)） | 從磁碟載入的屠體要到第一次更新才找回鉤子；這之前存檔就寫成 onHook=0，屠體下次載入變成活動物。 | 依屠體載入時還原的座標寫出掛鉤狀態（與原版掛鉤格式相同），絕不寫出已知錯誤的紀錄；apop 存檔失敗重試時不再把世界中的動物寫兩次。 | [#103673](https://theindiestone.com/forums/topic/103673/) |
| W56 補算等畜牧區就緒（[2bt](patches.md#2bt)） | chunk 載入時就補算離線時間，這時槽還沒登記回畜牧區（卸載時移除，只有整區載入的 `check()` 放回），補算吃不到槽；原版靠畜牧區整區載入時再補一次（重複補算）才餵到，W42 拿掉重複後，玩家回來時家畜就像離線期間沒吃沒喝。 | 載入時先凍結、不補，等相連畜牧區的 chunk 都載入、重建槽與地上食物後再補（通常同一幀，最多等 10 秒）；槽一進世界就登記回畜牧區；延後中被卸載、抱起或換成新物件都照常接手。 | 未回報 |
| W33 分娩品種守衛（[2av](patches.md#2av)） | 查不到品種或幼崽定義的分娩仍會呼叫 `IsoAnimal` 建構子。 | 略過那一胎並記錄。 | 未回報 |
| W43／W44 地面物品過期與交易失敗（[2bg](patches.md#2bg)） | client 每次載入 chunk 都會清掉過期的地面物品，伺服器在 chunk 常駐期間卻從不清；兩邊的物品序號錯位，出現撿不起來的幽靈物品，而撿取失敗又不回報，讀條要空等時長再加 10 秒。 | 伺服器送出 chunk 前以相同規則清掉過期地面物品；交易失敗立即回報拒絕。 | 未回報 |
| W69 實體 ID 撞號時的移除（[2ce](patches.md#2ce)） | `IsoObject.getEntityNetID` 以座標加上物件在格子清單的序號當 ID，但地板一律算序號 0。玩家後蓋的地板排在牆或家具後面時，排第 0 個的物件就跟地板同 ID。伺服器移除它時 `UnregisterEntity` 丟 `Stored entity mismatch`：移除封包已經送給 client，伺服器卻留著物件，重登後變成拆不掉、擋住放置的殘件（多格家具缺了幾格之後，撿起、拆解、大錘都拆不掉）；chunk 卸載時整個 cell 的卸載中斷。本服 8 天 248 次，其中 19 次在移除時。 | ID 表那一格存的是別的實體時，先放進要移除的實體，讓原版照常移除，再把原本的實體放回；ID 表沒有它的實體也會離開 engine。ID 算法不動（client 也用同一套）。 | [#102413](https://theindiestone.com/forums/topic/102413-42210-stable-reproducible-freeze-when-leaving-riverside-base-stored-entity-mismatch-isochunkmapright/) |
| W87 `Map=` 列了不存在的地圖資料夾（[2cv](patches.md#2cv)） | 地圖 MOD 更新拿掉 `Map=` 還列著的資料夾時，原版照資料夾在 `Map=` 的序號算地圖優先順序（略過的也佔一號），比對時卻當成實際載入清單的索引：排在缺的資料夾後面的地圖比到自己，建築全部不載入（原生開關、燈、室內透視都壞，`map_meta.bin` 的建築狀態下次存檔就掉了）。客戶端拿同一份清單跑同一段程式，一起壞。本服一次 MOD 更新後 6 張地圖（含 Muldraugh）建築消失。 | 伺服器讀地圖時先拿掉不存在的資料夾（與原版同一個判斷），送給客戶端的清單也換成剩下的，等於管理員把那一項從 `Map=` 拿掉；客戶端不用裝東西。ini 不改。有缺的資料夾時 console 印一行警告。`-Dmdc.mapFolderGuard=off` 照原版保留、只警告。 | [#103583](https://theindiestone.com/forums/topic/103583-42222-mp-dedicated-a-missing-folder-in-map-makes-every-later-map-lose-its-buildings/) |
| W109 長大撞同號只刪同物種（[2dq](patches.md#2dq)） | 幼體長大時，原版只要 ±4 格內有同一個 `animalId` 的動物就把牠（連同長大後的新動物）刪掉，用來擋複製體長大，但不看物種；而 `animalId` 只是 0–9999 的亂數，幼雞會因為旁邊剛好同號的兔子整隻消失，沒有死亡紀錄。W60 觀測在本服 8 天記到 11 次，其中 2 次是異種同號。 | 範圍內每隻同號者都和長大前、長大後的動物確定不同物種（雙方 `AnimalDefinitions.group` 都有值且不同）時照常長大；有同物種同號、物種資料不全或判定出錯，照原版刪。不重抽 ID。`-Dmdc.animalGrowIdClash=off` 照原版。 | [#103595](https://theindiestone.com/forums/topic/103595-42222-sp-a-young-animal-vanishes-when-it-grows-up-near-an-animal-of-another-species-with-the-same-animalid/) |

## 效能：主執行緒耗時

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| entity 移除索引化（[2g](patches.md#2g)） | 批次卸載 chunk 時，每個 entity 都對全域陣列做一次 identity 線性搜尋。 | weak-key＋primitive sidecar index：每個 entity 439 → 63 ns。 | [#103679](https://theindiestone.com/forums/topic/103679/) |
| W1-1 車輛視線預篩（[2k](patches.md#2k)） | `IsoZombie.isVehicleBetween` 對每隻殭屍、cell 裡的每台車都做完整 OBB 相交。 | 先做保守的包圍球測試，拒絕 99.87%；車輛主題從低 FPS 的 dump 中消失。 | 未回報 |
| W3 波（[設計文件](wave3-design-v1.md)） | 已有擁有者的殭屍每個 tick 都重跑擁有權選舉（O(連線 × 玩家)）；動物對 cell 內每隻殭屍呼叫 `spotted()`，但效果只在 10 格內；車輛在伺服器上算玩家可見度，結果只餵給一個空操作。 | 每 3 個 pass 才重選；跳過遠距 `spotted()`（攔截 99.94%）；直接略過白算的工作。 | 未回報 |
| W18／W18-2 動物視線節流（[2af](patches.md#2af)） | `IsoAnimal.updateLOS` 每個 tick 走完整份物件清單；67 人時佔主執行緒取樣的 41.7%。 | 輪轉節流（N 可調），並以結果相同的較便宜掃描處理同一組候選。 | 未回報 |
| W47 動物視線空間預篩（[2bj](patches.md#2bj)） | W18-2 之後每次視線檢查仍要走約 4,300 個物件：約 50 人時每幀約 16 ms（主迴圈約 9%）。 | 每幀建一次殭屍網格；結果與原版相同（4,000 個隨機世界差分）；基準每幀 4,780 → 約 250 µs。 | 未回報 |
| W83 玩家視線只走視窗內的物件（[2cr](patches.md#2cr)） | 伺服器上 `IsoPlayer.updateLOS` 每位玩家每幀走完整份物件清單，不論遠近都對每個角色做型別轉換與 `ServerLOS.isCouldSee`（內含對全部玩家的線性掃描）；51–55 人時是主執行緒 self 第一名（60 份 dump 的 13.3%）。`ServerLOS` 96×96 視窗外的物件在伺服器上不可能被看見，迴圈對它們也沒有任何可觀察的效果。 | 把迴圈的迭代器換成只放行自己、視窗內與特殊元素的過濾迭代器，底層仍是原版迭代器（順序與 `ConcurrentModificationException` 時間點相同），迴圈本體不動。預設 observe（行為就是原版，額外成本可忽略）；兩個模式都對每次呼叫各以 1/64 隨機抽比對（本來會略過的物件都必須看不見）與原版計時，不一致就本次啟動回原版。1,105 次呼叫逐欄位差分與原版相同。過濾 on 時另有每幀快照＋空間網格（刀 3，`-Dmdc.playerLosGrid`，預設 observe）：每位玩家只看視窗外擴 32 格網格內的物件，交出的序列與過濾器逐件相同，比對抓到有物件同一幀移動超過 32 格就本次啟動停用網格。 | 未回報 |
| W48-2 動物聽覺索引（[2bk](patches.md#2bk)） | 每隻動物每個 tick 都掃過整份全域聲音清單（約 4,300 個、範圍內平均約 12 個）。 | 結果相同的空間索引（每 256 次比對一次原版；13 萬次比對零不一致）：每幀 4.34 → 0.69 ms。 | 未回報 |
| W72 雞舍內動物的產蛋檢查（[2cg](patches.md#2cg)） | 雞舍內蛋時間到了的動物每個 tick 重算兩次畜牧區雞舍，每次 3 次整組相連畜牧區搜尋（666 塊時每次 15–34 µs）；但動物已在雞舍內時，搜尋結果不影響任何分支。產蛋箱滿了蛋時間不會歸零，於是每個 tick 重來（60 份主執行緒 dump 中佔 2 份）。 | 動物在雞舍內時直接回傳牠所在的雞舍，否則照原版搜尋；23,040 種情境與原版結果相同，只有原版搜尋自己丟例外的那類不同。 | 未回報 |
| W45 `processItems` 身分索引（[2bh](patches.md#2bh)） | 每登記一件物品都要對約 3 萬件的清單做線性 `contains`。 | 帶身分索引的清單，順序與內容不變；每件登記 43 → 0.3 µs（基準）。 | [#103679](https://theindiestone.com/forums/topic/103679/) |
| W25 序列化物件池隔離（[2am](patches.md#2am)） | `SaveAll` 的 worker 有 80% 的取樣卡在 `BitHeader` 與 `ByteBlock` 的 `ConcurrentLinkedDeque` 池競爭。 | 改為執行緒私有池（主執行緒不查 `ThreadLocal`）：4 執行緒時每次 1,095 → 38 ns（29 倍）。 | 未回報 |
| W35 使用中玩家索引（[2ax](patches.md#2ax)） | `UsingPlayerUpdateSystem` 每幀掃過所有 IsoObject entity（JFR 5.9%），只為了在玩家走遠時清掉 `usingPlayer`。 | 只追蹤有 `usingPlayer` 的物件，並定期全表稽核。 | [#103679](https://theindiestone.com/forums/topic/103679/) |
| W34 聲音參數（[2aw](patches.md#2aw)） | 伺服器替沒人讀的 dummy emitter 計算 FMOD 腳步參數（1.6%）。 | 伺服器上略過。 | 未回報 |
| W4-1 chunk 請求併包（[2p](patches.md#2p)） | 每位玩家的 chunk 供給上限是主迴圈 FPS × 一列 chunk；3 FPS 時開車會超過供給（黑邊）。 | 把佇列中的請求併成較大的批次（預設 observe）。 | 未回報 |
| W53 步行時縮小車輛相關範圍（[2bq](patches.md#2bq)） | client 對每台已載入的車每幀重算所有蒙皮零件的骨架（KI5／rSemiTruck 系每台 22–47 µs），而伺服器的車輛相關範圍（1080p ±88 格）比 client 自己的 chunk map 還寬，車多的地方載入上百台、每幀數毫秒。 | 步行時只送、只留圓形 R 格內的車（預設 64，結果一律是原版的子集）；有人在車內或加入中照原版。預設 observe 只計數；正式服快照中 107 台的地點，R=64／48 剩 57／28 台。另外計數坐在停著的車裡的情況，評估停車時是否也照步行算。 | 未回報 |
| W73 IsoObject 每幀更新閘（[2ch](patches.md#2ch)） | `IsoCell.ProcessIsoObject` 每幀對已載入範圍內每座爐子、洗衣機、發電機與玩家建造的 `IsoThumpable` 呼叫 `update()`。伺服器上一般建造物的 update 只在所在格子做一次線性 `indexOf` 就返回，不寫任何東西；晚峰 dump 中這個迴圈本身約佔主執行緒 8%。 | 預設 observe：量清單大小、組成、每 5 分鐘一幀的各類別逐件成本與非主執行緒寫入。on 模式跳過 `lifeLeft` 不大於 -1 的 `IsoThumpable`（有燃料的燈以外全部）；每 4096 次跳過抽一次照原版跑、逐欄位比對，不一致就本次回原版。第二刀（on 之上，預設 observe 只比對）讓迴圈平常只走不可跳過物件的子清單，每 600 輪走一次完整輪比對，不一致就本次回完整輪。 | [#103679](https://theindiestone.com/forums/topic/103679/) |
| W74 尋路執行緒觀測（[2ci](patches.md#2ci)） | `PathfindNativeThread`（獨立執行緒，不是主迴圈）在本服 99–100% CPU，取樣全在 native `findPath`。每 50 ms 一輪最多處理 2 個請求，而任何 chunk、格子、載具變動都讓下一次 native `findPath` 重建全部可見圖與載具 cluster；但看不到每次尋路多貴、重建佔多少、誰在排隊、等多久。 | 純觀測（回傳值、例外、呼叫次數與順序都不變）：每分鐘一行，記尋路次數、失敗數、平均／p95／最大耗時、依「之前有沒有世界變動」分組的耗時（可直接算出重建佔比）、各類請求者（玩家、有目標與沒目標的殭屍、動物）的次數與排隊時間。 | 未回報 |
| W81 尋路世界變動批次化閘門（[2cp](patches.md#2cp)） | 任何 chunk、格子、載具變動都會在 native 尋路設起一個全域旗標，下一次搜尋就重建全部可見圖與載具 cluster。本服 41–45 人時每一輪都在重建：每輪約 335 ms 只處理 2 個請求（約 6 req/s，需求 21–26 req/s，全是動物），動物平均要等 25–106 秒才拿到路徑。 | 世界變動批次套用：開閘那一輪（含它觸發的重建）結束後，關閘 max(T, 2×這輪尋路耗時)（`-Dmdc.pathfindGateMs`，預設 1000，`0`＝原版；`-Dmdc.pathfindGateAdaptive=off` 回到從決定開閘起算、固定 T）。關閘最長 10 秒（`-Dmdc.pathfindGateHoldMaxMs`，`0`／`off` 不封頂），因為重建耗時會隨上次重建以來的請求數變長，2 倍會自我放大。中間這些任務照順序留在佇列，尋路請求照常處理；開閘的那一輪一次套完全部積壓，不受原版每輪 10 個 chunk 的上限。伺服器端尋路看到的世界最多晚「重建耗時＋關閘時間」（本服 T=3000 估計中負載約 6 秒、滿載約 10 秒）。主執行緒耗時不變。 | [#103677](https://theindiestone.com/forums/topic/103677/) |
| W85 只把動物附近的載具送進 native 尋路（[2ct](patches.md#2ct)） | 伺服器端尋路只有動物在用。動物的搜尋失敗時會走完整片相連的世界，替沿路碰到的每輛車建可見圖，下一次重建再以「圖節點數 × map 大小」的線性搜尋釋放。本機實驗中，牧場遠處停 300 輛車時每次重建 547 ms、一般搜尋 51 ms；沒車或只有牧場旁 20 輛時是 14–29 ms 與 9–12 ms。本服 50–56 人時每次重建最長約 13.9 秒。 | 車只在離活著的動物 R 格內（`-Dmdc.pathfindVehicleScopeR`，預設 64）才送進 native 尋路：主執行緒每秒更新一次，離開要超過 1.5R（遲滯）；範圍外的車完全不送 native 任務。看到非動物的尋路請求者或 helper 出例外時，本次啟動回原版並把延後的車各補送一次（是保險、不是屏障）；別的執行緒的呼叫排隊交給主執行緒決定。預設 observe（行為同原版，每分鐘一行各半徑的動物與載具數）；`-Dmdc.pathfindVehicleScope=on` 啟用，`off` 完全原版。 | [#103677](https://theindiestone.com/forums/topic/103677/) |
| W86 世界地圖可見性索引（[2cu](patches.md#2cu)） | 伺服器每秒替每條連線決定世界地圖上能看到哪些玩家。`MapRemotePlayerVisibility=2`（只看同派系）時，每個「連線×玩家」組合跑兩次派系全表掃描，不同派系再跑一次安全屋全表掃描。本服 506 塊安全屋（名單合計 3,426 筆）、164 個派系，本機量測 50 人時一輪約 16–29 ms，每秒集中在同一幀。 | 每輪第一次查詢時建兩張表（名字→所在安全屋的 bitset、名字→第一個符合的派系），之後查表（本機 50 人一輪 0.35 ms）；每輪重建，只在跑這一輪的執行緒、只在輪內使用；安全屋查詢的名字是 null、派系查詢的玩家是 null、清單不可信或派系清單被換掉時照原版（玩家的名字是 null 時查表回 null，和原版相同）。預設 observe（兩邊都算、回原版，每 5 分鐘記原版與索引耗時）；`-Dmdc.worldMapVisibilityIndex=on` 查表並每 256 次比對原版，不一致就本次啟動回原版；`off` 完全原版。 | 未回報 |
| W89 閒置車降頻（[2cx](patches.md#2cx)） | 伺服器把每輛載入的車釘在每幀更新，沒人、熄火、沒在動的車也每幀重算格子、作物與燈光，結果和上一幀相同。本服 45–47 人、約 2,090 輛載入車時，主執行緒 dump 有約 20% 停在 `BaseVehicle.update`。 | 「閒置」的車（沒人、引擎 Idle、物理沒在動、授權是伺服器、沒拖車、警報與警笛關、收音機與 CD 關等，每幀重算）連續閒置滿 5 物理秒（接觸時鐘用的時間，掉幀時比牆鐘慢）後每 N 幀才更新一次（`-Dmdc.idleVehicleThrottleN`，預設 8），用車輛 id 錯開；上車、發動、被推、被撞、警報都讓下一幀回到每幀更新，之後要再閒置滿 5 物理秒（剛撞過人的車接觸紀錄要照原版速度過期）。預設 observe（行為同原版，對會跳的車抽樣比對下一幀的位置與狀態，每 5 分鐘一行）；`-Dmdc.idleVehicleThrottle=on` 啟用並每 4096 次跳過抽一次比對，位置在不更新時變了就本次啟動回原版；`off` 完全原版（動物仍先經 W95 只計數的探針，要完全原版另加 `-Dmdc.animalProbes=off`）。 | 未回報 |
| W90 車輛聲音網路相關性預篩（[2cy](patches.md#2cy)） | 車輛聲音每幀對每條連線走全部車問「這台的聲音和這位玩家有關嗎」：46 條連線 × 約 2,090 輛約每幀 9.6 萬次，而聲音半徑只看車本身（警報、倒車蜂鳴、車門警報、引擎、喇叭、警笛），多數車半徑是 0。 | 每幀先依原順序篩出有聲音的車，各連線只看這份清單；原版判斷照跑，結果與順序相同。預設 observe（每 16 輪兩邊都算並逐條比對、回原版）；`-Dmdc.vehicleSoundPrefilter=on` 用清單並每 256 輪比對，不一致就本次啟動回原版；`off` 完全原版。 | 未回報 |
| W91 `checkIsNearVehicle` 只在潛行時跑（[2cz](patches.md#2cz)） | 每位玩家每幀最多一次走全部車算距離，結果丟掉（兩個呼叫點互斥：offset 897 在 `updateRemotePlayer` 分支、942 `ireturn`；1263 在伺服器上走不到）；唯一的作用是潛行時標記「靠近車蹲著」，不潛行時什麼都不寫。 | 不潛行時跳過，潛行時照原版。預設 observe（照原版，不潛行時確認狀態沒變）；`-Dmdc.nearVehicleSneakGate=on` 跳過並每 4096 次抽一次照原版檢查，變了就本次啟動回原版；`off` 完全原版。 | 未回報 |
| W92 動物循環音迴圈在伺服器整段跳過（[2da](patches.md#2da)） | `IsoCell.ProcessObjects` 每幀走完整份物件清單（約 4,000 個），對每隻動物跑走路／奔跑循環音：查品種聲音、走動畫節點、比字串。伺服器上「聽者在範圍內」恆為否、動物的 emitter 是不出聲的 dummy，整段沒有任何可觀察的輸出；11-01 晚峰 60 份主執行緒 dump 有 3 份停在這裡。 | 伺服器上讓這段迴圈拿到空的迭代器，之後照原版跑殭屍聲音。預設 observe（照原版，每 64 幀量一次這段的耗時）；兩個模式都每 256 幀稽核一次前提（`SoundManager` 是原版類別、每隻動物的 emitter 是 dummy、循環音的事件 id 是 0），不成立 on 就本次啟動回原版。`-Dmdc.animalLoopSoundGate=on` 啟用；`off` 完全原版。 | 未回報 |
| W93 動物同步範圍判定的每連線常數提到迴圈外（[2db](patches.md#2db)） | W13 對每個「連線×動物」組合重算同一條連線的對齊半徑與「有沒有人在車上」（46 人、約 1,364 隻動物時約每秒 58 萬對），計數器還用 `AtomicLong`，雖然只有主執行緒在呼叫。 | 每次 `sendUpdateToClient` 開頭（W14 的 `getPacket` 改道點）每條連線算一次，同一條連線的動物直接用；計數器改普通 long。判定與計數和原本相同。預設 observe（每對照原本重算；每 17 輪抽一輪算快取並比對，不一致記 `hoistMismatch`，併入 W13 心跳）；`-Dmdc.animalRelevancyHoist=on` 用快取並每 4096 對抽一對重算，不一致就本次啟動回每對重算；`off` 每對重算。 | 未回報 |
| W94 伺服器跳過 `setBodyPartsLastState`（[2dc](patches.md#2dc)） | 每位玩家與每隻動物每幀 postupdate 都把 17 個身體部位的包紮、咬傷、抓傷、割傷狀態抄一份「上一幀」；這份資料唯一的讀者在伺服器上第一行就返回，不存檔、不送封包。 | 伺服器上跳過這次抄寫（其他寫入點照原版）。預設 observe（照原版，分玩家／動物計數並抽樣量耗時）；`-Dmdc.bodyLastStateSkip=on` 跳過；`off` 完全原版。正式服 233 個與本機 466 個 Workshop 項目的 Lua 都沒有讀它（2026-11-02 grep）。 | 未回報 |
| W111 沒下雨時跳過集雨容器（[2ds](patches.md#2ds)） | 液體容器更新每幀把所有液體容器交給迴圈；沒下雨時原版只對快取失效或裝汽油的容器做事，其餘只是逐件讀過一遍。服主提供的正式服數字是乾燥幀這個迴圈約 2.5 ms。 | 掛在改變容器內容的 7 個方法、bucket 新成員事件與 `GameEntity.addComponent`，記下快取失效或含汽油的容器；沒下雨時只把這些依原陣列順序交給原版迴圈（迴圈中回呼改到原版當幀還會輪到的容器時，這一輪剩下的改跑原陣列），下雨、背景執行緒改容器時整輪照原版，超過一半時接下來 64 輪照原版。每 64 個一般乾燥輪全掃稽核一次，on 遇到漏記就本次啟動回原版。預設 observe（照原版，只維護集合、稽核並量耗時與比例）；`-Dmdc.fluidDrySkip=on` 跳過；`off` 完全原版。雙胞胎差分（隨機操作高低兩種常駐、同幀回呼連鎖與五組定點連鎖、真 `Engine`）逐位相同。 | 未回報 |

## 網路：頻寬與重送迴圈

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| W13／W14 動物同步範圍與冷卻（[2aa](patches.md#2aa)、[2ab](patches.md#2ab)） | 動物 relevancy 半徑是 client 保證載入半寬的 10/8，請求又沒有冷卻與範圍檢查；client 不停要求放不進世界的動物完整快照：佔出向流量 38–40%，其中 87% 是重送。 | 半徑對齊 client 已載入範圍；每條連線每隻動物在冷卻內只送一次完整快照；請求做範圍檢查。 | [#100915](https://theindiestone.com/forums/topic/100915/) |
| W36 `GameEntity` 廣播範圍（[2ay](patches.md#2ay)） | 運轉中的製作站（例如曬草架）每秒把整份 `CraftLogic` 狀態廣播給全服：佔出向 UDP 17.5%。 | 只送範圍內的連線，且只在畫面上的進度或狀態改變時送。 | [#103607](https://theindiestone.com/forums/topic/103607-42222-mp-dedicated-a-running-drying-rack-sends-its-full-craftlogic-state-to-every-connected-player-once-per-second-however-far-away-they-are/) |
| W26 雞舍同步收件人（[2an](patches.md#2an)） | 雞舍的自發同步送給全服每位玩家。 | 只送給已載入範圍涵蓋該雞舍的玩家。 | 未回報 |
| W31 魚群廣播（[2as](patches.md#2as)） | `transmitFishingData` 對每條連線重新序列化同一份內容。 | 同一批只序列化一次並重用。 | 未回報 |
| W46 `VehicleCollide` 重送授權（[2bi](patches.md#2bi)） | 伺服器在同一幀處理完撞車申請與歸還時，每連線快取沒有變化，就永遠不會糾正 client，client 每幀持續送歸還：每秒 239 包、2 小時 18 萬行警告。 | 收到歸還時把該連線的授權快取標為失效，下一輪同步必定送回真正的授權：每秒 9.8 包。 | [#103159](https://theindiestone.com/forums/topic/103159-b42222-dedicated-server-freezes-12-minutes-and-massive-multiplayer-packet-errors-reproduced-on-vanilla-without-mods/) |
| W110 門同步回送閘（[2dr](patches.md#2dr)） | 伺服器對內容和現況相同的門同步照樣重算並轉發；客戶端收到車庫門同步、改到別片的鎖就回送，舊值回送晚到時把伺服器翻回去再轉發，兩個客戶端互相觸發：正式服兩條連線各 202–310 包／秒、持續 5 分鐘。 | 只處理收包物件是 `IsoDoor` 的同步（`IsoThumpable` 門片與全由 `IsoThumpable` 組成的車庫門不在範圍）。預設 observe：只計數相同內容的包與「這扇門 × 這條連線」1 秒內的翻轉數，翻轉超過 8 次記一行玩家與門。enforce 時相同內容的包不處理、不轉發，翻轉超過限速的「這扇門 × 這條連線」隔離 3 秒丟包，隔離開始時伺服器主動同步現況一次，到期時期間丟過包就再補同步一次；追蹤表上限 256 筆。 | [#103675](https://theindiestone.com/forums/topic/103675/) |

## 多人同步正確性

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| W10 卡讀條（[2x](patches.md#2x)） | 封包參數反序列化成 null 時，Lua 動作建構子在 `processServer` 之前就丟例外；client 既收不到 Accept 也收不到 Reject，整條動作佇列卡死。 | 在建構子與參數解析外加保險絲，client 會收到正確的 Reject。（從錯的物件寫出 Reject 的 W10-A 已在 42.21.0 由官方修掉。） | [#100905](https://theindiestone.com/forums/topic/100905/) |
| W10-C 被打斷的動作（[2aj](patches.md#2aj)） | 新的請求會在伺服器上靜默停掉玩家已被接受的動作，卻不通知 client。 | 對被打斷的動作補送 Reject（enforce 模式）。（只派送玩家屬於發送連線的動作封包那一段已在 42.22.2 由官方做到並退役。） | 草稿 |
| W20 衣物同步（[2ah](patches.md#2ah)） | 數量不符時整個 `SyncVisuals` 封包被丟棄；visual 為 null 的穿戴物曾讓 `ItemDescription` 丟例外、整位玩家的衣物廣播停擺。 | 數量不符的觀測保留；tint 守衛 42.22.2 原版已補，退役。 | [#100911](https://theindiestone.com/forums/topic/100911/) |
| W59 地圖上看不到隊友（[2bw](patches.md#2bw)） | 客戶端只在遠端玩家的變更計數和伺服器不同時索取完整的地圖資料，拿到資料才畫這位玩家。兩邊的條目一開始都是 1（客戶端第一幀把新條目從 0 推到 1），索取和回覆又是不可靠封包，只要掉一包，兩邊計數就一直相等：這位隊友永遠不會出現在玩家的小地圖和世界地圖上。 | 伺服器改送「基準＋2×計數」（基準是每次開機隨機、至少 1024 的偶數），沒拿到資料的客戶端對不上，會每秒持續索取直到拿到；其餘流量與原版相同，只改伺服器。 | 未回報 |
| W64 車卡在地板下（[2ca](patches.md#2ca)） | 車的物理在駕駛的客戶端算，`VehiclePhysicsPacket.processServer` 照單全收客戶端回報的高度。客戶端物理把車推到地板下時（2026-10-14：低速倒車碰到停著的半掛卡車；2026-10-15：開車瞬移後翻覆掉到地板下 32 m），之後每個客戶端都拿到這個高度，重登也一樣。原版只有 `BaseVehicle.load` 把高度夾回地板，而且不會扶正翻覆的車。 | 車交回伺服器時（下車、換座、斷線、碰撞歸還），原點比有地板的那一格低 0.25 m 以上，就抬回生成時的停放高度，並對每個客戶端送完整更新。翻覆的車要低於地板一層以上才處理：先扶正（保留車頭方向）再抬回；只陷一點的照原版，留給玩家自己翻正。 | [#103671](https://theindiestone.com/forums/topic/103671/) |
| W66 畜牧區消失或重複（[2cb](patches.md#2cb)） | 任何玩家都能刪任何一塊畜牧區，連同相連的一起刪，伺服器不留紀錄。每條連線共用一個 `SyncZonePacket` 快取實例；動物吃草時的草地再生通知（`IsoGridSquare.removeGrass`）沒清掉畜牧區欄位，送出的是這位玩家上次的畜牧區新增、改名或刪除：別人刪掉的畜牧區會在他畫面上一直出現，其他客戶端則重播上一次收到的刪除。開服時暫時隨機 id 撞到已載入畜牧區的那一塊不進存檔清單，下次重啟就消失（664 塊時每次重啟約 2.2%）。 | 記錄每次畜牧區新增、改名、刪除，帶帳號、位置與刪除時連帶刪掉的整組；草地通知改送原版已用來更新區域時間戳的 `RegisterZone`；撞號漏掉的畜牧區補回存檔清單。不改誰能刪畜牧區。 | [#103631](https://theindiestone.com/forums/topic/103631-42222-mp-dedicated-a-deleted-animal-zone-comes-back-on-its-creators-screen-when-animals-graze-nearby/)、[#103629](https://theindiestone.com/forums/topic/103629-42222-mp-dedicated-loading-the-world-can-drop-an-animal-zone-from-the-save-at-random/) |
| W80 看不到的殭屍（[2co](patches.md#2co)） | 殭屍死後網路擁有者留在物件上，物件 5 秒後回收給下一隻殭屍時沒有清掉。新殭屍出生時擁有者是那位玩家，他的擁有清單裡卻沒有牠：伺服器再把牠指派給同一位玩家時什麼都不做，不送給任何客戶端，所有人都看不到，直到擁有權換人（伺服器印 `moveZombie: There are no zombies in nz.zombies.`）。原版實測生成時帶舊擁有者的 15 隻殭屍兩個客戶端都看不到。 | 物件進回收池時清掉擁有者，並從那位玩家的擁有清單拿掉，新殭屍照原版規則重新指派。抑噪 #5 那行改成計數，心跳帶出累計。 | [#103087](https://theindiestone.com/forums/topic/103087-42222-invisible-zombies-after-repeated-spawning-and-killing-with-horde-manager-mp/) |
| W88 PVE 死亡被公告成擊殺（[2cw](patches.md#2cw)） | 伺服器只要死者最後被玩家「攻擊」過，就把死亡寫進 pvp.txt 並在全服聊天公告 `Kill: "A" killed "B"`，不看 `PVP` 選項。這個攻擊者沒有時效，被車碰到時又是先記下駕駛或推車的人、之後才檢查 PVP：`PVP=false` 的伺服器上，被隊友的車擦過、之後才失溫或餓死的玩家，也會被公告成被隊友殺死。 | `PVP=false` 時玩家的死亡一律走原版的 non pvp 路徑：user.txt 記 `died … (non pvp)`，聊天公告 `<名> is dead.`。`PVP=true` 照原版。 | 未回報 |
| LootRespawn 固定容器（[2e](patches.md#2e)） | 沒有原版 TownZone 的自訂地圖上，原生固定容器永遠不刷新。 | 只對未搬動的原生固定容器放行的窄範圍 fallback。 | 設計問題 |
| 動物壓力調整（[2b](patches.md#2b)） | 玩法調整，不是 bug。 | 閒置壓力衰減 ×2、聲音壓力 ÷3、屠宰連鎖上限減半。 | — |

## 帳號與濫用

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| W23 每個 Steam ID 帳號上限（[2ak](patches.md#2ak)） | `MaxAccountsPerUser` 只在建立新帳號時檢查，既有帳號從不受限。 | 在登入時執行上限，保留最近使用的帳號。屬伺服器政策。 | 未回報 |
| W52 分割畫面與重生名稱（[2bp](patches.md#2bp)） | `ConnectCoopPacket` 採用封包裡的名稱，只擋空字串與在線同名。分割畫面玩家（原版介面）或重生的主玩家（改過的客戶端 Lua，不受 `AllowCoop` 影響）能換成離線玩家的名字，通過以名字認人的安全屋、陣營與 MOD 檢查，期間本人登不進來。 | 0 號一律用連線登入的帳號；1–3 號分割畫面玩家不能用任何已有帳號的名稱（在任何狀態改變前拒絕）。 | [#103683](https://theindiestone.com/forums/topic/103683/) |
| W67 安全屋內的畜牧區（[2cc](patches.md#2cc)） | 任何玩家都能刪任何一塊畜牧區，連同相連的一起刪，別人安全屋裡的也一樣。 | 要刪的整組壓到安全屋時，只接受那間的屋主、成員或管理員（`CanSetupSafehouses`）；其他人刪的話，伺服器保留這些畜牧區、補回刪除者的畫面並告訴他原因。伺服器政策。 | 未回報 |
| W76 建造請求的類別驗證（[2cl](patches.md#2cl)） | 建造請求的伺服器端驗證有缺口；細節不在此公開。 | 請求指名的建造類別必須是 `ISBuildingObject` 的子類（沿 metatable 鏈找，不寫死名單，原版與 MOD 的建造類別都能過），否則回 Reject 並記錄。 | 未回報 |
| W77 建造距離驗證（[2cl](patches.md#2cl)） | 同上。 | 建造位置與玩家每軸差超過 8 格或樓層差超過 1 時回 Reject 並記錄；有作弊建造權限的管理員不限。 | [#103685](https://theindiestone.com/forums/topic/103685/) |
| W79 物件外觀更新距離驗證（[2cn](patches.md#2cn)） | 物件外觀更新的伺服器端驗證有缺口；細節不在此公開。 | 送封包的連線上必須有玩家在該物件 20 格內，否則不改、不轉發並記錄；拆解、修理、開車撞圍籬照常。殭屍弄壞的圍籬 20 格內沒有玩家時，伺服器維持原圖（服主裁定）。 | [#103687](https://theindiestone.com/forums/topic/103687/) |
| W82 燈具設定同步驗證（[2cq](patches.md#2cq)） | 燈具設定同步的伺服器端驗證有缺口；細節不在此公開。 | 伺服器不採用客戶端不該改的燈具設定欄位：從客戶端只接受打掉燈泡與關燈，而且送封包的連線上要有玩家在燈的 50 格內；轉發給其他客戶端的是伺服器的值，被擋的封包會記錄。 | 未回報 |
| W96 步行瞬移觀測與踢人（[2de](patches.md#2de)） | 反作弊 `AntiCheatSpeed` 每秒取樣一次步行位置算速度，超過只依選項處理：設成只記 log（本服的設定）時，伺服器一秒後就接受瞬移後的位置；改成踢人時，它對瞬移後一秒內的每一包都累計，登入後的位置修正或網路延遲後的追趕也會被踢。 | 沿用原版同一次取樣，每次取樣最多一行 log（帳號、SteamID、速度、起訖座標、距登入／基準點／伺服器傳送／下車的秒數、封包間隔；跳到遠處又跳回原處時標出對應的那一行）。權限、踢人與 log 的帳號都看送出封包的連線；排除有傳送權限的角色、車上與下車那一次（原版車輛上限內）、被車撞，登入／重生／伺服器傳送後的寬限期（預設 60 秒）只豁免第一次跳動。預設 observe 只記 log；`-Dmdc.teleportWatch=kick` 對門檻（預設 150 格／秒）以上的取樣用原版反作弊的踢人流程。 | 未回報 |
| W97 Steam 模式也擋 IP 封鎖（[2df](patches.md#2df)） | 伺服器只在非 Steam 模式登入時查 `bannedip`。Steam 模式下 `/banip`、`/banuser … -ip`、管理面板寫進 `bannedip` 的位址都不會擋之後的登入：同一個 IP 換一個 Steam 帳號照樣進得來。 | Steam 模式下直連的連線登入時照原版同一句 SQL 查 `bannedip`，查到就照原版回「已封鎖」；Steam Relay 連線（位址是共用的轉送位址，原版也不讓封）與本機位址不查。 | [#103689](https://theindiestone.com/forums/topic/103689/) |
| W99 沒人開的車被搬動的觀測與授權申請檢查（[2dg](patches.md#2dg)） | 車輛物理授權的伺服器端驗證有缺口：沒坐在車上的人可能把車搬走；細節不在此公開。 | 沒有駕駛的車累計搬動 5 格以上時記一行（分段搬也算總距離）（車、起訖座標、帳號、SteamID、授權、那位玩家坐在哪、授權怎麼來的），搬動本身不擋；同一位駕駛拖著的車只計數。碰撞授權申請指名的玩家不屬於送出的連線時不交授權，歸還指名的玩家不是駕駛時改成不指名的歸還（車收回伺服器），兩種都記一行；其餘申請與歸還照原版處理。`-Dmdc.unseatedVehicleWatch=observe` 只記不擋。 | [#103691](https://theindiestone.com/forums/topic/103691/) |
| W102 物品資料同步驗證（[2dj](patches.md#2dj)） | 物品資料同步的伺服器端驗證有缺口；細節不在此公開。 | 物品 modData 裡只該由伺服器寫的鍵（清單可設定），伺服器維持自己的值，轉發給其他客戶端的也是伺服器的值；其他鍵與耐久、名稱、收藏等欄位照原版，不一致時記錄。 | [#103693](https://theindiestone.com/forums/topic/103693/) |
| W103 穿戴同步驗證（[2dk](patches.md#2dk)） | 穿戴同步的伺服器端驗證有缺口；細節不在此公開。 | 預設只記 log：客戶端列的穿戴物在伺服器那位玩家的背包裡找不到時記一行；顯示用物品（傷口與繃帶的模型、原版的化妝品）只累計。可選的 enforce 模式會在伺服器處理與轉發前把找不到的那幾項拿掉，顯示用物品照原版處理。 | 未回報 |
| W104 衣物換型種類驗證（[2dl](patches.md#2dl)） | 衣物換型（同一件衣物換一種穿法）的伺服器端驗證有缺口；細節不在此公開。 | 指定的種類是原物腳本列的換型種類時伺服器才換，把種類交到伺服器的兩條路都檢查；不是就拒絕換型、原物留著並記一行（物品交易那條路是原物放回背包、照原版穿上，同一個部位原本穿著的另一件可能被換下）。原版選單只會送清單裡的種類，正常遊玩不受影響。 | 未回報 |
| W29 動物同步驗證（[2aq](patches.md#2aq)） | client 送往伺服器的動物同步封包有驗證缺口；細節會私下回報 TIS，不在此公開。 | 在任何遊戲狀態改變前驗證並丟棄不合法封包。 | 將私下回報 |
| W19 車輛永久移除帳本（[2ag](patches.md#2ag)） | 好幾條 Lua 路徑都能永久刪除車輛，卻沒有任何稽核紀錄。 | 每次永久移除都記錄呼叫來源與認領狀態（純觀測）。 | 未回報 |

## log 噪音

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| log 噪音過濾（[1](patches.md#1)、[2v](patches.md#2v)、[2bf](patches.md#2bf)） | 已知警告洗版（例如原版物件的 `Invalid SpriteConfig object!`）；由 mod 觸發的 `Send Toxic Building` 佔全部 console 行數的 45.5%。42.22 的客戶端替非玩家角色多送 `Equip` 封包，伺服器每包印一行 `wrong player connection index`，35 人在線時佔 console 行數的 16.6%。 | 只攔完全相符的已知訊息，反作弊與未知警告照常輸出；封包完全不動。`wrong player connection index` 不印、改計數，由心跳帶出累計。 | [#100917](https://theindiestone.com/forums/topic/100917/)（42.21.0 已部分修掉）；`wrong player connection index`：草稿 |

## 觀測

不改任何行為的觀測探針：主迴圈看門狗（[2ac](patches.md#2ac)）、動物離線補算量測（[2au](patches.md#2au)）、動物死亡帳本（[2bb](patches.md#2bb)）、動物 ID 解析失敗紀錄（[2bo](patches.md#2bo)）、聲音封包慢呼叫觀測（[2at](patches.md#2at)）、SyncIsoObject 洪流觀測（[2bv](patches.md#2bv)；原版 `Packets limit has exceeded` 警告不記連線，這支記下洪流背後的玩家與物件）與動物遺失觀測（[2bx](patches.md#2bx)；放下動物時移走了別隻、長大的動物因附近有同 ID 的複製體被刪，都會記一行；chunk 卸載存檔還在寫就被重新載入那一路 42.22.2 原版已修、退役）與動物、液體容器探針（[2dd](patches.md#2dd)；虛擬動物的規模與每幀耗時、液體容器更新的實體數與會集雨的比例、沒人收得到而且閒置的動物比例，給兩個要服主裁定的降頻選項用）。它們在 console
寫限流的心跳行，上面多數問題都是靠它們找到的。

## 客戶端修補（發布包）

| 修補 | 原版哪裡出錯 | 修補做什麼 | TIS |
|---|---|---|---|
| 貼圖管線門檻與洩漏修復（[2j](patches.md#2j)） | 已解碼、尚未上傳的貼圖緩衝累積到 50 MB 時，貼圖載入執行緒會永久睡眠；洩漏（APNG 影格、64 MB 備用緩衝）把地板墊過門檻：玩家、殭屍、車輛只剩影子和名牌。 | 修掉洩漏；標準版另把等待門檻放寬到 4 GiB。隱形問題不再復發。 | [#100919](https://theindiestone.com/forums/topic/100919/) |
| chunk 串流紀錄（[2o](patches.md#2o)） | 黑邊發生時 client 端沒有任何證據。 | 記錄串流狀態與停滯；不改行為。 | — |
| W54 車輛靜止姿勢跳過（[2br](patches.md#2br)） | 每台已載入的車每幀對每個蒙皮零件模型無條件 `AnimationPlayer.Update`，不分遠近、停著或看不看得到；窗與裝甲共用門的 player，同一副骨架一幀算 2–3 次。門窗會動的模組車（KI5、rSemiTruck）每台每幀 22–47 µs，原版車 3–5 µs。 | 沒有 track 在播放、姿勢輸入與上一次完整計算相同時跳過 Update，renderer 沿用上一次的矩陣；每 256 次跳過抽查一次完整重算，不一致就本次回原版。合成測試中每幀姿勢與原版逐位相同。 | 未回報 |
| W55 `isBoneReparented` 快速路徑（[2bs](patches.md#2bs)） | 骨架更新每根骨頭呼叫一次 `isBoneReparented`，每次都從池配置一個 lambda 再掃清單；車輛、殭屍與多數角色的清單是空的。 | 清單為空直接回 false，否則照原版；結果逐位相同，所有角色與車都受惠。 | 未回報 |
| W57 自建房 chunk 載入斷線（[2bu](patches.md#2bu)） | 42.21.0：chunk 的格子在 World Streamer 執行緒就綁好房間。主執行緒接手前，client 若重建這一帶的自建建築（同一個或相鄰 cell 有人蓋或拆東西），舊的 `IsoRoom` 被清空（`def = null`），`updateSquares` 又跳過排隊中的 chunk；接著 `IsoLightSwitch.chunkLoaded` 丟例外，client 被斷線送回主選單。 | chunk 有格子指向被清空的房間時，先對這個 chunk 補跑遊戲自己的 `updateSquares` 步驟（原版漏掉的重綁），否則照原版。 | [#102213](https://theindiestone.com/forums/topic/102213/) |
| W61 開車被夾回過期 chunk 的瞬移（[2by](patches.md#2by)） | 42.21.0：客戶端把行駛中的車周圍的 chunk 一起卸載（整張 chunk map 重建）時，車仍指著舊的 chunk 物件。這個物件被回收、排入別處的載入後，`BaseVehicle.update` 把車夾回它，條件只看 `refs` 非空，車被丟到那一塊的角落，幾十到幾百格外。 | 那個 chunk 已載入、車在它的清單裡、相鄰時照原版；否則夾進相鄰最近的已載入 chunk；相鄰都沒載入就留在原地（原版已經停掉它的物理）等那一塊載入。 | 未回報 |
| W62 車被留在已卸載 chunk 上就不再更新（[2bz](patches.md#2bz)） | 42.21.0：車上有本機乘客時，chunk 卸載的 `removeFromWorld` 移不掉這台車，車仍掛在那塊 chunk 上；之後 `BaseVehicle.update` 每幀再呼叫一次 `removeFromWorld` 就 return，車不再回報位置、引擎聲消失、乘客不擺位。 | 只在這個情況讓 `update` 改走原版「chunk 已回收」的分支（請求車輛更新後照常往下跑），車照常更新，等車底下的 chunk 載入後就換過去。 | 未回報 |
| W63 駕駛被拉回伺服器的舊位置（[2bz](patches.md#2bz)） | 42.21.0：伺服器位置的格子在 client 沒載入時，`VehiclePacket.doRemove` 把坐在車上的本機玩家移到那個位置；就算這台車由本機模擬、伺服器的位置只是本機送出去的舊值也一樣。 | 本機模擬的車（Local／LocalCollide）不移動駕駛，其餘照原版。 | 未回報 |
| W65 本機模擬的車掉到地板下（[2ca](patches.md#2ca)） | `BaseVehicle.update` 用物理高度推算樓層，卻不把掉到地板下的車放回地面；坐在車上時鏡頭高度取車的物理高度，整個畫面全黑，下車後車也陷在地下。 | 本機模擬的車（Local／LocalCollide）原點比有地板的那一格低 0.25 m 以上時，用原版 `setWorldTransform` 放回生成時的停放高度，再照原版 `updateTransform`。翻覆的車要低於地板一層以上才處理，先扶正（保留車頭方向，0.2.8 起）。 | 未回報 |
| W68 房間表被兩條執行緒同時寫（[2cd](patches.md#2cd)） | 42.21.0（42.20.4 也有）：World Streamer 執行緒載入 chunk 時，經 `IsoMetaGrid.getRoomByID` 往 `IsoMetaCell.isoRooms`、`isoBuildings`（一般 `HashMap`）補房間。附近有人蓋或拆東西時，主執行緒重建自建建築，在 `recalculateBuildingAndRoomIDs` 複製、清空、重填同樣兩張表。兩邊沒有任何同步：複製出來的清單有 `null`（`NPE: "isoRoom" is null`）或多一筆（`ArrayIndexOutOfBoundsException`），client 被斷線送回主選單。 | 用同一把公平鎖包住 jar 內每一個 `getRoomByID` 呼叫與重建，兩邊不再同時碰這兩張表；原版方法照常執行。 | [#101035](https://theindiestone.com/forums/topic/101035/) |
| W84 鄰居 chunk 的血跡逐筆掃描（[2cs](patches.md#2cs)） | 每重畫一個 chunk 的一層，`FBORenderCell.renderOneLevel` 先畫自己的血跡，再對 8 個鄰居各呼叫一次 `renderOneLevel_Blood`：鄰居整份 `floorBloodSplats`（最多 1000 筆）與 `floorBloodSplatsFade` 逐筆掃過，只留下離交界 1 格內的。屍潮後每個 chunk 都有上千筆；正式服約 48 人、屍潮打完後，不開 `-debug` 的 client 這個方法佔主執行緒 4.6–9.4%。 | 兩份清單換成同一實作、只多記結構變動並帶「靠哪一邊」的索引；鄰居呼叫只走那一邊的候選，原版的判斷照樣逐筆再做，留下的血跡、順序、顏色與淡出都與原版相同。每 256 次抽 1 次照原版整份掃描比對，不一致就本次停用。 | 未回報 |
| W100 沒有模型的武器類物品每次重畫都丟例外（[2dh](patches.md#2dh)） | `ItemModelRenderer.itemHasModel` 對武器直接查 `getModelScript(item.getStaticModel())`，不檢查名稱。沒有 `WorldStaticModel`、`StaticModel`、`WeaponSprite` 的武器類物品（原版留下的開發用物品 `Base.FISH_DEV_ITEM`）名稱是 null，`ScriptBucketCollection.getScript` 丟 `NullPointerException`。地上只要有一件，視野內有它的每位玩家每次重畫都丟一次，錯誤數字一直跳（玩家 log 83 秒 401 筆）。 | 名稱是 null 時當成「沒有模型」，照原版對其他沒有模型的物品的做法改畫圖示；其餘照原版。 | [#103597](https://theindiestone.com/forums/topic/103597-42222-sp-basefish_dev_item-has-no-model-on-the-floor-or-in-the-hand-it-throws-a-nullpointerexception-every-frame/) |
| W101 沒有模型的武器類物品拿在手上每幀丟例外（[2di](patches.md#2di)） | `ModelManager.addEquippedModelInstance` 把武器的 `getStaticModel()` 不經檢查交給 `addStatic`；和 W100 同一種物品名稱是 null，`ScriptManager.getItemName` 丟例外。`GameWindow.frameStep` 接住，那一幀後面的更新沒有執行，下一幀再來一次（原版實測 8 秒 1959 筆）。 | 沒有模型名稱的武器改走原版的非武器分支：手上不掛模型，和其他沒有模型的物品相同；其餘照原版。 | [#103597](https://theindiestone.com/forums/topic/103597-42222-sp-basefish_dev_item-has-no-model-on-the-floor-or-in-the-hand-it-throws-a-nullpointerexception-every-frame/) |
| W108 引擎沒熄火就下車走遠，回來後車門打不開（[2dp](patches.md#2dp)） | 單機：引擎發動中（推測警報響或警笛開著也一樣）下車走遠，車改由 meta 模擬；走回來時遊戲新建一台車，先照它自己的零件建好門與引擎蓋的模型，`VirtualVehicle.removeFromMeta` 才用 `adoptParts` 換上 meta 期間的零件。模型仍綁著被換掉的舊零件：車門、引擎蓋的位置跑掉，而且打不開。 | 收養後把每個零件模型改綁到車上現在同一個 id 的零件，模型不增減、不重建；其餘照原版。多人遊戲不會走到這條路。 | [#99519](https://theindiestone.com/forums/topic/99519/) |

## Native 防護（Linux dedicated server）

| 防護 | 原版哪裡出錯 | 防護做什麼 | TIS |
|---|---|---|---|
| pfguard（[設計文件](pathfind-aligned-block-guard-design-v1.md)） | `libPZPathFind64.so`：`VehicleRect` 池的槽位被寫壞，在 `PolygonalMap2::createVehicleClusters` SIGSEGV；`VehicleCluster::merge` 從不歸還被合併的 cluster（每秒約洩漏 40 塊）。 | 用 `LD_PRELOAD` 在該配置器家族周圍加 guard page（第一次錯誤寫入就當場 fault），並把被合併的 cluster 還回池。啟動時核對函式庫雜湊，不符即停用。 | 崩潰：[#100921](https://theindiestone.com/forums/topic/100921/)；洩漏：草稿 |
| steamfix | Valve 的 `steamclient.so` PseudoTCP：部分 ACK 只縮短傳送片段、卻沒推進起始序號，重傳時越界讀取。 | 選用：以 `LD_AUDIT` 在已載入的函式庫中修正那一個區塊（磁碟上的檔案不變），只對確切的 Steam build 生效。 | Valve 函式庫 |
| 啟動閘（[run-with-pfguard.sh](../native-observer/deploy/run-with-pfguard.sh)） | 遊戲自動更新後，舊修補不能套在新 jar 上：42.21 以前殘留的 loose class 讓伺服器起不來或靜默混跑；42.22 起混進簽章 package 的 loose class 直接讓 JVM 丟 `SecurityException`。 | 每次開服：殘留的 loose class 不同源就移到一旁；再驗 agent jar 與遊戲 jar 的 SHA，都對才以 `-javaagent` 帶進遊戲，不符就以原版啟動。 | — |

## 官方未修的已知問題

已查出原因、但我們沒有修補的原版問題。回報放在 [docs/report/](report/)，送出前都是草稿。

| 問題 | 原版哪裡出錯 | 玩家可以怎麼做 | TIS |
|---|---|---|---|
| 駕駛中的車被留在已卸載的 chunk 上（[回報](report/2026-10-01-vehicle-orphaned-chunk-river-warp-tis.md)） | client 卸載 chunk 時，車上有本機玩家的車移不掉，也沒有被移到已載入的 chunk。這台車之後不再回報位置、也不更新聲音（引擎聲「消失」）。等伺服器記的舊位置落到 client 的載入範圍外，一則車輛更新就會把駕駛拉回那個舊位置，車可能因此掉進水裡：下不了車，畫面一直全黑。 | 客戶端修補包（0.2.7，W61–W63）讓這種車照常更新，兩種瞬移都不再發生。沒裝時：開車時引擎聲突然消失或車子自己煞停，就沿原路倒退，等引擎聲回來再開。已經卡在水裡就重登幾次（每次重登車都往岸邊移幾格），或請管理員移位。 | 草稿 |
| 有雞舍的 chunk 卸載時被斷線踢回主選單（[回報](report/2026-10-03-hutch-removefromworld-npe-tis.md)） | 42.21.0：`IsoHutch.removeFromWorld` 對 `animalInside` 的每個值呼叫 `removeFromUpdateLists()`，但 client 自己的動物同步會把 `null` 寫進這個 map（例如母雞進巢箱下蛋時）。client 卸載那個 chunk 時（走開、開車離開或傳送），NPE 一路拋到 `IngameState.updateInternal` 的 catch，client 被斷線送回主選單。已在本機伺服器實機重現。 | 重登就能回到遊戲。我們的 Lua 修復 MOD 會在 client 清掉這些空格（[MinidoracatFixesFor42](https://github.com/Minidoracat/MinidoracatFixesFor42) 的 `MDFX_HutchNullSlotGuard`，Workshop 42.21.0-0.13.0 起）。 | 草稿 |

## 官方已修

因官方修掉底層問題而退役的修補：

| 退役的修補 | 官方修正版本 | 我們的回報 |
|---|---|---|
| popman 共享 buffer 競態（[2h](patches.md#2h)） | 42.20.2（`readByteBuffer`） | — |
| `IsoCell` 清單成員 sidecar（[2m](patches.md#2m)） | 42.20.2（高人數 chunk 卸載修正） | — |
| `VehicleManager` 512 → 256 連線槽（[2k](patches.md#2k)） | 42.20.2 | — |
| `WorldStreamer` 8 秒請求逾時活鎖（[2p](patches.md#2p)） | 42.20.3（`ChunkNotReady`） | — |
| 玻璃移除無限迴圈（[2l](patches.md#2l)） | 42.21.0 | [#100899](https://theindiestone.com/forums/topic/100899/) |
| `faceThisObject` null 解參考（W22，[2ai](patches.md#2ai)） | 42.21.0 | [#100909](https://theindiestone.com/forums/topic/100909/) |
| 讀條 Reject 從錯的物件寫出（W10-A，[2x](patches.md#2x)） | 42.21.0 | [#100905](https://theindiestone.com/forums/topic/100905/) |
| chunk 存檔管線共用 `CRC32`（W9，[2u](patches.md#2u)） | 42.21.0 | [#100901](https://theindiestone.com/forums/topic/100901/) |
| `IsoThumpable not found` console 洗版（[1](patches.md#1)） | 42.21.0 | [#100917](https://theindiestone.com/forums/topic/100917/) |
| Java 格式字串裡的 `%ld`（W24，[2al](patches.md#2al)） | 42.21.0 | — |
| `RequestData` ACK 迴圈邊界（W27，[2ao](patches.md#2ao)） | 42.21.0 | — |
| PopMan 缺格生成與背景存檔互斥（W28，[2ap](patches.md#2ap)） | 42.21.0 | — |
| `AnimationSet`／`ActionStateContainer` log 噪音（[1](patches.md#1)） | 42.20／42.21.0 | — |
| 容器互裝成環的無限遞迴（W5，[2q](patches.md#2q)） | 42.22.2（有上限的迴圈、`AddItem` 拒絕成環） | [#100891](https://theindiestone.com/forums/topic/100891/) |
| 共用 `tempVector2_2` 讓 chunk 載入失敗被抹除（W7，[2s](patches.md#2s)） | 42.22.2（每次 `new Vector2()`） | [#100895](https://theindiestone.com/forums/topic/100895/) |
| 車輛 DB 從陳舊 `vehicle.chunk` 取 chunk 索引（W12，[2z](patches.md#2z)） | 42.22.2（由座標計算，開檔時修正既有資料） | [#100913](https://theindiestone.com/forums/topic/100913/) |
| 雞舍載入時丟掉動物（W17，[2ae](patches.md#2ae)） | 42.22.2（位置被佔時改找空位） | [#100907](https://theindiestone.com/forums/topic/100907/) |
| 衣物 tint 讀到 null visual（W20 tint 守衛，[2ah](patches.md#2ah)） | 42.22.2 | [#100911](https://theindiestone.com/forums/topic/100911/) |
| timed action 執行者驗證（W78，[2cm](patches.md#2cm)）與動作封包的玩家歸屬（[2aj](patches.md#2aj)） | 42.22.2 | — |
| chunk 卸載存檔還在寫就被重新載入（W60 之二，[2bx](patches.md#2bx)） | 42.22.2 | — |
| `PacketsCache` log 噪音（[1](patches.md#1)） | 42.22.2（只在開發模式印） | — |
| 自建房間 XL 樹例外（[2bl](patches.md#2bl)） | 42.22.2 | [#101887](https://theindiestone.com/forums/topic/101887/) |
