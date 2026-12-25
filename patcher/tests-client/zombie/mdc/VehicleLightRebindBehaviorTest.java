package zombie.mdc;

import java.util.ArrayList;
import java.util.List;

import zombie.scripting.objects.VehicleScript;
import zombie.vehicleSound.VehicleSounds;
import zombie.vehicles.BaseVehicle;
import zombie.vehicles.LightbarLightsMode;
import zombie.vehicles.LightbarSirenMode;
import zombie.vehicles.VehicleAlarm;
import zombie.vehicles.VehicleLight;
import zombie.vehicles.VehiclePart;
import zombie.vehicles.VehiclePartOwner;
import zombie.vehicles.VehicleParts;
import zombie.vehicles.VirtualVehicle;

/**
 * W135 行為驗證（裸 JVM，全用真 class，經真的 {@code VirtualVehicle.removeFromMeta}）：chunk 新建的車已照自己的零件建好照明清單，
 * 再從背景收養零件。用法：{@code VehicleLightRebindBehaviorTest on|off|vanilla}（{@code off} 須帶
 * {@code -Dmdc.vehicleLightRebind=off}；{@code vanilla} 的 classpath 不含修補）。
 *
 * <p>{@code on}：清單每一顆都是車上現在的零件、照零件順序；{@code off}、{@code vanilla}：全是舊零件（原版負對照）。
 */
public final class VehicleLightRebindBehaviorTest {

    private static final int LIGHTS = 12; // 超過每台車原本的 10 個光源編號
    private static boolean on;
    private static boolean vanilla;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        on = mode.equals("on");
        vanilla = mode.equals("vanilla");
        int failed = 0;
        if (!vanilla) {
            failed += check("kill switch 與模式一致", VehicleLightRebind.ENABLED == on);
        }
        VehicleScript script = TestObjects.alloc(VehicleScript.class);

        BaseVehicle car = car(script, LIGHTS);
        VehicleParts own = car.getParts();
        VirtualVehicle meta = meta(script, LIGHTS);
        VehicleParts adopted = meta.getParts();
        meta.removeFromMeta(car);
        failed += check("零件已收養", car.getParts() == adopted && adopted.getOwner() == car);
        failed += check(on ? "12 顆燈全是車上現在的零件、照零件順序" : "12 顆燈全是舊零件（原版負對照）",
                drawn(car).equals(lights(on ? adopted : own)) && car.getLightCount() == LIGHTS);
        failed += check("重建次數 " + (on ? 1 : 0), rebuilt(on ? 1 : 0));
        meta.removeFromMeta(car);
        failed += check("再收養一次（零件已經是這台車的，原版提早 return）：清單不變、不重建",
                drawn(car).equals(lights(on ? adopted : own)) && rebuilt(on ? 1 : 0));

        failed += adopt("清單原本是空的，收養 2 顆燈的零件", car(script, 0), meta(script, 2), 2);
        failed += adopt("清單原本有 2 顆，收養沒有燈的零件", car(script, 2), meta(script, 0), 3);

        BaseVehicle other = car(TestObjects.alloc(VehicleScript.class), 2);
        failed += keeps("腳本不同", other, meta(script, 2));
        VirtualVehicle empty = meta(script, 0);
        TestObjects.set(VirtualVehicle.class, empty, "parts", null);
        failed += keeps("背景車沒有零件", car(script, 2), empty);

        BaseVehicle same = car(script, 2);
        same.addedToWorld = false;
        VirtualVehicle back = meta(script, 0);
        same.getParts().setOwner(back);
        TestObjects.set(VirtualVehicle.class, back, "parts", same.getParts());
        back.removeFromMeta(same);
        failed += check("拿回自己的零件（stopUpdatingInMeta 那條路）：owner 換回車、清單不變、不重建",
                same.getParts().getOwner() == same && drawn(same).equals(lights(same.getParts())) && rebuilt(on ? 3 : 0));

