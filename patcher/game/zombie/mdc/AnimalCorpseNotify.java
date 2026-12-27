package zombie.mdc;

import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;

/**
 * W142 動物屍體到期被清掉時通知玩家端（docs/patches.md 2ey，issue #16）。
 *
 * <p><b>原版缺陷</b>：{@code IsoDeadBody.updateBodies} 清人類屍體前先送 {@code RemoveCorpseFromMap}，清動物屍體的
 * {@code updateAnimalRotting} 直接 {@code removeFromWorld}＋{@code removeFromSquare}，沒有通知。玩家端留著那具屍體，格子的
 * 移動物件序號從此和伺服器差一；之後死在同一格的動物對不上序號，玩家端一直停在「死掉的動物」，撿不起來也不能屠宰。
 *
 * <p><b>手術</b>：{@code updateAnimalRotting} 內唯一的 {@code invokevirtual IsoDeadBody.removeFromWorld()V} 同形改道
 * {@link #removeFromWorld}：和人類屍體一樣先送 {@code RemoveCorpseFromMap} 再移除。封包帶的是屍體編號，玩家端照編號移除，
 * 不看格子序號。只送給可能載入了那一帶的玩家：屍體編號只有 16 位元，存檔裡放很久的屍體可能和別處新的同號，送給全服會讓
 * 遠處玩家畫面上刪錯一具。半徑取玩家端整個載入寬度，不用原版 {@code sendToRelative} 的「半寬＋2 個 chunk」：載具上玩家端會往
 * 行進方向多載（{@code IsoChunkMap.ProcessChunkPos}），開車回農場時屍體在那一段就被清掉，會漏送。
 * 只改這一個呼叫點，不改 {@code removeFromWorld} 本體：區塊卸載、撿起、關服也走它，那些不能通知。
 *
 * <p>前 {@value #LOG_BURST} 筆逐筆印，之後每 5 分鐘最多一行累計。kill switch {@code -Dmdc.animalCorpseNotify=0|off}：照原版
 * （需重啟）。
 */
public final class AnimalCorpseNotify {
    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.animalCorpseNotify"));
    private static final String TAG = "[MinidoracatJavaPatch][AnimalCorpseNotify] ";
    static final int LOG_BURST = 20;
    static final long LOG_INTERVAL_NS = 5L * 60L * 1_000_000_000L;

    // updateBodies 只在主執行緒跑：計數單執行緒寫。
    private static long expired;
    private static long notified;
    private static long anomalies;
    private static boolean announced;
    private static int linesLogged;
    private static long lastLineNs;

    private AnimalCorpseNotify() {
    }

    static boolean parseEnabled(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** {@code updateAnimalRotting} 內 {@code removeFromWorld} 的改道目標。原版呼叫不包 try：它的例外照原版外拋。 */
    public static void removeFromWorld(IsoDeadBody body) {
        if (!announced) {
            announced = true;
            say("首次生效（-Dmdc.animalCorpseNotify=0|off 照原版）mode=" + (ENABLED ? "on" : "off"));
        }
        if (ENABLED) {
            expired++;
            notifyClients(body);
            report(String.valueOf(body.getObjectID()), System.nanoTime());
        }
        body.removeFromWorld();
    }

    /** 單一連線的 {@code Exception} 由原版 {@code send} 自己接住並記錄，不算在 {@code anomalies}；逸出到這裡的才算。 */
    private static void notifyClients(IsoDeadBody body) {
        try {
            for (UdpConnection c : GameServer.udpEngine.connections) {
                if (c.isFullyConnected() && c.RelevantTo(body.getX(), body.getY(), c.getChunkGridWidth() * 8)) {
                    INetworkPacket.send(c, PacketTypes.PacketType.RemoveCorpseFromMap, body);
                }
            }
            notified++;
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    /** 前 {@value #LOG_BURST} 具立刻印，之後滿 5 分鐘才印下一行（數字是累計，不會漏）。 */
    static void report(String what, long now) {
        if (linesLogged < LOG_BURST) {
            linesLogged++;
        } else if (now - lastLineNs < LOG_INTERVAL_NS) {
            return;
        }
        lastLineNs = now;
        say("expired " + what + " total=" + expired + " notified=" + notified + " anomalies=" + anomalies);
    }

    private static void say(String line) {
        try {
            DebugLog.log(TAG + line);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    // ---- 測試 ----

    static long expiredForTest() {
        return expired;
    }

    static long notifiedForTest() {
        return notified;
    }

    static long anomaliesForTest() {
        return anomalies;
    }
}
