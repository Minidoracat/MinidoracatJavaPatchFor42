package zombie.mdc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import zombie.characters.IsoPlayer;
import zombie.characters.animals.IsoAnimal;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.ClientChunkRequest;
import zombie.network.GameServer;
import zombie.network.IConnection;
import zombie.network.PacketTypes.PacketType;
import zombie.network.PlayerDownloadServer;
import zombie.network.ServerMap;
import zombie.network.packets.INetworkPacket;
import zombie.network.packets.actions.AddCorpseToMapPacket;
import zombie.network.packets.character.AnimalUpdateReliablePacket;
import zombie.network.packets.character.RemoveCorpseFromMapPacket;
import zombie.popman.animal.AnimalInstanceManager;

/**
 * W143 離線補算死掉的動物：把屍體補送給沒拿到的玩家（docs/patches.md 2ez，issue #17）。
 *
 * <p><b>原版缺陷</b>：玩家要的區塊伺服器還沒載入時，{@code PlayerDownloadServer} 直接送存檔裡的舊資料；伺服器隨後載入那一塊、
 * 補算離線時數，動物死亡時只送 {@code AnimalDeath}，玩家端沒有那隻動物就整包丟掉。第一個回來的玩家因此看不到屍體，格子的
 * 移動物件序號也從此和伺服器差一：之後死在同一格的動物停在「死掉的動物」，撿不起來也不能屠宰。
 *
 * <p><b>手術</b>：
 * <ul>
 *   <li>{@link #mark}（由 {@link AnimalAwayProbe} 呼叫）：記下補算後、或進世界時就已經死了的動物。其他死法不記，照原版。</li>
 *   <li>{@code IsoPlayer.onDied} 頭部 {@link #died}：記下的動物變成屍體時，送給已經載入那一塊的玩家。不掛
 *       {@code IsoAnimal.onDied}：只有兩個 {@code IsoAnimal} 建構子登記它，生下來、長大、抱起放下的動物都不會走到。</li>
 *   <li>{@code ChunkObjectStateRequestPacket.parse}（玩家端載入完一塊後送的確認）頭部 {@link #confirming}，{@code getChunk}、
 *       {@code startPacket} 同形改道 {@link #loadedChunk}、{@link #reply}：記下這條連線載入了哪一塊，補送那一塊裡他還沒拿到的。
 *       不用固定延遲猜玩家什麼時候載入完。</li>
 *   <li>{@link #requested}、{@link #served}（由 {@link ChunkRequestPacker} 呼叫）：再要一次的區塊算還沒載入；伺服器現場
 *       序列化的區塊資料已經含屍體，記成拿到了。</li>
 * </ul>
 *
 * <p><b>不會多一具</b>：每次依序送「刪掉那隻動物、照編號移除屍體、加上屍體」三包，同一個保序頻道（和 {@code AnimalDeath}
 * 相同），玩家端原本有沒有，收完都恰好一具；原版那一包隨後到，已經沒有那隻動物，照原版丟掉。編號只有 16 位元：編號表裡已經不是
 * 這一具（撿走、卸載、重號）就不送。每人每具正常只補一次；玩家端的確認只帶座標、可能晚到，死亡當下補的不算數，之後又收到同一塊的
 * 確認（只有上一次載入的晚到才會）就再補一次，照樣先刪再加。
 *
 * <p>全部在主執行緒。kill switch {@code -Dmdc.awayCorpseResend=0|off}：照原版（需重啟）。
 */
public final class AwayCorpseResend {
    static final boolean ENABLED = AnimalCorpseNotify.parseEnabled(System.getProperty("mdc.awayCorpseResend"));
    private static final String TAG = "[MinidoracatJavaPatch][AwayCorpseResend] ";
    static final int LOG_BURST = 20;
    static final long LOG_INTERVAL_NS = 5L * 60L * 1_000_000_000L;

    /** 補算死掉、還沒變成屍體的動物（IsoAnimal 沒有覆寫 equals，比的是同一個物件）。 */
    private static final Set<IsoAnimal> DEAD_AWAY = Collections.newSetFromMap(new WeakHashMap<>());
    /** 還在世界上的補送對象 → 已經拿到的連線（每條連線一個 PlayerDownloadServer）；照產生順序，同一格的先後才和伺服器一致。 */
    private static final Map<IsoDeadBody, Set<PlayerDownloadServer>> BODIES = new LinkedHashMap<>();
    /** 每條連線的玩家端載入了哪些區塊（{@link #key}），先確認的在前：確認時加、再要一次時刪；離開不會通知，另以距離擋。 */
    private static final Map<PlayerDownloadServer, LinkedHashSet<Integer>> LOADED = new WeakHashMap<>();
    /** 一條連線最多記這麼多塊，再多就丟最早確認的（載入寬度 19 時，分割畫面四個人同時最多載入 1444 塊）。 */
    static final int LOADED_LIMIT = 2048;
    private static PlayerDownloadServer serving;
    private static IConnection confirming;
    private static IsoChunk loaded;

