package zombie.mdc;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;

import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.core.random.RandStandard;
import zombie.network.GameClient;
import zombie.network.PacketTypes;
import zombie.network.packets.EquipPacket;
import zombie.network.packets.INetworkPacket;

/**
 * W124 行為驗證（裸 JVM）：客戶端連線換成替身，{@code getPacket} 回一個預先塞了殘留內容（玩家編號 2、主手物品 7）的真
 * {@link EquipPacket}，在 {@code endPacket} 擷取送出的位元組。
 *
 * <p>原版（直接呼叫 {@code INetworkPacket.send}）傳殭屍：送出一包，內容就是殘留值。出貨組態傳殭屍：零封包、計數 1。
 * 兩個模式傳本機玩家：送出的位元組與原版逐位相同。參數 {@code on}｜{@code off}，必須與 {@code -Dmdc.heldItemEquipGuard} 相符；
 * off（kill switch）傳殭屍時與原版相同＝原版負對照。
 */
public final class HeldItemEquipGuardBehaviorTest {

    static final short STALE_PLAYER = 2;
    static final int STALE_PRIMARY = 7;

    public static void main(String[] args) throws Exception {
        boolean on = !(args.length > 0 && args[0].equals("off"));
        // 拒收分支的 warn 與 PacketType 的靜態初始化都會走到 ServerOptions→Rand.Next
        RandStandard.INSTANCE.init();
        int failed = check("自驗：argv 與 -Dmdc.heldItemEquipGuard 相符", HeldItemEquipGuard.ENABLED == on);
        PacketTypes.PacketType equip = PacketTypes.PacketType.Equip;
        Capture conn = conn();
        GameClient.client = true;
        GameClient.connection = conn;

        IsoZombie zombie = TestObjects.alloc(IsoZombie.class);
        IsoPlayer player = TestObjects.alloc(IsoPlayer.class);
        player.playerIndex = 0;
        IsoPlayer.players[0] = player;
        IsoPlayer.numPlayers = 1;

        byte[] stale = staleWire(equip);
        failed += check("前提：殘留封包是玩家編號 " + STALE_PLAYER + "、主手 " + STALE_PRIMARY + "、副手 -1",
                wireIs(stale, STALE_PLAYER, STALE_PRIMARY, -1));

        INetworkPacket.send(equip, zombie);
        failed += check("原版：傳殭屍時 setData 拒收，仍送出一包、內容就是殘留值",
                conn.packets.size() == 1 && Arrays.equals(conn.packets.get(0), stale));

        conn.reset();
        HeldItemEquipGuard.send(equip, new Object[]{zombie});
        if (on) {
            failed += check("出貨組態：傳殭屍不送封包、計數 1", conn.packets.isEmpty() && HeldItemEquipGuard.blocked == 1);
        } else {
            failed += check("kill switch off：傳殭屍與原版相同（送出殘留值）、不計數",
                    conn.packets.size() == 1 && Arrays.equals(conn.packets.get(0), stale) && HeldItemEquipGuard.blocked == 0);
        }

        conn.reset();
        INetworkPacket.send(equip, player);
        byte[] vanillaPlayer = conn.packets.size() == 1 ? conn.packets.get(0) : null;
        conn.reset();
        HeldItemEquipGuard.send(equip, new Object[]{player});
        failed += check("傳本機玩家：照原版送出、位元組逐位相同，且不是殘留值（玩家編號 0、兩手 -1）",
                vanillaPlayer != null && conn.packets.size() == 1 && Arrays.equals(conn.packets.get(0), vanillaPlayer)
                        && !Arrays.equals(vanillaPlayer, stale) && wireIs(vanillaPlayer, 0, -1, -1));

        conn.reset();
        HeldItemEquipGuard.send(equip, new Object[]{player, player});
        failed += check("參數不是單一玩家（setData 也拒收）：出貨組態不送、off 照原版送",
                on ? conn.packets.isEmpty() && HeldItemEquipGuard.blocked == 2 : conn.packets.size() == 1);

        System.out.println(failed == 0 ? "HeldItemEquipGuardBehaviorTest PASS" : "HeldItemEquipGuardBehaviorTest FAILED " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    /** 每次 getPacket 都回同一個 EquipPacket（連線快取的行為），先塞好殘留值。 */
    static Capture conn() throws Exception {
        Capture c = TestObjects.alloc(Capture.class);
        c.buffer = ByteBuffer.allocate(4096);
        c.writer = new ByteBufferWriter(c.buffer);
        c.packets = new ArrayList<>();
        c.cached = new EquipPacket();
        c.reset();
        return c;
    }

    /** 不經 setData 直接寫出殘留內容的線上位元組（與原版 sendToConnection 同序：封包頭、write）。 */
    static byte[] staleWire(PacketTypes.PacketType equip) throws Exception {
        Capture c = conn();
        ByteBufferWriter w = c.startPacket();
        equip.doPacket(w);
        c.cached.write(w);
        byte[] wire = new byte[c.buffer.position()];
        c.buffer.flip();
        c.buffer.get(wire);
        return wire;
    }

    /** 獨立解碼 client 送出的 Equip：封包頭 3 bytes、玩家編號 short、主手 int、副手 int，共 13 bytes。 */
    static boolean wireIs(byte[] wire, int player, int primary, int secondary) {
        ByteBuffer b = ByteBuffer.wrap(wire);
        return wire.length == 13 && b.getShort(3) == player && b.getInt(5) == primary && b.getInt(9) == secondary;
    }

    static int check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        return ok ? 0 : 1;
    }

    static final class Capture extends UdpConnection {
        ByteBuffer buffer;
        ByteBufferWriter writer;
        ArrayList<byte[]> packets;
        EquipPacket cached;

        private Capture() {
            super(null, 0L, 0);
        }

        /** 清掉擷取結果，並把快取的 Equip 重設成殘留值。 */
        void reset() throws Exception {
            this.packets.clear();
            this.buffer.clear();
            TestObjects.set(EquipPacket.class, this.cached, "primaryHand", STALE_PRIMARY);
            TestObjects.set(EquipPacket.class, this.cached, "secondaryHand", -1);
            java.lang.reflect.Field f = EquipPacket.class.getDeclaredField("player");
            f.setAccessible(true);
            ((zombie.network.fields.character.ConnectionPlayer) f.get(this.cached)).setId(STALE_PLAYER);
        }

        @Override
        public INetworkPacket getPacket(PacketTypes.PacketType type) {
            return this.cached;
        }

        @Override
        public boolean isHashEquals(PacketTypes.PacketType type, Integer hash) {
            return false;
        }

        @Override
        public boolean isLimitExceeded(PacketTypes.PacketType type) {
            return false;
        }

        @Override
        public ByteBufferWriter startPacket() {
            this.writer.clear();
            return this.writer;
        }

        @Override
        public int getBufferPosition() {
            return this.buffer.position();
        }

        @Override
        public void cancelPacket() {
            this.buffer.clear();
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            byte[] wire = new byte[this.buffer.position()];
            this.buffer.position(0);
            this.buffer.get(wire);
            this.buffer.clear();
            this.packets.add(wire);
        }
    }

    private HeldItemEquipGuardBehaviorTest() {}
}