        if (failed > 0) {
            System.exit(1);
        }
        System.out.println("VehicleLightRebind 行為驗證全數通過（" + mode + "）");
    }

    /** 換了一份零件：車與零件互相認得，on 時清單換成新的那份並記第 {@code count} 次重建。 */
    private static int adopt(String what, BaseVehicle car, VirtualVehicle meta, int count) {
        VehicleParts own = car.getParts();
        VehicleParts adopted = meta.getParts();
        meta.removeFromMeta(car);
        return check(what + "：" + (on ? "清單換成新的" : "清單還是舊的（原版負對照）"),
                car.getParts() == adopted && adopted.getOwner() == car
                        && drawn(car).equals(lights(on ? adopted : own)) && rebuilt(on ? count : 0));
    }

    /** 原版提早 return、不收養：零件與清單都不變，也不重建。 */
    private static int keeps(String what, BaseVehicle car, VirtualVehicle meta) {
        VehicleParts own = car.getParts();
        meta.removeFromMeta(car);
        return check(what + "（原版不收養）：零件與清單不變、不重建",
                car.getParts() == own && drawn(car).equals(lights(own)) && rebuilt(on ? 3 : 0));
    }

    private static boolean rebuilt(int want) {
        return vanilla || VehicleLightRebind.rebuilt == want;
    }

    /** 引擎拿來照明的清單（LightingJNI.checkLights 走的兩個方法）。 */
    private static List<VehiclePart> drawn(BaseVehicle car) {
        List<VehiclePart> out = new ArrayList<>();
        for (int i = 0; i < car.getLightCount(); i++) {
            out.add(car.getLightByIndex(i));
        }
        return out;
    }

    private static List<VehiclePart> lights(VehicleParts parts) {
        List<VehiclePart> out = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            if (parts.get(i).getLight() != null) {
                out.add(parts.get(i));
            }
        }
        return out;
    }

    /** chunk 新建、正在 addToWorld 的車：清單照自己的零件建好（createPhysics 之後的狀態）。 */
    private static BaseVehicle car(VehicleScript script, int lights) throws Exception {
        BaseVehicle car = TestObjects.alloc(BaseVehicle.class);
        VehicleParts parts = parts(car, lights);
        TestObjects.set(BaseVehicle.class, car, "script", script);
        TestObjects.set(BaseVehicle.class, car, "models", new ArrayList<>());
        TestObjects.set(BaseVehicle.class, car, "lightbarLightsMode", new LightbarLightsMode());
        TestObjects.set(BaseVehicle.class, car, "lightbarSirenMode", new LightbarSirenMode());
        TestObjects.set(BaseVehicle.class, car, "parts", parts);
        TestObjects.set(BaseVehicle.class, car, "lights", new ArrayList<>(lights(parts)));
        car.addedToWorld = true;
        return car;
    }

    private static VirtualVehicle meta(VehicleScript script, int lights) throws Exception {
        VirtualVehicle meta = TestObjects.alloc(VirtualVehicle.class);
        TestObjects.set(VirtualVehicle.class, meta, "script", script);
        TestObjects.set(VirtualVehicle.class, meta, "lightbarLightsMode", new LightbarLightsMode());
        TestObjects.set(VirtualVehicle.class, meta, "lightbarSirenMode", new LightbarSirenMode());
        TestObjects.set(VirtualVehicle.class, meta, "vehicleAlarm", new VehicleAlarm(meta));
        TestObjects.set(VirtualVehicle.class, meta, "vehicleSounds", TestObjects.alloc(VehicleSounds.class));
        TestObjects.set(VirtualVehicle.class, meta, "parts", parts(meta, lights));
        return meta;
    }

    /** 沒有燈的引擎蓋，加上指定數量的燈。 */
    private static VehicleParts parts(VehiclePartOwner owner, int lights) throws Exception {
        VehicleParts parts = new VehicleParts();
        parts.setOwner(owner);
        for (int i = 0; i <= lights; i++) {
            VehicleScript.Part scriptPart = new VehicleScript.Part();
            scriptPart.id = i == 0 ? "EngineDoor" : "Light" + i;
            VehiclePart part = new VehiclePart(owner);
            part.setScriptPart(scriptPart);
            if (i > 0) {
                TestObjects.set(VehiclePart.class, part, "light", new VehicleLight());
            }
            parts.add(part);
        }
        return parts;
    }

    private static int check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        return ok ? 0 : 1;
    }

    private VehicleLightRebindBehaviorTest() {}
}
