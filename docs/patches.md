# 優化項目與原理詳解（42.23.0）

> 本文檔是給維運者看的完整說明：每一項優化「為什麼做、動了什麼、為什麼安全、怎麼驗證」。bytecode 層的逐項原始證據（javap 反組譯摘錄）在 [specs/](specs/) JSON。

<a id="0"></a>
## 0. 總機制：為什麼「裝了就生效」

42.22 起 `projectzomboid.jar` 是簽章 jar（`META-INF/PROJECTZ.SF`／`.EC`，每個 entry 有 SHA-256）。JVM 對同一個 class loader 裡同一個 package 的 class 比對簽章者：沒有簽章者的 loose class 和 jar 內的 class 混在同一個 package，就丟 `SecurityException`（`ClassLoader.checkCerts`）。所以 42.21 以前「把改過的 `.class` 按原路徑放進 `serverfiles/java/`、classpath `java/.` 排在 jar 前面」的做法已經不能用。

現在伺服器修補整包是一個 **Java agent jar**（`mdc-javapatch-agent.jar`，`install.sh` 裝到 `serverfiles/mdc-javapatch/`）。開服時啟動閘（`run-with-pfguard.sh`）先驗 agent jar 與遊戲 jar 的 SHA-256，都對才用 `JAVA_TOOL_OPTIONS=-javaagent:…` 把它帶進遊戲 JVM；agent（`zombie.mdc.MdcAgent`）在官方 jar 的 class 載入時，把 bytes 換成建置期手術好的版本。官方 jar 與它的簽章不動，換上的 class 保留官方的 ProtectionDomain。要讀 package-private 成員、放在原版 package 的 helper，以同 package 的原版 class 為錨、用 `MethodHandles.Lookup.defineClass` 定義（同一個 ProtectionDomain）；其餘 helper 在我們自己的 package（例如 `zombie.mdc`），直接從 agent jar 載入。

- **全有或全無**：遊戲 jar 的 SHA-256 等於建置基準、payload 每一項的 SHA 都對、要換的 class 一個都還沒被載入（排在前面的另一個 `-javaagent` 可能先碰它）、classpath 的資料夾裡沒有會蓋掉修補的 loose class（與要換或要定義的 class 同名的檔，或 `zombie/mdc/` 底下任何 `.class`：舊版 loose-class 安裝的殘留），agent 才換；任何一步不符就一個 class 都不換（原版遊戲），也不擋開服（console `[mdc-agent] DISARMED`，原因在同一行）。遊戲更新換了 jar，agent 自己就不啟用，不會再有「新 jar＋舊修補」混跑。定義原版 package 的 helper 失敗時（jar 已逐位元比對過、建置期跑過同一段，實際上不會發生），agent 用 `retransformClasses` 把已經換上的 class 還原成原版，並逐個核對 JVM 交回的原始 bytes 是建置基準，然後照 `DISARMED` 以原版繼續；連還原都不完整才結束 JVM（exit 78），不帶著半套修補開服。能還原是因為手術不改 class 的形狀（修飾字、父型別、介面、欄位、方法的名稱與簽章），`AgentJarBuilder` 打包時逐 class 檢查。啟用之後才載入的 class 若 bytes 不是建置基準（例如別的 agent 先改過），那一個不換並印 `[mdc-agent] NOT APPLIED`：修補不完整，要先排除原因再重啟。
- **同一個 agent 給兩次**：同一個 agent 在啟動參數裡出現兩次時（例如 client 的 `ProjectZomboid64.json` 一條、Steam 啟動選項又一條），只有第一條算數：之後的 premain 印 `[mdc-agent] IGNORED` 就返回（client 包 0.3.10 起；server 包從下次建置起）。之前 client 的第二次會在定義 helper 時撞重複定義、把狀態改成 `DISARMED`，但第一次註冊的 transformer 還在、修補照常生效，client 主選單因此誤顯示 `CHECK FAILED`。
- **和別的 Java agent 並存**：和別的 agent 修改同一個 class 的組合不支援；下面只說明各種情況下看得到什麼。JVM 分的是 transformer，有 retransformation incapable 的（Java agent 以 `addTransformer` 不帶 `canRetransform` 註冊的，或沒有取得 `can_retransform_classes` 的 native agent）和 capable 的；本 agent 的是 capable（還原要用）。JVM 對每個 class 先跑所有 incapable 的 transformer（不論它的 agent 排在哪裡）：它們改過的 class 到本 agent 手上已不是建置基準，那一個不換（`NOT APPLIED`）。capable 的 transformer 照所屬 agent 建立的先後跑，一般就是啟動參數裡 agent 選項的順序（Java 與 native 都一樣；環境變數 `JAVA_TOOL_OPTIONS` 裡的排在啟動參數前面）：排在本 agent 之前的若改了 bytes，同樣 `NOT APPLIED`；排在之後的是在修補版上再改，本 agent 看不到、不會印任何訊息（建置期由排在後面的第二個 agent 在 retransform 時實測：它拿到的是修補版）。所以沒有 `NOT APPLIED` 不代表沒有別的 agent 動過這些 class。別的 agent 之後 retransform 已換上的 class 時，交到本 agent 手上的仍是原始 bytes 就照樣給同一份修補；交來的不是原始 bytes（排在前面的 transformer 改了，或有人 `redefineClasses` 成別的內容）就不蓋回去，記 `NOT APPLIED`。本 agent 排在最前面時 premain 也最先跑，別的 agent 來不及在檢查之前載入要換的 class。反過來，本 agent 的 premain 載入的遊戲 class 對排在後面的 agent 而言也是「已被載入」：client 包（0.3.8 起）的 Lookup 錨點只挑葉 class（父型別與介面都不是遊戲 class，找不到就建置失敗），premain 只載入錨點、helper 與 helper 的直接父型別；0.3.7 的錨點 `AttackVehicleState` 連帶載入 `zombie.ai.State`，PZ_Optimization 的 agent 看到它要換的 `State` 已載入就整個以原版執行。建置期 `AgentLoadCheck` 帶 `-Dmdc.check.preload` 與排在後面的 `PreloadAgent` 實測 premain 之後已載入的遊戲 class。server 包維持舊的錨點規則（三個 package 沒有葉 class，而且 `build.ps1` 的 restored 檢查依賴定義 helper 時先換上父型別）。正式服沒有別的 agent；這一條主要給玩家端的修補包。
- **官方完整性檢查照常運作**：42.22 的 `IntegrityReport` 把 `agents=1` 附在版本字串（console、`statistics`、Prometheus `pz_info`），jar 判原版。我們不改 jar、不改 `IntegrityReport`、也不藏 agent；建置期 `AgentLoadCheck` 釘住這兩個結果。
- **移除**：`uninstall.sh` 把 `serverfiles/mdc-javapatch/` 整個搬到 `patch-disabled-*`，下次開服就是原版；不用重寫 JVM 設定。執行中的 JVM 不受影響：agent jar 在開服時就開著，搬走後照常可讀，沒有 loose class 時代「刪檔後冷路徑 `NoClassDefFoundError`」的問題。kill switch：`-Dmdc.agent=off`。
- **伺服器選單與一步更新**：`manage-server.sh` 是給服主的選單（安裝或更新、停用、狀態、語言，12 種語言），它呼叫的就是同一份 `install.sh`／`uninstall.sh`，只用 `MDC_RESULT_FILE` 拿回結果代號再翻成所選語言。已經裝了另一版時，選單用 `MDC_UPDATE=1` 跑 `install.sh`：新包先過同樣三道閘、複製到暫存目錄，才把舊包搬到 `patch-disabled-<時間>-update`、新包換上；換不上就把舊包搬回原位，連搬回都失敗才印出兩個路徑請服主手動搬。換包的那一瞬間正好開服，那次會以原版啟動。不設 `MDC_UPDATE` 時 `install.sh` 的行為和輸出與以前逐位元組相同（`deploy/install-gate-test.sh` 的 I 段釘住）。

修改不是重編譯反編譯原始碼（那條路充滿反編譯器假象），而是**bytecode 手術**：用 ASM 讀 jar 內的原版 class，只做兩種「堆疊形狀不變、指令長度通常也不變」的修改，原 class 的 StackMapFrames／max stack 原樣保留，JVM 驗證器看到的結構與原版同構：

1. **log 呼叫改道（redirect）**：把 `INVOKEVIRTUAL DebugType.warn(...)` 這類指令原地換成 `INVOKESTATIC zombie/mdc/LogFilter.warnFmt(...)`（receiver 變第一參數，淨堆疊效果相同）。過濾邏輯在 `LogFilter.java`——普通 Java 類、javac 對遊戲 jar
   編譯、隨 patch 一起出貨。**只攔已知噪音（完整字面值 equals／前綴 startsWith），其餘一律轉發原始呼叫——寧漏不誤**。字串串接（`INVOKEDYNAMIC`）也能這樣改道（W128 起）：描述子相同，堆疊與 frames 一樣不變，指令由 5 bytes 變 3 bytes。
2. **方法內常數替換（const-change）**：只在指定方法內把某個 `LDC`/`BIPUSH` 常數換值（新常數進新的常數池條目，其他方法共用的原條目不動）。

### 防呆體系（每一層都實測過）

| 防線 | 擋什麼 |
|---|---|
| 逐方法命中數守門 | PZ 更新後呼叫點增減／方法改名→建置直接失敗，不會產出錯位 patch |
| LoadCheck 連結驗證＋helper 簽名斷言 | 改道目標方法缺失／簽名不符 |
| CheckClassAdapter JVMS 資料流驗證 | 任何堆疊／frame 層面的錯誤（JVM verifier 等級，離線先跑） |
| install.sh 三道閘 | 產物損壞（agent jar SHA）、遊戲已更新（jar SHA 與建置基準不同即拒裝）、重複安裝與殘留 loose class |
| 啟動閘＋agent | 開服時再驗一次兩個 SHA，不符就以原版開服；agent 自己也比對 jar SHA、檢查要換的 class 還沒被載入、classpath 資料夾沒有蓋掉修補的 loose class，全有或全無；helper 定義失敗就把已換上的 class 還原 |
| AgentLoadCheck | 官方簽章 jar＋`-javaagent` 下載入並驗證全部 class、簽章者不變、`IntegrityReport` 判原版；kill switch、jar 不同、別的 agent 先載入要換的 class、classpath 有 loose class（`zombie/mdc` 與手術 class 同名各一）、helper 定義失敗後還原（故障注入）六條路都真的跑過 |
| uninstall.sh | 安裝目錄整個原子搬走，一鍵回退 |
| `MDC_UPDATE=1` 一步更新 | 新包沒過閘或沒複製完就不動舊包；換不上自動搬回；中斷（Ctrl+C、斷線）時依實際檔案狀態搬回 |

---

<a id="1"></a>
## 1. 抑噪類（現役 8 項：表列 #2–#5、#7、#8、#11＋§2bf 的 #10；#1、#9 已於 42.21.0 退役，#6 於 42.22.2 退役）——為什麼值得做

正式伺服器 78 張地圖＋多人環境下，console.txt 每分鐘被數十到數百行無意義警告刷屏：(a) 真正的錯誤被噪音淹沒（EchoCreek、OOM 事件的診斷都因此變難）；(b) log I/O 與檔案膨脹是實際開銷；(c) DebugLog 寫檔在高頻呼叫路徑上有同步成本。

| # | 位置 | 攔掉的訊息 | 觸發原因 | 保留了什麼 |
|---|---|---|---|---|
| 1 | ~~AnimationSet.GetState~~（**42.21.0 退役**） | `AnimState not found: X` | MOD 動畫集缺 state，引擎本就回傳空 fallback | 42.21 官方把這行從 `warn` 降級為 `trace`（server 預設門檻 Warning 不輸出），改道點消失 |
| 2 | SkinningBoneHierarchy.buildBoneHierarchy | `SkeletonBone not resolved for bone: X` | MOD 模型骨架非標準骨名，開機刷屏 | 骨架建構結果完全不變 |
| 3 | SpriteConfig.initObjectInfo | `Invalid SpriteConfig object!` **exact 白名單 37 名**（初版 MetalBigWireFence／WoodFloorLvl3／Wooden_Windows；42.20 加 DoubleWireGate／BrickWallLvl2／MetalSmallWireFence／BrickWindowFrameLvl2／Piano／WoodenWallLvl3；42.20.3 加 SandFloor／WoodenDarkWallLvl3／GravelFloor／Floor_SpringGrass／DoubleDoor／WoodenWindowFrameLvl3／WoodFloorLvl2／Wood_DoubleDoorDark／WoodDoorFrameLvl3／Fences_MetalFarmGate；42.20.4 加 Commercial_FullGlassBlackWall／Commercial_GridGlassBlackWall／Commercial_HalfGlassRedWall／Commercial_FullGlassRedWall／Commercial_HalfGlassBlackWall／Commercial_GridGlassRedWall／MetalFloorLvl1／Wood_Crate_Lvl2／Floor_SummerGrass／WoodFloorLvl1／WoodenDarkDoorFrameLvl3／Composter／BrickFloorLvl1／Floor_SummerGrassCorner／ComposterShoddy／DoubleFenceGate／WoodenDarkWindowFrameLvl3／Floor_Concrete，見 §2bf；完整訊息 equals；入列門檻 ≥4 筆/h 見 AGENTS.md 手術鐵則，名單行為由 LogFilterNoiseTest 鎖） | 特定物件載入必刷（42.20 六名為 5.5h 實測 1183 筆；42.20.3 十名為 26h 實測 23,517 筆＝當時最大殘留噪音源，17 個 ≤86 筆低量名依門檻刻意不收）。37 名的生效定義都來自建築 MOD 的 entity 覆寫（其中 22 名與 vanilla 同名、15 名為 MOD 專屬），名單的退役訊號跟著該 MOD 更新走，不跟 PZ 版本走（42.21.0 審計：觸發程式碼位元不變，無名稱可移除） | **其他名稱（含 null 與低量名）照常警告**；resetObjectInfo 清理照跑 |
| 4 | ItemPickInfo.GetPickInfo | 前綴 `ItemPickInfo -> cannot get ID for `（container/room/tile/zone 四變體） | MOD 地圖自訂容器/房間未註冊 ItemConfigurator，每次 loot roll 觸發且**不受 debug 閘控** | 4 條 debug 模式診斷訊息前綴不同、照常輸出；loot fallback 行為不變 |
| 5 | NetworkZombieManager.moveZombie | `moveZombie: There are no zombies in nz.zombies.`（完整字串 equals；**不印、改計數**，累計在 W80 心跳的 `nzMissing`） | 換擁有者時舊擁有者的清單裡沒有這隻殭屍。至少一部分是回收的殭屍物件帶著上一輪的擁有者（原版缺陷，[W80](#2co) 修掉）；其他來源沒查 | 擁有權轉移邏輯照舊 |
| 6 | ~~PacketsCache.\<init\>~~（**42.22.2 退役**） | 前綴 `No packet handler for type:` | vanilla 本就有多個 PacketType 走內建 switch 而非 handler class，**每個玩家連線必刷一長串** | 42.22.2 原版改成只在 `Core.IS_DEV` 才印（專用伺服器恆 false），改道點與 `OBJ_PREFIX` 一併刪除 |
| 7 | INetworkPacket.logInconsistentPacket | format 常數 `The packet %s is not consistent: %s`（equals） | 載具類封包 desync 常態訊息 | **`sync` 自我修復照跑（重要）**；反作弊 `The packet %s is not valid` 留在 `onServerPacket`，**完全不經我方程式碼** |
| 8 | GameServer.sendToxicBuilding | `Send Toxic Building at [ ... , ... Toxic: ... ]`（前綴 startsWith） | MOD PSR（Plysken Solar Revolution）週期呼叫 `IsoBuilding.setToxic` 導致建築隨機刷新毒氣狀態，MP 廣播給全部玩家 | **只攔 log，不動廣播封包**；client 端自會標記室內有 generator 的建築、不通知 server |
| 9 | ~~IsoObject.syncIsoObject~~（**42.21.0 退役**） | `ERROR: IsoThumpable not found on square x,y,z`（`System.out.println`，訊息 invokedynamic 組成 → 前綴 startsWith；2026-09-02） | B42 建造流程在 IsoThumpable 加進 square 前就呼叫 `setHealth` → server 端 `sync()` → `getObjectIndex()==-1` 必印一行；正式服 8/30–9/2 四天 11,567 行（≈120/h ≫ 門檻 4/h） | 42.21 官方把 `IsoThumpable.setHealth` 改為 `server && getObjectIndex() != -1` 才 sync，噪音源頭消失；剩下的 not-found 是低頻破損訊號，回歸原版照常印 |
| 11 | ConnectionPlayer.parse | format 常數 `wrong player connection index (%d)`（equals；**不印、改計數**，累計在 W80 心跳的 `badPlayerIdx`） | 42.22 的客戶端替非玩家角色送 `Equip` 封包（新增的 `IsoGameCharacter.tryPerformDropHeldItem` 不檢查是不是玩家，殭屍爬窗會走到），封包裡的玩家編號是上一包留下的、別的玩家的 onlineID，伺服器當成連線內索引（0–3）拒收。原版缺陷，[回報草稿](report/2026-11-10-equip-packet-stale-player-id-tis.md)。正式服 2026-11-10：42.21.0 的 14 個場次 0 行；42.22.2 原版 5 個場次 34,684 行，逐行核對的一場 1,430 行每行的下一行都是 `The packet Equip is not consistent`；35 人在線 88 分鐘 5,290 行（約 3,600/h ≫ 門檻 4/h，佔 console 16.6%，單一分鐘最多 662 行） | **封包照原版判定不一致、不派送**（緊接的 `return` 與 `Player.isConsistent` 不動）。代價：其他封包的索引不合時也只計數，不再逐行印 |

> **42.20 變更**：`ActionStateContainer.tryInsertChildState` 的抑噪已移除——TIS 自己把那兩個
> `DebugType.warn` 降級為 `trace`（全 class warn 8→6、trace 1→3），噪音源由官方修掉。第 7 項的 consistency log 也從 `PacketTypes$PacketType.onServerPacket` 搬到
> `INetworkPacket.logInconsistentPacket`（interface default method，訊息文字未變），改道目標隨之搬家；`PlayerHitZombiePacket` 的 override 只多一層前置過濾，最後仍呼叫 super，兩條路徑都涵蓋。

> **42.21.0 變更（2026-09-28）**：第 1 項 `AnimationSet.GetState` 被 TIS 降級為 `trace`（javap 42.21 offset 37
> `invokevirtual DebugType.trace`），第 9 項的噪音源被 `IsoThumpable.setHealth` 的 `getObjectIndex() != -1` 守衛從源頭消除（javap 42.21 setHealth offset 21–25），兩項退役；LogFilter 的 `FMT_EXACT` 第 1 筆與
> `PRINTLN_PREFIX`／`println`／`suppressesPrintln` 一併刪除。其餘 7 項（＋§2bf 的 #10）審計確認觸發程式碼與頻率前提仍成立。復活：`git checkout 8d2bee8 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/LogFilter.java`。

> **42.22.2 變更（2026-11-10）**：第 6 項退役——42.22.2 的 `PacketsCache.<init>` 把 `No packet handler for type:`（與新加的 `No packet validation for type:`）包進 `if (Core.IS_DEV)`，全 jar 沒有任何 `putstatic Core.IS_DEV`，專用伺服器恆為 false＝原版就不印（這個方法多出的第二個 `warn(Object)` 讓命中數 2 != 1）；改道與 `LogFilter.OBJ_PREFIX` 一併刪除，`LogFilterNoiseTest` 改成斷言舊前綴放行。其餘改道點核對：`ItemPickInfo.GetPickInfo` 9 個 `DebugLog.log`、`LootRespawn.respawnInChunk` 的 `getZone`／`getContainerCount`、`IsoChunk.removeFromWorld` 的車輛卸載 log 前後指令不變（三個方法的差異都只有 `IsoGridSquare.getObjects()` 回傳型別從 `PZArrayList` 改成 `List`）；`SkinningBoneHierarchy`、`SpriteConfig.initObjectInfo`、`INetworkPacket.logInconsistentPacket`、`NetworkZombieManager.moveZombie`、`GameServer.sendToxicBuilding` 逐指令相同。復活：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/LogFilter.java patcher/tests/log-filter`。

> **42.22.2 新增（2026-11-10）**：第 11 項。`ConnectionPlayer.parse` 是 42.22 新增的類別，伺服器分支在 `isInvalidIndex` 成立時印 `DebugType.Multiplayer.error("wrong player connection index (%d)", id)` 然後 return（javap offset 45–71，方法內唯一一個 `error(String, Object[])`）；改道到 `LogFilter.errorFmt`，format 等於這個常數時不印、計數加一，其他 format 原樣轉發。這行是 ERROR 等級，照「寧漏不誤」本來不該攔；攔它是因為量（上表）遠超入列門檻，而且第 7 項已經擋掉緊接的 `The packet Equip is not consistent`，留下的這行看不出是哪種封包。累計由 W80 心跳的 `badPlayerIdx` 帶出（[2co](#2co)），突然變多或官方修掉後歸零都看得到。沒有 kill switch；要恢復原文就拿掉 `PatchConfig` 的 `connPlayer` 那一段。驗證：SmokeCheck 釘原版 `parse` 恰一個這種 `error`、format 常數相符，手術後除了這個呼叫其餘指令與 frames 相同，`set` 不動；`PlayerIndexNoiseTest` 跑真的 `ConnectionPlayer.parse`：索引 12 的封包原版（jar 內那份，隔離 loader）印一行原文，手術後不印、計數加一，兩邊 `isConsistent` 都是 false；索引 0–3 不計；其他 format 照常印。退場：官方不再替非玩家角色送 `Equip`（心跳 `badPlayerIdx` 長期為 0）時撤掉。

代價（誠實揭露）：這些訊息從 log 消失。若日後要診斷「正是這些訊息描述的問題」，先 `uninstall.sh` 還原再觀察。每份 spec 的 `verification` 段都寫了正反向驗證法。

---

<a id="2"></a>
## 2. 行為類（1 項）——動了什麼、為什麼是安全的

<a id="2a"></a>
### 2a.（42.20 移除，重新分析後決定不恢復）殭屍超額回收加速 `10 → 6`

TIS 在 42.20 重寫了整個 class。重新分析結論：**這個手術在新模型下已與原始目標脫鉤，不恢復。**

| 面向 | 42.19 | 42.20 |
|---|---|---|
| 進入點 | `startCount()` ＋ 主 loop 逐隻呼叫 `incrementZombie(IsoZombie)` | 併成 `prepareZombiesForDeletion()`，自行迴圈（`MovingObjectUpdateScheduler.startFrame`，仍是每 frame 一次） |
| 掃描來源 | `IsoWorld cell.getObjectList()`——**全世界已載入殭屍** | 各連線的 `zombiesToSend` |
| 進入 `zombiesToSend` 的條件 | — | `getOwner() != null && getOwner() != connection` ＋ `connection.RelevantTo(...)`；母集合是 `zombiesReceived`（**client 回報的殭屍**） |
| 觸發門檻 | 全域殭屍總數 vs `zombiesCountBeforeDeletion` | **per-connection** `zombiesToSend.size()` vs 同一個設定值 |
| 每 frame 刪除量 | 無上限 | 每連線最多 `size - threshold`（`zombiesCountForDelete--`） |
| 視野保護 | 遍歷所有玩家 `GameServer.IDToPlayerMap` | 只遍歷 `connection.players[]`（該連線 ≤4 人） |
| 安全距離 | `(range-2)*10/2` | `(range-2)*10`（**半徑 ×2＝更不容易刪**） |

**為什麼不恢復**：`zombiesToSend` 只收「有主且主人不是本連線」的殭屍，**無主殭屍永遠不進這個列表**，因此 42.20 的 culling 完全碰不到它們。而遠離所有玩家、堆在世界各處的無主殭屍正是 78 張圖大世界的記憶體壓力來源，也是當初做這個手術的理由。在新模型下把取樣從 1/3 調到 1/2，只會加快刪除「有主、在某連線 relevant 區內、但歐氏距離超出保護半徑」的一小撮殭屍——保護半徑還放大了 2 倍、又多了 per-connection 額度上限。要處理殭屍堆積得換切入點，不是這個常數。

**常數語意本身沒變**（供將來參考）：`RandInterface.AdjustForFramerate` 伺服器端是
`(int)(chance * 0.33333334f)`——`10`→`(int)3.333`=3→`Rand.Next(3)==0`＝1/3；`6`→2→1/2；`5`→1→`Rand.Next(1)` 恆為 0＝**100% 全刪**。所以 6 仍會是最保守的一階加速，若日後決定恢復。

**附帶風險（原版行為，非我方引入）**：`canBeDeletedUnnoticed` 只檢查該連線的玩家，不檢查其他連線的玩家，理論上 B 玩家可能目擊 A 連線判定「無人看見」的殭屍消失。不加速就不會放大它。

> 證據等級：作用域與條件為反編譯語意判讀（`NetworkZombiePacker`、`UdpConnection.RelevantTo`），常數換算為 `AdjustForFramerate` default method ＋算術驗證。結論是不動 bytecode，故未做 javap 逐指令驗證。

<a id="2b"></a>
### 2b. 動物壓力模型三調（IsoAnimal）

**背景原理**：動物的 `stressLevel`（0-100）進出全走 `changeStress`（含基因放大與
clamp）。MP 的結構性問題是「**進水快、出水慢**」：多玩家的槍聲/喊叫密度高（每發
+radius/20，槍聲 radius 70-150 → 單發 +3.5~7.5）、例行屠宰對同圈全體 +Rand(10,30)，而唯一的自然衰減只有閒置時的 `-multiplier/5500`。結果動物長期滯留高壓區間：≥80 開始撞毀圍籬（thump，MP 最痛損失）、>40 誘導失敗率飆升。

| 手術 | 值 | 效果 |
|---|---|---|
| updateStress 閒置衰減除數 | `5500 → 2750` | 無壓力源時恢復速度 ×2（唯一自然出水管道） |
| respondToSound 聲音壓力係數 | `0.05f → 1/60f` | 單次聲音壓力 ÷3（尖峰主因） |
| killed 屠宰連鎖上限 | `Rand(10,30) → Rand(10,15)` | 平均 20→12.5，群體受驚語意保留 |

**為什麼安全**：全部是既有常數的幅度調整——無新路徑、無指令增刪；`changeStress`
的 [0,100] clamp、基因/缺陷放大、逃跑行為（動物照樣被嚇跑）、防虐待機制（被攻擊的高壓直寫路徑）全部不動。手術只改指定方法內的指令指向新常數池條目，其他方法實測原樣。伺服器權威、數值經同步覆蓋 client，**只裝伺服器即全域生效**。

> **42.20 座標變更（重要陷阱）**：TIS 把壓力算式從 `changeStress(sound.radius / 20.0F)`
> 改寫成 `changeStress(sound.radius * 0.05F)`（數學等價，但常數池條目從除數換成乘數），同時在 wild 分支新增 `fleeDistance = sound.radius * 3.0F + 20.0F`。結果是 `respondToSound` 內**仍剛好只有一個 `20.0f`**——舊的 `ConstChange(20.0f, 60.0f)`
> 會通過逐方法命中數守門（1 == 1），卻把野生動物逃跑距離改成 `radius*3+60`，壓力完全沒調。**命中數守門只數數量、不驗語境**；常數手術每次更新都要用 `javap` 確認前後指令（正確的壓力點在 offset 347 附近：`ldc 0.05f; fmul; invokevirtual changeStress:(F)V`）。

**刻意不做的**（分析過並否決）：PacketsCache 的封包速率常數（正路是 ini 的
`MaxPacketsPerSecond`）；動物 heldBy 安撫速率（已是主動手段）；culling 的安全距離（縮小會被玩家目擊消失）；早退 updateStress（會連衰減一起殺掉，反效果）。

---

<a id="2c"></a>
## 2c. 防崩潰頭部守衛（2 項，codex 對抗審查定案）

**原理**：MP 的 hit 封包用 CharacterID 延遲解析目標角色；stale／型別混淆的參照會讓
`getZombie()`（=tryCastTo，可回 null）或傳入的 `character` 為 null，而原版 setter 鏈無任何檢查
→ NPE。手術＝方法最前插入 4 條指令的 null 守衛（`aload; [invokevirtual]; ifnonnull L; return; L:[F_SAME]`），堆疊峰值 1、locals 不變、原 frames 照舊。

| 位置 | 守衛 | 順序關鍵 |
|---|---|---|
| hit/Zombie.process()V | `getZombie()==null → return` | **在 `super.process()` 之前**——否則 character-null 先在父類 NPE、type-confusion 會把殭屍狀態先寫進錯誤角色 |
| hit/Fall.process(IsoGameCharacter)V | `character==null → return` | 縱深防禦定位：封包 pipeline 後續仍會用 target，不宣稱端到端防崩 |

**驗證（build 第 6 步）**：行為 smoke＋負對照（原版必拋 NPE、修補版必須安靜返回——行為級證明
guard 位置正確）＋ASM 結構斷言（guard 在最前、super 恰一次、9 setter 未增減）。

**將來評估**（更根本的修復點，未做）：`Zombie.isConsistent()` 加 `getZombie()!=null`（現只驗 ID
存在不驗型別）；`hit/Player` 有對稱風險應一起審。

**2026-11-10 42.22.2 對版**：保留。`hit/Zombie.process` 與 42.21 只差一個旗標常數（`sipush 128`→`bipush 64`），開頭仍是 `super.process()` 後直接 `getZombie().setAttackOutcome`，`getZombie()` 仍是 `Type.tryCastTo`（可回 null）；呼叫端從 `PlayerHitZombiePacket.preProcess／postProcess` 改成 `processTarget`（42.22 把 WeaponHit 併入 `Hit`），SmokeCheck 的原版必拋 NPE 負對照與修補版安靜返回照樣成立。`Fall.process` 逐指令相同。

---

<a id="2d"></a>
## 2d. 安全屋 room/building 綁定修復

> **退役（2026-09-28）**：本刀 2026-07-29 起停用（觸發條件是自訂大地圖，正式服已只跑原版地圖），42.21 對版時把殘留的 `LogFilter.getBuilding`／`canBeSafehouse`／`findRoom` helper、LoadCheck 簽名檢查與 SmokeCheck 斷言一併刪除。42.21.0 沒有改動 `SafehouseClaimPacket` 與 room 綁定路徑（patch notes 的「Safehouse exploits
> remedied」在 Java 側找不到對應改動），原根因是否仍在無法從程式碼判定。復活：`git checkout 8d2bee8 -- patcher/game/zombie/mdc/LogFilter.java`，並重新驗證兩個座標。

**症狀**：B42.19 正式服擴充大型 `Map=` 後，玩家申請安全屋時大量出現
`SafehouseClaimPacket.isConsistent > building not found`。失敗座標的原始 lotheader 仍有合法
`RoomDef`／`BuildingDef`，但執行期 `IsoGridSquare.getBuilding()` 回傳 null。

**手術**只改 `SafehouseClaimPacket` 兩個呼叫點：

1. `isConsistent` 的 `IsoGridSquare.getBuilding()` 改道 helper。正常有 building 時直接回傳；只有 null
   才掃描目前 metacell 與相鄰八格的 authoritative `roomList`，依原版 `IsoMetaChunk.getRoomAt`
   規則（反向順序、user-defined 優先、排除 emptyoutside）找房間，呼叫 `setRoomID` 並重新確認 building。找不到或補回後仍為 null，就回復舊 roomId，讓原版照常拒絕。
2. `processServer` 的 `SafeHouse.canBeSafehouse` 改道 wrapper，先同樣修復 claim square 與玩家目前
   square，再呼叫原版方法。既有「已擁有安全屋、存活天數、住宅類型、屋內角色、範圍重疊、戰爭、權限與反作弊」檢查一項都沒有移除。

這個 patch **不直接建立安全屋、不修改 `map_meta.bin`、不接受沒有 RoomDef 的座標**。掃描是 O(n)，但只發生在原本會失敗的安全屋 claim，不是 frame 熱路徑。成功修復會記錄：`[MinidoracatJavaPatch] repaired safehouse room binding at x,y,z roomId=...`。

舊安全屋資料另由 `scripts/map_meta_safehouses.py` 解析與選擇性合併；工具強制輸出新檔、逐座標指定、拒絕 owner／範圍衝突，且讀取與輸出都必須通過 byte-for-byte round-trip 驗證，不會直接覆蓋正式存檔。

---

<a id="2e"></a>
## 2e. 原生固定容器週期刷新修復

**根因**：B42.19 的 `LootRespawn.respawnInChunk` 先用地面格的 Zone 擋整個 `(x,y)` 垂直欄位；只有精確名稱 `TownZone`、`TownZones`、`TrailerPark` 會進入掃描。正式服實測的 Yanghu 醫院只有
`Region`／`FarmLand`，該地圖 `objects.lua` 也沒有任何上述 Zone，因此原生藥櫃永遠不會進到刷新流程。另一類案例雖位於 `TownZone`，但玩家任何建造／搬家具都可能把整個 Zone 的
`haveConstruction` 永久標為 true；原版沒有對應的解除路徑，之後整區固定容器都被擋住。

**手術**只改 `LootRespawn.respawnInChunk` 兩個呼叫點，週期 marker、loot table 與其他 gate 不動：

1. `IsoGridSquare.getZone()` 改道 `getLootRespawnZone`。原版 Zone 已合格且沒有 construction 時直接回傳，零行為差異；否則先掃同一 chunk 的同一垂直欄位，只有找到「非屍體、非 `IsoThumpable`、非 compost、`movedThumpable=false` 且確有 container」的物件，才回傳只供本次 gate 判斷的合格 Zone。有原 Zone 時會複製 `hourLastSeen`，所以 `SeenHoursPreventLootRespawn` 照常生效。
2. `IsoObject.getContainerCount()` 改道 `getLootRespawnContainerCount`：搬動過的原生家具回傳 0；玩家製容器原本多為 `IsoThumpable`，仍在原版 `instanceof` gate 被排除。未搬動固定物件原樣回傳真實 container count。

**安全屋語意完整保留**：bytecode 中 `SafeHouse.getSafeHouse(square)` 沒有改道，每個刷新週期都重新查目前有效的安全屋。安全屋存在時仍不刷新；解除後不會立刻補貨（避免 claim/unclaim 洗物資），而是在該
chunk 的**下一個正常 `HoursForLootRespawn` 週期**恢復。`explored`、`hasBeenLooted`、`MaxItemsForLootRespawn`、`SeenHoursPreventLootRespawn` 與 `ItemPickerJava.fillContainer` 全部保持原版。

**已知邊界**：若 square 完全沒有 Zone，就沒有可保存的原版 `hourLastSeen`，fallback 使用 0；正式服目前
`SeenHoursPreventLootRespawn=0`，不影響現行行為。此 patch 修的是週期刷新，不強制未探索容器立刻生成，也不重寫既有 `lootRespawnHour`。

**2026-11-10 42.22.2 對版**：保留。`respawnInChunk` 的兩個改道點（`IsoGridSquare.getZone`、`IsoObject.getContainerCount`）前後指令不變，方法差異只在走訪格子物件改用 `List.size()／get(i)`；helper 走訪 `getObjects()` 的寫法隨回傳型別改成 `List` 重新編譯即可。

---

<a id="2f"></a>
## 2f. 玩家登入同步 DB 寫入耗時量測（觀測 patch）

**目的**：玩家登入時曾伴隨 `Server is too busy`，但目前證據只能確認主執行緒在登入流程中做同步工作，尚不能把尖峰歸因到單一 DB operation。本項先建立可歸因的 server-side timing，不改登入並行度或拒絕策略。

`LoginPacket.processServer` 只有三個呼叫點被改道：

| 原呼叫 | helper op | 原版 bytecode |
|---|---|---|
| `ServerWorldDatabase.setPassword(String,String)` | `SET_PASSWORD` | offset 1273，caller 既有 `catch Exception` 保留 |
| `ServerWorldDatabase.updateLastConnectionDate(String,String)` | `UPDATE_LAST_CONNECTION` | offset 1303 |
| `ServerWorldDatabase.setUserSteamID(String,String)` | `SET_USER_STEAM_ID` | offset 1330，後續 `POP` 保留 |

helper 對原 receiver method **delegate exactly once**，`System.nanoTime()` 只包住 delegate，成功時輸出：

```text
[MinidoracatJavaPatch][LoginMetrics] op=<固定列舉> elapsedNs=<十進位數字>
```

payload 不含 username、password、Steam ID、IP 或 token。只使用既有 `DebugType.Multiplayer.println`
sink，不新增檔案 writer、thread、flush、cache、queue、retry、SQL 或 transaction。非致命的 log
格式化／sink failure 不得改變登入結果；`VirtualMachineError`、`ThreadDeath`、`LinkageError` 原樣外拋。若 delegate 已拋 fatal，wrapper 只完成 elapsed 計算後直接重拋，不再嘗試 log；若 delegate 是 nonfatal
而 logging 是 fatal，logging fatal 優先，且不修改任一 exception 的 suppressed list。

這不是「登入優化」本身，而是下一輪 A/B 判斷依據。正式服部署後要把三種 op 的 elapsed 分布與
`Server is too busy` 時段對齊；證據指出哪一項形成長尾後，才評估 transaction／批次化等行為改動。原生 70ms busy 判斷、`LoginQueueEnabled`、`DenyLoginOnOverloadedServer`、auth/protocol 與登入順序均未修改。

---

<a id="2g"></a>
## 2g. chunk unload entity removal 索引化

**正式服根因證據**：玩家回報卡頓與黑邊的時段，主機仍有約 85% CPU idle、低 I/O、充足可用記憶體，也沒有 OOM、`VehicleCollide` 或持續登入尖峰；但伺服器實際 FPS 曾降到約 2–5。五次 matching-JAR
thread dump 中四次主執行緒都落在：

```text
Array.removeValue
  -> EntityBucket.updateMembership
  -> EngineEntityManager.removeEntityInternal
  -> IsoChunk.removeFromWorld
  -> ServerMap$ServerCell.Unload
  -> ServerMap.postupdate
```

`EngineEntityManager.entities` 與每個 `EntityBucket.entities` 都是 `new Array<>(false, 16)`。原版
`removeValue(entity, true)` 每次都從 index 0 線性掃描；大量 chunk 在同一波卸載時，k 個 entity
反覆掃描逐漸縮小的全域／bucket 陣列，總工作量是 O(k×N)，最壞接近 O(N²)。這也解釋了為何整台主機不滿載：PZ 權威 world loop 的單一主執行緒先吃滿一個核心，其餘核心閒置，玩家仍看到 chunk
供應延遲與黑邊。

**手術範圍只有四個 callsite**：

| class.method | 原呼叫 | 改道 |
|---|---|---|
| `EngineEntityManager.addEntityInternal` | `Array.add` ×1 | `FastIdentityArrayRemoval.add` |
| `EngineEntityManager.removeEntityInternal` | `Array.removeValue` ×1 | `FastIdentityArrayRemoval.remove` |
| `EntityBucket.updateMembership` | `Array.add` ×1、`removeValue` ×1 | 同上 |

沒有改 `ServerCell.Unload`、chunk 判定、entity callback、bucket bit、listener 順序、登入佇列或 busy
保護。helper 在 patched add 時同步建立 sidecar：以 `System.identityHashCode(entity)` 映射 index，尾端 swap-remove 後只更新搬入元素的 index，因此正常 add/remove 都是常態 O(1)。

**安全與生命週期**：

- registry 是 `WeakHashMap<Array<?>, State>`，且只接受 `ordered=false`；`State` 本身只含
  `TIntIntHashMap`／`TIntHashSet` 與 primitive counter，不持有 Array 或 entity 強參照。
- `TIntIntHashMap` 維持 Trove 預設 auto-compaction（factor=loadFactor=0.5，每 0.5×size 次
  remove 壓實一次，攤提 O(1)/remove）。**不可停用**：Trove remove 只留 REMOVED 墓碑，壓實是唯一主動且有界的回收機制。初版曾設 `setAutoCompactionFactor(0.0F)` 換取「同一波 unload 不反覆 rehash」，結果數小時載卸攪動讓墓碑飽和、FREE 槽耗盡，get/put 探測鏈退化成掃全表——
  2026-08-06 正式服主迴圈 15-25s 停頓、「Server is too busy」連發實案，thread dump 定罪後回退。
- identity hash 碰撞或同一 identity 重複時，該 hash 改走原版「由前往後、第一個 identity match」的線性語意；每次 fast remove 前仍用 `items[index] == value` 驗證。
- 偵測到 size/index 漂移時最多 rebuild 一次；再次不一致就失效 sidecar 並呼叫原版
  `removeValue`。`ordered=true`、`identity=false`、null 全都直接保留原版路徑。
- 鎖粒度是每個 Array；全域 weak registry lock 只包短暫查找／登記，不包 O(N) rebuild 或原始 add。

**驗證**：build 會確認四個原呼叫歸零且四個 helper 呼叫各恰一、helper/inner class 不含
`IdentityHashMap` 或 entity 強參照；另跑 tail-swap 等價性、missing、ordered/equality/null、size/same-size/index 漂移、duplicate/hash collision、不同 Array 並行與 deterministic stats，以及墓碑攪動回歸鎖 `churnKeepsTombstonesBounded`（4096 live×20480 循環，反射計數 Trove
REMOVED 槽，斷言 maxRemoved≤3072＋rebuild/linearScan/fallback=0；負對照實測停壓實時
maxRemoved=6500 必紅）。尺度 benchmark 固定 N=1024/2048/4096/8192、3 輪 warmup＋7 輪中位數，輸出 add、first remove、full remove、ns/entity、倍增比與可用時的 thread allocation；時間只作報告，不設機器相依 pass/fail
門檻。

### 2026-11-10 42.22.2 對版

`EngineEntityManager.removeEntityInternal` 本體有變：原版把 `scheduledForEngineRemoval=false` 從「`entitySet.remove` 成功」分支裡移到判斷之前（不論有沒有移除都清掉）；`Array.removeValue(Object,Z)` 改道點仍在成功分支內，前後指令（`getfield entities`／`aload_1`／`iconst_1` → `pop`）不變。`addEntityInternal` 與 `EntityBucket.updateMembership` 逐指令未變。四個改道原樣保留，`FastIdentityArrayRemovalTest` 通過。

---

<a id="2h"></a>
## 2h.（42.20.2 官方收編，退役）popman 共享 buffer 執行緒競爭修復（v3 buffer 隔離）

**正式服根因證據**：2026-07-30 全日 11 個 log set 共 77 筆
`IngameState.UpdateStuff> Exception thrown`＝`java.nio.BufferUnderflowException` at
`ZombiePopulationManager.updateMain`（`:611` getFloat 與 `:614` getInt 兩種越界點）。下午高峰（12:12–18:11）6 小時內 34 筆；01:04:47 的例外正落在玩家 client 端 229 筆
`removing stale zombie 5000` 清除視窗內，與「殭屍/實體消失」回報時段吻合。

**機制（定案根因＝執行緒競爭）**：`updateMain`（主執行緒）以
`n_getAddZombieData(offset, byteBuffer)` 分頁讀取 native 的 add-zombie 佇列，buffer 是
`allocateDirect(1024)`、每筆 29 bytes（getFloat×3＋get×1＋getInt×4）。**同一個
`this.byteBuffer` 也是存檔寫側的工作區**：`writeCellSnapshot`（MCD 背景執行緒，每筆
21 bytes）與 `beginSaveRealZombies`（主執行緒）——寫側之間有 `saveLock` 互斥，**讀側 `updateMain` 卻沒拿鎖（vanilla 遺漏）**。MCD 寫側與主執行緒讀側併發時，共享的
Buffer position 被兩邊同時推進：輕則讀取越界（隨機欄位 `BufferUnderflowException`），重則**無聲混讀**寫側的 21-byte 記錄當成 29-byte 生成資料（殭屍資料損毀）。例外一路拋出
`IngameState.UpdateStuff` 的共用 try 區塊，把該 tick 的 popman 剩餘解析、`updateLoadedAreas`、`MapCollisionData.notifyThread`、`playerSpawns.update` 與
**`PathfindNative.updateMain` 泵送**全部帶掉——高流量區殭屍密度被抽乾＋殭屍尋路瞬間定格；例外集中在 chunk 存檔高峰（寫側活躍時段）也由此解釋。

**手術（v3，root fix）**：兩個手術型組合，全部線性插入、無新分支：

1. **field-get-swap（buffer 隔離，根治）**：updateMain 內全部 **10 處**
   `getfield byteBuffer`（clear ×1、native 寫入參數 ×1、欄位讀取 ×8）之後插入
   `invokestatic PopmanBufferGuard.updateMainBuffer(ByteBuffer)ByteBuffer`——吃掉共享
   buffer、回傳主執行緒專用的 `UPDATE_MAIN_BUFFER`（allocateDirect(1024) 鏡射 vanilla）。讀側與 MCD 寫側徹底隔離，零鎖零死鎖。堆疊 1→1。前提已驗證：native 只有
   `n_getAddZombieData`/`n_saveRealZombies` 收 ByteBuffer 且皆逐呼叫傳參（`n_init` 無 buffer 註冊＝無快取位址假設）；寫側 `beginSaveRealZombies`（主執行緒）／`writeCellSnapshot`（MCD 執行緒）維持 vanilla 的 this.byteBuffer＋saveLock 紀律不動。
2. **count-clamp（保險絲）**：鎖定
   `invokestatic n_getAddZombieData → istore C → iload O → iload C → iadd → istore O` 全序（slot 逐步核對，任何一步不符即放棄→守門失敗），在 `istore O` 之後插入
   `iload C; invokestatic clampAddZombieCount(I)I; istore C`——helper 以專用 buffer 的
   `remaining()/29` 為上限。隔離後不應觸發；一旦觸發即記 log＝仍有未知失配的警報器。

**v1→v2→根因修正（2026-07-30 當晚，codex 對抗審查定案）**：v1 上限固定 1024/29=35，部署重啟後 13 分鐘內仍 2 筆 underflow 且 clamp 觸發 0 次——「容量溢位」假說被線上否證。v2 改以呼叫當下 `buffer.remaining()/29` 為上限（防禦性保留），但 codex 進一步從反編譯源碼證實**主嫌是共享 buffer 的執行緒競爭**：`processPendingSaveCells`／`writeCellSnapshot` 在 MapCollisionData 背景執行緒（`MapCollisionData.runInner:469`）對**同一個 `this.byteBuffer`** 做 clear＋put 序列，而主執行緒的 `updateMain` 讀同一
buffer **完全沒有同步**——`saveLock` 保護了 `beginSaveRealZombies` 與
`processPendingSaveCells` 的寫側，`updateMain` 卻沒拿鎖（vanilla 遺漏）。兩執行緒共享同一 Buffer 的 position 指標，並發時 position 亂跳 → 隨機欄位 underflow＋混讀損毀的殭屍資料；也解釋例外集中在 chunk 存檔高峰。v2 在競爭下只能讀到瞬間快照，**不能根治**（但無害）。**runtime overlap trace 已於 2026-07-31 00:17 由 v2 clamp 取得**：`pageCount=35 > readable=28 (remainingBytes=814)`——1024−814=210=**10×21 bytes 恰為寫側
10 筆記錄**，位元組級證實取樣瞬間 MCD 寫側正在同一 buffer 寫入。據此定案 v3 buffer 隔離（見上方手術），棄用 lock-wrap（native 層死鎖未知數）。

**為什麼 clamp 在 `offset += count` 之後**：offset 推進沿用 native 原回報值，分頁推進行為與原版逐位元一致——無論 native 是 offset-served 還是 consume-on-read，都不會重讀、推進不足或死迴圈。若改成在 offset 推進**之前** clamp，consume-on-read 語意下 `while (offset < total)`
可能永不收斂（主執行緒死迴圈）——不可接受，故不採。損失語意：**隔離後的正常路徑 lossless**（native 回報數不會超過專用 buffer 可讀量，clamp 不觸發）；只有保險絲真的觸發時（＝仍有未知失配的異常狀況）才會丟棄超額殘尾，遺失範圍與原版 underflow 相同、不新增遺失。

**helper**：`zombie/mdc/PopmanBufferGuard`——`UPDATE_MAIN_BUFFER`（allocateDirect(1024)
專用 buffer，僅主執行緒觸碰）＋`updateMainBuffer(ByteBuffer)`（swap 目標，無視傳入值回傳專用 buffer）＋`clampAddZombieCount(int)`（`count <= remaining/29` 原值返回；超額時累計
dropped 筆數並經 `DebugType.Multiplayer.println` 記 `[MinidoracatJavaPatch][PopmanBufferGuard]`，log sink 失敗不外拋）。插入點堆疊安全（swap 1→1、clamp 峰值 1），frames 不需增補（`ClassWriter(0)` 原樣保留）。

**驗證**：build 守門＝命中恰 **11**（field-get-swap ×10＋count-clamp ×1）；SmokeCheck
專用 buffer 斷言（同一實例、direct、容量 1024、無視傳入值）＋ **10/10 swap 相鄰性**（updateMain 每個 `getfield byteBuffer` 必須緊接 swap、無多餘 swap）＋行為 smoke（35 內原值、36+ 夾 35、limit-short/position 依 remaining、負值不動）＋結構全序鎖（clamp 必須在 `istore O` 之後、count slot 即 `if_icmpge` 迴圈比較上限、loop-index slot 與 count/offset 相異、native 分頁呼叫未增減）＋ **MAX_RECORDS 前提守門**（capacity 取自 `<init>` 的 `allocateDirect` 實參、每筆 bytes 由 updateMain 的
getFloat×3/get×1/getInt×4 計出，並與 helper 實際 clamp ceiling 連動——PZ 只改 buffer 大小或 record 欄位時建置失敗而非默默錯上限）。手術狀態機遇 StackMapFrame（控制流合流點）即放棄。部署後觀測：`UpdateStuff> Exception thrown`＋`BufferUnderflowException` 應歸零；若 `[PopmanBufferGuard]` clamp log 出現＝native 超額頁實際發生率的直接量測。

**2026-08-29 native 反編譯驗證後記**（libPZPopMan64.so 帶完整 DWARF，Ghidra headless 反編譯
`snapshots/42.20.4-20260829/native/decompiled/libPZPopMan64.so.c`；主分析＋codex 獨立復核一致，skill `pz-native-decompile`）：v3 的四個承重前提全數獲 native 級證實——
(1) **無位址快取**：全 lib 唯一 `GetDirectBufferAddress` 在 `ByteBuffer` wrapper ctor，六個 JNI 入口的 wrapper 全是棧上物件、每呼叫重取，無任何 buffer registry；(2) **position 語意**：wrapper `position=0` 起算、只 `CallIntMethod` 讀 Java
`capacity()`，native 從不讀寫 `java.nio.Buffer.position`——共享 position 競爭純屬 Java 側兩執行緒推進同一欄位，與 swap 專用 buffer 完全相容；(3) **29 bytes/筆對帳**：x/y/z float＋dir byte＋descriptorID/state/pathTargetX/pathTargetY int（`position += 0x1d`）；(4) **21 bytes/筆消費端**：`n_saveRealZombies` 逐 byte 解析 21B 記錄入
`ManagerMain::instance.saveRealZombieHack`，210=10×21 的 overlap 證據獲 native 直接確認。**一項歷史敘述修正**：「native 回報筆數可超過 buffer 容量」不成立——`n_getAddZombieData`
每筆寫完做預測性終止檢查（`length < position*2 - recordStart`），1024 buffer 正常路徑**恆 ≤35 筆/頁**；v2 clamp 觀測到的 `pageCount=35 > readable=28` 實為 Java 側 position
已被寫側推進的直接證據（把執行緒競爭根因定罪得更死），count-clamp 自始就是冗餘保險絲（ceiling 公式與 native 真相精確一致，無害）。官方 42.20.2 `readByteBuffer` 收編與 v3 的同構性由此獲 native 級追認。**備查（native 驗證的新發現，均非 v3 範圍）**：(a) 全 lib direct-buffer writer 恰 4（`n_getAddZombieData` 29B＋MPDebugInfo 三支 12B/9B/8B，後三者用自己的 private buffer、dedicated server 有 `GameClient.client` 守衛）、reader 恰 2（`n_saveRealZombies` 21B＋`MapCollisionData.n_squareUpdateTask` 9B），無 alias 可觸他人 buffer；(b) vanilla 疑似獨立窄窗：`n_beginSaveRealZombies` 清空→`n_saveRealZombies` 填入→worker `saveCell`/`save`
讀取的 `saveRealZombieHack` 全域 vector，主執行緒設 `thread.save=true` 前 pending cell save
可清空/替換同一 vector（靜態可達、中信心、無 runtime 證據，若未來 popman 存檔異常此為候選根因）；(c) `n_pathTask`/`n_getRadarZombieData` 寫 primitive array 後以 `JNI_ABORT`
release——JVM 若回 copy 則寫入被丟棄（HotSpot 實務上回直接指標，可攜性疑點備查）。

---

<a id="2i"></a>
## 2i. join 卡頓量測（觀測 patch）

> **退役（2026-09-02）**：本刀（LoginPacket ×3、CreatePlayerPacket ×4、ConnectPacket／ConnectCoopPacket 的 `receivePlayerConnect` 各 ×1、`GameServer.receivePlayerConnect` 的 `serverLoadNetworkCharacter` ×2）已移除。join 卡頓歸因任務完成：正式服 8/30–9/2 巡檢 REJOIN_TOTAL 常態 5–13ms，已無待答問題，量測 wrapper 不再需要常駐 patch 表面。復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

**動機**:正式服主迴圈實測 6–11 秒停頓集中在玩家 join／死亡重生換角(例:17:20:33–17:20:39
的 6.6s 正值 Player-C「replacing dead player」),但無法從 log 分辨時間花在哪一段。現有 LoginMetrics 只蓋 login 期的三個 DB 寫入,不含 join spawn 段。

**手術**:與 LoginMetrics 同型的 redirect-call timing wrapper——
`CreatePlayerPacket.processServer` 尾段四個重活各包一層,不改呼叫順序、參數與例外邊界:

| 原呼叫 | op 標籤 | 實際工作(依 42.20 反編譯核實) |
|---|---|---|
| `LuaEventManager.triggerEvent("OnNewGame",…)` | `TRIGGER_ON_NEW_GAME` | 百餘模組的 OnNewGame handler 全跑一遍,頭號嫌疑 |
| `ServerPlayerDB.serverUpdateNetworkCharacter` | `DB_UPDATE_CHARACTER` | 玩家 snapshot 序列化＋enqueue(`player.save` 到 buffer,**非 SQL**) |
| `ServerPlayerDB.process()` | `DB_PROCESS` | **queue drain＋SQL select/insert/update＋commit**,可能含先前 backlog |
| `this.write(b)`(封包序列化) | `WRITE_PACKET` | SurvivorDesc/物品序列化進封包 |

**一般重連(既有角色,join 大宗)**:`CreatePlayerPacket` 只在新角色/死亡換角時走
(40 人重啟湧入只記到 3 筆的原因)。一般重連走 `GameServer.receivePlayerConnect`,補兩個量測:

| op 標籤 | 範圍 |
|---|---|
| `REJOIN_TOTAL` | 整個 `receivePlayerConnect`(兩個呼叫點:ConnectPacket.parse 一般、ConnectCoopPacket.parse 分屏/coop) |
| `REJOIN_LOAD_CHARACTER` | 內層 `ServerPlayerDB.serverLoadNetworkCharacter`(SQL SELECT＋玩家全量反序列化,同方法 if/else 兩點) |

`REJOIN_TOTAL − REJOIN_LOAD_CHARACTER` ＝ 其餘處理(全服廣播、ClientServerMap、preventIndoorZombies——private static 不可包)。

**量測不到的殘差**:`new IsoPlayer(...)` 建構子無法以 redirect 包
(INVOKESPECIAL `<init>` 的未初始化物件不可傳入 helper,verifier 禁止)——若各項總和遠小於 join 停頓,殘差＝ctor＋spawn 邏輯＋chunk 載入,屆時再做第二輪定位。

**驗證**:build 守門＝命中恰 4;SmokeCheck 結構斷言(四點改道且原呼叫歸零、wrapper 各
delegate exactly once、單一 sink、無 checked exception、僅用既有 Multiplayer sink);
JoinMetricsBehaviorTest 行為測試——以可 override write() 的 FakePacket 全象限覆蓋
(delegate 成功/receiver 與 argument identity/nonfatal sentinel identity/三種
delegate fatal 均不進 sink/sink nonfatal 不改結果/sink fatal precedence),
其餘 wrapper 以 null-receiver NPE 驗證;triggerEvent 每測試點用唯一事件名
(LuaEventManager 對未知事件先註冊再拋 NPE,同名第二次會成功)。部署後觀測:join 時四行 `[MinidoracatJavaPatch][JoinMetrics] op=… elapsedNs=…`,
對照停頓長度即可歸因。

---

<a id="2j"></a>
## 2j. Client 端貼圖管線門檻修復＋觀測（實體隱形，第一個 client patch）

**症狀與根因**:B42 MP 已知未修 bug——受害 client 看到隊友/殭屍/車輛「只剩影子和名牌、3D 模型不見」,>20 人在線觸發、relog 暫癒、log 全程無錯誤。四路反編譯 trace＋對抗評審定案的因果鏈第一環:`TextureIDAssetManager.waitFileTask` 以 50MB 的全域 DirectBuffer
水位當硬門檻(`while (getBytesAllocated() > 52428800L) sleep(20)`),超標時 2–4 條檔案載入執行緒無限 sleep(零 log、無 timeout);貼圖與 mesh 共用 FileSystemImpl 載入池,
管線停滯期間所有新進視野/剛被 Reset 的實體因全有全無 bake 閘門
(`ModelInstanceTextureCreator.render` 任一貼圖未 ready 整隻不烘)完全隱形,而影子
(FBORenderShadows blob 貼花)與名牌(UI batch)走獨立管線照畫。詳見
`docs/specs/zombie_core_textures_TextureIDAssetManager.json`。

**手術**(`PatchConfig.client()`,expectedHits=2,兩刀都在 waitFileTask 方法內):
1. redirect——`DirectBufferAllocator.getBytesAllocated()J` 改道
   `zombie/mdc/TexturePipelineGuard.bytesAllocatedObserved()J`(同形 ()J,回傳值原樣 passthrough、真實取值例外照原版傳播;觀測部分 try/catch 全吞、fatal 三件套
   VirtualMachineError/ThreadDeath/LinkageError 照拋,絕不改變載入行為)。
2. constChange——門檻 `52428800L`(50MB)→v1 `268435456L`(256MB)→v1.1 `1073741824L`(1GB)→**v1.2 `4294967296L`(4GB)**。**門檻語意(codex 對抗審查實驗修正)**:這是「已解碼未上傳」pixel buffer 的水位,但 WrappedBuffer 走 LWJGL native malloc,**不受
   -XX:MaxDirectMemorySize 約束**,且門檻是配置前檢查、多 worker 可同時通過——天花板不是硬上限。**v1.1 實測依據(Tester-A 兩場 log,2026-07-31)**:水位「地板」因棘輪洩漏單調上升永不下降(50→125→154→263→273MB 釘死),~35 分鐘追上 v1 的
   256MB 天花板→全部載入執行緒永久睡(~194 樣本/s)→隱形回歸。code 級洩漏點=
   ImageData 解碼例外路徑無 dispose(ctor 分支+APNG 迴圈中斷洩 compositeBuffer+
   getData() 64MB 懶配置)。**天花板只買時間,任何上限終被地板追上**;**v1.2 實測依據(Tester-A console(12),2026-08-02)**:開往路易斯的內容洪峰讓地板數分鐘暴增 550MB＋、單趟吃掉整個 1GB 天花板(floor 終值 1096MB>1024MB=管線永久死亡,
   只剩輪胎與影子)——**洩漏/常駐量與「看過的新內容量」成正比,非時間**;4GB 亦僅是更寬跑道(非硬上限、無時間保證),根治=ImageData dispose 修補(規劃中)。洩漏為 process 級 static,relog 清不掉
   (解釋社群 relog 時靈時不靈),完全重開遊戲才歸零——玩家指引以此為準。低 RAM(≤8GB)機器不適用本 patch。

**觀測輸出**(決策在 synchronized 內、`DebugLog.log` 一律在鎖外送出——避免慢速 log
串行化 2–4 條載入執行緒;非 fatal 觀測例外全吞,fatal 三件套照拋):`active` 宣告
(log 成功才設旗標,boot 極早期 DebugLog 未就緒時自動重試——此行是安裝驗證契約)、`hwmBytes` 高水位每跨 8MB 台階一行、水位高於原版 50MB 門檻時每 5 秒至多一行
`bytes/hwm/floorBytes/aboveVanillaMs/vanillaStallSamples/patchedStallSamples`、**v1.1 新增 periodic 行**(每 60 秒,無 stall/hwm 行時):`floorBytes`=60 秒窗最低水位=洩漏地板——**floorBytes 單調上升=洩漏進行中的直接證據,斜率=洩漏速率**。**語意精確版**:vanillaStallSamples＝would-enter-wait 取樣數(原版在該取樣點會進入至少一次 20ms 等待),單獨不證明持續饑餓;連續 stall 行＋`aboveVanillaMs`
(本次連續超標已持續毫秒數)才是持續停擺的證據;patchedStallSamples>0＝4GB
天花板也被地板追上(重開遊戲歸零,並回饋根治版優先度)。

**與 server 部署完全隔離**：`build-client.ps1` 輸出 `work/out-client-modular`、`dist-client-modular/pkg` 與 `output/MinidoracatClientPatches-42.23.0-0.3.20.zip`（42.22.2 時為 `-42.22.2-0.3.14`，42.21.0 時為 `-42.21.0-0.2.11`），不寫入 server manifest。**0.3.0 起改用 Java agent 載入**（42.22 起官方 jar 簽章，見文件開頭）：包裡是一個 `MinidoracatClientPatches.jar`（`AgentJarBuilder --modules` 建置，每個模組一組手術後的 class 與 helper）和一個 agent 載入器 `mdc-agent-loader.dll`，安裝器把兩個檔放進 `.mdc-patches/`，並在 `ProjectZomboid64.json` 頂層 `vmArgs` 最前面加一條 `-agentpath:.mdc-patches/mdc-agent-loader.dll=.mdc-patches/MinidoracatClientPatches.jar=modules=<模組>`；官方 jar 與 classpath 都不動。相對路徑可用，因為原版 json 的 `-Djava.library.path=win64/;.` 本身就以遊戲資料夾為工作目錄。不能直接寫 `-javaagent`：遊戲啟動器 `ProjectZomboid64.exe` 自己載入 `jvm.dll`，JVM 為 `-javaagent` 載入 `jre64\bin\instrument.dll` 時找不到同資料夾的 `java.dll`／`jli.dll`，遊戲起不來（`Could not find agent library instrument on the library path, with error: Can't find dependent libraries`，9950X3D 實機與本機重現）；經 `java.exe` 啟動沒有這個問題，所以 `AgentLoadCheck` 測不到。載入器（`patcher/agent-loader/mdc-agent-loader.c`，只連 `kernel32`）先以完整路徑載入那兩個 DLL，再把 `Agent_OnLoad` 原樣轉給 `instrument.dll`；`build-client.ps1` 用 `launcher-probe` 照啟動器的方式建 JVM（不經 `java.exe`、`PATH` 只留 Windows 自己的資料夾），釘住「`-javaagent` 起不來（原版前提）、經載入器則 `ARMED`」，另釘兩件事：agent jar 不存在時由 `instrument.dll` 報錯、JVM 不啟動；啟動參數少了 `=<agent jar>` 時載入器印 `DISARMED`、照原版開（JVM 這時交來的參數是 NULL，`instrument.dll` 不檢查就讀）。Linux 沒有這個問題（`libinstrument.so` 的 RPATH 是 `$ORIGIN`，正式服以同樣方式建 JVM 實測載入得了），伺服器照用 `-javaagent`。已知限制：`-agentpath:` 寫的是相對路徑，Windows 照 DLL 搜尋順序找它（先找 `ProjectZomboid64.exe` 所在的遊戲資料夾）；遊戲資料夾裡的載入器不見時，會繼續到 `System32`、`Windows`、工作目錄與 `PATH` 各資料夾底下找同一個相對路徑（實測）。要利用這點得先能寫入那些資料夾；維持相對路徑是因為搬動遊戲資料夾後不必重裝。`Install-Patches.bat` 選裝 `core`、`profiler`、`client-fixes-standard`／`client-fixes-lowmem`／`client-fixes-compat`（後三者互斥），驗 jar／agent jar／載入器的 SHA 後才寫入；`Uninstall-Patches.bat` 可只卸載所選模組（改寫那一條參數），全部卸載時拿掉參數與那兩個檔。json 只改自己那一條：只替換頂層 `vmArgs` 陣列的文字範圍、寫完重新解析驗證，其他字元、BOM 與換行原樣保留，卸載後逐位元組回到安裝前（唯一例外是玩家同意調高的 `-Xmx`，見下面「Windows 記憶體上限」）；重複的自家參數收成一條（直接以 `-javaagent:` 指向本包 jar 的寫法也算），其他 Java agent 不動、只列出來。交易先寫後刪，中斷可依 state 備份復原，不會留下 json 指向已刪除檔案的狀態：agent jar 或載入器不在時 JVM 直接起不來（jar 不在是 `Error opening zip file or JAR manifest missing`，遊戲 JRE Zulu 25 實測）。Steam 更新或驗證會把 json 換回原版，此時 status 回報「已安裝但沒有啟用」；遊戲更新換了 jar 時 agent 比對 SHA 不符就 DISARMED、照原版執行，所以 0.3.0 起不必搶在更新前卸載。`ProjectZomboid64.bat`／`ShowConsole.bat` 直接呼叫 `jre64\bin\java.exe`、不讀 json，用它們啟動時修補不會載入。從 0.2.x（state `schemaVersion` 1、loose class）升級時，同一筆交易刪掉舊的 loose class（逐檔 SHA 相符才刪，否則 exit 8），42.22 起留著它們本身就會 `SecurityException`；0.2.x 安裝只能整組卸載。舊版 TexPipeline v3.0 包（42.20.3／42.20.4 兩版建置，`deploy-client/legacy-packages.json`）只看整組檔案指紋、不看目前的 jar：殘留時安裝會在同一筆交易移除，卸載會整組移除（0.2.4 起）；認不出的殘檔仍拒碰，須先用舊包 `uninstall.bat`。不可在 JVM 執行中安裝或卸載。所有二進位產物只供合法持有遊戲者本機驗證，不入庫、不散布。

**Windows 記憶體上限（0.3.4 起）**：原版 `ProjectZomboid64.json` 和 Mac 的 `Info.plist` 一樣是 `-Xmx3072m` 加 ZGC，Windows 安裝器照 Mac 的規則與同一張建議值表（32 GB 以上 8192 MB、16 GB 以上 6144、12 GB 以上 4096，`Get-RecommendedMb` 與 `PatchInstaller.recommendedMb` 要一起改）。啟動器把參數排成「頂層 `vmArgs`、命令列、`windows` 區段」，JVM 取最後一條 `-Xmx`／`-XX:MaxHeapSize`（實測命令列的 `-Xmx8g` 蓋過 json 的 `-Xmx32072m`），所以整份 json（含 `windows` 區段）剛好一條、在頂層、格式是 `-Xmx<1–7 位數>[mM]` 或 `-Xmx<1–5 位數>[gG]` 才認得；認不得時互動不問、照常安裝。互動安裝在衝突與變造檢查之後、「已是目標狀態」判斷之前，目前值低於建議值才問（Enter 或 `Y` 調高），選單與 `-Action install` 都走這裡；新值在同一筆寫入裡換掉那一個元素（`New-LauncherBytes` 第三個參數），驗證照舊比對「只有 `vmArgs` 變成預期值」。`-MemoryMb N`（至少 3072，否則 code 2）不詢問直接套用；找不到可改的 `-Xmx`，或有 `-Xms`／`-XX:InitialHeapSize`／`-XX:MinHeapSize` 不是「認得的 `-Xms` 且不大於目標」時 code 7、什麼都不寫（實測 `-Xms4096m -Xmx3072m` JVM 起不來）。移除時不改回，完成訊息說明怎麼回到 3072；status 顯示目前上限。Windows 的依據是 2026-10-08 連正式服 MOD 組的觀測（回收後低點 2.55–2.9 GB，上限 12 GB 時高點 5.0–6.2 GB），不是閃退實例，所以詢問文案寫「可能不夠用」；Windows 實機只驗到 json 的值生效（console `max: 8192 Mb`），三檔建議值只有 8192 在 macOS 版進過遊戲。已知限制：Steam 啟動選項裡自己寫的 `-Xmx` 會蓋過 json（文件註記，不偵測）。安裝器測試 71–80 涵蓋三種記憶體大小的詢問、已裝後只改記憶體、不該問的情況、六種認不得的寫法、`-MemoryMb`、英文介面、BOM／CRLF 與其他 agent 下卸載只差 `-Xmx`、選單路徑、沒有安裝紀錄時的移除說明；測試用環境變數 `MDC_PATCHES_TEST_RAM_GB` 固定實體記憶體大小。

**Windows 一行指令（0.3.5 起）**：每個 client 版另附 `install-windows.ps1`，由 `deploy-client/install-online.ps1` 填入版本、Windows zip 檔名與它的 SHA-256 產生（和 zip 出自同一次建置，要在同一個 `gh release create` 一起上傳，否則 `releases/latest/download/install-windows.ps1` 會 404）。玩家在 PowerShell 貼 `irm https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-windows.ps1 | iex`；選單是 `& ([scriptblock]::Create((irm <同一個網址>))) menu`，最後的參數原樣交給 `Manage-Patches.ps1`（`status`、`uninstall -All`、`-Lang en` 都可以，`-Lang zh`／`-Lang en` 也決定 bootstrap 自己那幾行的語言），兩種寫法都沒有引號。Windows PowerShell 5.1 的 `irm` 把沒有標 charset 的下載當 Latin-1 解碼（實測中文變亂碼，pwsh 7 正常），所以建置把模板裡每個非 ASCII 字元轉成 `\uXXXX`，產物必須是純 ASCII、LF（建置檢查），中文只能放在 `L` 的第一個參數、執行時用 `[regex]::Unescape` 還原。整段包在一個 scriptblock 裡、最後一行才關閉並呼叫，所以下載中斷的半截腳本不會執行；`irm | iex` 在玩家自己的視窗執行，腳本不用 `exit`、不留下變數，結束代碼放在 `$LASTEXITCODE`（pwsh 7.4 起開了 `$PSNativeCommandUseErrorActionPreference` 的人也一樣）。它把 zip 下載到 `%TEMP%` 下的新資料夾，用 .NET 算 SHA-256、用 `ZipFile` 解壓（`Get-FileHash`、`Expand-Archive` 在繼承 pwsh 7 模組路徑的 5.1 會失敗，實測），清掉 `PSModulePath` 後以子行程 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File Manage-Patches.ps1 quick` 執行安裝器（`exit` 只結束子行程），結束後刪暫存並還原 `PSModulePath`；不切主控台字碼頁。`Manage-Patches.ps1 -Action quick` 和 Mac 的 quick 同規則：已裝的客戶端修復變體照舊，沒裝過依記憶體選（32 GB 以上標準版），完整版被別的 MOD 擋住而相容版裝得上時改相容版；目標在 `Invoke-Install` 裡、復原未完成交易之後才算，其餘（計畫、記憶體詢問、Y 確認、已是目標狀態、0.2.x 升級）都是一般安裝。安裝器有跑就印出選單那一行（不限成功：錯誤訊息會叫玩家全部移除），安裝器叫玩家「全部移除」的訊息同時寫 `Uninstall-Patches.bat` 與選單指令。同版起 `-Lang auto` 改成顯示語言或地區格式任一是中文就用中文：主控台字碼頁被切成 UTF-8（`Install-Patches.bat` 的 `chcp 65001`）時，5.1 的 `CurrentUICulture` 會降成 en-US。`patcher/tests-client-installer/bootstrap-test.ps1` 在建置時用 Windows PowerShell 5.1 與 pwsh 7 各跑一次：用同名函式蓋掉 `Invoke-WebRequest` 與 `powershell.exe`，測 `irm | iex`、scriptblock 帶參數、參數透傳與 `-Lang en`、安裝器失敗代碼、截斷的 zip 與下載失敗（代碼 6、安裝器沒跑、暫存刪掉）、每 1/16 截斷的腳本什麼都沒執行，最後用真的子行程對假遊戲資料夾跑 `status`，再開著 `$PSNativeCommandUseErrorActionPreference` 確認安裝器的結束代碼原樣傳回；安裝器測試 81–86 測 quick（兩種記憶體、沿用變體、改相容版、0.2.x 與舊 v3.0、未完成交易、非互動）與 `-Lang auto` 的四種組合。

**macOS 套件**：同一次建置另出 `dist-client-modular/pkg-mac` 與 `output/MinidoracatClientPatches-<遊戲>-<包>-macOS.zip`（`UnixZip` 打包，`.command` 與資料夾 755、其他 644，寫完讀回中央目錄驗權限）。agent jar 與 Windows 包是同一顆（建置斷言 SHA 相同），manifest 拿掉 `loader` 與 `legacyPackages`。Mac 的啟動器 `Contents/MacOS/JavaAppLauncher` 讀 `Contents/Info.plist` 的 `JVMOptions`、chdir 到 `WorkingDirectory`（`$APP_ROOT/Contents/Java`）後經 `libjli` 的 `JLI_Launch` 建 JVM，`-javaagent` 直接可用，不需要載入器 DLL（42.22.2、Apple M2 Pro、macOS 27 實機：`[mdc-agent] ARMED: 18 patched classes`、`compatible=true`）。遊戲根是 `Project Zomboid.app/Contents/Java`（classpath `Contents/Java/:Contents/Java/projectzomboid.jar`），`MdcPatchRuntime` 往上找 `projectzomboid.jar` 也落在這裡。安裝器是 Java 寫的 `mdc-installer.jar`（`patcher/installer-java/`，用遊戲自帶的 JRE 跑），由 `deploy-client/mac/Install-Patches.command`（bash 3.2）找 app（`PZ_APP` → Steam 預設資料庫 → `libraryfolders.vdf` → 請玩家拖進視窗）與 Java（`jre-aarch64`、`jre-x86_64` 依序試跑）。只碰 `Contents/Java/.mdc-patches/` 的 agent jar、`state.json`（schema 2，和 Windows 同格式，沒有 loader）與 `Info.plist` 的 `JVMOptions` 第一條 `-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=<模組>`：plist 以文字定位、再用不連網的 DOM 解析交叉驗證，只增刪整行，BOM、CRLF、縮排照原樣，全部移除後逐位元組回到原檔；格式不是遊戲原本的形狀、`WorkingDirectory` 不是 `$APP_ROOT/Contents/Java`、有 `JVMClassPath`、或 `Contents/Java` 裡別的 jar 不能確定沒有遊戲 class（規則見下面「和其他替換遊戲 class 的 MOD 並存」）都以 code 7 拒裝；plist 讀不出文字（例如 binary plist）時全部移除也以 code 7 停下、不刪 jar。沒有交易日誌：新內容先寫成同資料夾暫存檔並驗 SHA 再原子改名，啟用順序 jar → state → plist、停用 plist → state → jar，任何中斷點都不會留下 plist 指著不存在的 jar 的狀態（`PatchInstallerTest` 在每個中斷點斷言），重跑即收斂。退出碼與 Windows 相同（0–8），另有 12＝寫不進 app。直接雙擊 `.command` 會被 Gatekeeper 擋（沒有公證；`spctl` 實測 `rejected`），說明改成在終端機輸入 `bash ` 後拖入。Steam 的兩個啟動選項（「執行 Project Zomboid」與 `-safemode` 的 Compatibility Mode）都啟動同一個 `.app`；`open`（含 `--args -safemode`）與從別的工作目錄直接執行 `JavaAppLauncher` 都實測 ARMED。建置驗證：`PatchInstallerTest`（假 .app，路徑含空白、括號、中文）、`command-test.sh`（假 HOME 與 Steam 資料庫）、Mac 版面的端到端（安裝 → 在 `Contents/Java` 以 plist 裡的相對路徑 `-javaagent` 跑 `AgentLoadCheck` 為 `armed` → `MdcStateAcceptCheck` 用 runtime 自己的 `readInstallation` 讀安裝紀錄 → 全部移除後 plist 與原版逐位元組相同）。M2 Pro 上用 `arch -x86_64` 跑 x86_64 版（`jre-x86_64` 與 `JavaAppLauncher` 的 x86_64 部分，`os.arch=x86_64`）也是 ARMED、`compatible=true`；Intel 實機尚未實測。

**一行指令與記憶體上限（0.3.3 起）**：每個 client 版另附 `install-mac.sh`，由 `deploy-client/mac/install-online.sh` 填入版本、macOS zip 檔名與它的 SHA-256 產生（zip 與腳本出自同一次建置，要在同一個 `gh release create` 一起上傳）。玩家貼 `/bin/bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)"`；腳本把 `releases/download/client-v<包>/<zip>` 下載到 `mktemp -d`、比對 SHA-256（算不出來也拒絕）、用 `unzip` 解開，執行 `Install-Patches.command quick`（或指令後面接的字，例如 `menu`），結束後刪掉暫存資料夾。整份包在 `main` 裡、最後一行才呼叫，下載到一半斷掉時什麼都不執行。`quick` 沿用已裝的模組（更新到這個包）、沒有任何 `client-fixes-*` 時補建議的變體、外來 class 擋住完整版時改相容版。遊戲 `Info.plist` 是 `-Xmx3072m`：32 GB 的 Mac 連正式服約三分鐘就 `OutOfMemoryError: Java heap space`，改 `-Xmx8192m` 後正常。剛好一條 `-Xmx<數字>[mMgG]` 且低於建議值（實體記憶體 32 GB 以上 8192 MB、16 GB 以上 6144、12 GB 以上 4096；後兩者沒有實測）時，每條互動安裝路徑都會問；Return 或 `Y` 在同一次 plist 寫入裡就地換掉那一個值，`--memory-mb N`（至少 3072）供非互動使用。這是上段「只碰那一條啟動參數」與「全部移除後逐位元組回到原檔」的唯一例外：全部移除保留調高的值，因為移除修補不該讓玩家再閃退，而且原值也記不準（Steam 驗證會在安裝器不知道時換回 3072）。`PatchInstallerTest` 涵蓋變體選擇、詢問、認不得的 `-Xmx` 與寫 plist 時中斷；`command-test.sh` 用假 `curl` 跑建置出來的 `install-mac.sh`（網址、參數、暫存資料夾刪除、zip 截斷與下載失敗都在安裝器執行前以代碼 6 停下、半份腳本什麼都不執行）。

**一行指令預設開選單（0.3.6 起）**：上面 Windows 與 Mac 一行指令兩段寫的「不帶參數跑 `quick`、另一行開選單」是 0.3.5 以前的行為。使用者要求兩個平台的一行指令每次都開選單、依系統先選好語言、再讓玩家換語言，所以 `install-windows.ps1` 與 `install-mac.sh` 不帶參數時改成 `menu`（0.3.3–0.3.5 的 Mac、0.3.5 的 Windows 是 `quick`），不再印「要移除就貼另一行」的提示：安裝、更新、移除、狀態都是貼同一行。兩邊的主選單本來就有 `[L]` 切換中英，語言自動判斷照舊：Windows 看顯示語言或地區格式，Mac 由 Java 讀系統偏好語言的第一個（M2 Pro 實測 `AppleLanguages` 是 `zh-Hant-TW` 時，終端機 `LANG=en_US.UTF-8`、`LANG=C` 或清空環境都是 `user.language=zh`）。Mac 一行指令自己印的幾行原本中英並列，改成跟 Java 同一個來源（`defaults read -g AppleLanguages` 的第一個是 `zh*` 就中文），後面帶 `--lang zh`／`--lang en` 時以它為準；`command-test.sh` 用假的 `defaults` 測沒有偏好語言、`zh-Hant-TW`、第一個是英文第二個是中文，以及兩個 `--lang`；`bootstrap-test.ps1` 另測只有地區格式是中文。帶參數時照舊原樣交給安裝器（Windows 用 `& ([scriptblock]::Create((irm <網址>))) status`，Mac 在同一行後面加 `status`）。安裝器叫玩家全部移除的訊息改成「再貼一次那行指令選 [3]」。`quick` 動作保留，只有明確帶 `quick` 才會用。選單更新時照建議值選變體（看記憶體與衝突），不像 `quick` 沿用已裝的變體。

**主選單 [5] 調整遊戲記憶體上限（0.3.7 起）**：使用者要求在選單直接看到目前上限與建議值，並能改成建議值、自訂值或恢復預設，安裝時的自動詢問保留。兩個平台主選單的 `[5]` 括號裡顯示目前上限與建議值（認不得時寫「無法判斷」），子選單是 `[1]` 建議值（沒有建議值時不列）、`[2]` 自訂、`[3]` 恢復預設 3072 MB、`[0]` 返回。只改 `-Xmx` 那一條：Windows 用 `New-LauncherBytes -KeepOurs`（自家參數原樣原位，不像安裝時收成一條放最前），Mac 用 `InfoPlist.replace` 就地換值；不需要安裝包或安裝紀錄，沒裝修補也能改，也不建立 `.mdc-patches`。寫入是單檔替換、不經交易：交易一定會寫 state.json（`-NewState $null` 就是刪掉它）。Mac 是原子改名；Windows 的 `ReplaceFile` 失敗時原檔可能已被移走（錯誤 1176／1177），`Publish-File` 重試時會把暫存檔搬上去，[5] 寫入失敗時也會先看 json 還在不在，不在就叫玩家用 Steam 驗證，不說「沒有變更任何檔案」。順序照安裝：拿遊戲目錄鎖、確認遊戲沒在跑、復原未完成交易（journal 記著 json 的前後 SHA，不先復原就改會讓它永遠復原不了），才讀啟動設定。只要求啟動設定可編輯且認得那條 `-Xmx`；classpath 不符（含 PZ_Optimization AOT 快取）與 Mac 的 `plistGate`（WorkingDirectory、JVMClassPath、多餘 jar）是 agent 的前提，不擋調記憶體。自訂值是 MB 整數（只認半形數字）、至少 3072、偵測得到實體記憶體時不得超過它，超過一半時警告但照做（一半是經驗值，沒實測）；三條路都過同一個 `-Xms`／`InitialHeapSize`／`MinHeapSize` 檢查（`Get-MemoryBlocker`／`memoryBlocker`，和 `-MemoryMb` 共用），所以 `-Xms` 大於 3072 時恢復預設以 code 7 拒絕、不動 `-Xms`。恢復預設寫常數 3072，不是安裝前的值（state 不記原值）。目標等於目前值時不寫（`-Xmx3g` 選恢復預設也保留原字面）。Windows 偵測到 PZ_Optimization（AOT 快取或頂層 `-Dpzopt.*`）時多印一行警告：它在遊戲啟動時會自己改寫 json 的 `-Xmx`（2026-10-20 log：`gcHeap=auto … -> 4096 MB … (launcher JSON updated)`）。沒有加 CLI 動作，非互動仍只有 `install -MemoryMb`／`--memory-mb`。測試：`Run-InstallerTests.ps1` 87–93、`PatchInstallerTest` 的「主選單 [5]」段（含寫入中斷 code 12、持鎖 code 4、WorkingDirectory 不符仍可改）。

**Linux 一行指令（client 包 0.3.9 起）**：Linux 原生 Steam 客戶端的啟動器讀遊戲資料夾（`…/ProjectZomboid/projectzomboid`）的 `ProjectZomboid64.json`，`-javaagent` 直接可用（PR #2 的手動安裝步驟以 0.3.8 在 x86-64 Linux 實測）。同一次建置另出 `MinidoracatClientPatches-<遊戲>-<包>-Linux.tar.gz`（精簡安裝的發行版不一定有 `unzip`）與 `install-linux.sh`，後者由 `deploy-client/linux/install-online.sh` 填入版本、檔名與 SHA-256 產生（沒有 `curl` 才用 `wget`，沒有 `sha256sum` 才用 `shasum -a 256`）。包裡的啟動腳本 `deploy-client/linux/Install-Patches.sh` 依序從 `PZ_DIR`、各 Steam 根（含 Flatpak、Snap）與它們 `libraryfolders.vdf` 列的資料庫找遊戲，找不到再請玩家貼路徑；只找到 Windows（Proton）版、以 root 執行、遊戲自帶的 `jre64/bin/java` 跑不動時都拒絕，否則用那個 JRE 帶 `--game-dir` 跑和 Mac 包同一顆 `mdc-installer.jar`。安裝器由參數決定平台（`--app` 是 Mac、`--game-dir` 是 Linux，不看 `os.name`）。`LauncherJson` 只插入或移除自家那一條、玩家同意時改 `-Xmx`，其他位元組原樣保留，寫回前重新解析驗證；巢狀區段的 `vmArgs` 只讀不改。Linux 的安裝前提看 json 的 `classpath`（`projectzomboid.jar` 前面只允許 `.` 和確定沒有遊戲 class 的 jar），不看遊戲資料夾裡有沒有其他 jar。行程檢查（0.3.10 起）不管別的使用者的行程：執行檔在遊戲資料夾底下的一律算；檔名是 `ProjectZomboid64` 或命令列帶遊戲主類別、但執行檔在別處的，再看它的工作目錄（直接走 `/proc/<pid>/cwd`，比的是檔案本身，不是路徑字串）：那裡有 `projectzomboid.jar`（專用伺服器是 `java/projectzomboid.jar`）而且不是這份遊戲的那一顆，就當成另一份安裝略過；讀不到、沒有 jar 或同一顆照擋。0.3.9 不分使用者與資料夾，另外跑專用伺服器或第二份遊戲時會被擋（PR #2 回報）。啟動器把命令列 `--` 之前的參數接在 json 的 `vmArgs` 後面交給 JVM、其餘交給遊戲：Steam 啟動選項的 `-Xmx… --` 會蓋過 json（JVM 取最後一條），同一個 agent 也可能因此被指定兩次（見文件開頭的「同一個 agent 給兩次」）。

**和其他替換遊戲 class 的 MOD 並存（client 包 0.2.10 起；0.3.0 改為 agent）**：PZ_Optimization（Workshop 3805285544）也替換 `AnimationPlayer`、`ImageData`、`TextureID`、`TextureIDAssetManager`、`WorldStreamer`、`IsoChunk`、`RoomDef`、`FBORenderCutaways`（2026-10-29 本機訂閱的版本另換 `FBORenderCell`；2026-12-06 讀 GitHub 上的 42.22.2 版另有 `IsoGridSquare`；2026-12-14 核對 release `b42.22.2-20261128-1554-52286a9f` 另有 `IsoGameCharacter`，2026-12-22 再核對同一版也有 `LightingJNI`），同一個 class 只能載入一份。第三個互斥變體 `client-fixes-compat`（`PatchConfig.clientCompat()`，Patcher／LoadCheck／SmokeCheck 的 mode 是 `client-compat`）只含 BaseVehicle、VirtualVehicle（client 包 0.3.19 起）、SymbolsRenderData、WorldMapBaseSymbol、InventoryItem 五個 class 的手術（W54、W61、W65、W117、W120、W135；W62、W63、W108 因 42.23.0 官方修好而退役，自建房間 XL 樹已在 42.22.2 退役，見 [§2bl](#2bl)），ClassPatch 直接取自 `client(false)`，手術與完整版逐位相同；貼圖、串流、W55、W57、W84、W100、W101、W116、W124、W126、W150 不在內，W68 要鎖住全部呼叫點，所以 IsoBuilding、DataRoot、MetaGridPacket 也不裝。agent 只換從官方 jar 載入的 class：遊戲資料夾裡別人的 class 家族檔案（`X.class` 或 `X$*.class`）蓋掉本包要修補的 class 時，那個 class 的手術不會生效，安裝器以 code 7 拒絕；完整版衝突、相容版不衝突時，互動選單建議相容版，code 7 訊息也指向它，並要求玩家不要只刪列出的檔案。[issue #1](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/1) 的玩家只刪了外層 class，留下的 PZ_Optimization `AnimationPlayer$L_*` 把暫存欄位改成每個實例一份，原版與本包的 `AnimationPlayer` 仍用 `getstatic` 讀，第一次更新角色動畫就丟 `IncompatibleClassChangeError`，主執行緒結束、遊戲直接關閉。其他落在官方 jar package 裡的外來 loose class 只警告：42.22 起它們本身就會 `SecurityException`（Zulu 25 實測）。`ProjectZomboid64.json` 的 classpath 上，`projectzomboid.jar` 前面只准有 `.` 和確定沒有遊戲 class 的 jar（0.3.19 以前只准 `.`，所以先裝了 PZO（Workshop 3787481250，classpath 多一個自己的 `PZOptimEngine.jar`）就裝不進本包，還誤報成 PZ_Optimization 的快取）：要讀得開、沒有 `zombie/`、`se/krka/` 的 class（含多版本 jar 的 `META-INF/versions/`）、manifest 沒有 `Class-Path`；資料夾、萬用字元、不存在或讀不到的一律擋。`pzopt/` 底下的 jar 不看內容、照舊擋：PZ_Optimization 的 AOT 快取（預設開）把 classpath 換成 `pzopt/aot/pzopt.jar` 並把 loose class 打包進去，安裝會拒絕並說明怎麼關；卸載只要 `vmArgs` 可編輯就照常拿掉自己那一條。`MdcPatchRuntime` 只認 state `schemaVersion` 2：agent jar 路徑與 SHA、helper 所在的 jar、已安裝模組集合要和 `MdcAgent.status()` 回報的 `modules=` 相同，任一不符就 `compatible=false`。

**相容版不保證能和每一版 PZ_Optimization 一起用（0.3.18 起安裝器與說明照這個寫，[issue #9](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/9)）**：相容版是照 42.22 版 PZ_Optimization 沒換的 class 選的。它的 42.23.0 版 `b42.23.0-20261217-1945-2f1dd6da` 還能並存（Java 載入層，相容版 0.3.15，兩種啟動順序都是 `patched=6 applied=6`）；`b42.23.0-20261218-1530-4ac50dc2` 起也換 `BaseVehicle` 與每個模組都要用的 `Core`，並改寫 `InventoryItem`：本包排前面時 `applied=3 mismatched=3`，排後面時整包 `DISARMED`。2026-12-21 的 `b42.23.0-20261221-1804-2585ec6a` 核對檔案清單，`Core`、`BaseVehicle`、`LuaCaller` 在 `pzopt/overrides/`、`InventoryItem` 只在 `pzopt/branches/`，所以本包任何模組都裝不上。`pzopt/branches/` 不是整個替換：它的 agent 在載入時把裡面的改寫併進官方 class，由它的 `branches` 設定控制（預設 `checked`＝套用它核對過的那一組，`off`＝不套）。安裝器不讀那個設定，資料夾裡有檔案就當它會換。

**PZ_Optimization 的 agent 形態（client 包 0.3.8 起）**：42.22 起 PZ_Optimization 改成 Java agent（`-javaagent:pzopt/agent/pzopt-agent.jar`，換掉 `pzopt/overrides/` 底下的 class，不再放 loose class），它的安裝器同樣把自己排在 `vmArgs` 最前面，兩邊都得支援兩種順序。安裝器（Windows `Get-PzoptOverlaps`、Mac／Linux `pzoptClasses()`）在 `pzopt/agent/pzopt-agent.jar` 存在時，把 `pzopt/overrides/` 與（0.3.18 起）`pzopt/branches/` 裡外層名稱落在要裝的模組 `patchedClasses` 的 class 當成衝突（code 7；相容版沒撞到時，選單與 quick 改推相容版；profiler 也會撞到 `LuaCaller`，0.3.18 起還有 `GameWindow`）；兩個資料夾都有的 class 只列一次，不跟著這兩個資料夾與裡面的連結走（`pzopt` 整個是連結時照算：JVM 會順著連結載入它）；有資料夾讀不到就以 code 7 停止，status 則警告後照樣印完；agent jar 不在（卸載殘留）就不算；status 對已裝的模組做同一個比對，重疊就警告。不看 `-Dpzopt.*`：那是記憶體標記，舊形態也有。在 Java 載入層實測（遊戲 JRE、PZ_Optimization revision 3d39148846、42.22.2 jar）：相容版兩種順序兩邊都啟用；標準版排第一時本包 ARMED，但 PZ_Optimization 也換的 10 個 class 都印 `NOT APPLIED`（`mismatched=10`，其中 `FBORenderCell`、`FBORenderCutaways` 在它的 premain 就載入），W68 只剩半套（`IsoChunk.getRoom` 不經 `MetaGridLock`），所以安裝器擋這個組合；PZ_Optimization 排第一時本包 `DISARMED`（`FBORenderCutaways` 已被載入）。0.3.7 不論變體，排在前面都讓 PZ_Optimization 整個以原版執行，見上面「和別的 Java agent 並存」。

**Chad Optimizer（client 包 0.3.12 起）**：Chad Optimizer（Workshop 3850632691）是 Java agent，三個平台都用 `-javaagent:chadboot/ChadBoot.jar`，並把 jar 放在遊戲根的 `chadboot/`；它有大量 retransformation incapable 的 transformer（`addTransformer(t, false)`），先改掉本包要換的 class，本包對那些 class 印 `NOT APPLIED`，誰排前面都一樣。Java 載入層實測（2026-12-09，0.3.11 正式包、Chad 當天版本、42.22.2 jar）：相容版 `patched=8 applied=5 mismatched=3`（`Core`、`BaseVehicle`、`InventoryItem`）、標準版 `patched=23 applied=10 mismatched=13`，兩種順序結果相同；`Core` 沒套上，`MdcPatchRuntime.renderEndFrameUI` 沒有呼叫點，主選單狀態框整個不出現。安裝器（Windows `Get-ChadState`、Mac／Linux `chadState()`）分兩級：啟動設定（頂層與巢狀 vmArgs、Mac 的 `JVMOptions`）有 `-javaagent:` 而路徑檔名是 `chadboot.jar`（不分大小寫，比 Chad 自己只認相對路徑的規則寬）＝active，安裝、quick、互動選單都 code 7、不寫任何檔，選單在問要裝什麼之前就擋；只有 `chadboot/ChadBoot.jar` 檔案＝files，警告後照裝（Steam 換回原版 json 或它沒移除乾淨時它不會載入，硬擋會讓已不用它的玩家沒有安全的出路）；status 兩級都警告。不放進 `Get-InstallPlan` 的 conflicts：那裡的收尾文案講 class 檔與改裝相容版，相容版對 Chad 沒用。不讀 `ProjectZomboid64.site.json`（安裝器整體還不支援它）。看不到的情況：經 ZombieBuddy 第一次載入、還沒寫進啟動設定；寫在 Steam 啟動選項；Chad 舊 launcher 的 agent（`ChadBoot.jar` 裡 `launcher-agents.txt` 列的 `ChadAgentPz.jar` 等檔名）。安裝器測試 104–107。

舊版 v3.0 包登記的路徑裡有四個是原版 class（`TextureIDAssetManager`、`ImageData`、`TextureID`、`WorldStreamer`），PZ_Optimization 也換它們。只有自家 helper（`zombie/mdc/…`、`Minidoracat…`）或內容等於舊版那一份時，才把這些路徑上的檔案當成認不出的舊版包擋下；否則交給一般衝突檢查，不然相容版也會被誤擋（安裝器測試 57）。

**驗證**:build 守門＝命中恰 2;SmokeCheck client 模式——vanilla 前提守門(jar 內
waitFileTask 恰一個 getBytesAllocated＋恰一個 52428800L,PZ 改寫時建置失敗)、全序鎖(observed→4GB→lcmp→ifle)、sleep(20) 迴圈保留、helper 門檻常數與 bytecode
常數連動、真實 allocate/dispose passthrough smoke;LoadCheck client 模式(-Xverify:all＋簽名/常數連動);BytecodeVerify;TexturePipelineGuardBehaviorTest(真實
DirectBufferAllocator 真實配置驗 passthrough/50MB 跨越/dispose 歸零,1GB 門檻與
floor/periodic/優先序狀態機以反射 observe() 合成值驗證——不需 1GB 真實配置)。部署後觀測:console.txt 搜 `TexPipelineGuard`,`active` 行＝生效;隱形復發時對照 `vanillaStallSamples` 與 relog 時點即可對帳因果鏈。

### 2j-v2.0 洩漏根治第一波（S1/S2/S4/S6）

**定罪**(四路 retention trace＋對抗評審,全數源碼核實):1096MB 洩漏地板＝主犯 1(40-60%)**ImageData.dispose() 漏 frames**——APNG 動畫貼圖每幀全尺寸
buffer,dispose 只釋放 data＋mipMaps,零例外零 log 確定性洩漏=110MB 雙機基線主體;
主犯 2(20-35%)**getData() 固定 67108864(64MB)fallback**(不看實際尺寸)＋mip-flag APNG 因 getMipMapCount()==0→getMipMapData(-1) AIOOBE 跳過上傳尾端
dispose,單發漏 64MB+mip 鏈+全幀(=+64/+99MB 大跳);從犯=cancel 丟棄(5-15%,
掛證據門檻待遙測)＋setImageData 覆寫釘死(3-10%,第二波)。**「上傳後不釋放」主路徑假說不成立**——generateHwId 尾端有 dispose,地板全來自旁路。

**手術**(新手術型 head-call:visitCode 後插 `aload_0; invokestatic helper` 純線性無分支,visitMaxs 取 max(原值,1);helper `zombie.core.textures.MinidoracatTextureLeakGuard`
必須同套件——frames 為 package-private):
- **S1** dispose() head-call `disposeFrames`——迭代 frames 逐幀 dispose(isDisposed
  冪等閘;WrappedBuffer 雙重 dispose 拋 ISE)後 clear。安全論證:frames 讀取者全
  codebase 僅 AnimatedTextureID.setImageData(dispose 前執行且轉移後 frame.data=null)
  與 ImageData(ImageDataFrame) ctor。
- **S2** getData()/getMipMapCount() head-call `ensureData`——data==null 時以
  getWidthHW×getHeightHW×4 實際尺寸配置(64MB 分支成死碼),APNG 以第一幀內容填充
  (原版上傳全零=隱形,修後顯示第一幀=紅利);getMipMapCount 回真值→AIOOBE 家族歸位走完正常 dispose。壞檔(尺寸非正)不介入退回原版。呼叫者普查:getMipMapCount
  僅 2 內部呼叫者(即修復路徑);getData 讀取全以 w*h*4 為界。
- **S4** TextureID.createSteamAvatar 內 redirect `createSteamAvatarFixed`(唯一呼叫點)——逐語意重實作,失敗/例外路徑補 dispose(原版漏 65536B 且 UI 重試重漏)。
- **S6** TextureID.freeMemory() head-call `onFreeMemory`——原版只斷引用不 dispose
  (假釋放 footgun;42.20 零呼叫者,防禦性堵口)。

**驗證**:命中守門 7(head-call×4+redirect×1+v1.2 兩刀);SmokeCheck vanilla 前提守門(dispose 零觸碰 frames=TIS 未自行修復、getData 恰一個 64MB 常數、freeMemory
純斷引用、avatar 呼叫恰一)+head-call 全序鎖+redirect 歸零+MipMapLevel.dispose
呼叫數不變;行為測試(同套件直接存取 frames):幀對帳歸零、dispose 冪等、實際尺寸配置、第一幀內容填充、壞檔 fallback,全部對真實 DirectBufferAllocator;
install/uninstall.bat 改為 payload 逐檔生成閘門(5 檔:來源預檢/衝突/回驗/回滾/ownership 移除),fake-gamedir 手動 roundtrip 通過(未進 build gate)。**預期**:入服基線 110MB→<15MB、路易斯 +550MB→趨近 0、8hr 1096MB→<100MB,
地板穩定低於原版 50MB 閘門=隱形窒息路徑關閉(4GB 門檻降為第二道保險)。殘餘風險(文件化):未稽核的大量寫入路徑最壞=BufferOverflowException 有界落 log;
createSteamAvatarFixed 裸 JVM 不可測(結構鎖+人工 QA);ensureData 的 lazy-init
競態與原版同形不加劇。

### 2026-09-28 42.21 對版

**門檻與五個洩漏點官方都沒修，兩刀原樣保留**（重建即可）：
- `TextureIDAssetManager.waitFileTask()V` bytecode 與 42.20.4 完全相同（javap：`getBytesAllocated` → `ldc2_w 52428800` → `lcmp/ifle` → `sleep(20)`）；`TextureIDAssetManager`、`DirectBufferAllocator`、`zombie/asset/**`、`zombie/fileSystem/**`
  兩版一致。
- `ImageData.dispose`／`getData`／`getMipMapCount`、`TextureID.freeMemory`／`createSteamAvatar`
  五個目標方法 bytecode 全同：dispose 不碰 frames、getData 仍 `ldc 67108864`、avatar 失敗路徑仍直接 return null、freeMemory 仍只斷引用。只載 42.21 jar 的原版實跑重現：dispose 後幀
  buffer 仍在；frames-only 實例 `getMipMapCount()==0`；`getMipMapData(-1)` 拋 AIOOBE 且殘留
  64MB＋mip 鏈。
- 42.21 對 `ImageData` 的變更只有 `ImageData(String)` 改用 stb `NativeImage`（取代 ImageIO／PNGDecoder）與 power-of-two 函式替換，都不在實體貼圖主路徑（`FileTask_LoadImageData → waitFileTask → ImageData(InputStream,boolean)`）上。

**官方修的「只剩影子」是另一條鏈**（依程式碼推論）：`ZomboidFileSystem.getAllModFolders`
改為 `synchronized`＋`volatile`、清單填完才發布，`resetModFolders()` 同時重置 `modFolders` 與
`allowedPrefixes`。舊版競態下 `allowedPrefixes` 可能以半成品清單計算並被快取，worker 緒
`FileTask_LoadMesh` 等的 `validatePrefix` 會對 mod 路徑拋
`IllegalArgumentException("Invalid prefix found …")` → mesh 載入失敗 → 只剩影子。這條鏈**會留
log**，我方這條（水位門檻讓載入執行緒無限 sleep）**零 log**。

**回報分流**：42.21 之後的「只剩影子／名牌」回報，先看 console：
- 有 `Invalid prefix found` → 官方那條（42.21 理應已修；若仍出現，回報官方）。
- 有 `TexPipelineGuard` 的 stall 行（`vanillaStallSamples`／`patchedStallSamples` 上升）→ 我方這條。
- 兩者都沒有 → 另闢分析，不要把「官方說修了」當成本節兩刀可退役的依據。

---

### 2026-11-10 42.22.2 對版

`TextureIDAssetManager`、`ImageData`、`TextureID` 在 42.22.2 與 42.21.0 的方法逐指令相同（ClassDiff），門檻與洩漏點都沒修，兩刀原樣保留；Patcher 命中數照舊，0.3.0 起改由 agent 載入。

<a id="2k"></a>
## 2k. 效能第一波：載具視線預篩＋VehicleManager 512→256

**立案依據**：fps-dip-sampler（低谷觸發 kill -3）累積 66 份 thread dump 聚合——載具幾何主題佔
~23% 最大宗（`isVehicleBetween → getIntersectPoint` 鏈＋`VehicleManager.serverUpdate`），負載瀰漫無單點病灶。Claude 五路平行讀碼＋逐項對抗驗證、codex 獨立讀碼（30 分鐘，含對真實 jar javap）雙審一致後定案。87 人低谷 4.4 FPS，預期回收 6–19% tick 時間（→4.7–5.4 FPS）；Amdahl 上限明確——全部熱點清光也到不了 10 FPS，**本波改善尾延遲，不是 100 人容量承諾**。

### 2k-1. IsoZombie.isVehicleBetween 保守包圍球預篩

原版對整個已載入 cell 的**每台載具**做完整 OBB 相交（未命中路徑每台 2 次 `Transform.inverse()`
矩陣求逆＋約 6 次向量池借還），無任何距離預篩；追擊中殭屍每 tick 執行。手術＝方法內唯一的
`getIntersectPoint` 呼叫點（javap offset 99，恰 1 處）改道 `VehicleIntersectPrefilter`：

- 先算「視線段到載具中心」平方距離，超出保守包圍球＝幾何上不可能相交＝直接回 null（呼叫端只判非 null，**語意嚴格等價**）；球內或任何異常＝原樣委派原版。
- 半徑 per-vehicle：`extents/2＋|centerOfMassOffset|` 的 **L1 上界**（≥ L2 半對角，必然偏大＝零 false-negative）＋1.0F 膨脹（吸收 getX/getY 與 jniTransform 物理原點次格差）、下限 6.0F。超長 MOD 載具自動放大。codex 定案否決：固定車長、端點距離、不含旋轉的緊 AABB。
- 雙審一致**否決**第二階段 TTL 結果快取（失效鍵須含旋轉/翻覆/拖曳/mod reload；且 result 是池化可變 Vector3f 不可持有）。
- 帶 `rejected/delegated/anomalies` 計數，每 2^24 次呼叫經既有 Multiplayer sink 印一行——
  **reject 率 >0.9 是本刀有效的判準**，也是 codex 設下的人數上限放寬前提之一。
- 只動本方法內呼叫點；`CombatManager`、`BaseVehicle.processRangeHit` 等其他呼叫者原樣。

### 2k-2.（42.20.2 官方收編，退役）VehicleManager.connected 512→256

`serverUpdate` 每 tick 無條件掃 `connected[]` 全部 512 slot × 全部載具做旗標傳播（實際發送另有 100ms 節流，~83% 呼叫純空轉）；dump 5/5 停在該迴圈回跳邊（LineNumberTable 對映
offset 175 = `goto 124`，發送段 0 命中）。而 RakNet index 上界實證 <256：`UdpEngine.connectionArray[256]`、ID 一律 `getByte()&255` 解碼、`setIndex` 全 jar 零呼叫者——**上半 256 slot 從未被寫入**。`<init>` 的 `sipush 512 → 256`（語境鎖：緊接
`anewarray UdpConnection`；負對照：同方法 `bipush 27`／`100L`／`1000L` 節流常數原樣），掃描成本精確砍半。`BaseVehicle.connectionState[512]` 刻意不動（同 index 界限，多餘槽位無害）。**失效訊號**：若出現 `ArrayIndexOutOfBoundsException` 且 stack 含 `connectionAdded`＝index≥256 反例，立即 uninstall 並推翻界限分析。

### 附帶：manifest 完整性守門（本波實踏的坑）

`build.ps1` 的 `$helperEntries` 是手寫清單——本波 helper 編進了 `dist/java` 但漏登記 manifest，`install.sh` 不會複製、上線即 `NoClassDefFoundError`（SmokeCheck 的 URLClassLoader 吃整個
dist/java 所以測不到）。已補雙向守門：dist/java 與 manifest 不一致＝建置中止。

### 2026-11-10 42.22.2 對版

`IsoZombie.isVehicleBetween` 逐指令未變，2k-1 原樣保留。

`BaseVehicle.update` 唯一 `couldSeeIntersectedSquare(I)Z` 的前後語境（`numPlayers` 迴圈、`current` null 檢查、後接 `ifne`／`setTargetAlpha(I,0)`）與 42.21 相同，`couldSeeIntersectedSquare` 本體與 `render` 那一處逐指令相同，保留。

<a id="2l"></a>
## 2l. 假死修復：removeGlassAttachments 無限迴圈保險絲

> **退役（2026-09-28，42.21.0 官方已修）**：官方把 `IsoGridSquare.removeGlassAttachments` 改寫成反向迴圈（`for (n = size-1; n >= 0; n--)`，命中後只呼叫 `RemoveTileObject`、沒有 `n--` 補償；javap 42.21 offset 54
> `iflt` 出口、205 `iinc 3,-1`），不論移除是否生效都在 size 次迭代內結束，無限迴圈從結構上消失。`RemoveTileObject(IsoObject,Z)` 的 DIFF 只是 `specialObjects` 改宣告為 `List`。保留 helper 反而會以舊的正向迴圈蓋掉官方新寫法，故刪除 `GlassAttachmentGuard` 與 SmokeCheck 斷言。復活：`git checkout 8d2bee8 -- patcher/game/zombie/mdc/GlassAttachmentGuard.java`（並回填 PatchConfig／SmokeCheck／build.ps1）。

**事故**：2026-08-02 17:48 全服假死（幀計數凍結 f:15924、所有玩家靜止、重登卡驗證、graceful stop 無效、pkill -9 恢復）。兩份間隔 4 秒的 thread dump 主執行緒皆 RUNNABLE
於同一迴圈的不同指令（活迴圈非死鎖），呼叫鏈：

```text
SmashWindowPacket.processServer（一位玩家砸窗）
→ IsoWindow.smashWindow → IsoGridSquare.removeGlassAttachments
→ 無限迴圈（PropertyContainer.get / stream anyMatch 之間狂轉）
```

**根因**：原版迴圈命中「玻璃附掛物／窗牆電燈開關」時 `RemoveTileObject(o)` 後**無條件
`n--`**，假設移除必使清單縮短；42.20 的 RemoveTileObject 走 `safelyRemoveTileObjectFromSquare`
安全路徑，特定物件狀態下移除不生效 → 同 index 重撞同物件 → 永迴圈。一個砸窗封包鎖死整個
server tick。100 條執行緒堆疊**零我方 patch 類**——純原版 42.20 bug（建議回報 TIS）。

**手術**：`smashWindow(ZZ)V` 內唯一的 `removeGlassAttachments` 呼叫點（javap offset 221，全 jar 唯一呼叫者）改道 `GlassAttachmentGuard`：逐語意重刻原迴圈，唯一差別＝**清單真的縮短了才回退 index**；未縮短（原版死鎖分支）跳過該物件＋log
`[MinidoracatJavaPatch][GlassGuard] stuck glass attachment skipped at x,y,z sprite=…`。正常砸窗逐語意等價（清除、警報順序全不動）；病態案例從全服假死降級為一個物件未清除＋一行定位 log——**下次觸發直接知道問題物件在哪**。helper 無狀態零欄位，全 public API。TIS 官方修復後 uninstall 即回歸原版。

<a id="2m"></a>
## 2m.（42.20.2 官方收編，退役）效能第二波 P5：IsoCell 三清單 identity membership sidecar

**立案**：第一波後低谷頻率一度塌陷至 1–2 次/日，但 2026-08-03 晚間人數衝上 80（新高）後單晚觸發 6 次、FPS 探至 6.1，且 chunk 卸載主題重回榜首（新 dump 3/13＝23%，累計
post-第一波 6/22≈27%）——達到封存時寫死的解封條件（主題 ≥30% 或頻率 >5 次/日）。

**根因**：`IsoCell` 三個排程清單都是 `ArrayList`，熱路徑全是 O(N) 線性掃描且幾乎全 miss：

| 路徑 | vanilla | 改後 |
|---|---|---|
| `addToProcessIsoObjectRemove`（每個卸載物件） | `P.contains` O(P) ＋ `R.contains` O(R) | O(1)＋O(1) |
| `IsoObject.removeFromWorld` 的 `S.remove` | miss 全掃 O(S) | miss O(1)；hit 保留 vanilla |
| `addToProcessIsoObject`（載入側） | `R.remove` O(R)＋`P.contains` O(P) | O(1)＋O(1) |
| `ProcessIsoObject` 每 tick `removeAll` | O(P×R)；R=0 仍 O(P) | O(P+R)；R=0 為 O(1) |

**手術**：15 個 `INVOKEVIRTUAL java/util/ArrayList` 呼叫點（javap 定案——原稿誤記 12，漏數
`addToProcessIsoObjectRemove` 與 `setReanimateTime` 各自的雙 contains）改道
`CellListMembership` 的六個 helper，跨三個 class：`IsoCell`(10)、`IsoObject`(1)、`IsoDeadBody`(4，經 getter 的旁路變異者，不鏡射必失同步）。

**關鍵設計決策**（v1→v2 重寫，Claude 6 項 important ＋ codex REDESIGN 五雷）：

- **不變量是 identity 集合而非 size 對等** —— 清單可含重複元素；`remove` 成功後以
  `list.contains` 複核才除名（codex 雷 1：否則 `[x,x]` 移一份就永久 false-negative，且 size 對帳永遠抓不到）。
- **generation bundle 取代 weak registry** —— codex 指出 `State.set→IsoObject.table`（Lua table）可反向釘住弱鍵使其永不釋放；改以 `IsoCell` identity 錨定，換代整組替換，零 GC 猜測。
- **removeAll 嚴格 gate＋尾端逐刪** —— 非 `ArrayList.class`／null 一律原生（NPE 與 subclass
  的 `c.contains` 副作用 parity 交給原生）；R 用固定大小索引快照（非 iterator，不引入 vanilla
  沒有的 CME 面）；尾端 `remove(i)` 每次 `modCount++` 精確還原 JDK `batchRemove` 語意（`subList.clear()` 只加一次，不等價）；例外則毒化 `expectedSize` 後重拋，不半提交。
- **kill 門檻只算 audit divergence** —— size 對帳 rebuild 只觀測不計（GO-WITH-FIXES：重度 MOD 環境的 Lua 良性旁路會自癒，不該累積成永久停用）。門檻 8 次，terminal。

**驗證**（18 個斷言）：8 個行為 differential（400 op 隨機序列含重複與 null、重複元素感知、等大小換血 ghost 自癒、20 次 size 漂移不 kill、divergence 達門檻永久 kill、未知清單降級、removeAll 四情境、補償迭代重入的訪問序列黃金比對）＋10 個結構斷言（六方法改道計數與原呼叫歸零、S3 負對照 `size×2/get×1` 原樣、S4 負對照 `ProcessStaticUpdaters` 零改道、S5 六個
contains 後綴必為 IFNE/IFEQ、全 jar hierarchy walk 斷言 IsoObject 全後代零 equals/hashCode 覆寫）。

<a id="2n"></a>
## 2n.（2026-08-08 退役：client 端無對應改道）受精蛋世界清除豁免（IsoGridSquare.load）

> **退役結論（2026-08-08）**：patch 本身有效，**退役原因是 server-only 改道在此路徑必然產生玩家端 desync**，不是失效。以下原始設計全文保留，作為「動 client 也會跑的判定路徑」的教訓案例。
>
> **生效證據**：正式服 log（`[MinidoracatJavaPatch][EggGuard]`）本次啟動 `keptLoads=3649`、`expiredLoads=0`、`anomalies=0`，累計 1678 行 kept、738 顆不同的蛋；單顆蛋（`<x>,<y>`，`dropTime=3770.763916015625`）的 `progress` 跨多次 chunk 卸載／重載由 557 推進到 1121/1260，全服最高 1148/1260 —— server 端一顆都沒被清掉。
>
> **為什麼還是退役**：`IsoGridSquare.load` 的清除區塊沒有 `GameClient.client` 守衛，而
> `SandboxOptions`（含完整 247 項 `WorldItemRemovalList`）由 server 在連線握手時就完整同步給
> client（`ConnectionDetails.writeSandboxOptions` → `GameClient` 端 `SandboxOptions.load`
> 逐項覆蓋）。client 載入 chunk 的兩條路徑（收 server chunk 封包、讀本地 MP 快取）都走同一個
> `IsoChunk.LoadFromDiskOrBufferInternal` → `gs.load()`，判定條件與 server 一模一樣卻沒有
> guard，於是**每次載入都自行把蛋濾掉**。判定是 item 狀態＋世界時鐘的純函數，輸入沒變結果就不變——重連、重開遊戲、清本地快取都一樣，蛋在玩家畫面上永遠不再出現，**也無法撿起**（client 的 square 上根本沒有那個物件），只能等它孵成小雞。玩家實際回報的正是這個現象。
>
> **決策**：回歸原版行為（受精蛋照 24 遊戲小時清除），引導玩家把雞養在雞舍（`IsoHutch`）下蛋——雞舍內的蛋不是 `IsoWorldInventoryObject`，本來就不經這條清除路徑。改道、helper、LoadCheck 簽名守門與 SmokeCheck 13 條斷言一併移除，`IsoGridSquare` 回歸原版位元組。
>
> **通則**：server-only patch 若落在 client 也會執行、且沒有 `GameClient.client` 守衛的判定路徑上，必然產生視覺／互動 desync。動手前先確認守衛存在，否則只有兩條路——連 client 一起改，或從設定層解決。

**立案**：正式服 `WorldItemRemovalList`（247 項）含 `Base.Egg`。查證後確認清除判定**無法區分受精蛋**，而現行參數讓地上的受精蛋 100% 在孵化前被刪除。

**根因鏈**（三段都有 javap／原始碼佐證）：

1. 判定只吃字串。`IsoGridSquare.load` offset 423-426 取 `worldItem.getItem().getFullType()`，之後全部比對都走 `SandboxOptions.worldItemRemovalListContains`＝`worldItemRemovalSet.contains(type)`（SandboxOptions.java:1305-1313），純 exact match，**看不到任何 per-instance 狀態**。
2. 受精是實例欄位不是型別。`Food.java:126-131` 的 `fertilized` / `fertilizedTime` /
   `timeToHatch` / `animalHatch` 全是實例欄位；受精蛋與一般蛋同為 `Base.Egg`——
   `ChickenDefinitions.lua:152` 的原版註解就寫明「can be fertilized or not, depend if a
   rooster mated with the chicken or not」。
3. 時間差 52 倍。

| 參數 | 值 |
|---|---|
| `HoursForWorldItemRemoval` | 24 遊戲小時 |
| 母雞 `timeToHatch`（ChickenDefinitions.lua:153） | 21×24 = 504 小時 |
| `AnimalEggHatch = 5` → `Food.setTimeToHatch` 乘數 | ×2.5 |
| 實際孵化需時 | **1260 小時（52.5 天）** |

`Food.checkEggHatch` 的 `else` 分支（hutch==null 且不在容器時 `baby.addToWorld()`）是原版明確支援的「地上孵化」路徑，被清單設定切斷。

**手術**：改道 `load(ByteBuffer,int,boolean)` 內**唯一**的
`IsoWorldInventoryObject.isIgnoreRemoveSandbox()Z`（全 class 恰一處，位於
`aload → ifne → getstatic GameTime.instance` 的清除判定鏈上）到 `FertilizedEggGuard`。INVOKEVIRTUAL→INVOKESTATIC 同形替換，堆疊 1→1、指令長度不變、frames 不動。

**為什麼選這個 callsite**（四路審查獨立驗證，替代方案全部不可行）：

| 替代方案 | 為什麼不行 |
|---|---|
| `getFullType()`（offset 426） | 回傳值同時餵給 `ScriptManager.FindItem`＋`getObsolete` 判定、`type.split("_")` 前綴分支與四個 list 比對。改它等於**偽造 item type**，blast radius 大好幾倍 |
| `worldItemRemovalListContains`（4 處） | receiver 是 `SandboxOptions`、參數是 String，**拿不到 `worldItem`**；且要同時處理黑白名單四個分支才不破壞對稱 |
| `getWorldAgeHours()`（offset 600） | receiver 是 `GameTime`，**拿不到 `worldItem`** |
| head-guard 插入 | `load` 是巨型方法，依手術鐵則需 `EXPAND_FRAMES`＋補 `F_SAME`，本專案明訂保留給防崩潰守衛 |

offset 589 的 `aload 13` 是整條清除鏈上**唯一一個 `worldItem` 在堆疊上、且位於黑白名單分支之後**的位置。且 `isIgnoreRemoveSandbox` 的語意本來就是「豁免 sandbox 清除」，擴充它是語意延伸而非行為改寫。代價是：任何有界化邏輯**只能寫在 helper 裡**，因為沒有第二個 callsite
可以表達「延長期限」而非「永不清除」。

**效能**：四個 `listContains` 都在 589 之前且以 `&&` 短路，所以 helper **只在該 item 已命中清除清單時才被呼叫**，不是每個 world item 都跑；而同路徑對每個 world item 本來就會跑
`type.split("_")`（regex＋陣列配置）＋`ScriptManager.FindItem(type)`，成本高出 helper 數量級。

**豁免範圍刻意收斂**：`fertilized` 且 `animalHatch` 非空（與 `checkEggHatch` 的孵化 gate 用同一個 `StringUtils.isNullOrEmpty`）——孵不出來的「受精」蛋不佔額度。容器／背包／雞舍
(`IsoHutch`)／動物拖車內的蛋本來就不是 `IsoWorldInventoryObject`，不經此路徑。火雞蛋是
`Base.TurkeyEgg`、不在清除清單內，本節只影響 `Base.Egg`。

### 2n-1. 為什麼一定要有孵化視窗天花板（初版被審查推翻的論證）

初版寫「冷卻／烹煮／冷凍會由原版把 `fertilized` 設回 false，所以豁免自動失效、不會永久堆積」。**這個論證對地上物品是錯的**——三條路徑全部被容器閘擋住：

| 宣稱的失效路徑 | 實際 gate | 地上物可達？ |
|---|---|---|
| 烹煮 `heat>1.6`（Food:384） | 整段包在 `if (outermostContainer != null)`（Food:377）內 | **否** |
| 冷凍（Food:840） | 需 `isInFreezer(outermostContainer) && isPowered()` | **否** |
| 冷卻 `heat<0.5`（Food:634） | `temp = outermostContainer == null ? 1.0F : ...`，地上 temp 恆為 1.0，heat 被兩側 clamp 收斂到剛好 1.0 | **否**（只有「剛從冷凍庫拿出來就丟地上」的邊角會觸發） |

根因是 `IsoWorldInventoryObject` 建構子對 item 做 `setContainer(null)`，而
`InventoryItem.getOutermostContainer()` 對 null／`type=="floor"` 的 container 一律回 null
⇒ **地上物品的 `outermostContainer` 恆為 null**。補刀：`isRotten()` 對 fertilized 恆回 false，腐敗也清不掉。

唯一真實的出口是孵化，而 `fertilizedTime` **只在該 chunk 載入期間推進**（`processWorldItems` 由 `addToWorld` 填、`removeFromWorld` 清）——所以**少載入的 chunk 上，受精蛋既不孵化也不再被清除，就是永久豁免**。

因此有界性不能靠推論原版行為，改由 helper 自己保證：

```java
// 豁免視窗＝dropTime + HATCH_WINDOW_MULTIPLIER(4.0) × timeToHatch（世界小時）
// dropTime==-1（無法定界）或 timeToHatch<=0 一律不豁免，交還原版清除
```

取 4 倍是因為 `fertilizedTime` 只在載入時推進、世界時鐘遠快於它——常載入的基地 chunk 綽綽有餘，永不載入的 chunk 則保證被回收。母雞 1260h ⇒ 視窗 5040 世界小時（210 遊戲日）。這也是本 patch 唯一的可調旋鈕（`LoadCheck` 斷言它必須是有限正數，`SmokeCheck` 與它連動）。

**已知取捨：累積的成本在主執行緒，不在存檔。** 被留下的每顆蛋都成為 `processWorldItems` 的常駐 updater，而 `IsoCell.addToProcessItems` 是 `ArrayList.contains` 線性掃描——2m 的
`CellListMembership` sidecar **沒有覆蓋** `processItems`/`processWorldItems` 這兩張清單。天花板把它變成有界，但仍需按下方第 10 項的門檻盯著。

**已知取捨：client 不改。** `IsoGridSquare.load` 的清除區塊沒有 `GameClient.client` 守衛，而 client 在 MP 也存本地 chunk 快取、`SandboxOptions` 由 server 同步——所以可能出現「伺服器留著蛋、玩家端本地載入時把它從 square 刪掉」的視覺 desync（小雞看似憑空出現）。無資料遺失，**但驗證時不能只靠遊戲畫面目視**，見下方第 10 項。

**驗證**（SmokeCheck 13 條＋LoadCheck 簽名/常數守門）：vanilla 前提守門（`isIgnoreRemoveSandbox`
恰一＋4×`listContains`＋1×`getWorldAgeHours`，TIS 改寫 `load` 時建置失敗而非默默錯位）、改道恰一＋原呼叫歸零、清除鏈其餘判定未被動（負對照）、**位置全序鎖**（`aload → guard → ifne → getstatic GameTime.instance`）、**分支方向鎖**（guard 回 true 的去處必須等於清除鏈尾端「未過期＝保留」的去處——若 TIS 把語意反轉成「要清除」，指令形狀與命中數完全不變，只有這條擋得住）、**匯流鎖**（四個 `listContains` 分支中判定為命中清單的三條必須全部落到 guard，3/3）、helper 先取 vanilla 值恰一次、static 欄位僅 primitive＋log 前綴，加五組行為 smoke（委派 vanilla／判定六種輸入／孵化視窗四象限／端到端＋log 分支確實執行／**全程零 anomalies**——沒有最後這條，期望 `false` 的斷言在「helper 全程吞例外」時也會綠燈）。逐項 javap 證據見 `docs/specs/zombie_iso_IsoGridSquare.json`。

<a id="2o"></a>
## 2o. Client chunk 串流觀測（v2.1→v3.0，黑邊事件鑑識）

**動機**：2026-08-11 同一玩家兩起「黑邊」實案（凌晨 3 點卡死 10 分鐘不可恢復需重開遊戲、早上 7 點卡 5 分鐘自癒）。server 端同時段實測全綠（tick 正常、該 client 持續收到 Toxic
廣播＝網路活著），卡點在 client 串流管線；但事故 log 被翻譯警告洪水沖掉（另案修復於
MinidoracatLangFor42），無法定位是哪一環。本 patch **純觀測不改行為**，為下一次發作留證。

**觀測對象**（`zombie.iso.WorldStreamer`，簽名與私有欄位已 javap 對真 jar 驗證）：請求生命週期 sendRequests→pendingRequests1＋mainThreadRequestQueue→updateMain 發
RequestZipList→sentRequests→receiveChunkPart/receiveNotRequired 配對 requestNumber→
loadReceivedChunks 完成。**待驗假說**：(a) `requestingLargeArea` 期間 `pendingRequests1>20`
時 sendRequests 頭部 gate 完全停送新請求；(b) server 端 `ClientChunkRequest.getRetryChunk`
重試 ≥3 次回 null＝永久放棄該 requestNumber——兩者疊加＝pending 永遠清不掉、新請求全面停擺＝黑邊永不恢復。開大地圖觸發 largeArea 模式，與「黑邊時大地圖也打不開」的症狀吻合。**42.20.3 起假說 (b) 失效**：重試機制（`getRetryChunk`／`retriesCount`／`MAX_CHUNK_SEND_TRIES`）整個刪除，未生成 chunk 改由 pending 機制＋`ChunkNotReady` 封包主動告知 client（見 2p 遷移記錄）——重評 W4-2 時勿再以 (b) 推理。

**手術**（三處 headCall，全部 receiver-only `(Lzombie/iso/WorldStreamer;)V`，helper `zombie.mdc.ChunkStreamObserver`）：
- `updateMain()V`：心跳。每 10 秒視窗才反射讀佇列水位（平時每幀只做一次時間比較）；卡滯判定：有未完成請求且 >30 秒零接收→`STALL noReceiveMs=…` 行（每 10 秒至多一行，含全部佇列水位＋largeArea 旗標）；常態每 60 秒 periodic 行（無活動不報，單機安靜）。
- `receiveChunkPart`／`receiveNotRequired`：接收計數＋lastReceive 時戳（黑邊期間計數凍結＝斷流方向的直接證據）。

**安全論證**（codex 對抗審查修正兩處後定稿）：headCall 於方法首指令前插入
`aload_0; invokestatic`（進入點堆疊為空，參數與 locals 不動）；helper 非 fatal 例外一律吞（fatal 照拋）。**執行緒模型**：receive 三掛點由 UdpEngine 網路執行緒呼叫（經 GameClient.addIncoming）——與主執行緒**零共用鎖**（審查抓到初版共用 class
monitor 會讓封包處理被主執行緒的反射/組字串卡住＝改變行為），receive 路徑只做
AtomicLong 遞增＋volatile 時戳，決策狀態全部主執行緒單獨持有。**STALL 雙基準**：outstanding 上升沿與最後接收都 ≥30 秒才報（審查抓到單基準會在「閒置數分鐘後剛發新請求」時假報）；基準污染以「心跳斷檔 >30 秒＝重置」防護（Claude 審查修正：不持有 WorldStreamer 參考——static 強參考會釘住退役實例的 IsoChunk 串列＋native
Inflater＝改變行為；斷檔法同治 relog／in-place 重連／凍結三情境）。反射欄位漂移→
一次性 disabled 宣告後永久降級僅計數。SmokeCheck：vanilla 錨定（updateMain 觸碰
`GameClient.connection`＋零既存 observer 呼叫）＋四 headCall 全序鎖＋receiveChunkPart
原體保留（sentRequests 觸碰數不變）＋**八個反射欄位的名稱/型別契約守門**（漂移＝建置失敗而非默默降級）。行為測試全時間注入：STALL 雙基準/節流、閒置後新請求不假報、實例更換重置、靜默抑制、復原。

**判讀指南（42.20.3／v3.0 版；舊版 (a)+(b) 假說判讀已隨重試機制刪除失效）**\
（注意 `reqQ0` 計的是 chunk **串列頭**數——每個元素是 `chunk.next` 串起的整條清單，`reqQ0=1` 可能代表 1 也可能代表 200 個 chunk，展平後才進 `reqQ1`）：
- `STALL … notReadyAgoMs=` 小值（秒級）且 periodic 的 `notReady=` 持續上升 →
  server 活著但一直回「沒生成好」＝**生成端瓶頸**（42.20.3 pending 機制的 30s 生成逾時／4096 超限路徑），去 server 端查 `the chunk %d,%d was not generated` 警告與世界生成負載；不是斷流。
- `STALL … notReadyAgoMs=-1`（或大值）＋parts 凍結 → 連 NotReady 都沒有＝**全斷流**（網路層/連線問題），比對 server 端該連線的發送狀態。
- `STALL … pending1=20 largeArea=true` → 假說 (a)（largeArea 停送 gate）候選，另收集 largeDl 序列驗證；假說 (b)（server 重試放棄）42.20.3 起不存在，勿再引用。
- `STALL` 但 parts 持續增加 → 接收活著、載入端（DoChunk/refs）卡住，另闢分析。
- 無 `STALL` 行但玩家見黑邊 → payload 仍在到達：卡點在 WorldStreamer 之外（IsoChunkMap/渲染層），或 NotReady 的延後重排循環過長——對照 periodic 的
  `notReady=`、`sent=` 變化與 vanilla 警告
  `the server did not generate the chunk %d,%d in time, requesting it again`。

**v3.0（42.20.3 重建＋三 lane 對抗審查修正，2026-08-17）**：三 headCall 錨點與八個反射欄位逐一重驗健在；**擴充第 4 headCall `receiveChunkNotReady(I)V`**——42.20.3 新協定中
server 對未生成/超限 chunk 的主動回覆。vanilla 完整生命週期（javap＋反編譯實證）：drain
sentRequests→pendingRequests 後，把 flagsWs&1 與相符 requestNumber 的 entry 移出**網路緒**
pendingRequests 並標 flagsUdp|=16/24；同一請求物件仍在 streamer 緒的 pendingRequests1，由 loadReceivedChunks 依 flags 收尾——chunk 仍被引用時重新入列 chunkRequests1（**延後重排**，vanilla 同時印 `the server did not generate the chunk %d,%d in time, requesting it again`），不再需要時歸還 chunkStore 池。**獨立基準設計**：hook 只更新 lastNotReadyNs、不碰 payload 基準（lastReceiveNs）——
STALL 維持「30 秒無 payload」語意，生成瓶頸（server 短週期持續回 NotReady）不被靜音；STALL 行帶 `notReadyAgoMs` 分型（初版「NotReady 也算接收」設計會讓新協定最可能的黑邊形態永遠不觸發 STALL，Claude lane 抓到後改為雙基準）。四 headCall 全序鎖＋新協定方法存在性 census 進 SmokeCheck；行為測試補獨立基準/分型與 notReady-only periodic 案例。**lowmem 變體（v3.0-lowmem）**：≤8GB RAM 機器（42.20.3 隱形實證玩家 8101MB＋Xmx3G）不適用 4GB 等待門檻（gate 為配置前水位檢查、非硬上限——多 worker 可同秒通過、單筆配置不受限，native 最壞用量高於 4GB）——Patcher 顯式 `client-lowmem` mode：不做 constChange、redirect
指向 `bytesAllocatedObservedLowMem`（effective 門檻 50MB 烘進 helper，橫幅與 stall 分類以實際生效值計），觀測與洩漏根治線全保留。

### 2026-09-28 42.21 對版

**官方改寫了請求生命週期**（javap 對 42.21 jar）：`WorldStreamer` 刪除 `requestingLargeArea`、`largeAreaDownloads` 與 `requestLargeAreaZip`；`sentRequests→pendingRequests` 的 drain 與
`flagsWs&1` 取消收割從 `receiveChunkPart`／`receiveNotRequired` 移到新的 `udpUpdate()`，由 `GameClient.addIncoming` 在每個進來的封包前呼叫；`sendRequests` 頭部停送 gate（`pendingRequests1.size() <= 20` 才送，`bipush 20; if_icmple`）改為**無條件**，原本只在
largeArea 期間才有的假說 (a) 變成常態。四個 headCall 的掛點語意不變（`updateMain`／`receiveChunkNotReady` 方法 SAME，兩個 receive 方法頭仍是 payload 到達）。

**改了什麼**：
- helper 不再反射已刪的兩個欄位。舊版在 42.21 會 `NoSuchFieldException` → 反射永久停用 →
  佇列全是 -1 → STALL 永不判定，觀測線被靜默閹割。STALL／periodic 行移除
  `largeArea=`／`largeDl=`，新增 `sendGate=open|closed|?`（`pendingRequests1>20`＝closed；反射停用時 `?`），門檻常數 `SEND_GATE_PENDING1=20` 只用於標示、不改判定。
- 反射讀態抽成 `readAndDecide(now, ws)`（`onUpdateMain` 行為不變），供行為測試走真實路徑。
- SmokeCheck：欄位契約改為 6 欄位；原「receiveChunkPart sentRequests 觸碰數不變」在 42.21
  恆為 0==0，改釘 `receiveChunkPart`／`receiveNotRequired` 的 `pendingRequests` 觸碰數不變且非零；新增 vanilla 前提「sendRequests 停送 gate＝`getfield pendingRequests1 → size →
  bipush 20 → if_icmple`、方法內恰一個 20，且 helper 常數＝20」。
- 行為測試新增 sendGate 標示案例，以及一個對遊戲 jar 真實 `WorldStreamer.instance` 走
  `readAndDecide` 的案例（pendingRequests1 塞 21 筆，31 秒無接收必出 `STALL … pending1=21
  sendGate=closed`）。反射任一已刪欄位的突變體會讓此案變紅。

**判讀更新**：`STALL … sendGate=closed` → client 因在途上限完全停送新請求；搭配 `pending1`
長期卡在 21 以上且 parts 凍結＝在途請求沒收尾（server 未回或回覆被丟）。上方判讀指南中
`largeArea=true` 一條只適用 42.20.x。

### 2026-11-10 42.22.2 對版

`WorldStreamer` 只有 `compareSquares` 改了，本刀動到的四個方法逐指令未變（ClassDiff），命中數照舊，原樣保留。

<a id="2p"></a>
## 2p. chunk 供給併包（W4-1 v2，server）＋請求逾時 8s→15s（W4-2，client，已撤刀）

> **2026-09-07 復活為 v2（預設 observe）**。9/2 的退役（「packed 47–82/session、skip[short]
> 99.3%＝效益≈0」）是誤判，翻案證據見 2p-1、v2 設計見 2p-2；v1 分析全文保留於 2p-v1。v1 最後一版：13650e1。

### 2026-09-28 42.21 對版（程式碼不動，待重新 observe）

server 端沒變：`PlayerDownloadServer.update()`／`removeOlderDuplicateRequests()` 方法體與 42.20.4
相同，仍是 ready 閘內每幀 `ccrWaiting.remove(0)` 一個 ccr；`ClientChunkRequest.isChunksFilled`
的 20 分割門檻與 `RequestZipListPacket.parse`「每包新配 ccr、同包滿 20 才換」也沒變。三個掛點命中數不變。

**client 端新增在途上限**：42.21 的 `WorldStreamer.sendRequests` 對所有請求都套用「`pendingRequests1` ≤20 才補單、補到 ≥40 就停」（42.20.4 只在 largeArea 下載時才有這兩個門檻，一般請求在途無上限）；`refs` 為空的 chunk 也改成一律剔除、不送出。`pendingRequests1` 要等
chunk 收齊才移除，所以每個玩家同時在途最多 40 chunk，server 端的 `ccrWaiting` 實務上最多 2 個（至多 3 個部分填滿的）ccr。

影響：下方 2p-0 的供給模型（「client 每幀把一列打成一包、在途無上限」）與 42.20.4 期間蒐集的
`[ChunkPacker]` observe 數據（`depth`、`would.merge`）在 42.21 不再適用。server 端「每幀一個 ccr」的上限仍在，enforce 理論上仍可把每幀交付從 20 提到約 38（`batch` >40 在 42.21 用不到），但瓶頸也可能改落在 client 視窗。維持 observe 預設，等 42.21 晚峰重新蒐集 heartbeat 後再決定是否
enforce；判讀時改看 `depth=2` 的比例（`depth≥3` 幾乎不會出現）。另外 `RequestLargeAreaZipPacket`
在 42.21 已刪除；helper 裡的 largeArea 分支在 42.20.4 就已不可達，屬死碼，本次不動。

### 2p-0. 真正的供給模型（2026-09-06 22:50 實案，42.20.4 反編譯）

**事故**：74 人在線、玩家 ping 9ms，公路高速直行時行進方向大片未載入黑區。server log 幀計數差分：22:49:30 4.86 fps → 22:50:00 **3.18** → 22:52:00 **2.69**，22:53 起 `Server is too busy`
連發；該 session 零 `not generated`／零 `stayed outside`／零 `ChunkNotReady`（不是生成路徑）；該路段 chunk 檔 2–3 KB（`map/1425/109x.bin`），頻寬與 ping 不是瓶頸。

**供給鏈**（行號為 42.20.4-20260826 快照）：
1. client `IsoChunkMap.ProcessChunkPos`（:864-955）每幀在中心 chunk 改變時走一步
   `LoadLeft/Right/Up/Down`，對整列 `chunkGridWidth` 個 chunk `LoadChunkForLater`→
   `WorldStreamer.addJob(…, true)`（:344-374）串成同一條 `chunkHeadMain` 鏈；1080p 以上
   `chunkGridWidth=19`（`CalcChunkWidth` :90-122，clamp 19）；載具內中心前移
   `speedKmH/5` squares（:868-878）。
2. `WorldStreamer.threadLoop`（:327-419）有 pending 時每 20ms 一輪，否則 140ms；`sendRequests`（:108-145）非 largeArea 無在途上限，但有 `shouldSendChunk` 距離閘（:147-164，相對任一已知玩家 `|dx|<10 && |dy|<10` chunk）；`updateMain`（:167-215）主執行緒一幀把全部 request
   chain 合成最多一個 `RequestZipList` 封包。
3. server `RequestZipListPacket.parse`（:45-69）每包配一個新 ccr（來自物件池），只在**同一包內**滿 20（`ClientChunkRequest.isChunksFilled` :30-32）才換下一個，從不接到上一包未滿的 ccr。
4. `GameServer` 主迴圈每幀對每連線呼叫一次 `PlayerDownloadServer.update()`（GameServer :1035-1052；PlayerDownloadServer :212-254）：只在 `workerThread.ready` 時 `ccrWaiting.remove(0)` **一次**；已載入 chunk 在主執行緒 `SaveLoadedChunk`（完整序列化）、未載入走 worker `SafeRead` 磁碟、檔案不存在走 pending→生成→30s `ChunkNotReady`。worker `sendArray` 返回才 `ready=true`（不等 ACK）。
5. `SentChunkPacket` 每片 1000 bytes、`reliability=2`＝RELIABLE（**非** ordered）。
6. client `IsoChunkMap.updateInternal`（:175-234）每幀整合 `1+floor(3q/19)` 個已到達 chunk。

⇒ **每玩家供給上限＝主迴圈 fps × 一列**。3.2 fps × 19 ≈ 61 chunk/s；時速 100（若真 27.8
squares/s）直行需 ~66、45° 斜行 ~93（√2 倍）；每批還要等下一幀（平均 +150ms，低谷 +700ms）。車內 auto-zoom 讓可見前端逼近視窗前緣：codex 推算 zoom 2.5＋駕車 pan 時從請求放行到黑列進畫面的餘裕只有 **0.26 s**（zoom 1 時 1.66 s）——不是「載不完」，是「晚幾百 ms 就露出來」。codex gpt-6-astra（ultra）對抗審查修正三點：斜行 √2 倍非 2 倍、`SentChunk` 非 ordered、儀表速度含 `getFakeSpeedModifier`（`120/min(SpeedLimit,120)`）可能高估實際車速；並指出 native
send buffer 未量測、`shouldSendChunk` 距離閘可能讓 look-ahead 延後 ~0.7s 才送出。

### 2p-1. v1 為什麼被誤退役（翻案證據）

舊 helper 統計順序：`queue<2`→`skipShort`，再 `head.largeArea`→`skipLarge`，再
`head.size()>=BATCH`→`skipFull`。BATCH=8 而一列就是 19 ⇒ 只要佇列 ≥2，隊首必 ≥8 ⇒ **永遠
skipFull、從未併包**。9/1 21:21 session：`packed=82 skip[short=4,288,182 full=66,823
budget=2,651] overrunTicks=2,405`——「佇列 ≥2 個 ccr」一個晚上發生近 7 萬次（每 tick 每連線一次呼叫，≈每幀 1.4–2.4 條連線處於積壓）；overrun 閘 150ms 以 10 fps 設計，3–5 fps 下幾乎每 tick 觸發（2,405 ≈ 2,651）。`skip[short]` 99.3% 是 74 連線×每 tick 全呼叫的分母稀釋，沒有資訊量。**「效益≈0」是刀沒開，不是需求不存在。教訓：退役前先確認刀有沒有真的開過。**

### 2p-2. v2 設計（2026-09-07）

- **批次上限突破 vanilla 20**：`chunks` 是無上限 ArrayList，消費端 `update()`／`sendArray`
  依 `chunks.size()` 迴圈；20 只是 parse／pending 的分割門檻 ⇒ **不動 `isChunksFilled`**，helper 直接把上限提高。預設 38＝兩列、`-Dmdc.chunkPacker.batch` clamp 1..60（三列）。
- **overrun 閘預設停用**（`-Dmdc.chunkPacker.overrunMs=0`），改以每 tick 全域額外搬移預算
  `-Dmdc.chunkPacker.windowBudget`（預設 200）節流主執行緒序列化；tick 邊界改在 `update()`
  頭部偵測（每幀每連線必經，不依賴佇列 ≥2），gap 門檻 80ms。
- **三態 `-Dmdc.chunkPacker`**：`0|off`／`1|enforce`／`2|observe`（預設）。observe 佇列一個位元組都不動、只算 would-merge。
- **三掛點（同一 `PlayerDownloadServer` ClassPatch）**：
  1. `removeOlderDuplicateRequests()V` 頭部 headCall `packQueue`——ready 閘內、vanilla 去重之前（與 v1 相同；掛點安全論證見 v1「W4-1 手術」段）。
  2. `update()V` 頭部 headCall `onUpdate`——**閘外，只計數＋tick 邊界＋heartbeat，不碰 pds 任何欄位**（閘外與 worker 共用 `bb/sb/bbw` 與 `cancelled` HashSet）。與 `readyCalls` 相減＝ready=false（worker 跨幀）的比例。
  3. `update()` 內唯一的 `IsoChunk.SaveLoadedChunk(Chunk,CRC32)V` 1:1 改道 `saveLoadedChunk`（receiver 前置，例外原樣透傳給 vanilla 的 catch→`sendNotRequired`）：量主執行緒序列化耗時＝enforce 的代價。
- **絕不拆 ready 閘**（codex 一致）：連塞多個 command 後 worker 每完成一個就 `ready=true`，主執行緒會穿閘與正在跑的 worker 競爭 `bb/sb/bbw` 與 `cancelled`；「純磁碟 ccr 讓 worker
  自行接續」不是可靠分類（已載入未落盤的內容必須主執行緒序列化）且是管線重設。
- heartbeat 每 5 分鐘一行：`updates/ready/notReady`、`depth[0/1/2/3-4/5+/max]`、`head[avgX10/max/full20]`（＝client 每包大小）、`would[pack/merge]`、`packed/merged`、`skip[short/large/full/noSource/budget/dupAbort]`、`save[calls/avgUs/maxUs/tickMaxMs/ticks/>5/>20/>50ms]`、`overrunTicks`、`anomalies`。
- **驗證**：SmokeCheck——vanilla 前提（update 三個 `List.remove(I)`、1 dedupe、1 `SaveLoadedChunk`、零 helper 呼叫；dedupe 全 class 僅被呼叫 1 次＝閘內事實）、兩 headCall 全序＋update 內零
  `packQueue`、改道 x1 原呼叫歸零真指令 +2、dedupe 原體保留真指令 +2、三 public 欄位契約、`isChunksFilled` 恰一個 `bipush 20` 且 `update`／`sendArray` 零 20 常數各 ≥1 `size()`（TIS 若在消費端加硬上限即紅＝重評 BATCH）、helper `saveLoadedChunk` 零 catch。行為測試四組態（observe／enforce／enforce+windowBudget=0／off；含真 `PlayerDownloadServer`
  走 `packQueue` 的 mode 分流）：守恆、上限 BATCH、重複整次放棄（三情境）、largeArea、順序、預算閘、tick 重置、深度統計。
- **開 enforce 的判準**（一個晚峰後看 heartbeat）：`depth≥2` 佔 `ready` 的比例與 `would.merge`
  顯著（＝真的有兩列以上在等）、`save.tickMaxMs` 在 3 fps 幀長（~300ms）的 10% 以內、`notReady` 比例低（worker 沒有跨幀，併大批不會讓 ready=false 更久）。enforce 後驗收＝`packed/merged` 上升、開車玩家黑邊回報下降、`anomalies` 恆 0、主迴圈 fps 不降。
- **效益上限**：每幀交付 2–3 列 ⇒ 3.2 fps 下 120–180 chunk/s，臨界車速 ×2–3；直行單包（佇列恆 ≤1）時收益為零——那時只剩主迴圈 fps 這個乘數。

### 2p-v1. v1 分析（2026-08-13，全文保留）

**根因**（八路鑑識＋對抗驗證；完整設計見 `docs/chunk-throughput-design-v1.md`）：vanilla 的 chunk 供給只跑到設計值的 15%——client 每幀送一包 `RequestZipList`（約 3 chunk）→
`RequestZipListPacket.parse` 每包無條件 new 一個 `ClientChunkRequest` 入列（從不併入未滿的
ccr）→ `PlayerDownloadServer.update()` 每 worker 週期只處理一個 ccr（10Hz）＝實際約
30 chunk/s，而 `NON_LARGE_AREA_CHUNKS_LIMIT`=20 × 10Hz = 200 chunk/s 的預算浪費 85%。積壓越過 client 的 8 秒逾時後，`resendTimedOutRequests` 設 `flagsWs|=9` →
`loadReceivedChunks` 丟棄**已送達**的整包資料並重新排隊、且不通知 server 取消 →
自我維持 livelock（實測 pending 恆＝請求率×8s＝240、18 分鐘重發約 141 輪、燒掉約 105MB 全丟棄、零 chunk 載入＝永久黑邊）。`PlayerDownloadServer` 是
per-UdpConnection daemon thread，故只有該玩家卡、server 全域指標全綠、同安全屋別人正常。

**W4-1 手術**：`PlayerDownloadServer.removeOlderDuplicateRequests()V` 頭部 headCall →
`zombie.mdc.ChunkRequestPacker.packQueue`，把佇列前段併包到批次上限。**掛點不是 `update()V`**（審查抓到的 blocking；以下為 42.20.2 當時的分析，42.20.3 現況見下方遷移記錄）：`update()` 對 `ccrWaiting` 的存取全包在 `if (workerThread.ready)` 內，那是與 WorkerThread（42.20.2 的 `sendArray` 會 add `ccrForRetries` 並持續 `chunks.add`；42.20.3
起 worker 已不寫 `ccrWaiting`）互斥的唯一機制；插在 offset 0 會落在閘外，最壞情況是同一
`Chunk` 實例雙重 `releaseChunk` 進 **static** `freeChunks` 池＝跨玩家汙染。`removeOlderDuplicateRequests` 全 class 僅被 `update()` 呼叫一次（javap 實證）且就在閘內、vanilla 去重之前。

去重語意保留：vanilla 只偵測跨 ccr 重複，故隊首已含同 `(wx,wy)` 者跳過不搬，留給 vanilla
去重原樣處理。搬空的 ccr 由同一方法後段的 vanilla 本體移除並回收進物件池。largeArea 不介入。

成本閘：批次上限預設 **8**（vanilla 上限 20 的 40%）、全域每 100ms 視窗「額外搬移」預算預設 **120**，皆可用 `-Dmdc.chunkPacker.batch` / `-Dmdc.chunkPacker.windowBudget` 調整（後者設 0 即整刀停用，等同 vanilla，**緊急降級不需重新部署**）。

**W4-2 手術（42.20.3 已撤刀）**：`WorldStreamer.resendTimedOutRequests()V` 的 `8000L`→`15000L`（方法內常數替換，全 class 僅此一處）。`RequestZipList` 與 `SentChunkPacket` 皆
`reliability=2`（RELIABLE），故此逾時幾乎不是在救真的遺失，而是在懲罰 server 慢。**42.20.3 起 vanilla 整個刪除該方法**（盲等逾時重發由 `ChunkNotReady` 主動通知根治）——手術目標不存在，撤刀；SmokeCheck 的 W4-2 雙向常數斷言同步移除。

**驗證**：SmokeCheck——vanilla 前提（`update` 恰 3 個同簽名 `List.remove(I)`＋1 個 dedupe
呼叫；`resendTimedOutRequests` 恰 1 個 8000L）、**掛點在 ready 閘內**（dedupe 頭部全序 ＋`update()` 內零 packer 呼叫，把 B1 鎖進建置期）、update/dedupe 雙邊原體保留、三個 public
欄位契約、`isChunksFilled` 的 `bipush 20` 綁定（TIS 調小而我們沒跟＝超發）、W4-2 常數雙向斷言。行為測試 8 案：守恆／批次上限／去重保留／largeArea 雙向／順序／退化輸入／上限不超過 vanilla／視窗預算封頂。**42.20.3 遷移記錄（2026-08-17）**：TIS 同戰場重構（修「Loading Map forever」）——
pending 機制（`PendingChunk`≤4096／`OutOfRangeRequest`≤1024／新封包 `ChunkNotReady`）、**server 重試機制整個刪除**（`Chunk.retriesCount`、`MAX_CHUNK_SEND_TRIES`、`getRetryChunk`
移除）、worker 回填改 `queuedByWorker` concurrent queue＝WorkerThread 不再寫 `ccrWaiting`（掛點互斥前提更寬鬆，掛點不動）。`update()` 呼叫序變為 ready 閘 → `updatePendingChunks()`
→ dedupe（掛點）；pending 回填的 ccr 是普通 non-largeArea ccr，被併包安全。**吞吐瓶頸未修**（`RequestZipListPacket` 逐位元相同、每 tick 仍一個 ccr）＝W4-1 存續；官方 changelog 自承黑邊「additional causes 仍在調查」。client 側：`WorldStreamer` 被實質重構——**W4-2 撤刀**（目標方法 `resendTimedOutRequests` 已刪除）；v2.2 包全面失效，**已以 v3.0 重建**（觀測線重驗健在＋擴充第 4 headCall `receiveChunkNotReady(I)V`——獨立基準 lastNotReadyNs
計數新協定回覆、STALL 維持無 payload 語意並以 notReadyAgoMs 分型；texture 線三 class 逐指令相同原樣沿用；42.20.3 client/server jar 整檔 SHA 實測相同 `bda809fb…`，install 同源閘直接有效）。SmokeCheck 的 retriesCount 斷言隨 vanilla 刪除。完整分析：docs/report/pz-42.20.3-update-analysis.md。

### 2026-11-10 42.22.2 對版

`PlayerDownloadServer.update` 只差例外處理裡 `ZLogger.write(Exception)` 改成 `write(Throwable)`；頭部 `onUpdate` 與唯一 `IsoChunk.SaveLoadedChunk` 改道點的語境不變，`removeOlderDuplicateRequests` 逐指令未變。原樣保留，`ChunkRequestPackerTest` 四組態通過。


<a id="2q"></a>
## 2q. 容器環防崩潰守衛（W5，server；42.22.2 官方已修，退役）

**事故**：2026-08-13 21:31:10 正式服主迴圈死於 `java.lang.StackOverflowError`，堆疊 1024 層全部是 `ItemContainer.getCharacter` 自我遞迴。伺服器假死 13 分鐘（frame 凍在 f:54247）、21:40 的 graceful `quit` 收不進去、看門狗 21:44 強制重啟。存檔在 21:30:10 成功、凍結在
21:31:10，故世界資料只掉約 1 分鐘，但玩家 21:31–21:44 的操作全部沒被 server 收到。

**vanilla 缺陷**：`getCharacter()` 沿「容器→裝著它的物品→該物品所在容器」爬升找擁有者，**零迴圈偵測**；`ItemContainer` 全類別無防環檢查，`AddItem` 只擋同 ID 重複、不阻止把容器放進自己的子孫。MP 封包驅動的搬移即可造出「A 裝在 B 裡、B 又裝在 A 裡」。

**環只可能是執行期產物**（故掃存檔找不到兇手）：`containingItem` 只在 `InventoryContainer`
建構時設定一次且不序列化；`InventoryContainer.save` 是巢狀遞迴寫入，若存檔內有環，存檔本身就會先爆——而崩潰前 60 秒的 `World saved` 是成功的。

**手術**（兩處，皆為堆疊形狀不變的呼叫改道，method-scope 鎖定）：

| 方法 | 改道點 | 截斷語意 |
|---|---|---|
| `getCharacter()` | 唯一自身遞迴（javap offset 42） | 回 `null`＝查不出擁有者，與 vanilla 對「放在地上的容器」同值 |
| `isInCharacterInventory(IsoGameCharacter)` | 唯一自身遞迴（offset 52） | 回 `false`，與 vanilla 走完鏈的 fall-through 同值 |

第二刀是審查指出的「下一個最會炸」：`Transaction.getDuration()` 會呼叫它，而 `getDuration()`
**只在 server 端、於 `ItemTransactionPacket` 驅動的 `Transaction` 建構時執行**——正是造出環的同一條封包路徑。helper `zombie.mdc.ContainerCycleGuard` 以 ThreadLocal 計深度（兩刀共用），超過 `MAX_DEPTH`（預設 64，實際允許鏈長 65：第一層走 vanilla 不經 helper）即切斷。

**診斷**：切斷時走鏈印出環上的 containerId／itemId／fullType 與閉合點（走鏈有 128 步硬上限，只用欄位讀取與 trivial getter，逐一驗證不會二次遞迴）。完整鏈每 60 秒至多一次、全場最多 5 次；之後改印 **10 分鐘 trips 心跳**（環不會自己消失，運維不能在第一天後就看不到）。helper 自身例外有界印出堆疊（前 3 次）。

**旋鈕**：`-Dmdc.cycleGuard.maxDepth=0` 停用兩把刀（回到 vanilla 的爆掉行為，stack 消耗約 2 倍），免重新部署。

**⚠ 已知降級（必讀）**：`GameServer` 的五個庫存廣播（`sendAddItemToContainer` / `sendAddItemsToContainer` / `sendReplaceItemInContainer` /
`sendRemoveItemFromContainer` / `sendRemoveItemsFromContainer`）對「巢狀在物品裡的容器」只有三條分支：`getCharacter() instanceof IsoPlayer` → `getParent() != null` → **vanilla 寫成空的第三條**。環上容器的 `getCharacter()` 回 null 且 `getParent()` 為 null，於是**封包完全不送、不 log**——該容器的加/刪/換物品 client 端永遠收不到（玩家體感：東西憑空消失）。這比 vanilla 的「整台死掉」好，但是一個**新的、靜默的、持久的**降級。同理
`ItemContainer.Remove` 的 `removeFromHands` 會被跳過（物品從容器移除卻留在手上）。**因此本刀是止血＋捕手，不是根治。**

**W5-2 門口偵測已於 2026-08-29 落地（observe 首發；enforce 待數據）**：`AddItem(InventoryItem)` 內唯一 `containsID(I)Z` 1→1 改道至
`ContainerAddCycleProbe.containsID(ItemContainer,int)`；vanilla 原值照回，且**只有
containsID=false（vanilla 真會進加入路徑）才旁路 probe**，避免把 duplicate 拒絕污染
wouldCycle。掛在既存 W5 `ItemContainer` ClassPatch 上（同 class 不開第二個 ClassPatch）。vanilla `TransactionManager.chainContainsContainingItem` 是 private 且只爬 2 層；helper
自行實作同語意完整 64 層向上爬升（零配置、depth cap＝既存環/異常深鏈訊號）。**AddItemBlind 刻意不掛**：headCall 在 null/容量拒絕前會造 false positive，且 Blind 只
`items.add(item)`、不設 `item.container` backlink，向上 walk 可漏報真環；42.20.4 Java
外部 caller census=0（Lua/reflection 理論可達），由 W5 使用層捕手兜底，待可信中段掛點/
下行圖判定再補。**本版純 observe、不拒絕**：caller 盤點實證至少四條 remove→add（`ItemContainer.transferItems`、`IsoMannequin`、`GameServer` replace、`EvolvedRecipe`），直接拒絕會讓已移除物品消失；enforce 必須等 `wouldCycle/depthCapped/caller` 實測後設計
rollback，不可借道 containsID=true（誤導 error＋`getItemWithID` null）。`isInside` 與
`InventoryContainer.save` 仍無防環；W5 捕手持續兜底，尚不可宣稱「環不會形成」。

**驗證**：SmokeCheck——兩刀各自的 vanilla 前提（恰一個自身遞迴）、改道恰一次且原遞迴歸零、**指令總數未變**（1:1 替換的結構事實）、原體保留（`getParent` 呼叫數與 `containingItem`
觸碰數不變）、全 class 負對照（其他 27 個呼叫端保持 vanilla）。行為測試 7 案＋kill switch 模式：**vanilla 必爆負對照**（用 vanilla 爬升邏輯走同一個環必拋 SOE，證明環是真的）、守衛切斷回 null、**正向回傳真實擁有者**（堵住「永遠回 null」的假 helper 假綠通道）、正常巢狀零觸發、診斷指出閉合點、深度歸零不污染、門檻邊界（63 不觸發／66 觸發）。測試以 `sun.reflect.ReflectionFactory` 分配未初始化物件造環（`InventoryItem` 建構子會拉起
ZomboidFileSystem），classpath 中 `dist\java` 排在 jar 前，故測到的是**改道後**的方法。

### 2026-11-10 42.22.2 對版（退役）

**官方已修，退役**。42.22.2 的 `getCharacter()` 與 `isInCharacterInventory(IsoGameCharacter)` 改成有界迴圈：`for (depth = 0; depth < 16; depth++)` 沿 `containingItem.getContainer()` 往上走，走回自己（`== this`）或遇到 null 就停，方法內零自身遞迴（javap：`bipush 16`／`if_icmpge` 迴圈，沒有 `invokevirtual ItemContainer.getCharacter`），環不會再 StackOverflowError，結果與本刀切斷時一樣回 null／false；`AddItem` 兩個多載另先查新的 `chainContainsContainingItem`，拒絕把容器放進自己的子孫（`can't add item … the item contains this container`），`containsRecursive` 等遞迴也改帶深度與 visited set。改道點不存在（漂移 0 != 1），`ContainerCycleGuard`、`ContainerCycleGuardTest`、build [9a/10] 與 SmokeCheck 斷言一併刪除，SmokeCheck 改釘「退役前提」（兩個方法零自身遞迴、各有 16 的上限）。失去的只有環上容器的診斷 log；同一個 `ItemContainer` ClassPatch 上的 W41（`AddItem`）照舊。復活：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/ContainerCycleGuard.java patcher/tests/cycle-guard patcher/src/SmokeCheck.java build.ps1`。

<a id="2r"></a>
## 2r. 地圖格載入捕手（W6，server）

**事故**：2026-08-14 01:34:56 正式服主迴圈 frame 永久停在 `f:46186`，直到 03:28 排程的
mod 更新重啟才結束——**凍結 114 分鐘，而且沒有任何人是為了救它而重啟的**。進程活著、Steam／Discord／網路執行緒照常，玩家連得進來但世界完全靜止（01:48「（玩家回報登不上）」、01:59「（玩家互勸登出）」，期間 170 次斷線）。同一條**逐行相同**的 stack 在
2026-08-07 18:05 也發生過一次（兇手 sprite `fencing_01_57`；本次 `blends_natural_01_53`）。

**vanilla 缺陷**：`EngineEntityManager` 維護兩份平行結構——`entitySet`（「登記過了嗎」）與
`entities`（每圈要走訪的陣列）。`addEntityInternal` offset 0-8 是 `entitySet.contains(entity)`，為真就在 offset 11-27 `athrow`：

```
java.lang.IllegalArgumentException: Entity is already registered <sprite>:zombie.iso.IsoObject@…
  EngineEntityManager.addEntityInternal(:137)   ← throw
  Engine.addEntity(:58) → GameEntityManager.RegisterEntity(:253)
  GameEntity.addToWorld(:527) → IsoObject.addToWorld(:4497)
  IsoChunk.doLoadGridsquare(:3973)
  ServerMap$ServerCell.RecalcAll2(:385) → Load2(:224) → ServerMap.preupdate(:969)
  GameServer.main(:972)
```

**為何是永久活鎖而非崩潰**：`GameServer.main` 攔住例外只印出來，但攔截點在迴圈**最上方**——這一圈剩下的工作（更新世界、處理封包、推進 frame）全數跳過，而那個地圖格**還留在待載入佇列裡**。下一圈同一個物件、同樣被拒絕，每 0.1 秒一次。log 只印 25 次就靜音（PZ 對重複例外有抑制），但 frame 從此再沒前進過。**這是活鎖，任何「進程掛掉就重啟」的保護都救不了。**

**事故走的是 `addEntity` 的直通分支，`addedToEngine` 守衛從未被求值**（本節初稿寫成「vanilla 上一層已經擋了、正式服走 return」，是 bytecode 誤讀，經兩輪審查更正）：

```
addEntity(GameEntity):
   0-21:  if (delayed.value() || bucketsUpdating.value())   →  ifeq 116
  24-47:      if (scheduledForEngineRemoval || removingFromEngine) throw
  48-71:      if (addedToEngine) { if (Core.debug) throw; return; }   ← 只在這個分支內
  72-113:     addedToEngine = true; 排進 pendingOperations
    116:  addEntityInternal(entity)    ← 另一條路，完全不看 addedToEngine
```

**證據是 log 自己給的行號，不是推論**：事故 stack 記錄 `addEntity(EngineEntityManager.java:55)`，而 `javap -l` 的 LineNumberTable 顯示 **`line 55: 116`**——正是那條直通呼叫。（`delayed` = `Engine.processing`，只在 `Engine.update()`／`simulationUpdate()`／`renderLast()`
內為 true，而 `ServerMap.preupdate → Load2 → RecalcAll2 → doLoadGridsquare` 不在其中。）

**這件事改變了根因的形狀，也改變了該往哪查**：

- 不需要任何「引擎兩個內部旗標不一致」的不可重現破壞。`addedToEngine == true` 且 `entitySet.contains == true` 是**完全自洽的狀態**，在直通分支上照樣拋。也就是說最可能的根因就是**有東西對已經在世界裡的物件又呼叫了一次 `addToWorld()`**。
- 搜尋空間從「誰弄壞了 `addedToEngine`」（十餘個 class 會碰）縮成「誰重複 add／哪個物件同時在兩個 list」——後者可查得多。
- 也解釋了**為什麼不自癒**：直通分支拋在 `addEntityInternal` 的第一個 statement，**沒有任何欄位被寫過**，下一圈狀態位元相同、原樣再拋。

初稿據以宣告「沒有重現條件、不強修」的前提因此不成立。**W6 的診斷特意加了
`isAddedToEngine()`（`GameEntity` 的 `public final` 方法）**：第一次命中就能把假說砍成兩半——
`true` ＝ 單純重複 add（照上面查）；`false` ＝ 才是真的不變量破壞，且 `entitySet.add`
與 `addedToEngine = true` 之間唯一會拋的是 `setComponentOperationHandler`，範圍縮到一個方法。在拿到那一行之前，**本刀仍是止血＋蒐證，不是治療**。

**非本專案 patch 所致**（javap 實證；不能靠時間相關性——log 只回溯到 7/29，而
`FastIdentityArrayRemoval` 也是 7/29 上線，沒有乾淨的 pre-patch 基準線）：`addEntityInternal`
的 throw 在 offset 27，我方改道的 `entities.add` 在 **offset 38**，拋出時根本執行不到；`removeEntityInternal` 由 offset 5 的 `entitySet.remove` 決定所有分支，我方改道的
`Array.removeValue` 在 offset 29 而 **offset 32 是 `pop`**，回傳值被丟棄不可能影響判斷。`entitySet` 全程未被碰過。

**手術**：`doLoadGridsquare` 內共有**三**處 `addToWorld`，全部通往同一個 throw 點。初版只擋第一處（等於守衛對三分之二觸發路徑失效）——**兩道獨立審查都由此抓到 blocking**，因為 `countExactCalls` 依 owner 過濾，「全 class 僅此一處」是過濾器造成的假象。

| offset | site owner | 迴圈 | 處置 |
|---|---|---|---|
| 457 | `BaseVehicle` | `vehicles` | **刻意留 vanilla** |
| 737 | `IsoObject` | `square.getObjects()` | 改道（兩次事故的兇手） |
| 947 | `IsoMovingObject` | `getStaticMovingObjects()` | 改道 |

`IsoMovingObject` **自己沒宣告 `addToWorld`**（SmokeCheck 有斷言），offset 947 派送到的是**同一個方法體**，包住它零額外語意風險；且該迴圈裝屍體（`IsoDeadBody`，正式服 DeadBody id
已發到 287089），是很有可能的下一個兇手。

**`BaseVehicle` 排除的真正理由是「順序」，不是「它有守衛」**（初稿的理由太弱，審查更正）：

```
BaseVehicle.addToWorld(Z):
   0-26: if (addedToWorld) { DebugType.Vehicle.error(...); return; }
  45-47: addedToWorld = true                              ← 旗標在這裡就設了
  55-56: invokespecial IsoMovingObject.addToWorld()       ← 拋出點在這之後
```

旗標賦值（offset 47）**早於** super 呼叫（offset 56），所以拋出後 `addedToWorld` 已是 true，下一圈走 offset 26 早退——**每個 vehicle 實體最多只能拋一次**，代價是掉一個 frame（約 100 ms），不是 114 分鐘活鎖。`IsoObject` 沒有任何旗標（offset 0 就是 super），所以永遠拋。這才是兩者可以不同處置的完整依據。SmokeCheck 因此把**這個順序本身**釘成結構事實：若 TIS 哪天把旗標賦值移到 super 之後（一個看起來像 bug fix 的改動），這條刻意排除會無聲變成活的凍結路徑，而其他所有斷言全綠。

**邊界由程式碼保證，不由呼叫者巧合保證**：`BaseVehicle extends IsoMovingObject`，而
`getStaticMovingObjects()` 不是型別同質的（vanilla 自己在 `getDeadBody()`／`getDeadBodys()`
都要 `instanceof IsoDeadBody` 過濾）。若有 vehicle 進到那個 list，就會經由
`addToWorld(IsoMovingObject)` 多載被吞掉——正是本節明文拒絕的那件事。helper 因此加了
`instanceof BaseVehicle` 直通，並有對應行為測試（拿掉直通後測試會失敗）。

helper `zombie.mdc.ChunkLoadGuard` 只攔 **`RuntimeException`**：`Error`（OOM／SOE／LinkageError）必須保持致命且可見，吞掉 VM 級故障遠比凍結更糟；反過來也不只攔
`IllegalArgumentException`——凍結機制與例外型別無關，同位置換一種 RuntimeException 一樣鎖死
114 分鐘。攔截型別由 SmokeCheck 從 **exception table** 上鎖定（舊版用 `containsUtf8` 找
`VirtualMachineError` 字串，但那是診斷 getter 的 `rethrowFatal` 帶進常數池的，放寬成
`Throwable` 照樣通過——mutation 實測確認新版會 FAIL、舊版不會）。

**降級範圍取決於 runtime class，不是單一方法體**（codex 審查推翻了本節前兩版的核心論證）：改道點的 site owner 只是**靜態型別**，實際執行的是虛擬派送到的覆寫版本。javap 確認至少四種形狀：

| runtime class | 形狀 | 吞掉之後少了什麼 |
|---|---|---|
| `IsoObject` | offset 0 就是 super（拋出點） | `createContainersFromSpriteProperties()`、各容器 `addItemsToProcessItems()`、`addObjectPoweredByGenerator`，以及 `GameEntity.addToWorld` 自己的 `addedToWorldOrEquipped = true` 與 `sendEntityEvent(AddedToWorld)` |
| `IsoDeadBody` | super 在 offset 1，**side effect 在後** | `CorpseCount.corpseAdded`、`FliesSound.corpseAdded`、**`ObjectIDManager.addObject`**——屍體不進 ID 登記表。**而這正是 offset 947 那個 `getStaticMovingObjects()` 迴圈的主要內容** |
| `IsoWorldInventoryObject` | **side effect 在 super 之前** | `getProcessWorldItems().add()` 已經執行——「拋出時什麼都還沒跑」對這型**是假的**，守衛吞掉的是一個**部分完成**的狀態 |
| `IsoGenerator` | **完全不呼叫 super** | 走不到拋出點，不受影響 |

也就是說「拋出前尚無 side effect」只對 super-first 的形狀成立。**這是有意識接受的
production 風險**：凍結 114 分鐘的代價遠大於單一物件的部分狀態，而診斷的 `class=` 欄位可讓事後辨識當次是哪一型——但**不能再宣稱降級一律極小**。

**跳過為什麼是安全的，承重的是 identity 而不是「先前做過了」**（審查給出比初稿更強的論證）：`IsoObject` **沒有覆寫 `equals`／`hashCode`**（javap 確認），所以 `entitySet`（`ObjectSet`）是 identity 語意。若真的發生過 unload → 從磁碟 reload，那會是一個**全新反序列化的實例**，identity 不同、`entitySet.contains` 必為 false、**根本不會拋**。

於是「它拋了」本身就蘊含「同一個實例從來沒被 unregister 過」，也就蘊含「沒有發生真正的
unload」，於是先前那次 add 掛上的 ProcessItems 與 generator 註冊**都還活著**——跳過確實無損。

**但這條鏈依賴 `entitySet` 的內容與物件生命週期沒有脫鉤。** 若診斷回報
`addedToEngine=false`（＝真的不變量破壞），這條鏈就斷了，跳過會留下：沒有 container 的容器家具（開了是空的）、沒進 ProcessItems 的冷藏／腐敗物品（食物永不腐壞或永不冷藏）、沒掛上發電機的用電物件（發電機在跑但這台沒電）——三者全部靜默、全部持續到重啟、全部無 log。**這正是把 `isAddedToEngine()` 列為必要診斷欄位的理由：沒有它，我們無法知道自己身處哪個世界。**
log 行本身也直接寫明「該物件的容器處理與供電掛載本次載入未執行」，讓玩家回報進來時對得上。

**診斷**：這是本刀最主要的產出——現況出事只拿得到 25 份一模一樣的 stack 然後靜音，連是哪一格都不知道。捕手留下**方格座標＋sprite 名＋class＋`addedToEngine`＋identity＋chunk jobType＋執行緒名＋例外**。三個決定性欄位的用途：

| 欄位 | 它能分開什麼 |
|---|---|
| `addedToEngine`（`GameEntity` 的 `public final` 方法） | `true`＝引擎狀態自洽、單純重複 add（查「誰重複呼叫」）；`false`＝真的不變量破壞（範圍縮到 `setComponentOperationHandler` 一個方法）。**兩者後續調查方向完全不同。** |
| `identityHashCode` | 同一個兇手一直拋（單一物件）vs 一堆不同物件（系統性） |
| `IsoChunk.jobType`（`public` 欄位） | 驗「SoftReset job 對活著的物件重跑 `doLoadGridsquare`」這個假說——`doLoadGridsquare` 自己就有 SoftReset 專屬分支（offset 835-842），這是目前最具體、最可驗的根因方向 |

去重鍵**只有座標**，明細才是全欄位——診斷含 identityHashCode，若拿完整明細當去重鍵，同一格的每個不同實例都會算成新方格，去重就失效了（實際踩到並修正）。

以下每一條都是審查抓出來的，不是原始設計：

- **明細額度按「相異方格」計，不按事件計**。損壞的方格每次玩家經過都會再觸發，按事件計的話一格幾小時就能吃光 20 格額度；之後 B、C、D 格陸續損壞卻只在 `lastSite` 互相覆蓋、座標永久遺失——而「是否集中於特定建築」正是本刀唯一想回答的問題，需要的是 20 格的證據而非一格 ×20。
- **心跳用 primed 而非 `lastHeartbeatNs = 0` 哨兵**。`System.nanoTime()` 原點任意且規格明文允許為負，負原點時 `now - 0 >= 10 分鐘` 恆為假＝**心跳一輩子不印**。W5 的 `reportPrimed`
  早已是正解，只是同檔的心跳漏套——**兩邊一併修正**。心跳同時印本區間增量（累計值看不出惡化速率）。
- **執行緒名**：「這次是 WorldStreamer 背景執行緒（本來就不凍主迴圈）還是主迴圈（本來凍 114
  分鐘）」是本刀最有運維價值的一個 bit。
- **哨兵值逐種可分辨**：`方格=none`／`方格=getter-threw`／`方格=partial(getter-threw)`、`sprite=null-sprite`／`unnamed`／`getter-threw`，並另計 `診斷取值失敗` 次數。否則凌晨三點看到 200 行 `方格=null sprite=?` 的人無法分辨「物件本來就怪」與「每次取值都在爆、什麼都沒蒐到」。座標改為三軸全成功才印——逐軸退化會讓 `方格=7130,-2147483648,0` 看起來像有個真 X。
- **null receiver 用不同語氣**（`世界資料異常：方格物件清單含 null 項`）：那是與本案無關、可能更嚴重的另一種損壞，不能被當成同一個 bug 的第 N 次。
- **啟動橫幅**印出 `enabled` 與 property 原值。沒有它，下次若從未守衛的 vehicles 路徑凍結，運維只看得到「已安裝但一行都沒印」，無法分辨「沒蓋到這條路徑」與「守衛壞了」；也順帶抓
  `-D...=0`／`=no` 這類會靜默保持啟用的打錯。
- **`DebugLog` 全壞時退到 `System.err`**：那是本設計唯一的完全靜默失敗（額度被無聲扣光、心跳全滅），而 stderr 是獨立通道且 LinuxGSM console log 抓得到——把「完全失明」降級成「看得見但簡陋」。
- **anomaly 處理自帶最後一道網**：若拋出的正是 `DebugLog.log` 本身，用「再 log 一次」回應會讓例外逃出守衛回到 `doLoadGridsquare`——把捕手變成新的凍結源（**W5 同缺陷一併修正**）。
- **`rethrowFatal` 只重拋 `VirtualMachineError`**。它只用在診斷路徑，而診斷路徑撞到的
  `LinkageError`（例如 `getSimpleName()` 讀不到 InnerClasses——對改寫 bytecode 的專案正是最該防的一類）100% 是診斷子系統的缺陷，不是「世界不可續跑」的訊號；在已決定放棄診斷的那一行把它升級成凍結，正好是這道網存在的理由的反面（**W5 同缺陷一併修正**）。
- 主路徑刻意**不**呼叫 `rethrowFatal`——它用 `catch (RuntimeException)`，所有 `Error` 自然穿透。兩條路徑對 `AssertionError` 的處置因此不同，這是有意的：「遊戲自己的操作失敗」與「我們的
  log 失敗」契約本來就不同。

**共享狀態一律在鎖內**（codex 審查抓到的 blocking，前一版是錯的）：前一版註解宣稱「共享欄位只有 primitive 或 String，最壞只是少報」——`distinctSites` 是 `LinkedHashSet`，**非
thread-safe**。並行 `add`／`size` 沒有任何定義保證，HashMap 家族在 resize 期間被併發改動可能讓內部鏈結成環而**空轉**——那正是本刀要防的凍結形態，等於守衛自己變成新的凍結源。延遲的 `caught++` 寫入也能覆蓋較新值，讓計數倒退、心跳的「本區間 +N」變負，不只是「下限」。

成本論證也站不住：整段只在例外**已經拋出之後**才執行，一次 `fillInStackTrace` 就是數微秒級，鎖的奈秒級成本在這條路徑上不可觀測。現行做法：診斷取值在鎖**外**（那是遊戲物件的 getter，持鎖呼叫等於把不可控的第三方程式碼拉進 critical section），共享狀態全部在鎖內，log 輸出用快照在鎖外做。

**橫幅不是「開機證明」**（codex 更正）：helper 是被 patch 的 `IsoChunk` 在**第一次執行到受守衛的 callsite** 時才觸發載入的，單純載入 patched `IsoChunk` 不會初始化它；而且 vehicles
迴圈排在兩個 redirect 之前。看不到橫幅只代表還沒有方格走過那兩個 callsite。訊息文字已改為「首次生效」。另外 `<clinit>` 的 catch 原本連 OOM／SOE 都吞，與本檔「Error 必須致命且可見」的契約矛盾，已補 `rethrowFatal`。

**`objectChunkJob` 是 best-effort**（codex 更正命名）：讀的是**該物件自己的 chunk**，不是正在執行載入的那個 `IsoChunk`。若物件掛在錯誤的 square／list 上（本案的可能形態之一），讀到的會是另一個 chunk 的 job。`identityHashCode` 可能碰撞且不可跨重啟視為唯一 ID；`isAddedToEngine()` 是同執行緒下的有效快照，不是與 `entitySet` 線性一致的跨執行緒視圖。

**旋鈕**：`-Dmdc.chunkLoadGuard.enabled=false` 完全回到 vanilla（含原本的凍結行為），免重新部署。

**考慮過並拒絕／延後的其他層級**（審查指出初稿完全沒列，等於讓下一個人重做一次功課）：

| 層級 | 判定 |
|---|---|
| **`ServerCell.Load2` 的 `RecalcAll2()` callsite** | **延後為 W7，比值最佳但不塞進本刀**。`Load2` 的 `RecalcAll2()` 在 offset 37、`loaded2.remove(i)` 在 offset 44——**出隊在可失敗工作的下游，這一個順序就是活鎖的全部成因**，與「是哪個呼叫拋的」無關。改道它等於封掉整個活鎖 class（`doLoadGridsquare` 的例外表三格都不覆蓋事故點，所以任何一個虛擬呼叫拋出都會產生同一個 114 分鐘）。**代價**：單次爆炸半徑大兩三個數量級——整個 cell 的 8×8 chunk 全跳過、`loadVehicles()` 跳過，且 cell 被標記處理完。兩者不是替代品而是不同層：per-object 守衛讓常見情況維持小傷口，`Load2` 守衛保證佇列在任何情況下都排空。**獨立成 W7，不擴大本刀範圍。** |
| `EngineEntityManager.addEntityInternal` | **拒絕**。失效模式其實最好（`addToWorld` 會繼續跑完 containers／ProcessItems／generator，W6 全跳過）且覆蓋所有呼叫端；但語意改動最廣，且該方法是 package-private，helper 必須放進 `zombie.entity` 而非 `zombie.mdc`，違反本專案 helper 全部集中於 `zombie/mdc` 的慣例。 |
| `RecalcAll2` 層 | **拒絕**。嚴格劣於 `Load2`——出隊在 `Load2` offset 44，在 `RecalcAll2` 內捕捉**修不好活鎖**。 |
| `GameServer.main` 層 | 已經存在，而且它就是活鎖的產生器：不做出隊的話捕捉再多都沒用。 |
| 外部 frame 停滯 watchdog | 互補不是替代；代價是全服重啟（50-100 人 session 全滅）。對本類的比值最低，但對**未知**停頓仍值得有。 |

**⚠ 已知殘留**：
1. `BaseVehicle` 那處（offset 457）仍是活的凍結路徑——但依上面的順序論證，它**每個實體最多拋一次**（掉一個 frame，非活鎖）。附帶損害：那一次拋出後 vehicle 停在 `addedToWorld=true`
   而 `createPhysics()`／`parts.addToWorld()` 全沒跑，**且因旗標已設所以永遠不會重試**——一台永久沒有物理與零件的車。比守衛跳過一個 object 更糟，但有界。
2. **新的穩態成本**：修好之後，壞掉的方格從「拋一次然後凍結」變成「每次載入都拋，永遠」。`fillInStackTrace` 在該深度約 1-5 µs，乘上 chunk 載入速率是一筆之前不存在的 CPU 稅。淨值仍遠優於凍結，但心跳的「本區間 +N」就是為了讓運維估得出它的量級。
3. 根因未定位。**不可據此認定此類假死已排除**——但下次命中時 `addedToEngine` 那一欄會直接指出往哪查（見上）。
4. 本刀只擋 `doLoadGridsquare`。主迴圈若因其他未知原因卡死（如 W5 之前的 SOE）仍會靜默凍到下次排程重啟——`Load2` 守衛（W7）與 frame 停滯 watchdog 都是互補而非重複的投資（8/14 那 114 分鐘完全是因為沒有東西在看）。

**驗證**：SmokeCheck——vanilla 前提（三個 owner 各 1 處、`IsoMovingObject` 未自行宣告
`addToWorld`）、兩處改道各一次且原呼叫歸零、**指令總數未變**、`BaseVehicle` 範圍宣告釘死、**`BaseVehicle` 排除前提兩段式**——先釘 `addToWorld()V` 恰委派到 `(Z)V`（未守衛的 callsite 是
`()V`，但旗標邏輯在 `(Z)V`，不先釘住委派就等於驗了一個無關的方法），再釘 `(Z)V` 內
`addedToWorld=true` 唯一、`super` 唯一、賦值在 super 之前，且**存的是 `ICONST_1`**（存 `false` 一樣通過順序檢查卻讓早退永不觸發）。唯一性是 CFG dominance 的窮人版——完整支配分析過重，刻意停在此強度，殘留是「理論上仍可能有繞過旗標的分支」、**位置錨**（改道點之後最近的呼叫必須是 `getSprite()`，釘住是 tile 迴圈而非屍體迴圈——否則計數相同但改到別的 callsite 會全綠）、原體保留（`getSprite`／`getPipedFuelAmount` 數不變**且非零**）、負對照改用**相對 vanilla 的差值**（絕對零會在 PZ 於他處新增同名呼叫時誤報）、主 catch 型別鎖定。行為測試 16 案＋kill switch 模式：替身必拋負對照、守衛吞下、**正向真的入世界**（堵「空 helper」假綠通道）、屍體迴圈多載、**vehicle 不得被吞**（拿掉 `instanceof BaseVehicle` 直通即失敗，讓宣告的範圍邊界變成可執行而非註解）、座標定位（含 `addedToEngine`／identity／jobType 三欄）、**真實 `DebugLogStream` 落地**（堵「刪光 log 仍全綠」——原本所有鑑識斷言只讀 package-private 測試欄位）、logger 丟 `RuntimeException` 不外逃、**logger 丟 `LinkageError` 不外逃**（Probe 原本結構上無法注入 `Error`，那行 `rethrowFatal`
對測試而言是死碼）、**心跳真的印出來**（原本只斷言計數器，哨兵壞掉照樣全綠）、**額度按相異方格**（同一格 50 次只花一格額度、換格仍拿得到）、anomaly 路徑、`Error` 不吞、半初始化 getter（哨兵逐種釘死＋`診斷取值失敗` 計數）、null receiver（兩模式行為不同，各自釘住）、明細額度釘死 `MAX_REPORTS`。kill switch 執行傳 `disabled` 參數讓測試自行斷言旋鈕生效（只看 exit code 的話，property 名稱打錯會變成「把 enabled 版再跑一遍、照樣 exit 0」，降級路徑其實從未被測到）。

**Mutation 實測**（證明新閘不是裝飾，兩者在修正前都會全綠通過）：`catch (RuntimeException)` → `catch (Throwable)` ⇒ `struct FAIL 主 catch 型別鎖定`；刪掉 production log 行 ⇒ `應恰好輸出一行，實得 0`。

### 2026-11-10 42.22.2 對版

**保留，前提部分改變**。`doLoadGridsquare` 三處 `addToWorld` 的前後指令不變（方法差異只有 `getObjects()` 改回傳 `List`、`getBuildingsIntersecting` 多一個 boolean 參數），兩個改道點命中照舊。原版新增一層保護：`ServerMap.preupdate` 把 `ServerCell.Load2()`（42.21 回傳 boolean、42.22 改 void，經 `RecalcAll2` 呼叫 `doLoadGridsquare`）包進 `try/catch (Exception)`，例外時印 `Dropping cell`、`Unload()` 整格並從 `cellMap`／`loadedCells` 拿掉，同一個物件丟例外不會再讓主迴圈每 0.1 秒重撞而凍結。本刀仍有價值：原版是丟掉整格 64 個 chunk（玩家還在附近時下一輪又排進載入、又丟），本刀只跳過那一個物件的 `addToWorld`、整格照常載入。`ChunkLoadGuard` 診斷原本讀 `isAddedToEngine()`，42.22 刪掉了（新增的 `isAddedOrScheduledForEngine()` 會把排程中的也算進去），改成反射讀同名欄位 `GameEntity.addedToEngine`（42.21 的 `isAddedToEngine()` 就是 `getfield addedToEngine; ireturn`），只在診斷 log 路徑讀、失敗計入 `diagFailures`。`ChunkLoadGuardTest` 兩個模式通過。

<a id="2s"></a>
## 2s. 朝向暫存執行緒隔離（W7，server；42.22.2 官方已修，退役）

**事故**：2026-08-13 19:55:03，玩家 Player-A 的雞舍連同旁邊的水桶整組消失。chunk <chunk-A>（方格 <squares of chunk-A>）在重啟後 4 秒載入失敗，被原版的 `Blam + LoadBrandNew`
清空重生：**46,142 bytes → 8,549 bytes**，雞舍、32 隻家禽的完整基因組、`Base.Bucket`
全滅，只剩草地。完整鑑識報告在 `temp/report/incident-2026-08-13-hutch-chunk-blam.md`（`temp/` 已 gitignore，**僅存在於調查者本機**，不隨 repo 散佈；本節已收錄其全部技術結論）。

```
Error loading chunk <chunk-A>
java.lang.RuntimeException: java.lang.IllegalStateException:
    Forward Direction cannot be zero length vector.
  IsoGameCharacter.setForwardDirection(:2827)   ← throw
  IsoGameCharacter.setForwardDirectionFromIsoDirection(:5104)
  IsoAnimal.load(:1536) → IsoHutch.load(:953)   ← 雞舍內的雞在反序列化
  IsoGridSquare.load(:3275/3281)
  IsoChunk.LoadFromDisk → LoadOrCreate(:2353) → LoadChunk(:2332)
  ServerChunkLoader$LoaderThread.run(:70)       ← 背景執行緒
```

**vanilla 缺陷**：`setForwardDirectionFromIsoDirection()` 用一個 **JVM 全域共用**的
`private static final Vector2 tempVector2_2` 當暫存：

先呼叫 `getVectorFromDirection(tempVector2_2)`（① 寫入共用 static），再呼叫
`setForwardDirection(tempVector2_2)`（② 讀回來 normalize()）。

而 `IsoMovingObject.getVectorFromDirection(Vector2, IsoDirections)` 的第一件事是**把 x、y 都歸零**再依方向填回真值。主執行緒（每 tick 為殭屍／動物／玩家呼叫）與
`ServerChunkLoader$LoaderThread` 同時走這段、零同步：一方在歸零空窗期、另一方讀取，就拿到 (0,0)，`normalize()` 長度 0 → 拋例外。

**存檔本身沒有壞**：`IsoDirections.fromIndex(int)` 是 `VALUES[index & 7]`，8 個方向全都有非零向量，存進檔案的方向值不可能產生零向量。失敗純屬競態擲骰——**這是判定
`blam/` 備份可直接還原的關鍵前提**。

**非本專案所致**（三重實證，完整推導見事故報告第五節）：(a) 正式服 jar sha256 `09a80a46…` 與反編譯快照來源逐位元組相同，jar 未被改動；(b) 崩潰路徑上的 `IsoGameCharacter`／`IsoMovingObject`／`IsoChunk`／`IsoGridSquare`／`IsoHutch` 全部不在 loose class 覆寫清單內，直接由 jar 載入；(c) 堆疊上唯一被我方 patch 的 `IsoAnimal`，其 `load()` 經常數池正規化後與原版 411 條指令逐條相同（本 class 四刀全在 `updateStress`／`respondToSound`／`killed`／`updateLOS`）。

**手術**：`FieldGetSwap`（本次擴充為可吃 `GETSTATIC`，原僅支援 `GETFIELD`）在方法內兩處 `getstatic tempVector2_2` 之後各插一個 `INVOKESTATIC ForwardVectorGuard.swap`
——吃掉共享實例、回傳執行緒私有替身。vanilla 方法體只有 8 條指令、無分支無 frame：

```
 0: aload_0 / 1: getstatic tempVector2_2 / 4: invokevirtual getVectorFromDirection
 7: pop / 8: aload_0 / 9: getstatic tempVector2_2
12: invokevirtual setForwardDirection / 15: return
```

`getstatic` 與插入的 `invokestatic` 皆 3 bytes、堆疊 1→1，形狀最單純的一類手術。同一執行緒內 ① 寫和 ② 讀拿到同一個實例，語意與原版逐字相同；跨執行緒互不可見。

**不複製共享實例的內容**（刻意）：站點 ① 之後緊接的 `getVectorFromDirection` 無條件覆寫 x、y，內容不具意義；站點 ② 要讀的正是站點 ① 寫進私有實例的值。複製共享內容反而會把別的執行緒的髒值帶進來。

**移除副作用的耦合核對**：本刀讓該方法不再於共享實例留下值。原版 `tempVector2_2`
類別內共 12 個 `getstatic`（另有 1 個 `putstatic` 在 `static {}` 初始化欄位），本方法佔 2 個，其餘 10 個**逐一核對全部先寫後讀**，無人依賴該遺留值：

| 方法 | 次數 | 用法 |
|---|---|---|
| `processHitDamage` | 2 | `.set(wielder 座標)` → `getVectorFromDirection(tempVector2_2)` |
| `renderlast` | 4 | `getNameCoordForPlayer`／`getNameCoords` 填入後才讀 `.x`/`.y` |
| `isObjectBehind` | 1 | `.set(this 座標)` |
| `isBehind` | 1 | `.set(chr 座標)` |
| `updateMovementStatistics` | 2 | `.set(this 座標)` → `distanceTo(tempVector2_2)` |

SmokeCheck 把類別內 `getstatic` 總數釘在 12——TIS 新增任何讀者都得重新做這份核對。

**範圍界定（刻意不做的部分）**：全 log 保留期共 **67 次**同一例外，落點統計：

| 落點 | 次數 | 外層處理 | 後果 |
|---|---|---|---|
| `IsoAnimal.load` ← `IsoHutch.load`（chunk loader 執行緒） | 1 | `Blam + LoadBrandNew` | **整塊 chunk 抹除** |
| `VirtualZombieManager.createRealZombieAlways`（主執行緒） | 66 | `IngameState.UpdateStuff` try | 掉一個 tick，無資料損失 |

後者走的是 **`IsoDirections.TEMP`** 這條**獨立**競態（`ToVector()` 直接回傳共用 static
實例，呼叫端接著 `temp.x += rand; temp.y += rand; temp.normalize()`），本刀不涵蓋。`IsoDirections` 是全遊戲高流量核心 enum，爆炸半徑與本刀不同級，待本刀上線觀察後另案評估。

**`ThreadLocal` 有界性**：vanilla 只有一個 static-final `ServerChunkLoader`，其 constructor
只建立**一條**固定 `LoaderThread`（`ServerChunkLoader:34`、`ServerMap:823`），不是逐 chunk
起執行緒——故每條長生命週期執行緒各持有一個 8 bytes 的 `Vector2`，不隨 job 累積。helper 的 `<clinit>` 也只建立 supplier 與 `ThreadLocal` 本身，`Vector2::new` 要到各執行緒首次 `get()` 才執行。

**驗證閘**（SmokeCheck 11 項，含 3 項真開執行緒的行為 smoke）：

- vanilla 前提：方法體全序＝8 條指令；`getstatic tempVector2_2` 恰 2 次；**兩個 `invokevirtual` 的 owner/name/desc 各鎖 1 次**
- 手術後：全序＝兩組 `getstatic → swap → invokevirtual`；swap 改道 x2 且 getstatic 保留 x2；**兩個 `invokevirtual` 目標未被動到**
- 負對照：`IsoGameCharacter` 其餘方法零 swap 改道
- 耦合鎖：類別內 `getstatic` 總數＝12 且手術前後一致
- helper 行為：回傳非 null 且不是傳入實例／同執行緒兩次回同一實例／**跨執行緒回不同實例**

其中兩項 `invokevirtual` 目標鎖是 codex 審查抓出的 fail-closed 缺口：`matchOpcodeSeq`
只比 opcode 是 operand-blind 的，PZ 若保留相同 opcode 形狀與兩個 `tempVector2_2` 讀取、只把 call target 換掉，原本的全序閘仍會全綠，違反「任何方法改寫都讓建置失敗」的契約。同輪另修 `Patcher.FieldGetSwap` 的 compact constructor，把 opcode 封死為 GETFIELD／GETSTATIC
——誤傳 PUT 會對「已被消費的值」插入 helper，而那類 bytecode 不保證 verifier 會攔住。

**全類別爆炸半徑實證**：正規化常數池後比對原版與修補版的完整 javap，**零指令被刪除、恰好新增兩條 `invokestatic ForwardVectorGuard.swap`**，其餘差異全部是 `ldc`↔`ldc_w` 編碼互換與隨之位移的 offset。

**無重入**（`ThreadLocal` 私有實例在兩站點之間不會被同執行緒覆寫的依據）：兩個站點之間只有 `getVectorFromDirection(Vector2, IsoDirections)`，它是 static 純 switch 無回呼；其內部呼叫的 `getForwardIsoDirection()` 全樹**僅一處宣告**（`IsoObject:1920`，零覆寫），`setForwardIsoDirection(IsoDirections)` 也只有 `IsoObject` 與 `IsoGameCharacter` 兩處（全樹 grep 實證，非臆測）。另外 `setForwardDirection(Vector2)` 只把 `dir.x`／`dir.y`
複製進 `this.forwardDirection`，**不保留參照**，故私有實例不會被別名進角色狀態。

**降級分析（helper 若載入失敗會怎樣）**：這是本刀最危險的假想面——patch 自己變成毀存檔的來源。結論是**不會**：`NoClassDefFoundError`／`LinkageError` 屬 `Error`，而
`IsoChunk.LoadOrCreate` 的失敗分支是 `catch (Exception var7)`，**攔不到 Error**。因此 helper 缺席時例外會穿透 `LoadOrCreate` → `LoadChunk`，`Blam()`／`LoadBrandNew()`／`BackupBlam()` 一個都不會執行，直接打死 `ServerChunkLoader$LoaderThread`——**吵鬧的停止載入，而非安靜的大規模抹除**。且此情境已被三道閘擋在上線前：build 的
manifest 完整性守門（dist\java 任何 class 未登記即中止）、install.sh 的 fail-closed
payload preflight、以及開機健檢（驗證清單 11a）。

**效能**：`setForwardIsoDirection`／`setForwardDirectionFromIsoDirection` 全樹 48 個呼叫點，且**沒有角色的 per-tick 無條件呼叫路徑**（render loop 那幾處是 `IsoMannequin`，走 `IsoObject` 版不經本方法）——本方法只在轉向、spawn 與載入時被呼叫。`ThreadLocal.get()` 相對原版 `getstatic` 約多 1–2ns，在此頻率下不可量測。

**沒有計數觀測**（刻意）：本 helper 是唯一會被多執行緒同時呼叫的 helper，靜態計數器本身就是競態；且驗證訊號現成且更強——見部署後驗證清單第 11 項。

**沒有 kill switch**（刻意，偏離 W4-1／W5／W6 慣例，故在此說明理由）：那三刀都會**改變行為**（併包改變送出批次、守衛吞掉例外、捕手跳過入世界），旋鈕的價值在於「懷疑是它造成的就先關掉，不必整包 uninstall」。W7 不同——它是**語意保持**的：全類別 javap 多重集合比對證明零刪除、僅新增 2 條指令，且同執行緒行為與原版逐字相同。更關鍵的是，本刀的「關掉」等同於**把共享 static 換回去，也就是把毀存檔的競態放回來**；提供這種旋鈕是提供一把傷害自己的刀。真要退場就是 `uninstall.sh`（整包），那才是正確的粒度。唯一無法被旋鈕挽救的情境（helper 載入失敗）也不需要旋鈕——見上方降級分析，那是吵鬧的執行緒死亡而非資料損失。

### 2026-11-10 42.22.2 對版（退役）

**官方已修，退役**。42.22.2 的 `setForwardDirectionFromIsoDirection` 改成 `setForwardDirection(getVectorFromDirection(new Vector2()))`（javap：`new Vector2`／`invokespecial <init>` 後直接傳入，方法內零 `getstatic tempVector2_2`），主執行緒與 `LoaderThread` 不再共用暫存，競態不存在（漂移 0 != 2）。`ForwardVectorGuard`、PatchConfig 的 FieldGetSwap、SmokeCheck 的 W7 前提／手術後斷言、耦合鎖與跨執行緒行為 smoke 一併刪除，SmokeCheck 改釘「退役前提」（零 `tempVector2_2` 讀取、`new Vector2` ×1）；`IsoGameCharacter` ClassPatch 留給 W34、W88。復活：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/ForwardVectorGuard.java patcher/src/SmokeCheck.java build.ps1`。

<a id="2t"></a>
## 2t. chunk 寫入閘（W8，server）

**事故家族**：正式服累計 **43 個 chunk** 因 `SANITY CHECK FAIL`（CRC／長度不符）在載入時被 vanilla 的 `Blam + LoadBrandNew` 抹除重生，累計損失 ~143KB 玩家建造資料，且持續發生（8/14 單日 8 筆）。實案：玩家 Player-B 的基地箱子（chunk <chunk-B>，28,401→5,470 bytes，8/14 03:38）。與 2s 的 Player-A 案**進同一條毀滅路徑，但成因不同**——W7 治不了這族。

**鑑識定案（三個關鍵事實）**：

1. **載入側完全無辜**：43/43 筆 log 的 `load=` 等於對磁碟檔自算的 body CRC、`save=`
   等於檔案 header 欄位——遊戲讀到的就是檔案裡的東西，SanityCheck 是正確地偵測到「檔案真的壞了」。損毀發生在**寫入磁碟的那一刻**。
2. **兩種簽名**：A 組 16 筆 header CRC=0＋len 正確＋body 完整自洽（被捕捉在 `Save()`
   尾端「回填 len」與「回填 crc」相鄰兩行之間的狀態）；B 組 27 筆 header CRC 屬於別份 body（寫檔與重填撕裂）。A 組資料 100% 可救（改寫 header 8 bytes 後還原）。**42.21 起佔位值改變**：`Save(ByteBuffer,CRC32,Z)` 的 header CRC 佔位由 `putLong(0L)` 改為
   `putLong(-1L)`（len 佔位仍是 0，之後才回填），所以 42.21 的「回填前被撕裂」會是 CRC=-1（`0xFFFFFFFFFFFFFFFF`）而非 0。判讀 BLOCKED log 與 `blamguard/` 傾印時，CRC=-1 也屬 A 組，不要當成 B 組的垃圾值。
3. **正常 chunk 的 CRC 都是好的**（抽樣 25/25 相符）——這不是系統性「不寫 CRC」，是個案級的寫入競態。

**根因狀態：機制未定罪**（誠實記錄，防止未來重查）：
- ~~載入側共用 static（`sliceBufferLoad`/`crcLoad`）競態~~ → 43/43 逐位元組對帳證偽；
- ~~`ChunkSaveWorker` 池化 buffer 與 `AddHotSave` 重填競賽~~ → 簽名完美吻合，但 hot-save
  入列點被 `!GameServer.server` 閘死（`IsoChunkMap.updateInternal`），伺服器不走；
- 現行首嫌：`ClientChunkRequest.Chunk` **跨玩家共用 static 物件池**的 pending-write 與重填競賽（`ServerChunkLoader$SaveLoadedTask.save` 寫 `chunk.bb` 時，同一實例可能被重新入列填另一份資料）——未逐行證實。
- **W4-1 交互**：W4-1（8/13 17:09）上線後發生率 0.30→0.80 筆/重啟（2.7 倍；樣本僅
  10 次重啟且 8/14 為異常日）。W4-1 是否為放大器未定案；本閘的 BLOCKED stack 會直接指認寫入路徑，比關刀對照更快得到答案（使用者決策：W4-1 照跑）。

**閘門設計（不依賴根因）**：所有 chunk 寫檔收斂到 `IsoChunk.SafeWrite`——在唯一的橋上驗證，不論上游誰弄髒的。**快照 → 驗證 → 放行/擋下**：

1. 活 buffer 複製進執行緒私有陣列（關閉驗證與寫入間的 TOCTOU——驗過的位元組就是寫入的位元組）；
2. 驗 header len == 實際長度、header CRC == body 自算 CRC（`Save()` 正常收尾時兩者必然成立，不符＝100% 上游損毀，**零合法誤判空間**）；
3. 通過 → 把驗證過的快照交給 vanilla `SafeWrite`（鎖／sanityCheck／目錄建立全走原版）；
4. 失敗 → **跳過寫入**（磁碟保留上一版好檔案）＋前 10 筆帶完整 stack 的 BLOCKED log（兇手路徑蒐證）＋損毀 buffer 傾印 `blamguard/`（上限 16 份，檔名帶序號防同毫秒覆蓋）＋`ChunkChecksum.setChecksum(wx,wy,0)` 使下輪存檔的 CRC 比對必然不符而重寫。

**重試語意的誠實界定**（codex 審查修正——「保證自癒」是過度宣稱）：
- **仍載入的 chunk**（SaveLoadedTask 路徑、定期存檔）：live IsoChunk 還在世界裡，下輪 `SaveWorldEveryMinutes` 週期重新序列化＋checksum 已歸零 → 必然重寫。真自癒。
- **unload／quit 的最終存檔被擋**：`SaveUnloadedTask.release()` 隨後把 IsoChunk 交給
  reuser、記憶體內容不可恢復——**該 chunk 回退到上次成功落盤的版本，沒有重試**。損失上限＝上次成功存檔以來的變更（正常節奏 ≤ SaveWorldEveryMinutes=30 分）。對照組是 vanilla 把損毀 buffer 寫進磁碟 → 下次載入 Blam → **自上古以來的一切全滅**。回退 30 分鐘 vs 全滅，仍嚴格更好，但要知道它不是零損失。
- **刻意不做 A 簽名 header 修復**：物件池重用下 body 可能屬於別塊 chunk，補上正確
  CRC 等於把跨 chunk 汙染合法化成能通過驗證的檔案。拒寫是唯一保守正確的選擇。

**掛點（安全關鍵）**：redirect 三個呼叫端而非 hook `SafeWrite` 內部——它的
`new FileOutputStream(outFile)` 建構當下就 truncate 舊檔，內部攔截來不及保住上一版。全 jar 恰 **5 個** SafeWrite 呼叫點（SmokeCheck census 釘死，新增即建置失敗）：

| 呼叫點 | 處置 | 理由 |
|---|---|---|
| `IsoChunk.Save(Z)` ×2 | **改道** | 伺服器世界存檔主路徑 |
| `ServerChunkLoader$SaveLoadedTask.save` ×1 | **改道** | chunk 出貨存檔路徑（首嫌所在） |
| `ChunkSaveWorker.WriteQueuedSave` ×1 | 不改 | 唯一入列點 `AddHotSave` 被 `!GameServer.server` 閘死（SmokeCheck pin） |
| `WorldGenerate` ×1 | 不改 | 只寫首次生成 chunk（method-local buffer），寫壞也沒有玩家資料可失 |

**取捨（誠實記錄）**：
- 跳過寫入 = 該 chunk 磁碟版本暫停在上一版，直到下次內容變更觸發重寫。「舊而有效」勝過「被 Blam 全滅」，且 checksum 歸零保證必然重試。
- 閘門攔不住「buffer 被**完整地**填成另一塊 chunk 的自洽資料」（header 無座標欄位）——已觀測 43 筆全是不自洽型，全數會被攔下；該殘餘情境窄得多。
- verify 對 len≤17 回 MALFORMED：空 body 的 CRC=0 會與 crc 欄位 0 假相符，必須先擋（這同時攔下「truncate 後零位元組寫入」的檔案抹除情境）。

**失敗紀律**（codex 審查後精確分層）：
- **不可寫 buffer（null／非 heap array）＝各模式一律拒寫**：vanilla 對它的行為是「FileOutputStream 建構先 truncate 舊檔、之後才炸」＝把好檔案換成空檔。拒寫是唯一不毀檔的選項，observe 的「零行為改變」在毀檔面前讓位。
- **守衛內部故障（buffer 已確認合法後的 RuntimeException）＝fail-open 回退 vanilla**
  ——守衛的 bug 不得癱瘓全部存檔。
- **log／傾印基礎設施的 RuntimeException 與 LinkageError 一律吞下**（W6 教訓），不得外逃進存檔路徑。

`MODE` 三態：`-Dmdc.chunkWriteGuard=0` 停用（零開銷 passthrough）／`1` enforce（預設）／`2` observe——照常驗證＋log＋傾印但一律寫入活 buffer。**observe 的兩個誠實限定**：log 印 `FLAGGED` 而非 `BLOCKED`（沒有擋任何東西）；`blamguard/` 傾印是驗證當下的快照，實際落盤的活 buffer 之後仍可能被改動，兩者不保證相同。成本：CRC32 硬體加速 ≤64KB ~30µs，最壞 200 塊/s 佔單核 <1%。

**驗證閘**（SmokeCheck 19 項，codex 審查後補強 5 項堵 false-green）：verify 四情境行為 smoke（自洽→OK、**A 組實案簽名→CRC_MISMATCH**、len 竄改→LEN_MISMATCH、截斷→MALFORMED）＋resolveMode 四值＋**safeWrite 本體執行級 smoke 三條決策路徑**（損毀 buffer 靜默擋下＋checksum 歸零實測、null buffer 拒寫、自洽 buffer 真的委派
vanilla——測試環境必拋＝到達寫入路徑的證明）；vanilla 前提（兩方法 SafeWrite/
setChecksum 計數＋**setChecksum 先於 SafeWrite 的順序鎖**、census 總數 5＋**逐類分佈**堵新舊呼叫點互抵、hot-save 閘 **getstatic→ifne 方向鎖**、格式 offset **語境鎖**（17→CRC32.update、5→ByteBuffer.position，非僅常數存在））；手術後改道到位＋原呼叫歸零；負對照（排除條件鎖到精確簽名 `Save(Z)V`，其他 Save 多載也受檢；SafeWrite 本體無遞迴）。

**歷史損失的還原路線**（另案執行）：A 組 16 筆改寫 header CRC 後即可還原（Player-B 案優先）；B 組 27 筆 body 可能為撕裂混合體，需逐筆分析不可批次。還原一律在閘門上線後進行——否則還原完可能再被同一缺陷吃掉。（2026-08-14 18:11 已執行：A 組 16/16 全數還原成功，含 Player-B 基地 <chunk-B>。）

### 2026-11-10 42.22.2 對版

**重新錨定**。42.22.2 把伺服器存檔的寫檔集中到新的 `private static ServerChunkLoader.writeChunk(ClientChunkRequest$Chunk)`：`new CRC32` 算整個 buffer → `getChecksumIfExists` 不同才 `IsoChunk.SafeWrite` → `setChecksum`。`SaveLoadedTask.save()` 與 `SaveUnloadedTask.save()`（卸載存檔，42.21 走 `IsoChunk.Save(Z)`）都在 `synchronized (IsoChunk.WriteLock)` 內呼叫它，`SaveLoadedTask.save` 不再有 `SafeWrite`（漂移 0 != 1）。改道點從 `SaveLoadedTask.save` 搬到 `writeChunk`（新開 `ServerChunkLoader` ClassPatch，命中 1，其餘指令不變），全 jar `SafeWrite` 仍恰 5 個（IsoChunk 2／ChunkSaveWorker 1／WorldGenerate 1／ServerChunkLoader 1），`IsoChunk.Save(Z)` 與 42.21 逐指令相同、照舊改道 ×2；卸載存檔改走 `writeChunk` 後也由同一個改道點涵蓋。

**歸零重試的時序改變**：`writeChunk` 先 `SafeWrite` 再 `setChecksum(本次 buffer 的 CRC)`，與 42.21 相反；helper 擋下時歸零的 checksum 會被原版蓋成「沒寫進磁碟的壞 buffer」的 CRC。下一輪乾淨序列化的 bytes 必然不同，dedup 照樣放行重寫；bytes 完全相同代表同一份壞資料，dedup 跳過等於再擋一次，磁碟仍是上一版。SmokeCheck 的順序鎖改成：`Save(Z)` 先 `setChecksum` 後 `SafeWrite`、`writeChunk` 先 `getChecksumIfExists` 再 `SafeWrite` 最後 `setChecksum`，PZ 再改就紅。

**格式前提**：`IsoChunk.Save(ByteBuffer,CRC32,Z)` 的版本常數 249→251，該方法其餘指令逐條相同（header 的 debug byte、版本 int、len int、crc long 版面不變），helper 的 offset 不用改，SmokeCheck 的常數改成 251。

**載入側的缺口**：42.22.2 的 `ServerChunkLoader$LoaderThread.run` 改成 `chunk.LoadChunk(wx, wy, threadSave.getPendingChunkData(wx, wy))`（javap：`run` 內 `IsoChunk.LoadChunk(IILjava/nio/ByteBuffer;)Z` 恰 1，第三個參數緊接在 `SaveChunkThread.getPendingChunkData` 之後）。`getPendingChunkData` 在 `taskLock` 下找存檔佇列裡或存檔執行緒正在處理（`currentTask`）的同座標存檔工作，呼叫它的 `copyChunkData()`；`SaveLoadedTask` 與 `SaveUnloadedTask` 的 `copyChunkData` 都是 synchronized、已 release 就回 null，否則走 `ServerChunkLoader.copyData`＝`ByteBuffer.wrap(Arrays.copyOf(bb.array(), bb.position()))`：position 0、limit＝長度的私有副本，bytes 就是 `writeChunk` 交給 `SafeWrite` 的那段 `[0, position)`。不會拿到序列化到一半的 buffer：`SaveLoadedTask` 的 buffer 在入列前已由主執行緒 `SaveLoadedChunk` 序列化完、經 `taskLock` 發布；`SaveUnloadedTask` 由 synchronized 的 `serialize()` 序列化一次後快取，載入執行緒與存檔執行緒互斥。這份 buffer 不經寫入閘：若它是寫入閘會拒寫的損毀資料，原版 `LoadFromBuffer` 在 `SanityCheck.checkLength／checkCRC` 拋例外，`LoadChunk` 接著依序 `setChecksum(wx, wy, 0)`、`Blam`、`LoadBrandNew`，重生的 chunk 下一輪存檔會通過寫入閘、蓋掉磁碟上最後一份好檔。

**做法（第四個改道點）**：新開 `ServerChunkLoader$LoaderThread` ClassPatch，把 `run` 那個 `invokevirtual IsoChunk.LoadChunk` 同形改道成 `invokestatic ChunkWriteGuard.loadChunk(IsoChunk,int,int,ByteBuffer)Z`（命中 1，其餘指令不變）。helper 只呼叫原版 `LoadChunk` 一次，第三個參數由 `loadSource` 決定：buffer 為 null 或模式 off 照原樣；否則以寫入側同一個 `verify(array, limit)` 驗證，不通過就記 log（`BLOCKED|FLAGGED <種類> source=pendingLoad`，與寫入側共用前 10 筆帶 stack 的額度）、傾印到 `blamguard/`（共用 16 份上限）、`pendingFlagged` 加一（心跳多這個欄位）；enforce 再 `setChecksum(wx, wy, 0)`（與原版載入失敗、寫入側擋下相同：下輪存檔必然重寫，客戶端快取比對也不會誤用舊 CRC），並以 null 呼叫原版 `LoadChunk`＝改讀磁碟上一版好檔（磁碟沒有檔就是原版的 `LoadBrandNew`），與寫入側擋下時保留上一版的語意一致；observe 照原樣傳。沿用 `-Dmdc.chunkWriteGuard`。驗證本身的 RuntimeException（例如非 heap buffer）算 anomaly、照原樣傳；log／傾印／checksum 的例外不外拋；原版 `LoadChunk` 的例外原樣穿透。

**為什麼不會誤判正常的 pending buffer**：原版載入側的 header 判斷是 `checkLength(len 欄位, limit)`＋`checkCRC(crc 欄位, CRC32(array[17, limit)))`，任一不符就經 `SanityCheck.log` 拋 RuntimeException（javap 實證，SmokeCheck 釘住）；`verify(array, limit)` 對 limit > 17 是同一個判斷，原版另有同判斷的純函式 `IsoChunk.validateByteBufferHeader`。行為測試對 20,000 筆隨機突變（header 位元、body 位元、截斷、尾端多出位元組）逐筆比對 `verify` 與 `validateByteBufferHeader`，全部一致。所以 helper 只會拒絕原版本來就會 Blam 的 buffer：這一刀把「Blam＋重生」換成「讀磁碟上一版」，不會把原版能載入的 pending 資料換成舊檔，也就不會發生「誤判→載入舊版→舊狀態蓋掉佇列裡較新的存檔」。limit ≤ 17 的 buffer `verify` 一律拒絕；正常收尾的 `Save` 不會產生這種 buffer（header 後一定有 body），原版讀 body 時也會越界失敗。

**殘餘風險**：(1) 擋下後，存檔佇列裡那份工作照樣會執行。`SaveUnloadedTask` 寫的是同一份快取序列化，寫入閘同樣擋下，磁碟與載入的版本一致。`SaveLoadedTask` 寫檔時讀的是 `chunk.bb` 本身，若複製與寫檔之間它被別人改過（共用池撕裂，W9 私有池就是在堵這個），可能「載入時的副本壞、寫檔時的 buffer 好」：磁碟寫進較新版、記憶體裡是較舊的磁碟版，之後的存檔會用舊狀態蓋掉那次較新的存檔，損失是兩版之間的變更；原版在同一情境是 Blam＋重生，損失全部。(2) buffer 被完整填成別塊 chunk 的自洽資料時 header 驗不出來，與寫入側同一個盲區。

**驗證**：SmokeCheck 加 7 項：原版前提（`run` 的 `LoadChunk` 恰 1 且吃 `getPendingChunkData` 的結果；`getPendingChunkData`→`copyChunkData`→`copyData` 與它的版面；`LoadChunk` 失敗後 `setChecksum(0)`→`Blam`→`LoadBrandNew` 的順序與 `LoadOrCreate` 的讀磁碟分支；載入側 header 判斷與拋例外）、手術後 `run` 只換掉那一個呼叫、`LoaderThread` 其他方法零改道、helper 結構。W60 的退役前提原本釘「`LoaderThread` 不出貨」，改釘「出貨的 `LoaderThread` 零 `AnimalLossProbe` 呼叫」。`build.ps1` [7/10] 在 SmokeCheck 之後以 enforce／observe／off 三個 JVM 跑 `ChunkWriteGuardLoadTest`：原版負對照（五種損毀樣本：crc 0、crc -1、header 屬於別份 body、len 欄位不符、截斷，原版 `SanityCheck` 都拋、`validateByteBufferHeader` 都是 false）、隨機突變等價、正常 buffer 在每個模式都原樣送進且不被改動、損毀 buffer 在 enforce 換成 null 並歸零 checksum、observe 與 off 原樣照傳、計數。真 `LoadChunk` 不在測試裡跑：`IsoChunk` 是 final，不能做替身子類；失敗路徑的 `BackupBlam` 會在存檔目錄的 `blam/` 寫錯誤檔並複製原檔，成功路徑要世界狀態。`loadChunk` 本身只是一行轉呼叫，由 SmokeCheck 釘結構。

<a id="2u"></a>
## 2u. 存檔管線隔離（W9，server）

**根治刀**。W8 閘上線首晚攔下 8 筆損毀寫入（零資料損失），現行犯證據把根因從「嫌疑」推進到「定罪」：

- **8/8 呼叫堆疊一致**：`SaveChunkThread → SaveLoadedTask.save`（`IsoChunk.Save(Z)`
  直接路徑零事件）；
- **8/8 簽名一致**：len 欄位正確、CRC 欄位＝0（3 筆）或垃圾值（5 筆）——與歷史
  43 筆（A 組 16＋B 組 27）同款兩簽名；
- **機制**（bytecode 實證）：`Save(ByteBuffer,CRC32,Z)` 的 header 指紋用**呼叫者傳入的
  CRC32** 計算；序列化入口 `SaveChunkThread.addLoadedJob` 傳入的是**單一共用實例**
  `SaveChunkThread.crc32`。兩執行緒同時序列化：對方 `reset()` 插在我 `update` 與
  `getValue` 之間 → 指紋 **0**（A 組）；`update` 交錯 → **垃圾**（B 組）。body/len
  由各自執行緒完整寫入 → **len 恆正確**——與 8/8 觀測相容的唯一機制（buffer 竊用假說解釋不了 len 恆正確，且 unpack 雙重歸還路徑經全 jar 普查證實為死碼）。
- **並行序列化實證**：`QueuedSaveAll` 走 `GameServer$1`（shutdown hook 執行緒），與主迴圈的 `ServerCell.update → saveChunk` 同時進 `addLoadedJob`——歷史 blam 集中在重啟窗口（0.8 筆/重啟）由此解釋。運行中爆發（21:50、22:15 兩波與 `growing
  ByteBuffer` 擴容事件同叢集）的第二執行緒未逐一指認；本刀不依賴指認——任何並行呼叫者都被 ThreadLocal 隔離。
- **第二處同款競態**：`SaveLoadedTask.save()` 的去重比對四連讀外層
  `ServerChunkLoader.crcSave` 共用實例，而 save() 可在 SaveChunkThread 與
  LoaderThread（經 `saveNow`——載入前沖存檔，`LoaderThread.run` 偏移 214 實證存活，非死碼）並行——污染 ChunkChecksum（去重誤判＝陳舊跳寫；客戶端校驗錯亂＝重送，疑與黑邊案「crc 恆 0」同根）。

**三刀**（helper：`zombie/mdc/ChunkSaveIsolation`，全部只動存檔管線）：

1. `addLoadedJob` 的 GETFIELD `crc32` → `headerCrc`（ThreadLocal）——指紋競態根絕；
2. `SaveLoadedTask.save()` 的 GETFIELD `crcSave` ×4 → `dedupCrc`（ThreadLocal）——去重競態根絕；
3. `getChunk`／`getByteBuffer`／`releaseChunk`（addLoadedJob 租用＋例外歸還、release() 歸還）→ 私有化——存檔管線徹底退出 `ClientChunkRequest` 的全域 static
   共用池（`freeChunks` private static／`freeBuffers` **public** static，與 N 條
   PlayerDownloadServer WorkerThread、RequestZipListPacket.parse 共用）；同時關閉
   W8 的理論盲區（池雙發同一 buffer 時「完整重填成別塊 chunk 的自洽資料」可通過
   CRC 驗證——私有化後此路徑物理上不存在）。

**私有化語意（codex 對抗審查後收緊為 exactly-once）**：Chunk 殼**不入池**——每次
new（vanilla update() 用無同步的 savedChunks ArrayList 歸還，主迴圈與 shutdown hook
並行 updateSaved 時同一 task 可被 release 兩次；入池殼會被二次出租＝在私有池內復刻本刀要根絕的競態。順帶：這也揭露 vanilla 全域池本就有同款雙重歸還孔，可能是運行中爆發的第二機制）。buffer 歸還走 `synchronized(c)` 原子摘取（雙重 release
第二次拿到 null＝no-op）；私有 buffer 池有界（≤256 顆軟上限＋單顆 ≤256KB，超限丟 GC——vanilla 全域池無界，`sendLargeArea` 的 clear() 經普查為死碼從不執行）。

**驗證閉環**：W8 的 `flagged` 計數器是現成 A/B 儀表——本刀生效後 flagged 應歸零；不歸零＝機制另有分支，用 BLOCKED stack 續查。W8 不拆，永久保險絲。

**Kill switch**：`-Dmdc.chunkSaveIsolation=0` 完全停用（helper 原樣委派回共用實例／共用池——off 路徑的 bytecode 就是 vanilla 呼叫，SmokeCheck 釘保真）。

**驗證閘**（SmokeCheck 15 項＋獨立 JVM off 測試；codex 對抗審查後補強 4 項）：行為 6（headerCrc 跨緒相異／dedupCrc 分族／機制錨——共用 CRC32 遭外部 reset→0、疊 update→垃圾的最小重演／私有池 fresh-shell＋buffer 重用／隔離定義——全域池計數不變／**雙重歸還冪等**——release 兩次只入池一次）＋結構 9（vanilla 前提三方法形狀、**耦合鎖全 jar 版**——兩顆 CRC32 的讀者全 jar 普查總數＝已釘位置數（硬編類別清單掃不到新增 nestmate，codex 修正）、**序列化者清冊**——全 jar SaveLoadedChunk 恰 2＋逐類分佈、手術後 **swap 緊鄰性**（GETFIELD 之後必須緊接 helper）＋改道歸零、SaveChunkThread 負對照、helper off 路徑 bytecode 保真）；build 步驟 9d 以
`-Dmdc.chunkSaveIsolation=0` 獨立 JVM **真的執行** off 分支（CRC identity、全域池同一性 marker 驗證、私有池零使用——off 分支不該首跑於事故現場）。

**未涵蓋（誠實界定）**：`PlayerDownloadServer.update` 的發送序列化仍用共用 buffer 池（其 CRC32 為 per-connection 且僅主緒＝分析上安全）——發送方向若有池污染，客戶端
CRC 檢查會擋下並重新請求，不落盤；黑邊／重送觀測歸 W4-1 戰場。`saveNow` 的佇列重排（同 chunk 新舊存檔順序可顛倒）與 `run()` 例外路徑的 task 洩漏是兩個獨立的
vanilla 缺陷，影響小、暫不動刀，記錄於此供 TIS 回報。

### 2026-09-28 42.21 對版

**CRC 兩刀退役（官方已修）**。42.21.0 把存檔管線所有共用 CRC32 拿掉，改成每次呼叫
`new CRC32()` 的區域變數，執行緒之間沒有共用實例可競爭：

- 欄位：42.20.4 的 `ServerChunkLoader.crcSave`、`SaveChunkThread.crc32`、`IsoChunk` 的
  static `crcLoad`／`crcSave` 在 42.21 全部不存在（`javap -p` 對照）。
- `SaveChunkThread.addLoadedJob`：42.20.4 在 offset 35 `getfield crc32`；42.21 在 32 `new CRC32`、39 `astore_3`，43 `SaveLoadedChunk(Chunk,CRC32)` 傳的就是這個區域實例。
- `SaveLoadedTask.save()`：42.20.4 在 22／32／64／95 四次 `getfield ServerChunkLoader.crcSave`；42.21 在 18 `new CRC32`、25 `astore_3`，之後的 update／getValue 都讀區域變數。
- `IsoChunk.Save(ByteBuffer,CRC32,Z)` 仍只用參數傳入的 CRC32 回填 header，呼叫端給區域實例＝header 指紋沒有共用狀態。

所以 `addLoadedJob` 的 `crc32 → headerCrc` 與 `save()` 的 `crcSave → dedupCrc ×4` 兩個同形替換一併刪除（目標欄位已不存在），helper 的兩個 ThreadLocal 也拿掉。命中數：`SaveLoadedTask.save`
5→1（只剩 W8 的 SafeWrite 改道）、`addLoadedJob` 4→3、`release()` 維持 1。首次生效橫幅從
`headerCrc` 移到私有池的 `getChunk`，上線驗證仍是 `grep ChunkSaveIsolation` 看到「首次生效」一行。

**第三刀（私有池）保留**。42.21 的 `ClientChunkRequest` 兩個全域 static 池（`freeChunks`／`freeBuffers`）與 `SaveChunkThread.update()` 都沒變：`update()` 仍用欄位
`savedChunks` 逐一 `release()`、整個方法沒有鎖。主迴圈（`ServerMap.postupdate → updateSaved`）與 shutdown hook（`QueuedQuit → QueuedSaveAll → SaveAll` 輪詢 `updateSaved`）同時跑時，同一個 task
可能被 release 兩次，全域池就會把同一顆殼／buffer 租給兩個主人（其中一個可能是發送端的
WorkerThread）。W8 攔得住不自洽的寫入，攔不住「buffer 被完整重填成別塊 chunk 的自洽資料」；私有池讓這條路徑不存在，成本近乎零。

**SmokeCheck 改釘**：刪除 crc32／crcSave 前提、全 jar 耦合鎖、swap 緊鄰性與 CRC 行為 smoke；新增「退役前提」（`addLoadedJob`／`save()` 各 `new CRC32` ×1，`ServerChunkLoader`／`SaveChunkThread`／`SaveLoadedTask`／`IsoChunk` 零 CRC32 欄位——TIS 退回共用實例即紅，復活兩刀用 `git checkout 8d2bee8`）與「之三存在理由」（`update()` 無鎖且讀 `savedChunks`、`ClientChunkRequest` 兩池仍為 static——TIS 加鎖或改成 per-instance 池即紅，重新評估之三）。`save()` 加負對照：零 `ChunkSaveIsolation` 呼叫。build 步驟 9d 的 off 路徑測試只剩三個池 helper。

**驗證閉環不變**：W8 `flagged` 在 42.21 應恆 0；不為 0 代表還有官方修正與私有池都沒涵蓋的機制，看 BLOCKED stack。

### 2026-11-10 42.22.2 對版

**私有池保留**。`addLoadedJob` 的 `getChunk`／`getByteBuffer`／`releaseChunk` 前後指令不變（差異只有尾端入列改成 `addTask`、例外路徑 `ZLogger.write(Throwable)`）。`SaveLoadedTask.release()` 變成 `synchronized`、歸還前先設 `isReleased = true`（給新的 `copyChunkData` 判斷），但不讀它就歸還；`SaveChunkThread.update()` 仍用無鎖的 `savedChunks` 逐一 `release()`，雙重 release 照樣會把同一顆 buffer 還給全域池兩次，私有池仍需要。我們的 `releaseChunk` 在 `release()` 的鎖內執行，和 `copyChunkData` 互斥。42.22.2 新增的 `SaveUnloadedTask.serialize()` 向全域池租殼（`SaveLoadedChunk` 呼叫者 2→3），但 `serialize`／`release` 同為 `synchronized`、歸還後把 `chunkData` 設 null＝恰好歸還一次，不改道。存檔 dedup 的 `new CRC32` 從 `SaveLoadedTask.save` 移到 `writeChunk`，SmokeCheck 的退役前提跟著改看 `writeChunk`，census 改成 3 並釘住 `SaveUnloadedTask.release` 的 synchronized 與清 `chunkData`。`ChunkSaveIsolationTest`（off）通過。

<a id="2v"></a>
## 2v. 抑噪第 8 項—— toxic log 改道

**根因**：MOD PSR（Plysken Solar Revolution）在每個遊戲分鐘（~2.5 真實秒）無條件呼叫
`IsoBuilding.setToxic(false)` 遍歷所有 powerbank，導致建築毒氣狀態隨機刷新。server 的
`GameServer.sendToxicBuilding` 每次變動都廣播給全部 63 人。抑噪前 15.41 小時／8 session 實測：**164,176 行毒氣訊息／全 console 360,669 行 ＝ 45.5%**（逐 session 35.5%–80.8%、17–25 個相異座標），淹沒真正的錯誤。**按 `(frame, building, value)` 去重只能消除 19.8%**——`(frame,building)` 組合
96,451 個只出現一次、30,982 個兩次，主體是同一 building 每 2.5 秒跨 frame 反覆送，不是同 frame 重複。

**為什麼只攔 log、不動封包**：client 的 `WorldRegionToMetaGrid.lambda$updateSquares$0` 自己計算「該室內有 activated generator」並本地標記 `toxic=true`，**不通知 server**。若 server 端做去重來減少廣播，會把玩家鎖在會扣血的毒氣室裡——client 認為有毒而 server 說沒有，結果玩家進去直接扣血但看不到警告。這是本項最有價值的知識：server 的 `isToxic` 只是「上次送了什麼」的殘影，不是真實狀態。**只有攔 log 才是安全的**。

**手術**：`zombie/network/GameServer` 的 `sendToxicBuilding (IIZ)V`，offset 11 的
`INVOKESTATIC zombie/debug/DebugLog.log:(Lzombie/debug/DebugType;Ljava/lang/String;)V` 改道
`zombie/mdc/LogFilter.logType`，expectedHits = 1。訊息由 offset 6 的 `invokedynamic makeConcatWithConstants`
組成（BSM recipe = `Send Toxic Building at [ \u0001 , \u0001 Toxic: \u0001 ]`），座標與 boolean 都是變數→ 必須 `startsWith`，不能 `equals`。

**為什麼安全**：

- **method-scoped**：`GameServer` 全 class 有 21 個同 descriptor 的 `DebugLog.log` 呼叫點，本方法內恰 1 個。其他 20 個呼叫點保持原版。
- **廣播封包不動**：`sendToxicBuilding` 的 putInt 序列、`udpEngine.connections` 廣播路徑完全保留。所有玩家仍會收到最新的毒氣狀態——不是斷網，只是 console 安靜。
- **client 端狀態不變**：client jar 完全未動，`receiveToxicBuilding` 照常執行。

**已知代價**：server console 少了一條「client 還在收廣播」的 liveness 訊號。該訊號的對稱項在 client
端 `GameClient.receiveToxicBuilding` 的 `Receive Toxic Building at [ ... ]` 仍在，本 patch 未動。

**SmokeCheck 斷言**：vanilla 前提（恰 1 個 `DebugLog.log(DebugType,String)` ＋封包段 `PacketType.send` 存在）／手術後（改道 ×1、原呼叫歸零、`send` 與 `putInt` 數量與 vanilla 相同）／負對照（全 class
21→20 保持 vanilla、helper 恰 1）。

---

<a id="2w"></a>
## 2w. 食材重量記憶化（**實測後決定不啟用 `on`，維持 observe**）

> **退役（2026-09-02）**：本刀（`InventoryItem.getExtraItemsWeight` 的 `CreateItem`
> 改道）已移除。observe 實測收益僅 0.06–0.18%，「永不啟用 `on`」既已定案，留著 observe 只是白背一個 patch 表面與每次更新的重驗成本。復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

**浪費**：`InventoryItem.getExtraItemsWeight ()F` 對 `extraItems` 内每個 fullType 字串完整建構一個 InventoryItem，只為讀 `getActualWeight()` 就丟棄。單次建構含 `ScriptManager.FindItem`（兩次
hash、miss 退化為 moduleList 線性掃描）＋`Item.InstanceItem`（codeLen=4064 ＞ FreqInlineSize=325
故永不 inline）＋4 個 ArrayList＋10 次 `Translator.getText`＋`synchWithVisual`＋`ConfigureItemOnCreate`，保守估 ~1.6-2.0 KB 配置、1.5-5 µs。

**頻率**：`Moodle.Update` 的 HEAVY_LOAD 分支（無節流）→`ItemContainer.getCapacityWeight`
→`IsoGameCharacter.getInventoryWeight`→`getUnequippedWeight`／`ItemContainer.getContentsWeight`
**相互遞迴走訪整棵巢狀背包樹**，每玩家每 tick 一次。2026-08-16 jstack 46 樣本命中 2 次。

**無法死工消除**：`IsoGameCharacter.updateInternal` 有兩個 `Moodles.Update` callsite——`:9103` 在
`GameClient.client` 為真時、`:9129` 在 `!client` 分支——vanilla 刻意讓 dedicated server 跑。HEAVY_LOAD 被 `calculateBaseSpeed`（減速）、`Fitness.reduceEndurance`、`testDefense`、`getClimbingFailChanceFloat` 消費，是 server 權威 gameplay。

**手術**：`zombie/inventory/InventoryItem` 的 `getExtraItemsWeight ()F`，offset 35 的
`INVOKESTATIC zombie/inventory/InventoryItemFactory.CreateItem:(Ljava/lang/String;)Lzombie/inventory/InventoryItem;`
改道 `zombie/mdc/ItemWeightMemo.createItem`，expectedHits = 1。Helper 新檔 `patcher/game/zombie/mdc/ItemWeightMemo.java`。

**三態旋鈕** `-Dmdc.itemWeightMemo`（class 初始化時讀一次，改值需重啟）：

- **`observe`**（預設，第一版唯一上線的模式）：完全不保留任何 InventoryItem 實例。`SEEN` 只存字串，且只收「通得過五道門的型別」——因為只有它們在 on 模式下真的進得了 CACHE。`hits` = 重複且可快取的呼叫數（＝**啟用 on 之後真正會命中的次數**）、`misses` = 首見且可快取的型別數、`uncacheable` = null
  或被門擋下的呼叫（on 模式下每次仍會重新建構，**不計入命中率**）、`vanillaNsAvg` = 原版單次建構耗時。**行為與原版逐位元相同**。（第二輪 review 抓到早期版本把 null 與被門擋下的型別也算 hit，會讓唯一的上線決策依據灌水，已修正。）
- **`on`**：命中即回傳共用實例。**尚未經正式服量測驗證，預設不啟用**。
- **`off`**：純轉發。

**factory 恰好呼叫一次**：`createItem` 切成三段（呼叫前觀測／原版 factory／呼叫後觀測），factory
不在任何 try 之内。前後兩段各自吞 `RuntimeException | LinkageError`。拋例外時不重跑 factory（避免 `Rand.Next`、`initialiseItem` 的 Lua OnCreate、MOVEABLE 的 script 寫回執行兩次）。

**`on` 模式的五道門**（`cacheable`）：非 null 且 `scriptItem != null`／`getLuaCreate() == null`（`Item.InstanceItem:1916-1918` 的 Lua 回呼）／`getItemConfig() == null`（`:1915` 的 `ConfigureItemOnCreate`
→`ItemConfig.ConfigureEntityOnCreate`）／`!isItemType(MOVEABLE)`／`!hasComponents()`。**MOVEABLE 是三方 review 抓到的實質風險**：`Item.InstanceItem:1801-1805` 對 MOVEABLE 執行
`this.actualWeight = moveable.getActualWeight()`，寫回共享的 script 單例，而所有 `Moveables.<sprite>`
共用同一份 script。**第五道門用 vanilla 自己的判斷**：`Item.InstanceItem:1909` 無條件呼叫
`GameEntityFactory.CreateInventoryItemEntity`，而它內部正是以 `itemScript.hasComponents()` 決定要不要
`createEntity`（GameEntityFactory.java:114-117），所以拿同一個謂詞當門，跳過建構就不會漏掉任何 ECS
component 建立／連接。

**`on` 模式的已知行為差異**：全域 RNG 序列位移（命中時少抽的 `Rand.Next` 至少兩次——`createItemInternal:139`
的 id、`InstanceItem:1911` 的 OutfitRNG 種子；實際次數依型別分支增加：KEY 的 keyId、CLOTHING／ALARM_CLOCK_CLOTHING
的 palette、MAP 的 pickRandom、RADIO 的 setRandomChannel）。PZ MP 非 lockstep（server 權威＋client 預測），故不 desync，但抽樣序列不同。不做補抽補償（次數隨分支而異，猜錯更糟）。

**共用實例的安全性**：`getExtraItemsWeight` 內該區域變數（slot 3）只被 `IFNULL` 與兩次
`getActualWeight()` 讀取，迴圈下一圈即覆寫，從不逃逸——由 SmokeCheck 的 `extraWeightNoEscape`
語境指紋鎖住（factory 結果緊接 `ASTORE`、該 slot 恰 3 次 ALOAD 且消費者僅那三處）。

**不做 null 負快取**：`InventoryItemFactory.createItemInternal:113` 找不到 script item 時印 `Couldn't find item`
並回 null，那是「有 recipe 引用不存在的 item」的訊號；快取 null 會讓它只出現第一次、也讓 mod 之後補註冊時永遠取不到。`nullResults` 計數追蹤它。

**SmokeCheck 斷言**：vanilla 語境指紋（恰 1 個 `CreateItem(String)` ＋2 個 `getActualWeight()` ＋零逃逸——factory 結果緊接 `ASTORE`，該 slot 只被 1 次 `IFNULL` 與 2 次 `getActualWeight` 讀取，共 3 次 ALOAD）／手術後（改道 ×1、原呼叫歸零、真指令總數與 vanilla 相同 = 1:1 替換）／負對照（全 class 5→4 保持 vanilla、`createCloneItem` 未被動到、helper 恰 1）／helper 契約（factory 委派恰 2 處 = off 純轉發＋phase 2，無第三處重試路徑）／五道門各恰一次。已用 mutation test（把 21／5／3 改成錯值）確認這些斷言真的會紅。

**實測結論（2026-08-17，observe 樣本窗 4 個 session／累計 uptime 9.68 小時，截至 11:12）——不啟用 `on`，收益不足以承擔風險**。樣本窗以記憶化實際生效的 session 為界（`01-28` 首次生效 01:30:50 起，含 `04-04`／`04-53`／`06-12`；**不是** PSR 統計那個 15.01 小時凍結窗——後者從 `20-04` 起算，當時這把刀還沒部署）。四個 session 的週期行給出三個關鍵量：

- **命中率**：`hits/(hits+misses)` = 99.997%（如 `attempts=4194304 hits=4194250 misses=54 types=54`），`uncacheable=0`、`nullResults=0`、`overflow=0`、`anomalies=0`。五道門在真實流量下沒擋掉任何東西，型別集合只有 25–54 個。
- **呼叫速率**：兩種算法都做。(a) 相鄰週期行的 `Δattempts / Δt` ＝ **328–732 calls/s**（中位約 520）；(b) 全期下界＝已印出的 attempts 總和 9,437,184 ÷ 9.68 h ＝ **271 calls/s**（各 session 重啟歸零、未達 2^20 的殘餘未計入，故為下界；比 (a) 低是因為含開服初期的低負載時段）。
- **原版單次建構**：`vanillaNsAvg` 隨樣本增加收斂到約 **2.1 µs**（首次取樣 2521 ns 偏高，後續 1980–2239）。

於是收益區間 = `271 × 2.1 µs` ≈ 0.57 ms/s 到 `732 × 2.5 µs` ≈ 1.83 ms/s，相對主迴圈單核預算（10 fps ⇒ 1000 ms/s）約 **0.06%–0.18%**，換算 **0.006–0.018 fps**。而 `on` 的代價是上面「已知行為差異」整段（全域 RNG 序列位移）＋**首次真正執行共用實例路徑**——observe **不走** memo 命中分支（`MODE == MODE_ON` 才查 `CACHE`；observe 只做一次
`SEEN.containsKey` 後照常呼叫 factory），所以 `anomalies=0` **完全沒有演練過共用實例**。風險遠大於 0.18% 的上限，維持 observe／或轉 `off`。

**方法教訓（值得記）**：命中率是比例、不是收益。99.997% 支撐「快取會命中」，不支撐「值得啟用」——絕對收益必須是「命中率 × 呼叫速率 × 單次成本」，缺了速率這一項就會把一把 0.1% 的刀當成主要優化機會。與 W3-2 ECS memo 同構（審查全綠、實測淨劣化而撤刀）：**只有量測證明有收益**。

**第二個方法教訓：樣本窗不可互借。** 這段結論第一版寫「14 小時 observe 數據」——那是從同一天
PSR 統計的凍結窗（`20-04` 起算、15.01 小時）借來的，但兩者的起點完全不同：PSR 從 `20-04` session 起算（該 session 起
`coverage REMOVE` 帶 `bank=` tag），而這把刀是 `01-28` session 才生效（橫幅 01:30:50）。前三個 session 根本沒有它。**每個 patch 的樣本窗必須用它自己的「首次生效」訊號界定**（本專案每把刀都有開機橫幅，就是為此），不能沿用同一天其他分析的時間範圍。對照組亦同：`18-12` 之所以能當 PSR 1.71 的對照，是因為實測它 0 筆帶 tag。

**`on` 期無法自帶對照組**（設計限制，先記下）：`vanillaNs` 只在 cache miss 走 factory 那條路累加，而 `on` 模式下 miss ≈ 型別數（數十次）且還須同時撞上 `(attempts & TIMING_MASK)==0` 才取樣，故 `vanillaSamples` 幾乎必為 0、`~vanillaNsAvg` 會印 0。日後若真要驗證 `on`，對照基準只能用
observe 期的歷史值 2.1 µs 去比 `on` 期的 `memoNsAvg`，不能期待同一份 log 自帶兩側數據。

---

<a id="2x"></a>
## 2x. 卡讀條根治（W10，server）

> **W10-A 退役（2026-09-28，42.21.0 官方已修）**：`NetTimedActionPacket.processServer` 兩處改以 `act.write` 送出（javap offset 81／142 `aload_3`），`Action.write／parse／copyFrom` 也無條件帶 playerId，initial Accept／Reject 都能被
> client 認領。B 刀（Lua 建構子保險絲）與 D1 保留，見本節末「2026-09-28 42.21 對版」。

**症狀**：MP 玩家的進度條走到 100% 後停住，動作動畫繼續 loop（「小人不停操弄手部」），成品不產出，被消耗的 input item 維持綠色 job 標記；且該玩家**後續所有排隊動作一起堵死**（`ISTimedActionQueue` 是單頭序列，head 不彈出則全塞）。玩家長期回報三種情境：製作、搬移家具後無法製作、以及「吃／閱讀／製作隨機發生」。社群普遍的處置是重開遊戲。

**正式服實證**（2026-08-23，單一 session 的 `server-console.txt`）：

| Lua 建構子 | 該行程式碼 | 命中 | 對應玩家回報 |
|---|---|---|---|
| `ISMoveablesAction.lua:308` | `item:getWorldSprite()`（`mode == "place"`） | 6 | 「鐵桶搬移後無法製作」 |
| `ISReadABook.lua:492` | `SkillBook[item:getSkillTrained()]` | 3 | 「閱讀」 |
| `ISEatFoodAction.lua:298` | `item:getContainer() or ...` | 3 | 「吃」 |

三者的例外訊息都是 `attempted index: <getter> of non-table: null`，stack 一致：

```
se.krka.kahlua.vm.KahluaThread.tableget:1430
Lua(Vanilla).new(ISReadABook.lua:492)
se.krka.kahlua.integration.LuaCaller.protectedCall:109
zombie.core.NetTimedAction.parse                    ← 中斷在這裡
zombie.network.packets.INetworkPacket.parseServer:55
zombie.network.PacketTypes$PacketType.onServerPacket:967
zombie.network.GameServer.mainLoopDealWithNetData:1611   ← 被 catch 吞掉
zombie.network.GameServer.main:909
```

同 session 另有 21 筆 `SyncItemFieldsPacket.parse:383` 的
`NullPointerException: InventoryItem.hasSharpness() because "item" is null`——同源不同封包（不造成卡讀條，但會讓物品狀態不同步）。

### 根因：兩個 vanilla 缺陷疊乘

**缺陷 1——靜默的 null 穿到 Lua**。`InventoryItem` 在封包中以「容器 ID＋item ID」傳輸：

`PZNetKahluaTableImpl.loadInventoryItem(ByteBufferReader, IConnection)` 先解析 `ContainerID`、再讀 itemId，容器存在才回 `getItemWithID(itemId)`，否則回 null。

容器找不到、或容器內沒有那個 itemId → **回 null，不 log、不拒絕**。該 null 成為
`NetTimedAction.parse` 組出的 `arguments[]` 的一員，餵進 Lua 的 `<Type>.new(...)`，而那些建構子第一件事就是索引它 → Kahlua 拋 `RuntimeException` → **穿過名為 protected 的
`protectedCall`** → `parse` 中斷 → `processServer` 從未執行 → server 既不回 Accept 也不回
Reject。諷刺的是 vanilla 本來就寫好了失敗處理，只是例外繞過了它：

`NetTimedAction.parse` 對 `protectedCall` 的回傳本來就有處理：不成功或第一個回傳值為 null 時，把 `action`
設為 null 後返回。這條路徑存在，但例外讓它到不了。

**缺陷 2——回覆封包帶錯 state**。`javap` 對真實 jar（`NetTimedActionPacket.processServer`）：

```
 51: aload_0 / 52: getAction / 55: astore_3      ← act 存進 slot 3
 60: aload_3 / 61: getstatic Accept / 64: setState   ← act.setState(Accept)   設在 act
 81: aload_0                                     ← this  ✘
 84: invokevirtual NetTimedActionPacket.write
142: aload_0                                     ← Reject 分支同病  ✘
145: invokevirtual NetTimedActionPacket.write
```

`this.state` 自 parse 起恆為 `Request`，所以該方法送出的初始 Accept／Reject 回覆實際上都是
Request。結果是 **initial Request rejection 無法讓 client 的 `ActionManager.isRejected` 成立**。已接受 action 在 `ActionManager.update` 中因 `perform()==false` 產生的後續 Reject 是從正確的
action 物件序列化，不受此缺陷影響。同 codebase 的 `ItemTransactionPacket.processServer` 也是寫對的對照（offset 25/59 直接 `this.setState`，44/78 再 `this.write`）。

### 為什麼 client 端一道自癒都沒有

| 機制 | 位置 | 為何失效 |
|---|---|---|
| `finished()` | `BaseAction.java:175` | 要求 `!waitForFinished`，而 `LuaTimedActionNew.start:129` 在 MP 一律設 true → 完成訊號只能來自 server |
| `hasStalled()` | `BaseAction.java:76` | 要求 `lastTime < 0` 或 `currentTime < 0`；卡住時 time 停在 `maxTime`（正值）→ 恆 false |
| 30 分鐘 timeout | `ActionManager.java:117` | 只把項目移出清單、**不設 Done/Reject**；而 `isDone:136`／`isRejected:128` 都有 `!actions.isEmpty()` 前綴 → 清單清空後兩者同時 false ＝從「等 30 分鐘」升級為「永久」 |
| `isUsingTimeout` | `ISReadABook:22`／`ISResearchRecipe:25` | 回 false → 連移出清單都不會發生 |

對照組：`TransactionManager.isDone:381`／`isRejected:377` **沒有**那個 `!isEmpty()` 前綴，空 stream 的 `allMatch` 回 true ⇒ 撿東西那條約 20 秒後會自動 `forceComplete`。`ActionManager` 就差這一個前綴。

### 手術（兩刀，皆 redirect；純 server 端路徑）

| 刀 | 掛點 | 改道 | 效果 |
|---|---|---|---|
| B | `NetTimedAction.parse` 內唯一的 `LuaCaller.protectedCall`（javap offset 167） | → `NetTimedActionGuard.protectedCall` | 攔下 `RuntimeException`，回一個 `isSuccess()==false` 的 `LuaReturn`（`LuaReturn.createReturn(new Object[]{FALSE, msg})` → `LuaFail`），讓 vanilla 既有的 `action = null; return;` 真正被走到 |
| A | `NetTimedActionPacket.processServer` 的兩處 `write`（offset 84／145） | → `NetTimedActionGuard.write` | `action == null`（即 vanilla reject 分支的判別條件）時把 state 補成 `Reject` 再送出 → client `isRejected` 成立 → `forceStop()` → queue 解除堵塞 |

**兩刀是「與」關係**：只有 B → Reject 送出去仍是 Request state；只有 A → `parse` 已中斷、`processServer` 根本沒被呼叫。缺一刀對玩家實測的症狀都是零效果。

**為什麼 client 不需要任何 patch**：`LuaTimedActionNew.update:93-98` 已經有完整的
`isDone → forceComplete` / `isRejected → forceStop` 邏輯，只是從來沒被觸發過。我們只要讓
server 把正確的封包送出去，client 就會自己解除。

### 語意邊界（刻意不做的事）

1. **不猜、不代找那個 null 的 `InventoryItem`**。猜錯會消耗錯誤材料或憑空產出成品。本刀的語意是「把靜默的永久卡死變成有聲的失敗」——玩家看到動作中斷可重試，而非無限讀條。item 為何是 null（容器不同步／被前一步消耗）屬上游問題，由 helper 的診斷 log 蒐證後另案處理。
2. **不介入 accept 分支**。`Action.write` 在 `state == Accept` 時**不寫 playerId**，而 client 的
   `ActionManager.setStateFromPacket:244` 要靠 playerId 比對認領封包（`IDShort.id` 預設 0，對不上真實 onlineID）→ 補正 Accept 的 state 只會改變線路內容、拿不到任何好處。修它需要改 `Action.write`／`parse` 的線路格式，而該類 **client 與 server 共用**，單邊修改會讓對側讀錯位元組。副作用是 `maxTime == -1` 的動作進度條仍為 `POSITIVE_INFINITY`（體感問題），但 A+B 之後它不會再永久卡（Done 或 Reject 必有一個到達）。
3. **不介入 `!isConsistent` 那條 reject 路徑**。該路徑的 `getAction()` → `Action.copyFrom` 會對
   null player 呼叫 `PlayerID.set` 而先行 NPE，是獨立的既有問題，維持 vanilla 行為。

### 守門

SmokeCheck 十條，其中兩條是「本刀該不該存在」的結構事實：

- **A 刀存在理由**：vanilla 的 `processServer` 中 write 兩處 receiver 皆 `this`、setState 兩處皆非 `this`。**TIS 修好這個 bug 時該條會紅**——提醒撤刀，而不是讓兩份修正疊加。
- **B 刀著力點**：vanilla 的 `parse` 內存在 `ACONST_NULL → PUTFIELD action` 序列（本刀不新增失敗語意，只是讓既有路徑可達）。
- catch 型別鎖定 `RuntimeException`（`Error` 必須穿透，與 W6 同紀律）、helper 的 `write` 委派恰 1 次且**不在 try 範圍內**（診斷失敗不得改變線路行為）、兩處改道後真指令數與 vanilla
  相同（1:1 同形替換）、以及相對 vanilla 的 class-wide 差值負對照（`NetTimedAction` 只少一個
  `protectedCall`、`NetTimedActionPacket` 只少兩個 `write`）。

行為測試 `NetTimedActionGuardTest` 跑三個模式（出貨組態＋兩個 kill switch），自驗 argv 與
helper 實際旗標相符——property 名稱打錯會炸在測試裡，不會默默把 enabled 版跑三遍假綠。

**kill switch**（分離以便二分定位）：`-Dmdc.netTimedActionGuard=0`（B）／`-Dmdc.netTimedActionState=0`（A）。

### 驗證閉環

部署後 server log 應從「`Lua(Vanilla).new(...)` 例外 ＋ 玩家卡讀條」轉為「`[MinidoracatJavaPatch][NetTimedAction] lua ctor failed type=<Type> nullArgs=<i/j>` ＋`reject sent` ＋ 玩家看到動作中斷可重試」。`anomalies` 必須恆 0。`nullArgs` 是「某個建構子參數已反序列化為 null」的直接指紋；它能定位 action type 與參數位置，但**不能區分**是 container 解析失敗或 itemId miss。要區分兩者仍須在 `loadInventoryItem` 加觀測。

**建議回報 TIS**：`loadInventoryItem` 靜默回 null ＋ Lua 建構子無 null 守衛 ＋`protectedCall` 未攔 `RuntimeException` ＋ `processServer` 對錯物件設 state，四者疊起來就是「client 無限等待」。附 `ItemTransactionPacket` 作為同 codebase 的正確對照即可。

### 2026-09-08 校正：W10-D 僅處理 request 解析失敗，撤除 D2 座標救回

正式服曾記錄 `NetTimedAction` 封包在 `PZNetKahluaTableImpl.loadComponent` 拋 NPE：`GameEntityManager.GetEntity(netID)` 回 null 後仍直接 `getComponent`。這發生在
`NetTimedAction.parse` 的 `actionArgs.load`，早於 Lua 建構子；例外離開 parse 後，原版不會執行 `processServer`，因此沒有 Accept／Reject。這是 W10 原始兩刀以外的另一個入口。已有 Lua pcall 失敗則可能本來就回 `isSuccess()==false`；不能把所有卡讀條都歸因於 B 刀的
`RuntimeException` 捕手，也不能把 `caught=0` 當成沒有其他故障。

**本輪保留 D1、撤除 D2**：

| 邊界 | 現行行為 |
|---|---|
| `NetTimedAction.parse` 頭部 | `beginParse(this)` 清上一包原因，將上下文綁在本次 packet |
| 該方法唯一的 `actionArgs.load` | `loadArgs` 只在有效 parse 上下文且 `args && stateFix` 時攔 `RuntimeException`，清空半成品參數並留下失敗原因；`Error` 穿透 |
| 既有 `protectedCall` 改道 | 有解析失敗原因就不呼叫 Lua 建構子，回失敗結果，讓 vanilla 設 `action=null` |
| W10-A `write` 改道 | `action=null` 時序列化正確 Reject；原因只供同一 packet 使用，並在 write **之前**取用即清，write 拋錯也不留殘餘 |
| 共用 `PZNetKahluaTableImpl` | 完全不改、不出貨 loose class；`StatePacket` 等其他使用者維持原版（2026-10-01 起 W51 為觀測重新出貨：type 17 查不到動物時記一行，解析結果不變，見 [2bo](#2bo)） |

`-Dmdc.netTimedActionArgs=0` 關 D；`-Dmdc.netTimedActionState=0` 關 A 時 D 也直通。沒有正確 Reject 出口就不得吞解析例外。B 刀的 `netTimedActionGuard` 開關仍獨立。這只涵蓋 `actionArgs.load` 的失敗，不是整個 `parse` 的萬用 catch。

**D2 撤除理由**：舊版把 netID 解成座標，挑玩家附近唯一帶相同 component 的物件。距離與唯一性都無法證明它就是原物件；原目標消失後，另一件物品仍可能通過。且改道位於共用 decoder，影響面超過 timed action。故刪除整個 `loadComponent`／座標救回入口，不保留 fallback。本刀讓失敗變得明確，**不修復搬移過的製作台身分，也不保證重試一定成功**。

**驗證**：真 jar 類別的缺 component request → partial args 清空 → 建構子不執行 →
回覆 bytes 為同 action/player id 的 Reject；同一 packet 隨後解析正常請求不受污染。另驗缺 parse 上下文時仍原樣拋錯、原因不跨 packet、write 例外清狀態、`Error` 穿透。四組態＝出貨／B off／A off／D off。共用 decoder 負對照仍拋原版 NPE，不會選替代物件。

**線上判讀**：`argsFailed` 是被處理的解析失敗、`argsRejected` 是跳過建構子的次數；`reject serialized cause=` 只證明回覆已序列化，**不是 client 已收到／動作已恢復的證據**。解析失敗 log 列 `connectionPlayers`，不把同機多人連線的第一位玩家冒充發送者；`anomalies` 應為 0。新版本的正式服驗收尚未完成，不宣稱修後成功率。

**2026-09-10 精準診斷**：解析失敗行另列 action `type/name`；只有原版
`loadComponent` 本身拋 NPE、table 是原版實例且 buffer 已讀滿 long＋short 時，才以絕對讀取記錄 `componentRef=wire netId=… componentId=… readerPos=…`。其餘回 `componentRef=unavailable`，包含沒有 stack 的 fast-throw、自訂 table 與截斷資料。不改 buffer position／limit／byte order，不查找或替換任何 entity／component，也不改 Reject 行為。SmokeCheck 鎖住原 decoder 十位元組欄位順序與無 catch 的回傳鏈；真 decoder 測試涵蓋
heap／direct、唯讀 slice、不同 byte order 與未知例外。**wire 身分不是目前世界物件存在的證據**。

TIS 草稿：`docs/report/2026-09-07-tis-timed-action-followups.md` R1／R3，**尚未提交**。

### 2026-09-28 42.21 對版

- **A 刀退役**：42.21 原版 reject 分支已由 `act` 序列化 Reject（官方修法與本刀相同）；`processServer` 內的
  `NetTimedActionPacket.write` 呼叫點不復存在（改道命中 0）。刪除 `NetTimedActionGuard.write`、`takeCause`、`-Dmdc.netTimedActionState`，`NetTimedActionPacket.processServer` 只剩 W10-C 的 1 個改道（expectedHits 3→1）。
- **B／D1 保留並與 A 解耦**：`loadInventoryItem` 靜默回 null、`loadComponent` 對缺席 entity 直接 NPE、`LuaCaller.protectedCall` 不攔例外，三者在 42.21 逐位元未變（`parse` 命中 3/3、方法 SAME）。D 刀以前以 `ARGS_GUARD && STATE_FIX` 啟用（沒有 A 就沒有正確 Reject 出口）；42.21 原版就是正確出口，改為只看
  `-Dmdc.netTimedActionArgs`。失敗原因的生命週期改為「`beginParse` 清空、`loadArgs` 設定、`protectedCall`
  取用即清」，`parse` 走完後不留任何上下文。
- **log 變化**：`reject serialized cause=` 行隨 A 刀移除（原版送 Reject 不經 helper）；解析失敗仍由
  `args parse failed`／`lua ctor failed` 逐筆記錄。heartbeat 節拍改為每 2048 次 `parse`：`parses caught argsFailed argsRejected suppressed anomalies guard args`。
- **驗證**：`NetTimedActionGuardTest` 三組態（出貨／B off／D off）。缺 component 的 Request 在 D 刀下 parse 走完、不呼叫建構子，接著執行 dist 內的真 `processServer`（只替換 RakNet 送出端），擷取到恰 1 包、bytes 為同 action／player id 的 Reject。SmokeCheck 改釘「`processServer` 的 write 與 setState 兩處 receiver
  皆為 act」（TIS 退回 `this.write` 時紅＝重估 A 刀）與「processServer 不經 `NetTimedActionGuard`」。
- 復活 A 刀：`git checkout 8d2bee8 -- <檔案>`（PatchConfig／NetTimedActionGuard／SmokeCheck／測試／build.ps1）。

### 2026-11-10 42.22.2 對版

- **B／D1 保留，掛點不動**：`NetTimedAction` 整個 class 與 42.21 逐方法相同（`parse` 命中 3/3：`beginParse`＋`protectedCall`＋`actionArgs.load`），`loadInventoryItem`／`loadComponent` 與 Lua 保險絲的前提照舊。變的是 `Action` 的玩家欄位：`PlayerID playerId` 改成 `ConnectionPlayer player`，wire 上只剩一個 short——客戶端送本機玩家 index（0–3），伺服器以 `connection.getPlayerAt(index)` 解析，再把 id 改成那位玩家的 onlineID；Reject 回送時寫 onlineID（比 42.21 少一個 index byte）。
- **共用 decoder**：`PZNetKahluaTableImpl.load(…B)` 改成帶巢狀深度的 `load(…BI)`（深度達 256 拋 `lua table nesting exceeded`），舊方法刪除；W51 的錨點跟著改（[2bo](#2bo)）。D 刀改道的 `load(ByteBufferReader,IConnection)V` 簽名不變，新的深度例外同樣是 `RuntimeException`，照樣由 `loadArgs` 攔下、走原版 Reject。
- **驗證**：`NetTimedActionGuardTest` 四組態（出貨／B off／D off／W51 off）。測試封包的玩家欄位改送 index 0、parse 時帶擁有該玩家的擷取連線；原版 `processServer` 恰送 1 包 Reject，bytes＝封包頭 3＋action id、state、onlineID 共 4。

<a id="2y"></a>
## 2y. 動物聲音排序活鎖捕手（W11，server）

**事故**：2026-08-23 19:25:45 起（W10 部署後第一晚，與 W10 無關——stack 全程不經
NetTimedAction 或任何 mdc helper），`IngameState.updateInternal` 拋
`IllegalArgumentException: Comparison method violates its general contract!`（TimSort），stack：`BaseAnimalSoundManager.update:45` ← `CollisionManager.resolveContactsInternal:367`
← `IsoWorld.updateWorld:3340` ← `IngameState.updateInternal:1508`。19:25–21:47 斷續
1411 次後**惡化為每幀必炸**：A 段（封包處理）活著（聊天正常、連得上），B 段每幀中斷
→ `updateManagers()`（`ActionManager`／`TransactionManager`）永久跳過 → **全服卡讀條、撿不起物品、「時間停止」**。frame 照推進（frameNo++ 在炸點前）所以看門狗不救；唯一止血是重啟（graceful 收得進去——console 指令執行在 `:957-971`，炸點 `:1508` 之後）。

**vanilla 缺陷（兩層疊乘）**：

1. **比較器違反契約**：`compare` 每次呼叫都現場重算
   `FMODParameterUtils.getClosestListenerDistanceSquared`，且用 `>`／`<` 手寫三態——
   NaN 與任何值比較皆 false → 回 0（「相等」），違反遞移性（NaN「等於」所有人，但其他人彼此有大小）。TimSort 偵測到不變量被破壞即拋 IAE。無 listener 時回
   `Float.MAX_VALUE` 是一致的，所以**唯一能炸的輸入就是 NaN 座標**。
2. **炸後活鎖自我強化**：`update()` 的 `characters.clear()` 在 sort **之後**（javap：sort offset 19、clear offset 116+）。sort 一拋 clear 即跳過，清單永不清空，stale／已 despawn 動物參照永久滯留 → 之後每幀重炸。這解釋了正式服「19:25 偶發 → 21:47 每幀」的惡化曲線。

**觸發背景（非缺陷方）**：圈養農場 50–80+ 隻動物（<pen-1> 老鼠場、<pen-2> 兔場）高密度碰撞＋Cleaner 舊版每分鐘批次 `animal:remove()`×20（時間對齊：19:25:03 最後一批清除 → 19:25:45 首炸，間隔 42 秒）。但 `remove()` 是合法公開 API，vanilla 自己的
despawn 走同一路徑——**修 Cleaner 只能降頻，缺陷本體在 vanilla**。NaN 的精確生成點（動物側 vs listener 側）尚未定罪，由本刀的診斷 log 蒐證。

**手術**：`update()V` 內唯一 `ArrayList.sort(Comparator)V` callsite（offset 19）redirect →
`AnimalSortGuard.sort`（3B→3B、堆疊 2 進 0 出不變）。helper 語意：

- 正常路徑直接委派（逐指令等價）
- TimSort 拋 IAE → 吞下、計數、掃清單記 NaN 座標動物、**不排序直接返回**——聲音優先級退化一幀（清單每幀重建，無害），`update()` 走完 → `clear()` 執行 →
  **活鎖鏈條斷開**
- **只攔 IAE**（TimSort 契約違反的精確型別）；其他 RuntimeException 與 Error 穿透維持 vanilla（與 W6/W10 同紀律）
- 診斷：`nanAnimals=0` 但仍炸 ＝ NaN 在 listener（玩家）側——後續根因的黃金判別
- 部分排序狀態不回滾：TimSort 就地排序拋出時清單半排，該清單僅供「取前 N 近發聲」，無持久影響

**刻意不做**：不重刻排序語意（快照 key 排序）——那要假設比較器意圖，TIS 改語意時會默默錯位；捕手對任何比較器實作都成立。

**守門**：SmokeCheck 六條——vanilla 前提（update 內 sort 恰 1）、**順序錨**（sort 先於
clear；TIS 把 clear 移進 finally 或 sort 前時此條紅，提醒重估本刀）、手術後 1:1、catch 型別鎖 IAE、委派恰 2 處（off 直通＋on）、class-wide 差值負對照。行為測試兩模式（on/off）：等價／IAE 攔下／非 IAE 穿透／Error 穿透。

**kill switch**：`-Dmdc.animalSortGuard=0`。

**驗證閉環**：事故複現條件下（農場動物回升＋Cleaner 清除）console 應出現
`[MinidoracatJavaPatch][AnimalSort] contract violation caught size=... nanAnimals=...`
而**不再**出現 `IngameState.updateInternal> Exception thrown`（該 stack）；全服不卡讀條、不需重啟。`anomalies` 恆 0。


<a id="2z"></a>
## 2z. 車輛 DB chunk 索引一致性守衛（W12，server；42.22.2 官方已修，退役）

**事故**：2026-08-23～24 正式服連續三輛車在卡車／仍坐車斷線／21:58 crash 後不可見；`vehicles.db` 列與 blob 都仍在，但 header 的 `wx,wy` 與 `x,y` 自相矛盾：

| id | script | x,y | 錯誤 wx,wy | 正確 wx,wy |
|----|--------|-----|------------|-------------|
| 152 | `84mercLWB4` | <x>,<y> | <chunk-v1> | <chunk-v2> |
| 64 | `92nissanGTR` | <x>,<y> | 0,0 | <chunk-v3> |
| 2518 | `90bmwE30m3` | <x>,<y> | 0,0 | <chunk-v4> |

`VehiclesDB2` 載入只以 `WHERE wx=? AND wy=?` 查 row，所以車在正確地點永遠不會載入。三筆皆由停服施工窗修正，原 blob 不動。

**vanilla 根因鏈（高置信，約 0.82；精確保存交錯約 0.60）**：

1. 車輛 physics 先更新 x/y；只有 `current` 非 null 且 chunk 改變時才重綁
   `vehicle.chunk`，`current` 又到 `postupdate()` 才刷新。
2. `IsoChunk.resetForStore()` 清 `vehicles` 並把 pooled chunk 的 wx,wy 設成 0,0，卻不反向清掉每台車仍持有的 `vehicle.chunk`；同一物件 checkout 後會改成任意新座標。
3. 玩家仍在車內斷線時，`GameServer.disconnectPlayer()` 立即呼叫
   `VehiclesDB2.updateVehicleAndTrailer()`。
4. `VehiclesDB2$VehicleBuffer.set()` 從 `vehicle.chunk` 取 wx,wy、從 vehicle physics 取 x,y；SQL 原樣 commit，無 invariant。故 reset 後寫出 0,0，reuse 後寫出任意錯格。

**手術**：鎖定 private inner class
`VehiclesDB2$VehicleBuffer.set(BaseVehicle)` 中唯一
`aload0 → aload1 → BaseVehicle.getY()F → putfield y:F` 全序，在原 y 寫入後追加 16 條線性指令：從 `VehicleBuffer` **已捕捉**的 x/y 與原 wx/wy primitive 餵給
`VehicleChunkIndexGuard.wx/wy(BaseVehicle,float,int)`，再覆寫對應 buffer 欄位。Helper 以 `PZMath.fastfloor(coordinate / 8.0F)` 推導；off／非 finite 回傳同一 snapshot 的原值。

**範圍與風險**：

- 一點涵蓋 add/update、斷線、cell unload、拖車與 SQL INSERT/UPDATE。
- 不修改 physics、world membership 或 chunk lifecycle；只保護 persistence header。
- 不能消除當輪 client 車輛 desync，也不自動修已損壞 row。
- x/y 非 finite 時保留 vanilla chunk 值並記 anomaly，不用猜位置。
- anomaly log 只印前 8 筆與每 64 筆，包含 sqlId、兩組 chunk、x/y 與 chunk identity。

**守門／測試**：

- method-scope `expectedHits=1`；全序任一步漂移即建置失敗。
- SmokeCheck 鎖 vanilla chunk/wx/wy 讀取數、helper 各一次、全 class 無外洩、完整 operand/order、wx／wy 寫回正確欄位、真指令只 +16。
- 行為測試鎖正負座標邊界、實案 <chunk-v1>→<chunk-v2>、NaN／Infinity fallback、null chunk 不被 helper 解參考，以及 kill switch 回傳 captured vanilla 值。

**kill switch**：`-Dmdc.vehicleChunkIndexGuard=0`。

**官方回報**：見 `docs/report/2026-08-24-vehicle-chunk-index-corruption-tis.md`。

### 2026-11-10 42.22.2 對版（退役）

**官方已修，退役**。42.22.2 的 `VehicleBuffer.set` 不再讀 `vehicle.chunk`：存入 x／y 後 `wx = PZMath.fastfloor(x / 8.0F)`、`wy` 同理（就是本刀的推導式），座標非 finite 或不是有效格子時印 `vehicle %d has invalid coordinates`；開檔時 `SQLStore.init` 先呼叫新的 `repairStoredVehicleChunks()`，掃整張 `vehicles` 表把 wx／wy 與座標推導值不符的列改正並 commit，讀車的三條查詢也跳過非 finite 座標。官方回報的問題已修，連既有壞列都會修。`Patcher.VehicleChunkIndexRepair` 手術形態只有本刀用；`VehicleChunkIndexGuard`、`VehicleChunkIndexGuardTest`、build [9i/10]、`$helperEntries` 條目與 `-Dmdc.vehicleChunkIndexGuard` 旗標一併刪除，SmokeCheck 改釘「退役前提」（`set` 零 `vehicle.chunk` 讀取、wx／wy 由 FDIV＋fastfloor 推導、`SQLStore.init` 呼叫 `repairStoredVehicleChunks`）。復活：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/VehicleChunkIndexGuard.java patcher/tests/vehicle-chunk-index patcher/src/SmokeCheck.java build.ps1`（`Patcher.java` 的手術形態若已刪，同樣從 3f79700 取回）。

---

<a id="2aa"></a>
## 2aa. 動物同步範圍對齊（W13，server）

**現象**：正式服穩態出向流量中，帶動物完整快照特徵（`maxWeight`／`ageToGrow`／`fertility`／`meatRatio`／`eggSize` 等基因欄位名）的封包占 **38.3–39.8%**，是最大單項。不是事故——沒有 crash、沒有活鎖，只是持續吃掉近四成上傳。

**鑑識**（雙向 pcap 解碼，自製 decoder：Ethernet/IPv4/UDP → RakNet connected datagram（reliability／split header）→ 以 `(src,dst,ports,splitId,splitCount)` 重組 → `0x86` ＋ BE
short PacketType → `AnimalUpdatePacket` requested 區）：

| 指標 | 實測（8.03 秒／25,000 datagrams） |
|---|---:|
| client→server requested IDs | 109 |
| server→client full snapshots | 109 |
| 相異 `(client endpoint, onlineID)` | **14** |
| 5 秒內重複的 tuple | **14/14（100%）** |
| 第一次以外的重複 snapshot | **95/109（87.2%）** |
| 每 tuple 在窗內 full 次數 | **5–10** |
| request→response 配對 | 109/109（43.9–94.2 ms，median 72.7） |
| `dataSize` 平均 | 1,125.4 bytes |
| 動物距該 client 玩家 | **70.4–91.5 squares** |
| RakNet split groups／不完整 | 1,167／4 |
| AnimalUpdate parse errors | 0 |

重送節奏貼合 `UpdateLimit` 的 800/1000 ms；類型是野生 deer／mouse／rat，非單一牧場。

**vanilla 根因（幾何不一致）**：握手時（`GameServer.receivePlayerConnect`，反編譯 GameServer.java:2771-2772,2788-2789），server 保存的是 clamp 後值：

```
range          = clamp(client 送來的 chunk grid width, 12, 20)
relevantRange  = range/2 + 2
chunkGridWidth = range
```

`ClientServerMap.loaded[]` 與 client chunk streaming 無關：它追蹤的是 64-square
server-cell `isLoaded` 狀態，不是每個 8-square client chunk 是否已完成載入。

對正常、未被 clamp 的奇數 width，client chunk 視窗在 streaming 完成後的共同安全半寬下界是
`(range/2) chunks × 8` squares（**整數除法**）。但
`AnimalSynchronizationManager.sendUpdateToClient` 判 relevancy 用的半徑是（javap offset 233-242）

```
(getRelevantRange() - 2) * 10  ==  (range/2) * 10
```

半徑是該安全下界的 **10/8 倍**，因此額外環帶會包含 client 尚無 GridSquare 的位置；pcap 沒有逐封包 loaded-set 證據，所以不能宣稱整個環帶每一格都未載入。

**必須用整數除法算**：`IsoChunkMap.CalcChunkWidth` 強制正常 grid width 為**奇數**（自動計算上限 19；debug 選項 5/7/9/11/13），`GameServer` 只把值 clamp 到 12–20。寫成 `range*4`／`range*5` 對奇數 range 會算錯——range=13 是 48／60，不是 52／65，`range*4` 反而超出安全下界 4 squares。閉環：

1. 環帶動物照收輕量 `AnimalPacket`；
2. client 本地無 instance → 把 onlineID 放進 requested 並 `sendRequestToServer`；
3. server 回 `IsoAnimal.save()` 全量（modData ＋ `fullGenome` 每個 `AnimalGene`／兩個
   `AnimalAllele`，gene 名字串重複三次，約 1.1 KiB）；
4. client 端 `AnimalPacket.isConsistent` ＝ `getCell().getGridSquare(...) != null`（AnimalPacket.java:252-262）——格子沒載入就 **整段跳過**、不建 instance；
5. 下一個 800/1000 ms 更新再送輕量包 → 回到 2。

**手術**：改道 `sendUpdateToClient` 內唯一的 `UdpConnection.RelevantTo(FFF)Z`（invokevirtual → invokestatic，receiver 前置；淨堆疊與指令長度皆不變）到
`AnimalRelevancyGate.relevantTo`，把半徑夾到 `(getChunkGridWidth()/2) * 8`。

**為什麼不用 constChange**：`Patcher.ConstChange` 是**逐方法**的，所以「`bipush 10` 在本
class 有兩處（另一處在 `isAnimalOnScreen`，語意是 800 vs 1000 ms 節拍選擇）」並不足以排除常數替換——method-scope 的 `10→8` 在 `sendUpdateToClient` 內數學上等價。真正的理由是：① 常數烘進 bytecode 就沒有 runtime kill switch，硬規則要求不重新部署即可降回 vanilla；② `chunkGridWidth` 是 server 可取得的最佳寬度輸入，但必須先排除 clamp 多解與偶數幾何，不能把它當 client 已完成 streaming 的 loaded set；③ 載具排除（見下）需要 helper 邏輯，常數手術做不到。

**範圍與風險**：

- 只縮不放：`aligned >= vanillaRadius` 時走 vanilla（`passthrough` 計數）。
- **載具排除（必要，不是保守起見）**：`IsoChunkMap.ProcessChunkPos`（IsoChunkMap.java:868-878）在玩家位於載具時把 chunk-map 中心沿行進方向前移 `currentSpeedKmHour / 5` squares（乘客 `min(s*2, 20)`，駕駛無上限）。server 的 `releventPos` 是玩家實際座標、**不知道這個前移**，所以載具情境下任何以玩家為中心的半徑都會同時前側擋掉已載入格（動物該出現卻不出現）、後側放行未載入格（迴圈照舊）。故任一 player 在載具內即整段 passthrough
  ——**本刀只對步行玩家生效**。
- **殘留誤差（刻意接受）**：client 載入範圍是 **chunk 對齊矩形**，這裡夾的是**連續半徑**（`RelevantTo` 是軸對齊方形，非圓形）。player 在 chunk 內的連續偏移
  `p ∈ [0,8)` 使兩側可用寬度相差小於 8 squares；`(range/2)*8` 是所有 p 的共同安全下界。
  - **over-send ＝ 0**只在完整前提成立：未被 clamp 的奇數
    `stored ∈ {13,15,17,19}`、該 player 的 server/client center chunk 一致、相關 chunks
    已 streaming 完成，且 `RelevantTo` 沒有先由 `connectArea` 命中而是走 radius 分支。只對這條 radius 分支可說重送閉環**應該消失**而非「縮小」；其餘情境仍是保守 mitigation。正式服若仍見重送，不要歸因於下列 `<8 squares` under-send。
  - **under-send < 8 squares**：較寬側那些格子其實已載入、動物卻不同步 ⇒ 視野最外緣不到一格 chunk 的動物可能晚出現。這是本刀付出的代價。「範圍外沒格子所以零可見變化」是**過度宣稱**，不要這樣寫。
- **中心與 streaming 是兩個獨立前提**：server 的 `releventPos` 只在
  `PlayerPacket.processServer` 收包時更新（節拍最長約 600 ms ＋網路延遲），client 的
  chunk 中心由本機座標即時決定。步行跨 chunk 或 teleport 會造成 center 暫時不同；即使中心相同，`WorldStreamer` 也可能尚未完成相關 chunks。兩者都可能留下暫態，所以**不能宣稱「步行一律安全」**。要完全消除得由 client 判斷 loaded set，或由 client
  明確回報給 server——純 server 半徑做不到。
- **clamp 邊界檢查**：`GameServer` 存進 connection 的是 `max(12, min(20, raw))`。只在 `stored ∈ {13,15,17,19}` enforce（13–19 唯一解，但 14/16/18 因偶數 rectangle 不對稱仍 passthrough）。`stored=12` ⟺ `raw ≤ 12`（可能是 debug 5/7/9/11）、`stored=20` ⟺ `raw ≥ 20`，兩者都**無法還原** client 真實寬度；少這道檢查，raw=11 會被當成 12（實際共同半寬 40、卻算成 48）⇒ 保留 8 squares over-reach，迴圈照舊。
- coop／split-screen：`RelevantTo` 先比對 `connectArea[n]`，命中即回 true 而不看 radius（**miss 後仍會查 radius**）。靜態碼無法證明命中時區內每個 client chunk 都已完成
  streaming，因此 `connectArea` 載入窗是殘留驗證項，不把它當精確 loaded set。
- 不動 requested 端處理。針對「已登入 client 主動要求任意 onlineID」的放大面（`setRequested` 無 relevancy／無冷卻，每包最多 150）另案評估——需要在 requested
  端加 gate，手術形狀是線性插入，風險層級不同。
- 不改 `IsoAnimal.save` 位元格式（那會動 wire schema，vanilla client 就 parse 不了、必須雙端 patch）。本刀純 server 端，玩家不需安裝任何東西。

**守門／測試**：

- method-scope `expectedHits=1`。
- SmokeCheck **10 條**：vanilla 前提（`sendUpdateToClient` 內 RelevantTo 恰 1；半徑源自
  `getRelevantRange` 且**不讀** `getChunkGridWidth` ← 缺陷的結構事實，TIS 改用
  chunkGridWidth 或對齊常數時本條會紅、提醒撤刀；`isAnimalOnScreen` 不呼叫 RelevantTo）、手術後（改道 x1／原呼叫歸零／真指令數不變；`isAnimalOnScreen` 逐項未被碰）、helper 契約（`alignedRadius` 讀 `getChunkGridWidth` 恰 1；入口 3 條 vanilla 委派＋2 次夾過半徑判定；**載具排除讀 `getPlayerAt`／`getVehicle` 各恰 1**；**入口呼叫載具排除恰 1 次**）、負對照（全 class 恰少 1、改道恰 1）。
- 行為測試三模式各跑一次獨立 JVM（`MODE` 是 static final），自驗 argv 與 MODE 相符。主幾何迴圈：可信奇數 **13·15·17·19**（vanilla 實際值），clamp 邊界 **12／20** 必須 passthrough，偶數 **14·16·18** 因 rectangle 不對稱也驗證 passthrough；另有連續 offset
  `p ∈ [0,8)` 的共同下界幾何自檢（由 chunk 邊界獨立推導、不呼叫 production 公式）、原點 `Math.nextUp(floor)` 精確 float 門檻、±X／±Y 四方向、對角線與非零 index 測試：載入下界內與 `dist == floor` 必送、原點 `Math.nextUp(floor)` 依模式分流、vanilla 半徑外不送；**載具內 passthrough**／步行照常夾取／coop connectArea 不受影響／**遠距動物也計入 `rejected`**（證明 `rejected` 不是環帶占比）。真實 `UdpConnection.RelevantTo` 直接參與（連線與玩家實例用 `Unsafe.allocateInstance` 繞過建構子——vanilla `PacketsCache`
  建構子會拉進 `PacketTypes`→`AntiCheat`／`ServerOptions` 整條靜態初始化鏈；`players` 陣列必須補，否則載具檢查會 NPE 而全部退化成 passthrough）。
- 變異驗證（實測）：移除 `stored % 2 == 0` parity guard → enforce **6 個 `arg FAIL`**；半徑增加 1 ULP → 四個可信奇數各由原點 `Math.nextUp(floor)` 抓到，共 **4 個 `arg FAIL`**。原檔還原後完整 build 必須回到 0。

**三態**：`-Dmdc.animalRelevancy`＝`1`／未設 enforce、`2` observe（回 vanilla 結果、只統計 `suppressed` 判定差集）、`0` off（緊急降級，不需重新部署）。

**生效後觀測**：heartbeat `[MinidoracatJavaPatch][AnimalRelevancy] mode=1 calls=… rejected=…
suppressed=… passthrough=… anomalies=…`（週期 2^20 次判定）。`anomalies` 必須恆 0。

**計數語意（別看錯）**：`rejected` 是「夾過半徑判定為 false」的次數，**包含 vanilla 本來也不會送的遠距動物**（`toSendList` 未經距離預篩），所以 `rejected/calls` **不是**環帶占比。`suppressed` 只是 observe 下「vanilla=true、夾後=false」的**判定差集**；其中包含較寬側已載入卻被夾掉的 under-send，因此同樣**不是**環帶占比或實際浪費率。真正浪費仍以 pcap
重複快照指標為準。`passthrough` 會包含載具、12/20 clamp 邊界、14/16/18 偶數等情境。驗收重跑同一 pcap decoder：`repeat_5s` 與 extra snapshot ratio（基線 87.2%，目標 <5%）。殘留來源只可歸到載具／clamp／偶數 passthrough、requested 路徑、center 漂移、streaming 空窗或 connectArea 載入窗；不得歸因於 `<8 squares` under-send。**官方回報**：見 `docs/report/2026-08-24-animal-relevancy-resend-loop-tis.md`。

---


<a id="2ab"></a>
## 2ab. 動物 requested 冷卻＋範圍閘（W14，server）

**動機（實測）**：W13 上線後跨 transport 重量測（60 秒穩態、s2c entry coverage 100%、兩條獨立 decoder 逐值一致）：步行／direct 族群的 request→full 閉環已消失（0 request），但殘留 598 份 full 之中 **96.2% 落在 vanilla 環帶、98.5% 來自單一「全程在載具內」的連線**——正是 W13 刻意 passthrough 回 vanilla 的分支。172/181 tuple 在收到 full 後 ≥1 秒仍再要、間隔鎖在 800/1000 ms timer。載具情境下 server 半徑天生算不準（client chunk 中心沿行進方向前移），所以第二刀不再依賴幾何：**「同一連線同一動物，冷卻窗內只回一次完整快照」**。完整量測見 internal-analysis `reports/ops/2026-08-24-animal-fullgenome-network.md` §7。

**手術（兩個 redirect，都在 `AnimalSynchronizationManager.sendUpdateToClient`，與 W13 同一
MethodOps，expectedHits 1→6）**：

| # | 改道位置 | 原呼叫 | 用途 |
|---|---|---|---|
| 1 | offset 12、31 | `UdpConnection.getPacket(PacketTypes$PacketType)` invokevirtual 恰 2 處 | ThreadLocal 捕獲 connection，供範圍閘用。`sendRequestToServer` 是 invokeinterface `IConnection.getPacket`，(opcode, owner) 不同，redirect 按 (opcode, owner, name, desc) 精確匹配，不會誤中 client 路徑。 |
| 2 | offset 83、370、419 | `HashMap.get(Object)` invokevirtual 恰 3 處 | offset 83 是 `requests.get(guid)`（requested 過濾目標）；offset 370/419 是 `timerUpdateAnimal.get(Short)`。三處同簽名無法在 bytecode 層分開，runtime 用 `key instanceof Long` 完美分流：guid map 的 key 是 Long、timer map 的 key 是 Short；timer 路徑零配置直通（熱路徑）。 |

**為什麼在 `requests.get` 過濾是 wire-safe**：vanilla 對回傳集合只做 iterate（填進
`packet.requested`），不 mutate；send 後的清除走另一次 `computeIfAbsent`（offset 541-547），清的是原 map entry，不是回傳值。`AnimalUpdatePacket.write` 的 requested 區把「實際寫入數」回填進 requestedCount（對 animal==null 直接跳過；SmokeCheck 把「write 內
`AnimalInstanceManager.get` 恰 2」釘成結構前提），所以少放幾個 ID 不改任何線上格式。濾到全空且 updated/deleted 也空時該 tick 不送包、原 map entry 不被清。**不卡死的真正理由是
server 保留 map、下一 tick 重新過濾**——不是「client 會重送」：client 的 `sendRequestToServer`
只在它**收到** AnimalUpdate 包之後才跑（`parse` → `processClient` 尾端），我們不送包它就不會重送。因此**絕對不可以**在濾空時順手清掉 map entry：那會把索取直接丟掉，直到下一份 inbound
包才有機會恢復，動物就延遲出現或永不出現。

**冷卻語意**：

- **第一次一定放行**——動物「永遠不出現」的風險只存在於「丟棄且不回應」的設計，這裡不存在：首發照 answer，只有冷卻窗內的**重複**索取被暫時擋下。
- **標記時機＝過濾放行時**。放行後同 tick 內必然序列化（同執行緒、無讓出點；動物在
  filter 與 write 之間不會消失——`AnimalInstanceManager` 只在同一主執行緒變動）。**本 filter 的輸出上限就是 vanilla 自己的 150**，故 vanilla 的填充迴圈不會再截掉任何已 mark 的 ID——mark 與實際送出對齊。已知殘留例外：`write` 的 requested 區若中途拋
  `IOException`，vanilla 把 count 回填 0，但該批已 mark，於是要多等一個冷卻窗才重送（罕見故障路徑，刻意接受）。
- **observe 也標記**：observe 不擋任何東西，「放行」＝「實際送出」，標記是正確的實態記錄；日後切 enforce 帶著熱狀態，不會出現切換瞬間的重送尖峰。

**範圍閘（abuse 面，獨立開關）**：已登入 client 可對任意 onlineID 索取完整
`IsoAnimal.save()`（vanilla 無任何 relevancy 檢查，每包上限 150）。以 vanilla 自己的半徑公式 `(getRelevantRange()-2)*10` 加 `+48` squares 寬裕邊界拒絕明顯超遠的索取。+48 覆蓋載具 look-ahead（駕駛前移 speedKmH/5：48 格＝240 km/h；乘客上限 20 格）——被拒的 ID
距離之遠，連 vanilla 的 updated 路徑都不會對該連線宣告它，「看不到」本來就是正確行為；玩家回到範圍內後 updated 恢復、索取即被回應。ThreadLocal 捕獲缺失（理論上不可能：同方法內 getPacket 先於 requests.get）時跳過範圍檢查、只做冷卻——fail-open 到較保守的那一側。

**放大面上界**：`requestedCount` 是 client 端未設限的 int（`AnimalUpdatePacket.parse` 直接照數字讀、`setRequested` 全量複製進 server map），vanilla 只靠 send 迴圈的
`animalsCount >= 150 → break` 把每 tick 工作量壓在 150。故本 filter 的迴圈**也以 150 為上界**——否則一包 65,536 個 ID 就能把每 tick 成本從 O(150) 放大到 O(65,536)。另：不存在的 onlineID
一律**不 mark**（但保留在輸出，讓 vanilla 照原樣送包並清 map），否則可用大量假 ID 灌爆 bucket
觸發淘汰、藉此清掉真動物的冷卻。

**狀態與回收**：`guid → (onlineID → lastSentMs)`，Trove primitive map（無 boxing）。三道自癒界線：(1) 逾 cooldownMs 的條目天然失效（只比時間差，不需刪除）；(2) 每 30 秒掃一次、回收 120 秒未觸碰的整個 guid bucket（斷線連線由此回收，不需要 hook disconnect）；(3) 單 bucket 超過 2048 條目即整桶清空（`bucketResets` 計數）——最壞後果是該連線幾隻動物提早重送一次，不會 OOM。所有狀態變動都在 server 動物同步執行緒上（`update()` 單執行緒逐連線呼叫，遞迴 pending 亦同執行緒）；AtomicLong 計數器只為跨執行緒讀 heartbeat 的正確性。

**ThreadLocal 清除不變式**：`filterRequests` 的**每一條 Long-key 路徑**都必須經過
`finally { CURRENT.remove(); }`，包含兩把 kill switch 都 off 的組態——否則 `getPacket`
每次 `set` 都沒人清，ThreadLocal 會長期釘住最後一個 `UdpConnection`（含其 1 MB buffer），正是 `getPacket` javadoc 宣稱要避免的事。故 both-off 的 early return 刻意放在 `try` **內**（該路徑每連線每 tick 只到一次，進 try 成本可忽略）；非 Long key 的 timer map 熱路徑（每動物每 tick 兩次）刻意留在 try 外、也不碰 ThreadLocal——它在 bytecode 上晚於
`requests.get`，到那時同 tick 的捕獲已被清掉。

**三態（兩把獨立 kill switch，不需重新部署）**：`-Dmdc.animalRequestCooldown`＝`1`／未設
enforce、`2` observe（只計數不過濾）、`0` off；`-Dmdc.animalRequestCooldownMs` 冷卻毫秒（預設 6000，夾在 [1000, 30000]）。`-Dmdc.animalRequestRange` 同三態、獨立於冷卻。兩者皆
off 時 `filterRequests` 純委派 `map.get(key)`。

**守門／測試**：

- 與 W13 共用 MethodOps：`expectedHits = 6`（1 W13 RelevantTo offset 242 ＋ 2 getPacket ＋3 HashMap.get）。
- SmokeCheck **9 條**：vanilla 前提 3（`sendUpdateToClient` 內 HashMap.get 恰 3、getPacket
  恰 2；`sendRequestToServer` 走 invokeinterface ← redirect 不會誤中 client 路徑的結構事實；`write` 內 `AnimalInstanceManager.get` 恰 2 ← wire-safe 依據）、手術後 2（改道 x2/x3、原呼叫歸零、真指令數不變；`write` 與 `sendRequestToServer` 未被改動）、helper 契約 3（filterRequests 原 `HashMap.get` 委派恰 1＝fail-open 回 raw；範圍閘讀
  `AnimalInstanceManager.get`／`RelevantTo`／`getRelevantRange` 各恰 1；捕獲恰 1 次
  `ThreadLocal.set`＋恰 1 次原委派）、負對照 1（全 class 差額全部落在 `sendUpdateToClient`）。
- 行為測試五模式各跑一次獨立 JVM（模式是 static final）：`enforce`／`observe`／`off`／`cooldown-only`（range=0）／`range-only`（cooldown=0），自驗 argv 與實際模式相符。覆蓋：Long/Short key 判別式、空集合 fast path、冷卻生命週期（首發放行→窗內擋→
  skew+6001 再放行）、guid 隔離、範圍幾何三點釘（距 150 在 +48 帶內必在場、距 188
  cutoff 上仍在場、距 189/200 依模式分流）、被範圍擋下的 ID 不被 mark、connection null
  範圍跳過而冷卻照做、動物不存在放行、非 Short 元素防禦保留、cap 2049 整桶清空、sweep 回收、COOLDOWN off 整場零 bucket 不變式。真 `IsoAnimal` 直接注入
  `AnimalInstanceManager`（**坑**：其 `<clinit>` 走 `IsoObjectID` → `Rand.Next`，測試 JVM
  必須先 `RandStandard.INSTANCE.init()` 播種，否則 NPE→`ExceptionInInitializerError`；注入用 `getAnimals().put(id, animal)` 繞過 `add()` 的 DebugType noise）。
- 變異驗證（實測，完整 build gate；原檔還原後 baseline 一律 **0**）：

  | 變異 | 結果 |
  |---|---|
  | 冷卻判定永不命中 | 4 個 `arq FAIL` |
  | 判別式 `instanceof Long`→`Number` | 2 個（含 anomalies 連動） |
  | 範圍邊界 48→0 | 4 個（距 150／188 釘子全紅） |
  | 移除 150 迴圈上界 | 1 個（放大面上界） |
  | cap 改回「整桶清空」 | 1 個（既有冷卻被清＝bypass 回歸） |
  | 不存在動物也 mark | 1 個（cap bypass 前置） |
  | both-off early return 移回 `try` 外 | 1 個（ThreadLocal 清除不變式） |

  **最後兩項都是 review 後補測試才咬住的，值得記下方法論**：

  - 「不存在動物也 mark」首次變異 0 紅 ⇒ 「假 ID 不得 mark」這條 security property
    完全沒被覆蓋。補 I3（灌 2048+ 個假 ID 後 `markRefused`／`accepted` 都不得動）。
  - 「both-off early return 移回 `try` 外」首次也 0 紅，而且**第一版補的斷言仍然 0 紅**——因為它用了測試自己的 `filter(...)` 多載，那個多載會在呼叫前重新注入連線，使斷言無論 `finally` 有沒有清都恆真。改成直接呼叫 `filterRequests` 才咬住。**教訓：斷言必須避開會自行重置被測狀態的測試輔助方法，否則是恆真的假綠。**

**生效後觀測**：heartbeat `[MinidoracatJavaPatch][AnimalRequestGate] cooldown=… range=…
cooldownMs=… calls=… accepted=… cooldownSuppressed=… rangeSuppressed=… cooldownObserved=…
rangeObserved=… markRefused=… anomalies=…`（週期 2^14 次 Long-key filter 呼叫，量級遠低於
W13 判定熱路徑）。`anomalies` 必須恆 0。

**計數語意（別看錯）**：`accepted` 是放行的 ID 數；因為 filter 輸出上限＝vanilla 的 150，它與「實際進入 `packet.requested` 的 ID 數」一致（唯一例外是 `write` 期間 `IOException`
把 count 回填 0 的故障路徑）。它與冷卻開關無關（range-only 模式放行也 +1）；`cooldownSuppressed/rangeSuppressed` 只在 enforce 遞增、`cooldownObserved/rangeObserved` 只在 observe 遞增。`accepted` 不是「新動物數」——同一動物冷卻窗過後重送也 +1。

**部署後驗收**：重跑 internal-analysis 的
`evidence/.analysis/w13_compare_scientist.py`（雙 pcap 比較），觀察 repeat_5s 與載具連線的
full/s 是否由 ~1/s/tuple 降為 ~1/冷卻窗；殘留不得歸因於首發。機制保證是「窗內重複由每秒一次降為每冷卻窗一次」，**不承諾** extra ratio 必達 <5%——那要靠部署後量測。


---

<a id="2ac"></a>
## 2ac. 主迴圈凍結看門狗（W15，server，純觀測）

### 背景（2026-08-24 兩波卡頓事件的觀測缺口）

21:27–21:31 主迴圈近乎凍結累計約 216 秒（`f:7115→7118` 三幀、每幀 ~72s、console 靜默，只有 Steam callback 執行緒在印 initiating connection）→ RakNet 心跳逾時**同幀踢掉 9 條在線連線**（`Received packet type=X before Login, disconnecting` ×9 IP）→ 殘留封包以
connection-null 轟 12.5 分鐘（75,143 行）＋ PacketsCache 超限 18,260 行 → 玩家重連
chunk 重串流＝黑邊。事後鑑識收斂到三個互不排斥的候選機制，全部卡在同一個觀測缺口——**凍結當下沒有人拿到主執行緒的 stack**：

1. 主迴圈在跑極貴的動物相關工作（updateLOS／pathfind／同步；當晚 Animals Instances
   4174、loaded 770、AnimalRelevancy 判定 490k/s、「動物車」時間重疊）；
2. ZGC 瞬時 allocation stall（GC log 的 usage 是 cycle 邊界快照，cycle 中的瞬時峰值不被記錄，無法排除瞬間打滿 32G；basic `gc` tag 也不印 Allocation Stall 行）；
3. glibc 損毀 heap 上的 malloc 停滯（同日 4 次 native abort/SIGSEGV：`__libc_free`／`malloc_consolidate invalid chunk size`／`malloc invalid size (unsorted)`，損毀 allocator 上的 malloc 可掛任意執行緒任意久）。

已排除：swap（=0）、cgroup memory stall（PSI 累計 9.9s）、W12/W13/W14（下午對照組——不含 W13 的 clean 版 session 頓挫更嚴重；W14 當時未生效）。8 vCPU 下 GC worker
搶核為共同放大器（cpu.pressure 累計 3.8h）。三假說的裁決手段一致：**下一次凍結時的主執行緒 stack**。本刀把它自動化。

**2026-08-29 native 反編譯補充**（libPZPopMan64.so DWARF 反編譯，詳見 2h 後記）：假說 1 的
popman 分支獲得明確 native 機制——`n_updateMain` 對 `PassToMain` SPSC queue 做
**drain-to-empty、無筆數/時間 budget**（只有觀察到 queue 空才 return），大 backlog＝主執行緒線性長 stall；且 moodycamel queue 的 512 是**單一 block 大小**而非總容量（block 滿即 malloc 新 block 串接、無 backpressure），排除「queue 滿直接阻塞」機制、也意味 backlog 可無上限累積。裁決指紋因此更精確：快照若拍到主執行緒停在 `ZombiePopulationManager.n_updateMain`（native method frame）＝popman
backlog stall 定罪；`mcd::MapCollisionData::shouldWait` 為 worker idle 判斷、不阻塞主執行緒，MCD 側排除。

**2026-08-29 首戰定罪（80+ 人破峰值，376ce13 session）**：兩次凍結全拍到、同族——**排程存檔 `QueuedSaveAll` 在主執行緒的同步阻塞**，三假說（動物重活/ZGC/malloc）於此兩例全排除，第四機制成立。#1（f:26524，5.8s，RUNNABLE，heap 22.4G/32G）：`WorldMapVisitedServer.save`（`QueuedSaveAll:831`）逐玩家 zip deflate world-map-visited，「Saving took 5868ms」自證，人數線性放大。#2（f:40623，7s，TIMED_WAITING，heap 28.2G）：`ServerMap.SaveAll:173` 的 `Thread.sleep` 等 save worker 清佇列（「SaveAll took 5851ms」）。兩次 `ticksDuringStall=1`＝近乎完全凍結。候選刀方向（另案立案）：(a) worldmap visited
save 移出主執行緒/分批（非世界一致性關鍵資料）；(b) SaveAll 等待迴圈的 backlog 來源（SaveChunkThread 吞吐 vs 80+ 人 chunk 量）。W15 本身維持觀測不動。

**2026-09-02 定罪閉環（8/30–9/2 全部 RUNNABLE 凍結對帳）**：4 天所有非關機的 5–7s 凍結（8/30 ×9、8/31 ×1、9/1 ×3、9/2 ×3）快照**全部**落在同一族——`ServerMap.SaveAll` 等 4 條
`WorkerThread` 序列化 loaded cells（「SaveAll took 4474–5043ms」＝大頭）→
`WorldMapVisitedServer.saveUser` deflate（<1s，快照恰好拍在此段是 5s 門檻的時序巧合；`map_visited_server/*.zip` 每人僅 ~10KB）。**這是 vanilla「全存檔＝同步凍結」的設計**（`SaveAll` 主執行緒 `sleep(10)` 輪詢 worker 完成；chunk 序列化需世界靜止），patch 無法根治，候選 W21（visited 搬背景執行緒）只省 <1s、不立案。頻率面的兩個來源都已定案：排程存檔
`SaveWorldEveryMinutes=60`（每小時 2–3.6s）；`restart-countdown.sh` 的 `build_message`
每次公告（5/3/1 分鐘）都 `send_save`＝每次重啟前 5 分鐘 3 次額外 5–6s 凍結（9/1
21:05/21:07/21:09、9/2 00:00/00:02/00:04、00:35/00:37/00:39 逐筆對上）——**使用者決策（2026-09-02）：刻意保留，作為重啟前的存檔保險，不列待辦**。本刀維持純觀測、收案。**2026-09-06 後記**：「不可根治」不等於「不可縮短」——`SaveWorldEveryMinutes` 60→30 後用外部 probe
量 SaveAll 的 4 條 worker，抓到 80% 樣本卡在 `BitHeader`／`ByteBlock` 共用 `ConcurrentLinkedDeque`
池的 CAS 競爭（worker 4→8 反而倒賠），立案 **W25**（2am）把池改執行緒私有；縮短幅度以 W25 驗收為準。

### 手術（headCall，與 W4-1 同機制）

- 掛點：`ServerMap.preupdate()V` 頭部插入 `ALOAD 0; INVOKESTATIC
  MainLoopWatchdog.tick(Lzombie/network/ServerMap;)V`（`expectedHits = 1`）。
- 掛點證據（javap 對 42.20.3 jar）：`GameServer.main` 內 `invokevirtual
  ServerMap.preupdate:()V` **全方法恰 1 處**（offset 3466，經 `ServerMap.instance`），且位於主 while 迴圈內＝每幀恰一次；W6 事故 stack（`GameServer.main:972 →
  ServerMap.preupdate`）為執行期佐證。頭部插入＝本刀在 vanilla 任何一行執行前先記時間戳，凍結不論發生在 preupdate 內或主迴圈其他位置，都表現為時間戳停止推進。
- helper `zombie/mdc/MainLoopWatchdog`：
  - `tick()` 熱路徑＝一次 `System.nanoTime()` volatile write＋幀計數遞增＋一次
    started 檢查（每幀一次、10Hz，可忽略；零配置）；首次 tick 在主執行緒上 lazy
    啟動 daemon 輪詢執行緒並印首次生效 banner。
  - daemon 每 1s 輪詢幀齡。幀齡 ≥ 門檻（預設 5000ms，`-Dmdc.mainLoopWatchdogThresholdMs`
    clamp 1000..600000）→ 判定凍結：立刻對主執行緒 `getStackTrace()` 拍第一張快照，之後每 10s 補拍、單次凍結上限 12 張（覆蓋 ~2 分鐘；216s 級事件拍好拍滿）。
  - 快照行帶 `Thread.getState()` 與 heap used/max——三假說的分流指紋：RUNNABLE＋動物/AI frame＝重活；RUNNABLE＋分配點 frame＝allocation stall；stack 淺/空或
    native frame＝JNI/malloc 側；BLOCKED/WAITING＝鎖或 park。
  - 恢復時印總時長、期間 tick 推進數（**0＝完全凍結；>0＝每幀超過門檻的慢幀連發**，兩者機制不同）與累計 `stalls/dumps/maxStallMs/anomalies`。
  - 正常運轉零輸出（不成為新噪音源，符合 log 入列門檻精神）。
- 門檻取 5s 的理由：當天的慢性頓挫是 2–3 秒級且每 10–20 幀一次——門檻低於它會讓快照自己變成頓挫風暴中的額外負擔；5s 起跳只抓「玩家一定有感」的事件。

### 語意邊界（刻意不做的事）

- **純觀測**：不中斷、不恢復、不 kill 任何東西——凍結的處置仍歸 vanilla／運維。
- 只拍主執行緒（`getStackTrace()`），不用 `Thread.getAllStackTraces()`——全執行緒快照貴一個量級，且主執行緒 stack 已足以裁決三假說；SmokeCheck 把這條釘死。
- 不偵測 W6 型活鎖（主迴圈仍在轉、每圈拋例外跳過工作——tick 照常推進不觸發）；那一族已由 ChunkLoadGuard 治本，且屬「tick 有推進」的另一種形狀。

### 守門（SmokeCheck）

1. vanilla 前提：`GameServer.main` 內 `ServerMap.preupdate` 恰 1 處——「幀齡」語意建立在「每圈恰一次」上，TIS 改成多處呼叫或移除時建置紅、重選掛點而非默默失真。
2. 手術後：preupdate 頭部 headCall 全序（`aload_0 → tick` 恰一次）＋真指令數恰 +2（原體未動）。
3. helper 契約：`tick` 恰 1 次 `nanoTime`、零快照呼叫；快照走單執行緒 `getStackTrace`
   恰 1 處、全 class 零 `getAllStackTraces`。

kill switch：`-Dmdc.mainLoopWatchdog=0`（tick 早退、執行緒不啟動）。

**生效後觀測**：開機 banner `[MinidoracatJavaPatch][MainLoopWatchdog] 首次生效
threshold=5000ms …`；凍結事件時 `主迴圈已凍結 <ms>（快照 n/12）ticks=… state=…
heapUsedMB=…` ＋逐行 stack；恢復時 `凍結結束 observedMs≈… ticksDuringStall=…`。`anomalies` 必須恆 0。快照的 stack 直接餵回 216s 三假說裁決；若長期零凍結事件，本刀就是零成本保險絲，不撤。

**2026-11-10 42.22.2 對版**：保留。頭部 `tick()` 掛點照舊（42.22.2 的 `preupdate` 開頭多了 `lastTick = System.nanoTime()`，全 jar 沒有讀者，不是官方看門狗），`GameServer.main` 內 `preupdate` 仍恰 1；方法其餘差異是 `ServerCell.Load2()` 改成 void、例外時丟掉整格（見 [2r](#2r)），不影響本刀。`MainLoopWatchdogTest` 三個模式通過。

<a id="2ad"></a>
## 2ad. 動物卸載接手守衛（W16，server，observe）

> **退役（2026-09-02）**：本刀（APM `removeChunkFromWorld` headCall＋4 redirect、`virtualizeAnimal`、Worker `addAnimal`／`saveRealAnimals`／`moveAnimal`、Main `saveRealAnimals`、`AnimalZones.spawnAnimalsOnZone`、`IsoChunk.removeFromWorld`
> 2 redirect＋TailCall）已移除。8 天全零遺失（s2Missed／queueFailures／sourceGap／cellNullAdd／chunkNullAdd／duplicateRemoved／cellNullSave 全 0；clearShortfall 1–4 但
> handedOff=scanSeen 故非遺失）⇒ vanilla 卸載接手鏈無辜、觀測結論已達；其 heartbeat
> 每 256 unload 一行佔正式服 log 7.3%（5274/71806 行）。復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

### 立案（2026-08-24～25，全服流失定罪）

正式服 39 小時全服 apop 統計：母雞 206→123（−40%）、火雞 20→7（−65%）；三個單點案例互相獨立：Player-H 雞舍全滅、Player-A 公牛＋15 雞＋2 小雞同窗消失、同牧區兔群
16→3。8/23 06:09–13:13 故障窗每輪 world save 都正常結尾、無 crash；W13/W14 部署前已在發生——**100% vanilla 持久化缺陷，不是本專案造成**。完整時序與 apop 基線指令在
internal-analysis：

- `reports/incidents/2026-08-24-Player-H-雞舍雞消失.md`
- `reports/incidents/2026-08-25-全服放養動物流失-公牛兔群與鹿瞬移.md`

兩個持久化域要分開：hutch 內動物寫 map chunk；世界動物寫 apop。世界動物平時只有
`AnimalChunk.animals` 的虛擬群體常駐，實體動物只在 world save 瞬間由
`AnimalManagerMain.saveRealAnimals` 掃 `IsoCell.objectList` 包成一次性 wrapper。chunk unload
則靠 `IsoChunk.removeFromWorld` 先呼 `AnimalPopulationManager.removeChunkFromWorld` 接手，再進清場迴圈對 movingObjects 呼 `removeFromWorld`。正式服流失落在這條接手／落地鏈。

### vanilla 靜默失敗點（javap 對 42.20.3 jar）

1. **S1**：`AnimalManagerWorker.addAnimal` offset 15 的
   `getCellFromSquarePos(II)` 回 null → offset 23 直接 return；整個 VirtualAnimal 靜默丟。
2. **S1b**：同方法 cell 命中後，offset 44 的
   `AnimalCell.getOrCreateChunkFromSquarePos(II)` 回 null → offset 52 第二個靜默 return。`cellNullAdd==0` **不足以**排除 addAnimal 入口流失，兩點必須同時量（review-lane-grok 審查抓到的觀測缺口）。
3. **S2**：`AnimalPopulationManager.removeChunkFromWorld` 掃 loaded square 的
   movingObjects；square null 或集合在前置步驟被變動 ⇒ 動物掃不到、沒有接手。
4. **S3**：家畜 `virtualId` 恆 0.0；`addAnimal` 的防重合併分支對同 AnimalChunk 的 id=0
   wrapper 做 `findAnimalById`，誤判時 `remove(j--)` 丟棄（只有 `DebugType.Animal.error`，正式服 channel 未必開）。
5. **S4**：`AnimalManagerWorker.removeFromWorld(IsoAnimal)` **零 addAnimal 呼叫**——只讀
   lastCellSavedTo、載入該 cell、設 `dataChanged=true`，反而加速下一次 save 把已不存在的動物從 apop 抹掉。SmokeCheck 把零呼叫釘成結構事實；TIS 若補接手，該條建置紅，提醒**撤 W16**而非疊兩份修正。
6. save 同族：`AnimalManagerWorker.saveRealAnimals` offset 39 的
   `getCellFromSquarePos` 回 null → 逐隻 skip，本輪不落地且無 log。

### 手術（本版只 observe；enforce 等數據選刀）

`-Dmdc.animalPersistGuard` 三態：`2`／未設＝observe（預設）、`0`＝off（headCall 早退、redirect 純委派）、`1` 保留給階段二。**本版即使設 1 也只 observe**——沒有先猜著修；24–48h 數據回來按設計 `docs/animal-persistence-guard-design-v1.md` §2.2 決策表選刀。

| # | 方法與 javap 錨 | 手術／觀測 |
|---|---|---|
| O1 | `AnimalPopulationManager.removeChunkFromWorld` 頭部 | headCall 開 ThreadLocal per-wave 帳、`unloads++`；不配置新 Wave（每執行緒重用） |
| O1a | 同方法 `n_unloadChunk(II)` offset 25 | probe 委派成功後才 `nanoTime` 起點；scanNs 不含 native unload／heartbeat |
| O1c | 同方法 `IsoAnimal.unloaded()` offset 133 | redirect：**委派前** `scanSeen++`，故 unloaded 拋錯不會假成 S2 |
| O1d | 同方法 `n_addAnimal(IsoAnimal)` offset 139 | probe：委派成功返回後才 `handedOff++`；拋錯不假記成功 |
| O1b | 同方法尾部 `TIntHashSet.remove(I)Z` offset 195 | redirect：委派前截 end、成功後標 scanCompleted 並結算 scanNs |
| O2/O2b | `Worker.addAnimal` cell offset 15／chunk offset 44 | probe：`attempts/cellNullAdd/chunkNullAdd`（S1/S1b） |
| O2c | 同方法兩個 `ArrayList.remove(int)` offset 132/174 | redirect 純委派＋`duplicateRemoved++`（S3 實際丟棄，不再只靠 debug channel） |
| O4b/O4 | Worker.saveRealAnimals cell offset 39／Main.saveRealAnimals getObjectList offset 14 | `cellNullSave`＋world-save 實體動物分母 |
| O3 | `IsoChunk.removeFromWorld` 清場 offset 332/507 | server＋IsoAnimal 才記 wave.cleared，最後原樣委派 |
| O3b | 同方法唯一 RETURN 前 | 新 `TailCall`（純線性 `aload0; invokestatic`）分 wave 結帳 |
| 來源帳 | APM.virtualizeAnimal／AnimalZones.spawnAnimalsOnZone／Worker.moveAnimal | 各 redirect package-private add 邊界，成功返回後記 `virtualized/zoneAdds/movedAdds` |

package-private probe 留在 `zombie.characters.animals.MdcAnimalPersistProbe`，不走 reflection／MethodHandles。HeadCall/TailCall 各只加 2 條線性指令、無新 branch/frame；其餘全為 1:1 redirect。

### 計數語意（部署判讀不可讀錯）

接手後動物仍留在 movingObjects，故 `droppedAtClear` 本身是健康常態。**已廢止**
`droppedAtClear-handedOff` 全域淨差：unloaded/n_add/清場例外會製造假正差、假零或負差，不同 wave 還會互相抵銷。現在只在 IsoChunk 真出口對**完整 wave**分類：

- `s2Missed += max(cleared-scanSeen,0)`：清場看見、掃描沒看見；S2 直接證據；
- `clearShortfall += max(scanSeen-cleared,0)`：掃描看見、清場未完成；不與 S2 抵銷；
- `queueFailures += max(scanSeen-handedOff,0)`：掃描看見但 n_add 未正常返回；
- `abortedWaves`：APM 掃描未到尾但 IsoChunk catch 後到達 tail；`unpairedWaves`：連 IsoChunk
  tail 都沒到，下一個 enter 才發現舊帳；`skippedWaves`：前置子系統在 APM 前就失敗。

`attempts` 是所有 Worker.addAnimal 入口。完整來源式：`sourceGap = attempts - handedOff - virtualized - zoneAdds - movedAdds`。SmokeCheck 三層 census：APM.n_add 只來自 remove/virtualize、Main.add 只來自 n_add/zone、Worker.add 只來自 Main/move，各 jar-wide 恰 2且分佈各 1+1；`sourceGap` 應恆 0。

每 256 unload-end 或 world save-start 一行 heartbeat：`completed/aborted/unpaired/skipped/scanSeen/handedOff/droppedAtClear/s2Missed/
clearShortfall/queueFailures/attempts/virtualized/zoneAdds/movedAdds/sourceGap/cellNullAdd/
chunkNullAdd/duplicateRemoved/cellNullSave/lastSaveReal/scanAvgUs/scanMaxUs/anomalies/mode`。save-start 的 `cellNullSave` 是累積到上一個完成 save 的值，不作同一行單-wave 對帳。

### 守門與行為測試

- APM 全序 `n_unload < unloaded < n_add < remove`；IsoChunk 接手1／清場2／唯一 RETURN；APM.remove jar-wide caller 恰1；S4 `Worker.removeFromWorld` 零 addAnimal。
- 三層 source census＋分佈、S1/S1b/S3/O4b 逐方法恰 N。patched 原呼叫歸零；redirect 真指令不變，HeadCall/TailCall各 +2。
- probe 八 wrapper 各委派恰1；clearMoving 零 NEW／DebugLog。
- `AnimalPersistGuardTest` 三獨立 JVM（observe、mode1 observe-alias、off）：正常 wave、`clearShortfall` 負差緊接 `s2Missed` 正差（證明不互抵）、queueFailures、unpaired、aborted、sourceGap=0、S3 remove、cell/chunk/save 正負 passthrough、O3 過濾、off 純委派。變異刪 O3 instanceof 必紅。

### 階段二決策（本版不做）

- `cellNullAdd/chunkNullAdd` 分別處理 S1/S1b；不可混刀。
- **完整 wave** `s2Missed>0` 才設計 O3 補接手；不得呼內含 delete 的 public
  `virtualizeAnimal`。`droppedAtClear>0` 本身絕不是觸發條件。
- `queueFailures/aborted/unpaired/sourceGap` 非零先查例外與上游來源，不得當 S2。
- `duplicateRemoved>0`＝S3 已直接發生，按 animalID/virtualId 明細設計。
- 全綠仍丟：S4 outcome、devirtualize fromWorker 或 apop 載入側。

明確不做：鹿瞬移（`fromWorker` 對 id=0 setForceX/Y）、PathfindNativeThread native crash、阻止 chunk unload、任何序列化格式改動。W15 掛點與 property 零重疊。

<a id="2ae"></a>
## 2ae. hutch 載入回傳守衛（W17，server，已退役：42.22.2 原版修掉）

### 缺陷（靜態已定罪）

`IsoHutch.load(ByteBuffer,int,boolean)` 逐隻反序列化動物後，offset 526 呼
`addAnimalInside(animal,false)`，下一條真指令 offset 529 是 `POP`——**完全忽略 boolean
回傳**。`addAnimalInside` 的位置選擇：

1. preferred=-1 時 `Rand.Next(0,getMaxAnimals())`；
2. 槽被 animalInside／deadBodiesInside／nestBox 佔用就重骰，>100 次跳出；
3. 最終落位 offset 148-151 **只查 animalInside**：佔用 → false；空 → put。

false 時該動物已從 blob new/load 完、又 `removeFromSquare`，卻不進 hutch map、不進世界、無 log，最終由 GC 回收＝**載入即滅失**。接近滿舍（vanilla maxAnimals=20）或屍體/nestBox
擠掉有效槽時最容易觸發；兔子爆量案例與此形完全一致。

### 手術

`IsoHutch.load` 內雙參 `addAnimalInside` callsite 恰 1（單參多載在 update，descriptor 不同）redirect → `HutchLoadGuard.addInside(hutch,animal,sendEvent)`：

1. 先原樣委派 `hutch.addAnimalInside` 恰 1 次；成功或 mode=off 直接回原值。
2. false 且 `animalInside.containsValue(animal)`：重複 add（vanilla 已 warn），不救，避免雙槽同體。
3. 零 Rand 順序掃 0..max−1：第一輪找 animalInside＋deadBodiesInside 都空的乾淨槽；無則第二輪只找 animalInside 空槽。判空刻意用 `map.get(key)==null` 而非 containsKey：public map 若有 `key→null`，vanilla 視為空槽，helper 亦同。private
   `checkNestBoxPrefPosition` 無法直呼，但 vanilla 最終落位本來也不查。
4. enforce 有槽：補齊 vanilla 成功狀態的六步不變式：`animalInside.put(slot,animal)`、`animal.hutch=hutch`、`setPreferredHutchPosition(slot)`、`setHutchPosition(slot)`、`setItemID(0)`、`tryRemoveAnimalFromWorld(animal)`，回 true。preferred 不能漏：vanilla 成功時
   preferred 就是最後落位 key；漏補會讓後續進出籠／重骰看到陳舊位置（review-lane-grok 審查修正）。
5. 真滿（兩輪無槽）：`CRITICAL` log 動物 type/id＋hutch 座標，回 false；至少把靜默滅失變成可補償的有聲事件。helper 不創造第 21 個容量。
6. observe 有槽：印 wouldForce、回 false（不改行為）；救援段自身 RuntimeException／LinkageError → `anomalies++` 並退回 vanilla false。**原委派不包 try**，vanilla 拋什麼照拋。

`tryRemoveAnimalFromWorld` javap body 是 client-only（`GameClient.client && animal!=null &&
isExistInTheWorld` 才 remove）；server 上 no-op，照呼只是保持與 vanilla 成功路徑同構。load 的 `sendEvent=false` 本來就不走 sync 分支。

三態：`-Dmdc.hutchLoadGuard=1`／未設 enforce（預設）、`2` observe（只記不救）、`0` off（純委派）。client 安全：worldVersion≥212 的 client load 在 offset 191-209 直接
skip 動物 blob，迴圈不執行；且 loose class 只部署 server，無 server-only 判定 desync 面。

### 守門與行為測試

- vanilla load callsite 精確全序：`ALOAD0 → ALOAD7 → ICONST0 → addAnimalInside → POP`；TIS 若開始消費回傳或把 sendEvent 改 true，建置即紅。
- vanilla `addAnimalInside` 成功契約：42.20.3 恰 105 真指令；Rand×2、map put、hutch
  PUTFIELD、preferred×2、hutchPosition、itemID、tryRemove 的數量與順序全鎖。
- 手術後同一實參形狀只換 static helper、原 call 歸零、真指令不變、class-wide 差1。
- helper 原委派恰1、全 class 零 Rand、forceInto 六步各恰1且 backlink 是精確 PUTFIELD。
- `HutchLoadGuardTest` 三獨立 JVM，以 ZeroRandom 確定製造「有空 slot1 但 vanilla 101 次全撞 slot0」；另驗 clean-slot 優先、dead-body fallback、key→null、duplicate、20 隻全存活與第21隻 CRITICAL。變異拿掉 map put 必紅。

### 2026-11-10 42.22.2 對版（退役）

42.22.2 的 `IsoHutch.load` 改成 `addAnimalInside(animal, false)` 回 false 時再呼 `addAnimalInsideFirstFreePosition(animal)`，兩個都失敗才印警告（javap：唯一的 `addAnimalInside` 後面 `IFNE` 接 `INVOKEVIRTUAL addAnimalInsideFirstFreePosition`），`addAnimalInside` 也先 `isHutchPositionOccupied` 再 `pickRandomUnoccupiedHutchPosition`，「有空槽卻回 false、動物隨 GC 消失」已由原版修掉；刪除 `HutchLoadGuard`、`HutchLoadGuardTest`、`build.ps1` [9n] 與 PatchConfig 的 load 改道（`IsoHutch` ClassPatch 留給 W26），SmokeCheck 改釘這個原版形狀與 dist 不再出貨 helper，形狀再變就重新評估。復活：`git checkout 3f79700 -- patcher/game/zombie/mdc/HutchLoadGuard.java patcher/tests/hutch-load-guard`，再回填 PatchConfig／SmokeCheck／build.ps1 對應段。


---

<a id="2af"></a>
## 2af. 動物 LOS 節流閘（W18，server，預設 observe）

### 立案（2026-08-25 晚峰黑邊診斷的副產品）

67 人破歷史峰值 → 主執行緒單核飽和（99.9%R）→ fps 9.8→5.0 → 吞吐型黑邊。60 張 jcmd
stack（22:45-22:48、66 人）：**`IsoAnimal.updateLOS` 單一 leaf 25/60=41.7% 主執行緒**、LOS 家族合計 46.7%、無第二個 >5% 熱點；另一批 8/17 40 人層 18.3%（docs/isoanimal-updatelos-design-v1.md §1，該檔並有 server-only 七呼叫點表與 Lua 可達性分析，本刀直接引用）。結構（javap 對 42.20.3 jar）：每隻實體動物每 tick 掃
`getCell().getObjectList()` 全表（`Set`），迴圈唯一有效輸出＝對 zombie/player 呼
`behavior.spotted()`＋`spottedList={this}`；動物/載具/屍體/物理物件全被 instanceof 丟棄。放大係數 ~769 動物 × 全表數千項 × 10Hz。

### 手術

caller 側單 redirect：`IsoAnimal.updateInternal()V` 內唯一
`invokevirtual updateLOS:()V`（42.21.0 offset 205）→
`invokestatic zombie/mdc/AnimalLosGate.updateLOS(IsoAnimal)V`（1:1 同形，expectedHits=1）。`updateLOS` 本體不動（Lua/mod 直呼路徑照舊；W3-3 的兩處 prefilter redirect 保留＝防禦深度）。

enforce 幀輪轉：`floorMod((long)(identityHashCode(animal)*0x9E3779B9 >>> 16) + frame, N) == 0`
才轉呼叫（`floorMod(long,int)` 全程 long 無截斷），幀源＝vanilla
`MovingObjectUpdateScheduler.instance.getFrameCounter()`（`startFrame()` 每 tick +1）。**grok 對抗審查 BLOCKING 修正記錄**：v1 草案用 nanoTime 牆鐘窗口——單點抽樣在
tick=k×window 且 gcd(k,N)>1 時整個剩餘類永久 skip（fps5、N=4 ⇒ 半數動物視覺失明），恰在本刀要救的低 fps 情境發作；改用幀源後 Δframe=1 ⇒ gcd(1,N)=1、CPU 砍幅恆 (N-1)/N。**但 Δframe=1 是條件性事實，不是數學免疫**（三 lane review B1）：它成立於「server ⇒ `getUpdateSchedulerSimulationLevelForObject` 恆回 FULL ⇒ frameMod=1 ⇒
bucket 每 tick 全跑」這條 42.20.3 前提鏈——vanilla 的 bucket 本身就在做
`buckets[frame % frameMod]` 幀輪轉（`getID() % frameMod` 分子桶），TIS 若在 server 開
LOD 分級，動物被 update 的幀集合變 `frame ≡ getID() (mod frameMod)`，與 N 有公因數 ⇒
剩餘類永久失明。SmokeCheck 釘住承重前提（建置紅）。2026-12-26 起 W138（[2eu](#2eu)）會把遠處沒在動的動物放進每 4 幀一次的桶，helper 改成數這次更新涵蓋的幾幀裡輪到幾次：0 次略過，h 次就把 `perObjectMultiplier` 暫設成 h 掃一次，掃描頻率與每幀更新時相同（計 `lodSpan`；原本是直接放行、計 `lodPassthrough`）。mix 防 `-XX:hashCode` 切換與低位聚集。

行為代價（誠實語意——速率非單次延遲）：`spotted()` 是速率型副效應，skip ⇒ 速率 ×1/N。受影響：玩家/殭屍近距壓力累積、馴養 `playerAcceptanceList` 累加（dist<10 分支）、野生警戒與偷襲 XP 機會、`attackIfStressed` 起手機率、`lastAlerted` 衰減；另沿 W3-3 已接受結論承擔全域 Rand 序列位移（N 上調時重秤）。首次偵測延遲 ≤(N-1) tick。**故預設 N=2
保守出貨**（速率減半、延遲 ≤1 tick），體感驗證後 property 上調。`fleeFromChr` 依賴的
`spottedChr` 在 skip 期間保留殘值＝逃跑黏性反而更高。skip 時 `spottedList` 保持 `{this}`（動物版恆此值，零 server 消費者；Lua 讀取者看到與 vanilla 重建後相同值）。聽覺
`respondToSound` 不經 LOS 不受影響。

例外語意：主 try 只 catch `RuntimeException`（簿記 fail-open、anomalies++ 後照常轉呼叫）；**`LinkageError` 一律外逃＝fail-fast**（新 jar＋舊 loose class 的二進位不相容必須炸得可見，比照 ChunkRequestPacker rethrow 與 8/17 NoSuchFieldError 事故處置；review B2——否則
enforce 下 `getFrameCounter` 消失會變成每呼叫吞錯的完全靜默降級，heartbeat 在拋出點下游永遠印不出來）。vanilla 委派在 try 外原樣上拋；`maybeBeat()` 在簿記完成後執行、內部自包
RuntimeException（log 故障不外逃、不擋主流程、不再讓 forward 被記成 skip）。

三態：`-Dmdc.animalLosGate=2|observe`（預設，量 objectList.size 分布＋每 64 次 forward
夾測單次耗時；未知值落回 observe）／`1|enforce`／`0|off`——**parseMode() 文字別名比照家族四把三態刀**（review I2：數值 clamp 會把 `=off` 靜默變 observe、`=-1` 靜默變 off）；`-Dmdc.animalLosN`（clamp 1..16，預設 2）。heartbeat 每 4096 呼叫才讀時鐘、60s 節流（熱路徑不無條件讀 nanoTime，比照 AnimalRelevancyGate 慣例）。

### 守門與行為測試

- vanilla 前提：updateInternal 掛點恰 1、updateLOS 內 `getObjectList():Set` 恰 1＋零
  `lastSpotted` 引用（TIS 下放玩家尾段＝skip 不再零差，紅則撤刀重估）。
- 完備性回歸釘（七呼叫點表 #2）：`IsoPlayer.updateInternal1` 的 isAnimal 短路仍在（isAnimal 恰 1＋`IsoLivingCharacter.update` 恰 2＋玩家版 updateLOS 恰 1）——TIS 拆分流＝動物流入未節流的玩家版 updateLOS，紅則重估。
- helper：委派恰 2（off 直通＋主路徑 try/finally 夾測合一）、`getFrameCounter` 恰 1（幀源存在性）、主方法熱路徑零 NEW、全 class 零 Rand、具名 exception handler 只允許 RuntimeException（LinkageError 穿透；finally any-handler 允許）。
- **承重前提釘（review B1，五支）**：server⇒FULL 短路（`GameServer.server` GETSTATIC 恰 1＋FULL ≥2）、`getFrameMod` 真指令恰 5（`1<<idx` 全形狀）、`startFrame` LCONST_1/LADD 各恰 1、`bucket.add` 的 `getID()` 恰 1＋IREM 恰 1、`MOUS.update()` 每幀全桶掃描形狀（bucket.update
  恰 1＋simulationLevels/frameCounter GETFIELD 各恰 1——堵「隔幀呼叫 bucket 而 frameMod 仍 1」的雙保險共同盲區）。任一紅＝TIS 動排程結構，重驗 gcd 面。
- **client 支配釘（review I3）**：updateInternal 內 `GameClient.client` GETSTATIC 恰 1 且位於 callsite 前（server-only enforce 的 desync 防線，2n 教訓）。
- `AnimalLosGateTest` 七組態獨立 JVM（off 別名／observe／enforce N=4、N=2 出貨、clamp
  0→1、999→16／未知值 bogus→observe；MODE 與 N 皆自驗）：off 計數凍結／observe 對帳＋size 採樣兩分支（反射注入 objectList 的非 null 成功路徑精確對帳＋null cell 安全跳過）＋錯誤契約（簿記
  RuntimeException fail-open 恰一次委派、vanilla RuntimeException/Error sentinel 原樣外逃不計 anomalies）／enforce 四軌斷言——逐 (animal,frame) 公式 oracle（mutation 主力殺手）、同幀重複一致（輔助訊號）、4N 幀內每動物恰 1/N forward 幀（輪轉硬保證＝無失明）、相位分散（mix 退化成常數 ⇒ 全體同幀 ⇒ 紅）＋每 4 幀更新一次的動物照涵蓋的幀數補次數（加權後恰是每 N 幀一次，計 lodSpan；掃描拋例外也還原倍率）。
- mutation 6/6 全殺：恆 forward／判定反轉／`+`改`^`／改回牆鐘／拿掉 mix 五隻殺因「逐幀公式不符」＋拿掉當時的 LOD 直接放行一隻由 LOD 段殺（這段 2026-12-26 改寫，見 [2eu](#2eu)）。

### 部署與觀測

- observe 先行一晚：`sizeAvg/sizeMin/sizeMax`（objectList 組成，決定要不要第二刀清單替換）、`losAvgUs×forwarded` 對帳 41.7% 採樣佔比。
- 切 enforce（property 重啟）後驗收：晚峰 fps 對照（N=2 預期還回 ~20% 主執行緒——推估值，以 observe 實測回填）＋行為面抽查（殭屍咬雞/逃跑、馴養靠近速度、偷襲 XP、高壓動物起手）；AnimalSpottedPrefilter 計數下降屬預期；**`lodSpan` 在 W138 是 observe 或 off 時應恆 0**（非 0＝TIS 已在伺服器分級更新動物）。N 上調前重驗速率代價＋Rand 位移＋排程結構。
- **W18-2 AnimalLosScan 已於 2026-08-29 落地（預設 observe）**：W18 Gate 已佔用
  `updateInternal` 唯一 callsite，故不再新增 bytecode 手術；改為 Gate forward 路徑
  `invokestatic AnimalLosScan.updateLOS`（Gate off 仍直通、不經 Scan，kill switch 分層）。observe＝純 timing wrapper（`calls/elapsedNs/sumObjects`）量 Gate enforce 後的真實殘餘；on 才啟用保守裕度平方預篩（`d² > (threshold+0.25)²`）消除遠距 pair 的 sqrt/
  `tryCastTo`/prefilter 白繳；**threshold 每個 zombie/player candidate pair live 讀**（W3-3 must-keep：前一 pair 的 mod behavior 可動態改 spottingDist；讀取異常該 pair
  全額 delegate，禁止沿用舊 gate）。邊界帶與近距全額 delegate W3-3，與現行行為
  bit-exact（含 RNG）。三態 `-Dmdc.animalLosScan=0|off/1|on/2|observe`（預設 observe）；on 等 observe `ms/s` 與 jstack 佔比互驗後才離峰 canary（加速比 ≤1.1× 即撤）。review 修正：Gate banner 在 sample t0 前完成；delegated 只計實際 prefilter 呼叫。SmokeCheck 鎖 42.20.4 本體/caller census/live-threshold/GameTime前綴；行為測試鎖
  off/observe/on、遠距 fast skip、lastAlerted 負值 clamp、近距 delegate、12.2 邊界帶、隱形玩家、null fallback、**pair 中途 spottingDist 10→100 後下一 pair 必須 delegate**。**2026-08-29 晚峰 observe 判定（80+ 人破峰值）**：Δbeat 差分 580 calls/幀 ×
  avgUs=55（累積均值，瞬時更高）≈ 31.9ms/幀；主迴圈 3.2fps（幀長 ~312ms）⇒
  **殘餘 ≈10–13% ≥ 8% 門檻，on canary 解封條件成立**（objAvg 2035→峰值更大、sizeMax=2611；離峰 19 時僅 6.7%——佔比隨人數/動物/objectList 線性）。scanned/fastSkipped/delegated 恆 0（observe 不走 fast path，語意正確）、fallbacks=0、anomalies=0、Gate forwarded ≈ Scan calls 對帳成立、Gate 與 Scan
  avgUs 一致（wrapper 開銷不可見）。**canary 已排入：8/29 20:5x 將
  `-Dmdc.animalLosScan=on` 寫入兩份 JVM json（serverfiles＋canonical，bak
  `.bak-20260829-losscan`），下次重啟自動生效、為該次重啟唯一變更**；驗收＝on 實測
  avgUs ÷ observe 基線（離峰 25／晚峰 55，以 objAvg 校正規模差），加速比 ≤1.1× 即改回 observe 撤刀。scanned>0、fastSkipped≫delegated、fallbacks/anomalies=0 為健康指紋；AnimalSpotted（W3-3）skipped 增速驟降屬預期（歸屬轉移到 fastSkipped）。**2026-09-02 on canary 驗收（8/30 00:12 起 on，對照 8/29 20-14 observe 基線）**：on 期 `avgUs` 35–43 @ `objAvg` 2809–3119（9/1 21-21 晚峰 40@3076、9/2 00-41 離峰
  43@3119、9/1 18-26 晚峰 35@2809）vs observe 基線 53–55 @ 3298 ⇒ objAvg 線性校正後**加速比 ≈1.25×（> 1.1× 門檻），保留 on**；`fastSkipped` 26.2G／`delegated` 9.2M（pair 級 99.96% 走 fast path）、`fallbacks=0`、`anomalies=0`、Gate `forwarded` ≈ Scan
  `calls` 對帳成立。**但 pair 級 99.96% 只換來 ~25%**＝迴圈本體（`Set` 迭代＋instanceof＋距離平方，≈35ns/pair × ~1136 pair/call）仍有固定成本。當時判為下一步須換資料來源；2026-09-11 覆核發現非目標的純取值／計算仍可再提前排除，先採下方較小修改。

### 2026-09-11：非目標種類提前排除

只把 `AnimalLosScan.updateLOS` 原有的「非殭屍、非玩家」排除移到 self 分支之後、XYZ／高度／距離平方／所在格讀取之前。`IsoAnimal` 繼承 `IsoPlayer`，所以排除其他動物的條件不可刪；null 則仍落到原 `getX()` 拋 NPE，不被新 `instanceof` 判定靜默略過。原版相關 getter 為純欄位讀取；不承諾涵蓋任意第三方 Java 子類在 getter 中加入的副作用。

physics／vehicle／grapple-only／self 順序不動；有效目標走訪順序、每 pair 即時
`spottingDist`、`lastAlerted` 前綴與既有 Rand 路徑不動。Gate 與 Scan 模式不改，不提高 N、不削減視力或聽覺，也沒有新增快取、執行緒、旋鈕或 bytecode 掛點。**仍是原 Set 全掃**；省掉的是無效候選的逐物件工作，不宣稱已實作專用候選清單。

驗證沿用 off／observe／on 三模式，補混合物件與 self 的有效結果原序、前一個目標修改視距後下一個目標仍即時可見，以及 null 前綴保留／後綴中斷。相同行為案例在舊 helper
與新 helper 均通過；不為了量速度斷言某個 getter 應被呼叫幾次。

本機拋棄式 A/B 以同 JVM 兩個隔離 helper、同一真 `HashSet` 的 4,800 個物件，五個 JVM 樣本、各 11 輪交替量測；每側暖機 10,000 次，先排除首次 heartbeat。每輪在計時外對帳 fast/delegate/fallback/anomaly／原版委派與 consumer 效果，避免把錯走 fallback 或漏做有效工作量成加速。非目標占 25%／50%／75% 的合成負載分別約
**1.4–1.5×／1.7–1.8×／2.7–2.9×**；全為有效目標時近乎持平。兩側每次掃描配置量同為
32 bytes（原 Set iterator），未新增逐物件配置。

這是固定物件清單的**本機合成負載結果，不是正式服 FPS 或視線耗時的改善比例**。正式部署仍須獨立切換，再用既有 Scan timing、相近 objectList 規模與負載驗收；`fallbacks/anomalies` 應為 0，N 與有效判定保持不變。不因本機加速就混入候選快取方案。

---

<a id="2ag"></a>
## 2ag. 車輛永久移除授權守衛（W19，server，預設 observe；本版純觀測）

### 立案（2026-08-23 Player-F 案＋2026-08-28 三方核實）

正式服 8/23 三輛未認領完好車（`Trailer_Livestock` id=462、`StepVan` id=468、`SmallCar`
id=173）被玩家以噴燈拆解永久刪除——`vehicles.db` 整列 DELETE，MVCK 認領車倖存（internal-analysis `reports/incidents/2026-08-23-Player-F-拖車被拆.md`）。源碼定罪（42.20.4 逐項實查＋codex/grok 雙 lane 獨立復核）：

- vanilla `VehicleCommands.lua:359-366` 的 `Commands.remove` 直呼
  `vehicle:permanentlyRemove()` 且**無任何權限檢查**（同檔 `repairPart:345-357` 有
  `checkPermissions(player, Capability.UseMechanicsCheat)`，`remove` 沒有）；dispatcher
  `:457-467` 只驗 `module=='vehicle'`。
- Java 側 `GameServer.receiveClientCommand`（:2289-2297 反編譯）對 vehicle/remove 有一道**形式閘**，但其中 `NetworkPlayerAI.isDismantleAllowed()`（NetworkPlayerAI.java:647-649）**恆回 true**＝實質全放行——TIS 自留的 hook 點從未實作。
- **Player-F 案實路不經 Commands.remove**：`ISRemoveBurntVehicle.lua:135` 是 shared timed
  action 的 `complete()`，在 server 端 Lua 直呼 `permanentlyRemove()`（Nep Dismantle Any
  Car 只改 client 選單開放完好車，server 跑的 complete 是 vanilla 的；其 `isValid` 只驗噴燈不驗燒毀）。⇒ Lua 層只蓋 `Commands.remove` 攔不到本案；換裝任何拆車 MOD（VSO 等）也都委派到同一 vanilla 能力。**唯一交匯點＝Java 咽喉 `permanentlyRemove` 本身。**

### 咽喉 caller census（SmokeCheck 全 jar 釘死＝4）

| callsite | 語境 | server 可達 |
|---|---|---|
| `LuaManager$GlobalObject.removeVehicle` | `!GameServer.server` 分支（javap offset 44-54） | 否（死路徑，守衛被 SmokeCheck 釘住） |
| `RandomizedWorldBase`（:442 反編譯） | 世界事件清理 | 是（合法維運） |
| `VehicleManager.removeVehicles`（:50） | admin `/remove vehicles` 批次 | 是（合法維運） |
| `BaseVehicle.setSmashed`（:10442） | 換殼重建（先刪舊車再 new） | 是（合法維運） |

Lua 端另有三個入口全走上述咽喉：`Commands.remove`（client command——admin 機械面板
`onCheatRemove` 與任意玩家偽造/委派 command **同路**）、`ISRemoveBurntVehicle`（timed
action）、其他 MOD server Lua 直呼。

### 手術（headCall，純觀測）

`BaseVehicle.permanentlyRemove()V` 頭部 headCall → `zombie/mdc/VehicleRemoveGuard.onRemove
(BaseVehicle)V`（`ALOAD 0 → INVOKESTATIC`，與 W15 preupdate 同機制，真指令 +2、expectedHits=1；掛在既存 W3-4 BaseVehicle ClassPatch 上——同 class 不得開第二個
ClassPatch，否則後者從 vanilla 重讀覆蓋前者的手術）。vanilla 頭部形狀 `iconst_0;
istore_1` 起、單一尾部 RETURN（javap 42.20.4 offset 0-88）。

每刪除一行 log：`remove#seq vid script pos claim caller lua nearest near`。

- **caller 分類**：`Thread.currentThread().getStackTrace()` 取第一個非 mdc/非咽喉自身
  frame（Java 維運 caller 直接可辨）＋全 stack 掃 `se.krka.kahlua.`/`zombie.Lua.` 前綴（＝Lua 驅動）。低頻刀（日常刪車每日數十次量級）成本可忽略。
- **MVCK 認領狀態（六路，來源＝MVCK 42.15 源碼實證）**：車輛 modData 的 `SQLID` 只是
  imprint 印記——**`unclaimVehicle` 不清印記**（MVCKServer.lua:120-147），SQLID 存在≠
  仍認領；owner 真相在 Global ModData 表 `MVCKByVehicleSQLID`（key=SQLID →
  `OwnerPlayerID`，MVCKServer.lua:53/69/90）。狀態：`unclaimed`（無印記）／`stale-imprint`（有印記、表無條目＝已解除）／`claimed:<owner>`／`no-mvck-table`／`no-moddata`／`unknown-*`（讀取失敗記錄而非靜默放行）。helper 全程唯讀（SmokeCheck 釘零 rawset）。
- **近距玩家**：`GameServer.getPlayers()` 掃最近距離＋32 格內名單（cap 3）——「借位刪車」訊號。環境不可用（測試 JVM）回占位。
- rate limit：10s 窗上限 20 行完整記錄、超限 `suppressed++`（防未知高頻迴圈刷版；正常頻率遠低於此）。

### 為什麼本版不 enforce（三方審查一致）

授權判定需要 (requester, vehicle) 對，而咽喉點只有 vehicle——requester 藏在 Lua 層（client command 的 player／timed action 的 `action.character`）。三個 enforce 候選全數有致命面：只蓋 `Commands.remove`（Lua）漏 timed-action 實路；單點 ThreadLocal 橋（receiveClientCommand）橋不到 `NetTimedAction.perform`（:132-137）的第二來源；純車況規則（燒毀放行＋完好拒）**誤殺 admin 刪完好車**（admin 與惡意同走 command、Kahlua
frame 分不出人）並擋 `setSmashed` 換殼。enforce 條件（候選：admin capability OR
認領者+距離+燒毀；unclaimed burnt 是否 public 需明寫）待 observe 回答「合法刪除頻率與 caller 分佈」後另案設計；屆時身分橋需同時覆蓋 receiveClientCommand 與
NetTimedAction.perform 兩個入口（W14 ThreadLocal 捕獲＋finally 清除慣例）。

kill switch：`-Dmdc.vehicleRemoveGuard=2|observe`（預設）／`1|enforce`（**本版
observe-alias**，比照 W16）／`0|off`（純早退）；文字別名＋未知值落回 observe。

### 守門與行為測試

- SmokeCheck：全 jar `permanentlyRemove` 呼叫點恰 4 且逐類分佈釘死（總數＋分佈雙鎖堵互抵；TIS 新增 caller＝observe 分類器過時＝建置紅）；`GlobalObject.removeVehicle` 的
  `GameServer.server` 守衛存在（死路徑前提）；手術後 headCall 全序＋真指令恰 +2；helper
  契約（零 `permanentlyRemove` 遞迴、`getStackTrace` 恰 1、claim/onRemove 零 rawset）。
- `VehicleRemoveGuardTest` 三組態獨立 JVM（observe 預設／1=observe-alias／off 文字別名，MODE 自驗防 property 假綠）：caller 分類三向（Kahlua 反射鏈／Java 維運 frame／setSmashed 自呼跳自身）＋MVCK 狀態機全六路（GlobalModData 注入）＋空殼 vehicle 整段不炸（觀測刀不得擋刪車）＋rate-limit 30 連打→20 記錄/10 壓制。

### 部署與觀測（驗收）

- observe 一輪（建議 ≥7 天，涵蓋週末晚峰）後能回答：合法刪除頻率（burnt 拆解／admin
  批次／世界事件 各多少）、可疑事件（完好＋unclaimed/stale＋Lua 驅動＋近距玩家非 admin）是否存在。
- 車輛數量驗證**不用** `vehicles.db` 總列數（新車生成會抵銷刪除）：以本刀 log 的
  per-vid ledger 對照 DB 差分。
- 立即止血屬營運面（移除 Nep 或降 admin-only＋`MVCK.ServerSideChecking=true`），與本刀互補不互替（8/25 稽核建議 #5/#6）。
- **2026-09-02 收案（8/28–9/2，6 天 285 筆）**：`claim=unclaimed` 264／`stale-imprint`
  16／`claimed:<owner>` 5（**全是認領者本人**，near=[owner]）；100% `lua=true`（Kahlua
  反射鏈）、`nearest≤2` 格 267 筆＝玩家親手拆；script 分佈為一般車（SmallCar 30、CarNormal 23、SmallCar02 17…），`CarNormalBurnt` 僅 4。**六天內零「他人認領中的車被拆」**
  ⇒ 「只保護已認領車」在此窗會擋 0 筆、「完好未認領拒拆」會擋 264 筆合法玩法（含 MSW
  裝載，8/28 已知語意混雜）——enforce 沒有任何規則有數據支持。**決策：本刀收成純鑑識帳本（observe 保留、每筆 rate-limit 內記錄），不 enforce；Player-F 類事件靠帳本事後對帳＋營運規則（MVCK 認領）處理。**
---

<a id="2ah"></a>
## 2ah. 衣物同步守衛（W20，server，預設 observe；(b) 已於 42.22.2 原版修好退役）

### 立案（2026-08-28 三方核實的三個 log 叢集）

8/28 當輪 68 分鐘（分析 repo errors.txt）：ERROR 1,589，其中
`INetworkPacket.send> Exception thrown` ×362＋NPE 指紋 ×363＋`SyncVisualsPacket.parse > Player h...` ×129——三叢集合計約 490。**362 是 per-connection 放大值**（`INetworkPacket.send` :124-133 的 try-catch 是
per-connection；`sendToRelative`/`sendToAll` 對每條 relevant connection 各
getPacket＋setData＋各自炸），且 (a)(b) 混在同一指紋，實際邏輯事件數遠小於 362、分解靠本刀計數。

**(a) ContainerID square-null NPE**：`IsoGameCharacter.addHole` →
`BloodClothingType.addHole` → `Clothing.setCondition`（condition≤0 → :817
`isWorn()&&isRemoveOnBroken()`）→ `Unwear(true)` → `GameServer.sendRemoveItemFromContainer`
→ **sendToRelative 分支**（:2452＝`container.getCharacter()` 非 IsoPlayer——玩家自身走
:2450 且 ContainerID 有 IsoPlayer 專用分支，**受害主體是殭屍/屍體等非玩家角色**）→
`ContainerID.set(ItemContainer)` :94 → 雙參 set 的 ObjectContainer/IsoObject 分支
`o.square.getObjects()`（javap offset 197/233）**無 null 守衛**。square 矛盾根源（codex lane 定位）：`Unwear` :120 用 `c.getSquare()!=null` 放行（`IsoMovingObject.getSquare()`＝`current ?: square`），ContainerID 卻直讀 raw `square`
field——IsoGameCharacter 建構只填 current。NPE 被 per-connection catch 吞掉後
`Unwear` 的 `inventory.Remove`＋`AddWorldInventoryItem` 照常執行 ⇒ client 未收到移除通知＝黏性 desync（可能「身上副本未消＋地面副本出現」的複製視覺）。

**(b) tint NPE**：`SyncClothingPacket$ItemDescription` 帶參 ctor 對 baseTexture/
textureChoice 都有 `getVisual()==null ? -1 :` 守衛（offset 39-87、IFNONNULL×2），**唯獨 tint 直呼 `getVisual().getTint()`（offset 91-101）**——vanilla 同一 ctor 自防兩行漏第三行。`getVisual()` 於 clothing asset 不存在/未 ready 時清成 null（InventoryItem 反編譯 :2320-2333）⇒ 該玩家每次 SyncClothing 廣播（IsoGameCharacter
:3470、Clothing :1012/:1061/:1111 等 sendToAll）對每條 connection 各炸一次＝**該玩家衣物同步黏性全滅**。

**(c) visuals count mismatch**：`SyncVisualsPacket.parse` :57-130 以 server 本地 player
重建 itemVisuals（:60）、讀 wire count（:61）、不符即 error＋**整包 return**。server
console 的 "Player has X ... sync Y"＝server 本地 X、client 宣稱 Y（**client 多
server 少**，8/28 樣本 14/15）。`isConsistent` :53 同判 ⇒ 不 process/forward。

### 三叢集關係（核實定案＋待 observe 證偽）

- (a)→(c) **因果不成立**：(a) 主體非 IsoPlayer，SyncVisuals 只對玩家。
- (b)(c) **強共同根因假說**：`WornItems.getItemVisuals` 跳過 null-visual item（WornItems.java :155-167），SyncClothing.set 的 lambda 只濾 item/getItem() null——同一件 null-visual worn item 同時讓 (b) ctor 炸、讓 server itemVisual count 比
  client 少 1 ⇒ (c) 的 wireMinusLocal=+1。observe 以「(b) 的 player 與 (c) 的 player
  同一人＋diff 恆 +1」定罪；若 (c) 無 null-visual 玩家或 diff 分佈雜訊化則分流。MirageWardrobe（wid 3770186452，8/17 起在服）歸因也依此，不預設成立。

### 手術（1 headCall 多 slot＋1 headCall＋4 redirect）

| 掛點 | 手術 | expectedHits |
|---|---|---|
| `ContainerID.set(ItemContainer,IsoObject)V` 頭部 | headCall slots={1,2} → `ContainerIdProbe.onSet`（**多 slot headCall 首用**：aload_1→aload_2→invokestatic，真指令 +3、峰值 2、frames 不需增補） | 1 |
| `SyncClothingPacket.set(IsoPlayer)V` 頭部 | headCall slots={1} → `ClothingSyncGuard.onClothingSet`（ThreadLocal 記組包對象） | 1 |
| `ItemDescription.<init>(WornItem)V` | redirect `ItemVisual.getTint()` → `tintOf(ItemVisual)`（1:1 同形） | 1 |
| `SyncVisualsPacket.parse` | redirect `PlayerID.getPlayer()` ×3 → `parsePlayer`（捕獲 parse 對象）＋`DebugType.error(Object)` ×1 → `onVisualsMismatch`（資訊超集行：原訊息＋player＋signed diff＋分佈計數） | 4 |

- **(b) 語意**：off＝直通（null 就地 NPE，vanilla 等價）；observe（預設）＝記錄後拋
  NPE（**保 vanilla 失敗語意**——同樣被 send 的 per-connection catch 吞，行為零差、log 指紋換成可歸因版）；enforce＝null visual／null tint 都回 `ImmutableColor.white`（**只保序列化存活**，transport liveness——接收端 process :190-207 仍有
  `getVisual().setTint` 假設，不宣稱端到端根治）。**禁止改成 lambda 過濾整件 item**：`SyncClothingPacket.process` 會把封包未列出的
  worn item 從遠端 `WornItems.remove`（SmokeCheck 行為錨釘死）＝把 asset 暫未 ready
  解讀成脫衣。
- **(c) 刻意不 enforce**：SyncVisuals 是純 positional 協定（wire 只有 count＋依序
  patch/dirt/blood，無 item identity）——「跳過異常項」「clamp 到 min(count)」都會把洞/血/condition 套到錯的衣服；vanilla 整包拒絕反而安全。修復方向只能是治成因（(b) enforce）或完整 SyncClothing reconciliation/resync（另案）。
- **(a) 刻意不修**：修復要動封包定位語意（改讀 getSquare() 或 null 時換 ContainerType
  fallback），影響所有容器封包——等本探針分解（o class 分佈、square vs getSquare 差、caller）後另案。
- (b) 的 NPE 現況無 pool 洩漏疑慮：PacketsCache 是 per-connection 每 PacketType 長存
  handler，setData 失敗時尚未 startPacket（codex lane 查證）——helper 也不在 packet
  欄位留狀態。

### 守門與行為測試

- vanilla 前提釘：ctor `getVisual=5、getTint=1、IFNONNULL=2`（**TIS 補上守衛時
  IFNONNULL 變 3＝(b) 撤刀訊號**）；write 內 GETFIELD tint=4（第二 NPE 點）；process
  的 `WornItems.remove(InventoryItem)`=1（禁止過濾的行為錨）；parse `getPlayer=3、
  error(Object)=1、getItemVisuals=1`；雙參 set `raw square=6／getSquare=0／getObjects=2`＋單參呼叫雙參=1（兩層 set 結構）。
- 手術後：三 headCall 全序（`headCallSlotsOk` 多 slot 版首用）＋真指令對帳（+3/+2/不變）；redirect 原呼叫歸零；**負對照**：`SyncVisualsPacket.write` 未被動（redirect 是
  method-scope，write 的 getPlayer 保持 vanilla）。
- helper 契約：tintOf 委派 2（off 直通＋非 null 主路徑）、white 引用 2（兩個 enforce
  出口）；onVisualsMismatch 的 error 出口恰 1（off/observe 同 sink，資訊超集不翻倍）；parsePlayer 委派 1；onSet 的 getStackTrace 恰 1（square-null 時才走）。
- `ClothingSyncGuardTest` 三組態獨立 JVM（observe 預設／tint enforce／三把全 off，模式自驗）：parseCounts 三例（+1/-1/格式不符→null）、tintOf 三態（observe 拋 NPE
  帶刀名、enforce white＋repaired、off 直通 NPE 計數凍結）、tint-null 三態、mismatch
  signed diff 分佈（plus/minus/other 各 +1）、ContainerIdProbe 分解計數（objectNull/
  squareNull/正常路徑）與 off 純早退、caller 分類（跳過兩層 ContainerID.set）。

### kill switch（三把分離、獨立降級，比照 W10）

`-Dmdc.containerIdProbe`（0|off／2|observe 預設）；`-Dmdc.clothingTintGuard`（0|off／1|enforce＝null→white／2|observe 預設）；`-Dmdc.visualsMismatchProbe`（0|off／2|observe 預設）。未知值一律落回 observe。

### 部署與觀測（驗收）

- observe 一輪後能回答：(a) 的 o class 分佈（殭屍/屍體/其他）與 square-vs-getSquare
  指紋、(b) 集中在哪些玩家與 fullType（nullTint 路徑帶 item）、(c) 的 diff 符號分佈與 player、(b)(c) 是否同人＝共同根因定罪、是否集中 MirageWardrobe 物品。
- (b) 開 enforce（`-Dmdc.clothingTintGuard=1`，需重啟）後驗收：`nullVisual` 續計但
  `repaired`>0 且 send-exception 指紋中 (b) 份額歸零；**不看 ERROR 總量**（(a) 未修）。若 (b)(c) 同根因成立，(c) 的 129 條應同步顯著下降——這是免費的因果驗證。
- 玩家面回歸：無新「衣服脫不掉／別人看不到我衣服」回報（enforce 只影響 tint 序列化，白色 tint 是可見但無害的降級指紋）。
- **2026-09-02 巡檢收案（8/28–9/2 observe＋(b) enforce 各一輪）**：nullVisual 8 天 480+ 筆**全部 `player=Player-G`**，enforce 生效後 `action=white`、send-exception 指紋消失；(c)
  mismatch 仍在（8/30 21-46 ×6、9/1 00-06 ×20，全 Player-G、`wireMinusLocal=+1`）——同根因（同人同號）成立，但「enforce 讓 (c) 下降」的預期**不成立**：tint 修復只保序列化，`getItemVisuals` 少算 1 的機制未動，(c) 要等那件物品被找出並處理。**(a) 主體推翻**：squareNull 全部是 `o=IsoPlayer`（`getSquare=non-null(current)`、`container=none/IsoPlayer`、caller `SyncItemFieldsPacket.setData:135`），非殭屍／屍體；對應 `Error with packet of type: SyncItemFields` 40/2 天；低頻（1–5/session），維持不修。

### W20-2：nullVisual 物品歸因（2026-09-02）

nullVisual 路徑印不出物品——redirect 只換了 `getTint` 的 receiver，而那個 receiver 就是
null（`nullTint` 路徑才有 `describeItem(visual)`）。補一刀 ctor 頭部 headCall
`ItemDescription.<init>(WornItem)V` slot 1 → `ClothingSyncGuard.onItemDescription(WornItem)`（ThreadLocal 存當前 WornItem；ctor 頭部 `aload_1` 只碰參數不碰 uninitializedThis，super 之前合法，`-Xverify:all` 通過），nullVisual 行改印 `item=<fullType>@<bodyLocation>`（任一環節缺→`?`，`ItemBodyLocation.toString()` 走 Registries、失敗落回 `?`）。`expectedHits` 1→2（headCall＋getTint redirect）；SmokeCheck 釘 ctor 頭部全序、真指令 +2、helper 純 `ThreadLocal.set`（零 NEW／零 DebugLog／零 WornItem 呼叫）。部署後第一筆
`nullVisual#N player=Player-G item=…` 即物品歸因；MirageWardrobe 假說由 fullType 直接證實或排除。

### 2026-09-28 42.21 對版

三個掛點（`SyncClothingPacket.set`、`ItemDescription.<init>`、`SyncVisualsPacket.parse`）逐指令未變，ctor 的 tint 仍無 `getVisual()==null` 守衛（IFNONNULL 仍 2），`WornItems.getItemVisuals` 仍跳過 null visual，本刀原樣保留、不改碼。patch notes 的「Clothing condition is now handled server-side」是新增的
`BloodClothingType.setConditionAndSync`，不碰 visual／tint。

**觀察（待量測）**：42.21 的 `SyncVisualsPacket.processServer` 由手寫迴圈（排除發送者＋`isRelevantTo`）改為 `sendToClients(SyncVisuals, connection)`，只排除發送者並要求 fully-connected，**不再依距離過濾**——這是 patch notes「Synchronized players' appearance between chunks」的實作。每次外觀同步的出向封包數因此從「附近玩家」變成「全部在線玩家」，屬新的頻寬放大點。不影響本刀的 mismatch 判定（在 parse，每個上行包一次）。要不要比照 W26／W36 以 `RecipientWindow` 過濾，須先抓包量測 `SyncVisuals` 出向流量再評估；貿然依距離過濾會把 TIS 剛修掉的跨 chunk 外觀不同步帶回來。

### 2026-11-10 42.22.2 對版

**(b)／W20-2 退役（42.22.2 原版已修）**：`SyncClothingPacket$ItemDescription.<init>(WornItem)` 改成只呼叫一次 `getItem().getVisual()` 存進 slot 2，`ifnull` 時 `baseTexture`／`textureChoice` 給 -1，不是 null 才讀 `getBaseTexture`／`getTextureChoice`／`getTint`；之後 `tint` 仍是 null 就補 `ImmutableColor.white`——與本刀 enforce 相同。本節「撤刀訊號」預告的守衛已補上（形狀不同：IFNONNULL 從 2 變成 1 個 IFNULL＋1 個 IFNONNULL，所以是人工判定）。刪除 `ItemDescription.<init>` 的 `getTint` 改道與頭部 `onItemDescription`、`SyncClothingPacket.set` 頭部 `onClothingSet`（它只為 (b) 的 log 記玩家），兩個 class 不再出貨；`ClothingSyncGuard` 只留 (c)，`-Dmdc.clothingTintGuard` 失效（正式服 JVM json 裡的 `=1` 留著無害）。SmokeCheck 改釘退役依據：ctor `getVisual`=1、IFNULL=1、`getTint`=1、`ImmutableColor.white` 讀取 1，且兩個 class 不出貨。復活：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/src/SmokeCheck.java build.ps1 patcher/game/zombie/mdc/ClothingSyncGuard.java patcher/tests/clothing-sync-guard`（前三檔只取 W20 段）。

**(c) 重新錨定**：42.22 的封包玩家欄位由 `PlayerID playerId` 改成 `ConnectionPlayer player`，`parse` 在 `isConsistent` 之後只呼叫一次 `ConnectionPlayer.getPlayer()` 存進 slot 3，後段 `getPrimaryHandItem`／`getInventory` 改讀 `aload_3`（原本 3 處 `PlayerID.getPlayer()` → 1 處）。改道目標換成 `ConnectionPlayer.getPlayer()`、`parsePlayer` 參數型別跟著換，`expectedHits` 4 → 2（getPlayer 1＋error 1）；mismatch 的 `DebugType.error(Object)` callsite、`getItemVisuals` 與整包 return 語境不變。`ClothingSyncGuardTest` 改成 observe／off 兩組態（parseCounts、parsePlayer 委派與捕獲、mismatch 分佈）。W115（[2dw](#2dw)）起同一個 `SyncVisualsPacket` ClassPatch 在 `parse` 新增 `IsoPlayer.getItemVisuals` 改道並在 `processServer` 頭部加 `visualsApply`（`expectedHits` 2 → 3、總命中 4）。

---

<a id="2ai"></a>
## 2ai. 面向物件 sprite-grid null 守衛（W22，server，預設 on）

> **退役（2026-09-28，42.21.0 官方已修）**：42.21 的 `IsoGameCharacter.faceThisObject` 開頭改為
> `object instanceof IsoGameCharacter` 轉 `faceThisObjectAlt`，否則要求 `object != null &&
> object.getObjectIndex() != -1` 才繼續（javap offset 17–25：`getObjectIndex` → `iconst_m1` →
> `if_icmpne`／`return`）。守衛通過代表物件仍列在其 square 的 `objects` 中，`getSpriteGridObjects(…, true)` 必含 self，`getClosestSpriteGridObject` 不再回 null——本節記錄的 stale 食槽 NPE 前提已消失。下方「IFNULL/IFNONNULL=5」撤刀訊號因官方改用不同形狀的守衛而沒有觸發，是人工審計判定退役。改道、`FaceObjectGuard` helper、SmokeCheck W22 四項與
> `FaceObjectGuardTest` 一併移除；復活：`git checkout 8d2bee8 -- <檔案>`。以下原文保留當歷史。

### 立案（2026-09-02 全 patch 巡檢，log 最大單一例外源）

9/1–9/2 兩天 `ERROR: StateMachine.stateExecute> Exception thrown` **3386 次（≈70/h）**，100% 同一指紋：`NullPointerException: Cannot invoke "IsoObject.getFacingPosition(Vector2)"
because "object" is null` at `IsoGameCharacter.faceThisObject`；caller 全是動物狀態機——
`AnimalIdleState.execute` 2366／`AnimalEatState.execute` 1020（各自對 `eatFromTrough`／`drinkFromTrough` 呼叫 `faceThisObject`）。每次帶 8 行 stack，是本輪巡檢 log 噪音第一名。

### 根因（javap 對 42.20.4 jar＋反編譯）

`faceThisObject` 對 sprite-grid 物件（食槽等多格物件）先呼叫
`object.getClosestSpriteGridObject(getX(), getY())`（offset 200）再 `astore_1 / aload_1 /
getFacingPosition`（offset 203–206）**無條件解參考**。而 `getClosestSpriteGridObject` 在
`getSpriteGridObjects(result, true)` 回空清單時回 `null`（IsoObject:5436-5450）：「包含 self」只在 self 仍列於其 square 的 `objects` 清單時成立（5389-5395 的
`testSq.getObjects()` 迭代＋`object.getSpriteGrid() == spriteGrid`）——動物側
`eatFromTrough`／`drinkFromTrough` 指向**已移出世界的食槽**（拆除／搬移後動物側參照未清）或 grid 格在 server 端未載入（`getGridSquare` 回 null）時，清單為空 ⇒ NPE。100% vanilla。

**後果不只是噪音**：例外中斷該 tick 的 `state.execute`——`AnimalIdleState.execute` 的
`faceThisObject` 在前、`changeState(AnimalEatState／AnimalWalkState)` 在後，動物卡在 idle
不轉 eat/walk、每 tick 重炸直到參照被別的路徑覆蓋。與 W16/W17 的動物議題同域，機制獨立。

### 手術

`IsoGameCharacter.faceThisObject(IsoObject)V` 內唯一 `invokevirtual
IsoObject.getClosestSpriteGridObject(FF)` → `invokestatic FaceObjectGuard.closestSpriteGridObject
(IsoObject,FF)IsoObject`（1:1 同形，receiver 前置，`expectedHits=1`）。helper 委派 vanilla；結果 null 時回原 `object`（`getFacingPosition` 以 object 自身 x/y 計算＝面向舊位置），非 null
逐位元等價；委派拋出的任何例外原樣穿透（含 `getSquare()==null` 那類不同訊息的 NPE）。`faceThisObjectAlt` 內同名 callsite **刻意不動**（log 零命中；SmokeCheck 負對照釘死 Alt 仍
vanilla、class-wide 改道恰 1）。掛在既存 W7 的 IsoGameCharacter ClassPatch 上（同 class 不得開第二個 ClassPatch，W19 教訓）。診斷：前 32 次 fallback 印 class／sprite／square／呼叫者座標（可對回農場與食槽），之後只計數；heartbeat 每 2²⁰ 次 `calls/fallbacks/anomalies`。kill switch `-Dmdc.faceObjectGuard=0`（純直通，null 照回＝vanilla 語意）。

### 守門與行為測試

- vanilla 前提：`faceThisObject` 內 `getClosestSpriteGridObject=1、getFacingPosition(Vector2)=1、
  IFNULL+IFNONNULL=5`，且 closest 結果緊接 `astore_1→aload_1→aload→getFacingPosition`（`callFollowedByStoreLoadCall`：TIS 補上 null 檢查／換 slot／改鏈式呼叫時建置紅＝撤刀訊號）；`faceThisObjectAlt` 另 1、class-wide 2。
- 手術後：改道 x1、原呼叫歸零、真指令不變；Alt 未動；class-wide 改道恰 1；helper 委派恰 1、零 NEW、零 DebugLog（診斷在獨立方法）。
- `FaceObjectGuardTest` on/off 獨立 JVM（旗標自驗）：非 null 同實例轉發、null→原 object＋fallbacks+1（off 回 null）、半初始化物件診斷不炸、RuntimeException／Error 穿透、零 anomalies。

### 驗收

- `StateMachine.stateExecute` 的 faceThisObject NPE 歸零（vanilla 別處 NPE 仍會印、不混算）。
- 首批 fallback 詳細行的 sprite／square 對回食槽：預期是 `furniture_feeding_trough`／水槽且 square 已無該物件（stale 參照定罪）；若出現 square=null 或非食槽，重估根因分佈。
- 行為面：農場動物是否恢復進 eat state（食槽消耗、動物飢餓值）——與動物減少議題的關聯由 W17 之後的 apop 對照觀察，本刀不宣稱根治動物消失。
---

<a id="2aj"></a>
## 2aj. 卡讀條第二波觀測（W10-C，server，預設 observe；enforce＝打斷時補送 Reject）

> **2026-09-28 42.21 對版**：C（`NetTimedAction.start` tailCall）與 R（`ActionManager.update` 三改道）退役；W10-E（`ActionManager.stop` headCall＋`remove(BZ)` 改道）因官方已修退役；派送 bridge 精簡為動作封包 owner 檢查。詳見本節末「2026-09-28 42.21 對版」。

> **2026-11-10 42.22.2 對版**：動作封包 owner 檢查（`-Dmdc.actionOwnerCheck`）與 W78 執行者檢查（`-Dmdc.actionExecutorCheck`，[2cm](#2cm)）因官方已修退役，派送 bridge 只剩 W10-C 的 Request 上下文與 WorldSound 觀測；B 刀改道跟著原版改收 `IsoPlayer`。詳見本節末「2026-11-10 42.22.2 對版」。

### 立案（2026-08-28 回報、2026-09-02 落地）

W10（§2x，8/23 上線）根治「server 建構動作就炸 → 既不 Accept 也不 Reject」後，玩家 8/28 晚峰仍回報「讀條走滿不完成」（製作／做奶油／拆除；間歇、排隊多條卡一條、後續動作一起堵死）。兩份受害者 client log 在卡住當下**完全安靜**——零 error、零 Reject、零 `[NetTimedAction]`；server 端 W10 heartbeat `caught=0 rejected=0`＝W10 的目標情境根本沒發生。其中一份 log 顯示
DismantleAllAtOnce（wid 3761218629）一次排入 15 條 handcraft action，是「排隊多條卡一條」的直接背景。反編譯（42.20.4）定案 **三條 W10 未覆蓋、且在 server log 上零指紋** 的 server 路徑；本刀不猜哪一條是主因，把三條全量出來。

### 三條路徑（vanilla 事實，javap 對 42.20.4 jar）

- **B 靜默打斷**：`NetTimedActionPacket.processServer` 對每個新 Request 先
  `ActionManager.stopPlayerActions(playerId)`（offset 48）再 `start`；而 server 端
  `ActionManager.remove(B,Z)`（反編譯 :188-199）只移出清單＋`stop()`、**不送任何封包**（`startPacket` 恰 1 且在 `GameServer.server` 判定的 client 分支）。被打斷的 **Accept 中**舊動作在 client 端永遠等不到 Done／Reject——client 的 `isDone`／`isRejected` 都要靠回包。同 id 重送（client retry）不是打斷，另計。
- **C 30 分鐘路徑**：client 讀條長度用 client Lua 自算的 `maxTime`，server 何時 `perform`
  用 server 自算的 `endTime`（`NetTimedAction.getDuration`＝Lua `getDuration` ×20ms＋server
  專屬 `adjustMaxTime`）；`Action.setTimeData`（:30-31）在 `duration<0` 時直接
  `endTime = start + AnimEventEmulator.getDurationMax()`＝**1,800,000 ms**。`ISHandcraftAction:257-258`
  在 server 端 `craftRecipe` 為 nil 時就回 -1——ctor 不炸、零 log，client 讀條走滿後 server
  要 30 分鐘才 perform。**-1 對動畫驅動的動作是合法值**，故本路徑只能觀測不能 enforce。
- **R Reject 出口**：`ActionManager.update` 的 `Action.perform()`（恰 1）回 false 時走 Reject
  分支，但 Done／Reject 兩分支各自 `GameServer.getConnectionFromPlayer`（恰 2），回 null＝**封包不送**（同樣零 log）。量 `perform` true/false 分佈與 connection null 次數。

### 手術（1 redirect＋1 tailCall＋3 redirect；Request 上下文共用 W10-E dispatch）

| 目標 | 手術 | 語意 |
|---|---|---|
| `NetTimedActionPacket.processServer`（掛在 W10 既存 ClassPatch；總 `expectedHits=3`） | `ActionManager.stopPlayerActions` → `MdcTimedActionProbe.stopPlayerActions` | Request 取自 W10-E dispatch 上下文；先觀測同 owner 的 Accept 舊動作，再委派 vanilla 停止流程。不再另插 headCall |
| `NetTimedAction.start()V`（掛在 W10 既存 `nta` ClassPatch；`expectedHits=1`） | **TailCall**（每個 RETURN 前 `aload_0; invokestatic onStart(NetTimedAction)V`；單一 RETURN offset 57） | `setTimeData` 之後讀 `duration`／`endTime`，負值逐筆列出（type／name／player／endTimeDeltaMs） |
| `ActionManager.update()V`（**新 ClassPatch**；`expectedHits=3`） | `Action.perform()Z` → `perform(Action)Z`；`GameServer.getConnectionFromPlayer` ×2 → `connectionOf` | 1:1 同形；先委派 vanilla 再簿記 |

`TailCall` 詞彙隨 W16 退役被刪、本刀復用（`Patcher.TailCall`：`visitInsn(RETURN)` 前插兩條、`visitMaxs` 下限 1、無新 branch target ⇒ 不動 frames）。helper **放 `zombie.core`**（不是
`zombie.mdc`）：`Action` 是 package-private class、欄位 protected、`perform()` package-private，同 package 才能零反射直讀；唯一反射是 `ActionManager.actions`（private static），class init 一次快取，找不到即 `IllegalStateException` 外逃＝fail-fast（TIS 改結構時開機就紅，不會靜默直通）。

**enforce（B 唯一可安全修的一條）**：對被打斷的 Accept 中舊動作，模仿 `ActionManager.update`
Reject 分支（:87-96）的形狀——`state=Reject` → `startPacket` → `NetTimedAction.doPacket` →
`action.write` → `send`——用**同一物件**送出（W10 的 A 刀教訓：`this.write` 送錯物件＝Reject
永遠是 Request state）。client 收到 Reject 走 vanilla `isRejected→forceStop`，是既有路徑、無更差結果；連線 null／未 fully connected 則 `rejectsSkippedNoConn++` 不動 state。同 id 重送不補（那是 client retry，補送會拒掉它剛重送的那條）。C 與 R 在 enforce 下仍只觀測。

### 語意邊界（刻意不做的事）

- 不改 `setTimeData` 的 -1 退路、不縮 `getDurationMax`：-1 是動畫驅動動作的合法值，改了會讓合法動作提前 perform（消耗材料／產出成品的時序錯位）。
- 不在 processServer 拒絕新 Request 來「保護」舊動作：vanilla 語意就是新請求打斷舊動作（client 端 `ISTimedActionQueue` 也是這樣切換），要修的是「打斷後沒回包」，不是打斷本身。
- 不猜 R 路徑 connection null 的原因（斷線瞬間 vs 重連中）——先量 `connNull` 是否非零。

### 守門（SmokeCheck 六條）

- vanilla (B)：`processServer` 內 `stopPlayerActions=1`；`ActionManager.remove` 內 `startPacket=1`＋`GETSTATIC GameServer.server=1`（**server 分支零封包＝B 刀存在理由**；TIS 補送 Reject 時該條紅＝撤刀訊號）。
- vanilla (C)：`start` 內 `RETURN=1`、`setTimeData=1`；`setTimeData` 內 `getDurationMax=1`。
- vanilla (R)：`update` 內 `perform=1`、`getConnectionFromPlayer=2`。
- 手術後：`processServer` 的 `stopPlayerActions` 改道 x1／原呼叫歸零，真指令數不變；`start` 尾部 `aload_0→onStart`（`tailCallOk`：每個 RETURN 前兩條＋呼叫數＝RETURN 數）、真指令恰 +2；`update` 改道 1+2、原呼叫歸零、真指令不變。
- helper 契約：三委派各恰 1；`sendReject` 內 `write=1／doPacket=1／send=1`（補送形狀釘死）。

### 行為測試（`MdcTimedActionProbeTest`，獨立 JVM 四組態）

observe／enforce／觀測 off 均保持 connection scope；另跑 `actionRemoveScope=0` 的原版負對照。B 測試透過真 dispatch 上下文與實際 `stopPlayerActions`／`ActionManager.stop` 驗
Accept 才計數、同 id 重送不補 Reject、尚無登錄連線時安全跳過補送；不再使用 production setter
或直接呼叫私有觀測器。start 的正／負 duration、perform false、取消與錯誤邊界見下方 W10-E。測試先播種 Rand、以真 IsoPlayer／UdpConnection 的最小欄位初始化避免載入完整世界；`GameServer.server=true`，因此 scope off 真的會執行原版 server 移除，不以 no-op 當負對照。

### 部署與觀測（驗收）

- 開機 `[TimedActionProbe] 首次生效 mode=2`；heartbeat（每 256 個 start 檢查、60s 一行）`starts/negativeDuration/interruptCalls/interruptedAccepted/sameIdResend/rejectsSent/
  rejectsSkippedNoConn/performCalls/performFalse/connLookups/connNull/logged/suppressed/anomalies`；逐筆行 10s 窗 20 行 rate limit，`anomalies` 必須恆 0。
- 一個晚峰後看三類份額：`interrupted#`（含 `waitedMs`——已等接近 client maxTime 卻被打斷＝玩家體感「走滿不完成」的直接指紋）vs `negativeDuration#`（type 分佈：預期 `ISHandcraftAction`
  server 端 recipe nil）vs `performFalse#`／`connNull`。份額決定下一步：B 佔大宗 ⇒ 開
  `-Dmdc.timedActionProbe=1`（需重啟）並驗 `rejectsSent>0`、玩家回報下降；C 佔大宗 ⇒ 回到
  Lua 層（哪些 recipe 在 server 端 nil、與 DismantleAllAtOnce／Neat_Crafting 的關聯），Java 側無安全刀；R 非零 ⇒ 另案查連線生命週期。
- 官方回報：B（server remove 不回包）與 C（-1 → 30 分鐘）各自成案，等本刀數據後補進
  `docs/report/` 的 TIS 回報（B-R1 更新＋兩份新報告）。

### 2026-09-08 校正：W10-E 以真實連線隔離取消

**先撤回舊歸因**：9/7 observe 與初版 `scope=player` 都把 GeneralAction 解析出的 `playerId`
當成發送者。真 wire 已否證這個前提，因此舊 `1438`／`706` 分類、`98% 已完成後取消`、「少數帳號發起」與 `spared(scope=player)` 成功論全部不可再作為跨玩家受害數或修復證據。負 duration 也不等於無害。既有 W10-C 觀測只顯示當時未見 recipe-nil 製作型 -1 等情境，不能排除其他未觀察到的卡讀條機制。

**原版缺陷（真 jar／真 wire）**：

- `Action.id` 是各 client JVM 自己循環使用的 **255 個非零 byte**；不同連線會撞號，同機多人共用同一個計數器。Java 表示包含負數，不是整數 1–255。
- `GeneralActionPacket.setReject` 只寫 id/state。action id 66 的真序列化 bytes 為
  `42 00 00 00 ff`：Reject ordinal 0、player onlineID 0、playerIndex -1。server 於 index=-1 時查全域 player map，結果是目前的 0 號玩家或 null，**不是發送者**。
- `GeneralActionPacket.processServer` 直接 `ActionManager.stop(this)`，沒有 `getAction/copyFrom`。原版 `stop` 又只把 byte id 傳給 `remove`；server 分支對整份 queue 只比 id、停止命中者、不向其他 client 回 Done／Reject。
- 只在 `remove` 過濾 owner 還不夠：`NetTimedActionPacket` 的 Reject 會先 `getAction/copyFrom`
  改旁人 state；Fishing Reject 後仍可按全域 id 產生旁人的 Lua event。Request 的數字
  onlineID 與連線 slot 解析出的 player 也可能不一致，必須在查改既有 action 前驗證。

**現行手術與信任邊界**：

1. `PacketTypes$PacketType.onServerPacket` 最後唯一的 `INetworkPacket.processServer` 改道至
   `MdcTimedActionProbe.processServer`。原授權、parse、一致性、anticheat、warn／sync 全保留；receiver-first static bridge 只替換最後派送，ASM 重新定位原 labels。
2. Action 封包以 ThreadLocal 綁定**真正的 connection 與 packet**，`finally` 恢復上一層；可重入且例外後不殘留。W10-C Request 診斷共用這份上下文，已刪舊 `onProcessServer`
   headCall／`CURRENT_REQUEST`／測試注入 setter。
3. Request 先驗 owner 物件確實屬於該連線，以及 wire onlineID 等於該 owner 的 onlineID。不一致即拒絕派送，不能先 `copyFrom` 或向旁人補 Reject。
4. Reject 在原 packet method 的前後副作用之前直接進 scoped `stop`。候選必須同 action id，且其 owner **以物件 identity 屬於 connection.players**；不相信 packet 中的預設 owner，不以缺席／過期玩家的相同數字 id 認領。
5. 沒有 packet 上下文的 server 內部停止，只移除傳入的確定 queue 實例。封包缺連線、空 players、非 queue 實例等身分不明情況均不刪除，**不 fallback 全表**。
6. 先移出本連線整批命中者再逐一 `stop`／清 emulator，避免重入重刪。某筆失敗仍完成其餘已移出者的收尾，最後重拋首個例外並保留後續 suppressed 例外，不靜默吞錯。

`-Dmdc.actionRemoveScope` 預設開啟，橫幅為 `scope=connection`；只有 `0|off|vanilla`
回原版整表移除。與 `-Dmdc.timedActionProbe` 的 observe/enforce/off 獨立；關觀測不會關取消保護。W10-C enforce 的 interrupted 掃描同樣受 connection 範圍約束。

**回歸閉環**：四個獨立審查反例先重現失敗，再由同一組測試通過：NetTimedAction typed Reject
於下幀刪旁人、Fishing Reject＋bobber flag 產生旁人事件資料、Request 數字 id／owner
不一致覆寫旁人、首筆 stop 例外漏掉後續 emulator。另驗 GeneralAction 真 write→parse 的
0 號在線／離線、同機多人、重送同 id、無 own match、未知連線、stale owner、server 內部
identity、重入與 nested context；scope off 負對照**真的刪掉雙方同 id**。測試使用真遊戲類別及最小欄位初始化，不宣稱等同完整多人遊戲驗收。

**新計數與驗收**：

- `ownedRemoved`＝實際移出 queue 的數量，不代表 Lua stop 全部成功；`sparedOther`＝每次取消中保留的其他 owner 同 id 項目，可能重複計同一個動作，不是受害人數或成功率。
- `cancelsHandled`、`noOwnedMatch`、`unknownRefused` 分開看；`unknownRefused` 也含不可信 Request。`vanillaRemovals` 只在明示 off 路徑增加。未知身分 log 為 `untrustedAction`。
- 逐筆行列真 `connection`／`connectionPlayers` 與 queue owner；多位同機玩家不硬猜其中一人。`anomalies` 應為 0。必須另驗**本人合法取消仍有效**及玩家症狀，不能只看 spared 上升。
- 本輪尚未取得新版正式服驗收。W10-D 的 Reject 序列化證據另行對帳，不混作 E 的成功樣本。

**部署邊界**：新 manifest 移除舊 `PZNetKahluaTableImpl.class`，新增 `PacketTypes$PacketType.class`，且刪掉舊 helper 入口。升級須使用舊 manifest 完整卸載，再安裝新包，與受控重啟放在同一個窗口；不能刪了舊檔後讓已載入舊 caller 的 JVM 繼續等待排程。未做正式服部署／重啟前，修正只存在於新產物。

TIS 草稿：`docs/report/2026-09-07-tis-timed-action-followups.md` R2，**尚未提交**。

### 2026-09-28 42.21 對版

**W10-E 退役（42.21.0 官方已修）**：`ActionManager` 全面改以 (PlayerID, id) 分鍵——`stop` 呼叫
`remove(action.playerId, action.id, true)`，`remove` 的兩個 lambda 同時比 `Action.id` 與 `PlayerID.getID()`；`isDone／isRejected／isLooped／getDuration／getAction` 同改；`GeneralActionPacket.setReject(B, IsoPlayer)` 寫入發送者，client `LuaTimedActionNew` 以自己的 `playerId` 取消；`FishingAction.getLuaTable` 改用本封包 owner。`Action.write／parse`
無條件帶 playerId（local player 的 index≥0，server 以本連線 slot 解析）。本刀掛點 `remove(BZ)V` 已不存在，`onStop／removeById／removeForConnection／CURRENT_STOP／-Dmdc.actionRemoveScope` 全數刪除，`ActionManager` 不再出貨。

**C／R 退役**：§2bf 已記 1,600 筆負時長全是動畫動作的合法 -1、709 次打斷中 653 次是 ISWaitWhileGettingUp，R（perform false／connection null）沒有非零事證。刪 `NetTimedAction.start` tailCall 與 `ActionManager.update` 的
`perform`／`getConnectionFromPlayer`×2 改道（原版三條路徑仍在，只是不再量）。

**B 保留**：`processServer` 的 `stopPlayerActions` 改道與 observe／enforce／off 三態不變。42.21 的 server 端
`remove(PlayerID,B,Z)` 仍只移出＋`stop()`，唯一 `startPacket` 在 client 分支（SmokeCheck 改查新 descriptor）。原版 `stopPlayerActions` 已以 onlineID 過濾，舊的 connection scope 分支刪除；同 id 重送判定改用 bridge 綁定的
NetTimedAction 封包（只有這一種封包綁定）。heartbeat 改由每 256 次 `stopPlayerActions` 帶動（300 秒一行）：`interruptCalls interruptedAccepted sameIdResend rejectsSent rejectsSkippedNoConn unknownRefused logged suppressed anomalies mode ownerCheck`。

**派送 bridge 精簡（動作封包 owner 檢查）**：42.21 原版以 wire 上的 `PlayerID.getID()` 為查詢／取消鍵，但
`PlayerID.isConsistent` 只驗 `id != -1` 且解析得到玩家，不比對 onlineID 或所屬連線；`playerIndex=-1` 時 server
以 `IDToPlayerMap` 直接解析成其他連線的玩家，四個動作封包也沒有 anticheat。改造 client 因此能以他人 onlineID
取消他人動作，或送 Request 讓 `stopPlayerActions` 無聲打斷他人所有讀條。bridge 現在只做三件事：

1. 所有 `Action` 封包（GeneralAction／NetTimedAction／BuildAction／FishingAction，任何 state）派送前要求 owner 物件以
   identity 屬於本連線 `players`，且 wire onlineID 等於 owner 的 onlineID；不符就不派送，計 `unknownRefused`，逐筆 `untrustedAction#`（10 秒 20 行）。MODE_OFF 時照樣拒絕、不記錄。`-Dmdc.actionOwnerCheck=0|off` 回原版直通。
2. 通過者一律交回原版 `processServer`：取消、NetTimedAction 的 `getAction／copyFrom`、Fishing Reject 後的
   `OnFishingActionMPUpdate` 都照原版執行（舊版的 Reject 早退與 scoped stop 已刪）。
3. NetTimedAction 封包派送期間綁定為 W10-C 的 Request 上下文（try/finally 還原、可重入）；`WorldSoundPacket`
   照舊交給 §2at 觀測器。

**驗證**：`MdcTimedActionProbeTest` 四組態（observe／enforce／off／`actionOwnerCheck=0`）。四種動作封包以真 write→parse
產生帶他人 onlineID 的 Reject（GeneralAction 走 `setReject(id, player)` 的本地 slot，其餘走 index -1）：檢查開著時雙方同 id 動作不動；owner-off 負對照中原版確實取消了他人動作。合法取消交回原版只移除自己的同 id 動作，Fishing
Reject＋bobber flag 的事件資料屬於本人。偽造 Request（index 0／-1）在 `getAction／copyFrom` 前拒絕；owner-off 下原版把他人的動作改成 Reject。另驗同機多人 index 1、過期 owner 物件、owner 屬本連線但 wire onlineID 是同機另一人、空連線與缺連線。SmokeCheck 釘 W10-E 退役依據（`remove` 以 (id, PlayerID.getID) 分鍵、`setReject` 寫入發送者）、owner 檢查存在理由（`PlayerID.isConsistent` 不讀 onlineID／不查連線）、四個封包的原版取消入口、bridge 不呼叫
`ActionManager.stop／remove`，以及 `ActionManager` 不出貨。

**命中數**：`NetTimedActionPacket.processServer` 3→1、`NetTimedAction` 4→3（start 移除）、`ActionManager` 5→0（不再是
patched class）、`PacketTypes$PacketType.onServerPacket` 1 不變。部署時用舊 manifest 完整卸載，避免殘留舊的
`ActionManager.class`（它呼叫已刪除的 helper 方法）。

### 2026-11-10 42.22.2 對版

**B 保留**：`processServer` 的 Request 分支仍先 `stopPlayerActions` 再 `start` 新動作。原版改收 `IsoPlayer`（`ActionManager.stopPlayerActions(IsoPlayer)` 逐筆以 `isActionOf` 比兩邊 onlineID），改道描述子跟著改成 `(Lzombie/characters/IsoPlayer;)V`，命中仍 1；helper 判斷「同一位玩家的 Accept 舊動作」改用與 `isActionOf` 相同的 onlineID 比較。伺服器端 `ActionManager.remove(IsoPlayer,B)` 仍只移出＋`stop()`，整個方法零 `startPacket`（42.22 連 client 分支也不送），enforce 補送 Reject 的理由不變。

**owner 檢查退役（42.22.2 官方已修）**：原版把動作封包的玩家欄位換成 `ConnectionPlayer`。伺服器 `parse` 先由 `Player.parse` 把玩家清成 null，index 不在 0–3（`isInvalidIndex`）就 return，否則 `connection.getPlayerAt(index)`、再把 id 改成那位玩家的 onlineID，不再查全服 `IDToPlayerMap`（javap `ConnectionPlayer.parse` offset 45–114）；`Action.isConsistent` 委派 `Player.isConsistent`（玩家 null 回 false），四種動作封包都不覆寫，`onServerPacket` 遇到不一致只記 inconsistent、`sync` 後不派送。送進派送點的動作封包只可能代表送出連線自己的玩家，bridge 的 owner 檢查已沒有能擋的情況。刪除 `ownedByConnection`、`refuseUntrusted`、`unknownRefused`、`untrustedAction#` 行與 `-Dmdc.actionOwnerCheck`（設了也無效）。heartbeat 改成 `interruptCalls interruptedAccepted sameIdResend rejectsSent rejectsSkippedNoConn anomalies mode`。

**驗證**：`MdcTimedActionProbeTest` 三組態（observe／enforce／off）。B 與上下文綁定之外，改以真 write→parse 驗四種動作封包的原版行為：index 0 解析成本連線的玩家，交回原版只取消自己的同 id 動作（Fishing 事件資料屬於本人）；index -1、他人 onlineID、本連線的空 slot 都解析不到玩家、`isConsistent` 為 false，雙方動作不動。SmokeCheck 改釘 owner 檢查退役依據（`ConnectionPlayer.parse` 只用 `getPlayerAt` 並改寫 id、不讀 `GameServer.IDToPlayerMap`；`Player.parse` 先清 null；`Action.parse／isConsistent` 走 `ConnectionPlayer`；四種封包不另寫 `isConsistent`；TIS 退回時紅＝復活）與 W10-E 退役依據的新形（`stop→remove(IsoPlayer,B)`、`remove` 的兩個 lambda 以 `(id, isActionOf)` 分鍵、`GeneralActionPacket.setData` 寫入發送者）。

**部署**：helper 與 patched class 數不變（`MdcTimedActionProbe.class` 換新）。復活 owner 檢查與 W78：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/core/MdcTimedActionProbe.java patcher/tests/timed-action-probe`，SmokeCheck 與 build.ps1 對應段一併取回。

<a id="2ak"></a>
## 2ak. 每 Steam ID 帳號上限的登入期執法（W23，server，預設 on）

### 立案（2026-09-06）

服主要「同一個 Steam ID 只能一個帳號」。`MaxAccountsPerUser` 自 7 月起一直是 2、也真的擋過（`*_user.txt` 有 `MaxAccountsReached` 拒絕紀錄），但 whitelist 實查 **636 個 Steam ID 共 1284 個帳號**，單一 ID 最多 6 個。把 ini 改成 1 只擋「以後再建」，既有的多帳號照常登入。

### 根因（javap 對 42.20.4 jar）

1. `ServerWorldDatabase.authClient(String,String,String,long,int)` 只在「whitelist 查無此帳號名」分支呼叫 `isNewAccountAllowed`（offset 685）；既有帳號分支 offset 643 直接 `areturn`，**不做任何計數**。
2. `isNewAccountAllowed` 的計數 key 是連線 `getSteamId()`；家庭共享時是子帳號 ID，whitelist 存的卻是 ownerid ⇒ 每個子帳號一份新額度。
3. `LoginPacket.processServer` 每次登入都 `setUserSteamID`（offset 1320，`UPDATE whitelist SET
   steamid=? WHERE username=?`）⇒ `whitelist.steamid` 是「最後登入者」而非「建立者」，多人共用帳號名時計數基準本身在漂移。
4. 任一列具 `PriorityLogin`（role≥priority）整個 ID 無上限（vanilla 豁免）。

### 手術

`LoginPacket.processServer` 與 `GoogleAuthKeyPacket.processServer` 內各唯一的
`invokevirtual ServerWorldDatabase.authClient(…)` → `invokestatic
MdcAccountGate.authClient(ServerWorldDatabase,…)`（1:1 同形，receiver 前置，各 `expectedHits=1`）。helper 先委派 vanilla；`authorized` 才追加名額判定：以 key 撈 whitelist 列、依 `lastConnection`
由新到舊排序（NULL 最舊、同刻以 id 倒序），**帳號名的名次 < `MaxAccountsPerUser` 才放行**，新帳號則看既有列數；任一列 `PriorityLogin` 照 vanilla 豁免。拒絕時只改 `LogonResult`
的 `authorized=false`／`dcReason="MaxAccountsReached"`，後續 log 與 `AccessDenied` 封包全走 vanilla
既有分支（offset 218-223）。**不刪任何資料**，uninstall 即回 vanilla。

helper 放 `zombie.network`（非 `zombie.mdc`）：`ServerWorldDatabase.conn` 是 package-private。42.21 以前 loose class 與 jar 同 classloader、同 runtime package 可直接用（jar 未 sealed，manifest 實查）；42.22 起 jar 簽章，helper 改由 agent 以 `zombie.network` 的原版 class 為錨用 `Lookup.defineClass` 定義（同一個 ProtectionDomain 與簽章者），存取不變。

身分 key **預設連線 `getSteamId()`**（與 vanilla 同語意，家庭共享子帳號各算各的——使用者
2026-09-06 決定，實查有真的兩個人共用一套家庭庫同時在線）。`-Dmdc.accountGate.key=owner`
改為 `getOwnerId()`＋whitelist `ownerid` 優先，整個家庭合計 max 個。kill switch
`-Dmdc.accountGate=0`。`Exception`（含 SQL 例外）／`LinkageError` 一律 fail-open（回 vanilla 結果並記 `[AccountGate] fail-open`）；OOM、StackOverflow 這類 `VirtualMachineError` 照常往外拋（2026-11-10 起，與其他刀「Error 保持致命」的規定一致）。

行為結果：每個 Steam ID 只剩「最近登入的那個」帳號名能進；其餘登入即 `MaxAccountsReached`，而拒絕發生在 `updateLastConnectionDate` 之前，名次不會因嘗試而改變（穩定）。`MaxAccountsPerUser` 改回 2 就自動放寬到前 2 名。

### 守門與行為測試

- vanilla 前提：兩個封包的 `processServer` 內 5 參數 `authClient` 各恰 1。
- 手術後：改道 x1、原呼叫歸零、真指令不變；helper 委派 vanilla `authClient` 恰 1。
- `allowed()` 純函式：名次 < max 放行、超額拒、新帳號依既有數、空清單放行、PriorityLogin 豁免（含第三個帳號名）。SQL 已對正式服 whitelist 實跑驗證排序（6 帳號 ID 的名次與預期一致）。

### 驗收

- 開機健檢無 `VerifyError`／`NoClassDefFoundError`；`grep -c 'AccountGate' server-console.txt`。
- 首個被拒登入：`*_user.txt` 出現 `access denied: user "X" reason "MaxAccountsReached"`，console 同時有 `[AccountGate] deny user="X" key=… rank=N accounts=M max=1`（rank ≥ max）。
- 反向：單帳號玩家與 admin（PriorityLogin）登入零 deny 行。
- `fail-open` 行 ≠ 0 ⇒ SQL 或 schema 變了，先 `-Dmdc.accountGate=0` 再查。
---

<a id="2al"></a>
## 2al. `%ld` 格式字串修正（W24，server，無旋鈕）

> **退役（2026-09-28，42.21.0 官方已修）**：官方把兩個字面值改為 `idToEntityMap(%d)=%s, expected %s` 與
> `idToEntityMap(%d)=%s, expected null for %s`（javap 42.21 offset 72／158；第二條 3 個 spec 對 3 個 arg），格式例外不可能再發生；另外 storedNew 為 `getEntityNetID()==-1` 的 IsoObject 時先 `remove(newID)`，清掉過期對應（舊版是丟棄結果的空呼叫）。42.21 命中 0/2，PatchConfig 段刪除。驗收 grep 改看 42.21 原文 `idToEntityMap(`。

### 立案（2026-09-06，從 minor 升級）

`checkEntityIDChange` 的兩個診斷訊息用 C 風格 `%ld` 當 Java `Formatter` 格式字串 →
`UnknownFormatConversionException: Conversion = 'l'`，而呼叫鏈無 catch ⇒ 例外上拋、把呼叫端整條動作打斷（建造升級扣料不出貨、拆解中止、chunk 卸載中止）。已回報 TIS（[tis-bug-report-42.20.3-minor.md](tis-bug-report-42.20.3-minor.md) Bug 2，當時只見 chunk 卸載故判 minor）。次數分佈與逐路徑後果見
`internal-analysis/reports/ops/2026-09-06-補丁需求總評-0830至0906.md` §4.1。Lua 修不安全（例外時移除封包已送出、`idToEntityMap` 可能已被改），故移交本 repo。

### 根因（javap 對 42.20.4 jar，`work/projectzomboid.jar` sha256 `80e405a4…`）

```
 72: ldc_w  #396  // String idToEntityMap(%ld)=%s, expected %s     ← 3 個 arg / 3 個 spec
144: ldc_w  #408  // String idToEntityMap(%ld)=%s, expected null   ← 3 個 arg / 2 個 spec（第 3 個被靜默忽略）
```

兩個字面值在全 class 只有這兩處 `ldc` ⇒ 無共享常數池汙染。

### 手術

同一方法內兩個 `ConstChange`（`%ld`→`%d`；第二條順手補 `(entity=%s)` 讓被忽略的第 3 個 arg
有 spec 可對），`expectedHits = 2`。純 LDC 常數替換：堆疊形狀不變、無 helper、無 kill switch（**回退＝`uninstall.sh`**）。

### 守門與驗證

`expectedHits = 2` 逐方法守門（字面值被官方改寫即建置失敗）；常數手術「數量對不代表改對地方」，每次 PZ 更新重跑上面的 javap 語境對照。手術後 `javap -c dist/java`：目標方法除兩個字面值外
108 行逐指令相同（offset 與 Exception table 不變）；同 class 其他方法的 `ldc_w`→`ldc` 是 ASM
常數池重排的既有現象（`GameServer` 586／`IsoObject` 222／`IsoAnimal` 200 行同樣如此），由 `LoadCheck`＋`BytecodeVerify` 覆蓋。`dist/manifest.txt`：`GameEntityManager.class … 2hits`。

### 驗收

`grep -c "Conversion = 'l'"` 歸零；反向 `grep 'idToEntityMap('` 應開始印出診斷行
（原本被格式例外吃掉）。**entity ID 不一致本身是 vanilla 議題、本刀不修**——只是讓它變成
「印一行、動作照常完成」。
---

<a id="2am"></a>
## 2am. 序列化物件池執行緒隔離（W25，server，預設 on）

### 立案（2026-09-06，SaveAll 量測）

背景：W15 已定案 `SaveAll` 是 vanilla「全存檔＝主迴圈同步凍結」設計（2ac），問題只剩「能不能縮短」。候選 1 是 worker 4→8（主機 8 vCPU），先用外部 probe 量 4 條 worker 到底在幹嘛再決定。

量測工具 `temp/saveall-probe.py`（正式服 systemd transient unit `mdc-saveall-probe`，root）：偵測 JVM 冒出 ≥2 條匿名 `Thread-N`（`SaveAll` 每次 new 4 條 `WorkerThread`，所有長駐管線執行緒都有名字：`SaveChunk`／`LoadChunk`／`RecalcAll`）即進入 10 Hz `/proc` 逐執行緒 CPU／狀態採樣＋最多 6 張 `jcmd Thread.print`，worker 消失後再拍 4 秒；DebugLog 的 `SaveAll took` 自動對帳。

| 存檔事件（online） | 57 | 52 | 48 | 23 |
|---|---|---|---|---|
| `SaveAll took` | 4.05s | 3.33s | 3.20s | 2.20s |
| worker 階段（4 條同時活著） | 3.84s | 3.20s | 2.78s | 1.98s |
| 4 worker 各自 CPU | 98–100% | 96–97% | 105% | 93–99% |
| worker 狀態採樣 | R 100%，零 D／零 S | 同 | 同 | 同 |
| 4 條結束時間差 | 0.42s | 0.21s | 0.20s | 0.20s |
| 主執行緒 | 5%，`SaveAll:133 sleep` | 7% | 0% | 7% |
| `SaveChunk`（磁碟寫）| 23% | 13% | 12% | 10% |
| 整機 8 vCPU 忙碌 | 67% | 49% | 43% | 57% |

- 純 CPU-bound 序列化：不是磁碟（寫入去重靠 `ChunkChecksum`，`SaveChunk` 只 10–23%）、不是鎖等待；round-robin 分配平均、無落單 worker；整機還有 2.5–4 顆核閒著。
- **worker stack 樣本 43/54＝80% 落在 `ConcurrentLinkedDeque.pollFirst／linkLast／unlink／
  skipDeletedSuccessors`**，呼叫者是 `zombie.util.io.BitHeader`（`pool_byte/short/int/long` 四個
  `static ConcurrentLinkedDeque`：`getHeader` 的 `poll()`＋各 `release()` 的 `offer()`）與
  `zombie.core.utils.ByteBlock`（`pool_data_block` 同款）。每寫一個欄位標頭就對全域池 poll＋offer
  一次，4 條 worker 打同一組 head/tail cache line；CLD 的 `offer` 每次還 new 一個 Node。
- 機制驗證（本機 JDK25 microbench `temp/CldBench.java`，poll＋offer 一對）：共用 CLD 1 執行緒
  19–24ns、**4 執行緒 444–554ns、8 執行緒 1169–2206ns**；ThreadLocal ArrayDeque 4–10ns 與執行緒數無關。⇒ **候選 1（worker 4→8）會把池競爭放大到倒賠**，正確的刀是拿掉共用池。jstack 有 safepoint bias（CLD 的迴圈回邊是 poll 點），80% 是上界；真實份額由 canary 的
  `SaveAll took` 回答。

### 根因（javap 對 42.20.4 jar `80e405a4`）

```
BitHeader.getHeader(HeaderSize, ByteBuffer, Z):
   7: getstatic pool_byte   10: invokevirtual ConcurrentLinkedDeque.poll:()Ljava/lang/Object;   13: checkcast BitHeaderByte
  48: getstatic pool_short  51: invokevirtual …poll   |  89: getstatic pool_int  92: …poll   |  130: getstatic pool_long  133: …poll
BitHeader$BitHeaderByte/Short/Int/Long.release()V（四個方法逐指令同形，7 條真指令）:
   0: aload_0  1: invokevirtual reset  4: getstatic pool_x  7: aload_0  8: invokevirtual ConcurrentLinkedDeque.offer:(Ljava/lang/Object;)Z  11: pop  12: return
ByteBlock.Start:  0: getstatic pool_data_block  3: invokevirtual …poll
ByteBlock.End:   12: getstatic pool_data_block 16: invokevirtual …contains（$assertionsDisabled 守衛下＝死碼）
                 84: getstatic pool_data_block 88: invokevirtual …offer  91: pop
```

全 jar 對 `pool_byte/short/int/long` 的 `getstatic` 各恰 3（getHeader／release／`debug_print` 的 `size()`），`pool_data_block` 恰 3（Start／End ×2）——沒有別的消費者會與私有池不一致。

### 手術

全部 1:1 同形 redirect（receiver 前置、堆疊形狀與指令長度不變）到 `zombie.mdc.IoPoolIsolation`：`getHeader` 內 `CLD.poll` ×4 → `poll(CLD)Object`；四個 `release()` 的 `offer` 各 ×1 →
`offer(CLD,Object)Z`；`ByteBlock.Start` poll ×1、`End` contains ×1＋offer ×1。6 個 class、7 個方法、11 個命中點；helper 2 個 class（`IoPoolIsolation`＋nested `Local`）。

helper 不認識任何欄位名：以傳入的池實例做 identity 分槽（每執行緒 `ThreadLocal<Local>`，最多 8 個相異池 → 各一顆 `ArrayDeque`，實際 5 個；超出的池原樣委派 vanilla、計 `slotOverflow`）。`poll` 回本執行緒先前歸還的物件或 null（呼叫端自行 new）；`offer` 進本執行緒池、LIFO（剛歸還的仍在 L1）、每池上限 1024（超出丟給 GC；vanilla 全域池無界）、回傳恆 true；跨執行緒配置／歸還安全（歸還進歸還者的池）。SaveAll 的 worker 每次是新執行緒 → 從空池起步（每執行緒駐留＝巢狀深度，數十顆
24-byte 物件）、結束隨 Thread 物件 GC。熱路徑零共用寫入：無 AtomicLong、無 CAS；橫幅在每執行緒首次建 `Local` 時 CAS 印一次。三個改道目標各恰一處委派 vanilla（off／分槽溢位路徑）。

主執行緒另走靜態快取（2026-10-24）：主執行緒的 `ThreadLocalMap` 條目多，`ThreadLocal.get` 常走 `getEntryAfterMiss` 線性探測。正式服 47 人、FPS 4 時抓的 63 份主執行緒 dump 有 3 份停在這裡，都在送 chunk 給玩家的 `IsoChunk.SaveLoadedChunk`（每寫一個欄位標頭就查一次）。第一次由名為 `main` 的執行緒取用時記下它與它的 `Local`，之後主執行緒只比對 `Thread` 身分；其他執行緒照舊走 `ThreadLocal`。兩個靜態欄位只由主執行緒寫一次，也只有主執行緒會通過身分比對而讀到 `mainLocal`，所以不需要 volatile。

語意差異只有一處：`ByteBlock.End` 的 `assert !Core.debug || !pool.contains(block)` 改查本執行緒池——正式服 assertions 關閉，該分支是死碼。header／block 物件本身的 bytes 佈局零變化，存檔格式與網路格式不受影響（純配置策略）。kill switch `-Dmdc.ioPoolIsolation=0`（三處全部回到 vanilla 共用池）。

### 守門與驗證

- SmokeCheck：vanilla 前提（`getHeader` poll=4＋四池 getstatic 各 1、class-wide poll=4／offer=0；四個 `release()` 全序 `ALOAD→INVOKEVIRTUAL→GETSTATIC→ALOAD→INVOKEVIRTUAL→POP→RETURN`；`ByteBlock` Start poll=1／End contains=1＋offer=1；全 jar 五個池欄位 getstatic 各 =3）、手術後（改道數／原呼叫歸零／真指令不變／getstatic 池欄位保留供 identity 分槽）、helper 契約（三方法各委派 CLD 恰 1、零 NEW、零 DebugLog）。TIS 若新增第 4 個池消費者或改寫 release 形狀，建置紅。
- `IoPoolIsolationTest`（on／off 各獨立 JVM，走 dist 內手術後的真 `BitHeader`／`ByteBlock`）：寫→讀 round trip 逐位元；同執行緒 LIFO 回收同實例；4 執行緒 ×20000 巢狀配置零例外、on 時
  IdentityHashMap 交集為空＋全域池恆空＋每執行緒駐留＝巢狀深度、off 時全域池收到歸還；`contains`／cap 1024＋dropped／第 9 個相異池溢位委派 vanilla／`offer(null)` NPE。
- A/B（`temp/IoPoolBench.java`，dist 手術後真類別，每 iter 3 alloc＋3 release）：1 執行緒 69→32ns、**4 執行緒 1095→38ns（29×）**、8 執行緒 1858→44ns。
- 主執行緒快取 A/B（`temp/IoPoolMainBench.java`，dist 真類別，同一 JVM 兩條各塞 64／1000／4000 個 ThreadLocal（一半失效）的執行緒，poll＋offer 一對）：main 走快取 2.1–2.2ns、worker 走 `ThreadLocal` 9.2–9.7ns。微基準的表在 L1 裡；正式服主執行緒的表冷，差距以 dump 比例（約 5%）為準。

### 驗收

- 部署後下一次重啟起，`temp/saveall-probe.py` 對相近人數的 `SaveAll took`／worker 階段：worker 階段預期顯著縮短（上界 3–5×，實際份額由此回答），4 worker 仍 ~100% R；jcmd 樣本中
  `ConcurrentLinkedDeque` 應消失、殘餘落在 `IsoGridSquare.save`／`ErosionData`／`InventoryItem.save`
  等真序列化。
- 開機零 linkage error；`[IoPoolIsolation] 首次生效` 橫幅恰一行；`slotOverflow` 線上應恆 0（目前無週期行，需要時用 jcmd／測試存取器）。
- W25 生效後再重估 worker 4→8（屆時才是真 CPU 擴展）。不歸這刀管的殘餘：worker 結束後主執行緒
  0.4–0.7s RUNNABLE（`ServerPlayerDB`／visited／`GameEntityManager.Save` 那串）。

### 2026-11-10 42.22.2 對版

`BitHeader` 四個子類別、`BitHeader` 與 `ByteBlock` 逐位元相同，原樣保留；`IoPoolIsolationTest` 兩組態通過。

---

<a id="2an"></a>
## 2an. 雞舍自發同步收件人過濾（W26，server，預設 enforce）

### 問題與手術範圍（2026-09-09）

`IsoHutch.update()` 內有兩處 `sync()`：髒污增加，以及週期／舍內數量變化；後者使用 3.5 秒計時器。原版沿 `sync()` → `sync(0)` → `IsoObject.syncIsoObject`
對全部連線重複序列化並傳送雞舍狀態，包含巢箱內每顆蛋的完整資料。遠端 client 尚未載入該格時，`GameClient.SyncIsoObject` 直接丟棄這份更新。

- 在既有 W17 的同一個 `IsoHutch` ClassPatch 內，將 `update()` 兩個呼叫同形改道
  `HutchSyncGate.syncUpdate`；不新增第二份 ClassPatch 覆蓋 W17。
- **只改這兩個呼叫**：`updateAnimalInside` 等其他四個 caller 的五處 `sync()` 全部保留；不改通用 `IsoObject` 廣播、玩家操作／remote relay、地圖初載或存檔格式。
- 仍依原連線順序執行 `startPacket` → `doPacket` → 原 `syncIsoObjectSend` → `send`；不切割、快取或重寫蛋資料。所有收件人都被略過時，仍執行原 `flagForHotSave()`。
- off、非 dedicated 路徑、雞舍子類及無效物件回原 `sync()`；序列化／送包例外不被 helper
  catch，保留原版中斷順序。新增範圍檢查若拋 RuntimeException，只讓該連線保守直通。

### 收件邊界與傳送過渡期

僅對可信奇數 `chunkGridWidth ∈ {13,15,17,19}` 過濾。半徑取 **整窗寬 `W*8` squares**，不是 W13 的共同半寬下界；以所有四個 player slot 的 server 實體位置與原版 `RelevantTo`
位置取聯集，任一在窗內就送。這不是 client loaded-set 的精確判定，而是刻意寬裕的遠距排除。

未 fullyConnected、clamp／偶數寬度、換角或 split-screen 加入中的 `connectArea`、缺失／非有限位置、死亡／無所在格、未知 slot 等狀態一律放行。任一角色目前在載具內或
noclip，也讓整條連線放行。

**傳送不能靠短 TTL 猜轉場完成。** 另將 `TeleportPacket.write` 的唯一 `PlayerID.write`
同形改道 `writeTeleportPlayer`：送出前把原角色實例記進同步保護的 weak-key map，該角色本次生命週期保留全量雞舍廣播。身分不是 online ID，換角後不會把豁免帶給新實例；map 也不保留已失去其他參照的角色。沒有額外 ACK、loaded-set 或背景執行緒。

傳送簿記若拋 RuntimeException，設 `disabled=true`，整把雞舍過濾回原廣播；原
`PlayerID.write` 仍在 catch 外原樣執行。`LinkageError` 等 Error 不被吞掉。代價是被傳送過的角色仍收遠端更新；不以更激進的排除交換漏送風險。

2026-09-26 起判定程式碼（含 teleport 豁免名單與簿記故障的全域降級）移到共用的
`RecipientWindow`，W36 GameEntity 廣播沿用同一份判定（見 2ay）；雞舍的行為與計數不變。`TeleportPacket.write` 的改道目標隨之改為 `RecipientWindow.writeTeleportPlayer`。`hutchSyncGate` 與 `gameEntityRelevancy` 都為 0 時才不記 teleport 豁免。

### 模式與觀測

`-Dmdc.hutchSyncGate`：未設定＝`1`／`enforce`，`2`／`observe` 只記判定但照送，`0`／`off` 回原版；未知值保守落到 observe。**需重啟才套用模式**。

首次有效同步及每 5 分鐘輸出 `[MinidoracatJavaPatch][HutchSync]` 累計值：

- `calls`＝有效雞舍同步次數；`considered/sent/skipped`＝逐連線考慮／實際送出／略過次數。
- `wouldSkip`＝符合排除條件的連線次數。`sentBytes` 是實際序列化並送出的 PZ packet bytes，**不含 RakNet／UDP 開銷，也不是 client 收到的證據**。
- `wouldSkipBytes` 只在 observe 真正寫出被判定可省的封包時累加；enforce 不序列化被排除者，因此此值為 0 不代表沒有節省。
- `passthrough/exempt`＝不確定／豁免判定次數；`scopeErrors/logErrors` 應為 0、`disabled` 應為 false。off 不輸出本刀 heartbeat。

### 守門與驗收

SmokeCheck 鎖兩個 update 呼叫的語境、全 class 七處原 sync 分布、同形手術前後真指令數、原版 server 廣播分支與 helper 四步順序／hot-save、其餘 caller 和 load/save/收發負對照；另外鎖 TeleportPacket 的唯一 PlayerID 寫入、原 ID write 在 catch 外、XYZ／parse 不變，以及 `PlayerID.set/getPlayer` 保留同一角色實例的前提。TIS 更動這些前提時必須重新評估。

本機 enforce／observe／off 三個獨立 JVM 驗證：窗界與位置聯集、split-screen、不可信狀態／載具／noclip／傳送豁免、移近後收到最新狀態、零收件人仍 hot-save、受精蛋資料與原版逐位元相同、序列化與送包例外外逃、簿記失敗後持續直通。另以拋棄式程式直接跑 dist 的 `IsoHutch.update` 兩掛點及 `TeleportPacket.write`：原版會向遠端多送而失敗，手術後近端照收、遠端略過、傳送後即使 server 位置未變仍收到。完整 build 與兩輪安裝往返通過；**這些不是實際玩家端 UI 驗收**。

線上驗收需另外確認：正確包已載入、mode=1、上述異常指標為零、`skipped` 確實增加；再對照雞舍 `SyncIsoObject` 的封包流量，以及靠近／重入地圖、開關門、取蛋與傳送後的同步。不能由 `skipped` 比例直接宣稱相同比例的全服頻寬或 FPS 改善。

### 2026-11-10 42.22.2 對版

雞舍 `update` 兩個掛點語境不變，照原樣重建；`IsoHutch.syncIsoObjectReceive` 多帶一個 `UdpConnection` 參數，SmokeCheck 負對照跟著改描述子。`TeleportPacket.player` 從 `PlayerID` 改成 `OnlinePlayer`（`set` 改呼 `setId(onlineId)`＋`setPlayer(player)`，`getPlayer` 繼承自基底 `Player`），`write` 的唯一 ID 寫入改成 offset 5 的 `OnlinePlayer.write(ByteBufferWriter)`；改道目標 `RecipientWindow.writeTeleportPlayer` 的第一參數跟著改型別，豁免判定不變。SmokeCheck 的身分前提改釘 `OnlinePlayer.set` 經 `setPlayer(aload_1)` 存入同一角色實例、`OnlinePlayer` 不覆寫 `getPlayer`；`HutchSyncGateTest` 三個 JVM 改用 `OnlinePlayer` 後全過。


---

<a id="2ao"></a>
## 2ao. RequestData ACK 迴圈邊界（W27，server）

> **退役（2026-09-28，42.21.0 官方已修）**：patch notes「Fixed incorrect for loop condition in ACKWasReceived」。javap 42.21 offset 15 由 `if_icmpgt 64` 變為 `if_icmpge 64`，其餘 0–85 指令、運算元、跳轉目的地逐行相同——與本刀產物逐指令一致，空佇列／查無連線／重複 ACK／RequestID 不符四種邊界語意等價。PatchConfig 段、SmokeCheck
> 兩條斷言、`RequestDataAckTest` 與 build.ps1 步驟刪除；`Patcher.IntComparisonChange` 失去唯一使用者，一併移除。復活：`git checkout 8d2bee8 -- patcher/src/Patcher.java patcher/tests/request-data-ack`（並回填 PatchConfig／SmokeCheck／build.ps1）。

`RequestDataManager.ACKWasReceived` 用 `i <= requests.size()` 逐項查找連線；空佇列或查無該連線時必定存取 `get(size)` 而拋 `IndexOutOfBoundsException`。修正只把該方法唯一的 `IF_ICMPGT` 改成 `IF_ICMPGE`，即 `<=` 改 `<`。指令長度、堆疊、branch target、frames 不變，逐方法命中恰 1，沒有 runtime helper。

未更動 RequestID 比對、ACK 協定、傳送窗口、資料內容、連線生命週期，也不攔截傳送例外。這是已完成／已移除請求之遲到 ACK 的邊界修正，**不是製作卡讀條或整體下載管線重設**。不另加 runtime 開關；回退使用既有整包 uninstall，且不得在 JVM 執行中刪除 helper。

**驗證**：原版真類別在空佇列重現越界；修正後測試空佇列、未知連線、錯誤 RequestID、有效 ACK 續傳 `packSize + 17` bytes 的逐位元對帳、完成後重複 ACK，以及原送出例外 identity。SmokeCheck 同時鎖住 `i=0 → i/size 比較 → get(i)` 語境，並比對整個方法只有該 opcode 改變。官方改掉此迴圈時須重新評估撤刀，不得放寬守門硬套。

---

<a id="2ap"></a>
## 2ap. PopMan 缺格生成與背景存檔互斥（W28，server，預設 on）

> **退役（2026-09-28，42.21.0 官方已修）**：42.21 的 Java 側兩個缺格 fallback 仍在 `saveLock`
> 外呼叫 `n_addZombie`（desc 改為 `(FFFBIIIII)V`，多了 persistentId），但鎖的另一端已不再碰同一個池：native 反編譯（`libPZPopMan64.so` 42.21）顯示 `ManagerWorker::saveCell` 不再動
> `ManagerMain::m_zombiePool`。舊版把 `saveRealZombieHack` 的 `Zombie*` 推回 Main 池的路徑，以及
> `n_saveRealZombies`／`beginSaveRealZombies`，都已刪除。Main 池只剩主執行緒的 `n_addZombie`／`n_registerZombie`／`n_getAddZombieData` 與 `ManagerMain::stop`，worker 端 `addRealZombie`
> 以 id 去重，關機 double free 的前提不再成立，補鎖已無可保護的對象。改道、`PopManAddLock`
> helper、SmokeCheck W28 全部斷言與 `PopManAddLockTest` 一併移除；復活：`git checkout 8d2bee8 -- <檔案>`。**上線後**以關機 log 觀察是否仍出現 `double free`／`ObjectPool::clear` 相關 crash；若再現，代表損毀另有來源，需重開調查而不是直接復活本刀。以下原文保留當歷史。

`ZombiePopulationManager.addZombieStanding`／`addZombieMoving` 在方格未載入時直接呼叫
`n_addZombie`，卻沒有取得既有 `saveLock`；背景 `processPendingSaveCells` 在該鎖內執行
`n_saveRealZombies`／`n_saveCell`，兩側可並行改動同一 native 物件池。真 jar 的五個 `n_addZombie` 呼叫中，另三個位於已持鎖的 `removeChunkFromWorld`／`virtualizeZombie`。

**事故證據與界線**：core 證實 `ObjectPool<popman::Zombie*>::clear` 對相鄰兩格中的同一指標連續 delete，觸發 `double free`；Main／worker 兩池均有重複指標，且存在跨池共用。core 沒有重複入池當下的執行時序，故不能宣稱本次兩處缺鎖已解釋所有損毀來源；這是已確認競態缺口的根因修復，不是在停止流程吞例外或去重 free。

**手術**：僅將上述兩個 fallback 的 native 呼叫同形改道到 `PopManAddLock.addZombie`，沿用同一 `saveLock`，只在 native 呼叫周圍 `lock`／`finally unlock`。快取的 private `MethodHandle` 保留原 native 名稱、可見性與 descriptor；解析失敗明確外傳，原生 `Throwable` 原物件穿透。其他方法、存檔格式、停止流程與官方 native library 不改。代價是兩個 fallback 遇到背景存檔持鎖時必須等待；不新增鎖或改變原有鎖順序。

`-Dmdc.popmanAddLock=0`／`off` 停用補鎖，但仍委派原 native；未設定預設 on，需重啟生效。`[MinidoracatJavaPatch][PopManAddLock] lock=true` 於 helper 首次初始化印出，不是保證每次開機立即出現，也不代表歷史 crash 已經重現並排除。

**驗證**：SmokeCheck 鎖五處 native 呼叫普查、兩處精確改道、其餘方法及 frames/maxs 不變。`PopManAddLockTest` 以真 caller／真鎖／真 helper，僅替換 native body 與最小世界 fixture，驗證 on 互斥、off／vanilla 無互斥、三類例外原物件與解鎖，以及重入後持有數不變。移除 lock 或 unlock 的隔離 mutant 均立即失敗而不掛住。這些回歸證明 Java 互斥契約，**不等於重播真 native 物件池損毀**；線上仍須觀察後續存檔與停止事件。

---

<a id="2aq"></a>
## 2aq. 動物同步接收驗證（W29，server，預設 enforce）

強化伺服器端驗證：不合法的動物同步請求在修改任何遊戲狀態前整包拒絕；正常請求保留既有授權、解析與處理流程。可靠／不可靠兩種同步都涵蓋，不改客戶端或傳輸格式，玩家不需安裝額外檔案。

手術只在既有 `GameServer` ClassPatch 加入一個接收呼叫改道至 `AnimalUpdateGuard`。不在原版解析後才攔截，以免共用封包物件的殘留狀態繼續被處理；拒絕不拋普通例外，也不自行踢人或封鎖帳號。正常及非目標封包的原版例外仍原樣穿透。

`-Dmdc.animalUpdateGuard=0`／`off` 回原版；未設定及未知值均 enforce，沒有 observe 模式，需重啟生效。**關閉會重新暴露已確認的驗證缺口**，不應只為了減少紀錄而關閉。只有拒絕時輸出 `[MinidoracatJavaPatch][AnimalUpdateGuard]` Warning，每個 60 秒窗最多三行；`blocked` 為拒絕總數、`suppressed` 為限頻略過的紀錄、`logErrors` 為紀錄路徑例外。紀錄故障不會放行請求；不保存 raw payload 或玩家名稱，也不由單筆紀錄推定動機。

**驗證**：原版真接收入口的狀態保護反例失敗；新包保留雞舍及巢箱成員資格，涵蓋正常 client writer、buffer 邊界、共用封包狀態、明示回退、未知設定、限頻及真 logger 故障。SmokeCheck 鎖唯一接收入口、精確同形改道、上游協定指紋與 client 入口不變。本機完整建置與兩輪隔離安裝／移除通過；不代表已部署或已證明歷史動物遺失的原因，也不會自動復原既有存檔。

**2026-09-28 42.21 對版**：驗證缺口在 42.21.0 仍在，上行 wire 與 client writer 逐指令未變，helper 不改（缺口細節不在公開文件描述）。42.21 對這個類別唯一的語意差是 client 分支的 `removeFromSquare()` 後多 `setSquare(null)`；原本的整類 SHA 因此與行號位移一起誤報。SmokeCheck 指紋改為略過 debug 資訊（行號、區域變數、SourceFile）的整類文字雜湊，仍涵蓋 `@PacketSetting`、欄位與全部方法，值更新為 42.21。

**2026-11-10 42.22.2 對版（待裁定）**：42.22.2 原版在 `AnimalUpdatePacket.parse` 加了一項權限前提，已確認的缺口有一部分由原版擋下（細節同前，不在公開文件描述）；上行 wire 與 client writer 不變，helper 不改。本刀照舊 enforce，是否保留待裁定。SmokeCheck 整類指紋更新為 42.22.2，另鎖住這項原版前提（變了就重估）；`AnimalUpdateGuardTest` 的 off 對照改成 42.22.2 原版的結果。

<a id="2ar"></a>
## 2ar. 容器大批物品登記（W30，server，預設 on）

`ItemContainer.addItemsToProcessItems` 內唯一的批次登記呼叫，同形改道至
`BulkItemRegistration`；疊加在既有 ItemContainer ClassPatch，不覆蓋 W5／W5-2。不替換 `IsoCell`、原始清單實例或單件登記 API，不建立跨呼叫索引。

原版對批次每件物品線性查找既有清單。本刀只在既有清單至少 4096 件、批次至少
256 個非 null 元素時，暫時索引批次 identity、掃描既有清單一次，再依原順序撤銷待移除並補入缺席物品。輸入／既有清單須為 exact ArrayList、移除集須為 exact HashSet、清單不得別名；物品須沿用 Object.equals/hashCode 且非 Comparable。任何資格不符均在修改遊戲狀態前整通回原版，保留自訂回呼及壞元素之前的前綴副作用。可選索引配置失敗會明示警告後回原版；不承諾任意並行修改清單的等價性。

`-Dmdc.bulkItemRegistration=0`／`off` 停用，其餘值與未設定均啟用，需重啟。SmokeCheck 鎖 IsoCell final、原批次方法與純 getter 指紋、唯一改道及 frames；行為差分涵蓋順序／identity、重複、移除撤銷、raw 錯誤、自訂回呼、外部同大小修改，另以強制 hash 碰撞 JVM 演練 Comparable tree-bin 回呼。這是條件式加速；實際大容器分布與命中頻率未量測，不能由微型測試推算整服 FPS。

**2026-09-27 退役**：W45（2bh）把 `processItems` 換成帶身分索引的清單，`contains` 變 O(1)，原版逐件迴圈即為 O(M)，本刀的暫時索引不再有收益；正式服本就幾乎不觸發（清單 ≥4096 且批次 ≥256）。改道、helper（`BulkItemRegistration`）、SmokeCheck 契約與行為測試一併移除，ItemContainer 剩 W5（2）＋W41（2）共 4 個命中點。要復活請從 git 歷史取回。

<a id="2as"></a>
## 2as. 魚群廣播內容共用（W31，server，預設 on）

`FishSchoolManager.updateSeed`／`updateFishingData` 內的兩個廣播呼叫各改道一次至
`FishingDataBroadcast`。不改 `GameServer.transmitFishingData` 原方法、單連線回覆、client 或 wire 格式；每位收件人的 header、鎖與送出流程保留。

只從第一個真正完成的 body 取快照，供同批後續收件人使用，不提前序列化、不跨批快取。連線清單須為 exact ArrayList，兩張來源 map 須為原版 exact Trove 型別；自訂清單整批直通原版，自訂連線或傳到本層的例外會停止剩餘共用。byte order／容量不符時該封走原逐欄位寫入，保留部分寫入後失敗的行為。快照 OOM 只放棄額外共用、印警告，當下已完成的封包仍照送。原生 Send 內部吞掉的失敗，以及原生 Error 留住 sendLock 的既有缺陷均未改動。共用依賴同一主執行緒更新，不保證任意並行修改來源資料的等價性。

`-Dmdc.fishingDataBroadcast=0`／`off` 停用，其餘值與未設定均啟用，需重啟。SmokeCheck 鎖兩個 caller 的精確改道、原廣播與 lambda／decoder 指紋、ByteBufferWriter final，並確認 FishSchoolManager 其他方法未變。永久回歸使用真 Java writer／send／client decoder，只替換 native send 葉子並注入故障；比較逐收件人位元組、解析結果、例外與鎖，涵蓋自訂連線清單在兩封之間修改來源的反例。

**驗收邊界**：候選曾以正常 Steam client 驗證實際魚群狀態更新與玩家物品往返；正式整合包另做完整本機建置及隔離安裝／移除。多收件者共用目前仍是離線真 Java
封包管線證據，不是多客戶端實機或正式服收益驗收。兩刀只加入 server 出包，完成本機出包不代表已部署；正式安裝／回退與重啟仍須遵循既有維護流程。

**2026-09-28 42.21 對版**：`transmitFishingData`、兩個 lambda、兩個 caller 與 client
`receiveFishingData` 逐指令未變（收件人仍是全部連線、body 欄位順序相同），helper 的共用 body 仍逐位元等價，不改碼。原 SmokeCheck 的三條 FAIL 只是 `GameServer.java` 行號位移；契約指紋改為略過 debug 資訊的
methodText 雜湊，42.20.4 與 42.21 算出同值。

<a id="2at"></a>
## 2at. 聲音封包慢呼叫觀測（server，預設 observe）

只在既有已認證封包派送器中包住 `WorldSoundPacket.processServer`；其他封包、授權／解析順序、原 wire class 與聲音／魚群資料不變。`MdcWorldSoundProbe` 與封包同 package，直接讀原始 radius／volume，不用反射。完整處理時間包含聲音建立、Lua 事件、魚群掃描及後續轉送；不能把總耗時直接當成其中一段。

- `slowCall`：單包耗時至少 100ms，記原始半徑、音量、成功／失敗與觀測批次序號。
- `slowBatch`：兩次 `ServerMap.preupdate` 掛點之間累積至少 100ms，記筆數、總耗時、最大單包耗時與最大半徑；下一掛點結算，即使沒有後續聲音也不漏最後一批。`batchSeq` 是觀測器自己的批次序號，不是原版 frame 號；結算行會晚於被量測的批次。
- 兩類明細共用每 60 秒最多 3 行的額度；超額累計 `suppressed`。有新觀測時每 300 秒輸出累計 heartbeat，含 calls／slow／failed／耗時／半徑／批次與 logErrors。初次有呼叫後可立即輸出第一份 heartbeat。log 不記玩家名或座標。
- 既有看門狗的凍結快照附上 in-flight 半徑、音量與持續時間，未返回的慢包也能留證。volatile 發佈、reader acquire fence 與序號重驗避免跨封包拼接；累計欄位是診斷讀值，非原子快照。不另開執行緒；看門狗停用不會停掉本觀測器的批次結算。

主迴圈執行緒的最外層派送才計時；nested 的耗時包含在外層，不重複計算。武裝前及外來執行緒直通原版，分別計 unarmed／foreign。原方法恰好執行一次，不改參數、不 clamp、不重試。診斷 RuntimeException 只計 logErrors；Error 刻意 fail-fast，若診斷 Error 與原例外同時發生，仍可能由 finally 的 Error 取代原例外。`-Dmdc.worldSoundProbe=0`／`off` 停用，其餘值與未設定均 observe，需重啟。

驗證包含完整建置／結構守門、observe／off／unarmed／真 logger 故障四組態，原 RuntimeException／Error 身分、巢套／外來執行緒、限流及無後續封包的批次結算。累積門檻以注入完成樣本避免 sleep 上界假設；另以真原版零半徑封包走整合派送煙霧。這些不是實際慢包的線上驗收；生效後須核對 banner，並把 slowCall／slowBatch 與同時段堆疊對照。

**2026-09-28 42.21 對版**：派送 bridge 精簡（§2aj 末）後，`WorldSoundPacket` 仍由同一個 `MdcTimedActionProbe.processServer`
交給本觀測器，呼叫點與行為不變（SmokeCheck「只由既有派送器呼叫一次」照舊）。

**2026-11-10 42.22.2 對版**：bridge 退役 owner／W78 檢查後，`WorldSoundPacket` 仍由同一個 `MdcTimedActionProbe.processServer` 交給本觀測器；`onServerPacket` 只有 `sync` 的參數型別從 `UdpConnection` 改成 `IConnection`，派送點語境不變。

<a id="2au"></a>
## 2au. 動物離線補算觀測（W32，server，預設 observe）

**事故（2026-09-24）**：同一個玩家牧場兩次在 chunk 重新載入時出事——
13:01:38（玩家斷線重連）與 14:22:13（另一玩家高速抵達）各凍結主迴圈約 13 秒，隨即同秒 6 隻動物死亡（`user Bob died`），地上大量糞便，Cleaner 同時記到豬群 `pregnancies=12 unborn=140`。兩張 MainLoopWatchdog 快照同為 `ServerMap.preupdate → IsoChunk.doLoadGridsquare →
AnimalPopulationManager.addChunkToWorld → AnimalManagerMain.fromWorker →
IsoAnimal.updateStatsAway → AnimalData.hourGrow`，全是原版路徑。

**待證假說**：原版以 `worldAgeHours - zone.hourLastSeen` 當離線時數，逐小時執行
`hourGrow`、配種、生蛋與掠食判定。`DesignationZone.hourLastSeen` 只在 zone 兩角都離開串流時更新；大圍場橫跨多個 chunk，只要角落 chunk 持續載入，中間 chunk 卸載重載就會拿到陳舊值，每次重載都重補數天。動物自身的 `timeSinceLastUpdate`（`unloaded()` 寫入）才是真實離線時間，本刀拿它當對照。

**手術**：全 jar 三個 `IsoAnimal.updateStatsAway(I)V` 呼叫點 1:1 改道 `AnimalAwayProbe`——
`AnimalManagerMain.fromWorker` ×1（source=chunk）與 `DesignationZoneAnimal.doMeta` ×2（source=zone，同樣用 `hourLastSeen`）。helper 委派前先讀動物自身時數，原版恰好執行一次，不改時數、不 clamp，例外原樣穿透。

- 明細：zone 時數 ≥ `-Dmdc.animalAwayProbe.detailHours`（預設 24）逐筆記
  source／hoursAway／animalHoursAway／worldAgeHours／耗時／是否死亡／動物型別與座標／zone id、名稱、hourLastSeen、rect、streamed；每 60 秒最多 30 行，超額計 `suppressed`。
- heartbeat：有呼叫時每 5 分鐘最多一行，含 calls／big／mismatch（zone 時數比動物自身多 ≥24h）／died／max／sum／totalMs／maxMs／anomalies。
- `-Dmdc.animalAwayProbe=0` 停用（純直通），需重啟。

**判讀**：`mismatch` 持續成長、明細中 hoursAway 遠大於 animalHoursAway＝假說成立，再另案出 enforce（改用動物自身時間或設上限）。兩者相近＝離線補算本來就這麼長，需改查 hourGrow 本身。SmokeCheck 釘三個呼叫點 census、兩個方法同形改道，以及原版讀 `DesignationZone.hourLastSeen` 的事實（TIS 改用動物自身時間時該條會紅＝重估本刀）。`AnimalAwayProbeTest` 覆蓋 observe／off、陳舊 zone、無時間戳、zone 路徑與例外穿透。

### 2026-11-10 42.22.2 對版

42.22.2 的 `AnimalManagerMain.fromWorker` 拿掉 `updateStatsAway`，改成「不在 `IngameState.loading` 且所在畜牧區是 `DesignationZoneAnimal`」就設 `fromMeta=true`、等畜牧區 `doMeta` 補（javap offset 417–439），chunk 路徑原版不再補算。`doMeta` 兩個改道（offset 47、106）照舊；chunk 路徑改成兩刀同形改道：`fromWorker` 唯一的 `getAdvancedAnimator()`（offset 468）→ `AnimalAwayProbe.fromWorkerAnimator` 記下動物，緊接的 `OnAnimDataChanged(false)`（offset 472）→ `fromWorkerAnimDataChanged` 先照原版呼叫再 `chunkCatchUp`，位置與 42.21 的 `updateStatsAway` 相同（`setGroup` 之後、`objectList`／AIM 登記之前）。`chunkCatchUp` 只在 W49 開啟時對有自身時鐘、不是野生的動物補，其餘照 42.22 原版留給 doMeta；原版這裡沒有補算，所以補算例外只計 `chunkFailures`（心跳新欄位）並記一行，不外拋。`hourLastSeen` 的存在理由改釘在 `DesignationZone.checkStreamed`。SmokeCheck 改釘 `doMeta` 恰 2 個、`fromWorker` 零個 `updateStatsAway`、原版 fromMeta→getAdvancedAnimator→OnAnimDataChanged 的順序與兩刀同形；`AnimalAwayProbeTest` 改呼 `chunkCatchUp`，另驗掛點回傳原 animator、原版例外照拋且不補算。

`AnimalFromWorkerTest` 以反射呼叫真 `fromWorker` 跑一整批（畜牧區外、之後就緒與一直沒載入的畜牧區、格子未載入的一群；世界、格子、畜牧區、ActionContext／AdvancedAnimator、AnimalInstanceManager 用真 class，動物只換掉位置設定、`addToWorld` 與 `updateStatsAway`），驗每隻都完成 addToWorld、setGroup、OnAnimDataChanged 與 objectList／AnimalInstanceManager 登記；有自身時鐘、非野生的恰補一次，且在 OnAnimDataChanged 之後、objectList 登記之前；畜牧區內的延後，期間 doMeta 略過，排空時就緒或逾時各恰補一次；補算例外不外拋、同批後面的照常登記與補算。手術版跑 on、`animalCatchUpDefer=0`、`animalOwnClock=0`（走回原版行為）三組，另以不放 dist 的 classpath 跑 42.22.2 原版負對照（不補算、畜牧區內只設 `fromMeta`）。

<a id="2av"></a>
## 2av. 分娩品種守衛（W33，server，預設 on）

**事故（2026-09-24 18:03:06）**：`AnimalData.checkPregnancy → IsoAnimal.addBaby` NPE（`getData()` is null）。原版以母獸品種名查幼崽定義，`getBreedByName` 查不到時回 null，卻仍直接交給 `IsoAnimal` 建構子，產出 data／adef 為 null 的幼崽並已進入世界。之後約 2 分鐘
`IsoAnimal.update` NPE 1289 次，每次打斷該 tick 的 `IsoCell.ProcessObjects`；關機前兩次 `AnimalPopulationManager.save` 也因它 NPE 中斷。母獸位置當時未記錄。

**手術**：`checkPregnancy` 內唯一 `addBaby()` 1:1 改道 `BabyBreedGuard.addBaby`。先做原版同一組查詢（`getDef(babyType)`、母獸品種、`getBreedByName`），任一環為 null 就不生這一隻、回 null（caller 丟棄回傳值），並記母獸型別／ID／品種／babyType／座標（前 64 筆）；否則委派原版，行為不變。`babyType` 為 null 仍交原版（原版自己回 null）。全 jar 另有 3 個生成故事呼叫點（ranch、遷徙群、拖車故事）刻意不動。kill switch `-Dmdc.babyBreedGuard=0`，需重啟。

SmokeCheck 釘全 jar 4 個呼叫點、`checkPregnancy` 同形改道，以及原版 `getBreedByName`
結果直接進建構子的事實（TIS 補檢查時會紅＝撤刀）。`BabyBreedGuardTest` 以真
`AnimalDefinitions` 查詢覆蓋 on／off、品種不符、幼崽定義缺失、babyType null 與例外穿透。驗收：`[BabyBreedGuard] skip birth` 出現時對照該品種來源 mod；`IsoAnimal.update` 的
`adef is null` NPE 不再出現。

**2026-09-26 更正**：上面「null 品種→data null」的歸因不成立，真因是建構子檢查失敗（見 2az）。

<a id="2aw"></a>
## 2aw. 伺服器角色聲音參數跳過（W34，server，預設 observe）

**依據（2026-09-25 晚峰 JFR，5 分鐘，主執行緒 13,966 取樣）**：224 取樣（1.6%）落在
`IsoGameCharacter.updateEmitter → FMODParameterList.update → ParameterFootstepMaterial*`。server 上實際走到 `updateEmitter` 的只有動物：`IsoAnimal.update` 每 tick 呼叫兩次（反編譯
`IsoAnimal.java:388,453`），`AnimalPopulationManager` 卸載後另補呼叫；`IsoPlayer` 有
`!GameServer.server` 守衛，殭屍在 server 不進 `MovingObjectUpdateScheduler` bucket。動物在 server 註冊 FootstepMaterial／FootstepMaterial2（`IsoPlayer.initFMODParameters`，無 server
守衛），計算時走訪格子全部物件、查 `FOOTSTEP_MATERIAL` 屬性、`Enum.valueOf`。

**為何是白工**：server 的 emitter 一律是 `DummyCharacterSoundEmitter`（`IsoGameCharacter.java:781-783`），沒有 FMOD event instance。`FMODParameter.update` 算出的值只經 `setCurrentValue` 迭代
`FMODLocalParameter.instances`（server 恆空）與 `startEventInstance`（server 不發生）送出，無其他讀者。

**手術**：`updateEmitter` 內唯一 `FMODParameterList.update()` 1:1 改道 `EmitterParamGate.update`（併入既有 W7 的 `IsoGameCharacter` ClassPatch；同 ClassPatch 的 W22 已於 42.21.0 退役）。三態 `-Dmdc.emitterParamGate`：`2|observe`（預設，照常計算，每 16 次取樣計時一次）、`1|enforce`（`GameServer.server` 時跳過）、`0|off`（純直通）；未知值落回 observe。需重啟。每 5 分鐘一行
`[EmitterParamGate] mode= server= calls= skipped= sampled= avgNs= estSavedMs= anomalies=`。

SmokeCheck 釘 vanilla 呼叫點 1（class-wide 1）、手術後改道 1／原呼叫 0／真指令數不變，以及 helper
零 NEW、零 DebugLog、跳過條件讀 `GameServer.server`。`EmitterParamGateTest` 三個 JVM 覆蓋
observe／enforce／off：非 server 一律計算、server＋enforce 完全不計算、取樣計時、委派例外穿透。**開 enforce 的判準**：observe 心跳的 `estSavedMs` 換算約佔主執行緒 1% 以上，且 `anomalies=0`。

**同一份 JFR 的其他結論**：`RBTrashed.trashHouse`／`isKidsRoom` 0 取樣、`requestSaveCell` 8 取樣、主執行緒 >20 ms `ThreadPark` 0 筆、5 分鐘 deopt 85 次——pzopt 的 kidsRoomMemo、saveCellAsync
與 JVM `jitSteady` 皆不立案。新熱點另案：`UsingPlayerUpdateSystem.update` 5.9%（每幀全掃 IsoObject
entity bucket，只為清掉離開 10 格的 usingPlayer）、`WorldSoundManager.getSoundAttractAnimal` 標記
4.7%（行號落在單純算距離的第 372 行，推論實際成本是前一個呼叫 `getSoundAnimal` 對全域
soundList 的逐動物線性掃描，因為沒開 `DebugNonSafepoints` 所以歸屬不精確）。

### 2026-11-10 42.22.2 對版

`updateEmitter` 本體有變：方法第一個呼叫仍是 `getFMODParameters().update()`（改道點不變），之後的提早 return 條件多一個 `isSoundListener()`；class 內 `FMODParameterList.update` 仍只有這一處。原樣保留，`EmitterParamGateTest` 三組態通過。

<a id="2ax"></a>
## 2ax. 使用中玩家索引（W35，server，預設 observe）

**依據（同一份 2026-09-25 晚峰 JFR）**：主執行緒 5.9% 在 `UsingPlayerUpdateSystem.update`，熱點落在迴圈裡讀 `getUsingPlayer()` 那行（jar 行 35＝bytecode 44）。原版每幀掃過 IsoObject bucket 的全部 entity，只為把「使用中玩家已離開 10 格／換層／死亡」的 `usingPlayer` 清成 null；真正有 usingPlayer 的 entity 極少，成本是逐一讀取每個 entity 的記憶體存取。

**手術**：`GameEntity.usingPlayer` 是 private，全 class 恰 7 個 putfield——`setUsingPlayer` 1、`receiveUpdateUsingPlayer` 3、`receiveSyncEntity` 2、`reset` 1（只寫 null）。
- `setUsingPlayer` 頭部 headCall（slots 0、1，帶新值）、兩個 receive 方法每個 RETURN 前 tailCall（讀寫入後的值）；寫成非 null 就記入 `MdcUsingPlayerIndex` 的弱參照集合（不延長 entity 生命週期）。
- `UsingPlayerUpdateSystem.update` 內唯一 `EntityBucket.getEntities()` 1:1 改道：enforce 時回傳「集合中仍有 usingPlayer、有 component 且 bucket bit 在」的精簡陣列；usingPlayer 已是 null 的就移出集合。原版對每個 entity 的處理互相獨立，不在集合中的 entity 原版也不會做任何事，結果相同，只有處理順序不同。
- 自我稽核：每 256 次呼叫全表數一次「有 usingPlayer 的 bucket 成員」，多於索引＝遺漏（`missed`）。enforce 出現遺漏就永久退回原版全表並記一行 `MISSED`。

三態 `-Dmdc.usingPlayerIndex`：`2|observe`（預設，回原版全表，只追蹤與稽核）、`1|enforce`、`0|off`（連追蹤都關）。需重啟。每 5 分鐘一行 `[UsingPlayerIndex] mode= calls= bucket= active= activeMax=
audits= missed= fellBack= anomalies=`。**開 enforce 的判準**：observe 一個晚峰以上 `missed=0`，且 `bucket` 遠大於 `activeMax`。

SmokeCheck 釘 usingPlayer 為 private、putfield 7 個的分佈（TIS 新增寫入點時紅＝索引會漏）、update 改道同形且真指令數不變、GameEntity 追蹤點 1＋1＋2。`MdcUsingPlayerIndexTest` 以真 `IsoObjectBucket` 與已 patch 的 `setUsingPlayer` 覆蓋三模式：enforce 只回使用中且在 bucket 的 entity、清成 null 後移出、繞過追蹤點的寫入被稽核抓到並退回全表。

### 2026-11-10 42.22.2 對版

`setUsingPlayer`、兩個 receive 方法與 `UsingPlayerUpdateSystem.update` 逐指令未變；`GameEntity.reset` 有變，但 `usingPlayer` 的 putfield 分佈仍是 1／3／2／1（SmokeCheck 綠）。原樣保留，`MdcUsingPlayerIndexTest` 三組態通過。

---

<a id="2ay"></a>
## 2ay. GameEntity 廣播收件範圍＋CraftLogic 同步變化閘（W36，server，預設 enforce）

**依據（2026-09-26 03:11–03:13 正式服抓包，internal-analysis
`reports/ops/2026-09-26-MIC42-stamp-traffic.md`）**：PacketType 293 `GameEntity` 佔出向 UDP
**17.5%**（30 秒、9,589 包、9.41 MiB；只計含 anchor 的封包，屬下限）。一分鐘內 107,641 個追蹤章只有 96 種值，最常見的值 39,159 次、送給全部 20 名在線玩家；所在物品是曬草架上的 `Base.DryGrass`。

**原版路徑（42.20.4）**：自動工作站製作中，`CraftLogic.onUpdate` 每 1000 ms（`UpdateLimit(1000L)`）呼叫 `sendCraftLogicSync`，以 `save` 序列化整份 CraftLogic（含製作中輸入物品與 modData）→
`Component.sendServerPacket` → `GameEntityNetwork.sendPacketData(..., isIgnoreConnection=true)` →
`INetworkPacket.sendToAll`，不看距離全服廣播。IsoObject 的 entityNetID 由所在格座標＋object index
組成，client 端 `GameEntityManager.GetEntity` 查不到就直接丟棄（只有 InventoryItem 有擁有者背包的
fallback），沒載入該格的 client 收到也沒有用。

**手術**：

1. `GameEntityNetwork.sendPacketData` 內唯一 `INetworkPacket.sendToAll` 1:1 改道
   `GameEntityBroadcastGate.sendToAll`（descriptor 相同）。處理的是整個 server 廣播出口：CraftLogicSync、SyncGameEntity、UpdateUsingPlayer，以及其他 Component 的 `sendServerPacket`。helper 保留原版的連線順序、排除連線 GUID 與 `isFullyConnected` 條件，逐連線呼叫原版 `INetworkPacket.send`；只有位置可信的實體（有所在格的 IsoObject、以車輛座標定位的 VehiclePart）才判定是否略過。InventoryItem（未裝備時 `getX` 回 `Float.MAX_VALUE`，client 依擁有者背包查找）、MetaEntity、非有限座標一律回原版全服廣播。
2. 收件判定沿用 W26：原 `HutchSyncGate.shouldSend` 的判定與 teleport 豁免名單抽成共用的
   `RecipientWindow`（行為逐項不變）。收件窗是整窗寬 `W*8`，server 實體位置與原版 `RelevantTo` 取聯集；非可信奇數寬度、`connectArea`、換角、死亡等不確定狀態，以及載具內、noclip、送出過 teleport 的角色一律照送。這個窗約是 client 載入半寬（最多 `(W/2)*8+7`）的兩倍。
3. `CraftLogic.onUpdate` 內唯一 `sendCraftLogicSync` 改道 `MdcCraftSyncGate.periodicSync`：只在 client
   看得到的內容變化時才送。比較的內容是每筆 in-progress 的整數百分比（原版 tooltip 與 overlay 同一算式
   `(int)(getProgress*100)`）、in-progress 清單的筆數與身分、目前配方（封包尾的配方名），以及
   DryingCraftLogic 顯示用的濕度（`%.0f%%`，另分出「大於 0 即暫停」）。owner 身分也納入，pool 重用的 component 不會沿用舊基準。helper 放在 crafting package，以讀取 package-private 的清單；濕度只存在 private `temporaryWetnesses`，以快取的反射讀取。
4. `CraftLogicSystem.stop` 內唯一 `sendCraftLogicSync` 改道 `explicitSync`：照送，並把送出的內容記為基準。少了這步，「[A]@0% 已送 → 取消 → 同一個 A 以 0% 重新開始」會被週期路徑誤判為已送。原版 `onStart` 本來就不送，開始製作由下一次週期同步以清單變化送出。
5. 簽章算不出來（資料不完整、濕度欄位讀不到）就照原版送，並清掉該 CraftLogic 的基準。

封包格式與序列化都不變，玩家不需要安裝任何東西。

### 遠方玩家進入範圍時的狀態（42.20.4 反編譯＋javap）

`PlayerDownloadServer.update` 對 server 已載入的 chunk 以 `IsoChunk.SaveLoadedChunk` 即時序列化，不是讀磁碟檔：`IsoObject.save → saveEntity → Component.save`，`CraftLogic.save` 在製作中寫出
in-progress 清單（含 elapsedTime），`DryingCraftLogic.save` 追加每筆濕度；client 由
`IsoObject.load → loadEntity → CraftLogic.load → loadInProgressCraftData` 還原。因此剛下載該 chunk 的
client 拿到的就是下載當下的狀態，**不需要補送**。步行玩家在 chunk 進入載入範圍之前早就在收件窗內，之後的每一次變化同步都會收到。SmokeCheck 釘住這條鏈，TIS 改掉任一環就要重新評估。

### 代價與殘留

- client 不跑 CraftLogicSystem，進度只來自同步，所以 client 看到的進度與剩餘時間改成 1% 一跳。DryGrass（`time = 86400`，一個遊戲日）在本服 1 小時的遊戲日下，1% 約 36 真實秒，tooltip 的剩餘時間最多落後這麼久。server 端製作時序完全不變。
- 被略過的期間 client 仍持有該格的情況（載具前移的載入區、releventPos 延遲）：載具與 teleport 已豁免；其餘只會落後到下一次內容變化或重新下載 chunk。
- server 未載入、從磁碟送出的 chunk 與原版相同，不在本刀範圍。
- CraftLogicSync 仍是整份 save（輸入物品 modData 照送），也仍然早於 Lua 的 `luaCallOnUpdate`；本刀只減少次數與收件人。
- 簽章只看上述內容，不看輸入物品本身。若配方或 mod 在製作中的 Lua OnUpdate 改動輸入物品（例如 modData），client 要等下一次內容變化才看到。

### 模式與觀測

`-Dmdc.gameEntityRelevancy`、`-Dmdc.craftLogicSyncGate` 各自三態：未設定＝`1`／`enforce`，`2`／`observe` 只計數照送，`0`／`off` 純委派；未知值落到 observe，需重啟。

首次有效呼叫及每 5 分鐘各一行：

- `[MinidoracatJavaPatch][GameEntityBroadcast] mode= calls= unpositioned= considered= sent= skipped=
  wouldSkip= sentBytes= wouldSkipBytes= craftCalls= craftWouldSkip= passthrough= exempt= scopeErrors=
  logErrors= disabled=`。bytes 是 GameEntity body（12 bytes 標頭＋EntityPacketData 內容），不含 3 bytes
  封包型別與 RakNet／UDP 開銷；payload 在送出前就已組好，enforce 下 `wouldSkipBytes` 就是沒送出的量。
- `[MinidoracatJavaPatch][CraftSyncGate] mode= periodic= sent= suppressed= wouldSuppress= explicit=
  sigErrors= wetness=ok logErrors=`。

### 守門與驗證

SmokeCheck 鎖：`sendPacketData` 廣播分支唯一 `sendToAll` 的參數語境（GameEntity 型別、排除連線＝參數 3、values＝{data, entity, component}）與其後的 release；原版 `sendToAll` 只有 GUID 排除＋fully-connected＋send；手術後改道 x1、client 與單連線 send 原樣、真指令數不變；helper 的 send 不在 try 內、範圍判定在 try
內且只 catch RuntimeException；上述 chunk 狀態鏈；`sendCraftLogicSync` 全 jar 恰 2 處（onUpdate 在
`limit.Check` 之後、stop 在 `finaliseRecipe` 之後）、同步內容為整份 save＋廣播出口、DryingCraftLogic
不自送且有 `temporaryWetnesses`；兩處改道 x1 與兩個 class 真指令總數不變；helper 的送出次數、明確同步先送再記基準、基準表為 WeakHashMap。

`GameEntityTrafficTest` 三模式各一個獨立 JVM，跑 dist 內手術後的真 `sendPacketData` 與真
`CraftLogic.onUpdate`：窗內收、窗外只在 enforce 略過、載具與不可信寬度照收、排除連線與未 fully-connected
維持原版、wire 與原版 `sendToAll` 逐位元相同、InventoryItem 維持全服；整數百分比不變不送、跨百分比與清單變長照送、明確同步後同身分同百分比重新開始仍送；配方、owner、濕度顯示變化改變簽章；簽章失敗照送。把 `explicitSync` 改成不記基準的變體會被測試抓到。完整 build 與兩輪安裝往返通過。**以上都不是線上驗收**。

線上驗收：確認正確包已載入、兩把 `mode=1`、`scopeErrors`／`sigErrors`／`logErrors` 為 0、`disabled=false`、`wetness=ok`，且 `skipped`、`suppressed` 會增加。再以 MIC42 報告的抓包方法比較 `86 01 25`（GameEntity）封包佔出向 UDP 的比例（修補前 17.5%，下限），並實地看曬草架：從遠處走近與開車抵達時的
tooltip 進度、下雨暫停與濕度、完成後出貨。不能由 `skipped` 比例直接宣稱同比例的頻寬改善。

### 2026-11-10 42.22.2 對版

`GameEntityNetwork.sendPacketData`、`CraftLogic.onUpdate`、`CraftLogicSystem.stop` 逐指令未變（兩個 CraftLogic 類別別的方法有變，不在掛點上）。原樣保留，`GameEntityTrafficTest` 三組態通過；測試替身格子的物件清單由已刪除的 `PZArrayList` 改成 `ArrayList`（42.22 `IsoGridSquare.objects` 是 `List`）。

<a id="2az"></a>
## 2az. 動物半建構物件守衛＋apop 先序列化再開檔（W37，server，預設 on）

**事故（2026-09-26 10:04–11:10）**：某玩家小型圈舍離線 86 小時後重新串流，原版 `doMeta`
對同一批物件重複補算（同一隻母雞五次、小雞兩次），小雞下一幀進入 `AnimalData.grow`。新成體建構失敗，`grow` 在 `newAnimal.getData().setAge` NPE 808 次，接著 `IsoAnimal.update` 的 `this.adef.turnDelta`
NPE 38,291 次。每次都打斷 `IngameState.updateInternal` 在 `IsoWorld.update` 之後的全部步驟（`UpdateStuff` 內的 `GameTime.update`、Lua `OnTick`、GameEntityManager），`worldAgeHours` 停在 29622
約 65 分鐘。約 10:08 起 7 次存檔都在 `IsoAnimal.save` NPE，`QueuedSaveAll` 後段（SGlobalObjects、GlobalModData、地圖標記等）停在 09:37:14。11:10 模組更新重啟時關機 hook 同一 NPE 死亡，後續有序關機全部跳過，`steamclient.so+0x25aa8dc` SIGSEGV（與 9/16 22:00 同 offset）。該 cell 的 `apop_X_Y.bin` 被截成 0 bytes，下次載入 `newLimit < 0` 失敗後原版 `spawnAnimalsInCell` 重生野生動物，該 cell 原有動物消失。9/16（另一個 cell 的 apop 至今 0 bytes）與 9/24 18:03（2av）是同一型。

**根因（42.20.4 反編譯＋javap）**：
1. `IsoAnimal` 帶座標建構子的 `super()` → `IsoGameCharacter(IsoCell,FFF)` 在座標非 0 時先把物件放進
   cell objectList（safeToAdd）或 addList，之後 `IsoAnimal` 才跑 `checkForChickenpocalypse()`／`checkForWater()`；任一為真就跳過 `init()`，留下 adef／data 皆 null、animalId=-1 的物件。chickenpocalypse 分支呼叫 `delete()`，`removeFromWorld` 會撤掉 addList；**water 分支什麼都不做，物件進世界**。
2. 呼叫端（`grow`、`addBaby`）緊接 `getData()` NPE；`grow` 在 `parent.delete()` 之前拋出，小雞留在世界每幀重試。
3. `AnimalCell.save()` 先 `new FileOutputStream`（截斷）才序列化，序列化只 catch IOException。

**2av 更正**：W33 當時歸因「幼崽品種查不到→null 品種→data null」不成立：`AnimalData` 建構子在品種為 null 時改抽隨機品種（`Rand.Next(0, size+1)`，有 1/(n+1) 機率 IndexOutOfBounds，W129 處理，見本節「2026-12-23」），不會留下
data null。9/24 的 `getData() is null` 同樣是建構檢查失敗。W33 保留為品種不符的保守跳過。

第一次失敗走哪個分支沒有 log 可證（`DebugType.Animal` 預設關、water 分支原版不印任何字）。本刀的
`ctor failed reason=` 會分出 water／chickenpocalypse／noInit。

**手術**：
1. `IsoAnimal` 四個帶座標建構子每個 RETURN 前 TailCall `AnimalSpawnGuard.afterCtor`（RETURN 數 3/3/2/2）：data 為 null 且座標非 0 時，依同一個 `isSafeToAdd` 分支從 objectList／addList 撤出（`IsoGameCharacter`
   加入動作的逆操作）。`(IsoCell)` 載入用建構子走 0,0,0，不碰。
2. `AnimalData.checkStages` 唯一 `grow` 1:1 改道 `AnimalSpawnGuard.grow`；W33 `BabyBreedGuard` 委派原版
   `addBaby` 改經 `AnimalSpawnGuard.addBaby`。只在「本次呼叫期間有建構失敗」時吞 NPE（addBaby 回 null），其餘例外原樣穿透；小雞維持原狀，下次 update 由原版重試。
3. 全 jar 僅有的兩個 `AnimalCell.save()` 呼叫點（`AnimalManagerWorker.save`、`AnimalCell.unload`）改道
   `zombie.characters.animals.MdcAnimalCellSave`：同一把 `SliceBufferLock`、同檔名，序列化成功才開檔。RuntimeException 時保留舊檔、標回 `dataChanged` 待重試、不外拋，`QueuedSaveAll` 後段與關機 hook 照常完成。

kill switch：`-Dmdc.animalSpawnGuard=0`（1＋2）、`-Dmdc.animalCellSave=0`（3），需重啟。

### 守門與驗證

SmokeCheck 釘三條存在理由（`IsoGameCharacter` 建構子內 `getAddList`、四個建構子各含兩項檢查、`AnimalCell.save` 的 FileOutputStream 早於序列化）、四個建構子 `tailCallOk` 且真指令恰 +2×RETURN、`checkStages`／`unload`／`worker.save` 同形改道、`AnimalCell.save()` 全 jar 恰 2 個呼叫點。`AnimalSpawnGuardTest`（on／off）：unsafe／safe 兩分支撤出、0,0,0 與正常建構不碰、grow／addBaby 只吞建構失敗的 NPE。`MdcAnimalCellSaveTest` 用真 `AnimalCell→AnimalChunk→VirtualAnimal→IsoAnimal` 序列化鏈：off 重現原版例外外拋＋檔案 0 bytes，on 例外不外拋、舊檔逐位元保留、健康 cell 正常覆寫。完整 build 與兩輪安裝往返通過。**真 `IsoAnimal` 建構子在測試 JVM 建不起來，建構子 TailCall 只有結構驗證，沒有執行驗證。**

**緩衝裝不下（2026-12-22）**：`SliceY.SliceBuffer` 固定 10,485,760 bytes，一個 cell 的動物全部寫進去，太多就丟 `BufferOverflowException`。原版 42.23.0 專用伺服器實跑兩輪（不裝本補丁，只載自動化測試探針，放老鼠）：7,304／7,294 隻時檔案 8,838,247／8,830,559 bytes；9,801／9,694 隻時存檔丟例外、檔案變 0 bytes，重啟後原有動物 0 隻。本刀遇到時保留舊檔、印 `serialize failed … BufferOverflowException`，但**不加大緩衝**：數量降下來之前，那個 cell 的新變動存不進去，重啟會退回最後一次成功的存檔。正式服 2026-12 就因為沒人管的老鼠牧場發生過（一個檔 10,468,656 bytes）。`scripts/animal-save-watch.py` 在檔案達 8 MiB 時先警告。TIS 回報：[#104289](https://theindiestone.com/forums/topic/104289-42230-mp-dedicated-bufferoverflowexception-in-animalcellsave-empties-apop_x_ybin-when-one-cell-holds-too-many-animals-they-are-gone-after-a-restart/)。

線上驗收：`[AnimalSpawnGuard] ctor failed`／`skip grow` 出現時對照座標與 reason；`this.adef is null`、`AnimalData.getBreed` NPE、`AnimalCell.load> Exception` 新增檔案不再出現；`[AnimalCellSave] serialize failed`
應為 0，出現代表仍有其他壞動物進到存檔，舊檔已保住。

### 2026-09-28 42.21 對版

**官方沒有修掉半建構問題**：42.21 四個帶座標建構子仍是 `if (!checkForChickenpocalypse(null) && !checkForWater())`
才 `init()`，water 分支仍不撤出；`AnimalData.grow` 仍在建構後立刻 `newAnimal.getData()`。patch notes 的「animals not spawning due to an error on the server」對應的是 `AnimalManagerMain.fromWorker` 補登記
`AnimalInstanceManager` 與新方法 `IsoAnimal.removeFromUpdateLists()`，不碰建構流程。

**42.21 的相關變動**：
1. `IsoGameCharacter` 建構子加入 cell 改成呼叫 `IsoCell.addMovingObject`（本體仍是 isSafeToAdd→objectList／addList
   兩分支），並在 `cell != null` 時**新增** `setMovingSquareNow()`：物件在建構子內就進了格子的 `movingObjects`（42.20.4 只設 `current`）。
2. `checkForChickenpocalypse` 多一個 `replacingAnimal` 參數：建構子傳 null，只有 `grow` 傳新成體，避免原動物看到格子上同 ID 的新成體而誤刪兩者——這是 TIS 為第 1 點補的配套。

**第 1 點對本刀的影響**：只撤 objectList／addList 已不夠。water／noInit 失敗的物件仍留在格子上：`IsoGridSquare.getAnimals` 會回傳它；建構子的 chickenpocalypse 檢查早於 `init()`，新物件的 animalId 恆為初值 -1，與格子上這隻殘留物件（同為 -1）相等，4 格內之後每次建構都判定 chickenpocalypse 而失敗（grow 每次 update 重試、每次失敗）；chunk 卸載時 `removeChunkFromWorld` 對它呼叫 `unloaded()`，`getData()` 為 null 直接 NPE。

**改了什麼**：
- `afterCtor` 先判定 reason（撤出格子後 `current` 會清空），撤 cell 之後對非 chickenpocalypse 分支呼叫
  `removeFromSquare()`（撤 current／last／movingSq 的 `movingObjects` 與 `staticMovingObjects`）；chickenpocalypse
  分支原版 `delete()` 已含 removeFromSquare，不重做。log 多 `removedFromSquare`、`squareRemoved`。reason 判定自身出錯時記 anomalies 並照樣撤出。
- SmokeCheck 存在理由改釘：`IsoGameCharacter` 建構子內 `IsoCell.addMovingObject` 恰 1、`setMovingSquareNow`
  恰 1；`IsoCell.addMovingObject` 本體只有 isSafeToAdd／objectList／addList／兩次 `Set.add`（共 3 個呼叫，官方日後在裡面加其他登記時會紅＝逆操作要跟著補）；四個建構子改數 `checkForChickenpocalypse(IsoAnimal)Z`。TailCall 命中數不變（RETURN 數 3/3/2/2）。
- `AnimalSpawnGuardTest` 兩個失敗建構案例掛上格子，新增「自格子 movingObjects 撤出」斷言與 `squareRemoved=2`；舊 helper 在這兩條與計數上失敗、新 helper 通過；off 組態確認原版殘留。

### 2026-10-20 放下動物到水格

**事故**：約 1 小時內兩次，動物經 `IsoGridSquare.AddWorldInventoryItem` 被放到水格；兩次都在同一位玩家離線的同一秒，位置就是他離線時所在的格子（第一次所在的 5 分鐘窗口，W60 的 drops 計數只加 1）。建構子的 water 檢查失敗、本刀撤出之後，原版照樣 `copyFrom`（把手上那隻的 `AnimalData` 接過來）、登記 `AnimalInstanceManager`、`setSquare`／`setCurrent`，`setMovingSquareNow` 再把它放回格子，並送 `DropAnimal` 給附近客戶端。玩家離開後那個 cell 要卸載：`IsoChunk.removeFromWorld` 對格子的 movingObjects 逐一呼叫 `removeFromWorld`，在 `IsoGameCharacter.releaseRagdollController` → `AnimalVisual.getModelTest` 讀 `AnimalDefinitions.getDef(null).textureSkinned` NPE。`ServerMap.postupdate` 的 try 包住整個 loadedCells 迴圈，每 tick 在這個 cell 中斷，排在它後面的 cell 不再卸載、也不再 `update`。60 分鐘 33,701 次 NPE，major GC 後的存活量從 15.9 GB 漲到 40.5 GB（heap 上限 40 GB），接著 heap OOM、主迴圈停住，健康檢查重啟。

**手術**（追加）：
4. `AddWorldInventoryItem(InventoryItem,FFFZZ)` 動物分支唯一的 `IsoAnimal.setMovingSquareNow`（javap offset 240）與唯一的 `INetworkPacket.sendToRelative`（offset 418，DropAnimal）改道 `AnimalSpawnGuard.dropPlace`／`dropSend`，掛在 W60 的 `IsoGridSquare` ClassPatch。`adef` 為 null 時 `dropPlace` 把它移出世界：`removeFromWorld`（吞例外）、`removeFromSquare`、`setSquare(null)`，`AnimalInstanceManager` 還指著它就註銷；`dropSend` 不送。物品照原版被收走，那隻動物不保留：原版同樣保不住它。
5. `IsoChunk.removeFromWorld` 的兩個 `IsoMovingObject.removeFromWorld`（offset 332 movingObjects、506 staticMovingObjects）改道 `chunkRemove`，掛在抑噪 #10 的 `IsoChunk` ClassPatch，給其他路徑放回格子的半成品當保底。只有 `adef` 為 null 的動物會被吞例外，之後補做 objectList 移除與 `AnimalInstanceManager` 註銷；不交給 `AnimalManagerWorker`，半成品不會存進 apop。其他物件與建構完成的動物照原版，例外照樣外拋。

判定半成品用 `adef == null`：`copyFrom` 會把手上那隻的 data 接過來，放下之後 `getData()` 已經不是 null。kill switch 同 `-Dmdc.animalSpawnGuard=0`。

**守門與驗證**：SmokeCheck 釘三條存在理由：放下動物先 `new IsoAnimal`，再 `setMovingSquareNow`、`sendToRelative` 各恰 1；`IsoGameCharacter.removeFromWorld` 呼叫 `releaseRagdollController`；`IsoChunk.removeFromWorld` 恰 2 個 `removeFromWorld`。抑噪 #10 與 W60 的手術後全文比對加進這四個改道。`AnimalSpawnGuardTest` on／off：水格放下的動物不回格子、註銷、不送；建構完成的照放、照送；卸載只吞 `adef` 為 null 的例外，建構完成的照樣外拋。

實機 E2E（JavaPatch E2E 技能 `animal-water-drop-mp`）：伺服器在陸地生一隻母雞、包成動物物品，對真的水格呼叫原版 `AddWorldInventoryItem`；玩家傳送到遠處 25 秒後，再問伺服器那一格還在不在。修補前的包：水格上留一隻半成品，那一格仍在記憶體裡，console 有 277 次 `textureSkinned` NPE。修補後：`[AnimalSpawnGuard] drop discarded`，水格上沒有半成品，那一格已卸載，零 NPE。這是 W37 第一次用真的建構子走完建構失敗。

### 2026-10-21 放下的格子是水格時改放旁邊的陸地格

**回報**：上一節的修補上線後（10-20 05:41 開服起生效），同一位玩家在自己河岸畜牧區放下的雞，10-20 20:45、20:46 與 10-21 02:56 共被丟棄三次（`drop discarded`，兩隻洛島紅、一隻來亨母雞）。玩家錄的影片裡，他站在看起來是草地的岸邊選「扔掉」，雞就不見了。那幾格人站得上去，也放得了東西（`canDropOnFloor` 成立），但 `getFloor()` 回傳的實心地板 `FloorMaterial` 是 `Water`，`isWaterSquare()` 成立，建構子的 water 檢查照樣失敗。上一節的做法擋住了記憶體事故，玩家仍然失去動物。

**手術**（追加，在 W60 的 `IsoGridSquare` ClassPatch，該 class 命中點 7 → 9）：
6. `AddWorldInventoryItem(InventoryItem,FFFZZ)` 動物分支 `new IsoAnimal` 的座標參數 `this.x`、`this.y`（javap offset 105、109 的 `GETFIELD`，方法內各恰 1 個）改成 `INVOKESTATIC AnimalSpawnGuard.dropX`／`dropY(IsoGridSquare)I`。放下的格子不是水格就回傳原座標；是水格時，`landFor` 依北、南、西、東、四個斜角的順序找第一個鄰格：已載入、不是水格、`isFree(false)`（有實心地板，沒有實心物或樹）、和放下的格子之間沒有牆、圍欄或門窗擋著（`testCollideAdjacent`，角色移動用的碰撞）。建構子因此直接在陸地格建出完整的動物，water 檢查不會失敗。
7. 原版接著 `setSquare(this)`、`setCurrent(this)` 把動物指回放下的格子；`dropPlace` 在 `setMovingSquareNow` 之前把 square 與 current 換成 `landFor` 選的陸地格（同一次放下裡世界沒有變動，結果和 `dropX`／`dropY` 相同），`dropSend` 把 DropAnimal 封包裡的格子換成陸地格：客戶端照封包裡的格子自己建一隻（`AnimalCommandPacket`），不換的話客戶端會在水格上建、建構失敗。log 記 `drop moved from=<水格> pos=<陸地格>`，`dropMoved` 計數。
8. 找不到陸地格時座標不變，照上一節丟棄（`drop discarded`）。只看 8 個鄰格：人站得上去的水格在岸邊，旁邊通常就有陸地。

Patcher 新形態 `FieldGetRedirect`：把 `GETFIELD owner.name:desc` 換成 `INVOKESTATIC helper(Lowner;)desc`，堆疊效果（objectref → 值）與指令長度（3 bytes）都不變，原 frames 照舊有效，計入逐方法命中數。既有的 `fieldGetSwap` 在讀完欄位後才插 helper，helper 只拿得到欄位值，不知道是哪一格。Kill switch 同 `-Dmdc.animalSpawnGuard=0`（連同上一節與建構子撤出一起關）。

**守門與驗證**：SmokeCheck 的 vanilla 前提加釘：動物分支的 `GETFIELD x`、`GETFIELD y` 各恰 1 個，都在 `new IsoAnimal` 與它的 `<init>` 之間，前一條都是 `aload_0`（讀的是放下的那一格）；W60 的手術後全文比對加進這兩個改道；helper 契約加上 `dropX`／`dropY` 各經 `landFor` 呼叫 `getX`／`getY` 一次。`AnimalSpawnGuardTest` on／off 用真的 `IsoGridSquare`（水格的地板物件是 `solidfloor`＋`FloorMaterial=Water`，鄰格經 `ServerMap` 替身查，碰撞讀 `collideMatrix`）：鄰格是水、隔著圍欄、有實心物都跳過，選第一個能放的；陸地格與四周沒有陸地的水格回原格；`dropPlace` 把指回水格的動物換到陸地格，`dropSend` 送陸地格；off 全部照原版。

實機 E2E（`animal-water-drop-mp` 改成照原版抓起再扔掉）：原版地圖河岸的水格都是深水（`solidtrans`，人走不上去），情境在一格水格上疊一層旁邊陸地的地板，做出 `isWaterSquare()` 成立、人站得上去、`canDropOnFloor` 成立的格子；在北邊陸地生一隻母雞，玩家站上水格用 `ISPickupAnimal` 抓起，再用 `ISInventoryPaneContextMenu.dropItem` 扔掉。修補後：`drop moved from=<水格> pos=<北邊陸地>`，伺服器與客戶端都看到母雞在那格陸地，水格上沒有動物，玩家離開後那一格照常卸載，零 `textureSkinned` NPE（RESULT PASS，4 項檢查）。修補前的包（與正式服相同）：`drop discarded`，伺服器與客戶端都找不到母雞（RESULT FAIL，4 項檢查錯 2 項），就是玩家遇到的情形。

**2026-11-10 42.22.2 對版**：`IsoChunk.removeFromWorld` 兩個 `IsoMovingObject.removeFromWorld` 改道在 offset 332、510（42.21 是 506），`AddWorldInventoryItem` 的 `GETFIELD x`／`y`（105、109）與 `copyFrom`（144）不變，差異只有 `getObjects` 回傳型別 `PZArrayList`→`List`；`AnimalCell.save` 的 apop 版號 249→251，`MdcAnimalCellSave` 只呼叫 `cell.save(out)`，不受影響（`MdcAnimalCellSaveTest` 的版號斷言跟著改）。`AnimalSpawnGuardTest` 改用 `ArrayList`，其餘照原樣重建。

### 2026-12-23 動物的品種不存在、建構到一半丟例外（W129）

**現象**（[issue #12](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/12)）：移除一個替既有種類加品種的 MOD 之後，存檔裡那個品種的動物，或用不存在的品種名生動物，每隻有 1／（品種數＋1）的機率建到一半丟 `IndexOutOfBoundsException`（牛有 3 個品種，約 1/4；浣熊 1 個，約 1/2）。沒建好的動物留在世界裡，之後每個 tick 都丟例外，遊戲時間停住。動物定義寫壞（例如少了成長階段）也是同一種結果。

**根因（42.23.0，javap）**：
1. `AnimalData` 建構子在品種為 null 時隨機換一個：`breeds.get(Rand.Next(0, breeds.size() + 1))`（offset 131）。`Rand.Next` 不含上限，所以會抽到 `size`，正好越界。
2. 這時 `IsoAnimal` 的 `super()` 已經把物件放進 cell 與格子。`afterCtor` 掛在 RETURN 前，只管「檢查失敗、提早返回」；中途丟例外不經過 RETURN，撤不到。
3. 沒建好的動物編號還是 -1（`init()` 裡才配發）。建構子的同編號檢查比的也是 -1，所以留下一隻之後，4 格內每一隻新動物都會被當成重複而建不完。

**手術**（追加）：
9. `AnimalData` 建構子唯一的 `Rand.Next(II)I` 同形改道 `AnimalSpawnGuard.breedIndex`：先照原版抽，抽到越界的那個值才在正確範圍重抽一次。不直接把上限減 1：同一個種子在不同上限會抽出不同結果，原本不會出錯的動物也會換成別的品種。種類沒有任何品種時照原版越界，由下一項收尾。讀存檔（`IsoAnimal.load`）也走這裡。
10. 四個帶座標建構子從 `super()` 返回到方法結尾包一個 catch-any，handler 交給 `ctorThrew`：從 objectList／addList、格子與 `AnimalInstanceManager` 撤出，再把原例外原樣拋出。不改成正常返回：原版呼叫端收到例外本來就會停手，若拿到一隻沒建好的動物，會接著 `addToWorld()` 把牠放回世界。
11. `grow`／`addBaby` 在世界更新途中，所以和提早返回一樣把這次吞掉，但只認這次建構丟的那個例外物件，其他例外照樣穿透。丟過例外的幼體隔 10 分鐘才再試長大：原版每個 tick 都會重試，而每建一次就有一整隻動物留在 `IsoWorld.survivorDescriptors` 與 `AnimLayer` 的物件池裡，原版不會釋放。

Patcher 新形態 `CtorCatch`：在 `super(...)` 之後放 label，handler 加在方法最後（`F_FULL`、`aload_0; invokestatic; athrow`），原碼與原 frames 一條不動。命中數＝RETURN 數＋1（4/4/3/3），`super()` 不是恰好一個就中止建置。Kill switch 同 `-Dmdc.animalSpawnGuard=0`。

**守門與驗證**：SmokeCheck 釘存在理由（`size() + 1` 緊接 `get`，官方拿掉就變紅＝撤刀）、`AnimalData` 建構子只差那一個改道、四個建構子原版沒有 try-catch 而手術後恰一個且範圍正確。`AnimalCtorThrowTest` 用真的 `AnimalData` 建構子跑 4,000 個種子：

| 品種數 | 原版越界（丟例外） | 修補後丟例外 | 原版沒越界的種子：品種與後續亂數 |
|---|---|---|---|
| 1 | 1,984 | 0 | 全部相同 |
| 3 | 1,000 | 0 | 全部相同 |
| 7 | 494 | 0 | 全部相同 |

同一支測試另用真的四個 `IsoAnimal` 建構子確認：手術後先交給 `ctorThrew` 恰一次、再拋同一個例外；原版直接拋出。`AnimalSpawnGuardTest` on／off 加測：丟例外的物件從三處撤出、下一隻不會撞編號、`grow`／`addBaby` 吞掉這次而別的例外照樣穿透、下一個 tick 不重建、滿 10 分鐘照常再試，座標 0,0,0（容器裡的動物長大）也撤得掉。

**限制**：`super()` 自己丟的例外不在範圍內。存檔裡品種不存在的動物會換成隨機品種，原本的品種不會記住；動物存檔只替有羊毛的品種多寫一個欄位，所以消失的品種與換到的品種一個有羊毛、一個沒有時，原版讀這隻動物後面的欄位會錯位，本刀不處理。成長目標的「種類」不存在（不是品種）時 `grow` 在建構之前就丟例外，本刀不處理。

<a id="2ba"></a>
## 2ba. 畜牧區離線補算快照（W38，server；42.23.0 官方已修，退役）

**現象**：玩家回報動物經常異常死亡。W32 觀測 9/25 00:06–9/26 12:2x（約 36 小時）補算後當場死亡約 133 隻；有明細的 42 隻中 27 隻（64%）在同一幀被同一 zone 的 `doMeta` 重複補算 2–4 次；全部明細 3,057 組（幀、動物、座標）裡 594 組被處理超過一次，離線時數出現 62→0→−61 這類「補進未來」序列。`AnimalMetaPredator=false`，不是離線掠食者。

**根因（42.20.4 反編譯＋javap）**：`DesignationZoneAnimal.doMeta` 以索引走訪 `this.animals`（方法內 8 個
`GETFIELD animals`）。`IsoAnimal.updateStatsAway` 先把 `zoneCheckTimer` 歸零再 `checkZone()` →
`setDZone()`，後者即使同一個 zone 也先 `removeAnimal` 再 `addAnimal`，把該動物移到清單尾端。索引迴圈因此重複補算部分動物（每次再加一整段離線時數的 `hourGrow`、年齡、`timeSinceLastUpdate`），同時漏掉另一些。

**手術**：同一個 `doMeta` MethodOps（W32 兩個 redirect 保留）：頭部 `AnimalMetaSnapshot.begin`、單一 RETURN
前 `end`，8 個 `GETFIELD animals` 之後插 `animals(list)`。begin 後第一次讀（`check()` 已重建清單）拍快照，本次 doMeta 其餘讀取都回快照：每隻動物每個迴圈恰好補算一次，補算內容不變。doMeta 不巢狀；例外跳過 end
時下一次 begin 覆蓋。kill switch `-Dmdc.animalMetaSnapshot=0`。

SmokeCheck 釘存在理由（`updateStatsAway` 呼叫 `checkZone`、`setDZone` 先 remove 後 add）、head／tail／8 個
swap 位置與真指令 +12、W32 兩個改道。`AnimalMetaSnapshotTest` 以原版迴圈形狀重現：off 重複與漏算，on 每隻恰一次。

線上驗收：W32 明細中同一（幀、動物、座標）重複的組數應歸零；`died` 佔 `calls` 的比例應下降。

### 2026-11-10 42.22.2 對版

42.22.2 的 `DesignationZoneAnimal.animals` 改成 `HashSet`，`doMeta` 先取 `getAnimalsInZone()` 複本再走訪（offset 5），42.21 的重排與漏算原版已修，8 個 `GETFIELD animals` 也已無處可掛。但幼體迴圈變成「外層跑畜牧區動物數次、內層走訪整個複本、是幼體就 `updateStatsAway`」：一次 doMeta 每隻幼體被補 N 次（N＝畜牧區動物總數），與 42.21 的重複補算同類。本刀改寫為：頭部 `AnimalMetaSnapshot.begin` 清空本次已補集合、單一 RETURN 前 `end`，`AnimalAwayProbe.updateStatsAwayZone` 先問 `AnimalMetaSnapshot.first(animal)`，同一次 doMeta 已補過的直接跳過；拿掉 FieldGetSwap，`doMeta` 命中數 2＋1＋1、真指令 +4，心跳改為 `metas animals repeats`，kill switch 不變。SmokeCheck 改釘 42.22 迴圈形狀（`getAnimalsInZone` 複本、兩個 `updateStatsAway`）、begin／end 位置與 helper 先問 `first`；`AnimalMetaSnapshotTest` 改跑 dist 內真 `doMeta`（2 隻成年＋3 隻幼體）：off 每隻幼體補 5 次，on 每隻恰 1 次。

### 2026-12-15 42.23.0 對版（退役）

**官方已修，退役**（PR #4，sum117 移植時提出，我們在 RC4 與 Stable 的 jar 核對）。42.23.0 的 `DesignationZoneAnimal.doMeta(int)` 先 `check()`、取一次 `getAnimalsInZone()`（`new HashSet<>(animals)` 複本），單層迴圈先補成體、再補幼體，沒有 42.22.2 幼體迴圈外那層按畜牧區動物數重跑的計數迴圈：每隻動物一次補算最多一次，成體迴圈裡新生的幼體不在複本裡，不會被多補。`AnimalMetaSnapshot`、PatchConfig 的改道、SmokeCheck 的 W38 斷言與 `AnimalMetaSnapshotTest` 一併刪除。復活：從 42.22.2 最後一版 `b34dd13` 取回（`git checkout b34dd13 -- patcher/game/zombie/mdc/AnimalMetaSnapshot.java patcher/tests/animal-meta`，再回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

<a id="2bb"></a>
## 2bb. 動物死亡帳本（W39，server，純觀測）

取代開 `DebugType.Animal`（water 分支原版不印字、debugln／noise 量大）。`IsoAnimal.OnDeath()` 頭部
`AnimalDeathLedger.onDeath`：每隻死亡一行 `[AnimalDeath] animal=種類#ID pos wild baby ageDays health hunger
thirst zone hutch [catchUp=次數x/時數h catchUpAgoMs] via=前 4 個遊戲幀`。catchUp 由 W32 三個補算呼叫點回報，60 秒內剛補算過才標記；via 可分辨飢渴、補算、玩家擊殺與宰殺。每 60 秒最多 40 行明細，每 5 分鐘一行
`beat deaths domestic wild afterCatchUp suppressed anomalies`。不改行為，kill switch `-Dmdc.animalDeathLedger=0`。SmokeCheck 釘 OnDeath 頭部 aload_0→onDeath、真指令 +2；`AnimalDeathLedgerTest` 驗補算標記、上限與 data null。

<a id="2bc"></a>
## 2bc. 物品處理清單 null 容錯＋跨執行緒寫入觀測（W40，server，預設 on）

**事故（2026-09-26 13:52–15:21）**：20–29 人時 fps 從 9.8 掉到 2–3，14:40 起單幀凍結 15–16 秒。W15 看門狗 78 張主執行緒快照中 65 張（83%）落在同一條路徑：chunk 載入 → `IsoObject.addToWorld` →
`ItemContainer.addItemsToProcessItems` → `IsoCell.addToProcessItems` → `ArrayList.contains`。同一時段
`IsoCell.ProcessItems` 每次都 NPE（`"i" is null`，738 次，9 月其他 session 零次）。GC 無 Allocation Stall，major GC 後 heap 44–54%，排除記憶體。

**根因（42.20.4 反編譯＋javap）**：伺服器每 5 秒跑一次 `ProcessItems`，以索引走訪 `processItems` 並直接呼叫
`i.update()`／`i.finishupdate()`，沒有 null 檢查。清單一旦混進 null，每次都在該處 NPE：null 之後的物品永遠不再被評估，`finishupdate()` 為真的物品不再進 `processItemsRemove`，清單只剩 chunk 卸載會縮減，長成「已載入容器的全部物品」。每個 `addToProcessItems` 都要對整份清單做線性 `contains`，玩家走進物品多的區域就凍結；null 不會自行消失，只有重啟能清。null 的來源靜態分析找不到：所有加入點都擋 null、封包都排入主迴圈、Workshop Lua 沒有碰這份清單，推測是跨執行緒寫入的資料競爭。

**手術**：`IsoCell.ProcessItems` 內唯一 `InventoryItem.update()`／`finishupdate()` 1:1 改道 `ProcessItemsGuard`：null 時不呼叫、`finishupdate` 回 true，原版就把它放進 `processItemsRemove`，同一幀的 `ProcessRemoveItems` 移掉；非 null 行為不變。四個 `addToProcessItems`／`addToProcessItemsRemove` 頭部呼叫 `touch`（W30 的
`BulkItemRegistration` 快路徑隨 W30 退役移除）：非主執行緒（第一次 `ProcessItems` 的執行緒）寫入時記執行緒名與前 8 個遊戲幀（前 20 筆、之後每 1000 筆）。每 5 分鐘 `beat calls nulls size offThreadWrites anomalies`，`size` 是清單大小，可直接看出是否又在膨脹。kill switch `-Dmdc.processItemsGuard=0`。

SmokeCheck 釘存在理由（原版 `ProcessItems` 零 null 檢查、update／finishupdate 各 1）、兩處同形改道、四個
headCall 與真指令 +2、`IsoCell` 其餘方法逐指令不變。`ProcessItemsGuardTest` 跑 dist 內手術後的真 `ProcessItems`／`ProcessRemoveItems`／`addToProcessItems`：off 重現 NPE、null 之後不處理、null 留在清單；on 同幀移除、其他執行緒寫入被記錄。線上驗收：`beat size` 維持小量；若出現 `null in processItems` 或 `off-main-thread write`，以該行的執行緒與呼叫來源追查 null 的真正來源。

**2026-09-26 線上結果**：18:00／20:06 重啟後 `nulls=0`，清單 1.5–3.1 萬；`off-main-thread write` 每分鐘約 38 次（20:06 session 到 23:59 共 8,384 次），抽樣明細（前 20 筆＋每 1000 筆，28 行）全是 `ServerPlayersVehicles` 執行緒載入車輛：`VehiclesDB2$SQLStore.loadChunk` →
`BaseVehicle.load` → `setCurrentKey` → `ItemContainer.AddItem` → `IsoCell.addToProcessItems`。修法見 W41（2bd）。

**2026-09-28 42.21 對版**：W45（2bh）上線後 `processItems.contains` 走索引，§2bd 為評估改 HashSet 而加的抽樣線性搜尋（`touchAdd` 每 256 次 `contains(SENTINEL)`）與 beat 欄位 `scanUsAvg／estScanMs` 已無意義，一併移除；`addCalls`、`addAllItems` 等登記量照舊。§2bd／§2bh 提到的 `scanUsAvg` 驗收訊號從此不再輸出。42.21 的 `IsoCell.ProcessItems`／四個寫入口逐指令未變，其餘行為不變。

### 2026-11-10 42.22.2 對版

`IsoCell.ProcessItems` 與四個登記／移除入口逐指令未變，原樣保留；`ProcessItemsGuardTest` 三組態通過。`ItemContainer.AddItem(InventoryItem)` 的變動見 §2bd。

<a id="2bd"></a>
## 2bd. 非主執行緒物品登記改道主執行緒（W41，server，預設 on）

**根因**：W40 抓到的唯一跨執行緒寫入者是 `ServerPlayersVehicles`。它在背景載入車輛時把鑰匙放進車內容器，`ItemContainer.AddItem` 無條件 `IsoCell.addToProcessItems(item)`，與主執行緒同時增刪同一份 `ArrayList`。`ArrayList.add` 擴容與主執行緒 `remove` 交錯，就會留下 null 或重複項——正是 W40 的 null 來源。

**手術**：`ItemContainer.AddItem(InventoryItem)`／`AddItem(String)` 內唯一 `addToProcessItems` 1:1 改道
`ProcessItemsGuard.addToProcessItems`（與 W5 同一個 `ItemContainer` ClassPatch）。主執行緒（`GameServer.mainThread`）照原版直接登記；其他執行緒排入 `ConcurrentLinkedQueue`，由 `ProcessItems` 頭部
`beginPass` 在主執行緒補登記，最晚延後一個處理週期。佇列超過 100,000 件時退回原版直接寫。補登記前若物品已被移除，會多被 `update()` 一次再由 `finishupdate()` 移出，與原版「先登記後移除」的形狀相同。`AddItemBlind` 本來就不登記，保持原版。kill switch `-Dmdc.processItemsDefer=0`（與 W40 的 `processItemsGuard` 分開）。

**W40 量測擴充**：`ProcessItems` 唯一 RETURN 前 `endPass` 記單次耗時；`addToProcessItems(InventoryItem)` 頭部
`touchAdd` 計登記次數，每 256 次抽樣量一次整份清單 `contains` 的耗時；`addToProcessItems(ArrayList)` 頭部
`touchAddAll` 計批次件數（原版逐件 `contains`）。beat 新增 `passes passMsAvg passMsMax addCalls addAllItems
scanUsAvg estScanMs deferred drained pending overflow`；`estScanMs`＝登記次數×抽樣平均，用來判斷是否值得把清單換成 HashSet。（42.21.0 起 `scanUsAvg`／`estScanMs` 已移除，見 §2bc 對版段。）

SmokeCheck：`BaseVehicle.setCurrentKey` 經 `ItemContainer` 加鑰匙（存在理由）、兩個 `AddItem` 同形改道其餘指令與
frames 不變、`AddItemBlind` 不動、`ProcessItems` 頭 beginPass＋尾 endPass 真指令 +4、四個寫入口 headCall 形狀。`ProcessItemsGuardTest nodefer` 驗其他執行緒照原版直接寫；`on` 驗排入佇列、不碰清單、下一次 `ProcessItems`
補登記且當幀處理。線上驗收：`off-main-thread write` 歸零（改道後其他執行緒不再進 `IsoCell`）、`deferred≈drained`、`pending` 小、`overflow=0`、`nulls=0`。

### 2026-11-10 42.22.2 對版

`ItemContainer.AddItem(InventoryItem)` 本體有變：開頭新增 `chainContainsContainingItem` 檢查（物品裡面裝著這個容器時記錯誤並回 null），`addToProcessItems` 改道點前後（`IsoWorld.instance.currentCell` null 檢查 → `aload_1` → 呼叫）不變；`AddItem(String)` 逐指令未變。原樣保留，`ProcessItemsGuardTest` 的 nodefer 組態通過。同一個 `ItemContainer` ClassPatch 的 W5 改道（`getCharacter`／`isInCharacterInventory`）另由 W5 對版處理。

### 2026-12-15 42.23.0 對版

42.23 把 `AddItem` 兩個多載的登記改成呼叫物品自己的 `InventoryItem.addToProcessItems()`（內含 `currentCell` null 檢查），`InventoryContainer` 覆寫它，先登記袋子再登記袋內所有物品。改道點跟著換成這個呼叫（每個多載恰 1 個）。helper 在主執行緒、kill switch、佇列滿與 `beginPass` 補登記時都照原版呼叫 `item.addToProcessItems()`，保留這個多型；PR #4 的第一版改成直接 `IsoCell.addToProcessItems(item)`，會讓撿起或載入的袋子只登記外袋、袋內物品不再更新（例如設好的鬧鐘），第二意見審查抓到後修正。`ProcessItemsGuardTest` 加一個照 `InventoryContainer` 覆寫的袋子，on 與 nodefer 兩組態合計驗主執行緒、其他執行緒排入後補登記、停用延後直接寫三條路徑，袋內物品都要登記（off 組態只驗 W40 的 null 負對照）。

<a id="2be"></a>
## 2be. 動物補算時數上限（W42，server，預設 on）

**證據（20:06 session，3.3h）**：W32 記到 650 筆補算，174 筆的 zone 時數比動物自身離線時間多 ≥24h；38 隻死亡中
25 隻在補算後 60 秒內，其中 8 隻浣熊同一圈舍 `catchUp=2x/17h`、hunger 1.0 同時死亡，`AnimalMetaPredator=false`。W38 已消除 doMeta 內的重複補算（594/3057 組 → 1/649），剩下的是時數本身算太多。

**根因**：`fromWorker` 與 `DesignationZoneAnimal.doMeta` 都以 `worldAgeHours - zone.hourLastSeen` 當離線時數。`hourLastSeen` 只在整個 zone 離開串流時更新；大圍場部分 chunk 重載、或 zone 在關機時仍串流中，重啟與重載都會拿陳舊值、重補數天。動物自身 `timeSinceLastUpdate` 由 `unloaded()` 寫入，是較準的離線起點，但原版在動物活著時不更新它，一直載入中的動物時鐘停在上次卸載，存檔後帶著陳舊值。

**手術**：
- W32 的三個補算改道（`AnimalAwayProbe`）在委派前讀動物自身離線時數，取 `min(zone 時數, 自身時數)`；自身無紀錄（-1，新生或舊存檔）沿用原版時數；時鐘在未來（先前多補、之後未卸載）補 0；非正時數不動。只會減少、不會增加。
- `AnimalData.update` 內唯一 `hourGrow(false)`（活著的每小時一次）1:1 改道 `liveHourGrow`：先把動物時鐘設為現在再委派。與 W33 同一個 `AnimalData` ClassPatch。
- kill switch `-Dmdc.animalCatchUpCap=0`：回原版時數且不刷新時鐘。`-Dmdc.animalAwayProbe=0` 只關觀測，上限照做。

部署後第一次載入時，仍帶舊版陳舊時鐘的動物上限無效（自身時數也很大）＝原版行為；活過一小時或卸載一次後才有效。

**觀測**：W32 beat 新增 `capped cappedHours clockRefresh cap`，`sumHours` 改名 `sumAppliedHours`（實際補算時數）。逐筆明細只在「zone 時數比自身多 ≥24h」或「補算後死亡」時記，新增 `applied=`。W39 死亡帳本的 `catchUp` 記實際補算時數。

SmokeCheck：原版 `AnimalData` 全 class 零寫入動物時鐘、`update` 內 `hourGrow` 恰 1（存在理由），改道同形。`AnimalAwayProbeTest` 三組態：出貨組態驗陳舊 zone 補 2h 而非 200h、時鐘在未來補 0、無紀錄沿用 500h、活著時刷新時鐘；`nocap` 驗全部回原版時數且不刷新。線上驗收：`capped` 與 `cappedHours` 成長、`mismatch` 明細的 `applied` 接近
`animalHoursAway`、補算後 60 秒內的死亡明顯減少。

**2026-11-10 42.22.2 對版**：`AnimalData.update` 的 `hourGrow` 與動物時鐘寫入者語境不變，照原樣重建；chunk 路徑的入口改變見 2au 的 42.22.2 對版。

<a id="2bf"></a>
## 2bf. 2026-09-27 log 精簡、探針退役與量測補強（server）

20:06 session（3.8h、53,126 行）的 patch log 以 TimedActionProbe 2,863、AnimalRelevancy 2,542、ChunkWriteGuard
1,946、AnimalAwayProbe 824 行為大宗。本輪只改輸出節奏與內容，不改任何刀的行為：

- **心跳改 5 分鐘**：AnimalRelevancyGate、AnimalRequestGate、ChunkWriteGuard（計數閘後加 5 分鐘時間閘，多執行緒用
  CAS）；VehicleIntersectPrefilter、VehicleCouldSeeGate（主執行緒）；AnimalLosGate、AnimalLosScan、W10-C beat（60s → 300s）。
- **W10-C 逐筆明細移除**：`negativeDuration#`、`interrupted#`、`performFalse#`、`otherOwnerSameId#`、`noOwnedMatch#`
  只留 beat 計數；唯一保留 `untrustedAction#`（身分不可信，異常訊號，恆 0）。1,600 筆負時長全是動畫動作、709 次打斷中 653 次是 ISWaitWhileGettingUp，逐筆已無新資訊。
- **W39 `via` 修正**：38 筆全卡在 `IsoPlayer.onKilled<IsoGameCharacter.Kill<…<die`。改為跳過 `OnDeath`／`DoDeath`／`onKilled`／`Kill`／`die`，取前 6 個遊戲幀。
- **退役**：W5-2 `ContainerAddCycleProbe`（9/23–9/26 共 40 個 session wouldCycle／depthCapped 全 0；W5 捕手仍在）、W20(a) `ContainerIdProbe`（同窗每 session 0–3 次 square-null，ContainerID 不再 patch）、WorldSound 週期心跳（同窗零慢呼叫；慢呼叫明細與看門狗的 `describeActive` 保留）。
- **抑噪 #10**：`IsoChunk.removeFromWorld: vehicle wasn't removed from world id=`（20:06 session 3,002 行、678 個
  id、佔 5.7%）。dedicated server 的 `IsoPlayer.players[]` 只有 ServerLOS 執行緒瞬間寫入，`BaseVehicle.removeFromWorld`
  的乘客早退幾乎不成立；原版印完隨即再呼叫一次 `removeFromWorld` 完成移除＝車輛卸載的正常路徑。方法內唯一
  `DebugLog.log(String)` 改道 `LogFilter.log`，`LOG_PREFIX` 以 startsWith 攔。SmokeCheck 釘「印完再移除」與乘客早退只比對 `IsoPlayer.players`。
- **SpriteConfig 18 名**：2026-09-26 25.2h 窗重算，達 ≥4 筆/h 者收（Commercial_* 六名、MetalFloorLvl1、Wood_Crate_Lvl2、Floor_SummerGrass、WoodFloorLvl1、WoodenDarkDoorFrameLvl3、Composter、BrickFloorLvl1、Floor_SummerGrassCorner、ComposterShoddy、DoubleFenceGate、WoodenDarkWindowFrameLvl3、Floor_Concrete）。8/19 窗內不達標的名字量已放大；BrickDoorFrameLvl2（3.3/h）以下仍放行。`LogFilterNoiseTest` 鏡像 37＋5。
- **雞舍同步變化量測**（W26，純觀測）：每次自發 sync 的 payload 與同一雞舍上一次逐位元比較，beat 新增
  `unchanged unchangedBytes`。蛋的 Food age 每秒可變，只有 payload 完全相同才算；數據出來前不做 W36 式變化閘。

<a id="2bg"></a>
## 2bg. 地面物品過期清除時機同步＋物品搬移失敗即時回報（W43／W44，server，預設 on）

**症狀（2026-09-27 01:40 玩家回報）**：畜牧場的糞便「撿不起來」，讀條走滿後空等、東西沒進背包，同一件重試多次都一樣；玩家重登後那些物品就消失。client log 無任何錯誤；伺服器 00:21 session 有 81 行
`ERROR: sendItemsToContainer: can't find world item with id=…`（29 個 id，單一 id 重試 9 次），70 行集中在該玩家待在農場的 01:32–01:43。9/20 以來每 session 0–104 行，不是新問題。

**卡住的機制（W44 的對象）**：地面撿物走 `ItemTransaction`，不是 W10 的 `NetTimedAction`。來源是 WorldObject 且伺服器找不到物品時，`isConsistent` 在 source=null 時仍回 0 ⇒ Accept；到期 `Transaction.update()` 失敗，`TransactionManager.update` 只 `setState(Reject)`、**不送封包**（只有 Done 回送）。client 停在 Accept，等「時長＋10 秒」逾時被移除，空清單上 `isDone` 成立 ⇒ `forceComplete`：讀條走滿、空等、沒拿到。整疊撿時每件各卡一輪。

**幽靈物品從哪來（W43 的對象）**：
- `IsoGridSquare.load:3272-3301` 載入時丟掉過期地面物品，沒有 client 守衛（2n 受精蛋案已證實 client 收 chunk 與讀本機快取都走這段）。伺服器只在自己載入 chunk 時清；chunk 一直載著，過期物品留在記憶體。client 每次載入都清 ⇒ 同一格兩邊
  `objects` 清單長度不同。
- 伺服器移除地面物件時送的 `RemoveItemFromSquare` 只帶物件序號（`RemoveItemFromSquarePacket.set` 取 `getObjectIndex`），client 按序號刪 ⇒ 錯位時刪到別的物件或超出範圍直接略過（非 debug 不留 log），被撿走的那件留在 client 畫面上。
- 正式服 `DayLength=3`（1 小時一天）＋`HoursForWorldItemRemoval=24`＝現實約 1 小時就過期；清單含全部 `Dung_*`、`ChickenFeather`、`TurkeyFeather`、`Egg`，畜牧區最容易觸發。

**W43 手術（無新 bytecode 改動）**：client 取得「伺服器已載入 chunk」資料的唯一出口是 `PlayerDownloadServer.update()`
內的 `SaveLoadedChunk`（W4-1 已改道到 `ChunkRequestPacker.saveLoadedChunk`；另一個呼叫點在 `ServerChunkLoader` 存檔路徑，與 client 無關）。helper 在序列化前呼叫 `WorldItemExpirySync.beforeSend`：以與 `IsoGridSquare.load` 逐項相同的條件（含 `split("_")[0]` 分支不看 dropTime／hours 的原版怪處），把該 chunk 的過期地面物品經原版 `GameServer.RemoveItemFromMap`
移除。已載入該格的其他 client 收到的序號與伺服器一致（relevance 範圍 `range/2+2` chunk 大於 client 視窗）；下載中的 client 那格尚未載入，移除封包直接被丟棄（`delayPacket` 只延後 coop 載入中的格子），拿到的資料本來就沒有這些物品 ⇒ 兩邊清單一致。方向與受精蛋案相反：伺服器採用 client 本來就會套用的結果，玩家可見的清除規則不變。
- 時鐘邊界：client 載入晚於伺服器序列化，途中到期的物品會被 client 多刪，故提前
  `-Dmdc.worldItemExpiry.marginHours`（預設 1 遊戲小時≈現實 2.5 分鐘，clamp 0..24）。
- 成本：原版每移除一件做一次 `RecalcAllWithNeighbours`；每件只付一次，沒有過期物品的 chunk 只多一次 64×層數掃描。
- 只吞 `RuntimeException`（計 anomalies，序列化照常＝原版）。kill switch `-Dmdc.worldItemExpiry=0|off`。
- beat（5 分鐘，僅在有 chunk 下載時）：`chunks removed removedSinceLast maxPerChunk anomalies`。

**W44 手術**：`TransactionManager.update()` 內三個 `Transaction.setState` 1:1 改道 `MdcTransactionReject.setState`（`zombie.core` 套件以讀 protected `entries`／`playerId`）。先照原樣設狀態；只有 Reject 且為 `ItemTransactionPacket`
時，比照 Done 分支以同一物件送給該玩家連線（Reject 的 write 只帶 id＋state），client `isRejected` ⇒ `forceStop`。任一 entry 來源為 `Floor` 時不送：原版「地面→地面」先搬完才以距離 >1.1 回 false（`Transaction.updateItem:302-341`），物品其實已移動，維持原版不打斷後續排隊。已知取捨：多件交易前面幾件已搬、後面失敗時，改為立刻中斷剩餘排隊（原版是空等後繼續）。kill switch `-Dmdc.transactionReject=0|off`。beat 只在有 Reject 時：`rejects sent skippedFloor
skippedNoConn anomalies`。

**殘留（原版，本刀不處理）**：chunk 傳輸途中對同格的新增／移除封包會因 client 那格尚未載入而被丟；伺服器未載入的
chunk 由 client 讀檔、伺服器稍後自行載入時多清的部分不通知 client。兩者都會產生幽靈，頻率預期遠低於主因；要即時清掉需要 client Lua 按 id 移除（原版沒有按 id 刪地面物品的封包）。

**驗證**：SmokeCheck 釘 `IsoGridSquare.load` 丟棄條件的呼叫／欄位讀取數（TIS 改條件即紅，避免再錯位）、`RemoveItemFromSquarePacket.set` 取 `getObjectIndex`（存在理由）、`TransactionManager.update` 內 setState=3 且
`PacketType.send` 恰 1（TIS 補 Reject 回送即紅＝撤 W44）、改道同形。`WorldItemExpirySyncTest` 驗丟棄條件與原版逐項等價（含兩個原版怪處）與旋鈕解析。沒有本機可執行的 dedicated server 端到端情境；線上驗收＝`can't find world item`
每 session 行數大幅下降、`WorldItemExpiry removed` 成長且 `anomalies=0`、`TransactionReject sent` 對應剩餘的撿物失敗。

### 2026-11-10 42.22.2 對版

W43：`IsoGridSquare.load` 的丟棄條件計數與 `RemoveItemFromSquarePacket.set` 以序號定位都與 42.21 相同（SmokeCheck 綠），`WorldItemExpirySyncTest` 通過，原樣保留。

W44：`TransactionManager.update()` 只有 `Transaction.playerId`（`PlayerID`）改成 `player`（`ConnectionPlayer`）；三個 `setState` 與 Done 分支的回送序列（`getConnectionFromPlayer`→`isFullyConnected`→`startPacket`→`doPacket`→`ItemTransactionPacket.write`→`send`）逐指令相同，命中 3/3，保留，helper 改讀 `packet.player.getPlayer()`。原版 Reject 分支仍不送封包（SmokeCheck 的 W44 存在理由照綠）。42.22 新增的 `removeItemTransaction(B,UdpConnection)`、`cancelAllRelevantToUser(S)` 是別的方法，不影響本刀掛點。

<a id="2bh"></a>
## 2bh. 物品處理清單身分索引（W45，server，預設 on；W30 同批退役）

**症狀（2026-09-27 晚峰）**：三張新地圖首次生成＋40–51 人時主迴圈 FPS 1–2。低 FPS thread dump 約 10% 主執行緒樣本停在 `ArrayList.indexOfRange ← ArrayList.contains ← IsoCell.addToProcessItems(:2766) ←
ItemContainer.addItemsToProcessItems ← IsoObject.addToWorld ← IsoChunk.doLoadGridsquare ←
ServerMap$ServerCell.RecalcAll2／Load2`。W40 beat（19:45 session 約 79 分鐘）：`size=29892 addCalls=196495
addAllItems=7374174 scanUsAvg=37.4 estScanMs=283114`＝主執行緒約 6%（外推上限：每次登記都當 miss 全掃）；19:05 session size 15k–27k、scanUsAvg≈29、約 5.6%。

**原版缺陷**：
- `addToProcessItems` 兩個多載加入前先 `processItems.contains`（ArrayList 線性）。chunk 載入時
  `IsoObject.addToWorld → ItemContainer.addItemsToProcessItems` 對容器每件物品各掃一次整份清單；地面食物因
  `Food.shouldUpdateInWorld` 每 5 秒經 `IsoWorldInventoryObject.update` 重新登記一次。`Food.updateAge` 另有一處
  `getProcessItems().contains(this)`。
- 清單為什麼大：`DaysForRottenFoodRemoval ≠ -1`（本服 44）時 `Food.finishupdate()` 對會腐壞的食物回 false（`Food.java:1335-1337`），它們常駐清單；本服 1.5–3 萬件。
- `ProcessRemoveItems` 每幀兩次 `processItems.removeAll(processItemsRemove)`，不先檢查空集合，每次掃完整份清單。
- 對照：同 class 的 `processIsoObject` 已有伴生 `processIsoObjectSet`（`IsoCell.java:139-143`；`ProcessIsoObject`
  先 `isEmpty` 才 removeAll 並同步 Set，`:2193-2198`），`processItems` 沒有。

**手術**：IsoCell 建構子唯一 `PUTFIELD processItems` 之前插 `INVOKESTATIC ProcessItemsIndex.wrap(ArrayList)ArrayList`（Patcher 新詞彙 FieldPutWrap：堆疊 1→1、真指令 +1、`ClassWriter(0)` 保留原 frames；併入既有 isoCell ClassPatch），把新建的空 ArrayList 換成子類 `zombie.mdc.ProcessItemsIndex`。IsoCell 其他方法、欄位型別與 getter 都不動，所有呼叫端（含 Lua 經 getter 拿到的清單）自動受益。
- 清單本身仍是順序與內容的權威；另以 IdentityHashMap 記每個元素的出現次數，`contains` 查表。identity 等價的依據：InventoryItem 全繼承鏈沒有覆寫 equals／hashCode（SmokeCheck 全 jar 釘住）。IdentityHashMap 不呼叫元素的任何方法，移除不留墓碑（2g Trove 墓碑教訓）。
- 空集合 `removeAll(HashSet)` 直接回 false：原版逐一掃完後同樣回 false，`HashSet.contains` 不拋例外，內容與
  modCount 不變。其他集合（例如 `Set.of()` 遇 null 元素會拋 NPE）照原版做。
- 單件修改增量同步：add×2、addAll×2（先快照，自身 addAll 安全；無效 index 先交原版報錯）、remove(int)、remove(Object)（與原版同一個 `indexOf` 比對迴圈找位置再經 remove(int)）、set、clear；iterator／listIterator 的
  remove／set／add 都經過這些方法。未覆寫路徑的結構修改由 modCount 比對察覺，下次查詢前整份重建。
- 原版熱路徑 `removeAll(HashSet<InventoryItem>)` 增量扣除（`HashSet.contains` 以清單元素的 equals 比對，物品是
  identity），並核對實際移除數＝索引扣除數，對不上就整份重建（例如 equals 相等但非同一物件的元素）。
- **批次區段**：replaceAll／sort／removeIf／retainAll，以及參數不是 exact `HashSet` 的 removeAll（含本清單或其 view
  的別名、比較子語意的 TreeSet）照原版執行；區段內本清單的 `contains` 走原版線性（回呼看到的是正在修改的陣列），結束後不論成功或例外都整份重建。原因：replaceAll 中途拋例外時已替換的前段不動 modCount；comparator 中途拋例外時
  TimSort 會留下重複／遺失的元素；`removeAll(本清單)` 做完後參數本身已被清空，無從推算移除了哪些鍵。
- `subList` 一旦發出，該清單永久改回線性（view 的 set 直接寫陣列、不動 modCount，無從察覺），並在擁有者下次操作時清空索引，不再持有已移出清單的物品；全域停用時同樣釋放。`clone` 回傳內容相同的原版 ArrayList（淺拷貝會共用索引）。
- 建構改用 `super()`＋`addAll`：空清單與原版 `new ArrayList<>()` 同樣是預設空容量（ensureCapacity／擴容行為一致）。
- 只有建立清單的執行緒使用索引。伺服器由 `GameServer.main → IsoWorld.init` 在主執行緒建構 IsoCell，主迴圈也在同一執行緒。其他執行緒照原版寫並標 dirty，查詢走原版線性；W41 已把背景執行緒的登記改道主執行緒，線上
  `offThreadWrites=0`。並行修改的安全性與原版 ArrayList 相同（原版本來就沒有同步）。
- 抽驗：每 4096 次查詢抽一次原版線性比對；不一致即記錄並重建，on 模式累計 3 次全域停用，所有清單退回原版。這是最後防線，不是正確性保證——只察覺剛好抽中的查詢，正確性靠上面的同步規則。
- 三態 `-Dmdc.processItemsIndex`：1|on 預設、2|observe（照常維護索引，但一律回傳原版線性結果並逐次比對）、0|off（`wrap` 原樣回傳，完全原版）；未知值落回 on，需重啟。observe 仍走空集合 removeAll 捷徑（結果與原版相同）。
- beat（每 5 分鐘，由每幀的 removeAll 帶動）：`mode size keys lookups hits audits divergences rebuilds rebuildItems
  emptyRemoveAll offOwner views anomalies disabled`；首次生效另印一行 `owner=`（應為主執行緒名）。

**成本與效果**：本機 microbenchmark，常駐 3 萬件，登記 10 萬件，並以每 1000 件一次的批次 removeAll 維持大小。正式服的 `ArrayList.indexOfRange` 由整個 JVM 共用，equals 呼叫點是 megamorphic，所以基準測試先以 String／Integer／自訂 equals 類別把該呼叫點弄成 megamorphic：

| 情境 | 原版每件登記 | W45 每件登記 | 空 removeAll（原版 → W45） |
|---|---|---|---|
| megamorphic（貼近正式服） | 43.0 µs | 0.30 µs | 12.4 µs → 18 ns |
| 只見過 Object（JIT 內聯成 ==） | 6.0 µs | 0.25 µs | 9.2 µs → 16 ns |

W45 的數字已含攤提的批次移除。正式服 W40 實測 29–37 µs，與 megamorphic 情境同級。依 19:45 session 外推，主執行緒約省 6%（上限估計），chunk 大量載入時佔比更高。這不是 FPS 1–2 的唯一解：新地圖首次生成與 MOD 的
`LoadGridsquare` Lua 另案處理。3 萬鍵的 IdentityHashMap 約 1 MB。

**W40 心跳語意變化**：W40 的 `scanUsAvg`／`estScanMs` 以 `getProcessItems().contains(SENTINEL)` 抽樣。W45 上線後這個呼叫走索引，只有每 4096 次一次的抽驗會線性掃描，應從約 30 µs 降到 1 µs 以下，可直接當驗收訊號。`estScanMs` 從此只代表索引查表成本。（42.21.0 起兩個欄位已移除、不再輸出，見 §2bc 對版段。）

**驗證**：
- SmokeCheck（上游前提，TIS 修好即紅＝撤刀訊號）：`processItems` 是 private final ArrayList 且無伴生索引欄位；兩個 `addToProcessItems` 各恰 1 個 `ArrayList.contains`；`ProcessRemoveItems` 有 0 個 `isEmpty`、2 個 `removeAll`；全 jar `PUTFIELD processItems` 恰 1、GETFIELD 全在 IsoCell；InventoryItem 全繼承鏈無 equals／hashCode 覆寫。手術形狀：建構子 `new ArrayList → wrap → putfield` 全序、真指令恰 +1、其餘逐字不變，且 NEW 到 PUTFIELD 之間不得有合流點（frame 或跳轉目標 label）——否則另一條路徑可能把既有清單送進欄位，wrap 會切斷別名。守門另帶一個負對照：在記憶體建出「一條路徑 new、一條路徑讀共用清單、PUTFIELD 前合流」的方法，必須被拒絕。
- `ProcessItemsIndexTest` 四組態（on／observe／off／`-XX:hashCode=2` 全部 identity hash 碰撞），`-Xverify:all`：真 IsoCell 建構子掛點；真 IsoCell（dist 手術後，含 W40／W41）與原版清單跑同一組操作的差分；20 萬步隨機操作差分，逐步比對內容、contains 與每個操作的回傳值；批次與別名情境逐一與原版 ArrayList 比對例外、內容、contains
  與「查詢後索引＝內容 multiset」（replaceAll／removeIf 中途例外與回呼讀本清單、sort 在最後合併中途拋例外、removeAll／retainAll 以本清單或唯讀 view 為參數、比較子 TreeSet、equals 相等非同一物件、Set.of() 遇 null、無效 index、空清單 ensureCapacity）；subList 與全域停用後釋放索引；跨執行緒、clone；人為弄壞索引後抽驗察覺、重建、累計 3 次停用（observe 恆回原版結果）。7 個手工 mutant（removeAll 不更新索引、remove(int) 不遞減、subList 不停用、set 不同步、observe 回索引結果、空 removeAll 回 true、自身 addAll 不快照）全數被抓。
- 獨立審查（critic）：無 blocking；四項 SHOULD-FIX（批次操作例外與回呼、removeAll 別名、永久線性未釋放索引、守門未擋合流點）與四項 NIT 均已修正並補上對應案例，修正前的 helper 跑新測試會失敗。
- 線上驗收：首次生效行 `owner=` 為主執行緒；beat `divergences=0 anomalies=0 disabled=false views=0`；W40 `scanUsAvg` 從約 30 µs 降到 1 µs 以下（42.21.0 起此欄位已移除）；低 FPS dump 不再出現 `ArrayList.indexOfRange ← IsoCell.addToProcessItems`。

**官方回報**：`docs/report/2026-09-27-processitems-linear-contains-tis.md`（草稿，未送出）。

### 2026-11-10 42.22.2 對版

`IsoCell.<init>(II)` 逐指令未變，SmokeCheck W45 守門（唯一 PUTFIELD、NEW 與 PUTFIELD 間無合流點、`InventoryItem` 家族無 `equals`／`hashCode`）綠；`ProcessItemsIndexTest` 四組態通過。原樣保留。

<a id="2bi"></a>
## 2bi. VehicleCollide 歸還後強制重送授權（W46，server，預設 on）

**症狀（2026-09-27 晚上）**：`Packets limit has exceeded for VehicleCollide` 兩小時約 18 萬行，佔 console 86%，`server-console.txt`（20 MB 上限）約 80 分鐘寫滿清空一次。8 月以來只有 9/26 15:22 那個 session（ProcessItems 凍結
5–16 秒）出現過 1,974 行。

**抓包（入站 15 秒與 30 秒兩次，另對一個 client 雙向 20 秒）**：
- 送包的 client 每次 3–4 個、會換人換車（22:09 與 22:16 兩批完全不同），每人每秒 46–237 包。30 秒內 7,167 包全是 `collide=0`（歸還）、零個申請；同一台車每秒的包數約等於 client 幀率。
- 對照 8/24 舊抓包：正常一次碰撞是 6 個申請、29 個歸還，之後就停。
- 雙向抓包：伺服器對那幾台車的位置與 client 一致（車輛 ID 沒錯位），也持續送更新，但只帶乘客旗標（16384），從未帶授權（8192）。
- 警告以 100 ms 為單位成批出現（最多 1,730 行），緊跟在主迴圈卡頓之後。`isLimitExceeded` 依伺服器處理封包的時刻計數（`MaxPacketsPerSecond=1000`），卡頓後積壓的包同一瞬間處理才超過門檻；平時每個 client 只有幾十到兩百多包/秒，不會觸發警告。警告量＝卡住的車數 × 卡頓長度，迴圈平時可能就存在。

**原版缺陷（42.20.4）**：
1. client 撞到伺服器管的車時，`BaseVehicle.authorizationClientCollide` 先在本機自設 `LocalCollide`（不等伺服器），同時送 `VehicleCollide(true)`（`WorldSimulation.java:238-243`）。
2. client 持有 `LocalCollide` 的車 1 秒沒動，就每幀送 `VehicleCollide(false)`，並把計時歸零，所以下一幀又送，直到伺服器傳來新授權才停（`WorldSimulation.java:184-197`）。
3. 伺服器授權同步只送「與上次送給該連線不同」的差異：`ServerVehicleState.shouldSend` 以連線快取的
   `netPlayerAuthorization／netPlayerId` 比對，相同就不帶 8192。
4. 申請與歸還若在伺服器同一幀處理（卡頓 ≥1 秒、網路把兩包湊在一起），或申請被其他卡住的 client 每幀送來的歸還立刻蓋回 `Server`，伺服器的淨變化為零，永遠不會送授權更新。client 卡在 `LocalCollide`，每幀送歸還，直到那台車離開它的載入範圍或重登。觸發原因是推測，修法不依賴它。
5. `VehicleRequest` 只能要求乘客／完整同步，不會重送授權，原版沒有其他自癒路徑。

卡住的 client 也把那幾台車當成自己負責的物理：忽略伺服器送來的位置、自行模擬，送出的 `VehiclePhysics` 被伺服器以無授權忽略。玩家撞動那幾台車時可能只在自己畫面上移動（推論，未實際觀察）。

**手術**：`VehicleCollidePacket.processServer` 頭部 headCall，slots＝{0, 2}（封包、連線），真指令 +3，新 ClassPatch。helper `zombie.network.packets.vehicle.MdcVehicleCollideResync`（同 package 以讀 protected 欄位
`isCollide`／`vehicleId`）：
- 只處理歸還包（`isCollide=false`）。從 `connection.vehicleStates` 取這台車既有的快取，把 `netPlayerId` 設成
  `Short.MIN_VALUE`（原版只會是 -1 或 onlineID）。下一輪 `sendVehicles` 的 `shouldSend` 必帶 8192，送出伺服器當下的真正授權，client 的 `netPlayerFromServerUpdate` 收到後改掉 `LocalCollide`，停止送歸還。
- 不論伺服器是否因他人駕駛（`Local`）而忽略這次歸還都重送：client 收到 `Local(他人)` 會改成 `Remote`。
- 正常歸還本來就有差異、本來就會送，不多送；送出後 `setAuthorization` 把快取寫回，不會持續重送。
- 連線沒有這台車的快取時不新建（`getVehicleState` 新建會觸發額外同步）。
- 申請包、封包格式都不動，`authorizationServerCollide` 本身不改。同一個 `processServer` 另有 W99 的一個同形改道：唯一的 `authorizationServerCollide` 呼叫改道到 `MdcUnseatedVehicleWatch`（[2dg](#2dg)），這個方法的 `expectedHits` 是 2（headCall 1＋改道 1）。純伺服器端，玩家不需安裝任何東西。
- `-Dmdc.vehicleCollideResync=0|off` 回原版，其他值（含未設）啟用，需重啟。RuntimeException 只計數，不擋原版處理。
- beat（每 5 分鐘，由歸還包帶動）：`releases invalidated noState noVehicle anomalies`，首次生效另印一行。

**驗證**：
- SmokeCheck（上游前提，TIS 修好即紅＝撤刀訊號）：`shouldSend` 以連線快取的 `netPlayerId` 比對才帶 `SIPUSH 8192`；原版 `processServer` 恰 1 個 `authorizationServerCollide`、不碰 `ServerVehicleState`／`vehicleStates`；`authorizationClientCollide` 本機自設 `LocalCollide`。手術形狀：頭部 `aload_0／aload_2／invokestatic` 全序、真指令恰 +3。helper 只有 1 處 `PUTFIELD netPlayerId`、零 `getVehicleState`。
- `MdcVehicleCollideResyncTest`（on／off，`-Xverify:all`）：走 dist 手術後的真 `processServer`，以真 `shouldSend`
  判定。伺服器已是 `Server` 時的歸還：on 下一輪帶授權、off 不送；送出一次後不再重送；伺服器忽略歸還（`Local(5)`）時 on 把 `Local(5)` 送回；申請包不動快取；連線沒有快取時不新建。
- 線上驗收：用 `temp/vc_trace.py`（gitignore）重抓入站 30 秒，只送 `collide=0` 的迴圈應消失（每台車最多數十包）；卡頓後的 `VehicleCollide` 警告尖峰應大幅下降；beat `invalidated` 成長、`anomalies=0`。

**2026-11-10 42.22.2 對版**：保留。`processServer` 的玩家欄位從 `PlayerID playerId` 改成 `OnlinePlayer player`（`getId()`），其餘指令相同；頭部掛點（slots 0,2）與 helper 只讀 `vehicleId`、`isCollide` 與連線的 `vehicleStates`，不讀玩家欄位，`ServerVehicleState` 只差 debug 資訊。`MdcVehicleCollideResyncTest` on／off 通過。

<a id="2bj"></a>
## 2bj. 動物視線空間預篩（W47，server，預設 on）

**數據（2026-09-28 01:0x，約 50 人、約 6 FPS）**：W18 心跳每幀約 254 次實際視線檢查、每次 64 µs，合計約 16 ms／幀（主迴圈約 9%）；W18-2 心跳 `objAvg=4339`＝每次檢查都走完整份 `objectList`，只為找出門檻（約 12 格）內的殭屍與玩家。同一天把 `-Dmdc.animalLosN` 由 3 改為 5（兩份 JVM json 同步，備份 `*.bak-20260928T011256-pre-los5`），視線頻率再降 40%；W47 處理剩下每次檢查的成本。

**手術**：W18-2 `AnimalLosScan.updateLOS` 的 on 路徑在前置取值成功後、清 `spottedList` 前多一次
`AnimalLosIndex.tryHandle`；回 true 即本次已處理完，false 照原完整掃描（此時未改任何遊戲狀態）。另在既有 W45 的 IsoCell
建構子手術多一個 FieldPutWrap：`objectList` 的 `new HashSet()` 寫入前換成 `AnimalLosIndex.ObjectSet`（HashSet 子類，預設容量與迭代順序同原版，只覆寫 `add`／`addAll` 記成功加入次數，迭代成本不變）。`Patcher.MethodOps.fieldPutWrap` 改為清單以容納同方法兩個包裝。
- 快照：`objectList` 依迭代順序只留目標（殭屍、非動物玩家），殭屍依快照位置分入 16 格網格，並記下每隻動物前面有幾個目標。幀號（`MovingObjectUpdateScheduler.getFrameCounter`）、清單身分、加入次數或大小改變即重建；清單不是 `ObjectSet` 不走快速路徑；遇到 null 元素不建，交給完整掃描照原樣拋出。
- 每隻動物只取「門檻＋`MARGIN`（16 格）範圍內的殭屍＋全部玩家」為候選，依迭代順序逐一走與 W18-2 迴圈逐句相同的單一目標處理；處理到自己的位置才把自己加入 `spottedList`。候選範圍超過 1,024 格網格（門檻約 250 格以上）直接回完整掃描。
- 只在呼叫開始時 `lastAlerted == 0` 才走快速路徑；候選的 `spotted()` 讓 `lastAlerted ≠ 0` 或改了門檻時，從該目標之後改走完整順序。
- 最後一個有效候選之後若還有任何有效目標，補一次 spotted 前綴（`spottedChr = null`）。

**等價依據**（對照 W18-2 完整掃描，W18-2 本身與原版＋W3-3 逐位元相同）：
1. 遠距目標唯一效果是 spotted 前綴（`spottedChr = null`、`lastAlerted` 衰減）。`lastAlerted == 0` 時衰減恆無效果；原版 `spotted()` 開頭同樣先清 `spottedChr`，所以候選之前的遠距前綴會被候選自己的前綴覆蓋，可以省略；只剩「最後一個有效候選之後還有沒有有效目標」決定最後的 `spottedChr`。
2. 候選依迭代順序處理，`spotted()` 呼叫的順序、對象與距離位元都與完整掃描相同；門檻逐 pair 即時讀取。
3. 原版有十多處經 `getObjectList()` 直接增刪（玩家、動物、虛擬殭屍、網路殭屍等），更新期間成員並非不變；HashSet 擴容也會改變其餘元素的迭代順序。快照綁定（加入次數, 大小）：只有加入會增加大小或觸發擴容，任何移除都讓大小變小，同大小換成員必然經過加入；移除不改其餘元素的相對順序。所以兩者都沒變時，快照的成員與順序恆等於當下的迭代結果。
4. 動物的 `spottedList` 只放自己；原版 `BaseAnimalBehavior` 全類不讀寫它。依快照中自己的位置加入，`spotted()` 中途拋出例外時留下的 `spottedList` 也與完整掃描相同。
5. `spotted()` 可經 XP 與 Lua `AddXP` 回呼執行任意程式碼，可能在呼叫中途增刪 `objectList`。完整掃描的 HashSet iterator 在目前元素不是最後一個時，下一次取元素即拋 `ConcurrentModificationException`；是最後一個則迴圈自然結束。W47 在每次委派後比對（加入次數, 大小），依快照中目前目標是否為整份清單最後一個元素，照樣拋出（`modifiedExits`）或結束，不處理已失效的後續目標。
6. 同一回呼也可能同步觸發另一隻動物的視線檢查。快照與候選暫存是靜態共用的，巢狀呼叫一律走完整掃描（`nested`），外層以 `finally` 釋放保護，正常返回與例外皆同。

**唯一假設與監看**：快照之後到檢查當下，殭屍移動不超過 16 格（玩家不受限，一律逐一檢查）。兩道監看：快速路徑最後的掃描遇到落在門檻內的非候選殭屍即判違反（`lateFixes`，同時照原版補處理）；on 模式每 64 次改跑完整掃描並逐一確認門檻內的殭屍都在候選中（`auditMisses`；observe 每次都比對）。任一違反即本次啟動永久停用快速路徑、全部回到 W18-2 完整掃描，並記一行座標。

**開關**：`-Dmdc.animalLosIndex` `1|on`（預設）、`2|observe`（只比對不改行為）、`0|off`；需重啟。只在 `AnimalLosScan` 為 on 時生效。心跳每 5 分鐘：`calls fast exactAlerted exactDomain exactSnapshot audits auditMisses tailSwitches lateFixes candAvg targetAvg
rebuilds rebuildUsAvg disabled modifiedExits nested anomalies`。

**驗證**：
- SmokeCheck：原版前提三條（`spotted()` 開頭先清 `spottedChr`、`BaseAnimalBehavior` 全類不碰 `spottedList`、`addMovingObject` 以 `isSafeToAdd` 延後加入）；IsoCell 建構子兩個 FieldPutWrap 各自緊接在 `new ArrayList()`／`new HashSet()` 之後、移除後逐字同原版、全 jar `objectList` PUTFIELD 恰 1；helper 的快照／候選／比對都在清 `spottedList` 之前、單一目標處理與 W18-2
  迴圈同一組委派（prefilter 2、門檻 1、DistanceTo 1、multiplier 1）、零 Rand；`AnimalLosScan` 恰 1 次 `tryHandle` 且在完整掃描清空之前。
- `AnimalLosIndexTest`（`-Xverify:all`，W18-2 on，清單經 `wrapObjectList` 建成與正式服相同的 HashSet）：4,000 個隨機世界（殭屍、隱形／幽靈玩家、抓取用殭屍、其他動物、車輛、物理物件、z 差、無方格、自己不在清單、`spotted()` 中途拋例外、`spotted()` 中途移除後續元素／加入殭屍／移除自己）逐次比對原版 `IsoAnimal.updateLOS` 與 W47 的 spotted 呼叫序列、`spottedChr`、`lastAlerted` 位元、`spottedList`、門檻與例外，全部一致；另測同一幀內同大小換成員、只移除、擴容後成員還原（順序改變）、經 iterator 移除、超大門檻改走完整掃描、被委派目標正好是最後一個元素時中途改動清單（原版不拋）、`spotted()` 內巢狀觸發另一隻動物的視線檢查（含內層拋例外後再次呼叫）；observe、off 同樣一致；位移違反兩種情境都停用且結果仍一致。11 個手工 mutant（不補最後前綴、警戒不改走完整順序、候選不排序、自己一律加入、門檻變大不改走完整順序、快照不看加入次數、快照不看大小、拿掉網格上限、不模擬 CME、最後元素也拋 CME、拿掉重入保護）全數被抓。
- 審查（critic，唯讀，三輪）：第一輪抓到以清單大小判斷快照有效（同幀同大小換成員、擴容換序會不同）、例外出口的 `spottedList`
  差異、超大門檻逐格掃描的效能退化；第二輪抓到 `spotted()` 中途改動清單時完整掃描會拋 CME 而 W47 繼續處理；第三輪抓到巢狀視線檢查覆寫外層候選暫存。五項皆已修正並補測。
- 一次性基準（4,260 個物件、2,500 殭屍分布 1,200 格見方、760 隻動物分 10 群、每幀 150 次檢查、每幀重建快照）：每幀 4,780 µs → 約 230–260 µs；每次候選約 10 個（全部目標 2,540）。`ObjectSet` 完整迭代 4,300 個元素與原版 HashSet 相差約 2.5%（雜訊內）。
- 線上驗收：首次生效行；beat `auditMisses=0 lateFixes=0 disabled=false anomalies=0`、`fast` 佔 `calls` 大宗；W18 `losAvgUs` 從約 64 µs 降到個位數。

<a id="2bk"></a>
## 2bk. 動物聽覺量測（W48）與空間索引（W48-2，server，預設開）

**原版**：伺服器每隻動物每個 tick 在 `IsoAnimal.updateInternal → respondToSound` 呼叫一次 `WorldSoundManager.getSoundAnimal`。client 只看動物所在 chunk 的聲音清單（`chunk.soundList`），伺服器（`GameServer.server`）卻整份掃過全域 `soundList`，挑出會影響動物（`stresshumans || stressAnimals`）且在範圍內最大聲的一個，成本是「動物數 × 全世界聲音數」。9/25 晚峰 JFR 把約 4.7% 記在下一行的 `getSoundAttractAnimal`（沒開 `DebugNonSafepoints`，歸屬不精確），W47 與
`animalLosN` 都不經這條路徑。改寫前先量清楚成本與清單組成。

**手術**：併入既有 IsoAnimal ClassPatch 的 `respondToSound`（已有聲音壓力常數手術）：方法內唯一的
`invokevirtual getSoundAnimal` 1:1 改道 `AnimalSoundProbe.getSoundAnimal`（receiver 前置），委派原版一次並計時，回傳原版結果；原版例外原樣上拋、不計入。每 64 次抽樣一次，照原版條件與距離算式重掃清單，數出會影響動物的聲音數（`eligible`）與其中在範圍內的數量（`inRange`）。另記同一幀內前後兩隻動物之間清單變動的次數（`changesPerFrame`），評估「每幀建一次精簡清單」能否重用。

**心跳**（首次生效一行，之後每 5 分鐘）：`calls frames callsPerFrame=平均/最大 nsAvg usMax frameUsAvg frameUsMax
list=平均/最大 samples eligible=平均/最大 inRange=平均/最大 hits changesPerFrame windowPct anomalies`。`windowPct` 是兩次心跳之間此呼叫佔真實時間的百分比，`frameUsAvg` 是每幀合計耗時。

**判讀**：`windowPct` 或 `frameUsAvg` 佔幀長明顯（>2%）才值得做加速版。`eligible` 遠小於 `list` 時，每幀建一份只含會影響動物的精簡清單即可；`eligible` 也大但 `inRange` 很小時，需要依位置分區。`changesPerFrame` 高代表清單在動物之間常被追加，快照要能察覺追加（清單只在 `update()` 移除、其他時候只從尾端追加）。加速版必須維持原版的清單順序與「嚴格大於才換」的取捨，並處理 W47 審查抓到的兩類問題：掃描途中清單被改動、同一次呼叫中又觸發另一次檢查。

**開關**：`-Dmdc.animalSoundProbe=0|off` 直接委派，不計時也不計數；需重啟。

**9/28 06:1x 實測**（06:00 重啟後、清晨非尖峰）：`windowPct` 2.66–4.80%、`frameUsAvg` 3.2–4.1 ms（最大 15 ms）、每幀約 452–525 次（最大 709）、`list` 約 4,000–4,300（最大 4,761）、`eligible` 約 98%、`inRange` 平均 12–14（最大 278）、`hits` 約 51%、`changesPerFrame` 約 50–54、`anomalies=0`。會影響動物的聲音幾乎是全部，精簡清單沒用；在範圍內的極少，故 W48-2 依位置分區。

### W48-2 空間索引

**做法**（`AnimalSoundIndex`，由 `AnimalSoundProbe` 呼叫，量測照舊包住它）：只找可能在範圍內的聲音，逐一照原版算式（同一個 `IsoUtils.DistanceToSquared(float×6)`、z×3、半徑×野生 3 倍、`!(distSq > r²)`、`volume × (1 − distSq/r²)`）取最大者；音量相同取清單中較前者——原版依序掃描「嚴格大於才換」，結果就是最大值中索引最小者，所以不必照清單順序走。聲音依「半徑×3＋2」分三類：≤64 放 64 格網格、≤512 放 512 格網格（各查動物所在格與周圍 8 格），更大的（環境音 600／5000、警報、直升機）每次都查。不在周圍格內的聲音，水平距離已大於「半徑×3＋2」，原版的浮點距離不可能落在範圍內。不影響動物、音量 ≤ 0、半徑 0 的聲音原版永遠選不到（半徑 0 時 `delta` 為 NaN），不入索引。

**清單變動**：`WorldSoundManager` 建構子唯一的 `PUTFIELD soundList` 前插 `wrapSoundList`（FieldPutWrap），把新 ArrayList 換成同實作的子類 `SoundList`，多記追加與 `set` 次數；其餘結構變動看 ArrayList 自己的 `modCount`。每次查詢前比對：只有尾端追加（`addSound`，每幀約 50 次）就把新元素補進索引，其他任何變動（`update()` 移除到期聲音——每幀都會發生、`KillCell` 清空、插入、`set`、`removeIf`）整份重建。`replaceAll`、`sort`、`removeAll`、`retainAll` 會在回呼途中直接改寫內部陣列、最後才遞增 `modCount`（回呼拋出時根本不遞增），`subList`／`reversed` 視圖的寫入也繞過計數，所以一被呼叫就把清單標成不可信、從此改走原版（全 jar 讀 `soundList` 的地方只用 `size/get/add/remove(int)/clear/iterator`，原版從不呼叫它們）。先讀好動物座標，再在清單鎖內（與 `addSound` 的 `synchronized(soundList)` 同一把）完成索引維護、查詢與抽樣比對，其他執行緒的追加不會插在索引與原版比對之間（critic 審查抓到：否則合法的並行追加會被當成不一致而永久停用）。

**改走原版的情況**：非伺服器、清單不是 `SoundList` 或已不可信、清單含 null（原版會拋 NPE，照原樣）、動物座標非有限值或絕對值 ≥ 1e7。

**監看**：聲音在清單中時，座標、半徑、音量、旗標不會被原地改寫。SmokeCheck 守門的部分：全 jar 對這些欄位的寫入全部在
`WorldSound.init` 多載內；唯一例外是 `BodyDamage.TriggerSneezeCough` 在 `addSound` 後把 `stressAnimals` 設 `false`（索引每次即時重查旗標，關掉只會少一個候選，與原版一致）；`getNew` 呼叫 2 處、`release` 呼叫 3 處。42.20.4 人工查核、未由結構檢查保障的前提：`init` 只作用在剛從物件池取出的物件、`update()` 先移出清單再回收、`KillCell` 回收後立刻清空——升版時上述呼叫數一變就要重新核對。另每 256 次查詢比對一次原版結果，不一致即本次啟動永久停用、記錄前 10 筆明細。

**開關**：`-Dmdc.animalSoundIndex`：`1|on`（預設）、`2|observe`（每次都比對，回傳原版）、`0|off`（不包清單、全走原版）；需重啟。索引開啟時 W48 的抽樣改為每 1024 次一次（抽樣本身要整份重掃）。

**心跳** `[AnimalSoundIndex]`（首次生效一行，之後每 5 分鐘）：`calls fast candAvg rebuilds rebuildUsAvg tailAppends entries far
fallback[notServer untrusted null coords] audits auditMisses observeMismatches disabled anomalies`。

**驗證**：
- SmokeCheck：原版前提（`getSoundAnimal` 讀 `GameServer.server` 一次、全域 `soundList` 一次；全 jar 呼叫點恰 1 個且在
  `respondToSound`）；改道後原呼叫歸零、改道恰 1、真指令數不變；probe 只經索引查詢一次、不直接呼叫原版、零 Rand。W48-2：原版 `getSoundAnimal` 的指令文字 SHA-256 與核對時相同（TIS 改任何一處都紅，須重新核對等價）；全 jar
  `PUTFIELD soundList` 恰 1、原版前為 `new ArrayList`、手術後緊接 wrap、移除 wrap 後逐字等於原版、真指令 +1；helper 的逐聲音算式呼叫同一個 `DistanceToSquared(FFFFFF)F`、只接 `RuntimeException`、零 Rand；聲音欄位寫入逐方法全在
  `init` 多載內、`getNew`／`release` 呼叫數（見「監看」）。
- `AnimalSoundProbeTest`（`-Xverify:all`）：400 幀隨機聲音清單（含半徑 0、三種旗標、z 差、無方格動物、幀內追加），每次呼叫回傳值與原版為同一物件；calls／hits／frames／每幀上限／幀內變動／抽樣次數與 eligible／inRange 合計對得上獨立重算；清單含 null 時與原版同型例外且不計入；off 模式不計數。索引開、關兩種抽樣間隔各跑一次。
- `AnimalSoundIndexTest`（`-Xverify:all`，四組態）：on 模式 240 個隨機世界、約 7 萬次查詢，每次與原版比對同一物件；清單變動涵蓋幀內追加、真 `update()` 到期移除、中間移除、插入、`set`、交換、反轉、`removeIf`、`addAll`、清空、同值雙胞胎、移除後插入；另測 64／512 格線邊界、負座標、負半徑、音量 ≤ 0、半徑 0、NaN 與超大座標、無方格、含 null（同型 NPE）、取過 `subList`
  後改走原版。bulk 操作：`replaceAll` 部分完成後拋出、寫入 null（同型 NPE）、回呼中重入查詢，`sort` 比較器中途拋出，`removeAll`／`retainAll` 在 `contains` 回呼中重入查詢，全部與原版相同。並行：另一執行緒在查詢讀動物座標時以同一把鎖追加更大聲的聲音 600 次，全部與原版相同且不觸發停用。observe 每次比對零不一致；off 不包清單；原地改寫聲音座標時抽樣比對發現並停用。16 個 mutant（取捨去掉索引比較或反向、去掉野生 ×3、只查中心格、忽略 `set`／`modCount`／不可信旗標、排除負半徑、整數除法、放大近距上限、距離 z 不乘 3；`replaceAll`／`sort`／`removeAll`／`retainAll` 不標不可信；在鎖內才讀動物座標）全數被測試抓到。
- 本機基準（一次性，不入 build）：4,300 聲音、每幀 525 次查詢、每 10 次追加一個、每幀 `update()`：原版每幀約 2.18 ms、索引約 0.19 ms（含每幀一次重建），命中數相同。
- 線上驗收：首次生效行；beat `auditMisses=0 disabled=false anomalies=0`、`fast` 佔 `calls` 大宗；W48 的 `frameUsAvg`／`windowPct` 對照 9/28 基線。

**9/28 線上驗收**（12:06:58 生效；12:07–13:25 與 13:27–13:58 兩個 session，下午非尖峰，兩次重啟都是排程／MOD 更新的正常流程）：
- `[AnimalSoundIndex]` 抽樣比對合計 130,438 次零不一致（`auditMisses=0`、`disabled=false`、`anomalies=0`），四種 fallback 全為 0；`calls` 與 `fast` 的差額是動物沒有所在方格、依原版第一步回 null 的呼叫。`candAvg` 139–197（清單約 3,900–4,700），約為本機基準的兩倍，所以正式服的加速比基準小。
- W48 心跳換算成每 5 分鐘邊際值，取規模相近的窗口（`list` 4,000–4,450、每幀呼叫 480–660）：每次呼叫中位 7.76 µs（7.17–8.52，n=17）→ 1.21 µs（1.09–1.38，n=9），每幀 4.34 ms → 0.69 ms，佔主執行緒 4.29% → 0.61%，前後範圍不重疊；每幀最大值 12.5–16.4 ms → 2.3–3.8 ms。當時伺服器大多接近 10 fps 上限，省下的是主執行緒餘裕，不代表 fps 會等比例上升。
- 命中率（hits/calls）12:07 session 0.284、13:27 session 0.315，與上線前 11:17 session 的 0.278 相近；06:07 session 的 0.363
  是清晨世界狀態不同，不是索引漏抓（漏抓會在抽樣比對出現不一致）。
- 每幀整份重建的邊際成本在同一 session 內逐漸上升：12:07 session 110→190 µs、13:27 session 80→131 µs，目前每幀不到 0.2 ms；晚峰再看是否持續上升。

<a id="2bl"></a>
## 2bl. 自建房間 XL 樹例外（client，42.21.0；client 包 0.2.2）

> **退役（2026-11-10，42.22.2 官方已修）**：42.22.2 的 `IsoTree.isPlayerInsideARoom` offset 0–18 是 `aload_1; invokevirtual isInARoom; ifeq 17; aload_1; getSquare; getRoom; ifnonnull 19; iconst_0; ireturn`，`IsoGameCharacter.isInARoom` 回傳 `square != null && square.isInARoom()`，與 `TreeRoomGuard` 的 null 檢查逐值相同，所以刪除 `PatchConfig.client()` 的 IsoTree 手術、`TreeRoomGuard`、行為測試與 SmokeCheck／LoadCheck 檢查，`client-fixes-compat` 只剩車輛修補。復活：`git checkout 2dd015f -- patcher/game-client/zombie/mdc/TreeRoomGuard.java patcher/tests-client/zombie/mdc/TreeRoomGuardBehaviorTest.java patcher/src/PatchConfig.java patcher/src/SmokeCheck.java patcher/src/LoadCheck.java build-client.ps1`，再對新 jar 重新驗證。

**症狀**（2026-09-29 Player-I、Player-J 回報；官方 bug report
[101887](https://theindiestone.com/forums/topic/101887-42210-entering-player-built-rooms-adjoining-pre-built-structures-causes-exceptions-visibility-glitches/)、[101955](https://theindiestone.com/forums/topic/101955-bugged-house-when-building-under-watchtower-b42/) 同一問題）：在預製建築旁邊加蓋、或疊在預製平房上的封閉自建房間，一走進去家具、樹、圍籬、路燈、窗戶都看不見（仍可互動），右下角 ERROR 每幀往上跳。兩份 client log 只有同一條例外：`Cannot invoke "IsoRoom.getRectsBounds()" because the
return value of "IsoGridSquare.getRoom()" is null at IsoTree.isPlayerInsideARoom(IsoTree.java:327)`，由
`FBORenderCell.renderInternal` 接住（一份 580 次，另一份 7 秒內 415 次，約每幀一次）。官方 QA 在 101887 回覆已於內部修好、會在之後的版本推出（2026-09-28），沒有日期。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `IsoTree.isPlayerInsideARoom(IsoPlayer)Z` 是 42.21 新增的 XXL 樹室內淡化判斷（42.20.4 沒有這個方法）：offset 1
  `invokevirtual IsoPlayer.isInARoom()Z` 為真，就在 offset 10–16 依序呼叫 `getSquare()`、`getRoom()`、`getRectsBounds()`，中間不檢查 null（line 327）。
- `IsoGridSquare.isInARoom()Z` 是 `getRoom() != null`，**或** `getIsoWorldRegion().isPlayerRoom()`（`IsoWorldRegion.isFogMask()`＝封閉且 `roofCnt == squareSize`）。
- 自建房間要有 IsoRoom，靠 client 端 `WorldRegionToMetaGrid.clientProcessBuildings` 把封閉、屋頂 ≥50% 的區域轉成
  user-defined building；`isAdjacentToOrOverlappingAPredefinedBuilding` 會丟掉緊貼或重疊預製建築的那些，而
  `isAdjacent`／`overlaps` 都以 `bIgnoreZ=true` 比對，所以疊在預製平房上的二樓也算。這些格子 `getRoom()` 為 null，`isInARoom()` 卻為 true。
- `FBORenderCell.renderInternal` 用 try/catch 包住整段 `RenderTiles`，例外讓該幀排在第一棵 XL 樹之後的物件都不畫。只有 sprite 名稱含 `XL` 的樹會走到這個判斷，而且前面「瞄準中且看得到樹」「在車上」兩個條件都不成立。
- 42.20.4→42.21.0 新增的 `getRoom().…`／`isInARoom()` 用法只有 IsoTree 這幾行，沒有其他同型呼叫點。

**手術**：`isPlayerInsideARoom` 內唯一的 `invokevirtual IsoPlayer.isInARoom()Z` 1:1 改道
`invokestatic zombie/mdc/TreeRoomGuard.isInARoom(IsoPlayer)Z`（3 bytes 換 3 bytes、堆疊 1→1、frames 原樣）。helper 回傳 `isInARoom() && getSquare() != null && getSquare().getRoom() != null`：原版不拋例外時結果相同；原版會 NPE 時回 false，這種房間裡的 XL 樹就不做室內淡化（同 42.20.4），`isPlayerCloseToARoom` 不受影響。第一次遇到時在 console.txt 記一行 `[MinidoracatJavaPatch][TreeRoomGuard] room without IsoRoom at x,y,z; XL tree
room fade skipped`（每次啟動至多一行）。標準版與省記憶體版都含這刀，模組版本 `v3.1`。

**守門與驗證**：
- SmokeCheck（兩個變體）：vanilla 前提兩條——`isPlayerInsideARoom` 恰一個 `isInARoom`、`getRoom` 之後直接接
  `getRectsBounds`（官方補上 null 檢查時轉紅＝撤刀訊號），以及 `IsoGridSquare.isInARoom` 含
  `IWorldRegion.isPlayerRoom`；手術後 `aload_1→TreeRoomGuard.isInARoom→ifne` 全序鎖、原呼叫歸零、真指令數不變；負對照 `isPlayerCloseToARoom` 與 `render` 的 methodText 與原版相同。
- LoadCheck：`TreeRoomGuard.isInARoom(IsoPlayer)` 為 public static boolean。
- `TreeRoomGuardBehaviorTest`（兩個變體各跑一次）：以 Unsafe 配置真 IsoTree／IsoPlayer／IsoGridSquare，真
  `IsoWorldRegion`（封閉、屋頂全滿）經格子的區域快取接上。自建房間回 false、不拋例外；預製房間在範圍內回 true、範圍外回 false；室外回 false。同一組狀態在原版 jar 上會拋出與玩家 log 一字不差的 NPE（拋棄式探針對照，未入庫）。
- 實機驗收（2026-09-29 晚，Player-I，省記憶體版）：console.txt 載入 `client patch v3.1-lowmem(a0bbfd6)`，進入遊戲第 11 幀在自建二樓印出一行 `TreeRoomGuard`；之後約 6.5 分鐘（含四處移動，chunk 串流 parts 446→1372）零 `isPlayerInsideARoom`
  NPE、零 `FBORenderCell.renderInternal` 例外，玩家回報家具與室外物件恢復顯示。修補前同一棟房子在遊戲中每幀拋一次。

**退場**：官方版本修掉後 SmokeCheck 的 vanilla 前提會轉紅，屆時從 `PatchConfig.client()` 移除本刀，並刪除 helper
與測試。

<a id="2bm"></a>
## 2bm. 動物離線補算根治（W49，server，預設 on）

**症狀（2026-09-30 玩家回報）**：懷孕中的乳牛天數幾乎不動，同一座農場的動物成長也很慢。NAS 快照實測，同一群動物的推進率長期只有五到六成：牛的懷孕推進率在 W42 上線前 47%、上線後 58%，成長（age）23%／45%——不足在 W42 之前就存在。完整評估與證據見 [animal-catchup-hook-save-design-v0.md](animal-catchup-hook-save-design-v0.md)。

**根因**（原版四個缺陷，正式服 bytecode 確認）：
- 重啟抹除：`IsoAnimal.save` 的時鐘欄位寫存檔當下，不是動物的 `timeSinceLastUpdate`；`DesignationZone.streamed` 預設 true 且不存檔，開機後把 `hourLastSeen` 覆寫成開機時刻。「玩家離開到下次重啟」這段離線時間，重啟後沒有任何路徑會補。
- 首次進世界補 0：`fromWorker` 以 `getZone()` 推算時數，`connectedDZone` 不存檔；本次開機首次進世界的動物、不在畜牧區的放養動物一律補 0。畜牧區只部分串流時，也只補到 `hourLastSeen`。
- 餘數歸零：`updateStatsAway` 一次性把 age 加上 `floor(時數/24)×mod`，再把 `hoursSurvived` 設成 `age×24`，每呼叫一次就丟掉最多 23 小時的累積。
- 兩種 `growUp` 語意混用：補算按日曆午夜、載入中按累積滿 24 小時，所以不能單純保留餘數。

**手術**（W32 的 `AnimalAwayProbe`＋新 helper `MdcAnimalSave`）：
- 自身時鐘補算：chunk 路徑（`fromWorker`）改以動物自身離線時數補算，不看 zone。自身時鐘在卸載時由原版 `unloaded()` 寫入，載入中與雞舍內每小時刷新（W42 的 `liveHourGrow`、本刀的雞舍改道），補算時原版迴圈逐小時推進，同一段時間不會算兩次。zone 路徑（`doMeta`）維持 W42 的 `min(zone, 自身)`，一直載入中的動物補 0。野生動物與無時鐘紀錄（新生）沿用原版。
- 已卸載動物寫出自身時鐘：`VirtualAnimal.save` 內唯一的 `IsoAnimal.save` 改道 `MdcAnimalSave.save`，以 `try/finally` 記下正在寫出的動物；`IsoAnimal.save` 內唯一的 `getTimeInMillis` 改道 `clockToWrite`，只在這個上下文中、動物不在 `currentCell.getObjectList()`、時鐘有效時寫動物時鐘，上下文在第一次時鐘寫入即消耗。`saveRealAnimals` 收集世界中動物的條件就是 objectList 成員，兩者在 `AnimalPopulationManager.save()` 同一執行緒依序執行，所以世界中的動物（包括剛從雞舍放出、還沒定位的）照原版寫存檔當下。網路封包、背包、雞舍的 `IsoAnimal.save` 不經這個上下文。
- 長離線上限：一次離線最多補 `-Dmdc.animalCatchUpLimit`（預設 168）遊戲小時。超過時先把時鐘設為「現在 − 上限」再補，較早的部分丟棄；迴圈跑完時鐘恰為現在，後續入口看到 0。不經三個 Java 改道的直接呼叫同樣受上限約束：`updateStatsAway` 頭部插入 `entryHours`（`aload_0; iload_1; invokestatic; istore_1`，線性、slot 型別不變），牲畜拖車的 Lua `Vehicles.Update.TrailerAnimalFood`（以車輛零件上次更新推算的離線時數）與管理員指令保留原本的時數來源，只套上限並記帳（W32 計數、W39 帳本）。拖車動物在那之前可能剛被 `liveHourGrow` 刷新時鐘，所以不能改用自身時鐘取較小值。上限保證只涵蓋正常跑完的補算：原版在逐小時迴圈之前就一次把 age 入帳，委派中途拋例外時，之後再補會多算 age，這是原版既有的語意，本刀只計數（`delegateFailures`）。無時鐘紀錄（新生、遷徙群）沿用原版時數、只受上限約束，不在「可信的單段離線」保證之內。
- 累積小時語意：`updateStatsAway` 內 `setHoursSurvived`、`setAge`、`hourGrow`、`growUp` 四個呼叫 1:1 改道。一次性的 age 與 `hoursSurvived` 重設略過，每小時照 `AnimalData.update`（載入中）的公式累積：`hoursSurvived + 1`，累積滿 24 小時就把 age 設成 `daysSurvived + (mod − 1)` 並 `growUp(true)`；午夜的 `growUp` 略過。補 0 小時（`doMeta` 對一直載入中的動物）時完全不動。
- 掛鉤屠體不補算：只清 `fromMeta` 後返回。原版會把屠體當活體補算，改變尺寸與體重。
- 雞舍時鐘：`IsoHutch.updateAnimalInside` 的兩個 `setHoursSurvived` 改道，雞舍內每小時一併刷新動物時鐘，放出後不會被 `doMeta` 當成離線再補一次。

**遊戲體驗**：離線期間的動物開始真的成長，懷孕可能到期，食槽不足時可能餓死（原版的離線補算本來就是這樣設計，本服過去因重啟抹除而沒有體驗到）。上限 168 遊戲小時約為本服 7 個真實小時。

**kill switch**：`-Dmdc.animalOwnClock=0`（關自身時鐘補算與寫出；W42 關閉時一併停用）、`-Dmdc.animalCatchUpLimit=N`（≤0＝不設上限）、`-Dmdc.animalCatchUpAccrual=0`、`-Dmdc.animalCarcassGuard=0`；雞舍刷新跟隨 `-Dmdc.animalCatchUpCap`。

**部署後的第一次重啟**：舊 apop 的時鐘仍是原版寫的存檔當下，第一輪只能補到存檔時刻；動物卸載後再存檔一次，才開始帶自身時鐘。

**觀測**：W32 beat 新增 `hutchRefresh ownCatchUps ownGainHours limited limitedHours directCalls directHours directLimited directLimitedHours carcassSkips accrualGrowths delegateFailures maxRunMs maxRunCalls ownClock limit accrual carcassGuard`。`ownGainHours` 是自身時鐘比 W42 多補的時數；`direct*` 是不經 Java 改道的直接呼叫（拖車、管理員），只有次數與時數、沒有耗時；`maxRunMs` 是經 Java 改道的相鄰補算（前一筆結束到下一筆開始小於 50 ms，通常是同一幀的整批）的最長累計耗時，是近似值而不是精確的幀邊界。observe 委派時發一次性票證給正在補算的那隻動物，委派中若有 MOD 回呼對別的動物直接呼叫，照樣受上限約束。`[AnimalSave]` beat 的 `ownClock saveNow` 是寫出動物時鐘與存檔當下的筆數。

**預期與驗收**：09-30 下午那段（208.8 遊戲小時，兩段卸載合計 147 小時，未超過上限），修後懷孕應推進約 8.7 天，原版實測 +4。線上驗收看 NAS 備份的 `<cell-K>` 推進率接近 100%（扣除超過上限的離線）、`maxRunMs` 沒有因補算量增加而凍結主迴圈、W39 的補算後死亡沒有異常上升。

**守門**：SmokeCheck 釘存在理由四條（`fromWorker` 在 `getZone()` 為 null 時補 0、`IsoAnimal.save` 時鐘欄位寫存檔當下、`updateStatsAway` 一次性 `setHoursSurvived(age×24)` 且 `growUp` 在午夜分支、雞舍內不刷新時鐘），加上 `AnimalData.update` 載入中的成長公式（helper 照抄這段）；`updateStatsAway` 頭部的 `entryHours` 插入全序鎖定、真指令恰 +4，其餘與四組改道以「原版文字置換後與 dist 逐字相同」鎖同形。Patcher 新增詞彙 `HeadIntFilter`（instance 方法頭部的 int 參數過濾）。`AnimalAwayProbeTest` 五組態（出貨、觀測關、W42 關、自身時鐘關、屠體守衛關；另驗相鄰補算累計與委派例外計數）、`AnimalCatchUpAccrualTest` 直接呼叫手術後的 `updateStatsAway`（累積語意開與關；含拖車式直接呼叫 200 小時被截成 168）、`MdcAnimalSaveTest` 驗時鐘寫出的各種判定。

**2026-11-10 42.22.2 對版**：`IsoAnimal.updateStatsAway` 只多一行 `DebugType.Animal.println`，頭部 `entryHours` 插入與四組改道語境不變。存在理由第一條改成 42.22.2 的形狀：`fromWorker` 不再補算，chunk 路徑的自身時鐘補算改由 2au 的 `fromWorkerAnimDataChanged` 接回；`AnimalAwayProbeTest` 自身時鐘關閉的組態照 42.22 原版 chunk 路徑不補。

<a id="2bn"></a>
## 2bn. 掛鉤屠體存檔保住掛鉤狀態＋W37 重試不重複寫出（W50，server，預設 on）

**症狀（2026-09-30）**：農場出現一隻不明活豬，其實是掛在屠宰鉤上的公豬屠體。中午的存檔裡牠還掛在鉤上，下午的存檔變成活體，重開後在附近走動。全服 2,973 個 apop 檔掃描：帶屠體 modData 的動物 3 隻，全部已是活體，沒有任何正確掛著的屠體。

**根因**：`IsoAnimal.save` 只在 `isOnHook() && hook != null && hook.getSquare() != null` 時寫 onHook=1＋鉤子座標；`hook` 參照不存檔，從磁碟載入的屠體要等進世界後第一次 `update()` 的 `reattachBackToHook()` 才補回。這之前所屬 cell 被存檔（同 cell 其他動物卸載，或屠體還在 worker 的虛擬狀態），就寫成 onHook=0，下次載入變成活體。鉤子本身沒有被拆：三份存檔中的鉤子紀錄逐位元相同。

**手術**：
- `VirtualAnimal.save` 內唯一的 `IsoAnimal.save` 改道 `MdcAnimalSave.save`（與 W49 共用）。原版寫完後，若屠體仍掛鉤、參照無效、且帶著載入時還原的 `attachBackToHook` 座標，就在 buffer 內把該筆尾端 `[0][petTimer][wild][onlineID]` 改成 `[1][x][y][z][petTimer][wild][onlineID]`，與原版正常掛鉤時的格式相同。只作用在 apop；網路封包照原版，屠體掛回後的快照本來就帶 1。
- 所有檢查（旗標、尾端三個欄位與屠體現值相符、剩餘容量）都在改寫之前；不符時拋 `IOException`，由 W37 保留舊檔並標回重試，絕不提交已知錯誤的 onHook=0。`SliceY.SliceBuffer` 固定 10 MiB，本案 cell 是 124 KB，離上限很遠；一個 cell 有八千多隻動物時真的會裝不下（2az「緩衝裝不下」），那時同樣由 W37 保留舊檔。
- 依賴 W37：W37 關閉時原版先開檔（截斷）才序列化，拋例外會留下截斷的檔案，所以本刀一併停用。
- 座標缺席（兩軸同時為 0，與原版 `reattachBackToHook` 的判斷相同）時照原版寫出並計 `noCoords`。正常流程不會發生：`load` 讀到 1 時一定還原座標，只有掛回成功才清座標。只有一軸為 0 的座標仍是有效座標，照常保住。
- 鉤子確實不存在（鉤子格已載入、格上沒有 `IsoButcherHook`）：`reattachBackToHook` 每個 RETURN 前的 `afterReattach` 只觀測，每隻屠體記一行 `hook missing`。原版此時會把屠體存成活體；本刀讓牠繼續掛著，要不要轉成屍體等觀測數據再定。
- W37 重試不重複寫出：`saveRealAnimals` 把世界中的動物包成暫存清單，原版只在整份寫完才清。失敗後清單留著，下一輪又把同一批加進去，同一隻會被寫兩次（W37 自 9/26 起的隱患）。`AnimalManagerWorker.saveRealAnimals` 頭部先清掉上一輪殘留的清單（此時必然是失敗或未寫出的舊快照，本輪會重新收集）；失敗當下不清，下一輪之前的重試仍帶著世界中的動物。W37 的 `IOException` 也改為標回 `dataChanged`。

**kill switch**：`-Dmdc.animalHookSave=0`；W37 的重試修正跟隨 `-Dmdc.animalCellSave`。

**觀測**：`[AnimalSave]` beat 的 `kept noCoords ioFail hookMissing`；每隻屠體第一次被保住時記一行 `kept hook state`。W37 清掉殘留快照時記 `cleared stale real-animal snapshots`。

**驗證**：
- 真實事故檔重播：把 12:00 快照中那隻屠體的掛鉤紀錄改成原版錯存的 onHook=0，交給尾端改寫後與原檔逐位元相同（120,985 bytes）。
- `MdcAnimalSaveTest` 四組態：尾端改寫的容量與欄位邊界、非零起點與連續兩筆；參照有效、非屠體、無座標時不動；`IOException` 交給 W37；本刀關閉與 W37 關閉時照原版。
- `MdcAnimalCellSaveTest`：`IOException` 保留舊檔；失敗一次 → 清殘留 → 重新收集 → 每隻只寫一次；不清時寫兩次（原版行為對照）。
- SmokeCheck：原版存檔以 hook 參照決定 onHook、尾端恰為 `putFloat(petTimer)`→`put(wild)`→`putShort(onlineID)`；`load` 讀到 onHook 後接著讀三個座標；apop 只經 `VirtualAnimal.save` 寫動物；`reattachBackToHook` 掛回成功才清座標；`saveRealAnimals` 只追加。
- 線上驗收：每日全服 apop `deathTime` 掃描不再出現新的活化屠體；`kept` 大於 0 代表原版會寫錯的情況確實被攔下。

**已活化的 3 隻**：不動存檔，玩家可以照一般動物宰殺。

<a id="2bo"></a>
## 2bo. 動物 ID 解析失敗紀錄（W51，server，純觀測）

**為什麼要記**：MP 的動物讀條動作（餵水、牽繩、拴樹、裝拖車、手餵）以動物的 online ID 傳給伺服器。伺服器查不到這個 ID 時，原版把 nil 交給 Lua 動作，不留任何紀錄，錯誤要到動作執行中才爆出來（例如餵水每 400 ms 一次 `animEvent` 例外）。原版 log 看不出玩家送來的是哪個 ID，也就分不出「這隻動物從沒登記到伺服器」和「伺服器已移除、client 還留著」。

**手術**：`PZNetKahluaTableImpl.load(ByteBufferReader, IConnection, byte)` 的 type 17（IsoAnimal）唯一的 `AnimalID.parse` 1:1 改道 `NetTimedActionGuard.parseAnimalId`。helper 在 try 之外呼叫原 parse，解析結果與例外都照原版；`getAnimal()` 為 null 才計數並記一行：

```text
[MinidoracatJavaPatch][AnimalIdMiss] id=<online ID> src=<呼叫端> [type=<動作> name=<名稱>] connectionPlayers=<onlineID:帳號|…> n=<累計>
```

- `src` 是 stack 上第一個不在 table decoder 與 helper 內的 frame，只在要寫 log 時才走 stack。讀條動作是 `zombie.core.NetTimedAction.parse`；其他共用這個 decoder 的封包（`BuildAction`、`StatePacket`）是各自的 parse。
- `type`／`name` 只在 `src` 是 `NetTimedAction.parse` 時才帶，取自 W10 的 parse 上下文。其他 parse 中途離開時這個上下文會殘留，所以不拿它歸因別的封包。
- `id=-1` 一定查不到：原版不登記 -1（`IsoObjectID.incorrect`）。其他值單看這一行分不出是從沒登記還是已移除。
- 與 W10 共用時間窗（每 10 秒最多 20 行），超過只累計 `suppressed`。W10 的 heartbeat（`[NetTimedAction] parses=…`）新增 `animalIdMisses animalIdLog`。

**與 W10-D2 撤除的關係**：這個 class 在 2026-09-08 撤除 D2（在共用 decoder 猜替代物件）後就不再出貨。本刀只為觀測重新出貨，不改任何解析結果。SmokeCheck 釘住：`load(…B)` 除了這一處與原版逐字相同、其餘方法逐指令不變、原 parse 不在 helper 的 try 內。存在理由也釘在原版 jar 上：`AnimalID.parse` 只以 `AnimalInstanceManager.get` 查 ID，type 17 解析完直接回 `getAnimal()`。

**kill switch**：`-Dmdc.animalIdMiss=0`（改道仍在，只委派原 parse，不記也不計）。

**部署**：manifest 新增 `zombie/network/PZNetKahluaTableImpl.class`（117 → 118 個 class）。照常用舊 manifest 完整卸載，再安裝新包，與受控重啟放在同一個窗口。上線後先確認橫幅指紋是新版，再看 W10 heartbeat 出現 `animalIdLog=1`。

**判讀**：和 MinidoracatFixesFor42 的伺服器端守衛（`MDFX_GiveWaterAnimalGuard nilAnimal`、`MDFX_AnimalCompleteGuard nilAnimal`）依時間與帳號對照。`AnimalIdMiss` 在伺服器建立動作時記，Fixes 那行在動作執行中或結束時出現。

**未做**：伺服器端的 ID 登記與移除紀錄（用來分辨從沒登記與已移除）等累積樣本再決定。

**驗證**：`NetTimedActionGuardTest` 四組態（出貨與三個 kill switch），用真 table decoder 與真 `NetTimedAction.parse`：查得到的動物原樣解析、不記；查不到時建構子照原版拿到 nil，並記恰 1 行、帶動作 type／name；殘留的 parse 上下文不會讓其他呼叫端被標成讀條動作；連續 30 筆查不到全部計數，逐筆 log 受節流；kill switch 不記也不計。

**2026-11-10 42.22.2 對版（重新錨定）**：原版刪除 `load(ByteBufferReader,IConnection,B)`，改成帶巢狀深度的 `load(ByteBufferReader,IConnection,B,I)`（table 型別遞迴時深度 +1，達 256 拋 `lua table nesting exceeded`），由 `load(…,I)V` 逐筆呼叫。type 17 分支逐指令相同（`new AnimalID`→`parse`→`getAnimal`→`areturn`），PatchConfig 與 SmokeCheck 的錨點改成 `load(…BI)`，命中仍 1；`PZNetKahluaTableImpl` 其餘方法逐指令不變的守門照舊（新方法也在內）。`NetTimedActionGuardTest` 四組態綠。

<a id="2bp"></a>
## 2bp. 分割畫面與重生的名稱冒用守衛（W52，server，預設 enforce）

**原版缺陷（42.21.0）**：分割畫面加入與主玩家重生都走 `ConnectCoopPacket`。stage 1 的 `parse` 從封包讀名稱，只擋空字串與任何連線 `usernames[]` 裡在線的同名，不比對這條連線登入的帳號，也不查名稱是否屬於別的帳號；「接替死亡玩家」與「新的分割畫面玩家」兩個分支都直接 `connection.setUserName(playerIndex, 名稱)`，stage 2 的 `GameServer.receivePlayerConnect` 再把它設成 `player.username`。兩條路徑：

- **分割畫面**（`AllowCoop=true`，原版預設）：原版 CoopUserName 面板讓第 2 位玩家自由輸入名稱（`isValidUserName` 只檢查格式），不必改客戶端。
- **主玩家重生**（不看 `AllowCoop`）：`parse` 只在 `playerIndex != 0` 時讀 `allowCoop`；客戶端重生時 `ConnectCoopPacket.setInit` 送 `IsoPlayer.username`，改過 Lua 的客戶端重生後立刻 `setUsername` 就能換名。

後果：以名字認人的檢查把他當成那個帳號（`SafeHouse.playerAllowed` 比對 `getUsername()`、陣營名單、許多 MOD）；冒名者在線時本人登不進來（`LoginPacket` 拒絕已在線的同名）。角色資料（以 `connection.getUserName()` 載入）與權限（取自連線）不受影響。本機 E2E（42.21.0）兩條都重現過：分割畫面以離線帳號名加入，伺服器出現序號 1、名為該帳號的玩家；重生後改名，伺服器的 0 號玩家換成別人的名字。

**正常客戶端送的是什麼**：0 號重生時客戶端把 `IsoPlayer.username` 設成 `GameClient.username`（`LuaManager.assignUsername`／`setPlayerMouse`），也就是登入時送出的名稱；客戶端與 `LoginPacket.parse` 都做 `trim()`，所以與伺服器的 `connection.getUserName()` 相同。首次進場的 `ConnectPacket` 也直接用 `connection.getUserName()`。伺服器的名稱經 `ConnectedPacket` 回寫客戶端自己的 `player.username`（`bMe` 分支），伺服器改名後兩端一致；`parse` 不在客戶端執行（`handlingType=1`）。

**手術**：`ConnectCoopPacket.parse` 頭部 headCall，slots＝{0, 2}（封包、連線），綁定本次封包與連線登入名；方法內唯一的 `ByteBufferReader.getUTF()`（stage 1 名稱，javap offset 137）1:1 改道 `readName`。共 2 個命中點，新 ClassPatch。helper `zombie.network.packets.connection.MdcCoopNameGuard`（同 package 以讀 protected `playerIndex`）照原版讀名稱，回傳原版後續程式要用的名稱：

- 0 號：一律用連線登入的帳號（`connection.getUserName()`）。接替死亡玩家與新玩家兩個分支吃同一個值，stage 2 的 `player.username` 跟著正確。連線沒有登入名時回空字串。
- 1–3 號：名稱屬於任何帳號（`ServerWorldDatabase.containsCaseinsensitiveUser`，whitelist 不分大小寫，與 `LoginPacket` 同一張表）就回空字串。
- 回空字串＝走原版「No username given」拒絕：在 `disconnectPlayer`、配 ID、`setUserName`、送 granted 之前結束，客戶端走原版 `OnCoopJoinFailed`。空名稱照原版拒絕，其餘照原版；helper 不改任何連線狀態。

**kill switch**：`-Dmdc.coopNameGuard`，未設定／`1`／`enforce`＝執法（預設；未知值也執法），`2`／`observe`＝只記錄、照原版，`0`／`off`＝原版；需重啟。判定的 RuntimeException 計入 `anomalies` 並照原版放行。

**log**（每 10 秒最多 20 行；名稱截斷，控制字元與引號換成 `?`）：

```text
[MinidoracatJavaPatch][CoopNameGuard] 首次生效 mode=enforce（-Dmdc.coopNameGuard=observe|off）
[MinidoracatJavaPatch][CoopNameGuard] renamed player=1/4 login="<登入帳號>" sent="<封包名稱>" mode=enforce renamed=<n> rejected=<n> suppressed=<n> anomalies=<n>
[MinidoracatJavaPatch][CoopNameGuard] rejected player=2/4 login="<主機帳號>" sent="<封包名稱>" reason=account mode=enforce …
```

observe 印 `wouldRename`／`wouldReject`；`reason=noLogin` 是 0 號連線沒有登入名。首次生效行在開機後第一個 stage 1 封包出現（通常是第一次重生）。

**限制**：不是帳號的名字仍是共用命名空間：別台主機的分割畫面可以沿用同一個非帳號名字，拿到以那個名字授予的安全屋或陣營權限（使用者 2026-10-03 選擇只擋帳號名，不改成衍生名稱）。`GoogleAuthKey` 先 `connection.setUserName(封包名稱)` 才驗證並斷線的問題不在本刀範圍：它改的是原版載入角色也用的登入名，需要改過 Java 的客戶端並搶在斷線前。

**驗證**：
- SmokeCheck（存在理由，TIS 修好即紅＝撤刀）：原版 `parse` 唯一 `getUTF` 存入 slot 4、兩個 `setUserName` 都直接載入它、slot 4 另外只有 stage 2 寫一次，且不呼叫 `IConnection.getUserName()`、不碰 `ServerWorldDatabase`；`receivePlayerConnect` 把名稱參數設成 `player.username`；首次進場 `ConnectPacket` 傳 `connection.getUserName()`。手術形狀：頭部 `aload_0／aload_2／begin` 全序，除了 `getUTF`→`readName` 之外方法文字（含 frames）與原版相同，全 class 真指令恰 +3。helper 契約：`readName` 恰讀 1 次名稱且不在 try 內；資料庫只查 `containsCaseinsensitiveUser`；不寫任何名稱。
- `MdcCoopNameGuardTest`（enforce／observe／off，`-Xverify:all`）：走 dist 手術後的真 `parse`，帳號名以真 `ServerWorldDatabase` 查 in-memory SQLite whitelist。enforce：0 號送別人的名字改用登入名且照常 granted；送登入名不動；連線沒有登入名在任何副作用前拒絕；1 號用帳號名（大小寫不同）在 `setUserName`、配 ID、送 granted 之前拒絕；自由名稱與空名稱照原版；stage 2 留下的綁定不會被下一個連線的 stage 1 拿去用。observe 照原版只計數；off 重現原版冒名（負對照）。
- 本機實機 E2E（42.21.0 本機 dedicated server，dist 放在 classpath 最前面；開機後以 `adduser` 建兩個離線帳號）：enforce 那輪正常重生名稱不變；重生後立刻 `setUsername` 成離線帳號，伺服器記 `[CoopNameGuard] renamed player=1/4 login="test" sent="victim1"`，0 號仍叫 test 且照常 granted，客戶端自己的 0 號名稱也回到 test；分割畫面用自由名稱照常加入；用離線帳號名的分割畫面玩家被拒（伺服器 `rejected … reason=account`，客戶端 `access denied: No username given`、觸發 `OnCoopJoinFailed`）。同一情境以 `-Dmdc.coopNameGuard=off` 重跑重現原版：0 號變成離線帳號名，分割畫面以離線帳號名加入。

**部署**：manifest 新增 `zombie/network/packets/connection/ConnectCoopPacket.class` 與 helper（118 → 120 個 class）。2026-10-04 00:4x 以延後生效流程 stage＋arm（沒有手動重啟），06:00 排程重啟時切換：console 有 `[mdc-java-patch] ACTIVATED` 與 `[mdc-javagate] OK: 120`，舊的 118 個 class 封存在 job 的 `state/`。

**上線驗收（2026-10-04 21:34）**：06:06 起四個 session 的橫幅都是 `server patch 13dbc29`，120 個 loose class 逐檔 SHA 與 manifest 相符，沒有 linkage 錯誤，各刀心跳的 `anomalies` 都是 0。主玩家重生 11 次（四個 session 依序 4、0、3、4 次），每個有重生的 session 都在第一次重生時印出 `[CoopNameGuard] 首次生效 mode=enforce`，沒有任何 `renamed`／`rejected`：正常客戶端重生送的都是登入名，守衛不需要介入。正式服 `AllowCoop=false`，分割畫面沒有樣本。

<a id="2bq"></a>
## 2bq. 步行時縮小車輛相關範圍（W53，server，預設 observe）

**問題（2026-10-07）**：KI5 與 rSemiTruck 系模組車的門、窗、引擎蓋是蒙皮模型。client 對每台已載入的車每幀都跑 `BaseVehicle.postupdate`，對每個蒙皮零件無條件重算骨架，沒有距離、可見性或靜止閘門（`BaseVehicle.getMinimumSimulationLevel` 固定 FULL）。新生成的 KI5 車每台每幀 22–47 µs、原版車 3–5 µs。正式服車多的一處，client 載入 107 輛（KI5 55、KI5 拖車 18、rSemi 11），JFR 量到車輛 `postupdate`＋`update` 每幀約 5.4 ms。要每位玩家各自安裝 client 修補不實際，Lua 也碰不到這條路徑。

**client 持有哪些車由伺服器決定（42.21.0 反編譯＋javap）**：
- client 讀 chunk 不載入車：`IsoChunk` 只在 `!GameClient.client` 時讀 vehicles 區段。client 只對伺服器 `VehicleUpdate` 告知過的車（`VehiclePacket.parse` 寫入 `VehicleCache`）要 `VehicleFullUpdate`，而且只有該格已載入時才建車。
- 伺服器 `VehicleManager.sendVehicles` 每 100 ms 對每條連線、每台車判 `isRelevantTo` 才送；伺服器每 1000 ms 對所有車加 Passengers 旗標，client 每 1000 ms 對自己持有的每台車送 `VehicleRequest(16384)`，`VehicleRequestPacket.processServer` 判 `!isRelevantTo` 就回 `VehicleRemove`。
- 範圍來自 client：`ConnectPacket` 送 `IsoChunkMap.chunkGridWidth`（1080p 以上是 19），`GameServer.receivePlayerConnect` 算 `relevantRange = clamp(w,12,20)/2 + 2`，`isRelevantTo` 是 `±relevantRange*8` 的正方形（1080p ⇒ ±88）。這比 client 19×19 chunk map（約 −79…+72）還寬，所以 client 載入的車數由自己的 chunk map 決定。用正式服 `vehicles.db` 快照驗證：上述地點 chunk map 內 107 輛、伺服器 ±88 內 146 輛，兩者交集仍是 107 輛。
- ServerOptions 沒有任何相關選項。直接改 `relevantRange`（constChange）不行：`isRelevantTo` 有 32 個檔案在用，包括門窗、物件、屍體同步與 `ServerMap.outsidePlayerInfluence`（決定伺服器 cell 何時卸載）。

**手術**：兩個方法內各自唯一的 `UdpConnection.isRelevantTo(FF)Z` 1:1 改道（新 ClassPatch ×2，各 `expectedHits=1`）：
- `VehicleManager.sendVehicles`（javap offset 75，後接 `ifeq` 跳過送出）→ `VehicleRelevancyGate.sendRelevant`。
- `VehicleRequestPacket.processServer`（offset 83，在 `flag == 16384` 分支，後接 `ifne`、否則送 `VehicleRemove`）→ `keepRelevant`。

helper `zombie.mdc.VehicleRelevancyGate` 兩個入口共用同一個判定，結果一律是原版結果的子集：
1. 原版 `isRelevantTo` 為 false ⇒ false（只縮不放；720p 的 ±64 不會被放寬）。
2. 任一 `connectArea[n]` 非 null（握手中、co-op 加入中）⇒ 原版。
3. 任一本地玩家的 `releventPos` 與車的平面距離 ≤ R（圓形，含等於）⇒ true。
4. 連線上任一本地玩家在車內（駕駛或乘客，`getVehicle() != null`）⇒ 原版（停著的車另外計數，見下方「停著的車」）。理由：車內 client 的 chunk map 中心會往行進方向前移「時速 ÷ 5」格（`IsoChunkMap.ProcessChunkPos`，時速 100 公里約 20 格），伺服器無從得知；玩家若開了「自動縮放」或「開車時平移鏡頭」選項（兩者預設關閉；`MultiTextureFBO2.update`、`PlayerCamera.java:102-142`），車內會縮到最遠、鏡頭往前偏，1920×1080 下畫面角落最遠約 71 格；AutoDrive 的前視 60–110 m 也要看到停著的車。
5. 其餘：`on` 回 false（不送、或叫 client 移除），`observe` 照原版回 true，兩者都計數。

兩個呼叫點用同一個 R、不做遲滯：如果「送」比「留」窄，留在 client 的環帶車收不到零件更新，而 `vehicle.updateFlags` 每個 tick 送完就清，漏掉的門窗變更不會補送。車再次進入 R 時走原版流程：伺服器的 Passengers `VehicleUpdate` → client `doRequest` → `VehicleFullUpdate`。兩個方法都只在伺服器執行，client 不自行重算範圍，沒有 desync。

**停著的車（只計數，2026-10-09）**：坐車照原版的代價，在同一個停車場實測是步行 108 fps、坐上車 75 fps（2026-10-09 本機實機 E2E，R=64，同一輪的相對值）。車停著時 chunk map 不前移（位移是時速 ÷ 5 再四捨五入，2.5 km/h 以下為 0 格），開車平移鏡頭也只在時速 >1 時動（`PlayerCamera.java:102`），照步行算不會多看到什麼。為了評估「停著的車照步行算」，車內分支另外計數，回傳值不變：
- 車速取 `getCurrentAbsoluteSpeedKmHour()`：伺服器收到駕駛的 `VehiclePhysicsPacket` 時寫入（`VehiclePhysicsPacket.java:94-95`），沒有遠端駕駛時讀到 0（`BaseVehicle.getCurrentSpeedKmHour`）。
- 連線上每位在車內的玩家，車速低於 1 km/h 持續 `stillSec` 秒才算停著；車一動或換車就重新計時。helper 以 `WeakHashMap<IsoPlayer, …>` 記每位玩家，只記車輛 ID、不持有車。
- 在車內的玩家全部停著時，這次 R 外判定計入 `stillSend`／`stillKeep`；已算停著的玩家又開動，計入 `stillResumes`。
- 已知偏差：被拖的車沒有駕駛，車速讀成 0，坐在裡面會被算成停著；下車再上同一台車開走也算一次 resume（略為高估）。

**開關**（需重啟）：
- `-Dmdc.vehicleRelevancy`：未設定／`2`／`observe`＝只計數、照原版（預設；未知值也是 observe）；`1`／`on`／`enforce`＝縮小；`0`／`off`＝原版。
- `-Dmdc.vehicleRelevancyRadius`：R（格），預設 64，夾在 32–160。
- `-Dmdc.vehicleRelevancyBeatSec`：心跳最短間隔（秒），預設 300，夾在 10–3600（本機量測時調短用）。
- `-Dmdc.vehicleRelevancyStillSec`：停多久才算停著（秒），預設 10，夾在 0–600；只影響停車計數。

**log**（首次判定時一行；之後每 4096 次判定看一次時間，間隔到了才印）：

```text
[MinidoracatJavaPatch][VehicleRelevancy] 首次生效 mode=observe radius=64 stillSec=10（-Dmdc.vehicleRelevancy=observe|on|off，-Dmdc.vehicleRelevancyRadius，-Dmdc.vehicleRelevancyStillSec）
[MinidoracatJavaPatch][VehicleRelevancy] mode=observe radius=64 sendOutside=<n> keepOutside=<n> passVehicle=<n> passConnectArea=<n> stillSend=<n> stillKeep=<n> stillResumes=<n> anomalies=<n>
```

- `sendOutside`：`sendVehicles` 判定「原版會送、在 R 外」的次數（每連線每台車每 100 ms 一次，所以是判定次數，不是車數）。`on` 時這些更新沒送。
- `keepOutside`：Passengers 請求判定「原版會留、在 R 外」的次數，約等於每秒每連線的 R 外車數。`on` 時每一次都是一個 `VehicleRemove`，observe 下用來估計會移除多少車。
- `passVehicle`／`passConnectArea`：在 R 外但因車內或 connectArea 照原版的次數。`anomalies` 恆應為 0。
- `stillSend`／`stillKeep`／`stillResumes`：見上方「停著的車」。`(stillSend + stillKeep) ÷ passVehicle` 是車內 R 外判定中停著的比例；`stillKeep` 約等於「停著時環帶的車 × 秒」，也就是改成照步行算後 client 少持有的車量；`stillResumes` 是開動時要整圈補回的次數。

**預期效果（推測，以正式服 `vehicles.db` 快照計算）**：上述地點原版 107 輛；圓形 R=64 剩 57 輛、R=56 剩 40 輛、R=48 剩 28 輛。依車型加權（KI5 35、KI5 拖車 12、rSemi 25、其他 4.5 µs/輛）約為原本的 54％／38％／24％。實測 5.4 ms 與車型表估算的 2.3 ms 有落差，原因未查，所以毫秒數只是推測。

**副作用**：
- 畫面：看到的世界範圍是螢幕像素 × 縮放倍率（`MultiTextureFBO2.getWidth`），在世界座標是菱形，畫面四角離角色最遠。1920×1080 約 16 格 × 縮放倍率（100% 約 16 格、最遠 250% 約 40 格）；同樣縮放下 2560×1440 最遠約 53 格、3440×1440 約 62 格、3840×2160 約 80 格（已超出原版 chunk map 的 ±72–79 格）。縮放 25%–250% 預設全部開啟（`MultiTextureFBO2.zoomLevelsDefault`、`MainOptions.lua:1426-1444`）。車在角色視線外會淡出，15 格內例外（`BaseVehicle.java:3476-3484`）。車在 R 外收到 Passengers 更新後約 0.2–1.2 秒出現，衝刺約 6–7 格/秒，所以約在 R−9 格處出現（推測）。因此步行時，R=64 在 1920×1080、2560×1440 的任何縮放下都在畫面外，3440×1440 拉到最遠、3840×2160 縮放 200% 以上時，衝刺可能在畫面四角看到車出現；R=48 在 1920×1080 最遠縮放下約有 8 格餘裕，2560×1440 以上拉到最遠就看得到（推測）。
- 流量：一台車的 `VehicleFullUpdate` 就是 `vehicle.save()`，正式服快照中位數約 10 KB、最大約 118 KB（載滿的貨櫃拖車）。單次接近時要下載的量比原版少，但在 R 邊界來回會「移除→重送」，原版不會。下車時 1 秒內移除 R 外的車；上車時一次補回環帶的車，client 解析可能卡頓（推測，要實機量）。
- 別人開的車：駛入 R 時伺服器送 `VehicleUpdate`，client 隨即要 Full，約 0.2 秒加 RTT 後出現。`VehiclePhysics` 仍以原版 ±88 轉發，client 沒有那台車時會每個物理包送一次 `VehicleRequest(1)`，伺服器只記旗標、車進入 R 時才送，不形成迴圈。
- 拖車：掛接表以 `sendToAll` 廣播，牽引車每幀 `tryReconnectToTowedVehicle`，拖車抵達後自動接回。
- 殘留風險：車剛出 R、在下一次 1 秒輪詢前又回到 R 內，這段空窗的零件變更沒送、client 也沒被移除，零件狀態可能過期到下一次該零件變化為止。原版範圍比 chunk map 寬，沒有這個空窗。
- 家族 MOD：MiniMap 的車輛圖示預設不限距離，步行時會縮到 R；AutoDrive、VehicleManager 的掃描是車內、近距離或伺服器端，不受影響。

**驗證**：
- SmokeCheck（存在理由，TIS 改即紅＝重估）：原版 `sendVehicles` 唯一 `isRelevantTo`、參數是車的 `getX／getY`、後接 `IFEQ`，方法內送 `VehicleFullUpdate`；`processServer` 唯一 `isRelevantTo` 後接 `IFNE`、再來是 `ALOAD 2` 與 `VehicleRemove`，方法內有 `SIPUSH 16384`；`isRelevantTo` 讀 `relevantRange` 兩次、不讀 `chunkGridWidth`。手術後兩個方法除了 `isRelevantTo`→helper 之外方法文字（含 frames）與原版相同、全 class 真指令數不變；兩個 class 的 `isRelevantTo` 都歸零且各只改道到自己的入口。helper 契約：兩個入口共用 `decide`，`decide` 恰呼叫原版 `isRelevantTo` 一次，並各查一次 connectArea、半徑與車內；停車判定只讀一次車速。
- `VehicleRelevancyGateTest`（observe R=64、on R=64、on R=64 stillSec=0、on R=48、on R=5 夾到 32、off，`-Xverify:all`）：真 `UdpConnection.isRelevantTo` 做原版負對照（環帶與正方形角落原版相關、89 格不相關）；R−1、恰等於 R 一律相關，`Math.nextUp(R)`、R+1、圓外正方形內的對角依模式分流；原版外一律不相關；兩個入口各自計數；車內（含分割畫面 2 號乘客）與 connectArea 照原版；分割畫面任一玩家 R 內即相關；parseMode 別名。停著的車回傳一律照原版：stillSec=0 時兩個入口各計一次、預設 10 秒時未滿不計；0.99 km/h 算停著、倒車 1.0 km/h 算在動；已算停著的車開動計一次 resume、持續在動不重複計、換到在動的車不計；分割畫面有人在動就不算停著。另外走 dist 手術後的真 `VehicleRequestPacket.processServer`：真 wire 請求、真 `VehicleRemovePacket` 寫出再解碼，R 內不移除、環帶只有 on 回 `VehicleRemove`、原版外三模式都移除、Full 請求只記旗標、車內照原版。
- 本機實機 E2E（2026-10-07，正式服 139 個 MOD 的本機複本，在車輛密集區站 20–25 秒，JFR MainThread 每幀）：off 80 fps（每幀 12.5 ms，client 持有 113 輛，`postupdate` 3.11＋`update` 1.25 ms）；on R=48 190 fps（5.2 ms，37 輛，0.81＋0.27 ms）；on R=64 137 fps（7.3 ms，57 輛，1.51＋0.49 ms）。沿同一條路步行，最大幀 off／R=48／R=64 為 119／72／96 ms，超過 50 ms 的幀 7／3／6；`anomalies=0`。
- 車內照原版的實機驗證（同一套複本，R=48）：在 56 格外圈生 6 台車，步行時 client 載入 0 台（關閉時 4 台，另 2 台關閉時也沒有載入）；坐進車後外圈載入 4 台，與關閉時相同；`passVehicle` 計數隨之增加、`anomalies=0`。另與 W54 一起開：同一處站立 198 fps（5.0 ms，37 輛），步行最大幀 68 ms。

<a id="2br"></a>
## 2br. 車輛靜止姿勢跳過（W54，client，預設 on；client 包 0.2.5）

**問題**：KI5 系列與 rSemiTruck 這類模組車的門、引擎蓋、車窗、裝甲是蒙皮（skinned）零件模型。客戶端對每台已載入的車每幀跑 `BaseVehicle.postupdate`，不分遠近、停著或看不看得到，車身與每個非 static 零件模型各呼叫一次 `updateAnimationPlayer`，後者無條件 `AnimationPlayer.Update`，整副骨架重算一次。新生成的車每台每幀：KI5 22–47 µs、rSemiTruck 車頭 32 µs，原版車 3–5 µs。2026-10-07 正式服複本 JFR（閒置、113 輛）：`postupdate` 每幀 3.76 ms，其中 `updateAnimationPlayer` 2.88 ms。零件有 `parent` 時共用 parent 的 player（窗、裝甲掛在門底下），`postupdate` 仍對每個零件模型各 Update 一次，所以同一個門的 player 每幀被算 2–3 次。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `BaseVehicle.updateAnimationPlayer(AnimationPlayer, VehiclePart)` 是 private，只在 `postupdate` 被呼叫兩次（offset 40 車身、offset 77 `models` 迴圈）。方法內唯一的 `invokevirtual AnimationPlayer.Update(F)V`（offset 44）在所有善後之前：移除播完的 track、窗 track 依 `openDelta` 設時間、沒有 track 時 `playPartAnim("Opened"/"Closed"/"ClosedToOpen")`。角色、殭屍、動物、機械介面 3D 車（`UI3DScene`）都走別的呼叫點。
- 沒在播放的 track 時間不前進（`AnimationTrack.tickCurrentTimeInternal` 讀 `isPlaying`，false 時 dt 設 0）。靜止的門窗姿勢（`animate = FALSE` 的 Opened／Closed／ClosedToOpen）每幀重算出同樣的矩陣：權重 1 的骨頭完全由 track 決定，權重 0 的骨頭保留上一次的值。
- renderer 是拉資料：`getSkinTransforms` 只在 `SkinTransformData.dirty` 時從 `modelTransforms` 重算蒙皮矩陣，不跑 Update 就沿用上一次的結果。
- 原版的怪癖：共用 player 被 Update k 次，每次都推進正在播放的 track，所以 KI5 的門開關動畫在原版是 k 倍速（MOD 的 `rate` 是在這個行為下調的）。「同一幀只 Update 一次」會讓門變慢 2–3 倍，本刀不做。

**手術**：`updateAnimationPlayer` 內唯一的 `AnimationPlayer.Update(F)V` 1:1 改道 `zombie/mdc/VehicleAnimGate.update(AnimationPlayer, float)`（3 bytes 換 3 bytes、堆疊形狀不變、frames 原樣），`expectedHits = 1`，新 ClassPatch `zombie/vehicles/BaseVehicle`。標準版與省記憶體版都含這刀，模組版本 `v3.2`。

**判定**（helper 以 `WeakHashMap<AnimationPlayer, 簽章>` 記每個 player，player 被 GC 時自動消失；池回收再用的 player 會帶 `needFirstFrame`，第一次一定照算）：
- 簽章：model、skinningData（身分）、track 數、角度與目標角度、`doBlending`，以及每條 track 的身分、clip 身分、`currentTimeValue`、`getBlendWeight()`、`getBlendFieldWeight()`、`getLayerIdx()`、`priority`、`isPlaying`／`reverse`／`looping`／`hasBoneMask()`。
- 照原版算：任一 track `isPlaying`、`isBoneTransformsNeedFirstFrame()`、`parentPlayer != null`、`updateBones == false`、`isRecording()`、沒有 track，或簽章與上一次完整計算不同。同一份簽章要連續完整算過兩次才開始跳過，讓 first-frame 與權重 <1 的混合多走一步。
- 只在第一個呼叫的執行緒（主執行緒）運作；其他執行緒照原版並計 `foreignThread`。簽章讀取拋例外時照原版並計 `anomalies`。

**抽樣比對**：每 256 次本來會跳過的呼叫抽 1 次照算，比對算前算後的 `modelTransforms`（16 個 float 逐一比，相對誤差，絕對值小於 1 時以 1 計），超過 1e-5 就本次啟動永久回原版、清空簽章表並記一行。verify 模式永遠照算，只比對與計數。

**kill switch**：`-Dmdc.vehAnimSkip=on`（預設；未設定或未知值）｜`verify`（`2`）｜`off`（`0`），需重啟。

**log**（console.txt）：

```text
[MinidoracatJavaPatch][VehicleAnimGate] active mode=on sampleEvery=256 tolerance=1.0E-5
[MinidoracatJavaPatch][VehicleAnimGate] calls=<n> computed=<n> skipped=<n> sampled=<n> mismatches=0 players=<n> foreignThread=0 anomalies=0 disabled=false
[MinidoracatJavaPatch][VehicleAnimGate] pose mismatch bone=<i> diff=<d> tracks=<n>; vanilla Update for the rest of this session calls=…
```

第一行（`mode=on`／`verify`／`off`，設了旗標時附原值）在第一台蒙皮車第一次更新時出現，off 也會印，可用來確認開關生效；統計行只在 on／verify 每 5 分鐘一行（每 4096 次呼叫檢查一次時間）。

**不做的事**：
- 同幀去重：見根因最後一點；只讓最後一次呼叫算骨頭、其他次只推進時間的版本可以保住倍速，但本刀上線後停著的車已經全部跳過，它只剩開門那一秒有用。
- `ModelInfo.getAnimationPlayer` 的查找快取（同一份 JFR 每幀 0.71 ms）：有 parent 的零件會遞迴到 parent 的 `getAnimationPlayer`，每次都 `ModelManager.getLoadedModel(檔名)`，裡面是 `ScriptManager.getModelScript` 的字串雜湊查表（`ScriptBucketCollection.getScript` 做 `contains(".")`、模組與名稱查表），`getModelInfoForPart` 的線性掃描只是比對參照、成本小得多。快取 `getLoadedModel` 的結果無法證明與原版逐次相同：Lua 重載、腳本重載、`ModelScript.loadedModel` 被清掉、`setModelVisible` 換模型都會讓結果改變，沒有單一失效訊號可掛。只快取 `getModelInfoForPart` 也不划算：`models` 是 `ArrayList`，`modCount` 在 `java.base` 裡不能讀，一個零件也可能有多個 ModelInfo（原版回第一個），驗證快取等於重掃一遍。

**守門與驗證**：
- SmokeCheck（兩個變體）：存在理由與設計前提——`updateAnimationPlayer` 是 private 且全 class 只在 `postupdate` 被呼叫 2 次、方法內恰一個 `Update(F)V` 且在 `getModelInfoForPart` 之前、`tickCurrentTimeInternal` 讀 `isPlaying`、`getSkinTransforms` 讀寫 `dirty`；手術後除了這一個呼叫之外方法文字（含 frames）與原版相同；`postupdate`、`playPartAnim` 未改動。LoadCheck：`VehicleAnimGate.update(AnimationPlayer, float)` 為 public static void。
- `VehicleAnimGateBehaviorTest`（裸 JVM，真 `AnimationPlayer`／`AnimationTrack`／`SkinningData`／`AnimationClip`；`build-client.ps1` 對兩個變體各跑 on、verify、off 三次）：合成一台 KI5 式的車（門的 player 由門、窗、裝甲共用，另有後車廂），同一組輸入跑原版（A）與改道（B），零件呼叫順序與善後照 javap 的 `updateAnimationPlayer` 與 `playPartAnim`，每幀比對 `modelTransforms`、蒙皮矩陣（逐位）與每條 track 的時間。情境：S1 靜止 300 幀；S2 搖窗後停住；S3 開門動畫（仍是 3 倍速）；S4 播完換 Opened；S5 player 還回池再配置（拿回同一物件）；S6 換 skinningData；S7 `parentPlayer` 與沒有 track；S8 `updateBones=false`；S9 就地改 clip 的關鍵影格（簽章看不到）。on 每幀 A==B 逐位相同，S9 由抽樣在 42 幀內抓到並回原版，之後每幀 A==B；verify 不跳過、本來會跳過的 2,537 次全部比對；off 每次呼叫都落到原版（N1）。負對照：同幀只 Update 一次（N2）測試抓得到門變慢；窗時間改變那幀不算（N3）測試抓得到姿勢不同。

**實機量測**（2026-10-07，同一份正式服複本、同一處車輛密集區，JFR MainThread 每幀，W54＋W55 一起）：off 75.6 fps（每幀 13.2 ms；`postupdate` 3.45 ms，其中 `updateAnimationPlayer` 2.62、`ModelInfo.getAnimationPlayer` 0.71）→ on 113 fps（8.8 ms；`postupdate` 0.78 ms，`updateAnimationPlayer` 0.15、`getAnimationPlayer` 0.53）。verify 模式在 113 台正式服車、每台再額外呼叫 1000 次 `postupdate` 下 0 次 pose mismatch；開關門動畫截圖與原版相同。

**殘留**：簽章看不到的輸入（同一個 track 物件就地換骨頭遮罩、clip 資料被改、debug 選項）會讓畫面最多停在舊姿勢 256 次跳過，由抽樣比對抓到後本次回原版。

### 2026-11-10 42.22.2 對版

`AnimationPlayer` 整個 class 未變，`Update` 掛點的 javap offset 仍是 44。`BaseVehicle.update` 新增兩段（拖車重新連結 `isWaitingToReattachTowingPartner`／`shouldAbandonReattachingTowingPartner`，以及 `isPhysicsActive`／`constraintChangedTime`），都不碰本刀掛點；原樣保留。

<a id="2bs"></a>
## 2bs. `isBoneReparented` 快速路徑（W55，client，預設 on；client 包 0.2.5）

**問題**：`AnimationPlayer.updateMultiTrackBoneTransformsInternal` 對每根骨頭呼叫一次 `isBoneReparented(int)`，原版每次都 `Integer.valueOf`、`Lambda.predicate`（從池配置）再 `PZArrayUtil.contains(reparentedBoneBindings, …)`。車輛、殭屍與多數角色的清單是空的，結果一定是 false。車輛 JFR 中它約佔 `AnimationPlayer.updateInternal` 樣本的 27%（SemiTruck 100／373、M998 94／341）。

**手術**：該方法內唯一的 `invokevirtual AnimationPlayer.isBoneReparented(I)Z`（offset 115，也是全 jar 唯一呼叫點）1:1 改道 `zombie/mdc/BoneReparentFastPath.isBoneReparented(AnimationPlayer, int)`，`expectedHits = 1`，新 ClassPatch `zombie/core/skinnedmodel/animation/AnimationPlayer`。helper 以 `MethodHandles.privateLookupIn` 取得 private final `reparentedBoneBindings` 的 VarHandle；清單為空回 false，否則呼叫原版 `isBoneReparented`（本體未改）。結果與原版逐位相同，所有走標準動畫路徑的 player 都受惠（角色、殭屍、動物、車、機械介面 3D 車）。欄位找不到時記一行並一律委派原版。

**kill switch**：`-Dmdc.boneReparentFast=off`（或 `0`）一律委派原版，需重啟。第一次用到時在 console.txt 記一行 `[MinidoracatJavaPatch][BoneReparentFastPath] active=true|false`（設了旗標時附原值）。

**守門與驗證**：
- SmokeCheck（兩個變體）：存在理由——原版 `isBoneReparented` 以 `Lambda.predicate`＋`PZArrayUtil.contains` 掃 `reparentedBoneBindings`（TIS 自己加快速路徑時轉紅＝重估撤刀），欄位是 `ArrayList`；`AnimationPlayer` 內唯一的呼叫點在這個方法；手術後除了這一個呼叫之外方法文字與原版相同；`isBoneReparented` 本體未改。LoadCheck：helper 為 public static boolean。
- `BoneReparentFastPathBehaviorTest`（兩個變體各跑 on、off）：沒有 reparent、有 reparent、池回收後清空三種狀態下每根骨頭 helper 與原版相同；60 幀真動畫（含 reparent 的 player）的 `modelTransforms` SHA-256 摘要 on 與 off 必須相同，由 `build-client.ps1` 比對。裸 JVM 微基準（只報告）：空清單時原版約 90–100 ns／次。

### 2026-11-10 42.22.2 對版

`AnimationPlayer` 整個 class 未變，`isBoneReparented` 掛點 offset 仍是 115，原樣保留；W55 摘要比對在 42.22.2 測試 jar 下照舊一致。

<a id="2bt"></a>
## 2bt. 補算等畜牧區就緒（W56，server，預設 on）

**問題（2026-10-07 玩家回報）**：牧區有很多槽、槽裡飼料和水都是滿的，玩家離線幾小時回來，牛羊飢渴卻一片黃紅，「好像結算時當成沒吃沒喝」。正式服 10-01（W49 上線）起，畜牧區整區載入時的補算（zone 路徑）明細 15,730 筆中 15,569 筆 `applied=0`，涉及 323 個畜牧區；回報的牧場每一筆都是 0。

**原因（42.21.0 反編譯＋javap）**：
- 卸載時 `IsoFeedingTrough.removeFromWorld` 把槽移出 `zone.troughs`；槽回到清單只有兩條路：建構子（新蓋的槽）與 `DesignationZoneAnimal.check()`。`check()` 開頭 `isFullyStreamed()` 為假就 return（畜牧區兩個角落格都載入才跑），同時重建地上食物與河邊格；`addToWorld` 不登記。
- 伺服器以 64×64 cell 為單位載入：`ServerMap.ServerCell.RecalcAll2` 在同一個呼叫裡依 x 遞增對 64 個 chunk 逐一 `doLoadGridsquare`；每個 chunk 先讓物件 `addToWorld`，再經 `AnimalPopulationManager.addChunkToWorld` → `AnimalManagerMain.fromWorker` 立刻呼叫 `updateStatsAway`（chunk 路徑補算）。這時槽還沒登記，補算的 `eatAndDrinkAfterMeta` 找不到槽，整段不吃不喝。
- 原版之後在 `DesignationZone.update`（每 2.5 秒）偵測到畜牧區整區載入，`doMeta` 先 `check()` 再以 zone 時數補一次——等於重複補算，但第二次吃得到槽。W42（2be）為了擋重複補算取 min(zone 時數, 動物自身離線時數)，chunk 路徑補完後動物時鐘已到現在，第二次就變 0 小時。所以「吃不到槽」是補丁讓它浮現：原版靠重複補算才餵飽。
- 本機 MP E2E（W56 之前的 dist）：牛群飢渴設 0.5、離開讓 chunk 卸載、撥快 10 小時再回來，槽所在格載入當下 `zone.troughs` 登記 0 個；出貨組態與 `-Dmdc.animalOwnClock=0` 回來後停在 0.56／0.61、槽沒動；`-Dmdc.animalCatchUpCap=0`（原版時數）+1 秒吃到 0.05。

**手術**（共 5 個命中點；新 ClassPatch ×3，`IsoAnimal` 併入既有 ClassPatch）：
- `IsoWorld.update` 內唯一的 `DesignationZone.update()`（javap offset 52）改道 `AnimalAwayProbe.zoneUpdate`。
- `AnimalPopulationManager.removeChunkFromWorld` 內唯一的 `IsoAnimal.unloaded()`（offset 133）改道 `AnimalAwayProbe.unloaded`。
- `IsoFeedingTrough.addToWorld` 兩個 `checkOverlayAfterAnimalEat()`（offset 40 副槽找到的主槽、45 主槽）改道 `AnimalAwayProbe.troughAddedToWorld`。
- `IsoAnimal.removeFromWorld` 頭部 headCall `AnimalAwayProbe.leavingWorld`。

**行為**（helper 在既有的 `zombie.mdc.AnimalAwayProbe`，延後條目是 `AnimalAwayProbe$Deferred`）：
1. **延後**：chunk 路徑上有自身時鐘、不是野生、站在畜牧區內的動物，照 W49 算好時數後不當場補算，設 `fromMeta=true` 並排隊。原版 `updateInternal` 開頭 `fromMeta` 為真就整段 return，所以延後期間動物凍結，也不會刷新時鐘。畜牧區外、野生、沒有時鐘紀錄的照舊當場補。
2. **排空**：`zoneUpdate` 先照原版 `DesignationZone.update()`，再（finally）處理佇列。一筆就緒的條件：動物所在畜牧區與所有相連畜牧區涵蓋的 chunk 都已載入（`getChunkForGridSquare`，伺服器走 `ServerMap`）；或延後超過 `-Dmdc.animalCatchUpDeferMs`（預設 10000）。就緒的那些先對涉及的畜牧區各 `check()` 一次，再依延後順序把時鐘還原成延後當下的值、以記下的時數補算。伺服器每幀先 `ServerMap.preupdate`（cell 載入）再 `IsoWorld.update`，所以整個 cell 內的畜牧區同一幀就補完。
3. **一致性**：zone 路徑（`doMeta`）略過延後中的動物，避免同一段時間補兩次；直接呼叫（拖車 Lua、管理員指令，`entryHours`）接手時取消延後；延後中被 chunk 卸載時，原版 `unloaded()` 把時鐘寫成現在，helper 再還原成延後當下的值，下次載入從頭補（凍結期間沒有模擬）；延後中要離開世界（抱起、放進拖車、`remove()`）時在 `removeFromWorld` 頭部當場補完（`IsoChunk.removeFromWorld` 先交給 `AnimalPopulationManager` 才逐一 `removeFromWorld`，卸載走不到這裡）；補算對象跟著 `AnimalData.parent`（放下時原版 `copyFrom` 換新物件、共用同一份資料）；延後中死亡的不補。
4. **存檔**：`MdcAnimalSave.clockToWrite`（W49-A3）原本對世界中的動物寫存檔當下；延後中的動物（`fromMeta` 為真）改寫自身時鐘，存檔後重啟不會丟掉那段離線時間。
5. **槽登記**：`troughAddedToWorld` 先 `checkZone()`（原版建構子用的同一個登記）再呼叫原方法；畜牧區只載入一部分（例如跨 server cell、另一側沒載入）時，已載入的槽也看得到，活動物的 AI 同樣受惠。登記失敗只計數，不影響載入。
6. **例外**：排空時 `check()` 或補算丟 RuntimeException 只計數、不外拋（不讓 `IsoWorld.update` 中斷），動物一律解凍；補算中途失敗時記一行（補到哪個時鐘、還差幾小時），剩下的時數與原版在 `fromWorker` 拋出時一樣不補。

**開關**（需重啟）：`-Dmdc.animalCatchUpDefer=0` 停用延後（依賴 W49，`-Dmdc.animalOwnClock=0`／`-Dmdc.animalCatchUpCap=0` 時一併停用）；`-Dmdc.troughZoneRegister=0` 停用槽登記；`-Dmdc.animalCatchUpDeferMs` 等待上限（毫秒）。

**log**：`[AnimalAwayProbe]` 心跳追加 `deferred`（排隊）、`deferDrained`（補完）、`deferTimeouts`（逾時才補）、`deferUnloaded`、`deferDead`、`deferZoneSkips`、`deferDirect`、`deferLeaving`、`deferTransferred`、`deferFailures`、`deferPending`、`maxDeferMs`、`zoneRefreshes`、`defer`、`troughRegister`；逾時才補的那筆另記 `source=chunk-timeout` 明細。`maxDeferMs` 平時是幾十毫秒；開機後第一位玩家進場時會到 1–3 分鐘：`PauseEmpty=true` 時，玩家還沒進入世界前伺服器暫停、不跑 `IsoWorld.update`，排空跟著停，這段期間世界本身也沒有前進。`deferTimeouts` 來自跨 64 格 server cell 邊界（或與這種畜牧區相連）、只載入一側的牧場。

**限制**：畜牧區一直只載入一部分時，逾時後只用已載入的槽補算；沒載入那一側的槽、河與地上食物用不到（活動物同樣走不到）。部分載入時河邊格與地上食物不重建，屬原版 `isFullyStreamed` 閘（待裁定，見 open-issues）。

**驗證**：
- SmokeCheck（存在理由，TIS 修好即紅＝重估）：槽 `removeFromWorld` 移出 `zone.troughs`、`addToWorld` 不登記、`checkZone` 全 jar 恰 2 處且都在建構子；`check()` 開頭 `isFullyStreamed()` 為假即 return、之後才碰三個清單；`updateInternal` 開頭 `fromMeta`→return，`IsoAnimal.update` 在其外不碰時鐘、`AnimalData.update` 全 jar 恰 1 處；`fromWorker` 先設 `fromMeta` 再補算；`unloaded()` 一開始把時鐘寫成現在、全 jar 恰 2 處；`IsoChunk.removeFromWorld` 先交給 `AnimalPopulationManager` 才逐一 `removeFromWorld`；`DesignationZone.update()` 全 jar 恰 1 處。手術後各方法除了改道／頭部兩條指令外文字（含 frames）與原版相同，三個新 class 其餘方法逐字不變。
- `AnimalCatchUpDeferTest`（on、nodefer、noown、notrough、deferms0）：真 `DesignationZoneAnimal`（`getZoneF`／`getAllDZones` 走原版）配替身動物。on：排隊並凍結、重複 chunk 路徑不重排、zone 路徑略過、相連區未全部載入就等、就緒後先重建再補（補算當下看得到槽、從延後當下的時鐘起算）、同批共用畜牧區只重建一次並依順序補、逾時照補、延後中卸載還原時鐘、死亡不補、直接呼叫接手、畜牧區外／野生／無時鐘當場補、重建與補算例外不外拋且解凍、離開世界當場補、換成新物件時補在新物件。nodefer／noown 是原版負對照：chunk 路徑補算時看不到槽，之後 zone 路徑被截成 0 小時。deferms0 走正式入口 `zoneUpdate`。槽登記用真 `checkZone`。`MdcAnimalSaveTest` 四組態：延後中的動物在 objectList 也寫自身時鐘（noown 寫存檔當下）。
- 本機實機 MP E2E（42.21.0 dedicated server，dist 放 classpath 最前；三頭牛、飼料槽＋水槽、飢渴設 0.5、離開卸載後撥快 10 小時再回來；每種組態各跑兩輪）：

| 組態 | 牧場 | 回來第一筆 飢餓／口渴（兩輪） | 結果 |
|---|---|---|---|
| 出貨 | 8×8 一個 chunk | 0.044–0.056／0.088–0.097 | 第一筆就吃到；`maxDeferMs` 15、24 |
| 出貨 | 16×8 跨兩個 chunk，牛在 x 較小、槽在 x 較大的 chunk | 0.046–0.054／0.000–0.097 | 第一筆就吃到；`maxDeferMs` 22、21 |
| `animalCatchUpDefer=0` | 同上跨 chunk | 0.538–0.562／0.600–0.614 | 挨餓（槽在牛補算之後才進世界） |
| `animalCatchUpDefer=0` | 8×8 一個 chunk | 0.046–0.055／0.000–0.094 | 吃到（同 chunk 只靠槽登記就夠） |

  槽所在格載入當下 `zone.troughs` 登記數從 0 變成 1、2（槽登記生效）；八輪 `anomalies=0`、`deferTimeouts=0`。

**上線驗收（2026-10-08 17:58）**：10-08 03:45 MOD 更新重啟時套用（job 狀態 `APPLIED`、03:46 起的 session 橫幅即為新版，舊的 123 個 class 封存在 job 的 `state/`；之後每次開服 `[mdc-javagate] OK: 127`）。之後六個 session（重啟都是 MOD 更新或定時重啟，沒有當機）橫幅都是 `server patch ffed4ff`，127 個 loose class 逐檔 SHA 與 manifest 相符，零 linkage 錯誤，各刀心跳 `anomalies` 都是 0；`deferFailures`、`delegateFailures` 都是 0。各 session 最後一筆心跳合計延後 20,342 筆、補完 20,259 筆（逾時才補 1,308 筆）、延後中卸載 71 筆。`maxDeferMs` 57–181 秒都出在開機後第一位玩家進場（見上段），逾時集中在跨 server cell 邊界的牧場。補算後 2 秒內死亡、飢或渴 ≥0.8 的家畜：畜牧區內從 227／644（35%，10-04 起 41 個 session）降到 2／62（3%）；畜牧區外（W56 不處理）47% 與 44% 不變。同一幀連續補算的最長耗時 240–702 ms，與之前 11–790 ms 同範圍；看門狗記到的凍結都在關服。

**2026-11-10 42.22.2 對版**：延後邏輯不變，入口從 `fromWorker` 的 `updateStatsAway` 改成 2au 的 `chunkCatchUp`。42.22.2 原版也把畜牧區內新載入的動物設 `fromMeta=true` 等 doMeta，但畜牧區已在串流中時 doMeta 可能不會再跑，動物可能一直凍結（推測，未實測；驗證：讓畜牧區一角留在玩家範圍內，卸載再載入另一角的 chunk，看動物 `fromMeta` 是否一直是 true）；有自身時鐘的動物由 W56 的延後與逾時補算照舊處理。SmokeCheck 的 fromWorker 前提改釘 `INSTANCEOF DesignationZoneAnimal`→`fromMeta` 在 `getAdvancedAnimator` 之前；`AnimalCatchUpDeferTest` 改呼 `chunkCatchUp`，新增自身時鐘關閉的 42.22 原版對照（chunk 不補、畜牧區補 30 小時時看得到槽）。

<a id="2bu"></a>
## 2bu. 自建房 chunk 載入斷線（W57，client，預設 on；client 包 0.2.6）

**症狀**（2026-10-09 玩家回報；官方 bug report [102213](https://theindiestone.com/forums/topic/102213-title-b4221-nullpointerexception-in-isoroomhaslightswitches-roomdef-is-null-when-loading-chunks-in-player-built-areas/) 是另一位 MP 玩家回報的同一問題）：跨 chunk 走進有自建房的區域時，右下角跳錯、畫面一黑、被斷線送回主選單；同一區時好時壞。玩家的 client log（42.21.0 `4a0e9546ec`）只有一條例外：`NullPointerException: Cannot read field "objects" because "this.def" is null at IsoRoom.hasLightSwitches(IsoRoom.java:604)`，往上是 `IsoLightSwitch.chunkLoaded(IsoLightSwitch.java:879)` ← `IsoChunk.loadInMainThread(IsoChunk.java:2930)` ← `IsoChunkMap.updateInternal`。`IngameState.updateInternal` 的 catch 接住後停掉 `WorldStreamer`、存檔、`doDisconnect("crash")`。

**根因**（javap 對 42.21.0 jar `e1a69eb7`；LineNumberTable：IsoRoom 604＝offset 12–27 的 `getfield def`→`getfield RoomDef.objects`，IsoLightSwitch 879＝offset 61–82，含 `hasLightSwitches`，IsoChunk 2930＝`loadInMainThread` offset 1862–1863 的 `IsoLightSwitch.chunkLoaded`）：
- 格子在 World Streamer 執行緒反序列化 chunk 時就綁房間：`IsoChunk.LoadFromDiskOrBufferInternal` 唯一的 `IsoGridSquare.setRoomID`（offset 880）經 `IsoChunk.getRoom`、`IsoMetaGrid.getRoomByID` 取得或建立 `IsoMetaCell.isoRooms` 裡的 IsoRoom。之後 chunk 進 `IsoChunk.loadGridSquare` 佇列；主執行緒的 `IsoChunkMap.updateInternal` 每幀只取有限數量，`setChunkDirect` 放進 ChunkMap 後才 `doLoadGridsquare` → `loadInMainThread`。
- 在這段空窗裡，只要同一個或相鄰 cell（256×256 格）的 IsoRegions 有變更（有人蓋、拆或打壞牆、地板、門、圍籬；server 把區域變更廣播給所有連線），client 主執行緒的 `IsoRegions.update` → `DataRoot.clientProcessBuildings` → `WorldRegionToMetaGrid.clientProcessBuildings` 就把這些 cell 的**所有** user-defined building 拆掉重建：`removeIsoRoom` → `IsoRoom.clear()` 把 def 設成 null、清空 lightSwitches。重建後的 `updateSquares` 只走 `IsoCell.getChunkMap(i).getChunk(x, y)`；佇列裡的 chunk 不在 ChunkMap，格子仍指向被清空的 IsoRoom（roomId 不是 -1，`getRoom()` 照樣回它）。
- `loadInMainThread` 的 `IsoLightSwitch.chunkLoaded` 對每個有房間的格子呼叫 `hasLightSwitches()`：lightSwitches 已空，接著讀 `def.objects` 就 NPE；有開關時下一步的 `createLights(room.def.lightsActive)` 也一樣。所以只要有一格指向被清空的房間，原版一定斷線。
- 只有自建房會遇到：預製建築不會被 `clientProcessBuildings` 拆掉。時好時壞是因為要剛好在空窗內遇到重建；移動時排隊的 chunk 越多，空窗越長。
- 與 R1（[101035](https://theindiestone.com/forums/topic/101035-42204-mp-client-kicked-to-main-menu-isometacellisorooms-hashmap-raced-between-main-loop-and-world-streamer-thread-aioobe-in-recalculatebuildingandroomids/)，42.20.4 `isoRooms` HashMap 並行存取的 AIOOBE）同一個上游缺陷：主執行緒重建 metagrid 時沒有和 World Streamer 協調。R1 是兩個執行緒同時寫同一個 HashMap，這次是交接中的 chunk 拿到已被清空的房間。

**手術**：`IsoChunk.loadInMainThread()V` 內唯一的 `invokestatic IsoLightSwitch.chunkLoaded(IsoChunk)V`（offset 1863）1:1 改道 `invokestatic zombie/mdc/StaleRoomGuard.chunkLoaded(IsoChunk)V`（描述子相同、3 bytes 換 3 bytes、frames 原樣），`expectedHits = 1`，新 ClassPatch `zombie/iso/IsoChunk`。另一個呼叫點 `recalcNeighboursNow`（@Deprecated，jar 內沒有呼叫者）不動。helper 先用與原版 `chunkLoaded` 相同的走訪，數出房間 def 為 null 的格子：
- 沒有：直接呼叫原版 `IsoLightSwitch.chunkLoaded`，結果逐位相同。
- 有（原版必定 NPE）：以 `MethodHandles.privateLookupIn` 取得 `WorldRegionToMetaGrid` 的 `lambda$updateSquares$0`、`$1`。這兩個 private static 方法是 `updateSquares` 交給 `forEachSquare` 的逐格邏輯：前者重新 `setRoomID`、設 `roofHideBuilding`、建房間燈並登記到 cell、標毒氣、把格子上的開關掛到房間；後者設 `associatedBuilding`、`RecalcProperties`、通知尋路。helper 依原版 `forEachSquare` 的順序對這個 chunk 的格子各跑一遍，再做 `updateSquares` 對每個更新 chunk 的收尾：`invalidateRenderChunkLevels(2112L)`、`getCutawayData().invalidateAll()`、`checkLightingLater_AllPlayers_AllLevels()`，最後呼叫原版 `chunkLoaded`。這等於補上原版漏掉的「重建後重綁這個 chunk」，狀態與「重建時這個 chunk 已在 ChunkMap 裡」相同。此時 chunk 還沒交給尋路（`addChunkToWorld` 在 `doLoadGridsquare` 後段），`PolygonalMap2.squareChanged` 對它不做事：原生尋路以 `loadedBits` 擋掉，Java 版查不到 chunk 就略過。

**kill switch**：`-Dmdc.staleRoomHeal=off`（或 `0`）一律直接呼叫原版，需重啟。第一次載入 chunk 時在 console.txt 記一行 `[MinidoracatJavaPatch][StaleRoomGuard] active=true|false`（設了旗標時附原值）；每次補綁記一行 `chunk <wx>,<wy>: <N> squares pointed to a cleared IsoRoom; rebound like WorldRegionToMetaGrid.updateSquares (#<n>)`，每次啟動最多 20 行。

**不處理**：R1 的 HashMap 並行存取（client 包 0.2.9 起由 W68 處理，見 [2cd](#2cd)）；格子原本沒有房間、重建後才有的情況（不會當機，要等下一次重建或重新載入，原版對已載入的 chunk 也是這樣）；`IsoLightSwitch.load` 在 streamer 執行緒讀到正在被清空的房間（另一個時間點，沒有回報）。

**守門與驗證**：
- SmokeCheck（兩個變體）：存在理由——`LoadFromDiskOrBufferInternal` 恰一個 `setRoomID`、`IsoRoom.clear` 把 def 設成 null、`hasLightSwitches` 讀 `def.objects` 前沒有 null 檢查（TIS 改了任一處就轉紅＝重估撤刀）；helper 依賴——`updateSquares` 只走 `IsoChunkMap.getChunk`，依序以 static `lambda$updateSquares$0`（含 `setRoomID`）、`$1`（含 `RecalcProperties`）呼叫 `forEachSquare`，收尾的 `2112L`、cutaway、lighting 各一，helper 的 `RENDER_DIRTY_FLAGS` 與原版常數相同；手術後 `loadInMainThread` 除了這一個呼叫之外文字（含 frames）與原版相同；負對照 `recalcNeighboursNow` 未改動。LoadCheck：helper 為 public static void。
- `StaleRoomGuardBehaviorTest`（兩個變體各跑 on、off）：真 `IsoMetaGrid` 一個 cell（IsoMetaCell／IsoMetaChunk 的房間查詢、`getRoomByID` 建出的 IsoRoom 與 IsoBuilding）、真 `IsoChunk`／`IsoGridSquare` 建構子，只有 IsoWorld、IsoCell、IsoMetaGrid 以 Unsafe 配置。原版負對照：16 格綁在已 `clear()` 的房間，原版 `chunkLoaded` 拋出與玩家 log 一字不差的 NPE。沒有過期格子時 helper 與原版逐項相同。on：房間被重建——不拋例外、16 格改綁新的 IsoRoom、室內不是 exterior 而室外是、`associatedBuilding` 指向新建築、玩家擺的開關掛到新房間、房間燈登記到 chunk 與 cell；房間被拆掉——不拋例外、64 格都沒有房間且是 exterior。off：`active=false`，過期格子照原版拋同一個 NPE。
- 實機重現與驗證（2026-10-09，本機 SP `-debug`，關殭屍）：起點 14322,4969（原版 Trailer3 蓋房示範的地點），在周圍 20–50 格蓋 8 間 3×3 封閉、z=1 鋪地板當屋頂的自建房，各在不同 chunk；每輪傳送到約 4000 格外、等 6 秒再傳回，接著 8 秒內每個 tick 在起點旁拆／放一面牆。Steam 原版（沒有任何 loose class）兩輪都在第一次傳回時拋出與玩家 log 逐行相同的 NPE（`IsoRoom.java:604` ← `IsoLightSwitch.java:879` ← `IsoChunk.java:2930` ← `IsoChunkMap.updateInternal`）並退回主選單。client 包 0.2.6（`client v3.3(b932af1)`，標準版，以安裝器裝在遊戲本體的 hardlink 複本）跑完 12 輪零例外，8 間房始終都認得；第一、二次傳回就記到 20 次補綁（每次啟動的記錄上限），每次 3–9 格。另一輪在進世界前視窗被關掉，未計。

**退場**：官方修好後 SmokeCheck 的存在理由會轉紅，屆時從 `PatchConfig.client()` 移除本刀，並刪除 helper 與測試。

### 2026-11-10 42.22.2 對版

`IsoChunk.loadInMainThread` 唯一的差別是 `getObjects` 回傳型別從 `PZArrayList` 改成 `List`，`IsoLightSwitch.chunkLoaded` 呼叫點從 offset 1863 移到 1895，指令本身不變；`RoomDef.getIsoRoom`、`IsoChunk.getRoom` 未變。官方沒修 roomDef 為 null 的路徑，原樣保留。

<a id="2bv"></a>
## 2bv. SyncIsoObject 洪流觀測（W58，server，純觀測）

**為什麼要記**：2026-10-11 正式服 console 在 01:40 與 01:42 兩個時段共印了 163 次 `Packets limit has exceeded for SyncIsoObject`（`MaxPacketsPerSecond=1000`，代表單一連線 1 秒內送超過 1000 包），同時段某基地附近兩位玩家的客戶端卡到 1 FPS 以下。原版這行警告（`PacketsCache.isLimitExceeded`）不記是哪條連線，抓不到送的人，也看不出是哪個物件。伺服器收到 SyncIsoObject 後，`IsoObject.syncIsoObject` 的 bRemote 分支會不分距離轉送給其他所有連線（`IsoObject.java:910-921`），一位玩家的洪流會變成全服每條連線各收一份。

**手術**：`GameServer.receiveSyncIsoObject(ByteBufferReader, UdpConnection, short)` 內唯一的 `invokevirtual IsoObject.syncIsoObject(ZBLUdpConnection;LByteBufferReader;)V`（offset 115，前面是 `sq.getObjects().get(index)` 與 `checkcast IsoObject`）1:1 改道 `invokestatic zombie/mdc/SyncIsoObjectProbe.syncIsoObject`（receiver 變第一參數），`expectedHits = 1`，掛在既有的 GameServer ClassPatch 上。這個方法在主執行緒的 `mainLoopDealWithNetData` 派送。javap 語境見 `docs/specs/zombie_network_GameServer.json`。helper 先在 try 內記帳，再在 try 外照原樣呼叫原方法，回傳與例外都與原版相同：
- 每條連線（connected GUID）一個 1 秒視窗：視窗過期後的第一包重新起算。同一視窗第 201 包（門檻 200）計一次 flood 並印一行；同一連線 10 秒內的下一次 flood 只計 `suppressed`，下一行帶上這段期間的數目。
- 每 5 分鐘一行 beat（首次呼叫立即印首次生效行），同時清掉 60 秒沒送封包的連線。
- 熱路徑不配置物件（新連線與 log 除外）；簿記例外只計 `anomalies`。

```text
[MinidoracatJavaPatch][SyncIsoObjectProbe] flood#<n> player=<帳號> steamId=<id> guid=<guid> packets=201 windowMs=<ms> rate=<包/秒>/s obj=<class> sprite=<名稱|?> at=<x>,<y>,<z> state=<byte> first=<class> sprite=<名稱|?> at=<x>,<y>,<z> sameAsFirst=<n>/201 suppressed=<n>
[MinidoracatJavaPatch][SyncIsoObjectProbe] beat calls=<n> floods=<n> logged=<n> suppressed=<n> maxWindow=<這 5 分鐘單一視窗最大包數> maxPlayer=<帳號> tracked=<連線數> anomalies=<n>
```

`obj` 是越過門檻的那一包，`first` 是這個視窗的第一包；`sameAsFirst` 是視窗內有幾包打在第一包的同一個物件上（接近 201 就是同一個物件在洪流）。`windowMs` 是主執行緒處理第一包到第 201 包經過的毫秒，`rate` 由它換算；同一幀排隊的封包會一起處理，`windowMs` 接近 0 時 `rate` 只代表一幀內就收到 201 包。`maxWindow` 也算沒越過門檻的連線，可看出平常的峰值。

**kill switch**：`-Dmdc.syncIsoObjectProbe=0|off`（預設開；改道仍在，只呼叫原方法，不記也不印），需重啟。

**部署**：manifest 新增 `zombie/mdc/SyncIsoObjectProbe.class` 與 `SyncIsoObjectProbe$Conn.class`（128 → 130 個 class），`GameServer.class` 換成多一個命中點的版本。manifest 只增不減，不必先卸載：用延後生效流程 stage＋arm（不手動重啟），下一次排程重啟時切換。上線後先確認橫幅指紋是新版、`[mdc-javagate] OK: 130`，再看 console 出現首次生效行。

**判讀**：出現 `Packets limit has exceeded for SyncIsoObject` 時，同一秒附近的 flood 行就是來源連線與物件；拿 `obj`／`first` 的 class、sprite 與座標到現場看是什麼物件、誰在操作。門檻 200 遠低於原版的 1000，警告之前就會先記到。

**未做**：不擋包、不限速、不改轉送範圍；等抓到來源與物件再決定修哪裡。門的回送迴圈後來另做 W110（[2dr](#2dr)），掛在同一個 helper 裡、原方法之前，和這支的開關互相獨立。

**守門與驗證**：
- SmokeCheck：原版 `receiveSyncIsoObject` 恰一個 `IsoObject.syncIsoObject`，且是 GameServer 全 class 唯一；手術後方法文字（含 frames）只差這一個呼叫；helper 內原方法恰呼叫一次。
- `SyncIsoObjectProbeTest`（on、off 兩個 JVM）：原版負對照——直接呼叫原方法（未改道的路徑）不記帳、不印；200 包不算 flood、第 201 包恰一行且欄位齊全（帳號、steamId、guid、物件與第一包物件、`sameAsFirst=150/201`）；同一視窗不重複計；10 秒內的下一次 flood 只計 suppressed，10 秒後再印並帶上 `suppressed=1`；另一條連線各自計數；beat 帶最大視窗與玩家、清掉閒置連線；log 時讀 sprite 拋例外只計 `anomalies`、原方法照常呼叫；原方法拋出的例外原樣上拋；`connection=null` 照常呼叫。off：原方法每包一次、不記帳、整個 JVM 零 log 行。

**2026-11-10 42.22.2 對版**：保留。`receiveSyncIsoObject` 的改道點語境不變（差異只有 `getObjects()` 改回傳 `List`）；`IsoObject.syncIsoObject(ZBLUdpConnection;LByteBufferReader;)V` 簽名不變，本體只把連線多傳給新的 `syncIsoObjectReceive(ByteBufferReader, UdpConnection)`，helper 原樣呼叫它。`SyncIsoObjectProbeTest` on／off 通過。

<a id="2bw"></a>
## 2bw. 世界地圖隊友點錯位（W59，server，預設 on）

**症狀**（2026-10-12 正式服 42.21.0，`MapRemotePlayerVisibility=2`，只顯示同陣營或同安全屋）：伺服器重啟後，同陣營的兩位一般玩家幾乎同時上線，出生點相距約 12 格，一進遊戲就在彼此畫面上。Player-A 的小地圖和世界地圖都看不到 Player-B，Player-B 卻看得到 Player-A。已排除：地圖 MOD 的圖層開關（引擎畫的本機名牌和隊友點綁同一個設定，名牌有畫）、其他 MOD、伺服器可見規則（`shouldSendWorldMapPlayerPosition` 比對兩人的 Faction，兩個方向結果相同）、偽裝與隱形。看不到客戶端內部狀態，所以根因是推論；機制可以從反編譯完整推出，並在行為測試裡用真程式重現。

**原版機制**（42.21.0 反編譯＋javap）：
- 隊友點由引擎畫：`UIWorldMap.renderRemotePlayers` → `shouldShowRemotePlayer` 的第一個檢查是 `WorldMapRemotePlayer.hasFullData()`，只有 `setFullData` 會把它設成 true。
- 伺服器每秒對每條連線送 `WorldMapPlayerPosition`（`isFullUpdate=false`：onlineId、changeCount、x、y）。客戶端 `GameClient.receiveWorldMapPlayerPosition` 只在本機條目的計數和收到的值不同時回送索取；伺服器 `receiveWorldMapPlayerPosition` 回完整資料（`isFullUpdate=true`），客戶端 `setFullData` 之後才有 `hasFullData`。這個封包型別是 `UNRELIABLE_SEQUENCED`，索取或回覆掉了都不會重送。
- 客戶端每幀 `IsoGameCharacter.renderlast` → `updateUserName` → `IsoPlayer.resetDisplayName` → `WorldMapRemotePlayer.setPlayer`；`setPlayer` 只要有欄位不同就 `changeCount++`，不碰 `hasFullData`。新條目是 0，畫面上有這位隊友時第一幀就被推到 1。
- 伺服器條目第一次 `setPlayer` 後是 1，之後沒有改名、改身分、隱形或偽裝就一直是 1。onlineId 每次開機重新分配，所以重啟後每個條目都從 1 開始。
- 結果：條目剛建立時只要掉一包，客戶端被第一幀推到 1，剛好等於伺服器的 1，從此不再索取，這位隊友在這位玩家的大小地圖都不畫。要等條目被刪掉（遠端玩家 5 秒沒更新的逾時、PlayerTimeout）或伺服器端計數改變才恢復。單向是因為只有一個方向掉了封包。

**手術**：GameServer 全 class 恰 2 個 `invokevirtual WorldMapRemotePlayer.getChangeCount()S`，下一條都是 `ByteBufferWriter.putShort(S)V`：`sendWorldMapPlayerPosition(UdpConnection)` offset 139（前面是 `aload 4`）與 `receiveWorldMapPlayerPosition(ByteBufferReader, UdpConnection, short)` offset 174（前面是 `aload 7`）。兩處 1:1 改道 `invokestatic zombie/mdc/WorldMapChangeCount.getChangeCount(WorldMapRemotePlayer)S`，各自 `expectedHits = 1`，掛在既有的 GameServer ClassPatch 上；javap 語境見 `docs/specs/zombie_network_GameServer.json`。helper 回傳 `BASE + 2 × 原計數`（轉成 short），`BASE` 是每次開機隨機選的偶數，範圍 1024–16382。伺服器條目本身的計數不動，伺服器也從不讀客戶端的計數。

**為什麼這樣就夠**：客戶端還沒拿到完整資料時，本機值是條目建立後 `setPlayer` 偵測到的欄位變化次數，通常是 1；伺服器送出的值是偶數，原計數 8192 以內至少 1024。兩邊不會相等，客戶端每秒重新索取，直到回覆送達。拿到之後本機值等於送出值，之後的相等條件與原版相同。附帶效果：客戶端本機的 +1 不會再剛好等於伺服器下一次的計數，伺服器端的變化不會被漏掉。

**流量**：和原版相同。畫面上的隊友原版就每秒重新索取一次（伺服器送 accessLevel `None`，客戶端的角色名是 `user`，每次拿到資料後下一幀 `setPlayer` 都會 +1），改了以後一樣；畫面外的隊友拿到資料後計數相等，不再索取。只有原本會卡住的條目多出每秒一次索取，直到拿到資料為止。

**kill switch**：`-Dmdc.worldMapChangeCount=0|off`（預設開）回傳原值，送出的 wire 與原版相同，需重啟。第一次送出時在 console 記一行 `[MinidoracatJavaPatch][WorldMapChangeCount] 首次生效 base=<BASE>（-Dmdc.worldMapChangeCount=0|off 回原版）`。

**部署**：只改伺服器，玩家不用裝任何東西。manifest 新增 `zombie/mdc/WorldMapChangeCount.class`（130 → 131 個 class），`GameServer.class` 換成多兩個命中點的版本。manifest 只增不減，不必先卸載：用延後生效流程 stage＋arm，下一次排程重啟時切換。上線後確認橫幅指紋是新版、`[mdc-javagate] OK: 131`，有玩家看得到別人之後 console 出現首次生效行。

**守門與驗證**：
- SmokeCheck：存在理由——原版 GameServer 恰 2 個 `getChangeCount`（兩個送出方法各 1，下一條都是 `putShort`），GameClient 只在 `receiveWorldMapPlayerPosition` 讀 1 次（TIS 改了比較方式就轉紅，屆時重估）；手術後兩個方法文字（含 frames）只差這個呼叫、GameServer 不再直接讀計數；helper 內原計數恰讀一次。
- `WorldMapChangeCountTest`（on、off 兩個 JVM）：伺服器端跑手術後的真 `GameServer.sendWorldMapPlayerPosition(UdpConnection)` 與 `receiveWorldMapPlayerPosition`，客戶端跑真 `GameClient.receiveWorldMapPlayerPosition`；封包由真 writer 與 `PacketType` 寫進只覆寫 buffer 端點的連線，由測試決定送達或丟掉，客戶端每幀直接呼叫真 `setPlayer`。掉一次回覆、掉一次索取兩種情境：原版負對照（兩種模式都跑，餵原版計數的位置包）與 off 之後 10 秒都不索取、`hasFullData` 一直是 false，重現症狀；on 每秒索取，回覆送達後 `hasFullData=true`。沒掉包時畫面上 10 秒索取 10 次、畫面外 0 次，兩種模式相同。伺服器條目計數不被改；原計數 0–8192 的送出值都是至少 1024 的偶數；off 送原值、零 log 行。

<a id="2bx"></a>
## 2bx. 動物遺失／複製觀測（W60，server，觀測）

**為什麼要記**：2026-10-13 一位玩家回報雞舍裡原本有 4 隻公雞，搬走一隻後回來只剩 2 隻。存檔顯示這 4 隻是同一隻公雞的複製體（同一個 animalId，從 10-08 起 1 隻慢慢變成 4 隻），搬走後總數少了一隻，沒有死亡紀錄，也不在背包或附近的車上。全服 apop 另有 15 群、61 隻同 ID 複製體。伺服器 Animal log 等級是 Warning，原版會刪除或丟失動物的幾條路徑都不留紀錄，看不出是哪一條。

**原版機制**（42.21.0 反編譯＋javap）：
- **放下動物**：`IsoGridSquare.AddWorldInventoryItem` 遇到 `AnimalInventoryItem` 時新建 `IsoAnimal`、`copyFrom` 手上的動物，再以手上動物的 onlineID 查 `AnimalInstanceManager`；查到的「前持有者」只要不是新動物，就 `removeFromWorld`、`removeFromSquare`、從管理器移除（`IsoGridSquare.java:6082-6097`）。伺服器上從雞舍 chunk 載入的動物用 `IsoAnimal(IsoCell)` 建構（不走 `init`，不配 onlineID），`IsoAnimal.load` 只在客戶端設定 onlineID（`IsoAnimal.java:1495-1500`），所以 onlineID 停在 `IsoPlayer` 的欄位預設值 1（`IsoPlayer.java:334`）。從雞舍抓起再放下時，查到的是當下持有這個 ID 的別隻動物，牠被移出世界、之後不再存檔。這是推論，還沒有實際抓到。
- **chunk 卸載後立刻重載**：`ServerChunkLoader$LoaderThread` 對每個 chunk 先 `saveNow(wx, wy)` 再 `LoadChunk`。`saveNow` 只處理還在存檔佇列裡的工作（`ServerChunkLoader.java:490-511`），存檔執行緒已經取走、正在寫的那份不在佇列裡，載入可能讀到舊檔或寫到一半的檔。雞舍內的動物跟著 chunk 存，舍外的在 APM 記憶體：讀到舊雞舍時，同一隻會同時出現在雞舍和舍外（複製），或兩邊都沒有（消失）。
  42.22.2 已由原版修掉，這條的觀測已退役，見本節最後的對版紀錄。
- **長大**：`AnimalData.grow` 先讓新動物沿用舊 animalId，再 `checkForChickenpocalypse`：±4 格內有別隻同 ID 的動物就刪掉長大前的動物，grow 接著刪掉新動物（`AnimalData.java:1406-1444`、`IsoAnimal.java:275-296`），只印 `DebugType.Animal.println`。複製體長大時兩隻一起消失。

**手術**：四個呼叫各自 1:1 同形改道 `zombie/mdc/AnimalLossProbe`（receiver 變第一參數），helper 在 try 外照原樣呼叫原方法恰一次，回傳與例外都與原版相同；javap 語境見 `docs/specs/zombie_animal_loss_probe.json`。
- `IsoGridSquare.AddWorldInventoryItem(InventoryItem, float, float, float, boolean, boolean)`：offset 144 `IsoAnimal.copyFrom` → `dropCopy`、168 `AnimalInstanceManager.get` → `dropLookup`、210 `AnimalInstanceManager.add` → `dropRegister`，`expectedHits = 3`（新的 ClassPatch）。三個呼叫依序發生，helper 照這個順序配對：`copyFrom` 記手上的動物，`get` 在原版移走前記下前持有者的位置與狀態，`add` 判定。
- `AnimalData.grow(String)`：offset 313 `IsoAnimal.checkForChickenpocalypse` → `growDuplicate`，`expectedHits = 1`（掛在既有的 AnimalData ClassPatch）。回 true 時在同範圍找出同 ID 的另一隻一起記。W109（[2dq](#2dq)）在同一個 helper 最前面先判定異種同號，放行時不呼叫原方法。

```text
[MinidoracatJavaPatch][AnimalLossProbe] drop-evict#<n> at=<x>,<y>,<z> dropped=<種類>#<animalId> onlineId=<id> evicted=<種類>#<animalId> pos=<x>,<y>,<z> inWorld=<0|1> hutch=<0|1> vehicle=<0|1> dead=<0|1>
[MinidoracatJavaPatch][AnimalLossProbe] drop-dup#<n> at=<x>,<y>,<z> dropped=<種類>#<animalId> onlineId=<id> source=<種類>#<animalId> pos=… inWorld=1 … prev=<none|種類#animalId>
[MinidoracatJavaPatch][AnimalLossProbe] grow-dup#<n> animal=<種類>#<animalId> pos=… newType=<長大後種類> twin=<種類>#<animalId> pos=…
[MinidoracatJavaPatch][AnimalLossProbe] grow-spared#<n> animal=<種類>#<animalId> pos=… group=<物種> newType=<長大後種類> twin=<種類>#<animalId> pos=… twinGroup=<物種>
[MinidoracatJavaPatch][AnimalLossProbe] beat drops=<n> evicted=<n> dropDups=<n> growDups=<n> growSpared=<n> logged=<n> suppressed=<n> anomalies=<n>
```

`drop-evict` 是放下動物時被移出世界的別隻（`evicted` 是牠被移走前的狀態；描述失敗時寫 `?`）。`drop-dup` 是手上的動物放下後仍在世界上，等於多了一隻。`grow-spared` 是 W109 放行的異種同號（見 [2dq](#2dq)）。明細每 60 秒最多 30 行，其餘計 `suppressed`；第一次事件（通常是開機後第一次載入 chunk）印首次生效行（帶 `growIdClash=on|off`），之後每 5 分鐘一行 beat。簿記例外只計 `anomalies`。

**kill switch**：`-Dmdc.animalLossProbe=0|off`（預設開；改道仍在，只呼叫原方法，不記也不印），需重啟。W109 的放行另由 `-Dmdc.animalGrowIdClash=0|off` 關，兩個開關互不影響：觀測關掉時放行照做、`grow-spared` 照印。

**部署**：manifest 新增 `zombie/mdc/AnimalLossProbe.class`、`AnimalLossProbe$Saving.class` 與三個新 patched class（`IsoGridSquare`、`ServerChunkLoader$LoaderThread`、`ServerChunkLoader$SaveUnloadedTask`），`AnimalData.class` 換成多一個命中點的版本（131 → 136 個 class）。manifest 只增不減，不必先卸載：用延後生效流程 stage＋arm，下一次排程重啟時切換。上線後確認橫幅指紋是新版、`[mdc-javagate] OK: 136`，再看 console 出現首次生效行。

**判讀**：玩家再回報動物變多或消失時，先找同一時段、座標附近的明細。`drop-evict` 的 `evicted` 就是消失的那隻；`grow-dup` 是複製體長大時一起消失的兩隻。都沒有出現，就是還有別的路徑，再加觀測。

**未做**：放下動物那一路不擋、不修，等抓到是哪條路徑再決定怎麼修（例如放下時只移走同一隻）。長大撞同號：異種同號由 W109（[2dq](#2dq)）放行，同物種同號照原版刪。

**守門與驗證**：
- SmokeCheck：原版被觀測的呼叫各恰 1 個；放下動物依序 `copyFrom` → `get` → `add`。手術後兩個方法文字（含 frames）只差這四個呼叫；helper 內每個原方法恰呼叫一次。
- `AnimalLossProbeTest`（on、off、spare-off 三個 JVM；W109 的案例見 [2dq](#2dq)）：放下動物照手術後的順序呼叫三個 helper，用真 `AnimalInstanceManager`。原版負對照（直接呼叫原方法）不記帳、不印。手上的動物就是前持有者時不記；前持有者是持有 onlineID 1 的別隻時記一行 `drop-evict`，帶放下位置與被移走那隻的種類、ID、位置；手上的動物放下後仍在世界上記一行 `drop-dup`；描述前持有者時例外只計 `anomalies`、原方法照常；`copyFrom` 的例外原樣上拋。長大：`checkForChickenpocalypse` 回 true 時記一行 `grow-dup`，帶真 `IsoGridSquare.getAnimals` 在 ±4 格內找到的同 ID 另一隻（`ServerMap` 替身回傳格子）；回 false 不記。off：原方法照常呼叫，不記帳，W109 案例之前整個 JVM 零 log 行（之後只有 W109 放行的 `grow-spared` 與首次生效行）。

### 2026-11-10 42.22.2 對版（chunk 重載觀測退役）

42.22.2 的 `ServerChunkLoader$LoaderThread` 改成 `LoadChunk(wx, wy, threadSave.getPendingChunkData(wx, wy))`：載入時直接取存檔佇列裡或存檔執行緒正在處理的那份卸載資料，`saveNow` 已刪除；`SaveUnloadedTask.save` 改成先 `serialize()`（synchronized）再在 `WriteLock` 下 `writeChunk`。卸載後立刻重載讀到舊檔或半寫檔的路徑原版已修，刪除 LoaderThread、SaveUnloadedTask 兩個 ClassPatch、`loadChunk`／`saveUnloaded` helper、`AnimalLossProbe$Saving`、`reload-race`／`double-write` 兩種明細與 beat 的 `loads unloadedSaves reloadRaces doubleWrites`；SmokeCheck 改釘 `LoadChunk` 的資料來自 `getPendingChunkData`、零 `saveNow`、dist 不再出貨兩個 class。放下與長大兩路語境不變，只差 `getObjects` 型別 `PZArrayList`→`List`，照原樣重建。復活：`git checkout 3f79700 -- patcher/game/zombie/mdc/AnimalLossProbe.java patcher/tests/animal-loss-probe`，再回填 PatchConfig／SmokeCheck／build.ps1 對應段。

<a id="2by"></a>
## 2by. 開車被夾回過期 chunk 的瞬移（W61，client，預設 on；client 包 0.2.7）

**症狀**（2026-10-14 正式服，同一時段多位玩家回報）：開車時車周圍突然一片黑（客戶端的 chunk 一起消失），接著車被丟到幾十到幾百格外（樹林、水裡），AutoDrive 交還並顯示「離路太遠停止」；有時跳過去幾十秒後又跳回來。同時段伺服器主迴圈 9.1–10.0 fps、chunk 供給沒有積壓，伺服器效能與當天新上線的 MOD 都已排除。

**證據**：
- AutoDrive 診斷片段（10-07～10-14 共 16 件夾回，含 10-14 兩位玩家的 3 件）：前一筆取樣（約 0.2 秒前）已載入範圍的前緣離車心還有 40.8 m 以上（中位約 63 m，2 件前方全部已載入），下一筆只剩約 2 m，也就是車周圍的 chunk 一起從客戶端消失，不是車開進黑邊。接著一筆車速三項精確為 0（物理凍結，5 Hz 取樣看到 9 件），再下一筆座標落在另一個 chunk 的邊界 ±0.0005（14 件角落、2 件單軸）。例：車在 chunk (a,b)，落點是 chunk (a−8,b+7) 的 `maxX − 0.0005`、`minY + 0.0005`，距離 77 格；最多一件 3.5 秒內連跳 5 次。黑邊最嚴重的玩家（可視損失 20%、520 趟）0 次夾回，黑邊多寡與瞬移沒有正相關。
- 同時段伺服器反作弊記到 `Anti-cheat="Speed" … VehiclePhysicsUnreliablePacket: speed=198–833 > limit=150`。`AntiCheatSpeed` 用的 `NetworkCharacterAI.SpeedChecker` 算的是客戶端回報位置的位移 ÷ 約 1 秒，所以是瞬移的結果；反作弊只記錄，不拉車（`react` 是空的、`sync` 沒有覆寫）。
- 伺服器 cmd.txt 另有兩次 755、891 格的大跳，落點在該玩家 1–3 分鐘前開過的地方附近（x 是 8 的倍數、y 是 8 的倍數減 1）。這兩次比較像既有回報 [2026-10-01 車被留在已卸載的 chunk](report/2026-10-01-vehicle-orphaned-chunk-river-warp-tis.md) 的路徑：車停止送位置、伺服器留著舊位置，之後 `VehiclePacket.doRemove()` 把本機駕駛移到那個舊位置；落點的 chunk 邊界座標是之後夾回留下的（推論）。W61 不處理這條（見「不處理」）。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `BaseVehicle.update()`（offset 1538–1815）：`sq = getCell().getGridSquare(getX(), getY(), getZ())`；`sq == null && !this.chunk.refs.isEmpty()` 時，把 x、y 夾進 `this.chunk.wx*8` 到 `+8`（離邊 `5.0E-4f`），`setZ(0.2)`，用現在的旋轉組成 t1，`setWorldTransform(t1)`（客戶端呼叫 `Bullet.teleportVehicle`，速度歸零），再 `current = getGridSquare(…)`。offset 1818 起，`current` 有格子而且屬於別的 chunk 時才把 `this.chunk` 換過去。
- 客戶端卸載 chunk（`IsoChunkMap.Up/Down/Left/Right` 移出邊界，或整張重建的 `Unload()` → `refs.remove` → `removeFromWorld`）不會清掉車上的 `chunk`：`IsoChunk.removeFromWorld` 只處理格子上的 moving objects；`resetForStore()` 清空 `vehicles`、`refs`，`wx`、`wy` 歸零後放回 `chunkStore`。`IsoChunk` 與 `IsoChunkMap` 所有方法裡，只有 `IsoChunk.update` 寫 `vehicle.chunk`（指回自己）。
- `IsoChunkMap.LoadChunk` 從 `chunkStore` 取回物件、設好新座標後，先 `refs.add(this)`（offset 123）才 `WorldStreamer.addJob`（offset 135）。車還指著這種物件時，原版條件就成立，車被夾到新座標的角落；`refs` 在載入完成前就非空，所以也可能夾進一塊還沒載入的 chunk，下一幀再夾一次。
- 塌陷是整張 chunk map 重建：`IsoChunkMap.ProcessChunkPos` 以「玩家位置＋車速前視」為網格中心（駕駛前視 `km/h ÷ 5` 格、沒有上限；乘客上限 20 格），中心單幀跳動達到網格寬（約 720p 為 13、1080p 以上 19 個 chunk）時呼叫 `Unload()`，整張 map 的 `refs` 清掉、`removeFromWorld`、送去存檔回收，並 `WorldSimulation.deactivateChunkMap`。一般行駛一幀只平移一排，車底下那塊不會卸載。這次是什麼讓中心跳動未定，候選有兩個：駕駛的車速讀值尖峰一幀（網格 13 時要 ≥ 520 km/h）、`VehiclePacket.doRemove()` 把駕駛移到伺服器位置（推論，都沒有直接證據）。
- 車的 `chunk` 怎麼變成過期：整張重建時，有本機乘客的車 `BaseVehicle.removeFromWorld()` 提早 return，車仍掛在已卸載的 chunk 上（同上回報）。之後依那個 chunk 物件的狀態分三段：(A) 尚未回收，`vehicles` 仍有這台車、`refs` 為空，`update()` 開頭每幀呼叫 `removeFromWorld()`（又提早 return）就 return，不送位置、乘客不擺位；(B) 已回收（`vehicles` 清空），開頭只送 `VehicleRequest(2)` 就往下跑，`refs` 為空所以不夾回；(C) 被 `LoadChunk` 重用到別處，`refs` 又非空，往下跑到夾回，車被夾到新座標的角落。另外，車開在沒有格子的地方時 `current` 是 null，`chunk` 停在最後一塊有格子的 chunk，也可能這樣落後（推論）。

**手術**：`update()V` 內唯一的 `invokevirtual BaseVehicle.setWorldTransform(Transform)V`（offset 1776，在夾回區塊內）1:1 改道 `invokestatic zombie/mdc/VehicleClampGuard.setWorldTransform(BaseVehicle, Transform)V`（3 bytes 換 3 bytes、堆疊形狀不變、frames 原樣），`expectedHits = 1`，加在 W54 已有的 client `BaseVehicle` ClassPatch 上。標準版與省記憶體版都含這刀，模組版本 `v3.4`。

**判定**（呼叫時原版已經把 x、y 改成夾回值、z 設成 0.2，`jniTransform.origin` 仍是車真正的物理位置 P）：
1. 原版要夾進的 `this.chunk` 已載入、車在它的 `vehicles` 清單裡、與 P 所在的 chunk 相鄰（相距 ≤ 1 個 chunk）：照原版。這是車剛離開的那一塊，也就是正常的往回拉。
2. 否則在 P 所在 chunk 與相鄰的 8 塊裡找已載入、而且 ChunkMap 位置與自身座標一致的 chunk，取離 P 最近的一塊，用原版同樣的夾法（離邊 0.0005）夾進去，改寫 x、y 與 t1 後放車。往回拉最多約 8 格（斜角約 11 格）。
3. 相鄰都沒有已載入的 chunk：不放車（不呼叫 `setWorldTransform`），只把 x、y 改回 P。這時 P 所在的 chunk 沒載入，原版 `checkSurroundingChunks`（`WorldSimulation.updateVehiclePhysics` 每個物理子步對每台車檢查周圍 3×3，有一塊沒載入就 `setPhysicsActive(false)`）已經停掉這台車的物理，車留在原處，高度與方向都不變，等那一塊載入。結果與原版 (B) 段相同（`refs` 為空、不夾回、`update()` 照常往下跑）：乘客擺回座位，`updatePhysicsNetwork()` 不看物理是否啟用，每 150–300 ms 照送 `Bullet.getOwnVehiclePhysics` 的位置（P），伺服器 `setX/Y` 跟上。所以即使是 `doRemove()` 把駕駛移到伺服器舊位置觸發的塌陷，伺服器也會收斂到 P，不會在兩處之間來回重建；代價是駕駛回到車上時 chunk map 可能再重建一次（推論）。不往回拉兩格以上，那本身就是玩家看得出來的瞬移。

接著原版從 offset 1789 起依新位置取 `current`；有格子時把 `this.chunk` 換成車真正所在的 chunk，過期參照就此修好。判定途中拋出例外時照原版（只記第一次）。

**kill switch**：`-Dmdc.vehicleClampGuard=off`（或 `0`）一律照原版，需重啟。第一次走到夾回時在 console.txt 記一行 `[MinidoracatJavaPatch][VehicleClampGuard] active=true|false`；每次介入記一行（每次啟動最多 20 行）：

```text
[MinidoracatJavaPatch][VehicleClampGuard] vehicle <id> <車型> at <x>,<y>: vanilla would clamp it into chunk <wx>,<wy> (loaded=<b>, listed=<b>, <n> chunks away) at <x>,<y>; clamped into loaded chunk <wx>,<wy> at <x>,<y> (#<n>)
[MinidoracatJavaPatch][VehicleClampGuard] vehicle <id> <車型> at <x>,<y>: vanilla would clamp it into chunk … at …; no loaded chunk next to it, left where it is (not placed) (#<n>)
```

**不處理**：
- 觸發塌陷的整張重建本身（觸發點未定，見「根因」），以及一般黑邊（成因在 chunk 串流，見 [2o](#2o)、W4-1）：本刀只讓「拉回」不拉到別處。
- 同一族的另外三條路徑（見 [2026-10-01 回報](report/2026-10-01-vehicle-orphaned-chunk-river-warp-tis.md)，修法建議 2、3）：(a) 車掛在已卸載的 chunk 上時，`update()` 每幀提早 return，不送 VehiclePhysics、引擎聲停、乘客位置不更新；(b) `VehiclePacket.doRemove()`：客戶端沒有伺服器位置的格子、車上有本機玩家時，把駕駛移到伺服器的舊位置（2026-10-01 的 175 格、2026-10-14 的 755／891 格大跳）。這兩條由 [2bz](#2bz) 的 W62、W63 處理。(c) 沒有本機乘客的車（例：拖車）在 chunk 卸載時直接被 `removeFromWorld()`，或 `VehicleManager.clientUpdateVehiclePos` 在伺服器位置沒載入時移除，可能就是拖車只在客戶端消失（推論，未實證），仍未處理。
- 掉穿地面：車所在的 chunk 有格子、但物理地面還沒建好時，這段不會觸發（z 一律用 0 查格子）。2026-10-14 換駕駛後掉到地圖下（z −33 以下）屬於這一類；坐在車上時鏡頭高度直接用車的物理高度，畫面全黑但 HUD 照常（同上回報第 4 點），另案處理。

**守門與驗證**：
- SmokeCheck（兩個變體）：存在理由——`update()` 恰一個 `setWorldTransform`，在 `sq == null`（IFNONNULL）後緊接 `this.chunk.refs.isEmpty()`→IFNE 的夾回區塊內，夾法只讀 `wx`、`wy` 與 `5.0E-4f`，不讀 `loaded`、`vehicles`（TIS 補上任一檢查就轉紅＝重估撤刀），helper 的 `EDGE` 與原版常數連動；`resetForStore` 清空 `vehicles` 與 `refs`，`IsoChunk`／`IsoChunkMap` 只在 `IsoChunk.update` 把 `vehicle.chunk` 指回自己；`LoadChunk` 從 `chunkStore` 取物件、先 `refs.add` 再 `addJob`。規則 3 的依據：`WorldSimulation.updateVehiclePhysics` 每子步呼叫 `checkSurroundingChunks`，`hasChunksAllAround` 以 `IsoCell.getChunk`＋`loaded` 查周圍，不齊就設 `disableSimulationDueToLackOfSurroundingChunks` 並 `setPhysicsActive`，`setPhysicsActive(ZZ)` 讀這個旗標。手術後 `update()` 除了這個呼叫之外文字（含 frames）與原版相同；負對照：`setWorldTransform` 本體與另一個呼叫點 `flipUpright` 未改動。LoadCheck：helper 為 public static void。
- `VehicleClampGuardBehaviorTest`（兩個變體各跑 on、off）：查表用真 `IsoCell.getChunk`→`IsoChunkMap.getChunk`，chunk 是真 `IsoChunk`，放車用真 `BaseVehicle.setWorldTransform`（`GameServer.server=true`，不呼叫原生 Bullet）；每個情境先照原版夾回區塊準備 x、y、z 與 t1。原版負對照：車指著被重用到別處的 chunk 時，夾回目標在那一塊的角落、離車 77 格，off 照原版把車放過去。on：過期而且遠——改夾進相鄰的已載入 chunk，只往回 1.6 格，x、y 與物理位置一致、高度 0.2；車剛離開的 chunk（已載入、在清單裡、相鄰）——結果與原版相同；在清單裡但隔了兩格——不照原版往回拉 10 格，改夾進相鄰的那一塊；相鄰已載入但車不在清單裡——改夾進最近的那一塊；周圍都沒有已載入的、或最近的隔了兩格——不放車，物理位置與高度都不變。
- 實機驗證：未做。要重現得先造出整張重建（例如單幀把玩家位置拉遠 13 個 chunk 以上），再碰上車的 chunk 物件被重用的時機，本機還沒做出來；上線後看玩家 console.txt 的 `VehicleClampGuard` 行（每行附原版會把車放到哪裡）。

**退場**：官方修好（夾回前檢查 chunk，或卸載時解除車的參照）時 SmokeCheck 的存在理由會轉紅，屆時從 `PatchConfig.client()` 移除本刀，並刪除 helper 與測試。

### 2026-11-10 42.22.2 對版

`BaseVehicle.update` 新增兩段（見 §2br），只讓掛點位移：`setWorldTransform` 從 javap offset 1776 移到 1821，記錄目前 chunk 的位置從 1818 移到 1863，掛點指令與命中數不變，原樣保留。

<a id="2bz"></a>
## 2bz. 車被留在已卸載 chunk 上的兩條路徑（W62、W63，client；42.23.0 官方已修，退役）

**症狀**：開車時引擎聲突然消失、車自己慢下來，接著駕駛被拉回幾百格外的舊位置，有時落進河裡、畫面全黑（[2026-10-01 回報](report/2026-10-01-vehicle-orphaned-chunk-river-warp-tis.md)：175 格；2026-10-14 伺服器 cmd.txt：755、891 格，落點都在 1–3 分鐘前開過的地方附近）。玩家之間流傳的避開法是「引擎聲一停就沿原路倒車」。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- chunk 卸載（一般平移或整張重建，見 [2by](#2by)）時，`IsoChunk.removeFromWorld` 對還在 cell 裡的車呼叫 `BaseVehicle.removeFromWorld()`。那個方法先 `breakConstraint(false,false)`、`VehiclesDB2.setVehicleUnloaded`，接著只要任一座位是 `IsoPlayer.players` 裡的人就 RETURN，不設 `removedFromWorld`，車仍掛在已卸載的 chunk 上。
- W62 的對象：`BaseVehicle.update()` 開頭（offset 49–106）`this.chunk.vehicles.contains(this)` 為真、`!GameServer.server`、`this.chunk.refs.isEmpty()` 時呼叫 `removeFromWorld()`（又在本機乘客那裡 RETURN）後 RETURN。所以那個 chunk 物件被回收之前，整個 update 每幀被跳過：不送 VehiclePhysics（伺服器留著舊位置）、乘客不擺位、`updateSounds` 不跑（引擎聲停），也不夾回。倒車把那塊 chunk 帶回 ChunkMap、或物件被回收後，才恢復。同一段的另一個分支是 chunk 物件已回收（`vehicles` 已清空）：客戶端只送 `VehicleRequest(2)` 就往下跑。
- W63 的對象：`VehiclePacket.doRemove()`（`VehicleUpdatePacket`、`VehicleFullUpdatePacket` 的 parse 都會先走它）在 `this.square == null`（伺服器位置在客戶端沒有格子，z 一律用 0 查）時，對坐在這台車上的本機玩家 `player.setPosition(伺服器 x, y, 0)`（offset 75），再送 `VehicleRequest(2)`；整個方法不看車的授權。駕駛的客戶端是這台車的物理權威（Local／LocalCollide），伺服器的位置只是它送出去的值；W62 那段停送位置時，這個值就停在舊處，doRemove 便把駕駛移回去。位移超過網格寬時 chunk map 整張重建，接著車可能被夾到別處（[2by](#2by)）。

**手術**：
- W62：`update()V` 內 4 個 `invokevirtual java/util/ArrayList.contains(Object)Z` 全部 1:1 改道 `invokestatic zombie/mdc/VehicleOrphanGuard.contains(ArrayList, Object)Z`。開頭那個是要處理的判斷；另 3 個是 `getAnimals().contains(animal)`（只在非客戶端執行）與兩個 `assert this.chunk.vehicles.contains(this)`（沒開 `-ea` 不執行），helper 對它們回傳原值。與 W61 同一個 MethodOps，`expectedHits = 5`（W61 1＋W62 4）。
- W63：`VehiclePacket.doRemove(IConnection)Z` 內唯一的 `invokevirtual IsoPlayer.setPosition(FFF)V` 1:1 改道 `invokestatic zombie/mdc/VehicleOrphanGuard.setPosition(IsoPlayer, float, float, float)V`，`expectedHits = 1`，新的 client ClassPatch。
- 兩刀都是 3 bytes 換 3 bytes、堆疊形狀不變、frames 原樣；標準版與省記憶體版都含，模組版本仍是 `v3.4`。

**判定**：
- W62：清單是車自己 chunk 的 `vehicles`、清單裡有這台車、不是伺服器、那塊 chunk 的 `refs` 為空、任一座位是 `IsoPlayer.players` 裡的人（與 `removeFromWorld` 提早 RETURN 的條件相同）時回 false；其餘一律回 `list.contains(o)`。回 false 之後原版走「chunk 已回收」那條分支：客戶端送 `VehicleRequest(2)`（批次送出，伺服器只把下次更新附上位置），然後照常往下跑。物理照原版：周圍沒載入時 `checkSurroundingChunks` 已經停住車；`refs` 為空所以不夾回；`updatePhysicsNetwork()` 照送位置，伺服器跟上；車底下的 chunk 載入後，offset 1818 起原版把 `this.chunk` 換過去並從舊 chunk 的清單移除。也就是讓這段與原版回收後那段相同，不再每幀跳過。沒有本機乘客的車照原版被移除。
- W63：玩家所在的車 `isLocalPhysicSim()`（客戶端 Local 或 LocalCollide）時不移動玩家，其餘照原版（別人開的車上的乘客、Server 授權、不在車上）。原版接著照常送 `VehicleRequest(2)`，這個封包照樣被吃掉；伺服器收到本機下一次 VehiclePhysics 就改回本機的位置。

**kill switch**：`-Dmdc.vehicleOrphanUpdate=off`（W62）、`-Dmdc.driverRecallGuard=off`（W63），或 `0`，一律照原版，需重啟。第一次用到時在 console.txt 記一行 `[MinidoracatJavaPatch][VehicleOrphanGuard] active orphanUpdate=true|false driverRecall=true|false`；每次介入記一行（同一台車掛在同一塊 chunk 上算一次，每次啟動各最多 20 行）：

```text
[MinidoracatJavaPatch][VehicleOrphanGuard] vehicle <id> <車型> at <x>,<y>: its chunk <wx>,<wy> was unloaded with a local passenger aboard; vanilla would skip every update, kept updating (#<n>)
[MinidoracatJavaPatch][VehicleOrphanGuard] vehicle <id> <車型> at <x>,<y>: server position <x>,<y> is not loaded here and this client simulates the vehicle; vanilla would move the driver there, kept in the vehicle (#<n>)
```

**不處理**：
- chunk 卸載當下那次 `removeFromWorld()` 的 `breakConstraint`（斷開拖車約束）與拖車本身被移出客戶端世界（2by「不處理」(c)）。
- 掉穿地面、整張重建的觸發點：見 2by。
- 開 `-ea` 時，W62 讓 offset 1869 的 assert 在車換到新 chunk 那一幀不成立；原版回收後那段（`vehicles` 已清空）本來就同樣不成立，遊戲預設不開 `-ea`。

**守門與驗證**：
- SmokeCheck（兩個變體）：W62 存在理由——`update()` 恰 4 個 `ArrayList.contains`，第一個的前後指令逐條核對（`aload_0; getfield chunk; getfield vehicles; aload_0; contains; ifne` → 不含：`GameClient.client`、`sendVehicleRequest(id, 2)`、`goto` 續行點；含：`GameServer.server`、`chunk.refs.isEmpty()`、`removeFromWorld()`、`RETURN`，所有分支都跳到同一個續行點），另 3 個是 animals 1、assert 2；`BaseVehicle.removeFromWorld` 讀 `IsoPlayer.players`，第一個 RETURN 在設 `removedFromWorld` 之前；`IsoChunk.removeFromWorld` 恰一個 `BaseVehicle.removeFromWorld()`。W63 存在理由——`doRemove` 恰一個 `IsoPlayer.setPosition(FFF)V`，前面是 `player.getVehicle() == vehicleID.getVehicle()`（IF_ACMPNE），參數是 `position.getX()、getY()、0`，之後 `sendVehicleRequest(…, 2)`；方法只呼叫 BaseVehicle 的 `removeFromWorld`、`removeFromSquare`（TIS 補上授權判斷就轉紅）。手術後 `update()` 與 `doRemove` 除了改道的呼叫之外文字（含 frames）與原版相同；負對照：`VehiclePacket.doRequest`、`parse` 未改動。LoadCheck：兩個 helper 的簽名。
- `VehicleOrphanGuardBehaviorTest`（兩個變體各跑 on、`updateOff`、`recallOff`，關掉的那一把必須與原版相同、另一把照常）：W62——chunk 已卸載、車上有本機乘客回 false（同一段只記一次），關掉時回 true（原版負對照）；車上只有別人、chunk 仍被參照、別的清單、chunk 物件已回收、伺服器端，都與 `ArrayList.contains` 相同。W63——Local、LocalCollide 不移動，關掉時照原版移到伺服器位置；Remote、Server 授權與不在車上都照原版移動。
- 實機驗證：未做（與 W61 同樣要先造出卸載時機）。上線後看玩家 console.txt 的 `VehicleOrphanGuard` 行，以及引擎聲突然消失的回報是否減少。

**退場**：官方修好（卸載時把車移到已載入的 chunk、`update()` 不再對本機乘客的車提早 return，或 `doRemove` 不傳送本機模擬的車的駕駛）時，SmokeCheck 的存在理由轉紅，屆時從 `PatchConfig.client()` 移除對應的改道，並刪除 helper 與測試。

### 2026-11-10 42.22.2 對版

W62：`BaseVehicle.update` 第一個 `contains` 仍在 offset 57，其餘三個從 206／1869／1920 移到 206／1914／1965（§2br 的兩段新增造成），命中數不變。W63：`VehiclePacket` 未變，`setPosition` 仍在 75。兩刀原樣保留。

### 2026-12-15 42.23.0 對版（退役）

**官方已修，退役**（PR #4）。W62：42.23.0 的 `IsoChunk.removeFromWorld` 移除每台車後清掉 `vehicle.chunk` 與 `current`；`BaseVehicle.update` 在客戶端遇到 `chunk.refs` 為空時也先清掉 `chunk`，之後只在 `chunk == null` **而且** `!isLocalPlayerInVehicle()`（掃全部本機玩家，含分割畫面）才 `removeFromWorld` 並返回，車上有本機乘客時照常更新，等新的 chunk 載入後掛回。W63：`VehiclePacket.doRemove` 在 `square == null` 的分支開頭先排除 `Local`／`LocalCollide` 授權並回 false，不再把本機模擬的駕駛移回伺服器的舊位置；兩個呼叫者（`VehicleFullUpdatePacket`、`VehicleUpdatePacket`）對 false 都安全。`VehicleOrphanGuard`、client 包的兩刀、`VehicleOrphanGuardBehaviorTest` 一併刪除。W61（[2by](#2by)）保留：`resetForStore` 與夾回條件仍只看 `refs.isEmpty()`。復活：`git checkout b34dd13 -- patcher/game-client/zombie/mdc/VehicleOrphanGuard.java patcher/tests-client/zombie/mdc/VehicleOrphanGuardBehaviorTest.java`，再回填 `PatchConfig.client*()` 與 `build-client.ps1`。

<a id="2ca"></a>
## 2ca. 車被推到地板下（W64 server，預設 on；W65 client，預設 on，client 包 0.2.7 起）

**症狀**（2026-10-14 正式服）：一位玩家開 '82 Oshkosh M911（KI5）在大門口以 0–1 km/h 倒車，碰到後面停著的 W900（rSemiTruck），畫面立刻全黑，只剩 HUD 與小地圖；下車後車陷在地面裡，上不去，重登也一樣。玩家錄影：碰撞那一幀之後全黑約 37 秒，下車後車身一半在地面下。伺服器 cmd.txt 同一秒有這台車的 `vehicle.crash`（客戶端判定水平速度變化超過 1 m/s 才送）。

**症狀二**（2026-10-15 正式服）：一位玩家開車兜風時被丟進虛空：畫面全黑、只剩 HUD 與小地圖，聽得到附近的殭屍卻什麼都看不到，車速表讀到 346 km/h（空檔、引擎轉速 0）；下線再上線還是一樣。伺服器 vehicles.db 唯讀查詢：這台車 23:07 的每小時備份還在約 360 格外、車身朝上、物理高度 0.220；兩分鐘後玩家斷線，伺服器存的是物理高度 −32.000、四輪朝天（up −0.993），全庫 7,535 台只有它在地板下 1 m 以上。這位玩家的客戶端沒有裝修補包；推論是 [2by](#2by) 那一族的瞬移，車在客戶端還沒有地面的地方一路往下掉。

**根因**（javap 對 42.21.0 jar `e1a69eb7`；伺服器 vehicles.db 唯讀查詢）：
- 車的物理只在駕駛（或撞到它的人，LocalCollide）的客戶端算，這次是原生物理在碰撞中把 M911 推到地板下。伺服器 `VehiclePhysicsPacket.processServer` 照單全收客戶端回報的高度（`setZ`、`jniTransform.origin.set`），不看樓層。vehicles.db 裡這台車的物理高度是 −0.599（另外兩台 M911 是 0.506、0.507）。
- `BaseVehicle.update()` 只用物理高度推算樓層（`fastfloor(y / 2.44949 + 0.05)`，那一格或下一格有地板才採用，否則 0），不把車放回地板以上；方法內唯一的 `setWorldTransform` 在「車的位置沒有格子」的夾回區塊（[2by](#2by)）。坐在車上時鏡頭高度取車的物理高度，原點在地板下就全黑（同一機制見 [2026-10-01 回報](report/2026-10-01-vehicle-orphaned-chunk-river-warp-tis.md) 第 4 點）。
- 原版只有 `BaseVehicle.load` 以 `PZMath.clamp` 把存檔高度夾在所在樓層的地板以上。重登時客戶端 `VehicleFullUpdatePacket.parse` 先 `load`（夾到地板），接著 `Bullet.setOwnVehiclePhysics` 又套上伺服器記的高度，所以每個客戶端都拿到同一個地下的高度。伺服器從資料庫重新載入這台車（重啟）才會被夾回（推論，未實測）。
- 翻覆的車（W64 第一版）：W64 碰到翻覆的車照原版不動、也不記錄，症狀二的車在斷線交回伺服器時沒有被處理。原版 `load` 只把高度夾回地板，照存檔旋轉放車、不扶正。玩家兩分鐘後重登，伺服器重新載入這台車（附近 150 格內沒有其他玩家，推論 cell 已卸載），車以四輪朝天、原點貼地的姿勢回到駕駛的客戶端，7 秒後斷線時伺服器又存回 −32（推論是駕駛的客戶端物理讓它再掉下去）。

**手術**：
- W64（server）：`BaseVehicle.setNetPlayerAuthorization(Authorization, int)` 頭部 headCall（slots 0、1）→ `zombie/mdc/VehicleSinkRestore.onSetAuthorization(BaseVehicle, Authorization)`。頭部時欄位還是舊的授權。掛在 W3-4 既有的 BaseVehicle ClassPatch 上（同一 class 只能有一個 ClassPatch），`expectedHits = 1`。
- W65（client）：`BaseVehicle.update()` 內唯一的 `invokevirtual updateTransform()V`（offset 1951，這時原版已從物理回寫 x、y 並把 z 設成樓層）1:1 改道 `invokestatic zombie/vehicles/MdcVehicleSinkGuard.updateTransform(BaseVehicle)V`；與 W61／W62 同一個 MethodOps，`expectedHits = 6`。helper 放在 `zombie.vehicles` 才能呼叫 protected 的 `updateTransform`。標準版與省記憶體版都含，模組版本仍是 `v3.4`。
- 兩刀都不改堆疊形狀、frames 原樣。

**判定**：
- 物理原點比所在樓層的地板低 0.25 m 以上、那一格有地板（`hasFloor`）。判斷只看地板：原版 `load` 也把高度夾在地板以上，原點在地板下時坐進去就全黑。vehicles.db 7,574 台裡，除了這台 M911，原點最低的是 3 台車頭著地的半掛拖車（−0.07 至 −0.11 m），照原版。
- 車要是正的（`getUpVectorDot()` 至少 `MINIMUM_DOT_UPRIGHT` 0.8）。例外：翻覆而且原點比地板低一層（2.449 m）以上的車，先扶正再抬回（W64 2026-10-16 起；W65 client 包 0.2.8 起）；翻覆而低於地板不到一層的照原版，留給玩家自己翻正（車頂著地或翻在溝裡的車，原點本來就在地板上或只低一點）。
- 扶正只改旋轉：保留車頭方向（前向量的水平分量決定繞 Y 軸的角度），俯仰與側傾歸零。伺服器改的 `jniTransform` 旋轉會進存檔（`save` 從 `getWorldTransform` 寫旋轉）與完整更新（`VehicleInterpolationData.set` 從 `getWorldTransform` 取旋轉；客戶端 `VehicleFullUpdatePacket.parse` 以 `setWorldTransform`、`Bullet.setOwnVehiclePhysics` 套用）。原版沒有任何地方會扶正車：`load` 照存檔旋轉放車，`flipUpright` 只在玩家翻車的動作裡用。
- 放回的高度＝樓層地板＋停放高度。停放高度照原版 `CarController` 建構子生成車輛的算法：−min(模型偏移＋第一個輪子偏移－半徑, 重心偏移－車身高÷2)，至少 0.1。M911 是 0.5666。
- W64：只在授權從別人交回 Server 時檢查一次（下車、換到乘客座、斷線、碰撞歸還；`authorizationServerOnSeat`、`authorizationServerCollide`、`GameServer.disconnectPlayer` 都走 `setNetPlayerAuthorization`）。抬回後速度歸零、`updateFlags |= Full`，下一輪 `sendVehicles` 對每個連線送 `VehicleFullUpdate`，客戶端照原版用伺服器的高度與旋轉放車。
- W65：只處理本機模擬的車（`isLocalPhysicSim()`：Local、LocalCollide）；用原版 `setWorldTransform`（原生 `teleportVehicle`）放車，水平位置不變、方向不變（翻覆深陷的先扶正）、速度歸零，再照原版 `updateTransform`。本機下一則 VehiclePhysics 就把地面上的高度與姿勢送給伺服器。在伺服器 JVM 裡不動（client 包 0.2.x 時自己開主機的伺服器行程也載入這個包；0.3.0 起那個行程不帶 agent）。

**kill switch**：`-Dmdc.vehicleSinkRestore=off`（W64）、`-Dmdc.vehicleSinkGuard=off`（W65），或 `0`，一律照原版，需重啟。第一次用到時記一行 `active=true|false`；每次介入記一行（每次啟動 W64 最多 50 行、W65 最多 20 行）：

```text
[MinidoracatJavaPatch][VehicleSinkRestore] vehicle <id> <車型> at <x>,<y> handed back to the server (<原授權> pid=<n>): physics height <y> is <m> m below the floor of level <z>; <結果> (#<n>)
[MinidoracatJavaPatch][VehicleSinkGuard] vehicle <id> <車型> at <x>,<y> (<授權>): physics height <y> is below the floor of level <z>; [flipped (up <u>), set upright keeping its heading, ]lifted to <h> (#<n>)
```

W64 的 `<結果>`：`lifted to <h> and sent a full update`（抬回）、`flipped (up <u>), set upright keeping its heading, lifted to <h> and sent a full update`（扶正再抬回）、`flipped (up <u>), less than one level below the floor, left as is`（翻覆不到一層，照原版）、`no floor on that square, left as is`（沒有地板，照原版；翻覆的前面加 `flipped (up <u>), `）。

**不處理**：
- 原生物理為什麼在這次碰撞中把車推下去：在 libPZBullet 裡，Java 端看不到。
- 原點在地板下、那一格卻沒有地板的車，以及翻覆而低於地板不到一層的車：照原版（W64 各記一行）。
- 車為什麼掉進虛空（[2by](#2by) 那一族的瞬移）：客戶端修補包的 W61–W63 處理；掉下去之後，裝了 client 包 0.2.8 的駕駛由 W65 在下一幀放回地面（翻覆的先扶正）。沒裝修補包的玩家照樣會掉進去，W64 在下車或下線、車交回伺服器時把它擺回地面，玩家重登就恢復。
- 交回伺服器之後就沒有人再開、也沒人撞的地下車：W64 不會再檢查；部署本身要重啟，重啟時原版 `load` 會夾回。
- 同一位玩家 20:57 那次被踢回主選單是另一個原版缺陷（`IsoMetaCell.isoRooms` 跨執行緒競態，[2026-09-05 回報](report/2026-09-05-client-metagrid-isorooms-race-tis.md)，TIS #101035），與陷車無關。

**守門與驗證**：
- SmokeCheck（伺服器）：W64 存在理由——`VehiclePhysicsPacket.processServer` 恰一個 `setZ`、沒有 `PZMath.clamp`；`BaseVehicle.load` 有 `PZMath.clamp`；`CarController` 建構子讀 `getModelOffset`、`getWheel`×2、`getCenterOfMassOffset`、`getExtents`；三條交回路徑都呼叫 `setNetPlayerAuthorization`；`shouldSend` 讀 `vehicle.updateFlags`。扶正的前提——`load` 恰一個 `Transform.setRotation`、沒有 `flipUpright`；`save` 與 `VehicleInterpolationData.set` 各恰一個 `getWorldTransform` 與 `getRotation`；`VehicleFullUpdatePacket.write` 恰一個 `save`。手術後頭部 `aload_0; aload_1; invokestatic` 全序、真指令恰 +3；helper 只寫 `updateFlags` 一處、不碰授權欄位。
- SmokeCheck（client 兩個變體）：W65 存在理由——`update()` 恰一個 `updateTransform`，在最後一個 `setZ` 與夾回的 `setWorldTransform` 之後；`updateTransform` 是 protected。手術後 `update()` 除了 W61、W62、W65 的改道之外逐指令與原版相同。
- `VehicleSinkRestoreTest`（`build.ps1` [9zj/10]，on、off）：真 `setNetPlayerAuthorization`＋真 `ServerVehicleState.shouldSend`，查格子走真 `IsoCell.getGridSquare`。M911 下車（Local→Server）與碰撞歸還（LocalCollide→Server）：抬回 0.5666、速度歸零、下一輪送完整更新、送一次後不再重送；掉到 −80 m 也抬回 0 樓；停放高度算出來是負的拖車抬到 0.1；四輪朝天、車頭 30° 掉到 −32 m：扶正（up 0.9999 以上）、車頭仍朝 30°、抬回停放高度並送完整更新；正常停放 0.506、地板下 0.109 與 0.24 m、交給駕駛、本來就是 Server、沒有地板、翻覆而在地板下 0.6 m 與 2.4 m（不到一層）、車頂著地都不動，翻覆深陷但沒有地板也不動。off：照原版留在 −0.599、翻覆的 −32 m 也不扶正，都不送完整更新（原版負對照）。
- `MdcVehicleSinkGuardBehaviorTest`（`build-client.ps1`，兩個變體各 on、off）：Local、LocalCollide 的車拉回 0.5666；四輪朝天、車頭 1.1 rad 掉到 −32 m 的車拉回並扶正（up 0.9999 以上、車頭不變、水平位置不變、速度歸零）；Remote、Server、正常行駛、地板下 0.109 與 0.24 m、翻覆而在地板下 0.6 m 與 2.4 m、車頂著地、沒有地板（含翻覆深陷）、伺服器 JVM 都不動；正的車放車只改高度，水平位置與方向不變、速度歸零。off：照原版留在地板下，翻覆的 −32 m 也不扶正。
- 實機 E2E（W64，2026-10-15，本機 no-Steam 專用伺服器以 dist 為 classpath 最前面，客戶端是沒裝修補包的 Steam 本體；家族 E2E 情境 `vehicle-sink-mp`）：坐上 SUV、發動，在駕駛的客戶端把車轉成四輪朝天、車頭 30°、物理高度 −20，伺服器也記到 −20.011、up −1.000 後正常離線。修補版：離線那一刻伺服器記 `flipped (up -0.99999994), set upright keeping its heading, lifted to 0.382928 and sent a full update`；重開客戶端，角色照原版坐回駕駛座，12 秒內車在本機一直是 y 0.320、up 1.000、車頭 (0.500, 0.866)，伺服器同值，畫面正常。原版對照（`-Dmdc.vehicleSinkRestore=off`）：重登那一刻車已在 −16 m、四輪朝天，12 秒內在客戶端一路掉到 −636 m，畫面全黑只剩 HUD、車速表讀到 279 km/h，伺服器存成 −32.000——與症狀二的玩家截圖和正式服 vehicles.db 一致。
- 實機 E2E（W65，2026-10-16，同一情境的 `client=1`，客戶端從裝了 client 包 0.2.8 標準版的遊戲複本開）：同樣把車轉成四輪朝天、−20 之後，11 ms 內 client console 記 `flipped (up -0.99999994), set upright keeping its heading, lifted to 0.382928 (#1)`；之後 15 秒車在本機一直是 y 0.374–0.383、up 1.000、車頭 (0.500, 0.866)，伺服器同值，畫面正常（駕駛沒有離線）。沒裝包的原版對照就是上一條 W64 那輪的場次 1：車設在 −20 之後 5 秒都留在 −20、四輪朝天。碰撞把車推進地板下的那種情況仍無法穩定重現；上線後看伺服器 console 的 `VehicleSinkRestore` 行與玩家 console.txt 的 `VehicleSinkGuard` 行。

**退場**：官方在伺服器收高度時夾樓層，或在 `update()` 把掉到地板下的車放回地面時，SmokeCheck 的存在理由轉紅，屆時從 `PatchConfig` 移除對應的手術，並刪除 helper 與測試。

### 2026-11-10 42.22.2 對版

W65：`updateTransform` 掛點從 javap offset 1951 移到 1996（§2br 的兩段新增造成），指令與命中數不變，原樣保留。

<a id="2cb"></a>
## 2cb. 畜牧區同步修補（W66，server，預設 on）

**症狀**（2026-10-17 正式服）：多位玩家同一天回報「畜牧區不見了」：有人的畜牧區在他離線時消失，有人看到重複的畜牧區、刪掉後重登又出現，也有相連的幾塊一起不見。伺服器沒有任何紀錄能查出是誰、在什麼時候刪的。

**調查**（唯讀；10-14 至 10-18 的 42 份備份與當下存檔，逐份解析 `map_meta.bin` 的畜牧區）：這段期間刪除 46 塊、新增 47 塊，總數一直在 659–666 塊，重啟前後沒有整批消失；多數是同一時段在同一位置刪掉又重畫。伺服器只有收到客戶端送來的 `SyncZone` 刪除封包才會刪畜牧區，JavaPatch 與伺服器 MOD 都不增刪畜牧區。

**原版機制**（42.21.0 反編譯＋javap）：
- **刪除沒有權限檢查，也不留紀錄**：`SyncZonePacket.processServer` 照 id 找到畜牧區就轉發給其他人，再 `DesignationZoneAnimal.removeZone`；`getAllDZones` 把所有相連的畜牧區一起刪（10-17 晚上 666 塊中有 192 塊屬於多塊相連的組）。原版畜牧區面板列出所有已載入的畜牧區，預設名稱都是「畜牧區 #N」，很容易刪到別人的。
- **快取封包的欄位殘留**：每條連線兩端各只有一個 `SyncZonePacket` 實例（`PacketsCache`），伺服器解析這位玩家送來的畜牧區新增、改名、刪除用它。動物吃草（`IsoGridSquare.removeGrass`）更新既有草地再生區的時間戳時，用 `INetworkPacket.sendToRelative(SyncZone, …)` 通知附近玩家，也是拿每條連線的這個實例：`setData(Zone)` 只設 x／y／z／type／時間戳，不清 `designationZone`，`write` 又先看 `designationZone`，所以送出的是這位玩家上次送來的畜牧區新增、改名或刪除。他建立或改名過的畜牧區被別人刪掉後，會在他畫面上一直被加回來（伺服器沒有、動物不認，重登才消失），他的客戶端也收不到草地區的時間戳。沒送過畜牧區的玩家收到真的草地 `SyncZone` 時，客戶端的實例同樣留著上一次收到的畜牧區欄位，`processClient` 會重播上一次收到的刪除，連帶刪掉之後在旁邊重畫的畜牧區（只在畫面上，重登恢復）。全 jar 只有 `removeGrass` 用 `SyncZone` 送非畜牧區資料。
- **開服載入時暫時 id 撞號**：`DesignationZone.load` 用建構子建立畜牧區，建構子先抽隨機暫時 id（`Rand.Next(9999999) + 100000`），撞到已載入的 id 就不加入 `allZones`；`DesignationZoneAnimal` 建構子照樣把它加進畜牧區清單，`load` 接著才設回真 id。這塊這一場還能圈住動物，但不存檔（`IsoMetaGrid.savePart` 走 `allZones`）、不送給之後連線的玩家（`MetaDataPacket`），下次重啟就消失。664 塊時每次開服約 2.2% 機率掉一塊；10-16 早上的重啟就掉了一塊，與它相連的其他塊都還在。

**手術**：五個呼叫各自 1:1 同形改道，堆疊形狀不變、frames 原樣；javap 語境見 `docs/specs/zombie_zone_sync.json`。
- 紀錄：`SyncZonePacket.processServer` 唯一的 `sendToClients`（offset 12，在 `removeDesignationZone` 之前）→ `zombie/network/packets/MdcSyncZoneLog.sendToClients(SyncZonePacket, PacketType, UdpConnection)`；`SyncZonePacket.parse` 唯一的 `DesignationZone.load`（offset 32）→ `MdcSyncZoneLog.load`。新的 ClassPatch，兩個方法 `expectedHits` 各 1。helper 放在 `zombie.network.packets` 才讀得到封包的 package-private 欄位。
- 草地通知：`IsoGridSquare.removeGrass()` 兩個 `INetworkPacket.sendToRelative`（offset 240 送 RegisterZone、290 送 SyncZone）→ `zombie/mdc/ZoneSyncGuard.sendToRelative`，`expectedHits = 2`，掛在 W60 的 IsoGridSquare ClassPatch（同一 class 只能有一個 ClassPatch）。原呼叫是介面靜態方法，改道後是一般類別的 `invokestatic`。
- 載入補回：`IsoMetaGrid.load(ByteBuffer)` 唯一的 `DesignationZone.load`（offset 706）→ `ZoneSyncGuard.load`，新的 ClassPatch，`expectedHits = 1`。封包路徑經 `MdcSyncZoneLog.load` 也走同一個補回。

**行為**：
- 紀錄：每次有人新增、改名、刪除畜牧區記一行，帶送封包的帳號與他當時的位置；刪除時列出接著會被連帶刪掉的每一塊。新增與改名靠載入前看封包裡的 id 是否已存在來分辨，改名記下原版覆寫前的舊名稱與寬高。轉發與刪除照原版。每分鐘最多 30 行，超過的只計數，下一行補報筆數。
- 草地通知：`SyncZone` 換成原版的 `RegisterZone`，收件人與內容不變。`FishSchoolManager` 經 `GameServer.sendZone` 已用 `RegisterZone` 更新區域時間戳；客戶端照型別找到同一塊草地區就更新名稱與時間戳，找不到就登記。草地照常再生，不會再帶出殘留的畜牧區；兩端都不再出現非畜牧區的 `SyncZone`。新建草地區本來就送 `RegisterZone`，照原樣。
- 載入補回：照原版載入後，結果不在 `allZones` 就補進去並記一行。已經漏掉的那塊在下次有人改名或重送時也會補回。

```text
[MinidoracatJavaPatch][ZoneSync] 新增 zone=<id> "<名稱>" <x>,<y>,<z> <寬>x<高> by=<帳號>@<x>,<y>,<z>
[MinidoracatJavaPatch][ZoneSync] 改名 zone=<id> "<舊名>"→"<新名>"[ <舊寬>x<舊高>→<新寬>x<新高>] <x>,<y>,<z> by=<帳號>@<x>,<y>,<z>
[MinidoracatJavaPatch][ZoneSync] 移除 zone=<id> "<名稱>" <x>,<y>,<z> <寬>x<高> 連帶 <n> 塊[ [zone=<id> "<名稱>" <x>,<y>,<z> <寬>x<高>; …]] by=<帳號>@<x>,<y>,<z>
[MinidoracatJavaPatch][ZoneSync] 載入時暫時 id 撞號，補回存檔清單：zone=<id> "<名稱>" <x>,<y>,<z> <寬>x<高>
[MinidoracatJavaPatch][ZoneSync] 首次生效：草地再生改送 RegisterZone（-Dmdc.zoneGrassSync=0|off 回原版）
```

超過每分鐘上限之後的第一行，行尾加 `（之前另有 <n> 筆超過每分鐘上限未印）`。

**kill switch**：`-Dmdc.zoneSyncLog`（紀錄）、`-Dmdc.zoneGrassSync`（草地通知）、`-Dmdc.zoneLoadRepair`（載入補回），設成 `0` 或 `off` 就照原版，需重啟。

**部署**：manifest 新增 `zombie/mdc/ZoneSyncGuard.class`、`zombie/network/packets/MdcSyncZoneLog.class` 與兩個新 patched class（`SyncZonePacket`、`IsoMetaGrid`），`IsoGridSquare.class` 換成多兩個命中點的版本（137 → 141 個 class）。manifest 只增不減，不必先卸載：用延後生效流程 stage＋arm，下一次排程重啟時切換。上線後確認橫幅指紋是新版、`[mdc-javagate] OK: 141`；第一次有動物在草地區吃草時出現首次生效行，有人新增、改名、刪除畜牧區時出現對應的 `[ZoneSync]` 行。

**判讀**：玩家回報畜牧區不見時，在 console 搜 `[ZoneSync] 移除`，找同一塊或它所在的相連組：`by=` 是誰刪的、他當時在哪裡。找不到刪除紀錄、重啟後才不見，再搜 `撞號`。

**不處理**：
- 誰可以刪畜牧區：原版任何玩家都能刪任何一塊，連同相連的一起刪。2026-10-18 起，壓到安全屋的由 W67 限制成員才能刪（[2cc](#2cc)）；不在安全屋的照原版。
- 已經出現在玩家畫面上的幽靈畜牧區：重登就消失；部署後不會再產生（草地通知這條路）。
- 客戶端連線時的撞號：客戶端收到畜牧區也走 `DesignationZone.load`（`MetaDataPacket.parse`，與收到別人新增的轉發），撞號的那塊在客戶端不在 `allZones`，但原版面板（`DesignationZoneAnimal.getAllZones()`）照樣列出。玩家替它改名時，`setName` 的 `sync()` 依 `allZones.contains` 判斷，送出的是刪除，伺服器會刪掉它和相連的整組（讀碼推論，未重現）。要修得改客戶端（client 包）；部署後紀錄會把這種情況記成這位玩家的「移除」。

**守門與驗證**：
- SmokeCheck：存在理由——`SyncZonePacket.parse` 兩個 `designationZone` 寫入都在 Zone 分支之前、`setData` 只在畜牧區分支寫一次 `designationZone`，`write` 第一個讀的欄位是 `designationZone`；`removeGrass` 恰 2 個 `sendToRelative`，依序送 RegisterZone、SyncZone；全 jar 讀 `PacketType.SyncZone` 的只有 `removeGrass`×1、`DesignationZone.sync`×2、`SyncZonePacket.processServer`×1；`DesignationZone` 建構子先 `Rand.Next` 再 `getZoneById`，不為 null 就跳過 `allZones`，`DesignationZoneAnimal` 建構子沒有分支；全 jar 恰 3 個 `DesignationZone.load`；`processServer` 的 `sendToClients` 在 `removeDesignationZone` 之前。手術後四個方法文字（含 frames）只差這五個呼叫；helper 內每個原方法恰呼叫一次，封包載入不繞過補回。
- `ZoneSyncTest`（`build.ps1` [9zk/10]，on、off 兩個 JVM，自驗三個開關）：走真的 `parse`／`processServer`、真的 `INetworkPacket.sendToRelative` 與真的 `DesignationZone.load`，收件端用真 `ByteBufferReader` 解回。草地：建立者新增畜牧區、伺服器刪掉後，原版草地通知送給建立者的仍是那塊畜牧區的新增（原版負對照）；on 兩人都收到同一塊草地區的 `RegisterZone`、沒有 `SyncZone`，off 逐位元同原版；新建草地區的 `RegisterZone` 照原版。客戶端重播（原版負對照）：收到刪除後再收到真的草地 `SyncZone`，旁邊重畫的畜牧區被刪掉。載入：腳本化亂數讓暫時 id 撞到已載入的 id，原版那塊在畜牧區清單、不在 `allZones`（負對照）；on 補進 `allZones` 恰一次、已漏掉的那塊下次重送時補回，沒撞號不重複加入，非畜牧區型別照原版回 null。紀錄：新增、改名（舊名→新名、寬度變化）、刪除各一行，刪除行列出的 id 恰好是實際被刪掉的整組，帶刪除者帳號與位置；不存在的 id 不轉發也不記；轉發筆數 on／off 相同；每分鐘 30 行上限與補報。off：整個 JVM 零紀錄行。
- 實機 E2E（2026-10-18，本機 no-Steam 專用伺服器以 dist 為 classpath 最前面，客戶端是 Steam 本體；家族 E2E 情境 `zone-sync-mp`）：客戶端用原版 API 建三塊畜牧區（兩塊相連）、改名一塊、刪掉相連組的一塊，再建第四塊；伺服器用 Lua 刪掉第四塊（像別的玩家刪的），客戶端看到它消失後，伺服器在玩家旁邊讓 8 格草被吃掉（7 格更新既有草地區＝原版送 `SyncZone` 的那條路）。修補版：伺服器 console 依序記 3 行新增、1 行改名（舊名→新名）、1 行移除（`連帶 1 塊`＝相連的那塊）、1 行新增與首次生效行；第四塊沒有在客戶端復活，客戶端草地區的時間戳與伺服器相同。原版對照（三個 kill switch 全關）：第四塊在客戶端被加回來（伺服器上沒有），客戶端草地區的時間戳一直是 0，console 沒有 `[ZoneSync]`。開服載入撞號無法在實機穩定重現，只由 `ZoneSyncTest` 驗；兩輪開服讀檔都正常。

**退場**：官方在 `setData(Zone)` 或 `parse` 清掉畜牧區欄位、草地改用別的封包、建構子不再以暫時 id 查重時，SmokeCheck 的存在理由轉紅，屆時移除對應的手術；紀錄可以留著。

<a id="2cc"></a>
## 2cc. 安全屋內的畜牧區只有成員能刪（W67，server，預設 on）

**起因**：[2cb](#2cb) 調查到的 10-17 兩件，被刪的畜牧區都在受害者自己的安全屋內，刪的人不是那間的成員。原版任何玩家都能刪任何一塊畜牧區，連同相連的一起刪（2cb「原版機制」）。2026-10-18 服主裁定：壓到安全屋的畜牧區，只准那間的屋主、成員與管理員刪。

**判定**：W66 改道的 `SyncZonePacket.processServer` 在轉發前（`MdcSyncZoneLog.sendToClients`）先問 `zombie/mdc/ZoneDeleteGuard.denial`：
- 只看畜牧區的刪除（`zoneAdded` 是 false）。
- 送封包的連線具 `Capability.CanSetupSafehouses` 就放行。這是管理員，原版安全屋反作弊與 Safehouse MOD 用同一個判斷。
- 其他人：用伺服器的 `getAllDZones` 算出接著會被刪的整組，只要其中一塊（任何樓層，地下室也算）和某間安全屋的範圍重疊，連線的帳號或連線上任一位玩家就必須是那間的屋主或成員（原版 `SafeHouse.playerAllowed(String)`：成員名單或屋主）。Safehouse MOD 管理的安全屋，屋主欄是 MOD 的標記，真正的屋主與所有分享對象都在原生成員名單裡。
- 整組有一塊不符就整組拒絕：原版刪一塊就是刪整組，不能只刪一部分。

**拒絕時**：不轉發給其他玩家，並把封包的 `zoneAdded` 設成 true。原版 `processServer` 在轉發之後才讀它（javap offset 16），讀到 true 就不呼叫 `removeDesignationZone`。刪除者的客戶端送出前已經先刪掉整組（原版面板呼叫 `DesignationZoneAnimal.removeZone(zone, true)`），所以 `ZoneDeleteGuard.reject` 把伺服器上的整組逐塊用新的 `SyncZonePacket` 當成新增送給他，再用伺服器聊天送一行中英提示：

```text
這塊畜牧區（或和它相連的畜牧區）在別人的安全屋裡，只有那間安全屋的成員能刪除。 / This livestock zone, or one connected to it, is inside someone else's safehouse. Only its members can remove it.
```

console 記一行（不受 `-Dmdc.zoneSyncLog` 影響，同樣每分鐘最多 30 行）：

```text
[MinidoracatJavaPatch][ZoneSync] 拒絕移除 zone=<id> "<名稱>" <x>,<y>,<z> <寬>x<高> 連帶 <n> 塊[ […]] 安全屋 <x>,<y> <寬>x<高> owner=<屋主欄> by=<帳號>@<x>,<y>,<z>
[MinidoracatJavaPatch][ZoneSync] 首次生效：安全屋內的畜牧區只有成員能刪（-Dmdc.zoneDeleteGuard=0|off 回原版）
```

允許的刪除照原版，並照 W66 記一行「移除」。判定時出例外就照原版刪除，並記一行原因。

**影響面**（10-18 07:30 存檔唯讀統計，安全屋取自 `map_meta.bin` 的原生清單）：663 塊畜牧區分成 546 組；110 塊壓到 372 間安全屋，含這些塊的 86 組會受保護，其中 70 組全在同一間內。6 組另含安全屋外的 11 塊：外面那塊若屬非成員，還連著時他刪不掉自己的那塊，要請屋主或管理員處理。11 組跨兩間以上安全屋，每組都有共同成員，沒有一組只剩管理員刪得掉。

**手術**：沒有新的改道，掛在 W66 改道的同一個呼叫上（同一個呼叫只能改道一次）；新增 helper `zombie/mdc/ZoneDeleteGuard`。

**kill switch**：`-Dmdc.zoneDeleteGuard=0|off`，需重啟；與 W66 的三個開關各自獨立。

**部署**：manifest 新增 `zombie/mdc/ZoneDeleteGuard.class`，`MdcSyncZoneLog.class` 與 `PatchInfo.class` 換新（141 → 142 個 class）。上線後確認橫幅指紋、`[mdc-javagate] OK: 142`；第一次有人刪畜牧區時出現首次生效行。

**不處理**：
- 改名與新增：照原版，誰都能改別人畜牧區的名字，也能在別人的安全屋裡畫畜牧區。原版面板不能改大小；改過的客戶端可以用改名封包改寬高，未處理。
- 不在安全屋的畜牧區：照原版，靠 W66 的紀錄查是誰刪的。
- 客戶端撞號讓改名變成刪除（2cb「不處理」）：在別人的安全屋內會被這刀擋下並補回；自己的照原版刪。

**守門與驗證**：
- SmokeCheck：存在理由——`processServer` 恰一個 `zoneAdded` 讀取，在 `sendToClients` 之後、`removeDesignationZone` 之前，緊接 `ifne`；`SafeHouse.playerAllowed(String)` 只看成員名單與屋主；`setData` 以 `values[1]` 設 `zoneAdded`、`write` 用 `DesignationZone.save` 送整筆；`ChatServer.sendMessageToServerChat(連線, 文字)` 存在。helper 契約——轉發前恰一次 `denial`，拒絕時恰一次寫 `zoneAdded` 與一次 `reject`；`reject` 逐塊 `setData`＋`sendToClient`、一次聊天提示；成員判斷只走 `playerAllowed`，管理員看 `CanSetupSafehouses`。
- `ZoneSyncTest`（`build.ps1` [9zk/10]，on、guardoff（只關 W67）、off 三個 JVM）：三間安全屋、六塊畜牧區、四條連線（屋主、外人、成員、具 `CanSetupSafehouses` 的管理員），走真的 `parse`／`processServer`。on：外人刪屋內那塊、刪相連組在屋外的那塊、刪屋子底下地下室那塊，以及屋主刪跨到別人安全屋的那組，全部拒絕——伺服器整組都在、其他三人收不到轉發、刪除者收到整組逐塊的新增（解回的 id 恰好是整組），記一行「拒絕移除」帶安全屋與刪除者；外人刪不在安全屋的那塊、成員刪屋內那塊、管理員刪跨兩間的那組、屋主刪地下室那塊，照原版刪整組並轉發給其他三人。guardoff、off：八個案例全部照原版刪整組（原版負對照）。
- 實機 E2E（2026-10-18，本機 no-Steam 專用伺服器以 dist 為 classpath 最前面，客戶端是 Steam 本體；家族 E2E 情境 `zone-guard-mp`，test 用一般帳號）：伺服器在玩家旁邊開一間屬於別人的安全屋，客戶端用原版 API 畫三塊畜牧區（屋內一塊、和它相連而跨出屋外一塊、屋外一塊），照原版面板的做法刪屋內那塊。修補版：伺服器記 `拒絕移除 … 連帶 1 塊 … 安全屋 … by=test`，兩塊都還在伺服器上；客戶端送出前已先刪掉兩塊，4 秒後兩塊都被補回，聊天框收到中英提示。刪屋外那塊照原版刪掉；伺服器把 test 加成成員後再刪屋內那塊，照原版連同相連的一起刪掉。原版對照（`-Dmdc.zoneDeleteGuard=off`）：外人刪屋內那塊，伺服器連同相連的一起刪掉，客戶端也沒有了，聊天框只有原版的歡迎訊息。

**退場**：官方加上畜牧區的擁有者或安全屋檢查時重估；`processServer` 的讀取順序變了（SmokeCheck 轉紅）就要改寫。

<a id="2cd"></a>
## 2cd. 房間表被兩條執行緒同時寫（W68，client，預設 on；client 包 0.2.9）

**症狀**（2026-10-19 玩家回報，裝著 client 包 0.2.8；同一個缺陷在 42.20.4 已回報 TIS [101035](https://theindiestone.com/forums/topic/101035-42204-mp-client-kicked-to-main-menu-isometacellisorooms-hashmap-raced-between-main-loop-and-world-streamer-thread-aioobe-in-recalculatebuildingandroomids/)，至今沒有回覆）：附近有人蓋或拆東西、自己這邊正在載入地圖時，被斷線送回主選單。玩家的 client log（42.21.0 `4a0e9546ec`）只有一條例外：`NullPointerException: Cannot read field "def" because "isoRoom" is null at WorldRegionToMetaGrid.recalculateBuildingAndRoomIDs(WorldRegionToMetaGrid.java:468)`，往上是 `removeFromMetaGrid` ← `removeUserDefinedBuildingsFromCell` ← `WorldRegionToMetaGrid.clientProcessBuildings` ← `DataRoot.clientProcessBuildings` ← `IsoRegions.update` ← `IngameState.updateInternal`。42.20.4 的回報是同一個方法的 `ArrayIndexOutOfBoundsException: Index 924 out of bounds for length 924`（經 `addToMetaGrid`）。那位玩家的 log 有 `[StaleRoomGuard] active=true`，W57 這次沒有介入，修補包的 class 也不在堆疊上。

**根因**（javap 對 42.21.0 jar `e1a69eb7`；LineNumberTable：line 468＝`recalculateBuildingAndRoomIDs` offset 257–263，正把 `new ArrayList<>(isoRooms.values())` 複製出來的 IsoRoom 逐一以 `isoRoom.def.id` 放回）：
- `IsoMetaCell.isoRooms`、`isoBuildings` 是一般 `HashMap`。World Streamer 執行緒反序列化 chunk 時，`IsoGridSquare.setRoomID` 經 `IsoChunk.getRoom` 呼叫 `IsoMetaGrid.getRoomByID`，查不到就建新的 IsoRoom、IsoBuilding 並 `put` 進兩張表。整條路徑沒有鎖。
- 附近有人蓋、拆或打壞牆、門、地板時，主執行緒的 `clientProcessBuildings` 拆掉重建同一個與相鄰 cell 的自建建築：`removeRoomDef` 從 `isoRooms` 移除房間，每拆或建一棟就呼叫一次 `recalculateBuildingAndRoomIDs`，把兩張表的 values 複製到 `ArrayList`、清空、再逐一放回。這邊也沒有鎖，也不等 streamer。
- 兩條執行緒同時寫同一個 HashMap，記錄的 size 和走得到的節點數就對不上：多一筆時複製越界（AIOOBE），少一筆時複製出來的陣列尾端是 null，放回時讀 `isoRoom.def` 就 NPE（這位玩家）。jar 裡沒有地方把 null 放進這兩張表，null 只可能來自並行修改。例外由 `IngameState.updateInternal` 接住，玩家被斷線送回主選單。
- 時好時壞：要剛好在 streamer 補房間時重建。附近一直有人施工、自己又在移動（chunk 不斷載入）時最容易遇到。與 W57（[2bu](#2bu)）是同一個上游缺陷：主執行緒重建 metagrid 時不和 World Streamer 協調。W57 是交接中的 chunk 拿到被清空的房間，這裡是兩條執行緒同時寫同一張表。

**手術**：helper `zombie/mdc/MetaGridLock` 持有一把公平的 `ReentrantLock`。jar 內每一個 `IsoMetaGrid.getRoomByID(J)` 呼叫點，以及 `DataRoot.clientProcessBuildings` 內唯一的 `WorldRegionToMetaGrid.clientProcessBuildings(ArrayList)`，都 1:1 改道到它（receiver 變第一參數，3 bytes 換 3 bytes、frames 原樣），各自 `expectedHits = 1`：

| 類別 | 方法 | 改道的呼叫 | 誰會走到 |
|---|---|---|---|
| `IsoChunk`（與 W57 同一個 ClassPatch） | `getRoom(J)` | `getRoomByID` | `setRoomID`：streamer 反序列化 chunk、重建的 `updateSquares`、W57 補綁 |
| `RoomDef` | `getIsoRoom()` | `getRoomByID` | 主執行緒 `doLoadGridsquare` 等 |
| `IsoBuilding` | `CreateFrom(BuildingDef, IsoMetaCell)` | `getRoomByID` | 只在 `getRoomByID` 裡（重入） |
| `FBORenderCutaways` | `CalculateBuildingsToCollapse()` | `getRoomByID` | 主執行緒準備畫面 |
| `MetaGridPacket` | `processClient(UdpConnection)` | `getRoomByID` | 收到房間開關燈封包 |
| `DataRoot` | `clientProcessBuildings()` | `WorldRegionToMetaGrid.clientProcessBuildings` | 主執行緒重建 |

helper 照原版呼叫原方法一次，回傳值與例外不變。重建期間別的執行緒要查或補房間，等重建做完；有執行緒在查或補房間時，重建等它做完。公平鎖：主執行緒排隊後，streamer 下一次查房間排在它後面，所以主執行緒最多等一次查房間。

**為什麼不會死結**（三點都由 SmokeCheck 鎖進建置期）：
- 拿著鎖的 `getRoomByID` 不等任何東西：它在 jar 內的遞移呼叫（33 個方法，含 `IsoRoom`、`IsoBuilding`、`BuildingDef` 的建構子與 `CreateFrom`）沒有 synchronized、monitorenter、native，也不呼叫 JDK 的等待 API。唯一碰到的 JDK 鎖是 `IsoBuilding.rooms`（`Vector`）自己的方法鎖，它不回呼。
- streamer 走到 `IsoChunk.getRoom` 的每一層都不拿著鎖往下呼叫（沒有 synchronized、monitorenter，也不直接取得 j.u.c 鎖、號誌或 FileChannel 鎖）：`WorldStreamer` 的 `threadLoop`、`loadReceivedChunks`、`DoChunk`、`DoChunkAlways`，`IsoChunk` 的 `LoadChunk`、`LoadOrCreate`、`LoadFromDisk`、`LoadFromBuffer`、`LoadFromDiskOrBuffer`、`LoadFromDiskOrBufferInternal`，新 chunk 的 `CellLoader` 與 `IsoCell.PlaceLot`，以及 `IsoGridSquare.setRoomID`。chunk 檔的讀寫鎖只在 `SafeRead`、`SafeWrite` 裡，反序列化之前就放掉了。
- 重建拿著鎖時可以進別的 monitor（`ObjectPool`、log 等；等鎖的 streamer 手上沒有它們），但不能等 streamer：`clientProcessBuildings` 的遞移呼叫（只走宣告的實作，3972 個方法）完全不碰 `WorldStreamer`。這個閉包裡會讓執行緒等待的 JDK 呼叫只有 8 處，都已逐一看過：Lua 除錯器巢狀畫面迴圈裡的 render 同步（`SpriteRenderer` 兩處、`RenderContextQueueItem`、`TextureDraw` 的兩個 `Future.get`、`UIManager$Sync` 的 `sleep`）、`IsoSpriteInstance` 物件池的自旋，以及只在伺服器送毒氣封包時才走到的 `UdpConnection.startPacket` 鎖；客戶端重建時都不會等到 streamer。主執行緒整個 frame 都拿著 `MainThread.m_contextLock`，但拿著本鎖的 `getRoomByID` 不會去要它。

所以等鎖的執行緒手上沒有重建需要的鎖，拿著鎖的執行緒也不會反過來等它們。

**kill switch**：`-Dmdc.metaGridLock=off`（或 `0`）一律不上鎖，與原版相同，需重啟。第一次使用時在 console.txt 記一行 `[MinidoracatJavaPatch][MetaGridLock] active=true|false`（設了旗標時附原值）。重建結束時有執行緒在等，就記一行 `clientProcessBuildings (<n> changed cells) held the lock <ms> ms; <k> thread(s) waited instead of touching the room maps mid-rebuild (#<n>)`，每次啟動最多 20 行；原版在這種時候就是兩邊同時碰房間表。

**不處理**：
- MOD 的 Lua 直接呼叫 `getMetaGrid():getRoomByID(...)`（原版 Lua 沒有）：走反射，改道不到。
- 同一類的其他未同步存取：streamer 反序列化時讀的 `IsoMetaChunk` 房間陣列（`getRoomAt`、`getEmptyOutsideAt`），以及 `IsoCell.roomList`（`getRoomByID` 在鎖內加入，主執行緒其他地方讀時不上鎖）。沒有回報，不在這次範圍。
- 伺服器：`clientProcessBuildings` 只在客戶端與單機跑。client 包 0.2.x（loose class）時，自己開主機的伺服器行程也從同一個安裝目錄載入這個包，伺服器的 `getRoomByID` 也經過這把鎖，只是多了互斥，結果不變；0.3.0 起那個行程不帶 agent，不經過這把鎖。

**守門與驗證**：
- SmokeCheck（兩個變體）：存在理由——`isoRooms`、`isoBuildings` 是 `HashMap`，`getRoomByID` 沒有鎖並 `put` 兩張表，`recalculateBuildingAndRoomIDs` 複製兩張表的 values 後清空重填，`setRoomID` 經 `IsoChunk.getRoom` 呼叫 `getRoomByID`（TIS 換成並行安全的表或自己加鎖就轉紅，屆時重估撤刀）。呼叫點清冊——全 jar 的 `getRoomByID` 恰 5 個呼叫點、`clientProcessBuildings` 恰 1 個，新增或搬走都轉紅。手術後這 6 個方法除了被改道的呼叫，文字（含 frames）與原版相同。不死結的三個依據（上段）都在建置期重算：`getRoomByID` 閉包（虛擬呼叫含 jar 內所有覆寫）零違規、streamer 各層零持鎖、重建閉包不碰 `WorldStreamer` 且等待呼叫與已審的 8 處逐字相同（多一處、少一處都轉紅，要重新稽核）。helper 開、關兩條路各呼叫原方法一次，鎖是公平的。LoadCheck：兩個 helper 方法是 public static、簽名一致。
- `MetaGridLockBehaviorTest`（兩個變體各跑 on、off）：真的 `IsoMetaGrid` 一個 cell、600 間自建房，走改道後的 `IsoChunk.getRoom`、`IsoBuilding.CreateFrom`、`DataRoot.clientProcessBuildings`。`DataRoot.changedCells` 換成 `isEmpty()` 會先跑測試動作的清單，動作就在原版 `clientProcessBuildings` 的第一行執行，也就是拿著鎖的那一段。判定不靠計時，看執行緒是排進鎖的佇列（`hasQueuedThread`）還是直接做完，5 秒只是防卡死。on：重建進行中，另一條執行緒的 `getRoom` 排進佇列，重建做完才查到同一間房，並記一次等待；另一條執行緒停在 `getRoomByID` 裡建房間時，重建排進佇列等它做完，`CreateFrom` 的重入照常；真的 `recalculateBuildingAndRoomIDs` 重建 5000 次，期間 streamer 連續查房間（5,600 次以上，兩邊交錯），兩邊零例外，兩張表走得到的筆數等於記錄的大小。off（原版負對照）：重建進行中，另一條執行緒直接查完；另一條執行緒在建房間時，重建直接做完。
- 拋棄式重現（原版 jar，兩邊都走改道後的呼叫點；900 間房，每次「進服」200 ms，主執行緒出第一個例外就結束）：`-Dmdc.metaGridLock=off` 300 次全部出事——AIOOBE 272 次、沒有訊息的 NPE 16 次、`"isoBuilding" is null` 9 次、`"isoRoom" is null` 3 次（與玩家 log 逐字相同）。上鎖時 300 次、共 2,150,991 次重建，零例外。
- 實機 E2E（2026-10-19，本機 SP `-debug`，客戶端從裝了 0.2.9 標準版開發建置的遊戲複本開；`stale-room-sp` 情境，即 W57 的實機重現：8 間自建房，12 輪「傳送到約 4000 格外 6 秒 → 傳回 → 8 秒內每個 tick 在起點旁拆／放一面牆」，chunk 一邊載入、主執行緒一邊重建）：`RESULT PASS`，每輪 8 間房都認得，零例外，40,857 幀 p50 5 ms、p95 9 ms、最大 199 ms。console 有 `[MetaGridLock] active=true` 與 11 行等待（重建拿著鎖 0.4–4.7 ms，期間 1 條執行緒等著查房間，原版這 11 次都是兩邊同時碰房間表），W57 照常補綁（記滿 20 行）。原版的競態要剛好撞在 HashMap 寫入的同一刻，這個情境 12 輪重現不出來（2026-10-09 的 0.2.6 輪次也沒有），原版負對照以上一條的拋棄式重現為準。

**退場**：官方修好後（SmokeCheck 的存在理由轉紅）從 `PatchConfig.client()` 移除本刀，並刪除 helper 與測試。

### 2026-11-10 42.22.2 對版

`MetaGridPacket`、`DataRoot` 整個 class 未變，`IsoBuilding.CreateFrom`、`RoomDef.getIsoRoom`、`IsoChunk.getRoom` 與兩個建構子、`FBORenderCutaways.CalculateBuildingsToCollapse` 逐指令未變；`IsoChunk.loadInMainThread` 只差 `getObjects` 回傳型別。SmokeCheck「會等待的 JDK 呼叫與已審清單相同（3947 個方法）」在 42.22.2 照樣通過，原樣保留。

<a id="2ce"></a>
## 2ce. 實體 ID 撞號時照常移除（W69，server，預設 on）

**症狀**（2026-10-19 玩家回報）：撿起大型晾曬架後，原地留下看得到、選得到，但撿起、拆解、大錘都沒反應的殘件，那裡也放不了別的東西，重登後還在。伺服器 console 在撿起那一刻有：

```text
ERROR: Entity ... GameEntityManager.checkEntityIDChange> idToEntityMap(<id>)=WoodFloorLvl3:floors_interior_tilesandwood_01_45:..., expected null for null:crafted_05_84:...
java.lang.RuntimeException: Stored entity mismatch
    GameEntityManager.UnregisterEntity ← GameEntity.removeFromWorld ← IsoObject.removeFromWorld ← IsoThumpable.removeFromWorld
    ← RemoveItemFromSquarePacket.removeItemFromMap ← GameServer.RemoveItemFromMap ← IsoGridSquare.transmitRemoveItemFromSquare ← Lua pickUpMoveableInternal
```

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `IsoObject.getEntityNetID` 以 x、y、z 與物件在格子清單的序號組成 ID（`x + y<<16 + z<<32 + 序號<<40`），但 `isFloor()` 為真時序號一律算 0。玩家後蓋的地板（`WoodFloorLvl3` 等建造實體）在格子裡已有牆或家具時會加在清單後面，這時排第 0 個的實體算出來的 ID 與地板相同。
- 先登記的那個佔住 `GameEntityManager.idToEntityMap` 的這一格：`RegisterEntity` 遇到已有就不登記；物件換序號時 `checkEntityIDChange` 拿掉舊 ID，新 ID 被佔就只記一行 `expected null for`、不放進去，`addedToEntityManager` 仍是 true。
- 伺服器移除它時，`UnregisterEntity(GameEntity, boolean)` 先 `remove(ID)`（拿走的是地板），發現不是自己就丟 `Stored entity mismatch`；ID 表沒有它就直接 return。兩條路都沒有把它移出 engine，`addedToEntityManager` 也不清。
- 呼叫端 `RemoveItemFromSquarePacket.removeItemFromMap` 在 `removeFromWorld` 之後才 `removeFromSquare`，而 `GameServer.RemoveItemFromMap` 在這之前就把移除封包送給附近客戶端：客戶端刪了，伺服器留著，玩家重登、重新載入那一格時物件又出現。多格家具的整組迴圈（`transmitRemoveItemFromSquare`）在某一格丟例外就中斷，那一格和排在它後面的格子都留在伺服器上（這次 2×2 的晾曬架留下 3 格，客戶端只刪了前 2 格）。整組缺了一格之後，撿起、拆解、大錘都要求整組都在（`IsoObjectUtils.getSpriteGridMultiTileObjects`），永遠拆不掉，也擋住那幾格的放置。
- chunk 卸載時（`ServerMap$ServerCell.Unload` → `IsoChunk.removeFromWorld`）同一個例外中斷整個 cell 的卸載，由 `ServerMap.postupdate` 接住，下一個 tick 重試；地板在 ID 表的登記已被拿掉，之後它移除時同樣留在 engine（推論）。
- 正式服 10-11～10-19 的 console：`Stored entity mismatch` 248 次，19 次在移除時（撿起、拆解、大錘、建造升級時移除前一階段），其餘在 chunk 卸載。撞號的多是 `WoodFloorLvl3`、`GravelFloor` 與牆、牆框、圍欄。

**手術**：`GameEntity.removeFromWorld(Z)` 唯一的 `GameEntityManager.UnregisterEntity(GameEntity, boolean)`（javap offset 13）改道 `zombie/entity/MdcEntityIdGuard.unregister`，掛在 W35 的 `GameEntity` ClassPatch（同一 class 只能有一個 ClassPatch）。helper 放在同一個 package，讀得到 package-private 的 `UnregisterEntity` 與 `addedToEntityManager`；ID 表是 private，開機時以反射取一次，取不到就記 anomaly、一律直通原版。只在伺服器、實體已登記時介入：
- ID 表那一格就是自己：直接呼叫原版。
- 存的是別的實體（撞號）或空的（未登記）：先把自己放進那一格，呼叫原版照常移除（離開 engine，需要時轉存 MetaEntity），再把原本的實體放回。那一格仍空著才放回；轉存的 MetaEntity 沿用同一個 ID，它佔著時以它為準，記 `holderBack=0`。
- ID 算法不動：客戶端用同一套算法算 ID，只改伺服器兩邊會對不上。原版客戶端那條路本來就不丟例外。

console（每分鐘最多 20 行，超過的只計數，下一分鐘第一次記錄前補一行筆數；心跳每 30 分鐘一行）：

```text
[MinidoracatJavaPatch][EntityIdGuard] 撞號仍照常移除 id=<id> at=<x>,<y>,<z>#<序號> entity=<名稱:sprite> holder=<名稱:sprite> holderBack=1 offload=0
[MinidoracatJavaPatch][EntityIdGuard] ID 未登記仍照常移除 id=<id> at=<x>,<y>,<z>#<序號> entity=<名稱:sprite> offload=1
[MinidoracatJavaPatch][EntityIdGuard] 首次生效（-Dmdc.entityIdGuard=0|off 回原版）calls=… collisions=… missing=… notRestored=… anomalies=…
```

**kill switch**：`-Dmdc.entityIdGuard=0|off`，需重啟。

**部署**：manifest 新增 `zombie/entity/MdcEntityIdGuard.class`，`GameEntity.class` 與 `PatchInfo.class` 換新（142 → 143 個 class）。上線後確認橫幅指紋、`[mdc-javagate] OK: 143`，第一次有物件移除時出現首次生效行。

**不處理**：
- ID 撞號本身：兩個實體仍共用一個網路 ID，以這個 ID 定址的實體封包只找得到 ID 表裡的那個。要根治得改 ID 算法，客戶端也要一起改。
- 已經留在伺服器上的殘件：本刀只讓之後的移除照常完成。缺了幾格的多格家具，原版玩法拆不掉，要由管理員用除錯選單 Brush Tool → Destroy tile 逐格刪（`SledgehammerDestroyPacket` 按序號直接刪，不檢查整組），或在伺服器端清除。
- `GameEntity.reset()` 與 `onUnEquip()` 呼叫的單參數 `UnregisterEntity`：正式服的例外都不在這兩條路上，不改。

**守門與驗證**：
- SmokeCheck：存在理由——`UnregisterEntity(GameEntity,Z)` 恰一處 `new RuntimeException("Stored entity mismatch")` 並 `athrow`，兩條分支各一次 `LongMap.remove`；`IsoObject.getEntityNetID` 以 `isFloor` 決定序號並經 `checkEntityIDChange` 換號（TIS 修掉任一條就轉紅，重估撤刀）。呼叫點清冊——全 jar 對 `UnregisterEntity(GameEntity,Z)` 只有 `GameEntity.removeFromWorld(Z)` 與單參數多載各一。手術後 `removeFromWorld(Z)` 除了被改道的呼叫，文字（含 frames）與原版相同。helper 呼叫原版 `UnregisterEntity(GameEntity,Z)` 三處（兩條直通、一條修補），不呼叫單參數多載、不自己丟例外。
- `MdcEntityIdGuardTest`（`build.ps1` [9zl/10]，on、off 兩個 JVM）：走 dist 內已 patch 的 `removeFromWorld(Z)` 與真的 `UnregisterEntity`、`Engine`、`getEntityNetID`。撞號（殘件排第 0 個、後蓋的地板排第 1 個，ID 表存的是地板）：on 不丟例外，殘件離開 engine 並取消登記，ID 表仍是地板，之後移除地板照常；off（原版負對照）丟 `Stored entity mismatch`，殘件仍在 engine，地板的登記被拿掉，再移除一次殘件也留在 engine。ID 未登記：on 離開 engine，原版留在 engine。正常移除兩邊相同。

**退場**：官方修好 ID 算法或 `UnregisterEntity` 的處理（SmokeCheck 存在理由轉紅）時重估。

### 2026-11-10 42.22.2 對版

**存在理由大半被原版修掉，改道保留、待裁定是否撤刀**（`IsoObject.getEntityNetID`、`GameEntityManager.UnregisterEntity(GameEntity,Z)` 以 javap 對 42.22.2 jar 核對）：

- `getEntityNetID` 不再呼叫 `isFloor()`，地板也用實際序號——本節根因第一條（地板一律算序號 0）已修。
- `UnregisterEntity` 開頭（null 檢查之後、`addedToEntityManager` 檢查之前）先 `Engine.removeEntity`：ID 表沒有它或撞號時，實體也已離開 engine。但撞號仍丟 `Stored entity mismatch`（佔號實體的登記被拿掉、被移除的實體不取消登記、不轉存 MetaEntity，`removeItemFromMap` 仍停在 `removeFromSquare` 之前）；ID 未登記仍直接 return（不取消登記、不轉存）。
- `checkEntityIDChange` 與 42.21 逐指令相同：換號時新號被佔，會先呼叫佔號物件的 `getEntityNetID()`（序號變了就自己換號、離開格子就回 -1 並清掉那一格），所以「同格前面的物件被移走、序號往前移」不會撞號（測試鎖住這點）。42.22.2 已知會撞號的來源因此只剩推論中的情形（ID 表那一格被沒有格子、或不是 IsoObject 的實體佔著），沒有實例。

手術點 `removeFromWorld(Z)` 逐指令未變，改道原樣保留。SmokeCheck 存在理由改釘 42.22.2 的形狀：`UnregisterEntity` 仍丟 mismatch、兩次 `LongMap.remove`、開頭 `Engine.removeEntity` 恰 1；`getEntityNetID` 不呼叫 `isFloor`、經 `checkEntityIDChange` 換號；`checkEntityIDChange` 新號被佔只記錯誤（`put` 1、`error` 2）。`MdcEntityIdGuardTest` 改成：42.22 地板與第 0 個物件不同 ID、序號往前移時原版自癒（兩邊相同）、ID 表那一格直接放別的實體的撞號（on 照常移除並放回；off 丟例外、拿掉佔號實體的登記）、ID 未登記（兩邊都離開 engine，on 另外取消登記）、正常移除；測試格子的物件清單由已刪除的 `PZArrayList` 改成 `ArrayList`。

**待裁定**：上線後看 `[EntityIdGuard]` 心跳的 `collisions`／`missing`；一週都是 0 就撤刀（刪改道、helper、SmokeCheck W69 段、測試與 build.ps1 [9zl/10]），`missing` 不是 0 就保留（原版那條路不取消登記也不轉存）。

<a id="2cf"></a>
## 2cf. Bandit Raid 劇情無限迴圈（W70，server，預設 on）

**症狀**（2026-10-24 正式服）：一次加了三張地圖 MOD 後約 55 分鐘，主迴圈停在同一幀約 10 分鐘（`MainLoopWatchdog` 12 份快照），heap 從 26 GB 漲到 40 GB 上限，全服卡黑邊、新連線進不來，最後由健康檢查重開。12 份快照都停在同一條路徑：

```text
RandomizedBuildingBase.addZombies／RandomizedWorldBase.createRandomDeadBody
  ← RDSBanditRaid.randomizeDeadSurvivor(RDSBanditRaid.java:143／149)
  ← RBBasic.addRandomDeadSurvivorStory ← RBBasic.randomizeBuilding ← RandomizedBuildingBase.ChunkLoaded
  ← IsoChunk.randomizeBuildingsEtc ← IsoChunk.doLoadGridsquare ← ServerMap$ServerCell.RecalcAll2 ← ServerCell.Load2
  ← ServerMap.preupdate ← GameServer.main
```

關機存檔把迴圈生出來的殭屍和屍體存了下來：那棟樓的 8 個 chunk 檔各 11–16 MB（平常 9–40 KB），所在 cell 的 `zpop` 檔從 113 KB 變成 1.5 MB。重開後只要有人靠近，伺服器就掉到 1.3 FPS（物件清單平均 4.5 萬，平常 3–5 千）。這些要停服另外清理，本刀只防止再發生。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `randomizeDeadSurvivor` 在房間數大於 5 的建築先算 `size = min((int) Math.floor(房間數 / 10), 10)`（offset 677–695），再跑 `size` 輪，每輪 `addZombies` 2–3 隻、`createRandomDeadBody` 2–3 具。
- 外層迴圈的計數器是 local slot 9（offset 701 `istore 9`、703 `iload 9; iload_2; if_icmpge`、793 `iinc 9, 1`），內層放屍體的迴圈也用 slot 9（756 `istore 9`、787 `iinc 9, 1`）。內層跑完時計數器等於屍體數 2 或 3，外層加 1 後回到 3 或 4。
- 所以 `size` ≥ 5 時外層永遠跑不完；`size` = 4 時每輪有一半機會再跑一輪，但會結束。`isValid` 不選超過 100 間房的建築，受影響的是 50–100 間房的建築。`getRandomRoomNoKids` 回 null 的那一輪不歸零計數器，但大樓幾乎都找得到房間。
- 觸發條件：建築沒被探索過、世界存活滿 30 天（`setMinimumDays(30)`）、從死亡倖存者劇情抽中 Bandit Raid（權重 1）。正式服原版地圖的建築大多早已探索過，新加的地圖區域整片都是新的，才會碰到。

**手術**：`RDSBanditRaid.randomizeDeadSurvivor` 唯一的 `Math.floor(D)D`（offset 682，算 `size` 那一行）1:1 改道 `zombie/mdc/BanditRaidLoopGuard.floor`：結果大於 4 時回 4，其餘照 `Math.floor`。原版 40–49 間房（`size` = 4）的建築迴圈本來就會結束，所以 50–100 間房的建築改照 40–49 間房的方式跑；49 間房以下行為完全不變。內層計數器不改：要換 local slot 或加指令，不是既有的同形手術。

console（每攔下一次一行，前 50 次之後每 1000 次一行）：

```text
[MinidoracatJavaPatch][BanditRaidLoopGuard] 攔下 Bandit Raid 無限迴圈：輪數 <n> → 4（房間數約 <n×10> 以上）clamped=<累計>（-Dmdc.banditRaidLoopGuard=0|off 回原版）
```

**kill switch**：`-Dmdc.banditRaidLoopGuard=0|off`，需重啟。

**部署**：manifest 新增 `zombie/mdc/BanditRaidLoopGuard.class` 與 `RDSBanditRaid.class`，`PatchInfo.class` 換新（143 → 145 個 class）。上線後確認橫幅指紋與 `[mdc-javagate] OK: 145`；攔下行只在抽中這個劇情的大樓載入時出現。

**不處理**：
- 已經生出來的殭屍和屍體：本刀只防止再發生。2026-10-24 那棟樓在停服時重置 chunk，並把 `zpop` 換回事發前的備份。
- `size` = 4 的建築每輪一半機會多跑一輪：原版行為，會結束，不改。

**守門與驗證**：
- SmokeCheck：存在理由——方法內恰一個 `Math.floor`，之後 `d2i; istore` 存成 size，外層迴圈 `iload i; iload size; if_icmpge` 的迴圈體內有 `iconst_0; istore i`（內層重用同一個計數器；TIS 修掉就轉紅，重估撤刀）。手術後除了被改道的呼叫，方法文字（含 frames）與原版相同，`RDSBanditRaid` 其餘方法不變；helper 內恰一次 `Math.floor`。
- `BanditRaidLoopGuardTest`（`build.ps1` [9zm/10]，on、off 兩個 JVM）：同一個 JVM 載入 jar 裡的原版與 dist 內手術後的 `RDSBanditRaid`，只把碰世界與亂數的呼叫（`Rand` 15 處、取房間 6、`addZombies` 3、屍體 3＋3、車 1、世界 3）換成替身（世界格子一律 null、亂數照種子），迴圈、計數器與分支照原 bytecode 跑，以替身被呼叫的順序當紀錄。1–49 間房 × 40 個種子（取房間有 1/4 機會落空）兩份逐筆相同；50–100 間房、永遠找得到房間時，原版 33 組全部超過 5000 次替身呼叫（負對照），on 的 1020 組全部跑完、每組都和同種子的 45 間房紀錄相同、各 clamped 一次；off 跟原版一樣停不下來。

**退場**：官方修好內層迴圈的計數器（SmokeCheck 存在理由轉紅）時撤刀。

**2026-11-10 42.22.2 對版**：保留。`randomizeDeadSurvivor` 唯一 `Math.floor` 的語境（`/10`→`i2d`→`floor`→`d2i`→夾 10）與內外層共用 slot 9 都沒變，差異只有 `getObjects()` 改回傳 `List`。`BanditRaidLoopGuardTest` on／off 通過。

<a id="2cg"></a>
## 2cg. 雞舍內動物產蛋不搜尋畜牧區雞舍（W72，server，預設 on）

**症狀**（2026-10-25 正式服，45–48 人、FPS 9.2–9.6、主執行緒 CPU 94%）：60 份主執行緒 dump 有 3 份停在 `DesignationZoneAnimal.getZone`，其中 2 份是同一條路徑：

```text
DesignationZoneAnimal.getZone ← DesignationZoneAnimal.getAllDZones ← DesignationZoneAnimal.getHutchsConnected
  ← AnimalData.getRegionHutch ← AnimalData.checkEggs ← IsoHutch.updateAnimalInside ← IsoHutch.update
  ← HutchManager.updateAll ← IsoWorld.updateInternal
```

正式服有 666 塊畜牧區；`getZone` 每次線性掃整份清單，`getAllDZones` 對整組相連畜牧區沿四邊外一格逐格呼叫它。以正式服畜牧區幾何在本機用真 jar 量，一次 `getHutchsConnected` 平均 33.6 µs（雞舍大小的單塊畜牧區 15.1 µs）。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `IsoHutch.update` 每個 tick 對雞舍內每隻動物呼叫 `AnimalData.checkEggs(cal, false)`。蛋時間到了的動物會在 offset 254、261 各算一次 `getRegionHutch()`，每次又呼叫 3 次 `getHutchsConnected()`（offset 32 `isEmpty`、45 `size`、55 `get`），也就是每隻每 tick 6 次整組畜牧區相連搜尋。
- 雞舍內的動物 `parent.hutch != null`，所以 offset 257 `ifnull`、267 `ifne`（`isDoorClosed`）、277 `ifnonnull`（讀 `IsoAnimal.hutch`）三條路都跳到同一個 offset 351（`else if (parent.addEgg(false))`）：搜尋結果對雞舍內的動物不影響任何分支。
- `addEgg(false)` 對雞舍內的動物是 `hutch.addAnimalInNestBox`：產蛋箱都有母雞或都已有 10 顆蛋時回 false，`eggTime` 不歸零，於是下一個 tick 重來。雞舍滿、蛋沒人撿時，每隻這樣的母雞每 tick 白算 6 次搜尋（約 90–200 µs）。
- 搜尋一路（`getRegionHutch` → `getHutchsConnected` → `getAllDZones` → `getZone`、`IsoAnimal.getConnectedDZone`、`IsoHutch.isDoorClosed`）沒有任何欄位寫入，只新建區域清單並呼叫清單與 `String.equals`，略過它不改任何狀態或亂數。

**手術**：`AnimalData.checkEggs` 內 4 個 `getRegionHutch()`（offset 254、261、281、295）1:1 改道 `zombie/mdc/HutchEggRegion.regionHutch`：動物已在雞舍內（`parent.hutch != null`）時直接回傳 `parent.hutch`，否則照原版搜尋。281、295 只在 277 確認 `parent.hutch == null` 之後才到，照原版。掛在 W33／W42／W60 已有的 `AnimalData` ClassPatch，`expectedHits = 4`。

行為差異只有一種：原版搜尋本身丟例外（畜牧區的雞舍清單含 null，`testHutch.type` NPE）時，雞舍內的動物不再丟；原版這時每個 tick 都會丟例外打斷 `IsoHutch.update`。`IsoHutch.update` 有 `isOwner()`（`!GameClient.client`）守衛，client 不跑這段，也沒有 desync。

console（開機第一次呼叫印一行，之後每 5 分鐘一行）：

```text
[MinidoracatJavaPatch][HutchEggRegion] mode=<0|1|2> calls=<n> skips=<n> samples=<n> sampleUs=<x.x> estSavedMs=<n> sampleErrors=<n> logErrors=<n>
```

`calls` 是改道點被呼叫的累計次數，`skips` 是其中動物在雞舍內、略過搜尋的次數（observe 時是可略過的次數），`sampleUs` 是每 256 次略過抽量一次原版 `getRegionHutch()` 的平均耗時（只計時、結果丟掉），`estSavedMs` ＝ `skips` × `sampleUs`（累計毫秒；observe 時是可省下的量）。兩行 `estSavedMs` 的差 ÷ 300 秒就是每秒省下的主執行緒毫秒數。第一行在 `mode=` 前多一段「首次生效」說明。

**kill switch**：`-Dmdc.hutchEggRegion`：`1|on`（預設）、`2|observe`（照原版搜尋，只計數並抽樣計時）、`0|off`（純委派、不計數）；其他值當 on；需重啟。

**部署**：manifest 新增 `zombie/mdc/HutchEggRegion.class`，`AnimalData.class` 與 `PatchInfo.class` 換新。上線後確認橫幅指紋與 `[mdc-javagate] OK: <manifest 行數>`，並看到 `[HutchEggRegion]` 首次生效行。

**不處理**：
- 雞舍外的動物（`callToHutch`、`checkEggs` 走 offset 281／295）仍照原版搜尋：結果真的會用到。要加速得替畜牧區查詢建索引（第三輪研究的方案 B），等本刀上線後的 dump 仍看得到 `getZone` 再評估。
- 產蛋箱滿了沒人撿時母雞的蛋時間一直卡在「已到期」、不再產蛋：原版行為，本刀不改。

**守門與驗證**：
- SmokeCheck：存在理由——`checkEggs` 恰 4 個 `getRegionHutch`；第 1 個之後是 `IFNULL`、第 2 個之後是 `isDoorClosed` 的 `IFNE`、再來 `aload_0; getfield parent; getfield IsoAnimal.hutch; IFNONNULL`，三個跳轉目標相同，且目標是 `aload_0; getfield parent; iconst_0; invokevirtual IsoAnimal.addEgg(Z)Z`；第 3、4 個在 `IFNONNULL` 之後。搜尋一路六個方法沒有 `PUTFIELD`／`PUTSTATIC`／`INVOKEINTERFACE`／`INVOKEDYNAMIC`，呼叫只限清單方法、`String.equals` 與彼此。任一條轉紅＝TIS 改了流程或搜尋，先重估再談。手術後 `checkEggs` 除了 4 個改道，方法文字（含 frames）與原版相同；helper 只讀 `AnimalData.parent` 與 `IsoAnimal.hutch`、沒有 `PUTFIELD`、會委派原版 `getRegionHutch`。
- `HutchEggRegionTest`（`build.ps1` [9zn/10]，on、observe、off 各一個 JVM，測試自驗 argv 與實際模式相符）：同一個 JVM 各用一個隔離 class loader 載入 dist 內手術後的 `AnimalData`（連同 dist 內的 helper）、jar 內的原版，以及 8 個把 `getRegionHutch()` 改道到測試內 mutant 的原版；三方都只把讀交配季的 `SandboxOptions`（測試 JVM 建不起）換成同形替身。動物、行為、雞舍是只覆寫出口（`addEgg`、`callToHutch`、`addMetaEgg`、`haveRoomForNewEggs`、`isWild` 等）的子類，畜牧區是真的 `DesignationZoneAnimal`（兩塊相連、一塊不相連），原版的相連搜尋與雞舍型別比對照原碼跑。23040 種情境（動物在不在雞舍內、雞舍放在哪一塊與型別、門開關、有沒有空位、meta、`addEgg`／`addMetaEgg` 結果、蛋時間、今天蛋數、野生、`adef.hutches`）逐筆比對 `eggsToday`、`eggTime`、產卵欄位、出口呼叫順序與例外。on：只有「雞舍內、原版搜尋自己丟例外」那 160 種不同（原版丟 NPE、on 不丟），每一種都和照 on 語意自己寫的 mutant 相同；雞舍內情境的搜尋次數 3360 → 22（只剩抽樣）；calls／skips 與改道點命中數相符，抽樣數照每 256 次一次；同一個丟例外情境連跑 256 次，抽樣搜尋丟的例外只計 `sampleErrors`、不外拋；心跳行格式相符。observe、off：23040 種逐筆相同、搜尋次數相同；observe 計數相符，off 不計數。mutant：一律回 null、一律回 `parent.hutch`、只在雞舍外短路、雞舍外不比型別都被抓到；雞舍內回 null、雞舍內回別的雞舍與原版相同（等價的證明）。

**退場**：TIS 讓雞舍內的動物不再走這段搜尋，或改了 `checkEggs` 的分支（SmokeCheck 存在理由轉紅）時重估。

<a id="2ch"></a>
## 2ch. IsoObject 每幀更新閘（W73，server，預設 observe）

**症狀**（2026-10-25 晚峰，45–48 人，FPS 9.2–9.6、主執行緒 CPU 94%）：60 份 thread dump 中 `IsoCell.ProcessIsoObject` 在堆疊上 7 次，其中 5 次以它本身為最上層（約 8% 主執行緒，約 9 ms／幀）。最上層是它本身＝停在不含 safepoint poll 的便宜 `update()` 本體或迴圈本身，跟玩家建造物的空操作 update 相符；但清單大小與組成沒有任何現成紀錄，所以本刀第一次部署只量。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `IsoCell.updateInternal` 每幀呼叫 `ProcessIsoObject`，沒有 server 守衛；它對 `processIsoObject` 每件呼叫 `IsoObject.update()`（offset 82，全方法唯一），有東西要移除的幀先 `ArrayList.removeAll(processIsoObjectRemove)`（offset 20）。
- 進清單的是 `IsoThumpable`（玩家建造物、搬過的家具，`addToWorld` 無條件登記）、爐子、洗衣機／烘衣機、壁爐、烤肉架、堆肥箱、陷阱、飼料槽、發電機、充電器、屠宰鉤；冰箱只有客戶端登記。物件只要還在已載入的 chunk 上就每幀 update，chunk 卸載經 `IsoObject.removeFromWorld` 正常移除（沒有漏）。
- 伺服器上 `IsoThumpable.update()` 的路徑：offset 1 `getObjectIndex()`（`square.objects.indexOf`，-1 就 return）→ offset 12 `GameServer.server` ifne 298 → offset 299–305 `getLifeLeft`／`ldc -1.0f`／`fcmpl`／`ifle 420`，420 是 `return`。`lifeLeft` 初值 -1，只有有燃料的燈才 > -1；所以一般建造物每幀只做一次線性 `indexOf` 與一次 getter，沒有任何寫入。全 jar 沒有 `IsoThumpable` 子類別。

**手術**（掛在 W40／W45／W47 的 `IsoCell` ClassPatch）：`ProcessIsoObject` 的 `IsoObject.update()` 與 `ArrayList.removeAll` 1:1 改道 `zombie/mdc/IsoObjectUpdateGate.update`／`removeAll`，頭部 `beginPass`、唯一 RETURN（offset 108）前 `endPass`（命中 4）；`addToProcessIsoObject`／`addToProcessIsoObjectRemove` 頭部 `touchAdd`／`touchRemove`（各命中 1）。清單內容、順序與其他物件的更新順序都不動。
- **observe（預設）**：照原版逐件 update。一般幀每件只多一次旗標判斷（本機 6 萬件量三次，每件多 0.55–0.69 ns；off 與原版差 ±0.4 ns 以內；8 萬件約每幀 0.05 ms），每幀兩次 `nanoTime`；每 5 分鐘挑一幀逐件計時（每件兩次 `nanoTime`＋一次 HashMap 查詢），同一幀結束時走一遍清單普查，寫一行心跳。
- **on**：`GameServer.server`、精確類別 `IsoThumpable`、每幀即時讀的 `lifeLeft` 不是 `> -1`（與原版 `fcmpl; ifle` 相同，NaN 也跳過）時不呼叫 update。燈被點起來（`setLifeLeft`、`loadChange`）下一幀就恢復原版路徑，不需追蹤寫入點。每 4096 次跳過抽一次照原版跑，前後比對 `IsoThumpable` 宣告的全部欄位，不一致就本次啟動永久回原版並印一行座標。
- **off**：純委派，不計數、不出心跳。

console（第一幀一行首次生效，之後每 5 分鐘一行；frames／pass／removeAll／timed 是本區間值，skips／audits／fallback／offThread 是累計值）：

```text
[MinidoracatJavaPatch][IsoObjectGate] 首次生效 mode=observe raw=null server=true（…）
[MinidoracatJavaPatch][IsoObjectGate] beat mode=observe frames=<n> passAvgMs=<ms> passMaxMs=<ms> size=<清單長度> setSize=<processIsoObjectSet 大小> nulls=<n> removeAll=calls:<n>,removed:<n>,avgUs:<µs>,maxUs:<µs> thump=<n>(skip=<可跳過>,lit=<燈>,orphan=<不在格子 objects 裡>) noSquare=<n> noChunk=<已卸載卻還在清單> classes=<類別:數量,…> timedMs=<逐件計時幀總計> skipMs=<可跳過件> skipNetMs=<扣掉 nanoTime 成本> skipN=<n> tsNs=<一次 nanoTime ns> timed=IsoThumpable(skip):<n>/<µs>,<類別>:<n>/<µs>,… skips=<n> audits=<n> fallback=<n> offThreadAdds=<n> offThreadRemoves=<n> anomalies=<n>
```

**判讀與開 on 的條件**：`skipNetMs`（逐件計時那一幀裡可跳過的 thumpable 實際花的毫秒）連續幾次晚峰心跳都 ≥ 2 ms（約 2% 主執行緒）才開 on；開 on 後 `passAvgMs` 應降低約 `skipNetMs` × 0.8，降幅不到一半就撤回 observe。`noChunk` 非零＝有物件在 chunk 卸載後還留在清單（漏），`offThreadAdds`／`offThreadRemoves` 非零＝有非主執行緒寫清單（已知可能來源：屠宰鉤建構子在 LoadChunk 執行緒、WorldStreamer Convert／SoftReset job），兩者都另案處理。

**kill switch**：`-Dmdc.isoObjectGate=0|off`（原版）、`1|on`（跳過）、`2|observe`（預設）；未知值當 observe，需重啟。

**部署**：manifest 新增 `zombie/mdc/IsoObjectUpdateGate.class`，`IsoCell.class` 換新。上線後確認首次生效行 `mode=observe`，5 分鐘後第一行 beat。

**不處理**：
- 洗衣機／烘衣機閒置時每幀查電力、堆肥箱幾乎每幀掃容器兩遍：有寫入，不是空操作，不能套同一種跳過；看心跳 `timed` 再另案。
- 「只迭代活躍子集」：已做成第二刀（見下方「第二刀：活躍子清單」），預設 observe。
- `removeAll` 改寫：保序是原版與 MinidoracatFixesFor42 `MDFX_ChargerIdleGuard` 的前提；identity 掃描在 ZGC 下實測沒有比較快。

**守門與驗證**：
- SmokeCheck：存在理由——`ProcessIsoObject` 恰一個 `IsoObject.update()`、一個 `ArrayList.removeAll`（參數是 `processIsoObjectRemove`）、一個 null 檢查、單一 RETURN；`IsoThumpable.update` 伺服器路徑如上（逐條比對）且整個方法以 SHA-256 釘住；`getLifeLeft` 是單純 getter；`getObjectIndex`（SHA 釘）→ `IsoGridSquare.getObjects` getter → `PZArrayList.indexOf`／`objectsEqual` 沒有寫入、沒有 throw；全 jar 沒有 `IsoThumpable` 子類別，`IsoThumpable` 與 jar 內祖先沒有覆寫 `equals`（任一條紅＝重評跳過條件，不要直接改釘）。手術後 `ProcessIsoObject` 兩處改道、head、tail、真指令恰 +4；兩個 add 方法頭部各 +2；W40 的「IsoCell 其餘方法逐指令不變」把這三個方法列入例外。helper 的 `skippable` 讀 `GameServer.server`、以 `getClass` 比 `IsoThumpable.class`、用 `fcmpl`（不是 `fcmpg`）。
- `IsoObjectUpdateGateTest`（`build.ps1` [9zo/10]，observe、on、0、未知值四個 JVM，各自驗 argv 與實際模式相符）：原版 jar 的真 `IsoThumpable.update` 與閘門在伺服器／客戶端 × `lifeLeft`（-1、-2、-1 的下一個 float、-Inf、NaN、-0.5、-0、0、5、+Inf）× 格子（無、不在 objects、在 objects）共 60 格逐欄位（含祖先）相同，跳過次數只在 on 且等於預期；子類別一律照原版；原版負對照（燈的 update 會寫欄位，差分抓得到錯誤跳過）；五個 mutant（`>=`、`<= -1`、拿掉 server 檢查、改 instanceof、拿掉 lifeLeft 判斷）全被抓到；dist 內手術後的真 `ProcessIsoObject`：null 略過、其他物件照常、燈照原版、removeAll 計數、心跳每個欄位、心跳後區間歸零、非主執行緒 add／remove 各記一次（off 全部不記）；on 另驗 8192 次可跳過抽 2 次照原版跑、比對不一致即永久停用且之後全照原版。

**退場**：官方讓 `IsoThumpable` 不再每幀登記，或 SmokeCheck 存在理由轉紅時重估；observe 資料顯示可跳過部分 < 2 ms／幀就整刀撤回。

### 2026-11-10 42.22.2 對版

`IsoCell.ProcessIsoObject`／`addToProcessIsoObject`／`addToProcessIsoObjectRemove` 與 `IsoThumpable.update`（SHA 不變）逐指令未變，原樣保留。`IsoObject.getObjectIndex` 有變：`PZArrayList` 刪除，改成 `getObjects()Ljava/util/List;` 加 `List.indexOf`。重估：`IsoGridSquare.objects` 是 final 的 `List`、全 class 只在建構子 `new ArrayList(2)` 寫一次，`ArrayList.indexOf` 只呼叫參數的 `equals`、沒有寫入；IsoThumpable 繼承鏈沒有覆寫 `equals`（原有普查）——跳過條件的「無副作用」前提仍成立。SmokeCheck 換釘 `getObjectIndex` 的 SHA（42.21 `f82a5485…` → 42.22.2 `5add6b9b…`），PZArrayList 的 indexOf／objectsEqual 無寫入檢查改成上面三項。`IsoObjectUpdateGateTest` 四組態通過；測試格子的物件清單由 `PZArrayList` 改成 `ArrayList`。

### 第二刀：活躍子清單（2026-11-27，預設 observe）

**目的**：第一刀 on 之後迴圈仍要逐件讀可跳過 thumpable 的 header（`getClass`、`lifeLeft`）；第二刀讓迴圈平常只走「不可跳過的物件」組成的子清單，可跳過的建造物整輪不碰。

**開關**：`-Dmdc.isoObjectActiveList=0|off`（不動作）、`1|on`（平常只走子清單）、`2|observe`（預設：每輪照原版整串走，同時建子清單並比對）；未知值當 observe，需重啟。只在 `-Dmdc.isoObjectGate=on` 時動作，第一刀不是 on 時心跳顯示 `activeList=inactive`。

**手術**（沿用 `IsoCell` ClassPatch，新增 `IsoThumpable` ClassPatch）：`ProcessIsoObject` 的兩個 `ArrayList.size()`（offset 51、90）與 `ArrayList.get(int)`（offset 67）同形改道 `IsoObjectUpdateGate.size`／`get`（命中 4→7）；`addToProcessIsoObject` 的 `ArrayList.add`（offset 34）改道 `IsoObjectUpdateGate.add`（命中 1→2）；`IsoThumpable.setLifeLeft` 在寫入後尾部呼叫 `afterLifeLeft(IsoThumpable)`（命中 1）。共多 1 個 patched class、5 個命中點，沒有新 helper class。

**子清單規則**：
- 內容＝真正清單裡不可跳過的元素，同順序、重複照留；「可跳過」用第一刀同一個 `skippable`。
- 完整輪：照原版整串走（第一刀逐件判斷），依序記下每件交給 update 的物件；輪末用它換掉子清單，再補登記這一輪中途加到清單尾端的物件（`size` 記下的長度之後那段）。
- 子清單輪：`size` 回子清單長度、`get` 回子清單元素，原版迴圈的 null 略過與「清單變短時 `n--`、`size--`」照常運作。輪中 `add` 把不可跳過的新物件附加到子清單尾端（原版也附加在清單尾端，兩邊當輪都不 update）；`removeAll` 從子清單拿掉同一批物件（同為 `contains` 語意）。
- 點燈：`setLifeLeft` 寫入後 `lifeLeft > -1` 就把物件放進 `ConcurrentLinkedQueue`（任何執行緒都可以），下一輪開頭由主執行緒排空，還在清單裡、不在子清單、不可跳過的才附加到子清單尾端。燈燒完（`lifeLeft` 回 -1）先留在子清單，第一刀逐件判斷照常跳過，下一個完整輪拿掉。
- 何時走完整輪：第一輪、每 600 輪一次（60 FPS 約 10 秒）、計時幀、清單換了一個、清單長度和掛點維護的預期長度不符（有人繞過掛點改清單，計 `resyncs`）、上一輪後有非主執行緒經 `add` 寫清單、上一個完整輪中途長度不符、上一輪被某件 `update()` 往外拋的例外打斷而沒走到輪尾（計 `aborted`；完整輪中途加入的物件沒補進子清單，所以重建、不比對）。其餘輪在 on 時走子清單；observe 每輪都是完整輪。
- 比對：每個完整輪（observe 是每輪）把這一輪實際交給 update 的物件與上一輪的子清單比對。「缺」＝這輪有 update、子清單沒有、也不是這輪才點的燈；「多」＝子清單有、這輪沒 update、也不可跳過、也不是這輪才點的燈（先熄、輪到時被跳過、同一輪後面的物件再點亮，原版這輪也沒 update 它）。不一致就計 `mismatches` 並印一行 `activeList MISMATCH missing=<n>(<類別>) extra=<n>(<類別>)`（只印前 20 次，之後只計數，心跳看得到總數）；on 時本次啟動永久回到每輪完整輪（第一刀照常），並放掉子清單持有的物件參照。helper 內有反射的排空與重建若拋例外，計 `anomalies` 並同樣永久停用。第一刀永久停用時第二刀跟著不動作，子清單持有的物件參照在下一輪輪首放掉（停用可能發生在子清單輪中途，當下不換清單）。

**和原版的兩項已知差別**（只在 on 的子清單輪）：
1. 兩輪之間被點亮、不在清單尾端的燈附加在子清單尾端：到下一個完整輪前，它在一輪裡的 update 順序比原版晚（同一批物件，只差順序），完整輪後回到原位。
2. 在迴圈中途被排在它前面的物件點亮的燈：原版同一輪就輪到它，子清單輪要下一輪才 update（晚一幀），之後同第 1 項。

燈的 update 只做燃料遞減與光源開關，順序晚幾件或晚一幀不影響結果；兩項差別的確切形狀都有測試釘住。

**比對的範圍與已知限制**：
- 完整輪比對的是「成員」：有沒有漏、有沒有多，不比順序，也不比同一物件出現幾次。
- 子清單輪中途有人不經掛點直接改真正清單（例如 Lua 經 `getProcessIsoObjects()` 換序、替換、刪除）時，那一輪照舊子清單跑；長度有變的，下一輪開頭就走完整輪重建；長度沒變的（換序、等量替換）要到下一次完整輪（最多 600 輪）才修正。原版 Java 沒有直接改這份清單的路徑：寫入只有 `addToProcessIsoObject` 的 `add` 與 `ProcessIsoObject` 開頭的 `removeAll`，`getProcessIsoObjects()` 在原版 Java 沒有呼叫者；目前知道會讀它的 Lua 只有讀取、不改。

**`loadChange` 不掛**：`IsoThumpable.loadChange` 對 `lifeLeft` 的寫入在伺服器走不到。42.22.2 jar 全掃描：以 `IsoObject` 為 owner 呼叫 `loadChange` 的只有 `ObjectChangePacket.parseObjectChange` 兩處，以 `IsoThumpable` 為 owner 的沒有；`parseObjectChange` 的呼叫者只有 `ObjectChangePacket.parse` 與 `SinglePlayerClient.receiveObjectChange`；`ObjectChangePacket` 的 `@PacketSetting` `handlingType=2`，伺服器只在 `handlingType & 1` 不為 0 時解析。SmokeCheck 釘住這條鏈，任一環改變就轉紅。萬一漏了，完整輪的比對會以「缺」抓到。

**`setLifeLeft` 用尾部呼叫**：設計原寫頭部呼叫 `onLifeLeft(IsoThumpable, float)`，但 Patcher 的頭部呼叫不能傳 float 參數；改成寫入之後的尾部呼叫 `afterLifeLeft(IsoThumpable)` 讀欄位，結果相同。

**心跳**：首次生效行加 `activeList=<模式> alRaw=<原始值>`；beat 行末尾加 `activeList=<off|disabled|inactive|on|observe> active=<子清單長度> fullPasses=<n> subPasses=<n> mismatches=<n> resyncs=<n> aborted=<被例外打斷的輪數> lifeQueued=<n> lifeAdded=<n>`（累計值）。

**判讀與開 on 的條件**：observe 跑過幾次晚峰、`mismatches` 一直是 0 才切 on；切 on 後 `subPasses` 應遠多於 `fullPasses`，`passAvgMs` 應再降；出現 `MISMATCH` 或 `activeList=disabled` 就撤回 observe，帶 log 另查是哪個寫入點沒掛到。

**守門與驗證**：
- SmokeCheck 原版前提：`ProcessIsoObject` 恰 2 個 `ArrayList.size()`、1 個 `ArrayList.get(int)`，前一條都是 `getfield processIsoObject`（`get` 前多一個 `iload`）；`addToProcessIsoObject` 恰 1 個 `ArrayList.add`，接收者是 `processIsoObject`；全 jar 讀 `processIsoObject` 的只有 `ProcessIsoObject`×4、`addToProcessIsoObject`×1、`getProcessIsoObjects`×1，寫入只有建構子一次；`processIsoObjectSet` 只在 `IsoCell` 內讀、只在建構子寫；`lifeLeft` 的寫入只有 4 個建構子（都寫 -1）、`setLifeLeft`（4 條指令的 setter）與 `loadChange`；`loadChange` 伺服器走不到的那條鏈（見上）。手術後 `ProcessIsoObject` 多 3 個改道、不再有原版 `size`／`get`、真指令仍 +4；`addToProcessIsoObject` 的 `add` 改道、仍 +3；`setLifeLeft` 尾部呼叫正確、+2，`IsoThumpable` 其餘方法逐指令不變。helper 的 `add` 第一件事是原版 `ArrayList.add`，`get` 只呼叫 `ArrayList.get`。
- `IsoObjectUpdateGateTest`（`build.ps1` [9zo/10] 另加三個 JVM：`isoObjectGate=on` × `isoObjectActiveList` 0／observe／on，各自驗模式）：dist 內手術後的真 `IsoCell` 與照 javap 寫的原版迴圈模擬跑同一份 1300 輪腳本（加入一般物件／牆／亮著的燈、移除、別的執行緒點亮清單尾端的牆、燈燒完、非主執行緒 `add`、繞過掛點直接改清單含加 null、迴圈中途加入與移除），每輪比對「有作用的 update 序列」（一般物件每次 update、燈經格子 `objects.indexOf` 記錄）與 `getProcessIsoObjects()` 的內容順序，三種模式都要逐輪相同；on 另驗子清單輪多於 1000 輪、出現間隔恰 600 輪的完整輪、非主執行緒 `add` 與繞過掛點的那一輪走完整輪、`resyncs`=2、點燈有加進子清單；observe 驗每輪都是完整輪；off 驗不建子清單、不計數、點燈不入列。on／observe 再驗兩項已知差別的確切形狀（on：第 1 項到完整輪前排在尾端、之後回原位；第 2 項當輪少它、之後排在尾端、完整輪後回原位且比對不誤判；observe：都與原版相同）、心跳欄位，以及子清單故意漏一件（on：子清單輪看得到差異當負對照，完整輪抓到後永久停用、之後與原版相同；observe：下一輪計數、不停用）與多一件（observe 計數）。原有四個 JVM 另驗第二刀預設 observe：第一刀 on 時每輪完整輪、沒有子清單輪、點燈入列；第一刀不是 on 時完全不動作。
- 同一測試（on）另驗被例外打斷的輪：完整輪中途先經 `add` 加入一個不可跳過的物件、再由某件 `update()` 丟例外打斷，下一輪走完整輪重建，該物件從那一輪起每輪都 update、到下一個定期完整輪都與原版相同、`mismatches` 仍是 0、沒有停用；子清單輪被例外打斷時下一輪同樣走完整輪、序列與原版相同；兩次都計 `aborted`。
- 同一測試（on、observe）另驗先熄、完整輪輪到時被跳過、同一輪後面的物件再點亮的燈：比對不算多出來、之後在子清單尾端（on 到下一個完整輪後回原位），且 on 停用後子清單已放空。

**部署**：`IsoThumpable.class` 新增進 manifest，`IsoCell.class`、`IsoObjectUpdateGate.class` 換新；本刀多 1 個 patched class、5 個命中點（`ProcessIsoObject` +3、`addToProcessIsoObject` +1、`setLifeLeft` +1）、0 個 helper class。上線後首次生效行應為 `activeList=observe`。

<a id="2ci"></a>
## 2ci. 尋路執行緒觀測（W74，server，預設 on，純觀測）

**現象**（2026-10-25 正式服，45–48 人）：`PathfindNativeThread` 99–100% CPU（開服 44 分鐘平均 93%），60 份 thread dump 全部停在 `PathfindNative.findPath ← PathfindNativeThread.findPath ← updateThread`。它是獨立執行緒，主執行緒不會等它（只經 `ConcurrentLinkedQueue` 送請求、收結果），所以不拉低 FPS；滿載的代價是尋路排隊，殭屍與動物在等結果時原地不動。

**原版結構**（javap 對 42.21.0 jar；native 以 objdump 對 42.21.0 `libPZPathFind64.so`）：
- `PathfindNativeThread.runInner` 每輪由 `Sync` 控在 50 ms（`endFrame` 的 `50000000L`）；`updateThread` 依序取空 chunk（每輪最多 10 個 `ChunkUpdateTask`）、格子、載具、請求四個任務佇列（8 個 `ConcurrentLinkedQueue.poll`，offset 7／54／68／96／110／140／154／182），呼叫 `PathfindNative.update()`（offset 192），再以 `requestsPerUpdate = 2`（offset 195 `iconst_2`）最多處理 2 個未取消的請求。吞吐上限是每秒 40 個請求；CPU 吃滿時每個請求平均至少 25 ms。
- 請求依 `PathRequestTask.init` 分三個佇列：玩家、有目標的殭屍、其他（所有動物與沒目標的殭屍），`RequestQueue.removeFirst` 嚴格依此優先。
- native 端 `updateChunk`／`removeChunk`／`updateSquare`／`addVehicle`／`removeVehicle`／`teleportVehicle` 六個 JNI 都會設起一個全域旗標；`findPath` 一進門看到旗標就釋放全部可見圖、`createVisibilityGraphs`（含 `createVehicleClusters`）、遞增 `HLAStar::ModificationCount`（每個 chunk level 的高階區域在之後的搜尋中重算）。所以每輪只要有任何世界變動任務，下一次 native `findPath` 就要付一次全域重建。重建佔每次尋路多少，在這刀之前量不到。

**手術**（全部同形 1:1 改道到 `zombie/pathfind/nativeCode/MdcPathfindProbe`，receiver 前置；helper 放在目標 package，才讀得到 package-private 的請求欄位與任務類別）：
- `PathfindNativeThread.updateThread()V`：8 個 `INVOKEVIRTUAL ConcurrentLinkedQueue.poll` → `poll(ConcurrentLinkedQueue)`，依取出的任務類別計 chunk（更新與移除）、格子、載具；`INVOKESTATIC PathfindNative.update()V` → `update()`，先結算這一輪再呼叫原版。`expectedHits` 9。W81 起這 9 個點改道到 `MdcPathfindGate`，再由它呼叫這兩個入口（[2cp](#2cp)）。
- `PathfindNativeThread.findPath(PathFindRequest)V`：offset 20 的 `INVOKEVIRTUAL PathfindNative.findPath(PathFindRequest,ByteBuffer,Z)I` → `findPath(PathfindNative,…)`，計時、記成敗（native 回傳不是 1 算失敗）、請求者、排隊時間。`expectedHits` 1。
- `PathRequestTask.execute()V`：offset 11 的 `INVOKEVIRTUAL PathfindNativeThread.addRequest(PathFindRequest,I)V` → `addRequest(PathfindNativeThread,…)`，記入隊時刻。`expectedHits` 1。
- 入隊與輪次的簿記在原版呼叫之前，`findPath` 的計時包住原版呼叫、記帳在之後；原版呼叫只有一次、參數原樣、回傳值原樣、例外原樣上拋（不計入 `calls`，另計 `thrown`）；簿記自己的 RuntimeException 只計 `anomalies`。所有簿記都在尋路執行緒上（單寫者），log 也在同一執行緒用 `DebugLog.log` 寫，與 ChunkSaveIsolation、ChunkWriteGuard 等非主執行緒 helper 相同。
- 重建分組：native 旗標在世界變動任務後成立、下一次 native `findPath` 後清除。探針以「上次 native `findPath` 之後有沒有執行過世界變動任務」把每次呼叫分成 `rb`（付重建）與 `nr`（不付）。兩個偏差方向相反：native 對 `loadId` 過期的 chunk 不設旗標，所以 `rb` 次數是上界；高階區域在之後第一次被搜尋碰到時才重算，有一部分會落在 `nr` 呼叫裡，所以 `rb − nr` 的差是重建成本的下界。
- 探針成本（本機 `build.ps1` [9zp/10] 量測，native 換成立即回傳的替身）：每個請求（一次 `addRequest`＋一次 `findPath`）多 71 ns；每輪另有一次 `nanoTime` 與幾個計數。相對每個請求至少 25 ms，約百萬分之 3。
- 慢搜尋取樣（2026-12-09 加）：每分鐘的彙總看不出慢的是哪個請求者、從哪裡到哪裡。`findPath` 記帳時，非重建（`nr`）的呼叫若比表內最快的一筆慢（或表還沒滿），就寫進固定陣列：成功、失敗各一張表，各留 `-Dmdc.pathfindSlowTop` 名（未設 3）。每筆記耗時、native 回傳值、請求者類別（動物另記類型與動物 ID，格式同 `AnimalAwayProbe` 的 `<類型>#<ID>`）、請求的起點與終點 x,y,z、請求的目標數（1＋`targetXyz` 筆數）、這次是第幾個目標（`findShortestPathOfMultiple` 的第 2 個以後 ≥ 2）、重建後第幾個呼叫。只在尋路執行緒寫、不配置物件。本機 A/B（只差 `pathfindSlowTop`，各跑 3 次）：每個請求的探針成本取樣開 75–76 ns、關 75 ns，差不到 1 ns；每次都進表的最壞情況多 7 ns；beat 組行連 3 筆 `slow` 行多約 2 µs（每分鐘一次）。

console（開服第一輪一行，之後每 60 秒一行，數字都是這 60 秒內的值，`total` 除外）：

```text
[MinidoracatJavaPatch][PathfindProbe] 首次生效（純觀測，每 60 秒一行；-Dmdc.pathfindProbe=0|off 停用；慢搜尋取樣成功、失敗各前 3 名，-Dmdc.pathfindSlowTop=0|off 停用）
[MinidoracatJavaPatch][PathfindProbe] beat sec=<視窗秒數> rounds=<輪數> roundMsAvg=<每輪平均 ms> roundMsMax=<最長一輪 ms> worldRounds=<有世界變動的輪數> chunk=<n> square=<n> vehicle=<n> enq=<玩家>/<有目標殭屍>/<其他> calls=<native findPath 次數> extra=<多目標的第 2 個以後> fail=<n> thrown=<n> busyPct=<native 耗時佔視窗 %> usAvg=<µs> usP95=<µs> usMax=<µs> rb=<n>/<平均 µs>/<p95 µs> nr=<n>/<平均 µs>/<p95 µs> rebuildPct=<%|n/a> waitMs=<平均>/<p95>/<最大> player=<n>/<失敗>/<平均 µs>/<平均等待 ms>/<p95 等待 ms> aggroZombie=… zombie=… animal=… other=… otherTasks=<n> waitDropped=<n> anomalies=<n> total=<累計 calls>
[MinidoracatJavaPatch][PathfindProbe] slow kind=<ok|fail> rank=<名次> ms=<耗時> result=<native 回傳值> mover=<player|aggroZombie|zombie|animal:<類型>#<動物 ID>|other> from=<x>,<y>,<z> to=<x>,<y>,<z> targets=<目標數> target=<第幾個目標> pos=<重建後第幾個呼叫>
```

欄位說明：`roundMs` 是相鄰兩次 `update()` 的間隔（含執行緒閒置等通知的時間）。`enq` 是請求進優先佇列的次數，與各請求者的 `n` 相減就是被取消或還在排的。`waitMs` 從請求進優先佇列算到它第一次 native `findPath` 開始，不含主執行緒送出到尋路執行緒下一輪撿起的那一段（最多一輪，看 `roundMsAvg`）。p95 是每倍頻 4 桶的直方圖上界（誤差 ≤ 25%，不超過最大值）。`rebuildPct = rb 次數 ×（rb 平均 − nr 平均）÷ 總耗時`。請求者依 mover 類別分：`animal`（`IsoAnimal`）、`player`（其他 `IsoPlayer`）、`aggroZombie`（`IsoZombie` 且 `target` 非 null）、`zombie`、`other`。

`slow` 行緊接在同一分鐘的 `beat` 行後面，每筆一行，成功在前，各依耗時由大到小（沒有樣本就沒有這幾行）；只取 `nr` 呼叫，`rb` 的耗時大多是重建，不代表這次搜尋本身。`to` 是這次 native 搜尋實際用的終點：多目標請求的第 2 個以後是當時換上的那個目標。`pos` 和 `nrPos` 同一個計數（開服到第一次重建前是 0），用來分辨重建後第一批搜尋替整片區域補做延後初始化的情形。座標是 `PathFindRequest` 的 float 原值，取兩位小數。

**判讀**（上線後看晚峰幾行）：
- `busyPct` 接近 100 且 `roundMsAvg` 遠大於 50：成本瓶頸。看 `rebuildPct`：≥ 30% 值得做世界變動批次化閘門（把重建從每輪一次攤到每 T 毫秒一次；k 輪攤一次時每個請求成本約剩 `1 − rebuildPct × (1 − 1/k)`，30%、k=5 約 1.3 倍吞吐，50% 約 1.7 倍）；< 15% 不值得（全部拿掉也只有約 1.18 倍），改看 `usP95`／`fail` 高的請求者（例如失敗請求很貴時考慮負快取）。
- `roundMsAvg` 約 50、`calls` 約等於 `rounds × 2` 且 `waitMs` 很長：每輪 2 個的上限才是瓶頸，考慮把 `requestsPerUpdate` 調大（同長度常數手術）。
- `animal` 的等待 p95 遠大於其他：嚴格優先序讓動物排最後，屬原版取捨。
- `anomalies`、`otherTasks`、`waitDropped` 應為 0；`thrown` 非 0 代表 native 尋路丟例外（原版照樣處理）。

**kill switch**：`-Dmdc.pathfindProbe=0|off`，需重啟；關掉後四個入口都只委派，不讀時鐘、不計數、不寫 log。只關慢搜尋取樣用 `-Dmdc.pathfindSlowTop=0|off`（1–10 是每張表的名次數，其他值與無法解析落回 3），需重啟；關掉後不讀請求欄位、不寫取樣表、不印 `slow` 行，其餘欄位不變。

**部署**：manifest 新增 `zombie/pathfind/nativeCode/MdcPathfindProbe.class`、`MdcPathfindProbe$Hist.class` 與 `PathfindNativeThread.class`、`PathRequestTask.class`（+4 個 class，`PatchInfo.class` 換新）。上線後確認 console 有「首次生效」一行，之後每分鐘一行 `beat`。

**不處理**：本刀不改尋路行為。批次化閘門、`requestsPerUpdate`、負快取都等這刀的晚峰數據再決定；pfguard 對這條執行緒的成本另估約 0.1%（不在本刀範圍）。

**守門與驗證**：
- SmokeCheck：存在理由——`updateThread` 恰 8 個 `ConcurrentLinkedQueue.poll`、1 個 `PathfindNative.update` 緊接 `iconst_2; istore`（`requestsPerUpdate = 2`）、1 個 `RequestQueue.isEmpty`；`Sync.endFrame` 恰一個 `50000000L`；`findPath(PathFindRequest)` 恰 1 個 `PathfindNative.findPath`；`PathRequestTask.execute` 恰 1 個 `addRequest`。任一變了，beat 的輪次與重建分組要重新解讀。手術後三個方法除了被改道的呼叫，方法文字（含 frames）與原版相同，兩個 class 其餘方法不變；helper 的 `poll`／`update`／`addRequest` 各恰一次呼叫原版，`findPath` 的 on／off 兩條路各一次。
- `MdcPathfindProbeTest`（`build.ps1` [9zp/10]，on、off 與 on＋`pathfindSlowTop=off` 三個 JVM，自驗 argv 與實際開關相符）：走 dist 內手術後的真 `updateThread`、`findPath(PathFindRequest)`、`PathRequestTask.execute`（測試 JVM 沒有 native 庫，兩個 native 入口丟 `UnsatisfiedLinkError`，正好驗原版例外原樣上拋）：chunk、格子、載具任務照原順序各執行一次、`taskReturnQueue` 收到同一批任務、請求進原版同一個優先佇列（同一物件、原順序）；以覆寫 `findPath` 的替身驗回傳原版值、參數同一物件、原版恰一次、`RuntimeException` 與 `Error` 同一物件上拋；on 的請求者分類、多目標、失敗、`rb`／`nr` 分組與一行欄位正確；慢搜尋取樣的前 3 名、成功失敗分表、重建輪不算、多目標第 2 個目標的序號與終點、滿表後擠掉最快一筆、隨視窗歸零，每行都能用固定 regex 解析；off 與取樣 off 全部零筆（原版負對照）；最後量每個請求的探針成本（上限 20 µs；2026-10-25 實測 71 ns，2026-12-09 取樣開 75–76 ns、關 75 ns）與取樣最壞成本（上限 2 µs）。

**退場**：判讀完、決定（或不做）批次化閘門之後可以關掉或撤刀。

<a id="2cj"></a>
## 2cj. 非主執行緒的每幀更新清單移除排回主執行緒（W75，server，預設 on）

**症狀**（2026-10-25 正式服，W73 觀測）：50 分鐘內 20 次 `off-main-thread remove thread=ServerPlayersVehicles`，來源都是載車時把拖車裡的動物移出世界：`BaseVehicle.load → addAnimalInTrailer → IsoAnimal.removeFromWorld → … → IsoObject.removeFromWorld → IsoCell.addToProcessIsoObjectRemove`；`offThreadAdds` 為 0。原版在背景執行緒讀 `processIsoObjectSet`、可能寫 `processIsoObjectRemove`（兩個都是 `HashSet`），主執行緒同時在 `ProcessIsoObject` 頭部 `removeAll`／`clear`、在 `addToProcessIsoObject` 改同兩份集合。目前沒有觀察到 `ConcurrentModificationException`，但 HashSet 並行寫入可能讓移除遺失或內部結構損壞（同類問題見 W40／W41 的 `processItems`）。

**原版語意**（javap 對 42.21.0 jar `e1a69eb7`）：`addToProcessIsoObjectRemove` 是 `processIsoObjectSet.contains → processIsoObjectRemove.add`；`addToProcessIsoObject` 是 `processIsoObjectRemove.remove → processIsoObjectSet.add → processIsoObject.add`（加回會取消待移除）；`ProcessIsoObject` 頭部 `isEmpty → removeAll → removeAll → clear` 之後才進更新迴圈。全 jar 對 `addToProcessIsoObjectRemove` 只有 `IsoObject.removeFromWorld()` 一個呼叫點（offset 15）。

**手術**（比照 W41）：
- `IsoObject.removeFromWorld()` offset 15 唯一的 `invokevirtual IsoCell.addToProcessIsoObjectRemove` 1:1 改道 `zombie/mdc/IsoObjectRemoveDefer.addToProcessIsoObjectRemove(IsoCell, IsoObject)`（receiver 前置，命中 1；`IsoObject` 原本沒有 server ClassPatch）。非主執行緒（`GameServer.mainThread` 以外）不跑原版，把（cell, 物件）排進佇列；主執行緒或 `mainThread` 還沒設定時照原版。佇列超過 10 萬筆時照原版直接呼叫。
- `ProcessIsoObject` 頭部（W73 的頭部呼叫改經 `IsoObjectRemoveDefer.beginPass`）：先排空佇列，對每筆呼叫原版 `addToProcessIsoObjectRemove`，再呼叫 W73 的 `beginPass`。排空在原版 `isEmpty`／`removeAll` 之前，所以移除在同一輪生效，與原版背景呼叫後下一幀的結果相同。
- `addToProcessIsoObject` 頭部（W73 的 `touchAdd` 改經 `IsoObjectRemoveDefer.beforeAdd(cell, object)`，HeadCall 帶 slot 0、1）：先呼叫 W73 `touchAdd`，再把佇列裡同一 cell＋物件的待移除拿掉，對應原版那行 `processIsoObjectRemove.remove(object)`，「背景移除→主執行緒加回」結果與原版相同。W75-2（[2ck](#2ck)）起，任何直接執行的加入都會取消（主執行緒，或沒有改道、開關 off 時的背景執行緒），只有排空自己呼叫的加入不取消。
- 用頭部呼叫而不是改道 `addToProcessIsoObject` 的呼叫點：呼叫點遍布十幾個類別，Lua（例如 MinidoracatFixesFor42 的 `MDFX_ChargerIdleGuard`）也直接呼叫這個公開方法，頭部呼叫才能涵蓋全部。
- 與 W73 無關：`-Dmdc.isoObjectGate=0` 時 W73 的 `beginPass`／`touchAdd` 直接返回，W75 照樣排空與取消。

console（前 20 次延後與之後每 1000 次各一行附來源；第一幀一行首次生效；之後每 5 分鐘一行心跳，數值為累計）：

```text
[MinidoracatJavaPatch][IsoObjectRemoveDefer] deferred n=<n> thread=<執行緒> via=<呼叫來源>
[MinidoracatJavaPatch][IsoObjectRemoveDefer] 首次生效 on raw=<property>（…）
[MinidoracatJavaPatch][IsoObjectRemoveDefer] beat deferred=<n> drained=<n> cancelled=<n> pending=<n> maxPending=<n> overflow=<n> anomalies=<n> sources=[<次數>×<來源> | … | other×<n>]
```

**驗收**：上線後 W73 心跳的 `offThreadRemoves` 不再增加（背景呼叫不再進到 `IsoCell.addToProcessIsoObjectRemove`），W75 心跳 `deferred` 與 `drained`＋`cancelled`＋`pending` 相符、`overflow=0`、`anomalies=0`。

**kill switch**：`-Dmdc.isoObjectRemoveDefer=0|off` 純委派（原版在呼叫端執行緒直接跑），需重啟。

**部署**：manifest 新增 `zombie/mdc/IsoObjectRemoveDefer.class`、`IsoObjectRemoveDefer$Entry.class` 與 patched `zombie/iso/IsoObject.class`，`IsoCell.class`、`PatchInfo.class` 換新（151 → 154 個 class）。

**不處理**：
- 同一個 `IsoObject.removeFromWorld()` 緊接著（offset 20）在背景執行緒呼叫 `removeFromStaticUpdaterObjectList`：動物不在 static updater 清單裡時只讀 Set（`remove` 回 false），沒有觀測到寫入；另案。
- `addToProcessIsoObject` 的非主執行緒延後：觀測 0 次。

**守門與驗證**：
- SmokeCheck：存在理由——上面三個原版語意（呼叫順序逐一比對）與全 jar 唯一呼叫點；手術後 `IsoObject.removeFromWorld()` 除了被改道的呼叫，方法文字（含 frames）與原版相同，`IsoObject` 其餘方法不變；`ProcessIsoObject` 頭部改為 `IsoObjectRemoveDefer.beginPass`、`addToProcessIsoObject` 頭部 `beforeAdd(cell, object)` 真指令 +3；helper 的 `beginPass` 先 `drain` 再 W73 `beginPass`、`beforeAdd` 恰一次 W73 `touchAdd`、`drain` 恰一次呼叫原版。
- `IsoObjectRemoveDeferTest`（`build.ps1` [9zq/10]，on、off、on＋W73 off 三個 JVM，自驗 argv 與實際開關相符）：走 dist 內手術後的真 `ProcessIsoObject`／`addToProcessIsoObject`／`addToProcessIsoObjectRemove`，兩份 Set 換成記錄執行緒的 `HashSet` 子類。`mainThread` 為 null 與主執行緒呼叫照原版；背景呼叫 on 不碰任何集合、排隊，下一次 `ProcessIsoObject` 移除且當幀不 update，與原版循序執行結果相同；off（原版負對照）背景執行緒直接讀寫 Set；「背景移除→主執行緒加回」取消、物件照常 update；取消只比對同一 cell＋物件；心跳欄位。三個 mutant（不取消、排空放在 `removeAll` 之後、在背景執行緒排空）都至少一個情境與原版不同。

**退場**：官方讓背景載車不再呼叫 `removeFromWorld`，或 `IsoCell` 這兩份集合改成執行緒安全時撤刀。

### 2026-11-10 42.22.2 對版

`IsoObject.removeFromWorld` 逐指令未變，原樣保留；`IsoObjectRemoveDeferTest` 三組態通過。

---

<a id="2ck"></a>
## 2ck. 非主執行緒的每幀更新清單加入排回主執行緒（W75-2，server，預設 on）

**症狀**（2026-10-26 正式服，W73 觀測）：00:06 開服到 00:56 `offThreadAdds=81`，前 20 行來源全是同一條：`LoadChunk` 執行緒讀 chunk 檔時建構屠宰鉤，`IsoChunk.LoadFromDiskOrBuffer → IsoGridSquare.load → IsoObject.factoryFromFileInput → IsoObject$40.InstantiateObject → IsoButcherHook.<init>(IsoCell) → IsoCell.addToProcessIsoObject`。到 01:14 累計 110 次：不只開服後，玩家走動載入有屠宰鉤的 chunk 時也持續出現；前一場（22:16 開服）整場 0 次。原版在背景執行緒寫 `processIsoObjectRemove`、`processIsoObjectSet`（HashSet）與 `processIsoObject`（ArrayList），主執行緒同時在 `ProcessIsoObject` 走訪清單、`removeAll`、`clear`。

**原版**（javap 對 42.21.0 jar `e1a69eb7`）：`IsoButcherHook` 恰三個 `invokevirtual IsoCell.addToProcessIsoObject`——`<init>(IsoGridSquare)` offset 37、`<init>(IsoCell)` offset 22（`super(cell)` 之後、cell 為 null 時跳過）、`load` offset 18（只在 `GameClient.client` 分支，伺服器跑不到）。讀檔工廠 classID 40（`IsoObject$40`）呼叫 `<init>(IsoCell)`。

**手術**：
- `IsoButcherHook` 三個呼叫點 1:1 改道 `zombie/mdc/IsoObjectRemoveDefer.addToProcessIsoObject(IsoCell, IsoObject)`（receiver 前置；新 `IsoButcherHook` ClassPatch，三個方法各命中 1）。非主執行緒排進 W75 同一條 FIFO 佇列（op＝ADD），保留背景執行緒加入與移除的先後；主執行緒或 `mainThread` 還沒設定時照原版。佇列上限沿用 10 萬筆，超過照原版直接跑。
- 排空（`ProcessIsoObject` 頭部、原版 `removeAll` 之前）依 FIFO 對每筆呼叫原版：ADD 呼叫 `addToProcessIsoObject`、REMOVE 呼叫 `addToProcessIsoObjectRemove`。排空期間原版加入頭部的 `beforeAdd` 不取消，否則背景「先加後移」時排空的加入會把後面那筆移除取消掉、物件留在清單（原版是被移除）。
- **與原版循序結果相同**：同一 cell＋物件的最終狀態只取決於最後一次呼叫（加入＝留在清單；移除＝下一次 `removeAll` 後不在）。直接執行的原版呼叫一定晚於佇列裡同一物件的所有呼叫，所以先取消佇列裡同一 cell＋物件的相反操作，剩下的同類操作在排空時是冪等的。加入頭部 `beforeAdd` 取消待移除（W75 原案，現在也包括沒有改道的背景加入）；`IsoObject.removeFromWorld` 改道的直接分支（主執行緒，或 W75 off 時的背景執行緒）取消待加入——原版「背景加入後主執行緒移除」是下一輪 `removeAll` 拿掉、不會被 update，延後後若不取消會留在清單。
- 開關各自獨立：`-Dmdc.isoObjectAddDefer`（本刀）、`-Dmdc.isoObjectRemoveDefer`（W75）、`-Dmdc.isoObjectGate`（W73）任一個 off 時另外兩個照常。W75 off 時背景移除照原版在背景執行緒直接跑，仍先取消佇列裡同一物件的待加入；這時取消與主執行緒排空同一筆有極小的競態（排空先拿到就照原版循序可能顛倒），和原版本來的背景寫入同等級，只有混合開關時才會發生。

console（前 20 次延後與之後每 1000 次各一行附來源；首次生效行列出兩個開關；心跳併進 W75 那行，數值為累計）：

```text
[MinidoracatJavaPatch][IsoObjectRemoveDefer] deferred add n=<n> thread=<執行緒> via=<呼叫來源>
[MinidoracatJavaPatch][IsoObjectRemoveDefer] 首次生效 remove=on add=on raw=<W75 property>/<W75-2 property>（…）
[MinidoracatJavaPatch][IsoObjectRemoveDefer] beat deferred=<n> drained=<n> cancelled=<n> pending=<n> maxPending=<n> overflow=<n> anomalies=<n> sources=[…] add=deferred:<n>,drained:<n>,cancelled:<n>,overflow:<n> addSources=[<次數>×<來源> | …]
```

`deferred`／`drained`／`cancelled`／`overflow`／`sources` 是移除（W75，欄位與之前相同）；`add=` 與 `addSources` 是加入；`pending`／`maxPending` 是兩者共用的佇列。

**驗收**：上線後 W73 心跳的 `offThreadAdds` 不再增加，W75 心跳 `add=deferred` 增加且 `deferred`＝`drained`＋`cancelled`（兩種操作各自）＋共用的 `pending`，`overflow=0`、`anomalies=0`。

**kill switch**：`-Dmdc.isoObjectAddDefer=0|off` 純委派（原版在呼叫端執行緒直接跑），需重啟。

**部署**：manifest 新增 `zombie/mdc/IsoObjectRemoveDefer$Stats.class` 與 patched `zombie/iso/IsoButcherHook.class`，`IsoObjectRemoveDefer.class`、`IsoObjectRemoveDefer$Entry.class`、`PatchInfo.class` 換新（154 → 156 個 class）。

**不處理**（全 jar 其他 `addToProcessIsoObject` 呼叫點，這次不改）：
- 各類物件的 `addToWorld`：`IsoThumpable`、`IsoStove`、`IsoBarbecue`、`IsoCarBatteryCharger`、`IsoClothingDryer`、`IsoClothingWasher`、`IsoCombinationWasherDryer`、`IsoStackedWasherDryer`、`IsoCompost`、`IsoFeedingTrough`、`IsoFireplace`、`IsoGenerator`、`IsoTrap`。chunk 載入時由 `IsoChunk.doLoadGridsquare` 呼叫，一般在主執行緒（`ServerMap.preupdate → ServerCell.Load2 → RecalcAll2`）；`WorldStreamer` 的 Convert／SoftReset job 會在自己的執行緒直接呼叫 `doLoadGridsquare`，這條是非主執行緒，但觀測 0 次。
- `IsoObject.addToWorld` 的冰箱分支與 `IsoObject.checkHaveElectricity`：都在 `!GameServer.server` 內，伺服器跑不到。

**守門與驗證**：
- SmokeCheck：存在理由——`IsoButcherHook` 恰三個呼叫點（列出方法）、`<init>(IsoCell)` 在 `super(cell)` 之後以 `aload_1`／`aload_0` 呼叫、讀檔工廠 `IsoObject$40` 建構 `IsoButcherHook(IsoCell)`、`IsoGridSquare.load` 呼叫 `factoryFromFileInput`；手術後三個方法除了改道，文字與 frames 不變，`IsoButcherHook` 其餘方法不變。helper 契約：`drain` 各恰一次呼叫原版加入與移除、兩個改道入口各恰一次呼叫原版、移除入口在呼叫原版之前取消待加入、`beforeAdd` 呼叫取消。W73、W75 既有守門維持綠燈。
- `IsoObjectAddDeferTest`（`build.ps1` [9zr/10]，on、off、on＋W75 off＋W73 off 三個 JVM，自驗 argv 與實際開關相符）：走 dist 內手術後的真 `IsoButcherHook(IsoCell)` 建構子與真 `IsoCell`，兩份 Set 換成記錄執行緒的 `HashSet` 子類、清單換成記錄每件被取出（update）次數的 `ArrayList` 子類，每個情境另以原版在主執行緒依呼叫時間循序跑一份比對。`mainThread` 為 null 與主執行緒建構照原版；背景加入 on 不碰集合與清單、排隊，下一輪在清單且被 update 一次；背景「先加後移」排空後不在清單、不被 update；背景移除後主執行緒加入留在清單；背景加入後主執行緒移除不在清單、不被 update（取消待加入）；取消只比對同一 cell＋物件；心跳欄位；off（原版負對照）背景執行緒直接讀寫集合與清單。三個 mutant（排空時不跳過取消、主執行緒移除不取消待加入、ADD／REMOVE 分兩條佇列，兩種排空順序各一個情境）都與原版不同。

**退場**：官方把屠宰鉤的登記移到 `addToWorld`，或 `IsoCell` 這三份集合改成執行緒安全時撤刀。

### 2026-11-10 42.22.2 對版

`IsoButcherHook` 兩個建構子只差 `PlayerID usingPlayerId` 欄位改成 `OnlinePlayer usingPlayer`（`new`／`putfield` 換型別），`addToProcessIsoObject` 改道點（`<init>(IsoGridSquare)`、`<init>(IsoCell)` 各 1）與前後指令不變；`load` 逐指令未變。原樣保留，`IsoObjectAddDeferTest` 三組態通過。

---

<a id="2cl"></a>
## 2cl. 建造請求的類別與距離驗證（W76、W77，server，預設 on）

強化伺服器端的建造請求驗證：不通過的請求在呼叫建造物件的建構子之前拒絕，原版照常回 Reject，客戶端不會卡住；正常建造的授權、解析與處理流程不變。缺口細節不在公開文件描述。

**檢查**：
- **W76 類別**：請求指名的全域類別表，沿 metatable 鏈（最多 16 層）必須找得到全域 `ISBuildingObject`；`ISBuildingObject` 本身、找不到的全域、鏈上有循環的都拒絕。不寫死名單：原版所有建造類別（舊式 `ISWoodenWall` 等與 B42 的 `ISBuildIsoEntity`）都是 `ISBuildingObject:derive(...)`，原版唯一的二層 derive `ISAnimalPickMateCursor` 也通過；MOD 的建造類別只要也 derive 就能過。
- **W77 距離**：建造原點與 owner 的位置每軸差 ≤ 8 格、樓層差 ≤ 1.5；封包的 z 帶小數時，引擎查格、建新格可能動到的兩層都要在內：查格用取整的那層（`getGridSquare`），那格不存在時在向零截斷的那層建新格（`createNewGridSquare` 收整數，Kahlua 轉換向零截斷），負的小數兩者差一層。原版游標送的 z 本來就是整數，兩層相同。座標不是有限數也拒絕（段尾的管理員豁免除外）。原版游標的 z 就是玩家所在樓層，`tryBuild` 先走到旁邊才送出；單格與舊式建造合法最遠是 4 格寬雙門、雙柵欄門的原點格（約 5.1 格），8 格是加上伺服器端位置落後的餘量，1.5 是爬梯時玩家 z 是小數。原點不過時，B42 建造選單的多格物件（原版 `ISBuildIsoEntity` 本體）改看伺服器會建的那一面：物件會占用的格子（有 sprite 或擋路的格，和原版 `getOccupiedTiles` 同一個判準）有任一格在玩家每軸 8 格內就放行，因為原版 `walkTo` 是走到任一占用格旁邊（挨著約 2.1 格）。占用格照引擎實際建的格算：原點先取整（`getGridSquare` 的做法）再加格位，所以封包帶小數原點也多拿不到距離。哪一面照原版 `getFace`：從請求帶的 `nSprite`（1–4）開始，那一面沒有就轉下一面。樓層只比原點。只量原點的情況：舊式建造、`ISBuildIsoEntity` 的子類（建構參數順序不可知）、`nSprite` 不是恰為 1–4 的數字、建造物沒有任何一面、那一面只有一格（單格物件照舊）；算占用格時拋例外也只量原點並計 anomalies，不會因此放行。所以原點最遠可到 8＋（長度−1）格（原版最長 4 格，MOD 的 14 格大門約 21 格），但物件最近的一格離玩家每軸仍 ≤ 8。role 有 `UseBuildCheat` 的管理員不限（作弊建造跳過走路；管理面板的建造作弊鈕只改客戶端旗標，所以看伺服器端的 role，不看 `isBuildCheat()`）。

**合法來源調查**：正式服 2026-10-25 的 MOD 清單裡，本機有副本的 MOD 都沒有自己送建造請求或另做不經 `ISBuildingObject` 的建造類別；Neat_Building、TheShortcut 走原版 `ISBuildIsoEntity`，AreaTasks 要求玩家站在該格，SMB_steps 梯子站位距離小於 1、z 是小數。

**手術**：`BuildAction.parse` 頭部 `MdcBuildActionGuard.beginParse(this)`（HeadCall），唯一 `LuaCaller.protectedCall`（javap offset 221，建造物件的建構子）1:1 改道 `MdcBuildActionGuard.protectedCall`（新 ClassPatch，命中 2）。不通過時不呼叫建構子，回只帶一個 nil 的 `LuaSuccess`，原版 `getFirst() == null` 分支設 `item = null`，之後 `processServer` 照原版回 Reject。x、y、z、`objectType` 與 `spriteName` 是 `BuildAction` 的 private 欄位，helper 在 class init 時反射取得（找不到就 class init 失敗＝fail-fast）；helper 放 `zombie.core` 才讀得到 `Action.playerId`。檢查本身拋 `RuntimeException` 時計 anomalies、照原版呼叫建構子。

console（第一次建造請求一行首次生效；拒絕時每 10 秒最多 20 行）：

```text
[MinidoracatJavaPatch][BuildActionGuard] 首次生效 typeCheck=on rangeCheck=on maxRange=8.0 maxDz=1.5（…）.
[MinidoracatJavaPatch][BuildActionGuard] refused reason=<type|range> type=<請求的類別名> object=<建造物名|?> sprite=<sprite 名> owner=<onlineID>:<名稱> at=<x>,<y>,<z> target=<x>,<y>,<z> footprint=<面>:<寬>x<高>x<層>|-|error typeRefused=<n> rangeRefused=<n> footprintOk=<n> suppressed=<n> anomalies=<n>.
```

`object=` 是建構參數裡第一個建造物定義（B42 建造選單的實體）的名字，由伺服器以請求帶的名字查腳本表還原，舊式建造沒有、印 `?`；`sprite=` 是請求帶的 sprite 名。兩欄都把控制字元、空白（含不換行空白）、Unicode 格式字元（雙向顯示控制、零寬字元）、落單的代理碼元與欄位分隔符換成 `_`，只保留前 64 字（以 Unicode 碼點計），超過的截掉並接 `...`。

`footprint=` 是伺服器會建的那一面與大小（例：`n:11x1x1`；單格物件印 `n:1x1x1`，但照舊只量原點）；`-` 表示只量原點（舊式建造、子類、建造物在伺服器腳本表查不到、`nSprite` 不是 1–4、沒有任何一面），`error` 表示取那一面或逐格讀的時候拋例外。`footprintOk=` 是原點超過 8 格、靠占用格放行的累計次數。

**驗收**：上線後正常建造（舊式木牆、B42 建造選單、多格家具、雙門、樓梯、梯子上，以及從 MOD 的長條大門遠端那頭建造）照常完成、沒有 `refused` 行；有 `refused` 行時以 `type=`、`object=`、`sprite=`、`at=`、`target=`、`footprint=` 判斷是誤擋還是異常請求。

**kill switch**：`-Dmdc.buildTypeCheck=0|off`（W76）、`-Dmdc.buildRangeCheck=0|off`（W77），各自獨立，需重啟。

**部署**：manifest 新增 `zombie/core/MdcBuildActionGuard.class` 與 patched `zombie/core/BuildAction.class`。

**守門與驗證**：
- SmokeCheck：上游指紋——`parse` 恰 1 個 `protectedCall` 且在 `getFunctionObject` 之後、之後 `getFirst()==null` 時 `item=null`，x/y/z/`objectType` 欄位存在，`isValid` 的全 jar 呼叫點數仍為 0；手術後頭部 `aload_0; beginParse`、唯一 `protectedCall` 同形改道，其餘指令與 frames 不變，`BuildAction` 其餘方法不變；helper 委派原呼叫恰 2 處、catch 只有 `RuntimeException`。
- W77 占用格另以 SHA 鎖住原版本體（各配負對照）：`BuildAction.parse`／`write`（參數順序）、`SpriteConfigManager$ObjectInfo.getFace(I)`、`SpriteConfigManager.GetFaceIdForString`（face 索引）、`SpriteConfigManager$FaceInfo.getTileInfo` 與建構子（格陣列）。Lua 端 `ISBuildIsoEntity:new` 的參數順序、`getFace`、`getOccupiedTiles` 不在 jar 裡，遊戲更新時另外對。
- `MdcBuildActionGuardTest`（`build.ps1` [9zs/10]，both、type-off、range-off 三個 JVM，自驗 argv 與實際開關相符）：走 dist 內手術後的真 `BuildAction.parse`＋真 wire（Action 標頭、座標、sprite、`PZNetKahluaTableImpl.save` 的類別與參數表），Lua 環境換成最小替身（`LuaManager.env` 放原版 derive 形狀的類別表，`LuaManager.caller` 計次）。照常建造：原版類別相鄰格、二層 derive、雙門原點、每軸差恰 8 格、樓層差 1、封包 z 1.9（兩種取法都是 1 層）、玩家 z −2.5 建在 −1 層（差恰 1.5，玩家 z 不取整）、玩家 z −2.5 送 z −2.25（兩種取法的 −3、−2 層都差 0.5）、`UseBuildCheat` 管理員遠距；拒絕（不呼叫建構子、`item=null`、計數與 log）：非建造類別、`ISBuildingObject` 本身、metatable 循環、找不到的類別、單軸 9 格（兩軸各一）、遠處、樓層差 2、封包 z −1.49（取整的 −2 層差 2）、玩家 z −2.5 送 z −0.9（取整的 −1 層差 1.5，但向零截斷的 0 層差 2.5）、x 是 NaN、z 是 NaN；拒絕後跑原版 `processServer`，恰送 1 包 Reject 給送封包的人；off 組態照原版呼叫建構子。
- 同一個測試另驗拒絕行的兩個新欄位：帶 `ObjectInfo` 的遠距請求印出 `object=<名字>`（37 字不截）；sprite 帶換行、欄位分隔符、雙向顯示控制字元、不換行空白、補充平面格式字元且超過 64 字時，清洗後保留前 64 字再接 `...`，log 沒有多出一行。`MdcTimedActionProbeTest` 另驗截斷不拆開代理對、落單的代理碼元換成一個 `_`。
- 同一個測試另驗占用格（夾具照原版載入腳本的順序呼叫 `CreateFace`、`CreateTile`／`CreateEmpty`、`ensureTileInfos`，請求帶 `ISBuildIsoEntity:new` 形狀的參數）。照常建造：11 格大門朝北、原點 x 差 10.5；14 格原點差 13.5；朝西、原點 y 差 10.5；只有南、東兩面的物件朝南（`nSprite=4`，往 x 排）與朝東（`nSprite=3`，往 y 排）各一；玩家站在格線上時最遠一格恰 8 格；`nSprite=1` 但只有北面時轉到北；最後一格是擋路的空格。原點在 8 格內與管理員豁免不算占用格放行。拒絕：最近一格 8.5 格；原點帶小數 82.5（取整到 82 後最近一格 8.5）；`nSprite=3` 轉到西面；朝南、朝東各把原點放在另一軸（每格都差 10.5）；x 在範圍內但每格 y 都差 10.5；原點在玩家 +x 側；近端 5 格有 sprite、其餘是不擋路的空格；樓層差 2；`nSprite` 為 5、1.5、整數型別或缺少；子類與舊式類別帶同樣參數；沒有任何一面；單格物件原點帶小數、x 差 8.3（取整後 7.5 也不放寬）；`faces` 拋例外與逐格時拋例外（anomalies 恰 +2）；NaN。另驗 `footprint=` 的三種值（`error` 含取那一面與逐格兩種）、南面與東面的名字，以及 `footprintOk=`。

**退場**：官方在伺服器端驗證建造類別與位置時撤刀。

**2026-11-10 42.22.2 對版**：`BuildAction.parse` 只有兩處 `playerId`→`player`（`ConnectionPlayer`）的欄位讀取改型別，唯一 `protectedCall` 仍在 javap offset 221、之後 `getFirst()==null` 時 `item=null`，`isValid` 全 jar 仍沒有呼叫者，保留（命中 2/2）。伺服器只從送出的連線解析玩家，W77 比的 owner 位置一定是送封包的人自己。`BuildActionPacket` 新增 `shouldInstantiate()=true`（每包新建物件），`beginParse` 綁定照舊。`MdcBuildActionGuardTest` 的 wire 改送 index 0、parse 時帶擁有該玩家的連線；both／type-off／range-off 綠。

**2026-12-03 改量最近占用格**：正式服 11-26～12-03 的 133 行 `refused reason=range` 全是同一個 MOD 的 11 格、14 格大門。玩家照原版 `walkTo` 走到大門另一頭的格子旁邊建造，原點單軸 8.3–12.5 格而被擋。改成原點不過時看最近占用格（見上方「W77 距離」）；單格建造、舊式建造與樓層判定不變。SmokeCheck 加上述 SHA 鎖，`MdcBuildActionGuardTest` 加占用格案例；both／type-off／range-off 綠。審查修正：占用格的位置改用取整後的原點（原本用封包的小數原點，最遠一格可多算不到 1 格）、只看水平多格的面、逐格時拋例外也印 `footprint=error`，補南、東兩面與 y 軸的案例；SmokeCheck 的 SHA 鎖遇到整個 class 不見時記紅項，不再中斷。實機 E2E（同一個 MOD 的滑門，玩家離原點 x 差 8.5）：修正前的 agent 伺服器印 `refused reason=range`、建造失敗；修正後的建置照常建好，沒有拒絕行。

**2026-12-03 樓層看引擎可能動到的兩層**：原本比的是封包帶的 z，但引擎不是照這個值取格：查格用取整的那層，那格不存在時在向零截斷的那層建新格。所以站在 0 層送 z=−1.49 會通過、建在 −2 層。改成兩種取法的樓層都要在 1.5 層內（只比取整的那層不夠：站在 −3 層送 −1.4，取整的 −2 層在內，那格不存在時卻會在 −1 層建新格）。原版游標送的 z 本來就是整數（`IsoCell` 以 `fastfloor` 取攝影機角色的 z），合法建造不受影響；本機有副本的 MOD 都沒有自己送建造請求。

---

<a id="2cm"></a>
## 2cm. timed action 的執行者驗證（W78，server，預設 on）

> **退役（2026-11-10，42.22.2 官方已修）**：原版 `NetTimedActionPacket.processServer` 的 Request 分支在 `isConsistent` 與 `action != null` 之後多比一次 `action.rawget("character") == player.getPlayer()`，不同（含 nil）就跳到與 `action == null` 同一個 Reject 分支，而且在 `stopPlayerActions` 之前（javap：`ldc "character"`→`KahluaTable.rawget`→`ConnectionPlayer.getPlayer`→`if_acmpne` 到 Reject 標籤）；`player` 也只會是送出連線自己的玩家（[2aj](#2aj) 末）。`checkExecutor`、`executorRefused`、`executorMismatch#` 行與 `-Dmdc.actionExecutorCheck`（設了也無效）一併刪除。與本刀的差別：原版連 `character` 是 nil 也拒絕（本刀放行 nil）。SmokeCheck 改釘這段原版比較（TIS 拿掉時紅＝復活），`MdcTimedActionProbeTest` 驗 `character` 是別的玩家、不是玩家、nil 時原版恰送 1 包 Reject、不打斷舊動作。復活：`git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/core/MdcTimedActionProbe.java patcher/tests/timed-action-probe`（SmokeCheck、build.ps1 對應段一併取回）。以下是退役前的紀錄。

強化伺服器端的 timed action 驗證：NetTimedAction 請求重建出的動作，執行者（動作表的 `character`，`ISBaseTimedAction.new(self, character)` 設的）必須是送封包的玩家本人，否則回 Reject。缺口細節不在公開文件描述。

**檢查**：沒有新的 bytecode 手術。既有派送 bridge `MdcTimedActionProbe.processServer`（[2aj](#2aj) 的 owner 檢查所在）在 owner 檢查通過之後、交回原版之前，對 Request 狀態且 `action` 不是 null 的 NetTimedAction 讀 `character`：不是 nil 也不是 owner 物件時把 `action` 設成 null，原版 `processServer` 走 `action == null` 的 Reject 分支（與 parse 失敗相同），客戶端收到 Reject。`character` 是 nil 時照原版（無從判斷）。其他 IsoPlayer 參數不看：替別人包紮（`ISApplyBandage` 等）的病人在別的參數，`character` 仍是排隊的人。

**合法來源調查**：原版客戶端以動作表的 `character` 本人送出動作，同機多人時兩者也解析成同一個物件，合法請求恆相等。原版與正式服 MOD 的 `ISBaseTimedAction.new(self, X)`，X 都是排隊的角色；替別人處理的醫療動作、`ISMedicalCheckAction`、`ISWakeOtherPlayer` 的 `character` 都是排隊者。

console（與 owner 檢查共用 TimedActionProbe 的時間窗；首次生效與心跳行多了 `executorCheck=`、`executorRefused=`）：

```text
[MinidoracatJavaPatch][TimedActionProbe] executorMismatch#<n> id=<id> type=<動作類別> owner=<onlineID>:<名稱> character=<onlineID>:<名稱>|<類別> connectionPlayers=<…> action=rejected suppressed=<n>.
```

`-Dmdc.timedActionProbe=0|off` 時照樣拒絕，只是不計數、不記錄（同 owner 檢查）。

**驗收**：上線後一般動作與替別人包紮照常完成，沒有 `executorMismatch` 行。

**kill switch**：`-Dmdc.actionExecutorCheck=0|off`，需重啟。

**部署**：`zombie/core/MdcTimedActionProbe.class` 換新，沒有新 class。

**守門與驗證**：
- SmokeCheck：原版 `NetTimedActionPacket.processServer` 讀 `action`、null 時跳 Reject 分支；bridge 在第一次交回原版之前呼叫 `checkExecutor`，`checkExecutor` 讀 `character`、不符時寫 `action=null`，不自行派送。
- `MdcTimedActionProbeTest`（`build.ps1` [9s/10]，既有四組態＋`actionExecutorCheck=0`，自驗 argv）：`character`＝owner、替別人包紮（病人在別的參數）、nil、非 Request 狀態都照原版派送且動作表不動；`character` 是別的玩家或不是玩家時，仍交給原版派送但 `action=null`（原版 Reject 的 bytes 由 `NetTimedActionGuardTest` 驗），計數並記 `executorMismatch`；`MODE_OFF` 照樣拒絕、零計數零 log；off 組態照原版。

**退場**：官方在伺服器端比對動作執行者與封包發送者時撤刀。

---

<a id="2cn"></a>
## 2cn. 物件外觀更新的伺服器端驗證（W79，server，預設 on）

強化伺服器端的 `UpdateItemSprite` 驗證：送封包的連線上必須有玩家在該物件附近；範圍內的請求，主圖只接受不變或原版圍籬受損表裡的轉換，不符合就整包不改、不轉發；附加圖只能變少，多出來的伺服器不加，其餘照常套用並轉發。缺口細節不在公開文件描述。

**合法來源**（2026-12-05 普查，42.22.2）：jar 內會送這個封包的 Java 呼叫點只有圍籬：`BrokenFences.updateSprite`（殭屍翻倒或撞壞矮圍籬、車撞）與 `BentFences` 的 `smashFence`、`swapTiles`、`splitCorner`、`resetFence`（彎曲、扶正、倒塌）。圍籬損壞由客戶端計算，載入那一塊的每個客戶端都會送一份，伺服器自己不算。原版 Lua 的搬運、旋轉、拆成廢料、修理在 MP 都在伺服器的 `complete()` 執行，客戶端不送（這一段之前寫成「scrap／repair 由客戶端送」，是錯的）。正式服 MOD 只有清掃車在客戶端送：主圖不變、附加圖（路面髒污）少一個。

**檢查**：
- 距離：每軸差 ≤ 20 格、樓層差 ≤ 1.5；封包不帶玩家，同機多人時任一位在範圍內就放行。20 格是撞圍籬時駕駛離撞擊點、`smashFence` 沿圍籬改幾格、長拖車與伺服器位置落後的餘量（估計值，沒有實機量）。安全屋沒有加：本服的安全屋權限在家族 Safehouse MOD（Lua），原版 `SafeHouse` 以名字判斷，合法撞圍籬也可能發生在別人的安全屋旁。
- 主圖（2026-12-05 起）：封包的 sprite id 要查得到已登記的圖（查不到就拒絕，不看名字），而且和伺服器上那個物件的舊圖相同（同一張或同名），或是原版表裡同一道圍籬的下一個狀態：`BrokenFences` 同一筆的 self／left／right，以及同一筆的損壞圖設回可彎圍籬第 0 階的完好圖（`smashFence`）；`BentFences` 同一道圍籬的任一階段；兩個轉角屬性都有的轉角圖換成依那道圍籬方向留下的那一半（照原版 `Entry.isNorth()`：南北向 `CornerNorthWall`、東西向 `CornerWestWall`），以及拆完之後那一半換成同一道的圖（`splitCorner` 之後同一個物件的下一包）。表在伺服器啟動時由原版 Lua 載入，helper 用反射讀（`BrokenFences.allMap`、`Tile.self/left/right`、`BentFences.fenceMap`、`Entry.stages`、`Entry.dir`）。其他新圖（包括伺服器物件沒有主圖、名字是空字串）都拒絕。
- 附加圖：封包裡伺服器物件沒有的附加圖（逐張比對、重複的算兩張），在讀取器裡改寫成 −1，原版查不到 sprite 就跳過；不整包拒絕，因為兩端的附加圖可能各自算出不同（推測，沒量）。附加圖數量宣告的筆數超過封包內容時拒絕。
- 物件索引越界或負值照原版（原版本來就什麼都不做）。單一封包判斷出錯就拒絕那一包；讀不到圍籬表時內容檢查整個停用、只剩距離，首次生效行寫 `reflect=missing:…`。

**手術**：`GameServer.receiveUpdateItemSprite` 頭部 `SpriteUpdateGuard.begin(bb, connection)`（HeadCall slot 0、1），唯一 `IsoCell.getGridSquare(III)`（javap offset 47，6 個欄位讀完、附加圖數量之前，之後存起來、`ifnull` 跳到 return）1:1 改道 `SpriteUpdateGuard.getGridSquare`（在既有 GameServer ClassPatch 上，命中 2）。`begin` 記下送封包的連線，標頭完整時再記下讀取器與封包開頭位置；改道點用絕對位置讀回 sprite id、名稱、物件索引與附加圖，不移動讀取位置。不通過時回 null，原版什麼都不做。

console（拒絕時每 10 秒最多 20 行）：

```text
[MinidoracatJavaPatch][SpriteUpdateGuard] 首次生效 range=on maxRange=20.0 maxDz=1.5 check=on|observe|off reflect=ok.
[MinidoracatJavaPatch][SpriteUpdateGuard] refused target=<x>,<y>,<z> connectionPlayers=<…> at=<各玩家位置> maxRange=20.0 refused=<n> suppressed=<n> anomalies=<n> contentRefused=<n>.
[MinidoracatJavaPatch][SpriteUpdateGuard] refused reason=sprite|malformed|error target=<x>,<y>,<z> index=<i> old=<舊圖> new=<新圖> attached=<n> connectionPlayers=<…> at=<…> refused=<n> observed=<n> suppressed=<n> anomalies=<n> contentRefused=<n>.
[MinidoracatJavaPatch][SpriteUpdateGuard] dropped-attached target=<x>,<y>,<z> index=<i> sprite=<圖> dropped=<剔除>/<封包附加圖數> connectionPlayers=<…> attachedDropped=<n> suppressed=<n>.
```

observe 模式把內容那兩行的 `refused`、`dropped-attached` 換成 `would-refuse`、`would-drop-attached`，只記不擋、不改寫。

**驗收**：上線後拆物件、修理、旋轉家具、開車撞圍籬、殭屍弄壞圍籬照常；出現 `refused` 行時看 `at=` 與 `target=` 的距離，正常操作被擋就放寬門檻。`reason=sprite` 不以「0 行」為準：圍籬的損壞由客戶端計算，下面兩種在原版圍籬照常運作時也會出現（讀碼與模擬推得，測試機實測 0 行）——(1) 圍籬倒塌時客戶端只在自己那邊加碎片物件，之後同一格的物件索引和伺服器錯開，`new=` 是圍籬的圖、`old=` 是同一格的別的物件（原版會把圍籬的圖套到那個物件上）；(2) 載入那一塊的幾個客戶端各送一份，晚到的舊狀態被擋，例如 `old=` 已倒的圖、`new=` 半損的圖，伺服器最後的圖和原版相同。所以 `new=` 是圍籬的圖（BrokenFences／BentFences 表裡的圖，名稱多半是 `fencing_` 開頭）的行可以不管，`new=` 不是圍籬的圖時逐條看是不是原版沒列到的合法轉換。距離拒絕成批出現時，內容拒絕的行可能被記錄上限擠掉：看兩種 `refused` 行尾的 `contentRefused=`（內容檢查擋下的總數）。`attachedDropped` 只計通過其他檢查的封包裡、伺服器物件沒有的附加圖（on 剔除，observe 只計）：前面就被拒絕的封包不會算到這裡，記錄行也有上限，所以沒有 `dropped-attached` 行不代表沒有人送多出來的附加圖。

**2026-11-13 殭屍弄壞圍籬**：正式服的 `refused` 行多半是同一幀三格一組、送出者離目標每軸 25–76 格，實機（雙客戶端，9 輪）確認來源是殭屍弄壞圍籬：損壞由客戶端計算，載入那一塊的每個客戶端都會送，遠處那幾份被擋。圍籬 20 格內有玩家時伺服器採用他那份；沒有時伺服器與其他人維持原圖，送出者本機那道壞掉的圍籬要等他重新載入那一塊才變回原圖。服主裁定維持 20 格，不為圍籬另外放行。

**kill switch**：`-Dmdc.spriteUpdateRange=0|off` 整刀回原版；`-Dmdc.spriteUpdateCheck=on|observe|off` 只管主圖與附加圖（observe 只記，off 只剩距離），預設 on。都需重啟。

**部署**：manifest 新增 `zombie/mdc/SpriteUpdateGuard.class`，`zombie/network/GameServer.class` 換新（連同 W76、W77：156 → 159 個 class）。2026-12-05 內容檢查再加 `zombie/mdc/SpriteUpdateGuard$Ctx.class`（每條執行緒一份重用的封包上下文）。

**守門與驗證**：
- SmokeCheck：上游指紋——`receiveUpdateItemSprite` 恰 1 個 `getGridSquare(III)`，存起來後 null 就跳過，方法內沒有讀 `UdpConnection.players`；手術後頭部 `aload_0; aload_1; begin`、唯一 `getGridSquare` 同形改道，其餘指令與 frames 不變；helper 恰一次呼叫原版。內容檢查的前提：`receiveUpdateItemSprite`、`transmitUpdatedSpriteToServer`、`transmitUpdatedSprite`、`IsoSpriteManager.getSprite(int)`、`ByteBufferReader.getUTF`（字串格式）、5 個圍籬送出方法、兩個載表方法、兩個 `Reset`、`Entry.isNorth()`，以及決定 smash 時舊圖是哪個物件的 `BrokenFences.getBreakableObject` 與 `BentFences.getObjectForEntry` 的本體 SHA 鎖（各帶負對照）；jar 內送出換圖的 Java 呼叫點（呼叫對象往上解析到 `IsoObject`，任何 invoke 形式與 invokedynamic 的方法參考，連同次數）恰是 5 個圍籬方法、伺服器端的樹枝繩與 `transmitUpdatedSprite` 本身（多了＝新的合法來源；負對照：用子類別型別的變數呼叫、寫成方法參考都數得到），`IsoObject` 的子類別都沒有覆寫這兩個方法，直接讀 `PacketType.UpdateItemSprite` 的方法恰是原本那幾個；反射讀的 7 個欄位存在、型別相符，兩張表是 final 欄位、兩個單例是 static final；每個 `DebugLog.log` 的 handler 恰為 `RuntimeException`＋`LinkageError`（負對照：放寬成 `Throwable`、拿掉 try 都會紅）。
- `SpriteUpdateGuardTest`（`build.ps1` [9zt/10]，on、observe、checkoff、off、logthrow 五個 JVM，自驗 argv）：走 dist 內手術後的真 `receiveUpdateItemSprite`＋真 wire，真 `IsoCell` 的伺服器分支轉給記錄呼叫的 `ServerMap` 子類（只在測試那一格的座標回格子），轉發給其他連線的那一包由替身收件端記錄，並核對封包類型、格子座標與物件索引。距離：照原版取格子——玩家身旁、每軸恰 20 格、樓層差 1、同機多人任一位在範圍內；不取格子並記 log——21 格、遠處、樓層差 2、同機多人都不在範圍內、連線上沒有玩家。內容（原版 `addBrokenTiles`／`addFenceTiles` 餵小表，含南北向與東西向的轉角，以及照原版形狀、同一張轉角圖同時在兩個方向第 0 階的轉角）：放行並轉發一次、轉發的主圖與附加圖是伺服器套用後的結果——可破圍籬完好換 left／right、left 換 self，同一筆的損壞圖設回可彎圍籬第 0 階，可彎圍籬彎一階、扶正、同一道跨階，兩個方向的轉角各換成留下的那一半、留下的那一半換成同一道的圖（同一個物件連送兩包，各轉發一次），原版形狀的轉角兩個方向各換成留下的那一半、留下的那一半彎一階，只在東西向那道的受損轉角換成 CornerWestWall、它換成同一道的圖（那張圖在同一道出現兩次），附加圖少一個；拒絕、物件不變、不轉發——已倒的再換、損壞圖設回不可彎的完好圖、換成另一筆的第 0 階、轉角換成另一個方向的那一半、另一個方向的那一半換成同一道的圖、受損轉角換成 CornerNorthWall、受損轉角留下的那一半換成別道的圖、轉角單側圖換成別道、換成別道圍籬、可破換可彎、非圍籬換圍籬圖（含在同一道出現兩次的圖）、換成另一張已登記的圖、沒有主圖、兩張空名的圖、id 查不到（沒有名字或名字和舊圖相同）、封包不在緩衝區開頭時換成另一張圖、附加圖數量不符、判斷出錯（fail-closed，anomalies +1）；多出的附加圖剔除（含重複兩張），轉發的也只有伺服器留下的那些；封包不在緩衝區開頭時圍籬轉換照樣放行；標頭讀不完（只有 id、名稱不夠長、名稱長度為負）時讀取器不留在上下文；物件索引越界與負值交還原版、不轉發；連續 25 包超過 log 上限時判定照常；`refused`、其中的 `contentRefused` 與 `observed` 照模式核對。observe 全部照原版套用、只有 `would-*` 行；checkoff 只剩距離；off 全部照原版；logthrow 把日誌串流換成一寫就拋例外：首次生效、距離、內容、剔除的記錄都爆掉時判定照做（剔除後轉發的也只有留下的）、只計 anomalies，改拋 `OutOfMemoryError` 時照常從 `receiveUpdateItemSprite` 拋出。

**退場**：官方在伺服器端驗證 `UpdateItemSprite` 的距離與內容，或改成伺服器權威時撤刀。

**2026-11-10 42.22.2 對版**：`receiveUpdateItemSprite` 只有 `IsoGridSquare.getObjects()` 的回傳型別從 `PZArrayList` 改成 `List`（改成 `invokeinterface size／get`）；唯一 `getGridSquare(III)` 仍在 javap offset 47、之後 `astore 9`／`aload 9`／`ifnull` 跳到 return，命中 2/2，保留。`SpriteUpdateGuardTest` on／off 綠。

**2026-12-05 內容檢查（W79 第二階段）**：依上面的合法來源普查，在距離之外加了主圖與附加圖的檢查；不佔新 W 號、命中數不變。實機驗收結果在部署後補上。

---

<a id="2co"></a>
## 2co. 回收的殭屍物件清掉上一輪的網路擁有者（W80，server，預設 on）

**症狀**（2026-10-26 Quest 屍潮 E2E 調查）：生成的殭屍有一部分兩個客戶端都看不到，伺服器上卻在、而且有擁有者；改歸別的玩家時伺服器印 `moveZombie: There are no zombies in nz.zombies.`（[抑噪 #5](#1)），之後才出現。Quest horde-mp 迴圈（`--define loop=10`，原版伺服器、Quest 還沒有 Lua 修正；第 8 輪 A 被名單外的殭屍咬死而中止）32 隻裡生成時帶擁有者的 15 隻兩端都沒看到，`nil` 的 17 隻都看到，那行 12 次。正式服的這行被抑噪 #5 丟掉；唯一沒過濾的一輪是 42.21.0 更新後 JavaPatch 停用的那輪（9/28 20:53～9/29 00:05，約 47 人），22:23～00:00 有 1,353 行（每分鐘最多 91）。

**原版**（42.21.0 jar `e1a69eb7`）：
- 殭屍死後擁有者 X 留在物件上：`NetworkZombieManager.moveZombie` 的已死分支只在 `realState == OnGround` 時清擁有者。屍體建立時 `removeFromWorld` 把 onlineId 設成 −1，`getZombieAuth` 下一次就把牠從 X 的擁有清單拿掉：欄位是 X，X 的清單沒有牠。
- 物件 5 秒後經 `VirtualZombieManager.reuseZombie` 進回收池，`IsoZombie.resetForReuse()` 不碰擁有者；`createZombieOutsideWorld` 把牠交給下一隻殭屍（人口管理、Lua `addZombies*`、建築故事都走這裡）。
- 新殭屍出生時擁有者＝X，X 的清單卻沒有牠。`updateAuth` 選到 X 時 `moveZombie` 因 `getOwner() == to` 什麼都不做：伺服器不把牠送給任何客戶端、也沒有人模擬，所有人都看不到。改歸別人時才從 X 的清單移除失敗、印那行，加進新擁有者的清單後出現。
- 已死的才會帶：活著被 `removeFromWorld` 的殭屍會經 `moveZombie(z, null, null)` 的活著分支清掉擁有者。

**手術**：`VirtualZombieManager.reuseZombie` 唯一 `invokevirtual IsoZombie.resetForReuse()`（javap offset 119，前 `aload_1`、後 `aload_0; aload_1; addToReusable`）1:1 改道 `zombie/mdc/ZombieReuseOwner.resetForReuse(IsoZombie)`（receiver 前置；新 `VirtualZombieManager` ClassPatch，命中 1）。helper 先呼叫原方法（例外原樣上拋，跟原版一樣不進池），再 `setOwner(null)`、`setOwnerPlayer(null)`，接著呼叫原版 `NetworkZombieManager.recheck(X)`（持 `owns.lock`）把擁有者不是 X 的物件從 X 的擁有清單拿掉。出生時沒有擁有者，`updateAuth` 照原版規則指派並加進對方的清單。全 jar 只有這一個 `resetForReuse` 呼叫點；其他直接 `addToReusable` 的只有 `init`（新物件）與 `IsoCell.Dispose`（關世界時把還在 cell 的殭屍直接放進池，可能帶擁有者，但 `IngameState.exit` 隨後 `VirtualZombieManager.Reset()` 清空整個池，不會帶到下一局）。

**切點**：選進池時清，不選出池時清：出池在 `createZombieOutsideWorld` 的重用分支，是一長串逐欄位重設，沒有單一呼叫可同形改道；進池的 `resetForReuse` 就是原版「重用前重設」的地方。不改 `moveZombie` 的已死分支：擁有者要把死亡同步到倒地，提早清可能影響死亡動畫（推論）。為什麼還要 `recheck`：X 的清單在進池前通常已經沒有牠（`NetworkZombiePacker.postupdate` 每一輪對已進入遊戲的連線拿掉 onlineId −1 的殭屍），但死亡在網路封包處理時發生、同一輪接著同步存檔讓主迴圈停超過 5 秒時，同一輪的 `VirtualZombieManager.update` 就把牠回收，人口管理還可能在 `postupdate` 之前把牠拿去生成、配新 onlineId，X 的清單就一直留著牠。只清欄位的話，`updateAuth` 改歸 Y 時牠同時在 X 與 Y 的清單（兩個客戶端都拿到模擬權），歸回 X 時在 X 的清單出現兩次；擁有者欄位還在時，原版在這種時序下欄位與清單是一致的。`recheck` 讓欄位與 X 的清單在進池當下就一致。沒處理的同類情況（原版本來就這樣，本刀沒有更糟）：封包死亡時已經倒地（`realState == OnGround`）的，已死分支先清了欄位、X 的清單還留著，進池時已沒有舊擁有者可以 `recheck`；`recheck(X)` 也不碰別的連線的清單（例如 `clearTargetAuth` 改歸時留下的）。

**抑噪 #5 改計數**：這行仍不印，`LogFilter.log` 每遇到一次計數，本刀心跳帶出累計 `nzMissing`（與本刀開關無關）。上線後比對每小時的 `nzMissing` 與上面那輪的 1,353 行／97 分鐘，看剩下多少是其他來源。[抑噪 #11](#1) 的累計 `badPlayerIdx` 也由同一行心跳帶出，與本刀無關。

console（第一次回收一行首次生效，之後每 30 分鐘一行，數值為開服以來累計）：

```text
[MinidoracatJavaPatch][ZombieReuseOwner] 首次生效（-Dmdc.zombieReuseOwner=0|off 不清擁有者）mode=on reused=<n> stale=<n> nzMissing=<n> badPlayerIdx=<n> anomalies=<n>
[MinidoracatJavaPatch][ZombieReuseOwner] beat mode=on reused=<n> stale=<n> nzMissing=<n> badPlayerIdx=<n> anomalies=<n>
```

`reused`＝進回收池的次數；`stale`＝其中還帶擁有者的次數（on 時都已清掉，off 時照原版留著）；`nzMissing`＝抑噪 #5 的累計；`badPlayerIdx`＝抑噪 #11 的累計。

**驗收**：上線後心跳 `stale` 隨殭屍死亡增加、`anomalies=0`；`nzMissing` 每小時明顯低於上面那輪；玩家不再回報「打不到、看不到的殭屍」。

**kill switch**：`-Dmdc.zombieReuseOwner=0|off` 不清擁有者（照樣計數與心跳），需重啟。

**部署**：manifest 新增 `zombie/mdc/ZombieReuseOwner.class` 與 patched `zombie/VirtualZombieManager.class`，`zombie/mdc/LogFilter.class`、`PatchInfo.class` 換新（159 → 161 個 class）。

**守門與驗證**：
- SmokeCheck：存在理由——原版 `resetForReuse` 與 `createZombieOutsideWorld` 都不呼叫 `setOwner`／`setOwnerPlayer`、不碰 `NetworkZombieComponent`；`moveZombie` 開頭是 `isDead` 分支、其第一個 `setOwner` 只在 `realState == OnGround` 時執行，全方法恰 3 個 `setOwner`；`IsoZombie.removeFromWorld` 只經 `moveZombie` 處理擁有者（任一項變紅＝官方可能已修，先重估撤刀）；掛點語境與全 jar 唯一呼叫點；手術後 `reuseZombie` 除了改道，文字與 frames 不變，`VirtualZombieManager` 其餘方法不變；helper 恰一次呼叫原方法且在任何 try 之外，之後 `setOwner(null)`、`setOwnerPlayer(null)`、`recheck` 各一次、依此順序，`recheck` 的引數是清欄位前存下的舊擁有者、在 try 內，catch 只有 `RuntimeException`。
- `ZombieReuseOwnerTest`（`build.ps1` [9zu/10]，on、off 兩個 JVM，自驗 argv）：dist 內手術後的真 `reuseZombie`＋helper 與 jar 內原版 `reuseZombie` 各自隔離載入，擁有者走真的 `NetworkZombieComponent`、擁有清單走真的 `NetworkZombieManager`；測試 JVM 跑不了真的 `resetForReuse`（要 SandboxOptions、動作群組與動畫），兩邊的呼叫都換成同一個同形替身。帶擁有者（連線＋玩家）進池：原版照舊（負對照）、on 清成 null、off 照舊；原方法恰一次、呼叫當下擁有者仍是上一輪的；X 的清單還留著這個物件、另有一個已歸 Y 卻還留在 X 清單的殘留項時，on 拿掉這兩個、X 名下其他殭屍留著（同原版 `recheck`），原版與 off 整份照舊（off 不呼叫 `recheck`）；只帶擁有玩家也清；沒有擁有者照原版；已在池裡照原版早退、不呼叫原方法；原方法丟例外時兩邊都原樣上拋、不進池、擁有者不動；計數與首次生效行帶 `nzMissing`。`LogFilterNoiseTest` 另驗抑噪 #5 每次 +1、其他被攔的 log 不計。
- MP 實機（2026-10-26，本機專用伺服器＋兩個客戶端；Quest horde-mp `--define loop=10`，Quest 用 `940096f`，還沒有 Lua 繞過）：每輪生成 4 隻、A 砍完、15 秒後下一輪。on（`quest-hzloop-w80on-1026a`）：`HZLOOP SUMMARY n=10 bad=0`，40 隻生成時擁有者都是 `nil`、兩端都看到、砍完沒有殘留。off（`quest-hzloop-w80off-1026a`，`-Dmdc.zombieReuseOwner=off`）：`bad=4`，第 7～10 輪的 16 隻生成時帶擁有者，其中 15 隻兩端都沒看到（另 1 隻已改歸另一位玩家才出現），擁有者是 `nil` 的 24 隻都看到。兩輪伺服器的例外與原版那輪相同（都是開服時 MOD 的雜訊）。

**退場**：官方在回收或出生時清擁有者（SmokeCheck 存在理由變紅）時撤刀。

**官方回報**：[report/2026-10-26-zombie-reuse-stale-owner-tis.md](report/2026-10-26-zombie-reuse-stale-owner-tis.md)（草稿，未送出）。

---

<a id="2cp"></a>
## 2cp. 尋路世界變動批次化閘門（W81，server，預設 1000 ms）

**症狀**（2026-10-26 正式服，W74 探針 `beat`，41–45 人）：開服 11 分鐘後 `PathfindNativeThread` 就 100% 忙，動物等路徑的平均時間一路升到 89–106 秒；前一場也從開服 40 分鐘一直塞到重啟，平均等 25–77 秒。飽和時每一輪都在重建：一分鐘 179 輪，`rb=179`（平均 316 ms）、`nr=179`（平均 19 ms），`rebuildPct` 88–93%。每輪約 335 ms、只處理 2 個請求，約 6 req/s；排進 `otherQ` 的需求約 21–26 req/s。請求全是動物（玩家、有目標與沒目標的殭屍都是 0），62–80% 失敗。

**原版機制**（見 [2ci](#2ci)）：native 的六個寫入 JNI（`updateChunk`／`removeChunk`／`updateSquare`／`addVehicle`／`removeVehicle`／`teleportVehicle`）都設同一個全域 dirty 旗標，下一次 `findPath` 一進門就釋放全部可見圖、重建所有載具 cluster，並讓高階區域快取失效。`updateThread` 每輪先套用所有世界任務再處理請求，所以 45 人時幾乎每輪都有載具在動、chunk 在載，每一輪的第一個請求都要付一次全域重建（約 300 ms），每輪只剩 2 個請求的額度。chunk 佇列另有每輪最多 10 個 `ChunkUpdateTask` 的上限（javap `updateThread` offset 0 `bipush 10`／`istore_1`，迴圈內 `instanceof ChunkUpdateTask` 時 `iinc 1 -1`）。

**手術**（在 W74 同一個 `PathfindNativeThread` ClassPatch 上，`updateThread` 的 8 個 `ConcurrentLinkedQueue.poll` 與唯一 `PathfindNative.update()` 改道目標由 `MdcPathfindProbe` 換成 `zombie/pathfind/nativeCode/MdcPathfindGate`，同形 1:1，`expectedHits` 仍是 9；閘門再呼叫 W74 探針的 `poll`／`update`，探針的帳照舊）：
- 閘門關閉的輪次：chunk、格子、載具三個佇列的 `poll` 回 null，任務留在佇列裡，FIFO 不變；`requestTaskQueue` 永遠直通，請求不延遲。佇列以物件身分比對（同 package 讀得到 protected 欄位）。
- 閘門開的輪次：第一次 poll chunk 佇列時，helper 照原版迴圈本體（offset 18–29：`execute()`、`taskReturnQueue.add`）把整個佇列排空再回 null，不受每輪 10 個的上限；格子、載具迴圈原版本來就排空，直通即可。否則每 T 才開一次、每次只吃 10 個，chunk 任務會無限積壓。這樣不需要沒有 runtime 開關的 `constChange`。
- `execute()` 丟例外時與原版相同：該任務已取出、不進 `taskReturnQueue`、例外原樣上拋（helper 沒有 catch），剩下的留在佇列；`update` 沒被呼叫，下一輪仍是開的，接著排空。
- `update()`：先結算這一輪，再以 `now − lastOpen ≥ hold` 決定下一輪開不開，最後交給 W74 的 `update`（再呼叫原版 `PathfindNative.update()`）。開服第一輪開。`hold` 與 `lastOpen` 的算法見下方「v2 計時」；v1（`-Dmdc.pathfindGateAdaptive=off`）是 `hold = T`、決定開閘時就記 `lastOpen`。
- 閘門關而佇列有任務、又沒有請求時，原版 `shouldWait()` 回 false，執行緒以 `Sync` 的 20 Hz 空轉（只有輪詢與空的 native `update`）；不改 `shouldWait`。
- 所有狀態只在尋路執行緒讀寫（單寫者）。

**估算**（R≈297 ms 重建、S≈19 ms 搜尋、`Sync` 週期 50 ms、每輪 2 個請求）：T=500 約 17 req/s、T=1000 約 28 req/s（目前約 6 req/s），需求 21–26 req/s，所以預設 T=1000。主執行緒不等尋路（[2ci](#2ci)），FPS 預期不變。

**v2 計時（2026-10-28，預設）**：v1 在決定開閘的那一刻記 `lastOpen`，但開閘那輪的重建 `findPath` 在 `update()` 之後才跑（`updateThread` 先 poll、再 `update()`、再處理請求），重建的 2–10 秒整段算在 T 裡。正式服 T=3000、47–49 人滿載時每個週期中位 4.04 秒，其中重建 2.9 秒、一般尋路只剩 1.09 秒，重建佔 findPath 時間的 72%。v2 改兩點：(1) 關閘從開閘輪結束才起算：開閘輪之後的下一次結算才記 `lastOpen`；(2) 關閘長度 `hold = max(T, 2 × 開閘輪耗時)`，開閘輪耗時＝開閘輪的結算到下一次結算之間，W74 探針量到的 native `findPath` 累計耗時（含重建那次與同輪另一個請求；不含 `Sync` 補眠與 `notifier.wait()` 閒置）。研究原案用兩次結算之間的牆鐘時間，本機冒煙時開服第一個開閘輪之後執行緒閒置 47 秒，`hold` 被撐到 95 秒、積壓的世界任務也等了 95 秒（`holdMsMax=94735`、`staleMsMax=94800`），所以改量 findPath 時間；探針 off（`-Dmdc.pathfindProbe=off`）時量不到，`hold` 固定為 T、仍從開閘輪結束起算。開閘輪自己的結算一律決定下一輪關，不會連續開閘。k=2 寫死：兩次重建之間的一般尋路時間至少是重建的 2 倍，重建佔比上限約 1/3。只改 helper，沒有新的改道點，`expectedHits` 仍是 9。

**v2 預期與風險**（研究模型，47–49 人；v1 現況 busy 98.8%、平均等 37 秒）：單價回到 10-27 22:40–22:59 那段（rb 2.0 s、nr 30 ms、需求每分鐘 780）時 busy 約 70–74%、平均等待 <0.5 秒；維持飽和時的單價（rb 3.24 s、nr 43.7 ms、需求每分鐘 600）busy 76–79%、約 0.5 秒；同上、需求每分鐘 733 時 busy 85–89%、約 1–5 秒。代價是尋路地圖更新間隔＝rb＋max(T, 2rb)：中負載約 6.4 秒、滿載約 10 秒（v1 約 3.4–4.2 秒），而且跟著 rb 沒有上限（rb 10 秒時是 30 秒）。剛載入的 chunk、剛開關的門、剛停下或開走的車，動物要晚這麼久才知道；剛生在新 chunk 上的動物會先很快失敗再重試（`refail` 可能升高、每次很便宜）。每批套用的任務變多（滿載時約 3,000–6,000 個），`ChunkUpdateTask` 池上限 2,048，超過的部分主執行緒要多配 direct buffer（沒量）。全域 square→Node map 在兩次重建之間累積得更久，敏感度估 busy 多 2–4 個百分點。上線後看 47–49 人時：`opens` 掉到每分鐘約 6–9 次、`holdMsMax` 落在 T 到約 20 秒、busy 與 `waitMs` 下降、`fail`／`refail` 不明顯上升。回退：`-Dmdc.pathfindGateAdaptive=off`（回 v1）或 `-Dmdc.pathfindGateMs=0`（原版），都要重啟。

**v2.1 關閘上限（2026-10-28，預設 10 秒）**：關閘長度改成 `hold = max(T, min(上限, 2 × 開閘輪耗時))`，上限由 `-Dmdc.pathfindGateHoldMaxMs` 決定，預設 10000 ms，`0`／`off` 不封頂（＝v2）。上限低於 T 時等於 T；fixed 計時不受影響；開閘輪自己的結算一律決定下一輪關，這條不變。只改 helper，沒有新的改道點，`expectedHits` 仍是 9。

起因是 10-28 晚上正式服的 v2 數據：2×rb 會和重建成本互相放大。下表取每分鐘中位數，排除開服前 10 分鐘和重啟前 5 分鐘倒數；v1 是 10-27、45–49 人、52 分鐘，v2 是 10-28、45–47 人、12 分鐘。

|指標|10-27 v1|10-28 v2|
|---|---|---|
|尋路執行緒 busy|98.0%|81.6%|
|請求平均等待（`waitMs` 平均）|33.2 s|1.1 s|
|每分鐘 `calls`|500|923|
|每次重建 rb|2.6 s|13.2 s|
|每分鐘重建次數|16|2|
|每分鐘重建總時間|41.9 s|21.4 s|
|`holdMsMax`|—|中位數 27.7 s，最高 36.3 s|
|`staleMsMax`|—|中位數 28.6 s|

40–44 人時 v2 每次重建 8.7 s，`holdMsMax` 中位數 23.6 s。

回歸以每分鐘為一筆，`calls ÷ opens` 叫「每週期呼叫數」：40 人以上 157 分鐘（v1＋v2）rb(s) ≈ −4.17 ＋ 0.149×在線 ＋ 0.0137×每週期呼叫數，R² 0.76；30–39 人 200 分鐘 rb ≈ 3.56 − 0.068×在線 ＋ 0.0169×每週期呼叫數，R² 0.74。每次呼叫的 nr 和每週期呼叫數無關（係數 −0.0009 ms／呼叫）。依每週期呼叫數分組，40 人以上的 rb 中位數：每週期 0–40 次（多是 v1）2.2 s、320–640 次 12.0 s、640 次以上 14.0 s。長週期時 `rbMin` 也跟著到 9–14 s，表示重建本體也變貴，不是只有重建後第一個請求變貴。

解讀（推論，未直接量測）：重建成本約等於「固定約 1.5 s」加上「上次重建以來每個呼叫約 15 ms」，所以每分鐘的重建時間約等於「週期數 × 固定成本」加上「每個呼叫 15 ms」，後面這項不會因為拉長 hold 而變少。v2 的 2×rb 因此一路拉長：rb 變大，hold 跟著變長；累積的呼叫變多，rb 又更大。結果每分鐘只開 1–2 次閘，地圖落後約 30–45 s。封頂約 10 s 時，模型估計每分鐘重建時間和不封頂差不多（約 21 s 對 19.5 s），地圖落後降到約 15 s。

次要疑點（未確認）：45–47 人的每分鐘 FPS 中位數 v2 是 9.0、v1 是 9.5，最低 6.7 對 8.4；樣本小，也可能受其他因素影響。可能的機制是 `ChunkUpdateTask` 池上限 2,048、每個 task 帶一個 `ByteBuffer.allocateDirect`，hold 30 s 時每個週期累積上萬個 task，超出池子的部分由主執行緒新配；封頂也會減輕這個壓力。上線後看 45 人以上的 `holdMsMax`（應不超過 10000）、每分鐘重建總時間、busy、`waitMs` 與 FPS。回退：`-Dmdc.pathfindGateHoldMaxMs=off`（回 v2），需重啟。

**開關**：`-Dmdc.pathfindGateMs=<T>`，需重啟。未設＝1000；`0`／`off`＝每一輪都開，兩個入口只委派 W74 探針，與原版逐指令等價（原版 10 個上限照舊）；0–5000 照用，其他值與無法解析落回 1000。`-Dmdc.pathfindGateAdaptive=0|off`：計時回到 v1（`hold = T`、從決定開閘起算），未設或其他值＝v2；T=0 時不起作用；首次生效行寫出目前是 `adaptive` 還是 `fixed`。`-Dmdc.pathfindGateHoldMaxMs=<ms>`（v2.1）：關閘上限，需重啟。未設＝10000；`0`／`off`＝不封頂（＝v2）；1000–600000 照用，其他值與無法解析落回 10000；低於 T 時等於 T（外層有 max）；fixed 計時與 T=0 時不起作用；首次生效行寫出上限與原始值。這些開關與 `-Dmdc.pathfindProbe` 各自獨立：探針 off 時閘門照常（但沒有心跳，v2 的 `hold` 固定為 T），閘門 off 時探針照常。

console（第一輪一行；心跳併在 W74 每 60 秒一行的 `beat` 行尾）：

```text
[MinidoracatJavaPatch][PathfindGate] 首次生效（世界變動每 1000 ms 最多套用一次；-Dmdc.pathfindGateMs=<原始值>；0|off 每輪都套用＝原版）；計時 adaptive（關閘 max(T, min(上限, 2×開閘輪耗時))，從開閘輪結束起算）；-Dmdc.pathfindGateAdaptive=0|off 回到 fixed；關閘上限 10000 ms（-Dmdc.pathfindGateHoldMaxMs=<原始值>；0|off 不封頂）
[MinidoracatJavaPatch][PathfindProbe] beat sec=… （W74 欄位）… total=<n> gate=<T> opens=<開閘輪數> heldRounds=<有世界任務在排但閘門關著的輪數> drained=<開閘輪平均>/<最大> staleMsMax=<ms> chunkU=<ChunkUpdateTask 數> chunkR=<ChunkRemoveTask 數> refail=<n> reload10=<移除後 10 秒內又載入> reload60=<移除後 60 秒內又載入> holdMsMax=<ms> rbMin=<ms> rbOk=<n>/<平均 ms> rbFail=<n>/<平均 ms> nrOk=<n>/<平均 ms> nrFail=<n>/<平均 ms> nrPos=<2–5>/<6–20>/<21+ 平均 ms> rbGap=<<20>/<20–59>/<≥60 平均 ms> rbGapN=<<20>/<20–59>/<≥60 次數>
```

欄位說明：`drained` 是開閘輪次套用的世界任務數（chunk＋格子＋載具）。`staleMsMax` 是開閘時最舊積壓任務等了多久：從第一個被擋輪次的開頭量到開閘那一輪的開頭，兩個「開頭」都是那一輪第一次 `poll` 的時刻，以前者近似最舊任務的入列時刻（最多少算一輪）；輪與輪之間 `notifier.wait()` 的閒置不算進去（佇列有任務時執行緒不會閒置，積壓期間的輪次是連續的）；穩定時約為 T 到 T 加一輪。`chunkU`＋`chunkR` 等於 W74 的 `chunk`。`refail` 是同一個 mover 這次失敗的目標格（`floor` 後的 x、y、z）與它上一次失敗的目標格相同的次數，只在尋路執行緒記（mover → 目標格的 `IdentityHashMap`，超過 10,000 筆整表清空；多目標請求只看第一個目標），用來量動物失敗後立刻以同一目標重試的迴圈有多大，只觀測。`reload10`／`reload60` 是這個視窗內「同一個 chunk 被尋路執行緒移除後 10／60 秒內又載入」的次數（`reload60` 含 `reload10`）：執行 `ChunkRemoveTask` 時把 chunk（`wx`、`wy`）與當下時刻記進「最近移除」表，執行同一個 chunk 的 `ChunkUpdateTask` 時取出並看隔了多久，超過 60 秒或沒移除過都不計；表不隨視窗歸零，每次 beat 清掉超過 60 秒的紀錄，滿 65,536 筆整表清空（只會少算），只在尋路執行緒記，只觀測。判讀「延遲卸載 ServerCell」值不值得做：`reload60 ÷ chunkU` 是 60 秒內就被載回來的 chunk 佔載入量的比例，也就是延遲 60 秒才真的移除最多能省下的載入（以及同樣多的移除與跟著來的重建工作），`reload10 ÷ chunkU` 是延遲 10 秒能省下的；比例只有個位數就不值得做，`reload10` 佔 `reload60` 的大部分代表載回來的多半在 10 秒內，短延遲就夠。T=0 時閘門欄位都是 0（純委派不計數）；`reload10`／`reload60` 屬於探針，T=0 照常計，探針 off 時是 0。

v2 欄位（接在 `reload60` 之後，舊欄位的名稱、順序、格式都不變；時間都是 ms，平均一位小數，空桶寫 `0.0`）：`holdMsMax` 是這個視窗內最長的一段關閘（fixed 時恆為 T；沒有開閘輪結束時是 0），沒被封頂時除以 2 約等於這分鐘最慢的開閘輪耗時；v2.1 起不超過關閘上限（預設 10000），等於上限代表這分鐘至少有一次被封頂；v2 下 `staleMsMax` 穩定時約為 `hold` 加一輪（不再是 T）。`rbMin` 是 rb 最快的一次（沒有 rb 時 0）：重建後第一個請求很快就失敗時，rb 約等於重建本體＋`VGAStar::init2`，所以它是「跟請求無關的重建本體」的上限。`rbOk`／`rbFail`／`nrOk`／`nrFail` 是 `n/平均 ms`，失敗＝native 回傳值不是 1（與 `fail` 同口徑，含多目標的第 2 個以後），四個 n 加總等於 `calls`：貴的是成功的長路徑還是掃完整片的失敗，看這四個。`nrPos=a/b/c` 是 nr 依「重建後第幾個呼叫」（重建那次＝1）分 2–5、6–20、21+ 三桶的平均：遞減＝重建後延後初始化為主（快取越來越熱），遞增＝兩次重建之間累積的全域 map 讓每次呼叫變貴，持平＝重建本體為主；開服到第一次重建之前的呼叫不計。`rbGap=a/b/c` 是 rb 依「前一週期呼叫數」（從上次重建那次起、到這次之前的呼叫數）分 <20、20–59、≥60 三桶的平均，遞增＝累積的 map 讓重建時的釋放變貴。全部在尋路執行緒單寫、每次呼叫 O(1)，只觀測。

**`rb`／`rbGap` 的定義**：W74 把「有世界任務的那一輪之後的第一個 `findPath`」算成 `rb`（`rbGap`、`rbMin`、`rbOk`／`rbFail` 同一個口徑），其他都是 `nr`。這不保證 native 真的重建：那一輪的任務在 native 全都沒有效果時（例如 `loadId` 不符被丟掉的 chunk 更新），native 不會設 dirty，那一次其實沒有重建。所以 `rb` 次數是重建次數的上界，`rb − nr` 的平均差是重建成本的近似。注意載具任務不在此列：移除或移動 native 裡沒有的載具時，JNI 照樣設 dirty、真的會重建（見 [2ct](#2ct)）。`rbGapN=a/b/c`（W85 起，接在 `rbGap` 之後）是同三桶的 rb 次數，用來看各桶平均是幾次重建算出來的（只有一兩次時別當趨勢讀）。

**判讀注意**：W74 的 `rb=n/平均/x`、`nr=n/平均/x` 第三段是 **p95**，不是最大值（`MdcPathfindProbe.formatWindow` 寫的是 `RB.p95Us(nsMax)`：四分之一倍頻桶的上界，不超過同一視窗全部呼叫的最大值 `usMax`；單位 µs，前兩段的平均也是 µs）。把它當 `rbMaxUs` 讀的分析腳本要改名成 p95。

**行為差異**：尋路對世界的認知最多晚 T（加一輪；v2 是開閘輪耗時＋`hold`，見上）：剛關上的門、剛蓋好的牆、剛停下或開走的載具、新載入的 chunk，在這段時間內仍以舊狀態規劃路徑；mover 照路徑碰撞後由原版 `walkingOnTheSpot` 判失敗再重新尋路。只影響伺服器端尋路（伺服器自己模擬的 mover），正式服目前只有動物在用；client 不用伺服器的 native 世界重算路徑，不會因此 desync。三種任務在主執行緒 `init` 時就快照好資料，延後 `execute` 不會讀到已卸載的 chunk；native `updateChunk` 自己用 `loadId` 擋過期資料。

**驗收**（上線後看晚峰幾行 `beat`）：`rb` 次數降到每分鐘約 `opens`（≤ 60），`calls` 每分鐘上升、`waitMs` 下降，`fail` 比例不上升；`staleMsMax` 約 T 到 T 加一輪、不持續增長；`drained` 最大值不持續增長（積壓沒有越滾越大）；主執行緒 FPS 不變；`PathfindNativeThread` CPU 仍可能 100%（需求大於產能時本來就會吃滿），不算失敗。pfguard 的 `cluster_alloc_calls`、`merge_calls`、`guard_alloc` 速率跟著下降是預期結果，不是 allowlist 失效。

**部署**：manifest 新增 `zombie/pathfind/nativeCode/MdcPathfindGate.class`，`PathfindNativeThread.class`、`MdcPathfindProbe.class`、`MdcPathfindProbe$Hist.class`、`PatchInfo.class` 換新（159 → 160 個 class）。上線後確認 console 有 `PathfindGate` 的「首次生效」一行，`beat` 行尾出現 `gate=1000`。v2 不增減 class（`MdcPathfindGate.class`、`MdcPathfindProbe.class` 換新），上線後確認首次生效行寫 `計時 adaptive`、`beat` 行尾出現 `holdMsMax=`。v2.1 不增減 class（只換 `MdcPathfindGate.class`、`PatchInfo.class`），上線後確認首次生效行寫 `關閘上限 10000 ms`、`holdMsMax` 不超過 10000。

**不處理**：`requestsPerUpdate`（每輪 2 個）、失敗請求負快取、動物失敗後重試的 AI 都不改；`refail` 的數字出來後再決定。

**守門與驗證**：
- SmokeCheck：原版前提——`updateThread` 恰 8 個 `ConcurrentLinkedQueue.poll`、1 個 `PathfindNative.update`（W74 已鎖）；offset 0 是 `bipush 10`／`istore_1`，chunk 迴圈恰 1 個 `instanceof ChunkUpdateTask` 與 `iinc 1 -1`；請求迴圈的 `iconst_2`／`istore_2` 仍在；`PathfindNativeThread$Sync` 的 `period` 仍是 `50000000L`；`shouldWait` 恰 4 個 `isEmpty`。手術後 `updateThread` 除了 9 個改道到 `MdcPathfindGate` 的呼叫，方法文字（含 frames）與原版相同；helper 契約：`poll` 不直接呼叫 `ConcurrentLinkedQueue.poll`、只經探針取任務，排空恰 1 個 `execute` 與 1 個 `add`、沒有 catch；`update` 恰 1 次探針 `update`、不直接呼叫 native。
- `MdcPathfindGateTest`（`build.ps1` [9zv/10]，T=1000＋探針 on（出貨組態）、T=0＋探針 on（原版負對照）、T=1000＋探針 off 三個 JVM，自驗 argv）：走 dist 內手術後的真 `updateThread`（native `update` 照 W74 丟 `UnsatisfiedLinkError`，閘門在那之前就結算）。連跑四輪：開服第一輪開，一次套完 16 個 chunk（含移除）與格子、載具，順序不變；第二輪關（之前先閒置 400 ms），世界任務留在佇列、請求照常進 `otherQ`；到期那輪仍關、結算後下一輪開；開閘一輪照 chunk→格子→載具各自 FIFO 套完積壓，`taskReturnQueue` 同順序；W74 計數、`worldRounds`、`rb`／`nr` 分組與心跳欄位正確，`staleMsMax` 不含那 400 ms 閒置。`staleMsMax` 穩定狀態：每 50 ms 一輪、每輪都有新 chunk，結果在 T − 一輪到 T＋兩輪之間。`decide` 的邊界：差 1 ns 不開、恰滿 T 開。三個情境（開閘 15 個 `ChunkUpdateTask`、閘門關、`execute` 丟例外）的結果與預期相同；T=0 時與原版逐輪相同（10 個上限、例外語意）。`refail`：同格才計、中間成功不重置、多目標第 2 次不計、負座標、滿 10,000 筆清空；探針 off 不計。`reload10`／`reload60`（時間用測試入口把「最近移除」表的紀錄往前推）：移除後馬上載入計 1／1、隔 30 秒只計 `reload60`、超過 60 秒不計、載入別的 chunk 與沒移除過的 chunk 不計、負座標合成 key 不相撞；beat 清掉超過 60 秒的紀錄、留下較新的並把計數歸零；滿 65,536 筆整表清空；探針 off 不計、表不長。mutant（測試內照 javap 抄的原版迴圈模型，先自驗模型與真 `updateThread` 相同）：開閘時仍受 10 個上限、閘門關時擋到請求佇列、排空時吞掉例外，三個都被抓到。
- v2 計時與欄位（`build.ps1` [9zv/10] 第四個 JVM：T=1000＋`-Dmdc.pathfindGateAdaptive=off`，自驗 argv）：合成時鐘直接呼叫 `closeRound`，開閘輪的 findPath 時間以探針的累計耗時模擬。adaptive：開閘輪 findPath 3T 時下一次結算不開、`hold`=6T 從開閘輪結束起算，差 1 ns 不開、恰滿才開；findPath T/4 之後閒置 100T 時 `hold`=T（閒置不算）；開閘輪自己的結算即使早已超過 `hold` 也不連開；`holdMsMax`=6T。adaptive-off（v1 負對照）：同一序列在開閘輪結束的下一次結算就開、`hold` 恆為 T。四輪主序列與穩定狀態測試在兩種計時下都照跑；心跳 `holdMsMax`：T=0 為 0、fixed 恰為 T、adaptive ≥ T。`MdcPathfindProbeTest` 以合成耗時餵一串 rb／nr，逐字比對 `rbMin`、`rbOk`／`rbFail`／`nrOk`／`nrFail`、`nrPos`、`rbGap`（分桶邊界 5/6、20/21、20、60 都踩到），並驗證新欄位隨視窗歸零。
- v2.1 關閘上限（`build.ps1` [9zv/10] 第五個 JVM：T=1000＋`-Dmdc.pathfindGateHoldMaxMs=off`，自驗 argv 與解析出的上限）：預設上限（gate-on、probe-off 兩個 JVM）時開閘輪 findPath 8T 的 `hold`=10T（被封頂），差 1 ns 不開、恰滿才開，`holdMsMax`=10T；hold-off 同一序列 `hold`=16T（不封頂）；上限改成 T/2（低於 T）時 `hold`=T；原本 3T→6T 的案例照舊。上限解析：未設 10000、`0`／`off` 為 0（不封頂）、1000 與 600000 照用，999、600001、-1 與亂碼落回 10000。

**退場**：TIS 改成局部失效（native 寫入 JNI 不再設全域旗標，或 `findPath` 不再整批重建可見圖與載具 cluster）時撤刀。PathFind native lib 換版時用 objdump 重驗六個寫入 JNI 仍設 `PolygonalMap2::instance+0x80`、`findPath` 開頭仍檢查並呼叫 `createVisibilityGraphs`。

---

<a id="2cq"></a>
## 2cq. 燈具設定同步驗證（W82，server；42.23.0 官方已修，退役）

強化伺服器端的 `SyncCustomLightSettings` 驗證：伺服器不採用客戶端不該改的燈具設定欄位，只接受打掉燈泡（燈泡改成沒有）與關燈，而且送封包的連線上要有玩家在燈的 50 格內。缺口細節不在公開文件描述。

**合法來源**：原版客戶端只在子彈打中裝了燈泡的燈（不是房間燈）時送這個封包（`CombatManager.shootPlacedItems`：燈泡設成 null 後同步，`activated` 維持原值）。開槍的人與看到這發子彈的其他客戶端（重播曳光時同樣呼叫 `shootPlacedItems`）都會送，晚到的那包到伺服器時燈通常已被關掉。裝卸燈泡與電池、改燈色、切換電池模式都在伺服器端 timed action 的 `complete` 裡改完、由伺服器廣播；開關燈走 `SyncIsoObject`，不經這個封包。`IsoLightSwitch` 其他 6 個同步呼叫都在伺服器分支，原版 Lua 不呼叫 `syncCustomizedSettings`；本機 Workshop 副本（463 個）裡唯一呼叫它的 MOD 只在伺服器端呼叫。

**檢查**（只看客戶端送來的這個封包）：`activated` 只接受 true→false，伺服器的燈是關的、封包卻是開的，就把封包的 `activated` 改回 false；燈泡只接受改成沒有；可否改裝、使用電池、有電池、電量、耗電與 RGB 一律保留伺服器值。原版之後轉發給其他客戶端的內容（`write` 讀封包的 `activated` 與燈的現值）與伺服器 `switchLight` 的參數因此都是伺服器狀態。同一包裡的合法改動照收（例如打掉燈泡時順帶的其他欄位不採用，燈泡照樣拿掉）。

**距離**：上面兩種改動還要送封包的連線上有玩家在燈的水平每軸 50 格內（同機多人時任一位即可，不比樓層），否則同樣不接受：燈泡與 `activated` 都保留伺服器值。50 格＝原版槍械最遠射程 40（武器零件只有霰彈槍的 choke tube 加射程，最多 +2；瞄準鏡不加射程），再加上燈的格子座標取整與伺服器上玩家位置落後的餘量；遠程武器可以打上下 3.3 層內的目標、子彈還會延伸過目標，所以不比樓層。看到子彈的其他客戶端離燈超過 50 格時它那包不寫入，開槍的人那包照樣生效；伺服器已經沒燈泡時這種封包不記 log。判斷在 `activated` 改道裡做一次（`parse` 裡第一個 helper 呼叫，只在燈存在時執行）；判斷時出例外就當成不在附近（記 `anomalies`）。

**手術**：`SyncCustomLightSettingsPacket.parse` 頭部 `MdcLightSettingsGuard.begin(connection)`（HeadCall slot 2），唯一 `GETFIELD activated`（javap offset 35，緊接 `setActivated`）改道 `activated(packet)`（FieldGetRedirect），九個 `IsoLightSwitch` setter（`setCanBeModified`、`setUseBatteryDirect`、`setHasBattery`、`setBulbItemRaw` 兩處、`setPower`、`setDelta`、`setPrimaryR`／`G`／`B`）1:1 改道同名 helper（新 ClassPatch，命中 12）。helper 放 `zombie.network.packets` 才能直讀封包的 package-private 欄位；`processServer`、`write`、`processClient` 不動。

console（每個被擋的封包一行，每 10 秒最多 20 行；值與伺服器相同的欄位不算，電量差 0.01 以內不算（伺服器扣電後才同步，客戶端的電量會略落後），燈泡改成沒有的封包裡被擋的 `activated` 也不算（上面晚到的打燈封包）；`outOfRange=true` 表示連線上沒有玩家在 50 格內，`players=` 是連線上各玩家的位置）：

```text
[MinidoracatJavaPatch][LightSettingsGuard] refused fields=<被擋欄位，逗號分隔> outOfRange=<true|false> connectionPlayers=<onlineID>:<名稱> at=<x>,<y>,<z> players=<x>,<y>,<z>[|…] refused=<n> suppressed=<n> anomalies=<n>.
```

**驗收**：上線後開槍打燈、裝卸燈泡與電池、改燈色、開關燈照常；出現 `refused` 行時看 `fields=` 與位置。

**kill switch**：`-Dmdc.lightSettingsCheck=0|off`，需重啟。

**部署**：manifest 新增 `zombie/network/packets/MdcLightSettingsGuard.class` 與 patched `zombie/network/packets/SyncCustomLightSettingsPacket.class`（161 → 163 個 class）。

**守門與驗證**：
- SmokeCheck：上游指紋——`parse` 九個 setter 各恰 1 次（`setBulbItemRaw` 2 次）、`setPrimaryB` 是最後一個呼叫、唯一 `activated` 讀取緊接 `setActivated`，`write` 與 `processClient` 讀封包的 `activated`，`processServer` 先轉發再 `processClient`；合法來源清冊——全 jar 呼叫 `syncCustomizedSettings` 的只有 `CombatManager.shootPlacedItems` 與 `IsoLightSwitch` 自己 6 處（多了新呼叫點＝重驗合法來源）；手術後頭部 `aload_2; begin`、其餘只有改道，指令與 frames 不變，類別其他方法不變；每個 setter helper 恰一次呼叫原 setter，`activated` 只寫封包欄位。
- `LightSettingsGuardTest`（`build.ps1` [9zw/10]，on、off、vanilla 三個 JVM，自驗 argv、開關與封包類別來源；vanilla 的 classpath 不含 dist，跑 jar 原版 `parse`）：客戶端那盞燈用真 `write` 產生 wire，伺服器那盞燈走真 `parse`，轉發內容用同一封包的真 `write` 解回來比對，只有找燈的 `NetObject` 換成替身。三種模式都照原版：打掉燈泡（燈泡變 null、其餘不變）、關燈；客戶端電量落後 0.005 時 on 留伺服器值且不記 log；旁觀者晚到的打燈封包（伺服器燈已關、沒燈泡，封包仍是開的）on 不重新開燈、不記 log；上一包讀到一半截斷後，下一包合法打燈不記上一包的欄位。每個欄位都改、燈泡換成另一種、只有開燈：on 伺服器狀態不變、轉發伺服器值、`switchLight` 參數是伺服器的，每包記一行 log；off 與 vanilla 照收（負對照）。距離：x、y 各正負方向差 51 的連線打燈或關燈，on 伺服器狀態不變、各記一行 `outOfRange=true`（含玩家位置），off 與 vanilla 照收；遠方旁觀者晚到的打燈封包 on 不改、不記 log；每軸剛好 50（含對角、差 3 層）、同連線一遠一近，三種模式都照收；燈沒有格子、判距離丟例外時 on 不接受並記 `anomalies`。

**退場**：官方在伺服器端驗證這個封包的客戶端欄位，或改成只由伺服器送出時撤刀。

**2026-11-10 42.22.2 對版**：`SyncCustomLightSettingsPacket` 逐方法與 42.21 相同，手術與命中（12）不變，保留。合法來源變了：`CombatManager.shootPlacedItems` 第三個參數改成 `isLocalShooter`（`IsoBulletTracerEffects` 以射擊者的 `isLocal()` 設定），只有開槍的人本機才把燈泡設成 null 並送這個封包，旁觀者重播曳光不再送；上面「看到這發子彈的其他客戶端」那幾種情況（晚到的打燈封包、遠方旁觀者被擋）在 42.22 不會再出現，相關的 log 規則只是不再觸發，程式不改。SmokeCheck 的合法來源清冊改成新簽名 `shootPlacedItems(IsoGridSquare,Vector3,Z)Z`。`LightSettingsGuardTest` on／off／vanilla 綠。

---

### 2026-12-15 42.23.0 對版（退役）

**官方已修，退役**（PR #4）。42.23.0 的 `SyncCustomLightSettingsPacket.parse` 只讀欄位、不再呼叫任何 `IsoLightSwitch` setter；`processServer` 只處理「拔掉非房間燈的燈泡」一種請求，量送封包連線上玩家到燈的距離，超出原版的相關範圍就交給反作弊、不套用，範圍內才由伺服器自己拔掉燈泡，轉發的是伺服器那份物件。客戶端送來的其他欄位一律不採用，比 W82 更嚴（W82 另放行關燈）；距離門檻用原版自己的相關範圍，不再另外收緊。`MdcLightSettingsGuard`、`LightSettingsGuardTest` 與 SmokeCheck 的 W82 斷言一併刪除。復活：`git checkout b34dd13 -- patcher/game/zombie/network/packets/MdcLightSettingsGuard.java patcher/tests/light-settings-guard`，再回填 PatchConfig／SmokeCheck／build.ps1。

<a id="2cr"></a>
## 2cr. 玩家視線只走視窗內的物件（W83，server，預設 observe）

伺服器上 `ServerLOS.updateLOS` 在 status 為 `ReadyInLOS`／`ReadyInMain` 時把 PlayerData 設成 `BusyInMain`，呼叫 `IsoPlayer.updateLOS()`，結束後設回 `ReadyInMain`，所以除了 LOS 執行緒正在算的空檔，每位玩家幾乎每幀跑一次。`updateLOS` 每次走完整份 `IsoCell.getObjectList()`，對每個角色（殭屍、玩家、動物，不論遠近）做 4 次 `Type.tryCastTo`、`ServerLOS.isCouldSee`（內含 `findData` 對全部玩家的線性掃描）、`isAsleep`、`getDetectionRange`。51–55 人的晚峰 60 份 thread dump 中，它的 self 佔 13.3%、排第一，8 份樣本全落在這段逐物件前段判斷，沒有一份落在近處的遊戲邏輯；成本約為玩家數 × 物件數。

**等價論證**：伺服器上 `couldSee` 只可能在 PlayerData 的 96×96×`LosUtil.sizeZ` 視窗內成立（`isCouldSee` 對 `px-48`、`py-48`、`pz-sizeZ/2` 做整數視窗判斷，界外直接回 false）。視窗外的物件在原版迴圈裡只做純讀取與伺服器 no-op：`setTargetAlpha`、`setAlpha`、`setAlphaAndTarget` 在 `GameServer.server` 時開頭就 return，`getTargetAlpha(int)` 回 1，`TestZombieSpotPlayer`／`TestIfSeen` 只在 `couldSee` 為 true 時呼叫，`close` 計數沒有人讀，伺服器上 `canSee` 恆等於 `couldSee`，所以 `getDetectionRange` 的值不影響任何分支。physics 物件、車輛與 `current == null` 的物件原版本來就 continue。本刀不碰迴圈本體，只把迴圈的迭代器換成過濾迭代器：底層仍是原版 HashSet 迭代器，被略過的元素也經底層 `next()` 取出，所以順序與 `ConcurrentModificationException` 的時間點相同（中途改清單時原版在下一個 `next()` 丟，過濾迭代器在略過途中的那次 `next()` 丟，兩者之間沒有任何副作用；改的是最後一個元素時兩邊都正常結束）。判斷順序：不是 `IsoMovingObject`（含 null）放行、讓原版照樣丟例外；physics 與車輛略過；自己放行；沒有格子略過；格子在視窗內放行（交回原版判斷，看不看得見照舊），否則略過。判斷在上一個元素處理完、這個元素處理前做，與原版讀這些欄位的時間點相同。

**啟用條件**（任一不符就回原版迭代器並計入 fallback）：在伺服器主執行緒（`GameServer.mainThread`）；`getCell` 記下的玩家與 cell 在 `iterator` 取用時還在，且傳進來的 Set 就是那個 cell 的 `getObjectList()`；`ServerLOS.playersMain` 裡第一筆 `player == p` 的 PlayerData 存在（與 `findData` 同序）且 status 是 `BusyInMain`（`OpenWindowState`、`CloseWindowState` 等其他呼叫來源都不是）。PlayerData 是 private nested class，欄位以反射在 class init 時取一次；反射失敗就一律回原版並在首次生效行記 `reflect=fail(…)`。LOS 執行緒只處理 `WaitingInLOS` 的 PlayerData，`BusyInMain` 期間不寫 `px`／`py`／`pz`，視窗在建立迭代器時算一次。

**手術**：`IsoPlayer.updateLOS()V` 內唯一 `invokevirtual IsoPlayer.getCell()`（javap offset 128）改道 `PlayerLosFilter.getCell(IsoPlayer)`（記下待用玩家），唯一 `invokeinterface Set.iterator()`（offset 134，5→3 bytes，與 W10-C 的 `onServerPacket` 同形）改道 `PlayerLosFilter.iterator(Set)`（照建原版迭代器再決定包不包），128 到 134 之間是直線碼。新 ClassPatch，`expectedHits` 2；`IsoPlayer` 原本沒有 ClassPatch。helper 在 `zombie.mdc`（`PlayerLosFilter`、過濾用的 `PlayerLosFilter$Filter`、原版計時用的 `PlayerLosFilter$Plain`）。

**模式與 kill switch**：`-Dmdc.playerLosFilter=2|observe`（程式預設，未知值也是）、`1|on`、`0|off`，需重啟。observe 與 on 都對每次通過啟用條件的呼叫抽樣：helper 自己的 xorshift64* 亂數（主執行緒單寫，種子是開機時的 `nanoTime`）取 0–63，抽到 0 做**比對**（全部放行，對每個本來會因視窗而略過的物件呼叫原版 `ServerLOS.isCouldSee`，必須是 false），抽到 1 做**原版計時**（全部放行、不判斷、不比對，只量迴圈時間），其餘 on 過濾、observe 直接回傳原版迭代器本身（不包裝）。不用呼叫序號取餘數：玩家數固定、`ServerLOS.updateLOS` 照固定順序輪流時，序號 &63 會讓某些位置的玩家永遠抽不到比對（64 人時永遠只比對同一位，其他 63 位永遠抽不到；50 人時第 0、2、4… 偶數位置的一半玩家永遠抽不到）；隨機抽樣下每位玩家每次呼叫的機率都是 1/64。`-Dmdc.playerLosFilter.seed` 只給測試重現抽樣用，正式服不設。所以 observe 的行為就是原版，額外成本只有每次呼叫一次 `getCell` 記錄、一次 `playersMain` 掃描（與原版一次 `findData` 同量級，原版是每個物件一次）與一次亂數，以及約 1/64 呼叫的比對裡多出的 `isCouldSee`，可以忽略；on 約 1/64 的呼叫做原版計時不過濾，用這點收益換到同一場、同負載下的原版迴圈時間。`0|off` 完全不經過濾、不計數、不記 log。比對發現不一致（mismatch）就本次啟動永久停用、回原版迭代器，並記一行玩家、PlayerData 位置與物件座標。

console（首次生效一行、每 5 分鐘一行 beat、停用時一行）：

```text
[MinidoracatJavaPatch][PlayerLosFilter] 首次生效（-Dmdc.playerLosFilter=0|off 停用、1|on 過濾、2|observe 只抽樣（程式預設）；每次呼叫各以 1/64 隨機抽比對、原版計時；reflect=ok）mode=observe calls=1 …
[MinidoracatJavaPatch][PlayerLosFilter] beat mode=<on|observe> calls=<n> engaged=<n> fallback[notBusy=<n> noData=<n> reflect=<n> thread=<n>] objAvg=<n> keepAvg=<n> skipAvg=<n> loopUsAvg=<過濾>/<原版計時>/<比對> audits=<n> plains=<n> mismatches=<n> disabled=<true|false> anomalies=<n>
[MinidoracatJavaPatch][PlayerLosFilter] 停用（本次啟動改回原版迭代器）：視窗外物件 isCouldSee=true player=<帳號>/<onlineID> px=<n> py=<n> pz=<n> obj=<類別>@<x>,<y>,<z>
```

`calls` 是主執行緒上 `iterator` 的呼叫次數，`engaged` 是通過啟用條件、抽過一次亂數的次數；`audits`、`plains` 是比對與原版計時的次數（各約 `engaged/64`）。`objAvg`／`keepAvg`／`skipAvg` 是每次迴圈走過、放行、略過的元素數，只用過濾與比對的迴圈算（比對那次是「本來會」放行／略過），原版計時的迴圈不算；放行比例 f＝`keepAvg/objAvg`（研究估 2–10%）。`loopUsAvg` 是從建立迭代器到 `hasNext()` 回 false 的平均微秒，三段依序是：過濾的迴圈（observe 沒有，是 0）、原版計時的迴圈（就是原版 `updateLOS` 迴圈在同一場、同負載下的時間）、比對的迴圈（全部放行再加比對的 `isCouldSee`，比原版重）。`fallback[thread]` 是非主執行緒呼叫。

**部署與驗收**：manifest 新增 `zombie/mdc/PlayerLosFilter.class`、`zombie/mdc/PlayerLosFilter$Filter.class`、`zombie/mdc/PlayerLosFilter$Plain.class` 與 patched `zombie/characters/IsoPlayer.class`（164 → 168 個 class）。第一晚用程式預設 observe：確認首次生效行 `reflect=ok`、`engaged` 隨玩家數成長，記下晚峰的 f 與 `loopUsAvg` 第二段（原版迴圈時間）。切 `-Dmdc.playerLosFilter=on`（下一次重啟生效，改 JVM 參數要同步兩份 json）的條件：observe 期間 `mismatches=0`、`anomalies=0`，而且本機實機 horde E2E（javapatch-e2e horde-mp 迴圈，殭屍 aggro 與 `ZombieControl` 封包和原版一致）通過。切 on 之後比較同一行的第一段（過濾）與第二段（原版計時）：第一段要明顯低於第二段；晚峰 thread dump 的 `IsoPlayer.updateLOS` 樣本比例應從約 13% 降到 3% 以下，fps 拿同時段對照。`disabled=true` 或 `mismatches>0` 就照停用行的座標查，不再切 on。

**不處理**：`getDetectionRange` 在伺服器略過（研究的刀 2，刀 1 上線後收益不到 0.5 ms）；`ServerLOS.findData` 在 `isCouldSee`、`doServerZombieLOS`、`IsoDeadBody` 等其他呼叫點的線性掃描；客戶端與非 `BusyInMain` 的呼叫來源一律照原版。每幀快照加空間網格（刀 3）見下方小節。

**守門與驗證**：
- SmokeCheck：原版前提——`updateLOS` 恰 1 個 `getCell`、1 個 `Set.iterator`，`aload_0→getCell→getObjectList→iterator→astore 9` 直線、迭代器只存 slot 9 一次且每個 `aload 9` 緊接 `hasNext`／`next`；**原版本體 SHA 鎖**（去 debug 的 methodText SHA-256，沿用 W31／W73 寫法）鎖住視窗外物件在原版迴圈裡實際會到達的 33 個方法：`IsoPlayer.updateLOS()`、`ServerLOS.isCouldSee`／`findData`／`updateLOS(IsoPlayer)`、`IsoObject.getCell`、`IsoCell.getObjectList`、`IsoMovingObject.getX/Y/Z`／`getCurrentSquare`、`IsoUtils.DistanceTo`、`Type.tryCastTo`、`IsoPlayer.isSeeEveryone`／`getAttachedAnimals`／`getPlayerIndex`、`IsoGameCharacter.isAsleep`／`getDetectionRange` 與它呼叫的 `getWornItemsHearingMultiplier`、`CharacterTraits.get`、`Stats.get`、`IsoZombie.isReanimatedForGrappleOnly`、`IGrappleableWrapper.getGrappledBy`（default method）、`IsoGameCharacter.getWrappedGrappleable`（兩個簽章）、`BaseGrappleable.getGrappledBy`、`ServerOptions.getInstance`、`BooleanConfigOption.getValue`、`IsoObject.setAlpha(IF)`／`setTargetAlpha(IF)`／`setAlphaAndTarget(IF)`／`setAlphaAndTarget(F)`／`getTargetAlpha(I)`／`getTargetAlpha()`，任一變了就紅（印出實際 SHA，但要先重新分析，不是改值讓它變綠）；負對照在記憶體裡的原版 `updateLOS` 迴圈頭插一筆 `putfield ticksSinceSeenZombie`，呼叫集合照舊相同、SHA 鎖必須變紅。迴圈本體（slot 9 之後到迴圈出口）66 個呼叫的多重集合保留為診斷；伺服器路徑 `couldSee` 只來自 `ServerLOS.isCouldSee(this, current)`，slot 21（canSee）其餘 3 次寫入只在 `bClient`／`!bServer` 守衛下；`isCouldSee` 指紋（`findData` 1 次、`bipush 48`／`96` 各 2、`LosUtil.sizeZ` 2 次且第一個接 `iconst_2; idiv`、`visible` 為 `[[[Z`）；PlayerData 欄位型別、`BusyInMain` 存在、`playersMain` 是 ArrayList、`findData` 取第一筆；`ServerLOS.updateLOS` 在 `player.updateLOS()` 前後設 `BusyInMain`／`ReadyInMain`、全 jar 只有它讀 `BusyInMain`，`px`／`py`／`pz` 只在 `LOSThread.calcLOS` 寫、`calcLOS` 只在 `WaitingInLOS` 時呼叫；`setTargetAlpha`／`setAlpha` 頭部 server guard、`getTargetAlpha(int)` server 回 1、`setAlphaAndTarget`／`getTargetAlpha()` 只轉呼叫兩參數版；**覆寫普查**：全 jar `IsoObject` 子類（objectList 裡的物件都在內）對上述讀取與 alpha 方法、`getGrappledBy`、`getWrappedGrappleable`、`getWornItemsHearingMultiplier` 共 19 個方法的宣告者與 42.21 相同（`IsoDeadBody` 也宣告 `getWrappedGrappleable`，但 grapple-only 分支只對 `IsoZombie` 呼叫 `getGrappledBy`），`BaseGrappleable` 子類不覆寫 `getGrappledBy`，`ServerOptions$BooleanServerOption` 直接繼承 `BooleanConfigOption` 且它與子類不覆寫 `getValue`（負對照：多一個覆寫 `setTargetAlpha(IF)` 的 `IsoZombie` 子類，普查必須變紅）；`getX/Y/Z`、`getCurrentSquare`、`IsoCell.getObjectList` 是純欄位讀取。手術後只有兩個呼叫同形改道、`IsoPlayer` 其餘方法不變（W91 的命中點 `updateInternal2`、W94 的命中點 `postupdateInternal` 除外，分別由 [2cz](#2cz)、[2dc](#2dc) 鎖住）；helper 先建原版迭代器、`Filter.hasNext` 只經底層 `hasNext`／`next` 取元素，`Plain` 的 `hasNext`／`next` 各只委派底層同名方法一次、不碰 `ServerLOS`。
- `PlayerLosFilterTest`（`build.ps1` [9zx/10]，vanilla、observe、on、off、violation、phase50、phase64 七個 JVM，全部帶 `-XX:hashCode=2`（identity hash 固定，兩個 JVM 的 HashSet 迭代順序相同）與 `-XX:-OmitStackTraceInFastThrow`，手術後的六個另帶 `-Dmdc.playerLosFilter.seed=83`，測試用同一個 xorshift64* 照種子重算每次抽到什麼）：vanilla 的 classpath 不含 dist，跑 jar 原版 `updateLOS` 把每次呼叫寫成一行 trace，observe／on／off 跑 dist 手術後的版本、同一批世界逐行比對 1,105 次呼叫：例外類別與訊息、`TestZombieSpotPlayer`／`spotted` 呼叫序列、spottedList／lastSpotted、viewer 與 stats 的全部基本型別欄位、每個物件的全部基本型別欄位、GameTime 倍率。世界涵蓋視窗四邊 ±1 格與 z 上下界、自己、physics、車輛、沒有格子、grapple-only、玩家、動物（含牽著的）、survivor、睡著、PlayerData 重複（同一位玩家兩筆：第一筆是真的視窗與 visible，第二筆視窗移開 300 格、visible 另一份全 false，所以取到第二筆就會略過看得見的目標；另有第一筆不是 `BusyInMain`、第二筆是的情況，必須 fallback notBusy）／缺少、status 不是 `BusyInMain`、`TestZombieSpotPlayer` 中加入元素／移除正在處理的元素／移除別的元素（CME，含被改的是最後一個元素）、null 與非 `IsoMovingObject` 元素、非主執行緒。替身只在出口：viewer 覆寫 `TestZombieSpotPlayer` 記錄（殭屍不往下呼叫，`IsoZombie` 是 final，真的 `spotted`／`ZombieControl` 要完整世界與網路）與 `getDetectionRange`（真的要 traits 與穿戴物品；伺服器上不影響分支），玩家與動物目標覆寫 `spotted` 記錄；測試 JVM 建不起 `SandboxOptions`（`isFakeDead`）與殭屍的 `StateMachineComponent`，所以同樓層 7 格內的殭屍一律 ghost、殭屍不設 target，近處分支裡 `ticksSinceSeenZombie` 那段與 music 的 target 分支沒有走到（它們都在視窗內，本刀原樣放行）。observe、on、off 都與原版逐行相同，notBusy／noData／thread 三種 fallback 都走過；observe 與 on 的 `audits`、`plains` 等於照種子重算的精確值（`engaged=899` 時 18 與 12），亂數狀態與測試的副本同步，`mismatches=0`，比對有實際呼叫 `isCouldSee`；off 計數全 0、不記 log。另外直接呼叫 `getCell`／`iterator` 640 次（視窗內外各 8 個殭屍），逐次照種子預測並驗證：原版計時那 15 次拿到 `Plain`、走完全部元素且 `isCouldSee` 計數不變，比對那 10 次對 8 個視窗外各呼叫一次，其餘 615 次 observe 拿到的就是原版迭代器本身（同一個物件）、on 拿到只交出自己與視窗內 8 個的過濾迭代器。violation（on）：`TestZombieSpotPlayer` 中把 PlayerData 往 +x 挪 30 格，讓建立迭代器時在視窗外的殭屍變成看得見；照種子預測，在看到漂移下的原版計時與過濾之前抽到比對的 5 次不漂移（零 mismatch），過濾的 244 次它被略過（前提被破壞時 on 與原版不同），1 次原版計時全部放行、原版處理到它但不比對，第 251 次是漂移下的第一次比對：全部放行、原版處理到它並記 mismatch、本次啟動停用、停用行帶玩家與座標，之後同樣的漂移下回到原版。phase50／phase64（on）：50 或 64 位玩家各有自己的 PlayerData，每輪照固定順序各跑一次 `updateLOS`，只有第 4 位（50 人）或第 5 位（64 人）在迴圈中漂移——舊的「序號 &63」抽樣在這兩個位置永遠抽不到比對；隨機抽樣下分別在第 164 輪與第 87 輪抓到並停用，停用行是那一位，其間其他玩家被比對 133 次與 83 次、零 mismatch。另外以 8 個手改的 helper（視窗 x 上下界、y 上界、z 上下界各縮一格，略過自己，略過 null，PlayerData 取最後一筆）跑 on，全部與原版不同（差 3–782 行）；跑 observe 時行為仍是原版（差 0），5 個視窗界 mutant 由比對抓到 mismatch，略過自己與略過 null 不影響 observe（observe 從不過濾、比對時全部放行），取最後一筆在 observe 下行為也是原版，這次的比對沒有落在重複 PlayerData 的呼叫上。

**退場**：官方讓伺服器的 `updateLOS` 只走視窗內的物件（或有空間索引）時撤刀；SmokeCheck 的原版本體 SHA 鎖、覆寫普查或 `isCouldSee` 指紋變紅時先重新分析等價，不改 SHA 讓它變綠。

### 2026-11-10 42.22.2 對版

`updateLOS` 本體有變，重估後保留並換釘：迴圈前 `lastNumChasingZombies`／`numChasingZombies` 兩筆寫入改在 `!GameServer.server` 守衛下（伺服器不再寫）；迴圈內只有「看得到的殭屍」分支裡 music 統計四段的區塊排列對調（moving／not-moving 判定與寫入欄位不變）。`getCell` 與 `Set.iterator` 兩個改道點、迭代器 slot 9、迴圈呼叫多重集合（66 個）都不變，視窗外物件到達的路徑不變。SmokeCheck 33 個 SHA 鎖只有 `updateLOS` 漂移，換成 42.22.2 值（42.21 `854e9828…` → `4dda69b3…`），其餘 32 個未變；負對照照舊。`PlayerLosFilterTest` 七組態（vanilla 寫 trace，observe／on／off／violation／phase50／phase64 逐行比對）在 42.22.2 測試 jar 上通過。同一個 `IsoPlayer` ClassPatch 的 W91／W94 另由各自領域對版。

### 刀 3：每幀快照＋空間網格（2026-11-27，`-Dmdc.playerLosGrid`，預設 observe）

刀 1 只省掉視窗外物件在迴圈本體裡的成本，迭代器本身仍要對整份清單逐件 `next()` 與判斷，成本仍是玩家數 × 物件數。刀 3 讓每位玩家只看自己視窗附近的物件：每幀第一次通過啟用條件的呼叫建一份快照，之後同一幀的每位玩家都用它。快照依 objectList 的迭代順序給每個元素編索引，有格子的 `IsoMovingObject` 依格子座標放進 16 格網格（physics 與車輛原版本來就略過，不放進網格），非 `IsoMovingObject`（含 null）、沒有格子、座標超出索引範圍的放進「每次都看」；網格是 `格x<<42|格y<<21|索引` 的 long 排序陣列，查一欄格子做一次二分搜尋。快照有效的條件是同一個 objectList、同一幀（`MovingObjectUpdateScheduler.getFrameCounter()`）、清單的加入次數與大小都沒變；版本計數共用 W47 的 `AnimalLosIndex.ObjectSet`（`addCount`＋大小，任何移除或加入都改得到），objectList 不是它（例如 `-Dmdc.animalLosIndex=off`）就停用網格並記一行。on 時不抽樣的呼叫：候選＝視窗四周各外擴 `MARGIN`＝32 格涵蓋的網格＋每次都看＋玩家自己，依索引排序去重，逐件套用刀 1 同一個判斷，交給原版迴圈的序列與刀 1 逐件相同、順序相同；清單在迴圈中被改時，照原版迭代器的時間點丟 `ConcurrentModificationException`（改的是最後一個元素時兩邊都正常結束）。唯一假設：物件從建快照到這次呼叫移動不超過 32 格（同一幀內各玩家的 `updateLOS` 之間）。

**比對與 kill switch**：刀 1 的 1/64 比對與 1/64 原版計時不變；比對那一次另外收集一次候選，確認刀 1 放行的每個物件都在候選裡。缺一件就是 MARGIN 假設被破壞：on 本次啟動停用網格、改回刀 1 過濾器，observe 只計數（各記第一次一行），兩者都記類別與從快照到現在的位移，不記玩家。快照索引與物件對不上（理論上不會）也停用網格並計入 `anomalies`。網格停用或刀 1 永久停用後，下一次呼叫就放掉快照（static 欄位不再握住物件與玩家參照）。`-Dmdc.playerLosGrid=2|observe`（預設，未知值也是）、`1|on`、`0|off`，需重啟；只在 `-Dmdc.playerLosFilter=on` 時有作用，刀 1 不是 on 時一律 off。observe 的成本是每幀一次快照，加上 1/64 呼叫的候選收集；`off` 不建快照、不計數。

```text
[MinidoracatJavaPatch][PlayerLosFilter] beat … anomalies=<n> grid=<off|disabled|on|observe> snapshots=<n> snapUsAvg=<n> candAvg=<n> gridLoops=<n> gridLoopUsAvg=<n> gridMismatches=<n>
[MinidoracatJavaPatch][PlayerLosFilter] 網格停用（本次啟動改回刀 1 過濾器）：視窗內物件不在網格候選裡 obj=<類別> moved=<dx>,<dy> margin=32
[MinidoracatJavaPatch][PlayerLosFilter] 網格比對不一致（observe 只計數，之後不再記）：視窗內物件不在網格候選裡 obj=<類別> moved=<dx>,<dy> margin=32
```

`snapshots`／`snapUsAvg` 是建快照的次數與平均微秒；`candAvg` 是每次收集的平均候選數（含比對那次）；`gridLoops`／`gridLoopUsAvg` 在 on 是網格迴圈的次數與從建立迭代器到 `hasNext()` 回 false 的平均微秒（可直接和 `loopUsAvg` 第二段的原版計時比），在 observe 是比對那次收集候選的次數與時間；grid on 時刀 1 的過濾迴圈（`loopUsAvg` 第一段）正常是 0，`objAvg`／`keepAvg`／`skipAvg` 只剩比對那次的迴圈。手術點不變（`expectedHits` 仍是 2），只多一個 helper `zombie/mdc/PlayerLosFilter$Grid.class`；SmokeCheck 的 W83 契約不變（`iterator` 第一個呼叫仍是 `Set.iterator`）。

**上線順序**：先用預設 observe（刀 1 已 on 才有作用），看晚峰 beat 的 `gridMismatches=0`、`anomalies=0`，記下 `candAvg`、`snapUsAvg` 與 `loopUsAvg` 第二段；都正常再問服主切 `-Dmdc.playerLosGrid=on`。`gridMismatches` 不是 0 就先照記錄行的位移查清楚（傳送、載具高速移動等），不切 on。切 on 之後比 `gridLoopUsAvg` 與 `loopUsAvg` 第二段，晚峰 thread dump 的 `IsoPlayer.updateLOS` 比例應再下降。

**驗證**：`PlayerLosFilterTest` 新增 grid-off、grid-observe、grid-on 三個 JVM（都帶 `-Dmdc.playerLosFilter=on`；原本的 on 組態就是預設 grid observe），測試世界的 objectList 換成 W47 的 `ObjectSet`（迭代順序與 HashSet 相同），同一批 1,105 次呼叫照樣和 jar 原版 trace 逐行比對（含迴圈中改清單的 CME）。另外直接呼叫 `getCell`／`iterator`，照同一種子預測每次抽籤，把交出的序列和測試裡獨立重寫的刀 1 判斷逐件比對：null、非 `IsoMovingObject`、physics、車輛、自己；快照後同一幀從視窗外 20 格移進視窗（不重建也照樣交出）；快照時沒有格子、之後在視窗內拿到格子；objectList 加入、移除、同大小換成員各重建一次；換幀重建一次；PlayerData 落後 200 格使玩家自己在候選網格外；候選平均數低於清單的三分之一；最後同一幀移動 280 格：grid on 在比對前會漏掉它，第一次比對抓到（`gridMismatches=1`）並停用、之後序列等於刀 1、不再建快照，停用行不含玩家名；grid observe 序列始終等於刀 1、每次比對各計一次、只記一行；grid off 網格計數全 0。

---

<a id="2cs"></a>
## 2cs. 鄰居 chunk 的血跡逐筆掃描（W84，client，預設 on；client 包 0.2.11）

**症狀**（2026-10-28 正式服約 48 人、屍潮打完後，不開 `-debug` 的 client 錄 JFR）：主執行緒樣本裡 `FBORenderCell.renderOneLevel_Blood` 佔 4.6–9.4%（兩段錄影，21648 與 52952 個樣本），屍潮越大越高。

**根因**（javap 對 42.21.0 jar `e1a69eb7`）：
- `renderOneLevel`（重畫一個 chunk 的一層）呼叫 6 參數的 `renderOneLevel_Blood(chunk, z, minX, minY, maxX, maxY)` 一次畫自己的血跡，再呼叫 4 參數版 8 次。4 參數版取得一個鄰居 chunk，用「本 chunk 的範圍往外 1 格」呼叫 6 參數版，把鄰居跨過交界的血跡也畫進這一塊。
- 6 參數版逐筆讀 `chunk.floorBloodSplatsFade`（`ArrayList`）與 `chunk.floorBloodSplats`（`BoundedQueue`，上限 1000），用 `chunk 原點 + splat.x`（float）判斷在不在範圍內，再照 `IsoChunk.renderByIndex` 抽稀、看格子有沒有被遮、畫出。fade 清單的血跡每畫一次 fade 減一，減到 0 就移出清單。
- 鄰居呼叫的範圍只有靠交界那一條，卻照樣讀整份清單。屍潮後每個 chunk 都有上千筆，每次重畫都被自己和 8 個鄰居各讀一次。52952 個樣本那段的細分：自己的呼叫 4.29%（畫血跡 2.39%、遮擋判斷 0.80%、掃描約 0.8%），鄰居呼叫 5.10%（掃描約 3.2%、畫血跡 1.11%）。
- 同一段 JFR 裡 `ArrayList.grow` 也有 2–4%，但那是取樣歸錯 frame：頂端 frame 全是 `grow@52`（`anewarray`，只有從沒配置過的空清單才走到，方法內的分類清單每次都重用），這條路徑的配置樣本只有 7 筆、3.15 MB，鄰居呼叫幾乎不加元素，grow 樣本卻一樣多。成本在逐筆讀血跡物件。

**手術**：helper `zombie/mdc/BloodSplatIndex`。
- `IsoChunk` 兩個建構子（和 W57 同一個 ClassPatch）：`floorBloodSplats` 的 `new BoundedQueue(1000)` 與 `floorBloodSplatsFade` 的 `new ArrayList()` 在 PUTFIELD 前交給 `wrapQueue`／`wrapFade`，換成子類 `SplatQueue`／`FadeList`。子類用原版的實作，只在會改內容的方法多記一次變動（`BoundedQueue` 的 `add`、`removeFirst`、`remove`、`clear`；`ArrayList` 用 `modCount` 加上 `set` 的次數），並帶 8 個方向（東、西、南、北與四個角）的候選索引。`replaceAll`、`sort`、`removeAll`、`retainAll`、`subList`、`reversed` 沒辦法便宜地確認內容，用過的清單之後一律照原版掃描（jar 裡沒有人呼叫，只防 MOD）。
- 6 參數 `renderOneLevel_Blood`：方法頭呼叫 `enter(chunk, minX, minY, maxX, maxY)`；方法內 6 個 `ArrayList.get`、3 個 `ArrayList.size`、`BoundedQueue.size` 與 `BoundedQueue.get` 改道，共 12 個命中點。範圍是鄰居靠交界的那一條時，第一次 `size()` 取這個方向的候選（清單變過就先重建索引），之後這兩份清單的 `size()` 回候選數、`get(i)` 回第 i 個候選。方法內暫存的分類清單與自己那一次呼叫照原版。
- 原版的範圍判斷、抽稀、遮擋、畫法、fade 遞減與移出，照樣對每一個候選執行；候選照原清單的順序。

**為什麼和原版逐筆相同**：
- 候選包含原版會留下的每一筆。血跡的 x、y 在 0 到 8 之間（`IsoFloorBloodSplat` 只在建構子與 `load` 寫座標，SmokeCheck 釘住）。以西邊的鄰居為例（交界在鄰居的東緣）：範圍是 `minX = cx + 7`（cx 是鄰居 chunk 的原點），原版留下 `cx + x ≥ minX` 的血跡；索引的東緣候選收 `!(x < 6.5f)` 的血跡。`|cx| < 2^22` 時 `cx + 6.5` 是精確的 float，float 加法又是單調的，所以 `x < 6.5` 時 `cx + x ≤ cx + 6.5 < cx + 7`，原版一定不收。西緣、南緣、北緣用 `x > 1.5`、`y` 同理，四個角取兩邊的交集。座標超過 `2^22`、或範圍不是鄰居靠交界的那一條時，照原版。
- 候選以外的血跡原版不畫，也不碰它的 fade；候選照原順序，原版判斷逐筆照做。所以畫出的血跡、順序、顏色、淡出，以及每幀之後兩份清單的內容都和原版相同。
- 邊距用 6.5 與 1.5，不用 7 與 1：x 約 19200 的 chunk，`cx + 6.9999` 會捨入成 `cx + 7`，原版照畫。行為測試的邊距突變在第 0 幀就抓到這個差異。

**執行時比對**：每 256 次鄰居呼叫抽 1 次，照原版算式把整份清單掃一次，確認原版會留下的每一筆都在候選裡、候選遞增而且都在清單內。不一致時在 console 記一行 `candidate mismatch`，本次啟動之後全部照原版。第一個呼叫的執行緒以外的呼叫也照原版。

**kill switch**：`-Dmdc.bloodSplatIndex=off`（或 `0`）不換清單、不改道，和原版相同，需重啟；`verify` 每一次都比對。第一次呼叫時在 console.txt 記一行 `[MinidoracatJavaPatch][BloodSplatIndex] active mode=on sampleEvery=256`，之後最多每 5 分鐘一行計數（`neighborCalls`、`visited`／`scanned`、`rebuilds`、`sampled`、`mismatches`、`fallback`、`disabled`）。

**不處理**：
- 自己那一次呼叫（4.29%）：要畫的就是整份清單，沒有可以省的掃描；畫血跡本身和 `isBlackedOutBuildingSquare` 照原版。
- fade 清單每移出一筆，下一次鄰居呼叫就整份重建索引（沒有做增量維護）：重建一次約等於原版掃描一次，只在清單變動後發生。
- `client-fixes-compat`：PZ_Optimization 也換 `FBORenderCell` 與 `IsoChunk`，相容版不含 W84。

**守門與驗證**：
- Patcher：`IsoChunk` 兩個建構子各 2 個 PUTFIELD，`FBORenderCell` 6 參數方法 12 個命中點。
- SmokeCheck（standard、lowmem）：存在理由與等價性前提——兩個多載的原版文字以 SHA 釘住（jar 換版轉紅就重核邊距證明）；`IsoFloorBloodSplat` 的 `x`、`y` 只在建構子與 `load` 寫，`load` 全 jar 只有 `IsoChunk.LoadFromDiskOrBufferInternal` 對前一行 `new` 出來、還沒放進清單的物件呼叫一次；兩份清單只在兩個建構子建立；`BoundedQueue` 整類以 SHA 釘住，會改內容的方法都被 `SplatQueue` 覆寫；`FadeList` 覆寫的方法清單完整。手術後文字只有預期的改道，`FBORenderCell` 與 `IsoChunk` 其他方法不變。
- LoadCheck：helper 的七個簽名。
- `BloodSplatIndexBehaviorTest`（standard、lowmem 各跑 on、verify、off）：隔離的 class loader 載入 jar 原版與手術後的 `FBORenderCell`，替身記下每一次 `renderBloodSplat`。兩組 4×4 chunk（一組在 x 約 19200）跑 30 幀，每幀加減血跡、讓 fade 到期，再照原版的順序重畫，座標含 6.9999、1.0001 這類邊界值。三個模式的 499840 次 `renderBloodSplat`（型別、座標、顏色、淡出）與每幀之後的兩份清單都和原版逐筆相同，`blood-digest` 也相同；on 模式鄰居呼叫只讀約 16% 的血跡（1705749／10578282）。突變對照：清空東邊的候選時，不抽樣的比對抓到不同；抽樣時偵測到並停用，畫出的結果和原版相同。只換內容的寫入：把 fade 清單中間的 8 筆換成貼東緣的血跡，`set` 與 `listIterator().set` 之後索引重建、`subList().set` 與換到一半拋出的 `replaceAll` 之後這份清單改回原版掃描，畫出都和原版相同；把 `set` 的計數扣回去（負對照）時，on 畫得和原版不同、verify 偵測到並停用。另一條執行緒插在主執行緒讀候選的途中時，它拿到整份清單，主執行緒接著讀到的仍是同一批候選。

**量測**（本機 SP，`--no-debug --exclusive`，E2E 情境 `blood-sp`：起點周圍 9×9 個 chunk 各灑 1100 筆血跡，每 tick 輪流讓 9 個 chunk 的第 0 層重畫，GameProfiler 錄 20 秒；同一個裝了 client 包的遊戲複本，on 與 kill switch off 交錯各 3 輪）：每重畫一層的 `Blood` span 中位數 off 0.222 ms（0.213–0.246）、on 0.198 ms（0.198–0.211），少 11%，三組交錯的每一組都是 on 較低；每幀合計 off 0.616 ms、on 0.550 ms。幀時間中位數 off 3.85 ms、on 3.90 ms，差異在輪次之間的雜訊內。這個情境的血跡都在 CPU 快取裡（同樣 81 個 chunk 反覆重畫），省下的時間除以少讀的筆數，每筆只約 3 ns，所以本機省得不多；正式服的 JFR 裡鄰居掃描佔主執行緒約 3.2%，實際省多少要上線後用同樣的 JFR 再量。沒裝 client 包的複本（原版）兩輪是 0.286 ms（0.278–0.293），但那兩輪連無關的 `GameWindow.logic` 也高 12%（複本裡其他 client 修補的差別），所以不拿來比。

**退場**：官方讓鄰居呼叫只讀靠交界的血跡（或改用空間索引）時撤刀；兩個多載的 SHA 轉紅時，先重核邊距證明再決定。

---

### 2026-11-10 42.22.2 對版

`FBORenderCell.renderOneLevel_Blood`（6 個參數）逐指令未變，SmokeCheck 的 SHA 釘選通過，W84 摘要比對在 42.22.2 測試 jar 下照舊一致，原樣保留。

<a id="2ct"></a>
## 2ct. 只把動物附近的載具送進 native 尋路（W85，server，預設 observe）

**症狀**（W81 v2.1 上線後的晚峰，見 [2cp](#2cp)）：50–56 人時每次重建 `rb` 約 13.9 s，尋路執行緒又回到 busy 95–99%。同一分鐘內，前一週期不到 20 次呼叫的重建只要 0.6–0.9 s、不隨人數升高，60 次以上的要 4.4–13.9 s，所以重建成本主要是「兩次重建之間的搜尋留下來的狀態」，不是 native 裡的 chunk 數。

**原因**：native 在搜尋第一次碰到某個載具 cluster 時懶建立它的可見圖（載具角點、障礙頂點），圖要到下一次重建才釋放；釋放時對圖上每個節點在全域 square→Node map 裡從頭線性找，成本約為圖節點數 × map 大小。原版不退避的動物失敗搜尋沒有步數上限，會走完整片相連的世界，把沿路碰到的遠處車的圖都建起來。本機實驗（家族庫 `pathfind-vehicles-mp`，25 隻家畜、每分鐘 600–740 次呼叫、失敗約 59%）：沒車 `rb` 14–29 ms、`nr` 9–12 ms；牧場旁 20 輛 `rb` 21 ms（同沒車）；遠處 300 輛 `rb` 547 ms、`nr` 51 ms；同樣 300 輛但目標都走得到（失敗 1%）`rbMin` 15 ms。chunk 數四組相同。

**native 事實**（42.21 `libPZPathFind64.so` objdump，與 42.20.4 反編譯一致）：`World::removeVehicle(int)` 與 `World::teleportVehicle` 在載具樹裡找不到這個 id 就直接返回（沒有例外、沒有寫入）；但兩個 JNI 入口（`removeVehicle`、`teleportVehicle`）呼叫完都無條件設全域 dirty 旗標（`PolygonalMap2::instance+0x80`），下一次 `findPath` 就重建。`World::addVehicle` 遇到已存在的 id 時插入失敗、保留舊的那一筆（新配置的 `Vehicle` 不釋放）。Java 端原版 `PathfindNative.removeVehicle` 不看有沒有狀態：先丟掉 `vehicleState`（有的話），只要 `PathfindNativeThread.instance` 存在就送 `VehicleRemoveTask`，所以對從沒送進 native 的車呼叫原版 remove 也會觸發一次重建；本刀對沒送過的車不呼叫原版 remove。

**手術**（同形 1:1 改道，receiver 前置；新 helper `zombie/pathfind/nativeCode/MdcPathfindVehicleScope`）：
- `BaseVehicle.scriptReloaded(Z)V` 的 `PathfindNative.removeVehicle`（javap offset 236）緊接 `addVehicle`（243）、`addToWorld(Z)V` 的 `addVehicle`（159）、`removeFromWorld()V` 的 `removeVehicle`（362）→ `MdcPathfindVehicleScope.addVehicle／removeVehicle(PathfindNative, BaseVehicle)`。四處的 receiver 都是 `getstatic PathfindNative.instance`。併在 W3-4 既有的 `BaseVehicle` ClassPatch（`expectedHits` 2／1／1）。
- `PathfindNative.checkUseNativeCode()V` 啟動迴圈唯一的 `this.addVehicle`（offset 228）→ 同一個 `addVehicle` helper；`updateMain()V` 唯一的 `IsoCell.getVehicles()`（offset 42）→ `getVehicles(IsoCell)`：先跑主執行緒的範圍更新器，再回傳原版同一個 Set。`PathfindNative` 原本沒有 ClassPatch（新 ClassPatch，`expectedHits` 1／1）。原版 `updateMain` 迴圈對 `vehicleState.get` 為 null 的車本來就不送 `updateVehicle`，所以沒送進 native 的車不會有 `VehicleUpdateTask`（也就不會呼叫 native `teleportVehicle`）。
- helper 的 `addVehicle`／`removeVehicle` 各只有一處呼叫原版同名方法：要送就照原版呼叫一次，不送就不呼叫。排隊的背景呼叫由主執行緒在 helper 另一處（排空佇列）照同一套規則呼叫原版。

**模式**：`-Dmdc.pathfindVehicleScope=2|observe`（程式預設，未知值也是）、`1|on`、`0|off`，需重啟。
- `off`：全部照原版轉送，不計數、不記 log。
- `observe`：全部照原版轉送；主執行緒記下送進 native 的車（＝原版 `vehicleState` 的 key），每秒建一次動物格網（量成本），每 60 秒一行 M2 欄位。
- `on`：車只在離活著、在世界上的動物 R 格內才送進 native；範圍外的放進延後集合，不送任何任務。更新器約每秒一次（在 `updateMain` 裡，每幀只比一次 `nanoTime`）：延後的車進入範圍就照原版 `addVehicle`，送過的車離開遲滯半徑就照原版 `removeVehicle`。沒送過的車（延後的，或從沒經過 helper 加入的）被移除不送任務；被重新加入（`scriptReloaded` 的 remove＋add）時 remove 不送、add 照範圍重新判斷；送過的車重新加入時用離開半徑判斷，在 R 到 1.5R 之間不會因此被拿掉。開服第一次更新前送來的車先延後，第一次更新再補送範圍內的。

**非主執行緒**：原版 `DebugOptions` 的 `Threading.World`（預設 false）設成 true 時，`IsoWorld` 會在 worker 執行 `VehiclesDB2.updateMain` → `addToWorld`，這是背景呼叫的真實來源。helper 的簿記只在伺服器主執行緒（`GameServer.mainThread`），背景呼叫計 `offThread`、照發生順序排進一個 `ConcurrentLinkedQueue`（同 W75 `IsoObjectRemoveDefer` 的做法），主執行緒是唯一的消費者，下一次進 helper 或跑更新器時先依序排空：
- `on`：背景呼叫一律排隊、現在不呼叫原版，不論是否已回原版、是否已停止簿記。排空時照主執行緒當下的模式處理：還沒回原版就套和主執行緒呼叫同一套規則（含 remove＋add 的連續性），回原版之後全部送、停止簿記之後照原版送，需要時在主執行緒呼叫原版。所以 on 時所有 native 載具呼叫都在主執行緒、照背景發生的順序，最多晚一幀；回原版或停止簿記只在兩筆之間切換，背景執行緒永遠不直接呼叫原版，不會和主執行緒的補送交錯。
- 排空途中一筆出錯（例如範圍查詢丟例外）時只記下錯誤，這一筆照原版送完後才回原版或停止簿記，再照 FIFO 處理後面的筆數；回原版本身不消費佇列，不會重入排空、讓後面的 remove 跑到前面的 add 之前。
- `observe`：照原版時機在背景直接呼叫原版，佇列只用來讓主執行緒同步簿記（`vehNative` 含背景送的與移除的）。
- `GameServer.mainThread` 還是 null 時的呼叫照原版轉送、不簿記；on 在第一次更新時回原版（`noMainThread`）。

**原版自己的重複 add**：`addToWorld` → `createPhysics` → `OnSpawnVehicleStart` 的 `ProfessionVehicles.CheckSwap` 會同步呼叫 `scriptReloaded`，原版因此對同一輛車送出 remove→add→add，native 收到重複 id、漏一個 `Vehicle` 配置。observe 照原版保留這個序列（行為測試逐筆比對）；on 的 remove 是沒送過的車不送、兩個 add 照範圍判斷，不會比原版更糟。

**不支援執行中切換 `Pathfind.UseNativeCode`**：`PathfindNative.stop`／`checkUseNativeCode` 切換時本刀的靜態集合不會重設。專用伺服器上這個選項本來就不會在執行中切換（`IsoWorld.init` 讀值早於 `DebugOptions` 載入），正常關機會結束 JVM，不會跨啟動累積。

**範圍與遲滯**：`-Dmdc.pathfindVehicleScopeR=<格>`，需重啟；未設 64，8–1024 照用，其他值與無法解析落回 64。距離用 chunk（8×8 格）的 Chebyshev 距離算：車所在 chunk 與最近的動物所在 chunk 相差不超過 ceil(R/8) 個 chunk 就進入，超過 ceil(1.5R/8) 才離開（R=64：進入 8、離開 12 個 chunk）。R 格內（Chebyshev）的車一定落在 ceil(R/8) 個 chunk 內，所以 chunk 粒度只會多送、不會漏送。動物來源是 `IsoCell.getObjectList()` 裡 `isDead()` 為 false 的 `IsoAnimal`：`AnimalInstanceManager` 雖然只有動物，但含不在世界上的動物，也漏掉從雞舍載入的動物（伺服器上從未登記 onlineID，見 [2bx](#2bx)），不能當範圍的依據。成本：每次更新走一次物件清單（把動物 chunk 去重、放進邊長 max(ceil(1.5R/8), 12) 個 chunk 的格網）與一次載具清單；每輛車看周圍 3×3 格，在每格裡**線性**走那格的動物 chunk，所以比對次數是「載具數 × 附近格子的動物 chunk 數」，動物很集中（一格裡上百個 chunk）時不是 O(物件＋載具)。每 60 秒的 beat 另外排序三次聯集區間（`scopeChunks`）並數已載入 chunk，這一行自己的耗時記在 `beatUs`。

**自動回原版**（on，本次啟動永久，記一行 log）：W74 探針看到任何非動物的尋路請求者（`player`、`aggroZombie`、`zombie` 或 `other`）、helper 任何例外、`GameServer.mainThread` 還是 null 時有呼叫，或探針被關掉（`-Dmdc.pathfindProbe=0|off`，看不到請求者，從開服就照原版）。回原版時把延後集合裡還在世界上（`isRemovedFromWorld()` 為 false）的車各照原版 `addVehicle` 一次，之後全部照原版轉送；還在排隊的背景呼叫之後由主執行緒照順序全部送（補送之後的 remove＋add 照原版順序生效，不會重複 add）。helper 例外時這一筆照原版送完才回原版，之後停止簿記。探針在尋路執行緒、每個請求呼叫 native `findPath` **之前**寫一個 volatile 欄位，主執行緒每次 `updateMain` 讀一次。**這是保險，不是屏障**：第一個非動物請求，以及補送的車真正套用到 native 之前（等主執行緒下一次 `updateMain`、正在跑的搜尋或重建、之後 W81 的開閘）的後續請求，仍在少了延後載具的世界裡搜尋，可能規劃出穿過那些車的路徑，碰撞後由原版重新尋路。家族 MOD 的 Lua 沒有在伺服器端讓殭屍或 NPC 尋路（`pathToLocation`、`PathFindBehavior2` 等只有客戶端的玩家動作），正式服使用中的 146 個 Workshop MOD 也沒有（grep 過），W74 的 beat 裡非動物類別一直是 0；這條是給之後的 MOD 或改版用的。

console（首次生效一行、每 60 秒一行 beat、回原版或例外各一行）：

```text
[MinidoracatJavaPatch][PathfindVehicleScope] 首次生效 mode=<observe|on|off> R=64（進入 8 chunk、離開 12 chunk；-Dmdc.pathfindVehicleScope=<原始值>、-Dmdc.pathfindVehicleScopeR=<原始值>）；每 60 秒一行
[MinidoracatJavaPatch][PathfindVehicleScope] beat sec=60.0 mode=<observe|on> animals=<n> animalChunks=<n> scopeChunks@32/64/96=<n>/<n>/<n> loadedChunks=<n> vehicles=<n> vehNearAnimals@32/64/96=<n>/<n>/<n> vehNative=<n> [deferred=<n> enter=<n> leave=<n> adds=<n> removes=<n> skipAdd=<n> skipRemove=<n> fallback=<0|1(原因)>] scopeUsAvg=<µs> scopeUsMax=<µs> offThread=<n> anomalies=<n> beatUs=<µs>
[MinidoracatJavaPatch][PathfindVehicleScope] 回原版（<nonAnimal:類別|noMainThread|probeOff|exception@…>）：補送 <n> 輛延後的載具；本次啟動之後全部照原版轉送
```

欄位（M2 觀測，observe 與 on 都有；方括號那段只有 on）：`animals` 是活著、在世界上的動物數，`animalChunks` 是牠們所在的相異 chunk 數；`scopeChunks@32/64/96` 是每個動物 chunk 各自 ±4／±8／±12 個 chunk 方塊的聯集面積（chunk 數，含沒載入的 chunk，是上界）；`loadedChunks` 是 `ServerMap.loadedCells` 裡已載入 cell 的非空 chunk 數；`vehicles` 是 `IsoCell.getVehicles()` 的車數，`vehNearAnimals@32/64/96` 是其中離最近動物 chunk 不超過 4／8／12 個 chunk 的車數；`vehNative` 是經 helper 送進 native、還沒移除的車數（等於原版 `vehicleState` 的大小，含非主執行緒送的與移除的，在主執行緒排空佇列後同步）。`f_chunk(R) ≈ scopeChunks@R ÷ loadedChunks`、`f_veh(R) ≈ vehNearAnimals@R ÷ vehicles` 是研究要的比例：on 能省多少看 f_veh。`deferred` 是目前延後的車數；`enter`／`leave` 是更新器補送／拿掉的次數；`adds`／`removes` 是 helper 送給原版的 add／remove 次數（含更新器，不含回原版時的補送）；`skipAdd`／`skipRemove` 是沒送的 add／remove。`scopeUsAvg`／`scopeUsMax` 是每次更新的主執行緒耗時（on：建格網＋比對所有車；observe 只建格網，所以 on 的值較大）。`offThread` 是非主執行緒呼叫 helper 的累計次數（只計數，不回原版）；`beatUs` 是組這一行 beat 本身的主執行緒耗時（含三次 `scopeChunks` 排序與數已載入 chunk）。`enter` 以後都是這 60 秒的值，`deferred`、`vehNative`、`offThread`、`anomalies` 是現值或累計。

**行為差異（on）**：範圍外的車不在 native 世界裡，動物的路徑規劃看不到它。車在動物進入 R 格內之後要等一段時間才進 native：更新器的取樣等待（約 1 秒）、native 正在跑的搜尋或重建（正式服 50 人以上一次重建約 14 秒）、之後 W81 的開閘排程，三段相加沒有硬上限；開車進動物範圍的車也一樣。這段過渡空窗裡，即使車已在範圍內，動物仍可能規劃出穿過它的路徑，碰撞後由原版 `walkingOnTheSpot` 判失敗再重找；範圍外的車則一直看不到。只影響伺服器端尋路（目前只有動物），client 不用伺服器的 native 世界，不會 desync。

**本機量測**（2026-10-29，家族庫 `pathfind-vehicles-mp` 的 `cars=both`：牧場旁 20 輛＋離牧場 40–73 格 300 輛，25 隻家畜每 1.5 秒換目標、失敗約 58–59%，`-Dmdc.pathfindGateMs=3000`；三種設定交錯各跑 2 輪、每輪 10 個 beat）：observe `rb` 462–489 ms、`nr` 40–41 ms、busy 47–48%；on（R=64）`rb` 269–307 ms、`nr` 32–34 ms、busy 38–40%，因為這個情境的「遠處」車有 165–256 輛落在 64 格內（`vehNative` 211–263）；on（R=32）`rb` 19–21 ms、`nr` 10.2 ms、busy 13%，`vehNative` 20（只剩牧場旁的車），和只放牧場旁 20 輛時的 21 ms／11.5 ms 相同。三種設定的失敗率都是 58–59%，每分鐘呼叫 630–750 次（on 較多：同樣的需求排得完）；`scopeUsAvg` observe 約 10 µs、on 60–68 µs（320 輛車）；`anomalies`、`fallback` 都是 0。收益取決於 R 內的車有多少，正式服要先看 observe 的 `vehNearAnimals`。

**部署**：manifest 新增 `zombie/pathfind/nativeCode/MdcPathfindVehicleScope.class`、`zombie/pathfind/nativeCode/MdcPathfindVehicleScope$Op.class`（背景呼叫的佇列項目）與 patched `zombie/pathfind/nativeCode/PathfindNative.class`，`BaseVehicle.class`、`MdcPathfindProbe.class`、`PatchInfo.class` 換新（168 → 171 個 class）。第一晚用程式預設 observe：確認首次生效行、beat 行出現、`anomalies=0`，記下晚峰的 `vehNearAnimals@64 ÷ vehicles`（f_veh）、`vehNative` 與 `scopeUsMax`。f_veh 明顯小於 1 才值得切 `-Dmdc.pathfindVehicleScope=on`（改 JVM 參數要同步兩份 json，下一次重啟生效）；切了之後對照 W74 的 `rbGap` 第三桶、`nr`、busy、`waitMs` 與 `fail`。回退：`off`，需重啟。

**不處理**：只把動物附近的 chunk 送進 native（研究的主方案：起點不在 native 會讓請求全部失敗，風險與工程量較高，等這刀的數據）；動物失敗退避；搜尋步數上限與重建觸發條件（native 寫死，Java 端做不到）。

**守門與驗證**：
- SmokeCheck：原版前提——全 jar `PathfindNative.addVehicle(BaseVehicle)` 恰 3 處（`BaseVehicle.scriptReloaded`、`addToWorld`、`PathfindNative.checkUseNativeCode` 各 1）、`removeVehicle` 恰 2 處（`scriptReloaded`、`removeFromWorld` 各 1），`BaseVehicle` 的四處 receiver 是 `PathfindNative.instance`、參數是 `this`，`scriptReloaded` 先 remove 緊接 add；`updateMain` 恰 1 個 `IsoCell.getVehicles`（緊接 `Set.iterator`）、1 個 `vehicleState` 讀取、1 個 `updateVehicle`，`vehicleState.get` 的結果是 null 或 `VehicleState.check()` 為 false 都跳到同一個標籤、略過 `updateVehicle`；**原版本體 SHA 鎖**（去 debug 的 methodText SHA-256，同 W73／W83）鎖 `PathfindNative.addVehicle` 與 `removeVehicle`，各有負對照（把本體第一個 null 判斷反過來，SHA 鎖必須變紅）。手術後五個 add／remove 與 `getVehicles` 同形改道，其餘指令與 frames 不變（`checkUseNativeCode` 自己的 `getVehicles` 不動），`BaseVehicle` 其餘方法（W3-4、W19、W64 的三個方法除外）與 `PathfindNative` 其餘方法不變；helper 的 add／remove 各只有一處呼叫原版同名方法、`getVehicles` 第一個呼叫就是原版 `IsoCell.getVehicles`。
- `MdcPathfindVehicleScopeTest`（`build.ps1` [9zy/10]，observe（出貨組態，另帶亂碼 R 驗證落回 64）、off、on、on＋探針 off、on-throw、on-thread、on-race、on-reenter 八個 JVM，自驗 argv 與開關）：替身 native 只覆寫 `addVehicle`／`removeVehicle`／`findPath` 記序列（沒有 JNI），車是 allocateInstance 的原版 `BaseVehicle`（座標用反射寫），動物是 `IsoAnimal` 子類別。同一串呼叫：啟動迴圈（4 輛，第一次更新前）、第一次更新、遲滯（距離 10、12 不移除，13 在 1 秒內不動、過了才移除，回到 10 不加、8 才加）、沒送過的車重新加入、送過的車在 11 重新加入、新車在 11、移除沒送過與送過的車、`CheckSwap` 的 remove→add→add、經真探針 `findPath` 的非動物請求（驗證探針在 native `findPath` 被呼叫時已經記下）、非主執行緒的 add 與移除送過的車、回原版之後的移動與新車。observe、off 送到替身的 18 筆序列與原版逐筆相同（含原版自己的 remove→add→add 與背景執行緒上的兩筆）；on＋探針 off 順序也相同，只是背景兩筆改在主執行緒下一次更新送；on 的序列、延後集合、計數逐項比對，回原版時補送延後的車各一次。observe 的 `vehNative` 等於原版 `vehicleState` 該有的集合（含背景送的、不含背景移除的），beat 欄位與暴力列舉相同（`scopeChunks` 有重疊的聯集、死掉的動物與 objectList 裡的車不算、未載入 cell 的 chunk 不算）；off 零計數零 log。on-throw：更新器讀動物座標丟例外時補送延後的車一次、之後停止簿記並照原版轉送；on-thread：背景呼叫不直接呼叫原版、排進佇列，主執行緒排空時照同一套規則決定——延後的車在背景重新加入兩筆都不送、仍延後；背景移除送過的車由主執行緒送 remove、沒有回原版；背景移除延後的車不送；之後回原版只補送一次（不重複 add）、略過已離開世界的；回原版之後背景 add 仍排隊、由主執行緒送並簿記。on-race：回原版補送延後車 A 時（替身 native 的回呼裡）背景執行緒對另一輛延後車 V 做 remove＋add，native 對 V 沒有重複 add、最後 V 在 native 一次。on-reenter：佇列依序 ADD(V)、REMOVE(V)，第一次範圍查詢丟例外，照順序送 add V 再 remove V、最後 native 沒有 V，之後回原版並停止簿記。on-thread 的 (a)–(e) 與 observe／on 的背景移除、`CheckSwap`、探針時序斷言在 31579af 上都會失敗；on-race、on-reenter、on-thread (e) 與 on／on＋探針 off 的背景呼叫斷言在 d1a0a15 上會失敗（on-race 實際收到 `remove V@bg, add V@bg, add V`，on-reenter 收到 `remove V, add V`）。參數解析：模式（`0`／`off`／`OFF`／`1`／`on`／` On `／`2`／`observe`／null／亂碼）、R（null、8、1024、7、1025、-64、亂碼、空字串、前後空白）、chunk 換算（R=64／60／32／8 的進入與離開半徑）。

**退場**：官方讓 native 只為搜尋範圍附近的載具建可見圖、或重建時不再線性搜尋全域 map 時撤刀；SmokeCheck 的呼叫點普查或 `addVehicle`／`removeVehicle` 本體 SHA 鎖變紅時先重新分析，不改斷言讓它變綠。

**2026-11-10 42.22.2 對版**：保留。`BaseVehicle.addToWorld(Z)` 只在開頭多一行 `abandonReattachSeconds = 0`，`PathfindNative.addVehicle` 改道點語境不變；`scriptReloaded`、`removeFromWorld`、`PathfindNative.checkUseNativeCode`／`updateMain` 逐指令相同。`MdcPathfindVehicleScopeTest` 八個模式通過。

---

<a id="2cu"></a>
## 2cu. 世界地圖可見性索引（W86，server，預設 observe）

**成本**：伺服器主迴圈每秒一次（`sendWorldMapPlayerPositionLimiter`，`UpdateLimit(1000)`）呼叫 `GameServer.sendWorldMapPlayerPosition()`，對每條連線、每位玩家跑 `shouldSendWorldMapPlayerPosition`。`MapRemotePlayerVisibility=2`（FACTION_ONLY）時，沒有 SeeWorldMap 能力的連線對每位活著、fully connected、不是自己的玩家，一定先跑 `isAnyPlayerInSameFaction` → `isInSameFaction` 的兩次 `Faction.getPlayerFaction(IsoPlayer)`（依序走訪整份 `Faction.factions`，每個派系比 owner 再逐一比成員），不同派系再跑 `isAnyPlayerInSameSafehouse` → `SafeHouse.isInSameSafehouse(String,String)`（iterator 走訪整份 `safehouseList`，每塊 `players.contains` 再 `owner.equals`）。成本約為連線數 × 玩家數 ×（派系名單總長 ×2 ＋ 安全屋名單總長）。本服晚峰（506 塊安全屋、塊內名單合計 3,426 筆、164 個派系、成員合計 336 筆；安全屋 MOD 一個 claim 最多 4 塊、每塊各存一份名單）在本機用真類別量，50 人一輪約 15.9 ms（以 `getPlayerFaction(String)` 量）；改量伺服器實際走的 `getPlayerFaction(IsoPlayer)`（每次比對都呼叫一次 `getUsername()`，javap offset 28／64）是 25–29 ms。整輪擠在同一幀，每秒一個尖峰。兩次晚峰 thread dump 的頂層 frame 都有 `isInSameSafehouse`／`playerAllowed`，比例和量測一致。

**做法**：這一輪第一次查詢時建兩張表：名字 → 所在安全屋的 bitset（位置＝`safehouseList` 的索引，owner 與每個字串成員各標一位），名字 → 依 `Faction.factions` 順序第一個 owner 或成員等於它的派系（依序 `putIfAbsent`，owner 先於成員）。之後 `isInSameSafehouse(a,b)` ＝ 兩個 bitset 有交集，`getPlayerFaction(p)` ＝ 查 `p.getUsername()`。表每輪重建、輪結束就清空（不留 `SafeHouse`／`Faction` 參照到下一輪），bitset 用池子重用。

**等價論證**：(1) 這一輪的呼叫圖（`shouldSend…` 的連線查詢、能力判斷、`ServerOptions` 讀值、`checkCanSeeClient`、派系／安全屋查詢、`startPacket`、`WorldMapRemotePlayers` 的條目複製、封包寫入與送出）不改 `safehouseList`、塊的名單與 owner、`Faction.factions` 與成員，也不觸發 Lua 事件；安全屋與派系只在主執行緒變動，所以輪內的快照等於每次查詢當下原版讀到的狀態。(2) 原版 `isInSameSafehouse(a,b)` ＝ 存在一塊 s 使 `allowed(s,a) && allowed(s,b)`，`allowed(s,n)` ＝ `players.contains(n) || owner.equals(n)`；n 不是 null 時 `contains` 用 `n.equals(e)`，null 與非字串元素都不會中，所以只標字串成員等價；結果只是布林值，走訪順序不影響。(3) 原版 `getPlayerFaction` 回「依清單順序第一個 owner 或成員等於名字」的派系，依序 `putIfAbsent` 得到同一個物件，`isInSameFaction` 比的是 `==`；玩家的名字是 null 時原版每個 `equals(null)` 都是 false、回 null，查表也回 null（計入 `fast`）。(4) `HashMap` 用 `hashCode`＋`equals`，和 `String.equals` 一樣區分大小寫、逐字元比對。(5) 原版會丟例外或語意可能不同的狀態一律交給原版重現：塊是 null 或非 `SafeHouse`、owner 或 `players` 是 null（這一輪安全屋全走原版）；派系清單是 null、派系是 null、owner 是 null、成員是 null 或非字串（這一輪派系全走原版）；安全屋查詢的名字是 null、派系查詢的玩家是 null、`Faction.factions` 在輪內被換成別的清單。on 的 1/256 抽樣與 observe 的逐次比對是最後防線。上面依賴的原版方法本體與這一輪的呼叫圖由 SmokeCheck 的 SHA 鎖釘住（見「守門與驗證」）。

**手術**（併在既有 `GameServer` ClassPatch，三個新 `MethodOps`，全是同形 `INVOKESTATIC` 改道，堆疊形狀與指令長度不變、frames 不動；新 helper `zombie/mdc/WorldMapVisibilityIndex`）：
- `main([Ljava/lang/String;)V` offset 4755 唯一的 `invokestatic GameServer.sendWorldMapPlayerPosition()V`（前面 `getstatic sendWorldMapPlayerPositionLimiter`→`UpdateLimit.Check()Z`→`ifeq`，後面 `goto`，被例外表 `4755 4758 4761 java/lang/Exception` 包住）→ `round()`，`expectedHits` 1。全 jar 只有這一處呼叫它。
- `isInSameFaction(IsoPlayer,IsoPlayer)Z` offset 1、6 的 `invokestatic Faction.getPlayerFaction(IsoPlayer)`（分別接 `astore_2`／`astore_3`）→ `getPlayerFaction(IsoPlayer)`，`expectedHits` 2。
- `isAnyPlayerInSameSafehouse(UdpConnection,IsoPlayer)Z` offset 29 的 `invokestatic SafeHouse.isInSameSafehouse(String,String)`（前面是兩個 `IsoPlayer.getUsername()`，後面 `ifeq`）→ `isInSameSafehouse(String,String)`，`expectedHits` 1。
- 兩個私有方法各只有一個呼叫點（`isAnyPlayerInSameFaction`、`shouldSendWorldMapPlayerPosition`），送（每秒一輪）與收（`receiveWorldMapPlayerPosition`，只在客戶端計數不符時來）兩條路徑都會進 helper。

**只在輪內、只在輪的執行緒**：`round()` 在呼叫原版前記下目前執行緒、結束（含原版丟例外）後清掉；例外照樣往外丟，由 `main` 原本的 catch 吞掉。查詢時沒有在輪內（`receiveWorldMapPlayerPosition` 或其他時機）記 `outsideRound`、不是輪的執行緒記 `offThread`，兩者都直接呼叫原版。表在輪內第一次查詢時才建，全是管理員或沒有可送對象的輪不建；建表本身丟例外（不該發生）就本次啟動停用。

**模式與 kill switch**：`-Dmdc.worldMapVisibilityIndex=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟。
- `observe`：每次查詢兩邊都算、回原版的值，逐次比對；分別累計原版查詢與索引（建表＋查表）的耗時，心跳印每輪平均／最大。用來在正式服拿到同一場、同負載下「原版每輪幾 ms、索引每輪幾 ms」的絕對值。
- `on`：查表；兩種查詢共用計數，每 256 次多跑一次原版比對。
- `off`：`round()` 只呼叫原版、不進輪，查詢全部直接呼叫原版；不計數、不記 log。
- 任何比對不一致（mismatch）就本次啟動永久停用，之後全走原版（`round()` 也不再進輪），記一行，只有種類（`safehouse`／`faction`）與計數，不記名字。停用後 beat 照樣每 5 分鐘一行（`disabled=true`），在原版那一輪跑完時印。

**上線順序**：先用程式預設 observe 跑一個晚峰，確認 log 沒有「停用（本次啟動改回原版）」那一行，beat 一直印到晚峰結束而且 `disabled=false`、`mismatches=0`、`anomalies=0`，記下 `vanillaUs` 與 `indexUs`；服主同意後改 JVM 參數 `-Dmdc.worldMapVisibilityIndex=on`（下一次重啟生效，改 JVM 參數要同步兩份 json）。切 on 之後 `roundUs` 應從 observe 的「原版＋索引」降到「索引＋1/256 比對」。緊急降級 `off`（需重啟），`build.ps1` [9zz/10] 每次建置都跑過 off 路徑。

console（首次生效一行、每 5 分鐘一行 beat、停用時一行；沒有名字）：

```text
[MinidoracatJavaPatch][WorldMapVisibilityIndex] 首次生效（-Dmdc.worldMapVisibilityIndex=0|off 停用、1|on 查表（每 256 次比對原版）、2|observe 兩邊都算回原版（程式預設））mode=observe rounds=1 …
[MinidoracatJavaPatch][WorldMapVisibilityIndex] beat mode=<on|observe> rounds=<n> queries[faction=<n> safehouse=<n>] fast=<n> fallback[outsideRound=<n> offThread=<n> null=<n> untrusted=<n> factionsSwapped=<n>] builds=<n> buildUs=<avg>/<max> roundUs=<avg>/<max> [vanillaUs=<avg>/<max> indexUs=<avg>/<max>] audits=<n> mismatches=<n> disabled=<true|false> anomalies=<n>
[MinidoracatJavaPatch][WorldMapVisibilityIndex] 停用（本次啟動改回原版）：kind=<safehouse|faction|build:例外類別> <同 beat 欄位>
```

欄位：`rounds` 是進輪的次數（每秒 1，停用後不再增加）；`queries` 是輪內、輪的執行緒上的兩種查詢次數，`fast` 是其中走表的次數（observe 是比對次數；派系查詢的玩家名字是 null 時查表回 null，也算在這裡）；`fallback` 的 `outsideRound`／`offThread` 是輪外與其他執行緒的查詢（直接原版、不算進 queries），`null` 是安全屋查詢的名字是 null 或派系查詢的玩家是 null，`untrusted` 是清單不可信的那一輪的查詢，`factionsSwapped` 是派系清單在輪內被換掉；`builds`／`buildUs` 是建表次數與每次耗時；`roundUs` 是整輪 `sendWorldMapPlayerPosition()`（含封包）的耗時；方括號那段只有 observe：每輪原版查詢合計耗時與索引（建表＋查表）合計耗時；`audits` 是比對次數（observe 每次、on 每 256 次）。

**本機量測**（2026-10-31，本機 Ryzen 9 9950X3D、JDK 25、ZGC；用正式服匿名化結構（只有整數 id 與名字長度）、真 `SafeHouse`／`Faction` 類別，直接呼叫 helper 的 `begin`／`end` 與兩個查詢入口，對照原版 `getPlayerFaction(IsoPlayer)`／`isInSameSafehouse`；每連線 1 個 slot，暖機 400 輪、量 300 輪，每輪斷言送出人數相同）：on 時 N＝32 原版中位 8.7 ms、helper 0.19 ms，N＝50 原版 25.3 ms、helper 0.35 ms（含每 256 次一次的原版比對，每輪約 28 次）。observe 一輪和原版在量測誤差內：N＝32 原版 9.4 ms／observe 9.2 ms，N＝50 原版 29.5 ms／observe 30.6 ms；心跳自己記到的每輪 `indexUs` 平均 0.30 ms（N＝32）／0.58 ms（N＝50）、`buildUs` 約 0.13 ms。正式服的實際數字等 observe 心跳。

**部署**：manifest 新增 `zombie/mdc/WorldMapVisibilityIndex.class`，`GameServer.class` 換新（171 → 172 個 class）。

**不處理**：`MapRemotePlayerVisibility` 改 4（ALL）可讓成本歸零，但所有人都會在地圖上看到所有人，是玩法決定（原版取 `values()[值-1]`：1＝NONE，一般玩家在地圖上看不到任何人；2＝FACTION_ONLY，本服現值；3＝FACTION_AND_VISIBLE_ONLY；4＝ALL）；`receiveWorldMapPlayerPosition` 的少量查詢照原版；安全屋 MOD 一個 claim 多塊各存一份名單、讓所有走訪 `safehouseList` 的原版程式一起放大，屬於 MOD 設計；`getConnectionFromPlayer`、`hasCapability`、`values()` 複製與封包寫入不在範圍。

**守門與驗證**：
- SmokeCheck：原版前提——全 jar `GameServer.sendWorldMapPlayerPosition()V` 只有 `GameServer.main` 呼叫 1 次，前面依序 `getstatic sendWorldMapPlayerPositionLimiter`、`UpdateLimit.Check()Z`、`ifeq`，後面 `goto`，恰被一個起點是它、終點是那個 `goto`、處理器 `astore 26` 的 `java/lang/Exception` 例外區塊包住；`isInSameFaction` 兩個 `getPlayerFaction` 前面是 `aload_0`／`aload_1`、後面 `astore_2`／`astore_3`；`isAnyPlayerInSameSafehouse` 唯一的 `isInSameSafehouse` 前面是 `aload_3→getUsername→aload_1→getUsername`、後面 `ifeq`；`GameServer` 全 class 恰 2 個 `getPlayerFaction(IsoPlayer)`、1 個 `isInSameSafehouse`，兩個私有方法各只有 1 個呼叫點。**原版本體 SHA 鎖**（去 debug 的 methodText SHA-256，同 W73／W83／W85，鎖 jar 原版）16 個方法：helper 重做的 `Faction.getPlayerFaction(IsoPlayer)`、`SafeHouse.isInSameSafehouse`、`SafeHouse.playerAllowed(String)`，helper 讀的 `SafeHouse.getOwner`／`getPlayers`／`getSafehouseList`、`Faction.getOwner`／`getPlayers`，原版每次比對都呼叫的 `IsoPlayer.getUsername()` 與它委派的 `getUsername(Boolean,Boolean)`，以及等價論證 (1) 依賴的這一輪呼叫圖 `GameServer.sendWorldMapPlayerPosition()`、`sendWorldMapPlayerPosition(UdpConnection)`（jar 原版，W59 的手術不影響）、`shouldSendWorldMapPlayerPosition`、`isAnyPlayerInSameFaction`、`isInSameFaction`、`isAnyPlayerInSameSafehouse`；每個鎖都有負對照（有條件跳轉的把第一個反過來，getter 把第一條指令換成 NOP，SHA 鎖必須變紅）。手術後同一套語境（只換被呼叫者）、原呼叫歸零、helper 呼叫各 1／2／1，三個方法的 methodText 除被替換的那一行外逐字相同（含例外表與 frames）；helper 契約：`round` 恰呼叫原版 1 次、只有 finally。
- `WorldMapVisibilityIndexTest`（`build.ps1` [9zz/10]，observe（出貨組態）、on、off 三個 JVM，帶 `-Xverify:all`，自驗 argv 與 MODE）：真 `SafeHouse`／`Faction`、真 `safehouseList`／`Faction.factions`。邊界資料：同名在 68 塊、非標記 owner 等於查詢名、只差大小寫的兩個名字、名單內重複名、空名單塊、第 70 塊（第二個 bitset word）；同名在兩個派系（第一個贏）、派系 0 的成員又是後面派系的 owner（原版回派系 0，「先放全部 owner 再放成員」會錯回後面那個）、owner 也列在成員、沒有成員的派系、只差大小寫的 owner、成員重複；不在任何地方的名字、null 名字、null 玩家。輪內 121 個有序名字對（含 null）安全屋逐值、11 個玩家派系逐參照等於原版，原版答案本身也釘住（避免全 false 假綠）；null 玩家兩邊都丟 NPE；經 dist 手術後的 `GameServer.isInSameFaction`／`isAnyPlayerInSameSafehouse`（反射呼叫）結果等於原版且真的進 helper（計數）；安全屋 owner 設 null、派系成員塞 null、派系成員塞非字串：這一輪那一種全走原版、與原版丟同一個例外類別，另一種照樣查表；安全屋名單塞非字串照樣查表且結果相同；`Faction.factions` 輪內被換掉回原版讀新清單；輪外改名單後回原版的新值；輪內改名單後其他執行緒的查詢看得到（走原版）；`round()` 讓原版 `sendWorldMapPlayerPosition()` 在輪內執行（替身 `udpEngine.connections` 記錄被讀時是否在輪內），原版丟例外照丟、輪照樣結束。**跨輪變動**：連續 5 輪 71 → 63（一個名字從第 3 塊移到最後一塊，words 2→1）→ 1（這一輪把 `Faction.factions` 順序反過來，同一個清單物件，B 第一個符合的派系從 0 變成 1）→ 65（名單順序打亂、派系順序恢復）→ 71 塊（名單與塊順序都打亂），每輪全部有序名字對與玩家都等於原版，原版答案本身在輪間確實改變（含 B 的派系），結束時派系恢復成原本的順序；抓 bitset 池重用時清零範圍、words 變動或派系表沒清空的錯。**原版負對照**：輪內把一個名字移出第 0 塊（實際不可能的輪內變動），on 的查表在停用前答錯 83 次、第 84 次的抽樣比對抓到（次數取決於前面累積的查詢數，斷言只要求 256 次內），`mismatches=1`、停用、之後都回原版的值，`round()` 不再進輪；observe 第一次查詢就抓到；停用後把心跳間隔設成已到期，下一輪原版跑完印一行 beat、帶 `disabled=true`。off 同一套全是原版的值、零計數、零 log。log 斷言：首次生效、停用、停用後的 beat 各恰一行，不含任何名字。另外用四個 helper mutant 確認新測試抓得到（不在 `build.ps1`）：拿掉 bitset 池的清零（跨輪 63／65／71 塊那三輪不符）、輪結束不清派系表（跨輪 1 塊那輪不符）、派系先放全部 owner（派系那條與跨輪全紅）、停用後不印心跳（心跳兩條紅）。

**退場**：官方讓世界地圖可見性改用索引、或不再每秒全表掃描時撤刀；SmokeCheck 的語境、呼叫點普查或原版本體 SHA 鎖變紅時先重新核對等價，不改斷言或 SHA 讓它變綠。

**2026-11-10 42.22.2 對版**：保留。`GameServer.main` 的 `sendWorldMapPlayerPosition()` 呼叫語境（`sendWorldMapPlayerPositionLimiter.Check()` 後、Exception 例外區塊內）不變；`isInSameFaction`、`isAnyPlayerInSameSafehouse` 逐指令相同。`WorldMapVisibilityIndexTest` 三個模式通過。

<a id="2cv"></a>
## 2cv. `Map=` 列了不存在的地圖資料夾時只略過那一項（W87，server，預設 on）

**事故**（2026-10-31）：一個地圖 MOD 更新時拿掉了 `Map=` 還列著的資料夾。下一次開服 console 先印 `skipping non-existent map folder media/maps/<名稱>`，接著 `invalid building metaID … while reading map_meta.bin` 16,116 行、`initSpawnBuildings: no room or building at …` 83 行（之前的場次都是 0）。排在缺的資料夾後面的 6 張地圖（含原版 Muldraugh）建築全部沒載入：原生開關不能用、燈是暗的、室內透視壞、靠 `square:getBuilding()` 的 MOD 失效；`map_meta.bin` 讀到的建築狀態找不到對象，下一次存檔就掉了。服主從 `Map=` 拿掉那一項並合併存檔才恢復，停服約 15 分鐘。

**原因**（javap 對 42.21.0 jar）：`IsoMetaGrid.CreateStep1` 照資料夾在 `Map=` 的序號建 `MapFiles`——offset 152 的 `iload 4`（迴圈計數）直接當 `MapFiles.<init>` 的 priority，資料夾不存在時只印一行就 `goto` 下一圈，那個序號沒有人用。`higherPriority300x300CellExists(priority, x, y)` 卻是 `for (i = 0; i < priority; i++) IsoLot.MapFiles.get(i).hasCell300(x, y)`，把 priority 當成 `IsoLot.MapFiles` 的索引；少了一項之後，後面每張地圖的 priority 都比自己的索引大 1，迴圈會走到自己，自己當然有這一格，於是 `MetaGridLoaderThread`（:2309-2315）把這張地圖每一棟建築都當成「被更高優先的地圖蓋住」略過（房間照放，建築與房間的 metaChunk 登記都沒有）。`CellLoader`、`LotHeader`、`ZoneGenerator` 也都把 priority 當索引。客戶端拿伺服器在握手時送來的同一份清單（`ConnectionDetails.writeGameMap` 寫 `GameServer.gameMap`，`ConnectToServerState.TestTCP` 收進 `GameClient.gameMap`），跑同一段 `CreateStep1`，所以兩邊一起壞。

**做法**：`CreateStep1` 在伺服器上拿到地圖清單時，先用原版同一個判斷（`ZomboidFileSystem.getDirectoryString("media/maps/<名稱>/")` 再 `isDirectory()`）找出不存在的資料夾、從清單拿掉，並把 `GameServer.gameMap` 換成剩下的清單（原版 `getLotDirectories` 剛把 `Core.gameMap` 設成它，一起換）。效果等於管理員把那一項從 `Map=` 拿掉：priority 回到等於索引，建築照常載入；之後連線的客戶端收到的清單也沒有那一項，原版程式算出同樣的 priority，**客戶端不用裝東西**。ini 不改，資料夾補回來後下一次開服照原樣。剩一項時清單寫成 `名稱;`：原版看到 `;` 才走「逐項切開」的分支，沒有分號會改走 map.info 的 `lots=` 遞迴，不存在 map.info 的地圖會拿到空清單。全部都不存在時照原版（沒有剩下的地圖可給）。

**手術**（併在 W66 既有的 `IsoMetaGrid` ClassPatch，新 helper `zombie/mdc/MapFolderGuard`）：`CreateStep1()V` offset 59 唯一的 `invokevirtual IsoMetaGrid.getLotDirectories()Ljava/util/ArrayList;`（前面 `aload_0`、後面 `astore_3`）同形改道 `MapFolderGuard.getLotDirectories(IsoMetaGrid)`，`expectedHits` 1，堆疊形狀與指令長度不變、frames 不動。helper 先照原版呼叫一次（在 try 外，例外照原版上拋），只有 `GameServer.server` 時才檢查；檢查本身丟例外就記一行、回原版清單。

**kill switch**：`-Dmdc.mapFolderGuard=0|off`：照原版保留缺的那一項，只印警告（需重啟）。`build.ps1` [9zza/10] 每次建置都跑過 off 路徑。

console（開服讀地圖時一行）：

```text
[MinidoracatJavaPatch][MapFolderGuard] Map= 的 <n> 個地圖資料夾都在
[MinidoracatJavaPatch][MapFolderGuard] Map= 有 <n> 個地圖資料夾不存在：media/maps/<名稱>/。已從伺服器與送給客戶端的地圖清單拿掉，其餘 <n> 張地圖照常載入建築（其中 <n> 張排在缺的資料夾後面，原版會漏載）。補回提供它的 MOD，或從 Map= 拿掉這一項。
[MinidoracatJavaPatch][MapFolderGuard] Map= 有 <n> 個地圖資料夾不存在：media/maps/<名稱>/。-Dmdc.mapFolderGuard=off，照原版保留：排在它後面的 <n> 張地圖建築不會載入。
```

有修補時原版的 `skipping non-existent map folder` 不會再出現（清單裡已經沒有那一項），管理員改看第二行。

**守門與驗證**：
- SmokeCheck：原版前提——`CreateStep1` 恰一個 `getLotDirectories()`（`aload_0` → 呼叫 → `astore_3`），`MapFiles` 建構子恰一個、priority 參數是 `iload 4`（`iinc 4 1` 的迴圈計數）；全 jar `GameServer.gameMap` 的讀者只有 `GameServer.main`（2）、`IsoMetaGrid.getLotDirectories`、`MapFiles.getLotDirectories`、`ConnectionDetails.writeGameMap`，寫者只有 `<clinit>` 與 `main`（新增讀者或之後再寫都轉紅）。手術後：只差那一個呼叫，其餘指令與 frames 相同；helper 恰呼叫原版一次、不在 try 內。**原版本體 SHA 鎖**（同 W86 做法，各配負對照）：`CreateStep1`（helper 照抄它的略過判斷）、`getLotDirectories()`（`;` 分支）、`higherPriority300x300CellExists`（存在理由；TIS 修掉時會紅＝重估撤刀）、`ConnectionDetails.writeGameMap`、`ConnectToServerState.TestTCP`。
- `MapFolderGuardTest`（`build.ps1` [9zza/10]，on（出貨組態）、off、jar 原版三個 JVM，自驗 argv、開關與 `IsoMetaGrid` 來源）：工作目錄建 Alpha（cell 0..2）、Bravo（cell 0..2 與 Alpha 重疊＋10..12 自己的）、Zulu（沒有 map.info）三張地圖，跑真 `ZomboidFileSystem.init()` 與真 `CreateStep1`（Zulu 讀不到 map.info，`MapFiles.load` 在建世界之前停下，`IsoLot.MapFiles` 留給測試看），再用真 `higherPriority300x300CellExists` 問 Bravo 的建築會不會被略過；伺服器跑完用真 `writeGameMap` 寫出清單，照 `TestTCP` 設成客戶端再跑一次真 `CreateStep1`。事故清單 `Alpha;缺;Bravo;Zulu`：on 伺服器與客戶端 priority 都是 0,1,2、Bravo 自己的 cell 不被略過、重疊的 cell 照原版讓 Alpha 優先、送出的清單沒有缺的那項、一行警告；off 與 jar 原版兩邊都是 0,2,3、Bravo 自己的 cell 被略過（負對照）。都在：三種模式相同、清單不動。只剩一項：送出 `Zulu;`。全部不存在：照原版。拿掉分號、不改 `GameServer.gameMap` 兩個 mutant 都會紅。
- 實機 E2E（`javapatch-e2e` 的 `map-folder-mp`；固定世界有 `map_meta.bin`，`Map=W87Missing;Muldraugh, KY`，玩家站進 Muldraugh 出生點的房子）：原版伺服器 `skipping` 1、`invalid building metaID` 9,491、`initSpawnBuildings: no room or building` 82，metagrid 只剩 665 棟建築、21 個出生點 0 個有房間＋建築，玩家那一格沒有建築；客戶端 metagrid 的出生點也只有 1 個有。兩層樓那間（10810,10037）客戶端那一格也沒有房間與建築：畫面左邊那面牆與門沒畫出來、檯燈不亮。修補版伺服器三種錯誤都是 0、一行 `[MapFolderGuard]` 警告，伺服器與客戶端都是 9,978 棟建築、21/21 個出生點、那一格的房間是 `livingroom`、有建築，客戶端屋內的牆照常畫、燈亮。平房那間（10911,10037）原版客戶端那一格另有一棟房間名是空字串的建築、室內看起來正常（推測是客戶端從封閉房間補出來的，沒追 Java），所以前後要看伺服器 log 與 metagrid，不能只看客戶端畫面。

**部署**：manifest 新增 `zombie/mdc/MapFolderGuard.class`，`IsoMetaGrid.class` 換新（172 → 173 個 class）。

**不處理**：已經因為這個 bug 存檔掉的建築狀態（`map_meta.bin`）與事故期間第一次生成、沒有房間就填了戰利品的 chunk，要停服另外修；缺的那張地圖自己若有建築，它們不在 metagrid，讀 `map_meta.bin` 時照原版記 `invalid building metaID` 後略過，下一次存檔就沒了，補回資料夾也找不回來（原版一樣），所以看到「不存在」那行要當急件補 MOD 或改 `Map=`；客戶端自己少了某個地圖資料夾（MOD 版本不一致）時客戶端照原版，伺服器管不到；單一地圖名稱（不含 `;`）的 `Map=` 走 map.info 遞迴，只收存在的地圖，不會有這個問題。存檔時寫進 `map_ver.bin` 的地圖字串（`Core.gameMap`）在缺資料夾的那幾場是濾過的清單，專用伺服器開服不讀它、以 ini 為準，只有把存檔拿去單機開時看得到；Steam 伺服器瀏覽器的地圖名在建世界之前就用 ini 的 `Map=` 設好，仍列著缺的那項。

**退場**：官方讓 priority 不算被略過的資料夾（或 `higherPriority300x300CellExists` 改用 priority 找對應的地圖）時撤刀；SmokeCheck 的語境、讀者清冊或原版本體 SHA 鎖變紅時先重新核對，不改斷言或 SHA 讓它變綠。

---

<a id="2cw"></a>
## 2cw. PVP=false 時玩家死亡不歸給玩家（W88，server，預設 on）

**原版缺陷**：`IsoGameCharacter.DoDeath` 只要死者的 `attackedBy` 是 `IsoPlayer`（並且在伺服器、死者是 `IsoPlayer`）就呼叫 `PVPLogTool.logKill`：pvp.txt 記 `[IMPORTANT] Kill: "A" … killed "B" …`，`AnnounceDeath=true` 時全服聊天公告 `Kill: "A" killed "B"`，`PVPLogToolChat=true` 時管理員頻道也一行，完全不看 `PVP` 選項。`attackedBy` 沒有時效，只會被下一個攻擊者蓋掉（非玩家角色受火傷時清成 null，玩家受火傷不清），伺服器上血量歸零時 `die()` 把它當凶手傳給 `Kill`。被車碰到時 `onHitByVehicle` 先把 `attackedBy` 設成那台車的網路控制者（駕駛，或推、碰那台車的人），之後才檢查 PVP；伺服器每個 tick 對遠端玩家跑這段碰撞，不寫 log。所以 `PVP=false` 的伺服器上，被隊友的車擦過、之後才失溫或餓死的玩家，會被公告成被隊友殺死。正式服（`PVP=false`）2026-11-01 一位玩家在暴風雪中失溫死亡（核心體溫 21.1 °C），全服聊天公告成被隊友擊殺；當時 pvp.txt 現存的 17 筆 Kill 行全是這種誤報，有的兩人相距 4,000 格。

**修補**：`PVP=false` 時，死者是非動物的玩家、`attackedBy` 是 `IsoPlayer` 的死亡改走原版的 non pvp 分支：user.txt 記 `user <名> died at (x,y,z) (non pvp)`，`AnnounceDeath=true` 時聊天公告 `<名> is dead.`，不寫 pvp.txt、不發管理員頻道。動物類別也繼承 `IsoPlayer`，`attackedBy` 是動物時一樣處理（原版伺服器上沒找到把動物設成玩家 `attackedBy` 的路徑，這是 MOD 才可能走到的分支；動物沒有帳號名，log 行的攻擊者名稱是原版預設值）。`PVP=true`、死者是殭屍或動物、`attackedBy` 不是玩家時照原版。`PVP` 選項每次死亡時讀，`changeoption PVP` 立刻生效。

**手術**：`DoDeath(HandWeapon, IsoGameCharacter, boolean)` 內恰 2 個 `invokevirtual getAttackedBy()` 同形改道 `PveDeathLog.getAttackedBy(self)`（javap offset 5：後接 `instanceof IsoPlayer`／`ifeq`，跳到 non pvp 分支；offset 28：在 logKill 分支內，後接 `checkcast IsoPlayer` 給 `logKill`），上述情況回 null，其餘回原值。併進 W7／W34 的 `IsoGameCharacter` ClassPatch（命中 3 → 5）。第 2 個呼叫點只在第 1 個回了玩家時才執行，兩次之間沒有別的副作用，回的是同一個值。只改判斷，不改 `attackedBy` 欄位。

**沒改的**：凶手還會流到別處，本刀不動：屍體的 `killedBy` 與 `DeadCharacterPacket` 送給客戶端的 killerId（客戶端 `dieNetwork(killer)` 在死者的客戶端角色上再 `setAttackedBy`）、`IsoPlayer.onKilled` 的 `playersKilledByPlayerToday` 統計、`DoDeath` 傳給血跡音效的 wielder（它的 `AddXP(HandWeapon, int)` 是空方法）。原版 Lua 不讀 `getAttackedBy`／`getKilledBy`；2026-11-01 查正式服 `Mods=` 150 項（本機 Workshop 副本）與家族 MOD，玩家死亡時都不讀凶手，所以選影響最小的 `DoDeath` 判斷，不在 `die()` 清掉凶手。之後裝了會在玩家死亡時讀凶手的 MOD，它在 `PVP=false` 下仍會讀到錯的凶手，到時再評估改在 `die()` 清。

console（首次呼叫一行生效狀態；每次改走 non pvp 一行，玩家死亡不頻繁，不限量）：

```text
[MinidoracatJavaPatch][PveDeathLog] 首次生效（-Dmdc.pveDeathLog=0|off 照原版）mode=on pvp=false
[MinidoracatJavaPatch][PveDeathLog] PVP=false: <死者> died with attackedBy=<攻擊者>, logged as non pvp instead of Kill (#<n>)
```

**驗收**：上線後 pvp.txt 不再新增死者是玩家的 Kill 行（死者是動物的照原版：`AnnounceAnimalDeath=true` 時玩家殺動物仍會記）；玩家死亡在 user.txt 有 `died … (non pvp)`，`AnnounceDeath=true` 時聊天是 `<名> is dead.`；有 `[PveDeathLog] PVP=false:` 行的就是原版會誤報成擊殺的那幾次。

**kill switch**：`-Dmdc.pveDeathLog=0|off`，需重啟。

**部署**：manifest 新增 `zombie/mdc/PveDeathLog.class`，patched `zombie/characters/IsoGameCharacter.class` 命中 3 → 5（173 → 174 個 class）。

**守門與驗證**：
- SmokeCheck：掛點語境——`DoDeath` 恰 2 個 `getAttackedBy`，第 1 個 `aload_0` → `instanceof IsoPlayer` → `ifeq`，第 2 個在 `ifeq` 目標之前、`aload_0` → `checkcast IsoPlayer` → `aload_0` → `checkcast IsoPlayer` → `logKill`；存在理由——`ifeq` 目標依序有 `ldc "user"` → `ZLogger.write`、`announceDeath` → `sendMessageToServerChat`，`DoDeath` 不讀 `ServerOptions.pvp`，全 jar 只有 `DoDeath` 呼叫 `logKill`；原版 `DoDeath` 本體 SHA-256 鎖（SKIP_DEBUG），負對照把第一個 `ifeq` 反轉後 SHA 必須不同；手術後兩個呼叫點同形改道、其餘指令與 frames 不變，`IsoGameCharacter` 除 W7／W34／W88 三個方法外不變；helper 恰一次呼叫原版 `getAttackedBy`、讀 `pvp` 與 `isAnimal`、恰一處回 null，唯一的 try 只包 log、判斷在 try 外、全方法恰 2 個 `areturn`（log 失敗時兩個呼叫點的結果才不會不同；把判斷包進 try 或在 catch 裡 return 都會讓這條紅）。
- `PveDeathLogTest`（`build.ps1` [9zzb/10]，on、off 兩個 JVM，自驗 argv 與開關）：把 dist 內手術後與 jar 內原版的 `DoDeath` 各自原樣搬成 static 方法（`this` 變第一個參數，locals 與 frames 不變），只把七個外部效果呼叫（`OnDeath`、`logKill`、`getLogger`＋`ZLogger.write`、`ChatServer.getInstance`＋`sendMessageToServerChat`、`doDeathSplatterAndSounds`）換成記錄用的替身；條件、`getAttackedBy`／helper、`isAnimal`、`GameServer.server`、`ServerOptions` 都是真的。死者（玩家、動物、殭屍）× `attackedBy`（玩家、動物、殭屍、null）× `PVP`（false、true）24 格：on 只有 `PVP=false`、死者是玩家、`attackedBy` 是玩家或動物的 2 格改走 non pvp（user.txt `died … (non pvp)`、聊天 `is dead.`、不呼叫 `logKill`），其餘 22 格與原版逐筆相同；off 24 格都與原版相同；`attackedBy` 欄位都沒被改；原版 `PVP=false` 玩家被記成玩家攻擊時照樣 `logKill`（紅燈前提）。突變：拿掉 `pvp` 判斷 → `PVP=true` 兩格 FAIL；拿掉 `isAnimal` 判斷 → 動物死者兩格 FAIL。
- 實機 E2E（本機專用伺服器＋兩個客戶端，伺服器 ini `PVP=false`、`AnnounceDeath=true`、`PVPLogToolChat=true`、`PVPLogToolFile=true`）：伺服器 Lua 把 B 的 `attackedBy` 設成 A（或殭屍、或 null），再 `setHealth(0)`＋`die()`，走和正式服失溫死亡同一條 `die()` → `Kill(getAttackedBy())` → `DoDeath`。原版：pvp.txt `[IMPORTANT] Kill: "A" … killed "B" …`，A、B 兩端聊天都是 `Kill: "A" killed "B"`，user.txt 沒有 died（紅燈）。on：pvp.txt 0 行 Kill，user.txt `user B died at … (non pvp)`，兩端聊天 `B is dead.`，console 一行 `[PveDeathLog] PVP=false: B died with attackedBy=A`。off：回到原版的 Kill 行與 Kill 公告。on 時 `attackedBy` 是殭屍或 null：user.txt died、聊天 `is dead.`、沒有 Kill 行、沒有 `[PveDeathLog] PVP=false` 行（與原版相同）。伺服器只把遠端玩家血量設 0 不會走到 `die()`，所以情境直接呼叫 `die()`。

**退場**：官方讓 `DoDeath` 在 PVP 關閉時不走 `logKill`（或 `attackedBy` 有時效、碰撞在 PVP 關閉時不設 `attackedBy`）時撤刀；SmokeCheck 鎖了原版 `DoDeath` 本體，官方改這個方法時會變紅，先重估再決定。

<a id="2cx"></a>
## 2cx. 閒置車降頻（W89，server，預設 observe）

**成本**：伺服器上 `MovingObjectUpdateScheduler.getUpdateSchedulerSimulationLevelForObject` 開頭 `!isEnabled || GameServer.server` 就回 FULL（frameMod 1），所以每輛載入的車每幀都跑 `preupdate`、`frameStep`、`update`、`postupdate`；原版連客戶端都把車釘在 FULL（`BaseVehicle.getMinimumSimulationLevel`）。2026-11-01 晚峰（45–47 人、約 2,090 輛載入車、FPS 9.2）60 份主執行緒 dump 有 12 份停在 `BaseVehicle.update`（約 20%），大多是沒人、熄火、沒在動的車：每幀約 23 次格子查詢、2×2 的作物查詢、掃全部零件找開著的燈，結果和上一幀相同。

**做法**：`startFrame()` 把物件放進 bucket 時，伺服器主執行緒上「閒置」的車只在 `((frameCounter + vehicleId) & (N−1)) == 0` 的幀放進去（`-Dmdc.idleVehicleThrottleN`，2 的次方 1–64，預設 8；用 `vehicleId` 錯開輪次），其他幀四段一起跳過（`postupdate(I)` 走同一個 bucket，伺服器 frameMod 1）。閒置＝下面全部成立，全是 public 欄位或純讀取的 getter，每幀重算：`CarController` 存在且 `isEnable` 是 false、`physicActiveCheck` 與 `constraintChangedTime` 都是 −1、授權是 `Server`（伺服器的 `VehiclePhysicsPacket.processServer` 要 `hasAuthorization` 才收位置，沒有客戶端能推這台車）、每個座位沒人、拖車內沒有動物、沒拖也沒被拖、沒有等著重新掛回拖車（42.22.2 起，見本節末）、引擎 `Idle`、警報沒在響、燈條與警笛關、`needPartsUpdate` 是 false、沒開機修介面、沒有 `jniIsCollide`、有目前格子與 chunk、還在世界裡、沒有開著的收音機或 CD。上車、發動、警報、被推（授權改變）、被撞（`applyImpulse*` 讓 `isEnable` 變 true）、掛拖車（`constraintChanged`）都讓下一幀的判斷不成立，最多延後 1 幀就回到每幀更新。

**收音機與 CD 開著不算閒置**：原版 `drainBatteryUpdateHack` 對 `getDeviceData() != null && getIsTurnedOn()` 的零件每幀 `updatePart` → `VehiclePart.updateSignalDevice` → 伺服器上 `DeviceData.update(true, …)`；裡面 `updateMediaPlaying`（播放行數與停止計數，伺服器送 `transmitDeviceDataStateServer` 與 `OnDeviceText`）、`updateSimple`（語音、訊號、聲音計數，伺服器上非物品欄裝置以 `WorldSoundManager.addSoundRepeating` 引殭屍）每次扣 `1.25×getMultiplier()`、`updateStaticSounds`（靜電倒數）每次扣 `getMultiplier()`，跳幀會讓這些計數器以 1/N 的速度走（被吃掉，不是延後）。零件掃描照 `drainBatteryUpdateHack` 的寫法，結果以 `vehicleId`（加 `identityHashCode` 防重用）快取，只在這一幀本來就會更新（輪到它或暖機中）或快取是「開著」（才能發現關掉）時重掃，所以沒人時被打開的收音機最多晚 N−1 幀被發現，那幾幀的計數器沒走；穩定時每台閒置車每 N 幀掃一次。

**暖機 5 物理秒**：原因是接觸時鐘：`VehiclePedestrianContactTracking.postUpdate` 每次 postupdate 才把 `timeNow` 加上 `GameTime.getPhysicsSecondsSinceLastUpdate()`，`persistentContacts` 超過 3.5 物理秒才清；剛撞過人、隨即變閒置的車若馬上降頻，接觸紀錄老化慢 N 倍，再開動後在被拉長的視窗內撞同一個角色，原版判首次撞擊扣血，降頻後會判成持續接觸不扣。物理秒在伺服器上是 `1/60 × fpsMultiplier × slomo`，`fpsMultiplier`＝60 ÷ averageFPS，averageFPS 是每幀往實際 FPS 移 5% 的 EMA，所以掉幀、一次幾秒的卡頓或系統時鐘跳動時，牆鐘的 5 秒可能只有約 2 物理秒。因此暖機不看牆鐘：`newFrame` 每幀讀一次 `getPhysicsSecondsSinceLastUpdate()`，每台車只在「這一幀閒置而且真的被放進 bucket」時把這個值加進自己的累加值（它的 postupdate 同一幀會把接觸時鐘推進同一個值：`fpsMultiplier` 由 `GameServer.main` 在世界更新之外每幀寫一次；其他寫入者是 `GameTime.<init>`、只有客戶端 `GameWindow` 呼叫的 `FPSTracking.frameStep`，以及 `AnimatedModel` 三個方法與 `IsoDeadBody.reanimate` 在動畫更新前後「存→設→finally 還原」，呼叫結束就還原），不在 scheduler 或被跳過的幀不加；任何一幀不閒置（含裝置開著）或身分換了就歸 0；累加滿 5.0 物理秒才降頻。常數寫死、沒有旗標。累加從閒置的第一幀算起，接觸最晚發生在前一幀，所以第一次被跳過時接觸時鐘至少已經走了 5 > 3.5 物理秒、舊接觸已清；閒置車本身加不了新接觸（`hitCharacter`／`hitAnimal` 速度 < 0.05 就提早回傳）。

**on 時會延後的事**（N=8、10 FPS 時最多 0.7 秒，不改最終狀態）：有人在閒置車底下種的作物被壓毀、不在 `cell.vehicles` 的車加入移除清單、油量超過容量的修正、殭屍撞車的世界聲音、頭燈在電瓶耗盡後熄滅（耗電本身照遊戲時間）、找到拖車對象後的重連（找不到時每幀 O(全部車) 的掃描也跟著降成 1/N）、外部程式只改 `jniTransform` 不改授權時的位置同步（observe 的 `posDiff` 就是在量它）。`frameStep` 對車只把 `FrameKeeperComponent.frameNo` 設成這一幀（只有 `frameStep` 自己讀，用來擋同一幀跑兩次）並巡訪 `ECSFrameStep` 元件；全 jar 只有 `CharacterInputComponent` 實作它，車沒有，所以跳過只讓 `frameNo` 落後。不補 `GameTime.perObjectMultiplier`：閒置條件排除了用每幀 multiplier 累加的效果（警報閃燈、拖車、動物、開著的收音機與 CD），頭燈耗電與引擎冷卻用遊戲時間戳。

**手術**（新 ClassPatch `zombie/MovingObjectUpdateScheduler`，新 helper `zombie/mdc/IdleVehicleThrottle`）：`startFrame()V` offset 132 唯一的 `invokevirtual MovingObjectUpdateSchedulerUpdateBucket.add(IsoMovingObject)V`（前面 `getUpdateOrderIndex`→`aaload`→`aload_3`，後面 `goto`）同形改道 `IdleVehicleThrottle.add(bucket, obj)`，`expectedHits` 1，堆疊形狀與指令長度不變、frames 不動；是呼叫端改道，不碰 `BaseVehicle`。不是車、不在伺服器、不在主執行緒、`vehicleId < 0`、off、停用後都直接呼叫原版 `add`；helper 例外照原版 `add` 並停用。

**模式與 kill switch**：`-Dmdc.idleVehicleThrottle=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟。
- `observe`：一律放行；對「會跳」的車抽樣記指紋（每台車每 16 個輪次抽一個輪次，一個輪次 N 幀，記錄次數是會跳次數的 1/16），下一幀再比：`pos`（x、y、z、`jniTransform.origin`、目前格子與 chunk 的身分）、`state`（閒置條件用到的欄位、裝置是否開著、是否還在 `cell.vehicles`）、`parts`（每 64 次抽一次電瓶電量）。指紋以 `vehicleId` 為索引並存 `System.identityHashCode`，id 被別台車重用時不比。state 變了算 `stateDiff`（下一幀判斷就不成立，最多延後 1 幀；`device` 位元除外：裝置以快取每 N 幀重掃，最多 N−1 幀，見「不處理」）；state 沒變而 pos 變了才算 `posDiff`（on 會延後到下一個輪次）。
- `on`：跳過；每 4096 次跳過抽一次照原版放行、下一幀比指紋，`posDiff` 就本次啟動永久回原版並記一行。
- `off`：車直接呼叫原版 `add`，不計數、不記 log。動物不看這個開關：先經 W95 sim 探針（[2dd](#2dd)，只計數），再由 W138（[2eu](#2eu)）決定放哪個桶；要完全原版另加 `-Dmdc.animalProbes=off -Dmdc.farAnimalThrottle=off`。

console（首次生效一行、每 5 分鐘一行 beat，停用後照印、停用時一行）：

```text
[MinidoracatJavaPatch][IdleVehicleThrottle] 首次生效 mode=<observe|on> raw=<值> N=<n> rawN=<值>（-Dmdc.idleVehicleThrottle=0|off 原版、1|on 閒置車每 N 幀更新一次、2|observe 只量；心跳每 5 分鐘一行）
[MinidoracatJavaPatch][IdleVehicleThrottle] beat mode=<observe|on> N=<n> vehicles=<n> frames=<n> visits=<n> idle=<n> active=<n> wouldSkip=<n> skipPct=<%> skipped=<n> audits=<n> compared=<n> posDiff=<n> stateDiff=<n> partsDiff=<n> stateFields=<欄位:次數,…> warmup=<n> devOn=<n> devScans=<n> predUsAvg=<µs> obsUsAvg=<µs> orphanTow=<n> fallback=<n> anomalies=<n> disabled=<true|false> posTop=<vid:腳本@x,y,z(欄位);…>
[MinidoracatJavaPatch][IdleVehicleThrottle] DISABLED（本次啟動永久回原版）reason=<原因> at <vid:腳本@x,y,z> skipped=<n> audits=<n>
```

欄位：`vehicles` 是 beat 當下 `IsoCell.getVehicles()` 的車數；`frames`、`visits`（車·幀）、`idle`、`active`、`wouldSkip`（閒置而且不是自己的輪次）、`skipped`（on 實際跳過）、`audits`、`compared`（指紋比對次數）、三種 diff 都是這 5 分鐘的值；`stateFields` 是 `stateDiff` 裡哪個條件變了；`warmup` 是暖機中照原版放行的車·幀，`devOn` 是因裝置開著而每幀更新的車·幀，`devScans` 是零件掃描次數；`predUsAvg` 是閒置判斷一次的成本（每 256 次抽一次計時），`obsUsAvg` 是記錄或比對一次指紋的成本（每 256 次抽一次計時，observe 自己的成本約是它 × `compared` × 2）；`orphanTow` 是 `vehicleTowingId != -1` 但拖車物件是 null 的車（beat 時以反射數一次，它們原版每幀都 O(全部車) 找拖車對象）；`posTop` 是這 5 分鐘前 5 筆 `posDiff`。

**判讀**：`posDiff` 必須是 0（不是 0 就看 `posTop` 哪台車、哪個欄位）；`skipPct` 預期 80% 以上；`stateDiff` 是車剛被喚醒（看 `stateFields`）；`partsDiff` 是照遊戲時間的耗電，預期中；`warmup` 高表示很多車在閒置與活動之間來回。observe 一個晚峰都符合再問服主切 on；切 on 後同時段重跑 dense dump，`BaseVehicle.update` 預期從 12/60 降到 2–4/60，降不到一半就回 observe。**W3-4 心跳的 `serverSkipped` 從此是實際跑的 `BaseVehicle.update` 次數**：off／observe 時約等於載入車數 × FPS，on 時約 (閒置車 ÷ N ＋ 活動車) × FPS，不能再拿它推算載入車數（改看本刀的 `vehicles`）。第七輪研究估 N=8 約省主執行緒 150 ms/s（區間 84–260，推論）。

**守門與驗證**：
- SmokeCheck：原版前提——全 jar `MovingObjectUpdateSchedulerUpdateBucket.add` 只有 `startFrame` 呼叫 1 次，語境 `getUpdateOrderIndex`→`aaload`→`aload_3`→呼叫→`goto`；`ECSFrameStep` 只有 `CharacterInputComponent` 實作，`BaseVehicle` 是 final，它與 `IsoMovingObject`／`IsoObject` 不覆寫 `frameStep`／`registerECSComponents`（普查配負對照：多一個實作的類別就紅）；64 個原版方法本體 SHA 鎖（`IDLE_VEHICLE_LOCKED`，每個配 `wmIndexMutate` 負對照）：`startFrame`、`getUpdateSchedulerSimulationLevelForObject`、`getFrameMod`、scheduler 與 bucket 的 `update`／`postupdate`、bucket `add`、`BaseVehicle.update`／`postupdate`／`shouldAnimRecorderBeActive`、`IsoMovingObject.update`／`preupdate`、`ECSEntity.frameStep`、`setPhysicsActive` 兩個、`constraintChanged`、三個 `applyImpulse*`、`VehiclePhysicsPacket.processServer`、`hasAuthorization`、`VehicleEngine.update`、`VehicleAlarm.update`／`isActive`、`drainBatteryUpdateHack`、`VehicleParts.updatePart`、`DeviceData.update(ZZ)`、`getMinimumSimulationLevel`（仍回 FULL；官方開放車輛降頻時提醒重估）、收音機路徑上每幀扣計數的 `VehiclePart.updateSignalDevice`／`DeviceData.updateSimple`／`updateMediaPlaying`／`updateStaticSounds` 與裝置掃描讀的 `getParts`／`VehicleParts.size`／`get`／`getPartCount`／`getPartByIndex`／`getDeviceData`／`getIsTurnedOn`、接觸時鐘的 `VehiclePedestrianContactTracking.postUpdate`／`updateTimeNow`／`clearOldContacts` 與 `hitCharacter`／`hitAnimal`（速度 < 0.05 提早回傳是暖機的前提）、暖機讀的 `GameTime.getPhysicsSecondsSinceLastUpdate`／`getRealworldSecondsSinceLastUpdate`；另有普查：`GameTime.fpsMultiplier` 全 jar 的寫入者與次數和 42.21 相同（上面那 7 個方法），`FPSTracking.frameStep` 只有 `GameWindow` 呼叫、閒置條件讀的 getter 與 `tryReconnectToTowedVehicle`。手術後 `startFrame` 只差那一個呼叫、scheduler 其餘方法不變；helper 的兩個原版 `add` 都不在 try 內。
- `IdleVehicleThrottleTest`（`build.ps1` [9zzc/10]，observe、on、on N=4、on-wake N=8 與 N=4、on-throw、off、jar 原版八個 JVM，帶 `-Xverify:all`，自驗 argv、模式、N 與 scheduler 來源）：跑真 `startFrame`，64 台閒置車＋4 台活動車，每個模式先跑一幀 6 物理秒（測試以 `GameTime.fpsMultiplier` 控制每幀的物理秒，牆鐘另外推進）讓暖機滿。閒置條件 20 項（含收音機開著）逐項翻轉的真值表；observe 每台車每幀都放行、會跳次數＝每台每 N 幀 N−1 次、16N 幀內記錄次數恰好是會跳次數的 1/16、只改位置算 `posDiff`、位置與狀態都改算 `stateDiff`、心跳欄位（`vehicles`、`orphanTow`、`posTop`）；on 每 N 幀閒置車恰好 1 次、活動車每幀，第一次稽核狀態也變了不停用、第二次只改位置就停用、停用後照原版且心跳照印 `disabled=true`；on-wake 只留四台閒置車（稽核抽不到）：閒置中把收音機打開，最多 N−1 幀內改成每幀放行，關掉後暖機中每幀放行、物理秒滿 5 回到每 N 幀 1 次；同一個 vehicleId 換成另一台車時下一幀起每幀放行，新車開著收音機時每幀 10 物理秒仍每幀放行；不閒置一幀之後牆鐘過了 60 秒但物理秒只有 2N/60 仍每幀放行，卡頓（牆鐘 3 秒、那一幀 0.001 物理秒）不提早降頻，車有 3 幀不在 scheduler 裡（各 10 物理秒）不累加，物理秒 4.99 仍每幀放行，4.99 時不閒置一幀就歸 0，物理秒滿 5 後只在自己的輪次放行；接觸時鐘差分用兩份真的 `VehiclePedestrianContactTracking` 各放一筆剛發生的接觸，一份只在這台車被放進 bucket 的幀跑 `postUpdate`、一份每幀都跑（原版），每幀物理秒輪流變動，兩份在同一幀清掉接觸（第 17 幀），第一次被跳過在那之後（第 26 幀）；心跳有 `warmup`、`devOn`、`devScans`。負對照：把 helper 換回牆鐘暖機的版本，on-wake 的 6 項會紅（收音機關掉後物理秒滿 5、牆鐘 60 秒、卡頓、不在 scheduler、物理秒滿 5 只在輪次、接觸時鐘）；helper 例外照原版放行並停用；off 每幀全部放行；jar 原版負對照每台車每幀都放行。

**實機 E2E**（2026-11-02，`javapatch-e2e` 的 `vehicle-idle-mp`，W89–W91 同一批，dist 3acab4d）：observe、on、off、原版四輪 `RESULT PASS`；observe 時 W89 `skipPct` 85–86%、`posDiff=0`，W90、W91 `mismatches=0`。on 與 off 的開走、40 km/h 撞停著的車、20 km/h 頂推（原版沒有步行推車的動作）、掛拖車、打破車窗觸發警報（同一幀）、開著頭燈熄火後的電瓶、車旁潛行、收音機 CD 行距（4.5 秒）都一致；修正前的版本 CD 只播 4 行、行距 40.8 秒，就是上面收音機那一段說的情況。獨佔量測 305 輛停著的車：主執行緒每幀 on 2.12／2.36 ms、off 3.62／3.81 ms（約 −39%）。

**部署**：manifest 新增 `zombie/mdc/IdleVehicleThrottle.class` 與 `zombie/MovingObjectUpdateScheduler.class`。

**不處理**：作物壓毀、移除清單、油量夾值、殭屍撞車聲音的延後（上面那張表）只用 observe 量位置一類，其他類沒有欄位直接量；沒人時被打開的收音機最多晚 N−1 幀被發現（那幾幀的播放與訊號計數沒走）。

**退場**：官方讓伺服器上的車降頻、或閒置路徑變便宜時重估；SmokeCheck 的語境、普查或原版本體 SHA 鎖變紅時先重新核對閒置路徑，不改斷言或 SHA 讓它變綠。

**2026-11-10 42.22.2 對版**：保留，閒置條件加一項。改道點 `bucket.add` 的語境（`getUpdateSchedulerSimulationLevelForObject`→`simulationLevels[getUpdateOrderIndex()]`→`aload_3`→呼叫）不變。SmokeCheck 的原版本體 SHA 鎖紅了 6 個，逐一重核：`startFrame` 新增「`IDToPlayerMap` 每個玩家的 `Stats.numChasingZombies` 歸 0、殭屍目標是玩家就 +1」，與車無關；`VehiclePhysicsPacket.processServer` 的 `hasAuthorization` 仍在最前，只多丟比 `networkUpdateTime` 舊或與伺服器時間差 ≥1 秒的包；`hitCharacter` 把速度抽成等價的 `getImpactVelocity()`（`getLinearVelocity`、y 歸零、`min(length, 15)`，新加 SHA 鎖）；`constraintChanged` 的 `setPhysicsActive` 改看 `CarController.shouldBeActive()`，它設 `constraintChangedTime`＝不閒置；`tryReconnectToTowedVehicle` 只多一個「周圍 chunk 不足就早退」；`BaseVehicle.update` 的 `constraintChangedTime` 在物理沒開時續期（只會讓車更不閒置），以及新增**等著重新掛回拖車**的處理：`isWaitingToReattachTowingPartner()`（有拖車 ID 但 `constraintTowing == -1`）而周圍 chunk 都載入、對方不在時，`shouldAbandonReattachingTowingPartner()` 每次 update 累加 `getRealworldSecondsSinceLastUpdate()`，滿 5 秒清掉拖車 ID。原本的條件只看拖車物件，這種車（心跳的 `orphanTow`）算閒置，on 時這段計時會慢 N 倍；所以閒置條件加 `!isWaitingToReattachTowingPartner()`、state 指紋加 `reattach` 位元、兩個方法加 SHA 鎖，這種車照原版每幀跑，放棄後就回到一般判斷。`IdleVehicleThrottleTest` 真值表加這一項，orphanTow 那台車移到活動車；jar 原版負對照「來自 jar」的檢查改成看 `.jar` 結尾（42.22 起測試用拿掉簽章的 jar）。八個模式通過。

<a id="2cy"></a>
## 2cy. 車輛聲音網路相關性預篩（W90，server；42.23.0 官方已修，退役）

**成本**：`vehicleNetworkSound.server.Manager.update`（`IngameState.UpdateStuff` 每幀呼叫）對每條連線呼叫 `getVehiclesRelevantToConnection`，每次走完整個 `IsoCell.getVehicles()`，`vehicleId != -1` 的車都呼叫 `Connection.isRelevant`：連線數 × 車數，46 條連線 × 約 2,090 輛約每幀 9.6 萬次。`isRelevant` 的聲音半徑只看車本身：警報（500）、倒車蜂鳴（150）、車門警報（50）、引擎不是 Idle（200）、喇叭（500）、警笛（500）；半徑大於 0 才用連線的 `RelevantTo`。這版 jar 的 `isRelevant` 本身沒有呼叫 `isListenerInRange`，它在五個聲音條件裡（警報不呼叫），伺服器上開頭就回 true。11-01 晚峰 dump 有 2/60 停在 `isRelevant`。

**做法**：每次 `Manager.update` 開頭，依 `getVehicles()` 的原迭代順序篩出 `vehicleId != -1` 而且半徑大於 0（六個條件任一成立；半徑都是正數）的車放進一份清單；每條連線的 `getVehiclesRelevantToConnection` 拿這份清單代替全部車，原版迴圈的判斷（`vehicleId`、`isRelevant`）照跑；沒有連線的一輪只記計數、不建清單。車門警報要先 `isEngineRunning`（引擎 `Running`），所以它成立時引擎條件一定也成立，篩選上被引擎條件涵蓋（仍照原版順序呼叫）。`tempVehicles` 是 `HashSet`，插入順序與原版相同，所以內容與迭代順序都相同。`Manager.update` 期間車的聲音狀態不變：`VehicleState.update`／`sendNew` 與 `Connection.updateVehicle`／`forgetIrrelevantVehicles` 只讀車、送封包。

**手術**（新 ClassPatch `zombie/vehicleNetworkSound/server/Manager`，新 helper `zombie/vehicleNetworkSound/server/MdcVehicleSoundPrefilter`，放在同一個 package 才呼叫得到 package-private 的 `isRelevant`／`getUdpConnection`）：
- `update()V` offset 3 唯一的 `getfield UdpEngine.connections`（前面 `getstatic GameServer.udpEngine`、後面 `List.iterator`）以 `fieldGetRedirects` 換成 `connections(UdpEngine)`：一輪開始（建清單、心跳），回傳原欄位，`expectedHits` 1。
- `updateConnection(UdpConnection)V` offset 17 唯一的 `invokevirtual Connection.getUdpConnection()` 改道 `getUdpConnection(Connection)`：記下這一輪正在處理的連線（比對用），回傳原值，`expectedHits` 1。
- `getVehiclesRelevantToConnection(Connection,Set)V` offset 12 唯一的 `invokevirtual IsoCell.getVehicles()`（前面 `getfield IsoWorld.currentCell`、後面 `Set.iterator`）改道 `getVehicles(IsoCell)`：on 時回傳篩好的清單（以 `ArrayList` 為底的 `AbstractSet`），其他時候回原版 Set，`expectedHits` 1。

**模式與 kill switch**：`-Dmdc.vehicleSoundPrefilter=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟。observe 每 16 輪兩邊都算：每條連線用原版迴圈與篩好的清單各算一次 `tempVehicles` 會放進的車，逐一比對（內容與順序），回原版的 Set；on 用篩好的清單，每 256 輪比對一輪；不一致或 helper 例外就本次啟動永久回原版。off 完全原版、不計數、不記 log。

console（首次生效一行、每 5 分鐘一行 beat，停用後照印、停用時一行）：

```text
[MinidoracatJavaPatch][VehicleSoundPrefilter] 首次生效 mode=<observe|on> raw=<值>（…）
[MinidoracatJavaPatch][VehicleSoundPrefilter] beat mode=<observe|on> rounds=<n> connAvg=<n> built=<n> vehAvg=<n> candAvg=<n> compares=<n> mismatches=<n> vanillaUsAvg=<µs> prefUsAvg=<µs> anomalies=<n> disabled=<true|false>
[MinidoracatJavaPatch][VehicleSoundPrefilter] DISABLED（本次啟動永久回原版）reason=mismatch at <i> expected=<vid> got=<vid> expectedN=<n> gotN=<n> rounds=<n> compares=<n>
```

欄位：`rounds` 是這 5 分鐘的 `Manager.update` 次數，`connAvg` 每輪連線數，`built` 建清單的輪數（observe 只在抽到的輪建），`vehAvg`／`candAvg` 是建清單時的全部車數與篩後車數，`compares` 是逐連線比對次數，`vanillaUsAvg`／`prefUsAvg` 是一次比對裡原版迴圈與篩後迴圈各花的時間（每條連線）。`mismatches` 必須是 0；`candAvg ÷ vehAvg` 越小、`vanillaUsAvg − prefUsAvg` 越大，on 越值得。研究估約省 30 ms/s（區間 4–100，推論）。

**守門與驗證**：
- SmokeCheck：原版前提——`Manager.update` 恰 1 個 `getfield UdpEngine.connections`、`updateConnection` 恰 1 個 `getUdpConnection`（`aload_3`→呼叫→`aload_1`）、`getVehiclesRelevantToConnection` 恰 1 個 `IsoCell.getVehicles` 與 1 個 `isRelevant`、迴圈先比 `vehicleId == -1`；全 jar 呼叫鏈只有 `update`→`updateConnection`→`getVehiclesRelevantToConnection`；21 個原版方法本體 SHA 鎖（`VEHICLE_SOUND_LOCKED`，各配負對照）：Manager 三個方法與建構子（`tempVehicles` 是 `HashSet`）、`isRelevant`、`updateVehicle`、`forgetIrrelevantVehicles`、`getUdpConnection`、`VehicleState.update`／`sendNew`、六個聲音條件與它們讀的 `hasAlarm`／`hasSiren`／`isSirenActive`、`isListenerInRange`、`IsoCell.getVehicles`。手術後三處只差改道、Manager 其餘方法不變；helper 三個入口各只呼叫原版一次。
- `MdcVehicleSoundPrefilterTest`（`build.ps1` [9zzd/10]，observe、on、off、jar 原版四個 JVM）：300 台隨機車（引擎 Running／Idle、喇叭、倒車蜂鳴、`vehicleId = -1`）× 12 條隨機位置的連線 × 600 輪；每輪先跑真 `Manager.update()`（沒登記連線的 Manager，送封包前就返回，只觸發改道的一輪開始），再照 `updateConnection` 的順序呼叫改道與私有的 `getVehiclesRelevantToConnection`，結果逐條（內容與順序）等於原版迴圈；observe 每 16 輪、on 每 256 輪比對；一輪開始之後把全部車發動（違反前提）在比對那一輪抓到並停用、停用後等於原版、心跳照印；off 不比對不印；jar 原版負對照證明比對基準就是原版的結果。六種聲源各自成立（警報：腳本 `alarmEnable`＋`VehicleAlarm.startTime`＋有電的電瓶；倒車蜂鳴；車門警報：腳本座位的門、`partsById` 裡打開的門零件＋引擎 Running；引擎不是 Idle；喇叭；警笛：腳本燈條＋警笛模式＋有電的電瓶）與全部關閉的確定性案例，每個案例先確認原版六個條件只有它成立（車門警報連帶引擎），再跑一輪真流程逐條連線等於原版；另以少一個條件的替身預篩重算，少了警報、倒車蜂鳴、引擎、喇叭、警笛任一個都至少一個案例和原版不同，少了車門警報沒有案例不同（被引擎條件涵蓋）。on 另驗沒有連線的一輪不建清單。

**部署**：manifest 新增 `MdcVehicleSoundPrefilter.class`、`MdcVehicleSoundPrefilter$1.class` 與 `Manager.class`。

**退場**：官方讓聲音相關性不再逐連線掃全部車時撤刀；SmokeCheck 的語境或原版本體 SHA 鎖變紅時先重新核對等價，不改斷言或 SHA 讓它變綠。

**2026-11-10 42.22.2 對版**：保留。`VehicleNetworkSoundManager$Manager` 改道的方法逐指令相同，SmokeCheck 的語境與原版本體 SHA 鎖照舊通過。`MdcVehicleSoundPrefilterTest` 的 jar 原版負對照「來自 jar」檢查改成看 `.jar` 結尾（42.22 起測試用拿掉簽章的 jar），其餘不變；全部模式通過。

### 2026-12-15 42.23.0 對版（退役）

**官方已修，退役**（PR #4）。42.23.0 的 `vehicleNetworkSound.server.Manager` 每幀先掃一次 `IsoCell.getVehicles()`，把有 id、聲音半徑大於 0 的車連同半徑放進 `activeVehicles`（半徑涵蓋的聲源與 W90 相同），`getVehiclesRelevantToConnection` 只走訪這份清單、用算好的半徑判斷：做的就是 W90 的事，而且每條連線不必再重算半徑。`MdcVehicleSoundPrefilter`、`MdcVehicleSoundPrefilterTest` 與 SmokeCheck 的 W90 斷言一併刪除。W89、W91（[2cx](#2cx)、[2cz](#2cz)）保留。復活：`git checkout b34dd13 -- patcher/game/zombie/vehicleNetworkSound/server/MdcVehicleSoundPrefilter.java patcher/tests/vehicle-sound-prefilter`，再回填 PatchConfig／SmokeCheck／build.ps1。

<a id="2cz"></a>
## 2cz. `checkIsNearVehicle` 只在潛行時跑（W91，server，預設 observe）

**成本**：`IsoPlayer.updateInternal2` 兩處（javap offset 897、1263）`invokevirtual checkIsNearVehicle()Z` 後面都接 `pop`，回傳值沒人用。兩個呼叫點互斥（897 在 `updateRemotePlayer` 分支、到 942 `ireturn`；1263 在伺服器上走不到），每位玩家每幀最多一次。`IsoGameCharacter.checkIsNearVehicle` 每次走完整個 `getVehicles()` 算 `DistTo`，唯一的寫入是 `sneaking` 時 `setNearWallCrouching(true)`；不潛行時什麼都不寫（不會設成 false）。玩家數 × 車數；10-28／10-29 晚峰 dump 合計 3/176，約 10–16 ms/s。

**做法與手術**（併在 W83 既有的 `IsoPlayer` ClassPatch，新 helper `zombie/mdc/NearVehicleSneakGate`）：`updateInternal2()Z` 兩處 `checkIsNearVehicle()`（前後語境都是 `checkIsNearWall`→`pop`→`aload_0`→呼叫→`pop`→`aload_0`→`updateExt`）同形改道 `NearVehicleSneakGate.checkIsNearVehicle(IsoPlayer)`，`expectedHits` 2。潛行時照原版呼叫；不潛行時 on 直接回 false（回傳值反正被 pop）。W83 的「IsoPlayer 其餘方法不變」改成把 `updateInternal2` 列為例外，由本刀的語境鎖與「手術後只差兩個呼叫」鎖住。

**模式與 kill switch**：`-Dmdc.nearVehicleSneakGate=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟。observe 照原版呼叫，不潛行時確認呼叫前後 `nearWallCrouching` 不變；on 不潛行時跳過，每 4096 次跳過抽一次照原版呼叫並做同樣檢查；變了就本次啟動永久回原版。off 完全原版、不計數、不記 log。

console（首次生效一行、每 5 分鐘一行 beat，停用後照印、停用時一行）：

```text
[MinidoracatJavaPatch][NearVehicleSneakGate] beat mode=<observe|on> calls=<n> sneaking=<n> skipped=<n> checked=<n> mismatches=<n> anomalies=<n> disabled=<true|false>
[MinidoracatJavaPatch][NearVehicleSneakGate] DISABLED（本次啟動永久回原版）reason=nearWallCrouching <舊>→<新> while not sneaking, player=<onlineID> skipped=<n> checked=<n>
```

`calls` 是這 5 分鐘的呼叫次數（每位玩家每幀 1 次），`sneaking` 是潛行時照原版的次數，`skipped` 是 on 跳過的次數，`checked` 是不潛行時照原版呼叫並檢查的次數；`mismatches` 必須是 0。

**守門與驗證**：
- SmokeCheck：原版前提——`updateInternal2` 恰 2 個 `checkIsNearVehicle()` 且語境如上（負對照：第一個後面的 `pop` 換成 NOP 就紅）；`IsoPlayer` 與全 jar 子類（含 `IsoAnimal`）不覆寫 `isSneaking`／`checkIsNearVehicle`／`isNearWallCrouching`、`BaseVehicle` 不覆寫 `DistTo(IsoMovingObject)`（普查負對照：多一個 `IsoAnimal` 子類覆寫 `isSneaking` 就紅）；5 個原版方法本體 SHA 鎖（`NEAR_VEHICLE_LOCKED`：`checkIsNearVehicle`、`isSneaking`、`isNearWallCrouching`、`DistTo`、`IsoCell.getVehicles`，各配負對照）。手術後 `updateInternal2` 只差兩個呼叫；helper 的四個原版呼叫（off、停用、潛行、抽查）都不在 try 內。
- `NearVehicleSneakGateTest`（`build.ps1` [9zze/10]，observe、on、off、jar 原版四個 JVM）：真 `checkIsNearVehicle` 八種組合（潛行 × 3.5 格內有車 × 呼叫前 `nearWallCrouching`）呼叫後的玩家狀態等於原版；潛行照原版、不潛行 on 跳過；原版加了「不潛行也翻轉 `nearWallCrouching`」副作用的替身玩家，observe 第一次、on 在抽查時抓到並停用，停用後照原版、心跳照印；off 每次照原版呼叫；jar 原版負對照：潛行而且車在 3.5 格內才寫。

**部署**：manifest 新增 `zombie/mdc/NearVehicleSneakGate.class`，`IsoPlayer.class` 換新。W89–W91 合計 174 → 180 個 class（含 W88 共 82 個 patched class、258 個命中點、98 個 helper）。

**退場**：官方拿掉這兩個呼叫或讓 `checkIsNearVehicle` 只在潛行時跑時撤刀；SmokeCheck 的語境、普查或原版本體 SHA 鎖變紅時先重新核對，不改斷言或 SHA 讓它變綠。

<a id="2da"></a>
## 2da. 動物循環音迴圈在伺服器整段跳過（W92，server，預設 observe）

**成本**：`IsoCell.ProcessObjects`（每幀一次）offset 10 取 `objectList.iterator()`（`HashSet`，玩家、動物、車、殭屍全部移動物件，晚峰約 4,000 個），每個物件 `instanceof IsoAnimal`，不在鉤子上的動物呼叫 `updateVocalProperties()` 與 `updateLoopingSounds()`；後者對 runloop／walkloop 各查一次品種聲音（`toLowerCase`＋`HashMap.get`）、經 ECS 拿 `AdvancedAnimator` 走 root layer 每個 live node 做兩次 `equalsIgnoreCase`、`getAnimalSoundState`。物件數 × 每幀＋動物數 × 每幀；三批晚峰 dump 合計 3/176（約 17 ms/s，Wilson 6–48；11-01 單晚 3/60），另加 HashSet 迭代本身。

**伺服器上為什麼沒有輸出**：`GameServer.main` 把 `SoundManager.instance` 設成 `new SoundManager()`，它的 `isListenerInRange` 第一行在伺服器回 false，所以「動畫在跑」一律被改成 false、會加世界聲音的 `AnimalSoundState.start` 到不了；`isPlaying()`＝`eventInstance != 0 && …`，`eventInstance` 只在 `start`／`stop` 寫，動物的 `emitter` 是 `final`、建構子在伺服器選 `DummyCharacterSoundEmitter`（`playVocals` 回 0）。`updateVocalProperties` 第一行 `!GameServer.server`，`isOnHook` 只讀欄位。唯一的狀態變化是私有 map 裡延後建立空的 `AnimalSoundState`，之後任何人第一次取用時也會建出同樣的東西，時間點不可觀察。整段沒有封包、沒有世界聲音。客戶端照原版播放循環音（server-only loose class，helper 也先看 `GameServer.server`）。

**做法與手術**（併在 W40／W41／W45／W73 既有的 `IsoCell` ClassPatch，新 helper `zombie/mdc/AnimalLoopSoundGate`）：`ProcessObjects(Ljava/util/Iterator;)V` offset 10 唯一的 `invokeinterface java/util/Set.iterator()`（前面 `aload_0`→`getfield objectList`，後面 `astore_2`）同形改道 `AnimalLoopSoundGate.iterator(Set)Iterator`，`expectedHits` 1。on 時回 `Collections.emptyIterator()`，迴圈直接結束，之後照原版跑 `updateZombieVocals`；不是方法中段 return，原版迴圈與 frames 都不動。

**模式與 kill switch**：`-Dmdc.animalLoopSoundGate=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟。observe 回原版 iterator，每 64 幀包一層量整段迴圈（第一次 `hasNext()` 回 false 時記時間）；observe 與 on 都每 256 幀稽核一次：`SoundManager.instance` 的類別是原版 `SoundManager`、每隻不在鉤子上的動物 emitter 是 `DummyCharacterSoundEmitter`、有 runloop／walkloop 聲音的 slot `getEventInstance() == 0`；不成立記 anomalies（前 5 筆印細節），on 就本次啟動永久回原版。helper 例外同樣回原版並停用（先設停用再記錄，記錄失敗也回原版 iterator）。診斷（心跳、稽核、記錄）都在 try 內，原版 `set.iterator()` 在 try 外；日誌鏈（格式化、輸出）拋例外只記 anomalies、不外拋（RuntimeException／LinkageError；Error 如 OOM／SOE 照常外拋，不被吞）。心跳、稽核的例外記 anomalies 並停用，記錄本身的例外在 `log()` 內只記 anomalies、不停用。off 完全原版、不計數、不記 log。

console（首次生效一行、每 5 分鐘一行 beat，停用後照印、停用時一行）：

```text
[MinidoracatJavaPatch][AnimalLoopSoundGate] beat mode=<observe|on> frames=<n> objects=<n> animals=<n> loopUsAvg=<µs> loopUsMax=<µs> loopSamples=<n> skipped=<n> audits=<n> anomalies=<n> disabled=<true|false>
[MinidoracatJavaPatch][AnimalLoopSoundGate] DISABLED（本次啟動永久回原版）reason=<emitter=…|runloop eventInstance!=0 …|SoundManager.instance=…|helper exception …> frames=<n> audits=<n>
```

`objects` 是最近一幀的物件數，`animals` 是最近一次稽核的不在鉤子上動物數，`loopUsAvg × FPS` 就是 on 之後每秒省下的時間；`anomalies` 必須是 0（日誌鏈失敗也算在內）。

**守門與驗證**：
- SmokeCheck：原版前提——`ProcessObjects` 恰 1 個 `Set.iterator` 且語境如上、迴圈只呼叫 `isOnHook`／`updateVocalProperties`／`updateLoopingSounds`；`IsoAnimal` 的子類別不覆寫這六個方法（普查負對照：多一個子類覆寫 `updateLoopingSounds` 就紅）；`eventInstance` 全 jar 恰 3 個 putfield（`start` 1、`stop` 2）；`IsoGameCharacter.emitter` 是 final、全 jar 恰 2 個 putfield 都在 `<init>(IsoCell,FFF)`；`SoundManager.instance` 全 jar 恰 2 個寫入（`GameServer.main` 與客戶端 `GameWindow`），`GameServer.main` 那個是 `new SoundManager()`；14 個原版方法本體 SHA 鎖（`LOOP_SOUND_LOCKED`，各配負對照）：`ProcessObjects`、`isOnHook`、`updateVocalProperties`、三個 looping 方法、`getAnimalSoundState`、`AnimalSoundState.isPlaying`／`start`／`stop`、`SoundManager.isListenerInRange`、`DummyCharacterSoundEmitter.playVocals`、`IsoGameCharacter.<init>(IsoCell,FFF)`、`getEmitter`。手術後 `ProcessObjects` 只差改道（W40 的「IsoCell 其餘方法不變」把它列為例外）；helper 先看 `GameServer.server`、回空 iterator 只有一處而且在稽核與停用判斷之後，原版 `set.iterator()` 2 處（off、其餘）都不在 try 內；W92–W95 四個 helper 的每個 `DebugLog.log` 都在 try 內、涵蓋它的 handler 恰為 `RuntimeException`＋`LinkageError`，四個 helper 沒有任何 `Throwable`／`Error`／catch-all 的 handler（比照 W6／W10 把型別釘在 exception table 上；負對照：把 `AnimalLoopSoundGate.log` 的 catch 放寬成 Throwable 或收窄成只有 RuntimeException 都會紅）。
- `AnimalLoopSoundGateTest`（`build.ps1` [9zzf/10]，observe、on、off、兩個 logthrow、jar 原版六個 JVM）：真 `IsoCell.ProcessObjects`，objectList 放 5 隻動物（1 隻在鉤子上，覆寫兩個聲音方法只計數）與 1 台車、跑 512 幀：observe／off 與原版一樣每幀對 4 隻各一次，on 0 次；zombieList 放一個不是殭屍的物件時四個組態都在 `updateZombieVocals` 拋 `ClassCastException`（迴圈之後照原版跑）；observe 量到 8 次迴圈時間；第 256、512 幀稽核、anomalies 0，稽核讀 runloop 狀態但不改它。三種違反前提（emitter 換成 `CharacterSoundEmitter`、runloop `eventInstance` 非 0、`SoundManager.instance` 換成 `DummySoundManager`）：observe 每次都在下一次稽核記 anomalies、不停用；on 第一次就停用並回到原版迴圈；心跳照印；off 不稽核。另有兩個 `logthrow` JVM（on、observe）：真的 DebugLog 開到 All、輸出導到一寫就拋例外的串流（先自驗 logger 真的會拋），首次生效、心跳與停用三種記錄都爆掉時 `ProcessObjects` 照常跑完：on 在前提不成立的第 256 幀停用、observe 在稽核時 helper 自己拋例外（objectList 的 iterator 拋一次）停用，兩者那一幀就回原版 iterator、4 隻都照原版呼叫；最後把串流改拋 `OutOfMemoryError`，它從 `ProcessObjects` 照常拋出（Error 不被吞）。jar 原版負對照：每幀都跑整段迴圈。

**實機 E2E**：W92–W95 同一批，結果見 [2dd](#2dd)。

**部署**：manifest 新增 `zombie/mdc/AnimalLoopSoundGate.class`、`AnimalLoopSoundGate$Timed.class`，`IsoCell.class` 換新。

**退場**：官方讓伺服器不跑這段或改了循環音的伺服器行為時撤刀；SmokeCheck 的語境、普查或原版本體 SHA 鎖變紅時先重新核對等價，不改斷言或 SHA 讓它變綠。

**2026-11-10 42.22.2 對版**：迴圈與動物循環音方法的 SHA 全部未變；`IsoGameCharacter.<init>(IsoCell,FFF)` 本體變了（多 `climbData`、`primaryHandMask`／`secondaryHandMask` 初值，`hitInfoList` 改成 `ArrayList`），emitter 仍是兩個 putfield 二選一（Dummy／真 emitter），SHA 鎖更新為 42.22.2 的值。

<a id="2db"></a>
## 2db. 動物同步範圍判定的每連線常數提到迴圈外（W93，server，預設 observe）

**成本**：`AnimalSynchronizationManager.sendUpdateToClient` 每幀對每條連線走「這幀有更新的所有動物」，每一對都經 W13 `AnimalRelevancyGate.relevantTo`（[2aa](#2aa)）。helper 每對重算同一條連線的對齊半徑（`getChunkGridWidth`、範圍與奇偶判斷）與「有沒有玩家在車上」（4 次 `getPlayerAt`＋`getVehicle`），還有兩個 `AtomicLong`（`lock xadd`），雖然唯一的呼叫點在主執行緒。46 條連線 × 約 1,364 隻動物 × 9.2 FPS ≈ 每秒 58 萬對；三批晚峰 dump 停在這一行 4/176（約 22 ms/s），推估 W13 這部分約占每對成本 35–45%（約 8–10 ms/s）。

**為什麼等價**：一次 `sendUpdateToClient` 期間同一條連線的 `chunkGridWidth`、`relevantRange`、玩家是否在車上都不變——方法內對連線只呼叫 `getConnectedGUID`／`getPacket`／`getRelevantRange`／`RelevantTo`，迴圈 body 只讀連線狀態、更新計時器與集合，不處理封包、不上下車；主執行緒單一使用者。判定與 rejected／passthrough／suppressed 計數和每對重算相同。

**做法**（不加新手術，`expectedHits` 維持 6）：W14 的 `AnimalRequestGate.getPacket`（offset 12／31，每次 `sendUpdateToClient` 在動物迴圈之前必經，遞迴的 pending 也會再經過）先呼叫 `AnimalRelevancyGate.beginConnection(connection)`：算好這條連線的對齊半徑與載具判定存進 static 欄位。`relevantTo` 的連線就是快取那條時直接用，否則照原版重算。W13 的計數器全部改成普通 long（判定次數、心跳節拍不變）。

**模式與 kill switch**：`-Dmdc.animalRelevancyHoist=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟；W13 自己的 `-Dmdc.animalRelevancy` 不變，W13 off 時這刀也不動。observe 每對照原版重算；每 17 次 `beginConnection` 抽一輪（約 1/17；用質數是因為 begin 次數是全域計數，連線數 N 固定時用 16 只抽得到 N/gcd(N,16) 條，48 條只抽到 3 條）算快取，那條連線這一輪的每一對都與快取比對兩個常數，不一致記 `hoistMismatch`（前 5 筆印細節），沒抽到的輪不算快取、不比對，所以 observe 的額外成本約是每對多算一次的 1/17；on 每輪都算快取並使用，每 4096 對抽一對重算比對，不一致就本次啟動永久回每對重算；off 每對重算、不快取不比對。快取最多釘住一條 `UdpConnection`（下一次 begin 就換掉；伺服器清空時留到下一位玩家進來）。日誌鏈拋例外只記 anomalies、不外拋（RuntimeException／LinkageError；Error 如 OOM／SOE 照常外拋，不被吞）。

console（併入 W13 的 `[MinidoracatJavaPatch][AnimalRelevancy]` 心跳，同一行多 8 欄；首次 `beginConnection` 印一行生效、停用時一行）：

```text
[MinidoracatJavaPatch][AnimalRelevancy] mode=<n> calls=<n> rejected=<n> suppressed=<n> passthrough=<n> anomalies=<n> hoist=<observe|on|off> hoistBegins=<n> hoistRounds=<n> hoistObserveEvery=17 hoistHits=<n> hoistAudits=<n> hoistMismatch=<n> hoistDisabled=<true|false>
[MinidoracatJavaPatch][AnimalRelevancy] hoist DISABLED（本次啟動永久回原版）reason=cached connection constants changed within sendUpdateToClient hits=<n> audits=<n>
```

`hoistBegins` 是 `beginConnection` 次數（每條連線每幀至少 1），`hoistRounds` 是有算快取的輪數（on 等於 `hoistBegins`，observe 約是 1/`hoistObserveEvery`），`hoistHits` 是用快取的對數，`hoistAudits` 是重算比對的對數；`hoistMismatch` 必須是 0。W13 的計數是累計值（原本就是），不隨心跳歸零。

**守門與驗證**：
- SmokeCheck：原版前提——`sendUpdateToClient` 兩個 `getPacket` 都在 `RelevantTo` 之前、對連線只呼叫上述 4 個方法；6 個原版方法本體 SHA 鎖（`RELEVANCY_HOIST_LOCKED`，各配負對照）：`sendUpdateToClient`、`UdpConnection.RelevantTo`／`getChunkGridWidth`／`getRelevantRange`／`getPlayerAt`、`IsoGameCharacter.getVehicle`。helper 契約：`getPacket` 在原版 `getPacket` 之前恰呼叫 1 次 `beginConnection`；`beginConnection` 與比對都只呼叫既有的 `alignedRadius`／`anyPlayerInVehicle`（同一份算法）；W13 原有的 helper 契約照舊。
- `AnimalRelevancyHoistTest`（`build.ps1` [9zzg/10]，observe、on、off 三個 JVM；W13 是預設 enforce）：真 `UdpConnection.RelevantTo`，60 種情境（grid 0／12–20 × 步行／載具／沒有玩家 × 有無 coop connectArea）各 400 個隨機動物座標，`beginConnection` 過的連線與一模一樣但沒 begin 的連線（每對重算）判定逐筆相同、三個計數器增量相同；on 每輪都算快取並真的使用（60 輪都算、hits 每對都有、抽查 5 次），observe 每 17 次 begin 抽一輪（60 次 begin 抽 3 輪，audits 恰為 3 × 400，沒抽到的輪不比對、判定已含在逐筆相同裡；同一條連線抽到的輪後接一輪沒抽到的、這輪內玩家上車跑一對，`hoistAudits`、`hoistMismatch` 都不變、判定與重算相同）、不用快取，off 都不動；換連線：begin(13)→begin(19) 後 19 的判定與重算相同、回頭判 13 照原版重算不算命中；違反前提（begin 之後同一輪內玩家上車）：observe 在抽到的輪第一對就記 mismatch、判定照重算（載具內環帶照送），on 先用到舊快取（環帶擋下）、在抽查抓到並停用、之後每對重算且再 begin 也不快取，下一輪 begin 後快取更新不再 mismatch。原本的 `AnimalRelevancyGateTest` 三個模式照舊（它不呼叫 `beginConnection`，走每對重算）。

**部署**：`AnimalRelevancyGate.class`、`AnimalRequestGate.class` 換新，manifest 不增減。

**退場**：W13 撤刀時一起撤；SmokeCheck 的語境或 SHA 鎖變紅時先重新核對「同一輪內連線常數不變」，不改斷言或 SHA 讓它變綠。

<a id="2dc"></a>
## 2dc. 伺服器跳過動物的 `setBodyPartsLastState`（W94，server，預設 observe；42.23.0 起只跳動物）

> **42.23.0 縮小範圍（2026-12-15）**：42.23 把 `IsoGameCharacter$Bandages.update` 開頭的早退從 `GameServer.server` 改成 `GameClient.client`，伺服器現在會讀**玩家**這份狀態，所以玩家一律照原版抄。動物仍沒有讀者：`Bandages.update` 唯一的呼叫者 `IsoGameCharacter.updateBandages()` 開頭 `aload_0`→`instanceof IsoAnimal`→`ifeq`→`return`，而本刀九成五以上的呼叫量來自動物。下文的「伺服器上為什麼沒有讀者」是 42.22.2 的前提；42.23 的前提與檢查見本節末「42.23.0 對版」。

**成本**：`IsoPlayer.postupdateInternal`（玩家與動物都走這裡，`IsoAnimal` 沒有覆寫）最後一步 `getBodyDamage().setBodyPartsLastState()`，把 17 個 `BodyPart` 的包紮、咬傷、抓傷、割傷、髒繃帶狀態抄進 17 個 `BodyPartLast`。角色數 × 每幀，約每秒 1.3 萬次、22 萬個部位，動物的部位多是冷記憶體。三批晚峰 dump 1/176（約 6 ms/s，Wilson 1–31；11-01 單晚 1/60）。

**伺服器上為什麼沒有讀者**：`bodyPartsLastState` 只經 `getBodyPartsLastState` 讀，全 jar 唯一的呼叫者 `IsoGameCharacter$Bandages.update` 開頭 `getstatic GameServer.server`→`ifeq`→`return`；欄位只在 `BodyDamage` 的建構子與這兩個方法；不存檔（`save` 沒寫）、不進封包。其他寫入點（建構子、`load`、`BodyDamageSync.startSendingUpdates` 對另一份 `bdSent`）照原版，這刀只跳過 postupdate 那一次。客戶端自己對自己的角色照原版抄（給 `Bandages.update` 用），伺服器這份本來就不送出去，沒有 desync。Lua 端：正式服 233 個 Workshop 項目與本機 466 個的 Lua 都沒有呼叫 `getBodyPartsLastState`（2026-11-02 grep；本機有 1 個 MOD 用 Lua 直接呼叫 `setBodyPartsLastState`，那是寫入、不經這個呼叫點，不受影響）。

**做法與手術**（併在 W83／W91 既有的 `IsoPlayer` ClassPatch，新 helper `zombie/mdc/BodyLastStateGate`）：`postupdateInternal()V` offset 121 唯一的 `invokevirtual BodyDamage.setBodyPartsLastState()V`（前面 `aload_0`→`getBodyDamage`，後面 `return`）同形改道 `BodyLastStateGate.setBodyPartsLastState(BodyDamage)V`，`expectedHits` 1。伺服器 on 時動物直接回傳，其他情況照原版。W83 的「IsoPlayer 其餘方法不變」把 `postupdateInternal` 加進例外，由本刀的語境鎖與「手術後只差這個呼叫」鎖住。

**模式與 kill switch**：`-Dmdc.bodyLastStateSkip=2|observe`（程式預設，未設與未知值都是）、`1|on`、`0|off`，需重啟。observe 照原版呼叫，依 `getParentChar()` 分玩家／動物計數，動物每 64 次量一次 µs；on 在伺服器只跳過動物（玩家與客戶端照原版）；off 完全原版、不計數。沒有稽核與停用（跳過的東西在伺服器上沒有任何讀者，SmokeCheck 守前提）。心跳與記錄（格式化、輸出）包在不外拋的邊界內，例外只記 anomalies（RuntimeException／LinkageError；Error 如 OOM／SOE 照常外拋，不被吞）；原版呼叫不在 try 內。

console（首次生效一行、每 5 分鐘一行 beat）：

```text
[MinidoracatJavaPatch][BodyLastStateGate] beat mode=<observe|on> players=<n> animals=<n> skipped=<n> usAvg=<µs> samples=<n> anomalies=<n>
```

`players`／`animals` 是這 5 分鐘兩類的 postupdate 次數（也就是 postupdate 的玩家／動物拆分），`usAvg × animals / 300` 是 on 之後每秒省下的時間（42.23.0 起 `usAvg` 只量動物、on 只跳動物）；`anomalies` 是心跳與記錄自己的失敗數，必須是 0。

**守門與驗證**：
- SmokeCheck：原版前提——`postupdateInternal` 恰 1 個 `setBodyPartsLastState` 且語境如上；`getBodyPartsLastState` 全 jar 只有 `Bandages.update` 呼叫、`setBodyPartsLastState` 的呼叫者恰為上述 4 個、`bodyPartsLastState` 欄位只在建構子與兩個存取方法；`Bandages.update` 開頭是伺服器早退；4 個原版方法本體 SHA 鎖（`BODY_LAST_STATE_LOCKED`，各配負對照）：`postupdateInternal`、`setBodyPartsLastState`、`getBodyPartsLastState`、`Bandages.update`。手術後只差改道；helper 先看 `GameServer.server`，三個原版呼叫（off／客戶端、observe、抽樣）都不在 try 內。（42.22.2 的檢查；42.23.0 改成的版本見本節末「42.23.0 對版」。）
- `BodyLastStateGateTest`（`build.ps1` [9zzh/10]，observe、on、off、logthrow、jar 原版五個 JVM）：真 `BodyDamage.setBodyPartsLastState`（3 個部位：包紮、咬傷＋割傷、抓傷）經 helper 呼叫後：observe／off 與原版一樣抄進 lastState，on 在伺服器上動物不抄、玩家照抄；客戶端（`GameServer.server=false`）一律照原版抄；第 64、128 次呼叫是玩家、其餘 128 次是動物，兩類分開計數，observe 抽樣只數動物、量到 2 次；心跳。`logthrow` JVM（observe）：DebugLog 輸出導到會拋例外的串流，第 1024 次（首次生效）與第 2048 次（心跳）呼叫的記錄爆掉時，那一次照原版抄寫、例外不外拋、記下 anomalies；第 3072 次心跳時串流改拋 `OutOfMemoryError`，它從 helper 照常拋出。jar 原版負對照：原版會抄。

**部署**：manifest 新增 `zombie/mdc/BodyLastStateGate.class`，`IsoPlayer.class` 換新。

**退場**：官方在伺服器上不再替動物呼叫它，或動物這份在伺服器上出現讀者（例如 `updateBandages` 不再排除 `IsoAnimal`）時撤刀；SmokeCheck 的普查或 SHA 鎖變紅時先重新核對，不改斷言或 SHA 讓它變綠。

**2026-11-10 42.22.2 對版**：`postupdateInternal` 只拿掉 `Core.lastStand` 的 hoursSurvived 分支，結尾 `getBodyDamage`→`setBodyPartsLastState`→`return` 不變（呼叫點 offset 97，42.21 是 121）；`Bandages.update` 開頭仍是伺服器早退，之後只有客戶端的 `removeBandageModel` 改回傳 boolean、移除時 `syncClothing`；讀者／寫入者清冊不變。這兩個 SHA 鎖更新為 42.22.2 的值。

### 2026-12-15 42.23.0 對版（縮成只跳動物）

42.23.0（RC2 起；Stable build 27379912、jar `88987df1…` 與 RC4 的差異只有版本字串）`Bandages.update` 開頭改成 `getstatic GameClient.client`→`ifeq`→`return`，伺服器會讀玩家的 `getBodyPartsLastState`，原本「伺服器上沒有讀者」對玩家不成立。PR #4（sum117）因此整刀退役；我們改成只跳動物：`getBodyPartsLastState` 全 jar 仍只有 `Bandages.update` 呼叫，`Bandages.update` 只經 `IsoGameCharacter.updateBandages()V` 呼叫，它開頭 `aload_0`→`instanceof IsoAnimal`→`ifeq`→`return`，`IsoPlayer`／`IsoAnimal`／`IsoZombie`／`IsoSurvivor` 都沒有覆寫；`IsoAnimal` 仍繼承 `IsoPlayer.postupdateInternal`（呼叫點與 42.22.2 同形）。helper 在伺服器上先看 `getParentChar() instanceof IsoAnimal`，不是動物就照原版抄並計入 `players`。

SmokeCheck 的 W94 改成：`postupdateInternal` 語境、讀者／寫入者／欄位清冊（同 42.22.2）、`updateBandages` 開頭排除 `IsoAnimal` 且沒有子類覆寫、`Bandages.update` 開頭是 `GameClient.client` 早退；`BODY_LAST_STATE_LOCKED` 改鎖 5 個方法（加 `updateBandages`）的 42.23.0 SHA；helper 恰 1 個 `instanceof IsoAnimal`、4 處原版呼叫（off／客戶端、玩家、動物 observe、抽樣）都不在 try 內。`BodyLastStateGateTest` 的 on 改成玩家照抄、動物不抄，jar 原版負對照也直接抄一隻動物；observe 的抽樣改成只數動物（原本用玩家與動物共用的呼叫序號，玩家剛好落在第 64 的倍數次時會吃掉抽樣，心跳可能印 `samples=0`；第二意見審查抓到），測試讓玩家佔第 64、128 次呼叫。這刀沒有改變玩家的行為，所以不影響 42.23 伺服器上的繃帶與傷口模型。

<a id="2dd"></a>
## 2dd. 動物與液體容器純觀測（W95，server，預設 observe）

**目的**：第八輪研究找到兩個比 W92–W94 大、但行為不等價的槓桿，要服主裁定：(1) 沒有任何連線收得到、而且沒在移動的動物改放原版 QUARTER 桶（每 4 幀更新一次，「每次 update 擲一次骰」的事件機率變 1/4，例如壓力 > 80 的懷孕流產）；(2) 虛擬動物每 N 幀跑一次（足跡密度變 1/N）。另有一個等價但比例沒量過的候選：液體容器更新只把 rainCatcher > 0 的實體交給迴圈。三者的收益都取決於正式服沒量過的數字，這刀只量、不改行為、不省時間。

**做法與手術**（三個探針共用一個 helper `zombie/characters/animals/MdcAnimalProbes`、一個開關、一行心跳；放在 `zombie.characters.animals` 才讀得到 package-private 的 `loadedCells`／`chunks`／`animals`）：
- **a0 虛擬動物**：併在 W56 既有的 `IsoWorld` ClassPatch，`updateThread()V` offset 255 唯一的 `invokestatic AnimalZones.updateVirtualAnimals()V`（前面 `"Update VA"` profile→`astore_2`，後面 `aload_2`；全 jar 只有這裡呼叫）同形改道 `MdcAnimalProbes.updateVirtualAnimals()V`，`expectedHits` 1。每次照原版呼叫並量 µs；心跳時在主執行緒掃一次 `AnimalManagerWorker.loadedCells`：cell 數、有虛擬動物或足跡的 chunk 數、虛擬動物數、其中遷徙群組沒有定義的（idle，原版 `VirtualAnimal.update` 第一行就 return）與有定義的（moving）、足跡數，附 JVM uptime，看規模是否隨開服時間長大。
- **F1 液體容器**：新 ClassPatch `FluidContainerUpdateSystem`，`updateSimulation()V` offset 19 唯一的 `invokevirtual EntityBucket.getEntities()`（前面 `aload_0`→`getfield fluidContainerEntities`，後面 `astore_2`）同形改道 `MdcAnimalProbes.fluidEntities(EntityBucket)ImmutableArray`，`expectedHits` 1。回傳原版同一個陣列，記 bucket 大小；每次讀一次 `ClimateManager.getPrecipitationIntensity() > 0` 記有降水的幀數 `precipFrames`；每 64 次掃一次陣列數 rainCatcher > 0 的實體，其中再數符合原版 `updateEntity` 汽油蒸發分支條件（`canPlayerEmpty()`、非空、主液體是 `Petrol`）的數量，並量這次唯讀掃描的 µs（迴圈對 rainCatcher ≤ 0 的實體什麼都不做，所以這個比例就是索引能省的部分）。非空與主液體不呼叫 `FluidContainer.isEmpty()`／`getPrimaryFluid()`：它們經 `getAmount()` 在快取失效時會 `recalculateCaches()`，寫回快取、各 `FluidInstance` 的比例並呼叫實體的 `onFluidContainerUpdate()`；探針改用 VarHandle 讀 `FluidContainer.fluids`，只呼叫 `FluidInstance.getAmount()`／`getFluid()` 與 `FluidContainer.getCapacity()`（本體只有 getfield）自己算，規則照原版 `recalculateCaches`：各液體量由尾到頭加總（和原版的 float 結果逐位相同），`容量 − 總量 < 0.001` 時總量夾成容量（所以容量 0 的容器有量也算空），總量為 0 視為空；主液體取第一個、後面的量嚴格大於才換。handle 取不到時不數汽油容器，心跳的 `petrolRcAvg`／`petrolRcMax` 印 `n/a`。`updateEntity` 只有蒸發與集雨兩個分支，集雨要有降水，所以 `precipFrames` 與汽油容器數決定「沒下雨時只處理裝汽油的集雨容器」值不值得做。
- **sim 動物降頻候選**：不加手術，W89 的 `IdleVehicleThrottle.add`（[2cx](#2cx)）入口對每隻 `IsoAnimal` 呼叫 `MdcAnimalProbes.sim`，之後照 W89 原路徑放進 bucket（不改 W89 對車的任何行為；2026-12-26 起動物改由 W138（[2eu](#2eu)）放，探針仍在最前面，所以 `animals` 是在場的動物數，W138 on 時不等於更新的次數）。只在主執行緒、每 16 幀抽一幀：「沒人收得到」＝每條連線 `!RelevantTo(x, y, (getRelevantRange()−2)×10 + 16)`（原版送出半徑再加 16 格）；「沒在移動」＝狀態是 `AnimalIdleState`、沒有路徑、沒在做行為、沒被驚動、沒有回應中的聲音、不在車上、沒被抱或牽、沒被吸引、沒在打架、沒著火、活著、不在鉤子上、不是剛從 meta 轉回。記兩者同時成立的比例 `wouldPct`，以及其中懷孕且壓力 > 80 的平均隻數 `pregStress`。
- W111（[2ds](#2ds)）起 F1 的改道目標換成 `MdcFluidDrySkip.entities`，由它在 try 外轉呼叫 `MdcAnimalProbes.fluidEntities`，探針的行為與計數不變。

**模式與 kill switch**：`-Dmdc.animalProbes=2|observe`（程式預設；`on` 與未知值也當 observe）、`0|off`，需重啟。只在伺服器生效。原版呼叫都不在 try 內（例外照原版上拋）；探針自己的例外（含首次生效、心跳、格式化與日誌鏈）只記 anomalies，前 5 次各記一行例外類別與訊息（`anomaly #<n> <F1|sim|scan|beat> <類別>: <訊息>`），不外拋（RuntimeException／LinkageError；Error 如 OOM／SOE 照常外拋，不被吞）。sim 在兩個判斷都完成後才計入 `animals`，例外不會讓 `wouldPct` 偏低。off 原樣轉呼叫、不計數、不記 log。

console（首次生效一行、每 5 分鐘一行 beat，由每幀必經的 a0 驅動）：

```text
[MinidoracatJavaPatch][AnimalProbes] beat mode=observe uptimeS=<s> vaCalls=<n> vaUsAvg=<µs> vaUsMax=<µs> cells=<n> chunks=<n> va=<n> vaIdle=<n> vaMoving=<n> tracks=<n> fluidCalls=<n> bucketAvg=<n> bucketMax=<n> rcAvg=<n> fluidScanUsAvg=<µs> fluidScans=<n> precipFrames=<有降水的幀數>/<fluidCalls> petrolRcAvg=<n|n/a> petrolRcMax=<n|n/a> simFrames=<n> animals=<n> unseenPct=<%> stillPct=<%> wouldPct=<%> pregStress=<n> simUsAvg=<µs> anomalies=<n>
```

**判讀**：`vaUsAvg × FPS` 是虛擬動物每秒耗時，`va`／`vaIdle`／`cells` 隨 `uptimeS` 上升就是「AnimalCell 整場不卸載」在累積；`(bucketAvg − rcAvg) / bucketAvg` 是 F1 索引能濾掉的比例、`fluidScanUsAvg × fluidCalls / 300` 約是可省的上限；`petrolRcAvg` 是所有抽樣幀的平均（不分有沒有降水）；`rcAvg − petrolRcAvg` 只在乾溼幀容器組成相近時能當乾燥幀（`fluidCalls − precipFrames`）可濾掉件數的估計；`wouldPct` 就是降頻比例 f（研究估中間約 38 ms/s，範圍 7–116），`pregStress` 給服主判斷流產機率變 1/4 的影響量級。`animals` 是抽樣幀的平均動物數。

**守門與驗證**：
- SmokeCheck：原版前提——`updateThread` 恰 1 個 `updateVirtualAnimals` 且語境如上、全 jar 只有這裡呼叫；`updateSimulation` 恰 1 個 `getEntities` 且語境如上；15 個原版方法本體 SHA 鎖（`ANIMAL_PROBES_LOCKED`，各配負對照）：`AnimalZones.updateVirtualAnimals`、`VirtualAnimal.update`（idle 的定義）、`FluidContainerUpdateSystem.updateSimulation`／`updateEntity`（只對 rainCatcher > 0 做事，兩個分支的條件）、`FluidContainer.getRainCatcher`／`isQualifiesForMetaStorage`／`canPlayerEmpty`／`isEmpty`／`getPrimaryFluid`／`getCapacity`／`recalculateCaches(ZZ)`（探針自己算的非空與主液體照的就是後四個：加總順序與容量夾值）、`FluidInstance.getAmount`／`getFluid`（只有 getfield）、`Fluid.getFluidTypeString`、`ClimateManager.getPrecipitationIntensity`（汽油與降水欄位讀的就是這些）；`FluidContainer.fluids` 是 `ArrayList`，探針整個 class 不呼叫 `FluidContainer.isEmpty`／`getPrimaryFluid`／`getAmount`。手術後兩處只差改道；W56 的「IsoWorld 非目標方法不變」把 `updateThread` 列為例外，`FluidContainerUpdateSystem` 其餘方法不變。helper 契約：a0 原版呼叫 2 處、F1 原版呼叫 1 處都不在 try 內；`sim`／`unseen`／`still` 沒有 putfield、不呼叫 setter；W89 `add` 在第一個 `bucket.add` 之前恰呼叫 1 次 `sim`（所以 W89 `off` 時動物仍先經這個只計數的探針，要完全原版另加 `-Dmdc.animalProbes=off`）。W89 原有的守門與 `IdleVehicleThrottleTest` 全部照舊。
- `MdcAnimalProbesTest`（`build.ps1` [9zzi/10]，observe、off、logthrow 三個 JVM）：a0 照原版呼叫（原版開頭會清掉 `doneVirtualAnimals`，放進去的哨兵被清掉）；loadedCells 掃描（2 個 cell 其中一個沒有 chunks、3 個有內容的 chunk、3 隻虛擬動物 2 隻 idle、1 個足跡）；F1 64 次都回原版同一個陣列、第 64 次抽樣數到 7 個實體中的 4 個 rainCatcher > 0（0、負數、沒有液體容器的不算），其中裝真 `Fluid` 的汽油容器 1 個（裝水的不算）；汽油容器的快取標成失效，掃描後 `cacheInvalidated` 仍為 true、快取量仍為 0、實體的 `onFluidContainerUpdate` 呼叫 0 次；容量夾值與原版 `isEmpty()` 相同（容量 0、裝汽油的容器兩邊都判空，容量 10 兩邊都不空、探針判汽油）；前 32 次降水強度 0、後 32 次 0.5（設真 `ClimateManager` 的值），`precipFrames=32/64`；sim 一條連線、4 隻動物（近的、遠而閒置、遠而在走、遠而閒置且懷孕壓力 90），只數 frame % 16 == 0 的幀、別的執行緒不數，`wouldPct` 50、`pregStress` 1，動物狀態與座標不變；心跳欄位；sim 的例外（動物替身的 `getCurrentState` 拋）不計入 animals、anomalies 1、記一行例外類別與訊息；off 不計數、原版照樣被呼叫、沒有本 tag 的記錄。`logthrow` JVM（observe）：DebugLog 輸出導到會拋例外的串流，首次生效、心跳與 anomaly 記錄爆掉時 a0 照原版呼叫（哨兵被清掉）、F1 回原版同一個陣列、例外不外拋；最後串流改拋 `OutOfMemoryError`，a0 先跑完原版、心跳時它照常拋出。

**實機 E2E**（2026-11-02，`javapatch-e2e` 的 `animal-cuts-mp`，W92–W95 同一批，dist ea77779；玩家旁 400 隻家畜，中間坐車 60 秒）：observe、on、原版三輪 `RESULT PASS`，情境結果三輪相同。observe：W92 稽核 32 次、W93 `hoistAudits` 188540 且 `hoistMismatch` 0（坐車那段 `passthrough` 約 400 隻 × 673 tick）、W94 動物 postupdate 每 5 分鐘約 120 萬次、W95 `stillPct` 80–85；on：W92 每 5 分鐘跳過約 3000 次迴圈、W93 每對都用快取、W94 每 5 分鐘跳過約 121 萬次。兩輪停用、anomalies、linkage 都是 0。功能輪沒有獨佔量測，省下的時間以正式服 observe 心跳（`loopUsAvg`、`usAvg`）為準。

**部署**：manifest 新增 `zombie/characters/animals/MdcAnimalProbes.class` 與 `FluidContainerUpdateSystem.class`，`IsoWorld.class`、`IdleVehicleThrottle.class` 換新。W92–W95 那一批合計 180 → 185 個 class（83 個 patched class、262 個命中點、102 個 helper；歷史批次數字）。之後 F1 的汽油與降水欄位多 1 個 helper（`zombie/characters/animals/MdcAnimalProbes$Fluids.class`）、`MdcAnimalProbes.class` 內容更新，沒有新增手術點。

**退場**：拿到數字、服主裁定之後，a0／sim 併入要做的那一刀或撤掉，F1 依比例決定要不要做索引（2026-12-26 服主核准「離所有玩家 20 格以外又沒在動」的動物降頻，另做成 W138；sim 的條件是「沒有連線收得到」，比較嚴，留著當對照）；SmokeCheck 變紅時先重新核對，不改斷言或 SHA 讓它變綠。

<a id="2de"></a>
## 2de. 步行瞬移觀測與踢人（W96，server，預設 observe）

**事件**：2026-11-06 正式服一個帳號（Player-O）用外掛瞬移三次，反作弊記到 `Anti-cheat="Speed" … PlayerPacketReliable: speed=6174.87 > limit=20`、`149.71`、`591.90`，`action="Log"`。本服 `AntiCheatSpeed=3`（只記 log），他在服上停留 43 分鐘、破壞兩處據點，管理員手動封鎖 SteamID 才停。

**原版機制**（42.21.0）：
- 每一包步行封包（`PlayerPacketReliable`／`PlayerPacketUnreliable`）在處理前先跑 `AntiCheatSpeed.validate`，它先呼叫 `PlayerPacket.resetMovable()` 把封包位置交給玩家的 `NetworkCharacterAI$SpeedChecker.set`，再拿取樣器的速度比上限。
- `SpeedChecker.set` 每秒最多取樣一次：速度＝上一個取樣點到這一包位置的距離 × 1000 ÷ 兩次取樣相隔的毫秒。兩次取樣之間的封包沿用上一次的速度，所以一次瞬移會讓接下來約一秒內的每一包都不合格。
- `reset()` 之後 15 秒不取樣，第一次取樣只記位置（基準點）。`reset()` 在玩家物件建立（登入、重生）與 `GameServer.sendTeleport` 時執行；伺服器自己發起的傳送（`/teleport`、`/teleportto`、`/teleportplayer`、管理面板的傳送、安全屋踢出、NoClip 反作弊拉回）全都經過 `sendTeleport`，所以不會被算成瞬移。伺服器 Lua 的 `teleportTo`／`setX` 只改伺服器端的座標、不送給客戶端，取樣器只看封包位置，也不受影響；客戶端自己 `teleportTo`（MOD 或外掛）則不會重設。
- 步行上限是 20 格／秒；坐在車上，或封包帶著撞到自己的車而且位置在那台車的軌跡附近時，改用 `SpeedLimit`。角色有 TeleportToPlayer、TeleportToCoordinates、TeleportPlayerToAnotherPlayer、UseFastMoveCheat 任一權限時完全不檢查。
- 不合格時只依選項處理，而且這一包不處理。取樣器已經記下新的位置，下一次取樣的距離正常就放行：設成 3（只記 log）時，伺服器約一秒後就接受瞬移後的位置。設成 2（踢）時以「不合格的封包數」累計，滿 4 就踢（每 150 秒減 1），一次瞬移後一秒內的每一包都算；登入後的位置修正、網路延遲後的追趕也會一次累計好幾包。

**正式服資料**（2026-08-30 起 413 輪 log，ServerAnalyze 查）：`PlayerPacketReliable` 觸發 1,481 次、92 個帳號。外掛以外超過 150 的有 5 個帳號，其中兩個在登入後 16、27 秒（推測是登入後的位置修正，速度 563、2,808），一個在同一分鐘有車輛物理異常、原版用的上限是 150（被車撞），兩個疑似外掛：一個同時段送了健康作弊指令，另一個的客戶端回報的位置每 2–7 秒在原地和 9,000 多格外的點之間來回（推測是改過的客戶端回報假位置）。另有一個帳號上線那一秒位置跳到 4,000 多格外又跳回（推測是封包到達順序），落在原版重設後不取樣的 15 秒內。外掛的第二次瞬移只有 592。單看速度分不出外掛：150、300、1,000 都會踢到登入後的位置修正。

**做法**：沿用原版同一次取樣，另外判斷。權限、踢人、log 的帳號一律看送出這包的連線（原版 `AntiCheatSpeed` 也是看 `connection.getRole()`）。封包裡的玩家不是這條連線自己的玩家時（`foreign`），這次取樣不算在那位玩家頭上，也不當他的起點：記一行 `foreign`（帶送出的連線與那位玩家），速度達門檻時 `action=` 照第 6 步處置送出的連線（不看車輛與寬限期：正常的客戶端只送自己的玩家）；那位玩家自己的下一次取樣改從他上一次自己的取樣點與時間算速度。沒經過 `validate` 頭部（不知道送出的連線）的取樣不判，計 anomalies。其餘只看速度超過 20（原版會記的那些）的取樣，依序：
1. 送出的連線有上述原版免檢的權限：只計數、不記 log。
2. 這一包在車上，或上一個取樣點是車上的取樣（下車後第一次步行取樣，起點是車的位置），而且速度不超過原版的車輛上限 `SpeedLimit`：`exempt(vehicle)`（原版下車那一次比的是步行上限 20，本刀放寬到車輛上限）。超過就往下判，下車後立刻瞬移不能靠這條過。
3. 被車撞而原版改用車輛上限：`exempt(hitVehicle)`，不看速度（Player-T 就是被出錯的車撞飛，856 格／秒）。
4. 速度低於門檻（預設 150 格／秒）：`below`。
5. 寬限期內、而且是這次重設後第一次達門檻的跳動：`exempt(grace)`。寬限期是原版重設後的基準點起 60 秒（預設），或登入、伺服器傳送後 15 秒（原版不取樣）＋60 秒（重設時坐在車上、基準點由車輛封包取走時靠這兩個時間補上）。登入、重生、伺服器傳送都會重設，所以三者都有寬限期；只有真的重設（新的玩家物件、伺服器傳送）後的第一次取樣算基準點，客戶端送的座標不會重開寬限期。登入後的位置修正只跳一次，寬限期內第二次跳動照樣判，重連或被伺服器傳送後只能白跳一次。
6. 其餘：observe 記 `would-kick`；kick 用原版反作弊的 `AntiCheat.doKickUser` 踢送出的連線（寫 userlog Kicked、送 `UI_Policy_Kick`、斷線）。連線沒有完全連上時記 `would-kick(notConnected)`、角色有 CantBeKickedByAnticheat 時記 `would-kick(cantBeKicked)`，兩者原版 `AntiCheat.act` 同樣不踢。

每次取樣最多一行（原版逐包記）；kick 行一律印，其他行每次啟動最多 2000 行；每 10 分鐘一行 beat。速度達門檻的跳動若在 60 秒內落回上一個還沒配對的起跳點附近（半徑是起跳距離的 10%，至少 50 格），那一行標 `back=#<起跳那行的編號>/<秒>`：客戶端回報假位置時常是「跳到遠處、幾秒內又跳回原地」，兩下都會很大，成對標出來方便人看（起跳那行沒印時編號是 0）。只看步行封包：`VehiclePhysicsPacket` 自己呼叫 `set`（載具封包一般玩家常觸發，不拿來踢人）。依賴 `AntiCheatSpeed` 不是 4（停用時原版不呼叫 `resetMovable`，本刀沒有輸出）。

**限制**：被車撞的豁免不看速度，有已知的繞過條件（細節不在此公開）。`foreign` 那種封包本刀只負責不算錯人、達門檻時處置送出的連線，原版照樣處理封包內容（伺服器端驗證另案處理，細節不在此公開）。寬限期每次重設可以白跳一次（重連、被伺服器傳送後），會記 `exempt(grace)` 行。

**手術**（新 ClassPatch `AntiCheatSpeed`、`PlayerPacket`，既有的 `GameServer` ClassPatch 加一個方法）：
- `AntiCheatSpeed.validate(UdpConnection,INetworkPacket)Ljava/lang/String;`：頭部 headCall `aload_1`／`aload_2`→`TeleportWatch.begin(UdpConnection, INetworkPacket)`，記下送出這包的連線與步行封包（全 jar 只有它呼叫 `resetMovable`），`expectedHits` 1。
- `PlayerPacket.resetMovable()V`：唯一的 `invokevirtual NetworkCharacterAI$SpeedChecker.set(FFZLBaseVehicle;)V`（javap offset 54，方法最後一個呼叫）同形改道 `TeleportWatch.set(SpeedChecker, float, float, boolean, BaseVehicle)`，`expectedHits` 1。helper 先讀取樣器上一個取樣點、時間與是否在車上（反射，class init 時取欄位，找不到就本次啟動照原版），原樣呼叫一次原版 `set`，`lastTime` 或位置改變（＝有新取樣）才判斷。
- `GameServer.sendTeleport(IsoPlayer,FFF)V`：唯一的 `invokevirtual NetworkPlayerAI.resetSpeedLimiter()V`（offset 58）同形改道 `TeleportWatch.resetSpeedLimiter(NetworkPlayerAI)`，原樣重設後記下伺服器傳送的時間（寬限期與 log 的 `tp=`；這位玩家還沒有步行取樣時也建一份狀態），`expectedHits` 1。

**模式與 kill switch**：`-Dmdc.teleportWatch=2|observe`（程式預設，未知值也是）、`1|kick|on`、`0|off`（照原版，不建狀態、不記 log）；`-Dmdc.teleportWatchSpeed`（格／秒，預設 150，須大於 20）、`-Dmdc.teleportWatchGraceSec`（預設 60）。都要重啟。原版 `set`／`resetSpeedLimiter` 在 try 外各恰呼叫一次；判斷與 log 只 catch `RuntimeException`／`LinkageError`（讀欄位另加 `ReflectiveOperationException`）計 anomalies，Error 照常外拋。封包與 RCON 指令都在主執行緒處理，狀態不加鎖。

console（首次生效一行；每次超過 20 的取樣一行；每 10 分鐘一行 beat）：

```text
[MinidoracatJavaPatch][TeleportWatch] 首次生效（-Dmdc.teleportWatch=0|off 照原版、1|kick 踢人）mode=observe limit=150.0 graceSec=60 reflect=ok
[MinidoracatJavaPatch][TeleportWatch] would-kick user="<帳號>" steamid=<SteamID> speed=<格/秒> dist=<格> dtMs=<ms> from=<x>,<y> to=<x>,<y> packet=PlayerPacketReliable login=<s> spawn=<s> base=<s> tp=<s|-> veh=<s|-> walk=<x>,<y>/<s>|- srv=<x>,<y> back=<#n/s|-> gapMs=<ms> ping=<ms> mode=observe limit=150.0 (#<n>)
[MinidoracatJavaPatch][TeleportWatch] foreign sender="<送出的帳號>" steamid=<SteamID> player="<被冒用的帳號>" speed=<格/秒> dist=<格> dtMs=<ms> from=<x>,<y> to=<x>,<y> packet=<封包> action=<-|would-kick|kick|would-kick(notConnected)|would-kick(cantBeKicked)> mode=observe limit=150.0 (#<n>)
[MinidoracatJavaPatch][TeleportWatch] beat samples=<n> wouldKick=<n> kicked=<n> exempt=<n> adminSkipped=<n> foreign=<n> lines=<n> players=<n> anomalies=<n> mode=observe
```

欄位：`login` 是距登入（`setFullyConnected`）秒數，`spawn` 是距這個玩家物件第一包步行封包（或第一次伺服器傳送），`base` 是距原版基準點，`tp` 是距最近一次伺服器傳送，`veh` 是距最近一次車上的取樣（下車），`walk` 是這一包之前他自己上一次步行取樣的位置與距今秒數（上一個取樣在車上時，就是上車前最後一個步行點），`srv` 是判斷當下伺服器上那位玩家的位置（這一包還沒套用；伺服器上還坐在車上時，步行封包在反作弊之前就被原版丟掉，所以有判斷行就表示伺服器已經讓他下車），`back` 是這一下跳回哪一行的起跳點、相隔幾秒，`gapMs` 是這次取樣期間最大的封包間隔（大＝網路延遲後的追趕）。

**判讀**：observe 期間看 `would-kick` 行：都是外掛就可以開 kick；有正常玩家，看 `gapMs`、`base`、`veh` 判斷是哪一種漏網的情況，再調門檻或寬限期；坐車之後的跳動看 `to` 是不是等於 `walk`（跳回上車前的點）、`srv` 在哪一邊。坐車期間被伺服器傳送過的話，`walk` 可能是傳送前的點，要和 `tp`、`walk` 的秒數一起看。`below` 行是門檻以下的分布，`exempt(grace)` 行是登入後位置修正的大小（同一次重設後出現第二行 would-kick、`base` 很小，就是位置修正跳了兩次）。出現 `foreign` 行就是有連線送別人的步行封包，看 `sender`；正常客戶端不會這樣送。

**守門與驗證**：
- SmokeCheck：存在理由——全 jar 呼叫 `SpeedChecker.set` 的只有 `PlayerPacket.resetMovable` 與 `VehiclePhysicsPacket.resetMovable`；呼叫 `resetMovable` 的只有 `AntiCheatSpeed.validate`（頭部記下的連線就是送出這包的連線），也沒有人以 `PlayerPacket`／`PlayerPacketReliable`／`PlayerPacketUnreliable` 的具體型別直接呼叫它；對 `NetworkPlayerAI.resetSpeedLimiter` 的呼叫只有 `GameServer.sendTeleport`；寫 `connectionTimestamp` 的只有建構子與 `setFullyConnected`（`login` 的依據）；兩種步行封包都沒覆寫 `resetMovable`。8 個原版方法本體 SHA 鎖（`TELEPORT_WATCH_LOCKED`，各配負對照）：`SpeedChecker.set`／`reset`／`isVehicle`、`NetworkCharacterAI.resetSpeedLimiter`、`AntiCheatSpeed.validate`、`PlayerPacket.resetMovable`、`UdpConnection.setFullyConnected`、`AntiCheat.doKickUser`。手術後 `validate` 只多頭部三條指令、`resetMovable` 與 `sendTeleport` 只差改道，`AntiCheatSpeed`、`PlayerPacket` 其他方法不變。helper 契約：`set` 的三條路徑（off、反射失敗、正常）各呼叫一次原版 `set`、都不在 try 內；`resetSpeedLimiter` 恰一次原版呼叫、不在 try 內；全 class 只有兩處 `doKickUser`（自己的跳動、`foreign` 的送出者）；catch 型別只有上述幾種、每個 `DebugLog.log` 都在 try 內（負對照：把 catch 放寬成 Throwable、拿掉 beat 的 try 都會紅）。
- `TeleportWatchTest`（`build.ps1` [9zzj/10]，observe、kick、off、vanilla 四個 JVM，自驗 argv 與類別來源）：跑真的 `PlayerPacket.resetMovable` 與 `AntiCheatSpeed.validate`（observe／kick／off 是 dist 手術後，vanilla 是 jar 原版），玩家是配置出來的 `IsoPlayer` 加真的 `NetworkPlayerComponent`／`NetworkPlayerAI`／`SpeedChecker`，每位玩家有自己的配置連線（擁有他、沒完全連上），取樣時間用反射控制。每一包都和直接呼叫原版 `set` 的雙胞胎比位置、是否在車上與速度（改道不改原版結果）。情境：玩家物件剛建立不取樣、基準點、寬限期內 600 格、20 格／秒以下不記、下車那一次 60 格（豁免）與下車後 6000 格（不豁免）、伺服器傳送後的基準點與寬限期、同一次重設內進出 (0,0) 不重開寬限期而且照判、伺服器傳送建立的狀態第一包不算封包間隔、送出的連線有權限只計數、看連線登入時間的寬限期（30 秒前登入 → exempt(grace)）、沒經過 `begin` 不判；另一條連線經真的 `validate` 送這位玩家的封包 → `foreign` 行（帶送出的連線、達門檻 `action=would-kick`），他自己的下一次取樣從他自己的起點算（回原處不記、在別人送的位置旁邊或停在那裡都照判）。判斷順序表、`foreign` 處置函式、寬限期函式（基準點 59／61 秒、登入與伺服器傳送 74／76 秒）、踢人處置函式（沒完全連上、CantBeKickedByAnticheat 都不踢）。回歸表（正式服 7 個帳號，代號 Player-O～U）：Player-O 6174.87、591.90 → would-kick，149.71 → below；Player-P 2808（登入後 27 秒）、Player-Q 563（16 秒）→ exempt(grace)；Player-R 12048 在 74 秒 → exempt(grace)、199／613 秒 → would-kick；Player-S 2974（233／594 秒）→ would-kick；Player-T 856（被車撞）→ exempt(hitVehicle)（判斷函式）。另兩筆照正式服的位移與時間、座標換成假的：Player-R 10-04 在原地與 9,000 多格外的點之間來回（原地 → 遠處 → 遠處 230 格 → 原地附近 61 格 → 走回原地 → 遠處 → 原地，距登入 613 秒）→ 5 行 would-kick，兩次跳回原地各標 `back=` 指回自己的起跳那行，遠處到遠處、走回原地不標；Player-U 上線那一秒的來回（約 4,557 格又跳回）在原版重設後 15 秒內 → 不取樣、不記。kick 對沒完全連上的連線記 `would-kick(notConnected)`、不踢（真的踢人由本機 E2E 的 kick 輪驗）；off 零行、不建狀態。另有「坐車後步行封包先回上車點、下一包才回車旁」：去程 `exempt(vehicle)`、回程照門檻判，兩行帶 `walk=`（上車前最後一個步行點）與 `srv=`。
- 實機 E2E（2026-11-07，家族 E2E 情境 `teleport-watch-mp`；本機 42.21.0 專用伺服器以 dist 為 classpath 最前面，ini 照正式服 `AntiCheatSpeed=3`、`AntiCheatNoClip=4`，測試帳號是一般帳號）：玩家上線 20 秒自己 `teleportTo` 往東 300 格、100 秒往南 400 格、約 9 秒後跳回，最後由伺服器 RCON `teleportto` 傳送一次。原版：伺服器照樣接受新位置，每次跳動只有 `Anti-cheat="Speed"` 逐包記好幾行，沒有人被踢（紅燈）。observe：早跳記 `exempt(grace)`、晚跳記 `would-kick`、跳回記 `would-kick back=#2/9s`，RCON 傳送零行。kick：早跳 `exempt(grace)`、晚跳 `kick`，connections log 有 `event="force-disconnect" message="MdcTeleportWatch"`，客戶端顯示原版的被踢畫面。off：零行，原版 log 照記。四種模式在兩台機器（其中一台沒有 GPU，客戶端約 3 FPS）各跑一次，判定相同。

**部署**：manifest 新增 `zombie/mdc/TeleportWatch.class`、`TeleportWatch$State.class`、patched `zombie/network/anticheats/AntiCheatSpeed.class`、`zombie/network/packets/character/PlayerPacket.class`，`GameServer.class` 多一個命中點。

**退場**：官方讓 `AntiCheatSpeed` 不再逐包累計、或自己排除登入後的位置修正時重估；SmokeCheck 鎖了取樣器與 `validate` 的本體，官方改它們時會變紅，先重新核對判斷。

**2026-11-10 42.22.2 對版**：三個掛點逐指令相同（`AntiCheatSpeed.validate`、`PlayerPacket.resetMovable`、`GameServer.sendTeleport`；SHA 鎖照綠），保留。`PlayerPacket` 的玩家欄位從 `PlayerID id` 改成 `ConnectionPlayer player`：伺服器只以送出連線的 slot 解析，解析不到時 `isConsistent` 為 false、封包在反作弊之前就被丟掉（兩種步行封包的 `anticheats` 只剩 Power、Speed、NoClip），所以 `foreign` 分支在 42.22 走不到；程式保留當防線（TIS 退回查全服表時照樣記）。`NetworkPlayerAI.speedChecker` 是從 `NetworkCharacterAI` 繼承的 public final 欄位，helper 參照檢查報的缺欄位是誤報（javac 與測試都過）。`TeleportWatchTest` 的封包玩家改用 `packet.player.setPlayer`；observe／kick／off／vanilla 四組態綠。

<a id="2df"></a>
## 2df. Steam 模式也擋 IP 封鎖（W97，server，預設 on）

**原版缺陷**：`ServerWorldDatabase.authClient(String,String,String,long,int)` 只在 `!SteamUtils.isSteamModeEnabled()` 時查 `bannedip`，Steam 模式完全跳過。`/banip`（`BanSystem.BanIP`）只寫 `bannedip`；`/banuser … -ip`（`BanUserByIP`）另外封鎖並踢掉當下那個帳號，但寫進 `bannedip` 的位址同樣不擋之後的登入。所以 Steam 模式的伺服器封了 IP，同一個 IP 換一個 Steam 帳號照樣進得來。原版自己知道 Steam Relay 連線拿不到真 IP：`BanIP` 拒絕封鎖正在被 Relay 連線使用的位址，`BanUserByIP` 拒絕封鎖 Relay 連線的玩家。

**修補**：W23 已把兩個登入封包（`LoginPacket`、`GoogleAuthKeyPacket`）的 `authClient` 呼叫改道到 `MdcAccountGate.authClient`（[2ak](#2ak)），它在委派原版之前先呼叫 `MdcSteamIpBan.check`，沒有新的手術。Steam 模式、位址不是 `127.0.0.1`／`localhost`（與原版同樣的豁免），而且正在登入的連線（SteamID 與位址都相同的那一條）是直連（`ConnectionType.UDPRakNet`）時，用原版同一句 SQL（`SELECT reason FROM bannedip WHERE ip = ?`）查；查到就回原版非 Steam 分支同樣的結果（`authorized=false`、`bannedReason`、`Roles.getDefaultForBanned()`），之後由原版 `LoginPacket` 記 `access denied: user "…" is banned`、送 `AccessDenied` 並斷線。Relay 連線（`ConnectionType.Steam`）、找不到連線、非 Steam 模式都照原版。連線型別既不是直連也不是 Relay（native 還沒回報，`Disconnected`）時不查、放行，記一行 `skip type=…`，免得直連其實都落在這裡而看不出來。

**限制**：只擋直連。玩家改用 Steam Relay 連線（位址是共用的轉送位址）時擋不到，要配 SteamID 封鎖或防火牆。IP 封鎖會擋到同一個位址的所有人（家人、網咖、電信業者的共用 IP）。

**開關**：`-Dmdc.steamIpBan=0|off` 照原版（需重啟）；與 W23 的 `-Dmdc.accountGate` 各自獨立。查詢或找連線失敗一律放行並記一行 `fail-open`（同 W23：登入閘門壞掉不該把全服鎖在門外）；記 log 失敗不改變擋或放的結果。

console：

```text
[MinidoracatJavaPatch][SteamIpBan] 首次生效（-Dmdc.steamIpBan=0|off 照原版）mode=on steam=true
[MinidoracatJavaPatch][SteamIpBan] deny user="<帳號>" ip=<位址> steamid=<SteamID> type=UDPRakNet (denied=<n> checked=<n> relaySkipped=<n> noConnection=<n> otherType=<n>)
[MinidoracatJavaPatch][SteamIpBan] skip type=Disconnected user="<帳號>" (otherType=<n>)
```

**守門與驗證**：
- SmokeCheck：存在理由——原版 `authClient` 第一個 `isSteamModeEnabled` 後接 `ifne`，跳過 `bannedip` 查詢（官方改成 Steam 模式也查就撤刀）；4 個原版方法本體 SHA 鎖（`STEAM_IP_BAN_LOCKED`，各配負對照）：`ServerWorldDatabase.authClient`、`LoginPacket.processServer`、`GoogleAuthKeyPacket.processServer`、`BanSystem.isIpUsedBySteamRelayConnection`；helper 用原版同一句 SQL；`MdcAccountGate.authClient` 恰一次 `MdcSteamIpBan.check`、在委派原版之前。W23 原有的守門照舊。
- `MdcSteamIpBanTest`（`build.ps1` [9zzk/10]，on、off 兩個 JVM）：記憶體 SQLite（建表與原版 DDL 相同）。判斷表（Steam 模式 × 位址 × 連線型別：只有 Steam 模式＋非本機位址＋直連才查）；位址在表內擋（reason 是 NULL 時 `bannedReason` 是空字串）、不在表內放行；Relay、找不到連線、本機位址、非 Steam 模式即使在表內也放行；封鎖結果與原版非 Steam 模式 `authClient` 對同一個位址回的結果逐欄相同；原版 Steam 模式不查（負對照）；找連線要 SteamID 與位址都相同；查詢失敗（連線已關）放行、`failedOpen` +1。
- 實機 E2E（2026-11-07，家族 E2E 情境 `steam-ip-ban-mp`；本機 42.21.0 Steam 模式專用伺服器以 dist 為 classpath 最前面，客戶端是登入 Steam 的遊戲本體，從本機的區網位址直連）：開客戶端前用 RCON `banip` 封鎖那個區網位址。on：伺服器記 `[SteamIpBan] deny … type=UDPRakNet`，user log 記 `access denied: user "test" is banned.`，客戶端收到原版的封鎖訊息、進不了遊戲。`-Dmdc.steamIpBan=off`（等於原版）：同樣封鎖後照樣進場（紅燈）。沒有封鎖時照常進場；客戶端改從 `127.0.0.1` 連（本機豁免）也照常進場。四輪都沒有 `skip type=` 行：直連登入時 native 已回報連線型別。

**部署**：manifest 新增 `zombie/network/MdcSteamIpBan.class`，`MdcAccountGate.class` 換新。部署前先看一次 `bannedip`（`SELECT ip, username, reason FROM bannedip`）：Steam 模式以前寫進去的列從沒生效過，上線後全部開始擋，其中可能有已經換人用的浮動 IP。W96–W97 合計 185 → 190 個 class（85 個 patched class、265 個命中點、105 個 helper）。

**退場**：官方讓 Steam 模式也查 `bannedip` 時撤刀（SmokeCheck 的存在理由會紅）。

**2026-11-10 42.22.2 對版**：沒有手術；`GoogleAuthKeyPacket` 逐方法相同、`LoginPacket` 只差 debug 資訊，4 個 SHA 鎖與存在理由照綠（42.22 仍只在非 Steam 模式查 `bannedip`）。`MdcSteamIpBanTest` on／off 綠。

---

<a id="2dg"></a>
## 2dg. 沒人開的車被客戶端搬動的觀測與授權申請檢查（W99，server，預設 enforce）

**起因**（2026-11-12 正式服）：一個帳號在別人的據點裡搬動了 40 台車，其中幾台有綁車保護，最遠 145 格。伺服器沒有他坐進這些車的紀錄，綁車 MOD 也沒有記到他坐在受保護的車上。伺服器端查得到的只有每小時車輛資料庫快照的座標差。

**原版缺陷**：車輛物理同步的伺服器端驗證有缺口，沒坐在車上的人可能把車搬走。缺口細節不在公開文件描述。

**修補**：`VehiclePhysicsPacket.processServer` 頭部 headCall（slots 0、2）記下封包與送出的連線；原版通過檢查之後的第一個呼叫、全方法唯一的 `BaseVehicle.setClientForce` 同形改道（這時車的位置還是舊的），helper 原樣呼叫一次原版，再比對封包的新位置，只寫 log、不擋。`VehicleCollidePacket.processServer` 頭部 W46 的 helper（[2bi](#2bi)）先把封包轉給同一個 helper 判定，同方法唯一的 `BaseVehicle.authorizationServerCollide` 同形改道到 helper 照判定執行（掛在 W46 既有的 ClassPatch 上，`expectedHits` 1→2）。新 ClassPatch `VehiclePhysicsPacket`（兩個子類別不覆寫 `processServer`），helper `zombie.network.packets.vehicle.MdcUnseatedVehicleWatch`。伺服器自己搬的車（MOD 在伺服器設位置、W64 抬回地面）不經過這裡，不會記。

**授權申請檢查**（enforce）：伺服器處理碰撞授權申請與歸還（`VehicleCollide`）前加兩個檢查，都是原版客戶端本來就符合的送出條件：

| 封包 | 檢查 | 不符合時 |
|---|---|---|
| 申請（`collide=true`） | 指名的玩家必須屬於送出的連線（查不到玩家也算不符合） | 不交授權，記 `collide-request suspect=notOwnPlayer … action=refused` |
| 歸還（`collide=false`） | 指名的玩家必須是這台車的駕駛（不指名的歸還照原版） | 當成不指名的歸還（原版 `(-1, false)`，車與拖車夥伴收回伺服器），記 `release-to-player … action=released` |

擋下後讓送出連線對本車與拖車夥伴的既有授權快取失效（與 W46 相同做法，不新建快取），下一輪授權同步把伺服器的真正授權送回那個客戶端。上表以外的申請與歸還、以及車輛物理包照原版處理。有印出 `collide-request` 或 `release-to-player` 明細而沒被擋下時，該行以 `action=logged` 結尾。判定本身拋例外時照原版處理、只計 `anomalies`。

**記什麼**：沒有駕駛的車被客戶端回報的位置搬動時，同一台車短時間內的搬動累計起來算（分段搬也算總距離；有人坐上駕駛座或被拖走就重新起算）。`kind` 分四種：

| kind | 意思 | 記不記 |
|---|---|---|
| `towed` | 被同一位玩家開的車拖著，或拖著那台車 | 只計數 |
| `pushed` | 那位玩家正在開旁邊的另一台車（撞開路邊的車） | 累計達門檻、收段時記 `moved` |
| `unseated` | 那位玩家沒在開車，或開的車不在旁邊 | 累計達門檻當場記 `moving`，收段記 `moved` |
| `noPlayer` | 找不到那位玩家 | 同上 |

另外，不符合原版客戶端送出條件的碰撞授權申請記一行 `collide-request`，帶玩家的歸還記 `release-to-player`。每一行帶：車（sqlId／vid、車型）、起訖座標、距離、秒數、包數、帳號與 SteamID、授權、那位玩家當時坐在哪、玩家離車多遠、授權怎麼來的（`grant=`）。分段搬時中途換過帳號的，另外記 `earlierUsers=`。帳號的控制字元、引號與逗號換成 `?`。

console：

```text
[MinidoracatJavaPatch][UnseatedVehicleWatch] 首次生效（-Dmdc.unseatedVehicleWatch=observe 只記不擋、0|off 照原版）minTiles=5.0 mode=<enforce|observe> accepted=<n> …
[MinidoracatJavaPatch][UnseatedVehicleWatch] moving kind=unseated vehicle=<sqlId>/<vid> <車型> from=<x>,<y> to=<x>,<y> dist=<格> secs=<秒> packets=<n> user="<帳號>" steamid=<SteamID> auth=<授權> pid=<onlineID> seat=<none|driving …|seat<n> …> playerDist=<開始>/<結束> grant=<collide(…)|release(…)|other> [earlierUsers="<帳號>,…"]
[MinidoracatJavaPatch][UnseatedVehicleWatch] moved kind=<pushed|unseated|noPlayer> …（欄位同上，起訖是整段累計）
[MinidoracatJavaPatch][UnseatedVehicleWatch] collide-request suspect=<原因> user="<帳號>" steamid=<SteamID> pid=<onlineID> vehicle=<sqlId>/<vid> <車型> at=<x>,<y> auth=<授權> requester=<…> action=<refused|logged>
[MinidoracatJavaPatch][UnseatedVehicleWatch] release-to-player user="<帳號>" steamid=<SteamID> pid=<onlineID> own=<yes|no> vehicle=<sqlId>/<vid> <車型> at=<x>,<y> auth=<授權> driver=<none|other> action=<released|logged>
[MinidoracatJavaPatch][UnseatedVehicleWatch] beat mode=<enforce|observe> accepted=<n> episodes=<n> towed=<n> pushed=<n> unseated=<n> noPlayer=<n> moving=<n> logged=<n> requests=<n> suspect=<n> releaseToPlayer=<n> refused=<n> forcedRelease=<n> open=<n> userCapped=<n> anomalies=<n>
```

AutoDrive／Tesla 的召喚是合法的車外授權，會記成 `kind=unseated seat=none grant=other`，要對照召喚 MOD 自己的 log 判斷。心跳每 10 分鐘最多一行；明細行每類（搬動、申請）每次啟動最多 2000 行、每個帳號每類最多 100 行，超過只計數（心跳的 `userCapped`；帳號到頂時印一行通知）。擋的動作每包都做，不受行數上限影響（心跳的 `refused`、`forcedRelease`）。

**行數估計**：正式服 11-05～11-12 每一輪 `cmd.txt` 的 `vehicle.crash`（客戶端算到的撞擊，含撞牆、撞殭屍）是 1–420 次。`pushed` 只會是其中推開別台車 5 格以上的那幾次，一輪最多幾十行（推論，上線後看心跳的 `pushed` 與 `logged`）；`unseated` 正常只有 MOD 召喚，一天個位數；申請類的行正常玩家應該是 0（推論）。

**限制**：只擋上表兩種授權申請；車輛物理包只記、不擋，其他方法拿到授權的搬動照樣發生。只看得到授權在誰手上，看不到他用什麼方法拿到授權。拖車只計數。車上有人坐駕駛座時整段不看。全服都沒有車輛物理包與碰撞申請時，收段會晚（`moving` 不受影響）。伺服器端 Lua 直接呼叫 `authorizationServerCollide` 的不經過檢查。

**開關**：`-Dmdc.unseatedVehicleWatch`，要重啟。

| 值 | 行為 |
|---|---|
| 未設（預設）、`enforce`、未知值 | 記並擋上表兩種 |
| `observe`、`2` | 只記（`action=logged`），授權照原版 |
| `0`／`off` | 照原版（不計數、不記行、不擋） |

`-Dmdc.unseatedVehicleWatchTiles`（預設 5 格）。觀測與判定的例外只計 `anomalies`；原版 `setClientForce` 在 try 外恰呼叫一次，原版 `authorizationServerCollide` 的呼叫都在 try 外；Error 照常外拋。

**守門與驗證**：
- SmokeCheck：上游指紋——helper 判讀依據的五個原版方法本體 SHA 鎖（`UNSEATED_VEHICLE_LOCKED`，各配負對照，含 `VehicleCollidePacket.processServer` 與 `BaseVehicle.authorizationServerCollide`）；`processServer` 唯一的 `setClientForce` 在 `hasAuthorization` 與時間檢查之後、`setX` 之前。手術形狀：頭部 `aload_0／aload_2→begin`、`setClientForce` 改道恰 1、原呼叫 0、真指令恰 +3；手術後的 `VehicleCollidePacket.processServer` 文字＝頭部三個指令加原版文字、只把 `authorizationServerCollide` 換成 helper 改道（恰 1、原呼叫 0）。helper 契約：helper 的 `setClientForce` 恰呼叫原版一次；改道的 `authorizationServerCollide` 呼叫原版恰 2 處（通過照原樣、歸還改成不指名）且都不在 try 內，`onCollide` 不呼叫原版；W46 helper 第一個呼叫是 `onCollide`，恰一次；每個 `DebugLog.log` 都在 try 內、handler 恰為 `RuntimeException`＋`LinkageError`。
- `MdcUnseatedVehicleWatchTest`（`build.ps1` [9zzl/10]，enforce、observe、off、logthrow 四個 JVM）：改道點原樣呼叫原版，沒經過 `begin` 或對不上車只計 anomalies；搬 20 格在 5 格那一包記一次 `moving`、收段記 `moved kind=unseated`；經 dist 手術後的真 `VehicleCollidePacket.processServer` 的申請明細記一行（同一個帳號 5 秒內只記一次），搬動的 `grant=` 記授權來源；enforce：別條連線的玩家申請、查不到玩家的申請、不指名的申請不交授權（車與拖車夥伴維持 `Server`），送出連線對本車的既有快取失效、夥伴沒有快取時不新建，行尾 `action=refused`；歸還指名非駕駛或查不到的玩家時車與夥伴收回 `Server`、夥伴的快取失效，行尾 `action=released`；判定拋例外時照原版處理並計 anomalies；上表以外的申請與歸還（含別條連線歸還、指名的是真正的駕駛）、車是 `Local` 都與原版相同；observe 與 off 是原版負對照（同樣的封包照原版處理）；駕駛撞開旁邊的車 2 格只計數、推 8 格記 `kind=pushed`（沒有 `moving`）；開的車在 100 格外時算 `unseated`；拖車只計數，拆掉拖車、下了車就換成 `unseated` 一段；分段搬（每段 4 格、停 6 秒或 61 秒）累計記 `moving` 與總距離 16 格、記 `earlierUsers`（帳號互為子字串也照記）；拖曳前的起點、同一個 vid 換了車都不延續；一般歸還之後別的來源給的授權記 `grant=other`；申請與歸還對拖車夥伴一起生效；帳號的換行與引號換成 `?`，額度用帳號原文分開計；一個帳號每類最多 100 行（到頂印通知），申請額度用完不影響搬動，之後別的帳號照記；off 不計數、不記行；logthrow（enforce）：日誌鏈拋例外時原版照常完成、兩種申請照擋，拋 `OutOfMemoryError` 時照常外拋。`MdcVehicleCollideResyncTest`（W46）on／off 照舊通過。
- 實機 E2E（9950X3D，情境 `unseated-move-mp`，jar `04e09198`）：`uvm-w99-obs-1112e` 沒坐在車上的客戶端把伺服器上的車搬了 20.0 格，伺服器 console 在 5.0 格那一包記 `moving kind=unseated … seat=none … grant=other`，收段記 `moved … dist=20.0 secs=6.2 packets=38`；`uvm-w99-seat-1112g` 搬 20.2 格，另記 `release-to-player`；`uvm-w99-off-1112e`（`-Dmdc.unseatedVehicleWatch=off`）沒有任何 W99 行；原版對照 `uvm-van-1112b` 搬 18.2 格、沒有 W99 行。
- 實機 E2E（enforce，9950X3D，jar `f3d050c5`）：`jp-uvm-enf1-1125b`（情境 `unseated-move-mp`，預設 enforce）歸還指名非駕駛的玩家時記 `release-to-player … driver=none action=released`，伺服器與客戶端上那台車的授權都回到 `Server`；`jp-uvm-obs1-1125b`（`-Dmdc.unseatedVehicleWatch=observe`）同一包記 `action=logged`、授權照原版；回歸 `jp-vi-enf-1125b`（情境 `vehicle-idle-mp`）17 項檢查通過、沒有 `action=refused` 或 `action=released` 行（這一輪沒跑到心跳，沒有申請次數可讀）。

**部署**：觀測部分 2026-11-12 起在本服以只記的方式運作。manifest 有 `zombie/network/packets/vehicle/MdcUnseatedVehicleWatch.class`（含 `$Episode`、`$Origin`、`$Request`）與 patched class `VehiclePhysicsPacket`，`MdcVehicleCollideResync.class` 換新。授權申請檢查另換新 patched class `VehicleCollidePacket`（多一個改道）：換上這一版後不必改 JVM 參數就是 enforce，要維持只記請加 `-Dmdc.unseatedVehicleWatch=observe`（`2` 同義）。

**退場**：SmokeCheck 的上游指紋（五個 SHA 鎖；其中兩個和 W89 重複）變紅時重估：官方改了授權交接或收位置的方式，可能已經修好。

---

<a id="2dh"></a>
## 2dh. 沒有模型的武器類物品讓畫地上物品的程式每次都丟例外（W100，client，預設 on；client 包 0.3.2）

**症狀**（2026-11-12 正式服玩家回報）：走到某個地點附近，畫面右下角的紅色錯誤數字一直跳，離開那一帶就停。玩家的 `console.txt`（42.22.2）83 秒內有 401 筆相同的例外：

```text
ERROR: General > FBORenderCell.renderInternal> Exception thrown
	java.lang.NullPointerException: Cannot invoke "String.contains(java.lang.CharSequence)" because "name" is null at ScriptBucketCollection.getScript(…)
		zombie.scripting.ScriptManager.getModelScript(…)
		zombie.core.skinnedmodel.model.ItemModelRenderer.itemHasModel(…)
		zombie.core.skinnedmodel.model.WorldItemModelDrawer.renderMain(…)
		zombie.iso.objects.IsoWorldInventoryObject.render(…)
		zombie.iso.fboRenderChunk.FBORenderCell.renderWorldInventoryObject(…)
```

觸發物是地上的一件 `Base.FISH_DEV_ITEM`：原版留在腳本裡的開發用物品（`media/scripts/generated/items/weapon.txt`），`ItemType = base:weapon`，沒有 `WorldStaticModel`、`StaticModel`、`WeaponSprite`。正常玩法拿不到它；有物品生成權限的人（管理員、除錯模式）或作弊的客戶端丟一件在地上，視野內有它的每一位玩家都會中。

**根因**（javap 對 42.22.2 jar `3c4a7c5f`）：
- `ItemModelRenderer.itemHasModel(InventoryItem)`：物品沒有 WorldStaticModel、不是衣物、是 `HandWeapon` 時，直接 `ScriptManager.instance.getModelScript(item.getStaticModel())`（offset 123–130），沒有檢查名稱。
- `HandWeapon.getStaticModel()` 回 `staticModel`，沒有就回 `weaponSprite`；兩個都沒設就是 null。
- `ScriptManager.getModelScript(String)` 轉給 `ScriptBucketCollection.getScript(String)`，後者一進來就對名稱呼叫 `String.contains`（offset 13–16 或 45–48），null 就 NPE。
- `itemHasModel` 的呼叫端：`WorldItemModelDrawer.renderMain`（地上物品、`Render3DItem`、電瓶充電器上的電瓶、掉落中的衣物等都經過它）、`FBORenderCell.renderWorldInventoryObject`、`FBORenderItems`、`IsoMolotovCocktail.render`（丟出去的武器）、`ItemModelRenderer.init`。例外由 `FBORenderCell.renderInternal` 之類的外層接住並記錄，所以物品在視野內時每次重畫都丟一次。
- 同一個方法的另一個 `getModelScript`（offset 23）前面已經過 `StringUtils.isNullOrEmpty`，不會是 null。

**手術**：helper `zombie/mdc/ItemModelNullGuard`。`itemHasModel` 內兩個 `invokevirtual ScriptManager.getModelScript(String)` 1:1 改道 `ItemModelNullGuard.getModelScript(ScriptManager, String)`：名稱是 null 時回 null，其餘原樣呼叫原版。原版的 `itemHasModel` 把 null 的查詢結果當成「沒有模型」回 false，呼叫端照原版既有的路徑改畫物品圖示（和沒有模型的非武器物品相同）。新 ClassPatch `ItemModelRenderer`，2 個命中點；堆疊形狀與指令長度不變，frames 保留。

**為什麼修在 `itemHasModel`**：`getModelScript(null)` 只有這一條路走得到（下面「不處理」的拿在手上那條在更前面就丟例外）。`ScriptManager.getModelScript` 全 jar 有 68 個以上的呼叫點，`ScriptBucketCollection.getScript` 是所有腳本類型共用的查表；改那兩處會讓別的呼叫端拿到它們沒預期的 null，蓋住的範圍卻沒有變大。

**kill switch**：`-Dmdc.itemModelNullGuard=off`（或 `0`）照原版，需重啟。第一次擋下時在 console.txt 記一行 `[MinidoracatJavaPatch][ItemModelNullGuard] an item without a model name is in view; drawing its icon instead of throwing`，之後不再記。

**不處理**：
- 把這種物品拿在手上：`ModelManager.addEquippedModelInstance` 把 `getStaticModel()` 的 null 交給 `addStatic`，在 `ScriptManager.getItemName(null)` 就 NPE（另一條路徑，不經過 `itemHasModel`）。由 W101（[2di](#2di)）處理。
- 掛在身上（背上、腰上）：`ModelManager` 與 `AttachedModelNames` 先用 `StringUtils.isNullOrWhitespace` 檢查名稱，原版就不會出錯。實機：掛在背上 8 秒 0 筆。
- 伺服器端不擋這種物品落地：屬於物品來源的管控，不在這一刀。
- `client-fixes-compat`：相容版不含 W100。

**守門與驗證**：
- Patcher：`ItemModelRenderer.itemHasModel` 2 個命中點。
- SmokeCheck（standard、lowmem）：存在理由——原版 `itemHasModel` 把 `getStaticModel()` 的回傳值直接交給 `getModelScript`，`getScript` 不檢查 null 就對名稱呼叫 `contains`（官方在任一處補上檢查就轉紅，重估撤刀）；手術後 `itemHasModel` 的文字只有兩個改道不同；`ItemModelRenderer` 其他方法不變。
- LoadCheck：helper 的簽名。
- `ItemModelNullGuardBehaviorTest`（standard、lowmem 各跑 on、off）：沒有 WorldStaticModel、StaticModel、WeaponSprite 的 `HandWeapon` 交給手術後的 `itemHasModel`，on 回 false、不丟例外；off（kill switch 實跑＝原版負對照）丟出自 `ScriptBucketCollection.getScript` 的 NPE。有名稱的武器兩個模式都照原版查表。
- 實機 E2E（單人，情境 `item-model-null-sp`，client 包 0.3.2 `dd8bd3c`；地上 30 秒、主手 14 秒）：原版 `jp-fdi-van-1113b` 地上那段 7295 筆例外、每幀一筆，畫面上同一帶的圍籬、樹籬和地上物品都沒畫出來（例外中斷了那一次重畫剩下的部分）；修補版 `jp-fdi-on-1113b` 0 筆，console 一行 `[ItemModelNullGuard] an item without a model name is in view`，那件物品畫成圖示，對照的斧頭與周圍物件照常；kill switch `jp-fdi-off-1113b`（兩個旗標都 off）7303 筆，和原版相同。三輪對照的斧頭那段都是 0 筆。

**退場**：官方在 `itemHasModel`、`getModelScript` 或 `getScript` 任一處補上 null 檢查，或把 `FISH_DEV_ITEM` 這類沒有模型的武器腳本拿掉並保證不會再有，SmokeCheck 的存在理由轉紅時撤刀。

---

<a id="2di"></a>
## 2di. 沒有模型的武器類物品拿在手上每幀丟例外（W101，client，預設 on；client 包 0.3.2）

**症狀**（W100 的原版實機對照，單人）：把 `Base.FISH_DEV_ITEM`（[2dh](#2dh) 那種沒有模型名稱的武器類物品）拿在主手，8 秒 1959 筆例外，每幀一筆：

```text
ERROR: General > GameWindow.frameStep> Exception thrown
	java.lang.NullPointerException: Cannot invoke "String.indexOf(int)" because "name" is null at ScriptManager.getItemName(…)
		zombie.core.skinnedmodel.ModelManager.addStaticForcedTex(…)
		zombie.core.skinnedmodel.ModelManager.addStatic(…)
		zombie.core.skinnedmodel.ModelManager.addEquippedModelInstance(…)
		zombie.core.skinnedmodel.ModelManager.DoCharacterModelEquipped(…)
		zombie.core.skinnedmodel.ModelManager.ResetCharacterEquippedHands(…)
		zombie.core.skinnedmodel.ModelManager.update(…)
		zombie.gameStates.IngameState.updateInternal(…)
```

例外由 `GameWindow.frameStep` 接住，所以那一幀 `ModelManager.update` 之後的遊戲更新都沒有執行；角色還留在待重設手持模型的清單裡，下一幀再來一次。

**根因**（javap 對 42.22.2 jar `3c4a7c5f`）：`ModelManager.addEquippedModelInstance` 開頭 `Type.tryCastTo(item, HandWeapon.class)`（offset 4）成立、物品沒有 ClothingItem 時，把 `weapon.getStaticModel()` 存起來就交給 `addStatic(slot, name, bone)`（offset 33–44），中間沒有檢查。`addStatic` 轉給 `addStaticForcedTex`，它的第一個指令是 `ScriptManager.getItemName(name)`，`getItemName` 一進來就 `name.indexOf('.')`，null 就 NPE。同一個方法的非武器分支每條路都先用 `StringUtils.isNullOrWhitespace(item.getStaticModel())` 檢查。

**手術**：`addEquippedModelInstance` 內唯一的 `invokestatic Type.tryCastTo` 1:1 改道 `ItemModelNullGuard.tryCastTo(Object, Class)`（和 W100 同一個 helper）：照原版轉型，結果是 `getStaticModel()` 為 null 的 `HandWeapon` 時回 null，其餘回原值。武器變數是 null，原版就走非武器分支；那裡沒有模型名稱的物品回 null，也就是手上不掛模型（和沒有模型的非武器物品相同）。新 ClassPatch `ModelManager`，1 個命中點；堆疊形狀與指令長度不變，frames 保留。

**kill switch**：`-Dmdc.heldModelNullGuard=off`（或 `0`）照原版，需重啟。第一次擋下時在 console.txt 記一行 `[MinidoracatJavaPatch][ItemModelNullGuard] a held weapon has no model name; no hand model for it instead of throwing every frame`，之後不再記。

**不處理**：
- 名稱是空字串或空白的武器：原版不會 NPE（`getItemName("")` 正常回傳），照原版。
- 別的玩家拿著這種物品時，自己的客戶端會不會也每幀丟例外：沒有實機驗證。`ModelManager.update` 對每個要重設手持模型的角色都走同一段，W101 改的是那一段，所以不分是誰拿著。
- `client-fixes-compat`：相容版不含 W101。

**守門與驗證**：
- Patcher：`ModelManager.addEquippedModelInstance` 1 個命中點。
- SmokeCheck（standard、lowmem）：存在理由——原版把武器的 `getStaticModel()` 不經檢查交給 `addStatic`，`addStaticForcedTex` 的第一個呼叫是 `getItemName`，`getItemName` 的第一個呼叫是對名稱的 `String.indexOf`（官方在任一處補上檢查就轉紅，重估撤刀）；手術後 `addEquippedModelInstance` 的文字只有一個改道不同；`ModelManager` 其他方法不變。
- LoadCheck：helper 的簽名。
- `ItemModelNullGuardBehaviorTest`（standard、lowmem 各跑 on、off）：沒有模型名稱的 `HandWeapon` 交給手術後的 `addEquippedModelInstance`，on 回 null、不丟例外；off（kill switch 實跑＝原版負對照）丟出自 `ScriptManager.getItemName` 的 NPE。有名稱的武器、不是武器的物件、null 都回原版 `Type.tryCastTo` 的結果。
- 實機 E2E（同上三輪）：拿在主手 14 秒，原版 3427 筆、kill switch 3432 筆，每幀一筆；修補版 0 筆，console 一行 `[ItemModelNullGuard] a held weapon has no model name`，手上不掛模型。掛到背上三輪都是 0 筆。只測了自己拿著。

**退場**：官方在 `addEquippedModelInstance`、`addStaticForcedTex` 或 `getItemName` 補上 null 檢查，SmokeCheck 的存在理由轉紅時撤刀。

---

<a id="2dj"></a>
## 2dj. 物品資料同步驗證（W102，server，預設 on）

強化伺服器端的 `SyncItemFields` 驗證：物品 modData 裡只該由伺服器寫的鍵（保留鍵），伺服器不採用客戶端送來的值。缺口細節不在公開文件描述。

**檢查**：封包帶 modData 時，把封包那份表裡的每個保留鍵改成伺服器那件物品目前的值；伺服器沒有這個鍵就從封包拿掉。之後原版流程照跑：伺服器那份的保留鍵不變（封包沒帶這個鍵時也留著），轉發給其他客戶端的是伺服器的值。其他鍵與耐久、名稱、收藏、掛載位置等欄位照原版。封包沒帶 modData 時原版本來就不動伺服器那份，不處理。

**保留鍵**：`-Dmdc.itemModDataKeys`（逗號分隔；預設值在 `MdcItemModDataGuard`）。不在清單裡的鍵不受影響。

**手術**：`SyncItemFieldsPacket.processServer` 頭部 `MdcItemModDataGuard.begin(packet, connection)`（HeadCall slots 0、2；新 ClassPatch，命中 1），原版指令一條都不改。W112 起這個頭部改呼叫 `MdcItemStatsGuard.fieldsBegin`，它的第一個呼叫就是 `begin`，`parse` 也由 W112 掛鉤（見 [2dt](#2dt)）；第二個呼叫是 W114 的 `MdcReadPagesGuard.begin`（見 [2dv](#2dv)）；第三個呼叫是 W115 的 `MdcClothingStateGuard.fields`，`processClothing` 與 `processServer` 的轉發呼叫也由 W115 掛鉤（見 [2dw](#2dw)）。helper 判不出物品（例外）時把封包的 modData 設成 null：這一包的 modData 整份不套用、伺服器那份不動，其他欄位照常，並記一行 `dropped`；`LinkageError` 以外的 `Error` 照常外拋。

console（`kept`、`dropped` 合計每 10 秒最多 20 行）：

```text
[MinidoracatJavaPatch][ItemModDataGuard] 首次生效 mode=on keys=<保留鍵> reflect=ok.
[MinidoracatJavaPatch][ItemModDataGuard] kept key=<鍵> item=<物品類型>#<id> connectionPlayers=<…> refused=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][ItemModDataGuard] dropped modData reason=<例外類別> suppressed=<n> anomalies=<n>.
```

`kept` 行不一定是惡意：伺服器剛改過保留鍵、客戶端那份還沒收到更新時送出的封包也會記一行。

**kill switch**：`-Dmdc.itemModDataGuard=0|off` 照原版，需重啟。

**守門與驗證**：
- SmokeCheck：上游指紋——`processServer` 恰呼叫 `processModData` 1 次、在轉發之前，轉發用的 `write` 讀封包的 `moddata`；原版 `processModData` 與 `parse` 本體 SHA 鎖（各配負對照）；手術後頭部 `aload_0; aload_2; begin`，其餘指令與 frames 不變、其餘方法不變；helper 的 catch 只有 `RuntimeException`／`LinkageError`／`ReflectiveOperationException`，每個 `DebugLog.log` 都在含前兩者的 try 內（配放寬成 `Throwable`、拿掉 try 兩個負對照）。
- `ItemModDataGuardTest`（`build.ps1` [9zzm/10]，on、自訂保留鍵、off、jar 原版、logthrow 五個 JVM，自驗 argv）：走真 `processServer` 與它呼叫的真 `processModData`。保留鍵被改寫、封包沒帶、封包憑空帶、伺服器那件沒有 modData、保留鍵在 metatable：伺服器那份與轉發用的封包表都是伺服器的值，各記一行；內容相同（含巢狀表）不記；封包沒帶 modData 不動；其他鍵照封包；第二個保留鍵（旗標值帶空白）也保留、不在清單的鍵照原版；判不出物品時封包的 modData 被拿掉、記 `anomalies` 與一行 `dropped`。off 與 jar 原版照收（負對照）。logthrow：日誌串流一寫就拋例外時保護照做、原版照常跑完，改拋 `OutOfMemoryError` 時照常外拋。
- 實機 E2E（2026-11-15，9950X3D，42.22.2 專用伺服器以 agent jar 開服，一般權限的客戶端；情境不公開）：on（`w102-on-1115c`）`RESULT PASS`（5 項檢查），伺服器那份的保留鍵沒有變，同一包帶的其他鍵與名稱照常同步；伺服器 console 有首次生效行與兩行 `kept`，`[mdc-agent] ARMED: 84 patched classes`、零連結錯誤。kill switch（`w102-off-1115c`，`-Dmdc.itemModDataGuard=off`）`RESULT PASS`＝行為與原版相同，首次生效行寫 `mode=off`、沒有 `kept` 行。

**部署**：manifest 新增 `zombie/network/packets/MdcItemModDataGuard.class` 與 `zombie/network/packets/SyncItemFieldsPacket.class`（186 → 188 個 class：84 個 patched class、249 個命中點、104 個 helper）。

**退場**：官方在伺服器端驗證這個封包帶的物品資料，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。

---

<a id="2dk"></a>
## 2dk. 穿戴同步驗證（W103，server；42.23.0 官方已修，退役）

強化伺服器端的 `SyncClothing` 驗證：封包列的穿戴物要在伺服器那位玩家的背包裡找得到。缺口細節不在公開文件描述。

**檢查**：逐項看封包列的穿戴物，背包裡找不到 ID 的那幾項（無對應項）各記一行。`observe` 只記；`enforce` 另把無對應項從封包的清單拿掉，之後原版流程照跑：伺服器不處理那幾項，轉發給其他客戶端的清單也沒有它們，其餘各項照穿。封包只指得到送出連線自己的玩家（原版）。顯示用物品正常遊玩就不在背包裡，有兩類：傷口與繃帶的模型，以及化妝介面預覽用的化妝品（原版的 27 種，只有外觀、沒有數值）。種類屬於這兩類、封包的位置也是原版穿它的位置（繃帶 `base:bandage`、傷口 `base:wound`、化妝品是物品腳本裡它自己的化妝位置）的無對應項不逐項記，只累計，第一次出現與之後每 10 分鐘最多各記一行 `bodyModels`，`enforce` 也把它們留在清單、照原版處理；位置不對，或那個 ID 當下已經穿著顯示用物品以外的東西時不算這一類，照樣逐項記，`enforce` 照樣拿掉。

**手術**：`SyncClothingPacket.processServer` 頭部 `MdcWornItemGuard.begin(packet, connection)`（HeadCall slots 0、2；新 ClassPatch，命中 1），原版指令一條都不改。整包判斷完才動清單；判斷途中出例外時清單原封不動、這一包照原版處理（兩種模式都是），記一行 `anomaly`；`LinkageError` 以外的 `Error` 照常外拋。客戶端給的種類字串進 log 前截成 64 字元、只留英數與 `._-:`。W20 (b) 退役後 `SyncClothingPacket` 原本不出貨，這一刀讓它重新出貨，改的只有 `processServer` 頭部；W115（[2dw](#2dw)）起同一個 ClassPatch 另於 `parse` 頭部與 `parseClothing` 掛鉤，`processServer` 本體仍只有這一刀改動。

console（`unbacked`、`anomaly` 合計每 10 秒最多 20 行）：

```text
[MinidoracatJavaPatch][WornItemGuard] 首次生效 mode=observe bodyModelTypes=<顯示用物品種類數> reflect=ok.
[MinidoracatJavaPatch][WornItemGuard] unbacked type=<種類> id=<id> loc=<位置> worn=0|1 action=logged|removed connectionPlayers=<…> unbacked=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][WornItemGuard] bodyModels total=<n> action=counted unbacked=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][WornItemGuard] anomaly reason=<例外類別> suppressed=<n> anomalies=<n>.
```

`worn=1` 表示那個 ID 當下已經在伺服器的穿戴欄。

**開關**：`-Dmdc.wornItemGuard=observe|enforce|off`，預設 `observe`，需重啟。`enforce` 會讓伺服器把背包裡找不到的穿戴物卸下（原版本來就會卸下封包沒列的穿戴物，被拿掉的項目等於沒列），顯示用物品（傷口與繃帶的模型、原版的化妝品）除外。開 `enforce` 前先用 `observe` 跑一段時間：正常遊玩或 MOD 還會出現 `unbacked` 行的話先弄清楚來源，那些穿戴物在 `enforce` 下會被卸下。已知的限制：化妝品只認原版的 27 種。MOD 另外加的化妝品在化妝介面預覽時，客戶端先在本機穿上一件預覽用的，伺服器的背包沒有它，`enforce` 會把它卸下，預覽在畫面上隨即消失；按下套用後由伺服器建立、放進背包的化妝不受影響。

**守門與驗證**：
- SmokeCheck：上游指紋——`processServer` 恰呼叫 `process` 1 次、在轉發之前，轉發用的 `write` 讀封包的 `items`；原版 `process`、它開頭卸下段用到的兩個方法、`parse`、`parseClothing` 與 `WornItems.setItem`／`remove` 本體 SHA 鎖（各配負對照）；手術後頭部 `aload_0; aload_2; begin`，其餘指令與 frames 不變、其餘方法不變；helper 的 catch 只有 `RuntimeException`／`LinkageError`／`ReflectiveOperationException`，每個 `DebugLog.log` 都在含前兩者的 try 內（配放寬成 `Throwable`、拿掉 try 兩個負對照）；`begin` 恰 1 次 `ArrayList.removeAll`，沒有 `Iterator.remove`／`clear`／`remove`／`set`。
- `WornItemGuardTest`（`build.ps1` [9zzn/10]，observe、enforce、off、jar 原版、logthrow 五個 JVM，自驗 argv）：真 `WornItems`、走真 `processServer` 與它呼叫的真 `process`。一包七項（背包裡的衣物、已穿的衣物、背包裡不是衣物的穿戴物，加四項無對應項，其中兩項已在穿戴欄）：observe 記四行、清單不動，背包查不到的項目沒有漏記；enforce 清單少四項、背包裡有的照穿；off 與 jar 原版不記（負對照）。同一包裡前面的項目改變穿戴欄的情況另測一包，結果相同。種類字串帶空白、等號、換行或超過 64 字元時 log 裡清成 `?` 並截短；清單尾端有壞項目時記 `anomaly`、不外拋、清單一項都不動。logthrow：日誌串流一寫就拋例外時照做、原版照常跑完，改拋 `OutOfMemoryError` 時照常外拋。
- 顯示用物品種類表在 helper 載入時建立，並記每一種原版穿的位置（物品腳本的 `BodyLocation`；腳本不在 jar 裡，建置期鎖不到，換版時對腳本並用實機 E2E 重驗）。傷口與繃帶：照原版列各身體部位的繃帶（乾淨、帶血）與咬傷、抓傷、割傷（各性別）的種類（繃帶 `base:bandage`、傷口 `base:wound`）；產生這些種類名的原版方法（`BodyPartType` 四個取名方法、`CharacterGender.toString`、`IsoGameCharacter$Bandages` 的 `getBloodBandageType`／`addBandageModel`）有 SHA 鎖。化妝品：原版物品腳本的 27 種，名稱寫在 helper 裡，位置是 `ItemBodyLocation` 的四個化妝位置。`WornItemGuardTest` 另測：表內有繃帶與各性別的傷口、沒有一般衣物；兩包各帶一項這類種類時 `unbacked` 行不增加、只累計 2，`bodyModels` 行恰 1 行；enforce 把它留在清單、原版照常處理它，另外四項照樣拿掉；已經穿著的這類物品再同步一次仍算這一類、留在清單，穿戴欄還是原本那一件、原版沒有重建它；已經穿著的一般衣物被封包改報成這類種類的不算這一類、照樣逐項記，enforce 照樣拿掉；種類對但位置不對的也不算這一類、算進無對應項，enforce 照樣拿掉。化妝品：首次生效行的種類數是 121（94＋27）；表內有原版的化妝品、沒有表外的化妝品種類；一包多帶六項（四個化妝位置各一項種類與位置都對的、一項種類對但報在別的化妝位置、一項表外的種類）時只有前四項算顯示用物品，enforce 把這四項留在清單、原版照常處理它們，另外兩項算進無對應項、照樣拿掉；同一包在 off 與 jar 原版下清單不動、六項都照原版處理（負對照）。
- 實機 E2E（2026-11-15，9950X3D，42.22.2 專用伺服器，一般權限的客戶端；情境不公開）：observe（`w103-obs-1115b`）`RESULT PASS`，伺服器的結果與 off 輪（`w103-off-1115b`）相同，console 有首次生效行與 `unbacked … action=logged` 行；enforce（`w103-enf-1115b`）`RESULT PASS`，console 兩行 `action=removed`，背包裡的物品照常穿上。三輪都是 `[mdc-agent] ARMED: 85 patched classes`、零連結錯誤；登入與穿上背包裡的物品沒有產生 `unbacked` 行。只測了登入與換穿，沒有涵蓋受傷、包紮等其他會同步穿戴的情況。
- 實機 E2E 補測（2026-11-15，同一台，agent jar `43c48f5e`，`[mdc-agent] ARMED: 86 patched classes`、零連結錯誤）：受傷（`w103w-obs-1115e`）`RESULT PASS`——角色受傷後客戶端同步的傷口顯示用物品只累計（`bodyModels total=1 action=counted`）、零 `unbacked` 行，首次生效行 `bodyModelTypes=94`；登入與換穿重跑（`w103-obs-1115e`）`RESULT PASS`，逐項 `unbacked` 行照記。enforce 在加放行規則之前的包（`w103w-enf-1115a`，console `bodyModels total=1 action=removed`）會把傷口的顯示用物品拿掉、客戶端等不到傷口模型；之後 enforce 改成放行這一類。繃帶的顯示用物品這一次沒有實機驗到（情境沒走到）。
- 實機 E2E（2026-11-23，同一台，單一客戶端，agent jar `48cf7507`，七輪都是 `[mdc-agent] ARMED: 88 patched classes`、零連結錯誤）：enforce 下受傷（`w103e-wnd-enf-1123a`）`RESULT PASS`——傷口的顯示用物品在客戶端與伺服器都穿在 `base:wound`，console 只有 `bodyModels total=1 action=counted`、零 `unbacked` 行，之後再同步兩次（穿、脫一件背包裡的衣物）模型都還在；enforce 下包紮（`w103e-bnd-enf-1123a`，由伺服器端的包紮動作觸發）`RESULT PASS`——繃帶的顯示用物品兩邊都穿在 `base:bandage`、零 `unbacked` 行、再同步兩次後還在，observe 對照輪（`w103e-bnd-obs-1123a`）結果相同；換穿（`w103e-cs-enf-1123a`）`RESULT PASS`，兩行 `action=removed`、背包裡的物品照常穿上，off 對照輪（`w103e-cs-off-1123a`）不記、照原版。化妝預覽（這一輪是放行原版化妝品之前的包，放行之後的結果見下一條；`w103e-mkp-enf-1123a`，observe 對照 `w103e-mkp-obs-1123a`）：enforce 下預覽用的那件記 `unbacked … action=removed`，本人畫面上的預覽隨即消失，沒有報錯；按下套用後兩種模式結果相同（化妝穿上、伺服器背包裡有它）。已經有化妝時再預覽同一部位的另一種：預覽的封包沒有列原本那件，原版就把它卸下（兩種模式都是），enforce 下那個部位在預覽期間是空的，關掉介面後兩種模式都穿回原本那件。沒有用第二個客戶端看其他玩家畫面上的模型；伺服器轉發給其他客戶端的和回給送出者的是同一份清單。
- 實機 E2E（2026-11-23，放行原版化妝品之後；同一台，單一客戶端，agent jar `c14cba1a`，六輪都是 `[mdc-agent] ARMED: 88 patched classes`、零連結錯誤，首次生效行都是 `bodyModelTypes=121`）：化妝預覽在 enforce（`w103m-mkp-enf-1123a`）、observe（`w103m-mkp-obs-1123a`）、off（`w103m-mkp-off-1123a`）三輪都 `RESULT PASS`（7 項），每一步的結果三輪相同——預覽用的唇妝在客戶端留著，伺服器穿著同一個 ID、背包裡沒有它，其他穿戴物沒有少；按下套用後兩邊是同一件、伺服器背包裡有它；已經有化妝時再預覽同一部位的另一種，兩邊都換成新的那件（原本那件照原版被卸下）；關掉介面後兩邊都穿回已套用的那件。enforce 與 observe 的 console 各只有一行 `bodyModels total=1 action=counted`、零 `unbacked` 行，off 不記。回歸（都在 enforce）：受傷（`w103m-wnd-enf-1123a`）與包紮（`w103m-bnd-enf-1123a`）`RESULT PASS`，模型再同步之後兩邊都還在、零 `unbacked` 行；換穿（`w103m-cs-enf-1123a`）`RESULT PASS`，兩行 `action=removed`、背包裡的物品照常穿上。實機只跑了唇妝這個位置的兩種；另外三個化妝位置與其餘種類只有 `WornItemGuardTest` 涵蓋。沒有用第二個客戶端看其他玩家畫面上的模型。

**部署**：manifest 新增 `zombie/network/packets/MdcWornItemGuard.class` 與 `zombie/network/packets/SyncClothingPacket.class`（188 → 190 個 class：85 個 patched class、250 個命中點、105 個 helper）。

**退場**：官方在伺服器端驗證這個封包列的物品，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。W115（[2dw](#2dw)）還在時，`SyncClothingPacket` 的 ClassPatch 與 `parse`／`parseClothing` 的 SHA 鎖要留給 W115，撤 W103 時只刪 `processServer` 的 HeadCall，不刪整個 ClassPatch。

### 2026-12-15 42.23.0 對版（退役）

**官方已修，退役**（PR #4）。42.23.0 的 `SyncClothingPacket.process` 只有客戶端才在找不到物品時建新物品（`itemForAdd == null && GameClient.client`），伺服器不再憑空建出不在背包裡的穿戴物；清舊穿戴時保留繃帶與傷口（`WornItem.isBandageOrWound`）；`processServer` 轉發前先 `set(player)`，用伺服器的穿戴清單重建封包。W103 擋的「伺服器採用背包裡沒有的穿戴物」原版已不會發生。這個封包其他不在 W103 範圍內的驗證缺口另案追蹤，細節不在公開文件描述。`SyncClothingPacket` 的 `parse`／`parseClothing` SHA 鎖移給 W115（[2dw](#2dw)）。`MdcWornItemGuard`、`WornItemGuardTest` 與 SmokeCheck 的 W103 斷言一併刪除。復活：`git checkout b34dd13 -- patcher/game/zombie/network/packets/MdcWornItemGuard.java patcher/tests/worn-item-guard`，再回填 PatchConfig／SmokeCheck／build.ps1。

<a id="2dl"></a>
## 2dl. 衣物換型種類驗證（W104，server，預設 on）

強化伺服器端的衣物換型驗證（同一件衣物的另一種穿法，例如帽子反戴）：換型的目標種類要是原物腳本列的換型種類。缺口細節不在公開文件描述。換型有兩條路（物品交易與換型用的動作），兩條都比對。

**檢查**：目標種類合法的條件——等於原物腳本 `ClothingItemExtra` 列的某一項（照原樣比）、那一項沒帶 module 時補上原物 module 的全名，或原物自己的種類。
- 物品交易：伺服器要照交易指定的種類建新物品時先比對；不合法就不建，把原物交回原版——原版接著把它放回背包、照原版穿上（同一個部位原本穿著的另一件會被換下），這筆交易照原版自己的結尾判斷算失敗。正常遊玩不會走到這裡。
- 換型動作：伺服器要建構這個動作（或它的衍生類別）之前先比對；不合法就不建構，走原版既有的拒絕（客戶端收到 Reject）。原版選單的正常操作都合法。

**手術**：物品交易——`Transaction.updateItem` 換型分支的 `InventoryItemFactory.CreateItem(item, 種類)` 改道 `MdcTransactionExtraGuard.create`（同形 `INVOKESTATIC`）；同一個方法三處 `IsoPlayer.removeFromHands` 改道同名 helper，只為了記下是哪位玩家（原物被移出背包後查不到），呼叫照原版。新 ClassPatch，命中 4，其餘指令與 frames 不變。換型動作——不加手術：W10 既有的 `NetTimedActionGuard.protectedCall`（`NetTimedAction.parse` 呼叫 Lua 建構子的改道點）在呼叫建構子前問 `MdcTransactionExtraGuard.refuseAction(arguments)`。判斷出例外時 `on` 擋下、`observe` 照原版，記一行 `anomaly`；原版 `CreateItem` 自己的例外與 `LinkageError` 以外的 `Error` 照常外拋。種類字串進 log 前截成 64 字元、只留英數與 `._-:`。

console（`refused`、`anomaly` 合計每 10 秒最多 20 行）：

```text
[MinidoracatJavaPatch][TransactionExtraGuard] 首次生效 mode=on extraAllow=<放行清單筆數>.
[MinidoracatJavaPatch][TransactionExtraGuard] refused via=transaction|action item=<原物種類>|? id=<id>|? extra=<指定的種類> owner=<onlineID>:<帳號>|? action=refused|logged reason=type|item|args refused=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][TransactionExtraGuard] anomaly reason=<例外類別> action=refused|vanilla suppressed=<n> anomalies=<n>.
```

首次生效行在第一次換型（任一條路）時才出現，沒有這一行不代表沒裝上。`reason=type` 是種類不合；`item`、`args` 是物品已經不在或請求不完整（多半是連按兩次的時序，原版本來也會拒絕）。

**開關**：`-Dmdc.transactionExtraGuard=on|observe|off`，預設 `on`，需重啟，兩條路共用（換型動作那條路掛在 W10 的改道點上，但不受 `-Dmdc.netTimedActionGuard` 影響）。`observe` 只記、照原版；`off`（或 `0`）整刀回原版。MOD 若自己用這個動作換成腳本清單沒列的種類（例：同一件衣物的顯示／隱藏款互換），`on` 會擋下：先用 `observe` 看 `refused` 行，確認是 MOD 的正常功能後用 `-Dmdc.transactionExtraAllow=原物全名:目標全名,…` 逐對放行（只放行列出的方向；首次生效行的 `extraAllow=` 是讀到的筆數）。

**守門與驗證**：
- SmokeCheck：上游指紋——`updateItem` 恰 1 處 `CreateItem(item, 種類)`、3 處 `IsoPlayer.removeFromHands`，`CreateItem` 緊接在讀交易的種類之後、在移出背包之後、放回背包之前；原版 `Transaction.updateItem`、`TransactionManager.createItemTransaction`／`isConsistent`、`InventoryItemFactory.CreateItem(item, 種類)`、`InventoryItem.getClothingItemExtra`、`ItemContainer.Remove`／`AddItem`、`NetTimedAction.parse`／`set` 本體 SHA 鎖（各配負對照）；手術後 `updateItem` 只有那 4 個呼叫換成 helper，`Transaction` 其餘方法不變；helper 的 catch 只有 `RuntimeException`／`LinkageError`，每個 `DebugLog.log` 都在含兩者的 try 內（配放寬成 `Throwable`、拿掉 try 兩個負對照），兩個改道入口自己沒有 try、各呼叫原版 1 次；`NetTimedActionGuard.protectedCall` 恰問 `refuseAction` 1 次、在呼叫建構子之前，`refuseAction` 的類別辨認在 try 內。換型動作的建構子與完成步驟在 `media/lua`、不在 jar 裡，建置期鎖不到，換版時靠實機 E2E 重驗。
- `TransactionExtraGuardTest`（`build.ps1` [9zzo/10]，on、observe（帶放行清單）、off、jar 原版、logthrow 五個 JVM，自驗 argv）。比對：清單裡的短名、加 module 的全名、清單裡的全名、原物自己的種類都允許；不在清單的種類、別的 module 加清單短名、已經帶 module 的清單項再補一次 module、空字串不允許，腳本沒有換型清單時只允許自己的種類；放行清單列的那一對只有帶旗標的 JVM 允許，反方向與沒列的照樣不允許，格式不對的項目不算筆數。物品交易（直接呼叫 helper 的兩個入口）：不在清單的種類，on 回傳原物、原版沒有去建；observe 只記、原版照建；off 與 jar 原版照建不記（負對照）；沒有經過 `removeFromHands` 的那一筆玩家記 `?`、不沿用上一筆；種類字串帶空白、等號、換行或超長時清成 `?` 並截短；判斷出例外（原物沒有腳本）時 on 不建、observe 照原版，記 `anomaly`。換型動作（類別表照原版 derive 的形狀）：清單裡的種類放行、別的動作類別不管；不在清單的種類、衍生類別與不完整的請求，on 都拒絕、observe 只記、off 不管，`reason` 分得出是哪一種；判斷出例外時 on 拒絕、observe 不擋、不外拋；經 `NetTimedActionGuard.protectedCall` 時，拒絕的那一筆沒有呼叫建構子、回失敗，放行的照常呼叫。logthrow：日誌串流一寫就拋例外時兩條路都照樣拒絕、不外拋，改拋 `OutOfMemoryError` 時照常外拋。
- 實機 E2E（2026-11-15，9950X3D，42.22.2 專用伺服器，一般權限的客戶端；情境不公開；agent jar `43c48f5e`，各輪 `[mdc-agent] ARMED: 86 patched classes`、零連結錯誤、`RESULT PASS`）。兩條路各跑：on 擋下不在清單的種類（`w104-on-tx-1115d`、`w104-on-lua-1115d`：原物留在伺服器背包、沒有多出別的物品，console 一行 `refused via=transaction|action … action=refused reason=type`）；on 放行清單裡的種類（`w104-on-legal-1115d`、`w104-on-lualegal-1115d`：照常換成另一種穿法，零 `refused` 行）；observe（`w104-obs-tx-1115d`、`w104-obs-lua-1115d`：照原版換、一行 `action=logged`）；off（`w104-off-tx-1115d`、`w104-off-lua-1115d`：照原版換，只有首次生效行 `mode=off`）。放行清單（`w104-allow-lua-1115d`，on 加一對 `-Dmdc.transactionExtraAllow`）：那一對照換、零 `refused` 行，首次生效行 `extraAllow=1`。原版伺服器的對照輪（不帶 agent）兩條路都照換。沒有涵蓋：衍生類別、MOD 的換型、同一條連線兩位玩家。

**部署**：manifest 新增 `zombie/core/MdcTransactionExtraGuard.class` 與 `zombie/core/Transaction.class`，`zombie/mdc/NetTimedActionGuard.class` 內容更新（190 → 192 個 class：86 個 patched class、254 個命中點、106 個 helper）。

**退場**：官方在伺服器端驗證換型的目標種類（兩條路都要），或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。

<a id="2dm"></a>
## 2dm. 非主執行緒的 engine 登記／移除排回主執行緒（W105，server，預設 on）

**問題**：2026-11-22 正式服主迴圈從某個 tick 起每個 tick 都在 `GameEntityManager.Update` 拋 `IllegalArgumentException: key cannot be null`（`ObjectSet.remove` ← `EngineEntityManager.removeEntityInternal` ← `processPendingOperations`），`IngameState.updateInternal` 接住後略過那個 tick 剩下的工作，搬物品與各種動作全部卡住，直到重啟。原版 42.22.2 的 `GameEntityManager.UnregisterEntity(GameEntity, boolean)` 開頭不看這個 entity 是否登記過，一律呼叫 `engine.removeEntity`（42.21 先看 `addedToEntityManager`）。`ServerPlayersVehicles` 執行緒載車時把存檔裡的拖車動物放進車廂（`BaseVehicle.load → addAnimalInTrailer → removeFromWorld`），就在背景執行緒寫 `EngineEntityManager`：主執行緒正在 `Engine.update` 時寫待處理佇列 `pendingOperations` 與操作物件池，否則直接寫 entity 集合。操作物件池是非執行緒安全的 `SingleThreadPool`，`free` 先把物件放回池、再 `reset`；背景執行緒在兩步之間拿到同一個物件，主執行緒的 `reset` 就把它的 entity 清成 null，佇列從此留著一筆 entity 為 null 的 Remove。`processPendingOperations` 在 `pendingOperations.clear()` 之前拋例外，那筆永遠留著、每個 tick 重拋（W106 處理這一段）。

**做法**：只延後 engine 那一步。非主執行緒的 `Engine.addEntity`／`Engine.removeEntity` 照呼叫順序排進 FIFO（`addEntity` 照原版回 `true`），主執行緒在三個點依序呼叫原版：主執行緒自己每次直接呼叫 engine 之前、每個 tick `engine.update()` 之前、`GameEntityManager.Save` 開頭。主執行緒呼叫一律先排空再執行，結果等於原版循序執行；背景移除入列時取消佇列裡同一個 entity 的待加入（原版延遲路徑同樣是移除取消待加入）。`idToEntityMap`、`addedToEntityManager` 照原版即時處理：整段 Register／Unregister 延後的話，排空時 entity 的 ID 可能已經變了，ID 表會漏刪。`GameServer.mainThread` 還沒設定時照原版。排空時某一筆拋 `RuntimeException` 只記錄、下一筆照做（這筆原本是背景呼叫端該收的例外，不轉給不相干的主執行緒呼叫者）。佇列上限 100,000 筆，超過時照原版直接執行並記 `overflow`。

**關服存檔不排空**：正常關服時，主執行緒在 `ServerMap.preupdate` 呼叫 `System.exit`，最後一次 `GameEntityManager.Save` 由 shutdown hook 執行緒跑（`QueuedQuit → QueuedSaveAll`），不是主執行緒，`beforeSave` 不排空。刻意不在 hook 排空：SIGTERM 時主執行緒可能還在跑 `Engine.update`，hook 去寫 engine 就是這刀要擋的競爭。目前沒有影響：`Save` 只存 MetaEntity 的 bucket，MetaEntity 只在主執行緒的 chunk 卸載與載入時進出 engine，`QueuedQuit` 也不卸載 cell。之後出現背景的 MetaEntity 來源時要重估。

**手術**：新 ClassPatch `GameEntityManager`，命中 4：`RegisterEntity` 的 `Engine.addEntity`（javap offset 305）、`UnregisterEntity(GameEntity,Z)` 的 `Engine.removeEntity`（offset 9）、`Update` 的 `Engine.update`（offset 15）同形改道 `MdcEntityEngineGuard`（receiver 前置的 `INVOKESTATIC`），`Save` 頭部無參數 `beforeSave()`。其餘指令與 frames 不變。

console：

```text
[MinidoracatJavaPatch][EntityEngineGuard] 首次生效 defer=on guard=on raw=null/null（…）
[MinidoracatJavaPatch][EntityEngineGuard] deferred remove n=<n> [live] thread=<執行緒> entity=<類別@id> via=<呼叫鏈>
[MinidoracatJavaPatch][EntityEngineGuard] beat defer=on guard=on deferred=<加入>/<移除> live=<n> drained=<n> cancelled=<n> pending=<n> maxPending=<n> overflow=<n> drainFailed=<n> nullOps=<加入>/<移除> opFailed=<加入>/<移除> anomalies=<n> sources=[<次數>×<呼叫鏈> | …]
```

`deferred` 行前 20 筆與之後每 1000 筆記一行；`live` 是背景移除時那個 entity 當下在 engine 裡（或排隊加入），代表背景執行緒還在動已登記的 entity，前 20 筆每筆都記。心跳每 5 分鐘一行（W106 的計數也在這一行）。

**開關**：`-Dmdc.entityEngineDefer=on|off`（`0`／`off` 純委派原版），預設 `on`，需重啟。

**上線驗收**：(a) 該輪 DebugLog 沒有連續的 `updateInternal> Exception thrown`；(b) 心跳 `overflow`、`drainFailed`、`anomalies` 為 0，`live=0`；(c) W107 上線後背景來源消失，`deferred` 應維持 0/0，不是 0 就看 `sources` 是哪條新路徑（`sources` 的次數是有記明細的那幾筆，總數看 `deferred`）；(d) 沒有 `Getting bucketBits while no Component data`。`live>0` 或 (d) 出現時，代表有背景執行緒在 reset 已登記的 entity（伺服器上只有 WorldReuser 會這樣做，推論）：延後的移除排空時元件已釋放，bucket 可能留下殘留，要排重啟並回報。

**守門與驗證**：
- SmokeCheck：存在理由——原版 `UnregisterEntity` 先呼叫 `Engine.removeEntity`、之後才讀 `addedToEntityManager`；呼叫點清冊——`Engine.addEntity`／`removeEntity`／`update` 全 jar 各只有 `GameEntityManager` 一處；原版 `UnregisterEntity`、`RegisterEntity`、`Engine.addEntity`／`removeEntity`、`EngineEntityManager.addEntity`／`removeEntity`／`processPendingOperations`／`addEntityInternal`／`removeEntityInternal`、`EntityOperation.reset`、`SingleThreadPool.obtain`／`free` 本體 SHA 鎖（各配負對照）；手術後只有那 3 個呼叫換成 helper、`Save` 頭部恰一個 `beforeSave`，`GameEntityManager` 其餘方法不變；helper 的 catch 只有 `RuntimeException`／`LinkageError`，每個 `DebugLog.log` 都在含兩者的 try 內（配放寬成 `Throwable`、拿掉 try 兩個負對照）。
- `MdcEntityEngineGuardTest`（`build.ps1` [9zzp/10]，on、off、defer-off、guard-off 四個 JVM，自驗 argv）：真 `UnregisterEntity`、真 `Engine`、真 `processPendingOperations`。事故重現——主執行緒 `free` 做到一半（已放回池、還沒 `reset`）時背景執行緒 Unregister 一個從沒進過 engine 的 entity，之後主執行緒 `reset`：off 佇列留下 entity 為 null 的 Remove，連續三次 `processPendingOperations` 都拋 `key cannot be null`、那筆一直留著（負對照）；on 背景沒碰操作池與佇列、entity 旗標沒被背景寫，下一個 tick 排空。背景在 engine 處理中與不在處理中各 Unregister 一個已登記的 entity：回來時還在 engine、記一筆 `live`，排空後離開；背景三筆依 FIFO 套用；背景先加後移取消待加入、排空後不在 engine 與 bucket；背景移除在佇列時主執行緒加回同一個 entity 不撞 `Entity is already registered`、只在 engine 一次；排空時 `already registered` 不外拋、下一筆照做；`beforeSave` 只在主執行緒排空；`mainThread` 為 null 照原版；計數恆等式 `deferred = drained + cancelled + pending`。真併發（D9）：3 條背景執行緒各對自己的 40 個 entity 交替加入／移除共 6 萬筆，主執行緒同時不停 `update`；最後每個 entity 的狀態等於它最後一次呼叫、engine 沒有重複、計數守恆、排空零失敗。

**部署**：manifest 新增 `zombie/entity/MdcEntityEngineGuard.class`、`zombie/entity/MdcEntityEngineGuard$Entry.class` 與 `zombie/entity/GameEntityManager.class`（W105–W107 合計見 2do）。

**退場**：官方讓背景執行緒不再碰 engine（`UnregisterEntity` 回到先看是否登記過，或載車改在主執行緒），或 SmokeCheck 的存在理由、SHA 鎖轉紅時重估。

<a id="2dn"></a>
## 2dn. 待處理佇列單筆壞資料不再卡死主迴圈（W106，server，預設 on）

**問題**：見 2dm。原版 `EngineEntityManager.processPendingOperations` 逐筆處理待處理的加入／移除，任一筆拋例外時，例外在 `pendingOperations.clear()` 之前外拋，那筆與後面所有筆都留在佇列，下一個 tick 從頭重來、再拋一次。一筆壞資料（entity 為 null、已登記又被加入、listener 拋例外）就讓主迴圈每個 tick 都中斷。W105 擋住已知的來源，這一刀讓「佇列卡死」本身不再發生。

**做法**：三個 `addEntityInternal`／`removeEntityInternal` 改道 `MdcEntityEngineGuard.applyAdd`／`applyRemove`。entity 為 null 時略過並記錄；單筆拋 `RuntimeException` 時收好那個 entity 的旗標、記錄後繼續：加入失敗清掉 `scheduledDelayedAddToEngine`（不清的話，之後的移除會走取消分支、不真的移除），移除失敗且 `removingFromEngine` 還是 true 時補完原版尾段（清元件操作處理器、`removingFromEngine`、`addedToEngine`）。迴圈照原版 `free` 與 `clear`，壞的那筆不再留在佇列。`Error` 照常外拋。entity 為 null 的那筆代表背景執行緒寫過操作池，那個 entity 的旗標可能卡住，log 會建議在下個重啟窗口重啟。

**手術**：掛在既有的 `EngineEntityManager` ClassPatch（同一 class 只能有一個 ClassPatch）。`processPendingOperations` 的 `addEntityInternal`（offset 65）、`removeEntityInternal`（offset 76、103）同形改道，命中 3。offset 103 在 `RemoveAll` 分支，原版沒有任何呼叫者會產生這種操作（SmokeCheck 死碼鎖），改道後的行為與另兩處相同。

console：

```text
[MinidoracatJavaPatch][EntityEngineGuard] skipped null remove n=<n> thread=<執行緒>（佇列裡的操作 entity 為 null：…）
[MinidoracatJavaPatch][EntityEngineGuard] add failed n=<n> thread=<執行緒> entity=<類別@id> ex=<例外> at <堆疊前 8 層>
```

每種前 20 筆與之後每 1000 筆記一行；計數在 2dm 的心跳（`nullOps`、`opFailed`）。

**開關**：`-Dmdc.entityOpGuard=on|off`（`0`／`off` 純委派原版），預設 `on`，需重啟；與 W105 各自獨立。

**上線驗收**：心跳 `nullOps=0/0`、`opFailed=0/0`。不是 0 時那一輪沒有卡死，但要找出來源。

**守門與驗證**：
- SmokeCheck：死碼鎖——`Engine.removeAllEntities` 全 jar 沒有呼叫者，`EngineEntityManager.removeAllEntities` 兩個多載只由它串接；手術後 `processPendingOperations` 只有那 3 個呼叫換成 helper，`EngineEntityManager` 其餘方法不變（`add`／`removeEntityInternal` 另有既有的 `FastIdentityArrayRemoval` 手術）；`applyAdd`／`applyRemove`／`drain` 包原版呼叫的 try 只接 `RuntimeException`。
- `MdcEntityEngineGuardTest`（同 2dm 四個 JVM）：佇列 [移除 A、entity 為 null 的移除、加入 B]——guard on 一次處理不拋、A 移除、B 加入、佇列清空；off 每次都拋、佇列 3 筆不動、B 永遠沒加入（負對照）。entity 為 null 的加入；已登記的 entity 被加入（旗標清掉、後一筆照加、之後的移除真的把它移出 engine）；移除時 listener 拋 `RuntimeException`（旗標收好、後一筆照加）；listener 拋 `AssertionError` 時照常外拋。

**部署**：manifest 的 `zombie/entity/EngineEntityManager.class` 內容更新（W105–W107 合計見 2do）。

**退場**：官方讓 `processPendingOperations` 單筆失敗不卡住佇列，或 SmokeCheck 的 SHA 鎖轉紅時重估。

<a id="2do"></a>
## 2do. 背景載車時把拖車動物放進車廂排回主執行緒（W107，server，預設 on）

**問題**：`ServerPlayersVehicles` 執行緒載車（`VehiclesDB2$QueueLoadChunk.processWorldStreamer → BaseVehicle.load`）時，對存檔裡每隻拖車動物呼叫 `addAnimalInTrailer`：它在背景執行緒把動物移出世界（engine、cell 的移除清單、雞舍、動物區域、每幀更新清單）並 `sendExtraUpdateToClients`（`AnimalInstanceManager` 與 `AnimalSynchronizationManager` 的 HashMap），主迴圈同時在讀寫這些結構。這是 W105 唯一已知的背景 engine 呼叫來源。同一天 `AnimalSynchronizationManager.update` 的 `ConcurrentModificationException` 原本推測也來自這裡；這一刀上線後正式服照樣出現、次數與之前相當，所以正式服上剩下的那些不是這條路造成的，來源沒查。不過原版 42.22.2 不裝修補時，這條路本身也會觸發它：反覆卸載、重載 18 台各裝 25 隻母雞的畜牧拖車，20 次循環就出現好幾次（2026-12-13 實跑，見 W119 的 TIS 回報 [#104051](https://theindiestone.com/forums/topic/104051-42222-42230-rc4-mp-dedicated-concurrentmodificationexception-in-animalsynchronizationmanagerupdate-when-background-thread-loads-trailer-animals/)）。原版在這一段拋例外時，`vehicleLoaded` 會把整台車當讀檔失敗。

**做法**：`BaseVehicle.load` 裡的兩個 `addAnimalInTrailer(IsoAnimal)` 在非主執行緒時照順序排進 FIFO；`VehiclesDB2$QueueLoadChunk.processMain` 頭部在主執行緒依序呼叫原版。背景執行緒載完一個 chunk 才把它的 `QueueLoadChunk` 放進主執行緒佇列，所以它的動物一定在它的 `processMain` 之前放進車廂，車加進世界時動物已經在車廂裡，與原版相同。動物的建構與讀存檔仍在背景執行緒。主執行緒呼叫或 `mainThread` 還沒設定時照原版。排空時某一筆拋 `RuntimeException` 只記錄、下一筆照做（不會因此刪車）。動物移出世界因此改在主執行緒，W75、W105 看到的是主執行緒呼叫。

**手術**：`BaseVehicle.load(ByteBuffer,int,boolean)` 兩個 `addAnimalInTrailer(IsoAnimal)`（offset 908、969）同形改道 `TrailerAnimalDefer`，掛在既有的 `BaseVehicle` ClassPatch，命中 2；新 ClassPatch `VehiclesDB2$QueueLoadChunk`，`processMain` 頭部無參數 `beforeLoadChunkMain()`，命中 1。其餘指令與 frames 不變。

console：

```text
[MinidoracatJavaPatch][TrailerAnimalDefer] 首次生效 raw=null（…）
[MinidoracatJavaPatch][TrailerAnimalDefer] deferred n=<n> thread=<執行緒> via=<呼叫鏈>
[MinidoracatJavaPatch][TrailerAnimalDefer] beat deferred=<n> drained=<n> pending=<n> maxPending=<n> failed=<n> overflow=<n> anomalies=<n> sources=[…]
```

`deferred` 行前 20 筆與之後每 1000 筆記一行；心跳最多每 5 分鐘一行，只在有車輛 chunk 載入時。

**開關**：`-Dmdc.trailerAnimalDefer=on|off`（`0`／`off` 純委派原版），預設 `on`，需重啟。

**上線驗收**：(a) 心跳 `failed`、`overflow`、`anomalies` 為 0、`pending=0`；(b) W105 的 `deferred` 降到 0/0；(c) 有動物的拖車在玩家靠近載入後，動物照常在車廂裡（打開拖車的動物清單）。

**守門與驗證**：
- SmokeCheck：原版 `BaseVehicle.addAnimalInTrailer(IsoAnimal)`、`VehiclesDB2$MainThread.update`、`VehiclesDB2$WorldStreamerThread.update`（背景載完才放進主執行緒佇列）本體 SHA 鎖（各配負對照）；呼叫者清冊——`BaseVehicle.load(ByteBuffer,int)` 只有 `VehicleFullUpdatePacket.parse`（主執行緒）、`QueueLoadChunk`（伺服器背景載車，排空點就在它的 `processMain`）、`QueueLoadVehiclesInMeta` 與 `WorldStreamerThread`（後兩條只在單機／客戶端：前者只由 `IngameState.enter` 排、後者只由客戶端 `WorldStreamer` 呼叫，也一起鎖），清冊變了就重估排空點；手術後 `load` 只有那 2 個呼叫換成 helper、`processMain` 頭部恰一個 `beforeLoadChunkMain`，`QueueLoadChunk` 其餘方法不變；helper 的 catch 契約同 2dm。
- `TrailerAnimalDeferTest`（`build.ps1` [9zzq/10]，on、off 兩個 JVM，自驗 argv）：沒跑建構子的真 `BaseVehicle` 與真原版 `addAnimalInTrailer`。on 背景三筆只排隊、原版沒跑、不拋；背景呼叫排空點不排空；主執行緒排空依 FIFO、每筆的例外吞掉、下一筆照做；主執行緒與 `mainThread` 為 null 照原版當下執行；off 背景當下執行、第一筆的例外拋回背景呼叫端、後面沒跑（負對照）。
- 實機 E2E（2026-11-22，9950X3D，42.22.2 專用伺服器，agent jar `47b0052`；情境不公開）：伺服器在玩家旁生一台載動物的拖車、照原版 `addAnimalInTrailer` 放進三隻不同種類的動物，玩家傳走讓那一區卸載（伺服器上那台車不在世界）、再傳回來讓它經背景載車重新載入。三輪都 `RESULT PASS`，三隻動物的 ID 與種類前後相同、地上 0 隻、客戶端也看到三隻：on（`[mdc-agent] ARMED: 88 patched classes`）`[TrailerAnimalDefer] deferred` 3 行、都是 `thread=ServerPlayersVehicles via=BaseVehicle.load…<VehiclesDB2$QueueLoadChunk.vehicleLoaded…`，W105 `deferred` 0 行；W107 off 時 W107 0 行、W105 `deferred remove … thread=ServerPlayersVehicles entity=IsoAnimal@…` 3 行（背景執行緒確實走到 `Engine.removeEntity`，由 W105 接住）；不帶 agent 的原版兩種行都 0。三輪都沒有 `key cannot be null` 與 `updateInternal> Exception thrown`。這個情境驗的是排回主執行緒後動物不少、移出世界在哪條執行緒做；事故的競爭（主迴圈剛好在走訪 engine）單台拖車重現不了，原版這輪也沒出事。

**部署**：manifest 新增 `zombie/mdc/TrailerAnimalDefer.class`、`zombie/mdc/TrailerAnimalDefer$Entry.class` 與 `zombie/vehicles/VehiclesDB2$QueueLoadChunk.class`，`zombie/vehicles/BaseVehicle.class` 內容更新。W105–W107 合計（192 → 198 個 class：88 個 patched class、264 個命中點、110 個 helper）。

**退場**：官方把拖車動物的放入改在主執行緒，或 SmokeCheck 的 SHA 鎖轉紅時重估。

---

<a id="2dp"></a>
## 2dp. 引擎沒熄火就下車走遠，回來後車門與引擎蓋的模型綁著舊零件（W108，client；42.23.0 官方已修，退役）

**症狀**（單機；TIS [#99519](https://theindiestone.com/forums/topic/99519-42202-vehicle-state-reloading-with-engine-on/)）：引擎發動中下車走遠，回來後車門、引擎蓋的位置跑掉，而且打不開。原版 `BaseVehicle.shouldUpdateInMeta` 是「警報響、警笛開或引擎運轉」三者之一，所以警報與警笛推測也會，沒實測。

**根因**（javap 對 42.22.2 jar `3c4a7c5f`）：車在上述情況離開已載入範圍時改由 `VirtualVehicle` 在 meta 裡模擬，零件（`VehicleParts`）跟著它。玩家走回來，chunk 載入時建一台新的 `BaseVehicle`，照它自己存檔的零件建好 `models`（每個 `ModelInfo.part` 指向那一份零件）；之後 `VirtualVehicleManager.removeFromMeta` 呼叫 `VirtualVehicle.removeFromMeta(新車)`，offset 17 的 `BaseVehicle.adoptParts(meta 的零件)` 只換 `parts`、`setOwner`、重新 `addToWorld`，不碰 `models`。`ModelInfo.part` 仍指被換掉的舊零件：`playPartAnim` 開頭檢查零件在不在車上就提早結束，門的開關動畫、`postupdate` 依零件狀態補播的姿勢都對不到現在的零件。全 jar 呼叫 `adoptParts` 的只有這一處；`BaseVehicle.addToWorld` 與 `IsoChunk.removeFromWorld` 進出 meta 的那段都以 `!GameServer.server && !GameClient.client` 為條件，多人的客戶端與伺服器都不會走到。

**手術**：`VirtualVehicle.removeFromMeta` 內唯一的 `invokevirtual BaseVehicle.adoptParts` 1:1 改道 `VehicleModelRebind.adoptParts(BaseVehicle, VehicleParts)`：先照原版呼叫 `adoptParts`（在 try 之外，例外照原版外拋），再把 `models` 裡每個 `ModelInfo.part` 改指車上現在同一個 id 的零件（`getPartById`）。不增刪 `models`、不重建模型實例；`modelScript` 維持收養前算的值（只有 meta 期間零件上裝的物品被換掉才會不同）。沒收養時（原版三個提早 return：零件是 null、腳本不同、owner 已是 `BaseVehicle`）查到的就是原本的零件，一個都不換。重綁那段的 `RuntimeException`／`LinkageError` 吞掉並記一行，收養已完成，就是原版狀態。新 ClassPatch `VirtualVehicle`，1 個命中點；堆疊形狀與指令長度不變，frames 保留。standard、lowmem、compat 三版都有（PZ_Optimization 不換 `zombie/vehicles/`）；三個 recipe 進版 v3.10。

**kill switch**：`-Dmdc.vehicleModelRebind=off`（或 `0`）照原版，需重啟。第一次真的重綁（數量大於 0）時在 console.txt 記一行 `[MinidoracatJavaPatch][VehicleModelRebind] rebound N part model(s) of <腳本> to the parts adopted from meta (thread <執行緒>)`，之後不再記。`VirtualVehicle.stopUpdatingInMeta`（舊車拿回自己的零件）也經過這個呼叫，重綁 0 個、不記。

**不處理**：
- 收養來的零件被 `addToWorld` 兩次（`adoptParts` 內一次、`BaseVehicle.addToWorld` offset 87–91 一次）：原版行為，有沒有實害沒查。
- 其他 MOD 在 meta 期間換了零件上的物品：模型腳本沿用收養前的，到下一次 `setModelVisible` 才更新。

**守門與驗證**：
- Patcher：`VirtualVehicle.removeFromMeta` 1 個命中點。
- SmokeCheck（standard、lowmem、compat）：存在理由——全 jar 呼叫 `adoptParts` 的只有 `VirtualVehicle.removeFromMeta`；`adoptParts` 不碰 `models`；`ModelInfo.part` 是 public、非 final、型別 `VehiclePart`（官方多一個呼叫點或開始在收養時重建 `models` 就轉紅，重估撤刀）；手術後 `removeFromMeta` 的文字只有一個改道不同；`VirtualVehicle` 其他方法不變；helper 恰一個 `adoptParts` 而且不在任何 try 範圍內。
- LoadCheck：helper 的簽名。
- `VehicleModelRebindBehaviorTest`（三個變體各跑 on、off，裸 JVM、全用真 class）：on 收養後每個 `ModelInfo.part` 是車上現在同 id 的零件、`models` 同一批物件、真的 `setModelVisible(現在的門, 門模型, true)` 回傳既有的 info、再收養一次重綁 0 個、`setModelVisible(現在的門, 門模型, false)` 拿掉門的模型；off（kill switch 實跑＝原版負對照）零件已收養但 `ModelInfo.part` 全是舊零件。兩種模式都驗腳本不同時不收養也不重綁、`models` 有 null 項時例外不外洩且收養完成。
- 實機 E2E（2026-11-24，9950X3D，client 包 0.3.8 `3b03949+dirty`，情境 `vehicle-rebind-sp`：`Base.SportsCar_ez` 引擎發動中下車、傳到 14322,4969 等車卸載 15 秒、傳回，再開三扇門、照原版 `setInventoryItem(nil)` 拆左前門）：standard 的 on（`jpw108-1124a-on`）、離開前右前門開著（`-door`，同時 `-Dmdc.vehAnimSkip=verify`）、左前車窗半開（`-window`）都 `RESULT PASS`，回來後 stale=0、三扇門各恰一個綁著現在零件的 ModelInfo、門保持開著、車窗 openDelta 仍 0.5、拆掉的門模型消失；console 一行 `rebound 7 part model(s) of Base.SportsCar_ez … (thread MainThread)`。熄火對照（`-engoff`）PASS 且沒有這行。同一顆 jar 加 `-Dmdc.vehicleModelRebind=off`（`-off`）重現原版：stale=7、5 項 FAIL（門與引擎蓋沒有綁現在零件的 ModelInfo、拆掉的門模型還在），截圖引擎蓋不見、門的位置不對。相容版＋PZ_Optimization（我們排第一）5 輪：4 輪 PASS；1 輪（`jpw108-1124a-compat`）開場第 2 幀在 PZ_Optimization 的 `MovingObjectUpdateScheduler` 裡，由 `BaseVehicle.update` 的 `this.chunk.vehicles.remove` 丟 NPE（`this.chunk` 是 null）退回主選單，還沒走到 W108。這段 bytecode 與原版相同，不是本包造成：W61 要先讀 `this.chunk.refs`（chunk 是 null 會先在那裡 NPE）、W62 的 `contains` 在原版 `chunk != null` 守衛內、W65 在這一行之後才執行，車輛 helper 對 `chunk` 只讀不寫。推測（讀 bytecode 推得、未重現）：PZ_Optimization 進世界時只等中心的 chunk 到齊，其餘 chunk 先跑過第一次 `IsoChunk.update()` 才 `doLoadGridsquare` 生車，原版只在第一次 `update()` 設 `vehicle.chunk`，這些車的 `chunk` 就一直是 null。PZ_Optimization＋`-Dmdc.agent=off` 4 輪、standard 5 輪都沒出現。相容版 kill switch 那輪與 PZ_Optimization＋`-Dmdc.agent=off` 4 輪都 stale=7。所有輪次 `pose mismatch`（W54）0 行。
- PZ_Optimization 單獨重現（2026-11-24，9950X3D，revision 3d39148846，遊戲複本沒有 `.mdc-patches`、json 沒有 `-agentpath`，launcher 沒有 `[mdc-agent]`）：單機開新世界、進場約 100 幀就關，`centerFirstLoad=true`（預設）30 輪中 1 輪，同樣在 f:2 由 `BaseVehicle.update` 的 `this.chunk.vehicles.remove` 丟 NPE、退回主選單；`-Dpzopt.centerFirstLoad=false` 30 輪 0 次（次數太少，分不出 center-first 是不是原因）。這個 NPE 不裝本包也會發生。

**退場**：官方在收養時重綁或重建 `models`，SmokeCheck 的存在理由轉紅時撤刀。

---

### 2026-12-15 42.23.0 對版（退役）

**官方已修，退役**（PR #4）。42.23.0 的 `BaseVehicle.adoptParts` 收養零件後，逐個把 `models` 裡 `ModelInfo.part` 換成新車上同一個 id 的零件，和 W108 做的一樣；全 jar 唯一的呼叫者仍是 `VirtualVehicle.removeFromMeta`。`VehicleModelRebind`、client 包的這一刀與 `VehicleModelRebindBehaviorTest` 一併刪除。復活：`git checkout b34dd13 -- patcher/game-client/zombie/mdc/VehicleModelRebind.java patcher/tests-client/zombie/mdc/VehicleModelRebindBehaviorTest.java`，再回填 `PatchConfig.client*()` 與 `build-client.ps1`。

<a id="2dq"></a>
## 2dq. 長大撞同號只刪同物種（W109，server，預設 on）

**問題**：`AnimalData.grow` 讓長大後的新動物沿用舊 `animalId`，再呼叫 `parent.checkForChickenpocalypse(newAnimal)`：以 `parent.getSquare()` 為起點，x、y 各 `[-4, +4)`、同一層的格子用 `getAnimals()`（排除掛鉤屠體）找另一隻同 `animalId` 的動物，找到就 `parent.delete()` 回 true，`grow` 接著刪掉新動物並 return。這段是用來擋複製體長大的，但不看物種；`animalId` 由 `IsoAnimal.init` 的 `Rand.Next(10000)` 給，不同物種本來就會撞號，所以幼體長大時附近剛好有同號的別種動物，就整隻消失，沒有死亡紀錄。W60（[2bx](#2bx)）的 `grow-dup` 在本服 8 天記到 11 行，其中 2 行是異種同號。

**做法**：不新增手術，沿用 W60 的 `grow` 改道（offset 313 → `AnimalLossProbe.growDuplicate`）。`growDuplicate` 最前面先跑 `spare(parent, newAnimal)`：用和原版相同的起點、範圍與過濾找同號者；有同號者，而且每一隻都和長大前、長大後的動物確定不同物種（雙方 `adef.group` 都非 null、非空字串，不分大小寫也不同）時，不呼叫原方法、回 false，`grow` 照 false 分支繼續 `checkForWater`、`addToWorld`，與附近沒有同號者時相同。任一同號者是同物種、group 資料不全、`getSquare()` 為 null、沒有同號者，或判定拋 `RuntimeException`／`LinkageError`（計 `anomalies`），都交回原版照刪或照常，再照 W60 記 `grow-dup`。不重抽 `animalId`：重抽會讓已出生幼崽找回母親（`attachBackToMother`）與用 `getAnimalID()` 當識別的 MOD 失聯；代價是 ±4 格內異種同號會並存，這在 ±4 格外本來就是常態。

**只在伺服器**：`grow` 唯一的呼叫者是 `AnimalData.checkStages`，它只由 `AnimalData.update` 呼叫，後者只在 `IsoAnimal.updateInternal` 的 `GameClient.client` 為 false 那一側呼叫。

console（明細走 W60 的額度，每 60 秒最多 30 行；`twin` 是範圍內第一隻同號者；到達這個檢查時長大前的動物在水格，原版 `grow` 接著會作廢，這時照樣放行但不計數、不印。一般在水格上長大時新動物建構就失敗，`grow` 更早中止、走不到這裡，那種重試看 W37 的紀錄）：

```text
[MinidoracatJavaPatch][AnimalLossProbe] 首次生效（…）growIdClash=<on|off> drops=<n> … growSpared=<n> …
[MinidoracatJavaPatch][AnimalLossProbe] grow-spared#<n> animal=<種類>#<animalId> pos=… group=<物種> newType=<長大後種類> twin=<種類>#<animalId> pos=… twinGroup=<物種>
```

**開關**：`-Dmdc.animalGrowIdClash=0|off` 照原版（W60 照記 `grow-dup`），預設 on，需重啟；與 `-Dmdc.animalLossProbe` 互不影響，觀測關掉時放行照做、`grow-spared` 照印。

**部署**：W109 不新增 class 或手術點，只有 `zombie/mdc/AnimalLossProbe.class` 內容更新。部署一律使用同一次建置產出的 agent jar 與兩份 manifest。

**上線驗收**：首次生效行帶 `growIdClash=on`；出現 `grow-spared` 的那隻動物照常長大（成體在原位、ID 不變）。`grow-dup` 照記沒放行的情況（同物種同號、物種資料不全、混有同物種），行內的 `twin` 是範圍內第一隻同號者，不一定是沒放行的原因。

**守門與驗證**：
- SmokeCheck：原版 `IsoAnimal.checkForChickenpocalypse`、`IsoGridSquare.getAnimals()` 與 `getAnimals(ArrayList)`（掛鉤過濾在後者）、`AnimalData.grow`、`AnimalData.checkStages`、`IsoAnimal.updateInternal` 本體 SHA 鎖（各配負對照），helper 照抄的就是這些本體；全 jar 呼叫者清冊 `grow` ← `checkStages` ← `AnimalData.update` ← `IsoAnimal.updateInternal`（各恰 1），`updateInternal` 的 `AnimalData.update` 在唯一 `GameClient.client` 讀取的 IFEQ 目標之後、client 分支以 RETURN 結束；`grow` 依序 `setAnimalID` → `checkForChickenpocalypse` → `checkForWater` → `addToWorld`（各恰 1），`checkForChickenpocalypse` 後緊接 IFNE 跳去刪新動物、回 false 才落到 `checkForWater`；`AnimalDefinitions.group` 是 public String、`IsoAnimal.adef` 是 public；`spare` 內沒有 `checkForChickenpocalypse`／`delete`／`setAnimalID`／`removeFrom*` 呼叫，`growDuplicate` 開頭就是 `SPARE && spare(parent, newAnimal)` → return false；出貨的 `checkForChickenpocalypse` 與原版文字相同（行為測試經 `super` 走的就是它）。
- `AnimalLossProbeTest`（`build.ps1` [9zi/10]，on、off、spare-off 三個 JVM，自驗兩個開關）：替身的 `getSquare()` 回所在格、`delete()` 只記次數，每個佈局先直呼真原版 `checkForChickenpocalypse` 當負對照。15 個佈局：異種同號（on 放行、原版 0 次、delete 0、一行 `grow-spared`；spare-off 照原版刪、記 `grow-dup`）、同物種同號、group 只差大小寫、同號者一異一同、沒有同號、parent 沒有 adef、長大後 group 為 null、同號者 group 為空字串、同號者與長大後同種、dx=−4 與 dy=−4 算、dx=+4 與 dy=+4 不算、不同層不算、掛鉤不算、`getSquare()` 為 null；放行以外的情境結果都與真原版相同。判定拋例外、log 拋例外各計 `anomalies`（後者仍放行）。另以固定種子跑 200 組隨機佈局差分：on 等於「範圍內有不是確定異種的同號者就取真原版結果，否則 false」，spare-off 等於真原版。off（`animalLossProbe=off`）放行照做、照印。
- 同一個測試另有水格案例（替身直接呼叫 helper）：異種同號而長大前的動物在水格時放行（原版 0 次、delete 0），`growSpared` 與 `grow-spared` 行數不變；查水格拋例外時照樣放行、`anomalies` 加一、不計不記。
- 實機 E2E（9950X3D，情境 `animal-grow-clash-mp`，jar `f3d050c5`）：`jp-agc-on-1125b` 放兩組同號動物（小雞配兔子、小雞配母雞）讓小雞長大：異種那組記一行 `grow-spared#1 … group=chicken newType=cockerel … twinGroup=rabbit`，成雞與兔子都留在伺服器、客戶端也看得到；同種那組照原版刪、記 `grow-dup#1`；`anomalies=0`。對照 `jp-agc-off-1125a`（`-Dmdc.animalGrowIdClash=off`，同分支較早的建置）兩組都記 `grow-dup`、異種那組只剩兔子。
- 沒驗：MOD 動物沒設 `group` 時照原版刪，只有行為測試、沒有實機驗。

**退場**：官方改成依物種判斷或改用不會撞號的 ID 時撤刀；SmokeCheck 的 SHA 鎖或呼叫鏈轉紅時重估。

---

<a id="2dr"></a>
## 2dr. 門同步回送閘（W110，server，預設 observe）

**問題**：客戶端送來門的 SyncIsoObject，伺服器 `IsoDoor.syncIsoObject` 的遠端分支把 `locked`、`lockedByKey`、`health` 直接蓋成封包值，開關不同才開關，再對車庫門的每一片 `setOpen`／`setLockedByKey`／`changeSprite`、重算格子，之後轉發給其他 `isRelevantTo` 的連線，尾段再重算路徑與屬性、觸發 `OnContainerUpdate`、`flagForHotSave`。內容和伺服器現況相同的包也全部照做、照轉發。客戶端的 `setLockedByKey(v)` 在值變了時會 `sync` 回送（伺服器上不會），所以客戶端收到車庫門同步、改到別片的鎖，就把那片回送；伺服器狀態剛換成新值、舊值的回送晚到時，伺服器被翻回舊值並轉發，兩個以上客戶端就互相觸發。2026-11-27 正式服兩條連線各 202–310 包／秒、持續 5 分鐘（W58 [2bv](#2bv) 的 flood 行抓到的）。

**做法**：不新增手術，掛在 W58 的 helper `SyncIsoObjectProbe.syncIsoObject` 裡、既有記帳之後、原方法之前：`DoorSyncGuard.allow(obj, remote, connection, bb)` 回 true 才呼叫原方法。只處理遠端、`bb` 非 null、收包物件是 `IsoDoor`、`square` 非 null、`getObjectIndex() != -1` 的包，其餘照原樣；收包物件是 `IsoThumpable` 的門片、以及全由 `IsoThumpable` 組成的車庫門不在範圍內（格式不同，照原版處理）。只在主執行緒（`mainLoopDealWithNetData`）被呼叫，不加鎖。
- **預讀**：記下 `bb.position()`，照 `IsoDoor.syncIsoObjectSend` 的格式讀出 `isOpen`、`locked`、`lockedByKey`、兩個試開旗標、`health`、`lastPlayerOnlineId`、是否車庫門與各片的 `NetObject`（照 `NetObject.parse` 的格式自己讀；片用 `IsoWorld.instance.currentCell.getGridSquare` 與 `getObjects()` 取，不呼叫 `NetObject.getObject()`，免得索引無效時多印一行 warn）。放行時把 position 還原，原方法從頭讀。預讀拋 `BufferUnderflowException`（短包）計 `malformed`；其他 `RuntimeException`／`LinkageError` 計 `anomalies`，前 5 次各印一行類別與訊息；兩者都還原 position、照原樣呼叫原方法。
- **分類**：`same`＝沒有試開旗標，本片開關、`lockedByKey`、`health` 都等於封包值，每一片都取得到、是 `IsoDoor` 或 `IsoThumpable`、開關與鎖都等於封包的 `lockedByKey`，而且目前的 sprite 等於 `changeSprite` 會設的那個；本片 `locked` 只在本片沒有列在片裡時才和封包的 `locked` 比：原版先 `this.locked = bLocked`，但 `syncIsoObjectSend` 第一片就是自己，迴圈裡的 `setLockedByKey(bLockedByKey)` 經 `setIsLocked` 又把本片 `locked` 蓋成 `bLockedByKey`。也就是原版處理這一包後除了 `lastPlayerOnlineId` 以外什麼都不變。`flip`＝本片或任一片的開關或鎖和原版處理後的值不同。其餘（帶試開旗標、有片取不到、片不是門、片的 sprite 和開關不符、只有 `health` 不同）計 `other`、照原樣；帶試開旗標或有片取不到時就算狀態不同也算這類，不計入限速。各片只用來分類，不影響限速的對象。
- **翻轉限速**：隔離對象是「這扇 `IsoDoor` × 這條連線」：以收包的 `IsoDoor` 與送包的 `UdpConnection` 兩個物件參考為 key，用 identity 比較。每個 key 記 1 秒視窗內的 flip 數，第 9 個（`FLIP_LIMIT` 8）起這個 key 隔離 3 秒；隔離期間這個 key 的遠端門同步一律算丟包（含 same 與 other 那類）。另一條連線對同一扇門、同一條連線對別扇門（即使被這扇門的封包列為片）都照原樣。追蹤表是小陣列線性掃描，上限 256 筆、每筆握住門與連線的參考：滿了先就地淘汰不在隔離中、1 秒內沒有 flip 的紀錄，仍滿就不建紀錄、照原樣並計 `overflow`；60 秒沒有 flip、不在隔離中的紀錄在 beat 時清掉。
- **observe**（預設）：只計數，一律還原 position、照原樣呼叫原方法；該丟的包計 `wouldDrop`；不主動同步。
- **enforce**：`same` 的包用 VarHandle 把 `lastPlayerOnlineId` 寫成封包值，不呼叫原方法，計 `sameSkipped`；觸發隔離的那一包丟掉，把收包的那扇 `IsoDoor` 排進待補同步；隔離期間丟包計 `dropped`。隔離到期後的下一次呼叫（任何物件、任何連線）先解除到期的隔離：期間丟過包就把門排進待補同步，每次隔離最多一次；其餘照原樣。待補同步由 W58 helper 在這一包的原方法**之後**（不包 try，原方法丟例外時留到下一包）呼叫 `DoorSyncGuard.flushResyncs()` 送出：每扇門在送出當下用世界查回確認還在（`IsoWorld.instance.currentCell.getGridSquare(x, y, z)` 仍是門記得的那個格子物件、`getObjectIndex() != -1`），才呼叫一次 `syncIsoObject(false, (byte) 0, null, null)`（伺服器把現況主動同步給附近連線，`IsoDoor.syncIsoObjectSend` 會帶整條鏈），所以送出的是這一包套用之後的狀態；每扇門各自 try，到期補同步成功才計 `resyncs`，丟 `RuntimeException`／`LinkageError` 計 `resyncFailed` 與 `anomalies`（印一行 `anomaly … resync`），其他門照送。到期補同步讓封包被丟掉的客戶端收斂回伺服器現況，被丟掉的那些變更本身不會補回。
- **欄位找不到**：`IsoDoor.closedSprite` 或 `IsoThumpable.closedSprite` 查不到時整支不分類（等於 off）；`IsoDoor.lastPlayerOnlineId` 查不到時 enforce 降成 observe。首次生效行與 beat 的 `mode=` 會帶 `(fieldMissing,raw=<設定值>)`。

console（首次生效一行、每 5 分鐘一行 beat，用自己的計時，W58 關掉時照印；key 進入隔離時一行，同一筆仍在追蹤中的紀錄 10 秒最多一行（紀錄被清掉後重建就重新計）；anomalies 前 5 次各一行）：

```text
[MinidoracatJavaPatch][DoorSyncGuard] 首次生效（-Dmdc.doorSyncGuard=off|observe|enforce） mode=<模式> doorRemote=0 …
[MinidoracatJavaPatch][DoorSyncGuard] beat mode=<模式> doorRemote=<n> same=<n> sameSkipped=<enforce 對 same 不呼叫原方法的次數，observe 恆 0> other=<不分類、照原樣的包> flip=<n> quarantines=<n> dropped=<n> wouldDrop=<n> resyncs=<到期補同步成功次數，observe 恆 0> resyncFailed=<補同步丟例外的次數> maxFlipsPerSec=<這 5 分鐘單一 key 1 秒視窗最大 flip 數> tracked=<紀錄數> overflow=<表滿沒建紀錄的次數> malformed=<短包數> anomalies=<n>
[MinidoracatJavaPatch][DoorSyncGuard] quarantine#<n> mode=<模式> player=<帳號> guid=<guid> door=<x>,<y>,<z>#<index> sprite=<名稱|?> flips=<n> same=<n> quarantineMs=3000
[MinidoracatJavaPatch][DoorSyncGuard] anomaly #<n> <beat|decide|resync> <例外類別>: <訊息>
```

**開關**：`-Dmdc.doorSyncGuard=off|observe|enforce`（`0` 也是 off、`on` 也是 enforce，未知值當 observe），預設 observe，需重啟；和 `-Dmdc.syncIsoObjectProbe` 互相獨立，W58 關掉時這支照自己的開關運作。off 原樣呼叫原方法、不計數、不印。

**已知限制**：
- 只擋 `same` 停不掉兩個客戶端反相的回送（每一包到時伺服器剛被另一邊翻成相反值，就不是 same），所以才有翻轉限速。限速 8／秒與隔離 3 秒是讀碼推的，沒有實測資料：observe 上線後看 `maxFlipsPerSec` 再定，切 enforce 前要有兩個客戶端的實機驗證。
- enforce 下 `same` 的包不再轉發：別的客戶端原本會順便收到一包相同內容的同步。
- enforce 下 `same` 的包不再觸發伺服器的 `OnContainerUpdate`。
- 只處理收包物件是 `IsoDoor` 的同步：`IsoThumpable` 門片、全由 `IsoThumpable` 組成的車庫門照原版，不計數也不限速。
- 帶試開旗標或有片取不到的 flip 不計入限速；同一扇門被多條連線各自低於門檻地輪流翻轉時不會隔離。
- 追蹤表滿（256 筆都在 1 秒內有 flip 或在隔離中）時新的 key 不限速，只計 `overflow`。
- 車庫門每一片各自是 key：門檻是「每片 × 每連線」，同一條連線輪流從不同片送包時，每片各自計數。
- 隔離到期、補同步與清掉閒置紀錄都由收到的封包驅動，沒有背景計時：沒有任何 SyncIsoObject 進來時到期的隔離不會解除、補同步也不會送，直到下一包；追蹤表最多 256 筆。
- 真原版差分只涵蓋收包物件是 `IsoDoor` 的片；`IsoThumpable` 片的套用只有讀碼與 SHA 鎖，沒有跑過 jar 原版。

**部署**：本刀增量：manifest 新增 3 個 helper class（`zombie/mdc/DoorSyncGuard.class`、`DoorSyncGuard$Track.class`、`DoorSyncGuard$Handles.class`），`SyncIsoObjectProbe.class` 內容更新；不新增手術點。部署一律使用同一次建置產出的 agent jar 與兩份 manifest。

**上線驗收**：首次生效行帶 `mode=observe`、沒有 `fieldMissing`；beat 的 `doorRemote` 隨玩家開關門增加、`anomalies=0`、`malformed=0`、`overflow=0`。發生門的洪流時（W58 flood 行的 `obj` 是 `IsoDoor`），同一時段應有 `quarantine` 行，beat 的 `maxFlipsPerSec` 與 `wouldDrop` 上升；平常的 `maxFlipsPerSec` 要遠低於 8，否則先調常數再考慮 enforce。

**守門與驗證**：
- SmokeCheck：原版本體 SHA 鎖（各配負對照）：`IsoDoor.syncIsoObject`、`syncIsoObjectSend`、`setLockedByKey(Z)`／`(ZZ)`、`changeSprite`、`isOpen`、`setOpen`、`isLocked`、`setIsLocked`、`isLockedByKey`、`getOpenSprite`，`IsoThumpable.setLockedByKey(Z)`／`(ZZ)`、`changeSprite`、`isLocked`、`setIsLocked`、`isLockedByKey`，`NetObject.parse`、`getObject`（預讀與分類照抄、讀取的就是這些；任一轉紅＝封包格式或套用邏輯變了，重新核對分類，不改鎖讓它變綠）；`IsoDoor.lastPlayerOnlineId` 是 short、兩個 `closedSprite` 是 `IsoSprite`、`IsoThumpable.open`／`openSprite` 是 public。helper 契約：W58 helper 恰呼叫 `DoorSyncGuard.allow` 1 次、在原方法之前，恰呼叫 `DoorSyncGuard.flushResyncs` 1 次、在原方法之後，三者都不在 try 內（W58 原有的「原方法恰呼叫 1 次」照舊）；guard 全 class 恰 1 處主動同步、在 `flushResyncs` 內的 try 裡、呼叫對象是 `IsoDoor.syncIsoObject`（沒有以 `IsoObject` 呼叫的）；`DebugLog.log` 都在 try 內、全 class 的 handler 只有 `RuntimeException`／`LinkageError`。
- `DoorSyncGuardTest`（`build.ps1` [9zg2/10]，off、observe、enforce 三個 JVM，自驗模式與欄位都找得到）：門替身繼承 `IsoDoor`，`syncIsoObject` 照原版遠端分支的格式讀包、用真 `NetObject` 取片、真 `setLockedByKey`／`changeSprite` 套用並記轉發次數，主動同步記下送出當下的開關與鎖（雙開門與尾段重算略過）；原版負對照（相同內容的包照樣處理並轉發、舊值回送把伺服器翻回去並轉發）；經真 W58 入口一包；same（enforce 不呼叫原方法、寫入 `lastPlayerOnlineId`；其他模式照常、position 還原）；flip、試開旗標、只差血量、車庫門 4 片（3 片 `IsoDoor`＋1 片 `IsoThumpable`）same、片取不到、片的 sprite 不符；車庫門 `locked=false`／`lockedByKey=true`、伺服器各片都鎖著的包算 same 不算 flip；同一扇門 × 同一條連線 1 秒 9 個 flip 進隔離（enforce 丟包、對收包的那扇門主動同步一次、列為片的別扇門沒有；observe 計 `wouldDrop`、照常呼叫）、隔離中 same 與 flip 都丟、3 秒後恢復並在套用之後補同步恰一次（送出的開關與鎖等於套用後的狀態）、第二次洪流再隔離但 10 秒內只印 1 行；兩條連線對同一扇門各自計數（B 的 4 個加 A 的 8 個不隔離，A 被隔離後 B 照常）；到期補同步只在期間丟過包時發生、恰一次、observe 不補；送出當下世界查不到那個格子、或查到的是別的格子物件時不補也不計；負對照：套用前就送的補同步帶的是舊值；兩扇待補的門一扇補同步丟例外時計 `resyncFailed` 1、anomaly 一行、另一扇照送、當前封包的原方法照常；封包列為片的別扇門不被隔離；隔離中收包物件是同鏈 `IsoThumpable` 照原樣；追蹤表 256 筆滿時新門照原樣並計 `overflow`、1 秒後就地淘汰；短包計 `malformed`、還原 position、照原樣呼叫；beat 欄位（含 `sameSkipped`、`other`、`resyncs`、`resyncFailed`、`overflow`、`malformed`）與清掉閒置紀錄。真原版差分：用 jar 裡真正的 `IsoDoor.syncIsoObject`（只把送包對象換成空連線表、chunk 標成未載入），單門 same 包處理後全部實例欄位只有 `lastPlayerOnlineId` 變、開門與上鎖的 flip 照封包套用，車庫門 `locked=false`／`lockedByKey=true`、本片也列在片裡的包處理後收包片只有 `lastPlayerOnlineId` 變、另一片不變；同一包經閘分類成 same（enforce 的捷徑結果與真原版相同）或 flip。off 每包照常呼叫、零 log 行。
- 沒驗：enforce 沒有實機驗證；欄位找不到那條路沒有行為測試，只有 SmokeCheck 的欄位前提。

**退場**：官方讓客戶端不回送伺服器同步來的鎖、或伺服器不轉發相同內容時撤刀；SmokeCheck 的 SHA 鎖或欄位前提轉紅時重估。

<a id="2ds"></a>
## 2ds. 沒下雨時跳過集雨容器（W111，server，預設 observe）

**問題**：`FluidContainerUpdateSystem.updateSimulation` 每幀把液體容器 bucket 的全部 entity 交給 `updateEntity`。沒有降水時，原版對「快取沒失效、不含 Petrol」的容器只有純讀（`getRainCatcher`、`isEmpty`、`getPrimaryFluid` 等），不寫欄位、不呼叫回呼；真正做事的只有快取失效的（`getAmount` 重算快取並呼叫實體的 `onFluidContainerUpdate`）與含汽油的（蒸發、`sync`）。服主提供的正式服數字是乾燥幀這個迴圈約 2.5 ms（JFR）、W95 探針（[2dd](#2dd)）自己的唯讀全掃約 2.2–3.3 ms（我們沒複核），時間幾乎都花在逐件讀乾淨容器。

**做法**：helper `zombie/entity/MdcFluidDrySkip` 維護集合 S＝bucket 成員中「`cacheInvalidated` 為真，或 `fluids` 內有任一 instance 是 Petrol」的 entity（保守版，不照抄原版的 `isEmpty`／主液體判斷），每件記下它在原陣列的位置；乾燥幀把 S 依原陣列位置排序（bucket 序）後組成重用的 `ImmutableArray`（巢狀 `$View`）交給原版迴圈，雨雪幀整輪交原陣列。S 的來源：
- `FluidContainer` 7 個方法頭 `touch`：寫 `cacheInvalidated=true` 的 6 個方法（`invalidateColor`、`setCapacity`、`adjustAmount`、`adjustSpecificFluidAmount`、`addFluid(FluidInstance,F)`、`removeFluid(FZ,FluidConsume)`）與直接 `fluids.add` 的 `load`。主執行緒且 entity 是 bucket 成員才加入。掛在方法頭比 putfield 早、範圍也大（例如 `adjustAmount` 在容器空時不設旗標也會記下），只多不少，多的下一輪 prune 掉。
- bucket 原版 `addListener` 的新成員事件（`EntityBucket` 不動手術；原版 `addListener` 不防重，helper 自己記已掛過的 bucket）。
- `GameEntity.addComponent` 頭部 `onAddComponent`：`Engine.processing` 期間替換成員的 `FluidContainer` 時 bucket 更新會被合併、listener 收不到事件，這裡補上。原版已知路徑不會這樣走，Lua mod 可以（例如在 system update 內跑的配方 OnCreate）。
- 迴圈中新進 S（短路徑輪的原版迴圈進行中，回呼連鎖改到別的容器）：計 `loopAdds`；`$View.get` 記下迴圈目前讀到第幾件，新成員在原陣列排在目前這件之後（原版當幀稍後會輪到它）時「切後綴」：精簡陣列還沒讀的部分換成原陣列從目前這件之後的整段，原版迴圈每圈重讀 `size`，接下來逐件就是原版（切一次計一次 `cuts`，這一輪之後再新進的只計 `loopAdds`）；排在前面的原版當幀也不會再跑，不動，留到下一幀。同一輪查位置超過 16 次就不查、直接切（切了也與原版等價），避免回呼大量改容器時每次都線性搜尋。迴圈中查到的位置只用來決定切不切，不寫回 S（下一輪 on 與 observe 要重找的件數才一樣）；目前這件已不在原陣列（迴圈中 bucket 被增刪，或拋例外後被移出）時，這一輪不再跟，之後新進的只計數。
- 每輪先 prune（不再是成員、或不再符合上述條件的移除），再驗每件記的位置：失效或還不知道（新進的；listener 收到的新成員先拿原陣列最後一格當提示，已經先經 `addComponent`／`touch` 登記、位置還不知道的也補上這個提示）才在原陣列 `indexOf` 重找（計 `relocs`），找不到（還沒進原陣列）的這輪不交、留在 S；過半就不排序、直接照過半處理，否則依位置排序組陣列。單輪重找超過 64 件時照過半處理（計 `bigRounds`、退避）。
- 第一輪、過半退避之後、雨轉乾與背景事件之後重建：雨轉乾與背景事件先照原版跑一輪（settle），下一輪才全掃重建（重建時位置照原陣列順序一起記下）。
- 稽核：每 `auditEvery`（預設 64）個一般乾燥輪（不含重建、settle、過半與退避、雨、背景事件輪）全掃一次，成員中該留而不在 S 的計 `mismatches` 並補進 S；observe 只計數，on 先停用、再記 MISMATCH 與 DISABLED 兩行，本次啟動永久回原版。
- 退回原陣列的情況：有降水（`ClimateManager.getPrecipitationIntensity() > 0`，同原版判斷，NaN 視為乾）；背景執行緒改到 engine 內的容器（`offThread`，當輪回原陣列、settle 一輪後重建；寫入落在主執行緒選完之後時，當輪照交精簡陣列，下一輪才退回）；S 超過 bucket 的一半、或單輪重找位置超過 64 件（`bigRounds`，停止記錄，接下來 64 個乾燥輪直接交原陣列、不掃描，之後才重建，常駐過半時全掃攤到每 64 輪一次；退避長度固定，與 `auditEvery` 無關）；欄位反射取不到（`reflect`，停用）；helper 自己的 `RuntimeException`／`LinkageError`（停用）。停用是同步的：多個執行緒同時停用時只有第一個寫原因、印 `DISABLED`，稽核輸掉的只記 MISMATCH；停用依序寫原因、發布已停用、關記錄，重建輪「未停用才開記錄」與停用用同一把鎖，所以停用後不會再被重建打開記錄；停用的執行緒只關旗標、不碰 S 與精簡陣列，由停用後第一次進入口的主執行緒清一次（入口處沒有迴圈在跑）。停用後照樣每 5 分鐘心跳。

手術（11 個新命中點，都是既有形態，沒有 early-return）：
- `FluidContainerUpdateSystem.updateSimulation ()V`（W95 既有 ClassPatch）：offset 19 的 `getEntities` 改道目標由 `MdcAnimalProbes.fluidEntities` 換成 `MdcFluidDrySkip.entities(EntityBucket)`，後者在 try 外先呼叫 `MdcAnimalProbes.fluidEntities`（W95 探針照舊每輪跑、例外原樣上拋）；三個 `RETURN` 前加 `TailCall afterLoop`（量迴圈耗時；上一輪沒走到 afterLoop 時計 `aborted`）。`expectedHits` 1 → 4。
- `FluidContainer`（新 ClassPatch）7 個方法頭 `HeadCall touch`，各 1。
- `GameEntity.addComponent (Lzombie/entity/Component;)Z`（W35／W69 既有 ClassPatch）頭部 `HeadCall onAddComponent`（aload_0／aload_1），1。

主類別的 static init 不做反射：`cacheInvalidated`／`fluids` 的反射放在巢狀 `$Fields`（取不到時 `reflect=n/a`、入口停用），listener 是 `$Listener`，交給迴圈的陣列是 `$View`；`touch` 的快速路徑（`recording` 為 false）不碰 `$Fields`。

**實作與設計稿的差異**：
- 停用不清 S 與精簡陣列，由停用後第一次進入口時清（原版迴圈正在跑時清了會少跑後面的容器；背景執行緒停用時也不能碰主執行緒的結構）。
- 過半那一輪不清 `offThread`，下一輪照背景事件處理；過半後退避 64 個乾燥輪再重建（設計稿是下一輪就重建，常駐過半時每兩輪全掃一次）。退避原本跟著 `auditEvery`，`auditEvery=1` 時又退化成每兩輪全掃重建，所以改成固定長度。
- 交給迴圈的順序是 bucket 序（設計稿是 S 的迭代序）；迴圈中新進 S 的「切後綴」是設計稿沒有的；`loopAdds`、`cuts`、`relocs` 是新欄位。
- `DISABLED` 帶例外的 `toString` 與第一個 stack frame。

**已知不等價**：
1. 短路徑輪交給迴圈的是原陣列依 bucket 序的子序列，迴圈中新進 S 且原版當幀會輪到的，從那一刻起整段改跑原陣列，所以處理的先後、回呼連鎖改到的容器在當幀或下一幀重算，都與原版相同（含兩個都已在 S 的成員彼此透過回呼影響）。剩下的差異：(a) 原版迴圈進行中 bucket 陣列本身被增刪（原版迴圈讀到的是即時陣列，精簡陣列是這輪開始時組的；原版已知路徑在 system update 期間的成員變動會延到 system 跑完，推測只有 Lua mod 直接改 bucket 才會）；(b) 原版迴圈拋例外中斷時，沒走到 afterLoop，到下一輪入口之前 `touch` 都會被當成「迴圈中」：這段時間（`aborted` 增加的那一輪）`loopAdds`、`cuts` 不可信，S 與下一輪的選擇不受影響（下一輪入口先清迴圈狀態）。
2. 背景執行緒改 engine 內的容器（原版本身就是資料競爭）：當輪或下一輪退回原陣列、settle 後重建；極窄時間窗內可能漏到下次稽核。
3. 病態容器（`fluids` 空但 `amountCache` 非 0）原版每幀在 `getPrimaryFluid` 拋例外，本刀會跳過不拋。推測正式服沒有這種容器，沒查；observe 期間原版迴圈照跑，有的話 console 會看到。
4. 稽核輪與重建輪多一次全掃（看 `scanUsAvg`）。
5. 瞬時漏掛（漏記的容器在下次稽核前被別的讀者清乾淨）稽核抓不到，後果是該容器重算延後到那個讀者；持續性漏掛 `auditEvery` 個一般乾燥輪內必抓（常駐過半、一直退避時不稽核）。
6. on 的短路徑迴圈進行中，背景執行緒剛好在 helper 內拋例外而停用：停用後不再記錄，當幀之後被回呼改到、原版當幀還會輪到的冷容器不會切後綴，要到下一幀（已回原陣列）才處理，差一幀。要背景例外與回呼連鎖同時發生才會觸發。

console（首次生效一行、每 5 分鐘一行 beat、第一筆 MISMATCH、停用一行）：

```text
[MinidoracatJavaPatch][FluidDrySkip] active mode=<模式> auditEvery=<n> bucket=<n>
[MinidoracatJavaPatch][FluidDrySkip] beat mode=<模式> rounds=<n> dry=<乾燥幀> rain=<降水幀> short=<走短路徑的乾燥幀> bucketAvg=<n> activeAvg=<交給迴圈的平均件數> activeMax=<n> skippedAvg=<n> loopUsAvg=<短路徑輪 µs>/<其他乾燥輪 µs>/<雨輪 µs> selectUsAvg=<µs> scanUsAvg=<µs> rebuilds=<n> bigRounds=<n> audits=<n> mismatches=<n> touches=<n> compAdds=<n> bucketAdds=<n> loopAdds=<n> cuts=<n> relocs=<n> offThread=<n> aborted=<n> disabled=<no|原因> reflect=<ok|n/a> anomalies=<n> sDirty=<n> sPetrol=<n> sTop=<類別:件數,…|->
[MinidoracatJavaPatch][FluidDrySkip] BIG active=<n> bucket=<n> cause=<half|reloc> dirty=<n> petrol=<n> top=<類別:件數,…>
[MinidoracatJavaPatch][FluidDrySkip] MISMATCH mode=<模式> misses=<n> round=<n> bucket=<n>
[MinidoracatJavaPatch][FluidDrySkip] DISABLED reason=<audit|reflect>
[MinidoracatJavaPatch][FluidDrySkip] DISABLED reason=<listener|exception|touch|addComponent> <例外 toString> at <第一個 stack frame>
```

beat 欄位：`short` 是走短路徑的乾燥輪（observe 是「on 會走」的輪數），`activeAvg`／`activeMax`／`skippedAvg` 只算這些輪，`activeAvg` 是選出的件數，不含切後綴後多跑的件數；`loopUsAvg` 三段依序是短路徑輪、其他乾燥輪（settle、退避、過半、背景事件）、雨輪的原版迴圈平均耗時；`selectUsAvg` 是 prune＋驗位置＋排序組陣列的平均耗時，算的是短路徑輪與 `bigRounds`（過半那輪也付了選擇成本）；`scanUsAvg` 是重建與稽核全掃的平均耗時；`loopAdds` 是短路徑輪迴圈中新進 S 的次數（observe 也計）；`cuts` 是切後綴的次數（只有 on；切一次計一次，一輪最多一次，之後新進的只計 `loopAdds`）；`relocs` 是在原陣列重找位置的件數（新進 S 的、位置因 bucket 增刪而失效的）；`bigRounds` 含單輪重找超過 64 件的輪；`disabled` 是停用原因（`audit`、`reflect`、`<位置>_<例外類別>`）；`sDirty`／`sPetrol`／`sTop` 是心跳當下 S 的組成：只因快取髒（不含汽油）的件數、含汽油的件數、entity 類別件數前 3 名（S 空時 `-`；退避中 S 是空的）。`mismatches`、`aborted`、`anomalies` 從開機累計，其他欄位是這 5 分鐘的窗。

BIG 行：每次啟動前 3 次過半或重找過多（`cause=half`／`reloc`）各印一行，在清 S 之前記下 S 的組成，欄位同心跳的 `sDirty`／`sPetrol`／`sTop`；`active` 是選出的件數（`reloc` 時是當下 S 的件數）。只讀欄位，不呼叫會重算快取的方法。常駐過半時用它看常駐成員是誰（例如原版迴圈不會清的髒容器、車輛油箱），判斷這刀有沒有收益。

組成取樣是診斷，不是選擇的一部分：它自己讀取失敗（例如另一個執行緒正在改那個容器的流體清單）時，這一筆的三個欄位印 `?`、`anomalies` 加 1，不停用；同樣的讀取失敗落在全掃或選擇才會停用。

**開關**：`-Dmdc.fluidDrySkip=0|off`、`2|observe`（預設，未知值也當 observe）、`1|on`；`-Dmdc.fluidDrySkip.auditEvery=<N>`（預設 64）；需重啟，只在伺服器主執行緒生效。off 不掛 listener、不記錄，入口直接回原陣列、afterLoop 不做事。observe 照樣維護 S、組陣列與稽核，但一律回原陣列。

**observe 的成本**：observe 照跑原版全量迴圈，另外多付每個一般乾燥輪的 `selectUsAvg`、重建與稽核的全掃（`scanUsAvg ×（rebuilds＋audits）`）、以及 `touch`／listener 的記錄。這些都在 beat 裡直接讀得到；正式服的實際數字沒量。

**判讀**：
- 乾燥幀省下的時間約為 `short/dry ×（observe 的 loopUsAvg 第一段 − on 的 loopUsAvg 第一段）`，再扣掉攤到每個乾燥輪的選擇成本 `selectUsAvg ×（short＋bigRounds）/ dry` 與分攤的全掃 `scanUsAvg ×（rebuilds＋audits）/ dry`。雨雪幀不省（`rain` 是比例）。
- `activeAvg /（activeAvg＋skippedAvg）` 是短路徑輪選出來交給迴圈的比例（不含切後綴後多跑的件數）；`bigRounds` 多表示常駐過半或 bucket 大量換位置，這時幾乎都在退避、省不到。
- 切 on 的建議門檻：`mismatches=0`、`anomalies=0`、`reflect=ok`、`bigRounds≈0`、`rebuilds` 遠小於 `dry`、`activeAvg` 遠低於 `bucketAvg`、`offThread` 來源查清楚。
- observe 的 `loopAdds` 只表示短路徑輪迴圈中有容器被回呼改到，不一定會切（排在目前這件之前的不切），不影響等價；不為 0 時先查是哪個 mod 的回呼在改別的容器。
- on 的 `cuts`／`short` 只是切換頻率（切了以後跑的後段可能很長，也可能是空的），實際收益看 `loopUsAvg` 第一段與 `selectUsAvg`，不從這個比例單獨下結論。
- observe 的 `mismatches=0` 只是每 `auditEvery` 個一般乾燥輪抽一次全掃的結果，瞬時漏掛抓不到；切 on 主要看實機 E2E 跑 on＋`auditEvery=1`（每輪稽核）、SmokeCheck 的普查（mutator、寫入點、`fluids` 外流）與 observe 的 `loopAdds`。

**守門與驗證**：
- SmokeCheck 原版前提普查（各配負對照）：
  - `cacheInvalidated` 全 jar 8 處寫入都在 `FluidContainer`，寫 true 的恰是上面 6 個方法、寫 false 的只有 `reset`／`recalculateCaches(ZZ)`（負對照：把 `reset` 改成寫 true）。
  - `FluidContainer` 對 `ArrayList`／`List`／`Collection`／`Collections`／`ListIterator` 加元素或整批改寫（`add`／`addAll`／`addFirst`／`addLast`／`set`／`replaceAll`／`fill`／`copy`）只有 `addFluid(FluidInstance,F)` 1 處、`load` 2 處，另一處是 `DoTooltip` 把 `fluids` 抄進暫存清單；nest member `FluidContainer$1` 一處都沒有（它沒掛 `touch`）。負對照：`reset` 多一個 `List.addLast`；`Collections.fill`／`addAll` 寫進 `fluids`；`$1` 多一個對 `fluids` 的 `ArrayList.add`。
  - `fluids` 不外流：用資料流（追到定點）追 `FluidContainer`（含 `$1`）每個 `getfield fluids` 的值，連同它的視圖（接收者是 `fluids` 的 `iterator`／`listIterator`／`subList`／`stream` 等回傳值）、存進區域變數再讀出的、`dup`／`checkcast` 後的；交給方法時「owner.方法描述#位置」要在白名單裡（`ArrayList` 的 `size`／`get`／`getFirst`／`isEmpty`／`iterator`／`add`／`remove(Object)`／`clear` 的接收者、`addAll`／`ArrayList(Collection)` 的參數、`Iterator` 的 `hasNext`／`next`），另允許 null 與型別比較、`pop`，其他（return、存欄位或陣列、throw、`invokedynamic`、白名單外的方法）都算外流；另檢查原版實際用到的恰是白名單。負對照：插 `dup`＋`putstatic`；加 6 個方法分別回傳 `subList`／`listIterator`／`iterator`、`iterator` 存區域變數後 `remove`、`Collections.fill`／`Collections.addAll` 寫進 `fluids`，6 個都要抓到。
  - `PUTFIELD FluidInstance.fluid` 全 jar 只在 `FluidInstance` 的 `Alloc`／`copy`／`load`／`reset`，已在容器裡的 instance 不會不經 `touch` 換成汽油（負對照：`FluidContainer.reset` 多一個寫入）。
  - `FluidContainer` 沒有子類別、nest 只有 `$1`；`Component.setOwner` 非 null 的呼叫全 jar 只在 `GameEntity.addComponent`（負對照：`ComponentContainer` 的 `setOwner(null)` 改成 `setOwner(this)`）。
- 原版本體 SHA 鎖（`FLUID_DRY_SKIP_LOCKED`，各配負對照）：`GameEntity.addComponent`／`isValidEngineEntity`／`hasComponents`／`getBucketBits`／`getFluidContainer`、`Component.getGameEntity`／`isValid`、`EntityBucket.addListener`／`updateMembership`／`getEntities`、`FluidContainerUpdateSystem.isValidEntity`、`FluidContainer.getAmount`／`recalculateCaches()`／`isMultiTileMoveable`、`ImmutableArray.get`／`size`／`indexOf(Object,Z)`、`Array.indexOf(Object,Z)`／`get`／`add`／`truncate`／`clear`／`resize`（W95 的 `ANIMAL_PROBES_LOCKED` 已鎖 `updateSimulation`／`updateEntity` 與 FluidContainer 的讀取方法）。
- 手術後：`updateSimulation` 只差改道與三個 `afterLoop`、其餘方法不變；`FluidContainer` 七個方法頭恰 aload_0→touch、其他方法不變；`addComponent` 頭恰 aload_0／aload_1→onAddComponent。
- helper 契約：`entities` 呼叫 `fluidEntities` 恰 1 次且不在 try 內、整個 helper 不直接呼叫 `getEntities` 也不呼叫會重算快取的 `isEmpty`／`getPrimaryFluid`／`getAmount`；主類別、`$Listener`、`$View` 的 `DebugLog.log` 都在 try 內、handler 恰為 `RuntimeException`＋`LinkageError`（負對照：`touch` 的 catch 放寬成 `Throwable`）。
- `MdcFluidDrySkipTest`（`build.ps1` [9zzr/10]，七個 JVM）：
  - vanilla（classpath 不含 `dist\java`）自驗 fixture 與原版前提：真 `FluidContainer`（private 建構子）、真 `Fluid.Water`／`Petrol`、真 `FamilyBucket`；乾燥幀髒容器重算一次、汽油蒸發並 `sync`、乾淨水與空容器欄位不變、`rainCatcher=0` 的髒容器不重算、雨幀加水。
  - observe 與 on：同 JVM 雙胞胎，A 是 child-first loader 從 jar 載入的原版 `FluidContainerUpdateSystem`、B 是手術後版本，逐幀比每個容器的回呼與 sync 次數、快取、每個 `FluidInstance` 的種類、量與比例（float 逐位），以下各組全部相同：
    - 高常駐隨機：300 個容器（含 `isMeta()` 為真的成員、真 `InventoryItem` 成員）× 4000 幀（每 500 幀最後 70 幀下雨，共 560 幀），鏡像操作 7998 次（加減液體、`Empty`、`Transfer`、容量、`rainCatcher`、`canPlayerEmpty`、存 j 讀進 i 的真 `save`→`load`、移出與加入 bucket、合併事件下經真 `addComponent` 換容器、`addedToEngine` 與室外切換、裝備／卸下 `InventoryItem`、不在 bucket 的容器加料）；on 的乾燥幀 2439／3440 走短路徑、平均交給迴圈 72 件對 bucket 平均 198 件、`bigRounds=16`、`relocs=667`；`load` 把 Petrol 讀進原本不在 S 的容器 21 次。
    - 低常駐隨機：同規模，流體 16 種裡 1 種 Petrol、`rainCatcher=0` 佔 10%、不切 `canPlayerEmpty`／`addedToEngine`；乾燥幀 3433／3440 走短路徑、平均 17 件對 bucket 225 件、`bigRounds=0`。
    - 同幀連鎖：100 個容器 × 1500 幀，4 個汽油容器的 `sync` 回呼把汽油倒進排在它前面（3003 次）或後面（2997 次）的容器，`loopAdds=6000`（observe 也計）；on 的 `cuts=1312`、observe 的 `cuts=0`，兩模式的 `relocs` 都是 5178。
    - 定點連鎖（同樣逐幀比雙胞胎）：(1) A、C 的回呼都改 B（共用目標，B 排在中間），B 的 `sync` 次數原版與手術後都是 30；(2) 40 個容器，前 16 個是 8 對，每對兩件都在 S，X 同步時往 Y 加水（X 在 Y 前、後各四對）；(3) 30 個冷容器全排在源頭之後、(4) 全排在源頭之前（查位置超過 16 次直接切）：各切 20 次、一幀最多切 1 次；(5) 200 個容器、汽油源排最後，一幀內把汽油倒進前面 65 個冷容器：下一輪 on 與 observe 都要重找 65 件、照過半處理（兩模式都是 `short=1`、`bigRounds=1`；on 查 16 次後切 1 次）。
    - 真 `Engine`：兩個 `new Engine()`、`addSystem`、`addEntity`，跑真 `Engine.updateSimulation` 1200 幀；觸發者的 `onFluidContainerUpdate` 回呼輪流替換別的成員的容器（排在前 285 次、後 315 次，替換容器的一半含汽油）與 `engine.addEntity` 新 entity（600 個，原版延遲到 system 跑完才加入 bucket），`compAdds`、`bucketAdds` 都有走到；on 的 `cuts=303`，兩模式的 `relocs` 都是 3516。
    - 手動變異驗證過（不在建置裡）：拿掉排序（交給迴圈改回 S 的迭代序），連鎖、定點 (2)、Engine 三組變紅（狀態不同）；切後綴改回「只把新成員接到尾端」，定點 (1) 狀態不同（B 的 `sync` 原版 1 次、手術後 0 次），另有連鎖與定點 (3)(4) 的 `cuts` 斷言變紅（連鎖大雙胞胎與 Engine 那組狀態仍相同，靠定點組抓）；迴圈中查到的位置寫回 S，on 的定點 (5) 變紅（`short=3 bigRounds=0`）；目前這件找不到時照樣繼續跟，onpoint P17b 變紅。
    - observe 另驗繞過掛點弄髒時 `mismatches=1`、不停用、照回原陣列。
  - onaudit1（on、`auditEvery=1`，實機 E2E 的驗收組態）：高常駐與低常駐隨機雙胞胎逐幀相同、`mismatches=0`（每個一般乾燥輪都稽核：高常駐 `audits=2434`、低常駐 3425）；高常駐 `rebuilds=21`、`bigRounds=16`，都不超過乾燥輪 3440/32（退避跟著 `auditEvery` 時是 401／395，手動變異驗證過會紅）；BIG 行格式相符、`bigRounds=16` 只印 3 行；沒有 MISMATCH／DISABLED。
  - onpoint（on、`auditEvery=4`）：S 的進出（addFluid 掛點、重算後 prune、含 Petrol 留著、listener 新成員（先經 `addComponent` 登記、位置未知的，listener 補上末格提示，下一輪 `relocs` 不增加）、合併事件換容器、移出 bucket）、過半退避 64 輪不掃描後才重建、持續過半（60% 髒且 `rainCatcher=0`）200 輪每輪都回原陣列且全掃不超過 5 次（實際 4 次），BIG 行在清 S 之前記下組成（只因髒 6 件、汽油 0 件、`Obj:6`）且只印 3 行、雨幀與雨轉乾 settle、背景執行緒改成員（在選擇之前，以及用屏障讓寫入落在選擇之後）、上一輪沒走到 afterLoop 計 `aborted`、反射弄髒與反射塞 Petrol 被稽核抓到並停用（MISMATCH 與 DISABLED 兩行寫出時已停用）、停用後一律回原陣列且照樣心跳、停用後精簡陣列撐過 afterLoop、由下一次入口清且只清一次、重複停用不蓋原因；位置因 bucket 增刪失效後仍依原陣列順序（`relocs=5`）；單輪新進 70 件位置未知超過 64 時退避、重建後照常；迴圈真的拋例外後，下一輪之前的修改記成 `loopAdds`、下一輪計 `aborted` 且照常選擇；拋錯的那件接著被移出 bucket、再改 20 件時，第一件就停止跟（只加 `loopAdds`、`cuts` 不變），下一輪依原陣列順序交這 20 件；迴圈還沒讀第一件就有新進 S 的，精簡陣列整段換成原陣列；目前這件記的位置失效但重找得到時，保留已讀的、從重找到的位置之後接上；背景先停用、稽核後到時只記 MISMATCH、不印 `DISABLED reason=audit`、原因不被蓋；背景停用與主執行緒稽核同時開跑 300 次，每次恰一行 `DISABLED`、心跳的原因與印出的相同；背景停用與主執行緒重建同時開跑 300 次，每次停用後都不在記錄、之後改容器不進 S。
  - off：不掛 listener、S 空、不記錄。
  - logthrow：日誌鏈拋 `RuntimeException` 時入口照常回傳、記 `anomalies`、停用路徑照樣停用、下一次心跳讀得到停用原因；MISMATCH 那一行拋 `OutOfMemoryError` 時照常外拋，外拋時已停用；首次生效那一行拋 `OutOfMemoryError` 也照常外拋。
- 測試 JVM 沒有遊戲資料夾時 `SandboxOptions` 初始化會失敗：測試把 `ZomboidFileSystem` 的 base 與 workdir 指到一個空暫存目錄，`SandboxOptions` 用預設值初始化（Lua 設定檔讀不到會印一段 stack trace，不影響結果）。
- 實機 E2E（專用伺服器＋一個客戶端，24 條檢查）：戶外擺集雨桶、飼料槽與 5 個鍋子（其中 2 個裝汽油），天氣鎖成乾 60 秒 → 雨 60 秒 → 乾 60 秒，再做撿起放下、互倒、清空，以及傳送離開等 chunk 卸載後再回來。
  - off 3 輪、observe 1 輪、on（預設稽核）1 輪、on＋`auditEvery=1` 2 輪，情境都通過；汽油蒸發與接雨的速率，observe／on 對 off 平均的偏差都在 1% 內（off 各輪之間也在 1% 內）；`mismatches=0`、沒有 MISMATCH／DISABLED、`loopAdds=0`、`offThread=0`。
  - on＋`auditEvery=1` 的兩輪：乾燥輪 2287／2293 之中 2221／2227 輪走短路徑，`rebuilds=3`、`bigRounds=1`。唯一一次過半在開服最初幾幀：bucket 只有 1～2 件，剛載入都是髒的。
  - 退避還跟著 `auditEvery` 的前一版，在同一個組態量到 2275 個乾燥輪 `short=650`、`rebuilds=813`、`bigRounds=812`（容器狀態仍與 off 一致），退避因此改成固定 64 輪。之後用「退避 1 輪＋BIG 行」的診斷版重跑一輪只過半 2 次，沒有重現那麼長的循環；各輪開服載入的容器不同，那一輪為什麼持續過半沒有查清。observe 與 on（預設稽核）那兩輪是前一版跑的，兩版只差退避長度與 BIG／組成輸出。
  - 這個世界的 bucket 只有 11～35 件、每輪選擇成本約 10 µs，量不出省了多少；收益要看正式服 observe 的心跳。

**部署**：manifest 新增 4 個 helper class（`zombie/entity/MdcFluidDrySkip.class`、`MdcFluidDrySkip$Fields.class`、`MdcFluidDrySkip$Listener.class`、`MdcFluidDrySkip$View.class`）與 1 個 patched class（`zombie/entity/components/fluids/FluidContainer.class`），`FluidContainerUpdateSystem.class`、`GameEntity.class` 換新。只進伺服器包。

**退場**：`-Dmdc.fluidDrySkip=off` 即回原版。撤刀步驟：刪 `FluidContainer` ClassPatch 與 `addComponent` 的 `HeadCall onAddComponent`；`updateSimulation` 的改道目標改回 `MdcAnimalProbes.fluidEntities`、刪三個 `TailCall afterLoop`、`expectedHits` 4 → 1；`build.ps1` helper 清單刪 `MdcFluidDrySkip` 的 4 個 class、刪 [9zzr/10] 步驟；SmokeCheck 刪 W111 段落與 `FLUID_DRY_SKIP_LOCKED`，W95 的手術後檢查改回只比改道。SmokeCheck 普查或 SHA 鎖變紅時先重新核對有沒有新的 mutator，不改斷言讓它變綠。

---

<a id="2dt"></a>
## 2dt. 物品數值同步驗證（W112，server，預設 on）

強化伺服器端 `ItemStats`、`SyncItemFields`、`SyncItemActivated` 三個封包的驗證：客戶端送來、會讓物品變好的數值，伺服器不採用。缺口細節不在公開文件描述。

**檢查**：在原版套用之前，把封包欄位改成伺服器保留的值；原版的套用與轉發照跑，轉發給其他客戶端的就是伺服器保留的值。
- 送出者身上的物品（背包與背包裡的袋子）：耐久、頭部耐久、電量、液體量只收比伺服器低的值；電量或液體量是負數或非數值時留伺服器的。液體的容量與成分留伺服器的，量變少時照客戶端的量調整。`ItemStats` 的電量照送出端的編碼還原成格數再比較，所以 on 時伺服器跟得上客戶端的電量，不會像原版那樣每次同步少一格。
- 其他容器裡的物品（世界物件、車、地上、屍體）：上面這些數值一律留伺服器的。
- 修理次數只有伺服器的修理會改，一律留伺服器的。
- `ItemStats` 的食物欄位不套用、也不轉發；伺服器只另外處理名稱：這一包帶自訂名稱旗標（原版改名選單一定帶）就照收（食物改名靠這一包寫回不帶新鮮度字樣的名稱），沒帶旗標就留伺服器的名稱與旗標，因為那多半只是送出者語言的翻譯，原版存下來以後，標過最愛或「不可用於配方」的食物，其他玩家看到的、重開後的名稱都是那個語言。溫度、潮濕留伺服器的；液體段不套用、也不轉發（不拿封包裡的容器當套用來源），伺服器那份只照第一條調量。
- `SyncItemFields` 帶的電量原版不套用、只轉發；轉發的值改成伺服器的。
- `SyncItemActivated` 帶的電量比伺服器高或小於 0 時，留伺服器的。
- 切開關時，送出者看到的電量會被拉到伺服器的值。伺服器自己也在扣電，兩邊最多差一個扣電週期，不累積。
- 收藏、開關狀態、掛載位置、食物以外的名稱等其他欄位照原版；有 `EditItem` 權限的連線照原版，只有 `ItemStats` 的食物欄位與名稱一樣適用：標最愛之類的操作送來的只是客戶端手上的舊值與譯名，和權限無關。管理員從選單改名一樣帶旗標；物品編輯器存檔走另一個封包（`InventoryUpdateItem`，換掉伺服器那一整件），改得動；原版內建能開編輯器的兩種角色（admin、moderator）都有存檔要的 `InspectPlayerInventory` 權限。
- 反方向：伺服器自己送 `ItemStats` 時（吃掉一部分、烹煮、料理、更新新鮮度），食物的口渴、壓力、不開心、無聊送底值。原版送的是算過新鮮度與烹煮的值，客戶端存成底值再算一次，畫面上的懲罰就多算一份；吃下去的效果由伺服器計算，不受影響。
- 和伺服器只差 1 的值照樣不採用，只計數、不記行：多半是伺服器剛扣過、客戶端的舊值還在路上。電量差 2 以內也只計數（原版換算與伺服器自己扣電的落差）。溫度、潮濕與 `SyncItemFields` 轉發的電量不同時只計數。

**手術**（8 個新命中點：3 個頭部插入，加上 `parse` 裡 1 處 `FluidContainer.load`、`setData` 裡 4 處 `Food` getter 的同形改道；其餘原版指令不改）：
- `ItemStatsPacket.processServer` 頭部 `MdcItemStatsGuard.statsBegin(packet, connection)`（HeadCall slots 0、2；新 ClassPatch）。
- `ItemStatsPacket.setData` 的 `Food.getThirstChange`、`getStressChange`、`getUnhappyChange`、`getBoredomChange` 各 1 處，同形改道到 `MdcItemStatsGuard` 的同名方法（on 回 `…Unmodified()`）。`setData` 在伺服器上只有伺服器自己要送時才呼叫，轉發客戶端的封包不經過它。
- `SyncItemActivatedPacket.processServer` 頭部 `activatedBegin`（同上；新 ClassPatch）。
- `SyncItemFieldsPacket.processServer` 頭部改呼叫 `fieldsBegin`（沿用 W102 的 ClassPatch 與命中點）：第一個呼叫就是 W102 的 `MdcItemModDataGuard.begin`，第二個是 W114 的 `MdcReadPagesGuard.begin`（[2dv](#2dv)），第三個是 W115 的 `MdcClothingStateGuard.fields`（[2dw](#2dw)），之後才在自己的開關之後處理數值。
- `SyncItemFieldsPacket.parse` 頭部 `parseBegin`（記下這一包與連線；同一個方法裡的 `getItemWithID` 改道屬於 W127，[2ek](#2ek)），唯一的 `FluidContainer.load` 同形改道 `fluidLoad`：先把客戶端的液體容器讀進暫存容器（讀掉同樣的位元組，格式錯照原版外拋），on 時伺服器那份只在送出者身上、量變少時調整量。observe、off 與 `EditItem` 連線照原版整份載入；沒經過 `parseBegin` 時當成別人的容器。

helper 出例外時（on）把這一包的耐久、電量、溫度與潮濕改成伺服器的值，原版的液體與食物段不套用（已經採用的隨身液體減量照樣保留），記 `anomaly`；`LinkageError` 以外的 `Error` 照常外拋。

console（`kept`／`logged`、`anomaly` 合計每 10 秒最多 20 行；observe 的動詞是 `logged`）：

```text
[MinidoracatJavaPatch][ItemStatsGuard] 首次生效 mode=on reflect=ok.
[MinidoracatJavaPatch][ItemStatsGuard] kept via=<stats|fields|fluid|activated> where=<own|world> item=<物品類型>#<id> <欄位>=<客戶端>><伺服器> … connectionPlayers=<…> refused=<n> quiet=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][ItemStatsGuard] anomaly via=<…> reason=<例外類別> suppressed=<n> anomalies=<n>.
```

`kept` 行不一定是惡意：客戶端的值比伺服器舊時（伺服器剛改過、客戶端還沒收到）也會記。

**kill switch**：`-Dmdc.itemStatsGuard=0|off` 照原版，`observe` 只記不改，需重啟；食物名稱與送出的底值也跟這個開關，兩者在 `observe` 都照原版、不記行。W102、W114 各有自己的開關（`-Dmdc.itemModDataGuard`、`-Dmdc.readPagesGuard`），三刀互不影響。

**守門與驗證**：
- SmokeCheck：上游指紋——`ItemStats.processServer` 恰呼叫 `applyItemStats` 1 次、在轉發之前；`SyncItemFields.parse` 恰 1 處 `FluidContainer.load`；`SyncItemActivated.processServer` 恰讀 `uses` 1 次、交給 `setCurrentUses`。28 個原版方法本體 SHA 鎖：`applyItemStats`，`ItemStatsPacket` 的 `processServer`、`parse`、`write`、`setData`，`SyncItemFields` 的 `processServer`、`parse`，`SyncItemActivated.processServer`，`FluidContainer` 的 `load`、`adjustAmount`、`copyFluidsFrom`、`setCapacity`，`DrainableComboItem` 的 `getMaxUses`、`getUseDelta`、`setCurrentUses`、`getCurrentUsesFloat`，`InventoryItem` 的 `setCurrentUses`、`getDisplayName`、`isCustomName`，食物口渴、壓力、不開心、無聊的四個 `…Unmodified()` 與四個 setter，`ContainerID.findObject`。`setData` 手術後四個 getter 各恰 1 處、其餘逐字相同。手術後四個掛點的形狀，其餘指令、frames 與其餘方法不變。helper 的 catch 只有 `RuntimeException`／`LinkageError`／`ReflectiveOperationException`，每個 `DebugLog.log` 都在含前兩者的 try 內，`fieldsBegin` 的第一個呼叫是 W102 的 `begin`、不在 try 內（配三個負對照：catch 放寬成 `Throwable`、`announce` 的 catch 收窄成只有 `RuntimeException`、拿掉 `announce` 的 try）。
- `ItemStatsGuardTest`（`build.ps1` [9zzs/10]，on、observe、off、W102 關掉、jar 原版、logthrow 六個 JVM，自驗 argv）：走真 `processServer` 與它呼叫的真套用程式，物品用真的 `DrainableComboItem`、`Food` 與 `FluidContainer`。
  - on：送出者身上（含背包裡的袋子）的耐久、電量、液體量變好的不採用，變差的各模式都採用（負耐久轉發成 0）；電量照送出端的編碼還原（原版換算少一格作對照），非數值與不到半格的負數不當成用完，真的 0 照收；修理次數變高也不採用；食物改名照收、伺服器存的是乾淨名稱；差 1 照擋、只計數；別人的容器變差也不採用；`EditItem` 的耐久與液體照原版。
  - 液體換成別種、封包裡的容器標成鎖定（別人的容器與自己身上各一）、伺服器容器不能加液（on 量不變）、伺服器物品沒有液體元件（on 不套用液體段、不外拋）；溫度與潮濕留伺服器的；helper 中途出例外時退回伺服器的值；同一包帶 W102 保留鍵時兩刀都生效；`SyncItemFields` 轉發的電量是伺服器的；`parse` 改道讀完的位置與原版 `load` 相同，沒經過 `parseBegin` 時當成別人的容器。
  - `ItemStats` 回寫的電量經原版換算後恰好是要留的值（maxUses 1、2、3、7、10、20、100、142、166、1000、10000、99999、100000 的每一格；2^23、2^24 以上 float 表示不了每一格，只要求不多給）；`SyncItemActivated` 的電量變高或負數 on 不採用。
  - 食物名稱：身上、背包裡的袋子、世界物件的容器三種，送來外語名、沒帶旗標時 on 留伺服器的名稱與旗標，observe、off 與 jar 原版變成外語名；`EditItem` 連線的名稱與熱量一樣留伺服器的，帶旗標的改名照收。不新鮮食物連送兩次，on 的不開心、無聊不變，`EditItem` 連線也一樣。真的 `setData` 在 on 送底值，其他模式送算過懲罰的值。
  - observe 結果同原版、記 `logged`；off 與 jar 原版照原版（負對照）。logthrow：日誌拋例外時保護照做、原版照常跑完，`OutOfMemoryError` 照常外拋。
- 實機 E2E（2026-12-03，9950X3D，42.22.2 專用伺服器以 agent jar `05c5daed` 開服，一般權限的客戶端；情境不公開；帶 agent 的各輪都是 `[mdc-agent] ARMED: 92 patched classes`、零連結錯誤）：on（`w112-on2-1203g`，兩個客戶端）`RESULT PASS`（17 項）——客戶端改好的物品數值伺服器都留原值，console 有首次生效行與 6 行 `kept`；正常遊玩照常：手持手電筒扣電時伺服器跟著扣、兩邊差不超過 1，切開關時送出者被拉回 1 格（原版 0 格），槍械耗損、澆水扣水、食物改名、設為最愛照常同步，伺服器存的食物名稱不帶新鮮度字樣；另一個客戶端看到的物品沒有變好。原版對照（`w112-van2-1203g`，伺服器不帶 agent）`RESULT PASS`（17 項）。observe（`w112-obs-1203f`）與有 `EditItem` 的帳號（`w112-adm-1203f`）`RESULT PASS`（16 項），結果與原版相同；observe 記 `logged` 行、零 `kept`，`EditItem` 零 `kept`。off 用前一版 jar（`w112-off-1203d`）`RESULT PASS`。
- 食物名稱與送出的底值的實機 E2E（2026-12-24 至 25，9950X3D，42.23.0 專用伺服器，agent jar `eb4b9753`，當時 `EditItem` 只套名稱、食物數值還照原版；兩個客戶端都沒裝遊戲 MOD：A 用法文、B 用英文，伺服器是英文；四種模式各一輪，每輪兩場，中間重開伺服器）：on（`jp608-on-c`）、原版（`jp608-vanilla-c`，不帶 agent）、off（`jp608-off-c`）、A 有 `EditItem`（`jp608-admin-c`）每一場兩端都 `RESULT PASS`，各 179、177、177、177 項；帶 agent 的都是 `ARMED: 100 patched classes`、零連結錯誤。
  - 原版與 off：A 標最愛後伺服器的 `Potato` 變成 `Pomme de terre`，番茄、野採莓果、蛋糕切片、西瓜切片同樣變成法文；標「不可用於配方」的高麗菜（身上）與香蕉（地上）也是。七樣重開後仍是法文，丟在地上的四樣 B 看到的也是法文。on 與 `EditItem` 七樣都留英文，重開後不變。
  - 不該被洗掉的名稱，四種模式全程不變（標最愛再取消、丟下、另一個玩家查看、重開；湯另外煮熟，沙拉與蘋果另外吃掉 1/4）：萵苣沙拉、火腿三明治、胡蘿蔔湯、野採紫羅蘭、帶體長的魚、帶等級的屠宰肉、玩家改名的蘋果。野採、魚與屠宰肉由伺服器端情境走原版的取名流程產生，沒有操作野採與釣魚的介面。
  - 不新鮮的貝果做兩回「標最愛、取消、丟下、撿起」：伺服器的不開心與無聊底值在原版、off 與當時的 `EditItem` 從 0 變 10 再變 20（畫面 10、20、30），on 兩回都是 0（畫面 10）。
  - 不新鮮的貝果吃掉 1/4、伺服器送出新值後：原版與 off 的客戶端顯示 20，伺服器算出來是 10；on 與 `EditItem` 兩邊都是 10。
- 食物數值也套用到 `EditItem` 之後重跑（2026-12-25，同一台、同一個情境，agent jar `817b4ced`）：on（`jp608-on-d`）與 A 有 `EditItem`（`jp608-admin-d`）各一輪、每輪兩場，兩端都 `RESULT PASS`，各 179、189 項；都是 `ARMED: 100 patched classes`、零連結錯誤。原版與 off 的程式沒有變，沒重跑。
  - 兩輪都一樣：不新鮮的貝果兩回後伺服器底值是 0（畫面 10），吃掉 1/4 後兩邊都是 10；七樣食物的名稱都留英文，重開後不變。
  - 有 `EditItem` 的帳號用原版物品編輯器把貝果改成不開心 37、熱量 777：伺服器收到的就是 37、777，再標一次最愛也不變；重開後不開心仍是 37。

**已知限制**：
- 判斷看的是送來的那一包：帶自訂旗標就照收，不分是玩家改的名、原版的屠宰肉與切片，還是翻譯 MOD 改過名又帶旗標的食物。
- 標最愛時原版另外送的 `SyncItemFields` 會照客戶端那份改寫自訂名稱旗標：蛋糕切片在伺服器帶旗標、客戶端那份沒有，標最愛後伺服器的旗標會被清掉。名稱不受影響。
- 修補之前已經被存成外語的名稱不會自動改回來，玩家重新改名才會變。
- `ItemStats` 不帶食物的年齡與保存期。部分米飯和義大利麵煮熟時，原版只在伺服器把年齡歸零、改成 1 天後不新鮮、2 天後腐壞；客戶端重新收到整件物品之前還用舊的保存期，新鮮度字樣（原版就會錯）、無聊、不開心都可能不準，例如放到不新鮮又回鍋加熱，畫面上兩者各少 10 點，腐壞時各少 20 點。拿起來就正確，吃下去的效果不受影響。
- `ItemStats` 的食物噁心值（煮熟後 ×1.3）也是算過的值，但原版沒有讀底值的方法、介面也不顯示，照原版。
- 管理用的 MOD 如果在客戶端改食物數值、再靠 `syncItemFields` 送出，伺服器不採用（有 `EditItem` 也一樣）；要走物品編輯器那個封包，或在伺服器端改。
- 自訂角色只給 `EditItem`、沒給 `InspectPlayerInventory` 時，物品編輯器按儲存只改到自己畫面上那份，原版就不會送給伺服器。原版之後標一次最愛會順帶把食物數值寫進伺服器，現在不會；要改得動，兩個權限都要給。

**部署**：manifest 新增 `zombie/network/packets/MdcItemStatsGuard.class` 與兩個 patched class（`zombie/network/packets/ItemStatsPacket.class`、`zombie/network/packets/SyncItemActivatedPacket.class`），`SyncItemFieldsPacket.class` 換新（92 個 patched class、285 個命中點、120 個 helper）。只進伺服器包。

**退場**：官方在伺服器端驗證這三個封包帶的物品數值，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。撤刀步驟（以下是 W127（[2ek](#2ek)）也撤掉的做法；W127 還在時，先把它用到的 `statsBegin`、`parseBegin`、`own`、`exempt` 搬進它自己的 helper，`ItemStatsPacket` 的 ClassPatch 與 `SyncItemFieldsPacket.parse` 的 HeadCall 留著、改指新位置，`setData` 的四處改道刪掉，`parse` 只刪 `fluidLoad` 改道並把 `expectedHits` 減 1，`parse` 的完整形狀檢查與 `ITEM_STATS_LOCKED` 裡 `ItemStatsPacket` 的 `processServer`／`parse`、`SyncItemFieldsPacket` 的 `processServer`／`parse`、`ContainerID.findObject` 五個鎖搬到 W127 的檢查，`ItemRangeGuardTest` 裡 W112 關掉的模式與 W112 液體量的斷言一起改）：刪 `ItemStatsPacket`、`SyncItemActivatedPacket` 兩個 ClassPatch；刪 `SyncItemFieldsPacket.parse` 的 HeadCall 與改道；`build.ps1` helper 清單刪 `MdcItemStatsGuard`、刪 [9zzs/10]；SmokeCheck 刪 W112 段與 `ITEM_STATS_LOCKED`。`processServer` 的頭部與 W114（[2dv](#2dv)）、W115（[2dw](#2dw)）共用：只有 W114 與 W115 都已撤除時，HeadCall 與 W102 檢查的頭部才能改回 `MdcItemModDataGuard.begin`；只要 W114 或 W115 還在，HeadCall 要改指向只依序呼叫仍留著的那些 `begin`／`fields` 的入口（Patcher 每個方法只能掛一個 HeadCall），W102 檢查的頭部改成驗這個入口，另外把 W114／W115 用到的 `MdcItemStatsGuard.own`、`exempt` 搬進留存的 helper，`ITEM_STATS_LOCKED` 裡的 `SyncItemFieldsPacket.processServer` 與 `ContainerID.findObject` 搬進對應的鎖，W114／W115 的 SmokeCheck 契約與行為測試跟著改。

---

<a id="2du"></a>
## 2du. 物件資料同步驗證（W113，server，預設 observe）

強化伺服器端三個 modData 同步封包的驗證（世界上的物件與角色、格子、容器所屬的物件）：modData 裡只該由伺服器寫的鍵（保留鍵），伺服器不採用客戶端送來的值。缺口細節不在公開文件描述。

**檢查**（enforce）：套用封包之前先記下伺服器那張表的內容，照原版套用，再比對保留鍵：封包改掉的改回伺服器原本的值，封包少帶的補回，封包多帶的拿掉。其他鍵照原版。保留鍵的值是表、內容沒變時，放回伺服器原本那個表物件（不計數、不記錄；巢狀超過 16 層的表不比內容，一律放回）。之後原版的轉發重新序列化伺服器那張表，其他客戶端收到的也是伺服器的值。封包資料不完整時（原版先清空表才讀），保留鍵照樣補回，例外照原版外拋。目標是別的連線的玩家時整包不套用，也不轉發給其他客戶端。observe 只記一行、照原版套用。

**保留鍵**：預設清單在 `MdcObjectModDataGuard.DEFAULT_KEYS`；`-Dmdc.objectModDataExtraKeys`（逗號分隔）只能追加。寫法有四種：全名、`前綴*`、`父鍵.全名`、`父鍵.前綴*`（父鍵的值是表時，表裡一層的鍵；`父鍵.*` 是那張表裡所有字串鍵）。寫錯的條目（頂層只有 `*`、點在頭尾、兩層以上）會略過，首次生效行的 `ignoredSpecs` 是略過的數量。只比字串鍵，只看表自己的鍵（metatable 帶來的不算）；同一份清單套用到所有目標，不分物件種類。清單外的鍵不受影響，一個例外：父鍵底下有保留鍵、封包卻沒帶這個父鍵或把它換成不是表的值時，整個舊父表放回，裡面清單外的鍵也跟著留下。

**不檢查的連線**：有管理選單權限（`UseDebugContextMenu`；原版預設是 observer、gm、moderator、admin）的連線照原版，原版的管理選單要靠這幾個封包改物件資料。

**已知限制**：
- 送出封包的客戶端不會收到校正：它本機那份在伺服器下次同步這個物件之前，維持自己改的樣子。
- 玩家可以改自己角色 modData 裡清單外的鍵（原版與許多 MOD 的客戶端都這樣存資料）。這刀只管這三個封包：角色資料另有同步路徑不在範圍內，清單與旗標保護不了角色 modData 裡的鍵。伺服器要信任的資料不要放在玩家的 modData。
- 物品的 modData 走另一個封包，由 [W102](#2dj) 處理；清單各自設定。

**手術**：三個 ClassPatch，各改 `parse(ByteBufferReader, IConnection)` 與 `processServer(PacketType, UdpConnection)`。`parse` 頭部 `MdcObjectModDataGuard.begin(packet, connection)`（HeadCall slots 0、2）記下送出者；方法內寫進伺服器那張表的呼叫同形改道到 helper。`processServer` 的轉發呼叫（格子封包另含 Lua 事件）同形改道：整包沒套用的封包直接返回，其他照原樣呼叫。`ObjectModDataPacket.parse` 在封包沒帶 modData、伺服器那張表也是空的時不寫表，helper 沒機會在 `parse` 判目標，改在 `relayNear` 補判：目標是別的連線的玩家時一樣記一行、enforce 不轉發。

| class | `parse` 改道 | `processServer` 改道 | 命中 |
|---|---|---|---|
| `ObjectModDataPacket` | `KahluaTable.load` → `load`、`KahluaTable.wipe` → `wipe` | `sendToRelativeClients` → `relayNear` | 3＋1 |
| `ReceiveModDataPacket` | `KahluaTable.load` 兩處 → `load`、`ServerMap.getGridSquare` → `square` | `LuaEventManager.triggerEvent` → `event`、`UdpConnection.isRelevantTo` → `relevant` | 4＋2 |
| `ReceiveContainerModDataPacket` | `KahluaTable.load` → `load`、`ItemContainer.getParent` → `parent` | `sendToClients` → `relayAll` | 3＋1 |

`square` 與 `parent` 照原樣呼叫，只多記下目標。`ReceiveModDataPacket` 客戶端分支的 `load` 也改道，helper 在 `GameClient.client` 時原樣呼叫。helper 判不出目標、讀不了伺服器那張表或比對失敗（例外）時：enforce 整包不套用（已套用的整張表還原）並記一行 `dropped`，observe 照原版；還原本身也失敗時記 `restore-failed`，把那個例外丟出 `parse`（`LinkageError` 包成 `IllegalStateException`，原版主迴圈只接 `Exception`），這一包不再處理、也不轉發；helper 其他地方 `LinkageError` 以外的 `Error` 照常外拋。原版 `load`／`wipe` 的呼叫在 helper 判斷與快照用的 try 之外；它丟 `RuntimeException` 時 helper 只接這一次，補回保留鍵後把同一個例外原樣丟出去。

console（一包一行；三種額度各算各的，每 10 秒：一般 20 行、只有 `del` 的包 3 行、別人的玩家與判斷／比對失敗的行 5 行——enforce 的 `refused`／`dropped`／`restore-failed`，observe 的 `logged`）：

```text
[MinidoracatJavaPatch][ObjectModDataGuard] 首次生效 mode=<observe|enforce> keys=<預設清單> extra=<追加> ignoredSpecs=<n>.
[MinidoracatJavaPatch][ObjectModDataGuard] pkt=<封包> target=<類別>@<x>,<y>,<z> ops=<add|set|del>:<鍵>[(<舊值>><新值>)],… dist=<格數> connectionPlayers=<…> action=<restored|logged> add=<n> set=<n> del=<n> foreign=<n> exempt=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][ObjectModDataGuard] pkt=<封包> target=<類別>@<x>,<y>,<z> foreign dist=<格數> connectionPlayers=<…> action=<refused|logged> ….
[MinidoracatJavaPatch][ObjectModDataGuard] pkt=<封包> target=<…> reason=<例外類別> dist=<…> connectionPlayers=<…> action=<dropped|restore-failed|logged> ….
[MinidoracatJavaPatch][ObjectModDataGuard] stats mode=<observe|enforce> ReceiveModData seen=<n> judged=<n> exempt=<n> reported=<n>; ObjectModData …; ContainerModData …[; other …]; add=<n> set=<n> del=<n> foreign=<n> suppressed=<n> anomalies=<n>.
```

`add`＝封包多帶了保留鍵，`set`＝值不同（父鍵被換成不是表的值記 `set:<父鍵>.*`），`del`＝封包少帶。值只印字串、數字與布林，其他印種類；鍵與值裡的 `, : ( ) > =` 與空白印成底線。`dist` 是這條連線最近的玩家到目標的水平格數。這些行不一定是惡意：伺服器剛改過保留鍵、客戶端那份還沒更新時送出的封包會記 `set` 或 `del`。

`stats` 行是開服以來的累計，每 5 分鐘最多一行，由下一包到達時印（沒有封包就不印，關服前最後不到 5 分鐘的量不會印出），不受上面的額度限制。依封包種類各四個數：`seen` 是 `parse` 收到幾包，`judged` 是進到判斷的包數（`seen` 減 `judged` 是進了 `parse` 卻沒走到判斷的包：目標不存在、原版自己就不寫表，或解析提前中止；兩者分不開），`exempt` 是有管理選單權限、照原版的包數，`reported` 是記了一行（或被額度吃掉）的包數；`other` 四個數都是 0 時不印。off 不印。

**開關**：`-Dmdc.objectModDataGuard=observe|enforce|off`（`0` 也是 off），預設 observe，需重啟。off 照原版。

**守門與驗證**：
- SmokeCheck：上游指紋——三個封包伺服器仍收（`@PacketSetting` 的伺服器位元）、`parse` 仍把封包內容直接載入表、每個改道點的數量；`KahluaTableImpl` 的 `load`／`wipe`／`iterator`、三個封包的 `parse`／`write`／`processServer`、分派端 `PacketType.onServerPacket`、`MovingObject.getObject`、`UdpConnection.hasPlayer`、`ItemContainer.getParent`、`GameServer.mainLoopDealWithNetData` 本體 SHA 鎖（各配負對照）；手術後三個 `parse` 只多頭部三條指令、改道點換成 helper，三個 `processServer` 只有轉發呼叫換成 helper，其餘指令、try 範圍與 frames 不變，其餘方法不變；helper 的 catch 只有 `RuntimeException`／`LinkageError`，每個 `DebugLog.log` 都在含這兩種的 try 內（配放寬成 `Throwable`、拿掉 try 兩個負對照），原版丟例外時補回保留鍵後原樣重拋。
- `ObjectModDataGuardTest`（`build.ps1` [9zzt/10]，enforce、observe、預設、off、jar 原版、追加保留鍵、logthrow 七個 JVM）：走三個封包真的 `parse` 與 `processServer`。enforce：保留鍵被改、少帶、多帶、巢狀一層、父鍵不見或不是表（整個舊父表放回）、「沒有 modData」的清空路徑、資料不完整，伺服器那張表的保留鍵都是原值、其他鍵照封包；內容相同不記、放回的是原本的表物件，深度上限內外各一例；metatable 共用的父表不被動到（封包有帶、沒帶父鍵各一例）；別人的玩家整包不套用，自己的玩家與動物只守保留鍵；判斷失敗與比對失敗整包不套用，還原也失敗時記 `restore-failed` 並外拋；沒套用的包不轉發（含 `parse` 沒寫表、在轉發點補判的別人玩家），有套用的照轉發；有管理選單權限的連線照原版，其他身分照守；三種 log 額度各自的行數。observe 只記不改、照轉發；off 與 jar 原版整份照收、照轉發（負對照）；追加的鍵（含 `父鍵.*`）與預設的鍵都守住，寫錯的條目略過；logthrow：日誌一寫就拋例外時保護照做。

**部署**：manifest 新增 2 個 helper class（`zombie/network/packets/MdcObjectModDataGuard.class`、`MdcObjectModDataGuard$Rules.class`）與 3 個 patched class（`ObjectModDataPacket.class`、`service/ReceiveModDataPacket.class`、`service/ReceiveContainerModDataPacket.class`）。只進伺服器包。

**退場**：`-Dmdc.objectModDataGuard=off` 即回原版。官方在伺服器端驗證這三個封包的內容，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。

---

<a id="2dv"></a>
## 2dv. 書本已讀頁數同步驗證（W114，server，預設 on）

強化伺服器端 `SyncItemFields` 封包裡書本已讀頁數的驗證：書本頁數不採用客戶端送來、比伺服器高的值，角色的已讀紀錄不採用客戶端送來的值。缺口細節不在公開文件描述。

**檢查**（on）：原版拿封包裡同一個已讀頁數，同時寫進書本身與容器所屬角色的已讀紀錄；這刀讓兩邊各自和伺服器的值比。
- 書本身的頁數：送出者身上的書（背包與背包裡的袋子）只收不高於伺服器的值；其他容器裡的書（世界物件、車、地上、屍體）一律留伺服器的；負數留伺服器的。
- 角色的已讀紀錄：客戶端送來的值和伺服器紀錄不同時一律不寫（變高、變低、負數都一樣），紀錄只由伺服器自己的讀書流程改變，所以也不會為沒有紀錄的書用高於 0 的值新增一筆。容器屬於別的角色時一律不寫。
- 筆記內容（`customPages`）、名稱、收藏等其他欄位照原版。有 `EditItem` 權限的連線，書本物品的頁數照原版，角色紀錄一樣適用上面的規則；原版沒有任何管理選單會改角色紀錄。
- 書本頁數被拒、送來的值不是負數而且和伺服器只差 1 時，只計數、不記行。只有角色紀錄被拒的包也只計數：客戶端把伺服器的書本頁數原樣送回、或送來比紀錄低的值時會這樣，正常遊玩也會發生。

**手術**（1 個新命中點；其餘原版指令不改）：
- `SyncItemFieldsPacket.processServer` 頭部沿用 W102／W112 的 `fieldsBegin`：它第二個呼叫是 `MdcReadPagesGuard.begin(packet, connection)`，在 W102 之後、W112 的開關判斷之前，所以 W102、W112 關掉時這刀照擋。`begin` 改寫封包的頁數欄位，並判好角色紀錄要寫的值。
- `SyncItemFieldsPacket.setAlreadyReadPagesForCharacter` 裡唯一的 `IsoGameCharacter.setAlreadyReadPages` 同形改道到 `charPages`：照 `begin` 判好的值寫或不寫；這一包沒判過時（off、observe）照原版寫。

helper 出例外時（on）角色紀錄不寫，記 `anomaly`；已經找到書之後才出例外時書本頁數留伺服器的，找到書之前出例外時書本頁數照原版套用。`LinkageError` 以外的 `Error` 照常外拋。反射拿不到封包的容器欄位時（首次生效行 `reflect=missing`），角色紀錄不寫，書本頁數照原版套用。

console（`kept`／`logged` 與 `anomaly` 合計每 10 秒最多 20 行；observe 的動詞是 `logged`）：

```text
[MinidoracatJavaPatch][ReadPagesGuard] 首次生效 mode=<on|observe|off> reflect=<ok|missing>.
[MinidoracatJavaPatch][ReadPagesGuard] kept where=<own|world> item=<物品類型>#<id> pages=<客戶端>><伺服器> char=<角色紀錄|-> connectionPlayers=<…> refused=<n> quiet=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][ReadPagesGuard] anomaly reason=<例外類別> suppressed=<n> anomalies=<n>.
```

`kept` 行不一定是惡意：客戶端的值比伺服器舊時（伺服器剛改過、客戶端還沒收到）也會記。

**開關**：`-Dmdc.readPagesGuard=0|off` 照原版，`observe` 只記不改，需重啟。和 W102、W112 的開關互不影響。

**已知限制**：管理員開「動作瞬間完成」讀技能書時，原版在伺服器上只把書本設成讀完、給經驗加成，不寫角色的已讀頁數；原版之後再標一次最愛，會由客戶端把頁數補進去，現在不會。經驗加成不受影響。送出封包的客戶端不會收到校正（同 W102、W112）。上線前已經寫進角色紀錄的頁數分不出來，不會改回。

**守門與驗證**：
- SmokeCheck：上游指紋——`processServer` 恰讀已讀頁數欄位 1 次、緊接交給 `Literature.setAlreadyReadPages`，之後恰呼叫 `setAlreadyReadPagesForCharacter` 1 次（全 class 恰 2 處：`processServer`、`processClient` 各 1）；該方法恰 1 處 `IsoGameCharacter.setAlreadyReadPages`。6 個原版方法本體 SHA 鎖（各配負對照）：`setAlreadyReadPagesForCharacter`，`IsoGameCharacter` 的 `getAlreadyReadPages`、`setAlreadyReadPages`，`Literature` 的 `getAlreadyReadPages`、`setAlreadyReadPages`，`ContainerID.parse`；`processServer` 與 `ContainerID.findObject` 在 W112 的鎖裡。手術後 `setAlreadyReadPagesForCharacter` 只有那一處換成 helper，其餘指令與 frames 不變；`SyncItemFieldsPacket` 其餘方法不變（W102 檢查）。helper 的 catch 只有 `RuntimeException`／`LinkageError`／`ReflectiveOperationException`，每個 `DebugLog.log` 都在含前兩者的 try 內，`fieldsBegin` 的第二個呼叫是 `MdcReadPagesGuard.begin`、不在 try 內、方法開頭到它之間沒有跳轉或 return（配兩個負對照：catch 放寬成 `Throwable`、在 W114 的 `begin` 前插一個 return，都會紅）。
- `ReadPagesGuardTest`（`build.ps1` [9zzu/10]，on、observe、off、W112 關掉、W102 關掉、jar 原版、logthrow 七個 JVM，自驗 argv）：走真 `processServer` 與真 `setAlreadyReadPagesForCharacter`，書是真的 `Literature`，角色的已讀紀錄也是真的。
  - on：自己背包變高時書與紀錄都不變、變低時書照收、紀錄不變（只計數）、相等不計數、讀過一本後把另一本沒讀過的標成最愛（頁數 0、紀錄 220）紀錄不歸零而最愛照常生效、負數留伺服器的（0 送 -1 也記行）；書比紀錄高時原樣送回，書不變、紀錄不寫、只計數；紀錄用封包原值判；沒有紀錄的書不會用高值新增；40 送 41 照擋、只計數；袋子（含屬於自己的袋子）與世界容器照規則，世界容器即使屬於送出者也不寫角色紀錄；容器屬於別的角色時那個角色的紀錄一律不寫；`EditItem` 連線的書照原版收、角色紀錄一樣不寫，標另一本沒讀過的最愛也不歸零；上一包判完但原版沒走到寫紀錄時，判定不會留給下一包；不是書不碰；同一包帶 W102 保留鍵與 W112 耐久時三刀各自生效；helper 中途出例外時角色不寫、書留伺服器的、不外拋。
  - observe 結果同原版、記 `logged`；off 與 jar 原版照原版（負對照）；W112、W102 關掉時這刀照擋。logthrow：日誌拋例外時保護照做，`OutOfMemoryError` 照常外拋。
- 實機 E2E（2026-12-05，9950X3D，42.22.2 專用伺服器；情境不公開；帶 agent 的各輪都是 `[mdc-agent] ARMED: 95 patched classes`、零連結錯誤）：on（`w114-on-1205b`，一般權限的客戶端，agent jar `4a49eef0`，`MdcReadPagesGuard`、`MdcItemStatsGuard` 與 patched `SyncItemFieldsPacket` 和當時的建置逐位元相同）`RESULT PASS`（10 項）——客戶端送高的頁數，伺服器的書與角色紀錄都留原值；送低的頁數，書照收、角色紀錄不變；console 有首次生效行與 2 行 `kept`；照常讀書時頁數照常推進。原版對照（`w114-van-1205a`，伺服器不帶 agent）、observe（`w114-obs-1205a`）、off（`w114-off-1205a`）與有 `EditItem` 的帳號（`w114-adm-1205a`）用前一版 agent jar `890b6b70`（和當時的版本只差角色紀錄的一個判斷，只影響 on 模式的寫入與計數；`EditItem` 的角色紀錄那時還照原版）`RESULT PASS`（9 項），結果與原版相同；observe 記 2 行 `logged`、零 `kept`，off 與 `EditItem` 零 `kept`。
- 一般遊玩的回歸（2026-12-24 至 25，42.23.0，和 [2dt](#2dt) 的食物名稱同四輪）：角色把《烹飪入門》讀到 25 或 26 頁（共 220 頁），再把另一本沒讀過的標最愛。on 的角色紀錄留在 26 頁，伺服器重開、重新登入後仍是 26；原版、off 與有 `EditItem` 的帳號（當時角色紀錄還照原版）歸零，重新登入後也是 0。
- 角色紀錄也套用到 `EditItem` 之後重跑（2026-12-25，42.23.0，和 [2dt](#2dt) 的 `jp608-on-d`、`jp608-admin-d` 同兩輪）：把另一本沒讀過的標最愛後，有 `EditItem` 的帳號角色紀錄留在 26 頁，一般帳號留在 25 頁，伺服器重開、重新登入後都不變。
  - 有 `EditItem` 的帳號把自己那本的頁數改成 50、按物品編輯器的儲存，再改成 60、用右鍵選單同步：伺服器的書依序是 50、60 頁，角色紀錄留在 26。
  - 開「動作瞬間完成」讀《木工入門》：伺服器的書是 220 頁、木工經驗加成從 0 變 3 倍，角色紀錄是 0 頁；標最愛後三個值都不變。

**部署**：manifest 新增 `zombie/network/packets/MdcReadPagesGuard.class`，`SyncItemFieldsPacket.class` 換新（95 個 patched class、300 個命中點、123 個 helper）。只進伺服器包。

**退場**：`-Dmdc.readPagesGuard=off` 即回原版。官方在伺服器端驗證這個封包帶的已讀頁數，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估；這刀要擋的效果取決於原版 Lua（不在 jar、SHA 鎖不到），遊戲更新後要重跑實機 E2E。撤刀步驟：刪 `PatchConfig` 的 `setAlreadyReadPagesForCharacter` 改道與 `fieldsBegin` 的第二個呼叫；`build.ps1` helper 清單刪 `MdcReadPagesGuard`、刪 [9zzu/10]；SmokeCheck 刪 W114 段與 `READ_PAGES_LOCKED`，W102 檢查的 `otherMethodsSame` 拿掉 `setAlreadyReadPagesForCharacter`。W115（[2dw](#2dw)）的 `SmokeCheck` 檢查 `fieldsBegin` 第三個呼叫是 `MdcClothingStateGuard.fields`，若撤除 W114 要同步調整該位置與 W115 契約。

---

<a id="2dw"></a>
## 2dw. 衣物狀態同步驗證（W115，server，預設 on）

強化伺服器端三個衣物狀態同步封包（`SyncItemFields`、`SyncClothing`、`SyncVisuals`）的驗證：伺服器維持自己那份補丁與補丁外觀，依容器位置與規則只接收允許變動的破洞與血／髒，並且不採用 `SyncVisuals` 尾端送來的衣物耐久；背包等非 `Clothing` 穿戴物照原版。缺口細節不在公開文件描述。

**檢查**（on）：
- 補丁（新增、移除、裁縫等級、布料種類、`hasHole` 與 `ItemVisual` 補丁外觀）：三個封包一律維持伺服器的補丁物件（保留原有的 `conditionGain`）與補丁外觀。原版只在容器沒有 parent 且有 sourceGrid（地上的物品）時把 `SyncItemFields` 轉發給附近玩家；on 時 `SyncItemFields` 一律將封包的 `dirtyness` 與 `bloodLevel` 換成伺服器衣物的值，會轉發時把封包 `patches` 換成伺服器的補丁（封包沒帶外觀段且伺服器有外觀時，`itemVisual` 換成伺服器外觀的拷貝，含補丁外觀），不轉發時把 `patches` 清成 null；伺服器 `getVisual()` 為 null 時 `itemVisual` 設成 null；`fields`、`removeAllPatches`、`addPatchForSync` 三個入口出過例外的那一包不轉發。另外兩個封包轉發時本來就從伺服器物件重讀。
- 破洞：送出者自己身上的衣物（`PlayerInventory` 與背包裡的袋子）只接收「伺服器該部位沒有補丁」的新增破洞，不接收任何破洞移除；其他容器（世界物件、車、地上、屍體）裡的衣物一律留伺服器的破洞。有補丁部位的新增與自己身上只少 1 個洞只計 `quiet`、不印行；自己身上少 2 個洞以上或其他容器的新增／移除會印行。
- 各部位血、髒：送出者自己身上的衣物各部位取 `max(伺服器, 客戶端)`；`SyncVisuals` 只要任一部位收下變高就以 `BloodClothingType.calcTotalBloodLevel`／`calcTotalDirtLevel` 重算衣物總血量／總髒度，`SyncItemFields` 跟原版一樣不動伺服器的總量；其他容器裡的衣物一律留伺服器的血與髒。差 1/255 以內不計數、不印行；自己身上降幅 ≤ 0.05 只計 `quiet`、不印行；自己身上降幅 > 0.05 或其他容器的差異會印行。
- 非 `Clothing` 穿戴物與 `SyncVisuals` 尾端欄位：背包（`InventoryContainer`）等不是 `Clothing` 的穿戴物照原版由 `parse` 照收外觀、`visualsApply` 跳過；`Clothing` 尾端的耐久（`condition`）一律留伺服器的（鞋子踩踏耗損走 `SyncItemFields`，由 [W112](#2dt) 依既有規則處理）；血與髒總量只隨上面的重算規則更新。
- 既有欄位與豁免：名稱、收藏、掛載位置與 modData 等其他欄位照原版；`SyncItemFields` 裡的鞋子耐久／modData／書本頁數仍由 [W112](#2dt)、[W102](#2dj)、[W114](#2dv) 處理；有 `EditItem` 權限的連線照原版處理且不留殘餘狀態。

**手術**（7 個新命中點，沿用既有三個 ClassPatch，不改原版其餘指令與 frames）：
- `SyncItemFieldsPacket`（沿用 W102／W112／W114 的 ClassPatch，不新增重複 ClassPatch）：`processServer` 頭部 `fieldsBegin` 第三個呼叫是 `MdcClothingStateGuard.fields(packet, connection)`（在 W114 之後、W112 開關之前，W102／W112 關掉時照擋），方法內唯一的 `sendToRelativeClients` 同形改道到 `MdcClothingStateGuard.forward`（on 時這三個入口出過例外的那一包直接返回、不轉發，其他照原版）；`processClothing` 裡唯一的 `Clothing.removeAllPatches` 與 `Clothing.addPatchForSync` 同形改道到 helper，阻止清除或重寫伺服器補丁並代換封包的補丁與外觀供轉發。
- `SyncClothingPacket`（沿用 [W103](#2dk) 的 ClassPatch）：`parse` 頭部插入 `MdcClothingStateGuard.clothingParse(reader, connection)` 記下這一包的 buffer 與連線；`parseClothing` 裡唯一的 `ItemContainer.getItemWithID` 同形改道到 `clothingItem`，on 時於記錄差異後回傳 null 讓原版吃掉補丁位元組但不改衣物（observe 回原物件並用 absolute get 偷看差異）。
- `SyncVisualsPacket`（沿用 [W20](#2ah) 的 ClassPatch）：`parse` 裡唯一的 `IsoPlayer.getItemVisuals` 同形改道到 `visualsList`，on 時記下真陣列並只將 `out` 中 `getInventoryItem() instanceof Clothing` 的格子換成空白 `ItemVisual`（對伺服器衣物零寫入，背包等非 `Clothing` 格子留給原版照寫；observe 改拍快照）；`processServer` 頭部插入 `MdcClothingStateGuard.visualsApply(packet, connection)`（HeadCall slots 0、2），on 時逐件對 `Clothing` 合併並視部位血／髒升高重算總量（非 `Clothing` 格子跳過）、observe 時比對前後快照與 `cond` 差異只記。

**例外與降級**：`fields`、`removeAllPatches`、`addPatchForSync` 出例外時（on）記 `anomaly`、把封包 `patches` 設成 null（`fields` 另把 `itemVisual` 設成 null）、記下該包由 `forward` 攔下不轉發，並守住補丁不被移除或覆寫，讀不到伺服器狀態時不讓這一包被轉發；`clothingItem` 缺 buffer 或出例外時（on）記 `anomaly` 並回傳 null 不改補丁；`visualsList` 出例外時（on）將 `out` 填成空白 `ItemVisual` 使該包對伺服器零寫入；`visualsApply` 驗連線不符（`parse` 與 `processServer` 非同一連線）時不合併並記 `anomaly`，逐件合併中途出例外時每件各自照規則合併（前面幾件已合併、後面的留伺服器值）並記 `anomaly`。各處 `LinkageError` 以外的 `Error` 照常外拋。

console（`kept`／`logged`、`anomaly` 合計每 10 秒最多 20 行，超過只計 `suppressed`；差異備註超過 256 字元時截斷並加 `…`；observe 的動詞是 `logged`）：

```text
[MinidoracatJavaPatch][ClothingStateGuard] 首次生效 mode=<on|observe|off>.
[MinidoracatJavaPatch][ClothingStateGuard] kept via=<SyncItemFields|SyncClothing|SyncVisuals> where=<own|world> item=<物品類型>#<id> <差異> connectionPlayers=<…> refused=<n> quiet=<n> suppressed=<n> anomalies=<n>.
[MinidoracatJavaPatch][ClothingStateGuard] anomaly via=<SyncItemFields|SyncClothing|SyncVisuals> reason=<例外類別> suppressed=<n> anomalies=<n>.
```

`kept` 行不一定是惡意：客戶端狀態比伺服器舊（例如剛縫補、洗淨或伺服器剛調整狀態而客戶端尚未收到同步）時也會記一行。

差異裡的補丁一律印「伺服器`>`送來的」：補丁物件印 `等級/布料/破洞(0|1)`，沒有補丁物件印 `-`；外觀補丁印 bitmask（1＝一般布、2＝丹寧、4＝皮革，多種相加）。`patch~ part=<部位> obj=<伺服器>><送來>`（`SyncItemFields`、`SyncClothing`、observe 的 `SyncVisuals`）；on 的 `SyncVisuals` 是 `patch~ part=<部位> vis=<伺服器>><送來> obj=<伺服器的補丁物件>`。尾端的 ` dup` 只有 `SyncItemFields`、`SyncClothing` 會印，而且只在伺服器原本就有那個部位的補丁、同一包又出現第二次時；`SyncVisuals` 比的是套用後每個部位最後的補丁，不知道同一部位出現幾次，所以沒有 ` dup` 不代表沒有重複。`patch+` 的 `fabric=` 在外觀同一部位有多種布料時印 `m<bitmask>`。

**開關**：`-Dmdc.clothingStateGuard=on|observe|off`（`0` 也是 off），預設 `on`，需重啟。`observe` 只記差異、完全照原版套用；on 與 observe 記錄的差異有兩處不同：`SyncVisuals` 的 on 只比外觀（補丁物件與尾端耐久直接留伺服器值、不計數，補丁差異由外觀補丁旗標判定；`observe` 另比對補丁物件與尾端 `cond=現值→舊值`），`SyncItemFields` 只有補丁外觀不同、補丁物件相同時不計數。`observe` 會在交回原版前結算已辨識的補丁差異，輸出仍受限流。`off` 照原版不記。和 W102、W103、W112、W114 的開關互不影響。

**已知限制**：送出封包的客戶端不會收到校正（同 W102、W112、W114）：在伺服器下次同步那件衣物之前，客戶端本機仍保留自己算的視覺或補丁狀態；其他玩家若由 `SyncItemFields` 轉發則會收到伺服器保留的補丁與外觀，另外兩個封包轉發時本來就從伺服器重讀。on 模式下 helper 出例外的那一包 `SyncItemFields` 整包不轉發，附近玩家要等那件物品下次同步，才會看到這包已在伺服器套用的其他欄位（名稱、耐久等）。上線前已經存在的衣物狀態無法區分，不會回溯調整。本刀只涵蓋這三個封包中的衣物補丁、破洞、各部位血／髒與 `SyncVisuals` 尾端衣物耐久；身體本身的血與髒、背包等非 `Clothing` 穿戴物或其他物品／容器的同步路徑不在範圍內。

**守門與驗證**：
- SmokeCheck：上游指紋——`SyncItemFieldsPacket.processServer` 恰呼叫 `processClothing` 1 次與 `sendToRelativeClients` 1 次（後者在前者之後）、`processClothing` 恰 1 處 `removeAllPatches`／`addPatchForSync` 與四個 `copy*`；`SyncClothingPacket.parse` 恰呼叫 `parseClothing` 1 次、`parseClothing` 恰 1 處 `getItemWithID`／`removeAllPatches`／`addPatchForSync`、`writeClothing` 恰 1 處讀伺服器衣物與補丁；`SyncVisualsPacket.parse` 恰 1 處 `getItemVisuals`／`removeAllPatches`／`parsePatches`／`setConditionNoSound`、`processServer` 恰 1 處 `sendToClients`、`write` 恰 1 處呼叫 `getItemVisuals`，且 `PacketTypes$PacketType.onServerPacket` 先 `parseServer` 再 `processServer`。42 個原版方法本體 SHA 鎖（各配負對照）：涵蓋三個封包的相關方法（含 `SyncItemFieldsPacket.writePatches`／`writeItemVisual`）、`INetworkPacket.sendToRelativeClients`、`ContainerID.set`、`GameServer.getConnectionFromPlayer`、`Clothing` 的補丁操作與 `getPatchesNumber`、`ItemVisual` 讀寫與拷貝、`WornItems.getItemVisuals`、`IsoPlayer.getItemVisuals`、`BloodClothingType` 的 `calcTotalBloodLevel`／`calcTotalDirtLevel`／`addHole` 及 `InventoryItem.setContainer`。手術後逐方法比對 7 個掛點（含 `SyncItemFieldsPacket.processServer` 恰 1 處 `forward` 改道且原 `sendToRelativeClients` 歸零）與其餘指令／frames 不變；helper 的 catch 只准 `RuntimeException`／`LinkageError`／`ReflectiveOperationException`、每個 `DebugLog.log` 都在含前兩者的 try 內、五個改道各委派原方法恰 1 次且在 try 外、`fieldsBegin` 第三個呼叫是 `MdcClothingStateGuard.fields` 且不在 try 內、無跳轉可達（配四個負對照：`SyncVisuals.write`／`SyncClothing.writeClothing` 未被改道、catch 放寬成 `Throwable`、`announce` 移除 try、`fields` 前插 `RETURN` 均轉紅）。
- `ClothingStateGuardTest`（`build.ps1` [9zzv/10]，on、observe、off、W112 off、W102 off、jar 原版、logthrow 七個 JVM，自驗 argv）：`SyncClothing` 與 `SyncVisuals` 走真實 `ByteBufferWriter`／`ByteBufferReader`、`parse` 與 `processServer`，`SyncItemFields` 直接設欄位後跑 `processServer` 並以 `write` 與 `readItemVisual`／`readPatches`／序列化位元組解回驗證轉發內容與總量；使用真實 `Clothing`、`InventoryContainer`、`ItemVisual`、`ClothingPatch` 與 `WornItems`，並以 `ForwardProbeConn` 實測轉發計數。涵蓋一致封包（同一個補丁物件與 `conditionGain` 保留、零 `refused`）、超出範圍的補丁參數、少補丁／`p.patches==null`／缺視覺段（不外拋且補丁外觀不變）、送出者身上 `SyncVisuals` 與 `SyncItemFields` 破洞（少 1 洞計 `quiet`、少 2 洞印行、有補丁部位新增洞計 `quiet` 不收、無補丁部位新增洞照收）、血／髒（只收增加；`SyncVisuals` 連續 `+1/255` 單步均重算總量，`SyncItemFields` 不動總量；差 1/255 不計、`≤ 0.05` 計 `quiet`、`> 0.05` 印行）、`SyncVisuals` 尾端耐久高低皆留伺服器值與背包等非 `Clothing` 穿戴物照原版、地上轉發容器（7a／7b 伺服器總血量與總髒度互異並從序列化位元組驗轉發總量；7a 驗全模式轉發計數 +1；7b 驗封包缺外觀段時補帶伺服器外觀拷貝含 P0 髒度保留；7e 驗 helper 例外時 guard 不轉發且 observe／off／vanilla 照轉發；7f 驗伺服器衣物沒有外觀時照轉發其他欄位（計數 +1）、guard 不附外觀；7g 驗同一個封包物件重用時，前一包在不轉發容器出例外不影響下一包轉發）與不轉發容器（玩家身上／木箱不組 `patches` 且容器不變、總血髒留伺服器值）、`SyncVisuals` 數量不符（`isConsistent` 為 false 不進 `processServer`）與讀到第二件時封包截斷（只接受 `BufferUnderflowException` 且配原版對照驗證第一件 Clothing 零寫入）且無殘留、`EditItem` 豁免與無殘留、同連線第二玩家與查不到連線視同不豁免、跨連線 `SyncVisuals` 記 `anomaly` 且不合併、三個封包 helper 例外不外拋並留伺服器值（`SyncItemFields` 另清空 `patches`／`itemVisual`）、W102／W112／W114 與鞋子耐久降低同包生效、observe（含 `cond=` 與交回原版前先寫出記錄）、長備註超過 256 字元截斷並加 `…`、off／jar 原版負對照、20 行/10 秒限流與 `suppressed`/`quiet`、logthrow（`DebugLog` 拋 `IllegalStateException` 時保護照做、拋 `OutOfMemoryError` 時照常外拋）。

**部署**：manifest 新增 `zombie/network/packets/MdcClothingStateGuard.class`，`SyncItemFieldsPacket.class`、`SyncClothingPacket.class`、`SyncVisualsPacket.class` 三個 patched class 換新（95 個 patched class、307 個命中點、124 個 helper）。只進伺服器包。

**退場**：`-Dmdc.clothingStateGuard=off` 即回原版。官方在伺服器端驗證這三個封包的衣物狀態，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。撤刀步驟：從 `SyncItemFieldsPacket`、`SyncClothingPacket`、`SyncVisualsPacket` 既有三個 `ClassPatch` 中移除 W115 各自新增的 `MethodOp` 與 `SyncItemFieldsPacket.processServer` 的 `forward` redirect（`expectedHits` 2 → 1，不得整筆刪除仍由 W102／W112／W114／W103／W20 使用的 ClassPatch），調整 `W20` `SyncVisualsPacket.parse` 的 `expectedHits`（3 → 2）；從 `MdcItemStatsGuard.fieldsBegin` 移除第三行的 `MdcClothingStateGuard.fields(p, c)`；`build.ps1` helper 清單刪 `MdcClothingStateGuard`、刪 [9zzv/10]；SmokeCheck 刪 W115 段與 `CLOTHING_STATE_LOCKED`，並把 W102（`processServer` 比對與 `processClothing`）與 W103（`parse`、`parseClothing`）的檢查／略過清單還原（若 W103 已先撤刀，需確認 W103 留下的 `SyncClothingPacket` 鎖與 ClassPatch 一併清理）。

---

<a id="2dx"></a>
## 2dx. 同一格超過 8 種檯面高度時，放上或拿走東西丟越界例外（W116，server＋client，預設 on；client 包 0.3.10）

**症狀**（正式服 2026-12-05～06）：伺服器三份 log 共 66 次 `ArrayIndexOutOfBoundsException: Index 8 out of bounds for length 8`，堆疊是 `IsoGridSquare.fixPlacedItemRenderOffsets` ← `IsoGridSquare.AddSpecialObject`，共 17 格。原版搬家具可以把矮箱一層層疊上去（家具總高上限 96，Surface 7＋ItemHeight 7 的箱子能疊 13 層），第 9 層起每放一個就丟一次；疊到 9 種高度以上的格子，之後在那格加或移任何不是地上物品的物件都會丟。客戶端收到伺服器的移除時一樣會丟（`RemoveItemFromSquarePacket` 在客戶端走 `RemoveTileObject`）。

**根因**（javap 對 42.22.2 jar `3c4a7c5f`）：`fixPlacedItemRenderOffsets()` 把格子上每個物件的 `PZMath.roundToInt(getSurfaceOffsetNoTable())` 中大於 0、還沒出現過的值依序寫進 `private static final int[] SURFACE_OFFSETS`（`<clinit>` 是 `bipush 8; newarray int`），再把每個不是延伸放置的地上物品（`IsoWorldInventoryObject`）的 `zoff` 吸附到這些高度。`getSurfaceOffsetNoTable` 是 sprite 的 Surface 與 ItemHeight（各 0–127）加上任意 float 的 `renderYOffset`（Lua 可設、存檔會讀回），不同值的數量只受物件數限制；第 9 種就越界。三個呼叫者（`AddSpecialObject`、`AddTileObject`、`RemoveTileObject`，都在 `if (!(obj instanceof IsoWorldInventoryObject))` 裡）在它之後的步驟全部沒跑：加物件時是 LOS 快取、燈光重算、`IsoGridOcclusionData`（加的是自建地板時）、`MapCollisionData`、`PolygonalMap2`、`IsoRegions` 的更新（`AddSpecialObject` 另有 `invalidateRenderChunkLevel`）；移除時是 `MapCollisionData`、`OnTileRemoved` 事件、`PolygonalMap2`、`IsoRegions`。地上物品的高度也沒修正。物件本身在呼叫它之前已經加進或移出格子；Kahlua 記下例外後吞掉，Lua 照常往下跑。讀檔不呼叫這個方法。

**手術**：`fixPlacedItemRenderOffsets()V` 內 9 個命中點，堆疊形狀不變、只做線性改道與插入、frames 保留（`invokeinterface` 換成較短的 `invokestatic`，另插 9 條指令）：唯一的 `invokeinterface List.size`（offset 4）同形改道 `SurfaceOffsetGuard.size(List)`，照原版取物件數 n，並確保本執行緒的緩衝長度至少是 max(8, n)；7 個 `getstatic SURFACE_OFFSETS`（offset 55、67、87、172、181、192、210）之後各接 `SurfaceOffsetGuard.offsets([I)[I`，換成這份緩衝；唯一的 `RETURN` 前 `aload_0; invokestatic SurfaceOffsetGuard.after` 只做觀測。第一圈每次寫入的位置是目前不同值的個數，最多寫 n 次（物件都沒有正高度時寫位置 0），所以位置一定小於 max(1, n)，不會越界。方法每次都先寫再讀（`PZArrayUtil.contains` 只看已寫入的部分，SmokeCheck 鎖了它與 `indexOf` 的原版本體），緩衝不必清零。演算法照原版：8 種以內的結果和原版逐位相同；超過 8 種時照原版本意吸附到全部高度，不截斷、不排序。緩衝每條執行緒一份（`ThreadLocal`）：共用陣列長大時要換掉，另一條執行緒跑到一半會讀到新陣列的 0；原版共用 static 陣列時兩條執行緒同時跑會互相蓋掉，這個情況也一起沒了（原版有沒有兩條執行緒同時呼叫沒查，本刀不依賴它）。伺服器掛在 W60／W37／W66 既有的 `IsoGridSquare` ClassPatch；client 包在 standard、lowmem 新增 `IsoGridSquare` ClassPatch，相容版不裝（PZ_Optimization 也換 `IsoGridSquare`，它那份一樣是 `new int[8]`）；三個 recipe 進版 v3.11。

**kill switch**：`-Dmdc.surfaceOffsetGuard=off`（或 `0`）用原陣列、原版行為，需重啟。超過 8 種高度時（原版這次會丟例外）在 console.txt 記一行，前 20 次逐筆、之後每 100 次一行：

```text
[MinidoracatJavaPatch][SurfaceOffsets] W116 square=<x>,<y>,<z> objects=<n>: more than 8 surface heights, vanilla throws ArrayIndexOutOfBounds here (total=<累計>)
```

**已知限制**：
- 已經壞掉的格子不主動修。補丁後第一次在那格加或移物件時，之前沒吸附的地上物品高度會一次吸附到位，玩家可能看到物品高度跳一下（原版本意）；`RemoveTileObject` 也開始對這些格子送 `OnTileRemoved`，監聽它的 MOD 會開始收到這些格子的事件（原版正常行為）。
- 伺服器已補、玩家沒裝 client 包（或用相容版、PZ_Optimization）時：伺服器吸附了 `zoff`，那個客戶端照舊丟例外、`zoff` 留舊值，畫面上物品高度和伺服器不同，重新載入那一塊才一致；那位玩家自己的 console 仍看得到例外。`zoff` 只影響畫的高度、cutaway 判斷與重放物品時沿用的位置，不是判定，不違反「server-only patch 不改 client 也會算的判定」。
- 物件高度不是由低到高排列時吸附結果怪（原版 8 種以內就有），本刀不改。疊放家具是由下往上加，順序本來就由低到高。

**守門與驗證**：
- Patcher：`fixPlacedItemRenderOffsets` 9 個命中點（server、client 各一份）。
- SmokeCheck（server、standard、lowmem）：存在理由——`SURFACE_OFFSETS` 是 `private static final int[]`，`<clinit>` 恰一次 `bipush 8; newarray int; putstatic`，8 等於 helper 的 `VANILLA_LENGTH`（官方改大或改掉寫法就轉紅，重估撤刀）；`IsoGridSquare` 與它的 nest 只有這個方法讀它 7 次、`<clinit>` 寫 1 次（負對照：多一個讀取就紅）；原版本體 SHA 鎖，各配負對照：這個方法（helper 依賴它先寫後讀、寫入位置小於物件數、第 9 格只寫正值），以及 `PZArrayUtil.contains([III)Z`、`indexOf([III)I`（只看前 count 格，緩衝才不必清零）；手術後的文字等於原版做三種替換；`IsoGridSquare` 其餘方法不變（server 另外略過 W60／W37 與 W66 的兩個方法，由各自段落驗）；helper 的 `size` 恰呼叫一次原版 `List.size` 而且不在 try 內，`DebugLog.log` 的 handler 恰為 `RuntimeException`＋`LinkageError`（負對照：放寬成 `Throwable`、拿掉 `LinkageError` 都紅）。
- LoadCheck（standard、lowmem）：helper 三個方法的簽名。
- `SurfaceOffsetGuardTest`（`build.ps1` [9zzw/10] 跑 on、off、jar 原版、logthrow 四個 JVM；`build-client.ps1` 每個完整變體跑 on、off、logthrow；兩邊同一份原始碼；都加 `-XX:-OmitStackTraceInFastThrow`，否則 C2 編譯後原版丟的越界例外沒有訊息，負對照比不到 `Index 8`）：直接呼叫真的 `fixPlacedItemRenderOffsets`，格子與物件用 Unsafe 配置（沒有 sprite 的物件檯面高度就是 `renderYOffset`）。1 種、8 種（地上物品 0／30／60／90 → 7、28、56、56）、0 物件、只有地上物品、延伸放置的物品不動、高度不由低到高，三種模式都與陣列無上限的參考實作逐位相同；9 種（→ 7、28、56、63）、13 種（→ 7、28、56、91）on 不丟例外、越界次數各加 1，緩衝長大後再跑 8 種不誤報、結果仍是 7、28、56、56；on 的 console 行內容對（座標、物件數、累計），前 20 次逐筆、之後每 100 次一行（跑完累計 228 次、22 行），off 與原版 0 行；off 與原版丟 `Index 8 out of bounds for length 8`、物品高度不動；連續 25 次走限頻分支；隨機 2000 格（物件 0–40 個，高度含負數、小數、重複）逐位比對；兩條執行緒確定性交錯（A 停在第二圈開頭，B 在別格跑完）on 是 7 與 50，off 與原版 A 讀到 B 寫的 50（負對照）；8 種以內的 `surface-digest` 各模式相同；logthrow 讓日誌串流丟例外：丟 `RuntimeException` 時照常跑完、結果照舊（7、28、56、63）、越界次數照計，丟 `OutOfMemoryError` 時照常外拋。
- 實機 E2E（2026-12-06，9950X3D，Builder 家族情境 `surfmax-mp`；伺服器以 `-javaagent` 掛本 repo 的 agent jar，客戶端裝 client 包 0.3.10 standard，兩邊都是 `[mdc-agent] ARMED`）：`RESULT PASS steps=81 checks=62`，各階段兩端的 `fixPlacedItemRenderOffsets` 例外都是 0 次（原版基準輪拿掉最上面那件時客戶端丟 1 次）；伺服器在同一格放到第 10、11 個物件時各記一行 W116（`objects=10`、`objects=11`），客戶端在拿掉時記一行（`objects=10`）。

**部署**：manifest 新增 `zombie/mdc/SurfaceOffsetGuard.class`，`IsoGridSquare.class` 換新（95 個 patched class、316 個命中點、126 個 helper）。client 包 0.3.10 的 standard、lowmem。

**退場**：官方讓陣列跟著物件數長大或改掉這個寫法，SmokeCheck 的存在理由或 SHA 鎖轉紅時重估。撤刀：從伺服器 `dropSquare` 移除 `fixPlacedItemRenderOffsets` 的 MethodOps（這個 ClassPatch 仍由 W60／W37、W66 使用），刪 client 的 `IsoGridSquare` ClassPatch；兩份 helper、`build.ps1` 的 helper 清單與 [9zzw/10]、`build-client.ps1` 的測試、LoadCheck 簽名與 SmokeCheck 的 W116 段一起刪。

---

<a id="2dy"></a>
## 2dy. 地圖分享標記每一則都重掃全服的陣營與安全屋（W117，client，預設 on；client 包 0.3.10）

**症狀**（正式服 2026-12-06 18:55，世界地圖開著時錄 client JFR）：`SymbolsRenderData.renderMain` 佔主執行緒 35%，其中 `WorldMapBaseSymbol.isVisible` 33.6%、`SafeHouse.hasSafehouse` 25.2%、`Faction.getPlayerFaction` 2.1%；開著地圖 222 FPS、關著 243 FPS。伺服器當時有 644 則分享標記、39 位作者，其中 591 則不是分享給所有人、每幀都要查陣營或安全屋；安全屋 595 間、陣營 175 個。MiniMap 0.61.1 只能決定小地圖要不要畫標記，世界地圖這一段要在 Java 修。

**根因**（javap 對 42.22.2 jar `3c4a7c5f`）：
- `renderMain` 每畫一次小地圖或世界地圖，就對每則標記呼叫 `WorldMapSymbols.isSymbolVisible`（offset 89）：寬高都不小於 10 才接 `WorldMapBaseSymbol.isVisible`，之後才是 `isOnScreen`（offset 101）。
- 分享給陣營的標記，`isVisible` 呼叫 `Faction.getPlayerFaction` 3 次（自己 2 次、作者 1 次）；分享給安全屋的呼叫 `SafeHouse.hasSafehouse` 3 次。兩個方法每次都從頭線性掃全部陣營（含成員清單）或全部安全屋（`players.contains`）。
- 名字只有自己和幾十位作者，同一次 `renderMain` 裡答案都一樣，卻被重算上千次。

**手術**：helper `zombie/mdc/MapSymbolMemo`（只用 public API）。
- `SymbolsRenderData.renderMain`：方法頭 `aload_0; invokestatic MapSymbolMemo.enter`（換世代）；offset 89 的 `isSymbolVisible` 同形改道成 `MapSymbolMemo.isSymbolVisible(WorldMapSymbols, UIWorldMap, WorldMapBaseSymbol)`。helper 先照抄原版的尺寸門檻（`< 10.0F` 的寫法逐字照抄，寬是 NaN 時和原版一樣放行），再在 try/finally 範圍內呼叫原版 `isVisible`。`expectedHits` 2。
- `WorldMapBaseSymbol.isVisible`：3 個 `getPlayerFaction`、3 個 `hasSafehouse`（offset 109、118、128、149、158、168）同形改道成 helper 的同名方法。`expectedHits` 6。
- 兩個查詢在範圍內、第一個呼叫 `enter` 的執行緒、名字不是 null 時，同一世代第一次查某個名字照原版算並記下（原版丟例外就照丟、不記），之後回記下的值；其他情況（範圍外的 `hitTest`、Lua、別的執行緒）全部照原版。
- offset 101 的 `isOnScreen` 不動，呼叫順序和原版相同。不用方法尾的 hook：例外飛出時它不會跑，記憶會漏到迴圈外。

**為什麼和原版相同**：兩個查詢只讀陣營與安全屋清單，答案只取決於名字和兩份清單當下的內容。記憶的壽命是一次 `renderMain`（方法頭換世代），記下到讀出之間只跑迴圈本體（尺寸、可見與畫面內判斷、`createCopy`、`initMainThread`），這些都不改那兩份清單；改清單的是網路封包與 Lua，跑在別的時間點。所以同一次迴圈裡同名查詢的結果和每次重查相同，回傳的是同一個物件。SmokeCheck 用 SHA 鎖住迴圈本體與這些被呼叫的方法，改版轉紅就要重新核對這個前提。

**執行時比對**：每 1024 次命中抽 1 次照原版重查，用 `==` 比對；不同就在 console 記一行（不寫名字），本次啟動之後全部照原版。

**kill switch**：`-Dmdc.mapSymbolMemo=off`（或 `0`）全部照原版，需重啟；`verify` 每次命中都重查、回原版的值。第一次呼叫時在 console.txt 記一行 `[MinidoracatJavaPatch][MapSymbolMemo] active mode=on sampleEvery=1024`，之後最多每 5 分鐘一行計數（`renders`、`hits`、`scans`、`sampled`、`mismatches`、`foreignThread`、`disabled`）。

**量測**（9950X3D，2026-12-06，MiniMap 的 `overlay-cost-mp` 情境）：
- 條件：2 個客戶端；隊友 B 分享給陣營＋安全屋的標記 1,200 或 644 則；安全屋 596 塊、每塊平均 6.66 人，陣營 175 個、每個平均 2.09 人，同正式服 12-04 的規模。MiniMap 的小地圖分享標記閘門關著，等於 0.61.1 以前。
- 數字是小地圖或世界地圖本體每幀的平均繪製時間（`kids_mean`），每段 20 秒。「不畫分享標記」是 on 那一輪關掉 RemoteSymbols 的下限。
- 原版＝JavaPatch 0.3.1 的 core＋profiler（不含這一刀）；on、off＝0.3.10 的 core＋profiler＋standard，off 另加 `-Dmdc.mapSymbolMemo=off`。

| 條件 | 原版 | off | on | 不畫分享標記 |
|---|---|---|---|---|
| 自己在安全屋，小地圖，1,200 則 | 26.1／26.4／32.6 ms | 41.4／32.6／32.6 ms | 2.10 ms | 1.67 ms |
| 自己在安全屋，世界地圖，1,200 則 | 25.8／25.1／31.4 ms | 32.0／33.2／31.6 ms | 0.62 ms | 0.32 ms |
| 自己在安全屋，小地圖，644 則 | 15.3 ms | 17.6 ms | 1.86 ms | — |
| 自己在安全屋，世界地圖，644 則 | 14.0 ms | 16.2 ms | 0.49 ms | — |
| 自己不在安全屋，小地圖，1,200 則 | 12.1 ms | 13.7 ms | 1.96 ms | 1.68 ms |
| 自己不在安全屋，世界地圖，1,200 則 | 11.0 ms | 12.2 ms | 0.62 ms | 0.34 ms |
| 自己不在安全屋，小地圖，644 則 | 7.3 ms | 7.9 ms | 1.71 ms | — |
| 自己不在安全屋，世界地圖，644 則 | 6.0 ms | 6.6 ms | 0.45 ms | — |

- on 的小地圖比不畫分享標記多 0.3–0.4 ms，世界地圖多 0.3 ms。世界地圖開著、1,200 則時，原版 14–17 FPS、off 13–14 FPS，on 244 FPS，和不畫分享標記相同。
- on 兩輪與 verify 一輪（1,200 則，每次命中都重查）的 console 都沒有 mismatch 行，各輪 `RESULT PASS`。
- off 照原版查，只多一層呼叫。原版本身就有 26 與 32.6 ms 兩種狀態（MiniMap 交接時同條件量到 33.60 ms），off 三輪落在 32.6 與 41.4 ms；自己不在安全屋的各段，off 比原版多 8–13%（各一輪）。推測是 JIT 編出的程式不同：32.6 ms 的狀態兩邊都出現，本機裸 JVM 的計時 off 也和原版相同。off 是出問題時回原版的開關，這個差距不處理。

**不處理**：
- 畫面外的標記仍照原版先查一次可見才判斷在不在畫面內。改成先判畫面內（尺寸 → `isOnScreen` → `isVisible`）也省得到，但 on 之後小地圖只比完全不畫分享標記多 0.3–0.4 ms（含逐則判斷與畫出畫面內的標記），再省的空間有限，不做。
- `hitTest`、Lua 的 `isVisible` 照原版，不快取。
- PZ_Optimization：2026-12-06 核對它最新的 release `b42.22.2-20261128-1554-52286a9f`（`pzopt-3d39148846-classes.zip`，SHA-256 `78127e32…`，`build-info.properties` 記的遊戲 jar 同為 `3c4a7c5f`）：`pzopt/overrides/zombie/worldMap/` 只換 `WorldMapVisited` 與 `streets`，不換這兩個 class，也不換 `Faction`、`SafeHouse`，所以相容版也裝。

**守門與驗證**：
- Patcher：`renderMain` 2 個命中點、`isVisible` 6 個（三個變體各一份）。
- SmokeCheck（standard、lowmem、compat）：存在理由（原版 `renderMain` 恰 1 個 `isSymbolVisible`、1 個 `isOnScreen`；`isVisible` 內 `getPlayerFaction`、`hasSafehouse` 各 3 個）；手術後的文字等於原版做預期的替換，兩個 class 其餘方法不變；17 個原版本體 SHA 鎖，各配負對照：`renderMain`、`isSymbolVisible`、兩個 `isVisible`、`isAuthorLocalPlayer`、`isOnScreen`、Base 與 Text 的 `widthScaled`／`heightScaled`／`getDisplayScale`、兩個 `createCopy`、4 個參數的 `initMainThread`、`hasSafehouse`、`getPlayerFaction`。
- LoadCheck：helper 四個簽名。
- `MapSymbolMemoBehaviorTest`（`build-client.ps1`：jar 原版跑一次，三個變體各跑 on、verify、off）：真的 `UIWorldMap`、`WorldMapRenderer`、`SymbolsRenderData` 與標記，UI 與字型用 Unsafe 配置。主情境 15 幀：兩個地圖交錯（小地圖不畫文字）、`RemoteSymbols` 關掉、幀與幀之間有人離開安全屋或加入陣營、安全屋清單反轉、陣營清單換物件、`username` 是 null、作者是 null、陣營 owner 是 null 讓 `renderMain` 丟 NPE、非 client 時丟 `IllegalStateException`、另一條執行緒畫同一份標記；每幀之後照原版查每則 `isVisible` 與 `hitTest`。四種模式的 `mapsym-digest`（畫出的標記與版面、例外、迴圈外的結果與掃描次數）逐位相同，例外之後 helper 不留在迴圈範圍內。同一位作者 300 則標記：原版、off、verify 掃安全屋清單 900 次，on 3 次（自己與作者各 1 次，加 1 次抽樣）。負對照：迴圈進行中把作者加進安全屋（真遊戲不會發生），原版、verify、off 從第 2 則起看得到，on 整幀沿用第一次查到的答案（0／1200 則畫出），`mapsym-mut` 和原版不同；下一幀的抽樣發現不一致並停用，再下一幀四種模式相同。同一個測試以正式服規模（安全屋 595、陣營 175、標記 644、作者 39）計時：每次 `renderMain` 原版約 8.7–9.0 ms、on 約 0.36–0.39 ms（本機裸 JVM，只印不判；測試把自己放在第 401 間安全屋、第 101 個陣營，是偏重的設定，不代表實機每幀成本）。

**部署**：client 包 0.3.10 的 standard、lowmem、compat。

**退場**：官方把這兩個查詢改成快取或索引時撤刀；SHA 鎖轉紅時先重核等價前提。撤刀：刪 `client()` 的兩個 ClassPatch 與 `clientCompat()` 清單的兩項、helper、`build-client.ps1` 的 compat helper 與測試、LoadCheck 的簽名與 SmokeCheck 的 W117 段。

---

<a id="2dz"></a>
## 2dz. 動物同步寫入端沒拿鎖導致主迴圈 ConcurrentModificationException（W119，預設 on）

**症狀**（正式服 2026-12-05 至 12-06）：`AnimalSynchronizationManager.update()` 在走訪 `sendToClients` 時偶爾拋出 `ConcurrentModificationException`（每場 0–3 次），中斷該幀 `IngameState.updateInternal` 其餘更新。

**根因**（javap 對 42.22.2 jar）：
- 全 `AnimalSynchronizationManager` 只有三個地方存取靜態 `HashSet sendToClients`：`update()` 在 `synchronized (sendToClients)` 內做 `removeAll`、`receivedToSend.addAll(sendToClients)` 與 `clear()`，而 `setSendToClients(Short)`（offset 4 `HashSet.add`）與 `setSendToClients(HashSet)`（offset 4 `HashSet.addAll`）兩者皆未加鎖。
- 背景載入執行緒在 `IsoAnimal.load` 經 `setHealth`（伺服器上血量 `<= 0` 時觸發 `sendExtraUpdateToClients`）或其他背景路徑呼叫 `setSendToClients` 時，與主執行緒 `update()` 內的 `addAll` 同時讀寫同一份 `HashSet`。

**手術**：helper `zombie/mdc/AnimalSyncLock`（`PatchConfig.java` 併入既有的 `animalSync` ClassPatch）。
- `setSendToClients(Ljava/lang/Short;)V` offset 4 的 `HashSet.add` 同形改道 `AnimalSyncLock.add`（1 hit）；`setSendToClients(Ljava/util/HashSet;)V` offset 4 的 `HashSet.addAll` 同形改道 `AnimalSyncLock.addAll`（1 hit）。
- `on` 模式在 `synchronized (set)` 內執行原版寫入並計數；若 `GameServer.mainThread != null` 且目前執行緒非主執行緒，累加 `offThread` 並記下前 4 個不重複的執行緒名稱。只有 `GameServer.mainThread != null` 且在主執行緒上每 4096 次檢查確定要印心跳時，才在同一把鎖內一次複製 `!announced`（作為本次是否帶「首次生效」前綴的快照布林）、計數與最多 4 個執行緒名稱快照，同時設 `announced = true` 與 `lastBeatNs = now`，出鎖後才依快照布林組字串輸出（避免背景執行緒先寫入導致首次心跳缺標記）；鎖內不呼叫任何外部程式、沒有第二把鎖，也不在一般路徑取時間。

**為什麼安全**：兩個 setter 與 `update()` 拿同一個 `sendToClients` 物件當鎖、寫入後立即放鎖且不重入第二把鎖，與原版 `update()` 既有的鎖定策略完全一致；`off` 或原版集合語意（包含 `addAll(null)` 的 `NullPointerException`）照原樣外拋。

**旗標與心跳**：`-Dmdc.animalSyncLock`（預設 on，`0|off` 回原版、需重啟）。每 5 分鐘一行 `[MinidoracatJavaPatch][AnimalSyncLock] calls=… offThread=… threads=[…]`；正式服 log 不再出現該 CME 且 `offThread > 0` 即證實攔截到背景寫入。

**守門與驗證**：
- `SmokeCheck` 鎖定原版 `update()` 與兩個 `setSendToClients` 的 methodText SHA-256（含負對照），驗證手術後各恰 1 個 `AnimalSyncLock` 呼叫且無殘留未保護寫入、`add`/`addAll` 只含 `synchronized` 的 null handler、`maybeBeat` 出鎖後不讀取共用陣列或計數，以及 `maybeBeat` 的 `DebugLog.log` 只接 `RuntimeException | LinkageError`。
- `AnimalSyncLockTest`（`on`、`off`、`vanilla`）：從乾淨狀態依序執行 `GameServer.mainThread == null` → 背景執行緒（`TestWorker-Early`）→ 主執行緒，擷取真實 `DebugLog` 輸出驗證前兩步不印心跳（且 `mainThread == null` 不計 `offThread`）、第三步恰印一行且帶「首次生效」標記、`calls=3 offThread=1` 與該執行緒名；T1 持 `sendToClients` 鎖時 T2 呼叫兩個多載，on 確認 T2 進入 `BLOCKED` 且集合尚未寫入、放鎖後才完成並記 `offThread` 與執行緒名；off 與 vanilla 則直接寫入（負對照）；無競爭路徑微基準依機器負載變動，兩次本機重跑 on 約 12–13 ns／次與約 26 ns／次（off／原版約 4–5 ns／次）。

---

<a id="2ea"></a>
## 2ea. 離線補算重複重算相連畜牧區導致主執行緒長幀（W118-2，預設 on）

**症狀**（正式服 2026-11-30 至 12-06）：動物離線補算造成的 ≥1 秒長幀每天約 7 次、最長 10.5 秒（14 天 watchdog 7 次場中凍結有 6 次堆疊停在 `AnimalAwayProbe.drain → … → AnimalData.hourGrow → DesignationZoneAnimal.getFullZoneSize → getAllDZones → getZone`）。

**根因**（javap 對 42.22.2 jar）：
- `AnimalData.hourGrow`、`dropFeather`、`checkPoop` 每補算一小時便呼叫 `DesignationZoneAnimal.getFullZoneSize()`，後者於 offset 5 呼叫 `getAllDZones(null, this, null)` 對相連畜牧區外框每一格呼叫 `getZone` 線性掃描全部畜牧區（正式服約 666 塊時，整段補算平均約 50 µs／動物小時，非單一 getter 量測）；`getHutchsConnected()` 亦於 offset 11 做相同呼叫。
- `getAllDZones` 僅讀取起點 zone 與 `designationAnimalZoneList` 內每個元素的物件身分與 `(x, y, z, w, h)`、且傳回的清單只被讀取不修改，是輸入清單與座標的純函數。

**手術**：helper `zombie/mdc/ZoneNetMemo`（`PatchConfig.java` 併入既有的 `zoneAnimal` ClassPatch）。
- `DesignationZoneAnimal.getFullZoneSize()I`（offset 5）與 `getHutchsConnected()Ljava/util/ArrayList;`（offset 11）內的 `getAllDZones` 同形改道 `ZoneNetMemo.allDZones`（各 1 hit）。
- 在有 `try/finally` 的 `AnimalAwayProbe.delegate` 與 `liveHourGrow`（包住 `data.hourGrow`）開關補算範圍（支援巢狀 `depth`）。範圍外、非主執行緒、`GameServer.mainThread == null`、`list != null || from != null || zone == null` 或停用時一律直接呼叫原版。
- 最外層範圍第一次查詢時驗證並重拍清單指紋（元素身分與 `x,y,z,w,h`），不符則清空 `IdentityHashMap` 記憶並遞增 `invalidations`；同一範圍內每次查詢在命中快取前先做 O(1) 的清單長度檢查（`designationAnimalZoneList.size() != snapLen`），長度變了就重新拍照並走 miss 路徑（不重跑完整指紋），其餘情況信任記憶；離開最外層範圍時若有用過記憶再驗一次指紋，不符則記 `exitMismatch` 並本次啟動永久停用。`on` 模式每 256 次命中抽一次重算原版並逐項 identity 比對，不符即記 `mismatch`、停用並回原版結果；`observe` 模式每次皆回原版並計數比對。

**旗標與心跳**：`-Dmdc.zoneNetMemo`（預設 `1|on`，`2|observe`，`0|off`）。每 5 分鐘一行 `[MinidoracatJavaPatch][ZoneNetMemo] mode=… scopes=… calls=… hits=… misses=… invalidations=… samples=… mismatch=… exitMismatch=… disabled=… outside=…`。

**守門與驗證**：
- `SmokeCheck` 鎖定 `getAllDZones`、`getZone(III)`、`getFullZoneSize`、`getHutchsConnected` 四個原版本體 SHA（配負對照），驗證手術後兩個方法各恰 1 個 helper 呼叫與其餘方法不變、`AnimalAwayProbe` 兩處 `begin/end` 存在、日誌 handler 只接 `RuntimeException | LinkageError`。
- `ZoneNetMemoTest`（`on`、`observe`、`off`）：隨機佈局（相鄰／重疊／不同層）與 jar 原版逐元素相同；範圍間新增、移除、原地改 `w/h`、改 `x/y`、只調換兩塊同座標不同雞舍區順序（`invalidations` 恰加 1，且抓到只拿掉逐位置身分比對的 mutant）後仍相同，拿掉指紋比對的 mutant 亦被差分抓到；範圍內新增區域於 `end` 之前再查同起點當次即與原版相同、範圍內同長度改清單離開即停用；測試鉤子弄壞記憶於 `on` 抽樣抓到並停用；非主執行緒／`mainThread==null`／範圍外走原版；巢狀例外後 `depth` 歸零；連續 1000 次查詢 `on` 只呼原版 5 次（1 miss＋4 抽樣），`observe`/`off` 1000 次；666 塊指紋比對微基準隨機器負載變動，兩次本機重跑約 1.0–1.2 µs 與約 2.4 µs／次。

---

<a id="2eb"></a>
## 2eb. 離線補算排空未設預算造成單幀集中凍結（W118，預設 on）

**症狀**：即使畜牧區面積查詢已記憶化，大批動物同時載入或同幀執行 `doMeta`（包含 `findFemaleToInseminate` 複製整區動物集合與畜牧區外 chunk 路徑）仍可能把數百毫秒至數秒工作集中在同一幀。

**做法**：不新增 bytecode 手術，直接擴充 `zombie/mdc/AnimalAwayProbe`。
- 新增 `-Dmdc.animalCatchUpBudgetMs`（預設 `20` ms；`0` 表示不設上限即 kill switch）與可替換時鐘 `clock`、`gameHour`。
- `observe()` 最後未延後的 `run(...)`（`zone` 路徑與畜牧區外 `chunk` 路徑）計時並累加至 `inlineNs`；`zoneUpdate()` 的 `finally` 取出 `inlineNs` 歸零並更新 `inlineMaxNs`，以 `max(0, BUDGET_NS - inline)` 當作本幀 `drain` 的預算。
- `drain` 第二階段改成逐筆做：該筆先對相連區裡還沒在 `DRAIN_REFRESHED`（靜態 identity set）且本幀尚未試過（`triedThisFrame`）的區執行 `refresh`（預設先讀 `isFullyStreamed()` 再呼叫 `check()`）再呼叫 `finish`。只有回傳 `true`（呼叫前 `isFullyStreamed()` 為真）且未丟例外的區才會放進 `DRAIN_REFRESHED` 跨幀沿用；回傳 `false`（未完整串流、原版 `check()` 直接返回）或丟例外的區只在同一幀內去重（每次 `drain` 最多試一次，例外照舊計 `anomalies`），下一幀仍可重跑。某次 `drain` 因預算中斷時保留 `DRAIN_REFRESHED` 供下一幀沿用，未因預算中斷結束或待補佇列清空時立即清空，避免尚未載入的區跨批被跳過；每筆開始前若本幀已補過至少 1 筆且耗時達預算便記帳後 `break`，確保每幀至少補 1 筆，未補到的條目留在 `PENDING`/`ORDER` 維持 `fromMeta` 凍結並沿用 W56 全部接手點（卸載還原時鐘、離開世界當場補完、直接呼叫取消延後、zone 路徑略過）。既有三參數 `drain` 保留給全排空路徑與既有測試。
- `Deferred` 另外記入列當下的遊戲小時（來自可注入的 `gameHour`）；`finish` 於 `run` 正常返回且動物存活時，若目前遊戲小時與入列時不同，將 `animal.getData().lastHourCheck` 設回入列小時，讓解凍後第一次活體更新補上等待期間跨過的那一次每小時更新（動物死亡或 `run` 拋例外不動；取資料失敗只計 `anomalies` 不外拋）。

**心跳與驗證**：`[AnimalAwayProbe]` 心跳行新增 `budgetMs budgetCarried budgetFrames backlogMax drainMsMax inlineMsMax`。`SmokeCheck` 釘住 `IsoAnimal.updateStatsAway` 寫 `AnimalData.lastHourCheck`（`PUTFIELD`）與 `AnimalData.update` 讀它（`GETFIELD`）並呼叫 `GameTime.getHour` 的原版前提（變紅代表 TIS 改了整點判定，要重估 `restoreCrossedHour`）。`AnimalCatchUpDeferTest` 新增 `budget`（預設 20 ms，假時鐘每筆推進 8 ms：第 1 幀補 3 筆、未補到的獨立區不跑 `check()`、卸載與離開世界接手正確、inline 15 ms 剩 5 ms 補 1 筆、inline 超預算仍補 1 筆且順序不變；同區兩筆拆兩幀後 `check()` 計數為 1、全部補完再來一批重新 `check()`；第 1 幀未生效回 `false` 第 2 幀再呼一次、第 1 幀丟 `RuntimeException` 計 `anomalies` 第 2 幀再呼一次、同幀回 `false` 與丟例外各只試一次）、`nobudget`（`-Dmdc.animalCatchUpBudgetMs=0` 一幀全補完），以及跨整點測試（入列小時 5、補完時小時 6 還原 `lastHourCheck=5`；同整點不動；死亡／`run` 例外不動；取資料異常計 `anomalies` 不外拋，並含替身與 `nodefer` 對照）。

---

<a id="2ec"></a>
## 2ec. 身上物品超過 20 KB 的屍體放不進車廂或容器（W120，server＋client，預設 on；client 包 0.3.11）

**症狀**（正式服 2026-12-05 單日兩場共 4 次例外）：屍體身上的物品資料超過 20,000 bytes 時，`InventoryItem.storeInByteData` 拋出 `BufferOverflowException`。原版實際的後果（2026-12-07 實測，42.22.2，屍體身上 30 件共 32.9 KB）：
- 抬起、放下照常，身上物品不會掉；伺服器每次抬起丟一次例外。
- **放進車廂或容器會失敗**：屍體落回地上、物品完整，但做動作的玩家畫面上看不到它。實測伺服器重啟並重新連線後看得到；只重新連線、或走遠再回來夠不夠，沒有單獨測。單機同樣放不進去，屍體落回地上。
- 客戶端有這具屍體的完整內容時，抬起動作進行中每個 tick 跳一個 Lua 錯誤（連線約 50 個、單機 100 多個）；動作照常送出、屍體照常抬起。

**根因**（javap 對 42.22.2 jar）：
- `InventoryItem.<clinit>`（offset 16–22）以 `sipush 20000; ByteBuffer.allocate; putstatic tempBuffer` 配置固定 20,000 bytes 的靜態暫存緩衝。
- `storeInByteData(IsoObject)` 內 `try` 只接 `IOException`（offset 7–15），未處理 `BufferOverflowException`；`Patcher` 的 `constChange` 對 `SIPUSH` 受限於 32,767 上限，無法直接調高。
- 會呼叫 `storeInByteData` 的只有 `IsoDeadBody.getItem()` 與 `InventoryItem.createAndStoreDefaultDeadBody`。同一個緩衝另有一個讀者 `InventoryItem.createCloneItem()`（debug 模式的複製物品，不經過 `storeInByteData`），所以這刀也讓 debug 模式複製 20,001–65,536 bytes 的物品不再溢位。會溢位的路徑有三條：`ISGrabCorpseAction:new`（Lua）呼叫 `getItem()`，客戶端建立動作、伺服器由 `NetTimedAction.parse` 重建動作時各做一次，例外在 Lua 邊界被吞掉，動作的 `corpse` 欄位留 nil，抬起本身不受影響；放進容器走 `IsoGameCharacter.becomeCorpseItem`，這裡溢位就放不進去；物品轉移的來源是地上屍體本身時，伺服器的 `Transaction.updateItem` 也呼叫 `getItem()`（這一條沒有實測）。
- **適用邊界**：連線時「放進容器」由伺服器執行，所以伺服器裝了這刀就放得進去，玩家有沒有裝 client 包都一樣。client 版管客戶端自己那一份緩衝：消掉抬起時的 Lua 錯誤，並讓單機放得進容器；它不把屍體內容送給伺服器（抬屍請求裡屍體只以物件 ID 表示），連到沒裝這刀的伺服器時放進容器照樣失敗。自己開主機時，遊戲另外啟動的伺服器行程不載入 client 包（2026-12-07 實測，那個行程的命令列沒有 agent），等同連到沒裝的伺服器。超過 64 KB（65,536 bytes）的屍體兩邊都照原版溢位。

**手術**：helper `zombie/mdc/CorpseItemBuffer`；`PatchConfig.java` 的伺服器與 client（三個變體）各有一個 `zombie/inventory/InventoryItem` ClassPatch，手術相同。
- `<clinit> ()V` offset 22 的 `PUTSTATIC tempBuffer` 以 `FieldPutWrap` 包裝成先呼叫 `CorpseItemBuffer.tempBuffer(ByteBuffer)`（1 hit），`on` 回傳 `ByteBuffer.allocate(65536)`（64 KB，超過 65,536 bytes 仍照原版拋出 `BufferOverflowException`）；**`CorpseItemBuffer` 靜態初始化僅讀 `System.getProperty`，不觸及 `DebugLog` 或任何遊戲類別**。
- `storeInByteData (Lzombie/iso/IsoObject;)V` offset 174 唯一 `RETURN` 前以 `TailCall` 呼叫 `CorpseItemBuffer.afterStore(InventoryItem)`（1 hit）：`byteData.limit() > 20006` 時遞增 `over20k`、更新 `maxBytes` 並印出 `[MinidoracatJavaPatch][CorpseItemBuffer] bytes=… type=… over20k=… maxBytes=…`（不印玩家）。

**為什麼安全**（下游整包上限與限制）：
- 專用伺服器角色存檔 `ServerPlayerDB.NetworkCharacterData` 的緩衝從 32 KB 每次加 32 KB，到 1,048,576 bytes 仍溢位才 `break` 並把 `buffer` 留 null 寫成 NULL；容器整包網路同步使用 `UdpConnection.bb`（1,000,000 bytes）；車輛存檔 `VehiclesDB2` 上限為 2 MiB。這些整包上限超過時的行為都是原版的、這刀沒改；角色存檔超過 1,048,576 bytes 會寫成空值是原版缺陷，這刀不修。
- 「約 15 具」只是空容器、只裝重 20 的屍體（`CorpseMale`／`CorpseFemale`）、每具接近 64 KB 時接近 1,000,000 bytes 的估算，不是安全界線（人形骨骸重 7、動物屍體用動物實重，容器與車輛快照也含其他資料）。正式服 2026-12-07 的角色存檔 2,672 筆，最大約 458 KB、平均約 19 KB。
- client 版不把屍體內容送給伺服器：連線的客戶端不執行放進容器，抬起動作的 `complete()` 也只有伺服器跑；抬屍請求（`NetTimedAction.set`）照 `ISGrabCorpseAction:new(character, corpseBody)` 的參數表送值，`character` 寫成玩家 ID（型別 8），`corpseBody`（`IsoDeadBody`）由 `PZNetKahluaTableImpl` 判成型別 16、只寫 `getObjectID()`；動作上暫存的 `corpse` 物品不在參數表裡，不送。其他動作帶物品參數時走型別 6 的 `saveInventoryItem`，只寫容器與物品的 ID。修補前後送出的封包並不相同：原版的 `start`、`update`、`stop`、`perform` 各在第一次用到 `self.corpse` 的地方丟錯、後面的步驟沒做；修補後整個動作照抬一般屍體的流程跑完，連線時跟著送出的也和抬一般屍體相同（例如抬屍音效的 `PlaySound`、`ISBaseTimedAction.perform` 接著啟動佇列裡的下一個動作、伺服器的 `ClientActionLogs` 列了這個動作時的動作紀錄）。`SmokeCheck` 鎖住 `NetTimedAction` 的 `set` 與 `write`、`PZNetKahluaTableImpl` 的 `save(ByteBuffer)`、`save(ByteBuffer, byte, Object)`（型別分派）、`getValueByte`、`saveInventoryItem`、`LuaTimedActionNew.complete()`、`IsoDeadBody.getItem()` 與 `GrappledThrownIntoContainerState.OnAnimEvent_DepositInContainer` 的 SHA，並普查 `tempBuffer` 的讀寫者（server 也查）、`storeInByteData`、`IsoDeadBody.getItem()` 與兩個 `becomeCorpseItem` 的 Java 呼叫點：invoke 指令、invokedynamic 引數與 `ldc` 載入的方法 handle 都算，owner 寫成子類別、父類別或介面（含只有子類別才實作的介面）的也算，各配負對照；遊戲更新後任何一項變了就變紅。`ISWorldObjectContextMenuLogic` 經 `IItemProvider.getItem()` 的 13 個呼叫點只處理地上物品（清單只從 `square.getWorldObjects()` 來），列為基線，`handleInteraction`、`handleGrabWorldItem` 與 `getWorldObjectsInRadius` 的 SHA 一併鎖住。反射與 Lua 的呼叫不在 bytecode 裡，這些守門看不到，換版時要人工重看：抬起看 `ISGrabCorpseAction.lua` 的 `new` 參數表與 Lua 直接呼叫 `getItem()` 的地方；放進容器看 `ISDropCorpseIntoContainer.lua` 與伺服器 `ClientCommands.lua` 的 `deadBody.addBody`（它從 Lua 呼叫 `becomeCorpseItem`；這一步要是改到客戶端執行，上面的前提就不成立）；`sendClientCommand` 的參數表裡放了物品時，`TableNetworkUtils.save` 會把整個物品寫進封包（型別 4），原版 Lua 沒有把屍體物品放進參數，MOD 做得到。
- 沒有實測：單機抬起超過 20 KB 的動物屍體。修補後 `ISGrabCorpseAction:complete()` 走 `Base.CorpseAnimal` 分支（放進背包並拿在手上），也就是原版對一般動物屍體的分支；原版在這裡因為 `corpse` 是 nil，改走拖人類屍體的 `pickUpCorpse`。

**旗標與驗證**：`-Dmdc.corpseItemBuffer`（預設 on，`0|off` 回原版 20,000 bytes，需重啟；伺服器與 client 同名）。`SmokeCheck` 鎖定原版 `<clinit>` 指令序列與 `storeInByteData` 本體 SHA（配負對照），驗證手術後兩處改動、其餘方法不變、`CorpseItemBuffer.<clinit>` 不引用 `zombie/*` 與日誌 handler 型別鎖。`CorpseItemBufferTest`（`on`、`off`、`vanilla`；伺服器包與 client 三個變體都跑）以覆寫 `save` 寫入 N bytes 的 `IsoObject` 測真 `storeInByteData`：原版與 off 在 20,000 通過、20,001 確定性拋出 `BufferOverflowException`；on 在 20,000（`over20k=0`）、20,001（`byteData` 逐位元等於 `WVER`＋int `251`＋去掉前 2 bytes 的資料，`over20k=1`）與 65,536（`maxBytes=65542`）皆通過，65,537 仍照原版拋 `BufferOverflowException`。

**實機 E2E**（2026-12-07，42.22.2，專用伺服器＋一個客戶端，或單機；屍體 30 件 32.9 KB）：

| 組合 | 抬起 | 放進車廂 | 其他 |
|---|---|---|---|
| 原版伺服器＋原版客戶端 | 成功；客戶端約 50 個 Lua 錯誤 | 25 秒內沒成功 | 伺服器 3 次 `BufferOverflowException`；屍體在伺服器的地上、30 件完整，客戶端看不到，伺服器重啟並重新連線後看得到 |
| 裝這刀的伺服器＋原版客戶端 | 成功；客戶端 Lua 錯誤照舊 | 3.3 秒成功（車廂內 32,944 bytes） | 伺服器 0 次溢位 |
| 裝這刀的伺服器＋client 包 0.3.11 | 成功；0 個 Lua 錯誤 | 3.3 秒成功（32,945 bytes） | 兩邊 0 次溢位 |
| 原版伺服器＋client 包 0.3.11 | 成功；0 個 Lua 錯誤 | 25 秒內沒成功 | 伺服器 3 次 `BufferOverflowException`；屍體在伺服器的地上、30 件完整，客戶端看不到 |
| 單機原版 | 成功；100 多個 Lua 錯誤 | 25 秒內沒成功，屍體落回地上、30 件完整 | 存檔重讀後仍在地上、30 件完整 |
| 單機＋client 包 0.3.11（standard、lowmem、compat 各一輪） | 成功；0 個 Lua 錯誤 | 3 到 7.5 秒成功（32,947 或 32,948 bytes） | 存檔重讀後仍在車廂內、位元組數相同；standard 那輪重讀時關掉修補也讀得出來 |

裝這刀的伺服器另外跑過 30 件（32.9 KB）與 50 件（54.7 KB）的屍體抬起、放進車廂、過伺服器重啟、取出、放下，逐件相同；70 件（超過 64 KB）照原版溢位。

**部署**：伺服器 agent 包；client 包 0.3.11 的 standard、lowmem、compat。

---

<a id="2ee"></a>
## 2ee. 跌倒弄髒的衣物沒有送給本人（W122，server，預設 on）

**症狀**：多人遊戲裡玩家絆倒、翻欄杆跌倒或從高處摔下時，伺服器在衣物上加了髒污，玩家自己（和附近的人）卻看不到；之後客戶端一送自己的衣物外觀，W115 之前伺服器那份就被蓋回乾淨（原版多人等於跌倒不會髒），W115 之後伺服器留著、客戶端每送一次就記一行 `[ClothingStateGuard] kept via=SyncVisuals where=own … dirt-=`（本服 2026-12-06～12-08 每天 230～494 行、12～13 個帳號）。

**根因**（javap 對 42.22.2 jar）：`IsoGameCharacter.fallenOnKnees(boolean)` 整段包在 `if (!GameClient.client)`，多人時只在伺服器跑。不是 god mode 時迴圈 4 次 `addDirt(part, Rand.Next(2,6), false)`（髒污落在蓋住那個部位的衣物 `ItemVisual`，沒有衣物才落在身體 `HumanVisual`），接著 `Rand.NextBool(4 + getPerkLevel(Nimble))`：沒中就直接 `return`，只有中了的破洞分支最後才 `IsoPlayer.syncVisuals()` 把外觀送出去。所以只有約 1/(4+靈巧等級) 的跌倒，客戶端會收到這次與之前累積的髒污。呼叫點：`BumpedState`（絆倒）、`ClimbOverFenceState`（翻欄杆跌倒）、`IsoGameCharacter` 高處摔落；原版 Lua 不呼叫。

實機重現（2026-12-07，專用伺服器＋一個客戶端，一般帳號，穿丹寧襯衫與長褲，照原版酒醉絆倒觸發）：原版第 1、2、4 次跌倒伺服器的衣物髒污加總各 +0.89、+1.07、+0.64，本機 0 變化；第 3 次中了破洞分支，本機才一次收到全部；之後本機送出外觀，伺服器掉回本機的值。帶 W115 時伺服器留著，console 記三行 `kept … dirt-=`。

**手術**：helper `zombie/mdc/FallDirtSync`；沿用 `IsoGameCharacter` 既有的 ClassPatch（W34、W88 共用），`fallenOnKnees (Z)V` 方法內改道 5 個呼叫（5 hits，各 3 bytes，堆疊形狀與 frames 不變）：唯一的 `INVOKEVIRTUAL getPerkLevel(PerkFactory$Perk)I` 改到 `FallDirtSync.getPerkLevel(IsoGameCharacter, Perk)`，4 個 `INVOKESTATIC Rand.NextBool(I)Z` 改到 `FallDirtSync.nextBool(I)`。`getPerkLevel` 剛好在髒污迴圈之後、破洞判定之前，god mode 與客戶端走不到；它照原版回傳技能等級，在伺服器、對象是玩家（不是動物）、`onlineId != -1` 時記下「下一次亂數是破洞判定」。`nextBool` 照原版取亂數；緊接的那一次（中間只有一個 `iadd`）沒中，才呼叫原版 `IsoPlayer.syncVisuals()`，送的和破洞分支同一組：`SyncClothing`、`SyncVisuals`、`HumanVisual` 都用 `sendToRelative` 送給本人與附近玩家。中了就只留原版在破洞與流血之後那一次：`HumanVisual` 的封包是 RELIABLE、不保證順序（`SyncClothing`、`SyncVisuals` 是 RELIABLE_ORDERED），同一次跌倒送兩份不同的身體外觀，較早那份晚到時會蓋掉這次的破洞與血。其他 3 次 `NextBool` 照原樣回傳。

W122 發起的同步全服在任意 1 秒內最多 10 次（記最近 10 次的時間，最舊那次未滿 1 秒就不送；上限與 [W123](#2ef) 共用），超過的那次照原版不送、只計 `throttled`。單一玩家正常跌倒相隔好幾秒、用不完名額，多人同時跌倒或流血則共用這個上限，所以 `throttled` 增加不代表有人異常；它防的是異常頻繁的跌倒讓伺服器多送外觀。

**例外與降級**：原版 `getPerkLevel`、`Rand.NextBool` 不包 try，例外照原版外拋（這時不同步）；記下的玩家在取亂數之前就清掉，亂數丟例外也不會留到下一次跌倒。`syncVisuals()` 丟 `RuntimeException`／`LinkageError` 時記 `anomaly`、不外拋，原版照常結束；`Error` 照常外拋。記錄失敗不影響同步與回傳值。

console（`requested`、`anomaly` 合計每 10 秒最多 20 行，超過只計 `suppressed`）：

```text
[MinidoracatJavaPatch][FallDirtSync] 首次生效（-Dmdc.fallDirtSync=0|off 照原版）mode=<on|off>
[MinidoracatJavaPatch][FallDirtSync] requested player=<帳號> #<n> throttled=<n> suppressed=<n> anomalies=<n>
[MinidoracatJavaPatch][FallDirtSync] anomaly reason=<例外類別> anomalies=<n>
```

`requested` 只表示呼叫了原版 `syncVisuals()` 而且沒有丟例外，不保證封包送到：原版對還沒連妥的連線不送，送出失敗只記在原版自己的例外記錄。帳號裡的空白、控制字元與 `[ ] |` 印成底線。

**已知限制**：客戶端在收到伺服器這一包之前已經送出的外觀封包晚到時，W115 仍會記一次 `kept … dirt-=`（可用 `requested` 行的時間與帳號對出來）。伺服器送出的外觀也會蓋掉客戶端剛加、還沒上傳的髒污，到下次同步才補齊；原版破洞分支與被攻擊時本來就這樣（推測，沒實測）。其他只在伺服器加髒、或只在客戶端減髒的來源這刀不處理。中破洞時沿用原版那一次；沒中而且沒超過上限時，W122 多請求同一組 3 種外觀封包（原版只有約 1/(4+靈巧等級) 中破洞的跌倒會送），超過上限時不補送。不同次跌倒之間、或跌倒與其他外觀更新之間，原版 `HumanVisual` 本來就不保證順序，這刀不處理。

**開關**：`-Dmdc.fallDirtSync=on|off`（`0` 也是 off），預設 on，需重啟。off 照原版。

**守門與驗證**：
- SmokeCheck：存在理由——原版 `fallenOnKnees(Z)V` 的 `addDirt`、`getPerkLevel`、`IsoPlayer.syncVisuals` 各恰 1 次且依序出現，`getPerkLevel` 之後是 `IADD`、`Rand.NextBool(I)Z`、`IFNE`、`RETURN`，`Rand.NextBool(I)Z` 恰 4 次（變紅代表官方可能已修，先評估撤刀）；`fallenOnKnees`、`addDirt`、`IsoPlayer.syncVisuals`、`GameServer.syncVisuals`、`GameServer.syncHumanVisual` 五個原版方法本體 SHA 鎖（配負對照）；手術後方法文字等於原版只換那 5 個呼叫；helper 契約（原版 `getPerkLevel`、`Rand.NextBool` 不在 try 裡，記錄身分時排除動物與 `onlineId`；`nextBool` 的指令恰為取出記下的玩家、原版 `Rand.NextBool`、`afterRoll`、回傳，配「回傳值翻轉」「先取亂數再取出（補回參數順序）」兩個負對照；`afterRoll` 只經 `request` 同步、`syncVisuals` 在 try 裡；日誌 handler 型別鎖）。「只有沒中才同步」由 `FallDirtSyncTest` 的逐筆比對鎖。
- `FallDirtSyncTest`（`build.ps1` 的 on、off、logthrow 三個 JVM）：把 jar 原版與手術後的 `fallenOnKnees(Z)V` 各搬成 static 方法、外部呼叫換成替身後逐筆比對事件順序；手術後的 `FallDirtSync.nextBool` 是真的，經真的 `Rand.NextBool` 取亂數，亂數由換進 `RandStandard` 的腳本化 `Random` 供給。原版沒中破洞時零同步、中了恰 1 次；on 沒中時在破洞判定之後多 1 次同步，中了只有原版那 1 次；off 兩種都和原版相同；god mode、客戶端、殭屍、動物、單機、`onlineId == -1` 不送；原版 `getPerkLevel` 丟例外時原樣外拋、不同步，下一次跌倒照常；破洞判定的亂數丟例外時原樣外拋、不同步，記下的玩家不留到下一次；`syncVisuals` 丟例外時不外拋、`Error` 照拋；連跌 12 次只送 10 次；時間窗用給定的時間值測、不靠等待：同一刻 10 次後，差 1 ns 滿 1 秒的那次拒絕、恰滿 1 秒才再放行，時間錯開時只歸還到期的名額；日誌限量；logthrow 在第一次跌倒前就讓日誌一寫就丟例外，首次生效行與 `requested` 行都爆掉時照送，改丟 `OutOfMemoryError` 時照常外拋。
- 實機（2026-12-09，專用伺服器＋一個客戶端，一般帳號；只實測絆倒，翻欄杆與高處摔落讀碼確認走同一個方法，沒有另跑）：on 跌 10 次，每次跌完本機與伺服器一樣髒，`requested` 行數等於破洞判定沒中的次數，沒有 `kept … dirt-=`；加 `-Dmdc.clothingStateGuard=off` 時同樣每次一樣髒；W122 與 W115 都 off 時重現原版症狀。

**部署**：伺服器 agent 包。patched class 不變（沿用 `IsoGameCharacter`），命中點 +5、helper +1。

**退場**：`-Dmdc.fallDirtSync=off` 即回原版。官方讓沒中破洞的跌倒也送外觀，或 SmokeCheck 的存在理由／SHA 鎖轉紅時重估。撤刀時刪掉：`PatchConfig` 裡 `IsoGameCharacter` 的 `fallenOnKnees` 那個 `MethodOps`；SmokeCheck 的 `checkFallDirtSync`、`FALL_DIRT_LOCKED` 與註冊，並把 W88 檢查的 `patchedHere` 改回；`build.ps1` 的 `$helperEntries` 那一筆與 `[9zzza/10]`；`FallDirtSync.java` 與 `FallDirtSyncTest.java`。（若 [W123](#2ef) 仍在服役，撤 W122 前要把 `FallDirtSync.allowRate` 的限流邏輯搬進 `BleedBloodSync`，並把 `FALL_DIRT_LOCKED` 的三個 `syncVisuals` SHA 鎖搬進 `BLEED_BLOOD_LOCKED`。）

---

<a id="2ef"></a>
## 2ef. 流血沾到衣物的血沒有送給本人（W123，server，預設 on）

**症狀**：多人遊戲裡玩家身上有未包紮的流血傷口時，伺服器持續在衣物與皮膚上加血，但玩家自己從頭到尾看不到；之後客戶端一送自己的外觀，W115 之前伺服器那份衣物上的血就被蓋回 0（原版多人等於流血不會弄髒衣服），W115 之後伺服器留著、客戶端每送一次就記一行 `[ClothingStateGuard] kept via=SyncVisuals where=own … blood-=`（本服 2026-12-09～12-12 出現成串記錄，單一玩家 40 分鐘曾記到 127 行，另有同部位多層衣物同值的情況）。

**根因**（javap 對 42.22.2 jar）：`BodyDamage.Update()` 在 `GameClient.client` 且玩家活著時直接返回（本機玩家也是），所以流血加血只在伺服器執行。伺服器上每個部位的 `BodyPart.DamageUpdate()` 在 `getBleedingTime() > 0 && !bandaged()` 時，以 `Rand.NextBool(Rand.AdjustForFramerate(1000))` 機率呼叫 `parentChar.addBlood(BloodBodyPartType.FromIndex(BodyPartType.ToIndex(getType())), false, false, true)`（`allLayers=true`；伺服器鎖定 10 FPS、每幀約 1/333，平均每個流血部位約 33 秒加一次血）。`IsoGameCharacter.addBlood` 只改伺服器那份 `HumanVisual` 與衣物 `ItemVisual`、設 `updateModelTextures=true`，在伺服器上完全不發外觀同步封包；`BodyDamage.Update()` 走完 17 個部位的 `DamageUpdate()` 迴圈與 `calculateOverallHealth()` 後也沒有補送。

實機重現原版與 W115 症狀（2026-12-11，專用伺服器＋一個客戶端，一般帳號穿丹寧襯衫與長褲，左前臂與右大腿流血 11 秒）：原版伺服器兩件衣物血量增至 0.098、本機為 0（本機看得到傷口在流血，但衣物沒血），本機送出外觀後伺服器被蓋回 0；帶 W115 時伺服器留著 0.098，console 記出 `kept via=SyncVisuals where=own … blood-=0.05`。W123 實機 E2E（2026-12-13，同一情境，流血 180 秒、每 11 秒比對一次伺服器與本機的衣物血與皮膚血）：W123 開（預設）時 17 次比對兩邊都相同（伺服器衣物血上升 6 次、本機每次都跟上），本機送出外觀後伺服器不變，console 沒有 `kept … blood-=`；關掉 W115、只開 W123 也一樣（17 次相同，上升 13 次）；關掉 W123、只開 W115 時伺服器衣物血 0.067、皮膚血 0.047、本機都是 0，本機送出外觀後伺服器衣物血留著、皮膚血被蓋成 0（W115 不管皮膚），console 記 `kept … blood-=0.07`。

**手術**：helper `zombie/mdc/BleedBloodSync`；新開兩個 ClassPatch（`BodyPart` 與 `BodyDamage` 原本都沒有 ClassPatch），共改道 3 個呼叫（合計 3 hits，各 3 bytes，堆疊形狀與 frames 不變）：`BodyPart.DamageUpdate()V` 唯一的 `INVOKEVIRTUAL IsoGameCharacter.addBlood(BloodBodyPartType;ZZZ)V`（javap offset 297，前接 `iconst_0, iconst_0, iconst_1`，整個 `BodyPart` class 只有這一個）改到 `BleedBloodSync.addBlood`；`BodyDamage.Update()V` 非 god mode 分支在 `DamageUpdate` 迴圈前唯一的 `INVOKEVIRTUAL BodyDamage.getNumPartsBleeding()I`（javap offset 101，前面 `aload_0`、後面 `iconst_2`→`imul`，整個 `BodyDamage` class 只有這一個）改到 `BleedBloodSync.getNumPartsBleeding`；緊接 `DamageUpdate` 迴圈後唯一的 `INVOKEVIRTUAL BodyDamage.calculateOverallHealth()V`（javap offset 2153）改到 `BleedBloodSync.calculateOverallHealth`（`BodyDamage` 另一個呼叫在別的方法，不動）。入口改道是走到補送點之前必經的一步（殭屍、動物、客戶端活著的玩家、god mode 在它之前就 return，也到不了補送點），先把單一 static `pending` 參考清成 `null` 再照原版回傳流血部位數（off 時也照清，off 本來就不做記號，不影響行為）。加血點照原版加血，在伺服器對非動物的 `IsoPlayer`（`onlineId != -1`）記下 `pending` 參考（不需要 map 或斷線／死亡清理）；`DamageUpdate()` 全 jar 只有 `BodyDamage.Update()` 一個呼叫者，所以記號會在同一次 `Update()` 的迴圈結束後被取走。補送點先取出 `pending` 並清成 `null`，再照原版算完 `calculateOverallHealth()`，最後比對 `player.getBodyDamage() == bd` 才呼叫原版 `IsoPlayer.syncVisuals()`（與 [W122](#2ee) 相同的一組：`SyncClothing`、`SyncVisuals`、`HumanVisual`，`sendToRelative` 送給本人與附近玩家）。同一次 `Update()` 有多個部位一起中加血，也只在迴圈結束後送 1 次；不做跨 tick 去抖動，因為每個流血部位自然頻率已低至約每 33 秒一次。

全服發起的同步上限與 [W122](#2ee) 共用 `FallDirtSync.allowRate`（任意 1 秒內最多 10 次），超過的那次照原版不送、各自計 `throttled`。它防的是異常頻繁的更新讓伺服器多送外觀；異常時兩刀會共用同一個預算。

**例外與降級**：原版 `getNumPartsBleeding`、`addBlood` 與 `calculateOverallHealth` 都不包 try，例外照原版外拋；`addBlood` 丟例外時不留記號，`getNumPartsBleeding()` 與 `calculateOverallHealth()` 丟例外時 `pending` 已在呼叫原版之前清成 `null`；若 `DamageUpdate` 中途丟例外導致前一個部位的記號殘留，之後不論同一幀或後續幀、同一位或別位玩家再次走到 `BodyDamage.Update()` 的補送點，都要先經過入口 `getNumPartsBleeding`，它會在迴圈前先把殘留記號清掉，絕不帶進無加血的 `Update()`。`syncVisuals()` 丟 `RuntimeException`／`LinkageError` 時記 `anomaly`、不外拋；`Error` 照常外拋。記錄失敗不影響同步與原版回傳。

console（首次在伺服器流血加血時印生效狀態；`requested` 與 `anomaly` 共用一個記錄閘，前 3 行立刻印，之後每 5 分鐘最多 1 行，每行帶最新累計值，不另外計 `suppressed`；第一次 `anomaly` 不受記錄閘限制、一定印出以保留例外類別，之後才照共用閘）：

```text
[MinidoracatJavaPatch][BleedBloodSync] 首次生效（-Dmdc.bleedBloodSync=0|off 照原版）mode=<on|off>
[MinidoracatJavaPatch][BleedBloodSync] requested player=<帳號> #<n> throttled=<n> anomalies=<n>
[MinidoracatJavaPatch][BleedBloodSync] anomaly reason=<例外類別> anomalies=<n>
```

`requested` 只表示呼叫了原版 `syncVisuals()` 而且沒有丟例外，不保證封包送到。帳號裡的空白、控制字元與 `[ ] |` 印成底線。

**已知限制**：客戶端剛加、還沒上傳的近戰濺血或其他外觀變化，若剛好碰上伺服器補送快照，會被暫時蓋掉直到下一次同步（原版被殭屍攻擊與 W122 本來就有這個行為；推測，未實測），上線後 `kept … blood-=` 會大幅下降但不會完全歸零；登入時就已經存在的舊落差要等下一次伺服器補送才消。`HumanVisual` 封包是 RELIABLE、不保證順序，兩次極接近的補送亂序時皮膚血可能回退；伺服器仍持有較新值時，之後的補送才能校正。另外 W115 只保護衣物，不保護皮膚（實測：W115 開、W123 關時，本機送出外觀後伺服器皮膚血從 0.0941 變 0，衣物留著）。`SyncClothing` 會以伺服器穿戴清單為準，只在客戶端自己 `setWornItem` 的模組行為同 W122。每位流血玩家對附近每人多送三個封包，最壞由全服每秒 10 次上限擋住。其他加血路徑（殭屍攻擊被護甲擋下後的提早出口等）這刀不處理。

**開關**：`-Dmdc.bleedBloodSync=on|off`（`0` 也是 off），預設 on，需重啟。off 時 `arm` 不設記號，入口只多一次 `pending = null` 寫入、補送點只多一次 static 讀取，行為同原版。

**守門與驗證**：
- SmokeCheck：存在理由——原版 `BodyPart.DamageUpdate()V` 恰 1 個 `IsoGameCharacter.addBlood`（全 class 也恰 1 個），前三個指令為 `ICONST_0`、`ICONST_0`、`ICONST_1`，恰 1 個 `Rand.NextBool(I)Z` 後接 `IFEQ` 跳到 `addBlood` 下一條，內 0 個 `IsoPlayer.syncVisuals`；原版 `BodyDamage.Update()V` 恰 1 個 `isGodMod`、1 個 `getNumPartsBleeding`（全 class 也恰 1 個，順序為 `ALOAD 0` → `getNumPartsBleeding` → `ICONST_2` → `IMUL`，位在 `isGodMod` 之後、`DamageUpdate` 迴圈之前）、1 個 `BodyPart.DamageUpdate` 與 1 個 `calculateOverallHealth`（順序為 `DamageUpdate` → `IINC` → `GOTO` → `ALOAD 0` → `calculateOverallHealth`），內 0 個 `syncVisuals`；全 jar 呼叫 `BodyPart.DamageUpdate` 的只有 `BodyDamage.Update`（任一變紅代表官方可能已改，先重估撤刀）。SHA 鎖（配負對照）：`BodyPart.DamageUpdate()V`、`BodyDamage.Update()V`、`BodyDamage.getNumPartsBleeding()I`、`BodyDamage.calculateOverallHealth()V`、`IsoGameCharacter.addBlood(BloodBodyPartType;ZZZ)V`（三個 `syncVisuals` 沿用 `FALL_DIRT_LOCKED`）。手術後 `DamageUpdate` 只換 `addBlood`、`Update` 只換 `getNumPartsBleeding` 與 `calculateOverallHealth`、兩 class 其餘方法不變、整個 `BodyDamage` class 裡 `BleedBloodSync.getNumPartsBleeding` 與 `calculateOverallHealth` 各恰 1 個。helper 契約：`getNumPartsBleeding` 沒有 try，實際指令恰為 `ACONST_NULL` → `PUTSTATIC pending` → `ALOAD 0` → 原版 `getNumPartsBleeding` → `IRETURN`（配 2 條各自獨立的負對照：拿掉入口清除、把 `ACONST_NULL` 換成非 null 值並保留指令數與 `PUTSTATIC` 位置）；`addBlood` 沒有 try、恰 1 次原版呼叫、0 個 `syncVisuals`；`arm` 檢查 `INSTANCEOF IsoAnimal` 與 `GETFIELD onlineId` 並寫入 `pending`；`calculateOverallHealth` 沒有 try、順序為 `GETSTATIC pending` → `ACONST_NULL`／`PUTSTATIC pending`（清除）→ 原版呼叫 → `request`（配 4 條各自獨立的負對照：把清除搬到原版呼叫之後、把 `request` 搬到原版呼叫之前、把 `ACONST_NULL` 換成非 null 值並保留指令數與 `PUTSTATIC` 位置、拿掉 `PUTSTATIC`）；`request` 恰 1 次 `FallDirtSync.allowRate(J)Z` 且在唯一的、位於 try 內的 `syncVisuals` 之前，catch 呼叫 `logAnomaly`；`logAnomaly` 以 `anomalyLogged` 放行首次 `anomaly`、其後經 `lineDue` 共用閘；日誌 handler 型別鎖（配 `logAnomaly` 放寬成 `Throwable`、`announce` 拿掉 try 兩個負對照）。
- `BleedBloodSyncTest`（`build.ps1` `[9zzzb/10]` 的 on、off、logthrow 三個 JVM）：把 jar 原版與手術後的 `BodyPart.DamageUpdate()V` 各搬成 nestmate static 方法、換掉 139 個外部呼叫、`addBlood` 不換由 `RecordingPlayer` 虛擬分派記錄；`BodyDamage` 填 17 個空 `BodyPart` 跑真 `calculateOverallHealth()` 與 `getNumPartsBleeding()`。涵蓋全部案例：原版中加血在健康計算後零同步；on 加血點不送、補送點算完血量後恰 1 次同步、再補送不送；沒中零同步；同一次兩部位都中在健康計算後與原版完整事件比對（off 逐筆相同、on 僅尾端多 1 個 `syncVisuals`）；off 全部同原版且首次生效行恰 1 次；殭屍、真 `IsoAnimal`、`onlineId=-1`、`GameServer.server=false` 同原版且計數不動；記號 A 遇上 B 的 `bd` 不送且清記號；原版 `addBlood` 丟例外原樣外拋且不留記號；第一部位真的命中加血（顯式驗 `pending`）後第二部位 `addBlood` 丟例外，同一幀同人再進入沒命中 `Update` 時入口 `getNumPartsBleeding` 立即清掉殘留記號且補送點不送；`calculateOverallHealth` 丟例外原樣外拋且記號已清；入口 `getNumPartsBleeding` 對有流血部位回傳與原版相同計數並清記號、原版拋例外時原樣外拋且記號已清；日誌閘用滿前 3 行（並驗 `requested` 累加）後第一次 `syncVisuals` 丟 `IllegalStateException` 仍必印第 1 行 `anomaly`，第二次丟 `NoClassDefFoundError` 不外拋且受共用閘抑制，閘重開後照印，丟 `OutOfMemoryError` 外拋；同一秒 12 次得 `requested 10`、`throttled 2` 且用滿後 `FallDirtSync.allowRate` 拒；記錄閘純函式 `lineDue(long)` 前 3 行放、之後差 1 ns 滿 5 分鐘拒、恰滿放；logthrow 首次生效與 `requested` 行都爆掉時照送且 `anomalies` 增加、改丟 `OutOfMemoryError` 外拋。

**部署**：伺服器 agent 包。patched class +2（`BodyPart`、`BodyDamage`）、命中點 +3、helper +1。

**退場**：`-Dmdc.bleedBloodSync=off` 即回原版。官方讓伺服器流血加血同步外觀，或 SmokeCheck 的存在理由／SHA 鎖轉紅時重估。撤刀時刪掉：`PatchConfig` 的 `bleedPart` 與 `bleedBody` 兩個 `ClassPatch`；SmokeCheck 的 `checkBleedBloodSync`、`BLEED_BLOOD_LOCKED`、`bleedEntryFlow`、`bleedFlushFlow` 與註冊；`build.ps1` 的 `$helperEntries` 那一筆與 `[9zzzb/10]`；`BleedBloodSync.java` 與 `BleedBloodSyncTest.java`；並把 W122 文件與 Javadoc 的共用上限說明拿掉。

<a id="2eg"></a>
## 2eg. 本機控制的殭屍爬窗時，客戶端送出快取殘留的 Equip，伺服器可能把送出者的武器卸回背包（W124，client，預設 on；client 包 0.3.14 起，只在標準版與省記憶體版）

**症狀**：42.22 起，客戶端控制的殭屍爬窗時（實機重現的路徑；爬過窗框依程式碼走同一路徑，其他經過 `dropHandItems`／`dropHeavyItems` 的動作也一樣；殭屍手上沒東西也會送），客戶端會替它送一包 `Equip`。這包描述的不是那隻殭屍，而是連線快取裡那個 Equip 封包的殘值：玩家編號是上一次收或送 Equip 時留下的（例如上一包收到的遠端玩家；沒收送過是 -1），兩個手持物 ID 是這個客戶端上一次替本機玩家設的值（沒設過是 -1）。伺服器把編號當成送出者連線上的玩家槽：0–3 以外（4 以上或 -1）時拒收並印 `wrong player connection index` 與 `The packet Equip is not consistent` 兩行（35 人在線的場次，`wrong player connection index` 一行就佔 console 行數的 16.6%；伺服器包用 [log 噪音過濾](#1) 處理這兩行）；槽內沒有玩家時同樣拒收；槽內有玩家時照殘留的手持物 ID 設定他的手：主手 ID 是 -1 或背包裡找不到時，主手的武器卸回背包，伺服器與本人看到的主手都變空、不會有任何錯誤（副手照殘留的副手 ID 另外設；實機重現卸下的那兩輪，殘值兩手都是 -1）；ID 剛好是背包裡的物品時，改成拿那一件。實機重現（42.22.2 與 42.23.0-RC4 原版各兩輪）與 TIS 回報見 [#103343](https://theindiestone.com/forums/topic/103343-42222-dedicated-server-log-spam-wrong-player-connection-index-1-the-packet-equip-is-not-consistent-vanilla-no-mods/?do=findComment&comment=500369)。

**根因**（javap 對 42.22.2 jar）：`IsoGameCharacter.tryPerformDropHeldItem(Predicate)Z`（private，42.22 新增；`dropHandItems`、`dropHeavyItems`、`dropPrimaryHandItem`、`dropSecondaryHandItem` 都經過它）在 `GameClient.client && isLocal()` 時呼叫 `INetworkPacket.send(PacketType.Equip, this)`（offset 24–35），不看角色是不是玩家。`EquipPacket.setData` 只接受單一 `IsoPlayer`，其他參數只印 `EquipPacket.set get invalid arguments` 就返回；`INetworkPacket.send(IConnection, PacketType, Object...)` 接著照樣 `sendToConnection`。封包物件來自連線的 `PacketsCache`，客戶端收包與送包用同一個實例，所以送出的是這個物件先前收或送留下的欄位。Equip 只能描述玩家（`ConnectionPlayer.set` 只收 `IsoPlayer`），非玩家角色沒有合法內容可送。

**手術**：helper `zombie/mdc/HeldItemEquipGuard`；client 包新開 `IsoGameCharacter` 的 ClassPatch（伺服器包另有自己的，兩包隔離），`tryPerformDropHeldItem` 方法內唯一的 `INVOKESTATIC INetworkPacket.send(PacketType, Object[])V`（介面靜態方法）同形改道到 `HeldItemEquipGuard.send`（1 hit，指令長度與堆疊形狀不變，frames 不動）。helper 照 `setData` 的接受條件放行：參數恰為一個 `IsoPlayer` 時照原版呼叫 `INetworkPacket.send`，送出的位元組相同；否則不送。不送的那包在原版也不是這次呼叫的內容，最好的情況只是重複上一包。`IsoAnimal` 繼承 `IsoPlayer`，照原版。client 端另外兩個 Equip 送出口（`updateHandEquips` 對本機玩家、`EquipPacket.processClient` 的回送）不經這裡，不受影響。

**例外與降級**：原版 `send` 不在 try 內，例外照原版。記錄行寫不出來（`RuntimeException`／`LinkageError`）時照常運作；`Error` 照常外拋。

console（第一次擋下時印一行）：

```text
[MinidoracatJavaPatch][HeldItemEquipGuard] blocked an Equip packet for a non-player character (it would carry leftover data from the packet cache)
```

**開關**：`-Dmdc.heldItemEquipGuard=on|off`（`0` 也是 off），預設 on，需重啟遊戲。

**相容版不裝**：PZ_Optimization 也換 `IsoGameCharacter`（它的 `tryPerformDropHeldItem` 在 offset 35 是同一個 send），同一個 class 只能載入一份。改修 `INetworkPacket.send(PacketType, Object[])` 就能放進相容版，代價是每個客戶端封包多過一個判斷，目前不做。

**守門與驗證**：
- SmokeCheck（標準版、省記憶體版）：原版 `tryPerformDropHeldItem`、`EquipPacket.setData`、兩個 `INetworkPacket.send` 多載的本體 SHA 鎖（各配負對照）；`tryPerformDropHeldItem` 恰讀一次 `PacketType.Equip`、恰一個 send、沒有 `instanceof IsoPlayer`；全 jar 讀 `PacketType.Equip` 的方法與次數普查（多一個送出口就轉紅，含負對照）；手術後方法除那一行外 methodText 相同，`IsoGameCharacter` 其餘方法不變；helper 恰呼叫一次原版 send 且不在 try 內，記錄的 handler 型別鎖（含負對照）。LoadCheck 核對 helper 簽名。
- `HeldItemEquipGuardBehaviorTest`（`build-client.ps1` 標準版與省記憶體版各跑 on、off 兩個 JVM，`-Xverify:all`）：連線換成替身，`getPacket` 回一個塞了殘留值（玩家編號 2、主手物品 7）的真 `EquipPacket`，在 `endPacket` 擷取位元組。原版傳殭屍送出一包、內容就是殘留值；on 傳殭屍零封包；兩個模式傳本機玩家都與原版逐位相同；off 傳殭屍與原版相同（原版負對照）。

**部署**：client 包 0.3.14 起的標準版與省記憶體版。patched class +1（`IsoGameCharacter`）、命中點 +1、helper +1。

**退場**：`-Dmdc.heldItemEquipGuard=off` 即回原版。官方在 `tryPerformDropHeldItem` 或 `setData` 擋下非玩家角色，或 SmokeCheck 的 SHA 鎖、普查轉紅時重估。撤刀時刪掉：`PatchConfig.client` 的 `IsoGameCharacter` ClassPatch 與 `clientCompat` 說明裡的 W124；SmokeCheck 的 `heldItemEquipChecks`、`equipReaders`、四個 SHA 常數與註冊；LoadCheck 的簽名檢查；`build-client.ps1` 的 W124 測試；`HeldItemEquipGuard.java` 與 `HeldItemEquipGuardBehaviorTest.java`。

---

<a id="2eh"></a>
## 2eh. 公開伺服器清單的週期查詢（W125，專服，預設 on）

42.23.0 的 `GameServer.main` 在 4814 呼叫 `PublicServerUtil.update`。原版到期後在主線執行 `init`，連線逾時 3 秒不代表 DNS 或整份回覆有期限。W125 在 `update` 讀 `updateTick`（7）時收件，只改道這裡的 `init`（20）。啟服時的 `init`／`insertOrUpdate`（2734／2737）、玩家數更新、註冊時的本機位址查詢及設定檔寫入都不改。

- 主線沿用原版的嚴格到期比較、記時、名稱與描述清理及公開資格。`ListingQuery` 的 daemon 只抓 `serverVar`，不讀寫遊戲狀態。主線確認工人已退出、服別、主執行緒、選項、名稱、描述、IP、時間戳與週期仍相符後才解析，符合資格才走原版註冊。收件當幀不再使用舊的經過時間派工。週期查詢的 `[W125]` 錯誤會區分名稱解析失敗、連線逾時與讀取逾時。
- `ServerMap.QueueQuit`、`QueuedQuit` 與 `init(IsoMetaGrid)` 作廢舊請求。`BooleanConfigOption.setValue` 只對在途的公開或清單偵錯開關設為關閉時作廢，即使同一幀又開啟也不回填。關機不等工人，重啟不繼承舊回覆。
- 連線及單次讀取各限 3,000 ms，回覆最多 16 KiB。送出到主線收件滿 5,000 ms 即捨棄這一輪：不套用、不註冊；主線自己停頓 5 秒以上才收件時，準時到的回覆也一樣捨棄。這不是強制取消 DNS。若工人仍在，記一次 `[W125]` 逾期訊息，不排隊也不另開工人，直到它退出才允許下一次到期查詢；工人退出時帶著錯誤，就補記一行原因並加上 `; reply expired`。回覆沒逾期、查詢也沒出錯，但主線核對時服別、選項、名稱、描述、IP、時間戳或週期已經變了，記 `[W125] discarded stale listing reply` 後捨棄；查詢出錯時照常記錯誤原因。逾時或失敗的那一輪不註冊，連續失敗時伺服器可能暫時不在公開清單上，下一輪成功才回來。
- 非除錯 `DebugLog-server` 的 `LOG / General`：同次啟動、同一 `[W125] periodic seq=7` 的 `start` 表示開始查詢，`applied` 表示主線已有效套用並獲允許，仍可能略過註冊。`result http=200 ack=1` 才是完整註冊收到肯定回覆。`http=100` 至 `599` 表示讀到 HTTP 狀態；`http=0` 或缺少結果不能判定有沒有送出。`ack=0` 只代表沒有肯定回覆。回覆可能亂序，只有失敗之後才 `start` 的新工作可按上述順序證明相應階段恢復。首啟同步、人數更新、關閉修補都不產生這組訊號。清單是否仍列名要另查同模式的新鮮清單。
- 只把關聯傳給 `callUrl`（13）建立的原版完整註冊工作。`readResponse`（1）沿用原本讀取的狀態碼；`lambda$callUrl$0`（48）沿用 HTTP 200 分支對去除頭尾空白後的 `SUCCESS` 精確比較，兩處均確認 200 才肯定。不重讀、不另發請求，保留原版警告。`[W125] periodic` 行不記網址、位址或回覆內容；查詢失敗的 `[W125]` 錯誤行照遊戲慣例附上例外，例外訊息可能含主機名稱或回覆欄位的值。記錄行寫不出來（`RuntimeException`／`LinkageError`）時照常運作。
- `SmokeCheck` 核對原版方法指紋與改動後指令，另外核對四項：全 jar 只有 `GameServer.main` 呼叫 `PublicServerUtil.update` 一次；每個改道點在原版方法裡恰好出現一次；`BooleanConfigOption` 的子類都不覆寫 `setValue`／`parse`／`setValueFromObject`／`resetToDefault`；三個 patched class 沒改的方法與原版逐指令相同。`patcher/tests-listing/run.ps1` 用簽章 jar、記憶體端點及解析器，比較原版、agent 關與開；目標 tick 100 ms、W15 門檻 2,000 ms，注入 3,250 ms 解析延遲時要求主線至少推進 25 tick，且原版及關閉組須重現停頓；on 另測 5,350 ms 後才解析失敗時要記下原因，以及收件前改了 IP、名稱、描述時要記下捨棄；改了 IP 而解析也失敗時，只記失敗原因。這不是網際網路或整服效能測試。
- 實機：2026-12-19 在 Linux 容器內的完整專服（42.23.0 同一顆遊戲 jar、遊戲自帶的 Zulu 25.0.5.1、98 個 patched class）on、off 各跑一輪。週期縮成 6,000／2,000 ms，只連程序內的假清單，0 玩家。on：3,250 ms 慢查詢期間主迴圈照走 32 個 tick，相鄰 tick 最大間隔 103.97 ms；5 次 `start`、3 次 `result http=200 ack=1`、1 次讀取逾時後下一輪恢復；在途時關服，查詢在 3,414 ms 收尾。off：同一段 0 個 tick，停頓 3,252.54 ms。真的清單後端、自然週期、有玩家的負載沒有驗。

**開關**：`-Dmdc.listingQuery=on|off`，預設 on，需重啟。只有 `off`（不分大小寫）與 `0` 會關閉，寫 `false` 仍是 on。

**部署**：伺服器 agent 包。patched class +2（`BooleanConfigOption`、`PublicServerUtil`；`ServerMap` 原本就有 W15 的 ClassPatch）、命中點 +9、helper +5（`ListingQuery` 與四個 nested class）。

**退場**：`-Dmdc.listingQuery=off` 重啟即回原版同步路徑。官方把週期查詢移出主線，或 SmokeCheck 的 SHA 鎖、前提轉紅時重估。撤刀時刪掉：`PatchConfig` 的 `BooleanConfigOption` 與 `PublicServerUtil` 兩個 ClassPatch，以及 `ServerMap` ClassPatch 裡 W125 的三個方法（`QueueQuit`、`QueuedQuit`、`init`），`ServerMap` 本身留給 W15；SmokeCheck 的 `checkListingQuery`、`checkNoBooleanOptionOverrides` 與註冊；`build.ps1` 的 5 筆 helper 與 `[9-W125/10]`；`patcher/tests-listing/`；`ListingQuery.java`。

---

<a id="2ei"></a>
## 2ei. 伺服器分析器變體（server-profiler、server-profiler-only，自己建置，不在正式包）

DevProfiler 在客戶端分得出哪個 MOD 的哪個檔案吃掉多少 Lua 時間；原版 GameProfiler 在專服只分得出事件。這個變體把同一個 Lua 入口採樣器帶到專服，由服主從主控台或 RCON 開錄，錄製檔留在伺服器本機。有兩種：預設的 `server-profiler` 是正式包的全部修補再加分析器，用來在測試服量「有修補」的成本；`-ProfilerOnly` 的 `server-profiler-only` 只有分析器，沒有任何修補，用來量原版伺服器，或在不想裝本包其他修補的伺服器上看 MOD 成本。它是另外建置的 agent，正式包（`build.ps1` 的 `dist/`、`PatchConfig.all()`）內容與預設行為都不變。

- **只有分析器的建置**：`build-server-profiler.ps1 -ProfilerOnly`，只要 `work/projectzomboid.jar`，不必先跑 `build.ps1`，產出 `dist-server-profiler-only/`（檔案、安裝與換回的做法和下一條相同，版本是 `<commit>+profiler-only`）。腳本斷言手術過的 class 正好兩個（`GameServer` 1 處、`LuaCaller` 15 處）、helper 只有分析器的，沒有任何修補、PatchInfo 橫幅或 Lua bridge。
- **預設變體的建置**：先跑 `build.ps1`，再跑 `build-server-profiler.ps1`，產出 `dist-server-profiler/`（`mdc-javapatch-agent.jar`、`agent-manifest.txt`、`manifest.txt`、`install.sh`、`uninstall.sh`、`manage-server.sh`、`mdc-i18n-server.tsv`，檔名與正式包相同；把資料夾裡的檔案（不含 `java/`）複製到伺服器上一個獨立資料夾，在那裡執行 `bash manage-server.sh` 就是正式包的同一個選單（目標伺服器照 `PZ_SERVERFILES`，預設 `/home/pzserver/serverfiles`，選單的「伺服器：」那一行會顯示），選「安裝或更新」裝的是分析器版，換回正式包就在正式包的資料夾再選一次；也可以直接跑其中的 `install.sh`；§3 開機驗證的 patched 數以 `dist-server-profiler/agent-manifest.txt` 為準，比正式包多 1）。版本字串是 `<commit>+profiler`，PatchInfo 橫幅與錄製檔的 `metadata.json` 一看就知道不是正式包。腳本拿 `dist/manifest.txt` 逐 class 比對：除了 PatchInfo 與 GameServer（多 1 個命中點），其他手術 class 與 helper 都要和正式包逐位相同，多出的只能是 `LuaCaller` 和分析器 helper（`MdcProfiler`、`MdcProfilerJfr` 與它們的 nested class、`MdcProfilerHooks`、`MdcProfileCommand`、`MdcPatchBuildInfo`），不符就停。
- **手術**（`PatchConfig.serverProfiler()`；`serverProfilerOnly()` 只有下面兩處）：`all()` 的全部手術，加兩處。(1) `GameServer.handleServerCommand(String,UdpConnection)` 唯一的 `CommandBase.findCommandCls`（42.23.0 javap offset 36，全 class 只有這一處）同形改道 `MdcProfileCommand.findCommandCls`：輸入以 `mdcprofile` 整個字開頭（不分大小寫）時回 `MdcProfileCommand`，其餘照原版查表。這一刀掛在 `all()` 既有的 GameServer ClassPatch 上，因為同一個 class 只能有一個 ClassPatch。(2) `LuaCaller` 15 個 Java→VM 呼叫站，與 client 包 profiler 模組同一份（`PatchConfig.luaEntries()`）。client core 的 `LuaManager$Exposer`、`Core.ResetLua`、`Core.EndFrameUI` 不裝：伺服器不註冊 Lua bridge，伺服器端的 MOD 沒有辦法開錄。這是 `client*()` 的 class 不進 server manifest 這條規則唯一的例外，只在這個變體。
- **指令**：`mdcprofile start <秒 1–300> [filter]`、`mdcprofile stop`、`mdcprofile status`。只有主控台與 RCON 能執行，條件是 connection 為 null、在主執行緒、`GameServer.server`、沒有 `CoopSlave`。其他來源一律拿到和原版逐字相同的 `Unknown command <輸入>`，不開錄，伺服器 log 記一行 `[MinidoracatJavaPatch][Profiler] rejected #n player=…|thread=… input=…`（每次開服前 20 筆，之後只計數，`status` 的 `rejected=` 是總數）：遊戲內的 `/mdcprofile`（含管理員與 coop host）、Discord 指令頻道（它在 Discord 執行緒呼叫 `GameServer.rcon`，connection 同樣是 null）、coop 子行程（host 端的 Lua 能經 `CoopMaster.sendMessage` 寫進伺服器主控台）。`help` 列不到這個指令。回覆只有狀態欄位（state、observed、captureId、已錄與剩餘秒數、dropped、error、輸出目錄），逐來源的資料只寫進伺服器本機的錄製檔，不經 RCON 回覆過網路；`start` 另回 `startMs`（主執行緒上開錄花的時間，含 JFR 第一次初始化）。快取目錄所在磁碟可用空間不到 1 GiB 時不開錄（`code="low-disk"`）。
- **錄製檔**：與 client 相同，`<快取目錄>/Lua/MinidoracatDevProfiler/captures/<id>/` 的 `summary.csv`、`engine.csv`、`capture.jfr`、`metadata.json`（`side=server`），本 repo 的[離線工具](../tools/devprofiler/README.zh-TW.md)可以直接讀。採樣器、上限（1–300 秒、2048 個來源（0.3.17 以前 512）、每份 JFR 最多 64 MB）與 client 同一份程式碼，沒有自動清理舊錄製；開錄失敗時刪掉剛建的空資料夾。新 helper 的 bytecode 不呼叫任何網路 API：`javap -c` 列出的 `zombie/network`、`zombie/core/raknet` 參照只有讀 `GameServer.server`、`GameServer.mainThread`、`GameClient.client`、`CoopSlave.instance` 與被拒時的 `UdpConnection.getUserName`。
- **引擎熱點摘要**（client 與伺服器同一份程式碼，0.3.18 起）：錄完後在背景讀剛寫好的 `capture.jfr`，統計遊戲主執行緒在錄製時間內的 `jdk.ExecutionSample`，寫成 `engine.csv`（`method,self_samples,total_samples`，最多 100 列：自身樣本前 50 與含子呼叫前 50 的聯集，再依自身樣本補滿）。`metadata.json` 記 `engineStatus`（`ok`／`no_samples`／`error`）、樣本數、沒有堆疊與堆疊被截斷的數目、不同方法總數。這一步失敗只影響引擎摘要，Lua 的結果照樣完整；解析前會先存一份 `engineStatus=error`、`engineError=unavailable` 的 `metadata.json`，解析到一半遊戲就關掉時留下的是這一份。300 秒、9 條執行緒全忙的錄製（JFR 7.8 MB）實測寫檔 0.6 秒、解析 0.9 秒，都不在遊戲執行緒上。
- **`capture.jfr` 只開五種 Java 事件**（client 與伺服器同一份程式碼，0.3.20 起）：`jdk.ExecutionSample`、`jdk.GarbageCollection`、`jdk.GCPhasePause`、`jdk.RetransformClasses`、`jdk.SafepointBegin`，加上自己的 `Minidoracat.LuaSourceAggregate`；引擎摘要與離線工具只用這些，其他登記過的事件（含別的 MOD 帶進來的）這次錄製都不要求。同一個程式裡若另有別份 JFR 錄製在跑，JDK 會把那一份要的事件也寫進同一個檔（JDK 25 實測：旁邊開一份 default 錄製，檔案裡就有 51 種事件，含環境變數與行程清單），所以 `capture.jfr` 一律不要直接公開。0.3.19 以前用 JDK 的 default 設定，檔案大一倍以上，還含環境變數、啟動參數與行程清單。
- **第一次開錄的停頓**（0.3.20 起）：JFR 第一次啟動、自訂事件第一次登記，各要停住整個程式改寫一次類別。client 在 `MdcPatchRuntime` 檢查通過、裝了 profiler 模組而且不是伺服器時，用背景執行緒 `MdcProfiler-warmup` 先空錄一次做掉（只錄在記憶體：JFR 開不了暫存檔時會直接結束整個程式），console 有 `[MinidoracatDevProfiler] engine recorder ready in N ms`；做不成只印一行，遊戲照常，第一次開錄照舊停一下。伺服器的兩種變體不做，第一次開錄照舊停在主執行緒。`MdcProfilerWarmUpTest` 另開 JVM，從 `-Xlog:safepoint` 數類別改寫：沒暖過的對照要數得到，暖過的第一次開錄與停錄要是 0 次；另一個 JVM 的暫存資料夾故意弄成開不了檔，暖機後程式要還在。
- **記帳不上鎖**（0.3.20 起，client 與伺服器同一份程式碼）：錄製時每條執行緒記自己的帳，認得的來源從進去到返回都不拿鎖（剛好撞上停錄的那一次除外），遊戲主執行緒也不必每次去查自己是哪一條；這條執行緒第一次看到的來源、第一次出現的執行緒、具名區段的開頭（和忘了配對時的回收）、認不出來源或超過上限的呼叫才上鎖。停錄時先關門，再等每條執行緒把手上那一筆寫完（等的時間不算進錄製長度），才把各條的帳加起來：關門前返回的整筆算進去，還沒返回的算 `unfinished`（按停止的那條執行緒、到期時開錄的那條不算，被篩掉的來源也不算），關門後的整筆不算；剛好在關門那一刻要進去、Lua 還沒開始跑的那一次，收尾數到了就算 `unfinished`，沒數到就當成關門後的。正在寫的那條剛好被系統換下去超過一秒，就照樣收尾並在 `error` 寫 `sampler-error: a thread was still writing its last call.`，那一輪不算完整。錄製中拿的排行是各條執行緒當下的合計，還在寫的那一筆可能只看到一半；停錄後的（沒有上面那個 `error`）才一筆不差。`MdcProfilerRaceTest`：一條不停地進出、另一條在隨機的時刻按停止，每一輪的次數與沒返回的都要和按下前後數到的對得上，放進去的入口不是記了就是算 `unfinished`；四條同時在寫、忘了配對的具名區段正在回收時按停止也一樣；另驗亂數順序叫不會記到別的來源、執行緒與來源的上限、寫到一半卡住的執行緒、上一輪晚返回的呼叫，以及結束的錄製不留 Lua 程式。
- **每次呼叫讀的時鐘**（0.3.20 起）：玩家端讀 Java 內建錄製器自己的計數器（`jdk.jfr.internal.event.EventConfiguration.timestamp`），它不像 `System.nanoTime` 每次都換算成奈秒，一次少約 4 奈秒，一次呼叫要讀兩次。這個套件要等自訂事件登記過才開放給我們：暖機時登記完就試讀，順便量好一格多長（隔 50 毫秒對一次兩個時鐘，連對兩段，每次都對得夠緊、兩段走得一樣快才信）。一格多長看電腦：Java 認得出處理器有固定速率的計數器、處理器名稱裡又寫著幾 GHz 時（像 `Intel(R) Core(TM) i7-9700K CPU @ 3.60GHz`），直接讀處理器的計數器，一格不到 1 奈秒；沒加啟動參數時，其他情況讀作業系統的，測試機和建置機都是這種，一格 100 奈秒（JDK 25 的 `rdtsc_x86.cpp`：認得出時頻率只從名稱取，取不到就不用處理器的）。寫檔和快照時每個數字各自換算成整數奈秒，「最久」往上取、但不超過總計：四捨五入會讓總計比「次數 × 最久」還大，介面和比較工具會把整份當成壞資料。第一次用到時還拿不到（伺服器不暖機、還沒暖好就按了錄製、換了 Java），或試讀不對（丟錯、沒在走、兩段不一樣快），這個程式就一直讀 `System.nanoTime`：每次呼叫多花幾奈秒，記的東西一樣。累計時用計數器自己的單位，寫檔和顯示時才換成毫秒。`MdcProfilerFrameTest` 與 `MdcProfilerBehaviorTest` 用暖好的時鐘跑，單次時間要和裡面空轉的、外面另外量的對得上；`MdcProfilerWarmUpTest` 確認暖好的用得到它、沒暖的退回 `System.nanoTime`。
- **`thrown` 欄**（0.3.20 起，client 與伺服器同一份程式碼）：這一列有幾次呼叫執行中出過錯，一次呼叫最多記 1。Kahlua 把多數錯誤變成回傳值、不往外丟，所以看 `KahluaThread.errorCount` 在這次呼叫前後有沒有增加，扣掉子入口裡增加的；MOD 自己用 pcall 接住的，引擎有記下來就算（pcall 直接叫 Java 函式而失敗的，有些引擎不記，例如 `pcall(error, "x")`，這裡也數不到）。這個計數整個程式共用，同一輪有第二條執行緒跑過 Lua 之後就分不出是誰的，只數往外丟的；開錄前就進了 Lua、到停錄都沒再進的執行緒看不到，它出的錯可能記到當時正在跑的那一列。0.3.19 以前只數往外丟的例外，多半是 0，新舊兩份不能比這一欄。
- **最長的五幀**（只有 client 包的 profiler 模組，0.3.18 起；伺服器的兩種變體沒有這個掛點，三個欄位整組不出現）：結案後的詳細 snapshot（`limit` 大於 1）與 `metadata.json` 多三個欄位，錄製中與 `snapshot(1)` 不帶。`frames`＝完整的幀數，`frameSeconds`＝這些幀的總秒數，`stalls`＝最長的五幀（不足五幀就列實際筆數），由長到短。
  - **一幀怎麼算**：`GameWindow.frameStep()V` 唯一的 `FPSTracking.frameStep()J`（42.23.0 javap offset 32，在 `logic` 之前，後接 `POP2`）同形改道 `MdcProfilerHooks.frameStep`：原方法照跑一次、回傳值與例外原樣，成功返回才記一個時間點，相鄰兩個時間點之間算一幀。量的是遊戲主執行緒兩幀開頭的間隔，含限幀與等待，不是螢幕實際停格的時間。開錄到第一個時間點、最後一個時間點到停錄都不是完整的一幀，不列。
  - **每筆的欄位**：`atSeconds`（這幀從開錄後第幾秒開始）、`ms`（幀長）、`luaMs`（這幀裡遊戲主執行緒上有收錄的來源，自身時間合計）、`sourceRow`／`selfMs`／`calls`（這幀自身時間最多的來源，與它在這幀的自身毫秒、次數）、`maxRow`／`maxMs`（這幀單次最久的來源，與那一次含子呼叫的毫秒）。`sourceRow` 與 `maxRow` 是 `summary.csv` 的資料列序號，從 1 起算、不含表頭：同檔同行同名的兩個函式是不同的列，不能用字串找。
  - **寧可少報**：開錄時有填篩選、錄製有缺漏（`dropped` 大於 0），或遊戲主執行緒上有還沒返回的呼叫、還沒關的具名區段跨過某一幀的開頭時，這一輪只留 `atSeconds` 與 `ms`。這幀沒有收錄到任何來源時 `luaMs` 是 0，不帶來源欄位。中途換了遊戲主執行緒、或別的執行緒打到掛點時，三個欄位整組不出現。
  - **不能這樣讀**：`ms` 減掉 `luaMs` 不等於引擎花的時間，沒量到的 Lua、別的執行緒與等待都在裡面。五筆也看不出停頓多常發生。
  - **檢查**：`MdcProfilerFrameTest`（真 Kahlua、真時鐘，`build-client.ps1` 另以 jar 原版的 `GameWindow` 跑負對照）與 `ClientModuleCheck` 的掛點語境、呼叫者清冊。
- **平常就在看**（只有 client 包的 profiler 模組，0.3.20 起）：不必開錄就答得出「剛才卡的那一下是誰」和「最近一分鐘誰最吃效能」。Lua 叫 `mdcProfilerWatch("on")`（或 `"view"` 拿快照、`"clear"` 清掉前面的）之後，背景執行緒 `MdcProfiler-watch` 每 3～5 毫秒看一眼遊戲主執行緒跑到哪一行 Lua。它的優先權設最高，核心被占滿時也要準時醒：晚醒的話，醒來多半是主執行緒閒下來的時候，忙的那段會少算。
  - **看到的怎麼算**：最裡面的 MOD 函式；一支 MOD 函式都沒有就是最裡面的原版函式；協程裡找不到就往叫它的那一層找。在跑哪支（或沒在跑 Lua）以讀到堆疊最底下那一格的那一刻為準，再把上面各層抄下來，抄完才查名字；那支跑完了就不再抄。整疊讀完要一兩微秒，很多 MOD 函式只跑幾微秒，讀完才認的話短的會漏掉（離線用跑多久都知道的函式核對，2.6 微秒的只算到 8～36%、5.4 微秒的 25～86%；現在的差距都在抽樣本身的起伏內）。MOD 呼叫引擎、引擎再叫別的 MOD 時，裡面那支每次少算約 0.4 微秒，算給外面那支。從上一眼（或這一幀開頭）到這一眼的時間算給這一支；看兩眼相隔（從上一眼開始讀到這一眼讀完）超過 20 毫秒就算沒看到，剛好跨過一幀的交界時兩幀都算沒看到。看的當下換了一幀，那一眼不算；別條執行緒在跑 Lua 時，主執行緒當作沒在跑 Lua。Lua 的尾呼叫（`return f()`）會用 f 蓋掉原本那支的堆疊，看得到的只有 f，時間就算 f 的；錄製不受影響，照算在被叫到的那支。這是抽樣不是計時，不掛在 Lua 呼叫上，也不寫檔。
  - **主執行緒的成本**：每幀開頭在 `MdcProfilerHooks.frameStep` 多記一個時間，沒有鎖、不等旁觀執行緒。看引擎在做什麼時要拿一次它的 Java 堆疊，那一下它會停：離線小程式量，中位 0.03 毫秒、九成在 0.07 毫秒內（堆疊 20～120 層）；沒在跑 Lua 時每 250 毫秒最多一次，慢的那一幀最多 10 次、相隔 8 毫秒以上。整理快照在旁觀執行緒自己做，每 0.9 秒一次：離線量，25 個 MOD 約 0.12 毫秒、200 個 MOD 約 0.6 毫秒。
  - **什麼算卡頓**：一幀 50 毫秒以上、是平常（每幀往中位數靠 1/32）的 2.5 倍以上，設了幀數上限時還要超過該有長度的 1.5 倍；進遊戲後的前 120 幀只用來認識平常多久。相隔不到一秒的合成一次，最多留 50 次。超過 5 秒的，要看到一半以上才留（電腦睡眠或視窗被系統停住不是遊戲卡）。停在遊戲的 Lua 除錯器裡的那一幀不算；遊戲中開了除錯工具（不在 `IngameState`）的那段不看，回來接著看。
  - **寧可說不知道**：一半以上沒看到＝`unknown`；一個來源占一半以上、第二名不超過它的一半＝`mod` 或 `vanilla`；Lua 占一半以上但分不出是誰＝`several`（列前三名）；沒看到的那段全算 Lua 也不到一半＝`game`，到了一半就還是 `unknown`。指名時 `modMs` 是整個 MOD 用掉的，`spotMs` 是其中停在寫出來的那一行的；`seenMs` 是看到了多少；跑過的行太多、被擠掉的加起來可能比留著的還多時，只說是哪個 MOD，不寫在哪一行。`game` 附 `engine`：`map`（堆疊裡有載入地圖的方法）、`gpu`（在 `waitForReady*` 裡等）或最上面的引擎方法。引擎堆疊只在一幀已經超過 35 毫秒與平常的 1.5 倍、又沒在跑 Lua 時才取，每幀最多 10 次、相隔 8 毫秒以上。`gcMs`＝卡住的那幾幀裡停頓式清記憶體的時間（每一眼讀一次累計；可能是前後那幾幀清掉的不算進來，寧可少寫；ZGC 的 `Cycles` 與遊戲同時跑，不算）。
  - **最近一分鐘**：快照另有 `seconds`（真的看到幾秒，最多 60）、`mods`（每個 MOD 平均每秒幾毫秒與它最常停在哪一行，多的在前）和 `phases`（主執行緒的時間各占多少，加起來是 1：`mod`、`vanilla`、`logic` 遊戲運算、`world` 畫世界、`ui` 畫介面、`gpu` 等畫面輸出、`idle` 等下一幀、`other`）。這裡的時間算給被遊戲叫到的那支，和錄製的「自身」同一種算法（只差錄製會把具名區段另列一列），不是上面那個最裡面的 MOD 函式：常被別的 MOD 呼叫的共用模組才不會被放大；原版入口叫到的 MOD 算原版的；看得到在跑 Lua、看不出是誰叫的那一眼不計。一秒一格，滿一分鐘的那一格整格清掉。分析器自己用的不列也不進分母；總覽頁開著時，介面庫 `MinidoracatUIFor42` 的時間也算分析器的。沒在跑 Lua 的部分每 250 毫秒看一次主執行緒堆疊來分類，認不得就是 `other`。快照只在 1.5 秒內有人拿過時才整理，約每秒一次。
  - **生命週期**：一局一份。回主選單或 Lua 重載就整份丟掉，不會留住舊存檔的 Lua 程式；會長大的東西都有上限（一次卡頓 256 行、最近一分鐘 2048 行，滿了就讓時間最少的那一行出去，每個 MOD 的合計照算，被擠掉多少也記著；函式名稱 4096 個）。自己連續出錯 200 眼或遇到 `Error` 就停到下一局，console 印 `[MinidoracatDevProfiler] watch stopped: …`，遊戲與錄製不受影響。專服上直接回 `client-only`，不開執行緒。
  - **開關**：沒有 `-Dmdc.*` 開關；不裝 profiler 模組就完全沒有這條執行緒。
  - **檢查**：`MdcProfilerWatchTest`（真 Kahlua、手撥的時間，另有幾段用真的執行緒）：指名與不指名的分界、兩幀交界、短呼叫（含讀到一半就跑完的，與另一條執行緒真的搶著讀）、鎖幀與慢電腦、睡眠與真的卡住、Lua 除錯器、清記憶體、協程、清空、上限、離開遊戲與除錯工具與 Lua 重載、出錯時錄製照常、最近一分鐘算在誰頭上、兩個 MOD 輪流卡時指名的都指對，以及卸掉的 Lua 真的能被回收。
- **三種數字的分母不同，不能混在一起**：(1) `summary.csv` 是計時，每秒 Lua 毫秒＝全部列的 `exclusive_ms` 加總 ÷ `metadata.json` 的 `durationSeconds`，多條執行緒時加總的是各執行緒的時間；(2) 某個來源的占比，分母是全部列的 `exclusive_ms` 合計，`inclusive_ms` 會互相重疊、不能相加；(3) `engine.csv` 是取樣次數，分母只有 `engineSamples`，不是毫秒、不分 MOD，也不能和 Lua 毫秒換算。
- **已知限制**：錄製中或剛停錄、還在存檔（`state="saving"`，通常一兩秒）時停服不保證留下完整的錄製：JFR 自己的關機 hook 會先停掉 Recording，這個變體不另加 hook，那份錄製的資料夾可能是空的或缺檔，手動刪掉即可；要停服先等 `mdcprofile status` 顯示 `state="complete"`。背景執行緒跑的 Lua 也算進同一個來源那一列，各列是各執行緒合計，不等於主執行緒的耗時。直接寫在 `Events.X.Add(function() … end)` 裡、原本會顯示 `Add` 的函式改顯示登記的事件名（例如 `Events.OnTick`，掛在多個事件時是 `Events.OnTick +2`；有自己名字的函式照舊顯示原名），名稱在開錄那一刻取得，錄製中才登記的照舊顯示 `Add`；它只說明登記在哪些事件，同一個函式掛在兩個事件上時分不開是哪個事件呼叫的；共用同一個函式原型的包裝函式會併成一列（實測 Economy `ECServer.lua:56` 併了 19 個子模組、原版 `SGlobalObjectSystem.lua:275` 併了 12 個子系統），要拆帳得由那個 MOD 改成獨立函式。到期或手動停錄時，遊戲執行緒上還沒返回的那次呼叫不計入統計，也不算資料缺漏；別條執行緒上還沒返回的呼叫才算進 `unfinished`，那份會標成 `complete=false`。
- **檢查**（兩種變體同一套；`-ProfilerOnly` 以「正好兩個 class」代替逐 class 差分，`SmokeCheck` 驗完兩處掛點就結束，`dist/` 不在、缺檔、agent jar 和它的清單對不上，或不是用目前的遊戲 jar 建的時，略過和正式包互換的選單測試並說明原因）：`build-server-profiler.ps1` 依序跑上面的逐 class 差分、`LoadCheck`（`-Xverify:all`，另以 server-profiler mode 驗 `MdcProfilerHooks` 的簽名）、`BytecodeVerify`、`SmokeCheck server-profiler`（兩處新掛點的原版前提、同形改道與指令數；全 jar 對 `handleServerCommand`、`GameServer.rcon`、主控台佇列 `GameServer.consoleCommands` 與 RCON 佇列 `RCONServer.toMain` 的參照逐筆鎖清冊（含別的 descriptor、method reference 與欄位存取，掃描本身另有負對照），遊戲更新多出新的指令來源就停；指令照抄或依賴的原版 `GameServer.handleServerCommand`、`rcon`、`receiveReceiveCommand`、`DiscordBot.receiveMessage`、`CommandBase` 建構子、取出主控台佇列並派送的 `GameServer.main`，以及兩個佇列的放入端（stdin 執行緒、RCON 連線的 `handlePacket`）與 RCON 主執行緒的 `ExecCommand.update` 本體鎖 SHA，各配負對照；再跑正式 server 的全部檢查）、`AgentLoadCheck`（官方簽章 jar 下 armed、`-Dmdc.agent=off`、遊戲 jar 不同時 disarmed）、採樣器既有的 `MdcProfilerBehaviorTest`／`MdcProfilerExportTest`／`MdcProfilerJfrTest`（真 Kahlua 經手術後的 `LuaCaller`），以及 `MdcProfileCommandTest`：variant 走手術後的真 `handleServerCommand`，驗主控台開錄、狀態、重複開錄被拒、停止、錄製檔 `side=server` 且 complete，遊戲內管理員、coop host、非主執行緒、coop 子行程、非專服與 `mdcprofilex` 都回原版那句且不開錄，拒絕記錄只寫前 20 筆；lowdisk 把門檻調到最大驗拒絕（旗標只能調高，低於 1 GiB 不採用）；logthrow 讓 DebugLog 一寫就丟例外，start／stop 照樣生效並回實際結果，指令出錯轉成 `mdcprofile failed` 回覆，`OutOfMemoryError` 從指令、回覆記錄與拒絕記錄都照常外拋；variant 另驗開錄後有樣本時回覆仍不含來源、錄製檔有；vanilla 是 jar 原版的負對照（同一句是 Unknown command）。最後用 `patcher/tests/install-roundtrip.sh`（`MDC_DIST_DIR` 指到 `dist-server-profiler`）在暫存 serverfiles 上跑兩輪變體自己的 `install.sh`／`uninstall.sh`，`patcher/tests/variant-menu-smoke.sh` 用變體資料夾的選單首次安裝、和正式包互換、看狀態、停用。Linux 啟動閘（`run-with-pfguard.sh`）不在這支腳本裡，2026-12-22 另外用兩種變體手動跑過（真的 agent jar、遊戲 jar 與遊戲 JRE，遊戲主程式換成只印 Java 版本的替身）：兩種都 `ARMED`，agent jar 多一個 byte 時 `DISARMED`、以原版啟動。
- **實機**（2026-12-20，9950X3D，42.23.0，no-Steam 專服 10 幀/秒、無殭屍、1 個客戶端、家族 21 MOD；家族 E2E 情境 `server-profiler-mp`）：遊戲內 admin 送 `/mdcprofile start 30` 收到逐字 `Unknown command mdcprofile start 30`、log `rejected #1`、沒有錄製檔；RCON 與主控台的 start／status／stop 都正常，`help` 不列這個指令。成本三組交錯各 5 輪（A＝正式包、B＝變體沒錄、C＝變體錄製中），伺服器每幀耗時合計的中位數：閒置 27.16／27.34／28.58 ms/s，載入段 99.15／93.26／102.51 ms/s（A 的範圍 93.3–130.6），穩定段 16.08／16.67／17.01 ms/s。載入段三組的工作量不一樣（`OnObjectAboutToBeRemoved` 有 4 輪約 28.1 萬次、其他 11 輪約 30.7 萬次，B 有 3 輪是輕的），所以改用每個 Lua 事件入口的成本比：A 1.831、B 1.823、C 2.000 µs。裝了沒錄和正式包的差異小於 0.4 ms/s；錄製中閒置與穩定段多約 0.3–1.4 ms/s，載入段每個入口多約 0.13–0.18 µs，每秒 1.59 萬個入口時約 2–3 ms/s。對客戶端的送出量（`stats network all`）三組中位數 1.87／1.84／1.87 MB。第一次開錄在主執行緒花 128 ms（8 次開服中位數，118–147；JFR 初始化），之後 9.6 ms；要避開就在離峰先打一次 `mdcprofile start 1`。手動停止 8/8、到期收尾 2/2 寫出 `complete=true`；錄製中 RCON `quit` 留下 0 個檔（見已知限制）；寫檔失敗時 `state="error"`、遊戲照常、可以再錄；`DISARMED` 與原版都回 Unknown command。`OnClientCommand` 的處理函式也有計到（GameProfiler 在幀外量不到）。
- **0.3.18 兩種變體的長錄**（2026-12-22，Linux 容器 6 核、42.23.0、no-Steam 專服、170 個 MOD、1 個客戶端，錄製中玩家每 28 秒換一個位置，每組一輪 300 秒）：完整變體 302 列、19.46 ms/s、引擎取樣 747 筆；只有分析器的變體 307 列、18.39 ms/s、709 筆；同一輪客戶端 571 列（512 的舊上限會漏）、809 ms/s、14,437 筆。三份都 `dropped=0`、`complete=true`。每組只有一輪，兩種變體的差不能當成修補的成本。停錄後在背景寫 JFR 花 40–56 ms、整理引擎熱點花 132–375 ms；這台第一次開錄在主執行緒花 246–378 ms（3 次開服）。

**開關**：沒有 `-Dmdc.*` 開關，不要就改裝正式包；`-Dmdc.agent=off` 整包回原版。

**退場**：刪 `build-server-profiler.ps1`、`PatchConfig` 的 `serverProfiler()`／`serverProfilerOnly()`／`profileCommand()`、`Patcher` 的 `server-profiler`／`server-profiler-only` mode、`SmokeCheck`／`ClientModuleCheck` 的 `server-profiler` 分支、`patcher/game-server-profiler/`、`patcher/tests-server-profiler/`、`.gitignore` 的 `dist-server-profiler/` 與 `dist-server-profiler-only/`、`docs/catalog.md`／`docs/catalog.en.md` 的變體說明、`patcher/tests/variant-menu-smoke.sh`；`install-roundtrip.sh` 的 `MDC_DIST_DIR` 沒有其他變體要測就一起拿掉。正式包不受影響。

---

<a id="2ej"></a>
## 2ej. 旁邊的車有超過 10 顆燈時，另一台車的大燈全暗或明滅（W126，client，無獨立開關；client 包 0.3.19 起，只在標準版與省記憶體版）

**症狀**：開著大燈，車頭前的地面卻一片黑，或是忽亮忽暗；引擎記的大燈狀態一直是開著。條件是附近載入了一台超過 10 顆燈的車，而且它的車輛編號剛好比你的車小 1。這種車來自 MOD，例如 `Base.ATA_VanDeRumbaGardenia` 有 12 顆：前後大燈 4 顆、車頂燈 4 顆，加上 4 顆從來不亮的內部燈。把那台車移走就恢復。

**根因**（javap 對 42.23.0 jar）：`LightingJNI.checkLights()V` 每次光照更新走過每一台車的每一顆燈，光源編號是 `4096 + vehicleId * 10 + 第幾顆`（offset 1543–1558），再交給 `checkTorch(VehiclePart, I)`。每台車只分到 10 個編號，但燈的數量沒有上限（每個有燈的零件都進 `BaseVehicle.lights`）。第 11 顆起用到下一台車（編號大 1）的第 1 顆起，那正是它的大燈。`checkTorch` 對亮著的燈呼叫 native `updateTorch`、對沒亮的燈呼叫 `removeTorch`，於是一台車沒亮的第 11 顆燈每次更新都把另一台車的大燈刪掉。有時全暗、有時明滅，推測取決於光照 native 讀清單時落在刪除前還是刪除後。

**手術**：`checkLights()V` 方法內唯一的 `BIPUSH 10` 改成 `BIPUSH 100`（1 hit，指令長度、堆疊與 frames 不變，沒有 helper）。每台車有 100 個編號，超過 100 顆燈才會再撞到。native 的 `updateTorch`／`removeTorch`（`Lighting64.dll`，42.23.0）把編號當 32 位元整數和清單逐筆比對，不拿來當陣列索引；`vehicleId` 是 short，最大編號 3,280,895。手電筒的編號在 4096 以下，不受影響。

**開關**：沒有獨立開關（只換一個常數）。要回原版就移除修補包，或以 `-Dmdc.agent=off` 整包關掉後重啟遊戲。

**相容版不裝**：PZ_Optimization 也換 `LightingJNI`（2026-12-22 核對 release `b42.22.2-20261128-1554-52286a9f` 的檔案清單），同一個 class 只能載入一份。

**守門與驗證**：SmokeCheck（標準版、省記憶體版）：原版 `checkLights` 恰一個 `BIPUSH 10`，前後指令是 `SIPUSH 4096`、`getfield vehicleId` 到 `checkTorch`；手術後只差這一行，`LightingJNI` 其餘方法的 methodText 不變；從 bytecode 讀出間隔後算 12 顆燈的車與下一台車的編號，原版重疊、手術後不重疊（原版負對照）。

**實機**（2026-12-22 至 23，42.23.0 `bda9fe80f6`，單人，`-debug`，光照更新 30 次／秒，遊戲時間 02:00；家族情境 `vehicle-light-ids-sp`）：受測車開著大燈，旁邊每次重新生成一台 12 顆燈的 `Base.ATA_VanDeRumbaGardenia`，編號剛好比受測車小 1，量受測車車頭前 8 格那一格的 R+G+B，每段 5 秒。亮是 2.678，暗是 0.553。

|受測車|fps|原版（2 輪）|修補版（3 輪）|
|---|---|---|---|
|Tesla Model X 警車|244|28 段：全暗 23、明滅 5|48 段全亮|
|Tesla Model X 警車|60|28 段：全暗 12、明滅 16|48 段全亮|
|原版警車（`Base.CarLightsPolice`）|244|28 段：全暗 26、明滅 2|48 段全亮|
|原版警車（`Base.CarLightsPolice`）|60|28 段：全暗 10、明滅 18|48 段全亮|

修補版 192 段的最低與最高亮度都是 2.678，關掉大燈後都回到 0.553，沒有殘光。最後一輪也量了廂型車自己的燈與手電筒讓地面多亮多少：廂型車大燈 2.110（原版）與 2.102（修補版），前車頂燈 0.592 與 0.565，手電筒 2.576 與 2.447；關掉後兩版都沒有殘光。左、右、後車頂燈在那個 MOD 裡的強度只有 0.1，兩版都量不出變化。

**多人**（2026-12-23，42.23.0 `bda9fe80f6`，原版專用伺服器加一個客戶端，`-debug`，遊戲時間約 02:00 至 03:00；家族情境 `vehicle-light-ids-mp`）：受測車是原版警車，旁邊每次由伺服器重新生成一台 12 顆燈的 `Base.ATA_VanDeRumbaGardenia`，編號剛好小 1，量法與每段長度同上，每版 1 輪。

|fps|原版客戶端|修補版客戶端|
|---|---|---|
|244|8 段：全暗 8|8 段全亮|
|60|8 段：全暗 3、明滅 5|8 段全亮|

修補版 16 段的最低與最高亮度都是 2.678；關掉受測車的大燈回到 0.553，廂型車自己的大燈讓地面多亮 2.125，關掉後沒有殘光，兩版相同。

**部署**：client 包 0.3.19 起的標準版與省記憶體版。patched class +1（`LightingJNI`）、命中點 +1、helper 0。

**退場**：官方改了 `checkLights` 的編號算法，SmokeCheck 的原版前提轉紅時重估。撤刀時刪掉：`PatchConfig.client` 的 `LightingJNI` ClassPatch 與 `clientCompat` 說明裡的 W126；SmokeCheck 的 `vehicleLightIdChecks`、`vehicleLightStride` 與註冊。

---

<a id="2ek"></a>
## 2ek. 物品同步的位置驗證（W127，server，預設 observe）

強化伺服器端 `SyncItemFields` 與 `ItemStats` 兩個封包的驗證：封包指到的物品不在送出者身上時，伺服器量它離送出者多遠。預設只記錄。缺口細節不在公開文件描述。

**檢查**：
- 量的是送出者到物品所在位置的水平直線距離與高低差，門檻是 8 格與 1.5 層，剛好等於也算在範圍內。同一條連線有兩個以上的角色（分割畫面）時，任一個在範圍內就算。
- 位置取伺服器解析出的實物：櫃子、屍體、地上的東西取所在格子的中心，車上的容器（含放在車上的袋子裡）取車中心。
- 送出者自己身上（含背包裡的袋子）的物品不量；坐在同一輛車裡直接算在範圍內；有 `EditItem` 權限的連線照原版。
- observe（預設）：照原版收，只記錄。on：超出範圍的整筆不套用、不轉發；量不出位置或檢查自己出例外時也不收。off：照原版，只在第一包印一次模式，之後不記錄。
- on 的已知代價：在箱子旁打開改名視窗、走遠之後才按確定，那次改名伺服器不收；自己的畫面會先顯示新名稱，等伺服器下次同步那件物品才變回來。

**手術**（1 個新命中點，不新增 patched class）：
- `SyncItemFieldsPacket.parse` 唯一的 `ItemContainer.getItemWithID` 同形改道 `MdcItemRangeGuard.fieldsItem`。不收時回 null 並把封包的容器改成「沒有」，原版就不讀後面的內容，接著被原版自己的一致性檢查擋下。原版的 `not consistent` 紀錄由抑噪刀攔掉；封包裡的名稱、筆記與 modData 也先清掉，不會印出來。
- `ItemStatsPacket` 沿用 W112 的頭部掛點（[2dt](#2dt)）：`MdcItemStatsGuard.statsBegin` 第一個呼叫是 `MdcItemRangeGuard.statsRefused`，在 W112 自己的開關之前，所以關掉 W112 不影響這一刀。不收時把封包的容器改成「沒有」，原版就不套用也不轉發。

console（逐筆行每 10 秒最多 20 行，超過的計入 `suppressed`；不記物品名稱、筆記內容）：

```text
[MinidoracatJavaPatch][ItemFieldRange] 首次生效 mode=observe range=8.0 z=1.5 reflect=ok.
[MinidoracatJavaPatch][ItemFieldRange] would-refuse via=<fields|stats> where=<容器類型> dist=<格> dz=<層> at=<x,y,z> item=<物品類型>#<id> connectionPlayers=<…> over=<n> unmeasured=<n> suppressed=<n> anomalies=<n> unlogged=<n>.
[MinidoracatJavaPatch][ItemFieldRange] unmeasured via=<…> where=<容器類型> reason=<noPlace|noPlayer> item=<物品類型>#<id> connectionPlayers=<…> over=<n> …
[MinidoracatJavaPatch][ItemFieldRange] anomaly via=<…> where=<容器類型> reason=<例外類別> item=<物品類型>#<id> connectionPlayers=<…> over=<n> …
[MinidoracatJavaPatch][ItemFieldRange] stats mode=observe fields{own=<n> exempt=<n> sameVehicle=<n> <容器類型>=<=2:<n>,<=3:<n>,…,>25:<n>,dz>1.5:<n> …} stats{…} over=<n> unmeasured=<n> suppressed=<n> anomalies=<n> unlogged=<n>.
```

on 時 `would-refuse` 改印 `refused`。`stats` 行是開服以來的累計，從第一包起每 5 分鐘最多一行、由下一包帶出；距離桶的上界是 2、3、4、5、6、8、12、25 格，`dz>1.5` 的包也算在距離桶裡。`over` 是超出範圍的包數，`unmeasured` 是量不出位置的包數，`anomalies` 是檢查自己出例外的包數，`unlogged` 是日誌寫不出來的次數；on 不收的包數是前三個相加。

**開關**：`-Dmdc.itemFieldRange=observe|on|off`，預設 observe，`0` 也是 off，其他值一律當 observe，需重啟。

**守門與驗證**：
- SmokeCheck：上游指紋——`SyncItemFields.parse` 恰 1 處 `getItemWithID`，在液體與地圖內容之前。10 個原版方法本體 SHA 鎖（各配負對照）：`SyncItemFieldsPacket.isConsistent`，`ContainerID` 的 `copy`、`getVehicle`，`Player.copy`，`ItemContainer` 的 `getItemWithID`、`getOutermostContainer`、`getVehicle`，`IsoMovingObject.getSquare`，`IsoObject.getSquare`，`InventoryItem.getWorldItem`；兩個封包的 `processServer`、`parse` 與 `ContainerID.findObject` 在 W112 的鎖裡。手術後 `parse` 的完整形狀由 W112 的檢查比對。helper 契約：catch 型別、日誌都在 try 內、`statsRefused` 是 `statsBegin` 的第一個呼叫且前面沒有跳轉（含負對照）。
- `ItemRangeGuardTest`（`build.ps1` [9zzzc/10]，observe、on、off、on 但 W112 關掉、jar 原版、logthrow 六個 JVM，自驗 argv）：真 `write` 寫出的位元組走真 `PacketType.onServerPacket`（授權、parse、一致性檢查、套用、轉發），封包物件重複使用。櫃子、屍體、地上、地上的袋子、地板、車廂、車上的袋子各跑 2 格內與 25 格外；門檻兩側（8.0／8.01 格、兩軸各 6 格、高低差 1.5／2）；封包座標與實物不同；坐在同一輛車與別輛車；分割畫面；`EditItem`；自己身上；量不出位置；量測時拋例外；`parse` 當下寫入的地圖註記與液體；該轉發的照轉發、不收的不轉發，不收之後下一包的轉發對象不變；計數、累計行、限流；log 不含封包帶的文字。off 與 jar 原版照原版（負對照）。logthrow：日誌拋例外時照樣不收、原版照常跑完，`OutOfMemoryError` 照常外拋。
- 實機 E2E（2026-12-23，9950X3D，42.23.0 專用伺服器加一個客戶端，agent jar `87bd12f4`；情境不公開；帶 agent 的四輪都是 `[mdc-agent] ARMED: 98 patched classes`、零連結錯誤，五輪都 `RESULT PASS`）：木箱、木箱裡的袋子、屍體、地上的工具、食物與袋子、車廂、車上的袋子各放一件，範圍內的一組離 2～4.52 格。on（`jp526-on-1223d`，28 項檢查）範圍內的改名與「不用於製作」都收，坐在車裡改車廂裡的物品也收；超出範圍的 11 包都不收、各記一行 `refused`，其中一包是改名視窗開著、人移到 25.08 格外才按確定。observe（`jp526-obs-1223d`，28 項）結果同原版，同樣 11 包各記一行 `would-refuse`，滿 5 分鐘後印出一行 `stats`，`unmeasured`、`suppressed`、`anomalies`、`unlogged` 都是 0。off（`jp526-off-1223d`，22 項）與有 `EditItem` 權限的管理員（`jp526-adm-1223d`，開關 on，22 項）結果同原版、沒有逐筆行。原版對照是 `jp526-van-1223f`（28 項；情境傳送太多次會被反作弊踢，所以這輪設 `AntiCheatSpeed=3` 只記錄，其他四輪是 2、沒有觸發）。on、observe 與原版三輪掛了 MOD：站在 rSemiTruck 的 `Base.SemiTrailerVan` 拖車尾（離車中心 3.25 格）搬東西、改名，替 Vanilla Foods Expanded 的食盒加註記，都照收。
- 8 格對車夠不夠：用腳本算過原版與本機 730 個 Workshop 項目裡 28,855 個車輛互動區，外角離車中心最遠 7.28 格。

**部署**：manifest 新增 `zombie/network/packets/MdcItemRangeGuard.class`，`SyncItemFieldsPacket.class` 與 `MdcItemStatsGuard.class` 換新（98 個 patched class、322 個命中點、132 個 helper）。只進伺服器包。

**退場**：官方在伺服器端補上這兩個封包的檢查，或 SmokeCheck 的上游指紋／SHA 鎖轉紅時重估。撤刀步驟：刪 `SyncItemFieldsPacket.parse` 的 `getItemWithID` 改道（`expectedHits` 3 → 2）；刪 `MdcItemStatsGuard.statsBegin` 第一行；`build.ps1` helper 清單刪 `MdcItemRangeGuard`、刪 [9zzzc/10] 與 `patcher/tests/item-range-guard`；SmokeCheck 刪 `checkItemRangeGuard`、`ITEM_RANGE_LOCKED` 與 W112 `parse` 比對裡的那一行替換。

---

<a id="2el"></a>
## 2el. 指令紀錄檔的格式守門（W128，server，預設 on）

強化伺服器端驗證：玩家指令紀錄檔（`Logs/*_cmd.txt`）裡，一筆指令固定是一行，過長的欄位截短，每個 idStr（Steam ID，非 Steam 時是 IP）有寫檔額度。只改寫進檔案的字，指令的派送與內容照原版。原版把客戶端送來的模組名、指令名與名稱原樣寫進檔案，不檢查換行與長度，一筆可能寫成好幾行（官方回報：[#104335](https://theindiestone.com/forums/topic/104335-42230-mp-dedicated-line-breaks-in-text-sent-by-a-client-start-new-lines-in-the-servers-log-files/)）。

**格式**：
- 一般行與原版逐字元相同：`[時間] <idStr> "<username>" <module>.<command> @ <x>,<y>,<z>.`。
- idStr、username、module、command 四欄各自處理：U+0000–U+001F 換成 U+2400–U+241F（換行寫成 `␊`），U+007F 換成 `␡`，U+0080–U+009F、U+2028、U+2029 與雙向文字控制符換成 U+FFFD；一個字換一個字，其他字不動。
- 一欄超過 128 字（UTF-16 單位）時留前 80、後 24，中間寫 `[...cut N chars...]`，不切開 surrogate pair。
- 每個 idStr 有 256 KB 的額度，每秒補 256 bytes（每分鐘 15 KB）。額度不夠時那一行不寫，改記略過行：`[時間][mdc-skip] <idStr> skipped <N> commands, <B> bytes, in <S>s.`。第一筆略過立刻寫一行，之後同一個 idStr 至少隔 60 秒一行；停手的由主迴圈每 10 秒檢查一次補寫，主迴圈與寫檔正常時約 70 秒內寫出來。略過行同時印在 console（遊戲的 `General` 日誌等級維持預設時），紀錄檔被清空或寫不進去時還查得到。一般行的時間後面是空格，不會和略過行混淆。idStr 是伺服器給的來源身分（Steam 模式是 Steam ID，非 Steam 是 IP），所以同一個 Steam ID 的多個帳號、分割畫面的角色、非 Steam 時同一個 IP 的人共用一份額度；一般行照樣帶名字。

**數字的依據**（正式服 2026-12-09 至 12-23，83 場、3,356,625 行，唯讀統計）：最長的一行去掉時間是 114 字，最長的欄位 42 字，沒有任何一行含控制字元，所以平常沒有一行會變。用同一份紀錄重播額度，用得最多的 idStr 需要 67 KB，256 KB 是它的 3.8 倍，沒有一行會被略過。

**已知限制**：原版的檔案寫滿 10,001 KB 會用同一個檔名清空重開；人多的長場次平常就可能寫到上限，由 [2em](#2em)（W130）留下舊檔。關機前最後約 70 秒的略過筆數可能沒寫到。

**手術**（2 個命中點，沿用既有的 `GameServer` ClassPatch）：`receiveClientCommand` 裡唯一的字串串接（`INVOKEDYNAMIC makeConcatWithConstants`，javap offset 156）改道 `CommandLogGuard.line(String,String,String,String,III)String`，緊接的 `ZLogger.write(String)`（offset 161）改道 `CommandLogGuard.write(ZLogger,String)`。`INVOKEDYNAMIC` 改道是 `Patcher` 新支援的 redirect：描述子相同，堆疊與 frames 不變，指令由 5 bytes 變 3 bytes。補寫略過行由既有的 `MainLoopWatchdog.tick`（W15，`ServerMap.preupdate` 每幀一次）呼叫 `CommandLogGuard.tick`，在看門狗自己的開關之前，不加命中點。後面的 `OnClientCommand` 派送用的是方法自己的區域變數，不經過 helper；`ClientCommandFilter` 照原版。記帳出例外時（只接 `RuntimeException`、`LinkageError`）照常寫那一行。

console：

```text
[MinidoracatJavaPatch][CommandLogGuard] 首次生效 mode=<on|nolimit|off>（-Dmdc.commandLogGuard=on|nolimit|off）
[MinidoracatJavaPatch][CommandLogGuard] <idStr> skipped <N> commands, <B> bytes, in <S>s
[MinidoracatJavaPatch][CommandLogGuard] anomaly reason=<例外類別>（照常寫檔，之後不再印）
```

**開關**：`-Dmdc.commandLogGuard=on|nolimit|off`，預設 on，需重啟。`nolimit` 只關掉額度；`off`（或 `0`）照原版。

**守門與驗證**：
- SmokeCheck：8 個原版方法本體 SHA 鎖（各配負對照）：`GameServer.receiveClientCommand`，`ZLogger` 的三個 `write`、`writeUnsafe`、`checkSizeUnsafe`、`recreateLogFileUnsafe`，`ZLogger$OutputStreams.println`；串接的 recipe 與 helper 寫的格式相同；手術後只差兩個改道點；全 jar 只有 `PacketTypes$PacketType` 的封包表引用 `receiveClientCommand`；helper 契約是 `ZLogger.write(String)` 恰一次且不在 try 內，以及 catch 型別（含負對照）。
- `CommandLogGuardTest`（`build.ps1` [9zzzd/10]，on、logthrow、nolimit、off、jar 原版五個 JVM，自驗 argv）：位元組流走真 `receiveClientCommand`，寫進暫存目錄的真 `ZLogger`。正常內容四種組態都逐字元相同；控制字元與超長欄位兩段在 off 與 jar 原版必須不成立（負對照）；同一連線的兩個角色共送 1,500 筆，on 時寫出加略過等於送出（寫出 815＋略過 685，一般行合計 262,020 bytes），其他三種 1,500 行全部寫出；逐筆核對派送恰一次，module、command、玩家、參數是原值；額度用自訂時鐘逐筆對帳，每行的 bytes 量自真的檔案；沒人再下指令時由 `MainLoopWatchdog.tick` 補寫，看門狗關掉也一樣；記帳表補滿後清掉；記帳出錯照常寫檔。logthrow 讓 console 一寫就丟例外：`RuntimeException` 不影響紀錄檔與派送，`OutOfMemoryError` 照常外拋。
- 實機（2026-12-23，42.23.0，no-Steam 專服＋1 個客戶端，每輪換新世界）：on 兩輪、off 一輪、原版一輪都通過。平常的指令四輪都逐字元相同；含控制字元或超長的指令，on 時各只寫一行；連續 1,500 筆（每秒 200 筆），on 兩輪寫出 835＋略過 665、832＋略過 668，off 與原版都寫出 1,500；四輪伺服器端 Lua 都收到全部 1,500 筆、順序不變。停手後沒人下指令，第一筆略過之後約 68 秒補上略過行。
- 成本（Windows 開發機、JDK 25，同一個 JVM 交錯寫 40,000 筆，從組字串到寫完檔）：原版 p50 36.4 µs、平均 41.3 µs，守門 p50 37.1 µs、平均 41.7 µs；不寫檔只算守門，1,000,000 筆平均 0.17 µs。

**部署**：manifest 新增 `zombie/mdc/CommandLogGuard.class`、`zombie/mdc/CommandLogGuard$Bucket.class`，`zombie/network/GameServer.class`、`zombie/mdc/MainLoopWatchdog.class` 換新（98 個 patched class、324 個命中點、134 個 helper）。只進伺服器包，2026-12-24 起在正式服使用。

**退場**：官方在寫 `cmd` 紀錄前自己處理這些內容，或 SmokeCheck 的 SHA 鎖轉紅時重估。撤刀步驟：刪 `patcher/game/zombie/mdc/CommandLogGuard.java`、`MainLoopWatchdog.tick` 裡呼叫它的那一行、`PatchConfig` 的 `commandIngress` 段、`build.ps1` helper 清單兩筆與 [9zzzd/10]、`patcher/tests/command-log-guard`、`patcher/tests-listing/run.ps1` 複製清單裡的 `mdc/CommandLogGuard`、SmokeCheck 的 `checkCommandLogGuard`（連呼叫點）、`commandLogHandlerViolations` 與 `COMMAND_LOG_LOCKED`；沒有別的刀用 `INVOKEDYNAMIC` 改道時，`Patcher` 那段一起刪。

---

<a id="2em"></a>
## 2em. 紀錄檔寫滿時留舊檔（W130，server，預設 on）

**問題**：`Logs` 底下的 `*.txt`（`cmd`、`chat`、`admin`、`user`、`DebugLog-server`、MOD 的 `writeLog`…）都由 `zombie.core.logger.ZLogger` 寫。每寫一行，`ZLogger.checkSizeUnsafe()` 看一次檔案大小，除以 1024 後超過 10,000 就用同一個檔名清空重開，不留備份，那一場前半段的紀錄全部不見。正式服 2026-12-09 17:00 至 12-23 的 84 場裡，`cmd` 被清空 4 場、`DebugLog-server` 1 場，都在開服 227–336 分鐘後，每次丟約 10 MB；其他檔最大約 1 MB，0 場。別的使用者已把清空這件事回報官方：[#103657](https://theindiestone.com/forums/topic/103657-42222-zlogger-silently-wipestruncates-log-files-at-10-mb-instead-of-rotating-regression-from-build-41/)。

**修補**：寫滿時先把整個檔複製成 `<原檔名>.1`（下一次 `.2`、`.3`…，`.1` 最舊），再把原檔清空、接著寫。目前在寫的檔永遠是原檔名，讀那個檔名的工具不受影響；沒寫滿時檔名與寫進去的紀錄都和原版相同（只有主紀錄會多下面「console」那幾行）。檔名範例：`2026-12-23_17-56_cmd.txt.1`。

**上限**（每次開服重新計算）：
- `cmd` 留 5 段、`DebugLog-server` 留 5 段、其他所有名稱合計 10 段，三份額度各算各的。平常每段約 10 MB，合計最多約 200 MB。
- 額度用完就和原版一樣只清空：留下的是最早的幾段和目前的檔，中間的會不見。不刪任何已留的檔。
- 可用磁碟扣掉這一段後不到 2 GB 就不留。
- 留不成（磁碟不足、檔案被鎖、權限改了）時不清空，接著寫同一個檔，一行不丟；30 秒後的下一筆再試，只影響那一個檔。那時已經超過 20,000 KB 就不留、只清空，所以一段最多約 20 MB，最壞合計約 400 MB。例外：檔案一直不能重開或截短時不清空，會繼續變長，直到可以或下次開服。
- 同一時間只處理一個檔：別的檔剛好也滿了就接著寫，下一筆再換，不等。

**順序**：原版是先關舊的、再開新的，新的開不起來時，之後每一行都寫不進去。這一刀先複製，再用「接在後面寫」的方式開一個新的、換上去，然後才把檔案截短成 0，最後關掉舊的。手上隨時有一個寫得進去的檔，哪一步失敗都接著寫。用複製而不是改名，目前的檔名不變，Windows 與 Linux 也走同一條路。代價是寫滿那一筆多花一次複製的時間。

**下次開服**：原版的 `LoggerManager.backupOldLogFiles()` 把 `Logs` 底下所有檔案搬進 `logs_<時間>` 資料夾，不看副檔名，段檔會一起搬走。

**已知限制**：
- 兩個 logger 開到同一個檔時（名稱清理後相同，或 Windows 上只差大小寫），原版本來就會互相清掉，這一刀不處理。
- `server-console.txt` 是另一個類別（`LimitSizeFileOutputStream`）寫的，寫滿一樣從頭寫，不在這一刀。

**手術**（1 個命中點）：`ZLogger.checkSizeUnsafe()V` 裡唯一的 `recreateLogFileUnsafe()V`（javap offset 21，前面是量檔案大小、除以 1024、和 10000 比）同形改道 `LogRotate.roll(ZLogger)V`。量大小與門檻都還是原版的指令，沒寫滿時不會進 helper。helper 用 `privateLookupIn` 取 `ZLogger` 的 `file`、`outputStreams` 與 `OutputStreams.file`；`off` 呼叫原版的 `recreateLogFileUnsafe()`，例外照樣往外丟。那個方法是 `synchronized`，複製時同一個 logger 不會有別的執行緒在寫；helper 自己只有一個不等待的旗標，也不在裡面寫 log；訊息排隊（最多 32 則），由既有的 `MainLoopWatchdog.tick`（W15）印，在看門狗自己的開關之前，不加命中點。

console：

```text
[MinidoracatJavaPatch][LogRotate] mode=<on|off>（-Dmdc.logRotate=on|off）
[MinidoracatJavaPatch][LogRotate] <檔名> kept as <檔名>.<N>, <bytes> bytes
[MinidoracatJavaPatch][LogRotate] <檔名> not kept, still appending: <原因>
[MinidoracatJavaPatch][LogRotate] <檔名> emptied after <bytes> bytes (all <N> copies used)
[MinidoracatJavaPatch][LogRotate] <檔名> emptied after <bytes> bytes (could not keep a copy)
```

**開關**：`-Dmdc.logRotate=on|off`，預設 on，需重啟。`off`（或 `0`）照原版清空。

**守門與驗證**：
- SmokeCheck：`LoggerManager.getLogFilePath`、`LoggerManager.backupOldLogFiles`、`ZLogger.write(Throwable)`、`ZLogger.checkSize`、`DebugLog.getDebugLogFileName` 五個原版方法本體 SHA 鎖（`checkSizeUnsafe`、`recreateLogFileUnsafe` 與其他寫檔方法由 W128 鎖），各配負對照；手術後只差那一個改道點；helper 用到的私有欄位名稱與型別；`checkSizeUnsafe` 仍是 `synchronized`；helper 契約是 DebugLog 只在 `tick` 的 try 裡呼叫、catch 型別恰為列出的幾種（各配放寬、收窄與加一個 log 呼叫的負對照）。
- `LogRotateTest`（`build.ps1` [9zzze/10]，on、off、jar 原版三個 JVM，自驗 argv）：真的 `ZLogger`、`LoggerManager`、`DebugLog` 寫暫存目錄。
    - 門檻和原版同一個 byte：10,241,023 bytes 不動，10,241,024 bytes 換檔（off 與原版清空）。
    - 寫滿一次：`.1` 逐行等於前 9,973 行；off 與原版只剩下一筆（負對照）。連續寫滿 8 次：`.1` 到 `.5` 接起來是最早的 49,860 行，順序不變、不缺不重，之後不再變。
    - 8 個執行緒寫同一檔共 19,200 行、同時 4 個執行緒各寫自己的檔：每行恰一次。
    - 留不成：檔案被占用而不能讀、檔案改成唯讀、開得起來但截不短（檔案被映射進記憶體）、可用磁碟不足，四種都一行不丟、沒有半個或重複的段檔、30 秒內只試一次，恢復後下一次重試就換檔；一個檔失敗時別的檔照常換檔；一直留不成時長到 20,484,542 bytes（下一次重試時超過兩倍）才清空，之後照常寫。原版在唯讀那一種會丟掉之後的每一行（負對照）。
    - 主紀錄額度用完又不能重開：2,700 行都在，之後連走 20 幀只印 1 則訊息，訊息本身不會再引出訊息。
    - 其他名稱 13 個檔各寫滿一次：留 10 段；之後 `cmd` 與 `DebugLog-server` 照樣留得到。目錄裡先放好的 `.10`、`.11`、`.99`、`.100` 內容都不變，新段接在最大號之後；別的檔正在留段時接著寫、下一筆才換；檔名不帶時間、例外堆疊、`DebugLog-server` 自己寫滿、訊息印不出來、開服搬舊檔各有一段。
    - 寫滿那一筆的執行緒帶著中斷旗標：照樣換檔，額度用完時照樣清空，下一筆都寫得進去。
- 寫檔時間（Windows 開發機、JDK 25）：寫滿那一筆 5 次是 13.0–21.6 ms（off 1.1–1.5 ms、jar 原版 0.9–1.2 ms）；一般每筆 p50 29.1 µs（off 31.6 µs、jar 原版 28.7 µs，差在雜訊內）。
- 實機 E2E（專用伺服器 42.23.0＋1 個客戶端，Windows；on、off 各一輪，同時跑）：伺服器在開服時間內用 `writeLog` 往 `cmd` 寫 16,000 行、`print` 往 `DebugLog-server` 寫 5,300 行、`writeLog` 往另一個名稱寫 5,300 行，每行約 2 KB；寫的期間客戶端每 50 ms 送一筆有編號的指令，寫完後正常關服再開一次。
    - on：`cmd` 留 3 段、另外兩個各留 1 段，每段 10,241,264–10,242,763 bytes；段檔接上目前檔，填充行與 842 筆指令逐筆都在、順序不變、不缺不重。第二次開服把段檔和其他檔一起搬進同一個 `logs_<時間>`。
    - off（負對照）：沒有段檔；`cmd` 只剩最後 991 行與 841 筆指令裡的最後 377 筆，另外兩個檔剩最後 557 行與 292 行。
    - on 換檔那幾筆 10、13、14、18、43 ms；同一次測試裡沒換檔的寫入，兩輪也各有 41 ms 與 28、48 ms 的。
- Linux 上的複製時間還沒有數字：正式服（Linux）2026-12-24 起使用，當天檢查時還沒有檔案寫滿過。

**部署**：manifest 新增 `zombie/mdc/LogRotate.class` 與 `zombie/core/logger/ZLogger.class`，`zombie/mdc/MainLoopWatchdog.class` 換新（99 個 patched class、324 個命中點、134 個 helper）。只進伺服器包，2026-12-24 起在正式服使用。

**退場**：官方自己保留寫滿的舊檔，或 SmokeCheck 的 SHA 鎖轉紅時重估。撤刀步驟：刪 `patcher/game/zombie/mdc/LogRotate.java`、`MainLoopWatchdog.tick` 裡呼叫它的那一行、`PatchConfig` 的 `zLogger` 段、`build.ps1` helper 清單一筆與 [9zzze/10]、`patcher/tests/log-rotate`、`patcher/tests-listing/run.ps1` 複製清單裡的 `mdc/LogRotate`、SmokeCheck 的 `checkLogRotate`（連呼叫點）、`logRotateViolations` 與 `LOG_ROTATE_LOCKED`。

---

<a id="2en"></a>
## 2en. 引擎紀錄檔一筆固定一行（W131，server，預設 on）

強化伺服器端驗證：聊天、使用者、管理員，以及 `connections`、`item`、`map`、`pvp` 這七個引擎自己寫的紀錄檔，一筆字串紀錄固定是一行，過長的截短。只改寫進檔案的字：玩家看到的聊天、登入、資料庫存的都照原版。原版把客戶端送來的文字原樣寫進這些檔案，不檢查換行與長度，一筆可能寫成好幾行（官方回報：[#104335](https://theindiestone.com/forums/topic/104335-42230-mp-dedicated-line-breaks-in-text-sent-by-a-client-start-new-lines-in-the-servers-log-files/)）。

**格式**：
- 平常的紀錄與原版逐字元相同。
- 字元規則和 [2el](#2el)（W128）共用同一段程式：控制字元換成看得見的字（換行寫成 `␊`、Tab 寫成 `␉`），U+007F 換成 `␡`，U+0080–U+009F、U+2028、U+2029 與雙向文字控制符換成 U+FFFD；一個字換一個字，其他字不動。句尾的一個換行照原版丟掉。
- 一筆超過 4,096 字（UTF-16 單位，不含時間、等級與句點）時留前 3,000、後 1,000，中間寫 `[...cut N chars...]`，不切開 surrogate pair。
- 沒超過上限的多行內容（例如多行公告）變成一行，每個換行的位置都有 `␊`，一個字都不丟。

**範圍**：
- 認檔名：只有上面七個。其他名稱（MOD 的 `writeLog`、`PerkLog`、`ClientActionLog`、`cmd`…）逐字元照原版：那些檔用 Tab 分欄或一次寫多行都是正常內容。
- 例外堆疊（`ZLogger.write(Throwable)`）照原版多行。
- 主紀錄（`DebugLog-server.txt` 與 console）不經過這裡。`ConnectCoopPacket.parse` 印分割畫面角色名字的四行另外處理：名字換成看得見的字，超過 128 字留前 80、後 24。本 repo 有九個 helper 原本把帳號名原樣印進主紀錄，改用同一段程式（`LogLineGuard.name`）；其他 helper 本來就各自清理過。
- 換過的字分不出原本是哪一種，不能拿紀錄裡的名字當帳號的識別鍵；要對帳號用 Steam ID。

**數字的依據**（正式服 2026-12-10 至 12-24，84 場、303,237 筆，唯讀重播；這段期間沒有 `item` 檔）：`chat` 195,224 筆裡有 6 筆原本就是多行（共 16 個換行），改成一行後把 `␊` 換回換行就是原文；其餘 303,231 筆逐字元不變。最長的一筆 776 字，沒有一筆碰到 4,096 字的上限。上限算的是整筆（含外框），再長的訊息或公告一樣會截短。

**手術**（5 個命中點，沿用既有的兩個 ClassPatch）：
- `ZLogger.write(String,String,boolean)` 裡唯一的 `writeUnsafe`（javap offset 4，在原版自己的 try 裡）同形改道 `LogLineGuard.write(ZLogger,String,String,boolean)`；三個字串多載最後都到這裡。helper 用 `privateLookupIn` 讀 `ZLogger` 的 `name`，不在清單上的檔原樣交回 `writeUnsafe`。這條路徑沒有共用狀態，不加鎖、不寫 log、不接例外。
- `ConnectCoopPacket.parse` 的四個 `DebugType.println(String,Object[])`（offset 287、321、600、789）同形改道 `LogLineGuard.println`，加在 W52 的同一段。

console（第一次進主迴圈印一次，不受看門狗自己的開關影響）：

```text
[MinidoracatJavaPatch][LogLineGuard] mode=<on|off>（-Dmdc.logLineGuard=on|off）
```

**開關**：`-Dmdc.logLineGuard=on|off`，預設 on，需重啟。`off`（或 `0`）照原版，九個 helper 印的帳號名也回到原樣。與 `-Dmdc.commandLogGuard` 互不影響。

**守門與驗證**：
- SmokeCheck：5 個原版方法本體 SHA 鎖（`ZLogger.<init>`、`LoggerManager.getLogger`、`LoggerManager.createLogger`、`ConnectCoopPacket.parse`、`DebugType.println(String,Object[])`；`ZLogger` 的寫檔方法由 W128、W130 鎖），各配負對照；手術後只差那幾個改道點；全 jar 的清冊：呼叫 `writeUnsafe` 的只有 `write` 與主紀錄、引擎用固定名稱開的紀錄檔就是那七個加 `cmd` 與 `checksum`、名稱不固定的有哪幾處、等級欄全是寫死的字串或 null、直接用三個參數多載的只有 `checksum`；helper 契約（含負對照）。
- `LogLineGuardTest`（`build.ps1` [9zzzf/10]，on、on＋W128 關、off、jar 原版四個 JVM，自驗 argv）：真的 `LoginPacket`、`GoogleAuthPacket`、三個管理員封包、`ChatServer`、`ConnectionManager`、`PVPLogTool` 寫進暫存目錄的真 `ZLogger`。正常內容、其他檔（含名稱是 null 的）、例外堆疊三種組態都等於原版；換行、控制字元與超長的輸入在 off 與 jar 原版必須不成立（負對照）；7 行的公告換回換行就是原文；別的玩家收到的聊天與公告、回給客戶端的拒絕理由、資料庫存的紀錄都是原字串；8 個執行緒同寫一檔每筆恰一次；和 W130 同開時寫滿照樣留舊檔、舊檔也一筆一行。`MdcCoopNameGuardTest` 另驗分割畫面那幾行（含負對照）。
- 實機 E2E（專用伺服器 42.23.0，兩個客戶端，開啟、關閉各 1 輪；情境送出多行與超長的內容，`item`、`map` 由情境照引擎的格式各寫一筆）：開啟時七個檔每一行都以時間開頭（`chat` 25、`user` 14、`admin` 3、`connections` 16、`item` 1、`map` 1、`pvp` 3 行）；關閉時同樣的內容另外斷出 16、6、2、6、1、1、2 行。兩輪另一位玩家收到的聊天都是原字串，情境自己用 `writeLog` 寫的檔（含 Tab 與換行）逐字元照原版。
- 寫檔時間（Windows 開發機、JDK 25，各 40,000 筆，每筆約 95 字）：`chat` 中位數 jar 原版 23.1 µs、關 22.2 µs、開 24.0 µs，p99 74.4／71.1／86.1 µs；清單外的檔中位數 23.1／22.6／24.0 µs。差距和同一組態重跑的差距差不多大（開著的另一個 JVM 是 22.8 µs）。

**已知限制**：
- 沒有寫檔額度：同一個來源大量送出時照樣一筆一行寫下去，寫滿由 [2em](#2em)（W130）留舊檔。
- `checksum` 紀錄檔要手動開 Checksum 的 Debug 等級才會寫，不處理。
- 主紀錄與 console 裡原版印的其他行不處理。

**部署**：manifest 新增 `zombie/mdc/LogLineGuard.class`，`zombie/core/logger/ZLogger.class`、`zombie/network/packets/connection/ConnectCoopPacket.class` 與 `CommandLogGuard`、`MainLoopWatchdog`、`MdcAccountGate`、`MdcSteamIpBan`、`PveDeathLog`、`TeleportWatch`、`PlayerLosFilter`、`ClothingSyncGuard`、`VehicleRemoveGuard`、`ZoneDeleteGuard`、`MdcSyncZoneLog` 十一個 helper 換新（99 個 patched class、329 個命中點、135 個 helper）。只進伺服器包，2026-12-24 起在正式服使用。

**退場**：官方在寫這些紀錄前自己處理，或 SmokeCheck 的 SHA 鎖轉紅時重估。撤刀步驟：九個 helper 的 `LogLineGuard.name(x)` 改回 `x`，刪 `patcher/game/zombie/mdc/LogLineGuard.java`、`MainLoopWatchdog.tick` 裡呼叫它的那一行、`PatchConfig` 的 `logWrite` 段與 `coopParse` 的 `println` 改道（`expectedHits` 改回 2）、`build.ps1` helper 清單一筆與 [9zzzf/10]、`LogRotateTest` 兩個 JVM 的 `-Dmdc.logLineGuard=off`、`patcher/tests/log-line-guard`、`MdcCoopNameGuardTest` 的 W131 段、`patcher/tests-listing/run.ps1` 複製清單裡的 `mdc/LogLineGuard`、SmokeCheck 的 `checkLogLineGuard`（連呼叫點）、`logLineViolations`、`LOG_LINE_LOCKED` 與 W52 斷言裡的 `println` 那一段。

---

<a id="2eo"></a>
## 2eo. 登入與分割畫面名稱驗證（W132，server，預設 enforce）

強化伺服器端驗證：帳號名或分割畫面的角色名格式不正常時，伺服器不接受這個名字，換一個正常的名字就能進。各國文字、各種空格（Tab 除外）、表情符號與全形字照原版，也不改資料庫裡既有的帳號。適用專用伺服器。原版登入時不擋帶換行的帳號名，紀錄檔會因此斷行（官方回報：[#104335](https://theindiestone.com/forums/topic/104335-42230-mp-dedicated-line-breaks-in-text-sent-by-a-client-start-new-lines-in-the-servers-log-files/)）。

**玩家看到什麼**：
- 登入：原版自己的「使用者名稱無效」（`InvalidUsername`）。第一次登記兩步驗證的畫面只會寫「連線失敗」；原版在那個畫面對每一種拒絕理由都這樣寫。
- 分割畫面：那個角色不加入，伺服器聊天會告訴本人要換名稱（中英文各一句）；還沒加入聊天的人收不到這則提示。

**手術**（2 個新命中點；其餘沿用 [W23](#2ak) 與 [W52](#2bp) 的改道點）：
- `GoogleAuthPacket.processServer` 唯一的 `googleAuthClient(String,String)` 同形改道 `MdcAccountGate.googleAuthClient`。
- `GoogleAuthKeyPacket.processServer` 唯一的 `UdpConnection.setUserName(String)`（javap offset 94）同形改道 `MdcAccountGate.setUserName`，同一個方法的 `expectedHits` 由 1 改 2。

console（第一次檢查名稱時印一行，之後有命中才印；每 10 秒最多 20 行，`total` 照算）：

```text
[MinidoracatJavaPatch][NameGuard] 首次生效 mode=<enforce|observe>（-Dmdc.nameGuard=enforce|observe|off）
[MinidoracatJavaPatch][NameGuard] <refused|would-refuse> entry=<login|google-auth|coop> total=N name="…"
```

`name` 用 [2el](#2el)（W128）那份換字程式，不受 `-Dmdc.logLineGuard` 影響。

**開關**：`-Dmdc.nameGuard=enforce|observe|off`，預設 enforce（未知值也是），需重啟。`observe`（或 `2`）只記錄、照原版放行；`off`（或 `0`）照原版。與 `-Dmdc.accountGate`、`-Dmdc.steamIpBan`、`-Dmdc.coopNameGuard` 互不影響。檢查自己出錯時照原版放行，記一行 `anomaly`。

**同一刀順手改的兩處**：`MdcSyncZoneLog` 印的畜牧區名稱與 `MdcCoopNameGuard` 印的名稱，改用 W128、W131 那份換字程式與字表。

**守門與驗證**：
- SmokeCheck：5 個原版方法本體 SHA 鎖（`ServerWorldDatabase.isValidUserName`、`googleAuthClient`、`LogonResult.<init>`、`GoogleAuthPacket.processServer`、`LoginPacket.parse`），各配負對照；手術後只差改道點；全 jar 清冊逐筆比對，遊戲多一處就紅；helper 契約（含負對照）。
- `NameGuardTest`（`build.ps1` [9zzzg/10]，enforce、observe、off、jar 原版、其他三個開關與 W131 全關、W52 只記錄，共六個 JVM，自驗 argv）：真的封包走位元組解析，資料庫是暫存目錄裡真的 SQLite。正常名稱的樣本在每一種組態都等於 jar 原版；observe、off 與 jar 原版相同（負對照）；看名稱時丟例外就放行，寫 console 失敗時判斷不變。
- 正式服唯讀核對（2026-12-24）：現有的帳號與近 14 天 84 場的登入、連線紀錄，沒有一個名稱會被拒絕。
- 實機 E2E（專用伺服器 42.23.0）：開啟、關閉各 1 輪（3 個客戶端），加 1 輪從原版登入畫面操作（1 個客戶端），都 PASS。英文與中文名稱照常進場；格式不正常的名稱在開啟時看到「使用者名稱無效」，資料庫裡既有帳號的那一列沒有變，同一個遊戲程序換名稱就進得去；關閉時與原版相同。W52 的情境 `coop-name-mp` 再跑 1 輪也 PASS：0 號重生、分割畫面自由取名與帳號名的結果和 W52 相同，格式不正常的分割畫面名稱沒有加入，本人看到 1 則聊天提示。

**部署**：manifest 新增 `zombie/mdc/NameGuard.class` 與 `zombie/network/packets/connection/GoogleAuthPacket.class`，`GoogleAuthKeyPacket.class` 與 `MdcAccountGate`、`MdcCoopNameGuard`、`MdcSyncZoneLog` 三個 helper 換新（100 個 patched class、331 個命中點、136 個 helper）。只進伺服器包，2026-12-24 起在正式服使用。

**退場**：官方自己驗證名稱格式，或 SmokeCheck 的 SHA 鎖轉紅時重估。撤刀步驟：刪 `patcher/game/zombie/mdc/NameGuard.java`、`MdcAccountGate` 的 `setUserName`、`googleAuthClient`、`invalidUsername` 與 `authClient` 開頭那段、`MdcCoopNameGuard.readName` 改回直接回傳 `adoptedName`（連 `CONNECTION`、`begin` 開頭設定它的那行、`NOTICE`；`quote` 的字表改寫在本檔）、`PatchConfig` 的 `GoogleAuthPacket` 與 `setUserName` 改道（`expectedHits` 改回 1）、`build.ps1` helper 清單一筆、[9zzzg/10] 與 `LogLineGuardTest`、`MdcCoopNameGuardTest` 的 `-Dmdc.nameGuard=off`（後者 `no-logline` 那一輪與這個參數一起刪）、`patcher/tests/name-guard`、SmokeCheck 的 `checkNameGuard`（連呼叫點）、`nameGuardViolations`、`NAME_LOCKED`。

---

<a id="2ep"></a>
## 2ep. 區塊卸載時正要進雞舍的動物不再存兩份（W133，server，預設 on）

**現象**（[issue #13](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/13)）：雞舍開著，玩家在家禽走回雞舍的時候離開。伺服器卸載那一帶的瞬間，正好走到雞舍門口的那一隻在外面和雞舍裡各存一份，玩家回來就多一隻；和牠站在同一格、排在後面的那一隻兩邊都沒存，直接不見。多半發生在晚上，因為家禽那時會一起走回雞舍。多出來的那隻動物編號和基因都相同，之後照常長大、下蛋。

**根因**：`AnimalPopulationManager.removeChunkFromWorld` 逐格用索引走訪動物，每隻依序 `unloaded()` → `n_addAnimal()`（存進區塊外的動物資料，javap offset 139）→ `setDefaultState()`（offset 150）。切狀態會跑走路類狀態（`AnimalPathFindState`、`AnimalWalkState`、`AnimalFollowWallState`）的 `exit`，它呼叫 `BaseAnimalBehavior.doBehaviorAction()`。待辦是 `ENTERHUTCH`、雞舍開著而且沒滿、距離小於 2 格時，當場 `IsoHutch.addAnimalInside()`，再把自己移出格子：
- 這一隻在區塊外的資料和雞舍各有一份，兩份都寫進存檔。
- 格子的動物清單少一筆，外層的索引照樣加 1，下一隻被跳過，沒有存進區塊外的資料。接著的區塊清場照樣把牠移出世界，玩家回來就不見了。

`virtualizeAnimal`（動物走出已載入範圍）先移出格子再切狀態，這時 `getCurrentSquare()` 已是 null，不會進雞舍，沒有同樣的問題。

**手術**（1 個新命中點，併在 [W56](#2bt) 的 `AnimalPopulationManager` ClassPatch，同方法 `expectedHits` 由 1 改 2）：`removeChunkFromWorld` 內唯一的 `IsoAnimal.setDefaultState()` 同形改道 `HutchUnloadGuard.setDefaultState`。待辦是 `ENTERHUTCH` 時先取消（`setDoingBehavior(false)`、`resetBehaviorAction()`，和原版雞舍拒收後的結果相同），再照原版切狀態。動物只留在外面那一份，玩家回來後照原版重新走進雞舍。其他待辦（吃、喝、交配等）不碰。

**不處理的**：已經多出來的動物不會刪掉，也不找回已經不見的。

console（第一次卸載到動物時印一行，之後取消才印；前 20 行逐筆印，再來每 5 分鐘最多一行，中間沒印到的由下一次卸載補一行 `total`）：

```text
[MinidoracatJavaPatch][HutchUnloadGuard] 首次生效（-Dmdc.hutchUnloadGuard=0|off 照原版）mode=<on|off>
[MinidoracatJavaPatch][HutchUnloadGuard] cancel animal=<動物編號> door=<true|false> cancelled=N atDoor=N anomalies=N
[MinidoracatJavaPatch][HutchUnloadGuard] total cancelled=N atDoor=N anomalies=N
[MinidoracatJavaPatch][HutchUnloadGuard] anomaly reason=<例外類別> cancelled=N atDoor=N anomalies=N
```

`cancelled` 是取消的待辦數，多數動物還在路上。`atDoor` 是其中符合原版進雞舍條件（在走路、離門口不到 2 格、雞舍開著而且沒滿）的次數，是原版會多出幾份的上限：同一格連著兩隻時原版會跳過後一隻，剩下的位置被產蛋箱裡的動物佔住時原版也會拒收。`anomalies` 是檢查自己出錯或寫 console 失敗的次數；待辦先取消才計數，計數出錯不會多一份，切狀態照原版。

**開關**：`-Dmdc.hutchUnloadGuard=0|off` 照原版，預設 on（未知值也是），需重啟。

**守門與驗證**：
- SmokeCheck：這條路上 12 個原版方法本體 SHA 鎖（`removeChunkFromWorld`、`doBehaviorAction`、`enterHutch`、`resetBehaviorAction`、`setDoingBehavior`、三個狀態的 `exit`，以及切狀態走到 `exit` 的 4 個），各配負對照；存在理由（原版仍是先存再切狀態）；全 jar 執行待辦的 10 處逐筆鎖（三個 `exit`、七個當場吃喝的 `try*`），多一處就紅；手術後只差兩個改道點；helper 契約（含負對照）。
- `HutchUnloadGuardTest`（`build.ps1` [9zzzh/10]，on、日誌丟例外、off、jar 原版，共四個 JVM，自驗 argv）：真的 `removeChunkFromWorld`、動物資料儲存、三個狀態的 `exit`、`doBehaviorAction` 與 `IsoHutch.addAnimalInside`。同一格 4 隻、第 2 隻在門口：off 與 jar 原版第 2 隻有兩份、第 3 隻不見（負對照），on 每隻恰一份。18 隻分兩格、9 隻在門口：off 與 jar 原版多 9 份、不見 8 隻，on 恰 18 隻。雞舍關著、滿了、太遠、不在格子上、沒有雞舍、還沒開始走：動物份數與原版相同。其他 10 種待辦原封不動。取消後把待辦重新排給同一隻，照樣走得進雞舍。計數出錯、日誌丟例外都不影響份數，日誌丟 `OutOfMemoryError` 照常往外丟。
- 實機 E2E（專用伺服器 42.23.0＋1 個客戶端，Windows，只載測試探針）：雞舍旁放 18 隻（雞舍容量 20），玩家在下列時機傳送離開，伺服器卸載那一帶後再回來數，每輪關服後再核對存檔。

  |離開的時機|開啟|關閉|
  |---|---|---|
  |20 點，雞自己走回雞舍，裡面有 2 或 3 隻時|2 輪，每輪離開再回來 3 次、第 4 次離開後直接關服：每次都恰 18 隻|1 輪，第 1 次回來就 20 份：3 隻各有兩份、1 隻不見，存檔相同|
  |中午叫雞進雞舍（原版 `callToHutch`），裡面有 2 到 4 隻時|3 輪都 18 隻|1 輪，20 份：4 隻各有兩份、2 隻不見|
  |中午母雞要進雞舍下蛋，裡面有 2 到 4 隻時|2 輪都 18 隻|1 輪，21 份：4 隻各有兩份、1 隻不見|
  |20 點打開關著的門叫雞進去，裡面有 2 隻時|2 輪都 18 隻|1 輪，19 份：1 隻有兩份|
  |中午散步；抱起、放下再放一隻進雞舍|各 1 輪，都 18 隻|各 1 輪，都 18 隻|

  夜間 2 輪的 `cancelled` 都至少 20，`atDoor` 至少 7 與 4，`anomalies` 都是 0。被留在外面的 14 與 16 隻，玩家回來後沒有再下任何指令，85 與 39 秒內全部自己走進雞舍；隔天 7:30 起 91 與 93 秒內 18 隻全部走出來。回來後改用叫的：叫的當下正在走路的雞會忘掉那一次，關閉時也一樣（開啟叫一次進 15 隻、關閉進 14 隻，沒進去的都是當下正在走的），再叫就全部進去。

**部署**：manifest 新增 `zombie/mdc/HutchUnloadGuard.class`，`AnimalPopulationManager.class` 換新（100 個 patched class、338 個命中點、138 個 helper）。只進伺服器包。

**退場**：官方改了這條路上的任何一個方法（SmokeCheck 的 SHA 鎖或存在理由轉紅）就重估；只對調「存」和「切狀態」還不夠，走訪中少一筆仍會跳過下一隻，要 `HutchUnloadGuardTest vanilla` 在新版每隻恰一份才撤刀。撤刀步驟：刪 `patcher/game/zombie/mdc/HutchUnloadGuard.java`、`PatchConfig` 的 `setDefaultState` 改道（`expectedHits` 改回 1，W56 的 `unloaded` 那一筆留著）、`build.ps1` helper 清單一筆與 [9zzzh/10]、`patcher/tests/hutch-unload-guard`、SmokeCheck 的 `checkHutchUnload`（連呼叫點）、`hutchUnloadViolations` 與 `HUTCH_UNLOAD_LOCKED`（W56 那條比對拿掉 `setDefaultState` 的替換），以及 README、`docs/catalog`（條目與開頭的三個數字）和本節。

---

<a id="2eq"></a>
## 2eq. 骰子與抽牌指令的回覆範圍（W134，server，預設 on）

強化伺服器端驗證：不是骰子或抽牌結果的回覆，只回給打指令的人；真正的結果，看得到的人和原版一樣。適用專用伺服器。原版的 `receiveReceiveCommand` 只看指令開頭是不是 roll 或 card，就把回覆送給每一位玩家，沒看有沒有真的骰出點數或抽到牌，所以打錯時的用法說明與「Unknown command」（帶著玩家打的字）也會送給所有人。42.17.0 到 42.19.0 只回本人，42.20.0 起才這樣。已回報官方：[#104395](https://theindiestone.com/forums/topic/104395-42230-mp-dedicated-error-replies-to-mistyped-roll-and-card-commands-are-sent-to-every-player/)。

**玩家看到什麼**：骰子與抽牌的結果，原版會給所有人看的照樣所有人看得到（點數從 1 起算是 [W139](#2ev)）；其他回覆只有打指令的人看得到，文字和原版相同。遊戲裡打的管理員指令也走這裡，回覆照原版只給打的人；伺服器主控台、RCON 與內建 Discord 不經過這裡。

**手術**（4 個命中點，沿用 `GameServer` ClassPatch，都是同形改道）：
- `handleClientCommand` 產生結果的 `ServerOptions.getRandomCard()`（javap offset 127）與 `Rand.Next(int)`（offset 203）改道 `DiceCardReply.card`、`roll`：先呼叫原版，再記下這一次有結果。
- `receiveReceiveCommand` 的兩個 `String.startsWith(String)`（offset 53、67）改道 `DiceCardReply.startsWith`：這一次有結果才照原版比對，沒有就回 false，由原版只回給打指令的人。記號清掉之後才比對與印 log，比對不符或 log 拋例外時不會留到下一個指令。

指令怎麼解析、抽到哪張、回覆的文字都是原版的（骰子的點數另由 [W139](#2ev) 從 1 起算）；修補不另外解析指令文字，只看原版這一次有沒有真的產生結果。伺服器只在主執行緒收這種封包，從產生結果到決定回給誰是同一個呼叫，記號用普通的 static 欄位。

console（第一次有人打指令時印一行）：

```text
[MinidoracatJavaPatch][DiceCardReply] 首次生效 mode=<on|off>（-Dmdc.diceCardReply=on|off） diceRange=<on|off>（-Dmdc.diceRange=on|off）
```

`mode` 是這一刀，`diceRange` 是 W139。

**開關**：`-Dmdc.diceCardReply=on|off`，預設 on（未知值也是），需重啟。`off`（或 `0`）時回給誰照原版；點數由 W139 自己的開關決定。

**守門與驗證**：
- SmokeCheck：`handleClientCommand`、`receiveReceiveCommand` 與 `ChatServer.sendMessageToServerChat` 兩個多載的本體 SHA 鎖，各配負對照；手術後只差改道點；全 jar 只有 `receiveReceiveCommand` 呼叫 `handleClientCommand`，它只由封包表引用，收包的 `mainLoopDealWithNetData` 只有主迴圈呼叫；helper 契約（`roll`、`card` 的指令逐條比對：參數原樣交給原版、記號、傳回，`roll` 只多 W139 的加一；記 log 的 catch 範圍），含負對照。
- `DiceCardReplyTest`（`build.ps1` [9zzzi/10]，on、off、rangeoff、bothoff、logthrow、jar 原版六個 JVM，自驗 argv；rangeoff、bothoff 是 W139 的開關組合）：封包表裡的真回呼從位元組解析指令，真的 `ChatServer` 寫封包，兩條連線各自收。平常的骰子、抽牌與其他指令各組態都送給一樣的人；種子固定的隨機指令 20,000 個，1,056 個有結果，其餘 18,944 個的回覆在 on 沒有一則送到別人那裡，off 與 jar 原版不成立（負對照），而且兩者逐則送給誰都相同；結果以外的回覆文字、結果有沒有送給別人，各組態的 SHA-256 相同。沒有角色的連線與還沒加入聊天的連線也各測一段。logthrow（骰子、抽牌各當一次開服後的第一個指令）：記 log 拋例外時結果照樣送出，拋 `OutOfMemoryError` 時照常外拋，下一個指令都不受影響。
- 實機 E2E（專用伺服器 42.23.0、2 個客戶端）：原版、關閉、開啟各 1 輪，情境不公開。原版與關閉兩輪 PASS。開啟那輪 34 項檢查過 33 項，沒過的是一個客戶端的總則數（收到 14 則，情境寫 13 則）：情境少算了管理員公告給本人的 1 則回條；事後拿兩邊的紀錄逐則比對，作者、內容與順序都相符，沒有重跑。開啟那輪用的是併入 W133 之前的建置，這一刀改到的 `GameServer` 與 `DiceCardReply` 逐位元相同。骰子與抽牌的結果每輪 8 則，三輪都是兩邊逐字相同。不是結果的回覆每輪 4 則（一人 2 則）：開啟時沒有一則送到另一個人那裡，原版與關閉時 4 則都送到（負對照）。認不得的指令、管理員指令、管理員公告與 RCON 三輪相同。

**部署**：manifest 新增 `zombie/mdc/DiceCardReply.class`，`zombie/network/GameServer.class` 換新（100 個 patched class、346 個命中點、139 個 helper）。只進伺服器包。

**已知限制**：還沒加入伺服器聊天的連線收不到只回本人的回覆，原版對每一個指令都是這樣，這一刀不改。

**退場**：官方自己限制回覆的範圍，或 SmokeCheck 的 SHA 鎖轉紅時重估。只撤這一刀（W139 還要留）：刪 `PatchConfig` 的 `getRandomCard()` 與 `receiveReceiveCommand` 改道，`handleClientCommand` 的 `expectedHits` 改成 1；刪 helper 的 `card`、`startsWith`、記號與 `ON`，首次生效那一行移到 `roll`；`build.ps1` 拿掉 off、bothoff；測試與 SmokeCheck 留下點數那幾項，以及 `DICE_CARD_LOCKED` 裡 `handleClientCommand` 的鎖（W139 也靠它）。W139 也要撤時才整個拿掉：`patcher/game/zombie/mdc/DiceCardReply.java`、`PatchConfig` 的 `handleClientCommand` 與 `receiveReceiveCommand` 兩段、`build.ps1` helper 清單一筆與 [9zzzi/10]、`patcher/tests/dice-card-reply`、SmokeCheck 的 `checkDiceCardReply`（連呼叫點）、`onlyInsns`、`DICE_CARD_LOCKED`、`DICE_RANGE_LOCKED`。

---

<a id="2er"></a>
## 2er. 單人：引擎、警笛或警報開著時走遠，回來後大燈開關管不到地面的光（W135，client，預設 on；client 包 0.3.19 起，三個版本都有）

**症狀**（單人；TIS [#100379](https://theindiestone.com/forums/topic/100379-42-stable-bug-with-headlights/)）：下車時引擎還在運轉，或警笛、警報開著，走到車從畫面上消失再回來，之後大燈開關只改儀表與車燈的樣子，地面的光留在離開時的狀態：離開時關著就再也照不亮，離開時開著就關不掉。車頂警示燈不受影響。熄火、關警笛、關警報再離開，或只在附近走動（車沒有卸載）都不會發生。多人連線不會發生。

**根因**（javap 對 42.23.0 jar）：
- 引擎拿來照地面的是 `BaseVehicle.lights`：`LightingJNI.checkLights()V` 每次光照更新經 `getLightCount`、`getLightByIndex` 走這份清單。它只在 `createPhysics` 建立，內容是那一刻車上每一個有燈的零件。
- 引擎運轉、警笛或警報開著的車離開已載入範圍時，改由 `VirtualVehicle` 在背景模擬，零件（`VehicleParts`）跟著它走。玩家回來時 chunk 建一台新的 `BaseVehicle`，`addToWorld(Z)V` 先跑 `createPhysics`（照新車自己的零件建好 `lights`），接著 `VirtualVehicleManager.removeFromMeta` → `VirtualVehicle.removeFromMeta` offset 17 的 `BaseVehicle.adoptParts` 才把背景那一份零件換上來。
- 42.23 的 `adoptParts` 會重綁 `models`（42.22 的 [W108](#2dp)），沒有動 `lights`。清單裡全是被換掉的舊零件，大燈開關改的是現在的零件，照明一直讀舊的那一份。`addToWorld` 只在單人（不是伺服器、也沒有連線）時才呼叫 `removeFromMeta`，所以只有單人會壞。

**手術**：`VirtualVehicle.removeFromMeta` 內唯一的 `invokevirtual BaseVehicle.adoptParts` 1:1 改道 `VehicleLightRebind.adoptParts(BaseVehicle, VehicleParts)`：先照原版呼叫 `adoptParts`（不在 try 內，例外照原版外拋），車上的零件真的換了一份時，照 `createPhysics` 同一個迴圈清空並重建 `lights`。沒換零件時不動清單：原版的三個提早 return（零件是 null、腳本不同、零件已經屬於某一台車），以及 `stopUpdatingInMeta` 把零件還給原來那台車。

**kill switch**：`-Dmdc.vehicleLightRebind=off`（或 `0`）照原版，需重啟。每次重建在 console.txt 記一行 `[MinidoracatJavaPatch][VehicleLightRebind] rebuilt #<次數>: <幾> light(s) of <車的腳本>`，一台車從背景回來一次才有一行。找不到 `lights` 欄位（別的 MOD 換了 `BaseVehicle`）時記一行並照原版。

**守門與驗證**：
- Patcher：`VirtualVehicle.removeFromMeta` 1 個命中點。
- SmokeCheck（標準、省記憶體、相容版）：存在理由——這條路上的 7 個原版方法鎖本體 SHA-256、各附負對照（`BaseVehicle` 的 `createPhysics`、`addToWorld`、`adoptParts`、`getParts`、`getLightCount`、`getLightByIndex`，與 `VirtualVehicle.removeFromMeta`；官方改到其中任何一個就轉紅）；全 jar 只有 `VirtualVehicle.removeFromMeta` 引用 `adoptParts`；`BaseVehicle` 裡碰 `lights` 的只有建構子與上面的 `createPhysics`、兩個讀取方法；`checkLights` 經 `getLightByIndex` 讀清單。手術後 `removeFromMeta` 只有改道不同、`VirtualVehicle` 其他方法不變；helper 恰一個 `adoptParts` 而且方法內沒有 try，寫 log 的例外不外拋。
- `VehicleLightRebindBehaviorTest`（裸 JVM、全用真 class，經真的 `VirtualVehicle.removeFromMeta`；原版 jar 跑一次，三個版本各跑 on、off）：12 顆燈的車收養後，on 每一顆都是車上現在的零件、照零件順序，off 與原版 12 顆全是舊零件（負對照）；清單從 0 顆變 2 顆、從 2 顆變 0 顆都跟著換；再收養一次、腳本不同、背景車沒有零件、拿回自己的零件都不重建。

**實機**（2026-12-25 至 26，42.23.0 `bda9fe80f6`，單人，`-debug`，1920×1080，遊戲時間 02:00，沒有殭屍；家族情境 `vehicle-light-rebind`）：角色坐在車上，讀車頭正前方第 8 格那一格的 R+G+B，每次切換後等 1.8 秒、連讀 1.5 秒（約 30 次）。亮是 2.678，暗是 0.553。一趟是「走到車消失、再等 8 秒、走回來」：離車 77.5 格時車還在，85.5 格時不見（原版有一輪是 1512×949，69.5 格還在、77.5 格不見）。回來後開、關、開各讀一次，三次都對才算正常。

|情況（原版轎車與警車）|原版|修補版（標準版）|
|---|---|---|
|引擎開著走遠|18 趟全壞|13 趟全正常|
|熄火、警笛開著走遠|3 趟全壞|1 趟正常|
|熄火、警報響著走遠|1 趟壞|1 趟正常|
|熄火走遠|7 趟全正常|2 趟全正常，沒有重建|
|引擎開著，只離車 12 格|7 趟全正常|1 趟正常，沒有重建|
|存檔重載時角色在 400 格外，15 秒後回到車旁（轎車與警車引擎開、小車熄火）|3 台：引擎開的 2 台壞，熄火的正常|3 台全正常，引擎開的 2 台各重建一次|
|存檔重載時角色在車旁（同樣 3 台）|3 台全正常|3 台全正常，沒有重建|

- 修補版每次從背景回來 console 恰好多一行 `rebuilt`：`jpi14-f1` 6 行、`jpi14-f2` 5 行、`jpi14-f3` 4 行，和各輪從背景回來的趟數相同。
- 修好的車再動它也正常（`jpi14-f2`）：熄火再發動、下車再上車、兩顆前燈燈泡拆下（開燈照不亮地面）再裝回、引擎開著再走遠一次、熄火再走遠一次。
- 警示燈在走遠前後、原版與修補版都一樣：車身周圍最亮一格，開著 1.067 或 1.118（依生出來的警車款式），關掉 0.553。
- 12 顆燈的 MOD 廂型車（`ATA_VanDeRumbaGardenia`，標準版同時開著 [W126](#2ej)；離車 70.0 格還在、78.0 格不見），引擎開著走遠：原版 6 趟全壞，12 顆全是舊零件；修補版 4 趟全正常（離開時燈關 3 趟、燈開 1 趟），亮暗同上。它的車頂燈跟著大燈開關走，但零件滿 1 個遊戲分鐘才更新一次，所以切燈後要先等 2.5 個遊戲分鐘再讀（`jpi14-fm3`、`jpi14-vm3`）；燈開著離開另有 2 趟切燈後立刻讀，量到的是還沒更新的車頂燈（2.106 與 2.086），不計入。
- 特斯拉 Cybertruck（MOD 車），引擎開著走遠：大燈與另有開關的車頂燈，原版各 2 趟全壞，修補版各 2 趟全正常。車頂燈開 3.000、關 0.553。
- `-Dmdc.vehicleLightRebind=off`：引擎開著走遠 4 趟全壞，和原版一樣（`jpi14-off`）。
- 相容版加 PZ Optimization（`2f1dd6da`，兩個 agent 都啟用）：引擎開著走遠 4 趟全正常（`jpi14-cmp`）。
- 不載任何 MOD：兩個全新存檔把 TIS 稿的四段指令貼進遊戲內的主控台。回來後打開原本關著的大燈、關掉原本開著的大燈，原版讀到 0.553 與 2.678（剛好相反，`jpi14-con-v`），修補版讀到 2.678 與 0.553（`jpi14-con-f`）。
- 多人（原版專用伺服器加一個客戶端）：引擎開著走遠，原版客戶端 4 趟、修補版客戶端 2 趟都正常，修補版沒有重建（`jpi14-mp`）。

**部署**：client 包 0.3.19 起，三個版本都有。patched class +1（`VirtualVehicle`）、命中點 +1、helper +1（`zombie/mdc/VehicleLightRebind.class`）。

**退場**：官方在收養時重建 `lights`，SmokeCheck 的存在理由轉紅時撤刀：刪 `VehicleLightRebind.java`、`VehicleLightRebindBehaviorTest.java`、`PatchConfig` 的 `VirtualVehicle` ClassPatch 與 `clientCompat()` 清單一筆、`build-client.ps1` 的 helper 一筆與兩段行為測試、SmokeCheck 的 W135 一段。

---

<a id="2es"></a>
## 2es. 動物不查鍵盤（W136，server，預設 on）

**成本**：動物在程式裡繼承玩家，也帶著玩家的 `CharacterInputComponent`。`frameStep()` 每幀更新 11 個按鍵計時器，每個都讀一次系統時間、查幾次按鍵；伺服器沒有鍵盤，答案永遠是「沒按」。

**手術**（1 個命中點，新 ClassPatch `CharacterInputComponent`）：`frameStep()` 唯一的 `updateToggleButtons()`（javap offset 5）同形改道 `AnimalUpdateCuts.updateToggleButtons`。伺服器上的動物不呼叫它；玩家、客戶端、`frameStep()` 裡的另一個呼叫（搖桿）、動物身上其他元件的 `frameStep()` 都照原版。

**為什麼結果相同**：沒有人按鍵時，`updateToggleButtons()` 只會讓計時器停在「沒按」，並清掉 `forceAim`、`forceRun`、`forceSprint`。原版沒有程式對動物設這三個旗標；有模組設了，那一幀就照原版更新，由原版清掉。

**開關**：`-Dmdc.animalInputSkip`，預設 on（未知值也是），`0` 或 `off` 照原版，需重啟。console 第一次生效印一行：

```text
[MinidoracatJavaPatch][AnimalUpdateCuts] W136 首次生效：動物不更新按鍵狀態（-Dmdc.animalInputSkip=0|off 原版）
```

**守門與驗證**：
- SmokeCheck：`updateToggleButtons`、它呼叫的三個 `updateToggleTo…` 與 `TimedInputHandler.updateState` 的本體 SHA 鎖；三個 force 旗標全 jar 只有各自的 setter 寫；手術後只差改道點；helper 裡只有寫紀錄接例外，附放寬與縮小 catch 的負對照。
- `AnimalUpdateCutsTest`（`build.ps1` [9zzzj/10]，on、logthrow、off、jar 原版四個 JVM）：真的 `frameStep()` 與 11 個計時器。動物 100 幀在 on 更新 0 次、其他組態 100 次；玩家一律 100 次；更新過與沒更新過的元件，所有不帶參數的按鍵查詢答案都相同；模組設的三個旗標下一幀就清掉；不是伺服器時照原版。

**實測**：見 [2eu](#2eu) 的「實測」。

**部署**：manifest 新增 `zombie/mdc/AnimalUpdateCuts.class` 與 `zombie/characters/component/CharacterInputComponent.class`。只進伺服器包。

**退場**：官方讓伺服器或動物不更新按鍵，或 SHA 鎖轉紅時重估。撤刀：刪 `PatchConfig` 的 `CharacterInputComponent` ClassPatch、`AnimalUpdateCuts` 的 `updateToggleButtons`、SmokeCheck 與測試的 W136 部分。

---

<a id="2et"></a>
## 2et. 推不動的小動物不找鄰居（W137，server，預設 on）

**成本**：每隻動物每幀跑一次 `separate()`，掃自己和周圍共 9 格，找重疊的角色，把自己推開一點。原版把雞、兔、鼠、浣熊、火雞、仔豬、羔羊設成 `collidable=false`：這些動物不會被推開，掃到誰都不移動，擠在一起時成本卻最高。

**手術**（2 個命中點，沿用 W18 的 `IsoAnimal` ClassPatch）：`updateInternal()` 的兩個 `separate()`（javap offset 46 客戶端分支、125 伺服器分支）改道 `AnimalUpdateCuts.separate`。伺服器上 `adef.collidable` 是 false 的動物不掃；大型動物照掃、照推。

**為什麼結果相同**：`collidable=false` 的動物在三層 `isPushedByForSeparate` 都回 false，掃描不會改牠的位置。剩下的效果只有兩個，有人用到時就照原版掃：
- 有模組監聽 Lua 事件 `OnCharacterCollide`（每次即時看監聽清單，模組中途加入或移除都算）；
- 世界裡有可推動物件（`IsoPushableObject`）。原版只在關閉世界時清這份清單，所以有模組放過一個，到重啟前都照原版掃。

別人掃到小動物完全不變：玩家衝刺撞到動物會跌倒、跑步穿過，都由玩家自己的 `separate()` 判斷；殭屍與大型動物也是。種類設定讀的是 `collidable`，其他模組加的小動物自動適用。

**開關**：`-Dmdc.smallAnimalSeparateSkip`，預設 on（未知值也是），`0` 或 `off` 照原版，需重啟。console 各印一次：

```text
[MinidoracatJavaPatch][AnimalUpdateCuts] W137 首次生效：推不動的小動物不找鄰居（-Dmdc.smallAnimalSeparateSkip=0|off 原版）
[MinidoracatJavaPatch][AnimalUpdateCuts] W137 照原版找鄰居：有模組監聽 OnCharacterCollide，或世界裡有可推動物件
```

**守門與驗證**：
- SmokeCheck：`separate`、`collideWith`、三層 `isPushedByForSeparate`、`IsoPlayer.updateInternal1` 的本體 SHA 鎖；`IsoAnimal` 與子類不覆寫 `separate`／`isPushedByForSeparate`／`collideWith`；跑步撞人用的 `runningTime` 只在動物走不到的 `IsoPlayer.updateInternal2` 寫；`updateInternal` 手術後只差兩個 `separate` 與 W18 的 `updateLOS`。
- `AnimalUpdateCutsTest`（同 W136）：母雞和小雞、牛、玩家疊在同一格掃 100 次，原版碰撞 300 次、位置不變，on 掃 0 次、位置相同；牛照掃照推；玩家掃描照原版；有監聽、監聽移除、有可推動物件、不是伺服器各測一段。

**實測**：見 [2eu](#2eu) 的「實測」。

**部署**：同 W136 的 helper；`zombie/characters/animals/IsoAnimal.class` 換新。只進伺服器包。

**退場**：官方讓推不動的動物不掃，或 SHA 鎖轉紅時重估。撤刀：刪 `PatchConfig` 的 `separate` 改道（`expectedHits` 3 → 1）、`AnimalUpdateCuts` 的 `separate` 與 `scanHasEffect`、SmokeCheck 與測試的 W137 部分。

---

<a id="2eu"></a>
## 2eu. 遠處沒在動的動物每 4 幀更新一次（W138，server，預設 observe）

**成本**：伺服器把載入範圍內的每隻動物都當成「就在玩家旁邊」每幀更新。大型農場附近沒人，幾百隻站著不動的牛和雞仍然每幀各跑一輪。

**做法**：原版單機本來就會把遠處的東西放進「每 4 幀更新一次」的 QUARTER 桶，那一次的 `perObjectMultiplier` 是 4，照時間算的計時器自動補足；專用伺服器一律放 FULL。W89 的 `IdleVehicleThrottle.add` 把動物轉給 `FarAnimalThrottle.add`，由它決定放哪個桶。

**哪些動物會降頻**：離每個玩家都超過 20 格（野生動物的警戒距離比 20 格遠時用警戒距離，不看樓層），而且沒有在做任何事。以下任何一種都照原版每幀更新，心跳行記在括號裡的原因：
- 離玩家 20 格以內（`near`）；
- 在走、在尋路、上一次更新有移動、往下掉（`moving`）；
- 吃、喝、交配、擠奶、進雞舍等待辦中，被牽、被抱、被引誘，在車上、在雞舍、在掛鉤上，待機小動作播放中（`acting`）；
- 警戒、看到東西、聽到聲音、打架、撞柵欄、被殭屍盯上（`alert`）；
- 著火、站在火上、車子正要撞上、被攻擊過、受擊反應中、野生動物受傷、死亡（`hurt`）；
- 懷孕而且壓力超過 75（`pregnant`）：流產的門檻是 80，原版每次更新擲一次骰；
- 這一組可能換小時，或這小時還沒結算（`hour`）；
- 找吃喝、閒晃、畜牧區檢查、坐下起身的計時器快到期（`timer`）。

**一組 4 幀**：只在一組的第一幀做完整判斷，符合就前 3 幀不跑、第 4 幀跑一次 ×4。中途每幀仍檢查距離、動作、警戒、受傷與懷孕，任何一項成立，那一幀就照原版更新；已經略過的 1–3 幀不補。剛載入、剛下車、剛出雞舍的動物先照原版更新到下一組，所以 ×4 恰好涵蓋上次更新以後的 4 幀。

**動物的狀態各照什麼算**（42.23.0 逐段讀碼；SmokeCheck 鎖住這些方法，改版就要重做這張表）：

|狀態|原版怎麼算|降頻時|
|---|---|---|
|飢餓、口渴、健康、餓死渴死老死|換小時算一次|那一次照原版每幀更新，結果相同|
|成長、年齡、懷孕天數、生產|換小時算一次|同上|
|產奶、羊毛、羽毛、產蛋、糞便|換小時算一次|同上|
|壓力|照時間累加|×4 補足|
|找吃喝、閒晃、畜牧區檢查、找媽媽、坐下起身|照時間倒數|倒數 ×4 補足；到期前後照原版每幀更新|
|流產|壓力超過 80 的懷孕動物每次更新擲一次|壓力超過 75 就不降頻|
|待機小動作|每次更新擲一次（1/1000 左右）|機率乘 4，次數相同|
|看殭屍、看玩家（[W18](#2af)）|每次更新掃一次|照涵蓋的幀數補|
|腳印|只有虛擬動物會留|不受影響|

**手術**（2 個命中點，新 ClassPatch `BaseAnimalBehavior`）：`wanderIdle()` 兩次讀 `idleEmoteChance`（javap offset 330、646）改道 `FarAnimalThrottle.idleEmoteChance`。放哪個桶沿用 W89 在 `startFrame()` 的命中點。

**W18 一起改**：`AnimalLosGate` 原本遇到隔幾幀更新的動物就不節流。改成數「這次更新涵蓋的幾幀裡輪到幾次」，0 次略過，h 次就把 `perObjectMultiplier` 暫設成 h 掃一次。心跳欄位 `lodPassthrough` 改名 `lodSpan`，是走這條路的更新次數；W138 是 observe 或 off 時恆為 0。

**W89、W95 的判讀**：W89 的 `off` 不再把動物排除在外，動物由 W138 的開關決定；W95 的 sim 探針仍在最前面，數的是「這一幀在場的動物」，on 時不等於實際更新的次數。

**模式**（`-Dmdc.farAnimalThrottle`，需重啟）：
- `2|observe`（預設，未設與未知值都是）：全部照原版每幀更新，只記有幾隻符合、能少更新幾成、其他的為什麼不行。
- `1|on`：降頻。
- `0|off`：照原版，不判斷、不記 log。

判斷時拋例外，那隻動物照原版更新，整個功能到重啟前停用並記一行。`GameServer.fastForward`（全員睡覺的快轉）、或 4 幀的倍率加起來超過 40（約 4.8 FPS 以下）時全部照原版：原版倍率到 40 以上會換算法。

```text
[MinidoracatJavaPatch][FarAnimalThrottle] 首次生效 mode=<observe|on> raw=<值>（…）
[MinidoracatJavaPatch][FarAnimalThrottle] beat mode=<observe|on> frames=<n> fullFrames=<n> animals=<n> eligible=<%> saved=<%> woken=<n> | near=<%> moving=<%> acting=<%> alert=<%> hurt=<%> pregnant=<%> hour=<%> timer=<%> | anomalies=<n>
```

**判讀**（每 5 分鐘一行）：`animals` 是平均每幀的動物數；`eligible` 是一組開始時符合的比例；`saved` 是少更新的比例，observe 時是假設開啟的上限；`fullFrames` 是全部照原版的幀數；`woken` 是中途恢復的次數；直線後面是不符合的原因，合起來加 `eligible` 是 100%。`anomalies` 必須是 0。

**不處理**：
- ×4 用的是當幀的 FPS。幀率忽快忽慢時，合起來算的時間和逐幀相加差一點，長期平均相同。
- 恢復每幀更新的那一組少算 1–3 幀的時間（10 FPS 約 0.1–0.3 秒）。
- 殭屍在遠處靠近、別的動物撞上來、毒氣、幼獸重新找媽媽，反應最多晚 3 幀；附近有好幾個聲音時，只看更新那一幀最響的。
- 遠處的客戶端收到的定時同步從每 1 秒變成每 4 幀對齊一次（12 FPS 約 1–1.3 秒一次）；玩家走進 20 格就恢復。
- `OnCharacterCollide` 對疊在一起又都不動的遠處動物，次數變成四分之一。
- 原版 QUARTER 桶更新動物時拋例外，`perObjectMultiplier` 會停在 4 直到下一幀的 FULL 桶；原版 FULL 桶也沒有保護，只是值本來就是 1。

**守門與驗證**：
- SmokeCheck：上表用到的原版方法本體 SHA 鎖（`FAR_ANIMAL_LOCKED`，含 `AnimalData` 的整點結算、`BaseAnimalBehavior.update`／`wanderIdle`、`IsoAnimal.updateInternal`／`updateStress`、`GameTime`），各配負對照；`idleEmoteChance` 全 jar 只有 `wanderIdle` 讀 2 次、都直接交給 `Rand.NextBool`；`perObjectMultiplier` 只有桶寫；`IsoWorld.updateInternal` 第一件事是幀號加一（改成加二會紅）；helper 每隻動物恰好放進一個桶、不寫任何物件欄位、catch 範圍，附負對照。
- `FarAnimalThrottleTest`（`build.ps1` [9zzzk/10]，observe、on、on 記 log 拋例外、on 判斷拋例外、off、jar 原版六個 JVM）：真的排程器與桶。400 幀每隻約 100 次、倍率加總恰等於經過的幀數；4,000 幀的計時器每一次到期都和每幀倒數同一幀；20 格邊界、野生警戒距離、71 個玩家；45 種照原版的狀態各記在對的原因、拿掉就降頻；組中走近或被攻擊同一幀就更新；離開世界 1–9 幀再回來 36 種，回來那一幀就更新。
- `AnimalLosGateTest`（[9o/10]）：每 4 幀更新一次的動物，掃描次數與每幀更新時相同，暫改的倍率在例外時也還原。

**實測**（2026-12-26 到 12-27，專用伺服器、9950X3D、10 FPS、正式服的 `-Dmdc.*` 開關；W136–W138 一起量，同一個伺服器裡對同一群動物切換開關）。

主執行緒每幀 CPU 毫秒，各 1,000 隻，每段 40 秒，平均 [最小–最大]：

|場面|三項全關|只 W136|只 W137|只 W138 on|三項全開|
|---|---|---|---|---|---|
|混養圍場（22–27% 的動物在玩家 20 格內）|19.44 [18.31–20.51]，6 段|18.34 [18.03–18.79]，4 段|18.45 [17.87–18.83]，4 段|13.76 [13.50–14.02]，4 段|12.65 [12.14–13.06]，4 段|
|大鼠擠在 24×24 格|17.81 [16.71–20.55]，6 段|沒量|14.54 [14.34–14.74]，4 段|9.03，2 段|7.38 [6.73–8.01]，4 段|
|24–62 格外的圍場|20.40 [18.71–22.96]，4 段|沒量|沒量|沒量|13.21 [12.30–14.34]，4 段|
|沒圍欄的家畜|19.97 [18.55–22.08]，4 段|沒量|沒量|沒量|12.24 [11.06–13.66]，4 段|
|野生動物|17.11 [15.58–18.15]，4 段|沒量|沒量|沒量|9.66 [8.89–10.34]，4 段|

W138 observe 是 19.65（2 段），和全關的差距在重跑誤差內。on 時少更新 38–62%。

W138 on 和每幀更新比，同一個圍場裡照動物編號分兩組：
- **四個遊戲天**（2 輪，每輪開始 312 隻、8 個圍場、一半有飼料，少更新 17–40%）：第 95 小時減去自己開頭的變化，兩組差了飢餓 −0.009、口渴 −0.015、壓力 −0.57、健康 +0.001、體型 −0.00006、體重 −0.004；把同一批動物隨機重新分組，本來就會差 ±0.011、±0.013、±0.44、±0.003、±0.00004、±0.024。走動時間有飼料 45.7% 對 45.6%、沒飼料 56.6% 對 56.5%。羊毛長多快看基因，扣掉基因與壓力後兩組都是預期的 0.995。108 隻生產、32 隻壓力拉高的母羊流產，兩組都在同一個整點。
- **長大與死亡**（4 輪、各 26 遊戲小時；動物多半在找吃的，少更新 3–18%）：416 隻幼獸全在同一個午夜長大。448 隻餓死、渴死或老死裡，每小時扣血固定的 425 隻都死在用自己的扣血速度算出來的整點；另外 23 隻中途吃到飼料、扣血變慢，兩組都有。
- **兩個玩家**（20 輪，其中 12 輪有一人走到最近 2.1–4.8 格再走遠；重連 4 次，2 次在降頻打開時）：客戶端看到的位置和伺服器差多少，扣掉走動比例後開和關差 0.0003 格（95% 範圍 −0.036 到 +0.038）。

W137 on 和原版比：走路、跑步穿過母雞和兔子、衝刺撞上去跌倒、牛擋住去路（各 2 輪）；母雞、豬羊、兩頭牛、殭屍和母雞、殭屍和牛疊在一起時誰被推開多少（各 3 輪）；抓起放下、被打、野兔逃跑，都相同。

沒量：10 FPS 以外的幀率、真人玩家、超過四個遊戲天。

**部署**：manifest 新增 `zombie/mdc/FarAnimalThrottle.class` 與 `zombie/characters/animals/behavior/BaseAnimalBehavior.class`，`zombie/mdc/IdleVehicleThrottle.class`、`zombie/mdc/AnimalLosGate.class` 換新。W136–W138 合計 102 個 patched class、351 個命中點、141 個 helper。只進伺服器包。先以 observe 上線看一個晚峰的 `eligible`、`saved`，再決定要不要切 on。

**退場**：官方自己在伺服器分級更新動物，或 SHA 鎖轉紅時重估。撤刀：`IdleVehicleThrottle.add` 的動物分支改回 `bucket.add`，刪 `FarAnimalThrottle.java`、`PatchConfig` 的 `BaseAnimalBehavior` ClassPatch、`build.ps1` helper 一筆與 [9zzzk/10]、`patcher/tests/far-animal-throttle`、SmokeCheck 的 `checkFarAnimalThrottle` 與 `FAR_ANIMAL_LOCKED`；W18 的 `span()`／`turns()` 留著也成立（原版恆為 1）。

---

<a id="2ev"></a>
## 2ev. 骰子指令從 1 起算（W139，server，預設 on）

**症狀**：遊戲內的 `/roll 6` 只會骰出 0～5，永遠沒有 6；`/roll 20` 是 0～19，`/roll 1` 永遠是 0。同一款遊戲裡，拿骰子用右鍵選單擲（例如「Roll One Dice」）是 1～6。適用專用伺服器。42.17.0、42.20.0 與 42.23.0 都是這樣。已回報官方：[#104399](https://theindiestone.com/forums/topic/104399-42230-mp-dedicated-the-roll-chat-command-never-rolls-the-highest-number-and-can-roll-0/)。

**根因**（javap 對 42.23.0 jar）：`GameServer.handleClientCommand` 的 roll 分支用 `Rand.Next(int)`（offset 203，全方法唯一一處），它傳回 0 到 N-1，回覆又直接把這個數字接在「obtains」後面。右鍵選單走的 `RecipeCodeOnCreate.rollDice` 用 `Rand.NextInclusive(1, N)`。

**玩家看到什麼**：`/roll N` 骰出 1～N，每一面的機率相同。文字、音效、誰看得到都不變。面數 0 或負數時原版固定回 0，照原版。抽牌不受影響。

**手術**：沒有新的命中點。[W134](#2eq) 已經把這個 `Rand.Next(int)` 改道 `DiceCardReply.roll`；它先照原版抽，面數是正數才把結果加一。不改用 `NextInclusive(1, N)`：面數 0 會變成 1、負數可能得到負的點數，最大整數會溢位。面數是正數時亂數一樣只抽一次，同一個亂數狀態下就是原版的點數加一；0 與負數照原版不抽。

**開關**：`-Dmdc.diceRange=on|off`，預設 on（未知值也是），需重啟。`off`（或 `0`）點數照原版。和 `-Dmdc.diceCardReply` 互相獨立；首次生效那一行（見 2eq）的 `diceRange` 是這一刀的狀態。

**守門與驗證**：
- SmokeCheck：`Rand.Next(int)`、`RandAbstract.Next(int)` 與 `RandAbstract.Next(int, Random)` 的本體 SHA 鎖（「0 到 N-1、面數不是正數就回 0」是這一刀的前提），`Rand` 用的 `RandStandard` 沒有另外覆寫這兩個 `Next`，各配負對照；`roll` 的指令與跳轉落點逐條比對，拿掉加一、面數 0 也加一、改讀 W134 的開關、跳轉落在加一之前都會紅。呼叫點的鎖在 W134。
- `DiceCardReplyTest`（`build.ps1` [9zzzi/10]，兩個開關的四種組合、logthrow 與 jar 原版共六個 JVM）：亂數源換成照順序交出每一面，從封包一路跑到兩條連線收到的字。1、2、6、20、100 面逐面核對，開啟時恰好是 1～N，關閉與 jar 原版恰好是 0～N-1（負對照）；每次恰抽一次亂數。面數 0 與 -3 不抽、回 0；最大整數的最後一面不溢位；抽亂數拋例外時照原版回用法說明，不算結果。
- 實機 E2E（專用伺服器 42.23.0、2 個客戶端，一般帳號擲、管理員旁觀，2026-12-27）：原版與開啟各 1 輪，兩輪 PASS，兩邊收到的點數與順序逐則相同。`/roll 6` 60 次：原版 0～5 都有、沒有 6，開啟 1～6 都有、沒有 0；`/roll 2` 20 次：原版 0 與 1，開啟 1 與 2；`/roll 1` 3 次：原版都是 0，開啟都是 1；`/roll 0` 1 次兩輪都是 0。對照：同一輪拿同一顆骰子用右鍵選單擲 40 次，兩輪都是 1～6。60、20、40 次是單輪抽樣，每一面機率相同是由上面的逐面測試證明，不是由這兩輪。關閉（`-Dmdc.diceRange=off`）沒有實機測，只在上面的測試裡。開啟那輪用的是審查修正前的建置，和 `576bd26` 的建置除了版本資訊，每個 class 逐位元相同。

**部署**：`zombie/mdc/DiceCardReply.class` 換新；100 個 patched class、346 個命中點、139 個 helper 都不變。只進伺服器包。

**退場**：官方把點數改成從 1 起算，或 SmokeCheck 的 SHA 鎖轉紅時重估。只撤這一刀：刪 `DiceCardReply.roll` 的加一與 `FROM_ONE`、首次生效那一行的 `diceRange`；測試的 `faces`、`fromOne` 與 `rangeoff`／`bothoff`（`/roll 1` 的期望改成當版原版的點數：官方修好是 1，還沒修就退回是 0），`build.ps1` 那兩個 JVM；SmokeCheck 的 `DICE_RANGE_LOCKED`、`inheritsNext`、加一那幾條指令與它們的負對照；W134 還要靠 `roll` 記下有結果，改道留著（官方換了亂數方法時改道要跟著換）。

---

<a id="2ey"></a>
## 2ey. 動物屍體爛光被清掉時也通知玩家端（W142，server，預設 on）

**症狀**（[issue #16](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/16)）：多人遊戲裡，動物屍體放到腐爛時間到，伺服器把牠清掉，附近玩家的畫面上卻還躺著。之後死在同一格的動物也跟著出問題：玩家看得到牠倒在地上，但是撿不起來、不能屠宰，重新登入或走遠再回來才恢復。適用專用伺服器，42.23.0。已回報官方：[#104527](https://theindiestone.com/forums/topic/104527-42230-mp-dedicated-rotted-animal-corpses-stay-on-players-screens-and-animals-that-die-there-later-cannot-be-picked-up-or-butchered/)。

**根因**：`IsoDeadBody.updateBodies` 清人類屍體時先對所有玩家送 `RemoveCorpseFromMap`，再把屍體移出世界。動物屍體改走 `updateAnimalRotting`，到期時直接 `removeFromWorld()`（javap offset 173）＋`removeFromSquare()`，沒有通知。玩家端留著那具屍體，那一格的移動物件比伺服器多一個；之後死在同一格的動物要等「格子裡的數目和伺服器說的序號相同」才會變成屍體，數目永遠多一，就一直停在「死掉的動物」。

**手術**（1 個新命中點，`expectedHits` 1）：`updateAnimalRotting` 內唯一的 `IsoDeadBody.removeFromWorld()` 同形改道 `AnimalCorpseNotify.removeFromWorld`：和人類屍體一樣，先送 `RemoveCorpseFromMap` 再照原版移除。只送給可能載入了那一帶的玩家：伺服器記的玩家位置起算、伺服器記錄的整個載入寬度以內（視畫面大小，東西、南北各 96～152 格）。屍體編號只有 16 位元，存檔裡放很久才又載入的屍體可能和別處的新屍體同號，像人類屍體那樣送給全服會讓遠處玩家的畫面上少一具不相干的。也不用原版撿起屍體的那種「附近」（64～88 格）：坐在車上時玩家端會往行進方向多載一段（時速 100 公里的駕駛約 20 格），開車回農場時，離開期間就到期的屍體正好在那一段被清掉，會漏送。同號的風險因此縮小到這個範圍內，沒有完全排除；玩家端只認編號，正好在這一帶也有同號的屍體才會少一具。封包帶的是屍體編號，玩家端照編號找，不會刪到同一格的另一具；玩家端本來就會處理這個封包（撿起、屠宰完、人類屍體都用它），不必裝任何東西。不改 `removeFromWorld` 本體：區塊卸載、撿起、關服也走它，那些不能通知。什麼時候清、清哪一具都照原版。

**不處理的**：
- 屍體到期的那一刻還沒登入完的玩家不在收件名單裡；已經登入、但拿到的那一帶資料裡還有這具而通知先到的玩家，通知會找不到屍體。這兩種情況畫面上可能多留一具，到下次重新載入那一帶為止。人類屍體在原版也一樣。
- 第二隻死在同一格、玩家端還沒把牠變成屍體的那段時間裡，第一具剛好離開那一格（被拿走，或正好這時到期），第二隻仍會停在「死掉的動物」：伺服器給的序號是第一具還在時算的。之後死在那格的也可能跟著卡住，直到兩邊的數目又相同，或重新載入那一帶。被拿走時原版就會這樣；正好這時到期的那一種，原版是第二隻正常、之後死在那格的卡住。
- 屠宰選單會改腐爛階段（`IsoDeadBody.changeRotStage`），那裡也有同樣的漏送；原版 Lua 傳進去的值到不了清除那一階，所以沒有動。

console（第一具到期時印一行；前 20 具逐筆印，之後每 5 分鐘最多一行，數字都是開服以來的累計）：

```text
[MinidoracatJavaPatch][AnimalCorpseNotify] 首次生效（-Dmdc.animalCorpseNotify=0|off 照原版）mode=<on|off>
[MinidoracatJavaPatch][AnimalCorpseNotify] expired DeadBody-<編號> total=N notified=N anomalies=N
```

`total` 是進到到期處理的次數（一具一次；移除時出現致命錯誤、下一幀重來的會再算），`notified` 是送通知的呼叫正常返回的次數（一具一次；附近沒有玩家也算，不代表每個玩家都收到），`anomalies` 是送通知或寫 console 出錯的次數；出錯時屍體照樣移除。單一玩家的連線送出失敗，原版自己接住並記錄的不算在 `anomalies`，沒接住、傳到本刀的才算。

**開關**：`-Dmdc.animalCorpseNotify=0|off` 照原版，預設 on（未知值也是），需重啟。

**守門與驗證**：
- SmokeCheck：清屍體、送封包、玩家端照編號移除這條路上 15 個原版方法本體 SHA 鎖（含玩家端收封包的入口與決定收不收的兩個判斷、載具往前多載的算法），各配負對照；存在理由（原版清人類屍體前送一次、清動物屍體時什麼都沒送，官方補上就轉紅）；全 jar 只有 `updateBodies` 呼叫 `updateAnimalRotting`，`changeRotStage` 沒有 Java 呼叫者；手術後只差一個改道點，`IsoDeadBody` 其餘方法不變；helper 契約（先通知、最後才移除恰一次，接得住的例外種類）含負對照。
- `AnimalCorpseNotifyTest`（`build.ps1` [9zzzl/10]，on、logthrow、off、jar 原版共四個 JVM，自驗 argv）：真 `updateBodies`、真封包寫出的位元組、真 `processClient`。清除時數設 1 小時：1.24 小時三具都在、沒有送出；1.26 小時到期的那一具，兩條連線恰各收到一次、編號正確（其中一條離 90 格，原版的「附近」蓋不到），還在載入的與遠處的連線收不到，之後 100 幀不再送；同一幀兩具各送一次；屠宰過的 1.01 小時就到期，也送一次。區塊卸載、設成不清屍體都不送；人類屍體在 on、off、jar 原版都恰一次。玩家端只清掉同編號那具，同一格另一具還在；拿伺服器那一格的數目當下一隻的序號，交給原版 `isNextServerSquareIndex` 判斷，接得上。off 與 jar 原版沒有通知，玩家端多留一具、序號接不上（負對照）。一條連線或整個送出拋例外，屍體照樣移除；`OutOfMemoryError` 照常外拋；console 前 20 筆逐筆印、之後滿 5 分鐘才印一行，寫 console 拋例外不影響通知與移除。
- 實機 E2E（專用伺服器 42.23.0、2 個客戶端，只載測試探針，2026-12-28；開啟 2 輪、關閉 1 輪，每輪跑完關服再開一次）：清除時數設 1 小時、每天 1 小時真實時間（遊戲內 1 小時是 150 秒），七格各死一隻（兔 3、雞、豬、羊、牛），爛光後同一格再死一隻同種的。下面的數字兩個客戶端都一樣。

|量什麼|關閉（1 輪）|開啟（2 輪，每輪都是）|
|---|---|---|
|伺服器清掉後，畫面上還留著舊屍體的格子|7／7|0／7|
|同一格第二隻，死後 20 秒還不是屍體|7／7|0／7|
|關服再開，重開之後才到期的 3 格：留著／第二隻卡住|3／3、3／3|0／3、0／3|
|伺服器清掉的動物屍體：送出的通知|18 具：0 次|17 具：17 次，一具一次|

- 同一輪的其他檢查：開啟時同一格的第二隻撿得起來（3.0 秒），也屠宰得完（背包多 11 件，21.5 與 22.1 秒）。清掉時的年齡都在設定時數的 1.250 倍以上，沒有提早。兩位玩家傳送到 600 格外，那一帶卸載時地上有 8 具動物屍體（關閉那輪 9 具），沒有送出通知，回來時都還在。人類屍體三輪都照原版清掉，兩邊畫面都同步。伺服器新增例外 0。乾淨格子上從死掉到變成屍體，兔 1.1 秒、雞 1.8、豬 1.9、羊 2.0、牛 3.2。
- 不裝任何 MOD、從原版登入畫面操作，原版與開啟各 1 輪（1 個客戶端，一格兩隻母羊）：4 分鐘後原版那一格還有 1 具，開啟是 0 具；第二隻死後 20 秒，原版的右鍵選單列出兩隻（舊屍體，和一隻死了卻還是活動物選單的），開啟只有一隻正常的屍體；原版重新登入後恢復。
- 沒有實機測的：開車離開時的收件範圍、預設的 216 小時（遊戲內 270 小時才清掉）。前者由上面的離線測試與方法鎖守著，後者走同一段程式。
**部署**：manifest 新增 `zombie/mdc/AnimalCorpseNotify.class` 與 `zombie/iso/objects/IsoDeadBody.class`（103 個 patched class、352 個命中點、142 個 helper）。只進伺服器包。

**退場**：官方在清動物屍體時自己通知玩家，SmokeCheck 的存在理由或 SHA 鎖轉紅時重估；兩邊都送時玩家端第二次找不到屍體，不會多刪。撤刀步驟：刪 `patcher/game/zombie/mdc/AnimalCorpseNotify.java`、`PatchConfig` 的 `IsoDeadBody` ClassPatch、`build.ps1` helper 清單一筆與 [9zzzl/10]、`patcher/tests/animal-corpse-notify`、SmokeCheck 的 `checkAnimalCorpseNotify`（連呼叫點）、`animalCorpseViolations` 與 `ANIMAL_CORPSE_LOCKED`，以及 README、`docs/catalog`（條目與開頭的三個數字）和本節。

---

<a id="2ez"></a>
## 2ez. 離線補算死掉的動物，屍體補送給沒拿到的玩家（W143，server，預設 on）

**症狀**（[issue #17](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/17)）：多人遊戲裡大家都離開牧場，動物在這段時間老死或餓死。第一個回來的玩家看不到牠們的屍體，晚幾秒回來的人卻看得到。之後死在同一格的動物，在第一個回來的玩家畫面上會停在「死掉的動物」，撿不起來、不能屠宰，要重新登入或走遠再回來才恢復。適用專用伺服器，42.23.0。已回報官方：[#104559](https://theindiestone.com/forums/topic/104559-42230-mp-dedicated-first-player-to-come-back-cannot-see-animals-that-died-while-everyone-was-away-and-animals-that-die-there-later-get-stuck/)。

**根因**：玩家走近時會向伺服器要那一帶的區塊。伺服器還沒載入那一塊時，`PlayerDownloadServer` 直接把存檔檔案裡的舊資料送過去（`WorkerThread.sendArray`），裡面沒有這段時間才死的動物。伺服器隨後載入那一塊、補算離線時數，動物這時才死，變成屍體後只送出 `AnimalDeath`；這一包的意思是「把你畫面上那隻動物變成屍體」，玩家端沒有那隻動物（`DeadCharacterPacket.isConsistent` 不過），整包丟掉，之後也沒有任何一條路會補。那一格的移動物件從此比伺服器少一個，之後死在同一格的動物要等「格子裡的數目和伺服器說的序號相同」才會變成屍體，永遠等不到。

**手術**（4 個新命中點，`expectedHits` 1＋3）：只管「補算後死掉」和「進世界時就已經死了」的動物（由 `AnimalAwayProbe` 標記）；在玩家旁邊老死、被宰殺、餓死的照原版。
- `IsoPlayer.onDied` 頭部 `AwayCorpseResend.died`（`IsoAnimal` 繼承 `IsoPlayer`，每隻動物都登記這一個；`IsoAnimal` 自己的 `onDied` 只有兩個建構子登記，生下來、長大、抱起放下的動物走不到）：這時屍體已經在格子上，原版的 `AnimalDeath` 接著才送。把整具屍體送給已經回報載入了那一塊的玩家（離開不會回報，所以再用距離擋：伺服器記的玩家位置起算、伺服器記錄的整個載入寬度以內，同 [2ey](#2ey)；登入還沒完成的不看距離）。還在載入的、只是路過沒載入的都不送；剛走遠、玩家端已經卸載但還在這個寬度內的分不出來，照送，他那邊找不到格子，不會出現屍體，只多登記一個編號。
- `ChunkObjectStateRequestPacket.parse`（玩家端載入完一塊後自己送的確認）頭部 `confirming`，唯一的 `getChunk`、`startPacket` 同形改道 `loadedChunk`、`reply`：玩家說「這一塊載入完了」時記下來（伺服器自己還沒載入那一塊也記），補送那一塊裡他還沒拿到的屍體，再照原版回覆。死亡發生在玩家載入途中的，靠這一步補到；不用固定延遲去猜玩家什麼時候載入完。
- 伺服器現場序列化的區塊資料已經含屍體，`ChunkRequestPacker` 送出時記成「這條連線拿到了」，確認時不再送。玩家又要一次同一塊，代表他離開過、正在重新載入，`ChunkRequestPacker` 處理請求之前先把那一塊改回「還沒載入」。

**為什麼不會多一具**：原版的 `AddCorpseToMap` 不檢查重複，同一具收兩次就是兩具。所以每次都依序送三包：刪掉那隻動物（`AnimalUpdateReliable` 的刪除清單）、照編號移除屍體（`RemoveCorpseFromMap`）、加上屍體（`AddCorpseToMap`），三包都走 `AnimalDeath` 那個保序頻道。玩家端原本是「什麼都沒有」「還是活動物」「已經是屍體」哪一種，收完都恰好一具；隨後到的 `AnimalDeath` 找不到那隻動物，照原版丟掉。每位玩家每一具正常只補一次。玩家端的確認只帶座標，上一次載入的可能晚到，讓伺服器以為他已經載入完：所以死亡當下補的不算數，之後又收到同一塊的確認就再補一次，照樣先刪再加。屍體編號只有 16 位元：編號表裡查到的不是這一具（撿走、到期、卸載，或編號給了別具）就不送；動物的編號已經給了別隻活的，就不刪。後兩包不帶動物的編號（和從存檔讀回的屍體一樣），免得移除那一包掛到同號的活動物身上，或同號的殭屍被玩家端當成剛死而不出現。

**不處理的**：
- 同一格幾乎同時死兩隻、第一具馬上被拿走，第二隻仍會停在「死掉的動物」：伺服器給的序號是第一具還在時算的。原版就會這樣，在旁邊時老死的也一樣。
- 死在雞舍裡的：屍體在雞舍的清單裡、不在格子上，不走這條路。
- 沒有補算死、但是進世界後很快才死，玩家的舊區塊資料又還在路上的：不是補算造成的，照原版。剛放下、玩家端還沒收到那隻動物就死的也一樣：原版伺服器上放下 0.8 秒後死的 9 隻，在場的玩家都看不到屍體。
- 分割畫面的第二位玩家正在加入時，玩家端會把找不到格子的 `AddCorpseToMap` 留到加入完再重播，極少數時序可能多一具，到下次重新載入那一帶為止。
- 屍體編號用過 65,536 個之後會重頭用。伺服器還沒載入的鄰近區塊裡，如果剛好有一具同號的舊屍體、玩家又已經從存檔資料載入了那一塊，照編號移除會讓他那邊暫時少了那一具（看不到、不能搜，那一格的序號也差一個），到重新載入那一帶為止。如果他那一格已經有這一具（原本就看得到那隻動物，或死亡當下補過），載入確認又在網路上晚到，剛好在這段時間讀進那具同號的，原來那一格會多一具，也是到重新載入為止。編號輪到 -1 的屍體（每 65,536 具一次）玩家端不登記，照原版不補。
- 動物死掉之後、玩家載入完之前，如果剛好有別具屍體放到同一格、又比補送的先到他那邊，兩端的先後順序會不同：伺服器照序號送的外觀變化（腐敗、屠宰）會套到另一具上，混有人類屍體時可能報錯、那一次不更新，到重新載入那一帶為止。
- 動物的完整資料走另一個不保序的頻道：死前才送出、在網路上掉了重傳的那一份，如果比死亡通知還晚到，玩家端會多出一隻其實已經死掉的動物，到重新載入那一帶為止，原版就會這樣。補送的三包和死亡通知是連著送的；那一份剛好夾在中間到的話，那隻動物會停在「死掉的動物」（沒有補送時會變成屍體），屍體照樣有一具。
- 玩家端的「載入完了」只帶座標、和下一次請求也不保證先後。在載入範圍邊緣一離開就折返、確認或請求又晚到時，伺服器會弄錯他現在有沒有載入；要剛好在那一小段時間有動物死掉才碰得到。上一次的確認比死亡早到：死亡當下先補一次，真正載入完再補一次。上一次的確認在死亡之後才到、補送的三包又趕在這次載入完之前到他那邊，或上一次的請求晚到又剛好這時死掉：那幾隻補不到，和原版一樣，重新載入那一帶就好。
- 上一條的「再補一次」會把他那邊已經有的同一具換成新的。剛好在那一刻：他正在撿那一具，動作會中斷，再做一次就好；同一格又多了別具，先後會和伺服器不同；那一具被別人拿走或清掉、通知又比補送的先到，他那邊會多留一具；移除已經送出、加回去的那一包卻沒送成，他那邊會少那一具。後三種到重新載入那一帶為止。
- 每條連線最多記最近確認的 2,048 塊。分割畫面時，一位停在牧場、另一位又載入這麼多新的區塊，牧場的動物才補算死掉的話，停著的那位補不到，要重新載入那一帶。補算預設最多等畜牧區載入 10 秒，正常移動走不了那麼遠。

console（第一隻補算死掉的動物出現時印一行；前 20 次補送逐次印，之後每 5 分鐘最多一行，數字都是開服以來的累計）：

```text
[MinidoracatJavaPatch][AwayCorpseResend] 首次生效（-Dmdc.awayCorpseResend=0|off 照原版）mode=<on|off>
[MinidoracatJavaPatch][AwayCorpseResend] resent DeadBody-<編號> <這次>B died=N corpses=N bytes=N us=N maxUs=N tracked=N anomalies=N
```

`died` 是補算死掉、變成屍體的動物數；`corpses` 是補送的具次（一具送給兩位玩家算 2）；`bytes`、`us`、`maxUs` 是封包量與用時（微秒，最大一次）；`tracked` 是還在世界上的補送對象，`anomalies` 是標記、補送或寫 console 出錯的次數，出錯時原版照走。

**開關**：`-Dmdc.awayCorpseResend=0|off` 照原版，預設 on（未知值也是），需重啟。離線補算的觀測、時數上限與畜牧區外的補算另有開關（[2au](#2au)、[2bm](#2bm)），和這一刀互不影響；沒有開關能關掉原版的畜牧區補算，所以關了那些，補算死掉的動物照樣會補送屍體。

**守門與驗證**：
- SmokeCheck：區塊資料怎麼送、死亡通知與屍體怎麼送、玩家端怎麼收這條路上 21 個原版方法本體 SHA 鎖，各配負對照（照編號移除那一包由 2ey 的鎖守著）；每個 `IsoAnimal` 建構子都走到登記 `IsoPlayer.onDied` 的那一個父類建構子；存在理由（全 jar 送整具屍體的地方逐筆列出，不論經 `GameServer.sendCorpse` 或直接組 `AddCorpseToMap`，沒有一處是動物死亡或玩家載入完區塊，官方補上就轉紅）；玩家端載入完一塊就會送確認；手術後只差兩個頭部呼叫與兩個改道點，`ChunkObjectStateRequestPacket` 其餘方法不變；接點順序（補算完才標記、處理請求之前先看要了哪些區塊、序列化成功才記成拿到了）；helper 契約（先補送、最後才照原版 `startPacket` 恰一次且不在 try 內，三包的順序、都送出才記成拿到了，接得住的例外種類，寫或送出封包失敗時取消）含負對照。
- `AwayCorpseResendTest`（`build.ps1` [9zzzm/10]，on、logthrow、off、jar 原版共四個 JVM，自驗 argv）：真 `IsoPlayer.onDied`、真 `ChunkObjectStateRequestPacket.parse`、真封包寫出的位元組，玩家端是照原版收封包規則寫的小模型，每個情境都比對「那一格和伺服器一樣」與「之後死在同一格的接得上序號」。拿到存檔舊資料、死在載入途中；先載入完、伺服器後來才載入；晚到的拿到現場資料，一包都不多送；序列化之後又死一隻，只補那一隻；本來就看得到那兩隻動物的人恰好各一具、動物不留；重連、離開再回來不多一具；同一格已有舊屍體又死兩隻，順序一致；還沒補送就被撿走、編號給了別具、動物編號給了別隻活的；不是補算死的只有原版那一包；還在登入的等載入完才補，確認比連線完成先到的也補得到；離開再回來、兩次都拿到存檔舊資料的，等第二次載入完才補；請求還在排隊就死了的，一包都不多送；上一次載入的確認晚到、但比死亡早，不管死的時候這次載入完了沒，再確認之後都恰好一具；沒有下載物件的連線（登入被拒）不記不送；路過沒載入的一包都不多收；鄰近區塊有同號舊屍體也不多一具；屍體編號 -1 的照原版；三包各在取緩衝區、寫、送出時拋例外（死亡當下與確認時都試），別人和別具照收、緩衝區沒有留著鎖、再確認時補得到（同一格的先後這時可能不同）；每條連線記的區塊有上限、丟最早確認的、又確認一次的算最新，沒登入完的連線一直送確認也一樣。off 與 jar 原版少屍體、序號接不上（負對照）。
- `AnimalFromWorkerTest`：真 `AnimalManagerMain.fromWorker`，當場補算死掉、延後補算死掉、進世界時已經死了的都標記，活的不標。
- 實機 E2E（9950X3D，專用伺服器 42.23.0、2 個客戶端，只載測試探針，2026-12-28～29，情境 `away-corpse-mp`；每天 15 分鐘真實時間，遊戲內 1 小時是 37.5 秒）：8 格各放 2 隻老兔子，兩人傳送到 400 格外，等那一帶從伺服器卸載再過 4～6 個遊戲小時，兔子都在補算時老死。A 先傳送回來、B 晚 8 秒；兩人回來後，那 8 格再各死一隻，另加一格乾淨的對照。

|先後回來|關閉（1 輪）|開啟（3 輪，每輪都是）|
|---|---|---|
|A 回來 25 秒後看不到的屍體|16／16|0／16|
|之後死在同一格的，20 秒後 A 還卡住|8／8|0／8|
|B（晚 8 秒）看不到的、卡住的|0／16、0／8|0／16、0／8|
|兩端重複的屍體|0|0|

- 其他回家方式（開啟 2 輪，每輪每種各 1 次，各 16 隻，兩端都是少 0、重複 0、之後卡住 0）：兩人相差 0.1 秒內回來、B 先回家而 A 晚 60 秒、A 回來 3 秒後離開再過 7 秒回來、A 從 400 格外每秒 10 格走回來；一次死 32 隻的也是 0／32、卡住 0／16。
- 開車回家（1 個客戶端，各 1 輪）：577 格平均 33.4 km/h（最高 34.4）、559 格平均 51.9 km/h（最高 55.5），少 0／16、重複 0。關閉時 51.9 km/h 那一輪也是少 0，這種速度原版本來就不會碰到。
- 重新登入（玩家在家裡下線、那一帶卸載 7.3 個遊戲小時後再登入，由他第一個載入）：3 次，少 0／16、重複 0；其中 2 次登入後同一格再各死一隻，卡住 0／8。伺服器正常關掉再開、再登入 1 次：關機前的 25 具都在，重複 0。
- 補送的屍體能用（開啟 3 輪各 1 次）：撿起 3.0 秒，兩端都不見；屠宰 24.0～24.1 秒，兩端都變成骨架，再收骨頭（1 輪，3.5 秒）兩端都不見。同一格後來死的也撿得起來（2 輪各 1 次，3.0 秒）。
- 不變差：情境 `corpse-expire-mp`（[2ey](#2ey) 的整套檢查）重跑 1 輪通過：在旁邊餓死、被宰的動物與人類屍體都照舊，區塊卸載沒有誤送，到期 17 具送 17 次通知。補送出去的屍體到期時，兩端都一起消失。
- 成本：每具約 1.4 KB。一次 16 隻送給一位玩家是 22.6 KB、共 0.8～1.6 毫秒；一次 32 隻是 45.3 KB、不到 1.9 毫秒；單次最大 0.6 毫秒。`anomalies` 都是 0，伺服器新增例外 0。
- 不裝任何 MOD、從原版登入畫面操作，原版與開啟各 1 輪（1 個客戶端，一格先後死兩隻母羊）：回來時原版那一格 0 具、開啟 1 具；第二隻死後 20 秒，原版的右鍵選單還是活動物的，開啟是屍體的；原版重新登入後變 2 具。
- 沒有實機測的：分割畫面、「不處理的」列的各種晚到與重號（由上面的離線測試與方法鎖守著），以及玩家在路上才死的（離線測試有）。

**部署**：manifest 新增 `zombie/mdc/AwayCorpseResend.class` 與 `zombie/network/packets/ChunkObjectStateRequestPacket.class`（104 個 patched class、356 個命中點、143 個 helper）；`IsoPlayer` 多一個命中點，`AnimalAwayProbe`、`ChunkRequestPacker` 有改。只進伺服器包。

**退場**：官方在玩家載入完區塊時自己補上屍體，或改成等伺服器載入完才送區塊時，SmokeCheck 的存在理由或 SHA 鎖會轉紅，那時重估。撤刀步驟：刪 `patcher/game/zombie/mdc/AwayCorpseResend.java`；`PatchConfig` 的 `ChunkObjectStateRequestPacket` ClassPatch 與 `IsoPlayer.onDied`（`IsoPlayer` ClassPatch 其餘保留）；`AnimalAwayProbe` 的兩個 `mark`、`ChunkRequestPacker` 的 `requested` 與兩個 `served`；`build.ps1` helper 清單一筆與 [9zzzm/10]；`patcher/tests/away-corpse-resend`、`AnimalFromWorkerTest` 的 W143 三處；SmokeCheck 的 `checkAwayCorpseResend`（連呼叫點）、`awayCorpseViolations`、`constructorCalled`、`registersOnDied`、`textWithoutHead`、`AWAY_CORPSE_LOCKED` 與 `AWAY_CORPSE_CATCHING`，並拿掉 W83 檢查裡 `onDied` 的例外；以及 README、`docs/catalog`（條目與開頭的三個數字）和本節。

---

<a id="2fa"></a>
## 2fa. 重置過的區域，第一次載入就讀回停在那裡的車（W144，server，預設 on）

**症狀**：服主關機後把某一帶的地圖檔移走，讓那一帶重新生成（地圖 MOD 換版後常這樣做），車輛資料庫沒動。開服後第一個到的人看不到原本停在那裡的車，會以為車被刷掉；等那一帶沒人、卸載後再有人來，車又出現了。看不到的這段時間，別人可以把車停到同一個位置，舊車回來時兩台疊在一起。適用專用伺服器，42.23.0。

**根因**：車存在 `vehicles.db`，不在地圖檔裡。伺服器載入一個載入格（8×8 個區塊）時，`ServerMap$ServerCell.loadVehicles` 只替有存檔的區塊到資料庫找車（`!chunk.isNewChunk()`）；地圖檔被移走的區塊當成從沒去過，不找。但同一次載入稍早，`IsoChunk.doLoadGridsquare` 已經認得這種區塊：開服時資料庫的每一列車都會把所在的區塊登記成「去過」（`isChunkSeen`），登記過的不再生成原版的車。兩邊合起來，這個區塊既沒有新車、也沒有人去找舊車。那一帶卸載時存了地圖檔，第二次載入才找得到。

**手術**（1 個命中點，`expectedHits` 1）：`loadVehicles` 唯一的 `isNewChunk` 同形改道 `RefreshedChunkVehicles.isNewChunk`。沒有地圖檔、但開服時登記過或這次開服走過的區塊回答「不是新的」，照原版的路去找車；其餘的新區塊照樣回答「是新的」，不查資料庫。生成新車的規則完全沒動。

不能直接問 `isChunkSeen`：`Load2` 先跑完整格 64 個區塊的 `doLoadGridsquare`，每一個最後都會標成去過，輪到 `loadVehicles` 時一律是真。所以另外記兩份：主迴圈第一圈、還沒有任何載入格時抄下的原版那份（借用看門狗 W15 每圈最前面的掛點，不受它的開關影響），和這次開服走過這裡的區塊。沒有車、也沒走過的全新區塊不查，只有一個例外：原版那份記區塊用的鍵，在 X 是負數的地方（正式地圖以西，由遊戲自動生成的荒野）分不出 Y，所以那裡開服時有車的那幾欄（一欄寬 8 格），每個全新區塊第一次載入會多查一次空的，在背景執行緒。不直接讀 `vehicles.db`，是因為主執行緒會和原版背景執行緒的存檔搶鎖，搶輸的那次存檔原版不會重試。

**為什麼不會多一台**：查到之後走的全是原版有存檔的區塊那條路。背景執行緒讀出車，主執行緒的 `QueueLoadChunk.processMain` 加進世界之前用資料庫編號檢查 `isVehicleLoaded`，已經在世界裡的丟掉；區塊已經卸載，或又排了新的查詢，舊的那次作廢。剛生成的車也擋得掉：原版生車時先登記編號、才寫資料庫。

**不處理的**（都是原版有存檔的區塊本來就會碰到的）：
- 車的資料讀不出來（例如拖車裡的動物來自已經移除的 MOD）時，原版會把那一列從資料庫刪掉。原版刷新後要到第二次載入才會走到，現在第一次就會。重置地圖前先備份 `vehicles.db`，開服時保持 MOD 齊全。
- 車由背景執行緒讀，區塊先看得到、車晚一點才出現。剛好在這段時間把別的車停到同一個位置，還是會疊在一起。
- 舊車的車身伸進隔壁區塊、隔壁沒有停過車時，隔壁剛長出的原版車可能和它疊到。原版生車時只和這次開服生成過、或開過區塊邊界的車比對，不看從資料庫讀回的舊車，舊車讀回時也不比對。照原版要到第二次載入才看得到，現在第一次就看得到。
- 查詢已經送出、車才被拆掉或移走，那次查到的舊資料可能讓它再出現一次。
- 高速穿過、查詢作廢時，已經讀出來的牲畜拖車裡的動物，登記可能留著。
- 同一次開服裡，車被存進一個從沒有人去過、資料庫開服時也沒有車的區塊（例如被管理工具移過去）：沒登記過，照原版要第二次載入才找得到。下次開服就會登記。
- 地圖檔壞掉、不是不見：42.23.0 不會自己重新生成那個區塊，不走這條路。

console（開服後主迴圈第一圈印一行；前 20 個找車的區塊逐個印，之後每 5 分鐘最多一行，數字都是開服以來的累計）：

```text
[MinidoracatJavaPatch][RefreshedChunkVehicles] 首次生效（-Dmdc.refreshedChunkVehicles=0|off 照原版）mode=<on known=N|failed|off>
[MinidoracatJavaPatch][RefreshedChunkVehicles] lookup chunk=<x>,<y> queried=N fresh=N chunks=N anomalies=N
```

`known` 是抄到的「去過」區塊數（X 是負數的同一欄只算一個）；`queried` 是沒有地圖檔、但登記過，因此去找車的區塊數；`fresh` 是照原版不找的全新區塊數；`chunks` 是走過這裡的區塊總數。`mode=failed` 代表讀不到原版那份紀錄，這次開服照原版，`anomalies` 記 1。

**開關**：`-Dmdc.refreshedChunkVehicles=0|off` 照原版，預設 on（未知值也是），需重啟。

**守門與驗證**：
- SmokeCheck：存在理由（原版 `isNewChunk` 為真就跳過 `loadChunkMain`，官方改掉就轉紅，附負對照）；這條路上 19 個原版方法本體 SHA 鎖；`doLoadGridsquare` 先問登記過沒有、沒有才生新車、最後標成去過，而且整格都跑完才輪到 `loadVehicles`；`preupdate`、`Load2`、`loadVehicles`、`loadChunkMain`、`setChunkSeen`、`VehiclesDB2.init` 在整個遊戲 jar 裡都只有一處引用；開服先讀完車輛資料庫才進主迴圈，抄紀錄的呼叫在看門狗開關之前；反射用的兩個欄位名稱與型別；手術後只差那一個改道點，`ServerCell` 其他方法不變；helper 只有抄紀錄和寫日誌有 catch，附負對照。
- `RefreshedChunkVehiclesTest`（`build.ps1` [9zzzn/10]，on、logthrow、broken、off、jar 原版共五個 JVM，自驗 argv 與 class 來源，on 那個關掉看門狗）：真 `ServerCell.loadVehicles`、真 `VehiclesDB2.init` 讀暫存目錄的 `vehicles.db`，看原版自己排進佇列的是哪幾個區塊（只驗會替哪些區塊查，車有沒有真的讀回來看實機）。登記過車的區塊沒有地圖檔時恰排一次，相鄰兩個載入格各排到自己的那一個；沒登記過、第一次走到的區塊不排，包括開服後第一個載入格、X 是負數的同一欄下一格和 Y 是負數的一格；X 是負數、開服時有車的那一欄，每個載入格排 8 個；整格有存檔的照原版 64 個、逐筆順序相同；一格裡新舊混在一起各走各的；同一次開服裡地圖檔又不見也排。off、jar 原版、讀不到原版紀錄三種都不排，日誌一寫就拋例外時照樣排、`OutOfMemoryError` 不吞。
- 成本（微基準，建置機，3 輪，機器同時在跑別的工作）：一個載入格 64 個區塊，中位 3.0～4.0 微秒，原版 0.5～2.7 微秒；第 99 百分位 18～25 微秒；連續走過 19 萬個區塊，紀錄擴大的那幾次最久 0.6～0.9 毫秒。抄紀錄在開服後主迴圈第一圈，2 萬個登記過的區塊 13～25 毫秒，只有一次。多出來的資料庫查詢在背景執行緒，有車的區塊一次中位 0.15～0.21 毫秒（連讀出車的資料；資料庫 2 萬台車、117 MB）。
- 實機 E2E（專用伺服器 42.23.0、2 個客戶端、沒有殭屍，2026-12-30，情境 `refresh-cars-mp`；完整情境開啟 4 輪、關閉 2 輪，另有 1 輪開啟只跑停車場）：停車場（兩個載入格）和一段公路（三個載入格）停好車，有上鎖的、載貨的、插著鑰匙的、用車隊管理綁定的、停在區塊邊界的、拖著拖車的、載牲畜的拖車，記下每台的狀態；正常關服，移走那 320 個區塊的地圖檔，再開服。
  - 第一次到場：開啟 5 輪的舊車 22、21、24、19、27 台，0.5 秒內全部看得到；關閉 2 輪 27、22 台，等 25 秒仍是 0 台，離開到卸載再回來才全部出現。兩個客戶端看到的都和伺服器一樣。同一台車出現兩次：七輪都是 0。
  - 車的狀態（完整情境開啟 4 輪共 91 台，第一次到場時逐台比位置、方向、油量、電量、零件與車況、貨物、鑰匙、拖車、牲畜）：沒有差異。沒人上過的原版車不比鑰匙：原版每次載入都重抽一次有沒有鑰匙。綁定的車主人仍是主人，另一位玩家仍是外人。
  - 新車：停過車的區塊多長 0 台。沒停過車的區塊照長：開啟 5 輪 10、9、7、7、4 台，關閉 2 輪 11、10 台；每個能長車的區塊平均 0.30 台（37／122）與 0.45 台（21／47），第一次生成時是 0.37 台（99／266），差距在隨機範圍內。四個沒去過的地方合計，開啟 34、40、43、43 台，關閉 41、32 台；走過那裡約 2,500 個全新區塊，查資料庫 0 次。
  - 兩人同車穿過剛重置、停著 7 台車的公路 192 格（速限調到 150；開啟 2 輪、關閉 1 輪）：平均時速 104～105，副駕全程在車上，車沒有損傷，路旁的車 7／7 都在、狀態沒變、沒有重複。預設速限 70 時實際只開到 63，開啟、關閉各 2、1 輪結果相同。
  - 把第二台車停到舊車的位置。關閉 2 輪：舊車還沒出現，停得進去；舊車回來時兩台完全疊在同一點，沒有彈飛也沒有損傷，但不一定開得走（各開 3 秒：5.31 與 0.67 格、0.30 與 0.03 格）。開啟 2 輪：以時速 12 開過去被舊車擋住，兩車中心相距 3.16、3.14 格，舊車被推開 0.34、0.36 格，之後照樣開得走。
  - 停車的位置重置後變回圍欄：車留在原位，沒有彈飛、翻覆或損傷，但卡在圍欄裡，開 3 秒只動約 0.2 格（開啟 2 輪 0.20、0.20，關閉 1 輪 0.19）；圍欄的位置不同時也有開得出來的（關閉 1 輪，7.22 格）。
  - 隔壁新車疊到舊車（「不處理的」第三條，用車身尺寸事後計算）：開啟 5 輪 113 台舊車裡 2 台，一台疊約 0.2 格，一台約 1.25 格；關閉 2 輪 49 台裡 0 台。關閉時也會發生是讀原版程式得出的，實測沒有遇到。
  - 伺服器例外：最後 3 輪開啟、關閉相同，都只有開服時找不到檔案的 4 筆。更早有一輪開啟多 1 筆 `RBHeatBreakAfternoon` 的空指標，是測試關掉殭屍時原版的隨機事件引起的。

**部署**：manifest 新增 `zombie/mdc/RefreshedChunkVehicles.class` 與 `zombie/network/ServerMap$ServerCell.class`（105 個 patched class、357 個命中點、144 個 helper）。只進伺服器包。

**退場**：官方也替登記過的區塊找車時，SmokeCheck 的存在理由或 SHA 鎖會轉紅，那時重估。撤刀步驟：刪 `patcher/game/zombie/mdc/RefreshedChunkVehicles.java` 與 `patcher/tests/refreshed-chunk-vehicles`；`PatchConfig` 的 `ServerMap$ServerCell` ClassPatch；`build.ps1` helper 清單一筆與 [9zzzn/10]；SmokeCheck 的 `checkRefreshedChunkVehicles`（連呼叫點）、`skipsWhenNew`、`refreshedChunkViolations`、`REFRESHED_CHUNK_LOCKED`；`MainLoopWatchdog.tick` 與 `patcher/tests-listing/run.ps1` 各一處；README、`docs/catalog`（條目與開頭的三個數字）和本節。

---

<a id="2ff"></a>
## 2ff. 物件池的登記表快沒有空白格時先重建（W149，server，預設 on）

**症狀**：主執行緒愈跑愈慢，停頓愈來愈長，重開伺服器才恢復。慢的地方是從物件池借東西，每借一次都要翻過大半張表。適用專用伺服器，42.23.0。

**根因**：`zombie.util.Pool` 讓用過的物件可以再借，並用一張 Trove `THashSet`（`PoolStacks.inUse`）登記哪些還借在外面。這種表移除一個元素時，格子只標成「已移除」，不會變回空白，要等整張表重建才清掉。`PoolStacks` 的建構子把自動整理關掉了（`setAutoCompactionFactor(0.0F)`），於是只剩一個時機：空白格一個都不剩，`THash.postInsertHook` 才用同樣的容量重建。登記新物件時要確定它不在表裡，得一路找到空白格為止；空白格愈少找愈久，用完之前會先慢到每次借用都翻過大半張表。

**手術**（1 個命中點，`expectedHits` 1）：`Pool.alloc` 唯一的 `THashSet.add` 同形改道 `PoolTableRebuild.add`。容量大於 4,096、而且空白格不到一成時，先用同樣的容量重建一次，再照原版新增。所有共用 `Pool` 的物件池都走這一處，每個執行緒各自的表也都保護到。條件沒到時只多看三個數字，不配置、不拿鎖、不寫日誌。

重建的結果和原版自己重建時逐格相同，只是比較快。原版一格接一格讀：垃圾回收搬過物件之後，每一格第一次讀都要先修正位址，再到散在各處的物件身上讀雜湊，一張約 82 萬格、29 萬個使用中的表，原版的寫法在建置機上要 15～105 毫秒。`MdcTHash.rebuild` 把「讀雜湊」分段，讓最多 7 條幫手執行緒一起讀，放進新表仍由借用的執行緒照原版的順序一個一個放；最後換上新表、用原版的 `computeMaxSize` 重設計數。少了最後一步，空白格的計數不會恢復，之後每次借用都會再重建一次。

**為什麼安全**：
- 借到的是哪一個、表裡登記了誰、歸還兩次的例外，都和原版一樣；表的容量不變。
- 重建時借用的執行緒拿著物件池的鎖，但不等幫手讀完：分完之後還沒讀好的段落自己再讀一次。幫手只讀雜湊，不碰任何鎖，全部卡住也不影響。
- 新表全部放好才換上去。配置不到記憶體時例外照樣外拋，舊表原封不動。
- 使用中的物件不會超過容量的一半（原版超過就擴大），所以重建後至少有一半是空白，不會接連重建。
- 只在借用時做，不在歸還時做：歸還可能來自別的執行緒，而 `RagdollController.checkForActiveRagdoll` 與除錯視窗 `BallisticsTargetPanel` 會不拿鎖走訪自己執行緒的那張表，走訪中不借用，所以不會走到一半被換掉。
- 幫手與暖機在開服後主迴圈第一圈就開好，平常停著不佔 CPU；借用時只叫醒它們，不開執行緒、不排隊。

**不處理的**：重建本身仍是一次停頓，表愈大愈久（數字在下面）；原版在空白格歸零時也會停這一次。同時借在外面的物件超過 823,118 個時，遊戲會把表加大到 3,292,489 格，離線量測一次最久 142 毫秒；一隻殭屍約用 35 個，大約要同時 23,500 隻才會到。遊戲其他自己關掉自動整理的表不在這一刀裡。

console（開服後主迴圈第一圈印一行；有夠大的表之後每 10 分鐘一行，次數與最久是開服以來的累計）：

```text
[MinidoracatJavaPatch][PoolTableRebuild] 首次生效（-Dmdc.poolTableRebuild=0|off 照原版）mode=<on|off>
[MinidoracatJavaPatch][PoolTableRebuild] tables=N rebuilds=N maxMs=N.N biggest=<類別> capacity=N free=N% used=N
```

`tables` 是現存的大表張數，`maxMs` 是最久的一次重建；`biggest` 到 `used` 是其中最大的一張：裝什麼、幾格、空白格比例、借在外面幾個。

**開關**：`-Dmdc.poolTableRebuild=0|off` 照原版，預設 on（未知值也是），需重啟。

**守門與驗證**：
- SmokeCheck：存在理由（原版仍把自動整理關掉，官方恢復就轉紅）；18 個原版方法本體 SHA 鎖（借用、歸還、登記表的新增／移除／重建、那兩處沒拿鎖的走訪）；整個遊戲 jar 碰得到登記表的只有四處；102 個可以放進物件池的類別連同父類別都沒有自訂 `hashCode`／`equals`；手術後只差那一個改道點，`Pool` 其他方法不變；重建不等別人做完、不拿鎖、不接例外，新表放滿才換上去、最後重設計數，附負對照（不重設計數、提早換上去、多等一下）；借用那條路不寫日誌、不接例外，附負對照。
- `PoolTableRebuildTest`（`build.ps1` [9zzzs/10]，on、logthrow、off、jar 原版共四個 JVM，自驗 argv 與 class 來源）：真 `Pool`、真 `THashSet`。每次借用後都留有一成空白格、重建次數有上限、計數等於實際數出來的格數；小表、另一個執行緒的表、另一個 `Pool`、別的執行緒歸還；借到的物件逐個和模型比，四種組態相同；off 與原版的空白格掉到一成以下（負對照）；不重設計數就每次都重建（負對照）；重建後逐格等於原版 `rehash`（含雜湊相撞、0、負數）；讀到一半出錯舊表不動；借用不開執行緒；幫手全部卡住也做得完。
- 離線量測（`PoolTableRebuildBenchmark`，建置機、Windows、JDK 25、ZGC、2 GB；每批 36 個物件，隨機歸還到剩下「少」批、再借回「多」批，共 73 萬批）：
  | 多↔少（批） | 表的格數 | 條件 | 輪數 | 重建次數 | 一次重建中位 | 最久 |
  |---|---|---|---|---|---|---|
  | 32,000↔24,000 | 3,292,489 | 高優先權 | 4 | 20 | 52.5 ms | 126.9 ms |
  | 32,000↔24,000 | 3,292,489 | 高優先權，每次重建前先逼一次垃圾回收 | 4 | 20 | 99.1 ms | 142.4 ms |
  | 16,000↔12,000 | 1,646,237 | 高優先權 | 6 | 60 | 24.1 ms | 47.8 ms |
  | 16,000↔12,000 | 1,646,237 | 高優先權，每次重建前先逼一次垃圾回收 | 6 | 60 | 33.0 ms | 69.6 ms |
  | 16,000↔12,000 | 1,646,237 | 一般優先權 | 6 | 60 | 26.8 ms | 43.0 ms |
  | 8,000↔6,000 | 823,117 | 高優先權 | 6 | 108 | 10.4 ms | 20.8 ms |
  | 8,000↔6,000 | 823,117 | 高優先權，每次重建前先逼一次垃圾回收 | 6 | 108 | 17.3 ms | 42.1 ms |
  | 8,000↔6,000 | 823,117 | 一般優先權 | 6 | 108 | 12.3 ms | 32.5 ms |
  | 4,000↔3,000 | 411,527 | 高優先權 | 6 | 156 | 7.0 ms | 21.4 ms |
  | 4,000↔3,000 | 411,527 | 高優先權，每次重建前先逼一次垃圾回收 | 6 | 156 | 7.3 ms | 15.9 ms |
  | 4,000↔3,000 | 411,527 | 一般優先權 | 6 | 156 | 6.0 ms | 24.4 ms |

  - 沒有愈跑愈慢：73 萬批分成每 7.3 萬批一段，每批平均 13～29 微秒（4,000↔3,000）與 15～43 微秒（8,000↔6,000）。同一程式關掉開關，或換成 jar 原版：跑到 13.8～18.6 萬批時，最後一段每批已要 1,813～2,795 微秒，跑滿兩分鐘就停。
  - 平常每次借還的成本（穩定狀態一對歸還＋借用，各 3 輪，奈秒）：1,000 個使用中，開啟 117～134、關閉 127～133、原版 114～138；10 萬個使用中，開啟 156～200、關閉 157～166、原版 152～167。
  - 機器上別的工作把 CPU 占滿時，借用的執行緒可能排不到 CPU，那次重建會更久：前一版同一種寫法在整台 CPU 66～100% 時，一般優先權 108 次有 1 次 109.4 ms，其中執行緒自己只跑了約 31 ms。
- 專用伺服器實測（測試機 9950X3D、Windows、6 GB、沒有玩家；伺服器主執行緒反覆借還同一份工作，表 411,527 格，滿速每分鐘 600 圈）：關掉時第 1 分鐘跑 601 圈，第 16 分鐘只剩 1 圈，1,244 秒內停住超過 1 秒 91 次、最久 68.9 秒；開啟時同樣的量 162 秒跑完，每分鐘 600～601 圈，重建 5 次，沒有停住超過 1 秒。大一倍的表（823,117 格）重建 3 次，同樣沒有停住超過 1 秒。另外兩輪逐次計時：411,527 格跑 251 秒重建 9 次，一次中位 2.6 毫秒、最久 7.9 毫秒；823,117 格跑 662 秒重建 20 次，中位 4.5 毫秒、最久 7.8 毫秒；兩輪都沒有停住超過 1 秒。

**部署**：manifest 新增 `zombie/mdc/PoolTableRebuild.class`、`gnu/trove/impl/hash/MdcTHash.class` 與 `zombie/util/Pool.class`（106 個 patched class、358 個命中點、146 個 helper）。只進伺服器包。

**退場**：官方恢復自動整理，或換掉這張表時，SmokeCheck 的存在理由或 SHA 鎖會轉紅，那時重估。撤刀步驟：刪 `patcher/game/zombie/mdc/PoolTableRebuild.java`、`patcher/game/gnu` 與 `patcher/tests/pool-table-rebuild`；`PatchConfig` 的 `zombie/util/Pool` ClassPatch；`build.ps1` helper 清單兩筆與 [9zzzs/10]；SmokeCheck 的 `checkPoolTableRebuild`（連呼叫點）、`poolRebuildViolations`、`poolTableViolations`、`in`、`POOL_TABLE_LOCKED`；`MainLoopWatchdog.tick` 與 `patcher/tests-listing/run.ps1` 各一處；README、`docs/catalog`（條目與開頭的三個數字）和本節。

---

<a id="2fg"></a>
## 2fg. 角色沾血後重畫的合成貼圖，舊的那張沒有還（W150，client，預設 on；下一版 client 包起，0.3.20 還沒有；只在標準版與省記憶體版）

**症狀**：角色身上的血、髒污或破洞變多時，遊戲會重畫那幾張貼圖；每重畫一張，顯示記憶體就多占一份，到關掉遊戲前都不會還。手上武器的血變多也一樣。打越多、玩越久，占得越多。42.23.0 單人實測；多人客戶端走同一段程式（讀碼），沒有另外量。

**根因**（javap 對 42.23.0 jar）：角色的身體、衣服和手上的武器用 `SmartTexture`，把布料、血、髒污、破洞疊成一張貼圖，存在 `result`。血變多時標成要重畫（同一幀的多次變動合成一次），下一次用到它時 `SmartTexture.calculate()V` 呼叫 `TextureCombiner.combine`（offset 17）畫一張新的，offset 20 直接寫進 `result`。舊的那張仍占著顯示記憶體，遊戲卻已經沒有任何地方指著它，沒人能還。`TextureCombiner` 本來就有回收用的池子（同尺寸最多 100 張，`combine` 先從池子拿），整個角色模型被移除時 `SmartTexture.destroy()V` 會還最後那一張；漏掉的只有重畫時被換掉的舊圖。

**手術**（1 個 class、2 個命中點，各 `expectedHits` 1，指令長度、堆疊形狀與 frames 不變）：
- `calculate()V` 唯一寫 `result` 的 `PUTFIELD` 改道 `SmartTextureReturn.replace(SmartTexture, Texture)`：先寫入新圖，再用原版的 `TextureCombiner.releaseTexture` 把舊圖還進池子（池子滿了或沒有同尺寸的就刪掉），之後同尺寸的重畫拿它來用。所以它擋的是一直累積；還進池子的圖留著待用，顯示記憶體的占用不會馬上降下來。`combine` 返回時新圖已經畫完，所以舊圖不可能被拿去畫這一張。被換掉的那張也沒有人還要用：畫角色時是當下才透過 `SmartTexture` 取 `result`；會把原始貼圖拿出去的地方，`RenderList` 在同一批繪圖內就複製完，`addHole` 與衣服的暫存合成圖是整張交出去、再把 `result` 設成 `null`。
- `destroy()V` 的 `clear()` 改道 `SmartTextureReturn.clearAfterDestroy`：照原版呼叫 `clear()`，另外把 `result` 設成 `null`。原版還完之後 `result` 還指著已經還掉的圖；同一個 `SmartTexture` 若再銷毀一次或再重畫一次，就會把別人正在用的圖也還掉。遊戲另外兩個還掉 `SmartTexture` 貼圖的地方（`ItemModelRenderer`、`WorldItemAtlas`）本來就是還完設 `null`。

只在繪圖執行緒上還（池子不是執行緒安全的）；新舊是同一張、沒有舊圖時不動。血、髒污、破洞怎麼疊、什麼時候重畫，都沒有改。

**例外與降級**：原版把 `calculate` 裡的任何例外當成重畫失敗，所以 `replace` 不外拋：歸還時丟 `RuntimeException`／`LinkageError` 就印一行，這次啟動不再還，其餘照原版（新圖照樣有效）。其他 `Error` 照常外拋。

console：

```text
[MinidoracatJavaPatch][SmartTextureReturn] active: the old copy of a re-combined clothing, body or weapon texture goes back to the pool
[MinidoracatJavaPatch][SmartTextureReturn] could not return an old texture, off until restart: <例外>
```

**開關**：`-Dmdc.smartTextureReturn=on|off|verify`（`0` 也是 off），預設 on，需重啟遊戲。`verify` 照修補版運作，另外逐張核對「已經在池子裡」「還是別的角色正在用」，有就印 `VIOLATION`，而且這次啟動停掉這刀新增的歸還（原版移除角色模型時的歸還照常）；每還 100 張印一行累計。只供測試用，平常不要開。平常的 on 不逐張核對；和別的改寫角色貼圖的修改一起裝、看到角色貼圖閃爍、黑塊或衣服互換時，先用 `off` 重開遊戲比對。

**相容版不裝**：PZ_Optimization 換掉整個 `TextureCombiner`。它的 `releaseTexture` 用 javap 看過，也是放回池子或刪掉，但沒有和這刀一起跑過。

**不處理的**（同一類、不在這條路上的，讀原版程式看到，沒有量過）：地上物品的圖示（`WorldItemAtlas`）畫到一半提早離開時、合成途中丟例外時，那一張也不會還；屍體圖示清空時的最後一張可能也是（推測）。

**守門與驗證**：
- SmokeCheck（標準版、省記憶體版）：`SmartTexture` 的 `calculate`、`destroy`、`clear`、`addHole`，`TextureCombiner` 的 `combine`、`createTexture`、`releaseTexture`，以及呼叫端 `ModelInstance.reset`、`destroySmartTextures`、`ModelInstanceTextureCreator.render`、`EquippedTextureCreator.updateTexture`，共 11 個原版方法本體 SHA 鎖，各配負對照；`calculate` 恰一處寫 `result`、前一條就是 `combine` 的回傳值、方法內沒有 `releaseTexture`（官方自己還了就轉紅）；全 jar 讀寫 `result`、重畫、歸還、銷毀貼圖的地方普查（50 筆，含負對照）；手術後兩個方法各只差那一條，其餘方法不變；helper 先寫新圖再還、歸還恰一處而且在 try 內。LoadCheck 核對 helper 簽名。
- `SmartTextureReturnBehaviorTest`（`build-client.ps1`，標準版與省記憶體版各跑 on、verify、off 三個 JVM，原版 jar 另跑一次）：真的 `SmartTexture` 與真的 `TextureCombiner` 池子，只把 `combine` 畫圖那一步換成不用顯示卡的版本。連續重畫 20 次：原版配了 20 張、池子是空的；修補版只用兩張輪流。另驗：還的當下 `result` 已是新圖、重畫丟例外時舊圖留著、銷毀兩次只還一次（原版還兩次）、銷毀過又重畫不會還掉別的角色正在用的圖、池子滿了就刪掉、不在繪圖執行緒不還、歸還丟例外後停用。

**實機**（2027-01-01，42.23.0，單人，RTX 4090 24 GB，只有原版衣物，貼圖壓縮關，一次只跑一輪）：同一個情境跑原版、關（`off`）、開（`on`）各一輪，記遊戲行程的專用顯示記憶體（約每 2 秒一點）。每段前後各停 10 秒，增量＝結束後 3～9 秒的中位數減開始前 1～9 秒的中位數，單位 MiB。三輪的警察都穿 8 件、玩家穿 3 件；穿的是哪幾件每輪隨機，所以原版和關的差距不代表別的修補有影響。

| 做什麼 | 原版 | 關 | 開 |
|---|---|---|---|
| 一隻警察殭屍加血 200 次 | +163.0 | +112.8 | 0.0 |
| 十隻不同穿著的殭屍同時加血 40 次 | +282.4 | +272.5 | 0.0 |
| 玩家加血 200 次，角色視窗關著 | +81.4 | +98.7 | 0.0 |
| 玩家加血 200 次，角色視窗開著 | +102.0 | +101.4 | +0.8 |
| 手上斧頭的血量改 200 次 | +8.5 | −0.6 | +0.2 |
| 壓力段 200 次：十隻和玩家加血加破洞，中途拿放斧頭、穿脫外套、換掉 10 隻殭屍 | +1514.6 | +1471.4 | −2.2 |
| 壓力段緊接著再跑一次 | +1394.1 | +1425.4 | +8.6 |
| 拿斧頭打死 20 隻殭屍（打中 47／45／42 下） | +109.6 | +123.3 | +87.0 |

- 打死 20 隻那段，開著也多了 87.0，來源沒有查清楚。三輪在開打前後 6 秒內、約 14～17 秒、約 33～35 秒都有幾次較大的跳升，會不會反覆發生沒有查；相鄰兩點增加 8 MiB 以上的部分合計是原版 85.8、關 102.2、開 89.9，其餘的淨變化是 +23.8、+21.1、−2.9（門檻改成 10 MiB 時是 +31.8、+30.2、+6.2）。這種拆法只描述走勢，不是每一下漏多少。不挑門檻、只看開打期間相鄰兩點（約 2 秒）的差：中位數是原版 +0.75、關 +0.76、開 0；完全沒變的是原版 36 次中 5 次、關 35 次中 5 次、開 35 次中 28 次。
- 壓力段兩次合起來算（第一次開始前到第二次結束後）：原版 +2,908.8、關 +2,896.8、開 +6.3。
- 關那輪的斧頭段是 −0.6，因為開始前約 4 秒行程的占用先掉了 18 MiB（原因沒有查），正好落在取基準的時段裡；從掉完之後算是 +8.4，另一輪關是 +8.5。
- 先前另一批五輪同時跑（原版 1、關 1、開 2、`verify` 1）。近戰的 20 隻裡有 10 隻站的位置打不中，五輪都因為只打死 10 隻判失敗，那批的壓力段與近戰段沒有採用；前五段有效，記到的行程合計最高 20,551 MiB（顯示卡共 24,564）：關 +8.5～+285.5，開兩輪 −20.0～+2.8（−20.0 是玩家那段，關、開、`verify` 四輪在同一兩秒內都掉了 18～20，原因沒有查）。那批的原版輪開著貼圖壓縮，一樣會漲（警察 +113.4、十隻 +277.3）。
- 開三輪、`verify` 一輪，三個不同穿著的角色每兩格一起沾血，連拍 12 格加停手後 1 張：沒有閃、沒有黑塊、沒有穿錯衣服，console 沒有 `NullPointerException`。`verify` 最後一次印出的累計是已還 8,800 張（之後還有近戰段），沒有偵測到重複還或別的角色還在用，在繪圖執行緒以外重畫的是 0 次。這是抽查，沒有逐張比對像素。
- 沒有量：多人、連玩幾小時、每秒畫面數、省記憶體版（和標準版是同一段程式碼）。

**部署**：下一版 client 包起的標準版與省記憶體版。patched class +1（`SmartTexture`）、命中點 +2、helper class 檔 +2（`zombie/mdc/SmartTextureReturn.class` 與它的巢狀類別 `Audit`）。

**退場**：`-Dmdc.smartTextureReturn=off` 即回原版。官方在 `calculate` 自己還舊圖，或 SmokeCheck 的 SHA 鎖、普查轉紅時重估。撤刀時刪掉：`PatchConfig.client` 的 `SmartTexture` ClassPatch 與 `clientCompat` 說明裡的 W150；SmokeCheck 的 `smartTextureReturnChecks`、`smartTextureTouches`、`SMART_TEXTURE_LOCKED`、`SMART_TEXTURE_CENSUS` 與註冊；LoadCheck 的簽名檢查；`build-client.ps1` 的 W150 測試；`SmartTextureReturn.java` 與 `SmartTextureReturnBehaviorTest.java`；`Patcher` 的 `FieldPutRedirect` 沒有別人用時一起刪。

---

<a id="3"></a>
## 3. 部署後驗證清單

1. **開機健檢**：(a) 伺服器程序的標準輸出（LinuxGSM 是 `log/console/<名稱>-console.log`；這兩種行不在 `Zomboid/server-console.txt`）有 `[mdc-javagate] AGENT ARMED`、`[mdc-agent] ARMED: N patched classes`，N 等於這次 build `dist/agent-manifest.txt` 的 `patched` 筆數；`server-console.txt` 有版本橫幅 `server patch <commit> … jar=<sha>`。看到 `AGENT DISARMED`、`[mdc-agent] DISARMED` 就是整包沒有生效、以原版執行（原因印在同一行）。**例外**：每次開服都會先有一行 `[mdc-agent] DISARMED: projectzomboid.jar not found on java.class.path`，它來自遊戲啟動程式為了找 `libjvm.so` 先跑的小 JVM（`java -classpath pzexe.jar … zombie.pzexe`，同樣繼承 `JAVA_TOOL_OPTIONS`），不是遊戲本身；以第二個 `Picked up JAVA_TOOL_OPTIONS` 之後那一行為準（正式服 2026-11-10 實測）。看到 `[mdc-agent] NOT APPLIED <class>` 是那個 class 沒換上、修補不完整，排除原因後重啟；`[mdc-agent] FATAL`（JVM 以 exit 78 結束）是 helper 定義失敗又還原不了，先 `uninstall.sh` 或加 `-Dmdc.agent=off` 再開服。(b) 版本行是 `… agents=1`（官方 `IntegrityReport` 的正常結果，jar 仍判原版）。(c) 無 `VerifyError`／`ClassFormatError`／`NoSuchMethodError`／`SecurityException`；有就執行 `uninstall.sh` 後重啟（或 JVM 參數加 `-Dmdc.agent=off`）。
2. **抑噪生效**：上表 7 種訊息不再出現（開機幾分鐘內原本必有 2/4/6）。
3. **未誤攔**（反向）：debug 模式下 ItemPickInfo 診斷訊息、SpriteConfig 其他名稱警告、anticheat `is not valid` 仍會輸出。
4. **行為觀察**：動物面板（admin cheat）壓力恢復約快一倍、槍聲增量約 1/3。（殭屍 `zombiesCulled` 觀察項隨 2a 一併移除。）
5. **安全屋驗證**（**2026-07-29 起 SafehouseClaimPacket 修復已停用**，本條僅在重新啟用該刀後適用）：在曾回報失敗的房屋重新申請，應先看到 repair log，隨後由原版規則成功建立；非房屋座標仍必須被 `building not found` 拒絕。
6. **容器刷新驗證**：在無 TownZone 的自訂地圖與 `haveConstruction=true` 的 vanilla Zone 各選一個已探索、已拿取且少於 `MaxItemsForLootRespawn` 的原生固定容器；等下一個正常週期後應可補貨。同區玩家製箱、搬動家具及有效安全屋內容器不得補貨；解除安全屋後只在再下一個週期恢復。
7. **登入量測驗證**：controlled Steam login 應出現三個 op 各一行；任何 unknown/duplicate/missing op、非十進位或負的 `elapsedNs`、玩家識別資料外洩都視為失敗。先觀察 log，不以本 patch 宣稱 busy 已修復。
8. **chunk unload 驗證**：以相近在線人數與移動速度比較 patch 前後 server FPS、黑邊回報與 thread dump；hot stack 不應再長時間停在 `Array.removeValue -> EntityBucket/EngineEntityManager`。若出現
   `VerifyError`／entity membership 異常，先停服執行 `uninstall.sh` 回退，不以單次低負載時段宣稱根治。
9. **效能第一波驗證**：(a) console 出現 `[MinidoracatJavaPatch][VehiclePrefilter]` 統計行，`rejected/(rejected+delegated)` 應 >0.9（低於此值＝預篩無效益，考慮回退）；(b) 開機健檢無 `ArrayIndexOutOfBoundsException`（含 `connectionAdded`＝512→256 界限分析被推翻，立即
   uninstall）；(c) 載具行為不變：上下車、駕駛、乘客、殭屍隔車不可見；(d) fps-dip-sampler
   新 dump 中載具主題（getIntersectPoint/getLocalPos/releaseVector3f/serverUpdate）佔比應從
   ~29% 顯著塌陷——這是第二波（P2/P3/P5）的立案量測；(e) `anomalies` 持續增長＝script null
   或幾何異常頻繁，需調查。
10. **受精蛋豁免退役驗證**（2026-08-08，2n 已退役——本項現在是**負向**驗證，確認舊 patch
   已徹底清除、世界清理回歸原版）：(a) 兩個退役 class 都不在磁碟上：`ls /home/pzserver/serverfiles/java/zombie/iso/IsoGridSquare.class`
   與 `.../zombie/mdc/FertilizedEggGuard.class` 皆應「No such file」。**只殘留改道版
   `IsoGridSquare.class` 而 helper 已刪＝chunk 載入路徑必爆 `NoClassDefFoundError`**，這是本項最重要的一條。（install.sh 的不明 loose class 巡檢已 fail-closed，會在安裝前擋下這種殘留。）(b) 新 `patch-manifest.txt` 行數必須與本次 build 的 `dist/manifest.txt` 完全一致（`grep -c . patch-manifest.txt` 對帳；42.20.4／W25 後為 **80** 筆——歷史數字 48/51/55/71/72
   皆為當時版本，勿拿舊數字驗新部署）；其中 `NetTimedActionGuard.class`、`NetTimedAction.class`、`NetTimedActionPacket.class` 各恰一筆，且 `grep -E 'IsoGridSquare|FertilizedEggGuard' patch-manifest.txt` 無輸出。(c) 開機健檢無 `VerifyError`／`NoSuchMethodError`／`LinkageError`（此路徑跑在
   `ServerChunkLoader` 執行緒上，出現即立刻 uninstall）。(d) log 不再出現 `[MinidoracatJavaPatch][EggGuard]` 任何一行（重啟後全新 log 起算）。(e) 行為回歸原版：地上的受精蛋與一般蛋一樣，過 24 遊戲小時並讓該 chunk 卸載後重回即消失。玩家端與伺服器端此時**行為一致**（退役正是為了消除這個 desync），可直接目視驗證。(f) 玩家引導：受精蛋要孵化請放**雞舍**（`IsoHutch`）——雞舍內的蛋不是
   `IsoWorldInventoryObject`，不經 `IsoGridSquare.load` 的清除路徑，本來就不受清單影響。
11. **W7 朝向暫存執行緒隔離驗證**（2s）：(a) 開機健檢無 `VerifyError`／`NoSuchMethodError`／`NoClassDefFoundError`——本刀改的是
   `IsoGameCharacter`（全遊戲最熱的 class 之一）且 helper 跑在 chunk loader 執行緒上，出現即立刻 uninstall。(b) **主驗證訊號＝例外歸零**：`grep -c 'Forward Direction cannot be zero' <DebugLog>`
   對照修前的每日 0–13 次。**注意分母**：修前 67 次裡有 66 次走的是 `IsoDirections.TEMP`
   那條**本刀不涵蓋**的獨立競態（`createRealZombieAlways`，主執行緒），所以正確的預期是「**stack 內含 `IsoAnimal.load`／`setForwardDirectionFromIsoDirection` 的那一類歸零**」，而不是總數歸零。只看總數會誤判成「patch 沒效」。(c) `blam/` 不再新增 Forward Direction 類型的目錄：`grep -l 'Forward Direction' /home/pzserver/Zomboid/Saves/Multiplayer/pzserver/blam/*/*_error.txt`
   應只剩 `<chunk-A>_error.txt` 這一筆歷史紀錄。(d) 行為不變：角色／殭屍／動物轉向正常，動物出雞舍後朝向不亂跳。(e) **還原前置**：本刀確認生效後才把 `blam/<chunk-A>.bin` 複製回 `map/<chunk-A>.bin`（必須在 server 進程停止的窗口內，否則記憶體版本會在下次世界存檔打回去）。
12. **W8 chunk 寫入閘驗證**（2t）：(a) 開機健檢無 linkage 錯誤（改道方法跑在存檔與 chunk 出貨路徑上，出現即立刻 uninstall）。(b) **心跳**：`grep 'ChunkWriteGuard' <DebugLog>` 應出現 `passed=N flagged=0` 週期行（每 2048 次通過印一行）——證明閘門真的在驗，而非默默 passthrough。(c) **BLOCKED 事件**（enforce 模式）＝雙重訊號：該 chunk 逃過一次抹除（止血生效），且 log 內的 stack trace 直接指認寫入路徑（蒐證到手）。出現時把前 10 筆的完整 stack
   與 `blamguard/` 傾印檔一起歸檔分析——這就是根因獵捕的決勝證據。**判讀注意**：observe 模式印的是 `FLAGGED` 且照常寫入＝沒有保護，不可誤讀成已擋下；若 BLOCKED 發生在 unload/quit 的最終存檔，該 chunk 回退到上次成功落盤版本（見 2t 重試語意），玩家可能回報「東西回到半小時前」——那是止血的代價，不是新 bug。(d) `flagged` 持續為 0 且 blam/ 不再新增 CRC 類目錄 = 缺陷可能與 W4-1 或特定時序相關，繼續觀察；`flagged>0` 且 blam/ 不再新增 = 閘門正在攔截現行損毀。(e) **anomalies 增長**＝守衛遇到非預期 buffer 狀態走了 fail-open，需調查。
13. **W9 存檔管線隔離驗證**（2u）：(a) 開機健檢無 linkage 錯誤（改道方法跑在主迴圈與存檔執行緒上，出現即立刻 uninstall）。(b) **首次生效橫幅**：`grep 'ChunkSaveIsolation' <DebugLog>` 應出現「首次生效」一行（第一次 chunk 存檔序列化時印）——證明改道真的被走到。(c) **主驗證訊號＝W8 flagged 歸零**：`ChunkWriteGuard` 心跳應變成 `passed=N flagged=0`
   長期維持（修前基線：首晚 2.5 小時 8 筆）。**尤其盯重啟窗口**——關機存檔（QueuedSaveAll on shutdown hook）正是定罪的競態場景，連續數次重啟 flagged 仍為 0
   才算根治確認。flagged>0＝機制另有分支，取該筆 BLOCKED stack 續查。(d) blam/ 不再新增任何 CRC 類目錄（`SANITY CHECK FAIL` 歸零）。(e) 行為不變：chunk 正常存讀、玩家離開區域後重回內容不回退、客戶端 chunk 下載正常（發送路徑一概未動）。(f) kill switch 演練過（build 步驟 9d 以獨立 JVM 真的執行 off 分支＋步驟 7 的
   bytecode 保真閘）；線上如需停用：JAVA_OPTS 加 `-Dmdc.chunkSaveIsolation=0` 後重啟。
14. **抑噪第 8 項（toxic log）驗證**（2v）：(a) 開機健檢無 `VerifyError`／`NoSuchMethodError`／`NoClassDefFoundError`——改道方法跑在
   `sendToxicBuilding` callsite 上，出現即立刻 uninstall。(b) **先確認驗的是新版**，再看訊號。一律用**帶時間戳的 per-session** log，不要用
   `server-console.txt`：後者在本伺服器實測是每次重啟覆寫（`server patch` 指紋恰 1 次、`LOADING ASSETS: START` 恰 1 次、toxic 行數與 per-session DebugLog 完全相同），但那是未文件化的行為——LinuxGSM 或 PZ 改成 append 就會讓總量計數靜默給出跨 session 的錯答案。
   ```bash
   LOG=$(ls -t /home/pzserver/Zomboid/Logs/*DebugLog-server.txt | head -1)
   grep 'server patch' "$LOG"                    # 指紋必須是新版，否則下面的數字沒有意義
   grep -c 'Send Toxic Building' "$LOG"          # 主驗證訊號：應為 0
   ```
   修前基線：`2026-08-17_00-12` session（舊版 `5f5f466`）1.25 小時內 **18,117 行**（≈14,494/h）；抑噪前 15.41 小時平均 **10,654/h**。(c) 同期其餘 Multiplayer 頻道訊息（`Receive`／`Network`／`Packets` 等）必須照常輸出——若一起消失，代表攔錯了（`logType` 只比對 `Send Toxic Building at [ ` 前綴）。(d) 廣播封包正常：玩家在毒氣區域仍被扣血、生命值介面正確更新，只是 server 端 log 安靜。(e) 行為不變：`GameServer.sendToxicBuilding` 的 `doPacket`／`putInt`×2／`putBoolean`／`send`
   與廣播迴圈完全保留（已由 SmokeCheck 逐項與 vanilla 對數，含真指令總數）。

15. **食材重量記憶化驗證**（2w）：(a) 開機健檢無 linkage 錯誤（改道方法跑在 `getExtraItemsWeight` 熱路徑上，出現即立刻 uninstall）。(b) **首次生效橫幅**：對同一個 per-session log
   `grep 'ItemWeightMemo' "$LOG"` 應出現「首次生效 mode=observe」一行（第一次呼叫 `getExtraItemsWeight` 時印）——證明改道真的被走到。(c) **observe 模式判讀**（預設）：`hits` 已與 `on` 的實際行為對齊——只計「通得過五道門」的型別，不再是單純的型別重複率（第二輪 review 抓到舊語意會讓命中率灌水）：
      - `attempts` = 所有呼叫次數（取樣與週期 log 的時鐘，不受 cacheability 偏置）
      - `hits` = 重複且可快取的呼叫數 ＝ **啟用 on 之後真正會命中的次數**；`hits/attempts` 才是「on 能省下的建構比例」，`hits/(hits+misses)` 是可快取型別內的命中率
      - `misses` = 首見且可快取的型別數（開局成長快，型別集合穩定後放緩）
      - `uncacheable` = null 或被五道門擋下的呼叫。這些在 on 模式下**每次仍會重新建構**，故不計入命中率；佔比高就代表這把刀的天花板低
      - `vanillaNsAvg` = 原版單次建構耗時。**單看它沒有意義，必須乘上呼叫速率**（由相鄰週期行的 `Δattempts / Δt` 求得）才是 on 能省下的量級——2026-08-17 就是漏了這一項才把一把 0.11% 的刀誤判為主要優化機會
      - `anomalies` ≠ 0 或 `overflow` ≠ 0 ＝ 異常，需調查
      - `types`（observe 模式）＝ SEEN 的型別數，等於 `misses`（只有首見且可快取才寫入）(d) 行為不變：背包容量計算正常、玩家負重值正確、背包滿時拒絕插入照常工作。(e) **`on` 模式已實測否決，不再排程啟用**（2026-08-17 定案，見 2w 的「實測結論」段）：命令列不得指定 `-Dmdc.itemWeightMemo=on`，產生的 log 應恆為 `mode=observe`。14 小時／4 session 實測：命中率 99.997%、`uncacheable=0`、型別集合 25–54，看似漂亮，但呼叫速率僅 **328–732 calls/s**、單次建構約 **2.1 µs** ⇒ 收益上限 ≈ 1.09 ms/s
   ≈ 主迴圈 **0.11%** ≈ 0.011 fps。而 `on` 的代價是全域 RNG 序列位移＋**首次真正執行共用實例路徑**（observe 不走 memo 命中分支，故既有 `anomalies=0` 完全沒演練過共用實例）。**風險與 0.11% 不成比例，維持 observe。**
   ⚠️ 本項不是「等條件達成再開」——條件已量測且**未達標**。若日後要重啟評估，必須先有新的呼叫速率量測（例如遊戲更新改了 `Moodle.Update` 的走訪方式），單憑命中率不足以翻案；且 `on` 期**無法自帶對照組**（`vanillaNs` 只在 miss 走 factory 時累加，on 模式 miss ≈ 型別數且須撞上 `(attempts & TIMING_MASK)==0` 才取樣 ⇒ `vanillaSamples` 幾乎必為 0），對照基準只能用 observe 期歷史值 2.1 µs 比 `on` 期 `memoNsAvg`。下次重建若確認仍無收益，可考慮整刀退役（redirect＋helper 一併移除）。

16. **PZ 更新**（順序不可調換）：
   1. **42.22 起不必搶在更新前 `uninstall.sh`**：agent 開服時比對整份遊戲 jar 的 SHA-256，jar 一換就不啟用（console `[mdc-javagate] AGENT DISARMED`），伺服器以原版開服。仍建議得知新版就先 `uninstall.sh`，讓 console 不必每次開服都報 DISARMED。42.21 以前的 loose class 安裝不一樣：殘留的舊 patched class 會覆蓋新 jar（啟動閘會搬走它們），得知新版就要立刻 uninstall。
   2. 重拉 jar → `build.ps1`。
   3. **命中數守門通過 ≠ 座標仍有效**——守門只數數量、不驗語境。常數手術必須另外用 `javap`
      確認該常數的前後指令（見 2b 的 42.20 實例：`respondToSound` 內仍剛好有一個 `20.0f`，舊座標會通過守門卻改到逃跑距離）。redirect 手術則確認 owner／method 未被搬家（見第 1 節 42.20 實例：consistency log 搬到 `INetworkPacket.logInconsistentPacket`）。
   4. 逐項語境驗證通過後才重新部署，並回到本清單第 1 項重跑開機健檢。
