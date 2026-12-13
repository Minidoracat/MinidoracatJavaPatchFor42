package zombie.mdc;

import zombie.characters.IsoPlayer;
import zombie.debug.DebugLog;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;

/**
 * W124 非玩家角色嘗試放下手上物品時送出快取殘留的 Equip（client；docs/patches.md 2eg）。
 *
 * <p>{@code IsoGameCharacter.tryPerformDropHeldItem}（dropHandItems／dropHeavyItems 等都經過它；實測是殭屍爬窗）在客戶端
 * 對本機控制的角色送 {@code INetworkPacket.send(Equip, this)}，不看是不是玩家。{@code EquipPacket.setData} 只接受單一
 * {@link IsoPlayer}，其他角色（本機控制的殭屍）只印警告就返回，{@code send} 照樣把連線快取裡那個 Equip 物件的殘值送出去：
 * 玩家編號是先前收或送留下的（沒收送過是 -1），手持物 ID 是本機玩家上次設的。編號在 0–3 以外時伺服器拒收並洗兩行 log；
 * 指到送出者的玩家、殘留主手 ID 是 -1 或背包裡沒有時，伺服器把他主手的武器卸回背包。
 *
 * <p>這裡照 {@code setData} 的接受條件放行：它會接受的參數照原版送（送出的位元組相同）；它會拒絕的參數不送，因為原版送出的
 * 不是這次呼叫的內容，最好的情況也只是重複上一包。{@code -Dmdc.heldItemEquipGuard=off}（或 {@code 0}）委派原版。
 */
public final class HeldItemEquipGuard {

    static final String RAW_MODE = System.getProperty("mdc.heldItemEquipGuard");
    static final boolean ENABLED = !BoneReparentFastPath.isOff(RAW_MODE);
    /** 沒送出的次數。 */
    static int blocked;

    private HeldItemEquipGuard() {}

    /** 取代 {@code INetworkPacket.send(PacketType, Object...)}（tryPerformDropHeldItem 原版 offset 35，方法內唯一）。 */
    public static void send(PacketTypes.PacketType type, Object[] args) {
        if (ENABLED && !(args.length == 1 && args[0] instanceof IsoPlayer)) {
            if (blocked++ == 0) {
                log("blocked an Equip packet for a non-player character "
                        + "(it would carry leftover data from the packet cache)");
            }
            return;
        }
        INetworkPacket.send(type, args);
    }

    private static void log(String message) {
        try {
            DebugLog.log("[MinidoracatJavaPatch][HeldItemEquipGuard] " + message);
        } catch (RuntimeException | LinkageError ignored) {
            // 診斷行寫不出來也照常運作。
        }
    }
}