    private static long died, corpses, bytes, sendNs, maxNs, anomalies;
    private static boolean announced;
    private static int linesLogged;
    private static long lastLineNs;

    private AwayCorpseResend() {
    }

    /** 補算完、或進世界時呼叫：死了就記下。 */
    static void mark(IsoAnimal animal) {
        try {
            if (!animal.isDead()) {
                return;
            }
            if (!announced) {
                announced = true;
                log("首次生效（-Dmdc.awayCorpseResend=0|off 照原版）mode=" + (ENABLED ? "on" : "off"));
            }
            if (ENABLED) {
                DEAD_AWAY.add(animal);
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    /** {@code IsoPlayer.onDied} 頭部：屍體已經在格子上，原版的 {@code AnimalDeath} 還沒送。 */
    public static void died(IsoPlayer animal, IsoDeadBody body) {
        try {
            if (!DEAD_AWAY.remove(animal)) {
                return;
            }
            died++;
            // 編號 -1（每 65536 具輪到一次）玩家端不登記，照編號移不掉，會多一具：照原版
            if (body.getSquare() == null || body.getObjectIDAsLong() == -1L) {
                return;
            }
            BODIES.put(body, Collections.newSetFromMap(new WeakHashMap<>()));
            IsoChunk chunk = body.getSquare().getChunk();
            for (UdpConnection c : GameServer.udpEngine.connections) {
                forgetWaiting(c.getPlayerDownloadServer());   // 同一輪裡才剛要的，requested 還沒看到
                Set<Integer> has = LOADED.get(c.getPlayerDownloadServer());
                // 還沒載入那一塊的，載入完送確認時由 reply 補
                if (has != null && has.contains(key(chunk.wx, chunk.wy)) && inRange(c, chunk.wx, chunk.wy)) {
                    resend(c, body);   // 不記成拿到了：他的確認可能是上一次載入晚到的
                }
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static int key(int wx, int wy) {
        return wx << 16 | wy & 0xFFFF;
    }

    /** 整個載入寬度：車上會往行進方向多載（同 W142）。登入還沒完成的，伺服器可能還沒有他的位置，不看距離。 */
    private static boolean inRange(UdpConnection c, int wx, int wy) {
        return !c.isFullyConnected() || c.RelevantTo(wx * 8 + 4, wy * 8 + 4, c.getChunkGridWidth() * 8);
    }

    /**
     * {@code PlayerDownloadServer.update} 每次處理請求之前（worker 閒著）：接下來的 {@link #served} 是給這條連線的；
     * 排隊中的區塊，玩家端正要重新載入，等它再確認。
     */
    static void requested(PlayerDownloadServer pds) {
        serving = pds;
        try {
            forgetWaiting(pds);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void forgetWaiting(PlayerDownloadServer pds) {
        Set<Integer> has = LOADED.get(pds);
        if (has != null) {
            for (ClientChunkRequest request : pds.ccrWaiting) {
                for (ClientChunkRequest.Chunk c : request.chunks) {
                    has.remove(key(c.wx, c.wy));
                }
            }
        }
    }

    /** 這一塊剛由伺服器現場序列化給 {@link #serving}：裡面的屍體都算拿到了。 */
    static void served(IsoChunk chunk) {
        try {
            for (Map.Entry<IsoDeadBody, Set<PlayerDownloadServer>> e : bodiesIn(chunk)) {
                e.getValue().add(serving);
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    /** {@code ChunkObjectStateRequestPacket.parse} 頭部：接下來的 {@link #loadedChunk} 是這條連線說的。 */
    public static void confirming(IConnection connection) {
        confirming = connection;
    }

    /** 同一個方法內唯一的 {@code getChunk}：玩家端說載入完的那一塊；伺服器自己還沒載入（{@code null}）也要記。 */
    public static IsoChunk loadedChunk(ServerMap map, int wx, int wy) {
        loaded = map.getChunk(wx, wy);
        if (ENABLED) {
            try {
                PlayerDownloadServer pds = confirming.getPlayerDownloadServer();
                if (pds != null) {   // 登入被拒、還沒斷線的沒有
                    LinkedHashSet<Integer> has = LOADED.computeIfAbsent(pds, k -> new LinkedHashSet<>());
                    has.addLast(key(wx, wy));   // 已經有的移到最後
                    if (has.size() > LOADED_LIMIT) {
                        has.removeFirst();
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                anomalies++;
            }
        }
        return loaded;
    }

    /** 同一個迴圈內唯一的 {@code startPacket}：回覆之前先補送（原版緩衝區這時還沒上鎖）。 */
    public static ByteBufferWriter reply(IConnection connection) {
        IsoChunk chunk = loaded;
        loaded = null;
        try {
            PlayerDownloadServer pds = connection.getPlayerDownloadServer();
            for (Map.Entry<IsoDeadBody, Set<PlayerDownloadServer>> e : bodiesIn(chunk)) {
                if (pds != null && !e.getValue().contains(pds) && resend(connection, e.getKey())) {
                    e.getValue().add(pds);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
        return connection.startPacket();
    }

    /** 這一塊裡的補送對象；順手清掉已經離開世界的（編號表查不到自己：撿走、到期、卸載，或編號被別具用了）。 */
    private static List<Map.Entry<IsoDeadBody, Set<PlayerDownloadServer>>> bodiesIn(IsoChunk chunk) {
        if (BODIES.isEmpty()) {
            return List.of();
        }
        List<Map.Entry<IsoDeadBody, Set<PlayerDownloadServer>>> found = new ArrayList<>();
        for (Iterator<Map.Entry<IsoDeadBody, Set<PlayerDownloadServer>>> it = BODIES.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<IsoDeadBody, Set<PlayerDownloadServer>> e = it.next();
            IsoDeadBody body = e.getKey();
            IsoGridSquare square = body.getSquare();
            if (body.getObjectID().getObject() != body || square == null) {
                it.remove();
            } else if (square.getChunk() == chunk) {
                found.add(e);
            }
        }
        return found;
    }

    /** 三包都送出才回傳 true。自己接住例外：這一具送不出去，別具、別的連線照送。 */
    private static boolean resend(IConnection c, IsoDeadBody body) {
        try {
            long start = System.nanoTime();
            long before = bytes;
            short animal = body.getCharacterOnlineID();
            AnimalUpdateReliablePacket gone = new AnimalUpdateReliablePacket();
            if (AnimalInstanceManager.getInstance().get(animal) == null) {   // 編號已經給了別隻活的就不刪
                gone.getDeleted().add(animal);
            }
            RemoveCorpseFromMapPacket remove = new RemoveCorpseFromMapPacket();
            AddCorpseToMapPacket add = new AddCorpseToMapPacket();
            // 封包不帶動物編號（和從存檔讀回的屍體一樣）：帶了的話，移除那一包會掛到同號的活動物身上、等牠死了才刪，
            // 同號的殭屍在死亡後 0.1 小時內也不會出現在玩家端（IsoDeadBody.isDead 不分物種）
            body.setCharacterOnlineID((short) -1);
            try {
                remove.set(body);
                add.set(body.getSquare(), body);
            } finally {
                body.setCharacterOnlineID(animal);
            }
            send(c, PacketType.AnimalUpdateReliable, gone);
            send(c, PacketType.RemoveCorpseFromMap, remove);
            send(c, PacketType.AddCorpseToMap, add);
            corpses++;
            long now = System.nanoTime();
            sendNs += now - start;
            maxNs = Math.max(maxNs, now - start);
            report(body.getObjectID() + " " + (bytes - before) + "B", now);
            return true;
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            return false;
        }
    }

    /** 三種封包各有自己的頻道；都改用 AnimalDeath 的保序頻道，玩家端才會照順序收。動物的完整資料走別的頻道，順序管不到。 */
    private static void send(IConnection c, PacketType type, INetworkPacket packet) {
        ByteBufferWriter b = c.startPacket();
        boolean sent = false;
        try {
            type.doPacket(b);
            packet.write(b);
            bytes += b.position();
            c.endPacket(PacketType.AnimalUpdateReliable.packetPriority, PacketType.AnimalDeath.packetReliability, PacketType.AnimalDeath.orderingChannel);
            sent = true;
        } finally {
            if (!sent) {   // endPacket 的最後一步才解鎖，在那之前拋出就由這裡解
                c.cancelPacket();
            }
        }
    }

    /** 前 {@value #LOG_BURST} 次立刻印，之後滿 5 分鐘才印下一行（數字是累計，不會漏）。 */
    static void report(String what, long now) {
        if (linesLogged < LOG_BURST) {
            linesLogged++;
        } else if (now - lastLineNs < LOG_INTERVAL_NS) {
            return;
        }
        lastLineNs = now;
        log("resent " + what + " died=" + died + " corpses=" + corpses + " bytes=" + bytes
                + " us=" + sendNs / 1000L + " maxUs=" + maxNs / 1000L + " tracked=" + BODIES.size() + " anomalies=" + anomalies);
    }

    private static void log(String line) {
        try {
            DebugLog.log(TAG + line);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    // ---- 測試 ----

    /** died、corpses、tracked、anomalies、還沒變成屍體的。 */
    static long[] statsForTest() {
        return new long[]{died, corpses, BODIES.size(), anomalies, DEAD_AWAY.size()};
    }
}
