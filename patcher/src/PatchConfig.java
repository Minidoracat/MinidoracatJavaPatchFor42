import java.util.ArrayList;
import java.util.List;

import org.objectweb.asm.Opcodes;

/**
 * 各 class 的手術座標（依 work/specs/*.json 分析定案，逐項含 javap 證據；總表見 docs/patches.md）。
 * 命中數守門：任何 build 漂移（呼叫點增減、descriptor 變更）都會讓建置失敗而非默默出錯。
 */
public final class PatchConfig {

    private static final String DT = "zombie/debug/DebugType";
    private static final String WARN_FMT = "(Ljava/lang/String;[Ljava/lang/Object;)V";
    private static final String WARN_OBJ = "(Ljava/lang/Object;)V";
    private static final String DL = "zombie/debug/DebugLog";
    private static final String LOG_STR = "(Ljava/lang/String;)V";
    private static final String DL_TYPE_STR = "(Lzombie/debug/DebugType;Ljava/lang/String;)V";
    private static final String ENTITY_ARRAY = "zombie/entity/util/Array";
    private static final String FAST_ARRAY_REMOVAL = "zombie/mdc/FastIdentityArrayRemoval";

    public static List<Patcher.ClassPatch> all() {
        List<Patcher.ClassPatch> patches = new ArrayList<>();

        // ---- 抑噪（redirect 到 zombie/mdc/LogFilter，過濾樣式在該類）----

        // 42.20 移除：ActionStateContainer.tryInsertChildState 的兩個 warn 被 TIS 自己降級為 trace
        // （全 class warn 8→6、trace 1→3），噪音源已由官方修掉，不需要我方 patch。

        // 退役（2026-09-28，42.21.0 官方已修）：AnimationSet.GetState 的 `AnimState not found` 被 TIS 降級為
        // trace（server 預設門檻 Warning，不再輸出）；復活：git checkout 8d2bee8 -- patcher/src/PatchConfig.java

        Patcher.ClassPatch bone = new Patcher.ClassPatch("zombie/core/skinnedmodel/model/SkinningBoneHierarchy");
        Patcher.MethodOps boneM = bone.method("buildBoneHierarchy",
                "(Lzombie/core/skinnedmodel/model/SkinningData;)V");
        boneM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, DT, "warn", WARN_FMT, "warnFmt"));
        boneM.expectedHits = 1;
        patches.add(bone);

        Patcher.ClassPatch sprite = new Patcher.ClassPatch("zombie/entity/components/spriteconfig/SpriteConfig");
        Patcher.MethodOps spriteM = sprite.method("initObjectInfo", "()V");
        spriteM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, DT, "warn", WARN_OBJ, "warnObj"));
        spriteM.expectedHits = 1;
        patches.add(sprite);

        Patcher.ClassPatch pick = new Patcher.ClassPatch("zombie/inventory/ItemPickInfo");
        Patcher.MethodOps pickM = pick.method("GetPickInfo",
                "(Lzombie/inventory/ItemContainer;Lzombie/inventory/ItemPickInfo$Caller;)Lzombie/inventory/ItemPickInfo;");
        pickM.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, DL, "log", LOG_STR, "log"));
        pickM.expectedHits = 9;
        patches.add(pick);

        // 抑噪 #5：moveZombie 的 `There are no zombies in nz.zombies.` 不印、改計數（LogFilter.moveZombieMissCount，
        // W80 心跳的 nzMissing）。至少一部分來源是回收的殭屍物件帶著舊擁有者（W80 修掉）。
        Patcher.ClassPatch nzm = new Patcher.ClassPatch("zombie/popman/NetworkZombieManager");
        Patcher.MethodOps nzmM = nzm.method("moveZombie",
                "(Lzombie/characters/IsoZombie;Lzombie/core/raknet/UdpConnection;Lzombie/characters/IsoPlayer;)V");
        nzmM.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, DL, "log", LOG_STR, "log"));
        nzmM.expectedHits = 1;

        // 退役（2026-09-28，42.21.0 官方已修）：抑噪 #9 IsoObject.syncIsoObject 的 `IsoThumpable not found`
        // ——IsoThumpable.setHealth 改為 `server && getObjectIndex() != -1` 才 sync，建造流程加入 square 前
        // 不再觸發；復活：git checkout 8d2bee8 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/LogFilter.java
        patches.add(nzm);

        // 退役（2026-11-10，42.22.2 官方已修）：PacketsCache 建構子的 `No packet handler for type:` 抑噪。
        // 42.22.2 的 <init> 把它（與新加的 `No packet validation for type:`）包在 `if (Core.IS_DEV)` 裡，
        // 全 jar 零 PUTSTATIC Core.IS_DEV＝專用伺服器恆 false，原版就不印；
        // 復活：git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/LogFilter.java

        // 42.20：consistency log 從 PacketType.onServerPacket 抽到 INetworkPacket.logInconsistentPacket
        // （interface default method，訊息文字未變）。改道那唯一一個 warn，onServerPacket 內剩下的
        // 反作弊 `The packet %s is not valid` 從此完全不經我方程式碼——比舊版「改道後再放行」更保守。
        // PlayerHitZombiePacket 的 override 只多一層前置過濾，最後仍呼叫 super，兩條路徑都涵蓋。
        Patcher.ClassPatch pkt = new Patcher.ClassPatch("zombie/network/packets/INetworkPacket");
        Patcher.MethodOps pktM = pkt.method("logInconsistentPacket",
                "(Lzombie/network/IConnection;Lzombie/network/PacketTypes$PacketType;)V");
        pktM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, DT, "warn", WARN_FMT, "warnFmt"));
        pktM.expectedHits = 1;
        patches.add(pkt);

        // 抑噪 #11：ConnectionPlayer.parse 的 `wrong player connection index (%d)` 不印、改計數（LogFilter.wrongPlayerIndexCount，
        // W80 心跳的 badPlayerIdx）。42.22 的客戶端替非玩家角色送 Equip、帶上一包留下的 onlineID；只改道這一個 error，
        // 後面的 return 與 Player.isConsistent 照原版，封包一樣不派送。
        Patcher.ClassPatch connPlayer = new Patcher.ClassPatch("zombie/network/fields/character/ConnectionPlayer");
        Patcher.MethodOps connPlayerM = connPlayer.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        connPlayerM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, DT, "error", WARN_FMT, "errorFmt"));
        connPlayerM.expectedHits = 1;
        patches.add(connPlayer);

        // 退役（2026-09-28）：SafehouseClaimPacket room/building 綁定修復（2026-07-29 起停用，觸發條件
        // 隨自訂地圖移除而消失），LogFilter 的 getBuilding/canBeSafehouse helper 一併刪除；
        // 復活：git checkout 8d2bee8 -- patcher/game/zombie/mdc/LogFilter.java（並重新驗證座標）

        // B42.19 定期刷新只認三種 vanilla Zone，且 construction 是黏性的 Zone 級旗標：
        // 只對含未搬動原生固定容器的垂直欄位放寬 gate；安全屋與其他原版條件完整保留
        Patcher.ClassPatch lootRespawn = new Patcher.ClassPatch("zombie/LootRespawn");
        Patcher.MethodOps lootRespawnChunk = lootRespawn.method("respawnInChunk", "(Lzombie/iso/IsoChunk;)V");
        lootRespawnChunk.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoGridSquare", "getZone",
                "()Lzombie/iso/zones/Zone;", "getLootRespawnZone"));
        lootRespawnChunk.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoObject", "getContainerCount",
                "()I", "getLootRespawnContainerCount"));
        lootRespawnChunk.expectedHits = 2;
        patches.add(lootRespawn);

        // 退役（2026-09-02）：登入／join 卡頓量測（LoginPacket 三個同步 DB 寫入、
        // CreatePlayerPacket 尾段四個重活、Connect/ConnectCoopPacket 與 GameServer
        // .receivePlayerConnect 的 REJOIN 兩層）。join 卡頓歸因任務已完成，正式服
        // REJOIN_TOTAL 常態 5–13ms＝已無待答問題。詳見 docs/patches.md 2i；
        // 復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

        Patcher.ClassPatch gameServer = new Patcher.ClassPatch("zombie/network/GameServer");

        // 抑噪：`Send Toxic Building at [ x , y Toxic: b ]` 佔正式服 console 34.4%
        // （2026-08-16 實測 9512/27682 行／57 分鐘）。來源不是 vanilla——全服 77 個 mod 只有
        // PSR 呼叫 IsoBuilding.setToxic，其 PBSystem.suppressToxic 掛 Events.EveryOneMinute
        // （Day Length=1h → 每 2.5 真實秒）逐 powerbank 無條件 setToxic(false)，而
        // IsoBuilding.setToxic 的 putfield 沒有變更比對，每次都真的走到這個方法。
        // 訊息由 invokedynamic makeConcatWithConstants 組成（座標與 boolean 是變數）→ startsWith。
        // 只攔 log，封包一個不少：**不可**在 server 側做狀態去重——client 的
        // WorldRegionToMetaGrid.lambda$updateSquares$0（只在 IsoRegions.update 的 !GameServer.server
        // 分支執行）會自己把建築標成 toxic=true 且不回報 server，server 的 isToxic 只是「上次送了什麼」
        // 的殘影；去重等於把玩家鎖在會扣血的毒氣室（PSR 作者 v1.39→v1.40 已實證）。
        // 必須 method-scoped：GameServer 全 class 有 21 個 DebugLog.log(DebugType,String) 呼叫點，
        // 本方法內只有一個（offset 11）。
        // 代價：server console 少了一條「client 還在收廣播」的 liveness 訊號；該訊號在玩家端的
        // GameClient.receiveToxicBuilding（`Receive Toxic Building at [ `）仍在，本 patch 不動 client jar。
        Patcher.MethodOps toxicLog = gameServer.method("sendToxicBuilding", "(IIZ)V");
        toxicLog.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, DL, "log", DL_TYPE_STR, "logType"));
        toxicLog.expectedHits = 1;
        patches.add(gameServer);

        // 大量 chunk unload 會逐 entity 從 Engine 全域陣列與各 bucket 做 identity 線性搜尋；
        // 四個精確 add/remove callsite 改道至 primitive sidecar index，生命週期與 callback 順序不動
        Patcher.ClassPatch entityManager = new Patcher.ClassPatch("zombie/entity/EngineEntityManager");
        Patcher.MethodOps entityAdd = entityManager.method("addEntityInternal",
                "(Lzombie/entity/GameEntity;)V");
        entityAdd.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, ENTITY_ARRAY, "add",
                "(Ljava/lang/Object;)V", FAST_ARRAY_REMOVAL, "add"));
        entityAdd.expectedHits = 1;
        Patcher.MethodOps entityRemove = entityManager.method("removeEntityInternal",
                "(Lzombie/entity/GameEntity;)V");
        entityRemove.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, ENTITY_ARRAY, "removeValue",
                "(Ljava/lang/Object;Z)Z", FAST_ARRAY_REMOVAL, "remove"));
        entityRemove.expectedHits = 1;
        // W106：processPendingOperations 單筆壞資料不再卡死主迴圈（docs/patches.md 2dn）。原版處理到 entity 為 null 的操作
        // （背景執行緒寫過操作池）或某筆拋例外時，例外在 pendingOperations.clear() 之前外拋，那筆永遠留在佇列、每 tick 重拋。
        // 三個 add/removeEntityInternal（javap offset 65、76、103；103 是 RemoveAll 死碼分支，SmokeCheck 鎖沒有呼叫者）
        // 同形改道 MdcEntityEngineGuard：null 略過、RuntimeException 收旗標後繼續，free 與 clear 照原版跑。-Dmdc.entityOpGuard=0|off。
        String engineGuard = "zombie/entity/MdcEntityEngineGuard";
        String geDesc = "(Lzombie/entity/GameEntity;)V";
        Patcher.MethodOps pendingOps = entityManager.method("processPendingOperations", "()V");
        pendingOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/EngineEntityManager",
                "addEntityInternal", geDesc, engineGuard, "applyAdd"));
        pendingOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/EngineEntityManager",
                "removeEntityInternal", geDesc, engineGuard, "applyRemove"));
        pendingOps.expectedHits = 3;
        patches.add(entityManager);

        // W105：非主執行緒的 engine 登記／移除排回主執行緒（docs/patches.md 2dm）。42.22.2 的 UnregisterEntity 不看是否登記過、
        // 一律 Engine.removeEntity，ServerPlayersVehicles 載車時就在背景執行緒寫 EngineEntityManager 的佇列與操作池。
        // RegisterEntity 的 Engine.addEntity（offset 305）、UnregisterEntity(GameEntity,Z) 的 Engine.removeEntity（offset 9）、
        // Update 的 Engine.update（offset 15）同形改道，Save 頭部排空。-Dmdc.entityEngineDefer=0|off。
        Patcher.ClassPatch entityMgr = new Patcher.ClassPatch("zombie/entity/GameEntityManager");
        Patcher.MethodOps mgrRegister = entityMgr.method("RegisterEntity", geDesc);
        mgrRegister.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/Engine", "addEntity",
                "(Lzombie/entity/GameEntity;)Z", engineGuard, "addEntity"));
        mgrRegister.expectedHits = 1;
        Patcher.MethodOps mgrUnregister = entityMgr.method("UnregisterEntity", "(Lzombie/entity/GameEntity;Z)V");
        mgrUnregister.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/Engine", "removeEntity",
                geDesc, engineGuard, "removeEntity"));
        mgrUnregister.expectedHits = 1;
        Patcher.MethodOps mgrUpdate = entityMgr.method("Update", "()V");
        mgrUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/Engine", "update", "()V",
                engineGuard, "update"));
        mgrUpdate.expectedHits = 1;
        Patcher.MethodOps mgrSave = entityMgr.method("Save", "()V");
        mgrSave.headCall = new Patcher.HeadCall(engineGuard, "beforeSave", "()V", new int[0]);
        mgrSave.expectedHits = 1;
        patches.add(entityMgr);

        Patcher.ClassPatch entityBucket = new Patcher.ClassPatch("zombie/entity/EntityBucket");
        Patcher.MethodOps bucketMembership = entityBucket.method("updateMembership",
                "(Lzombie/entity/GameEntity;)V");
        bucketMembership.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, ENTITY_ARRAY, "add",
                "(Ljava/lang/Object;)V", FAST_ARRAY_REMOVAL, "add"));
        bucketMembership.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, ENTITY_ARRAY, "removeValue",
                "(Ljava/lang/Object;Z)Z", FAST_ARRAY_REMOVAL, "remove"));
        bucketMembership.expectedHits = 2;
        patches.add(entityBucket);

        // 退役（2026-09-02）：食材重量記憶化（InventoryItem.getExtraItemsWeight 的
        // CreateItem 改道）。observe 實測收益僅 0.06–0.18%，「永不啟用 on」已定案——
        // W3-2 的教訓是「只有量測證明有收益」，這次量測的答案是沒有。
        // 詳見 docs/patches.md 2w；復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

        // ---- 行為（method 範圍內常數替換；ClassWriter 產新常數池條目，不動共享條目）----

        // 42.20 移除，重新分析後定案**不恢復**（完整論證見 docs/patches.md 2a）：
        // 新模型的 culling 掃描來源是 per-connection zombiesToSend（只收「有主且主人非本
        // 連線」的殭屍）——無主殭屍永遠不進列表，而它們正是當初做此手術的理由（大世界
        // 記憶體壓力主源）。在新模型加速取樣只會多刪一小撮受雙倍保護半徑＋額度上限管制
        // 的有主殭屍，與目標脫鉤。殭屍堆積要處理得換切入點，不是這個常數。
        // TIS 重寫了 ZombieCountOptimiser——`startCount()`＋`incrementZombie()` 併成
        // `prepareZombiesForDeletion()V`，判定基準從「全域殭屍總數」改為 per-connection 的
        // `zombiesToSend` 列表，且每個連線帶自己的 `zombiesCountForDelete` 遞減額度；
        // `canBeDeletedUnnoticed` 多收 UdpConnection 參數，安全距離從 `(range-2)*10/2`
        // 放寬成 `(range-2)*10`（判定半徑 ×2＝更不容易刪）。常數 10 仍在新方法內，但整個
        // 壓力模型已不同，沿用舊結論等於沒有依據——重新分析後再決定是否恢復。

        // 動物壓力三調：閒置衰減 x2、聲音壓力 /3、屠宰連鎖上限減半（clamp 與行為路徑全保留）
        Patcher.ClassPatch animal = new Patcher.ClassPatch("zombie/characters/animals/IsoAnimal");
        Patcher.MethodOps a1 = animal.method("updateStress", "()V");
        a1.consts.add(new Patcher.ConstChange(5500.0f, 2750.0f));
        a1.expectedHits = 1;
        // 42.20 改寫：`changeStress(sound.radius / 20.0F)` -> `changeStress(sound.radius * 0.05F)`
        // （數學等價，但常數池條目換成乘數）。同時新增 wild 分支的
        // `fleeDistance = sound.radius * 3.0F + 20.0F`——方法內因此**仍剛好有一個 20.0f**，
        // 沿用舊座標會通過命中數守門卻改到逃跑距離。改乘數才是原本的「聲音壓力 ÷3」。
        Patcher.MethodOps a2 = animal.method("respondToSound", "()V");
        a2.consts.add(new Patcher.ConstChange(0.05f, 1.0f / 60.0f));
        // W48 動物聽覺掃描量測＋W48-2 空間索引（docs/patches.md 2bk）：伺服器每隻動物每 tick 經 getSoundAnimal 整份掃全域
        // soundList。唯一呼叫點 1:1 改道 AnimalSoundProbe（計時、抽樣統計），查詢交給 AnimalSoundIndex（依位置只算
        // 可能在範圍內的聲音，回傳值與原版相同）。-Dmdc.animalSoundProbe=0|off 停量測；-Dmdc.animalSoundIndex=0|off 回原版。
        a2.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/WorldSoundManager", "getSoundAnimal",
                "(Lzombie/characters/animals/IsoAnimal;)Lzombie/WorldSoundManager$WorldSound;",
                "zombie/mdc/AnimalSoundProbe", "getSoundAnimal"));
        a2.expectedHits = 2;
        Patcher.MethodOps a3 = animal.method("killed", "(Lzombie/characters/IsoPlayer;)V");
        a3.consts.add(new Patcher.ConstChange(30.0f, 15.0f));
        a3.expectedHits = 1;
        // W3-3（2026-08-05 效能第三波，三稜鏡對抗審查定稿）：updateLOS 對同層所有移動物件
        // （殭屍數千）無水平距離過濾直接呼叫 behavior.spotted()——spotted() 全部持久效果的
        // 距離門檻 ≤ spottingDist(≈10)，遠距呼叫在 vanilla 中除「spottedChr=null＋lastAlerted
        // 衰減」無條件前綴外零效果（審查逐行證偽；接受共享 RNG 流分歧，MP 無決定性依賴）。
        // 兩處呼叫點（殭屍分支＋玩家分支）改道距離預過濾 helper（前綴逐句重放＋每呼叫 live 讀
        // spottingDist）。IsoAnimal.spotted 轉發方法內的第三處**不動**——外部另有
        // IsoPlayer.TestAnimalSpotPlayer 以 bForced=false＋Manhattan 距離經其進入（流量可忽略）。
        // 去虛擬化前提由 SmokeCheck 全 jar walk 把關：BaseAnimalBehavior 後代零 spotted 覆寫。
        Patcher.MethodOps a4 = animal.method("updateLOS", "()V");
        a4.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/behavior/BaseAnimalBehavior", "spotted",
                "(Lzombie/iso/IsoMovingObject;ZF)V",
                "zombie/characters/animals/behavior/AnimalSpottedPrefilter", "spotted"));
        a4.expectedHits = 2;
        // W18 動物 LOS 節流閘（2026-08-25，60 張 jcmd 採樣@66人晚峰：updateLOS 單一 leaf 41.7%
        // 主執行緒；docs/patches.md 2af、docs/animal-los-gate-design-v1.md；前案佐證
        // docs/isoanimal-updatelos-design-v1.md 40人層 18.3%＋server-only 七呼叫點表）：每動物
        // 每 tick 掃 getCell().getObjectList() 全表（Set）只為找 zombie/player 呼叫 spotted()。
        // caller 側 updateInternal 內唯一 updateLOS callsite（42.21.0 javap offset 205）改道 AnimalLosGate——
        // observe 量化（size 分布＋耗時採樣）、enforce 以 vanilla frameCounter 輪轉每動物每
        // N tick 掃一次（grok 審查修正：v1 草案 nanoTime 窗口在低 fps 有 gcd 剩餘類永久失明；
        // Δframe=1 是 server⇒FULL⇒frameMod=1 的條件性事實，SmokeCheck 承重前提釘＋helper
        // gateApplies fail-open 雙保險，見 patches.md 2af）。行為代價=spotted 速率 ×1/N＋首偵
        // 延遲 ≤(N-1) tick，故預設 N=2 保守出貨（-Dmdc.animalLosN 1..16 可調）。動物版
        // spottedList 恆 {this} 零 server 消費者（skip 零差）；聽覺 respondToSound 不經 LOS。
        // 三態 -Dmdc.animalLosGate（0|off / 1|enforce / 2|observe 預設，parseMode 文字別名）。
        Patcher.MethodOps a5 = animal.method("updateInternal", "()V");
        a5.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "updateLOS", "()V",
                "zombie/mdc/AnimalLosGate", "updateLOS"));
        // W137 推不動的小動物不找鄰居（docs/patches.md 2et）：兩個 separate()（javap offset 46 客戶端分支、125 伺服器分支）改道
        // AnimalUpdateCuts.separate。-Dmdc.smallAnimalSeparateSkip=0|off 原版。
        a5.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "separate", "()V",
                "zombie/mdc/AnimalUpdateCuts", "separate"));
        a5.expectedHits = 3;
        patches.add(animal);
        // W136 動物不查鍵盤（docs/patches.md 2es）：frameStep 唯一的 updateToggleButtons()（javap offset 5，前 aload_0、後 return）改道
        // AnimalUpdateCuts.updateToggleButtons，伺服器上的動物不呼叫。CharacterInputComponent 原本沒有 ClassPatch。
        // -Dmdc.animalInputSkip=0|off 原版。
        Patcher.ClassPatch input = new Patcher.ClassPatch("zombie/characters/component/CharacterInputComponent");
        Patcher.MethodOps inputStep = input.method("frameStep", "()V");
        inputStep.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/component/CharacterInputComponent", "updateToggleButtons", "()V",
                "zombie/mdc/AnimalUpdateCuts", "updateToggleButtons"));
        inputStep.expectedHits = 1;
        patches.add(input);
        // W138 遠處沒在動的動物每 4 幀更新一次（docs/patches.md 2eu）：放哪個桶由 startFrame 既有的改道（W89 IdleVehicleThrottle.add）決定；
        // 這裡只補 wanderIdle 兩處每次更新擲一次的待機小動作機率（javap offset 330、646，後面都緊接 Rand.NextBool）。
        // BaseAnimalBehavior 原本沒有 ClassPatch。-Dmdc.farAnimalThrottle=2|observe（預設）／1|on／0|off。
        Patcher.ClassPatch behavior = new Patcher.ClassPatch("zombie/characters/animals/behavior/BaseAnimalBehavior");
        Patcher.MethodOps wander = behavior.method("wanderIdle", "()V");
        wander.fieldGetRedirects.add(new Patcher.FieldGetRedirect("zombie/characters/animals/AnimalDefinitions", "idleEmoteChance", "I",
                "zombie/mdc/FarAnimalThrottle", "idleEmoteChance"));
        wander.expectedHits = 2;
        patches.add(behavior);
        // W48-2：WorldSoundManager 建構子唯一 PUTFIELD soundList 之前包成 AnimalSoundIndex.SoundList（ArrayList 子類，
        // 記追加與 set 次數，其餘變動看 modCount），索引才知道何時只需補尾端、何時整份重建。
        Patcher.ClassPatch worldSound = new Patcher.ClassPatch("zombie/WorldSoundManager");
        Patcher.MethodOps wsmInit = worldSound.method("<init>", "()V");
        wsmInit.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTFIELD, "zombie/WorldSoundManager", "soundList",
                "Ljava/util/List;", "zombie/mdc/AnimalSoundIndex", "wrapSoundList"));
        wsmInit.expectedHits = 1;
        patches.add(worldSound);

        // 42.20.2 官方收編，退役：popman buffer 隔離 v3（fieldGetSwap ×10＋count-clamp）。
        // 官方新增 readByteBuffer = allocateDirect(1024) 專用讀 buffer，updateMain 全部 10 處
        // 讀側 getfield 換用之、n_getAddZombieData 亦改收——正規化後指令序列與我方 v3 完全
        // 同構（僅欄位替換），寫側 byteBuffer 不動。讀寫共用的 position 併發根因已由官方根治，
        // clamp 保險絲失去防護對象。原根因鏈與 v1-v3 演進全文見 docs/patches.md 2h。

        // ---- 效能第一波（2026-08-02，66 份低谷 thread dump 聚合定案，Claude/codex 雙審一致）----

        // 殭屍載具視線 broad-phase 預篩：isVehicleBetween 對整個 cell 每台載具做完整 OBB 相交
        // （每台 2 次矩陣求逆＋6 次向量池借還，dump 佔比 ~23% 最大宗）。改道唯一的
        // getIntersectPoint 呼叫點到保守包圍球預篩——球外幾何上不可能相交直接回 null
        // （呼叫端只判非 null，零語意差），球內或異常原樣委派。per-vehicle 動態半徑
        // （extents/COM L1 上界＋膨脹，零 false-negative），不動 CombatManager 等其他呼叫者。
        Patcher.ClassPatch zombieVeh = new Patcher.ClassPatch("zombie/characters/IsoZombie");
        Patcher.MethodOps zvb = zombieVeh.method("isVehicleBetween", "(FFF)Z");
        zvb.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle",
                "getIntersectPoint", "(Lorg/joml/Vector3f;Lorg/joml/Vector3f;Lorg/joml/Vector3f;)Lorg/joml/Vector3f;",
                "zombie/mdc/VehicleIntersectPrefilter", "getIntersectPoint"));
        zvb.expectedHits = 1;
        patches.add(zombieVeh);

        // 42.20.2 官方收編，退役：VehicleManager.connected 512→256。官方直接刪除 connected[512]
        // 與 BaseVehicle.connectionState[512] 雙陣列，serverUpdate 的 512-slot 掃描迴圈整段移除，
        // 改為 per-connection 的 UdpConnection.vehicleStates HashMap（vehicleId 為 key、惰性建立）
        // ——比我方砍半更徹底。sipush 512 座標已不存在。原分析見 docs/patches.md 2k-2。

        // ---- 效能第二波 P5：42.20.2 官方收編，全家族 15 站退役（2026-08-06 四家族覆核定案）----
        // 官方在 IsoCell 原生實作了我方 sidecar 設計：新增 processIsoObjectSet 與
        // staticUpdaterObjectSet 伴生 HashSet、processIsoObjectRemove 直接 ArrayList→HashSet、
        // 新增 removeFromStaticUpdaterObjectList() 公開 API。所有熱路徑（卸載側 contains miss、
        // 載入側 remove+contains、S 清單去重、IsoObject.removeFromWorld miss、IsoDeadBody 經
        // getter 的旁路變異）全數 O(1)；ProcessIsoObject 另加 isEmpty 快速路徑（常態 R=0 零成本，
        // 優於我方 O(P+R)）。ProcessStaticUpdaters 的 n--/size-- 補償迭代逐指令保留。
        // 15 站中 14 站的 ArrayList 呼叫已改為 Set INVOKEINTERFACE（座標消失），唯一殘存的
        // ArrayList.removeAll 參數已是 HashSet——「命中數對但語境變了」的教科書案例。
        // 官方版與我方版差異（記錄在案）：equals-based Set 而非 identity（現行等價，IsoObject
        // 階層零 equals 覆寫）、無 audit/kill 保險絲、裸 getter 仍外洩（風險轉為官方所有）。
        // 設計全文 docs/p5-chunk-unload-design-v2.md、覆核證據 docs/patches.md 2m。

        // 退役（2026-09-28，42.21.0 官方已修）：2l 假死修復 GlassAttachmentGuard——官方把
        // IsoGridSquare.removeGlassAttachments 改寫為反向迴圈（無 n-- 補償），移除失敗也不可能無限迴圈；
        // 復活：git checkout 8d2bee8 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/GlassAttachmentGuard.java

        // ---- 防崩潰頭部守衛（codex 對抗審查定案：guard-before-super、最小頭部插入）----

        // hit 封包 stale/type-confused reference：getZombie()=tryCastTo 可回 null，原版 9 個 setter 無檢查；
        // 守衛必須在 super.process() 之前（否則 character-null 先在父類 NPE、type-confusion 先寫錯角色）
        Patcher.ClassPatch hitZ = new Patcher.ClassPatch("zombie/network/fields/hit/Zombie");
        Patcher.MethodOps hz = hitZ.method("process", "()V");
        hz.headGuard = new Patcher.HeadGuard(0, "zombie/network/fields/hit/Zombie", "getZombie",
                "()Lzombie/characters/IsoZombie;");
        hz.expectedHits = 1;
        patches.add(hitZ);

        // Fall.process 對傳入 character 無 null 檢查；守衛＝縱深防禦（封包 pipeline 後續仍可能用 target）
        Patcher.ClassPatch hitF = new Patcher.ClassPatch("zombie/network/fields/hit/Fall");
        Patcher.MethodOps hf = hitF.method("process", "(Lzombie/characters/IsoGameCharacter;)V");
        hf.headGuard = new Patcher.HeadGuard(1, null, null, null);
        hf.expectedHits = 1;
        patches.add(hitF);

        // 受精蛋清除豁免（IsoGridSquare.load，2026-08-04 上線 → 2026-08-08 退役，見 patches.md 2n）：
        // 退役原因不是失效。正式服 log 實證 server 端豁免完全正常（keptLoads 數千、expiredLoads
        // 與 anomalies 全零、單顆蛋 progress 推進到 1148/1260）。真正的問題在 client：清除區塊
        // 沒有 GameClient.client 守衛，而 SandboxOptions 由 server 在連線握手時完整同步
        // （ConnectionDetails.writeSandboxOptions → SandboxOptions.load），client 端判定條件與
        // server 完全一致卻沒有對應改道，於是每次 chunk 載入都自行把蛋濾掉——玩家看不到也撿不
        // 起來，只能等它孵成小雞。決策：回歸原版行為（蛋照 24h 清除），引導玩家把雞養在雞舍下蛋。

        // ---- 效能第三波 W3（2026-08-05，三線並行分析＋三稜鏡對抗審查定稿；
        //      docs/wave3-design-v1.md，W3-3 見上方 IsoAnimal 條目）----

        // W3-1 殭屍 ownership 重選舉錯峰節流：lastChangeOwner 只在實際換手時寫入，
        // owner 穩定的殭屍每 tick 都全額重選舉（O(連線×玩家) 距離掃描，Z≈2500、C≈80
        // 時每 tick ~20 萬次）。改道 packer 迴圈內唯一的 manager.updateAuth 呼叫點到
        // tick 計數器錯峰 helper（每隻已擁有殭屍每 3 個 pass 選舉一次——PERIOD 取質數
        // 免疫長 pass 步進 2 的殘差鎖死；wall-clock 版因與退化 tick 週期共振遭三稜鏡
        // 一致否決，單欄位 tick 版再被 code review MAJOR-1 打回）。owner==null／isDead／
        // SwitchZombiesOwnershipEachUpdate=true 一律即刻放行；NetworkZombieManager.
        // clearTargetAuth 內另一 callsite 不動（斷線清理不節流）。
        // 下游疊加契約：未來若做 ping 加權 owner 選舉（改 manager.updateAuth 內部），
        // 須以節流後頻率（~400ms/隻）為基準頻率重新論證。
        Patcher.ClassPatch packer = new Patcher.ClassPatch("zombie/popman/NetworkZombiePacker");
        Patcher.MethodOps packerAuth = packer.method("updateAuth", "()V");
        packerAuth.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/popman/NetworkZombieManager", "updateAuth",
                "(Lzombie/characters/IsoZombie;)V",
                "zombie/mdc/ZombieAuthThrottle", "updateAuth"));
        packerAuth.expectedHits = 1;
        patches.add(packer);

        // W3-2（ECS getECSClass ClassValue memo）已撤刀：microbenchmark 實測 vanilla
        // 0.93ns/call vs memo 1.19ns/call——深度 1 元件（常態）的 superclass walk 是
        // 1 次 getSuperclass intrinsic＋2 次參考比較，比 ClassValue fast path 更便宜，
        // memo 為淨劣化。三稜鏡面板 GO×3 但估算（0.5-2% 收益）被量測推翻；教訓：
        // 「零風險」不等於「有收益」，收益宣稱低於實作複雜度的刀必須先量測。

        // W3-4 車輛 couldSee 掃描的 server 死工消除：update() 每車每 tick 對 AABB 10–18 格
        // 做 getGridSquare＋isCouldSee＋相交掃描，結果唯一去處 setTargetAlpha 在 server 端
        // 是 vanilla 自己 if(!GameServer.server) 擋掉的 no-op、getTargetAlpha 恆回 1.0F
        // （targetAlpha[] 全 jar 僅四個守衛讀點，審查逐項證偽）。server 直接回 true 等價
        // 短路；非 server 走 public API 逐指令複刻 fallback（部署面不可達）。
        // render()V 內同名 callsite 不得觸碰——method-scope 鎖定＋SmokeCheck 負對照。
        Patcher.ClassPatch baseVeh = new Patcher.ClassPatch("zombie/vehicles/BaseVehicle");
        Patcher.MethodOps vehUpdate = baseVeh.method("update", "()V");
        vehUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/vehicles/BaseVehicle", "couldSeeIntersectedSquare", "(I)Z",
                "zombie/mdc/VehicleCouldSeeGate", "couldSeeIntersectedSquare"));
        vehUpdate.expectedHits = 1;
        // W85 只把動物附近的載具送進 native 尋路（docs/patches.md 2ct；BaseVehicle 只能有這一個 ClassPatch）：
        // scriptReloaded(Z) 的 PathfindNative.removeVehicle（javap offset 236）＋addVehicle（243）、addToWorld(Z) 的 addVehicle（159）、
        // removeFromWorld() 的 removeVehicle（362）同形改道 MdcPathfindVehicleScope（receiver＝PathfindNative.instance 前置）。
        String vehScope = "zombie/pathfind/nativeCode/MdcPathfindVehicleScope";
        String scopeNative = "zombie/pathfind/nativeCode/PathfindNative";
        String scopeVehDesc = "(Lzombie/vehicles/BaseVehicle;)V";
        Patcher.Site scopeAdd = new Patcher.Site(Opcodes.INVOKEVIRTUAL, scopeNative, "addVehicle", scopeVehDesc,
                vehScope, "addVehicle");
        Patcher.Site scopeRemove = new Patcher.Site(Opcodes.INVOKEVIRTUAL, scopeNative, "removeVehicle", scopeVehDesc,
                vehScope, "removeVehicle");
        Patcher.MethodOps vehReload = baseVeh.method("scriptReloaded", "(Z)V");
        vehReload.redirects.add(scopeAdd);
        vehReload.redirects.add(scopeRemove);
        vehReload.expectedHits = 2;
        Patcher.MethodOps vehAddWorld = baseVeh.method("addToWorld", "(Z)V");
        vehAddWorld.redirects.add(scopeAdd);
        vehAddWorld.expectedHits = 1;
        Patcher.MethodOps vehRemoveWorld = baseVeh.method("removeFromWorld", "()V");
        vehRemoveWorld.redirects.add(scopeRemove);
        vehRemoveWorld.expectedHits = 1;
        // W107：背景載車時把拖車動物放進車廂的整段排回主執行緒（docs/patches.md 2do）。load(ByteBuffer,int,boolean) 兩個
        // addAnimalInTrailer(IsoAnimal)（javap offset 908、969）同形改道 TrailerAnimalDefer；排空點是 VehiclesDB2$QueueLoadChunk.processMain
        // 頭部（下方獨立 ClassPatch）。-Dmdc.trailerAnimalDefer=0|off。
        Patcher.MethodOps vehLoad = baseVeh.method("load", "(Ljava/nio/ByteBuffer;IZ)V");
        vehLoad.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "addAnimalInTrailer",
                "(Lzombie/characters/animals/IsoAnimal;)V", "zombie/mdc/TrailerAnimalDefer", "addAnimalInTrailer"));
        vehLoad.expectedHits = 2;
        patches.add(baseVeh);
        Patcher.ClassPatch loadChunkItem = new Patcher.ClassPatch("zombie/vehicles/VehiclesDB2$QueueLoadChunk");
        Patcher.MethodOps loadChunkMain = loadChunkItem.method("processMain", "()V");
        loadChunkMain.headCall = new Patcher.HeadCall("zombie/mdc/TrailerAnimalDefer", "beforeLoadChunkMain", "()V", new int[0]);
        loadChunkMain.expectedHits = 1;
        patches.add(loadChunkItem);

        // 退役（2026-11-10，42.22.2 官方已修）：W12 車輛 DB chunk 索引守衛（VehicleBuffer.set）。
        // 42.22.2 的 set 不再讀 vehicle.chunk：x/y 存入後 `wx = PZMath.fastfloor(x / 8.0F)`、`wy` 同理
        // （就是 W12 的推導式），開檔時 SQLStore.init → repairStoredVehicleChunks 依 x/y 修正既有列，
        // 讀車時跳過非 finite 座標。復活：git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/src/Patcher.java
        // （VehicleChunkIndexRepair 手術形態只有 W12 用，一起刪了）patcher/game/zombie/mdc/VehicleChunkIndexGuard.java
        // patcher/tests/vehicle-chunk-index patcher/src/SmokeCheck.java build.ps1

        // ---- W4-1 v2 chunk 供給併包（2026-09-07 復活，預設 observe；docs/patches.md 2p）----
        // vanilla 供給＝主迴圈每幀、每連線只交付一個 ccr（update() 的 ready 閘內 remove(0) 一次），
        // 而 client 每跨一個 chunk 邊界就把整列 chunkGridWidth（1080p 以上＝19）個 chunk 打成
        // 一包、parse 每包配一個新 ccr ⇒ 每玩家供給上限＝fps × 一列。74 人時主迴圈 3.2 fps
        // ⇒ ~61 chunk/s，時速 100 直行需 ~66、斜行 ~93 ⇒ 前緣補不上（9/6 22:50 實案）。
        // v1（BATCH=8）被 9/2 誤退役：一列 19 > 8 ⇒ 隊首永遠 skipFull、刀從未真正併包；
        // 退役統計 full=66,823/packed=82 其實證明「佇列 ≥2」一個晚上近 7 萬次＝積壓是常態。
        // v2：批次上限突破 20（chunks 是無上限 ArrayList，消費端依 size() 迴圈；20 只是
        // parse／pending 的分割門檻，不動 isChunksFilled），預設 38＝兩列、上限 60。
        // 掛點維持 removeOlderDuplicateRequests()V 頭部（ready 閘內、vanilla 去重之前）：
        // 閘外會與 worker 共用 bb/sb/bbw 與 cancelled HashSet 競爭，故絕不拆 ready 閘。
        // 觀測三掛點：update() 頭部 headCall（閘外，只計數＋tick 邊界，不碰 pds 欄位）量
        // ready=false 比例；dedupe 頭部量佇列深度／隊首大小／would-merge；update() 內唯一的
        // IsoChunk.SaveLoadedChunk 1:1 改道量主執行緒序列化耗時（enforce 的代價）。
        // 三態 -Dmdc.chunkPacker（0|off／1|enforce／2|observe 預設）。
        String packerCls = "zombie/mdc/ChunkRequestPacker";
        String pdsDesc = "(Lzombie/network/PlayerDownloadServer;)V";
        Patcher.ClassPatch pds = new Patcher.ClassPatch("zombie/network/PlayerDownloadServer");
        Patcher.MethodOps pdsUpdate = pds.method("update", "()V");
        pdsUpdate.headCall = new Patcher.HeadCall(packerCls, "onUpdate", pdsDesc);
        pdsUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk",
                "SaveLoadedChunk", "(Lzombie/network/ClientChunkRequest$Chunk;Ljava/util/zip/CRC32;)V",
                packerCls, "saveLoadedChunk"));
        pdsUpdate.expectedHits = 2;
        Patcher.MethodOps pdsDedupe = pds.method("removeOlderDuplicateRequests", "()V");
        pdsDedupe.headCall = new Patcher.HeadCall(packerCls, "packQueue", pdsDesc);
        pdsDedupe.expectedHits = 1;
        patches.add(pds);

        // ---- W43 地面物品過期清除時機同步（2026-09-27；docs/patches.md 2bg）----
        // 不新增手術：掛在上面 W4-1 的 SaveLoadedChunk 改道 helper 內，序列化前先清掉 client
        // 載入時會丟棄的過期地面物品（IsoGridSquare.load 無 client 守衛＋RemoveItemFromSquare
        // 按序號刪 ⇒ 兩邊清單錯位產生幽靈物品）。-Dmdc.worldItemExpiry=0|off 回原版。

        // ---- W44 物品搬移失敗即時回報（2026-09-27；docs/patches.md 2bg）----
        // TransactionManager.update() 失敗只 setState(Reject) 不送封包，client 要等時長+10 秒
        // 逾時才 forceComplete（讀條走滿後空等、東西沒拿到）。三個 setState 1:1 改道，Reject 時
        // 比照 Done 分支以同一物件回送。-Dmdc.transactionReject=0|off 回原版。
        Patcher.ClassPatch txManager = new Patcher.ClassPatch("zombie/core/TransactionManager");
        Patcher.MethodOps txUpdate = txManager.method("update", "()V");
        txUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/Transaction",
                "setState", "(Lzombie/core/Transaction$TransactionState;)V",
                "zombie/core/MdcTransactionReject", "setState"));
        txUpdate.expectedHits = 3;
        patches.add(txManager);

        // 退役（2026-11-10，42.22.2 官方已修）：W5 容器環防崩潰守衛（docs/patches.md 2q）。42.22.2 把
        // getCharacter／isInCharacterInventory 改成有界迴圈（`depth < 16`，走回自己 `== this` 也停），
        // 方法內沒有自身遞迴可改道、也不會再 StackOverflowError；AddItem 兩個多載另先查
        // chainContainsContainingItem，拒絕把容器放進自己的子孫。容器環捕手的診斷 log 隨刀移除。
        // 復活：git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/ContainerCycleGuard.java
        // patcher/tests/cycle-guard patcher/src/SmokeCheck.java build.ps1
        Patcher.ClassPatch itemCont = new Patcher.ClassPatch("zombie/inventory/ItemContainer");
        // ---- W41 跨執行緒 processItems 寫入改道主執行緒（docs/patches.md 2bd）----
        // ServerPlayersVehicles 執行緒載入車輛時經 BaseVehicle.setCurrentKey → AddItem 直接寫主執行緒的
        // IsoCell.processItems（ArrayList）；42.23 起 AddItem 兩個多載改呼叫 InventoryItem.addToProcessItems()V
        // （原版內含 IsoWorld.instance.currentCell null 檢查後呼叫 IsoCell.addToProcessItems），1:1 改道，
        // 非主執行緒時排入佇列，由 ProcessItems 頭部在主執行緒補登記。
        for (String addDesc : new String[]{
                "(Lzombie/inventory/InventoryItem;)Lzombie/inventory/InventoryItem;",
                "(Ljava/lang/String;)Lzombie/inventory/InventoryItem;"}) {
            Patcher.MethodOps addItem = itemCont.method("AddItem", addDesc);
            addItem.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                    "zombie/inventory/InventoryItem", "addToProcessItems", "()V",
                    "zombie/mdc/ProcessItemsGuard", "addToProcessItems"));
            addItem.expectedHits = 1;
        }
        // W30（容器大批物品登記）已於 2026-09-27 退役：W45 讓 processItems 的 contains 變 O(1)，批次登記的
        // 原版逐件迴圈即為 O(M)，W30 的暫時索引不再有收益（正式服本就幾乎不觸發）。復活見 docs/patches.md 2ar 後記。
        patches.add(itemCont);

        // ---- W6 地圖格載入捕手（2026-08-14 全服假死實案，凍結 114 分鐘；docs/patches.md 2r）----
        // 事故：IllegalArgumentException「Entity is already registered」由
        // GameServer.main(:972) → ServerMap.preupdate(:969) → ServerCell.Load2/RecalcAll2
        // → IsoChunk.doLoadGridsquare(:3973) → IsoObject.addToWorld(:4497) 拋出。
        // GameServer.main 攔住例外只印出來，但攔截點在迴圈最上方——這一圈剩下的工作
        // （更新世界、處理封包、推進 frame）全數跳過，而該地圖格還留在待載入佇列裡，
        // 下一圈同一個物件同樣被拒絕，每 0.1 秒一次。frame 永久停在 46186、凍結 114 分鐘，
        // 靠排程的 mod 更新重啟才結束（沒有任何人是為了救它而重啟）。此為活鎖非崩潰，
        // 「進程掛掉就重啟」的保護救不了。同一條逐行相同的 stack 在 8/07 18:05 也發生過。
        // **非本專案所致（javap 實證，非時間相關性——log 只回溯到 7/29，entity patch 亦是
        // 7/29 上線，無乾淨基準線）**：addEntityInternal offset 0-8 是 entitySet.contains、
        // offset 11-27 就 athrow，而 FastIdentityArrayRemoval 改道在 offset 38 的
        // entities.add，位於 throw 之後拋出時執行不到；removeEntityInternal 由 offset 5 的
        // entitySet.remove 決定所有分支，我方改道的 removeValue 在 offset 29 而 offset 32
        // 是 pop，回傳值被丟棄不可能影響判斷。entitySet 全程未被碰過。
        // 手術：改道 doLoadGridsquare 內的 addToWorld callsite，catch 後記座標＋sprite 名跳過。
        // 降級極小：IsoObject.addToWorld offset 0 就是拋出點 GameEntity.addToWorld()，
        // 故後續 createContainersFromSpriteProperties／addItemsToProcessItems／
        // addObjectPoweredByGenerator 都還沒執行；且會拋出正代表該 entity 已登記在世界裡，
        // 先前成功的那次 add 已做過這些步驟。
        // doLoadGridsquare 內共有三處 addToWorld，全部通往同一個 throw 點（審查抓到的
        // blocking：初版只擋第一處，等於守衛對三分之二的觸發路徑失效）：
        //   offset 457  BaseVehicle.addToWorld()V        vehicles 迴圈           → 刻意留 vanilla
        //   offset 737  IsoObject.addToWorld()V          square.getObjects()    → 改道（兩次事故兇手）
        //   offset 947  IsoMovingObject.addToWorld()V    getStaticMovingObjects → 改道
        // IsoMovingObject 自己沒宣告 addToWorld（javap 計數 0），offset 947 派送到的是同一個
        // 方法體，包住它零額外語意風險；且該迴圈裝屍體（IsoDeadBody，正式服 id 已到 287089）。
        // BaseVehicle 相反：自己宣告 addToWorld 且開頭就有 addedToWorld 早退守衛（offset 0-26），
        // 方法體另含 parts／engine 掛載，包住它等於吞一個大得多的範圍——它仍是活的凍結路徑，
        // 此為有意識取捨，由 SmokeCheck 把它的呼叫數釘在 1（出現第四處即建置失敗）。
        // redirectDesc 以 site owner 組簽名，故 helper 需兩個同名多載。
        Patcher.ClassPatch isoChunk = new Patcher.ClassPatch("zombie/iso/IsoChunk");
        Patcher.MethodOps loadSquare = isoChunk.method("doLoadGridsquare", "()V");
        loadSquare.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoObject", "addToWorld", "()V",
                "zombie/mdc/ChunkLoadGuard", "addToWorld"));
        loadSquare.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoMovingObject", "addToWorld", "()V",
                "zombie/mdc/ChunkLoadGuard", "addToWorld"));
        loadSquare.expectedHits = 2;
        // 抑噪 #10（2026-09-27）：chunk 卸載時 `vehicle wasn't removed from world id=N`。dedicated server 的
        // IsoPlayer.players[] 只有 ServerLOS 執行緒瞬間寫入，BaseVehicle.removeFromWorld 的乘客早退幾乎不成立，
        // 原版印完這行隨即再呼叫一次 removeFromWorld 完成移除＝車輛卸載的正常路徑；
        // 9/26 20:06 session 3,002 行（678 個不同 id）、佔 log 5.7%。方法內唯一 DebugLog.log(String)。
        Patcher.MethodOps chunkUnload = isoChunk.method("removeFromWorld", "()V");
        chunkUnload.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, DL, "log", LOG_STR, "log"));
        chunkUnload.expectedHits = 1;   // W37 段另加兩個 IsoMovingObject.removeFromWorld
        patches.add(isoChunk);

        // 退役（2026-11-10，42.22.2 官方已修）：W7 朝向暫存執行緒隔離（docs/patches.md 2s）。42.22.2 的
        // setForwardDirectionFromIsoDirection 改成 `setForwardDirection(getVectorFromDirection(new Vector2()))`，
        // 方法內零 getstatic tempVector2_2，主執行緒與 LoaderThread 不再共用暫存。
        // 復活：git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/ForwardVectorGuard.java
        // patcher/src/SmokeCheck.java build.ps1
        Patcher.ClassPatch gameChr = new Patcher.ClassPatch("zombie/characters/IsoGameCharacter");
        patches.add(gameChr);   // W34＋W88＋W122 共用；emitter、DoDeath、fallenOnKnees 於下方掛入同一 ClassPatch

        // 退役（2026-09-28，42.21.0 官方已修）：W22 面向物件 sprite-grid null 守衛
        // （faceThisObject 的 getClosestSpriteGridObject 改道）。42.21 faceThisObject 開頭新增
        // `object.getObjectIndex() != -1` 早退，物件已不在其 square 的 objects 清單時不再進
        // sprite-grid 分支，原 NPE 前提消失。詳見 docs/patches.md 2ai；
        // 復活：git checkout 8d2bee8 -- <檔案>。

        // ---- W34 伺服器角色聲音參數跳過（2026-09-25；docs/patches.md 2aw）----
        // updateEmitter 第一行無條件 getFMODParameters().update()；server 上只有動物走到
        // （每 tick 兩次），腳步材質參數走訪格子物件，但 server emitter 恆為 Dummy、無 event
        // instance＝算出的值無讀者。晚峰 JFR 主執行緒 1.6%。唯一呼叫點 1:1 改道，
        // enforce 且 GameServer.server 才跳過。-Dmdc.emitterParamGate 0|off/1|enforce/2|observe（預設）。
        Patcher.MethodOps emitter = gameChr.method("updateEmitter", "()V");
        emitter.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/audio/FMODParameterList", "update", "()V",
                "zombie/mdc/EmitterParamGate", "update"));
        emitter.expectedHits = 1;

        // ---- W88 PVP=false 時玩家死亡不歸給玩家（2026-11-01；docs/patches.md 2cw）----
        // DoDeath(HandWeapon, IsoGameCharacter, boolean) 恰 2 個 invokevirtual getAttackedBy()（javap offset 5：後接
        // instanceof IsoPlayer／ifeq 進 non pvp 分支；offset 28：後接 checkcast IsoPlayer 給 PVPLogTool.logKill）同形改道
        // PveDeathLog（receiver 前置）：PVP=false、死者是非動物玩家、attackedBy 是玩家時回 null，原版走 else 分支寫 user.txt
        // 的 died (non pvp)、AnnounceDeath 公告「名字 is dead.」。不動欄位（屍體 killedBy、客戶端 killerId 照原版）。
        // -Dmdc.pveDeathLog=0|off 照原版。
        Patcher.MethodOps doDeath = gameChr.method("DoDeath",
                "(Lzombie/inventory/types/HandWeapon;Lzombie/characters/IsoGameCharacter;Z)V");
        doDeath.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoGameCharacter",
                "getAttackedBy", "()Lzombie/characters/IsoGameCharacter;", "zombie/mdc/PveDeathLog", "getAttackedBy"));
        doDeath.expectedHits = 2;

        // ---- W122 跌倒後把髒污送給本人與附近玩家（2026-12-08；docs/patches.md 2ee）----
        // fallenOnKnees(Z)V 在伺服器迴圈 4 次 addDirt 後，Rand.NextBool(4 + Nimble) 沒中就 return，只有中了的破洞分支才
        // syncVisuals()，所以多數跌倒客戶端收不到髒污。方法內唯一的 invokevirtual getPerkLevel(Perk)I（javap offset 169，
        // 髒污迴圈之後、破洞判定之前，god mode 與客戶端走不到）同形改道 FallDirtSync（receiver 前置）：照原版回等級，伺服器上
        // 對非動物的 IsoPlayer 記下「下一次亂數是破洞判定」；4 個 invokestatic Rand.NextBool(I)Z 同形改道 FallDirtSync.nextBool：
        // 照原版取亂數，緊接的那次沒中才呼叫原版 syncVisuals()，中了只留原版那一次（HumanVisual 不保證順序，不送兩份快照）。
        // -Dmdc.fallDirtSync=0|off 照原版。
        Patcher.MethodOps fall = gameChr.method("fallenOnKnees", "(Z)V");
        fall.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoGameCharacter",
                "getPerkLevel", "(Lzombie/characters/skills/PerkFactory$Perk;)I", "zombie/mdc/FallDirtSync", "getPerkLevel"));
        fall.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z",
                "zombie/mdc/FallDirtSync", "nextBool"));
        fall.expectedHits = 5;

        // ---- W8 chunk 寫入閘（2026-08-14；CRC-blam 家族 43 筆資料損失的止血＋蒐證；
        //      docs/patches.md 2t）----
        // 鑑識定案：43/43 筆 SANITY CHECK blam 的 log 值與磁碟檔逐位元組相符＝載入側無辜、
        // 檔案是寫入時就壞的（A 組 16 筆 crc=0＋body 自洽＝被捕捉在 Save() 回填 len 與 crc
        // 兩行之間；B 組 27 筆 header 屬於別份 body＝寫檔與重填撕裂）。機制未定罪——
        // 兩個假說已證偽（載入側共用 static＝43/43 對帳排除；ChunkSaveWorker 池化 buffer＝
        // hot-save 為 !GameServer.server 單機專屬），首嫌 ClientChunkRequest.Chunk 共用池
        // 未逐行證實。故閘門設計為**不依賴根因**：全 jar 恰 5 個 SafeWrite 呼叫點
        // （SmokeCheck census 釘死），伺服器實際可達的 3 個全部改道到快照→驗證→放行/擋下
        // 的 helper；被擋的寫入跳過（磁碟保留上一版）＋stack 蒐證＋checksum 歸零自癒重試。
        //
        // 掛點選擇：必須在「進入 SafeWrite 之前」——它的 new FileOutputStream 建構當下就
        // truncate 舊檔，內部攔截點來不及保住上一版。故 redirect 呼叫端而非 headCall 本體。
        // 不涵蓋的 2 個呼叫點：ChunkSaveWorker.WriteQueuedSave（唯一入列點 AddHotSave 被
        // !GameServer.server 閘死，SmokeCheck pin 該閘）、WorldGenerate（只寫首次生成
        // chunk、method-local buffer，寫壞也沒有玩家資料可失）。
        //
        // W4-1 交互：上線後 CRC-blam 由 0.30 升至 0.80 筆/重啟（2.7 倍，樣本 10 次重啟），
        // W4-1 是否為放大器未定案；本閘上線後壞寫入進不了磁碟，且 BLOCKED log 的 stack
        // 會直接指認寫入路徑——比關掉 W4-1 對照更快得到答案（使用者決策：W4-1 照跑）。
        Patcher.MethodOps chunkSaveB = isoChunk.method("Save", "(Z)V");
        chunkSaveB.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/iso/IsoChunk", "SafeWrite", "(IILjava/nio/ByteBuffer;)V",
                "zombie/mdc/ChunkWriteGuard", "safeWrite"));
        chunkSaveB.expectedHits = 2;   // 單機分支＋伺服器 checksum-diff 分支（伺服器只走後者，前者改道無害）

        // 42.22.2 對版：SaveLoadedTask.save 與 SaveUnloadedTask.save 都改成在 IsoChunk.WriteLock 內呼叫新的
        // private static ServerChunkLoader.writeChunk(Chunk)（算 CRC→不同才 SafeWrite→setChecksum），伺服器存檔
        // 的 SafeWrite 從 SaveLoadedTask.save 搬到這裡（卸載存檔也不再經 IsoChunk.Save(Z)）。全 jar 仍恰 5 個。
        // 新原版先寫檔再 setChecksum(本次 buffer 的 CRC)，helper 擋下時歸零的 checksum 會被蓋成壞 buffer 的
        // CRC；下一輪乾淨序列化的 bytes 必不同（相同就一樣壞、一樣該擋），dedup 照樣放行重寫。
        Patcher.ClassPatch sclWrite = new Patcher.ClassPatch("zombie/network/ServerChunkLoader");
        Patcher.MethodOps sclWriteM = sclWrite.method("writeChunk", "(Lzombie/network/ClientChunkRequest$Chunk;)V");
        sclWriteM.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/iso/IsoChunk", "SafeWrite", "(IILjava/nio/ByteBuffer;)V",
                "zombie/mdc/ChunkWriteGuard", "safeWrite"));
        sclWriteM.expectedHits = 1;
        patches.add(sclWrite);

        // 42.22.2 載入側：LoaderThread.run 改成 chunk.LoadChunk(wx, wy, threadSave.getPendingChunkData(wx, wy))，
        // 佇列中或正在寫的存檔 buffer（copyData 的私有副本）直接拿來載入、不經上面的寫入閘。它若損毀，原版
        // LoadChunk 失敗就 setChecksum(0)＋Blam＋LoadBrandNew，重生的 chunk 下輪存檔會通過寫入閘蓋掉磁碟好檔。
        // 同形改道到 ChunkWriteGuard.loadChunk：同一個 verify（＝原版載入側 checkLength／checkCRC），
        // enforce 不通過就以 null 呼叫原版 LoadChunk（改讀磁碟上一版）。javap：run 內 LoadChunk 恰 1。
        Patcher.ClassPatch sclLoader = new Patcher.ClassPatch("zombie/network/ServerChunkLoader$LoaderThread");
        Patcher.MethodOps sclLoaderRun = sclLoader.method("run", "()V");
        sclLoaderRun.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoChunk", "LoadChunk", "(IILjava/nio/ByteBuffer;)Z",
                "zombie/mdc/ChunkWriteGuard", "loadChunk"));
        sclLoaderRun.expectedHits = 1;
        patches.add(sclLoader);

        // 退役（2026-09-28，42.21.0 官方已修）：W9 之二 crcSave ×4 → dedupCrc（官方刪除共用
        // ServerChunkLoader.crcSave，save() 改用區域 new CRC32）；復活：git checkout 8d2bee8 -- <檔案>
        Patcher.ClassPatch sclSave = new Patcher.ClassPatch("zombie/network/ServerChunkLoader$SaveLoadedTask");
        // W9 之三（後半）：release() 歸還改道私有池（與 addLoadedJob 的租用配對）。42.22.2 的 release 變成
        // synchronized、先設 isReleased 再歸還，但不檢查已歸還；SaveChunkThread.update() 仍以無同步的
        // savedChunks 逐一 release，雙重 release 照樣會把同一 buffer 還給全域池兩次。
        Patcher.MethodOps sclRelM = sclSave.method("release", "()V");
        sclRelM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/ClientChunkRequest", "releaseChunk",
                "(Lzombie/network/ClientChunkRequest$Chunk;)V",
                "zombie/mdc/ChunkSaveIsolation", "releaseChunk"));
        sclRelM.expectedHits = 1;
        patches.add(sclSave);

        // ---- W9 存檔管線隔離（2026-08-14；CRC-blam 家族根治刀；docs/patches.md 2u）----
        // 退役（2026-09-28，42.21.0 官方已修）：之一 GETFIELD crc32 → headerCrc（官方刪除共用
        // SaveChunkThread.crc32，addLoadedJob 改用區域 new CRC32）；復活：git checkout 8d2bee8 -- <檔案>
        // 之三（前半，保留）：getChunk/getByteBuffer/releaseChunk 改道私有池——存檔管線退出
        // ClientChunkRequest 全域 static 共用池（與 N 條發送 WorkerThread 共用）。42.21 的
        // SaveChunkThread.update() 仍以無同步 savedChunks 歸還，主迴圈與 shutdown hook 並行
        // updateSaved 時可雙重 release＝全域池雙發同一殼／buffer；私有池同時關閉 W8 閘
        // 「完整重填自洽資料」的理論盲區。kill switch -Dmdc.chunkSaveIsolation=0。
        Patcher.ClassPatch sctIso = new Patcher.ClassPatch("zombie/network/ServerChunkLoader$SaveChunkThread");
        Patcher.MethodOps sctAddM = sctIso.method("addLoadedJob", "(Lzombie/iso/IsoChunk;)V");
        sctAddM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/ClientChunkRequest", "getChunk",
                "()Lzombie/network/ClientChunkRequest$Chunk;",
                "zombie/mdc/ChunkSaveIsolation", "getChunk"));
        sctAddM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/ClientChunkRequest", "getByteBuffer",
                "(Lzombie/network/ClientChunkRequest$Chunk;)V",
                "zombie/mdc/ChunkSaveIsolation", "getByteBuffer"));
        sctAddM.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/ClientChunkRequest", "releaseChunk",
                "(Lzombie/network/ClientChunkRequest$Chunk;)V",
                "zombie/mdc/ChunkSaveIsolation", "releaseChunk"));
        sctAddM.expectedHits = 3;   // 租用/配 buffer/例外歸還改道 ×3
        patches.add(sctIso);

        // W10：Lua 建構子例外保險絲（B）。W10-D：解析範圍限定在 NetTimedAction.parse；失敗清空 partial args，
        // 再由既有 action=null 路徑拒絕，Reject 由 42.21 原版 processServer 以 act.write 送出。
        // 不得在共用 table decoder 猜測替代物件。beginParse 將失敗原因綁定本次 parse、protectedCall 取用即清。
        // 退役（2026-09-28，42.21.0 官方已修）：W10-A processServer 兩個 write 改道（原版改用 act.write）；
        // 復活：git checkout 8d2bee8 -- patcher/src/PatchConfig.java patcher/game/zombie/mdc/NetTimedActionGuard.java
        String ntaGuard = "zombie/mdc/NetTimedActionGuard";
        Patcher.ClassPatch nta = new Patcher.ClassPatch("zombie/core/NetTimedAction");
        Patcher.MethodOps ntaParse = nta.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        ntaParse.headCall = new Patcher.HeadCall(ntaGuard, "beginParse", "(Lzombie/core/NetTimedAction;)V");
        ntaParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "se/krka/kahlua/integration/LuaCaller", "protectedCall",
                "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)"
                        + "Lse/krka/kahlua/integration/LuaReturn;",
                ntaGuard, "protectedCall"));
        ntaParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/PZNetKahluaTableImpl", "load",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                ntaGuard, "loadArgs"));
        ntaParse.expectedHits = 3;   // beginParse＋protectedCall＋actionArgs.load
        patches.add(nta);

        // W51：伺服器查不到 client 指定的動物時記一行（純觀測；docs/patches.md 2bo）。共用 table decoder 的
        // type 17（IsoAnimal）唯一 AnimalID.parse 1:1 改道，解析結果與例外照原版；其餘方法逐指令不變
        // （W10-D2 的猜測改道不得回來，SmokeCheck 釘）。kill switch -Dmdc.animalIdMiss=0。
        // 42.22：原版把 load(…B) 改成帶巢狀深度的 load(…BI)（舊方法刪除），type 17 語境逐指令相同，跟著改錨點。
        Patcher.ClassPatch netTable = new Patcher.ClassPatch("zombie/network/PZNetKahluaTableImpl");
        Patcher.MethodOps netTableLoad = netTable.method("load",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;BI)Ljava/lang/Object;");
        netTableLoad.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/fields/character/AnimalID", "parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                ntaGuard, "parseAnimalId"));
        netTableLoad.expectedHits = 1;
        patches.add(netTable);

        Patcher.ClassPatch ntaPkt = new Patcher.ClassPatch("zombie/network/packets/NetTimedActionPacket");
        Patcher.MethodOps ntaProcess = ntaPkt.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        ntaProcess.expectedHits = 1;   // W10-C stopPlayerActions 改道
        // ---- W10-C 靜默打斷觀測（立案 2026-08-28、落地 2026-09-02；docs/patches.md 2aj）----
        // processServer 對每個新 Request 先 stopPlayerActions，而 server 端 ActionManager.remove 只移出清單、
        // 不送任何封包——Accept 中的舊動作在 client 永遠等不到回應。observe 記被打斷者；enforce 補送 Reject
        // （同 id 重送不補）。helper 放 zombie.core：Action 是 package-private class。
        // kill switch：-Dmdc.timedActionProbe（2|observe 預設／1|enforce 補送 Reject／0|off）。
        // 退役（2026-09-28，42.21 對版）：W10-C (C) NetTimedAction.start tailCall 與 (R) ActionManager.update
        // perform／getConnectionFromPlayer×2 改道（負時長全是動畫合法 -1、R 無事證）；
        // 退役（2026-09-28，42.21.0 官方已修）：W10-E ActionManager.stop headCall＋remove(BZ) 改道（原版改以
        // (PlayerID,id) 分鍵、GeneralActionPacket.setReject 帶發送者）；
        // 復活：git checkout 8d2bee8 -- patcher/src/PatchConfig.java patcher/game/zombie/core/MdcTimedActionProbe.java
        String taProbe = "zombie/core/MdcTimedActionProbe";
        // 42.22：原版 stopPlayerActions 改收 IsoPlayer（ActionManager.isActionOf 比 onlineID）
        ntaProcess.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/core/ActionManager", "stopPlayerActions",
                "(Lzombie/characters/IsoPlayer;)V", taProbe, "stopPlayerActions"));
        patches.add(ntaPkt);

        // W10-C Request 上下文＋WorldSound 觀測的派送 bridge：在授權、解析、一致性與反作弊檢查之後、原版派送之前。
        // INVOKEINTERFACE(5 bytes)→INVOKESTATIC(3 bytes)，淨堆疊不變，ASM 依 Label 重定位 frames。
        // 退役（2026-11-10，42.22.2 官方已修）：動作封包 owner 檢查（-Dmdc.actionOwnerCheck）——ConnectionPlayer.parse 在伺服器
        // 只以 connection.getPlayerAt(index) 解析並把 id 改成該玩家的 onlineID，解析不到時 isConsistent 為 false、不派送；
        // W78 執行者檢查（-Dmdc.actionExecutorCheck，docs/patches.md 2cm）——processServer 的 Request 分支自己比
        // action.rawget("character") == player.getPlayer()（nil 也拒）。復活：git checkout 3f79700 -- patcher/src/PatchConfig.java
        // patcher/game/zombie/core/MdcTimedActionProbe.java patcher/tests/timed-action-probe（SmokeCheck／build.ps1 對應段一併取回）。
        Patcher.ClassPatch packetDispatch = new Patcher.ClassPatch("zombie/network/PacketTypes$PacketType");
        // 42.23：onServerPacket 多收 ZomboidNetData.time（long）
        Patcher.MethodOps dispatch = packetDispatch.method("onServerPacket",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;J)V");
        dispatch.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE,
                "zombie/network/packets/INetworkPacket", "processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                taProbe, "processServer"));
        dispatch.expectedHits = 1;
        patches.add(packetDispatch);

        // ---- W76 建造類別白名單＋W77 建造距離（docs/patches.md 2cl）----
        // 頭部 beginParse(this) 綁定本次 parse，唯一 LuaCaller.protectedCall（javap offset 221，建造物件建構子；之後 getFirst()==null
        // 時 item=null）改道 MdcBuildActionGuard：類別不是 ISBuildingObject 子類或位置離 owner 太遠時不呼叫建構子、回 nil，
        // 原版 processServer 回 Reject。helper 放 zombie.core 才讀得到 Action.player（42.22 起是 ConnectionPlayer，伺服器只從送出的連線解析）。
        // kill switch -Dmdc.buildTypeCheck=0|off（W76）、-Dmdc.buildRangeCheck=0|off（W77）。
        String buildGuard = "zombie/core/MdcBuildActionGuard";
        Patcher.ClassPatch buildAction = new Patcher.ClassPatch("zombie/core/BuildAction");
        Patcher.MethodOps buildParse = buildAction.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        buildParse.headCall = new Patcher.HeadCall(buildGuard, "beginParse", "(Lzombie/core/BuildAction;)V");
        buildParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "se/krka/kahlua/integration/LuaCaller", "protectedCall",
                "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)"
                        + "Lse/krka/kahlua/integration/LuaReturn;",
                buildGuard, "protectedCall"));
        buildParse.expectedHits = 2;   // beginParse＋protectedCall
        patches.add(buildAction);

        // ---- W11 動物聲音排序活鎖捕手（2026-08-23 晚間事故；docs/patches.md 2y）----
        // BaseAnimalSoundManager 的比較器每次 compare 現場重算 listener 距離，且手寫 >/< 三態
        // ——NaN 一律回 0（違反遞移性）→ TimSort 拋 IllegalArgumentException。而 update() 的
        // characters.clear() 在 sort 之後（javap：sort offset 19、clear offset 116+）——
        // 一炸 clear 即跳過，stale 動物參照永存清單 → 每幀重炸（正式服 19:23 偶發 →
        // 21:47 每幀，1411 次），B 段中斷 → updateManagers 永久跳過 → 全服卡讀條＋時間停止。
        // 捕手：只攔 IAE（其他例外穿透）、不排序直接返回，讓 clear() 執行、活鎖鏈斷開；
        // 攔截時掃清單記 NaN 座標動物（nanAnimals=0 但炸 ＝ NaN 在 listener 側，黃金診斷）。
        // 觸發背景：圈養農場 50-80+ 動物高密度碰撞＋Cleaner 每分鐘批次 remove()×20（合法 API，
        // vanilla despawn 走同一路徑——修 Cleaner 只能降頻，缺陷本體在 vanilla）。
        // kill switch：-Dmdc.animalSortGuard=0。
        Patcher.ClassPatch animalSound = new Patcher.ClassPatch("zombie/characters/BaseAnimalSoundManager");
        Patcher.MethodOps animalSoundUpdate = animalSound.method("update", "()V");
        animalSoundUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/ArrayList", "sort", "(Ljava/util/Comparator;)V",
                "zombie/mdc/AnimalSortGuard", "sort"));
        animalSoundUpdate.expectedHits = 1;   // update()V 內唯一 sort callsite（offset 19）
        patches.add(animalSound);

        // ---- W13 動物同步範圍對齊（2026-08-24 封包鑑識）----
        // vanilla 幾何不一致：動物 relevancy 半徑是 (getRelevantRange()-2)*10 == (range/2)*10
        // （javap offset 233-242），而 client 載入矩形的共同半寬只有 (range/2)*8 ——半徑
        // 固定超過正常奇數 grid 的安全下界。改道把半徑夾到 (getChunkGridWidth()/2)*8。
        // 完整鑑識數據、clamp 範圍、載具排除、中心同步前提、殘留誤差理由及限定條件
        // 一律見 docs/patches.md 2aa —— 這裡不複誦，避免兩份數字漂移。
        // 用 redirect 而非 method-scope constChange 的理由：常數烘進 bytecode 就沒有
        // runtime kill switch；半徑要釘 chunkGridWidth 而非 relevantRange 公式；且載具
        // 排除與 clamp 邊界判定需要 helper 邏輯。三態 -Dmdc.animalRelevancy（1/2/0）。
        Patcher.ClassPatch animalSync = new Patcher.ClassPatch("zombie/popman/animal/AnimalSynchronizationManager");
        Patcher.MethodOps animalSyncSend = animalSync.method("sendUpdateToClient",
                "(Lzombie/core/raknet/UdpConnection;ZLjava/util/HashSet;)V");
        animalSyncSend.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/raknet/UdpConnection", "RelevantTo", "(FFF)Z",
                "zombie/mdc/AnimalRelevancyGate", "relevantTo"));
        // ---- W14 動物 requested 冷卻＋範圍閘（2026-08-24 W13 上線後量測的第二刀）----
        // W13 生效後殘留重送 96.2% 落在 vanilla 環帶、98.5% 來自載具 passthrough 連線
        // （量測與理由見 docs/patches.md 2ab）。第二刀不依賴幾何：同連線同動物在冷卻窗內
        // 只回一次完整快照，對載具族群同樣有效。兩個 redirect 都在 sendUpdateToClient：
        // ① getPacket invokevirtual x2（reliable/unreliable 分支，offset 12/31）——
        //    ThreadLocal 捕獲 connection 供範圍閘用；sendRequestToServer 是
        //    invokeinterface IConnection.getPacket，(opcode,owner) 不同、不會誤中。
        // ② HashMap.get invokevirtual x3（offset 83 requests.get(guid) ＝過濾目標；
        //    offset 370/419 timerUpdateAnimal.get(Short) ＝ helper 以 key instanceof Long
        //    在 runtime 完美分流、原樣直通）。
        // 兩把獨立 kill switch：-Dmdc.animalRequestCooldown / -Dmdc.animalRequestRange。
        animalSyncSend.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/raknet/UdpConnection", "getPacket",
                "(Lzombie/network/PacketTypes$PacketType;)Lzombie/network/packets/INetworkPacket;",
                "zombie/mdc/AnimalRequestGate", "getPacket"));
        animalSyncSend.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/HashMap", "get", "(Ljava/lang/Object;)Ljava/lang/Object;",
                "zombie/mdc/AnimalRequestGate", "filterRequests"));
        // 1 (W13 RelevantTo, offset 242) + 2 (W14 getPacket) + 3 (W14 HashMap.get)
        // W93（docs/patches.md 2db）不加手術：AnimalRequestGate.getPacket 先呼叫 AnimalRelevancyGate.beginConnection，
        // 每條連線的對齊半徑與載具判定提到動物迴圈外；-Dmdc.animalRelevancyHoist=2|observe（預設）／1|on／0|off。
        animalSyncSend.expectedHits = 6;
        // ---- W119 動物同步 sendToClients 寫入加鎖（2026-12-07；docs/patches.md 2dz）----
        // update() 在 synchronized (sendToClients) 內走訪並清空，兩個 setSendToClients 多載卻沒拿鎖，
        // 背景執行緒經 setHealth/sendExtraUpdateToClients 寫入時偶發 CME。兩個 setter 內的
        // HashSet.add／addAll（各在 offset 4）改道 AnimalSyncLock，對同一個 sendToClients 實例加鎖。
        Patcher.MethodOps animalSyncSetOne = animalSync.method("setSendToClients", "(Ljava/lang/Short;)V");
        animalSyncSetOne.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/HashSet", "add", "(Ljava/lang/Object;)Z",
                "zombie/mdc/AnimalSyncLock", "add"));
        animalSyncSetOne.expectedHits = 1;
        Patcher.MethodOps animalSyncSetAll = animalSync.method("setSendToClients", "(Ljava/util/HashSet;)V");
        animalSyncSetAll.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/HashSet", "addAll", "(Ljava/util/Collection;)Z",
                "zombie/mdc/AnimalSyncLock", "addAll"));
        animalSyncSetAll.expectedHits = 1;
        patches.add(animalSync);

        // ---- W15 主迴圈凍結看門狗（2026-08-24 兩波卡頓的觀測刀；docs/patches.md 2ac）----
        // 21:27–21:31 主迴圈單幀凍結累計 ~216s（f:7115→7118 三幀），RakNet 同幀踢 9 條
        // 在線連線＋12.5 分鐘 connection-null 封包風暴（75,143 行）＝黑邊。三個候選機制
        // （動物路徑重活／ZGC 瞬時 allocation stall／glibc 損毀 heap 上的 malloc 停滯）
        // 全部卡在同一個觀測缺口：凍結當下沒有主執行緒 stack。本刀把「下次凍結時抓
        // jstack」自動化：headCall 掛 ServerMap.preupdate()V 頭部——GameServer.main
        // 主迴圈每圈恰呼叫一次（javap：main 內 invokevirtual preupdate 全方法恰 1 處，
        // SmokeCheck 釘死；W6 事故 stack 亦實證其在主迴圈上）。helper 記 volatile
        // 時間戳；daemon 每秒輪詢，幀齡 ≥5s（可調）即對主執行緒 getStackTrace 快照
        // （帶 Thread.getState 與 heap used/max 分流三假說），每 10s 補拍、單次凍結
        // 上限 12 張，恢復時印總時長與期間 tick 推進數（0=完全凍結、>0=慢幀連發）。
        // 純觀測、零行為改變、平時零輸出（不成為新噪音源）。
        // kill switch：-Dmdc.mainLoopWatchdog=0；門檻 -Dmdc.mainLoopWatchdogThresholdMs。
        Patcher.ClassPatch serverMap = new Patcher.ClassPatch("zombie/network/ServerMap");
        Patcher.MethodOps preupdate = serverMap.method("preupdate", "()V");
        preupdate.headCall = new Patcher.HeadCall("zombie/mdc/MainLoopWatchdog", "tick",
                "(Lzombie/network/ServerMap;)V");
        preupdate.expectedHits = 1;

        // W125（docs/patches.md 2eh）：週期收件與送件；首啟仍直接呼叫原版 init。
        String listing = "zombie/mdc/ListingQuery";
        for (String name : new String[]{"QueueQuit", "QueuedQuit", "init"}) {
            boolean init = name.equals("init");
            var lifecycle = serverMap.method(name, init ? "(Lzombie/iso/IsoMetaGrid;)V" : "()V");
            lifecycle.headCall = new Patcher.HeadCall(listing, init ? "restart" : "close", "()V", new int[0]);
            lifecycle.expectedHits = 1;
        }
        patches.add(serverMap);

        var flag = new Patcher.ClassPatch("zombie/config/BooleanConfigOption");
        var setFlag = flag.method("setValue", "(Z)V");
        setFlag.headCall = new Patcher.HeadCall(listing, "option", "(Lzombie/config/BooleanConfigOption;I)V", new int[]{0, 1});
        setFlag.expectedHits = 1;
        patches.add(flag);

        String publicUtil = "zombie/util/PublicServerUtil";
        var publicList = new Patcher.ClassPatch(publicUtil);
        var periodic = publicList.method("update", "()V");
        periodic.fieldGetSwap = new Patcher.FieldGetSwap(Opcodes.GETSTATIC, publicUtil, "updateTick", "J", listing, "gate");
        periodic.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, publicUtil, "init", "()V", listing, "begin"));
        periodic.expectedHits = 2;
        var listingUrl = publicList.method("callUrl", "(Ljava/lang/String;)V");
        listingUrl.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/util/Lambda", "invoker",
                "(Ljava/lang/Object;Lzombie/util/lambda/Invokers$Params1$ICallback;)Ljava/lang/Runnable;", listing, "invoker"));
        listingUrl.expectedHits = 1;
        var listingRead = publicList.method("readResponse", "(Ljava/net/HttpURLConnection;)Ljava/lang/String;");
        listingRead.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "java/net/HttpURLConnection",
                "getResponseCode", "()I", listing, "responseCode"));
        listingRead.expectedHits = 1;
        var listingResult = publicList.method("lambda$callUrl$0", "(Ljava/lang/String;)V");
        listingResult.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                "(Ljava/lang/Object;)Z", listing, "success"));
        listingResult.expectedHits = 1;
        patches.add(publicList);

        // 退役（2026-09-02）：W16 動物卸載接手守衛 observe。8 天正式服全零遺失
        // （s2Missed／queueFailures／sourceGap／cellNull／chunkNull／duplicateRemoved 全 0，
        // clearShortfall 的 handedOff=scanSeen 故非遺失）⇒ vanilla 卸載接手鏈無辜、觀測
        // 結論已達；heartbeat 每 256 unload 一行佔正式服 log 7.3%（5274/71806 行）。
        // 詳見 docs/patches.md 2ad；復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

        // ---- W17 hutch 載入回傳檢查（docs/patches.md 2ae）：2026-11-10 42.22.2 退役 ----
        // 42.22.2 原版 IsoHutch.load 改成 `!addAnimalInside(animal,false) && !addAnimalInsideFirstFreePosition(animal)` 才 warn，
        // addAnimalInside 本身也改成先列出空位再隨機挑（isHutchPositionOccupied／pickRandomUnoccupiedHutchPosition），
        // 「有空槽卻回 false、動物隨 GC 消失」已由原版修掉。復活：git checkout 3f79700 -- patcher/game/zombie/mdc/HutchLoadGuard.java
        // patcher/tests/hutch-load-guard，再回填本段、SmokeCheck W17 段、build.ps1 [9n] 與 $helperEntries。
        Patcher.ClassPatch hutch = new Patcher.ClassPatch("zombie/iso/objects/IsoHutch");

        // W26：只過濾 update 內髒污變化與週期/size 變化的兩個自發 sync。
        // 操作、remote relay、初次 load/save 保持原版；不改 IsoObject 的通用廣播。
        String hutchSyncGate = "zombie/mdc/HutchSyncGate";
        Patcher.MethodOps hutchUpdate = hutch.method("update", "()V");
        hutchUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/objects/IsoHutch", "sync", "()V", hutchSyncGate, "syncUpdate"));
        hutchUpdate.expectedHits = 2;
        patches.add(hutch);

        // Server 送出 teleport 後，client 新位置可能早於 server 位置回報；先豁免該角色。
        // 掛在 wire 身分寫入漏斗，既不改玩家身分欄位/XYZ，也不猜測轉場完成時間。
        // 豁免名單在 RecipientWindow，W26 雞舍與 W36 GameEntity 廣播共用。42.22 起身分欄位是 OnlinePlayer
        // （42.21 是 PlayerID）；write 內唯一 OnlinePlayer.write（javap offset 5，先於三個 putFloat）。
        Patcher.ClassPatch hutchTeleport = new Patcher.ClassPatch("zombie/network/packets/TeleportPacket");
        Patcher.MethodOps hutchTeleportWrite = hutchTeleport.method("write",
                "(Lzombie/core/network/ByteBufferWriter;)V");
        hutchTeleportWrite.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/fields/character/OnlinePlayer", "write",
                "(Lzombie/core/network/ByteBufferWriter;)V", "zombie/mdc/RecipientWindow", "writeTeleportPlayer"));
        hutchTeleportWrite.expectedHits = 1;
        patches.add(hutchTeleport);

        // ---- W19 車輛永久移除授權守衛 observe（2026-08-28 立案；docs/patches.md 2ag）----
        // vanilla Commands.remove（VehicleCommands.lua:359-366）無權限檢查直呼
        // permanentlyRemove；Java 側 receiveClientCommand 的 vehicle/remove 閘經
        // NetworkPlayerAI.isDismantleAllowed() 恆 true＝實質全放行；另一條玩家路徑
        // ISRemoveBurntVehicle.lua:135（server 端 timed action complete 直呼，不經
        // Commands.remove）＝2026-08-23 Player-F 案三輛未認領完好車 vehicles.db 整列 DELETE
        // 的實路。移除拆車 MOD 只關選單不關能力，咽喉唯一交匯點＝permanentlyRemove 本身。
        // 本版純 observe（headCall 頭部記錄 vid/script/pos/MVCK 認領/caller frame/Lua 驅動/
        // 近距玩家）：enforce 需要 (requester, vehicle) 對而咽喉點只有 vehicle，身分橋
        // 未定案前 enforce 必然誤殺（admin onCheatRemove 與惡意刪車走同一條 command；
        // 純車況規則會擋 setSmashed 換殼與 admin /remove vehicles 批次）——三方審查
        // （codex/grok lane 2026-08-28）一致。jar-wide callsite census=4 由 SmokeCheck 釘死。
        // kill switch：-Dmdc.vehicleRemoveGuard（2 observe 預設／1 本版 observe-alias／0 off）。
        Patcher.MethodOps permRemove = baseVeh.method("permanentlyRemove", "()V");
        permRemove.headCall = new Patcher.HeadCall("zombie/mdc/VehicleRemoveGuard", "onRemove",
                "(Lzombie/vehicles/BaseVehicle;)V");
        permRemove.expectedHits = 1;

        // ---- W20 衣物同步觀測（2026-08-28 立案；docs/patches.md 2ah）＋W115 衣物狀態同步驗證（docs/patches.md 2dw）----
        // 8/28 當輪 log 叢集：SyncVisuals mismatch ×129。(c) SyncVisuals 是純 positional 協定
        // （wire 無 item identity），跳項/clamp 會索引錯位套錯衣服，vanilla 整包拒絕反而安全——
        // 只觀測：redirect parse 的 ConnectionPlayer.getPlayer（捕獲 parse 對象）＋mismatch error
        // callsite（資訊超集行：player＋signed diff）。kill switch -Dmdc.visualsMismatchProbe（0/2 預設）。
        // 42.22.2：PlayerID playerId 欄位改成 ConnectionPlayer player，parse 只在 isConsistent
        // 後取一次 getPlayer 存進 slot 3，後段 getPrimaryHandItem／getInventory 改讀 aload_3
        // （原 3 處 getPlayer → 1 處）；error callsite 與整包 return 語境不變。
        // W115（2dw）：同一 ClassPatch 上，parse 另改道 IsoPlayer.getItemVisuals → MdcClothingStateGuard.visualsList
        // （on 時把 Clothing 的格子換成空白 ItemVisual，parse 階段不寫伺服器的 Clothing；非 Clothing 照原版），processServer 頭部掛 visualsApply（slots 0、2，
        // 逐件合併：補丁與耐久留伺服器值，洞只收無補丁部位新增，血髒只收增加）。-Dmdc.clothingStateGuard=on|observe|off，預設 on。
        // (a) ContainerIdProbe 已於 2026-09-27 退役：9/23–9/26 共 40 個 session 每 session 僅 0–3 次 square-null，屬低頻原版現象。
        // (b) ItemDescription ctor tint 修復（getTint→tintOf）＋W20-2 ctor 頭部 onItemDescription＋
        // SyncClothingPacket.set 頭部 onClothingSet 已於 2026-11-10 42.22.2 對版退役：原版 ctor 改成
        // getVisual() 存 slot 2、null 時 baseTexture/textureChoice 給 -1，之後 tint 為 null 補
        // ImmutableColor.white（與 enforce 相同）；-Dmdc.clothingTintGuard 失效。
        // 復活：git checkout 3f79700 -- patcher/src/PatchConfig.java patcher/src/SmokeCheck.java build.ps1
        //   patcher/game/zombie/mdc/ClothingSyncGuard.java patcher/tests/clothing-sync-guard（三檔只取 W20 段）

        String clothingStateGuard = "zombie/network/packets/MdcClothingStateGuard";
        Patcher.ClassPatch syncVisuals = new Patcher.ClassPatch(
                "zombie/network/packets/SyncVisualsPacket");
        Patcher.MethodOps svpParse = syncVisuals.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        svpParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/fields/character/ConnectionPlayer", "getPlayer",
                "()Lzombie/characters/IsoPlayer;",
                "zombie/mdc/ClothingSyncGuard", "parsePlayer"));
        svpParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/debug/DebugType", "error", "(Ljava/lang/Object;)V",
                "zombie/mdc/ClothingSyncGuard", "onVisualsMismatch"));
        svpParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/IsoPlayer", "getItemVisuals",
                "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V",
                clothingStateGuard, "visualsList"));
        svpParse.expectedHits = 3;   // getPlayer 1 + error 1 + getItemVisuals 1
        Patcher.MethodOps svpServer = syncVisuals.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        svpServer.headCall = new Patcher.HeadCall(clothingStateGuard, "visualsApply",
                "(Lzombie/network/packets/SyncVisualsPacket;Lzombie/core/raknet/UdpConnection;)V", new int[]{0, 2});
        svpServer.expectedHits = 1;
        patches.add(syncVisuals);

        // ---- W23 每 Steam 身分帳號上限的登入期執法（2026-09-06；docs/patches.md 2ak）----
        // vanilla MaxAccountsPerUser 只在 authClient 的「查無此帳號名」分支數（offset 685），
        // 既有帳號分支 offset 643 直接 areturn；計數 key 是子帳號 steamId（家庭共享漏洞）；
        // whitelist.steamid 又每次登入被 setUserSteamID 改寫。三者疊加＝正式服 636 身分／1284 帳號。
        // 改道兩個登入封包的 authClient 呼叫：vanilla 授權後，依 lastConnection 名次只放行前 max 個
        // 帳號名，其餘回 MaxAccountsReached；不刪資料。helper 放 zombie.network：
        // ServerWorldDatabase.conn 是 package-private。kill switch：-Dmdc.accountGate=0；
        // 身分 key 預設 steamId（vanilla 語意，家庭共享子帳號各算各的）；-Dmdc.accountGate.key=owner 整個家庭合計。
        // W97（docs/patches.md 2df）不加手術：同一個 MdcAccountGate.authClient 先呼叫 MdcSteamIpBan.check，Steam 模式的直連也查 bannedip
        // （原版只在非 Steam 模式查）。-Dmdc.steamIpBan=0|off 照原版。
        String accountGate = "zombie/network/MdcAccountGate";
        String authClientDesc = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JI)"
                + "Lzombie/network/ServerWorldDatabase$LogonResult;";
        for (String loginPkt : new String[]{"LoginPacket", "GoogleAuthKeyPacket"}) {
            Patcher.ClassPatch p = new Patcher.ClassPatch("zombie/network/packets/connection/" + loginPkt);
            Patcher.MethodOps ps = p.method("processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
            ps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                    "zombie/network/ServerWorldDatabase", "authClient", authClientDesc,
                    accountGate, "authClient"));
            ps.expectedHits = 1;   // LoginPacket offset 792／GoogleAuthKeyPacket offset 141：各恰一個 5 參數 authClient
            if (loginPkt.equals("GoogleAuthKeyPacket")) {
                // W132：offset 94，要拒絕的名字不放上連線
                ps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "setUserName",
                        "(Ljava/lang/String;)V", accountGate, "setUserName"));
                ps.expectedHits = 2;
            }
            patches.add(p);
        }
        // W132 強化伺服器端驗證（docs/patches.md 2eo）：上面兩個先問 zombie.mdc.NameGuard，W52 的 readName 判完再問，都不加手術；
        // 兩步驗證的第二步另有自己的查詢，在這裡改道到同一個 helper。-Dmdc.nameGuard=enforce|observe|off。
        Patcher.ClassPatch googleAuth = new Patcher.ClassPatch("zombie/network/packets/connection/GoogleAuthPacket");
        Patcher.MethodOps googleAuthServer = googleAuth.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        googleAuthServer.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/network/ServerWorldDatabase", "googleAuthClient",
                "(Ljava/lang/String;Ljava/lang/String;)Lzombie/network/ServerWorldDatabase$LogonResult;", accountGate, "googleAuthClient"));
        googleAuthServer.expectedHits = 1;
        patches.add(googleAuth);

        // 退役（2026-09-28，42.21.0 官方已修）：W24 checkEntityIDChange 的 `%ld`——官方改為 `%d`，第二條補
        // `expected null for %s`；復活：git checkout 8d2bee8 -- patcher/src/PatchConfig.java（詳 docs/patches.md 2al）

        // ---- W25 序列化物件池執行緒隔離（2026-09-06；docs/patches.md 2am）----
        // SaveAll 量測：4 條 worker 各 ~100% CPU、jcmd 樣本 80% 在 ConcurrentLinkedDeque.pollFirst/
        // linkLast——BitHeader 四個 static CLD 池＋ByteBlock 一個，每個欄位標頭 poll+offer 一次，
        // 4 執行緒打同一組 head/tail（microbench：1T 20ns → 4T 500ns → 8T 1.2–2.2µs）。
        // 全部 1:1 同形 redirect 到執行緒私有 ArrayDeque；helper 以池實例 identity 分槽，不認欄位名。
        // javap(80e405a4)：getHeader 10/51/92/133 四個 CLD.poll；四個 release() offset 8 各一個 offer；
        // ByteBlock.Start 3 poll；End 16 contains（assert 分支）＋88 offer。kill switch -Dmdc.ioPoolIsolation=0。
        String ioPool = "zombie/mdc/IoPoolIsolation";
        String cld = "java/util/concurrent/ConcurrentLinkedDeque";
        Patcher.Site cldPoll = new Patcher.Site(Opcodes.INVOKEVIRTUAL, cld, "poll", "()Ljava/lang/Object;", ioPool, "poll");
        Patcher.Site cldOffer = new Patcher.Site(Opcodes.INVOKEVIRTUAL, cld, "offer", "(Ljava/lang/Object;)Z", ioPool, "offer");
        Patcher.Site cldContains = new Patcher.Site(Opcodes.INVOKEVIRTUAL, cld, "contains", "(Ljava/lang/Object;)Z", ioPool, "contains");
        Patcher.ClassPatch bitHeader = new Patcher.ClassPatch("zombie/util/io/BitHeader");
        Patcher.MethodOps getHeader = bitHeader.method("getHeader",
                "(Lzombie/util/io/BitHeader$HeaderSize;Ljava/nio/ByteBuffer;Z)Lzombie/util/io/BitHeader$BitHeaderBase;");
        getHeader.redirects.add(cldPoll);
        getHeader.expectedHits = 4;
        patches.add(bitHeader);
        for (String kind : new String[]{"Byte", "Short", "Int", "Long"}) {
            Patcher.ClassPatch hdr = new Patcher.ClassPatch("zombie/util/io/BitHeader$BitHeader" + kind);
            Patcher.MethodOps release = hdr.method("release", "()V");
            release.redirects.add(cldOffer);
            release.expectedHits = 1;
            patches.add(hdr);
        }
        Patcher.ClassPatch byteBlock = new Patcher.ClassPatch("zombie/core/utils/ByteBlock");
        Patcher.MethodOps bbStart = byteBlock.method("Start",
                "(Ljava/nio/ByteBuffer;Lzombie/core/utils/ByteBlock$Mode;)Lzombie/core/utils/ByteBlock;");
        bbStart.redirects.add(cldPoll);
        bbStart.expectedHits = 1;
        Patcher.MethodOps bbEnd = byteBlock.method("End", "(Ljava/nio/ByteBuffer;Lzombie/core/utils/ByteBlock;)V");
        bbEnd.redirects.add(cldContains);
        bbEnd.redirects.add(cldOffer);
        bbEnd.expectedHits = 2;
        patches.add(byteBlock);

        // 退役（2026-09-28，42.21.0 官方已修）：W27 RequestDataManager.ACKWasReceived 迴圈邊界——官方改為
        // `i < size`（offset 15 if_icmpge，與我方修正逐指令相同）；復活：git checkout 8d2bee8 --
        // patcher/src/PatchConfig.java patcher/tests/request-data-ack（詳 docs/patches.md 2ao）

        // 退役（2026-09-28，42.21.0 官方已修）：W28 PopMan 缺格 fallback 補 saveLock
        // （addZombieStanding／addZombieMoving 的 n_addZombie 改道）。42.21 native 重構後
        // ManagerWorker::saveCell 不再動 ManagerMain::m_zombiePool（舊版 saveRealZombieHack
        // 回池路徑與 n_saveRealZombies 已刪），Main 池只剩主執行緒改動，補鎖已無可保護對象。
        // 詳見 docs/patches.md 2ap；復活：git checkout 8d2bee8 -- <檔案>。

        // W29：動物同步接收驗證；在既有 GameServer ClassPatch 上整包攔截，不改共用 wire 類別。
        // 42.23：PacketType.onServerPacket 多收 ZomboidNetData.time（long）
        Patcher.MethodOps animalIngress = gameServer.method("mainLoopDealWithNetData",
                "(Lzombie/network/ZomboidNetData;)V");
        animalIngress.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/PacketTypes$PacketType", "onServerPacket",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;J)V",
                "zombie/mdc/AnimalUpdateGuard", "onServerPacket"));
        animalIngress.expectedHits = 1;

        // W58：SyncIsoObject 洪流觀測（docs/patches.md 2bv）。原版 PacketsCache 超限警告不記連線，
        // 抓不到是誰；receiveSyncIsoObject 內唯一的 IsoObject.syncIsoObject（javap offset 115）改道
        // SyncIsoObjectProbe：每連線 1 秒視窗計數，超過門檻記玩家與物件，之後照原版呼叫。只觀測不改行為；
        // kill switch -Dmdc.syncIsoObjectProbe=0|off。W110（2dr）門同步回送閘掛在同一個 helper 裡
        // （-Dmdc.doorSyncGuard=off|observe|enforce，預設 observe），不加手術。
        Patcher.MethodOps syncIsoIngress = gameServer.method("receiveSyncIsoObject",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V");
        syncIsoIngress.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoObject", "syncIsoObject",
                "(ZBLzombie/core/raknet/UdpConnection;Lzombie/core/network/ByteBufferReader;)V",
                "zombie/mdc/SyncIsoObjectProbe", "syncIsoObject"));
        syncIsoIngress.expectedHits = 1;

        // W128：指令紀錄檔的格式守門（docs/patches.md 2el）。receiveClientCommand 唯一的字串串接（javap offset 156，
        // recipe `idStr "username" module.command @ x,y,z`）與緊接的 ZLogger.write(String)（offset 161）改道 CommandLogGuard：
        // 逐欄把控制字元換成看得見的字、過長留頭尾，每個 idStr 有寫檔額度。只動寫進檔案的字，後面的 OnClientCommand 派送
        // 用的是原本的區域變數。kill switch -Dmdc.commandLogGuard=on|nolimit|off，預設 on。
        String commandLog = "zombie/mdc/CommandLogGuard";
        Patcher.MethodOps commandIngress = gameServer.method("receiveClientCommand",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V");
        commandIngress.redirects.add(new Patcher.Site(Opcodes.INVOKEDYNAMIC,
                "java/lang/invoke/StringConcatFactory", "makeConcatWithConstants",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;III)Ljava/lang/String;",
                commandLog, "line"));
        commandIngress.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/logger/ZLogger", "write", "(Ljava/lang/String;)V", commandLog, "write"));
        commandIngress.expectedHits = 2;

        // W134：骰子與抽牌指令的回覆範圍（docs/patches.md 2eq）。handleClientCommand 裡產生結果的 getRandomCard()（javap offset 127）與
        // Rand.Next(int)（offset 203）改道 DiceCardReply 記下有結果；receiveReceiveCommand 的兩個 startsWith（offset 53、67）
        // 改道同名 helper，沒有結果就只回給打指令的人。解析、牌面與文字都是原版的。kill switch -Dmdc.diceCardReply=on|off，預設 on。
        // W139：同一個 roll 把點數從 0～N-1 改成 1～N（docs/patches.md 2ev），沒有另外的命中點。kill switch -Dmdc.diceRange=on|off，預設 on。
        String diceCard = "zombie/mdc/DiceCardReply";
        Patcher.MethodOps clientCommand = gameServer.method("handleClientCommand",
                "(Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;");
        clientCommand.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/network/ServerOptions", "getRandomCard", "()Ljava/lang/String;", diceCard, "card"));
        clientCommand.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/core/random/Rand", "Next", "(I)I", diceCard, "roll"));
        clientCommand.expectedHits = 2;
        Patcher.MethodOps commandReply = gameServer.method("receiveReceiveCommand",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V");
        commandReply.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", diceCard, "startsWith"));
        commandReply.expectedHits = 2;

        // W130：紀錄檔寫滿時留舊檔（docs/patches.md 2em）。checkSizeUnsafe 看到檔案超過 10000 KB 才呼叫的 recreateLogFileUnsafe()
        //（javap offset 21，清空重開）改道 LogRotate.roll：先複製成 <檔名>.txt.N，換上接在後面寫的新串流，再把原檔截短。
        // 沒寫滿時走的指令和原版一樣。kill switch -Dmdc.logRotate=on|off，預設 on；off 呼叫原版那個方法。
        Patcher.ClassPatch zLogger = new Patcher.ClassPatch("zombie/core/logger/ZLogger");
        Patcher.MethodOps logSize = zLogger.method("checkSizeUnsafe", "()V");
        logSize.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/logger/ZLogger", "recreateLogFileUnsafe", "()V", "zombie/mdc/LogRotate", "roll"));
        logSize.expectedHits = 1;
        // W131：聊天、使用者、管理員等引擎紀錄檔一筆固定一行、過長截短（docs/patches.md 2en）。三個字串多載最後都到 write(String,String,boolean)，
        // 裡面唯一的 writeUnsafe（javap offset 4，在原版的 try 裡）改道 LogLineGuard.write：只處理引擎自己寫的七個檔，其他檔原樣。
        // 分割畫面名字那四行走主紀錄，改道在 W52 的 coopParse。kill switch -Dmdc.logLineGuard=on|off，預設 on。
        Patcher.MethodOps logWrite = zLogger.method("write", "(Ljava/lang/String;Ljava/lang/String;Z)V");
        logWrite.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/logger/ZLogger", "writeUnsafe", "(Ljava/lang/String;Ljava/lang/String;Z)V", "zombie/mdc/LogLineGuard", "write"));
        logWrite.expectedHits = 1;
        patches.add(zLogger);

        // W59：世界地圖隊友點錯位（docs/patches.md 2bw）。客戶端只在計數不同時索取完整資料，原版兩邊建條目後都是 1，
        // 索取或回覆掉一包就永遠相等、hasFullData 永遠 false、隊友不畫。送出計數的兩個 getChangeCount
        // （sendWorldMapPlayerPosition offset 139、receiveWorldMapPlayerPosition offset 174，後面都是 putShort）
        // 改道 WorldMapChangeCount：送出 BASE（每次開機隨機、至少 1024 的偶數）+ 2 × 原計數，伺服器條目不動。
        // kill switch -Dmdc.worldMapChangeCount=0|off。
        Patcher.Site wmChangeCount = new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/worldMap/WorldMapRemotePlayer", "getChangeCount", "()S",
                "zombie/mdc/WorldMapChangeCount", "getChangeCount");
        Patcher.MethodOps wmPosition = gameServer.method("sendWorldMapPlayerPosition",
                "(Lzombie/core/raknet/UdpConnection;)V");
        wmPosition.redirects.add(wmChangeCount);
        wmPosition.expectedHits = 1;
        Patcher.MethodOps wmFullData = gameServer.method("receiveWorldMapPlayerPosition",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V");
        wmFullData.redirects.add(wmChangeCount);
        wmFullData.expectedHits = 1;

        // W86：世界地圖玩家位置的派系／安全屋查詢索引（docs/patches.md 2cu）。main 唯一的 sendWorldMapPlayerPosition()（javap offset
        // 4755，前面是 sendWorldMapPlayerPositionLimiter.Check→ifeq，後面 goto，例外表 4755 4758 4761 Exception）改道 round()；
        // isInSameFaction 的兩個 Faction.getPlayerFaction（offset 1／6，各接 astore_2／astore_3）與 isAnyPlayerInSameSafehouse 唯一的
        // SafeHouse.isInSameSafehouse（offset 29，前面兩個 getUsername）同形改道同名 helper。
        // -Dmdc.worldMapVisibilityIndex=2|observe（預設）／1|on／0|off。
        String wmIndex = "zombie/mdc/WorldMapVisibilityIndex";
        Patcher.MethodOps wmRound = gameServer.method("main", "([Ljava/lang/String;)V");
        wmRound.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/network/GameServer",
                "sendWorldMapPlayerPosition", "()V", wmIndex, "round"));
        wmRound.expectedHits = 1;
        Patcher.MethodOps wmFaction = gameServer.method("isInSameFaction",
                "(Lzombie/characters/IsoPlayer;Lzombie/characters/IsoPlayer;)Z");
        wmFaction.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/characters/Faction", "getPlayerFaction",
                "(Lzombie/characters/IsoPlayer;)Lzombie/characters/Faction;", wmIndex, "getPlayerFaction"));
        wmFaction.expectedHits = 2;
        Patcher.MethodOps wmSafehouse = gameServer.method("isAnyPlayerInSameSafehouse",
                "(Lzombie/core/raknet/UdpConnection;Lzombie/characters/IsoPlayer;)Z");
        wmSafehouse.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/iso/areas/SafeHouse", "isInSameSafehouse",
                "(Ljava/lang/String;Ljava/lang/String;)Z", wmIndex, "isInSameSafehouse"));
        wmSafehouse.expectedHits = 1;

        // W79：UpdateItemSprite 伺服器端驗證（docs/patches.md 2cn）。頭部 begin(bb, connection)（slot 0、1）綁定讀取器與連線，
        // 方法內唯一 IsoCell.getGridSquare(III)（javap offset 47，6 個欄位讀完、附加圖數量之前，之後 ifnull 跳 return）改道
        // SpriteUpdateGuard：連線上沒有玩家在範圍內，或主圖不是不變／原版圍籬轉換時回 null，原版什麼都不做；放行時在讀取器裡
        // 剔除伺服器沒有的附加圖。kill switch -Dmdc.spriteUpdateRange=0|off（整刀）、-Dmdc.spriteUpdateCheck=on|observe|off（內容）。
        String spriteGuard = "zombie/mdc/SpriteUpdateGuard";
        Patcher.MethodOps spriteIngress = gameServer.method("receiveUpdateItemSprite",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V");
        spriteIngress.headCall = new Patcher.HeadCall(spriteGuard, "begin",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;)V", new int[]{0, 1});
        spriteIngress.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoCell", "getGridSquare", "(III)Lzombie/iso/IsoGridSquare;",
                spriteGuard, "getGridSquare"));
        spriteIngress.expectedHits = 2;   // begin＋getGridSquare

        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W82 燈具設定同步驗證（docs/patches.md 2cq）。
        // 42.23 把 SyncCustomLightSettingsPacket.parse 改為只讀進封包欄位、不寫入 IsoLightSwitch；processServer 改為
        // 只允許 bulbItem == null && !ls.lightRoom && ls.hasLightBulb()，驗連線玩家到燈的 2D 距離 ≤ relevantRange*8*1.2
        // （超距觸發 AntiCheat.HitLongDistance），且只呼叫 ls.setBulbItemRaw(null) 後轉發。其餘欄位完全不從客戶端採用。
        // 復活：git checkout b217c7f -- patcher/game/zombie/network/packets/MdcLightSettingsGuard.java patcher/tests/light-settings-guard

        // W102：物品資料同步驗證（docs/patches.md 2dj）。SyncItemFieldsPacket.processServer 頭部（slots 0、2）由 W112 的
        // MdcItemStatsGuard.fieldsBegin 進入，它第一行呼叫 MdcItemModDataGuard.begin：封包帶 modData 時，把封包那份表裡的保留鍵換成
        // 伺服器那件物品的現值（沒有就拿掉），原版 processModData 與轉發照跑。kill switch -Dmdc.itemModDataGuard=0|off；保留鍵 -Dmdc.itemModDataKeys。
        // W112：物品數值同步驗證（docs/patches.md 2dt），同一個 ClassPatch。fieldsBegin 夾 condition／headCondition（不高於伺服器）、
        // haveBeenRepaired（一律伺服器值），別人的容器一律伺服器值；parse 頭部 parseBegin 記下這一包，parse 裡唯一一處 FluidContainer.load
        // 改道 fluidLoad（先載進暫存容器，伺服器那份只在自己身上且總量變少時調量）。-Dmdc.itemStatsGuard=on|observe|off，預設 on。
        // W114：書本已讀頁數同步驗證（docs/patches.md 2dv），同一個 ClassPatch。fieldsBegin 第二行呼叫 MdcReadPagesGuard.begin（物品頁數
        // 只收不高於伺服器的值，別人的容器一律伺服器值）；setAlreadyReadPagesForCharacter 裡唯一的 IsoGameCharacter.setAlreadyReadPages
        // 改道 charPages（角色紀錄只收送出者自己且不高於伺服器紀錄的值）。-Dmdc.readPagesGuard=on|observe|off，預設 on。
        // W115：衣物狀態同步驗證（docs/patches.md 2dw），同一個 ClassPatch。fieldsBegin 第三行呼叫 MdcClothingStateGuard.fields（補丁與補丁外觀
        // 留伺服器值、洞與血髒照規則合併）；processClothing 裡唯一的 Clothing.removeAllPatches 與 Clothing.addPatchForSync 改道同名 helper；
        // processServer 裡唯一的 sendToRelativeClients 改道 forward（on 時衣物處理出過例外的那一包不轉發）。
        // W127：物品同步的距離檢查（docs/patches.md 2ek），同一個 ClassPatch。parse 裡唯一的 ItemContainer.getItemWithID 改道
        // MdcItemRangeGuard.fieldsItem（量送出者到物品的距離；on 時太遠就回 null 並把封包的容器改成沒有，原版一致性檢查就不派送）；
        // ItemStats 由 W112 的 statsBegin 第一行呼叫 statsRefused。-Dmdc.itemFieldRange=observe|on|off，預設 observe。
        String itemStatsGuard = "zombie/network/packets/MdcItemStatsGuard";
        Patcher.ClassPatch itemFields = new Patcher.ClassPatch("zombie/network/packets/SyncItemFieldsPacket");
        Patcher.MethodOps itemFieldsServer = itemFields.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        itemFieldsServer.headCall = new Patcher.HeadCall(itemStatsGuard, "fieldsBegin",
                "(Lzombie/network/packets/SyncItemFieldsPacket;Lzombie/core/raknet/UdpConnection;)V", new int[]{0, 2});
        itemFieldsServer.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/network/packets/SyncItemFieldsPacket",
                "sendToRelativeClients", "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V",
                clothingStateGuard, "forward"));
        itemFieldsServer.expectedHits = 2;   // fieldsBegin＋W115 forward
        Patcher.MethodOps itemFieldsParse = itemFields.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        itemFieldsParse.headCall = new Patcher.HeadCall(itemStatsGuard, "parseBegin",
                "(Lzombie/network/packets/SyncItemFieldsPacket;Lzombie/network/IConnection;)V", new int[]{0, 2});
        itemFieldsParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/components/fluids/FluidContainer",
                "load", "(Ljava/nio/ByteBuffer;I)V", itemStatsGuard, "fluidLoad"));
        itemFieldsParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer",
                "getItemWithID", "(I)Lzombie/inventory/InventoryItem;", "zombie/network/packets/MdcItemRangeGuard", "fieldsItem"));
        itemFieldsParse.expectedHits = 3;   // parseBegin＋W127 fieldsItem＋fluidLoad
        Patcher.MethodOps itemFieldsChar = itemFields.method("setAlreadyReadPagesForCharacter", "(Lzombie/inventory/InventoryItem;)V");
        itemFieldsChar.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoGameCharacter",
                "setAlreadyReadPages", "(Ljava/lang/String;I)V", "zombie/network/packets/MdcReadPagesGuard", "charPages"));
        itemFieldsChar.expectedHits = 1;
        Patcher.MethodOps itemFieldsClothing = itemFields.method("processClothing", "(Lzombie/inventory/InventoryItem;)V");
        itemFieldsClothing.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/inventory/types/Clothing",
                "removeAllPatches", "()V", clothingStateGuard, "removeAllPatches"));
        itemFieldsClothing.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/inventory/types/Clothing",
                "addPatchForSync", "(IIIZ)V", clothingStateGuard, "addPatchForSync"));
        itemFieldsClothing.expectedHits = 2;   // removeAllPatches＋addPatchForSync
        patches.add(itemFields);

        // W112：ItemStatsPacket.processServer 頭部 statsBegin(packet, connection)（slots 0、2）：applyItemStats 之前改寫封包欄位——
        // 耐久與電量（自己身上只收較低的）、液體（容量與成分留伺服器的，自己身上量只收較少的）、食物欄位（isFood=false 整段不套用、
        // 轉發也不帶；名稱只收帶自訂旗標的）、溫度與潮濕（伺服器值）；EditItem 連線只套食物這一段。轉發用同一份封包。W127 的距離檢查在 statsBegin 第一行。
        Patcher.ClassPatch itemStats = new Patcher.ClassPatch("zombie/network/packets/ItemStatsPacket");
        Patcher.MethodOps itemStatsServer = itemStats.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        itemStatsServer.headCall = new Patcher.HeadCall(itemStatsGuard, "statsBegin",
                "(Lzombie/network/packets/ItemStatsPacket;Lzombie/core/raknet/UdpConnection;)V", new int[]{0, 2});
        itemStatsServer.expectedHits = 1;
        // 伺服器送出的方向：setData 讀的是算過新鮮度、烹煮的值，客戶端存成底值又算一次。四個 getter 同形改道，on 送底值。
        Patcher.MethodOps itemStatsSend = itemStats.method("setData", "([Ljava/lang/Object;)V");
        for (String getter : new String[]{"getThirstChange", "getStressChange", "getUnhappyChange", "getBoredomChange"}) {
            itemStatsSend.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/inventory/types/Food", getter, "()F",
                    itemStatsGuard, getter));
        }
        itemStatsSend.expectedHits = 4;
        patches.add(itemStats);

        // W112：SyncItemActivatedPacket.processServer 頭部 activatedBegin(packet, connection)（slots 0、2）：uses 只收較低的。
        Patcher.ClassPatch itemActivated = new Patcher.ClassPatch("zombie/network/packets/SyncItemActivatedPacket");
        Patcher.MethodOps itemActivatedServer = itemActivated.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        itemActivatedServer.headCall = new Patcher.HeadCall(itemStatsGuard, "activatedBegin",
                "(Lzombie/network/packets/SyncItemActivatedPacket;Lzombie/core/raknet/UdpConnection;)V", new int[]{0, 2});
        itemActivatedServer.expectedHits = 1;
        patches.add(itemActivated);

        // W113：物件資料同步驗證（docs/patches.md 2du）。三個封包的 parse 頭部 begin(packet, connection)（slots 0、2）記下送出者，
        // 方法內寫進伺服器那張 modData 表的 KahluaTable.load／wipe 改道 MdcObjectModDataGuard：照原版套用後把保留鍵改回伺服器原本的值。
        // ReceiveModDataPacket 兩處 load（javap offset 131 客戶端分支、192 伺服器分支）都改道，helper 在 GameClient.client 時原樣呼叫；
        // 伺服器分支的 ServerMap.getGridSquare（offset 164）與容器封包的 ItemContainer.getParent（offset 25）改道只為記下目標。
        // enforce 沒套用的包（目標是別人的玩家、判斷失敗）在 processServer 也不轉發、不發 Lua 事件：轉發呼叫（格子封包另含 triggerEvent 與
        // 逐連線的 isRelevantTo）改道 helper，其餘的包照原樣呼叫。
        // -Dmdc.objectModDataGuard=observe|enforce|off，預設 observe；追加保留鍵 -Dmdc.objectModDataExtraKeys。
        String objectModData = "zombie/network/packets/MdcObjectModDataGuard";
        String parseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String serverDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        Patcher.HeadCall objectModDataBegin = new Patcher.HeadCall(objectModData, "begin",
                "(Lzombie/network/packets/INetworkPacket;Lzombie/network/IConnection;)V", new int[]{0, 2});
        Patcher.Site tableLoad = new Patcher.Site(Opcodes.INVOKEINTERFACE, "se/krka/kahlua/vm/KahluaTable", "load",
                "(Ljava/nio/ByteBuffer;I)V", objectModData, "load");
        Patcher.ClassPatch objectModDataPacket = new Patcher.ClassPatch("zombie/network/packets/ObjectModDataPacket");
        Patcher.MethodOps objectModDataParse = objectModDataPacket.method("parse", parseDesc);
        objectModDataParse.headCall = objectModDataBegin;
        objectModDataParse.redirects.add(tableLoad);
        objectModDataParse.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE, "se/krka/kahlua/vm/KahluaTable", "wipe",
                "()V", objectModData, "wipe"));
        objectModDataParse.expectedHits = 3;   // begin＋load＋wipe
        Patcher.MethodOps objectModDataServer = objectModDataPacket.method("processServer", serverDesc);
        objectModDataServer.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/network/packets/ObjectModDataPacket",
                "sendToRelativeClients", "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V",
                objectModData, "relayNear"));
        objectModDataServer.expectedHits = 1;
        patches.add(objectModDataPacket);
        Patcher.ClassPatch squareModDataPacket = new Patcher.ClassPatch("zombie/network/packets/service/ReceiveModDataPacket");
        Patcher.MethodOps squareModDataParse = squareModDataPacket.method("parse", parseDesc);
        squareModDataParse.headCall = objectModDataBegin;
        squareModDataParse.redirects.add(tableLoad);
        squareModDataParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/network/ServerMap", "getGridSquare",
                "(III)Lzombie/iso/IsoGridSquare;", objectModData, "square"));
        squareModDataParse.expectedHits = 4;   // begin＋load 兩處＋getGridSquare
        Patcher.MethodOps squareModDataServer = squareModDataPacket.method("processServer", serverDesc);
        squareModDataServer.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/Lua/LuaEventManager", "triggerEvent",
                "(Ljava/lang/String;Ljava/lang/Object;)V", objectModData, "event"));
        squareModDataServer.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "isRelevantTo",
                "(FF)Z", objectModData, "relevant"));
        squareModDataServer.expectedHits = 2;
        patches.add(squareModDataPacket);
        Patcher.ClassPatch containerModDataPacket = new Patcher.ClassPatch("zombie/network/packets/service/ReceiveContainerModDataPacket");
        Patcher.MethodOps containerModDataParse = containerModDataPacket.method("parse", parseDesc);
        containerModDataParse.headCall = objectModDataBegin;
        containerModDataParse.redirects.add(tableLoad);
        containerModDataParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer", "getParent",
                "()Lzombie/iso/IsoObject;", objectModData, "parent"));
        containerModDataParse.expectedHits = 3;   // begin＋getParent＋load
        Patcher.MethodOps containerModDataServer = containerModDataPacket.method("processServer", serverDesc);
        containerModDataServer.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/network/packets/service/ReceiveContainerModDataPacket", "sendToClients",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V", objectModData, "relayAll"));
        containerModDataServer.expectedHits = 1;
        patches.add(containerModDataPacket);

        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W103 穿戴同步驗證（docs/patches.md 2dk）。
        // 42.23 的 SyncClothingPacket.process 在 InventoryItemFactory.CreateItem 前補上 GameClient.client 守衛（伺服器不再憑空建出
        // 背包裡沒有的物品）、lambda$process$0 保護伺服器端管理的傷口與繃帶模型，processServer 轉發前也補呼 this.set(player)。
        // W115（docs/patches.md 2dw）：parse 頭部 clothingParse(b, connection)（slots 1、2），parseClothing 裡唯一的
        // ItemContainer.getItemWithID 改道 clothingItem（on 時回傳 null，讓原版讀完位元組但不改衣物補丁）。
        Patcher.ClassPatch clothingSync = new Patcher.ClassPatch("zombie/network/packets/SyncClothingPacket");
        Patcher.MethodOps clothingSyncParse = clothingSync.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        clothingSyncParse.headCall = new Patcher.HeadCall(clothingStateGuard, "clothingParse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V", new int[]{1, 2});
        clothingSyncParse.expectedHits = 1;
        Patcher.MethodOps clothingSyncParseClothing = clothingSync.method("parseClothing",
                "(Lzombie/core/network/ByteBufferReader;I)V");
        clothingSyncParseClothing.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer",
                "getItemWithID", "(I)Lzombie/inventory/InventoryItem;", clothingStateGuard, "clothingItem"));
        clothingSyncParseClothing.expectedHits = 1;
        patches.add(clothingSync);

        // W104：衣物換型種類驗證（docs/patches.md 2dl）。物品交易這條路：Transaction.updateItem 換型分支的 CreateItem(item, extra) 改道
        // create：extra 不是原物腳本列的換型種類時回傳原物、不建新物品。同方法三處 IsoPlayer.removeFromHands 改道同名 helper，
        // 只為記下玩家，呼叫照原版。-Dmdc.transactionExtraGuard=on|observe|off，預設 on。
        // 換型動作那條路不加手術：上面 W10 的 NetTimedActionGuard.protectedCall 在呼叫 Lua 建構子前問 MdcTransactionExtraGuard.refuseAction。
        String txExtraGuard = "zombie/core/MdcTransactionExtraGuard";
        Patcher.ClassPatch txExtra = new Patcher.ClassPatch("zombie/core/Transaction");
        Patcher.MethodOps txUpdateItem = txExtra.method("updateItem", "(Lzombie/core/Transaction$TransactionEntry;)Z");
        txUpdateItem.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/inventory/InventoryItemFactory", "CreateItem",
                "(Lzombie/inventory/InventoryItem;Ljava/lang/String;)Lzombie/inventory/InventoryItem;", txExtraGuard, "create"));
        txUpdateItem.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "removeFromHands",
                "(Lzombie/inventory/InventoryItem;)Z", txExtraGuard, "removeFromHands"));
        txUpdateItem.expectedHits = 4;   // CreateItem 1＋removeFromHands 3
        patches.add(txExtra);

        // W31：只在兩個既有廣播入口共用本批已完成的 body；單連線回覆維持原版。
        Patcher.ClassPatch fishSchool = new Patcher.ClassPatch("zombie/iso/FishSchoolManager");
        for (String methodName : new String[]{"updateSeed", "updateFishingData"}) {
            Patcher.MethodOps fishBroadcast = fishSchool.method(methodName, "()V");
            fishBroadcast.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                    "zombie/network/GameServer", "transmitFishingData",
                    "(IILgnu/trove/map/hash/TLongIntHashMap;Lgnu/trove/map/hash/TLongObjectHashMap;)V",
                    "zombie/mdc/FishingDataBroadcast", "transmitFishingData"));
            fishBroadcast.expectedHits = 1;
        }
        patches.add(fishSchool);

        // W32：動物離線補算觀測＋W42 補算時數上限；docs/patches.md 2au／2be。doMeta 的兩個 updateStatsAway（以 zone.hourLastSeen
        // 推算時數）1:1 改道，記錄該時數對照動物自身 timeSinceLastUpdate，W42 取兩者較小值。
        // chunk 路徑（W49／W56）：42.22 原版 fromWorker 不再呼叫 updateStatsAway，改成「不在載入中且站在畜牧區」就設 fromMeta=true
        // 凍結、等畜牧區 doMeta 才補。42.21 原版的補算位置在 addToWorld→setGroup→OnAnimDataChanged 之後、objectList／
        // AnimalInstanceManager 登記之前；42.22 這段兩個唯一呼叫同形改道接回同一個位置：getAdvancedAnimator()（javap offset 468，
        // receiver＝動物）記下這隻、OnAnimDataChanged(Z)（offset 472）照原版呼叫後走 W49 自身時鐘補算。
        String awayProbe = "zombie/mdc/AnimalAwayProbe";
        String animator = "zombie/core/skinnedmodel/advancedanimation/AdvancedAnimator";
        Patcher.ClassPatch animalMain = new Patcher.ClassPatch("zombie/characters/animals/AnimalManagerMain");
        Patcher.MethodOps fromWorker = animalMain.method("fromWorker", "(Ljava/util/ArrayList;)V");
        fromWorker.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "getAdvancedAnimator", "()L" + animator + ";",
                awayProbe, "fromWorkerAnimator"));
        fromWorker.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                animator, "OnAnimDataChanged", "(Z)V", awayProbe, "fromWorkerAnimDataChanged"));
        fromWorker.expectedHits = 2;
        patches.add(animalMain);
        Patcher.ClassPatch zoneAnimal = new Patcher.ClassPatch("zombie/iso/areas/DesignationZoneAnimal");
        Patcher.MethodOps zoneMeta = zoneAnimal.method("doMeta", "(I)V");
        zoneMeta.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "updateStatsAway", "(I)V", awayProbe, "updateStatsAwayZone"));
        zoneMeta.expectedHits = 2;   // 成年、幼體兩個迴圈（javap offset 47、106）
        // ---- W118-2 離線補算範圍內的相連畜牧區記憶化（2026-12-07；docs/patches.md 2ea）----
        // getFullZoneSize()（offset 5）與 getHutchsConnected()（offset 11）各呼叫一次 getAllDZones(null, this, null)。
        // 改道 ZoneNetMemo.allDZones：在 AnimalAwayProbe.delegate / liveHourGrow 的 try/finally 範圍內依清單指紋記憶結果。
        String getAllDZonesDesc = "(Ljava/util/ArrayList;Lzombie/iso/areas/DesignationZoneAnimal;Lzombie/iso/areas/DesignationZoneAnimal;)Ljava/util/ArrayList;";
        Patcher.MethodOps zoneFullSize = zoneAnimal.method("getFullZoneSize", "()I");
        zoneFullSize.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/iso/areas/DesignationZoneAnimal", "getAllDZones", getAllDZonesDesc,
                "zombie/mdc/ZoneNetMemo", "allDZones"));
        zoneFullSize.expectedHits = 1;
        Patcher.MethodOps zoneHutchs = zoneAnimal.method("getHutchsConnected", "()Ljava/util/ArrayList;");
        zoneHutchs.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/iso/areas/DesignationZoneAnimal", "getAllDZones", getAllDZonesDesc,
                "zombie/mdc/ZoneNetMemo", "allDZones"));
        zoneHutchs.expectedHits = 1;
        patches.add(zoneAnimal);

        // W33：分娩品種守衛。checkPregnancy 內唯一 addBaby() 1:1 改道；幼崽品種查不到就不生，
        // 避免原版產出 data/adef 為 null 的幼崽拖垮世界更新與動物存檔；docs/patches.md 2av。
        Patcher.ClassPatch animalData = new Patcher.ClassPatch("zombie/characters/animals/datas/AnimalData");
        Patcher.MethodOps pregnancy = animalData.method("checkPregnancy", "()V");
        pregnancy.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "addBaby", "()Lzombie/characters/animals/IsoAnimal;",
                "zombie/mdc/BabyBreedGuard", "addBaby"));
        pregnancy.expectedHits = 1;
        // W42：活著的每小時刷新動物自身時鐘（vanilla 只在 unloaded() 寫），補算上限才有依據。
        Patcher.MethodOps liveUpdate = animalData.method("update", "()V");
        liveUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/datas/AnimalData", "hourGrow", "(Z)V", awayProbe, "liveHourGrow"));
        liveUpdate.expectedHits = 1;
        // W60 之三：grow 內唯一 checkForChickenpocalypse（±4 格同 animalId 就刪掉長大前與長大後的動物）改道觀測。
        String lossProbe = "zombie/mdc/AnimalLossProbe";
        Patcher.MethodOps growOps = animalData.method("grow", "(Ljava/lang/String;)V");
        growOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "checkForChickenpocalypse",
                "(Lzombie/characters/animals/IsoAnimal;)Z", lossProbe, "growDuplicate"));
        growOps.expectedHits = 1;
        // ---- W72 雞舍內動物產蛋不搜尋畜牧區雞舍（2026-10-25；docs/patches.md 2cg）----
        // checkEggs 內 4 個 getRegionHutch()（javap offset 254、261、281、295）1:1 改道 HutchEggRegion.regionHutch：
        // parent.hutch != null 時直接回傳它，否則照原版。254／261 之後的 ifnull 257、ifne 267、ifnonnull 277（讀 IsoAnimal.hutch）
        // 都跳 351（addEgg(false)），雞舍內的動物不論搜尋結果都走到 351；281／295 只在 parent.hutch == null 時才到。
        // 原版每次搜尋是 3 次 getHutchsConnected（整組畜牧區相連搜尋），雞舍滿時每 tick 重來。-Dmdc.hutchEggRegion=0|off、2|observe。
        Patcher.MethodOps eggRegion = animalData.method("checkEggs", "(Lzombie/util/PZCalendar;Z)V");
        eggRegion.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/datas/AnimalData", "getRegionHutch", "()Lzombie/iso/objects/IsoHutch;",
                "zombie/mdc/HutchEggRegion", "regionHutch"));
        eggRegion.expectedHits = 4;
        patches.add(animalData);

        // ---- W60 動物遺失／複製觀測（2026-10-13；docs/patches.md 2bx）----
        // 觀測、kill switch -Dmdc.animalLossProbe=0|off。之一：放下動物時以手上動物的 onlineID 查前持有者並移出世界
        // （雞舍載入的動物在伺服器上沒有登記 onlineID）；之三（grow）掛在上面的 AnimalData ClassPatch，
        // W109（2dq）在同一個改道的 helper 裡放行異種同號（-Dmdc.animalGrowIdClash=0|off），不加手術。
        // 之二（chunk 卸載存檔還在寫時同一個 chunk 被重新載入）2026-11-10 42.22.2 退役：原版 LoaderThread 改成
        // LoadChunk(wx, wy, threadSave.getPendingChunkData(wx, wy))，佇列中或正在寫（currentTask）的卸載存檔直接當載入來源，
        // SaveUnloadedTask.save 也改成 synchronized serialize＋WriteLock 下 writeChunk；復活：git checkout 3f79700 -- 本檔與
        // AnimalLossProbe、AnimalLossProbeTest、SmokeCheck W60 段。
        Patcher.ClassPatch dropSquare = new Patcher.ClassPatch("zombie/iso/IsoGridSquare");
        Patcher.MethodOps dropOps = dropSquare.method("AddWorldInventoryItem",
                "(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;");
        dropOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "copyFrom", "(Lzombie/characters/animals/IsoAnimal;)V",
                lossProbe, "dropCopy"));
        dropOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/popman/animal/AnimalInstanceManager", "get", "(S)Lzombie/characters/animals/IsoAnimal;",
                lossProbe, "dropLookup"));
        dropOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/popman/animal/AnimalInstanceManager", "add", "(Lzombie/characters/animals/IsoAnimal;S)V",
                lossProbe, "dropRegister"));
        dropOps.expectedHits = 3;   // javap offset 144 copyFrom、168 get、210 add
        patches.add(dropSquare);

        // W37：動物半建構物件守衛＋apop 存檔先序列化再開檔（docs/patches.md 2az）。
        // (1) IsoAnimal 四個帶座標建構子每個 RETURN 前 afterCtor：建構檢查失敗（data null）時把
        //     super() 已放進 cell 的物件撤出，杜絕 adef/data 為 null 的動物每 tick 打斷世界更新。
        // (2) checkStages 唯一 grow 1:1 改道：該次建構失敗造成的 NPE 吞掉（W33 addBaby 同理，於 helper 內）。
        // (3) 全 jar 兩個 AnimalCell.save() 呼叫點改道：序列化成功才開檔，失敗保留舊檔不外拋。
        String spawnGuard = "zombie/mdc/AnimalSpawnGuard";
        String[][] animalCtors = {
                {"(Lzombie/iso/IsoCell;IIILjava/lang/String;Ljava/lang/String;)V", "3"},
                {"(Lzombie/iso/IsoCell;IIILjava/lang/String;Ljava/lang/String;Z)V", "3"},
                {"(Lzombie/iso/IsoCell;IIILjava/lang/String;Lzombie/characters/animals/datas/AnimalBreed;)V", "2"},
                {"(Lzombie/iso/IsoCell;IIILjava/lang/String;Lzombie/characters/animals/datas/AnimalBreed;Z)V", "2"},
        };
        // W129（docs/patches.md 2az「2026-12-23」）：同四個建構子在 super() 之後中途丟例外（品種抽到越界、動物定義寫壞）時，
        // 物件一樣已經進了 cell 與格子；ctorThrew 撤出後照拋原例外。
        for (String[] ctor : animalCtors) {
            Patcher.MethodOps ops = animal.method("<init>", ctor[0]);
            ops.tailCall = new Patcher.TailCall(spawnGuard, "afterCtor", "(Lzombie/characters/animals/IsoAnimal;)V");
            ops.ctorCatch = new Patcher.CtorCatch("zombie/characters/animals/IsoAnimal", "zombie/characters/IsoPlayer",
                    spawnGuard, "ctorThrew");
            ops.expectedHits = Integer.parseInt(ctor[1]) + 1;   // RETURN 數（javap）＋super() 恰 1
        }
        // W129：品種不存在時隨機換一個，原版 AnimalData 建構子抽 Rand.Next(0, size+1)（offset 131），多抽的那個值越界。
        // 同形改道 breedIndex：只有抽到越界那個值才重抽，其他結果與亂數順序和原版相同。讀存檔（IsoAnimal.load）也走這裡。
        Patcher.MethodOps breedFallback = animalData.method("<init>",
                "(Lzombie/characters/animals/IsoAnimal;Lzombie/characters/animals/datas/AnimalBreed;)V");
        breedFallback.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/core/random/Rand", "Next", "(II)I", spawnGuard, "breedIndex"));
        breedFallback.expectedHits = 1;
        Patcher.MethodOps stages = animalData.method("checkStages", "()V");
        stages.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/datas/AnimalData", "grow", "(Ljava/lang/String;)V", spawnGuard, "grow"));
        stages.expectedHits = 1;
        String cellSave = "zombie/characters/animals/MdcAnimalCellSave";
        Patcher.ClassPatch animalCell = new Patcher.ClassPatch("zombie/characters/animals/AnimalCell");
        Patcher.MethodOps cellUnload = animalCell.method("unload", "()V");
        cellUnload.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/AnimalCell", "save", "()V", cellSave, "save"));
        cellUnload.expectedHits = 1;
        patches.add(animalCell);
        Patcher.ClassPatch animalWorker = new Patcher.ClassPatch("zombie/characters/animals/AnimalManagerWorker");
        Patcher.MethodOps workerSave = animalWorker.method("save", "()V");
        workerSave.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/AnimalCell", "save", "()V", cellSave, "save"));
        workerSave.expectedHits = 1;
        patches.add(animalWorker);
        // (4) 放下動物（2026-10-20）：AddWorldInventoryItem 動物分支在放下的格子建新動物，水格上建構失敗後原版照樣
        //     setMovingSquareNow（offset 240）把它放回格子、sendToRelative（offset 418，DropAnimal）告訴附近客戶端；
        //     cell 卸載時 removeFromWorld 對它 NPE、整個 cell 卸不掉。兩個呼叫改道 dropPlace／dropSend（掛在 W60 的
        //     IsoGridSquare ClassPatch）。IsoChunk.removeFromWorld 的兩個 removeFromWorld（offset 332 movingObjects、
        //     510 staticMovingObjects；42.21 是 506）改道 chunkRemove 當保底：只對 adef 為 null 的動物吞例外（掛在抑噪 #10 的 ClassPatch）。
        dropOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "setMovingSquareNow", "()V", spawnGuard, "dropPlace"));
        dropOps.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/network/packets/INetworkPacket",
                "sendToRelative", "(Lzombie/network/PacketTypes$PacketType;FF[Ljava/lang/Object;)V", spawnGuard, "dropSend"));
        dropOps.expectedHits += 2;
        chunkUnload.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoMovingObject", "removeFromWorld", "()V", spawnGuard, "chunkRemove"));
        chunkUnload.expectedHits += 2;
        // (5) 放下的格子是水格時改放旁邊的陸地格（2026-10-21）：動物分支 new IsoAnimal 的兩個座標參數（offset 105
        //     GETFIELD x、109 GETFIELD y，方法內各恰 1 個）改讀 dropX／dropY，建構子直接在陸地格建好；原版接著
        //     setSquare／setCurrent 又指回水格，由上面的 dropPlace 換回陸地格、dropSend 送陸地格。
        dropOps.fieldGetRedirects.add(new Patcher.FieldGetRedirect("zombie/iso/IsoGridSquare", "x", "I", spawnGuard, "dropX"));
        dropOps.fieldGetRedirects.add(new Patcher.FieldGetRedirect("zombie/iso/IsoGridSquare", "y", "I", spawnGuard, "dropY"));
        dropOps.expectedHits += 2;

        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W38 doMeta 每隻動物只補算一次（docs/patches.md 2ba）。
        // 42.23 已移除幼體迴圈外層多餘的 `for (i < set.size())`，doMeta 對 getAnimalsInZone() 複本只走一輪成體、一輪幼體。
        // 復活：git checkout b217c7f -- patcher/game/zombie/mdc/AnimalMetaSnapshot.java patcher/tests/animal-meta

        // W39：動物死亡帳本（純觀測，docs/patches.md 2bb）。OnDeath 頭部記錄死亡當下狀態與來源。
        Patcher.MethodOps onDeath = animal.method("OnDeath", "()V");
        onDeath.headCall = new Patcher.HeadCall("zombie/mdc/AnimalDeathLedger", "onDeath",
                "(Lzombie/characters/animals/IsoAnimal;)V");
        onDeath.expectedHits = 1;

        // W49：動物離線補算根治（docs/patches.md 2bm）。chunk 路徑以動物自身時鐘補算＋長離線上限、
        // 掛鉤屠體不補算（皆在 AnimalAwayProbe）；以下幾處手術：
        // (1) updateStatsAway 內四個呼叫改道成累積小時語意：原版一次性 setHoursSurvived(新 age×24)／
        //     setAge 略過，逐小時 hourGrow 時照載入中邏輯累積、滿 24 小時才 growUp，午夜的 growUp 略過。
        //     頭部另以 entryHours 過濾時數：不經三個 Java 改道的直接呼叫（牲畜拖車的 Lua
        //     Vehicles.Update.TrailerAnimalFood、管理員指令）同樣受長離線上限約束並記帳。
        // (2) IsoAnimal.save 內唯一 getTimeInMillis（時鐘欄位）改道：apop 寫出已卸載動物時寫自身時鐘。
        // (3) IsoHutch.updateAnimalInside 兩個 setHoursSurvived 改道：雞舍內每小時一併刷新時鐘。
        String accrualDataCls = "zombie/characters/animals/datas/AnimalData";
        Patcher.MethodOps statsAway = animal.method("updateStatsAway", "(I)V");
        statsAway.headIntFilter = new Patcher.HeadIntFilter(1, awayProbe, "entryHours",
                "(Lzombie/characters/animals/IsoAnimal;I)I");
        statsAway.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "setHoursSurvived", "(D)V", awayProbe, "accrualSetHoursSurvived"));
        statsAway.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                accrualDataCls, "setAge", "(I)V", awayProbe, "accrualSetAge"));
        statsAway.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                accrualDataCls, "hourGrow", "(Z)V", awayProbe, "accrualHourGrow"));
        statsAway.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                accrualDataCls, "growUp", "(Z)V", awayProbe, "accrualGrowUp"));
        statsAway.expectedHits = 4 + 1;   // 四個改道＋頭部時數過濾
        String animalSave = "zombie/characters/animals/MdcAnimalSave";
        Patcher.MethodOps animalSaveOps = animal.method("save", "(Ljava/nio/ByteBuffer;ZZ)V");
        animalSaveOps.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/util/PZCalendar", "getTimeInMillis", "()J", animalSave, "clockToWrite"));
        animalSaveOps.expectedHits = 1;
        Patcher.MethodOps hutchInside = hutch.method("updateAnimalInside", "(Lzombie/characters/animals/IsoAnimal;Z)V");
        hutchInside.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "setHoursSurvived", "(D)V", awayProbe, "hutchHoursSurvived"));
        hutchInside.expectedHits = 2;   // 每小時 +1、成長時重設

        // W50：掛鉤屠體存檔保住掛鉤狀態（docs/patches.md 2bn）。VirtualAnimal.save 內唯一 IsoAnimal.save
        // 改道 MdcAnimalSave.save（也是 W49 自身時鐘的上下文）；reattachBackToHook 每個 RETURN 前觀測
        // 鉤子確實不存在的屠體；saveRealAnimals 頭部清掉失敗留下的世界中動物快照（W37 重試不重複寫出）。
        Patcher.ClassPatch virtualAnimal = new Patcher.ClassPatch("zombie/characters/animals/VirtualAnimal");
        Patcher.MethodOps virtualSave = virtualAnimal.method("save", "(Ljava/nio/ByteBuffer;)V");
        virtualSave.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "save", "(Ljava/nio/ByteBuffer;Z)V", animalSave, "save"));
        virtualSave.expectedHits = 1;
        patches.add(virtualAnimal);
        Patcher.MethodOps reattach = animal.method("reattachBackToHook", "()V");
        reattach.tailCall = new Patcher.TailCall(animalSave, "afterReattach", "(Lzombie/characters/animals/IsoAnimal;)V");
        reattach.expectedHits = 5;   // RETURN 數（javap）
        Patcher.MethodOps realSnapshots = animalWorker.method("saveRealAnimals", "(Ljava/util/ArrayList;)V");
        realSnapshots.headCall = new Patcher.HeadCall(cellSave, "clearStaleRealSnapshots",
                "(Lzombie/characters/animals/AnimalManagerWorker;)V");
        realSnapshots.expectedHits = 1;

        // W56：補算等畜牧區就緒（docs/patches.md 2bt）。chunk 載入時槽還沒登記回畜牧區（只有 check() 會重建），
        // chunk 路徑補算因而吃不到槽；W42 又把會先 check() 的 zone 路徑補算截成 0。延後與排空都在 AnimalAwayProbe：
        // (1) IsoWorld.update 唯一的 DesignationZone.update() 改道 zoneUpdate：照原版更新後補完已就緒的延後補算。
        // (2) AnimalPopulationManager.removeChunkFromWorld 唯一的 unloaded() 改道：延後中被卸載時還原時鐘。
        // (3) IsoFeedingTrough.addToWorld 兩個 checkOverlayAfterAnimalEat()（主槽、副槽找到的主槽）改道：
        //     槽進世界就登記回所在畜牧區。
        // (4) IsoAnimal.removeFromWorld 頭部 leavingWorld：延後中要離開世界（抱起、放進拖車、被移除）時當場補完。
        Patcher.ClassPatch isoWorld = new Patcher.ClassPatch("zombie/iso/IsoWorld");
        Patcher.MethodOps worldUpdate = isoWorld.method("update", "()V");
        worldUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/iso/areas/DesignationZone", "update", "()V", awayProbe, "zoneUpdate"));
        worldUpdate.expectedHits = 1;
        // ---- W95 a0 虛擬動物探針（docs/patches.md 2dd；併在上面 W56 的 IsoWorld ClassPatch）----
        // updateThread 唯一的 invokestatic AnimalZones.updateVirtualAnimals()V（javap offset 255，前面 "Update VA" profile→astore_2，
        // 後面 aload_2）同形改道 MdcAnimalProbes：照原版呼叫並量 µs，心跳時掃 loadedCells。純觀測；-Dmdc.animalProbes=2|observe（預設）／0|off。
        Patcher.MethodOps worldThread = isoWorld.method("updateThread", "()V");
        worldThread.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/characters/animals/AnimalZones",
                "updateVirtualAnimals", "()V", "zombie/characters/animals/MdcAnimalProbes", "updateVirtualAnimals"));
        worldThread.expectedHits = 1;
        patches.add(isoWorld);
        Patcher.ClassPatch animalPop = new Patcher.ClassPatch("zombie/characters/animals/AnimalPopulationManager");
        Patcher.MethodOps chunkRemoved = animalPop.method("removeChunkFromWorld", "(Lzombie/iso/IsoChunk;)V");
        chunkRemoved.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/characters/animals/IsoAnimal", "unloaded", "()V", awayProbe, "unloaded"));
        // ---- W133 區塊卸載時正要進雞舍的動物不再存兩份（docs/patches.md 2ep；併在 W56 的這個 ClassPatch）----
        // 原版先 n_addAnimal（javap offset 139）再 setDefaultState（offset 150）；切狀態會執行待辦 ENTERHUTCH，動物又存進雞舍，
        // 同格下一隻被走訪跳過。唯一的 setDefaultState 同形改道，先取消這一種待辦。-Dmdc.hutchUnloadGuard=0|off 照原版。
        // virtualizeAnimal 先 delete 再切狀態，getCurrentSquare 已是 null，不會進雞舍，不改。
        chunkRemoved.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal",
                "setDefaultState", "()V", "zombie/mdc/HutchUnloadGuard", "setDefaultState"));
        chunkRemoved.expectedHits = 2;
        patches.add(animalPop);
        // ---- W142 動物屍體到期被清掉時通知玩家端（docs/patches.md 2ey）----
        // updateBodies 清人類屍體前先送 RemoveCorpseFromMap，動物走的 updateAnimalRotting 沒有。它唯一的 removeFromWorld
        // （javap offset 173，前 aload_0，後 aload_0＋removeFromSquare＋return）同形改道：先送同一種封包再照原版移除。
        // 不改 removeFromWorld 本體（區塊卸載、撿起也走它）。-Dmdc.animalCorpseNotify=0|off 照原版。
        Patcher.ClassPatch deadBody = new Patcher.ClassPatch("zombie/iso/objects/IsoDeadBody");
        Patcher.MethodOps animalRotted = deadBody.method("updateAnimalRotting", "(FF)V");
        animalRotted.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/objects/IsoDeadBody",
                "removeFromWorld", "()V", "zombie/mdc/AnimalCorpseNotify", "removeFromWorld"));
        animalRotted.expectedHits = 1;
        patches.add(deadBody);
        // ---- W143 離線補算死掉的動物：屍體補送給沒拿到的玩家（docs/patches.md 2ez）----
        // 第一個回來的玩家拿到的是存檔裡的舊區塊，屍體在那之後才產生，AnimalDeath 到他那邊因為沒有那隻動物而被丟掉。
        // (1) IsoPlayer.onDied 頭部（屍體已在格子上；併在 W83 的 IsoPlayer ClassPatch）：補算死掉的才送。不掛 IsoAnimal.onDied：
        //     只有兩個 IsoAnimal 建構子登記它，IsoPlayer.onDied 則由所有動物共用的父類建構子登記。
        // (2) 玩家端載入完一塊後的確認 ChunkObjectStateRequest：parse 頭部記下是哪條連線，唯一的 getChunk（javap offset 33）
        //     記下他載入了哪一塊，唯一的 startPacket（offset 63）回覆前先補送還沒拿到的。
        // 「補算死掉」由 AnimalAwayProbe 標記，「再要一次」與「區塊資料裡已經有」由 ChunkRequestPacker 記，兩處都不新增手術。
        // -Dmdc.awayCorpseResend=0|off 照原版。
        String corpseResend = "zombie/mdc/AwayCorpseResend";
        Patcher.ClassPatch chunkLoaded = new Patcher.ClassPatch("zombie/network/packets/ChunkObjectStateRequestPacket");
        Patcher.MethodOps chunkLoadedParse = chunkLoaded.method("parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        chunkLoadedParse.headCall = new Patcher.HeadCall(corpseResend, "confirming", "(Lzombie/network/IConnection;)V", new int[]{2});
        chunkLoadedParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/network/ServerMap",
                "getChunk", "(II)Lzombie/iso/IsoChunk;", corpseResend, "loadedChunk"));
        chunkLoadedParse.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE, "zombie/network/IConnection",
                "startPacket", "()Lzombie/core/network/ByteBufferWriter;", corpseResend, "reply"));
        chunkLoadedParse.expectedHits = 3;
        patches.add(chunkLoaded);
        // ---- W144 地圖檔被刷新掉的區塊，第一次載入時也讀回停在那裡的車（docs/patches.md 2fa）----
        // loadVehicles 只替有存檔的區塊到 vehicles.db 找車。它唯一的 isNewChunk（javap offset 33，前 aload_3，後 ifeq 42）同形改道：
        // 沒有地圖檔、但開服時資料庫登記過或這次開服走過的區塊回 false，照原版的路去找；生新車的規則（doLoadGridsquare）不動。
        // -Dmdc.refreshedChunkVehicles=0|off 照原版。
        Patcher.ClassPatch serverCell = new Patcher.ClassPatch("zombie/network/ServerMap$ServerCell");
        Patcher.MethodOps cellVehicles = serverCell.method("loadVehicles", "()V");
        cellVehicles.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk",
                "isNewChunk", "()Z", "zombie/mdc/RefreshedChunkVehicles", "isNewChunk"));
        cellVehicles.expectedHits = 1;
        patches.add(serverCell);
        // ---- W149 物件池的登記表快沒有空白格時先重建（docs/patches.md 2ff）----
        // alloc 唯一的 THashSet.add（javap offset 121，前 aload 6、aload 8，後 pop；在 poolStacks.lock 的 monitor 內）同形改道：
        // 空白格不到一成就先用同樣容量重建，再照原版新增。release 不改：它可能來自別的執行緒。所有 Pool 共用這一處。
        // -Dmdc.poolTableRebuild=0|off 照原版。
        Patcher.ClassPatch pool = new Patcher.ClassPatch("zombie/util/Pool");
        Patcher.MethodOps poolAlloc = pool.method("alloc", "()Lzombie/util/IPooledObject;");
        poolAlloc.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "gnu/trove/set/hash/THashSet",
                "add", "(Ljava/lang/Object;)Z", "zombie/mdc/PoolTableRebuild", "add"));
        poolAlloc.expectedHits = 1;
        patches.add(pool);
        Patcher.ClassPatch trough = new Patcher.ClassPatch("zombie/iso/objects/IsoFeedingTrough");
        Patcher.MethodOps troughAdded = trough.method("addToWorld", "()V");
        troughAdded.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/objects/IsoFeedingTrough", "checkOverlayAfterAnimalEat", "()V", awayProbe, "troughAddedToWorld"));
        troughAdded.expectedHits = 2;
        patches.add(trough);
        Patcher.MethodOps leaving = animal.method("removeFromWorld", "()V");
        leaving.headCall = new Patcher.HeadCall(awayProbe, "leavingWorld", "(Lzombie/characters/animals/IsoAnimal;)V");
        leaving.expectedHits = 1;

        // W40／W41：IsoCell.ProcessItems null 容錯＋跨執行緒寫入觀測與補登記（docs/patches.md 2bc／2bd）。
        // processItems 混進 null 時原版每次 ProcessItems 都 NPE、清單不再縮減，chunk 載入的線性 contains
        // 凍結 5–16 秒。ProcessItems 頭部 beginPass（補登記 W41 佇列、開始計時）、唯一 RETURN 前 endPass。
        String piGuard = "zombie/mdc/ProcessItemsGuard";
        String cellArg = "(Lzombie/iso/IsoCell;)V";
        Patcher.ClassPatch isoCell = new Patcher.ClassPatch("zombie/iso/IsoCell");
        Patcher.MethodOps processItems = isoCell.method("ProcessItems", "(Ljava/util/Iterator;)V");
        processItems.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/inventory/InventoryItem", "update", "()V", piGuard, "update"));
        processItems.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/inventory/InventoryItem", "finishupdate", "()Z", piGuard, "finishupdate"));
        processItems.headCall = new Patcher.HeadCall(piGuard, "beginPass", cellArg);
        processItems.tailCall = new Patcher.TailCall(piGuard, "endPass", cellArg);
        processItems.expectedHits = 4;   // 兩個改道＋head＋單一 RETURN
        Patcher.MethodOps addOne = isoCell.method("addToProcessItems", "(Lzombie/inventory/InventoryItem;)V");
        addOne.headCall = new Patcher.HeadCall(piGuard, "touchAdd", cellArg);
        addOne.expectedHits = 1;
        Patcher.MethodOps addAll = isoCell.method("addToProcessItems", "(Ljava/util/ArrayList;)V");
        addAll.headCall = new Patcher.HeadCall(piGuard, "touchAddAll",
                "(Lzombie/iso/IsoCell;Ljava/util/ArrayList;)V", new int[]{0, 1});
        addAll.expectedHits = 1;
        for (String removeDesc : new String[]{"(Lzombie/inventory/InventoryItem;)V", "(Ljava/util/ArrayList;)V"}) {
            Patcher.MethodOps w = isoCell.method("addToProcessItemsRemove", removeDesc);
            w.headCall = new Patcher.HeadCall(piGuard, "touch", cellArg);
            w.expectedHits = 1;
        }
        // W45：processItems 自帶身分索引（docs/patches.md 2bh）。原版 addToProcessItems 兩個多載對整份清單
        // 做線性 contains；本服 DaysForRottenFoodRemoval≠-1 讓會腐壞食物常駐清單（2–3 萬件），chunk 載入逐件
        // 登記吃掉主執行緒約 5%。建構子唯一 PUTFIELD processItems 之前包成 ProcessItemsIndex（ArrayList 子類，
        // contains O(1)、ProcessRemoveItems 的空 removeAll 直接返回），IsoCell 其他方法與全部呼叫點不動。
        // -Dmdc.processItemsIndex 0|off/1|on（預設）/2|observe。
        Patcher.MethodOps cellInit = isoCell.method("<init>", "(II)V");
        cellInit.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTFIELD, "zombie/iso/IsoCell", "processItems",
                "Ljava/util/ArrayList;", "zombie/mdc/ProcessItemsIndex", "wrap"));
        // W47：objectList 包成帶版本號的 HashSet 子類（docs/patches.md 2bj）。原版有十多處經 getObjectList() 直接
        // add／remove，動物視線快照以版本號判斷成員與迭代順序是否仍與快照相同；迭代順序與原版 HashSet 相同。
        cellInit.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTFIELD, "zombie/iso/IsoCell", "objectList",
                "Ljava/util/Set;", "zombie/mdc/AnimalLosIndex", "wrapObjectList"));
        cellInit.expectedHits = 2;
        // W73：IsoObject 每幀更新閘（docs/patches.md 2ch）。ProcessIsoObject 每幀對 processIsoObject 每件 update()；
        // 伺服器上 lifeLeft 不是 > -1 的 IsoThumpable（玩家建造物、搬過的家具，不是有燃料的燈）update() 只讀
        // getObjectIndex／getLifeLeft、沒有任何作用。唯一 IsoObject.update()（javap bci 82）與 ArrayList.removeAll
        // （bci 20）同形改道，頭部 beginPass、唯一 RETURN（bci 108）前 endPass；addToProcessIsoObject／
        // addToProcessIsoObjectRemove 頭部記錄非主執行緒寫入。-Dmdc.isoObjectGate 0|off/1|on/2|observe（預設，只量）。
        // W75：非主執行緒的 addToProcessIsoObjectRemove 排回主執行緒（docs/patches.md 2cj；比照 W41）。全 jar 唯一呼叫點在
        // IsoObject.removeFromWorld()（下方 IsoObject ClassPatch），ProcessIsoObject 頭部排空、addToProcessIsoObject 頭部取消。
        // -Dmdc.isoObjectRemoveDefer 預設 on，0|off 純委派；與 W73 isoObjectGate 無關。
        String isoRemoveDefer = "zombie/mdc/IsoObjectRemoveDefer";
        String isoGate = "zombie/mdc/IsoObjectUpdateGate";
        Patcher.MethodOps processIsoObject = isoCell.method("ProcessIsoObject", "()V");
        processIsoObject.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/IsoObject", "update", "()V", isoGate, "update"));
        processIsoObject.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/ArrayList", "removeAll", "(Ljava/util/Collection;)Z", isoGate, "removeAll"));
        // W73 第二刀（活躍子清單，-Dmdc.isoObjectActiveList 0|off/1|on/2|observe 預設）：迴圈的兩個 ArrayList.size（bci 51、90）
        // 與唯一 ArrayList.get（bci 67）同形改道，子清單輪回子清單的長度／元素，其餘回真正清單。
        processIsoObject.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/ArrayList", "size", "()I", isoGate, "size"));
        processIsoObject.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/ArrayList", "get", "(I)Ljava/lang/Object;", isoGate, "get"));
        // W75 起頭部改呼叫 IsoObjectRemoveDefer.beginPass（先排空 W75 佇列，再呼叫 W73 beginPass）。
        processIsoObject.headCall = new Patcher.HeadCall(isoRemoveDefer, "beginPass", cellArg);
        processIsoObject.tailCall = new Patcher.TailCall(isoGate, "endPass", cellArg);
        processIsoObject.expectedHits = 7;   // update／removeAll／size×2／get 改道＋head＋單一 RETURN
        Patcher.MethodOps isoAdd = isoCell.method("addToProcessIsoObject", "(Lzombie/iso/IsoObject;)V");
        // W75 起頭部改呼叫 IsoObjectRemoveDefer.beforeAdd(cell, object)（先 W73 touchAdd，再取消同物件的待移除）。
        isoAdd.headCall = new Patcher.HeadCall(isoRemoveDefer, "beforeAdd",
                "(Lzombie/iso/IsoCell;Lzombie/iso/IsoObject;)V", new int[]{0, 1});
        // W73 第二刀：唯一 ArrayList.add（bci 34，Set.add 成功才走到）同形改道，照原版加完再登記子清單。
        isoAdd.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "java/util/ArrayList", "add", "(Ljava/lang/Object;)Z", isoGate, "add"));
        isoAdd.expectedHits = 2;
        Patcher.MethodOps isoRemove = isoCell.method("addToProcessIsoObjectRemove", "(Lzombie/iso/IsoObject;)V");
        isoRemove.headCall = new Patcher.HeadCall(isoGate, "touchRemove", cellArg);
        isoRemove.expectedHits = 1;
        // ---- W92 動物循環音迴圈在伺服器整段跳過（docs/patches.md 2da）----
        // ProcessObjects 唯一的 invokeinterface Set.iterator()（javap offset 10，前面 aload_0→getfield objectList，後面 astore_2）
        // 同形改道 AnimalLoopSoundGate：on 時回空 iterator（伺服器上整段迴圈沒有可觀測輸出），之後照原版跑 updateZombieVocals。
        // -Dmdc.animalLoopSoundGate=2|observe（預設）／1|on／0|off。
        Patcher.MethodOps processObjects = isoCell.method("ProcessObjects", "(Ljava/util/Iterator;)V");
        processObjects.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator",
                "()Ljava/util/Iterator;", "zombie/mdc/AnimalLoopSoundGate", "iterator"));
        processObjects.expectedHits = 1;
        patches.add(isoCell);
        // W75：IsoObject.removeFromWorld() bci 15 唯一 invokevirtual IsoCell.addToProcessIsoObjectRemove 同形改道
        // （receiver 前置）。非主執行緒（實測 ServerPlayersVehicles 載車：BaseVehicle.load → addAnimalInTrailer →
        // IsoAnimal.removeFromWorld）排進佇列，主執行緒照原版。IsoObject 原本沒有 server ClassPatch。
        Patcher.ClassPatch isoObjectPatch = new Patcher.ClassPatch("zombie/iso/IsoObject");
        Patcher.MethodOps objRemove = isoObjectPatch.method("removeFromWorld", "()V");
        objRemove.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell",
                "addToProcessIsoObjectRemove", "(Lzombie/iso/IsoObject;)V", isoRemoveDefer, "addToProcessIsoObjectRemove"));
        objRemove.expectedHits = 1;
        patches.add(isoObjectPatch);
        // W73 第二刀：IsoThumpable.setLifeLeft（aload_0／fload_1／putfield lifeLeft／return）唯一 RETURN 前呼叫
        // afterLifeLeft，讀寫入後的 lifeLeft，點亮的燈排進子清單佇列。HeadCall 不收 float 參數，所以用尾部呼叫讀欄位。
        // lifeLeft 另外只有 4 個建構子（寫 -1.0f）與 loadChange（伺服器走不到）寫入，SmokeCheck 鎖住。
        Patcher.ClassPatch thumpable = new Patcher.ClassPatch("zombie/iso/objects/IsoThumpable");
        Patcher.MethodOps lifeLeft = thumpable.method("setLifeLeft", "(F)V");
        lifeLeft.tailCall = new Patcher.TailCall(isoGate, "afterLifeLeft", "(Lzombie/iso/objects/IsoThumpable;)V");
        lifeLeft.expectedHits = 1;
        patches.add(thumpable);
        // W75-2：IsoButcherHook 三個 invokevirtual IsoCell.addToProcessIsoObject 同形改道（receiver 前置；docs/patches.md 2ck）。
        // 實測 LoadChunk 執行緒讀檔時建構屠宰鉤（IsoGridSquare.load → factoryFromFileInput → IsoButcherHook.<init>(IsoCell)）
        // 寫清單；非主執行緒排進 W75 同一條 FIFO 佇列（op＝ADD），主執行緒照原版。load 那處只在 GameClient.client 分支，
        // 伺服器跑不到，一併改道保持全類別一致。-Dmdc.isoObjectAddDefer 預設 on，0|off 純委派；與 W75、W73 開關各自獨立。
        Patcher.ClassPatch butcherHook = new Patcher.ClassPatch("zombie/iso/IsoButcherHook");
        for (String[] m : new String[][]{{"<init>", "(Lzombie/iso/IsoGridSquare;)V"}, {"<init>", "(Lzombie/iso/IsoCell;)V"},
                {"load", "(Ljava/nio/ByteBuffer;IZ)V"}}) {
            Patcher.MethodOps hookAdd = butcherHook.method(m[0], m[1]);
            hookAdd.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell",
                    "addToProcessIsoObject", "(Lzombie/iso/IsoObject;)V", isoRemoveDefer, "addToProcessIsoObject"));
            hookAdd.expectedHits = 1;
        }
        patches.add(butcherHook);

        // W35：使用中玩家索引（docs/patches.md 2ax）。UsingPlayerUpdateSystem.update 每幀全掃 IsoObject
        // bucket 只為清離開 10 格的 usingPlayer（晚峰 JFR 5.9%）。追蹤 usingPlayer 的三個寫入點
        // （setUsingPlayer 頭部帶新值、兩個 receive 方法每個 RETURN 前讀寫入後值；reset 只寫 null），
        // 並把 update 內唯一 getEntities() 改道成只含使用中 entity 的精簡陣列；每 256 次全表稽核，
        // enforce 出現遺漏即永久退回原版。-Dmdc.usingPlayerIndex 0|off/1|enforce/2|observe（預設）。
        String upi = "zombie/entity/MdcUsingPlayerIndex";
        String recvDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        Patcher.ClassPatch gameEntity = new Patcher.ClassPatch("zombie/entity/GameEntity");
        Patcher.MethodOps setUsing = gameEntity.method("setUsingPlayer", "(Lzombie/characters/IsoPlayer;)V");
        setUsing.headCall = new Patcher.HeadCall(upi, "onSetUsingPlayer",
                "(Lzombie/entity/GameEntity;Lzombie/characters/IsoPlayer;)V", new int[]{0, 1});
        setUsing.expectedHits = 1;
        Patcher.MethodOps recvUsing = gameEntity.method("receiveUpdateUsingPlayer", recvDesc);
        recvUsing.tailCall = new Patcher.TailCall(upi, "afterReceive", "(Lzombie/entity/GameEntity;)V");
        recvUsing.expectedHits = 1;   // 單一 RETURN
        Patcher.MethodOps recvSync = gameEntity.method("receiveSyncEntity", recvDesc);
        recvSync.tailCall = new Patcher.TailCall(upi, "afterReceive", "(Lzombie/entity/GameEntity;)V");
        recvSync.expectedHits = 2;    // 兩個 RETURN
        // W69：實體 ID 撞號時照常移除（docs/patches.md 2ce）。原版 IsoObject.getEntityNetID 地板一律算序號 0，
        // 地板不在清單第 0 個時，第 0 個的實體與地板同 ID；伺服器移除它時 UnregisterEntity 丟 Stored entity mismatch，
        // 物件留在伺服器（客戶端已收到移除封包）、chunk 卸載中斷。removeFromWorld(Z) 唯一 UnregisterEntity(GameEntity,Z)
        // （javap offset 13）改道 MdcEntityIdGuard.unregister：該 ID 存的不是自己時先放回自己、原版照常移除、再歸還原持有者。
        // 掛在 W35 的 GameEntity ClassPatch（同一 class 只能有一個 ClassPatch）。-Dmdc.entityIdGuard=0|off。
        Patcher.MethodOps geRemove = gameEntity.method("removeFromWorld", "(Z)V");
        geRemove.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/entity/GameEntityManager",
                "UnregisterEntity", "(Lzombie/entity/GameEntity;Z)V", "zombie/entity/MdcEntityIdGuard", "unregister"));
        geRemove.expectedHits = 1;
        // W111（2ds）：addComponent 頭部記下換上 FluidContainer 的 entity（Engine.processing 期間 bucket 事件被合併、listener 收不到）。
        Patcher.MethodOps geAddComp = gameEntity.method("addComponent", "(Lzombie/entity/Component;)Z");
        geAddComp.headCall = new Patcher.HeadCall("zombie/entity/MdcFluidDrySkip", "onAddComponent",
                "(Lzombie/entity/GameEntity;Lzombie/entity/Component;)V", new int[]{0, 1});
        geAddComp.expectedHits = 1;
        patches.add(gameEntity);
        Patcher.ClassPatch usingSystem = new Patcher.ClassPatch("zombie/entity/UsingPlayerUpdateSystem");
        Patcher.MethodOps usingUpdate = usingSystem.method("update", "()V");
        usingUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/entity/EntityBucket", "getEntities", "()Lzombie/entity/util/ImmutableArray;",
                upi, "entities"));
        usingUpdate.expectedHits = 1;
        patches.add(usingSystem);

        // W36：GameEntity 廣播收件範圍＋CraftLogic 週期同步變化閘（docs/patches.md 2ay）。
        // sendPacketData 的 server 廣播分支原版 INetworkPacket.sendToAll 不看距離；改道後以 W26 的
        // RecipientWindow 略過遠方連線（位置不可信的 InventoryItem／MetaEntity 仍全服）。
        // CraftLogic.onUpdate 每 1000 ms 的整份同步改為內容（整數百分比／in-progress 清單／濕度）
        // 變化才送；CraftLogicSystem.stop 的明確同步照送並更新比較基準。封包格式不變。
        // -Dmdc.gameEntityRelevancy／-Dmdc.craftLogicSyncGate：0|off/1|enforce（預設）/2|observe。
        Patcher.ClassPatch geNetwork = new Patcher.ClassPatch("zombie/entity/GameEntityNetwork");
        Patcher.MethodOps geSend = geNetwork.method("sendPacketData",
                "(Lzombie/entity/network/EntityPacketData;Lzombie/entity/GameEntity;Lzombie/entity/Component;"
                        + "Lzombie/network/IConnection;Z)V");
        geSend.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/network/packets/INetworkPacket", "sendToAll",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/network/IConnection;[Ljava/lang/Object;)V",
                "zombie/mdc/GameEntityBroadcastGate", "sendToAll"));
        geSend.expectedHits = 1;
        patches.add(geNetwork);
        String craftLogicCls = "zombie/entity/components/crafting/CraftLogic";
        String craftGate = "zombie/entity/components/crafting/MdcCraftSyncGate";
        Patcher.ClassPatch craftLogic = new Patcher.ClassPatch(craftLogicCls);
        Patcher.MethodOps craftUpdate = craftLogic.method("onUpdate",
                "(Lzombie/entity/components/crafting/recipe/CraftRecipeData;)V");
        craftUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                craftLogicCls, "sendCraftLogicSync", "()V", craftGate, "periodicSync"));
        craftUpdate.expectedHits = 1;
        patches.add(craftLogic);
        Patcher.ClassPatch craftSystem = new Patcher.ClassPatch("zombie/entity/components/crafting/CraftLogicSystem");
        Patcher.MethodOps craftStop = craftSystem.method("stop",
                "(L" + craftLogicCls + ";Lzombie/entity/components/crafting/recipe/CraftRecipeData;Z"
                        + "Lzombie/entity/components/resources/ResourceGroup;)V");
        craftStop.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                craftLogicCls, "sendCraftLogicSync", "()V", craftGate, "explicitSync"));
        craftStop.expectedHits = 1;
        patches.add(craftSystem);

        // W46：VehicleCollide 歸還後強制重送授權（docs/patches.md 2bi）。原版授權同步只送與上次不同的差異
        // （ServerVehicleState.shouldSend），client 撞車時又先在本機自設 LocalCollide；申請與歸還在同一幀處理
        // 或申請被他人的歸還蓋回時淨變化為零，伺服器永不糾正，client 每幀送歸還。頭部收 (this, connection)，
        // 歸還包讓該連線對這台車的授權快取失效，下一輪同步必帶授權。
        // W99 同一方法：全方法唯一的 invokevirtual BaseVehicle.authorizationServerCollide(SZ)V（javap offset 18）同形改道
        // MdcUnseatedVehicleWatch.authorizationServerCollide：頭部判定為「申請指名的玩家不屬於送出的連線」不呼叫原版，
        // 「歸還指名的玩家不是這台車的駕駛」改成不指名的歸還（-1, false），其餘原樣呼叫（docs/patches.md 2dg）。
        Patcher.ClassPatch vcPacket = new Patcher.ClassPatch("zombie/network/packets/vehicle/VehicleCollidePacket");
        Patcher.MethodOps vcProcess = vcPacket.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        vcProcess.headCall = new Patcher.HeadCall("zombie/network/packets/vehicle/MdcVehicleCollideResync",
                "onProcessServer",
                "(Lzombie/network/packets/vehicle/VehicleCollidePacket;Lzombie/core/raknet/UdpConnection;)V",
                new int[]{0, 2});
        vcProcess.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle",
                "authorizationServerCollide", "(SZ)V", "zombie/network/packets/vehicle/MdcUnseatedVehicleWatch",
                "authorizationServerCollide"));
        vcProcess.expectedHits = 2;   // headCall 1＋authorizationServerCollide 1
        patches.add(vcPacket);

        // W64：卡進地下的車交回伺服器時抬回地面（docs/patches.md 2ca）。伺服器照單全收駕駛回報的物理高度
        // （VehiclePhysicsPacket.processServer），原版只在從資料庫重新載入時把高度夾回樓層，客戶端物理把車推到地板下後
        // 重登也救不回來。setNetPlayerAuthorization 頭部收 (this, 新授權)，授權從別人交回 Server 時，物理原點比地板低 0.25 m 以上
        // 而且那一格有地板，就抬到停放高度（原版 CarController 生成車輛的算法）、要求送完整更新；翻覆的車低於地板一層以上才處理，
        // 先扶正（保留車頭方向）再抬回。
        // 掛在 W3-4 既有的 BaseVehicle ClassPatch 上（同一 class 只能有一個 ClassPatch）。-Dmdc.vehicleSinkRestore=off。
        Patcher.MethodOps vehAuth = baseVeh.method("setNetPlayerAuthorization",
                "(Lzombie/vehicles/BaseVehicle$Authorization;I)V");
        vehAuth.headCall = new Patcher.HeadCall("zombie/mdc/VehicleSinkRestore", "onSetAuthorization",
                "(Lzombie/vehicles/BaseVehicle;Lzombie/vehicles/BaseVehicle$Authorization;)V", new int[]{0, 1});
        vehAuth.expectedHits = 1;

        // W52：分割畫面與重生的名稱冒用守衛（docs/patches.md 2bp）。ConnectCoopPacket.parse stage 1 採用封包名稱
        // （只擋空字串與在線同名），兩個分支都 setUserName(playerIndex, 名稱)，stage 2 的 receivePlayerConnect 再設成
        // player.username；0 號不看 AllowCoop。頭部收 (this, connection)，唯一 getUTF（stage 1 名稱）改道：0 號改用
        // 連線登入名、1–3 號名稱屬於帳號就回空字串走原版「No username given」拒絕。client 不執行 parse（handlingType=1），
        // 伺服器名稱由 ConnectedPacket 回寫 client 的 player.username，無 desync。-Dmdc.coopNameGuard=observe|off。
        String coopGuard = "zombie/network/packets/connection/MdcCoopNameGuard";
        Patcher.ClassPatch coopPacket = new Patcher.ClassPatch("zombie/network/packets/connection/ConnectCoopPacket");
        Patcher.MethodOps coopParse = coopPacket.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        coopParse.headCall = new Patcher.HeadCall(coopGuard, "begin",
                "(Lzombie/network/packets/connection/ConnectCoopPacket;Lzombie/network/IConnection;)V",
                new int[]{0, 2});
        coopParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/network/ByteBufferReader",
                "getUTF", "()Ljava/lang/String;", coopGuard, "readName"));
        // W131：四行 `coop player=%s username="%s" …`（javap offset 287、321、600、789）的第二個參數都是名字，印進主紀錄與 console 前換成看得見的字
        coopParse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType",
                "println", "(Ljava/lang/String;[Ljava/lang/Object;)V", "zombie/mdc/LogLineGuard", "println"));
        coopParse.expectedHits = 6;   // headCall＋getUTF 改道（stage 1 名稱，javap offset 137）＋四個 println
        patches.add(coopPacket);

        // W53：步行時縮小車輛相關範圍（docs/patches.md 2bq）。client 持有的車＝伺服器 isRelevantTo（1080p ±88 正方形）
        // ∩ client chunk map；改道兩個方法內各自唯一的 isRelevantTo(FF)Z（sendVehicles javap offset 75、
        // processServer offset 83），helper 回原版結果的子集：連線上有人在車內或 connectArea 非 null 照原版，
        // 否則只留圓形 R 內的車。兩處同一判定、不做遲滯。兩個方法都只在伺服器執行（serverUpdate／processServer），
        // client 不自行重算範圍，無 desync。-Dmdc.vehicleRelevancy 預設 observe（只計數），on 才縮；
        // -Dmdc.vehicleRelevancyRadius 預設 64。
        String vehGate = "zombie/mdc/VehicleRelevancyGate";
        Patcher.ClassPatch vehManager = new Patcher.ClassPatch("zombie/vehicles/VehicleManager");
        Patcher.MethodOps vehSend = vehManager.method("sendVehicles", "(Lzombie/core/raknet/UdpConnection;)V");
        vehSend.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection",
                "isRelevantTo", "(FF)Z", vehGate, "sendRelevant"));
        vehSend.expectedHits = 1;
        patches.add(vehManager);
        Patcher.ClassPatch vehRequest = new Patcher.ClassPatch("zombie/network/packets/vehicle/VehicleRequestPacket");
        Patcher.MethodOps vehKeep = vehRequest.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        vehKeep.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection",
                "isRelevantTo", "(FF)Z", vehGate, "keepRelevant"));
        vehKeep.expectedHits = 1;
        patches.add(vehRequest);

        // W66：畜牧區同步修補（docs/patches.md 2cb）。原版任何玩家都能刪任何畜牧區（連同相連的一起刪），伺服器不留紀錄；
        // 每條連線兩端各一個 SyncZonePacket 快取實例，草地再生通知沿用它卻不清畜牧區欄位，玩家畫面與伺服器不一致；
        // 開服讀檔時暫時 id 撞號的畜牧區不進 allZones，下次重啟就消失。
        // 之一（紀錄）：SyncZonePacket.processServer 唯一 sendToClients（javap offset 12，在 removeDesignationZone 之前）
        //   改道 MdcSyncZoneLog：記下誰新增、改名、刪除了哪一塊，刪除時列出接著會連帶刪掉的整組，再照原版轉發。
        //   parse 唯一 DesignationZone.load（offset 32）改道 MdcSyncZoneLog.load 分辨新增或改名。-Dmdc.zoneSyncLog=0|off。
        // 之二（草地再生改送 RegisterZone）：IsoGridSquare.removeGrass 兩個 INetworkPacket.sendToRelative（offset 240
        //   RegisterZone、290 SyncZone）改道 ZoneSyncGuard.sendToRelative，SyncZone 換成 RegisterZone。掛在 W60 的
        //   IsoGridSquare ClassPatch（同一 class 只能有一個 ClassPatch）。-Dmdc.zoneGrassSync=0|off。
        // 之三（載入撞號補回）：IsoMetaGrid.load(ByteBuffer) 唯一 DesignationZone.load（offset 706）改道
        //   ZoneSyncGuard.load，封包路徑經 MdcSyncZoneLog.load 同樣補回。-Dmdc.zoneLoadRepair=0|off。
        String zoneLog = "zombie/network/packets/MdcSyncZoneLog";
        String zoneGuard = "zombie/mdc/ZoneSyncGuard";
        String zoneLoadDesc = "(Ljava/nio/ByteBuffer;I)Lzombie/iso/areas/DesignationZone;";
        Patcher.ClassPatch syncZone = new Patcher.ClassPatch("zombie/network/packets/SyncZonePacket");
        Patcher.MethodOps syncZoneParse = syncZone.method("parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        syncZoneParse.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/iso/areas/DesignationZone",
                "load", zoneLoadDesc, zoneLog, "load"));
        syncZoneParse.expectedHits = 1;
        Patcher.MethodOps syncZoneProcess = syncZone.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        syncZoneProcess.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/network/packets/SyncZonePacket",
                "sendToClients", "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                zoneLog, "sendToClients"));
        syncZoneProcess.expectedHits = 1;
        patches.add(syncZone);
        Patcher.MethodOps grassSync = dropSquare.method("removeGrass", "()Z");
        grassSync.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/network/packets/INetworkPacket",
                "sendToRelative", "(Lzombie/network/PacketTypes$PacketType;FF[Ljava/lang/Object;)V",
                zoneGuard, "sendToRelative"));
        grassSync.expectedHits = 2;
        // ---- W116 同一格超過 8 種檯面高度時 fixPlacedItemRenderOffsets 越界（docs/patches.md 2dx）----
        // 原版把不同的檯面高度寫進 private static final int[8] SURFACE_OFFSETS，第 9 種就 AIOOBE，AddSpecialObject／AddTileObject／
        // RemoveTileObject 的後段（LOS、燈光、碰撞、尋路、IsoRegions、OnTileRemoved）跟著沒跑。唯一的 List.size 改道備好長度 ≥ 物件數的
        // 本執行緒緩衝，7 個 getstatic SURFACE_OFFSETS 換成它，RETURN 前只做觀測。-Dmdc.surfaceOffsetGuard=off 回原版。
        String surfaceGuard = "zombie/mdc/SurfaceOffsetGuard";
        Patcher.MethodOps surfaceOffsets = dropSquare.method("fixPlacedItemRenderOffsets", "()V");
        surfaceOffsets.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I",
                surfaceGuard, "size"));
        surfaceOffsets.fieldGetSwap = new Patcher.FieldGetSwap(Opcodes.GETSTATIC, "zombie/iso/IsoGridSquare",
                "SURFACE_OFFSETS", "[I", surfaceGuard, "offsets");
        surfaceOffsets.tailCall = new Patcher.TailCall(surfaceGuard, "after", "(Lzombie/iso/IsoGridSquare;)V");
        surfaceOffsets.expectedHits = 9;   // javap offset 4 List.size；55、67、87、172、181、192、210 getstatic；RETURN 前 1
        Patcher.ClassPatch metaGrid = new Patcher.ClassPatch("zombie/iso/IsoMetaGrid");
        Patcher.MethodOps metaGridLoad = metaGrid.method("load", "(Ljava/nio/ByteBuffer;)V");
        metaGridLoad.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/iso/areas/DesignationZone",
                "load", zoneLoadDesc, zoneGuard, "load"));
        metaGridLoad.expectedHits = 1;
        // ---- W87 Map= 列了不存在的地圖資料夾時只略過那一項（docs/patches.md 2cv）----
        // CreateStep1 照資料夾在 Map= 的序號建 MapFiles（javap offset 152 iload 4 → MapFiles.<init>，略過的資料夾也佔一號），
        // higherPriority300x300CellExists 卻拿這個號碼索引少了那一項的 IsoLot.MapFiles：排在缺的資料夾後面的地圖比到自己，
        // 建築全被略過（2026-10-31 正式服事故）。唯一 getLotDirectories()（offset 59，下一條 astore_3）同形改道
        // MapFolderGuard.getLotDirectories：伺服器上拿掉不存在的資料夾，並把 GameServer.gameMap（ConnectionDetails.writeGameMap
        // 送給客戶端的就是它）換成剩下的清單。client 路徑查核：client 的 CreateStep1 也照 GameClient.gameMap 算 priority，
        // 收到的清單已沒有缺的那項，原版程式算出同樣結果，不必另做 client 包。-Dmdc.mapFolderGuard=0|off。
        Patcher.MethodOps metaGridCreate = metaGrid.method("CreateStep1", "()V");
        metaGridCreate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoMetaGrid",
                "getLotDirectories", "()Ljava/util/ArrayList;", "zombie/mdc/MapFolderGuard", "getLotDirectories"));
        metaGridCreate.expectedHits = 1;
        patches.add(metaGrid);

        // ---- W70 Bandit Raid 劇情無限迴圈（docs/patches.md 2cf）----
        // randomizeDeadSurvivor 的「size 輪」外層迴圈與內層放屍體迴圈共用 local slot 9（javap offset 756／787／793），
        // 內層跑完計數器回到 2–3，size = min(floor(房間數/10), 10) ≥ 5（50–100 間房）時外層永遠跑不完，主執行緒卡在
        // cell 載入、一直生殭屍和屍體。方法內唯一 Math.floor（offset 682，算 size）1:1 改道 BanditRaidLoopGuard.floor：
        // 大於 4 回 4（40–49 間房原版就會跑完）。-Dmdc.banditRaidLoopGuard=0|off。
        Patcher.ClassPatch banditRaid = new Patcher.ClassPatch(
                "zombie/randomizedWorld/randomizedDeadSurvivor/RDSBanditRaid");
        Patcher.MethodOps banditRaidRandomize = banditRaid.method("randomizeDeadSurvivor", "(Lzombie/iso/BuildingDef;)V");
        banditRaidRandomize.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "java/lang/Math", "floor", "(D)D",
                "zombie/mdc/BanditRaidLoopGuard", "floor"));
        banditRaidRandomize.expectedHits = 1;
        patches.add(banditRaid);

        // ---- W74 尋路執行緒觀測（docs/patches.md 2ci）----
        // PathfindNativeThread 正式服 99–100% CPU、dump 60/60 在 native findPath。純觀測、同形改道到
        // zombie/pathfind/nativeCode/MdcPathfindProbe（同 package 才讀得到 package-private 的請求欄位與任務類別）：
        // updateThread 的 8 個 ConcurrentLinkedQueue.poll（javap offset 7／54／68／96／110／140／154／182，計
        // chunk／格子／載具任務）＋唯一 INVOKESTATIC PathfindNative.update()V（offset 192，輪次邊界與每分鐘一行）；
        // findPath(PathFindRequest) 唯一 PathfindNative.findPath（offset 20，計時、成敗、請求者、排隊時間）；
        // PathRequestTask.execute 唯一 addRequest（offset 11，入隊時間）。回傳值、例外、呼叫次數與順序同原版。
        // -Dmdc.pathfindProbe=0|off 只委派。W81 起 updateThread 的 poll／update 先經 MdcPathfindGate 再到探針。
        // ---- W81 尋路世界變動批次化閘門（docs/patches.md 2cp）----
        // 同一個 ClassPatch：updateThread 的 8 個 poll 與 update 改道到 MdcPathfindGate，它再呼叫 W74 探針。閘門關閉的輪次
        // chunk／格子／載具佇列 poll 回 null（請求佇列直通），每 T ms 開一輪並一次排空 chunk 佇列（不受原版每輪 10 個上限）。
        // -Dmdc.pathfindGateMs=<T>，未設 1000，0|off 只委派探針（與原版逐指令等價）。v2 起關閘從開閘輪結束才起算、長度
        // max(T, 2×開閘輪耗時)；-Dmdc.pathfindGateAdaptive=0|off 回到 v1（從決定開閘起算、長度 T）。
        String pfProbe = "zombie/pathfind/nativeCode/MdcPathfindProbe";
        String pfGate = "zombie/pathfind/nativeCode/MdcPathfindGate";
        String pfNative = "zombie/pathfind/nativeCode/PathfindNative";
        String pfRequest = "Lzombie/pathfind/nativeCode/PathFindRequest;";
        Patcher.ClassPatch pfThread = new Patcher.ClassPatch("zombie/pathfind/nativeCode/PathfindNativeThread");
        Patcher.MethodOps pfUpdate = pfThread.method("updateThread", "()V");
        pfUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/ConcurrentLinkedQueue",
                "poll", "()Ljava/lang/Object;", pfGate, "poll"));
        pfUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, pfNative, "update", "()V", pfGate, "update"));
        pfUpdate.expectedHits = 9;
        Patcher.MethodOps pfFind = pfThread.method("findPath", "(" + pfRequest + ")V");
        pfFind.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, pfNative, "findPath",
                "(" + pfRequest + "Ljava/nio/ByteBuffer;Z)I", pfProbe, "findPath"));
        pfFind.expectedHits = 1;
        patches.add(pfThread);
        Patcher.ClassPatch pfTask = new Patcher.ClassPatch("zombie/pathfind/nativeCode/PathRequestTask");
        Patcher.MethodOps pfExecute = pfTask.method("execute", "()V");
        pfExecute.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/pathfind/nativeCode/PathfindNativeThread",
                "addRequest", "(" + pfRequest + "I)V", pfProbe, "addRequest"));
        pfExecute.expectedHits = 1;
        patches.add(pfTask);

        // ---- W80 回收的殭屍物件清掉上一輪的網路擁有者（docs/patches.md 2co）----
        // reuseZombie 唯一 invokevirtual IsoZombie.resetForReuse()V（javap offset 119，前 aload_1、後 aload_0/aload_1/
        // addToReusable）同形改道 ZombieReuseOwner（receiver 前置）：先呼叫原方法，再清 owner／ownerPlayer、recheck(舊擁有者)
        // 把牠從舊擁有清單拿掉。全 jar 只有這一個 resetForReuse 呼叫點；VirtualZombieManager 原本沒有 ClassPatch。
        // -Dmdc.zombieReuseOwner=0|off 不清（照樣計數）。
        Patcher.ClassPatch vzm = new Patcher.ClassPatch("zombie/VirtualZombieManager");
        Patcher.MethodOps vzmReuse = vzm.method("reuseZombie", "(Lzombie/characters/IsoZombie;)V");
        vzmReuse.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoZombie",
                "resetForReuse", "()V", "zombie/mdc/ZombieReuseOwner", "resetForReuse"));
        vzmReuse.expectedHits = 1;
        patches.add(vzm);

        // ---- W83 伺服器端玩家 LOS 只走視窗內的物件（docs/patches.md 2cr）----
        // updateLOS 內唯一 invokevirtual IsoPlayer.getCell()（javap offset 128）與唯一 invokeinterface Set.iterator()（offset 134，
        // 5→3 bytes，同 W10-C 的 onServerPacket 改道）改道 PlayerLosFilter：getCell 記下待用玩家，iterator 照建原版迭代器，
        // 在伺服器主執行緒、status=BusyInMain 時包成只放行自己、非 IsoMovingObject 與 ServerLOS 視窗內物件的過濾迭代器
        // （原版迴圈不動）。IsoPlayer 原本沒有 ClassPatch。-Dmdc.playerLosFilter=2|observe（預設）／1|on／0|off。
        String losFilter = "zombie/mdc/PlayerLosFilter";
        Patcher.ClassPatch isoPlayer = new Patcher.ClassPatch("zombie/characters/IsoPlayer");
        Patcher.MethodOps playerLos = isoPlayer.method("updateLOS", "()V");
        playerLos.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getCell",
                "()Lzombie/iso/IsoCell;", losFilter, "getCell"));
        playerLos.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator",
                "()Ljava/util/Iterator;", losFilter, "iterator"));
        playerLos.expectedHits = 2;
        // ---- W91 checkIsNearVehicle 只在潛行時跑（docs/patches.md 2cz；併在 W83 的 IsoPlayer ClassPatch）----
        // updateInternal2 兩處 invokevirtual IsoPlayer.checkIsNearVehicle()Z（javap offset 897、1263，前面 aload_0、後面都接 pop，
        // 回傳值沒人用）同形改道 NearVehicleSneakGate：潛行時照原版呼叫，不潛行時 on 直接回 false（原版不潛行時零寫入）。
        // -Dmdc.nearVehicleSneakGate=2|observe（預設）／1|on／0|off。
        Patcher.MethodOps playerNearVehicle = isoPlayer.method("updateInternal2", "()Z");
        playerNearVehicle.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "checkIsNearVehicle",
                "()Z", "zombie/mdc/NearVehicleSneakGate", "checkIsNearVehicle"));
        playerNearVehicle.expectedHits = 2;
        // ---- W94 伺服器跳過動物的 setBodyPartsLastState（docs/patches.md 2dc；併在 W83 的 IsoPlayer ClassPatch）----
        // postupdateInternal 唯一的 invokevirtual BodyDamage.setBodyPartsLastState()V（前面 aload_0→getBodyDamage，後面 return）
        // 同形改道 BodyLastStateGate。42.23 起 Bandages.update 開頭改成 GameClient.client 才回傳，伺服器會讀玩家這份狀態；
        // 唯一呼叫者 IsoGameCharacter.updateBandages 仍排除 IsoAnimal，所以 on 只跳過動物，玩家照原版。
        // -Dmdc.bodyLastStateSkip=2|observe（預設）／1|on／0|off。
        Patcher.MethodOps playerPostupdate = isoPlayer.method("postupdateInternal", "()V");
        playerPostupdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/BodyDamage/BodyDamage",
                "setBodyPartsLastState", "()V", "zombie/mdc/BodyLastStateGate", "setBodyPartsLastState"));
        playerPostupdate.expectedHits = 1;
        // W143 (1)：見上方 ChunkObjectStateRequestPacket 那一段
        Patcher.MethodOps animalDied = isoPlayer.method("onDied", "(Lzombie/characters/IsoGameCharacter;Lzombie/iso/objects/IsoDeadBody;)V");
        animalDied.headCall = new Patcher.HeadCall(corpseResend, "died",
                "(Lzombie/characters/IsoPlayer;Lzombie/iso/objects/IsoDeadBody;)V", new int[]{0, 2});
        animalDied.expectedHits = 1;
        patches.add(isoPlayer);

        // ---- W123 流血沾到衣物的血送回本人與附近玩家（2026-12-13；docs/patches.md 2ef）----
        // BodyDamage.Update() 在客戶端對活著的玩家直接 return，流血加血只在伺服器跑：BodyPart.DamageUpdate() 未包紮流血時
        // 以 Rand.NextBool(Rand.AdjustForFramerate(1000)) 機率呼叫 parentChar.addBlood(part, false, false, true)，但 addBlood
        // 只改伺服器那份、不送外觀封包，本人看不到、下一次送外觀時又被洗掉或由 W115 記 kept blood-=。
        // BodyPart.DamageUpdate()V 唯一的 invokevirtual IsoGameCharacter.addBlood(BloodBodyPartType;ZZZ)V（javap offset 297，
        // 前接 iconst_0, iconst_0, iconst_1，整個 BodyPart class 只有這一個）同形改道 BleedBloodSync.addBlood（receiver 前置）：
        // 照原版加血，伺服器對非動物的 IsoPlayer（onlineId != -1）記下一個 pending 參考；BodyDamage.Update()V 非 god mode 分支
        // 迴圈前唯一的 invokevirtual getNumPartsBleeding()I（javap offset 101，前面 aload_0、後面 iconst_2→imul）同形改道
        // BleedBloodSync.getNumPartsBleeding：補送點之前必經的入口（殭屍、動物、客戶端活人、god mode 在它之前就 return），
        // 先把殘留的 pending 清成 null 再照原版回傳；緊接 DamageUpdate
        // 迴圈後唯一的 invokevirtual calculateOverallHealth()V（javap offset 2153，前面 aload_0、後面 getOverallBodyHealth）同形改道
        // BleedBloodSync.calculateOverallHealth：先取出並清記號，原版健康計算成功後才比對身分呼叫原版 syncVisuals()
        // （同一次 Update 多部位加血只送一次，全服每秒上限與 W122 共用）。-Dmdc.bleedBloodSync=0|off 照原版。
        Patcher.ClassPatch bleedPart = new Patcher.ClassPatch("zombie/characters/BodyDamage/BodyPart");
        Patcher.MethodOps bleedAdd = bleedPart.method("DamageUpdate", "()V");
        bleedAdd.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoGameCharacter", "addBlood",
                "(Lzombie/characterTextures/BloodBodyPartType;ZZZ)V", "zombie/mdc/BleedBloodSync", "addBlood"));
        bleedAdd.expectedHits = 1;
        patches.add(bleedPart);
        Patcher.ClassPatch bleedBody = new Patcher.ClassPatch("zombie/characters/BodyDamage/BodyDamage");
        Patcher.MethodOps bleedFlush = bleedBody.method("Update", "()V");
        bleedFlush.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/BodyDamage/BodyDamage",
                "getNumPartsBleeding", "()I", "zombie/mdc/BleedBloodSync", "getNumPartsBleeding"));
        bleedFlush.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/BodyDamage/BodyDamage",
                "calculateOverallHealth", "()V", "zombie/mdc/BleedBloodSync", "calculateOverallHealth"));
        bleedFlush.expectedHits = 2;
        patches.add(bleedBody);

        // ---- W85 只把動物附近的載具送進 native 尋路（docs/patches.md 2ct；BaseVehicle 三個方法併在上面 W3-4 的 ClassPatch）----
        // PathfindNative 原本沒有 ClassPatch。checkUseNativeCode 啟動迴圈唯一的 this.addVehicle（offset 228）與 updateMain 唯一的
        // IsoCell.getVehicles()（offset 42，主執行緒範圍更新器，回傳原版同一個 Set）改道 MdcPathfindVehicleScope。
        // -Dmdc.pathfindVehicleScope=2|observe（預設）／1|on／0|off；-Dmdc.pathfindVehicleScopeR（格，預設 64）。
        Patcher.ClassPatch pfNativePatch = new Patcher.ClassPatch(scopeNative);
        Patcher.MethodOps pfCheck = pfNativePatch.method("checkUseNativeCode", "()V");
        pfCheck.redirects.add(scopeAdd);
        pfCheck.expectedHits = 1;
        Patcher.MethodOps pfMain = pfNativePatch.method("updateMain", "()V");
        pfMain.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "getVehicles",
                "()Ljava/util/Set;", vehScope, "getVehicles"));
        pfMain.expectedHits = 1;
        patches.add(pfNativePatch);

        // ---- W89 閒置車降頻（docs/patches.md 2cx）----
        // startFrame 唯一的 invokevirtual MovingObjectUpdateSchedulerUpdateBucket.add(IsoMovingObject)（javap offset 132，前面
        // getUpdateOrderIndex→aaload→aload_3，後面 goto 50）同形改道 IdleVehicleThrottle.add（receiver 前置）：伺服器主執行緒上閒置的車
        // 每 N 幀才放進 bucket，preupdate／frameStep／update／postupdate 一起跳過（postupdate 走同一個 bucket）。MovingObjectUpdateScheduler
        // 原本沒有 ClassPatch。-Dmdc.idleVehicleThrottle=2|observe（預設）／1|on／0|off；-Dmdc.idleVehicleThrottleN（2 的次方，預設 8）。
        Patcher.ClassPatch scheduler = new Patcher.ClassPatch("zombie/MovingObjectUpdateScheduler");
        Patcher.MethodOps startFrame = scheduler.method("startFrame", "()V");
        startFrame.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/MovingObjectUpdateSchedulerUpdateBucket", "add",
                "(Lzombie/iso/IsoMovingObject;)V", "zombie/mdc/IdleVehicleThrottle", "add"));
        startFrame.expectedHits = 1;
        patches.add(scheduler);

        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W90 車輛聲音網路相關性預篩（docs/patches.md 2cy）。
        // 42.23 在 zombie.vehicleNetworkSound.server.Manager 新增 activeVehicles（TObjectIntHashMap）與 initActiveVehicles()：
        // 每輪 update() 先掃一次全細胞車輛算出聲音半徑（calculateVehicleSoundRadius）、只留 radius > 0 且 vehicleId != -1 者，
        // getVehiclesRelevantToConnection 只走 activeVehicles 並呼叫 Connection.isRelevant(BaseVehicle, float)。
        // 復活：git checkout b217c7f -- patcher/game/zombie/vehicleNetworkSound/server/MdcVehicleSoundPrefilter.java patcher/tests/vehicle-sound-prefilter

        // ---- W95 F1 液體容器探針（docs/patches.md 2dd）＋ W111 沒下雨時跳過集雨容器（2ds）----
        // updateSimulation 唯一的 invokevirtual EntityBucket.getEntities()（javap offset 19，前面 aload_0→getfield fluidContainerEntities，
        // 後面 astore_2）同形改道 W111 MdcFluidDrySkip.entities：它先照原樣呼叫 W95 MdcAnimalProbes.fluidEntities（探針不變），
        // 乾燥幀 on 時只回「快取髒或含 Petrol」的成員。三個 RETURN（offset 6／30／119）前 TailCall afterLoop 量迴圈耗時。
        // -Dmdc.fluidDrySkip 0|off/1|on/2|observe（預設）；探針仍用 -Dmdc.animalProbes。
        String drySkip = "zombie/entity/MdcFluidDrySkip";
        Patcher.ClassPatch fluidSystem = new Patcher.ClassPatch("zombie/entity/components/fluids/FluidContainerUpdateSystem");
        Patcher.MethodOps fluidUpdate = fluidSystem.method("updateSimulation", "()V");
        fluidUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/entity/EntityBucket", "getEntities",
                "()Lzombie/entity/util/ImmutableArray;", drySkip, "entities"));
        fluidUpdate.tailCall = new Patcher.TailCall(drySkip, "afterLoop", "(Lzombie/entity/components/fluids/FluidContainerUpdateSystem;)V");
        fluidUpdate.expectedHits = 4;   // 改道 1＋三個 RETURN
        patches.add(fluidSystem);
        // W111：FluidContainer 會設 cacheInvalidated=true 或加流體的七個方法（putfield 普查 6 個＋load 直接 fluids.add）頭部記下 entity。
        Patcher.ClassPatch fluidContainer = new Patcher.ClassPatch("zombie/entity/components/fluids/FluidContainer");
        String fcDesc = "(Lzombie/entity/components/fluids/FluidContainer;)V";
        for (String[] m : new String[][]{{"invalidateColor", "()V"}, {"setCapacity", "(F)V"}, {"adjustAmount", "(F)V"},
                {"adjustSpecificFluidAmount", "(Lzombie/entity/components/fluids/Fluid;F)V"},
                {"addFluid", "(Lzombie/entity/components/fluids/FluidInstance;F)V"},
                {"removeFluid", "(FZLzombie/entity/components/fluids/FluidConsume;)Lzombie/entity/components/fluids/FluidConsume;"},
                {"load", "(Ljava/nio/ByteBuffer;I)V"}}) {
            Patcher.MethodOps touch = fluidContainer.method(m[0], m[1]);
            touch.headCall = new Patcher.HeadCall(drySkip, "touch", fcDesc);
            touch.expectedHits = 1;
        }
        patches.add(fluidContainer);

        // ---- W96 步行瞬移觀測與踢人（docs/patches.md 2de）----
        // AntiCheatSpeed.validate(UdpConnection, INetworkPacket) 頭部 aload_1／aload_2→TeleportWatch.begin：記下送出這包的連線與封包（全 jar 只有
        // validate 呼叫 resetMovable；權限、踢人、log 都用送出的連線，封包的玩家不是這條連線的就記 foreign、不算在那位玩家頭上）。
        // PlayerPacket.resetMovable() 唯一的 invokevirtual NetworkCharacterAI$SpeedChecker.set(FFZLBaseVehicle;)V（javap offset 54，
        // 方法最後一個呼叫、接 return）同形改道 TeleportWatch.set：先讀取樣器的上一個取樣點，原樣呼叫一次原版 set，有新取樣才判斷。
        // GameServer.sendTeleport 唯一的 invokevirtual NetworkPlayerAI.resetSpeedLimiter()（offset 58）改道 TeleportWatch.resetSpeedLimiter：
        // 原樣重設後記伺服器傳送的時間。VehiclePhysicsPacket 自己的 set 不改（只看步行）。AntiCheatSpeed、PlayerPacket 原本都沒有 ClassPatch。
        // -Dmdc.teleportWatch=2|observe（預設）／1|kick／0|off；-Dmdc.teleportWatchSpeed（預設 150）、-Dmdc.teleportWatchGraceSec（預設 60）。
        String tpWatch = "zombie/mdc/TeleportWatch";
        Patcher.ClassPatch antiCheatSpeed = new Patcher.ClassPatch("zombie/network/anticheats/AntiCheatSpeed");
        // 42.23：AntiCheatSpeed.validate 回傳型別改為 Result（原本 String）；頭部仍先呼叫 resetMovable()
        Patcher.MethodOps speedValidate = antiCheatSpeed.method("validate",
                "(Lzombie/core/raknet/UdpConnection;Lzombie/network/packets/INetworkPacket;)Lzombie/network/anticheats/Result;");
        speedValidate.headCall = new Patcher.HeadCall(tpWatch, "begin",
                "(Lzombie/core/raknet/UdpConnection;Lzombie/network/packets/INetworkPacket;)V", new int[]{1, 2});
        speedValidate.expectedHits = 1;
        patches.add(antiCheatSpeed);
        Patcher.ClassPatch playerPacket = new Patcher.ClassPatch("zombie/network/packets/character/PlayerPacket");
        Patcher.MethodOps resetMovable = playerPacket.method("resetMovable", "()V");
        resetMovable.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/NetworkCharacterAI$SpeedChecker",
                "set", "(FFZLzombie/vehicles/BaseVehicle;)V", tpWatch, "set"));
        resetMovable.expectedHits = 1;
        patches.add(playerPacket);
        Patcher.MethodOps sendTeleport = gameServer.method("sendTeleport", "(Lzombie/characters/IsoPlayer;FFF)V");
        sendTeleport.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/characters/NetworkPlayerAI",
                "resetSpeedLimiter", "()V", tpWatch, "resetSpeedLimiter"));
        sendTeleport.expectedHits = 1;

        // ---- W99 沒人開的車被客戶端搬動的觀測（docs/patches.md 2dg）----
        // 車輛物理同步的伺服器端驗證有缺口（細節不在公開檔描述）。VehiclePhysicsPacket.processServer 頭部 aload_0／aload_2→begin 記下封包與連線；
        // 通過授權與時間檢查後第一個呼叫、全方法唯一的 invokevirtual BaseVehicle.setClientForce(F)V（javap offset 56，在 setX 之前）
        // 同形改道 MdcUnseatedVehicleWatch.setClientForce：先讀舊位置、原樣呼叫一次原版，沒有駕駛的車累計搬動超過門檻就記一行。
        // VehicleCollide 申請由 W46 的 helper 轉給同一個 helper 判定，改道掛在 W46 的 vcPacket 上（上面）。VehiclePhysicsPacket 原本沒有 ClassPatch
        // （Reliable／Unreliable 兩個子類別不覆寫 processServer）。物理包只寫 log、不擋。-Dmdc.unseatedVehicleWatch 未設＝enforce（擋兩種申請）／
        // observe|2 只記／0|off；-Dmdc.unseatedVehicleWatchTiles（預設 5 格）。
        String uvWatch = "zombie/network/packets/vehicle/MdcUnseatedVehicleWatch";
        Patcher.ClassPatch vehPhysics = new Patcher.ClassPatch("zombie/network/packets/vehicle/VehiclePhysicsPacket");
        Patcher.MethodOps vehPhysicsProcess = vehPhysics.method("processServer",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        vehPhysicsProcess.headCall = new Patcher.HeadCall(uvWatch, "begin",
                "(Lzombie/network/packets/vehicle/VehiclePhysicsPacket;Lzombie/core/raknet/UdpConnection;)V", new int[]{0, 2});
        vehPhysicsProcess.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle",
                "setClientForce", "(F)V", uvWatch, "setClientForce"));
        vehPhysicsProcess.expectedHits = 2;   // headCall 1＋setClientForce 1
        patches.add(vehPhysics);

        // ---- W120 屍體物品暫存緩衝擴大至 64 KB（2026-12-07；docs/patches.md 2ec）----
        // InventoryItem.<clinit>（offset 16–22）配置 20,000 bytes 的靜態 tempBuffer，超過就讓 storeInByteData 拋
        // BufferOverflowException。在 PUTSTATIC tempBuffer 之前用 FieldPutWrap 換成 65,536 bytes，並在 storeInByteData
        // 唯一 RETURN（offset 174）前加 TailCall 記錄超過 20,006 bytes 的案件。helper 靜態初始化不碰遊戲類別。
        String corpseBuf = "zombie/mdc/CorpseItemBuffer";
        Patcher.ClassPatch invItem = new Patcher.ClassPatch("zombie/inventory/InventoryItem");
        Patcher.MethodOps invClinit = invItem.method("<clinit>", "()V");
        invClinit.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTSTATIC,
                "zombie/inventory/InventoryItem", "tempBuffer", "Ljava/nio/ByteBuffer;",
                corpseBuf, "tempBuffer"));
        invClinit.expectedHits = 1;
        Patcher.MethodOps invStore = invItem.method("storeInByteData", "(Lzombie/iso/IsoObject;)V");
        invStore.tailCall = new Patcher.TailCall(corpseBuf, "afterStore", "(Lzombie/inventory/InventoryItem;)V");
        invStore.expectedHits = 1;
        patches.add(invItem);

        return patches;
    }

    /**
     * Client 端 patch 集合（與 server 部署完全隔離：獨立 build-client.ps1 → dist-client\，
     * 不進 server manifest）。42.20 invisible-entities 調查（「影子/名牌在、3D 模型不見」）
     * 因果鏈第一環：TextureIDAssetManager.waitFileTask 的 50MB 全域 DirectBuffer 硬門檻——
     * 超標時 2–4 條檔案載入執行緒無限 sleep（零 log、無 timeout），貼圖與 mesh 共用管線
     * 全面停擺，此時所有新進視野/剛被 Reset 的實體因全有全無 bake 閘門整隻不畫。
     * javap 證據：waitFileTask()V ＝ invokestatic DirectBufferAllocator.getBytesAllocated()J
     * → ldc2_w 52428800L → lcmp/ifle → sleep(20) 迴圈（方法內兩者各恰一處）。
     */
    public static List<Patcher.ClassPatch> client(boolean lowmem) {
        List<Patcher.ClassPatch> patches = new ArrayList<>();

        // 兩刀都在 waitFileTask 方法範圍內：redirect＝passthrough 觀測（水位/hwm/floor/stall，
        // 節流 log 到 console.txt）；constChange＝門檻 50MB→4GB（v1.2 起；v1.1=1GB）。實測
        // （Tester-A 兩場 log）證明水位地板因 ImageData 解碼例外洩漏單調上升，天花板只買時間；
        // v2.0 起洩漏根治線（下方 MinidoracatTextureLeakGuard 五 hook）落地，天花板轉為
        // 罕見峰值上限。**lowmem 變體（Patcher 顯式 mode `client-lowmem`，出包 v3.0-lowmem）**：
        // ≤8GB RAM 機器（42.20.3 隱形實證玩家：8101MB＋Xmx3G）不適用 4GB 等待門檻（gate 是
        // 配置**前**的水位檢查、非硬上限：多 worker 可同秒通過、單筆配置不受限，native 最壞
        // 用量高於 4GB）——commit charge 預算超載；lowmem 保留觀測與根治線、不做 constChange
        // （根治後水位有回收，50MB sleep 恢復「短暫等待」的 vanilla 設計語意），且 redirect 指向
        // bytesAllocatedObservedLowMem＝effective 門檻 50MB 烘進 helper（橫幅與 stall 分類
        // 都以實際生效值計，事故 log 不說謊——三 lane＋advisory 對抗審查定案）。
        Patcher.ClassPatch tex = new Patcher.ClassPatch("zombie/core/textures/TextureIDAssetManager");
        Patcher.MethodOps wait = tex.method("waitFileTask", "()V");
        wait.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/core/utils/DirectBufferAllocator",
                "getBytesAllocated", "()J", "zombie/mdc/TexturePipelineGuard",
                lowmem ? "bytesAllocatedObservedLowMem" : "bytesAllocatedObserved"));
        if (!lowmem) {
            // 42.23：原版門檻由 50MB（52428800L）調整為 64MB（67108864L）
            wait.consts.add(new Patcher.ConstChange(67108864L, 4294967296L));
        }
        wait.expectedHits = lowmem ? 1 : 2;
        patches.add(tex);

        // ---- W4-2 chunk 請求逾時 8s→15s（42.20.2 歷史，42.20.3 已撤刀）----
        // 當時根因：resendTimedOutRequests 對超過 8000ms 未完成的請求設 flagsWs|=9 →
        // loadReceivedChunks 丟棄已送達整包並重排隊、不通知 server 取消＝livelock
        // （實測 pending 恆＝請求率×8s、141 輪重發、18 分鐘 105MB 全丟棄）。
        // 42.20.3 起 vanilla **整個刪除該方法**（盲等逾時重發由 ChunkNotReady 主動通知
        // 根治）——手術目標不存在，本刀撤除；此段僅留歷史脈絡，無對應 MethodOps。

        // ---- v2.0 貼圖洩漏根治第一波（四路 retention trace＋對抗評審定罪；docs/patches.md 2j）----
        // 主犯 1（40-60%）：ImageData.dispose() 只釋放 data＋mipMaps、完全不碰 frames——
        // APNG 動畫貼圖每幀全尺寸 buffer 永久滯留（零例外零 log、對 mod 集合確定性=110MB 雙機基線）。
        // 主犯 2（20-35%）：getData() 對 data==null 一律配置固定 67108864（64MB）不看實際尺寸；
        // mip-flag APNG 因 getMipMapCount()==0 → getMipMapData(-1) AIOOBE 跳過上傳尾端 dispose，
        // 單發漏 64MB＋mip 鏈＋全幀（=+64/+99MB 大跳）。helper 位於 zombie.core.textures
        // （frames 為 package-private），所有 dispose 過 isDisposed 冪等閘。
        String leakGuard = "zombie/core/textures/MinidoracatTextureLeakGuard";
        Patcher.ClassPatch imgData = new Patcher.ClassPatch("zombie/core/textures/ImageData");
        Patcher.MethodOps disposeM = imgData.method("dispose", "()V");
        disposeM.headCall = new Patcher.HeadCall(leakGuard, "disposeFrames",
                "(Lzombie/core/textures/ImageData;)V");
        disposeM.expectedHits = 1;
        Patcher.MethodOps getDataM = imgData.method("getData", "()Lzombie/core/textures/MipMapLevel;");
        getDataM.headCall = new Patcher.HeadCall(leakGuard, "ensureData",
                "(Lzombie/core/textures/ImageData;)V");
        getDataM.expectedHits = 1;
        Patcher.MethodOps mipCountM = imgData.method("getMipMapCount", "()I");
        mipCountM.headCall = new Patcher.HeadCall(leakGuard, "ensureData",
                "(Lzombie/core/textures/ImageData;)V");
        mipCountM.expectedHits = 1;
        patches.add(imgData);

        // S6 防禦性堵口：freeMemory 原版只斷引用不 dispose（42.20 零呼叫者，footgun 封口）。
        // S4：createSteamAvatar 失敗路徑漏 65536 bytes——redirect 唯一呼叫點到逐語意重實作
        // （成功/例外路徑逐一等價，僅失敗路徑補 dispose）。
        Patcher.ClassPatch texId = new Patcher.ClassPatch("zombie/core/textures/TextureID");
        Patcher.MethodOps freeM = texId.method("freeMemory", "()V");
        freeM.headCall = new Patcher.HeadCall(leakGuard, "onFreeMemory",
                "(Lzombie/core/textures/TextureID;)V");
        freeM.expectedHits = 1;
        Patcher.MethodOps avatarM = texId.method("createSteamAvatar",
                "(J)Lzombie/core/textures/TextureID;");
        avatarM.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/core/textures/ImageData",
                "createSteamAvatar", "(J)Lzombie/core/textures/ImageData;",
                leakGuard, "createSteamAvatarFixed"));
        avatarM.expectedHits = 1;
        patches.add(texId);

        // ---- v3.0 chunk 串流觀測（黑邊事件鑑識；v2.1 三 headCall → 42.20.3 擴充為四）----
        // 四個 headCall 全部 receiver-only：updateMain=心跳＋節流讀態＋STALL 判定，
        // receiveChunkPart/receiveNotRequired=payload 接收計數（更新 lastReceiveNs），
        // receiveChunkNotReady=42.20.3 新協定計數（獨立基準 lastNotReadyNs，不算 payload）。
        // 官方修「Loading Map forever」（pending＋ChunkNotReady）並自承黑邊 additional
        // causes 仍在調查——本觀測線正是抓殘餘原因的工具，錨點逐一重驗健在。
        // 假說 (b)（server 3 次重試放棄）已隨重試機制刪除而失效；(a) 停送 gate（pendingRequests1>20）
        // 42.21 起無條件常態化（largeArea 機制全刪），helper 輸出 sendGate=closed 標示。
        String cso = "zombie/mdc/ChunkStreamObserver";
        String csoDesc = "(Lzombie/iso/WorldStreamer;)V";
        Patcher.ClassPatch streamer = new Patcher.ClassPatch("zombie/iso/WorldStreamer");
        Patcher.MethodOps um = streamer.method("updateMain", "()V");
        um.headCall = new Patcher.HeadCall(cso, "onUpdateMain", csoDesc);
        um.expectedHits = 1;
        Patcher.MethodOps rcp = streamer.method("receiveChunkPart",
                "(Lzombie/core/network/ByteBufferReader;)V");
        rcp.headCall = new Patcher.HeadCall(cso, "onReceiveChunkPart", csoDesc);
        rcp.expectedHits = 1;
        Patcher.MethodOps rnr = streamer.method("receiveNotRequired",
                "(Lzombie/core/network/ByteBufferReader;)V");
        rnr.headCall = new Patcher.HeadCall(cso, "onReceiveNotRequired", csoDesc);
        rnr.expectedHits = 1;
        // 42.20.3 新協定：receiveChunkNotReady(I)V——server 對未生成/超限 chunk 的主動回覆
        // （vanilla 完整生命週期：drain sentRequests→pendingRequests，把 flagsWs&1 與相符
        // requestNumber 的 entry 移出網路緒 pendingRequests 並標 flagsUdp|=16/24；同一物件
        // 仍在 streamer 緒 pendingRequests1，loadReceivedChunks 依 flags 收尾——chunk 仍被
        // 引用時重新入列 chunkRequests1＝延後重排，不需要時歸還池）。
        // 只更新獨立基準 lastNotReadyNs——STALL 維持「30 秒無 payload」語意（生成瓶頸不被
        // 靜音），STALL 行以 notReadyAgoMs 分型（小＝生成端瓶頸、大/-1＝全斷流）。
        Patcher.MethodOps rnrd = streamer.method("receiveChunkNotReady", "(I)V");
        rnrd.headCall = new Patcher.HeadCall(cso, "onReceiveChunkNotReady", csoDesc);
        rnrd.expectedHits = 1;
        // W4-2（逾時 8s→15s）已於 42.20.3 撤刀：vanilla 整個刪除 resendTimedOutRequests
        // （盲等逾時重發由 ChunkNotReady 主動通知根治），手術目標方法不存在。
        patches.add(streamer);

        // ---- 42.21.0 自建房間 XL 樹例外（docs/patches.md 2bl）：2026-11-10 退役 ----
        // 42.22.2 原版 isPlayerInsideARoom 自己補上 getRoom() 的 null 檢查（offset 0–18：isInARoom 為假或
        // getSquare().getRoom() 為 null 就回 false），與 TreeRoomGuard 的結果逐值相同。

        // ---- W54 車輛靜止姿勢跳過（docs/patches.md 2br）----
        // updateAnimationPlayer 是 private、只在 postupdate 被呼叫兩次（車身＋models 迴圈），方法內唯一的
        // AnimationPlayer.Update(F)V（javap offset 44）只會碰到車輛的 player；1:1 改道 VehicleAnimGate.update。
        // 所有 track 都沒在播放、姿勢輸入與上一次完整計算相同且已連續算過兩次才跳過；抽樣比對不一致即本次回原版。
        Patcher.ClassPatch vehicle = new Patcher.ClassPatch("zombie/vehicles/BaseVehicle");
        Patcher.MethodOps vehicleAnim = vehicle.method("updateAnimationPlayer",
                "(Lzombie/core/skinnedmodel/animation/AnimationPlayer;Lzombie/vehicles/VehiclePart;)V");
        vehicleAnim.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/skinnedmodel/animation/AnimationPlayer", "Update", "(F)V",
                "zombie/mdc/VehicleAnimGate", "update"));
        vehicleAnim.expectedHits = 1;

        // ---- W61 車輛被夾回過期 chunk 的瞬移（docs/patches.md 2by）----
        // update() 在車的位置沒有格子時把車夾進 this.chunk 的範圍，條件只看 chunk.refs 非空。chunk 卸載不會清車上的
        // 參照，resetForStore 回收後物件被重用到別處（LoadChunk 排入載入就 refs.add），車被夾到幾十到幾百格外。
        // 夾回區塊內唯一的 setWorldTransform（javap offset 1776）1:1 改道 VehicleClampGuard：原版目標 chunk
        // 已載入、車在它的清單裡、就在車旁邊時照原版；否則改夾進車周圍最近的已載入 chunk，都沒有就留在原地。
        Patcher.MethodOps vehicleUpdate = vehicle.method("update", "()V");
        vehicleUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/vehicles/BaseVehicle", "setWorldTransform", "(Lzombie/core/physics/Transform;)V",
                "zombie/mdc/VehicleClampGuard", "setWorldTransform"));
        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W62 車掛在已卸載 chunk 上時 update 每幀提早結束（docs/patches.md 2bz）。
        // 42.23 的 BaseVehicle.update 開頭在 chunk.refs.isEmpty() 時先清 chunk=null／setCurrent(null)，並只在
        // chunk == null && !isLocalPlayerInVehicle() 時才 removeFromWorld()＋return；IsoChunk.removeFromWorld 亦補清 v.chunk=null。
        // ---- W65 本機模擬的車掉到地板下時拉回地面（docs/patches.md 2ca）----
        // update() 從物理回寫 x、y 並把 z 設成所在樓層後，唯一的 updateTransform()（javap offset 1951）1:1 改道
        // MdcVehicleSinkGuard（放在 zombie.vehicles 才能呼叫 protected 的 updateTransform）：車由本機模擬、原點在樓層地板下
        // 0.25 m 以上且那一格有地板時，先用 setWorldTransform 放回停放高度（翻覆的要低於地板一層以上，先扶正、保留車頭），再照原版呼叫。
        vehicleUpdate.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/vehicles/BaseVehicle", "updateTransform", "()V",
                "zombie/vehicles/MdcVehicleSinkGuard", "updateTransform"));
        vehicleUpdate.expectedHits = 2;   // W61 setWorldTransform 1＋W65 updateTransform 1
        patches.add(vehicle);

        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W108 車在 meta 期間收養零件後門與引擎蓋模型綁著舊零件（docs/patches.md 2dp）。
        // 42.23 的 BaseVehicle.adoptParts 尾段已自行遍歷 this.models 把每個 ModelInfo.part 重綁為 this.parts.getPartById(part.getId())。
        // 復活：git checkout b217c7f -- patcher/game-client/zombie/mdc/VehicleModelRebind.java patcher/tests-client/zombie/mdc/VehicleModelRebindBehaviorTest.java

        // ---- W135 單機的車從背景回來後照明清單仍是舊零件，大燈開關管不到地面的光（docs/patches.md 2er）----
        // 引擎運轉、警笛或警報開著時走遠，車改由 VirtualVehicle 模擬；回來時 BaseVehicle.addToWorld 先跑 createPhysics（照自己的
        // 零件建好 lights），再經 removeFromMeta 的 adoptParts（javap offset 17，全 jar 唯一呼叫點）換上背景那一份零件。
        // 42.23 的 adoptParts 重綁 models、不重建 lights，LightingJNI.checkLights 經 getLightByIndex 讀到的一直是舊零件。
        // 1:1 改道 VehicleLightRebind：先照原版收養，零件真的換了一份才重建 lights。-Dmdc.vehicleLightRebind=off。
        // PZ_Optimization 不換 VirtualVehicle，三個變體都裝。
        Patcher.ClassPatch virtualVehicle = new Patcher.ClassPatch("zombie/vehicles/VirtualVehicle");
        Patcher.MethodOps fromMeta = virtualVehicle.method("removeFromMeta", "(Lzombie/vehicles/BaseVehicle;)V");
        fromMeta.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/vehicles/BaseVehicle", "adoptParts", "(Lzombie/vehicles/VehicleParts;)V",
                "zombie/mdc/VehicleLightRebind", "adoptParts"));
        fromMeta.expectedHits = 1;
        patches.add(virtualVehicle);

        // 退役（2026-12-07，42.23.0-RC2 官方已修）：W63 doRemove 把本機模擬的車的駕駛移到伺服器舊位置（docs/patches.md 2bz）。
        // 42.23 的 VehiclePacket.doRemove 在 square == null 分支開頭先檢查 vehicle.isNetPlayerAuthorization(Local || LocalCollide)
        // 就直接 return false，不再移動駕駛。復活：git checkout b217c7f -- patcher/game-client/zombie/mdc/VehicleOrphanGuard.java patcher/tests-client/zombie/mdc/VehicleOrphanGuardBehaviorTest.java

        // ---- W55 isBoneReparented 快速路徑（docs/patches.md 2bs）----
        // updateMultiTrackBoneTransformsInternal 每根骨頭呼叫一次 isBoneReparented（javap offset 115，全 jar 唯一
        // 呼叫點），原版每次從池配置 Lambda.predicate；reparentedBoneBindings 為空時直接回 false（與原版同值）。
        Patcher.ClassPatch animPlayer = new Patcher.ClassPatch("zombie/core/skinnedmodel/animation/AnimationPlayer");
        Patcher.MethodOps boneLoop = animPlayer.method("updateMultiTrackBoneTransformsInternal", "(F)V");
        boneLoop.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/core/skinnedmodel/animation/AnimationPlayer", "isBoneReparented", "(I)Z",
                "zombie/mdc/BoneReparentFastPath", "isBoneReparented"));
        boneLoop.expectedHits = 1;
        patches.add(animPlayer);

        // ---- W100 沒有模型名稱的武器類物品讓畫地上物品的程式 NPE（docs/patches.md 2dh）----
        // itemHasModel 對沒有 WorldStaticModel 的 HandWeapon 查 getModelScript(item.getStaticModel())（javap offset 130），
        // StaticModel 與 WeaponSprite 都沒設時名稱是 null，ScriptBucketCollection.getScript 對它呼叫 contains 就 NPE。
        // 方法內兩個 getModelScript（offset 23 的名稱已先過 isNullOrEmpty）1:1 改道 ItemModelNullGuard：名稱是 null 回 null，其餘照原版。
        Patcher.ClassPatch itemModel = new Patcher.ClassPatch("zombie/core/skinnedmodel/model/ItemModelRenderer");
        Patcher.MethodOps hasModel = itemModel.method("itemHasModel", "(Lzombie/inventory/InventoryItem;)Z");
        hasModel.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/scripting/ScriptManager", "getModelScript", "(Ljava/lang/String;)Lzombie/scripting/objects/ModelScript;",
                "zombie/mdc/ItemModelNullGuard", "getModelScript"));
        hasModel.expectedHits = 2;
        patches.add(itemModel);

        // ---- W101 沒有模型名稱的武器拿在手上每幀 NPE（docs/patches.md 2di）----
        // addEquippedModelInstance 開頭 Type.tryCastTo(item, HandWeapon.class)（javap offset 4，方法內唯一）成立時，把
        // weapon.getStaticModel() 直接交給 addStatic → addStaticForcedTex，第一個指令 ScriptManager.getItemName(null) 就 NPE；
        // 例外一路丟到 GameWindow.frameStep，角色留在待重設清單裡，下一幀再來。1:1 改道 ItemModelNullGuard.tryCastTo：
        // 沒有模型名稱的武器回 null，原版走非武器分支（那裡每條路都先檢查名稱），其餘回原值。
        Patcher.ClassPatch modelManager = new Patcher.ClassPatch("zombie/core/skinnedmodel/ModelManager");
        Patcher.MethodOps equipped = modelManager.method("addEquippedModelInstance",
                "(Lzombie/characters/IsoGameCharacter;Lzombie/core/skinnedmodel/ModelManager$ModelSlot;Lzombie/inventory/InventoryItem;"
                        + "Ljava/lang/String;Lzombie/scripting/objects/ItemReplacement;Z)Lzombie/core/skinnedmodel/model/ModelInstance;");
        equipped.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/util/Type", "tryCastTo", "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;",
                "zombie/mdc/ItemModelNullGuard", "tryCastTo"));
        equipped.expectedHits = 1;
        patches.add(modelManager);

        // 格子在 World Streamer 執行緒反序列化時就綁上 IsoRoom；主執行緒接手前若 clientProcessBuildings 重建了
        // 這一帶的自建建築，舊 IsoRoom 被 clear()（def=null），updateSquares 又只重綁 ChunkMap 裡的 chunk，
        // loadInMainThread 的 IsoLightSwitch.chunkLoaded（javap offset 1863）讀 def.objects 即 NPE → 斷線。
        // 1:1 改道 StaleRoomGuard.chunkLoaded：沒有指向已清空房間的格子時直接呼叫原版；有的話先對這個 chunk
        // 補跑原版 updateSquares 的兩段逐格 lambda 與 chunk 收尾，再呼叫原版。
        Patcher.ClassPatch chunk = new Patcher.ClassPatch("zombie/iso/IsoChunk");
        Patcher.MethodOps mainLoad = chunk.method("loadInMainThread", "()V");
        mainLoad.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/iso/objects/IsoLightSwitch",
                "chunkLoaded", "(Lzombie/iso/IsoChunk;)V", "zombie/mdc/StaleRoomGuard", "chunkLoaded"));
        mainLoad.expectedHits = 1;

        // ---- W68 metagrid 房間表鎖（docs/patches.md 2cd）----
        // World Streamer 反序列化 chunk 時經 IsoChunk.getRoom → IsoMetaGrid.getRoomByID 往 IsoMetaCell.isoRooms／isoBuildings
        // （一般 HashMap）補房間；主執行緒 clientProcessBuildings 同時在 recalculateBuildingAndRoomIDs 複製、清空、重填同樣兩張表，
        // 複製出 null（NPE "isoRoom" is null）或多一筆（AIOOBE）→ 斷線。jar 內全部 5 個 getRoomByID 呼叫點與 DataRoot 對
        // clientProcessBuildings 的唯一呼叫 1:1 改道 MetaGridLock，同一把鎖互斥；原版方法照常各呼叫一次。
        String gridLock = "zombie/mdc/MetaGridLock";
        String roomByIdDesc = "(J)Lzombie/iso/areas/IsoRoom;";
        Patcher.Site roomById = new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoMetaGrid", "getRoomByID",
                roomByIdDesc, gridLock, "getRoomByID");
        Patcher.MethodOps chunkRoom = chunk.method("getRoom", roomByIdDesc);   // setRoomID（streamer 反序列化、updateSquares）
        chunkRoom.redirects.add(roomById);
        chunkRoom.expectedHits = 1;
        patches.add(chunk);
        Patcher.ClassPatch roomDef = new Patcher.ClassPatch("zombie/iso/RoomDef");
        Patcher.MethodOps isoRoom = roomDef.method("getIsoRoom", "()Lzombie/iso/areas/IsoRoom;");   // doLoadGridsquare 等主執行緒
        isoRoom.redirects.add(roomById);
        isoRoom.expectedHits = 1;
        patches.add(roomDef);
        Patcher.ClassPatch isoBuilding = new Patcher.ClassPatch("zombie/iso/areas/IsoBuilding");
        Patcher.MethodOps createFrom = isoBuilding.method("CreateFrom",
                "(Lzombie/iso/BuildingDef;Lzombie/iso/IsoMetaCell;)V");   // 只在 getRoomByID 內（重入）
        createFrom.redirects.add(roomById);
        createFrom.expectedHits = 1;
        patches.add(isoBuilding);
        Patcher.ClassPatch cutaways = new Patcher.ClassPatch("zombie/iso/fboRenderChunk/FBORenderCutaways");
        Patcher.MethodOps collapse = cutaways.method("CalculateBuildingsToCollapse", "()Z");
        collapse.redirects.add(roomById);
        collapse.expectedHits = 1;
        patches.add(cutaways);
        Patcher.ClassPatch metaGridPacket = new Patcher.ClassPatch("zombie/network/packets/MetaGridPacket");
        Patcher.MethodOps lightsPacket = metaGridPacket.method("processClient", "(Lzombie/core/raknet/UdpConnection;)V");
        lightsPacket.redirects.add(roomById);
        lightsPacket.expectedHits = 1;
        patches.add(metaGridPacket);
        Patcher.ClassPatch dataRoot = new Patcher.ClassPatch("zombie/iso/areas/isoregion/data/DataRoot");
        Patcher.MethodOps rebuild = dataRoot.method("clientProcessBuildings", "()V");
        rebuild.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL,
                "zombie/iso/areas/isoregion/metagrid/WorldRegionToMetaGrid", "clientProcessBuildings",
                "(Ljava/util/ArrayList;)V", gridLock, "clientProcessBuildings"));
        rebuild.expectedHits = 1;
        patches.add(dataRoot);

        // ---- W117 地圖分享標記的查詢記憶（docs/patches.md 2dy）----
        // 原版 SymbolsRenderData.renderMain 每畫一次小地圖或世界地圖，對每則標記呼叫 isSymbolVisible→isVisible；分享給陣營或
        // 安全屋的標記每則呼叫 getPlayerFaction／hasSafehouse 各 1 或 3 次，每次從頭掃全部陣營與安全屋。renderMain 方法頭
        // headCall MapSymbolMemo.enter（換世代），javap offset 89 的 isSymbolVisible 同形改道（helper 照抄尺寸門檻、在 try/finally
        // 範圍內呼叫原版 isVisible）；isVisible 內 6 個查詢同形改道：範圍內同一次 renderMain 同名只查一次，範圍外照原版。
        // offset 101 的 isOnScreen 不動，求值順序與原版相同。-Dmdc.mapSymbolMemo=on|verify|off。PZ_Optimization 不換這兩個 class，
        // 相容版也裝。
        String symbolMemo = "zombie/mdc/MapSymbolMemo";
        String symbolPkg = "zombie/worldMap/symbols/";
        Patcher.ClassPatch symbolsRender = new Patcher.ClassPatch(symbolPkg + "SymbolsRenderData");
        Patcher.MethodOps renderMain = symbolsRender.method("renderMain", "(Lzombie/worldMap/UIWorldMap;L" + symbolPkg
                + "WorldMapSymbols;L" + symbolPkg + "SymbolsLayoutData;Lzombie/worldMap/styles/WorldMapStyle;)V");
        renderMain.headCall = new Patcher.HeadCall(symbolMemo, "enter", "(L" + symbolPkg + "SymbolsRenderData;)V");
        renderMain.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, symbolPkg + "WorldMapSymbols", "isSymbolVisible",
                "(Lzombie/worldMap/UIWorldMap;L" + symbolPkg + "WorldMapBaseSymbol;)Z", symbolMemo, "isSymbolVisible"));
        renderMain.expectedHits = 2;   // head 1＋offset 89 的 isSymbolVisible 1
        patches.add(symbolsRender);
        Patcher.ClassPatch baseSymbol = new Patcher.ClassPatch(symbolPkg + "WorldMapBaseSymbol");
        Patcher.MethodOps symbolVisible = baseSymbol.method("isVisible", "(Lzombie/worldMap/UIWorldMap;)Z");
        symbolVisible.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/characters/Faction", "getPlayerFaction",
                "(Ljava/lang/String;)Lzombie/characters/Faction;", symbolMemo, "getPlayerFaction"));
        symbolVisible.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/iso/areas/SafeHouse", "hasSafehouse",
                "(Ljava/lang/String;)Lzombie/iso/areas/SafeHouse;", symbolMemo, "hasSafehouse"));
        symbolVisible.expectedHits = 6;   // javap offset 109、118、128 getPlayerFaction；149、158、168 hasSafehouse
        patches.add(baseSymbol);

        // ---- W84 鄰居 chunk 血跡的位置索引（docs/patches.md 2cs）----
        // renderOneLevel 每畫一個 chunk 的一層，對 8 個鄰居各呼叫一次 renderOneLevel_Blood(IsoChunk,IIIII)：鄰居的
        // floorBloodSplatsFade 與 floorBloodSplats 整份逐筆掃過，只留下本 chunk 外擴 1 格內的。IsoChunk 兩個建構子在
        // PUTFIELD 這兩個欄位之前包成多記結構變動、帶方向索引的子類（FieldPutWrap，掛在 W57／W68 的 IsoChunk ClassPatch）；
        // 6 參數方法頭 headCall BloodSplatIndex.enter(chunk, minX, minY, maxX, maxY)，方法內 6 個 ArrayList.get、3 個
        // ArrayList.size、BoundedQueue.size／get 各 1 同形改道：鄰居呼叫時這兩份清單只走那一邊的候選（原版判斷照樣逐筆再做），
        // 其餘照原版。-Dmdc.bloodSplatIndex=on|verify|off。PZ_Optimization 也換 FBORenderCell 與 IsoChunk，相容版不裝。
        String bloodIndex = "zombie/mdc/BloodSplatIndex";
        for (String ctorDesc : new String[]{"(Lzombie/iso/IsoCell;)V", "(Lzombie/iso/WorldReuserThread;)V"}) {
            Patcher.MethodOps ctor = chunk.method("<init>", ctorDesc);
            ctor.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTFIELD, "zombie/iso/IsoChunk", "floorBloodSplats",
                    "Lzombie/core/utils/BoundedQueue;", bloodIndex, "wrapQueue"));
            ctor.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTFIELD, "zombie/iso/IsoChunk", "floorBloodSplatsFade",
                    "Ljava/util/ArrayList;", bloodIndex, "wrapFade"));
            ctor.expectedHits = 2;
        }
        Patcher.ClassPatch fboCell = new Patcher.ClassPatch("zombie/iso/fboRenderChunk/FBORenderCell");
        Patcher.MethodOps blood = fboCell.method("renderOneLevel_Blood", "(Lzombie/iso/IsoChunk;IIIII)V");
        blood.headCall = new Patcher.HeadCall(bloodIndex, "enter", "(Lzombie/iso/IsoChunk;IIII)V", new int[]{1, 3, 4, 5, 6});
        blood.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "size", "()I",
                bloodIndex, "listSize"));
        blood.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "get", "(I)Ljava/lang/Object;",
                bloodIndex, "listGet"));
        blood.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/utils/BoundedQueue", "size", "()I",
                bloodIndex, "queueSize"));
        blood.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/core/utils/BoundedQueue", "get",
                "(I)Ljava/lang/Object;", bloodIndex, "queueGet"));
        blood.expectedHits = 12;   // head 1＋ArrayList.get 6＋ArrayList.size 3＋BoundedQueue.size 1＋BoundedQueue.get 1
        patches.add(fboCell);

        // ---- W116 同一格超過 8 種檯面高度時 fixPlacedItemRenderOffsets 越界（docs/patches.md 2dx；與伺服器同一刀）----
        // 客戶端收到伺服器的移除（RemoveTileObject）、自己放東西時都會走到。PZ_Optimization 也換 IsoGridSquare，相容版不裝。
        String surfaceGuard = "zombie/mdc/SurfaceOffsetGuard";
        Patcher.ClassPatch gridSquare = new Patcher.ClassPatch("zombie/iso/IsoGridSquare");
        Patcher.MethodOps surfaceOffsets = gridSquare.method("fixPlacedItemRenderOffsets", "()V");
        surfaceOffsets.redirects.add(new Patcher.Site(Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I",
                surfaceGuard, "size"));
        surfaceOffsets.fieldGetSwap = new Patcher.FieldGetSwap(Opcodes.GETSTATIC, "zombie/iso/IsoGridSquare",
                "SURFACE_OFFSETS", "[I", surfaceGuard, "offsets");
        surfaceOffsets.tailCall = new Patcher.TailCall(surfaceGuard, "after", "(Lzombie/iso/IsoGridSquare;)V");
        surfaceOffsets.expectedHits = 9;   // javap offset 4 List.size；55、67、87、172、181、192、210 getstatic；RETURN 前 1
        patches.add(gridSquare);

        // ---- W120 屍體物品暫存緩衝擴大至 64 KB（docs/patches.md 2ec；與伺服器同一刀）----
        // InventoryItem.<clinit>（offset 16–22）配置 20,000 bytes 的靜態 tempBuffer，超過就讓 storeInByteData 拋
        // BufferOverflowException。在 PUTSTATIC tempBuffer 之前用 FieldPutWrap 換成 65,536 bytes，並在 storeInByteData
        // 唯一 RETURN（offset 174）前加 TailCall 記錄超過 20,006 bytes 的案件。-Dmdc.corpseItemBuffer=off。
        // 42.22 版的 PZ_Optimization 不換 InventoryItem，相容版也裝（2026-12-18 起的版本會改寫它，見 clientCompat）。
        String corpseBuf = "zombie/mdc/CorpseItemBuffer";
        Patcher.ClassPatch invItem = new Patcher.ClassPatch("zombie/inventory/InventoryItem");
        Patcher.MethodOps invClinit = invItem.method("<clinit>", "()V");
        invClinit.fieldPutWraps.add(new Patcher.FieldPutWrap(Opcodes.PUTSTATIC,
                "zombie/inventory/InventoryItem", "tempBuffer", "Ljava/nio/ByteBuffer;",
                corpseBuf, "tempBuffer"));
        invClinit.expectedHits = 1;
        Patcher.MethodOps invStore = invItem.method("storeInByteData", "(Lzombie/iso/IsoObject;)V");
        invStore.tailCall = new Patcher.TailCall(corpseBuf, "afterStore", "(Lzombie/inventory/InventoryItem;)V");
        invStore.expectedHits = 1;
        patches.add(invItem);

        // ---- W124 非玩家角色放下手上物品時送出殘留的 Equip（docs/patches.md 2eg）----
        // tryPerformDropHeldItem 在 GameClient.client && isLocal() 時以 this 送 Equip（javap offset 24–35，方法內唯一的
        // INetworkPacket.send，介面靜態方法）；本機控制的殭屍走到時 EquipPacket.setData 拒收，送出的是連線快取裡那個 Equip
        // 物件的殘值（先前收送留下的玩家編號、本機玩家上次設的手持物 ID）。同形改道 HeldItemEquipGuard.send：只放行 setData
        // 會接受的單一 IsoPlayer。
        // PZ_Optimization 也換 IsoGameCharacter，相容版不裝。-Dmdc.heldItemEquipGuard=off。
        Patcher.ClassPatch character = new Patcher.ClassPatch("zombie/characters/IsoGameCharacter");
        Patcher.MethodOps dropHeld = character.method("tryPerformDropHeldItem", "(Ljava/util/function/Predicate;)Z");
        dropHeld.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/network/packets/INetworkPacket", "send",
                "(Lzombie/network/PacketTypes$PacketType;[Ljava/lang/Object;)V", "zombie/mdc/HeldItemEquipGuard", "send"));
        dropHeld.expectedHits = 1;
        patches.add(character);

        // ---- W126 車燈編號每台只留 10 個，超過 10 顆的車會撞到下一台車的大燈（docs/patches.md 2ej）----
        // checkLights 給每顆車燈的光源編號是 4096 + vehicleId * 10 + 序號（javap offset 1543 sipush 4096 → 1546 aload 車 →
        // 1548 getfield vehicleId → 1551 bipush 10 → imul → iadd → iload 序號 → iadd → 1558 checkTorch(VehiclePart,I)），車燈數
        // 沒有上限。改成 100（bipush 同長度）。native 的 updateTorch／removeTorch 把編號當 32 位元整數逐筆比對，不當索引；
        // vehicleId 是 short，最大編號 3,280,895。方法內恰一個 bipush 10，語境由 SmokeCheck 釘住。
        // 只換常數、沒有 helper，所以沒有獨立開關。PZ_Optimization 也換 LightingJNI，相容版不裝。
        // shortcut: 一台車超過 100 顆燈時仍會撞號，出現這種車再改成逐燈配號。
        Patcher.ClassPatch lighting = new Patcher.ClassPatch("zombie/iso/LightingJNI");
        Patcher.MethodOps checkLights = lighting.method("checkLights", "()V");
        checkLights.consts.add(new Patcher.ConstChange(10, 100));
        checkLights.expectedHits = 1;
        patches.add(lighting);

        // ---- W150 角色沾血後重新合成貼圖，舊的那張沒還（docs/patches.md 2fg）----
        // SmartTexture.calculate() 把 TextureCombiner.combine 的新圖直接寫進 result（javap offset 17 → 20，方法內唯一的 PUTFIELD），
        // 舊圖沒有人還，每重新合成一次就多占一張。PUTFIELD 同形改道 SmartTextureReturn.replace：先寫新圖，再把舊圖還給
        // TextureCombiner 的池子（combine 已經返回，池子不會把它拿去畫這一張）。destroy() 還完圖後 result 照樣指著那張，
        // 同一個物件再合成就會再還一次，所以它唯一的 clear()（offset 18）改道 clearAfterDestroy：先把 result 設成 null 再清命令。
        // PZ_Optimization 整個換掉 TextureCombiner（圖要還進去的池子），相容版不裝。-Dmdc.smartTextureReturn=on|verify|off。
        String smartCls = "zombie/core/textures/SmartTexture";
        String smartReturn = "zombie/mdc/SmartTextureReturn";
        Patcher.ClassPatch smartTexture = new Patcher.ClassPatch(smartCls);
        Patcher.MethodOps calculate = smartTexture.method("calculate", "()V");
        calculate.fieldPutRedirects.add(new Patcher.FieldPutRedirect(smartCls, "result", "Lzombie/core/textures/Texture;",
                smartReturn, "replace"));
        calculate.expectedHits = 1;
        Patcher.MethodOps smartDestroy = smartTexture.method("destroy", "()V");
        smartDestroy.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, smartCls, "clear", "()V", smartReturn, "clearAfterDestroy"));
        smartDestroy.expectedHits = 1;
        patches.add(smartTexture);

        return patches;
    }

    /**
     * client-fixes-compat：client() 裡不碰 42.22 版 PZ_Optimization 所換 class 的幾刀——BaseVehicle（W54、W61、W65）、VirtualVehicle（W135）、
     * SymbolsRenderData 與 WorldMapBaseSymbol（W117）、InventoryItem（W120）。2026-12-18 起的 PZ_Optimization 也換 BaseVehicle、
     * InventoryItem 與 clientCore 的 Core，那些版本裝不上相容版，由安裝器核對後拒裝。它也換的貼圖三個 class、WorldStreamer、AnimationPlayer（W55）、
     * IsoChunk、RoomDef、FBORenderCutaways（W57、W68）、FBORenderCell（W84，另含 IsoChunk 建構子）、IsoGridSquare（W116）、IsoGameCharacter（W124）與 LightingJNI（W126）不裝；SmartTexture（W150）它沒換，但換了圖要還進去的 TextureCombiner，也不裝；W68 要鎖住全部呼叫點，所以 IsoBuilding、DataRoot、MetaGridPacket
     * 也不裝。ClassPatch 直接取自 client(false)，手術與完整版逐位相同。
     */
    public static List<Patcher.ClassPatch> clientCompat() {
        List<String> compat = List.of("zombie/vehicles/BaseVehicle", "zombie/vehicles/VirtualVehicle",
                "zombie/worldMap/symbols/SymbolsRenderData",
                "zombie/worldMap/symbols/WorldMapBaseSymbol", "zombie/inventory/InventoryItem");
        return client(false).stream().filter(p -> compat.contains(p.internalName)).toList();
    }

    /** 所有自家 client 模組共用的 Lua bridge、重置與啟動狀態顯示。 */
    public static List<Patcher.ClassPatch> clientCore() {
        List<Patcher.ClassPatch> patches = new ArrayList<>();
        String runtime = "zombie/mdc/MdcPatchRuntime";
        Patcher.ClassPatch exposer = new Patcher.ClassPatch("zombie/Lua/LuaManager$Exposer");
        Patcher.MethodOps expose = exposer.method("exposeAll", "()V");
        expose.tailCall = new Patcher.TailCall(runtime, "register",
                "(Lzombie/Lua/LuaManager$Exposer;)V");
        expose.expectedHits = 1;
        patches.add(exposer);

        Patcher.ClassPatch core = new Patcher.ClassPatch("zombie/core/Core");
        Patcher.MethodOps reset = core.method("ResetLua", "(Ljava/lang/String;Ljava/lang/String;)V");
        reset.headCall = new Patcher.HeadCall(runtime, "onLuaReset", "(Lzombie/core/Core;)V");
        reset.expectedHits = 1;
        Patcher.MethodOps render = core.method("EndFrameUI", "()V");
        render.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC,
                "zombie/core/logger/ExceptionLogger", "render", "()V", runtime, "renderEndFrameUI"));
        render.expectedHits = 1;
        patches.add(core);
        return patches;
    }

    /** 客戶端分析器：Lua 入口之外，再把 GameWindow.frameStep 開頭唯一的 FPSTracking.frameStep 同形改道來記幀界。伺服器變體不帶 GameWindow。 */
    public static List<Patcher.ClassPatch> clientProfiler() {
        Patcher.ClassPatch window = new Patcher.ClassPatch("zombie/GameWindow");
        Patcher.MethodOps frame = window.method("frameStep", "()V");
        frame.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "zombie/FPSTracking", "frameStep", "()J",
                "zombie/mdc/MdcProfilerHooks", "frameStep"));
        frame.expectedHits = 1;
        return List.of(luaEntries(), window);
    }

    /**
     * 客戶端與伺服器分析器共用的 Lua 入口採樣。只改 Java→VM 的單一層，避開 protectedCall[]→pcall[] 的包裝層重複計時。
     * 15 個逐方法命中點；不改 Lua VM 的 OP_CALL，也不改外部數百個 caller。
     */
    static Patcher.ClassPatch luaEntries() {
        Patcher.ClassPatch caller = new Patcher.ClassPatch("se/krka/kahlua/integration/LuaCaller");
        String thread = "Lse/krka/kahlua/vm/KahluaThread;";
        String object = "Ljava/lang/Object;";
        String array = "[Ljava/lang/Object;";
        String bool = "Ljava/lang/Boolean;";
        luaBridgeSite(caller, "pcall", "(" + thread + object + array + ")" + array,
                "pcall", "(" + object + array + ")" + array);
        luaBridgeSite(caller, "pcall", "(" + thread + object + object + ")" + array,
                "pcall", "(" + object + array + ")" + array);
        for (int count = 1; count <= 3; count++) {
            String args = object.repeat(count);
            String outer = "(" + thread + object + args + ")";
            String inner = "(" + object + args + ")";
            luaBridgeSite(caller, "pcallvoid", outer + "V", "pcallvoid", inner + "V");
            luaBridgeSite(caller, "protectedCallVoid", outer + "V", "pcallvoid", inner + "V");
            luaBridgeSite(caller, "protectedCallBoolean", outer + bool, "pcallBoolean", inner + bool);
            if (count > 1) {
                luaBridgeSite(caller, "pcallBoolean", outer + bool, "pcallBoolean", inner + bool);
            }
        }
        luaBridgeSite(caller, "pcallvoid", "(" + thread + object + array + ")V",
                "pcallvoid", "(" + object + array + ")V");
        luaBridgeSite(caller, "pcallBoolean", "(" + thread + object + array + ")" + bool,
                "pcallBoolean", "(" + object + array + ")" + bool);
        return caller;
    }

    /**
     * 伺服器分析器測試變體（build-server-profiler.ps1，不是正式包）：all() 的全部手術，GameServer 那個 ClassPatch 再加
     * mdcprofile 指令的改道，加上 luaEntries() 的 LuaCaller 15 站。
     * 同一個 class 只能有一個 ClassPatch，所以掛在 all() 既有的 GameServer 上；不套 clientCore（伺服器不註冊 Lua bridge）。
     */
    public static List<Patcher.ClassPatch> serverProfiler() {
        List<Patcher.ClassPatch> patches = new ArrayList<>(all());
        profileCommand(patches.stream().filter(p -> p.internalName.equals("zombie/network/GameServer"))
                .findFirst().orElseThrow());
        patches.add(luaEntries());
        return patches;
    }

    /** 伺服器只有分析器的變體（build-server-profiler.ps1 -ProfilerOnly）：GameServer 1 處與 LuaCaller 15 處，沒有任何修補。 */
    public static List<Patcher.ClassPatch> serverProfilerOnly() {
        Patcher.ClassPatch gameServer = new Patcher.ClassPatch("zombie/network/GameServer");
        profileCommand(gameServer);
        return List.of(gameServer, luaEntries());
    }

    /** handleServerCommand 唯一的 findCommandCls 改道（mdcprofile 主控台／RCON 指令）。 */
    private static void profileCommand(Patcher.ClassPatch gameServer) {
        Patcher.MethodOps command = gameServer.method("handleServerCommand",
                "(Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;");
        command.redirects.add(new Patcher.Site(Opcodes.INVOKESTATIC, "zombie/commands/CommandBase", "findCommandCls",
                "(Ljava/lang/String;)Ljava/lang/Class;", "zombie/mdc/MdcProfileCommand", "findCommandCls"));
        command.expectedHits = 1;
    }

    private static void luaBridgeSite(Patcher.ClassPatch caller, String method, String descriptor,
                                      String target, String targetDescriptor) {
        Patcher.MethodOps op = caller.method(method, descriptor);
        op.redirects.add(new Patcher.Site(Opcodes.INVOKEVIRTUAL, "se/krka/kahlua/vm/KahluaThread",
                target, targetDescriptor, "zombie/mdc/MdcProfilerHooks", target));
        op.expectedHits = 1;
    }

    private PatchConfig() {}
}
