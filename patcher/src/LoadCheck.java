import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 連結驗證：以 dist/java 優先＋遊戲 jar 的 classloader 載入每個 patch class（不觸發 clinit）。 */
public final class LoadCheck {
    public static void main(String[] args) throws Exception {
        Path distJava = Path.of(args[0]);
        Path jar = Path.of(args[1]);
        Path manifest = Path.of(args[2]);
        try (URLClassLoader cl = new URLClassLoader(
                new URL[]{ distJava.toUri().toURL(), jar.toUri().toURL() },
                ClassLoader.getPlatformClassLoader())) {
            List<String> lines = Files.readAllLines(manifest);
            for (String line : lines) {
                String cls = line.split("\t")[0].replace(".class", "").replace('/', '.');
                Class.forName(cls, false, cl);
                System.out.println("load OK  " + cls);
            }
            if (args.length == 4 && (args[3].equals("client-core") || args[3].equals("client-profiler"))) {
                if (args[3].equals("client-core")) {
                    Class<?> runtime = Class.forName("zombie.mdc.MdcPatchRuntime", false, cl);
                    runtime.getMethod("register", Class.forName("zombie.Lua.LuaManager$Exposer", false, cl));
                    runtime.getMethod("onLuaReset", Class.forName("zombie.core.Core", false, cl));
                    runtime.getMethod("renderEndFrameUI");
                    Class<?> bridge = Class.forName("zombie.mdc.MdcLuaBridge", false, cl);
                    for (String name : new String[]{"patchStatus", "stop"}) bridge.getMethod(name);
                    bridge.getMethod("start", double.class, String.class);
                    bridge.getMethod("snapshot", double.class);
                    bridge.getMethod("begin", String.class);
                    bridge.getMethod("finish", double.class);
                }
                Class<?> hooks = Class.forName("zombie.mdc.MdcProfilerHooks", false, cl);
                Class<?> thread = Class.forName("se.krka.kahlua.vm.KahluaThread", false, cl);
                int psf = java.lang.reflect.Modifier.PUBLIC | java.lang.reflect.Modifier.STATIC;
                for (String name : new String[]{"pcallvoid", "pcallBoolean"}) {
                    for (Class<?>[] suffix : new Class<?>[][]{
                            {Object.class}, {Object.class, Object.class},
                            {Object.class, Object.class, Object.class}, {Object[].class}}) {
                        Class<?>[] params = new Class<?>[suffix.length + 2];
                        params[0] = thread;
                        params[1] = Object.class;
                        System.arraycopy(suffix, 0, params, 2, suffix.length);
                        var method = hooks.getMethod(name, params);
                        Class<?> expected = name.equals("pcallvoid") ? void.class : Boolean.class;
                        if (method.getReturnType() != expected || (method.getModifiers() & psf) != psf) {
                            throw new NoSuchMethodException("MdcProfilerHooks." + name);
                        }
                    }
                }
                var pcall = hooks.getMethod("pcall", thread, Object.class, Object[].class);
                if (pcall.getReturnType() != Object[].class || (pcall.getModifiers() & psf) != psf) {
                    throw new NoSuchMethodException("MdcProfilerHooks.pcall");
                }
                System.out.println(args[3] + " helper 簽名與 " + lines.size() + " 個 class 連結驗證通過");
                return;
            }


            // client-compat 只含 BaseVehicle、VehiclePacket、VirtualVehicle、SymbolsRenderData、WorldMapBaseSymbol、InventoryItem 的修補（PatchConfig.clientCompat），只驗它們的 helper
            boolean compat = args.length == 4 && args[3].equals("client-compat");
            boolean clientMode = args.length == 4
                    && (args[3].equals("client") || args[3].equals("client-lowmem") || compat);
            if (clientMode) {
                // client 模式：只驗 client helper 簽名（server helpers 不在 dist-client）。
                // 兩個改道入口（標準 4GB／lowmem 50MB effective 門檻）簽名都必須在——
                // 出包 variant 由 PatchConfig 選 site 目標，helper 恆備兩入口。
                int psf = java.lang.reflect.Modifier.PUBLIC | java.lang.reflect.Modifier.STATIC;
                if (!compat) {
                    Class<?> guard = Class.forName("zombie.mdc.TexturePipelineGuard", false, cl);
                    var observed = guard.getDeclaredMethod(args[3].equals("client-lowmem")
                            ? "bytesAllocatedObservedLowMem" : "bytesAllocatedObserved");
                    int guardModifiers = java.lang.reflect.Modifier.PUBLIC
                            | java.lang.reflect.Modifier.STATIC;
                    if (observed.getReturnType() != long.class
                            || (observed.getModifiers() & guardModifiers) != guardModifiers
                            || observed.getExceptionTypes().length != 0) {
                        throw new NoSuchMethodException("TexturePipelineGuard.bytesAllocatedObserved signature");
                    }
                    // 門檻常數與 PatchConfig.client() 的手術值連動（clinit 僅設 long，無遊戲副作用）
                    if (guard.getDeclaredField("VANILLA_LIMIT_BYTES").getLong(null) != 52428800L
                            || guard.getDeclaredField("PATCHED_LIMIT_BYTES").getLong(null) != 4294967296L) {
                        throw new IllegalStateException("TexturePipelineGuard 門檻常數與手術值不一致");
                    }
                    System.out.println("client helper OK bytesAllocatedObserved 簽名與門檻常數一致");

                    // v2.0 洩漏根治 helper：改道/head-call 簽名逐一比對（缺了只會在執行期 NoSuchMethodError）
                    Class<?> leak = Class.forName("zombie.core.textures.MinidoracatTextureLeakGuard", false, cl);
                    Class<?> imgData = Class.forName("zombie.core.textures.ImageData", false, cl);
                    Class<?> texId = Class.forName("zombie.core.textures.TextureID", false, cl);
                    for (var sig : new Object[][]{
                            { "disposeFrames", new Class<?>[]{ imgData }, void.class },
                            { "ensureData", new Class<?>[]{ imgData }, void.class },
                            { "onFreeMemory", new Class<?>[]{ texId }, void.class },
                            { "createSteamAvatarFixed", new Class<?>[]{ long.class }, imgData } }) {
                        var m = leak.getDeclaredMethod((String)sig[0], (Class<?>[])sig[1]);
                        if (m.getReturnType() != sig[2] || (m.getModifiers() & psf) != psf) {
                            throw new NoSuchMethodException("MinidoracatTextureLeakGuard." + sig[0] + " signature");
                        }
                    }
                    System.out.println("leak guard OK 四個手術簽名一致");
                }
                Class<?> animPlayer = Class.forName("zombie.core.skinnedmodel.animation.AnimationPlayer", false, cl);
                var vehUpdate = Class.forName("zombie.mdc.VehicleAnimGate", false, cl)
                        .getDeclaredMethod("update", animPlayer, float.class);
                if (vehUpdate.getReturnType() != void.class || (vehUpdate.getModifiers() & psf) != psf) {
                    throw new NoSuchMethodException("VehicleAnimGate.update signature");
                }
                System.out.println("vehicle anim OK VehicleAnimGate.update(AnimationPlayer,float) 簽名一致");
                if (!compat) {
                    var reparent = Class.forName("zombie.mdc.BoneReparentFastPath", false, cl)
                            .getDeclaredMethod("isBoneReparented", animPlayer, int.class);
                    if (reparent.getReturnType() != boolean.class || (reparent.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("BoneReparentFastPath.isBoneReparented signature");
                    }
                    System.out.println("bone reparent OK BoneReparentFastPath.isBoneReparented(AnimationPlayer,int) 簽名一致");
                    var staleRoom = Class.forName("zombie.mdc.StaleRoomGuard", false, cl).getDeclaredMethod(
                            "chunkLoaded", Class.forName("zombie.iso.IsoChunk", false, cl));
                    if (staleRoom.getReturnType() != void.class || (staleRoom.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("StaleRoomGuard.chunkLoaded signature");
                    }
                    System.out.println("stale room guard OK StaleRoomGuard.chunkLoaded(IsoChunk) 簽名一致");
                }
                var vehicleClamp = Class.forName("zombie.mdc.VehicleClampGuard", false, cl).getDeclaredMethod(
                        "setWorldTransform", Class.forName("zombie.vehicles.BaseVehicle", false, cl),
                        Class.forName("zombie.core.physics.Transform", false, cl));
                if (vehicleClamp.getReturnType() != void.class || (vehicleClamp.getModifiers() & psf) != psf) {
                    throw new NoSuchMethodException("VehicleClampGuard.setWorldTransform signature");
                }
                System.out.println("vehicle clamp guard OK VehicleClampGuard.setWorldTransform(BaseVehicle,Transform) 簽名一致");
                Class<?> orphanGuard = Class.forName("zombie.mdc.VehicleOrphanGuard", false, cl);
                var orphanContains = orphanGuard.getDeclaredMethod("contains", java.util.ArrayList.class, Object.class);
                var orphanRecall = orphanGuard.getDeclaredMethod("setPosition",
                        Class.forName("zombie.characters.IsoPlayer", false, cl), float.class, float.class, float.class);
                if (orphanContains.getReturnType() != boolean.class || (orphanContains.getModifiers() & psf) != psf
                        || orphanRecall.getReturnType() != void.class || (orphanRecall.getModifiers() & psf) != psf) {
                    throw new NoSuchMethodException("VehicleOrphanGuard signature");
                }
                System.out.println("vehicle orphan guard OK VehicleOrphanGuard.contains(ArrayList,Object)、"
                        + "setPosition(IsoPlayer,float,float,float) 簽名一致");
                var modelRebind = Class.forName("zombie.mdc.VehicleModelRebind", false, cl).getDeclaredMethod(
                        "adoptParts", Class.forName("zombie.vehicles.BaseVehicle", false, cl),
                        Class.forName("zombie.vehicles.VehicleParts", false, cl));
                if (modelRebind.getReturnType() != void.class || (modelRebind.getModifiers() & psf) != psf) {
                    throw new NoSuchMethodException("VehicleModelRebind.adoptParts signature");
                }
                System.out.println("vehicle model rebind OK VehicleModelRebind.adoptParts(BaseVehicle,VehicleParts) 簽名一致");
                Class<?> symbolMemo = Class.forName("zombie.mdc.MapSymbolMemo", false, cl);
                Class<?> ui = Class.forName("zombie.worldMap.UIWorldMap", false, cl);
                for (var sig : new Object[][]{
                        { "enter", new Class<?>[]{ Class.forName("zombie.worldMap.symbols.SymbolsRenderData", false, cl) }, void.class },
                        { "isSymbolVisible", new Class<?>[]{ Class.forName("zombie.worldMap.symbols.WorldMapSymbols", false, cl), ui,
                                Class.forName("zombie.worldMap.symbols.WorldMapBaseSymbol", false, cl) }, boolean.class },
                        { "getPlayerFaction", new Class<?>[]{ String.class }, Class.forName("zombie.characters.Faction", false, cl) },
                        { "hasSafehouse", new Class<?>[]{ String.class }, Class.forName("zombie.iso.areas.SafeHouse", false, cl) } }) {
                    var m = symbolMemo.getDeclaredMethod((String)sig[0], (Class<?>[])sig[1]);
                    if (m.getReturnType() != sig[2] || (m.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("MapSymbolMemo." + sig[0] + " signature");
                    }
                }
                System.out.println("map symbol memo OK MapSymbolMemo 四個手術簽名一致");
                Class<?> corpseBuffer = Class.forName("zombie.mdc.CorpseItemBuffer", false, cl);
                var corpseTempBuffer = corpseBuffer.getDeclaredMethod("tempBuffer", java.nio.ByteBuffer.class);
                var corpseAfterStore = corpseBuffer.getDeclaredMethod("afterStore",
                        Class.forName("zombie.inventory.InventoryItem", false, cl));
                if (corpseTempBuffer.getReturnType() != java.nio.ByteBuffer.class
                        || (corpseTempBuffer.getModifiers() & psf) != psf
                        || corpseAfterStore.getReturnType() != void.class
                        || (corpseAfterStore.getModifiers() & psf) != psf) {
                    throw new NoSuchMethodException("CorpseItemBuffer signature");
                }
                System.out.println("corpse item buffer OK CorpseItemBuffer.tempBuffer(ByteBuffer)、afterStore(InventoryItem) 簽名一致");
                if (!compat) {
                    Class<?> gridLock = Class.forName("zombie.mdc.MetaGridLock", false, cl);
                    var lockedRoom = gridLock.getDeclaredMethod("getRoomByID",
                            Class.forName("zombie.iso.IsoMetaGrid", false, cl), long.class);
                    var lockedRebuild = gridLock.getDeclaredMethod("clientProcessBuildings",
                            Class.forName("zombie.iso.areas.isoregion.metagrid.WorldRegionToMetaGrid", false, cl),
                            java.util.ArrayList.class);
                    if (lockedRoom.getReturnType() != Class.forName("zombie.iso.areas.IsoRoom", false, cl)
                            || (lockedRoom.getModifiers() & psf) != psf
                            || lockedRebuild.getReturnType() != void.class || (lockedRebuild.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("MetaGridLock signature");
                    }
                    System.out.println("metagrid lock OK MetaGridLock.getRoomByID(IsoMetaGrid,long)、"
                            + "clientProcessBuildings(WorldRegionToMetaGrid,ArrayList) 簽名一致");
                    Class<?> bloodIndex = Class.forName("zombie.mdc.BloodSplatIndex", false, cl);
                    Class<?> bloodChunk = Class.forName("zombie.iso.IsoChunk", false, cl);
                    Class<?> bloodQueue = Class.forName("zombie.core.utils.BoundedQueue", false, cl);
                    for (var sig : new Object[][]{
                            { "enter", new Class<?>[]{ bloodChunk, int.class, int.class, int.class, int.class }, void.class },
                            { "listSize", new Class<?>[]{ java.util.ArrayList.class }, int.class },
                            { "listGet", new Class<?>[]{ java.util.ArrayList.class, int.class }, Object.class },
                            { "queueSize", new Class<?>[]{ bloodQueue }, int.class },
                            { "queueGet", new Class<?>[]{ bloodQueue, int.class }, Object.class },
                            { "wrapQueue", new Class<?>[]{ bloodQueue }, bloodQueue },
                            { "wrapFade", new Class<?>[]{ java.util.ArrayList.class }, java.util.ArrayList.class } }) {
                        var m = bloodIndex.getDeclaredMethod((String)sig[0], (Class<?>[])sig[1]);
                        if (m.getReturnType() != sig[2] || (m.getModifiers() & psf) != psf) {
                            throw new NoSuchMethodException("BloodSplatIndex." + sig[0] + " signature");
                        }
                    }
                    System.out.println("blood splat index OK BloodSplatIndex 七個手術簽名一致");
                    var nullGuard = Class.forName("zombie.mdc.ItemModelNullGuard", false, cl).getDeclaredMethod("getModelScript",
                            Class.forName("zombie.scripting.ScriptManager", false, cl), String.class);
                    if (nullGuard.getReturnType() != Class.forName("zombie.scripting.objects.ModelScript", false, cl)
                            || (nullGuard.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("ItemModelNullGuard.getModelScript signature");
                    }
                    var heldGuard = Class.forName("zombie.mdc.ItemModelNullGuard", false, cl)
                            .getDeclaredMethod("tryCastTo", Object.class, Class.class);
                    if (heldGuard.getReturnType() != Object.class || (heldGuard.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("ItemModelNullGuard.tryCastTo signature");
                    }
                    System.out.println("item model null guard OK ItemModelNullGuard.getModelScript(ScriptManager,String)、"
                            + "tryCastTo(Object,Class) 簽名一致");
                    Class<?> surfaceGuard = Class.forName("zombie.mdc.SurfaceOffsetGuard", false, cl);
                    for (var sig : new Object[][]{
                            { "size", new Class<?>[]{ java.util.List.class }, int.class },
                            { "offsets", new Class<?>[]{ int[].class }, int[].class },
                            { "after", new Class<?>[]{ Class.forName("zombie.iso.IsoGridSquare", false, cl) }, void.class } }) {
                        var m = surfaceGuard.getDeclaredMethod((String)sig[0], (Class<?>[])sig[1]);
                        if (m.getReturnType() != sig[2] || (m.getModifiers() & psf) != psf) {
                            throw new NoSuchMethodException("SurfaceOffsetGuard." + sig[0] + " signature");
                        }
                    }
                    System.out.println("surface offset guard OK SurfaceOffsetGuard.size(List)、offsets(int[])、after(IsoGridSquare) 簽名一致");
                    var equipGuard = Class.forName("zombie.mdc.HeldItemEquipGuard", false, cl).getDeclaredMethod("send",
                            Class.forName("zombie.network.PacketTypes$PacketType", false, cl), Object[].class);
                    if (equipGuard.getReturnType() != void.class || (equipGuard.getModifiers() & psf) != psf) {
                        throw new NoSuchMethodException("HeldItemEquipGuard.send signature");
                    }
                    System.out.println("held item equip guard OK HeldItemEquipGuard.send(PacketType,Object[]) 簽名一致");
                }
                System.out.println("全部 " + lines.size() + " 個 class 連結驗證通過");
                return;
            }

            Class<?> lf = Class.forName("zombie.mdc.LogFilter", false, cl);
            // 跨類連結斷言：redirect helper 必須以「與 PatchConfig 改道簽名一致」的形式存在
            // （Class.forName 不會解析 INVOKESTATIC 的符號參照；缺了只會在執行期 NoSuchMethodError）
            Class<?> dt = Class.forName("zombie.debug.DebugType", false, cl);
            lf.getDeclaredMethod("warnFmt", dt, String.class, Object[].class);
            lf.getDeclaredMethod("errorFmt", dt, String.class, Object[].class);
            lf.getDeclaredMethod("warnObj", dt, Object.class);
            lf.getDeclaredMethod("log", String.class);
            Class<?> square = Class.forName("zombie.iso.IsoGridSquare", false, cl);
            Class<?> object = Class.forName("zombie.iso.IsoObject", false, cl);
            Class<?> zone = Class.forName("zombie.iso.zones.Zone", false, cl);
            if (lf.getDeclaredMethod("getLootRespawnZone", square).getReturnType() != zone) {
                throw new NoSuchMethodException("getLootRespawnZone return type");
            }
            lf.getDeclaredMethod("getLootRespawnContainerCount", object);
            System.out.println("helper OK 所有改道簽名一致");

            // 退役（2026-09-02）：登入量測 wrapper 的精確簽名／checked exception／stateless
            // 契約守門隨刀一併移除（歸因任務已完成）。見 patches.md 2i。

            Class<?> array = Class.forName("zombie.entity.util.Array", false, cl);
            Class<?> fastRemoval = Class.forName("zombie.mdc.FastIdentityArrayRemoval", false, cl);
            var indexedAdd = fastRemoval.getDeclaredMethod("add", array, Object.class);
            var indexedRemove = fastRemoval.getDeclaredMethod(
                    "remove", array, Object.class, boolean.class);
            int requiredModifiers = java.lang.reflect.Modifier.PUBLIC
                    | java.lang.reflect.Modifier.STATIC;
            if (indexedAdd.getReturnType() != void.class
                    || (indexedAdd.getModifiers() & requiredModifiers) != requiredModifiers) {
                throw new NoSuchMethodException("FastIdentityArrayRemoval.add signature/modifiers");
            }
            if (indexedRemove.getReturnType() != boolean.class
                    || (indexedRemove.getModifiers() & requiredModifiers) != requiredModifiers) {
                throw new NoSuchMethodException("FastIdentityArrayRemoval.remove signature/modifiers");
            }
            System.out.println("entity helper OK add/remove 精確簽名與 public static 契約一致");

            // 2026-08-08 受精蛋豁免退役：改道與 helper 簽名守門隨 patch 一併移除（見 patches.md 2n）。
        }
        System.out.println("全部 " + Files.readAllLines(manifest).size() + " 個 class 連結驗證通過");
    }
    private LoadCheck() {}
}
