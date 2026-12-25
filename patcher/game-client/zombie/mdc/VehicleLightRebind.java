package zombie.mdc;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;

import zombie.debug.DebugLog;
import zombie.vehicles.BaseVehicle;
import zombie.vehicles.VehiclePart;
import zombie.vehicles.VehicleParts;

/**
 * W135 單機的車從背景回來後，照明清單還是舊零件（client；docs/patches.md 2er）。
 *
 * <p>引擎運轉、警笛或警報開著時下車走遠，車改由 {@code VirtualVehicle} 模擬。走回來時 chunk 建一台新的 {@code BaseVehicle}，
 * {@code createPhysics} 先照它自己的零件建好 {@code lights}，之後 {@code VirtualVehicle.removeFromMeta} 才呼叫
 * {@code adoptParts} 換上背景那一份零件。42.23 的 {@code adoptParts} 會重綁 {@code models}，不重建 {@code lights}；
 * {@code LightingJNI.checkLights} 因此一直讀換掉的零件，大燈開關照不亮（或關不掉）地面。這裡先照原版收養，
 * 零件真的換了一份才照 {@code createPhysics} 同一個迴圈重建清單。
 *
 * <p>{@code -Dmdc.vehicleLightRebind=off}（或 {@code 0}）委派原版。欄位找不到（別的 MOD 換了 {@code BaseVehicle}）時記一行並照原版。
 */
public final class VehicleLightRebind {

    static final boolean ENABLED = !VehicleClampGuard.isOff(System.getProperty("mdc.vehicleLightRebind"));
    private static final VarHandle LIGHTS = ENABLED ? lights() : null;
    /** 重建過清單的次數。 */
    static int rebuilt;

    private VehicleLightRebind() {}

    private static VarHandle lights() {
        try {
            return MethodHandles.privateLookupIn(BaseVehicle.class, MethodHandles.lookup())
                    .findVarHandle(BaseVehicle.class, "lights", ArrayList.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("field lookup failed (" + e + "); vanilla adoptParts");
            return null;
        }
    }

    /** 取代 {@code vehicle.adoptParts(parts)}（VirtualVehicle.removeFromMeta offset 17，全 jar 唯一呼叫點；只有單機走得到）。 */
    public static void adoptParts(BaseVehicle vehicle, VehicleParts parts) {
        VehicleParts before = vehicle.getParts();
        vehicle.adoptParts(parts);
        VehicleParts current = vehicle.getParts();
        if (LIGHTS == null || current == before) {
            return;
        }
        @SuppressWarnings("unchecked")
        ArrayList<VehiclePart> lights = (ArrayList<VehiclePart>) LIGHTS.get(vehicle);
        lights.clear();
        for (int i = 0; i < current.size(); i++) {
            VehiclePart part = current.get(i);
            if (part.getLight() != null) {
                lights.add(part);
            }
        }
        rebuilt++;
        log("rebuilt #" + rebuilt + ": " + lights.size() + " light(s) of " + vehicle.getScriptName());
    }

    private static void log(String message) {
        try {
            DebugLog.log("[MinidoracatJavaPatch][VehicleLightRebind] " + message);
        } catch (RuntimeException | LinkageError ignored) {
            // 診斷行寫不出來也照常運作。
        }
    }
}
