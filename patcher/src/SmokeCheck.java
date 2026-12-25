import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * 守衛語意驗證（codex 要求的驗證門檻）：
 *  1. 行為 smoke＋負對照：原版 new hit.Zombie().process() 必拋 NPE（證明裸跑必炸）；
 *     修補版必須安靜返回（證明 guard 真的在 super 之前生效）。Fall.process(null) 同理。
 *  2. ASM 結構斷言：guard 序列位於方法最前、invokespecial Character.process 恰一次且在 guard 後、
 *     原 9 個 IsoZombie setter 未增減。
 */
public final class SmokeCheck {

    public static void main(String[] args) throws Exception {
        Path distJava = Path.of(args[0]);
        Path jar = Path.of(args[1]);
        if (args.length > 2 && (args[2].equals("client-core") || args[2].equals("client-profiler"))) {
            ClientModuleCheck.verify(distJava, jar, args[2]);
            System.out.println(args[2] + " 模組掛點驗證全數通過");
            return;
        }
        // 伺服器分析器變體：先驗兩處新掛點。預設變體再照正式 server 跑全部檢查（其餘手術與正式包相同）；最小包沒有別的手術，到這裡結束
        if (args.length > 2 && (args[2].equals("server-profiler") || args[2].equals("server-profiler-only"))) {
            ClientModuleCheck.verify(distJava, jar, "server-profiler");
            // MdcProfileCommand 照抄原版的 Unknown command 回覆，靠參數切分與各來源怎麼帶 connection 判斷來源：原版改了要重看
            String gs = "zombie/network/GameServer";
            if (shaLocks(jar, "server-profiler", new String[][]{
                {gs, "handleServerCommand", "(Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;", "e5817b14383c177274c5cf34b4d35b939cb66af83d0bbf3fc784a66bac7a6c50"},
                {gs, "rcon", "(Ljava/lang/String;)Ljava/lang/String;", "245c35a4277469ed1c6dbe98b07d1679483f4b7ad02d459bfe2b9ff86d5fde63"},
                {gs, "receiveReceiveCommand", "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V", "44b94ebdbbc7b915c787c6e4572f0f56140dae625ca2ff2baaa8be148585896d"},
                // Discord 指令頻道在自己的執行緒呼叫 rcon，靠「不在主執行緒」擋下；改成排進主執行緒就擋不住了
                {"zombie/network/DiscordBot", "receiveMessage", "(Lorg/javacord/api/event/message/MessageCreateEvent;)V", "24c82e9871869f5c28363e12e8ebc88f27cfe616e4c7707d1c84043b573fd09d"},
                {"zombie/commands/CommandBase", "<init>",
                        "(Ljava/lang/String;Lzombie/characters/Role;Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)V", "c16afe2b8615f2fe83125f4c025f443771900bd01fa6c3f392036e416db67bcd"},
                // 主控台佇列在 main 裡取出、以 connection null 派送：main 加了別的指令來源，清冊看不出來，靠這個鎖
                {gs, "main", "([Ljava/lang/String;)V", "f3b06bd70283eebd96c3a5b17c6b09a0568a931f62bc46e58ee237e3b8a20445"},
                // 兩個佇列的放入端：主控台只讀 stdin、RCON 驗過密碼才排進主執行緒；ClientModuleCheck 另鎖兩個佇列的全 jar 存取清冊
                {gs, "lambda$launchCommandHandler$0", "()V", "95909bf5b369d9a9ac470440c6789b2fcd527b1b3e622389b1f380a199c0fd46"},
                {"zombie/network/RCONServer$ClientThread", "handlePacket", "(IILjava/lang/String;)V", "4a9e80cd926b9df5780e0e61c8c969fcc796c54c9cde90a14da86c67c518ec7c"},
                {"zombie/network/RCONServer$ExecCommand", "update", "()V", "bafd6202975d349c8c5d2d255e321d9a976f8f7f7ce55eebf4576e9d0d73e155"},
            }) > 0) {
                System.exit(1);
            }
            if (args[2].equals("server-profiler-only")) {
                System.out.println("server-profiler-only 掛點驗證全數通過");
                return;
            }
            System.out.println("server-profiler 掛點驗證通過；接著跑正式 server 的全部檢查");
        }


        if (args.length > 2 && (args[2].equals("client") || args[2].equals("client-lowmem") || args[2].equals("client-compat"))) {
            if (clientChecks(distJava, jar, args[2].equals("client-lowmem"), args[2].equals("client-compat")) > 0) {
                System.exit(1);
            }
            System.out.println("client 守衛語意驗證全數通過");
            return;
        }

        int failed = 0;

        // ---- 1. 行為 smoke ----
        try (URLClassLoader patched = new URLClassLoader(
                     new URL[]{ distJava.toUri().toURL(), jar.toUri().toURL() }, ClassLoader.getPlatformClassLoader());
             URLClassLoader original = new URLClassLoader(
                     new URL[]{ jar.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {

            failed += expect("原版 Zombie.process() 必拋 NPE（負對照）",
                    invokeProcess(original, "zombie.network.fields.hit.Zombie", false), true);
            failed += expect("修補版 Zombie.process() 安靜返回",
                    invokeProcess(patched, "zombie.network.fields.hit.Zombie", false), false);
            failed += expect("原版 Fall.process(null) 必拋 NPE（負對照）",
                    invokeProcess(original, "zombie.network.fields.hit.Fall", true), true);
            failed += expect("修補版 Fall.process(null) 安靜返回",
                    invokeProcess(patched, "zombie.network.fields.hit.Fall", true), false);
            failed += check("未搬動固定物件保留 container count",
                    invokeLootContainerCount(patched, false) == 1);
            failed += check("搬動物件的 container count 強制為零",
                    invokeLootContainerCount(patched, true) == 0);
            failed += check("非 TownZone 固定容器 fallback 與搬動負對照",
                    checkLootZoneFallback(patched));

            // 載具預篩幾何純函數（點到線段平方距離；零 false-negative 的數學基礎）
            Class<?> prefilter = Class.forName("zombie.mdc.VehicleIntersectPrefilter", true, patched);
            Method distSq = prefilter.getMethod("distSqPointSegment",
                    float.class, float.class, float.class, float.class, float.class,
                    float.class, float.class, float.class, float.class);
            float onSeg = (Float)distSq.invoke(null, 5f,0f,0f, 0f,0f,0f, 10f,0f,0f);
            float perp = (Float)distSq.invoke(null, 5f,3f,0f, 0f,0f,0f, 10f,0f,0f);
            float beyond = (Float)distSq.invoke(null, 14f,0f,0f, 0f,0f,0f, 10f,0f,0f);
            float degen = (Float)distSq.invoke(null, 3f,4f,0f, 7f,7f,7f, 7f,7f,7f);
            failed += check("預篩幾何：線段上=0、垂距=9、端點外=16、退化線段=點距",
                    onSeg == 0f && perp == 9f && beyond == 16f
                    && Math.abs(degen - (16f + 9f + 49f)) < 1e-4f);

            // ---- W8 chunk 寫入閘：verify()/resolveMode() 純函式行為（不碰磁碟的可測核心）----
            Class<?> cwg = Class.forName("zombie.mdc.ChunkWriteGuard", true, patched);
            Method verifyM = cwg.getDeclaredMethod("verify", byte[].class, int.class);
            verifyM.setAccessible(true);
            Method modeM = cwg.getDeclaredMethod("resolveMode", String.class);
            modeM.setAccessible(true);
            // 依 42.20.2 格式手工組一個自洽 chunk buffer
            java.nio.ByteBuffer tb = java.nio.ByteBuffer.allocate(256);
            tb.put((byte) 0);
            tb.putInt(249);
            tb.putInt(0);      // len 佔位
            tb.putLong(0L);    // crc 佔位
            byte[] bodyBytes = new byte[64];
            for (int i = 0; i < bodyBytes.length; i++) {
                bodyBytes[i] = (byte) (i * 7 + 3);
            }
            tb.put(bodyBytes);
            int tlen = tb.position();
            java.util.zip.CRC32 tcrc = new java.util.zip.CRC32();
            tcrc.update(tb.array(), 17, tlen - 17);
            tb.position(5);
            tb.putInt(tlen);
            tb.putLong(tcrc.getValue());
            byte[] tArr = tb.array();
            failed += check("W8 verify：自洽 buffer → OK",
                    (Integer) verifyM.invoke(null, tArr, tlen) == 0);
            // A 組實案簽名：crc 欄位歸零（len 正確、body 完整）——必須被抓到
            byte[] aSig = tArr.clone();
            for (int i = 9; i < 17; i++) {
                aSig[i] = 0;
            }
            failed += check("W8 verify：A 組簽名（crc=0、len 正確）→ CRC_MISMATCH",
                    (Integer) verifyM.invoke(null, aSig, tlen) == 3);
            // len 欄位竄改 → LEN_MISMATCH（等價 vanilla checkLength）
            byte[] lSig = tArr.clone();
            lSig[8] ^= 1;
            failed += check("W8 verify：len 欄位不符 → LEN_MISMATCH",
                    (Integer) verifyM.invoke(null, lSig, tlen) == 2);
            // header-only／截斷寫入 → MALFORMED（len<=17 時空 body CRC=0 會與 crc 欄位 0 假相符，須先擋）
            failed += check("W8 verify：len<=17 → MALFORMED（防空 body 假相符）",
                    (Integer) verifyM.invoke(null, tArr, 17) == 1
                    && (Integer) verifyM.invoke(null, tArr, 10) == 1);
            failed += check("W8 resolveMode：null→enforce、0→off、2→observe、垃圾→enforce",
                    (Integer) modeM.invoke(null, (Object) null) == 1
                    && (Integer) modeM.invoke(null, "0") == 0
                    && (Integer) modeM.invoke(null, "2") == 2
                    && (Integer) modeM.invoke(null, "junk") == 1);
            // safeWrite 本體執行級 smoke（codex 審查補強：先前只測 verify() 純函式，
            // 擋下/委派/不可寫三條決策路徑從未真正跑過）。測試 JVM 未設 property → enforce。
            Method swExec = cwg.getDeclaredMethod("safeWrite", int.class, int.class, java.nio.ByteBuffer.class);
            swExec.setAccessible(true);
            Class<?> ckCls = Class.forName("zombie.network.ChunkChecksum", true, patched);
            Method setCk = ckCls.getMethod("setChecksum", int.class, int.class, long.class);
            Method getCk = ckCls.getMethod("getChecksumIfExists", int.class, int.class);
            // (1) A 組簽名 buffer → 擋下：無例外返回、不觸 vanilla 寫入、checksum 歸零
            setCk.invoke(null, 4242, 4242, 424242L);
            java.nio.ByteBuffer badBb = java.nio.ByteBuffer.wrap(aSig.clone());
            badBb.position(tlen);
            boolean blockedQuietly;
            try {
                swExec.invoke(null, 4242, 4242, badBb);
                blockedQuietly = true;
            } catch (java.lang.reflect.InvocationTargetException e) {
                blockedQuietly = false;
            }
            failed += check("W8 safeWrite 執行：損毀 buffer 靜默擋下（log 基礎設施故障不外逃）且 checksum 歸零",
                    blockedQuietly && (Long) getCk.invoke(null, 4242, 4242) == 0L);
            // (2) null buffer → UNWRITABLE 拒寫（vanilla 會先 truncate 舊檔再炸＝毀檔，拒寫是唯一不毀檔選項）
            boolean nullQuietly;
            try {
                swExec.invoke(null, 4243, 4243, (Object) null);
                nullQuietly = true;
            } catch (java.lang.reflect.InvocationTargetException e) {
                nullQuietly = false;
            }
            failed += check("W8 safeWrite 執行：null buffer → UNWRITABLE 拒寫（不進 vanilla 的 truncate 路徑）",
                    nullQuietly);
            // (3) 委派證明改用結構斷言（初版「必拋」設計實測會把垃圾寫進本機真實
            //     Zomboid 存檔目錄——ZomboidFileSystem 在測試 JVM 能完整初始化並寫檔成功。
            //     絕不可在測試中執行 OK 路徑）。safeWrite 恰 5 個 vanilla 委派點：
            //     MODE_OFF／anomaly fail-open／OK-observe／OK-enforce（快照）／flagged-observe。
            MethodNode gSw = method(distJava, "zombie/mdc/ChunkWriteGuard", "safeWrite",
                    "(IILjava/nio/ByteBuffer;)V");
            failed += check("W8 safeWrite 結構：恰 5 個 IsoChunk.SafeWrite 委派點（off/anomaly/ok-obs/ok-enf/flag-obs）",
                    countExactCalls(gSw, Opcodes.INVOKESTATIC, "zombie/iso/IsoChunk", "SafeWrite",
                            "(IILjava/nio/ByteBuffer;)V") == 5);

            // ---- W9 存檔管線隔離：私有池行為（42.21 起 CRC 兩刀隨官方修正退役，只剩私有池）----
            Class<?> csi = Class.forName("zombie.mdc.ChunkSaveIsolation", true, patched);
            // 私有池行為：殼每次全新（不入池）、buffer 歸還後重用、release 後 bb=null，
            // 且全程不動 ClientChunkRequest 全域池（隔離的定義本身）。
            // 42.20.3 起 vanilla 刪除整個重試機制（Chunk.retriesCount／MAX_CHUNK_SEND_TRIES／
            // getRetryChunk 移除），且 getChunk 不再重置任何欄位（池回收殼帶舊值直接出租）。
            // 零值新殼安全的真正依據不是「欄位預設值＝vanilla 重置後狀態」，而是消費端
            // 先寫後讀：addLoadedJob 使用前寫 wx/wy、getByteBuffer 指派 bb，存檔路徑只讀
            // wx/wy/bb——該依據由下方 W9 vanilla 前提的 PUTFIELD census 釘死。
            Class<?> ccrClsR = Class.forName("zombie.network.ClientChunkRequest", true, patched);
            Class<?> chunkClsR = Class.forName("zombie.network.ClientChunkRequest$Chunk", true, patched);
            Method gcM = csi.getMethod("getChunk", ccrClsR);
            Method gbM = csi.getMethod("getByteBuffer", ccrClsR, chunkClsR);
            Method rcM = csi.getMethod("releaseChunk", ccrClsR, chunkClsR);
            java.lang.reflect.Field fcField = ccrClsR.getDeclaredField("freeChunks");
            fcField.setAccessible(true);
            java.lang.reflect.Field fbField = ccrClsR.getDeclaredField("freeBuffers");
            fbField.setAccessible(true);
            int fcBefore = ((java.util.Collection<?>) fcField.get(null)).size();
            int fbBefore = ((java.util.Collection<?>) fbField.get(null)).size();
            Object pc1 = gcM.invoke(null, new Object[]{null});
            gbM.invoke(null, new Object[]{null, pc1});
            java.lang.reflect.Field bbField = chunkClsR.getField("bb");
            Object pb1 = bbField.get(pc1);
            rcM.invoke(null, new Object[]{null, pc1});
            boolean bbNulled = bbField.get(pc1) == null;
            Object pc2 = gcM.invoke(null, new Object[]{null});
            boolean freshBbNull = bbField.get(pc2) == null;   // 新殼 bb 必為欄位預設 null（在 getByteBuffer 指派前探測）
            gbM.invoke(null, new Object[]{null, pc2});
            // codex 對抗審查修正：殼不入池（fresh shell）——vanilla update() 的無同步
            // savedChunks 可雙重 release，入池殼會被二次出租；buffer 則重用
            failed += check("W9 私有池：殼每次全新（不入池）、新殼 bb 預設 null、buffer 重用、歸還 null bb",
                    pb1 != null && bbNulled && pc2 != pc1
                    && freshBbNull && bbField.get(pc2) == pb1);
            failed += check("W9 隔離定義：私有池全程往返後 ClientChunkRequest 全域池計數不變",
                    ((java.util.Collection<?>) fcField.get(null)).size() == fcBefore
                    && ((java.util.Collection<?>) fbField.get(null)).size() == fbBefore);
            // 雙重歸還冪等：同一殼 release 兩次，buffer 只入池一次（synchronized 原子摘取）
            java.lang.reflect.Field privBufsField = csi.getDeclaredField("BUFFERS");
            privBufsField.setAccessible(true);
            int privBefore = ((java.util.Collection<?>) privBufsField.get(null)).size();
            rcM.invoke(null, new Object[]{null, pc2});
            rcM.invoke(null, new Object[]{null, pc2});
            failed += check("W9 雙重歸還冪等：release 兩次只入池一次、bb 維持 null",
                    ((java.util.Collection<?>) privBufsField.get(null)).size() == privBefore + 1
                    && bbField.get(pc2) == null);

            // ---- W3 效能第三波行為 smoke（W3-2 已撤刀：microbenchmark 實測 memo 為淨劣化）----
            // W3-1 stagger：任意 onlineId（含負短整數極端）在任意連續 PERIOD(=3) 個 tick 內恰命中一次
            Class<?> throttle = Class.forName("zombie.mdc.ZombieAuthThrottle", true, patched);
            Method due = throttle.getDeclaredMethod("dueThisTick", long.class, short.class);
            due.setAccessible(true);
            boolean staggerOk = true;
            for (short id : new short[]{Short.MIN_VALUE, (short) -1, (short) 0, (short) 1, (short) 7, Short.MAX_VALUE}) {
                for (long base = 0; base < 8 && staggerOk; base++) {
                    int hits = 0;
                    for (long t = base; t < base + 3; t++) {
                        if ((Boolean) due.invoke(null, t, id)) {
                            hits++;
                        }
                    }
                    staggerOk = hits == 1;
                }
            }
            failed += check("W3-1 stagger：任意 onlineId（含負）任意連續 3 tick 恰命中 1 次", staggerOk);
            Method observe = throttle.getDeclaredMethod("observe", long.class);
            observe.setAccessible(true);
            long ob0 = (Long) observe.invoke(null, 1_000_000L);
            long ob1 = (Long) observe.invoke(null, 1_000_010L);
            long ob2 = (Long) observe.invoke(null, 1_000_060L);
            failed += check("W3-1 pass 邊界偵測：<50ms 不推進、>=50ms 推進一格",
                    ob1 == ob0 && ob2 == ob0 + 1);
            // code review MAJOR-1 釘子：100ms 長 pass（呼叫間隔 10ms）只推進進場那一格
            long b0 = (Long) observe.invoke(null, 2_000_000L);
            for (long t = 2_000_010L; t <= 2_000_100L; t += 10L) {
                observe.invoke(null, t);
            }
            failed += check("W3-1 長 pass 內不重複推進（防步進共振餓死）",
                    (Long) observe.invoke(null, 2_000_100L) == b0);
            // 快 tick 保底：呼叫間隔 30ms（<50 永不觸發 pass 邊界）時，250ms fallback 仍推進
            long c0 = (Long) observe.invoke(null, 3_000_000L);
            long cEnd = c0;
            for (long t = 3_000_030L; t <= 3_000_300L; t += 30L) {
                cEnd = (Long) observe.invoke(null, t);
            }
            failed += check("W3-1 快 tick 保底：30ms 間隔跨 300ms 恰推進一次", cEnd == c0 + 1);

            // W3-3 threshold 純函式：下限 12、動態跟隨 spottingDist、MAX_VALUE 在 float domain 安全
            Class<?> spotPre = Class.forName("zombie.characters.animals.behavior.AnimalSpottedPrefilter", true, patched);
            Method th = spotPre.getDeclaredMethod("thresholdOf", int.class);
            th.setAccessible(true);
            boolean thOk = (Float) th.invoke(null, 10) == 12.0F
                    && (Float) th.invoke(null, 50) == 52.0F
                    && (Float) th.invoke(null, 0) == 12.0F
                    && (Float) th.invoke(null, Integer.MAX_VALUE) > 2.0e9F;
            failed += check("W3-3 threshold：下限 12、跟隨 spottingDist、MAX_VALUE 安全", thOk);

            // W3-4 server 短路：null vehicle 亦回 true（證明 server 路徑零解參考）
            Class<?> gameServer = Class.forName("zombie.network.GameServer", true, patched);
            Field srvField = gameServer.getField("server");
            boolean prevSrv = srvField.getBoolean(null);
            srvField.setBoolean(null, true);
            try {
                Class<?> gate = Class.forName("zombie.mdc.VehicleCouldSeeGate", true, patched);
                Class<?> baseVehCls = Class.forName("zombie.vehicles.BaseVehicle", false, patched);
                Method gm = gate.getMethod("couldSeeIntersectedSquare", baseVehCls, int.class);
                failed += check("W3-4 server 短路：null vehicle 亦回 true（零解參考）",
                        (Boolean) gm.invoke(null, null, 0));
            } finally {
                srvField.setBoolean(null, prevSrv);
            }

            // W23 名額判定純函式：名次 < max 放行、超額拒絕、新帳號看既有數、PriorityLogin 豁免、max=1 邊界
            Class<?> gate = Class.forName("zombie.network.MdcAccountGate", true, patched);
            Class<?> rowCls = Class.forName("zombie.network.MdcAccountGate$Row", true, patched);
            java.lang.reflect.Constructor<?> rowCtor = rowCls.getDeclaredConstructor(String.class, boolean.class);
            rowCtor.setAccessible(true);
            Method allowed = gate.getDeclaredMethod("allowed", java.util.List.class, String.class, int.class);
            allowed.setAccessible(true);
            java.util.List<Object> two = java.util.List.of(rowCtor.newInstance("newest", false),
                    rowCtor.newInstance("older", false));
            java.util.List<Object> withAdmin = java.util.List.of(rowCtor.newInstance("newest", false),
                    rowCtor.newInstance("admin", true));
            boolean gateOk = (Boolean) allowed.invoke(null, two, "newest", 1)
                    && !(Boolean) allowed.invoke(null, two, "older", 1)
                    && (Boolean) allowed.invoke(null, two, "older", 2)
                    && !(Boolean) allowed.invoke(null, two, "brand-new", 2)
                    && (Boolean) allowed.invoke(null, java.util.List.of(), "brand-new", 1)
                    && (Boolean) allowed.invoke(null, withAdmin, "admin", 1)
                    && (Boolean) allowed.invoke(null, withAdmin, "third", 1);
            failed += check("W23 名額判定：最近登入前 max 名放行、其餘拒、新帳號依既有數、PriorityLogin 豁免", gateOk);

        }

        // ---- 2. 結構斷言 ----
        MethodNode zp = method(distJava, "zombie/network/fields/hit/Zombie", "process", "()V");
        AbstractInsnNode[] zh = firstReal(zp, 4);
        boolean zGuard = zh[0] instanceof VarInsnNode v0 && v0.getOpcode() == Opcodes.ALOAD && v0.var == 0
                && zh[1] instanceof MethodInsnNode m1 && m1.name.equals("getZombie")
                && zh[2] instanceof JumpInsnNode j2 && j2.getOpcode() == Opcodes.IFNONNULL
                && zh[3].getOpcode() == Opcodes.RETURN;
        failed += check("Zombie.process guard 序列在方法最前", zGuard);
        int superIdx = -1, guardEnd = zp.instructions.indexOf(zh[3]);
        int superCount = 0, setterCount = 0;
        for (AbstractInsnNode in : zp.instructions) {
            if (in instanceof MethodInsnNode mi) {
                if (mi.getOpcode() == Opcodes.INVOKESPECIAL
                        && mi.owner.equals("zombie/network/fields/hit/Character") && mi.name.equals("process")) {
                    superCount++;
                    superIdx = zp.instructions.indexOf(mi);
                }
                if (mi.owner.equals("zombie/characters/IsoZombie") && mi.name.startsWith("set")) {
                    setterCount++;
                }
            }
        }
        failed += check("super.process 恰一次且在 guard 之後", superCount == 1 && superIdx > guardEnd);
        failed += check("IsoZombie setter 恰 9 個（未增減）", setterCount == 9);

        MethodNode fp = method(distJava, "zombie/network/fields/hit/Fall",
                "process", "(Lzombie/characters/IsoGameCharacter;)V");
        AbstractInsnNode[] fh = firstReal(fp, 3);
        boolean fGuard = fh[0] instanceof VarInsnNode fv && fv.getOpcode() == Opcodes.ALOAD && fv.var == 1
                && fh[1] instanceof JumpInsnNode fj && fj.getOpcode() == Opcodes.IFNONNULL
                && fh[2].getOpcode() == Opcodes.RETURN;
        failed += check("Fall.process guard 序列在方法最前", fGuard);

        MethodNode loot = method(distJava, "zombie/LootRespawn", "respawnInChunk", "(Lzombie/iso/IsoChunk;)V");
        failed += check("LootRespawn zone gate 只改道一次",
                countCalls(loot, "zombie/mdc/LogFilter", "getLootRespawnZone") == 1
                && countCalls(loot, "zombie/iso/IsoGridSquare", "getZone") == 0);
        failed += check("LootRespawn container filter 只改道一次",
                countCalls(loot, "zombie/mdc/LogFilter", "getLootRespawnContainerCount") == 1
                && countCalls(loot, "zombie/iso/IsoObject", "getContainerCount") == 0);
        failed += check("安全屋仍由原版每次動態判斷",
                countCalls(loot, "zombie/iso/areas/SafeHouse", "getSafeHouse") == 1);

        MethodNode containerFilter = method(distJava, "zombie/mdc/LogFilter", "getLootRespawnContainerCount",
                "(Lzombie/iso/IsoObject;)I");
        failed += check("容器 filter 同時檢查 moved flag 並保留原 count",
                countCalls(containerFilter, "zombie/iso/IsoObject", "isMovedThumpable") == 1
                && countCalls(containerFilter, "zombie/iso/IsoObject", "getContainerCount") == 1);

        // 42.20.2 官方收編：popman buffer 隔離與 clamp 斷言隨 patch 退役（readByteBuffer 官方隔離）。

        // ---- 常數手術的語境鎖（回歸測試：命中數守門只數數量，擋不住改到同方法的另一條算式）----
        // 42.20 實例：壓力算式從 changeStress(radius / 20.0F) 改寫成 changeStress(radius * 0.05F)，
        // 同時新增 fleeDistance = radius * 3.0F + 20.0F——respondToSound 內仍剛好有一個 20.0f，
        // 舊的 ConstChange(20.0f, 60.0f) 會通過 expectedHits==1 卻改到野生動物逃跑距離。
        String animal = "zombie/characters/animals/IsoAnimal";
        MethodNode sound = method(distJava, animal, "respondToSound", "()V");
        failed += check("聲音壓力常數落在 FMUL→changeStress 這條路徑",
                countConstContext(sound, 1.0f / 60.0f, Opcodes.FMUL, animal, "changeStress", 1) == 1);
        failed += check("原乘數 0.05f 已不存在（未半改）",
                countConstThen(sound, 0.05f, -1) == 0);
        failed += check("逃跑距離的 20.0f→FADD 未被動（假陽性負對照）",
                countConstThen(sound, 20.0f, Opcodes.FADD) == 1);

        // W48 動物聽覺掃描量測（docs/patches.md 2bk）。原版前提：伺服器分支掃全域 soundList（client 才用 chunk 清單），
        // 全 jar 只有 respondToSound 呼叫 getSoundAnimal——TIS 改成 chunk 清單或新增呼叫點時紅，量測要重新評估。
        String wsm = "zombie/WorldSoundManager";
        String soundDesc = "(L" + animal + ";)L" + wsm + "$WorldSound;";
        String animalSoundProbe = "zombie/mdc/AnimalSoundProbe";
        String animalSoundProbeDesc = "(L" + wsm + ";L" + animal + ";)L" + wsm + "$WorldSound;";
        MethodNode vGetSoundAnimal = methodFromJar(jar, wsm, "getSoundAnimal", soundDesc);
        MethodNode vSound = methodFromJar(jar, animal, "respondToSound", "()V");
        failed += check("W48 原版前提：getSoundAnimal 讀 GameServer.server 一次、全域 soundList 一次；全 jar 呼叫點恰 1",
                countExactFields(vGetSoundAnimal, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z") == 1
                && countExactFields(vGetSoundAnimal, Opcodes.GETFIELD, wsm, "soundList", "Ljava/util/List;") == 1
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, wsm, "getSoundAnimal", soundDesc) == 1
                && countExactCalls(vSound, Opcodes.INVOKEVIRTUAL, wsm, "getSoundAnimal", soundDesc) == 1);
        MethodNode probeGet = method(distJava, animalSoundProbe, "getSoundAnimal", animalSoundProbeDesc);
        String animalSoundIndex = "zombie/mdc/AnimalSoundIndex";
        failed += check("W48 改道：respondToSound 原呼叫歸零、改道恰 1、真指令數不變；probe 只經索引查詢一次、不直接呼叫原版、零 Rand",
                countExactCalls(sound, Opcodes.INVOKEVIRTUAL, wsm, "getSoundAnimal", soundDesc) == 0
                && countExactCalls(sound, Opcodes.INVOKESTATIC, animalSoundProbe, "getSoundAnimal", animalSoundProbeDesc) == 1
                && realInsnCount(sound) == realInsnCount(vSound)
                && countExactCalls(probeGet, Opcodes.INVOKESTATIC, animalSoundIndex, "getSoundAnimal", animalSoundProbeDesc) == 1
                && countExactCalls(probeGet, Opcodes.INVOKEVIRTUAL, wsm, "getSoundAnimal", soundDesc) == 0
                && probeGet.tryCatchBlocks.stream().allMatch(tcb -> "java/lang/RuntimeException".equals(tcb.type))
                && classNode(distJava, animalSoundProbe).methods.stream()
                        .mapToInt(m -> countCallsToOwner(m, "zombie/core/random/Rand")).sum() == 0);
        // W48-2 空間索引：索引照抄原版的逐聲音算式，原版 getSoundAnimal 任何改動（算式、條件、比較方向）都要重新核對等價，
        // 故釘整個方法的指令文字雜湊；soundList 只由建構子寫入一次且包裝緊接在 new ArrayList() 之後。
        MethodNode vWsmInit = methodFromJar(jar, wsm, "<init>", "()V");
        MethodNode pWsmInit = method(distJava, wsm, "<init>", "()V");
        String soundListWrapDesc = "(Ljava/util/List;)Ljava/util/List;";
        failed += check("W48-2 原版 getSoundAnimal 指令文字與核對時相同（sha256 " + GET_SOUND_ANIMAL_SHA.substring(0, 12) + "…）",
                sha256Hex(methodText(vGetSoundAnimal)).equals(GET_SOUND_ANIMAL_SHA));
        failed += check("W48-2 建構子唯一 PUTFIELD soundList：原版前為 new ArrayList()，手術後緊接 wrap、真指令恰 +1、移除 wrap 後逐字不變",
                jarWideFieldReadCensus(jar, Opcodes.PUTFIELD, wsm, "soundList") == 1
                && putWrapOk(vWsmInit, pWsmInit, wsm, "soundList", "java/util/ArrayList",
                        animalSoundIndex, "wrapSoundList", soundListWrapDesc)
                && wrapsStripToVanilla(vWsmInit, pWsmInit, new String[][]{{animalSoundIndex, "wrapSoundList", soundListWrapDesc}})
                && realInsnCount(pWsmInit) == realInsnCount(vWsmInit) + 1);
        MethodNode indexConsider = method(distJava, animalSoundIndex, "consider", "(I)V");
        MethodNode indexGet = method(distJava, animalSoundIndex, "getSoundAnimal", animalSoundProbeDesc);
        MethodNode indexLocked = classNode(distJava, animalSoundIndex).methods.stream()
                .filter(m -> m.name.equals("lockedQuery")).findFirst().orElseThrow();
        failed += check("W48-2 helper：逐聲音算式呼叫原版同一個 DistanceToSquared(FFFFFF)F 一次；查詢只接 RuntimeException、入口只有鎖的 handler；零 Rand",
                countExactCalls(indexConsider, Opcodes.INVOKESTATIC, "zombie/iso/IsoUtils", "DistanceToSquared", "(FFFFFF)F") == 1
                && countExactCalls(vGetSoundAnimal, Opcodes.INVOKESTATIC, "zombie/iso/IsoUtils", "DistanceToSquared", "(FFFFFF)F") == 1
                && indexLocked.tryCatchBlocks.stream().allMatch(tcb -> "java/lang/RuntimeException".equals(tcb.type))
                && indexGet.tryCatchBlocks.stream().allMatch(tcb -> tcb.type == null)
                && countOpcode(indexGet, Opcodes.MONITORENTER) == 1
                && classNode(distJava, animalSoundIndex).methods.stream()
                        .mapToInt(m -> countCallsToOwner(m, "zombie/core/random/Rand")).sum() == 0);
        // 索引依賴「聲音在清單中時位置／半徑／音量不被原地改寫、旗標只可能被關掉」。(1) 這些欄位的全 jar PUTFIELD 全部位於
        // WorldSound 的 init 多載內（逐方法加總等於全 jar 總數）；唯一例外是 BodyDamage.TriggerSneezeCough 在 addSound 後把
        // stressAnimals 設 false——consider() 每次即時重查旗標，關掉只會少一個候選，與原版一致。(2) 物件池呼叫數：全 jar getNew 2
        // （addSound、IsoAnimal 自己的複本）、release 3（update、IsoAnimal 複本兩處）。「init 只作用在剛取出的物件、update 先 remove 再
        // release、KillCell releaseAll 後立刻 clear」是 42.20.4 人工查核的前提，這裡只釘呼叫數；數字一變即紅，需重新人工核對。
        String wsound = wsm + "$WorldSound";
        ClassNode vWorldSound = classNodeFromJar(jar, wsound);
        boolean soundFieldsInitOnly = true;
        for (String f : new String[]{"x", "y", "z", "radius", "volume", "stresshumans", "stressAnimals"}) {
            String fDesc = f.startsWith("stress") ? "Z" : "I";
            int inInit = vWorldSound.methods.stream().filter(m -> m.name.equals("init"))
                    .mapToInt(m -> countExactFields(m, Opcodes.PUTFIELD, wsound, f, fDesc)).sum();
            int census = jarWideFieldReadCensus(jar, Opcodes.PUTFIELD, wsound, f);
            soundFieldsInitOnly &= inInit == 2 && census == (f.equals("stressAnimals") ? 3 : 2);
        }
        MethodNode sneeze = methodFromJar(jar, "zombie/characters/BodyDamage/BodyDamage", "TriggerSneezeCough", "()V");
        String soundRet = ")L" + wsound + ";";
        failed += check("W48-2 原版前提：WorldSound 位置／半徑／音量／旗標只在 init 多載內寫入（stressAnimals 另只有 TriggerSneezeCough 寫 false）；"
                        + "getNew 呼叫 2、release 呼叫 3",
                soundFieldsInitOnly
                && countExactFields(sneeze, Opcodes.PUTFIELD, wsound, "stressAnimals", "Z") == 1
                && prevReal(onlyPutField(sneeze, wsound, "stressAnimals")).getOpcode() == Opcodes.ICONST_0
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, wsm, "getNew", "(" + soundRet) == 2
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, wsm, "release", "(L" + wsound + ";" + soundRet) == 3);

        MethodNode stress = method(distJava, animal, "updateStress", "()V");
        failed += check("閒置衰減常數落在 FDIV→FNEG→changeStress 這條路徑",
                countConstContext(stress, 2750.0f, Opcodes.FDIV, animal, "changeStress", 2) == 1);
        failed += check("原除數 5500.0f 已不存在（未半改）",
                countConstThen(stress, 5500.0f, -1) == 0);

        MethodNode killed = method(distJava, animal, "killed", "(Lzombie/characters/IsoPlayer;)V");
        String rand = "zombie/core/random/Rand";
        failed += check("屠宰連鎖上限落在 Rand.Next 的上界",
                countConstContext(killed, 15.0f, -1, rand, "Next", 1) == 1);
        failed += check("Rand.Next 下界 10.0f 保留、DistToProper 的 10.0f 未被誤中",
                countConstContext(killed, 10.0f, -1, rand, "Next", 1) == 1
                && countConstThen(killed, 10.0f, -1) == 2
                && countConstThen(killed, 30.0f, -1) == 0);

        // 42.20：consistency log 位於 interface default method；派送 bridge 雖接管 PacketType 的
        // 最後派送，anticheat warn／sync 仍須保持原版，於下方 dispatch 斷言直接驗證。
        MethodNode inconsistent = method(distJava, "zombie/network/packets/INetworkPacket",
                "logInconsistentPacket", "(Lzombie/network/IConnection;Lzombie/network/PacketTypes$PacketType;)V");
        failed += check("consistency log 改道恰一次且原 warn 歸零",
                countExactCalls(inconsistent, Opcodes.INVOKESTATIC, "zombie/mdc/LogFilter", "warnFmt",
                        "(Lzombie/debug/DebugType;Ljava/lang/String;[Ljava/lang/Object;)V") == 1
                && countExactCalls(inconsistent, Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType", "warn",
                        "(Ljava/lang/String;[Ljava/lang/Object;)V") == 0);

        // 抑噪 #11：ConnectionPlayer.parse 只把那一個 error(format, args) 改道，其餘指令與 frames 照原版（含緊接的 return）；
        // 原版方法內恰一個這種 error，format 常數就是抑噪 #11 的字串。set 的 error(Object) 不動。
        String n11Cls = "zombie/network/fields/character/ConnectionPlayer";
        String n11Desc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String n11Vanilla = methodText(methodFromJar(jar, n11Cls, "parse", n11Desc));
        String n11Error = "INVOKEVIRTUAL zombie/debug/DebugType.error (Ljava/lang/String;[Ljava/lang/Object;)V";
        failed += check("抑噪#11 vanilla 前提：parse 恰一個 error(format, args)，format 是 wrong player connection index (%d)",
                n11Vanilla.split(java.util.regex.Pattern.quote(n11Error), -1).length == 2
                && n11Vanilla.contains("LDC \"wrong player connection index (%d)\""));
        failed += check("抑噪#11 同形改道到 LogFilter.errorFmt，其餘指令與 frames 保留；set 不動",
                n11Vanilla.replace(n11Error,
                        "INVOKESTATIC zombie/mdc/LogFilter.errorFmt (Lzombie/debug/DebugType;Ljava/lang/String;[Ljava/lang/Object;)V")
                        .equals(methodText(method(distJava, n11Cls, "parse", n11Desc)))
                && methodText(methodFromJar(jar, n11Cls, "set", "(Lzombie/characters/IsoPlayer;)V"))
                        .equals(methodText(method(distJava, n11Cls, "set", "(Lzombie/characters/IsoPlayer;)V"))));

        // 退役（2026-09-02）：登入／join 卡頓量測的全部結構斷言（LoginPacket 三個 DB
        // wrapper、CreatePlayerPacket 四個重活、REJOIN_TOTAL／REJOIN_LOAD_CHARACTER）。
        // 歸因任務已完成、正式服 REJOIN_TOTAL 常態 5–13ms，量測刀隨斷言一併移除。
        // 詳見 docs/patches.md 2i；復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

        String array = "zombie/entity/util/Array";
        String fastRemoval = "zombie/mdc/FastIdentityArrayRemoval";
        String addDesc = "(Ljava/lang/Object;)V";
        String indexedAddDesc = "(Lzombie/entity/util/Array;Ljava/lang/Object;)V";
        String removeDesc = "(Ljava/lang/Object;Z)Z";
        String indexedRemoveDesc = "(Lzombie/entity/util/Array;Ljava/lang/Object;Z)Z";
        MethodNode engineAdd = method(distJava, "zombie/entity/EngineEntityManager",
                "addEntityInternal", "(Lzombie/entity/GameEntity;)V");
        MethodNode engineRemove = method(distJava, "zombie/entity/EngineEntityManager",
                "removeEntityInternal", "(Lzombie/entity/GameEntity;)V");
        MethodNode bucketMembership = method(distJava, "zombie/entity/EntityBucket",
                "updateMembership", "(Lzombie/entity/GameEntity;)V");
        failed += check("EngineEntityManager add/remove 各只改道一次且原呼叫歸零",
                countExactCalls(engineAdd, Opcodes.INVOKESTATIC,
                        fastRemoval, "add", indexedAddDesc) == 1
                && countExactCalls(engineAdd, Opcodes.INVOKEVIRTUAL,
                        array, "add", addDesc) == 0
                && countExactCalls(engineRemove, Opcodes.INVOKESTATIC,
                        fastRemoval, "remove", indexedRemoveDesc) == 1
                && countExactCalls(engineRemove, Opcodes.INVOKEVIRTUAL,
                        array, "removeValue", removeDesc) == 0);
        failed += check("EntityBucket add/remove 各只改道一次且原呼叫歸零",
                countExactCalls(bucketMembership, Opcodes.INVOKESTATIC,
                        fastRemoval, "add", indexedAddDesc) == 1
                && countExactCalls(bucketMembership, Opcodes.INVOKESTATIC,
                        fastRemoval, "remove", indexedRemoveDesc) == 1
                && countExactCalls(bucketMembership, Opcodes.INVOKEVIRTUAL,
                        array, "add", addDesc) == 0
                && countExactCalls(bucketMembership, Opcodes.INVOKEVIRTUAL,
                        array, "removeValue", removeDesc) == 0);

        ClassNode fastRemovalNode = classNode(distJava, fastRemoval);
        ClassNode stateNode = classNode(distJava, fastRemoval + "$State");
        failed += check("entity helper 不使用 IdentityHashMap",
                !containsUtf8(distJava, fastRemoval, "java/util/IdentityHashMap")
                && !containsUtf8(distJava, fastRemoval + "$State", "java/util/IdentityHashMap"));
        failed += check("entity helper static state 僅 weak registry 或 primitive",
                staticFieldsAreWeakOrPrimitive(fastRemovalNode));
        failed += check("entity State 不持有 Array／GameEntity，欄位僅 primitive Trove",
                stateFieldsArePrimitiveOnly(stateNode)
                && !containsUtf8(distJava, fastRemoval + "$State", "zombie/entity/util/Array")
                && !containsUtf8(distJava, fastRemoval + "$State", "zombie/entity/GameEntity"));
        failed += check("entity helper 未重新引入 setAutoCompactionFactor（2026-08-06 墓碑飽和事故）",
                !containsUtf8(distJava, fastRemoval, "setAutoCompactionFactor")
                && !containsUtf8(distJava, fastRemoval + "$State", "setAutoCompactionFactor"));

        // ---- W5 容器環防崩潰守衛：2026-11-10 隨 42.22.2 官方修正退役（docs/patches.md 2q）----
        // 釘住官方修法：兩個方法都改成 `depth < 16` 的有界迴圈，零自身遞迴＝不會再 StackOverflowError。
        // 轉紅＝原版又回到遞迴寫法，W5 要復活（git checkout 3f79700 -- <PatchConfig 註解列的檔案>）。
        String icCls = "zombie/inventory/ItemContainer";
        String getCharDesc = "()Lzombie/characters/IsoGameCharacter;";
        String inCharDesc = "(Lzombie/characters/IsoGameCharacter;)Z";
        MethodNode vGetChar = methodFromJar(jar, icCls, "getCharacter", getCharDesc);
        MethodNode vInChar = methodFromJar(jar, icCls, "isInCharacterInventory", inCharDesc);
        failed += check("W5 退役前提：getCharacter／isInCharacterInventory 零自身遞迴、各有 bipush 16 迴圈上限",
                countExactCalls(vGetChar, Opcodes.INVOKEVIRTUAL, icCls, "getCharacter", getCharDesc) == 0
                && countExactCalls(vInChar, Opcodes.INVOKEVIRTUAL, icCls, "isInCharacterInventory", inCharDesc) == 0
                && countIntConst(vGetChar, 16) >= 1 && countIntConst(vInChar, 16) >= 1);

        // ---- W41 跨執行緒 processItems 寫入改道（W5-2 已於 2026-09-27 退役）----
        // 存在理由：BaseVehicle.setCurrentKey（VehiclesDB2 在 ServerPlayersVehicles 執行緒載車時呼叫）
        // 經 ItemContainer.addItem → AddItem 直接呼叫 IsoCell.addToProcessItems。
        String invItemCls = "zombie/inventory/InventoryItem";
        String piGuardCls = "zombie/mdc/ProcessItemsGuard";
        String addOneDesc = "(L" + invItemCls + ";)V";
        boolean keyViaAddItem = classNodeFromJar(jar, "zombie/vehicles/BaseVehicle").methods.stream()
                .filter(m -> m.name.equals("setCurrentKey"))
                .anyMatch(m -> countCallsToOwner(m, icCls) > 0);
        failed += check("W41 vanilla BaseVehicle.setCurrentKey 經 ItemContainer 加入鑰匙", keyViaAddItem);
        for (String w41Desc : new String[]{"(L" + invItemCls + ";)L" + invItemCls + ";",
                "(Ljava/lang/String;)L" + invItemCls + ";"}) {
            MethodNode vAdd = methodFromJar(jar, icCls, "AddItem", w41Desc);
            failed += check("W41 AddItem" + w41Desc + " 唯一 addToProcessItems 同形改道，其餘指令與 frames 保留",
                    countExactCalls(vAdd, Opcodes.INVOKEVIRTUAL, invItemCls, "addToProcessItems", "()V") == 1
                    && methodText(vAdd).replace(
                            "INVOKEVIRTUAL " + invItemCls + ".addToProcessItems ()V",
                            "INVOKESTATIC " + piGuardCls + ".addToProcessItems (L" + invItemCls + ";)V")
                            .equals(methodText(method(distJava, icCls, "AddItem", w41Desc))));
        }
        MethodNode vBlind = methodFromJar(jar, icCls, "AddItemBlind", "(L" + invItemCls + ";)L" + invItemCls + ";");
        failed += check("W41 AddItemBlind 不經 processItems、保持 vanilla",
                countExactCalls(vBlind, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "addToProcessItems", addOneDesc) == 0
                && methodText(vBlind).equals(methodText(method(distJava, icCls, "AddItemBlind",
                        "(L" + invItemCls + ";)L" + invItemCls + ";"))));


        // ---- W6 地圖格載入捕手（IsoChunk.doLoadGridsquare 的 addToWorld 改道）----
        String chunkCls = "zombie/iso/IsoChunk";
        String isoObjCls = "zombie/iso/IsoObject";
        String loadGuardCls = "zombie/mdc/ChunkLoadGuard";
        String loadGuardDesc = "(Lzombie/iso/IsoObject;)V";
        String movingObjCls = "zombie/iso/IsoMovingObject";
        String vehicleCls = "zombie/vehicles/BaseVehicle";
        String movingGuardDesc = "(Lzombie/iso/IsoMovingObject;)V";
        MethodNode vLoadSquare = methodFromJar(jar, chunkCls, "doLoadGridsquare", "()V");
        // vanilla 前提要列**全部三個** owner。初版只數 IsoObject，於是「僅此一處」這句話
        // 是 countExactCalls 的 owner 過濾造成的假象——兩道獨立審查都由此抓到 blocking：
        // IsoMovingObject 那處派送到同一個方法體，卻整個沒被守衛蓋到。
        failed += check("vanilla 前提：doLoadGridsquare 的三處 addToWorld（IsoObject／IsoMovingObject／BaseVehicle 各 1）",
                countExactCalls(vLoadSquare, Opcodes.INVOKEVIRTUAL, isoObjCls, "addToWorld", "()V") == 1
                && countExactCalls(vLoadSquare, Opcodes.INVOKEVIRTUAL, movingObjCls, "addToWorld", "()V") == 1
                && countExactCalls(vLoadSquare, Opcodes.INVOKEVIRTUAL, vehicleCls, "addToWorld", "()V") == 1
                && countExactCalls(vLoadSquare, Opcodes.INVOKESTATIC, loadGuardCls, "addToWorld",
                        loadGuardDesc) == 0);
        // IsoMovingObject 必須「不自己宣告 addToWorld」，否則 offset 947 派送到的就不是同一個
        // 方法體，本刀的等價性論證（包住它零額外語意風險）即失效
        failed += check("vanilla 前提：IsoMovingObject 未自行宣告 addToWorld（故派送到 IsoObject 同一方法體）",
                classNodeFromJar(jar, movingObjCls).methods.stream()
                        .noneMatch(m -> "addToWorld".equals(m.name) && "()V".equals(m.desc)));
        MethodNode pLoadSquare = method(distJava, chunkCls, "doLoadGridsquare", "()V");
        failed += check("W6 兩處改道各一次、原呼叫歸零、指令總數未變（1:1 替換）",
                countExactCalls(pLoadSquare, Opcodes.INVOKESTATIC, loadGuardCls, "addToWorld",
                        loadGuardDesc) == 1
                && countExactCalls(pLoadSquare, Opcodes.INVOKESTATIC, loadGuardCls, "addToWorld",
                        movingGuardDesc) == 1
                && countExactCalls(pLoadSquare, Opcodes.INVOKEVIRTUAL, isoObjCls, "addToWorld", "()V") == 0
                && countExactCalls(pLoadSquare, Opcodes.INVOKEVIRTUAL, movingObjCls, "addToWorld", "()V") == 0
                && pLoadSquare.instructions.size() == vLoadSquare.instructions.size());
        // BaseVehicle 是刻意留下的活凍結路徑（它自帶 addedToWorld 早退守衛、方法體含 parts／
        // engine 掛載）。把它釘成一個**可見的數字**而非過濾器假象：出現第四處即建置失敗，
        // 強迫下一個人重新做這個取捨，而不是無聲地繼承它。
        failed += check("W6 範圍宣告：BaseVehicle 那處刻意保持 vanilla（恰 1 處，多一處即重新決定）",
                countExactCalls(pLoadSquare, Opcodes.INVOKEVIRTUAL, vehicleCls, "addToWorld", "()V") == 1);
        // 排除 BaseVehicle 的**真正**理由是順序（審查更正了本節初稿的弱版理由）：
        // BaseVehicle.addToWorld(Z) 在 offset 47 就把 addedToWorld 設為 true，而 super 呼叫
        // （即拋出點）在 offset 56——所以拋出後旗標已是 true，下一圈 doLoadGridsquare 會走
        // offset 26 的早退，**每個 vehicle 實體最多只能拋一次**＝掉一個 frame 而非 114 分鐘活鎖。
        // IsoObject 沒有任何旗標（offset 0 就是 super），所以永遠拋——這才是兩者的差別。
        // 若 TIS 哪天把旗標賦值移到 super 之後（看起來像 bug fix 的改動），這條刻意排除就會
        // 無聲變成活的凍結路徑，而其他所有斷言全綠。故把順序本身釘成結構事實。
        // 未守衛的 callsite 是 addToWorld()V，但旗標邏輯在 (Z)V 裡——所以必須先釘住
        // ()V 真的委派到 (Z)V，否則整條斷言驗的是一個與該 callsite 無關的方法（codex 抓到）。
        MethodNode vehAdd0 = methodFromJar(jar, vehicleCls, "addToWorld", "()V");
        failed += check("W6 排除前提(1)：BaseVehicle.addToWorld()V 恰委派到 (Z)V",
                countExactCalls(vehAdd0, Opcodes.INVOKEVIRTUAL, vehicleCls, "addToWorld", "(Z)V") == 1);
        MethodNode vehAdd = methodFromJar(jar, vehicleCls, "addToWorld", "(Z)V");
        int vehFlagIdx = -1;
        int vehSuperIdx = -1;
        int vehFlagWrites = 0;
        int vehSupers = 0;
        boolean vehFlagStoresTrue = false;
        int vehIdx = 0;
        for (AbstractInsnNode in : vehAdd.instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD
                    && vehicleCls.equals(f.owner) && "addedToWorld".equals(f.name)) {
                vehFlagWrites++;
                if (vehFlagIdx < 0) {
                    vehFlagIdx = vehIdx;
                    // 必須是存 true。存 false 一樣通過「順序」檢查，卻讓早退永遠不觸發，
                    // 於是排除前提失效而所有計數斷言全綠（codex 點名的 mutation 之一）。
                    AbstractInsnNode prev = prevReal(f);
                    vehFlagStoresTrue = prev != null && prev.getOpcode() == Opcodes.ICONST_1;
                }
            }
            if (in instanceof MethodInsnNode m && m.getOpcode() == Opcodes.INVOKESPECIAL
                    && movingObjCls.equals(m.owner) && "addToWorld".equals(m.name)) {
                vehSupers++;
                if (vehSuperIdx < 0) {
                    vehSuperIdx = vehIdx;
                }
            }
            vehIdx++;
        }
        // 唯一性是 dominance 的窮人版：只有一處寫入、只有一處 super，且寫入在前，
        // 就沒有「另一條分支繞過旗標直達 super」的空間。完整 CFG dominance 分析過重，
        // 此處刻意停在這個強度，殘留記於 docs/patches.md 2r。
        failed += check("W6 排除前提(2)：(Z)V 內 addedToWorld=true 唯一、super 唯一、且賦值在 super 之前",
                vehFlagWrites == 1 && vehSupers == 1 && vehFlagStoresTrue
                && vehFlagIdx >= 0 && vehSuperIdx >= 0 && vehFlagIdx < vehSuperIdx);
        // 位置錨：計數相同但「改到另一個 callsite」會讓所有計數檢查全綠。tile 迴圈的改道點
        // 後面緊接著 getSprite()（燃料判定），staticMovingObjects 迴圈沒有——用它釘住位置。
        MethodInsnNode w6Anchor = findExactCall(pLoadSquare, Opcodes.INVOKESTATIC, loadGuardCls,
                "addToWorld", loadGuardDesc);
        AbstractInsnNode afterW6 = w6Anchor == null ? null : nextReal(w6Anchor);
        while (afterW6 != null && !(afterW6 instanceof MethodInsnNode)) {
            afterW6 = nextReal(afterW6);
        }
        failed += check("W6 位置錨：IsoObject 改道點之後最近的呼叫是 getSprite()（釘住是 tile 迴圈而非屍體迴圈）",
                afterW6 instanceof MethodInsnNode m6
                && m6.getOpcode() == Opcodes.INVOKEVIRTUAL
                && isoObjCls.equals(m6.owner) && "getSprite".equals(m6.name)
                && "()Lzombie/iso/sprite/IsoSprite;".equals(m6.desc));
        // 原體保留：例外發生後 vanilla 仍要用同一個 local 讀 sprite／燃料，這些不能被動到。
        // vanilla 側同時斷言 > 0，否則 PZ 拿掉該呼叫後這條會退化成 0 == 0 的空檢查。
        int vSprite = countExactCalls(vLoadSquare, Opcodes.INVOKEVIRTUAL, isoObjCls,
                "getSprite", "()Lzombie/iso/sprite/IsoSprite;");
        int vFuel = countExactCalls(vLoadSquare, Opcodes.INVOKEVIRTUAL, isoObjCls,
                "getPipedFuelAmount", "()I");
        failed += check("W6 原體保留（getSprite 與 getPipedFuelAmount 呼叫數未變且非零）",
                vSprite > 0 && vFuel > 0
                && countExactCalls(pLoadSquare, Opcodes.INVOKEVIRTUAL, isoObjCls,
                        "getSprite", "()Lzombie/iso/sprite/IsoSprite;") == vSprite
                && countExactCalls(pLoadSquare, Opcodes.INVOKEVIRTUAL, isoObjCls,
                        "getPipedFuelAmount", "()I") == vFuel);
        // 負對照用「相對 vanilla 的差」而非絕對零：PZ 任何版本在 IsoChunk 其他方法新增一個
        // IsoObject.addToWorld 都會讓絕對值檢查誤報成「改道外洩」。
        ClassNode pChunk = classNode(distJava, chunkCls);
        ClassNode vChunk = classNodeFromJar(jar, chunkCls);
        failed += check("W6 負對照：改道恰好各發生一次，其餘呼叫端逐一未動（相對 vanilla 差值）",
                classWideCalls(pChunk, Opcodes.INVOKESTATIC, loadGuardCls, "addToWorld", loadGuardDesc) == 1
                && classWideCalls(pChunk, Opcodes.INVOKESTATIC, loadGuardCls, "addToWorld", movingGuardDesc) == 1
                && classWideCalls(pChunk, Opcodes.INVOKEVIRTUAL, isoObjCls, "addToWorld", "()V")
                        == classWideCalls(vChunk, Opcodes.INVOKEVIRTUAL, isoObjCls, "addToWorld", "()V") - 1
                && classWideCalls(pChunk, Opcodes.INVOKEVIRTUAL, movingObjCls, "addToWorld", "()V")
                        == classWideCalls(vChunk, Opcodes.INVOKEVIRTUAL, movingObjCls, "addToWorld", "()V") - 1);
        // 攔截型別必須釘在 exception table 上。舊版用 containsUtf8 找 VirtualMachineError 字串，
        // 但那兩個常數是 rethrowFatal（診斷 getter 用）帶進常數池的——把主 catch 放寬成
        // Throwable 也照樣通過，等於這條斷言完全擋不住它自稱要擋的那個 mutation。
        MethodNode guardBody = method(distJava, loadGuardCls, "addToWorld", loadGuardDesc);
        failed += check("W6 主 catch 型別鎖定為 RuntimeException（Error 必須穿透）",
                guardBody.tryCatchBlocks != null && guardBody.tryCatchBlocks.size() == 1
                && "java/lang/RuntimeException".equals(guardBody.tryCatchBlocks.get(0).type));
        // 抑噪 #10：IsoChunk.removeFromWorld 唯一 DebugLog.log(String) 同形改道；存在理由＝印完隨即再呼叫
        // BaseVehicle.removeFromWorld（正常卸載路徑），且乘客早退只比對 IsoPlayer.players[]（server 端不常駐）。
        MethodNode vChunkUnload = methodFromJar(jar, chunkCls, "removeFromWorld", "()V");
        String vChunkUnloadText = methodText(vChunkUnload);
        int unloadLog = vChunkUnloadText.indexOf("INVOKESTATIC zombie/debug/DebugLog.log (Ljava/lang/String;)V");
        // 抑噪 #10：42.23 起 BaseVehicle.removeFromWorld 將乘客早退抽為 isLocalPlayerInVehicle()Z → isPassengerLocalPlayer → IsoPlayer.isLocalPlayer
        failed += check("抑噪#10 vanilla：removeFromWorld 內 DebugLog.log 恰 1，其後再呼叫 BaseVehicle.removeFromWorld；"
                        + "乘客早退改經 isLocalPlayerInVehicle → isPassengerLocalPlayer → IsoPlayer.isLocalPlayer",
                countExactCalls(vChunkUnload, Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V") == 1
                && vChunkUnloadText.indexOf("INVOKEVIRTUAL " + vehicleCls + ".removeFromWorld ()V", unloadLog) > unloadLog
                && countExactCalls(methodFromJar(jar, vehicleCls, "removeFromWorld", "()V"), Opcodes.INVOKEVIRTUAL,
                        vehicleCls, "isLocalPlayerInVehicle", "()Z") == 1
                && countExactCalls(methodFromJar(jar, vehicleCls, "isPassengerLocalPlayer", "(Lzombie/vehicles/BaseVehicle$Passenger;)Z"),
                        Opcodes.INVOKESTATIC, "zombie/characters/IsoPlayer", "isLocalPlayer", "(Lzombie/characters/IsoGameCharacter;)Z") == 1);
        failed += check("抑噪#10 同形改道到 LogFilter.log（W37 另改道兩個 removeFromWorld），其餘指令與 frames 保留",
                vChunkUnloadText.replace("INVOKESTATIC zombie/debug/DebugLog.log (Ljava/lang/String;)V",
                        "INVOKESTATIC zombie/mdc/LogFilter.log (Ljava/lang/String;)V")
                        .replace("INVOKEVIRTUAL zombie/iso/IsoMovingObject.removeFromWorld ()V",
                                "INVOKESTATIC zombie/mdc/AnimalSpawnGuard.chunkRemove (Lzombie/iso/IsoMovingObject;)V")
                        .equals(methodText(method(distJava, chunkCls, "removeFromWorld", "()V"))));

        // ---- W4-1 v2 chunk 供給併包（2026-09-07 復活，預設 observe；PlayerDownloadServer 三掛點）----
        String pdsCls = "zombie/network/PlayerDownloadServer";
        String packerCls = "zombie/mdc/ChunkRequestPacker";
        String packerDesc = "(Lzombie/network/PlayerDownloadServer;)V";
        String slcVanillaDesc = "(Lzombie/network/ClientChunkRequest$Chunk;Ljava/util/zip/CRC32;)V";
        String slcHelperDesc = "(Lzombie/iso/IsoChunk;" + slcVanillaDesc.substring(1);
        MethodNode vPdsUpdate = methodFromJar(jar, pdsCls, "update", "()V");
        MethodNode vPdsDedupe = methodFromJar(jar, pdsCls, "removeOlderDuplicateRequests", "()V");
        // vanilla 前提：三個同簽名 List.remove(I)（1 個 ccrWaiting、2 個 ccr.chunks）——正因無法以
        // owner/name/desc 區分才選 headCall 而非 redirect；1 個 dedupe 呼叫；1 個 SaveLoadedChunk
        // （主執行緒序列化點，本刀 1:1 改道量時）；零既存 helper 呼叫。數量漂移＝重新分析。
        // 42.23：ccrWaiting.remove(0) 改為 List.removeFirst()（其餘 2 個 List.remove(I) 保留）
        failed += check("W4-1 vanilla 前提：update 有 2 個 List.remove(I)＋1 個 removeFirst()、1 個 dedupe、1 個 SaveLoadedChunk、零 packer 呼叫",
                countExactCalls(vPdsUpdate, Opcodes.INVOKEINTERFACE, "java/util/List",
                        "remove", "(I)Ljava/lang/Object;") == 2
                && countExactCalls(vPdsUpdate, Opcodes.INVOKEINTERFACE, "java/util/List",
                        "removeFirst", "()Ljava/lang/Object;") == 1
                && countExactCalls(vPdsUpdate, Opcodes.INVOKEVIRTUAL, pdsCls,
                        "removeOlderDuplicateRequests", "()V") == 1
                && countExactCalls(vPdsUpdate, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk",
                        "SaveLoadedChunk", slcVanillaDesc) == 1
                && countExactCalls(vPdsUpdate, Opcodes.INVOKESTATIC, packerCls, "packQueue", packerDesc) == 0
                && countExactCalls(vPdsUpdate, Opcodes.INVOKESTATIC, packerCls, "onUpdate", packerDesc) == 0);
        // **併包掛點必須在 ready 閘內**：dedupe 全 class 只被 update() 呼叫一次（＝閘內、vanilla
        // 去重之前）。閘外（update 頭部）與 worker 共用 bb/sb/bbw 與 cancelled HashSet——所以
        // update 頭部那個 headCall 只准計數、不准碰 ccrWaiting（helper 契約，見 onUpdate 註解）。
        failed += check("W4-1 vanilla 前提：removeOlderDuplicateRequests 全 class 僅被呼叫 1 次（update 的 ready 閘內）",
                classWideCalls(classNodeFromJar(jar, pdsCls), Opcodes.INVOKEVIRTUAL, pdsCls,
                        "removeOlderDuplicateRequests", "()V") == 1);
        MethodNode pPdsUpdate = method(distJava, pdsCls, "update", "()V");
        MethodNode pPdsDedupe = method(distJava, pdsCls, "removeOlderDuplicateRequests", "()V");
        failed += check("W4-1 v2 掛點：update 頭部 aload_0→onUpdate（閘外）＋dedupe 頭部 aload_0→packQueue（閘內），update 內零 packQueue",
                headCallOk(pPdsUpdate, packerCls, "onUpdate", packerDesc)
                && headCallOk(pPdsDedupe, packerCls, "packQueue", packerDesc)
                && countExactCalls(pPdsUpdate, Opcodes.INVOKESTATIC, packerCls, "packQueue", packerDesc) == 0);
        failed += check("W4-1 v2 主緒序列化改道：update 內 SaveLoadedChunk→saveLoadedChunk x1、原呼叫歸零、真指令 +2（僅 headCall）",
                countExactCalls(pPdsUpdate, Opcodes.INVOKESTATIC, packerCls, "saveLoadedChunk", slcHelperDesc) == 1
                && countExactCalls(pPdsUpdate, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk",
                        "SaveLoadedChunk", slcVanillaDesc) == 0
                && realInsnCount(pPdsUpdate) == realInsnCount(vPdsUpdate) + 2);
        // 原體保留：update 的三個 List.remove(I) 與 dedupe 呼叫；dedupe 的空 ccr 回收（我們依賴它
        // 清掉被搬空的 ccr）與去重掃描未被破壞（真指令恰 +2＝只有 headCall）
        failed += check("W4-1 原體保留（update 兩個 List.remove(I)＋一個 removeFirst()＋dedupe 呼叫；dedupe remove/cancelDuplicateChunk 數＝vanilla、真指令 +2）",
                countExactCalls(pPdsUpdate, Opcodes.INVOKEINTERFACE, "java/util/List",
                        "remove", "(I)Ljava/lang/Object;") == 2
                && countExactCalls(pPdsUpdate, Opcodes.INVOKEINTERFACE, "java/util/List",
                        "removeFirst", "()Ljava/lang/Object;") == 1
                && countExactCalls(pPdsUpdate, Opcodes.INVOKEVIRTUAL, pdsCls,
                        "removeOlderDuplicateRequests", "()V") == 1
                && countExactCalls(pPdsDedupe, Opcodes.INVOKEINTERFACE, "java/util/List",
                        "remove", "(I)Ljava/lang/Object;")
                == countExactCalls(vPdsDedupe, Opcodes.INVOKEINTERFACE, "java/util/List",
                        "remove", "(I)Ljava/lang/Object;")
                && countExactCalls(pPdsDedupe, Opcodes.INVOKEVIRTUAL, pdsCls,
                        "cancelDuplicateChunk", "(Lzombie/network/ClientChunkRequest;II)Z")
                == countExactCalls(vPdsDedupe, Opcodes.INVOKEVIRTUAL, pdsCls,
                        "cancelDuplicateChunk", "(Lzombie/network/ClientChunkRequest;II)Z")
                && realInsnCount(pPdsDedupe) == realInsnCount(vPdsDedupe) + 2);
        // helper 依賴的三個 public 成員契約（漂移＝建置失敗而非上線 IllegalAccessError）
        ClassNode vPds = classNodeFromJar(jar, pdsCls);
        ClassNode vCcr = classNodeFromJar(jar, "zombie/network/ClientChunkRequest");
        failed += check("W4-1 欄位契約：ccrWaiting/chunks/largeArea 皆 public 且型別未變",
                hasField(vPds, "ccrWaiting", "Ljava/util/List;")
                && hasField(vCcr, "chunks", "Ljava/util/List;")
                && hasField(vCcr, "largeArea", "Z"));
        // v2 批次超過 vanilla 20 的前提：20 只是 parse／pending 的分割門檻（isChunksFilled 恰一個
        // bipush 20），消費端 update()／WorkerThread.sendArray 依 chunks.size() 迴圈、方法內零 20
        // 常數。TIS 若在消費端加硬上限，這條會紅＝重評 BATCH。
        failed += check("W4-1 v2 批次超過 20 的前提：isChunksFilled 恰一個 bipush 20；update／sendArray 內零 20 常數且各 ≥1 個 List.size()",
                countIntConst(methodFromJar(jar, "zombie/network/ClientChunkRequest", "isChunksFilled", "()Z"), 20) == 1
                && countIntConst(vPdsUpdate, 20) == 0
                && countExactCalls(vPdsUpdate, Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I") >= 1
                && countIntConst(methodFromJar(jar, pdsCls + "$WorkerThread", "sendArray",
                        "(Lzombie/network/ClientChunkRequest;)V"), 20) == 0
                && countExactCalls(methodFromJar(jar, pdsCls + "$WorkerThread", "sendArray",
                        "(Lzombie/network/ClientChunkRequest;)V"), Opcodes.INVOKEINTERFACE,
                        "java/util/List", "size", "()I") >= 1);
        // helper 例外紀律：onUpdate／packQueue 的 catch 是 Throwable（fatal 由 anomaly() 重拋），
        // saveLoadedChunk 零 catch（例外必須透傳給 vanilla 的 catch→sendNotRequired）
        MethodNode packerSave = method(distJava, packerCls, "saveLoadedChunk", slcHelperDesc);
        failed += check("W4-1 v2 helper：saveLoadedChunk 零 catch handler（只有 finally）、兩處委派 SaveLoadedChunk（off 直通＋量測）",
                (packerSave.tryCatchBlocks == null
                        || packerSave.tryCatchBlocks.stream().allMatch(tcb -> tcb.type == null))
                && countExactCalls(packerSave, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk",
                        "SaveLoadedChunk", slcVanillaDesc) == 2);

        // ---- W43 地面物品過期清除時機同步（helper 內呼叫，無新手術）----
        // 存在理由兩條：client 按序號刪地面物件（set 取 getObjectIndex）、IsoGridSquare.load 的
        // 丟棄條件——helper 逐項照抄，TIS 改動條件時必須紅燈重對，否則兩邊清單又會錯位。
        String expiryCls = "zombie/mdc/WorldItemExpirySync";
        MethodNode vSqLoad = methodFromJar(jar, "zombie/iso/IsoGridSquare", "load", "(Ljava/nio/ByteBuffer;IZ)V");
        failed += check("W43 vanilla 前提：IsoGridSquare.load 丟棄條件 worldItemRemovalListContains=4、getWorldAgeHours=1、isIgnoreRemoveSandbox=1、Item.getObsolete=1、dropTime 讀 2、hoursForWorldItemRemoval 讀 2、blacklistToggle 讀 4",
                countExactCalls(vSqLoad, Opcodes.INVOKEVIRTUAL, "zombie/SandboxOptions",
                        "worldItemRemovalListContains", "(Ljava/lang/String;)Z") == 4
                && countExactCalls(vSqLoad, Opcodes.INVOKEVIRTUAL, "zombie/GameTime", "getWorldAgeHours", "()D") == 1
                && countExactCalls(vSqLoad, Opcodes.INVOKEVIRTUAL, "zombie/iso/objects/IsoWorldInventoryObject",
                        "isIgnoreRemoveSandbox", "()Z") == 1
                && countExactCalls(vSqLoad, Opcodes.INVOKEVIRTUAL, "zombie/scripting/objects/Item", "getObsolete", "()Z") == 1
                && countInstanceFieldReads(vSqLoad, "zombie/iso/objects/IsoWorldInventoryObject", "dropTime") == 2
                && countInstanceFieldReads(vSqLoad, "zombie/SandboxOptions", "hoursForWorldItemRemoval") == 2
                && countInstanceFieldReads(vSqLoad, "zombie/SandboxOptions", "itemRemovalListBlacklistToggle") == 4);
        failed += check("W43 vanilla 前提：RemoveItemFromSquarePacket.set 以 getObjectIndex 定位（按序號刪＝錯位即幽靈）",
                countExactCalls(methodFromJar(jar, "zombie/network/packets/RemoveItemFromSquarePacket", "set",
                        "(Lzombie/iso/IsoObject;)V"), Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoObject",
                        "getObjectIndex", "()I") == 1);
        failed += check("W43 helper：saveLoadedChunk 呼叫 beforeSend 恰 1；purge 經 GameServer.RemoveItemFromMap 恰 1",
                countExactCalls(packerSave, Opcodes.INVOKESTATIC, expiryCls, "beforeSend", "(Lzombie/iso/IsoChunk;)V") == 1
                && countExactCalls(method(distJava, expiryCls, "purge", "(Lzombie/iso/IsoChunk;D)I"),
                        Opcodes.INVOKESTATIC, "zombie/network/GameServer", "RemoveItemFromMap", "(Lzombie/iso/IsoObject;)I") == 1);

        // ---- W44 物品搬移失敗即時回報（TransactionManager.update）----
        String txRejectCls = "zombie/core/MdcTransactionReject";
        String txSetStateDesc = "(Lzombie/core/Transaction$TransactionState;)V";
        MethodNode vTxUpdate = methodFromJar(jar, "zombie/core/TransactionManager", "update", "()V");
        MethodNode pTxUpdate = method(distJava, "zombie/core/TransactionManager", "update", "()V");
        failed += check("W44 vanilla 前提：update 內 setState=3、PacketType.send 恰 1（只有 Done 回送；TIS 補 Reject 回送時紅＝撤刀）",
                countExactCalls(vTxUpdate, Opcodes.INVOKEVIRTUAL, "zombie/core/Transaction", "setState", txSetStateDesc) == 3
                && countExactCalls(vTxUpdate, Opcodes.INVOKEVIRTUAL, "zombie/network/PacketTypes$PacketType",
                        "send", "(Lzombie/network/IConnection;)V") == 1);
        failed += check("W44 手術後：setState 改道 x3、原呼叫歸零、真指令不變",
                countExactCalls(pTxUpdate, Opcodes.INVOKESTATIC, txRejectCls, "setState",
                        "(Lzombie/core/Transaction;Lzombie/core/Transaction$TransactionState;)V") == 3
                && countExactCalls(pTxUpdate, Opcodes.INVOKEVIRTUAL, "zombie/core/Transaction", "setState", txSetStateDesc) == 0
                && realInsnCount(pTxUpdate) == realInsnCount(vTxUpdate));
        failed += check("W44 helper：setState 委派原版 Transaction.setState 恰 1、回送 send 恰 1",
                countExactCalls(method(distJava, txRejectCls, "setState",
                        "(Lzombie/core/Transaction;Lzombie/core/Transaction$TransactionState;)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/core/Transaction", "setState", txSetStateDesc) == 1
                && countExactCalls(method(distJava, txRejectCls, "setState",
                        "(Lzombie/core/Transaction;Lzombie/core/Transaction$TransactionState;)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/network/PacketTypes$PacketType",
                        "send", "(Lzombie/network/IConnection;)V") == 1);

        failed += check("PatchInfo 版本指紋已生成且四個常數非空（server）",
                patchInfoOk(distJava, "server"));

        // ---- 效能第一波（載具預篩；VehicleManager 512→256 已於 42.20.2 退役）----
        String prefilterCls = "zombie/mdc/VehicleIntersectPrefilter";
        String intersectDesc = "(Lorg/joml/Vector3f;Lorg/joml/Vector3f;Lorg/joml/Vector3f;)Lorg/joml/Vector3f;";
        MethodNode zvb = method(distJava, "zombie/characters/IsoZombie", "isVehicleBetween", "(FFF)Z");
        failed += check("載具預篩改道恰一次且原呼叫歸零",
                countExactCalls(zvb, Opcodes.INVOKESTATIC, prefilterCls, "getIntersectPoint",
                        "(Lzombie/vehicles/BaseVehicle;" + intersectDesc.substring(1)) == 1
                && countExactCalls(zvb, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle",
                        "getIntersectPoint", intersectDesc) == 0);
        ClassNode prefilterNode = classNode(distJava, prefilterCls);
        failed += check("預篩 helper static 欄位僅 primitive（無快取、無強參照）",
                prefilterNode.fields.stream().allMatch(
                        f -> f.desc.length() == 1 && "ZBCSIJFD".contains(f.desc)));

        // 42.20.2 官方收編：connected[512] 已刪除改 per-connection HashMap，512→256 斷言退役。

        // 42.21.0 官方已修：removeGlassAttachments 改反向迴圈，2l GlassAttachmentGuard 結構斷言隨 patch 退役。

        // 42.20.2 官方收編：P5 全家族 15 站結構斷言隨 patch 退役（官方伴生 Set 原生 O(1)）。


        // 2026-08-08 受精蛋豁免退役：IsoGridSquare.load 的改道與 13 條結構／行為斷言隨 patch
        // 一併移除，IsoGridSquare 回歸原版（server 與 client 行為一致）。詳見 patches.md 2n。


        // ---- W3 效能第三波結構斷言 ----
        String nzmCls = "zombie/popman/NetworkZombieManager";
        String throttleCls = "zombie/mdc/ZombieAuthThrottle";
        MethodNode pkAuth = method(distJava, "zombie/popman/NetworkZombiePacker", "updateAuth", "()V");
        failed += check("W3-1 packer.updateAuth：改道 x1、原呼叫歸零",
                countExactCalls(pkAuth, Opcodes.INVOKESTATIC, throttleCls, "updateAuth",
                        "(L" + nzmCls + ";Lzombie/characters/IsoZombie;)V") == 1
                && countExactCalls(pkAuth, Opcodes.INVOKEVIRTUAL, nzmCls, "updateAuth",
                        "(Lzombie/characters/IsoZombie;)V") == 0);
        // NetworkZombieManager 本就因第一波抑噪 patch 在修補輸出——負對照改為斷言其內部
        // （含 updateAuth 本體與 clearTargetAuth 斷線清理路徑）零 throttle 改道
        ClassNode nzmNode = classNode(distJava, nzmCls);
        boolean nzmClean = nzmNode.methods.stream().allMatch(m ->
                countExactCalls(m, Opcodes.INVOKESTATIC, throttleCls, "updateAuth",
                        "(L" + nzmCls + ";Lzombie/characters/IsoZombie;)V") == 0);
        failed += check("W3-1 負對照：NetworkZombieManager（抑噪 patch 對象）內零 throttle 改道", nzmClean);
        MethodNode ctAuth = methodFromJar(jar, nzmCls, "clearTargetAuth",
                "(Lzombie/network/IConnection;Lzombie/characters/IsoPlayer;)V");
        failed += check("W3-1 前提：clearTargetAuth 確有自身 updateAuth(IsoZombie) 備援呼叫（vanilla 斷線清理）",
                countExactCalls(ctAuth, Opcodes.INVOKEVIRTUAL, nzmCls, "updateAuth",
                        "(Lzombie/characters/IsoZombie;)V") >= 1);

        String behavCls = "zombie/characters/animals/behavior/BaseAnimalBehavior";
        String spotDesc = "(Lzombie/iso/IsoMovingObject;ZF)V";
        String spotPreCls = "zombie/characters/animals/behavior/AnimalSpottedPrefilter";
        String spotPreDesc = "(L" + behavCls + ";Lzombie/iso/IsoMovingObject;ZF)V";
        MethodNode uLos = method(distJava, "zombie/characters/animals/IsoAnimal", "updateLOS", "()V");
        failed += check("W3-3 updateLOS：改道 x2（殭屍＋玩家分支）、原呼叫歸零",
                countExactCalls(uLos, Opcodes.INVOKESTATIC, spotPreCls, "spotted", spotPreDesc) == 2
                && countExactCalls(uLos, Opcodes.INVOKEVIRTUAL, behavCls, "spotted", spotDesc) == 0);
        MethodNode fwd = method(distJava, "zombie/characters/animals/IsoAnimal", "spotted", spotDesc);
        failed += check("W3-3 負對照：IsoAnimal.spotted 轉發方法保持 vanilla（TestAnimalSpotPlayer 路徑）",
                countExactCalls(fwd, Opcodes.INVOKEVIRTUAL, behavCls, "spotted", spotDesc) == 1
                && countExactCalls(fwd, Opcodes.INVOKESTATIC, spotPreCls, "spotted", spotPreDesc) == 0);
        MethodNode vSpotted = methodFromJar(jar, behavCls, "spotted", spotDesc);
        failed += check("W3-3 前綴指紋：無條件前綴（spottedChr＋lastAlerted x2＋GameTime x2）與重放版同構",
                checkSpottedPrefix(vSpotted));
        failed += check("W3-3 常數包絡：spotted() float 常數集與 42.20 快照一致（漂移即重新分析）",
                checkSpottedConstEnvelope(vSpotted));
        failed += checkAnimalBehaviorDomain(jar);

        String vehCls = "zombie/vehicles/BaseVehicle";
        MethodNode vUpd = method(distJava, vehCls, "update", "()V");
        failed += check("W3-4 update：改道 x1、原呼叫歸零",
                countExactCalls(vUpd, Opcodes.INVOKESTATIC, "zombie/mdc/VehicleCouldSeeGate",
                        "couldSeeIntersectedSquare", "(L" + vehCls + ";I)Z") == 1
                && countExactCalls(vUpd, Opcodes.INVOKEVIRTUAL, vehCls, "couldSeeIntersectedSquare", "(I)Z") == 0);
        MethodNode vRender = method(distJava, vehCls, "render",
                "(FFFLzombie/core/textures/ColorInfo;ZZLzombie/core/opengl/Shader;)V");
        failed += check("W3-4 負對照：render() 的同名 callsite 保持 vanilla",
                countExactCalls(vRender, Opcodes.INVOKEVIRTUAL, vehCls, "couldSeeIntersectedSquare", "(I)Z") == 1);
        failed += check("W3-4 no-op 鏈結：setTargetAlpha 頭部 server guard 指紋",
                checkServerGuardHead(methodFromJar(jar, "zombie/iso/IsoObject", "setTargetAlpha", "(IF)V")));
        failed += check("W3-4 no-op 鏈結：getTargetAlpha server→1.0F 指紋",
                checkGetTargetAlphaGuard(methodFromJar(jar, "zombie/iso/IsoObject", "getTargetAlpha", "(I)F")));

        // ---- W12 車輛 DB chunk 索引守衛：2026-11-10 隨 42.22.2 官方修正退役（docs/patches.md 2z）----
        // 釘住官方修法：VehicleBuffer.set 零 vehicle.chunk 讀取、wx/wy 由 fastfloor 推導（x/y 各一次
        // fastfloor(F)、FDIV x2），且 SQLStore.init 開檔時呼叫 repairStoredVehicleChunks。轉紅＝重估 W12 復活。
        String vbCls = "zombie/vehicles/VehiclesDB2$VehicleBuffer";
        MethodNode vVbSet = methodFromJar(jar, vbCls, "set", "(L" + vehCls + ";)V");
        failed += check("W12 退役前提：VehicleBuffer.set 零 vehicle.chunk 讀取、wx/wy 各一個 putfield 且有 FDIV x2",
                countInstanceFieldReads(vVbSet, vehCls, "chunk") == 0
                && countInsns(vVbSet, in -> in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD
                        && f.owner.equals(vbCls) && (f.name.equals("wx") || f.name.equals("wy"))) == 2
                && countInsns(vVbSet, in -> in.getOpcode() == Opcodes.FDIV) == 2
                && countExactCalls(vVbSet, Opcodes.INVOKESTATIC, "zombie/core/math/PZMath", "fastfloor", "(F)I") >= 2);
        failed += check("W12 退役前提：SQLStore.init 開檔時呼叫 repairStoredVehicleChunks",
                countExactCalls(methodFromJar(jar, "zombie/vehicles/VehiclesDB2$SQLStore", "init",
                        "(Lgnu/trove/set/hash/TIntHashSet;Lgnu/trove/set/hash/TIntHashSet;)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/vehicles/VehiclesDB2$SQLStore", "repairStoredVehicleChunks", "()V") == 1);

        // ---- W7 朝向暫存執行緒隔離：2026-11-10 隨 42.22.2 官方修正退役（docs/patches.md 2s）----
        // 釘住官方修法：方法內零 tempVector2_2 讀取、每次 new Vector2。轉紅＝重估 W7 復活。
        String igcCls = "zombie/characters/IsoGameCharacter";
        MethodNode vFwd = methodFromJar(jar, igcCls, "setForwardDirectionFromIsoDirection", "()V");
        failed += check("W7 退役前提：setForwardDirectionFromIsoDirection 零 getstatic tempVector2_2、new Vector2 x1",
                countFieldReads(vFwd, igcCls, "tempVector2_2") == 0
                && countNew(vFwd, "zombie/iso/Vector2") == 1);
        ClassNode vIgcNode = classNodeFromJar(jar, igcCls);   // W34／W88 段共用
        ClassNode pIgcNode = classNode(distJava, igcCls);

        // ---- W8 chunk 寫入閘（IsoChunk.Save(Z) ×2＋ServerChunkLoader.writeChunk ×1）----
        // 42.22.2：伺服器存檔的 SafeWrite 從 SaveLoadedTask.save 搬進新的 private static writeChunk，
        // SaveLoadedTask／SaveUnloadedTask 的 save() 都在 IsoChunk.WriteLock 內呼叫它。
        String w8IcCls = "zombie/iso/IsoChunk";
        String cwgCls = "zombie/mdc/ChunkWriteGuard";
        String swDesc = "(IILjava/nio/ByteBuffer;)V";
        String sclCls = "zombie/network/ServerChunkLoader";
        String sltCls = "zombie/network/ServerChunkLoader$SaveLoadedTask";
        String wcDesc = "(Lzombie/network/ClientChunkRequest$Chunk;)V";
        String ckCls = "zombie/network/ChunkChecksum";
        // vanilla 前提：兩個手術方法內的 SafeWrite 呼叫數與 checksum 互動形狀
        MethodNode vSaveB = methodFromJar(jar, w8IcCls, "Save", "(Z)V");
        failed += check("W8 vanilla 前提：IsoChunk.Save(Z) 內 SafeWrite x2、setChecksum x1",
                countExactCalls(vSaveB, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 2
                && countExactCalls(vSaveB, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V") == 1);
        MethodNode vWc = methodFromJar(jar, sclCls, "writeChunk", wcDesc);
        failed += check("W8 vanilla 前提：writeChunk 內 SafeWrite x1、setChecksum x1，且兩個存檔 task 的 save() 各呼叫 writeChunk x1",
                countExactCalls(vWc, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 1
                && countExactCalls(vWc, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V") == 1
                && countExactCalls(methodFromJar(jar, sltCls, "save", "()V"), Opcodes.INVOKESTATIC, sclCls, "writeChunk", wcDesc) == 1
                && countExactCalls(methodFromJar(jar, "zombie/network/ServerChunkLoader$SaveUnloadedTask", "save", "()V"),
                        Opcodes.INVOKESTATIC, sclCls, "writeChunk", wcDesc) == 1);
        // 順序鎖：IsoChunk.Save(Z) 先 setChecksum 再 SafeWrite（helper 歸零最後生效）；42.22.2 的 writeChunk
        // 反過來先 SafeWrite 再 setChecksum(本次 buffer 的 CRC)——擋下時 checksum 記成「從沒寫進磁碟的壞 buffer」，
        // 下一輪乾淨序列化 bytes 必不同照樣重寫（相同就是同一份壞資料，dedup 跳過＝等同再擋一次）。
        // PZ 再改順序或改 dedup 依據即建置失敗，重新分析。
        failed += check("W8 順序鎖：Save(Z) setChecksum 先於 SafeWrite；writeChunk SafeWrite 先於 setChecksum、dedup 比 getChecksumIfExists",
                firstCallIndex(vSaveB, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V")
                        < firstCallIndex(vSaveB, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc)
                && firstCallIndex(vWc, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc)
                        < firstCallIndex(vWc, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V")
                && firstCallIndex(vWc, Opcodes.INVOKESTATIC, ckCls, "getChecksumIfExists", "(II)J")
                        < firstCallIndex(vWc, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc));
        // 全 jar census（總數）＋逐類分佈（堵「舊點消失＋新點出現」互相抵銷的 false-green）
        failed += check("W8 census：全 jar SafeWrite 呼叫點恰 5 個（新增即代表有未設閘的寫檔路徑）",
                jarWideCallsiteCensus(jar, w8IcCls, "SafeWrite", swDesc) == 5);
        failed += check("W8 census 分佈：IsoChunk=2／ChunkSaveWorker=1／WorldGenerate=1／ServerChunkLoader=1",
                classWideCalls(classNodeFromJar(jar, w8IcCls), Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 2
                && classWideCalls(classNodeFromJar(jar, "zombie/iso/ChunkSaveWorker"), Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 1
                && classWideCalls(classNodeFromJar(jar, "zombie/iso/WorldGenerate"), Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 1
                && classWideCalls(classNodeFromJar(jar, sclCls), Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 1);
        // 排除論證的錨 1：ChunkSaveWorker 唯一入列點 AddHotSave 被 GameServer.server 閘住，
        // 且方向鎖定（getstatic server 緊接 ifne＝server 為真即跳離；codex 審查補強）
        MethodNode vIcmUpd = methodFromJar(jar, "zombie/iso/IsoChunkMap", "updateInternal", "()V");
        failed += check("W8 排除前提：IsoChunkMap.updateInternal 有 AddHotSave x1 且 GameServer.server→ifne 方向鎖",
                countExactCalls(vIcmUpd, Opcodes.INVOKEVIRTUAL, "zombie/iso/ChunkSaveWorker",
                        "AddHotSave", "(Lzombie/iso/IsoChunk;)V") == 1
                && existsFieldReadThenJump(vIcmUpd, "zombie/network/GameServer", "server", Opcodes.IFNE));
        // 格式前提：helper 硬編 offset 的語境鎖（非僅常數存在）——17 必須是 CRC32.update 的
        // offset 引數、5 必須是 position() 的引數；版本常數恰 1（codex 審查補強）。42.22.2 版本 249→251，
        // 該方法其餘指令與 42.21 逐條相同（header：debug byte、ver int、len int、crc long 版面不變）。
        // 42.23：WorldVersion 251→253，header 版面不變
        MethodNode vSaveBuf = methodFromJar(jar, w8IcCls, "Save",
                "(Ljava/nio/ByteBuffer;Ljava/util/zip/CRC32;Z)Ljava/nio/ByteBuffer;");
        failed += check("W8 格式前提：253 恰 1、17→CRC32.update 語境、5→ByteBuffer.position 語境",
                countIntConst(vSaveBuf, 253) == 1
                // 17 與 update 之間隔著 len-1-4-4-8 的四次 isub 展開（javap 實測 9 條真指令）
                && existsConstThenCall(vSaveBuf, 17, "java/util/zip/CRC32", "update", 12)
                && existsConstThenCall(vSaveBuf, 5, "java/nio/ByteBuffer", "position", 2));
        // 手術後：改道到位、原呼叫歸零
        MethodNode pSaveB = method(distJava, w8IcCls, "Save", "(Z)V");
        failed += check("W8 手術後：Save(Z) 改道 x2、原 SafeWrite 呼叫歸零",
                countExactCalls(pSaveB, Opcodes.INVOKESTATIC, cwgCls, "safeWrite", swDesc) == 2
                && countExactCalls(pSaveB, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 0);
        MethodNode pWc = method(distJava, sclCls, "writeChunk", wcDesc);
        failed += check("W8 手術後：writeChunk 改道 x1、原呼叫歸零、其餘指令不變",
                countExactCalls(pWc, Opcodes.INVOKESTATIC, cwgCls, "safeWrite", swDesc) == 1
                && countExactCalls(pWc, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 0
                && methodText(vWc).replace("INVOKESTATIC " + w8IcCls + ".SafeWrite", "INVOKESTATIC " + cwgCls + ".safeWrite")
                        .equals(methodText(pWc)));
        failed += check("W8 負對照：ServerChunkLoader 除 writeChunk 外零 safeWrite 改道",
                classNode(distJava, sclCls).methods.stream()
                        .filter(m -> !(m.name.equals("writeChunk") && m.desc.equals(wcDesc)))
                        .allMatch(m -> countCallsToOwner(m, cwgCls) == 0));
        // 負對照：SafeWrite 本體必須保持 vanilla（helper 委派回它——改道到它自己＝無限遞迴）。
        // 排除條件鎖到精確簽名 Save(Z)V——其他 Save 多載也在受檢範圍（codex 審查修正）
        ClassNode pIcNode = classNode(distJava, w8IcCls);
        boolean safeWriteClean = pIcNode.methods.stream()
                .filter(m -> !(m.name.equals("Save") && m.desc.equals("(Z)V")))
                .allMatch(m -> countExactCalls(m, Opcodes.INVOKESTATIC, cwgCls, "safeWrite", swDesc) == 0);
        failed += check("W8 負對照：IsoChunk 除 Save(Z)V 外零改道（含其他 Save 多載；SafeWrite 本體無遞迴）",
                safeWriteClean);

        // ---- W8 載入側（42.22.2：LoaderThread.run 的 LoadChunk 直接吃 getPendingChunkData，不經寫入閘）----
        String ltCls = "zombie/network/ServerChunkLoader$LoaderThread";
        String sctW8 = "zombie/network/ServerChunkLoader$SaveChunkThread";
        String lcDesc = "(IILjava/nio/ByteBuffer;)Z";
        String cwgLoadDesc = "(Lzombie/iso/IsoChunk;IILjava/nio/ByteBuffer;)Z";
        MethodNode vLtRun = methodFromJar(jar, ltCls, "run", "()V");
        MethodInsnNode vLcCall = findExactCall(vLtRun, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadChunk", lcDesc);
        failed += check("W8 載入側 vanilla 前提：LoaderThread.run 的 LoadChunk 恰 1、第三參數緊接 getPendingChunkData 的結果",
                countExactCalls(vLtRun, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadChunk", lcDesc) == 1
                && vLcCall != null && isCall(prevReal(vLcCall), Opcodes.INVOKEVIRTUAL, sctW8,
                        "getPendingChunkData", "(II)Ljava/nio/ByteBuffer;"));
        // pending buffer 的來源與版面：getPendingChunkData → ChunkSaveTask.copyChunkData；兩個實作都走 copyData，
        // copyData＝ByteBuffer.wrap(Arrays.copyOf(bb.array(), bb.position()))＝position 0、limit＝長度的私有副本
        // （helper 以 verify(array, limit) 驗證的依據）。
        MethodNode vCopy = methodFromJar(jar, sclCls, "copyData", "(Lzombie/network/ClientChunkRequest$Chunk;)Ljava/nio/ByteBuffer;");
        failed += check("W8 載入側 vanilla 前提：getPendingChunkData→copyChunkData x1，兩個存檔 task 的 copyChunkData 各 copyData x1，"
                        + "copyData＝wrap(Arrays.copyOf(array, position))",
                countExactCalls(methodFromJar(jar, sctW8, "getPendingChunkData", "(II)Ljava/nio/ByteBuffer;"),
                        Opcodes.INVOKEINTERFACE, "zombie/network/ServerChunkLoader$ChunkSaveTask", "copyChunkData", "()Ljava/nio/ByteBuffer;") == 1
                && countExactCalls(methodFromJar(jar, sltCls, "copyChunkData", "()Ljava/nio/ByteBuffer;"), Opcodes.INVOKESTATIC,
                        sclCls, "copyData", "(Lzombie/network/ClientChunkRequest$Chunk;)Ljava/nio/ByteBuffer;") == 1
                && countExactCalls(methodFromJar(jar, "zombie/network/ServerChunkLoader$SaveUnloadedTask", "copyChunkData", "()Ljava/nio/ByteBuffer;"),
                        Opcodes.INVOKESTATIC, sclCls, "copyData", "(Lzombie/network/ClientChunkRequest$Chunk;)Ljava/nio/ByteBuffer;") == 1
                && countExactCalls(vCopy, Opcodes.INVOKESTATIC, "java/util/Arrays", "copyOf", "([BI)[B") == 1
                && countExactCalls(vCopy, Opcodes.INVOKEVIRTUAL, "java/nio/ByteBuffer", "position", "()I") == 1
                && countExactCalls(vCopy, Opcodes.INVOKESTATIC, "java/nio/ByteBuffer", "wrap", "([B)Ljava/nio/ByteBuffer;") == 1);
        // 原版載入失敗的毀滅路徑：LoadOrCreate 失敗 → setChecksum(0) → Blam → LoadBrandNew（這一刀要擋的就是它）；
        // LoadOrCreate 的 buffer 為 null 時讀磁碟（helper 以 null 呼叫的語意依據）。
        MethodNode vLoadChunk = methodFromJar(jar, w8IcCls, "LoadChunk", lcDesc);
        MethodNode vLoc = methodFromJar(jar, w8IcCls, "LoadOrCreate", lcDesc);
        MethodInsnNode vLcCk = findExactCall(vLoadChunk, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V");
        // 42.23：LoadChunk 失敗時改為 setChecksum(0)→Blam() 並回傳 false（交給 LoaderThread 標記 corruptChunks，不再直接 LoadBrandNew）
        failed += check("W8 載入側 vanilla 前提：LoadChunk 內 LoadOrCreate→setChecksum(0)→Blam 各 1 且依序；"
                        + "LoadOrCreate 有 LoadFromBuffer x1、LoadFromDisk x1",
                countExactCalls(vLoadChunk, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadOrCreate", lcDesc) == 1
                && countExactCalls(vLoadChunk, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V") == 1
                && countExactCalls(vLoadChunk, Opcodes.INVOKEVIRTUAL, w8IcCls, "Blam", "()V") == 1
                && vLcCk != null && prevReal(vLcCk).getOpcode() == Opcodes.LCONST_0
                && firstCallIndex(vLoadChunk, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadOrCreate", lcDesc)
                        < firstCallIndex(vLoadChunk, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V")
                && firstCallIndex(vLoadChunk, Opcodes.INVOKESTATIC, ckCls, "setChecksum", "(IIJ)V")
                        < firstCallIndex(vLoadChunk, Opcodes.INVOKEVIRTUAL, w8IcCls, "Blam", "()V")
                && countExactCalls(vLoc, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadFromBuffer", lcDesc) == 1
                && countExactCalls(vLoc, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadFromDisk", "()V") == 1);
        // 原版載入側的判斷與 verify 相同：LoadFromDiskOrBufferInternal 以 limit 對 len 欄位（checkLength）、
        // 從 array 的 17 到 limit 算 CRC 對 crc 欄位（checkCRC），兩者不符都經 SanityCheck.log 拋 RuntimeException。
        String scCls = "zombie/iso/IsoChunk$SanityCheck";
        MethodNode vLoadInt = methodFromJar(jar, w8IcCls, "LoadFromDiskOrBufferInternal", "(Ljava/nio/ByteBuffer;)V");
        MethodNode vScLog = methodFromJar(jar, scCls, "log", "(Ljava/lang/String;)V");
        boolean scLogThrows = false;
        for (AbstractInsnNode in : vScLog.instructions) {
            scLogThrows |= in.getOpcode() == Opcodes.ATHROW;
        }
        failed += check("W8 載入側 vanilla 前提：載入 header 判斷＝checkLength(len 欄位, limit)＋checkCRC(crc 欄位, CRC[17,limit))，不符即拋",
                countExactCalls(vLoadInt, Opcodes.INVOKEVIRTUAL, scCls, "checkLength", "(JJ)V") == 1
                && countExactCalls(vLoadInt, Opcodes.INVOKEVIRTUAL, scCls, "checkCRC", "(JJ)V") == 1
                && countExactCalls(vLoadInt, Opcodes.INVOKEVIRTUAL, "java/nio/ByteBuffer", "limit", "()I") == 2
                && existsConstThenCall(vLoadInt, 17, "java/util/zip/CRC32", "update", 6)
                && countExactCalls(methodFromJar(jar, scCls, "checkLength", "(JJ)V"), Opcodes.INVOKEVIRTUAL, scCls, "log", "(Ljava/lang/String;)V") == 1
                && countExactCalls(methodFromJar(jar, scCls, "checkCRC", "(JJ)V"), Opcodes.INVOKEVIRTUAL, scCls, "log", "(Ljava/lang/String;)V") == 1
                && scLogThrows);
        // 手術後：同形改道、其餘指令不變；helper 只呼叫原版 LoadChunk 一次，資料來源由 loadSource 決定
        MethodNode pLtRun = method(distJava, ltCls, "run", "()V");
        failed += check("W8 載入側手術後：LoaderThread.run 的 LoadChunk 改道 ChunkWriteGuard.loadChunk x1、原呼叫歸零、其餘指令不變",
                countExactCalls(pLtRun, Opcodes.INVOKESTATIC, cwgCls, "loadChunk", cwgLoadDesc) == 1
                && countExactCalls(pLtRun, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadChunk", lcDesc) == 0
                && methodText(vLtRun).replace("INVOKEVIRTUAL " + w8IcCls + ".LoadChunk " + lcDesc,
                        "INVOKESTATIC " + cwgCls + ".loadChunk " + cwgLoadDesc).equals(methodText(pLtRun)));
        failed += check("W8 載入側負對照：LoaderThread 除 run 外零 ChunkWriteGuard 呼叫",
                classNode(distJava, ltCls).methods.stream()
                        .filter(m -> !(m.name.equals("run") && m.desc.equals("()V")))
                        .allMatch(m -> countCallsToOwner(m, cwgCls) == 0));
        MethodNode gLoad = method(distJava, cwgCls, "loadChunk", cwgLoadDesc);
        MethodNode gSrc = method(distJava, cwgCls, "loadSource", "(IILjava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;");
        failed += check("W8 載入側 helper 結構：loadChunk 恰 1 個原版 LoadChunk 與 1 個 loadSource；loadSource 不碰 LoadChunk／SafeWrite",
                countExactCalls(gLoad, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadChunk", lcDesc) == 1
                && countExactCalls(gLoad, Opcodes.INVOKESTATIC, cwgCls, "loadSource", "(IILjava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;") == 1
                && countExactCalls(gSrc, Opcodes.INVOKEVIRTUAL, w8IcCls, "LoadChunk", lcDesc) == 0
                && countExactCalls(gSrc, Opcodes.INVOKESTATIC, w8IcCls, "SafeWrite", swDesc) == 0);

        // ---- W9 存檔管線隔離（42.21 起只剩私有池：addLoadedJob 租借＋SaveLoadedTask.release 歸還）----
        String sctCls = "zombie/network/ServerChunkLoader$SaveChunkThread";
        String csiCls = "zombie/mdc/ChunkSaveIsolation";
        String ccrRef = "zombie/network/ClientChunkRequest";
        String chunkRef = "zombie/network/ClientChunkRequest$Chunk";
        String getChunkDesc = "()L" + chunkRef + ";";
        String chunkArgDesc = "(L" + chunkRef + ";)V";
        String addLoadedDesc = "(Lzombie/iso/IsoChunk;)V";
        MethodNode vAdd = methodFromJar(jar, sctCls, "addLoadedJob", addLoadedDesc);
        failed += check("W9 vanilla 前提：addLoadedJob 內 getChunk/getByteBuffer/releaseChunk 各 x1",
                countExactCalls(vAdd, Opcodes.INVOKEVIRTUAL, ccrRef, "getChunk", getChunkDesc) == 1
                && countExactCalls(vAdd, Opcodes.INVOKEVIRTUAL, ccrRef, "getByteBuffer", chunkArgDesc) == 1
                && countExactCalls(vAdd, Opcodes.INVOKEVIRTUAL, ccrRef, "releaseChunk", chunkArgDesc) == 1);
        // 退役前提（2026-09-28，42.21.0）：W9 之一／之二（共用 CRC32 → ThreadLocal）因官方修正退役。
        // 釘住官方修法：addLoadedJob、writeChunk（42.22.2 起存檔 dedup CRC 在這裡）各自 new CRC32（區域變數），且
        // ServerChunkLoader／SaveChunkThread／SaveLoadedTask／IsoChunk 沒有任何 CRC32 型別欄位。
        // TIS 若退回共用實例＝這條紅，重新評估是否復活兩刀（git checkout 8d2bee8）。
        String crcDesc = "Ljava/util/zip/CRC32;";
        boolean noSharedCrc = true;
        for (String c : new String[]{sclCls, sctCls, sltCls, w8IcCls}) {
            for (var fn : classNodeFromJar(jar, c).fields) {
                if (crcDesc.equals(fn.desc)) {
                    noSharedCrc = false;
                }
            }
        }
        failed += check("W9 退役前提：addLoadedJob／writeChunk 各 new CRC32 x1，存檔管線四類零 CRC32 欄位",
                noSharedCrc
                && countNew(vAdd, "java/util/zip/CRC32") == 1
                && countNew(vWc, "java/util/zip/CRC32") == 1);
        // 之三存在理由：SaveChunkThread.update() 仍以欄位 savedChunks 逐一 release、全程無鎖
        // （主迴圈與 shutdown hook 並行 updateSaved 可雙重 release），且 ClientChunkRequest
        // 的 freeChunks／freeBuffers 仍是 static 全域池。TIS 若加鎖或改成 per-instance 池＝這條紅，
        // 重新評估之三是否可退役。
        MethodNode vSctUpdate = methodFromJar(jar, sctCls, "update", "()V");
        boolean updateUnlocked = (vSctUpdate.access & Opcodes.ACC_SYNCHRONIZED) == 0;
        for (AbstractInsnNode in : vSctUpdate.instructions) {
            if (in.getOpcode() == Opcodes.MONITORENTER) {
                updateUnlocked = false;
            }
        }
        ClassNode vCcrNode = classNodeFromJar(jar, ccrRef);
        boolean ccrPoolsStatic = vCcrNode.fields.stream()
                .filter(fn -> fn.name.equals("freeChunks") || fn.name.equals("freeBuffers"))
                .filter(fn -> (fn.access & Opcodes.ACC_STATIC) != 0)
                .count() == 2;
        failed += check("W9 之三存在理由：SaveChunkThread.update 無鎖且讀 savedChunks、ClientChunkRequest 兩池仍為 static",
                updateUnlocked
                && countInstanceFieldReads(vSctUpdate, sctCls, "savedChunks") >= 1
                && countCalls(vSctUpdate, "zombie/network/ServerChunkLoader$SaveTask", "release") == 1
                && ccrPoolsStatic);
        // 零值新殼安全的機械依據（42.20.3 起 vanilla getChunk 不再重置任何欄位）：
        // addLoadedJob 對租出殼「先寫後讀」——wx/wy 各恰一次 PUTFIELD，且兩者都
        // 位於 getByteBuffer 呼叫之前。PZ 若讓存檔路徑讀取未寫欄位或改寫此順序，
        // 這條會失敗強制重新分析，而不是讓私有池新殼與 vanilla 回收殼靜默分歧。
        int wxWrites = 0;
        int wyWrites = 0;
        int wxPutIdx = -1;
        int wyPutIdx = -1;
        int gbCallIdx = -1;
        int addIdx = 0;
        for (AbstractInsnNode in : vAdd.instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD
                    && chunkRef.equals(f.owner)) {
                if ("wx".equals(f.name)) {
                    wxWrites++;
                    if (wxPutIdx < 0) {
                        wxPutIdx = addIdx;
                    }
                } else if ("wy".equals(f.name)) {
                    wyWrites++;
                    if (wyPutIdx < 0) {
                        wyPutIdx = addIdx;
                    }
                }
            } else if (in instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && ccrRef.equals(mi.owner) && "getByteBuffer".equals(mi.name)
                    && chunkArgDesc.equals(mi.desc) && gbCallIdx < 0) {
                gbCallIdx = addIdx;
            }
            addIdx++;
        }
        failed += check("W9 vanilla 前提：addLoadedJob 先寫後讀（Chunk.wx/wy PUTFIELD 各 x1、兩者皆早於 getByteBuffer）",
                wxWrites == 1 && wyWrites == 1
                && wxPutIdx >= 0 && wyPutIdx >= 0 && gbCallIdx >= 0
                && wxPutIdx < gbCallIdx && wyPutIdx < gbCallIdx);
        MethodNode vRel = methodFromJar(jar, sltCls, "release", "()V");
        // 42.22.2 的 release 變 synchronized、先設 isReleased，但不讀它就歸還＝雙重 release 仍會雙重入池
        failed += check("W9 vanilla 前提：SaveLoadedTask.release 內 releaseChunk x1，且不讀 isReleased（雙重 release 不擋）",
                countExactCalls(vRel, Opcodes.INVOKEVIRTUAL, ccrRef, "releaseChunk", chunkArgDesc) == 1
                && countInstanceFieldReads(vRel, sltCls, "isReleased") == 0);
        // 序列化者清冊：全 jar SaveLoadedChunk 呼叫者逐類分佈釘死（codex 修正：只比總數會讓
        // 「舊點消失＋新點出現」互抵通過）。addLoadedJob＝本刀隔離；PlayerDownloadServer.update 用
        // per-connection CRC32 且僅主緒＝分析上安全；42.22.2 新增 SaveUnloadedTask.serialize（卸載存檔不再經
        // IsoChunk.Save(Z)），它向全域池租殼，但 serialize／release 同為 synchronized、release 歸還後把
        // chunkData 設 null＝恰好歸還一次，不需要私有池。
        String slcDesc = "(L" + chunkRef + ";Ljava/util/zip/CRC32;)V";
        String sutCls = "zombie/network/ServerChunkLoader$SaveUnloadedTask";
        MethodNode vSutRel = methodFromJar(jar, sutCls, "release", "()V");
        failed += check("W9 census：全 jar SaveLoadedChunk 呼叫點恰 3＝SaveChunkThread 1／PlayerDownloadServer 1／SaveUnloadedTask 1，"
                        + "且 SaveUnloadedTask.release synchronized、歸還後清 chunkData",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk", "SaveLoadedChunk", slcDesc) == 3
                && classWideCalls(classNodeFromJar(jar, sctCls), Opcodes.INVOKEVIRTUAL,
                        "zombie/iso/IsoChunk", "SaveLoadedChunk", slcDesc) == 1
                && classWideCalls(classNodeFromJar(jar, "zombie/network/PlayerDownloadServer"), Opcodes.INVOKEVIRTUAL,
                        "zombie/iso/IsoChunk", "SaveLoadedChunk", slcDesc) == 1
                && classWideCalls(classNodeFromJar(jar, sutCls), Opcodes.INVOKEVIRTUAL,
                        "zombie/iso/IsoChunk", "SaveLoadedChunk", slcDesc) == 1
                && (vSutRel.access & Opcodes.ACC_SYNCHRONIZED) != 0
                && countInsns(vSutRel, in -> in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD
                        && f.owner.equals(sutCls) && f.name.equals("chunkData")) == 1);
        // 手術後：三呼叫改道到位、原呼叫歸零；addLoadedJob 對 helper 的呼叫恰 3（CRC 改道已退役）
        MethodNode pAdd = method(distJava, sctCls, "addLoadedJob", addLoadedDesc);
        failed += check("W9 手術後：addLoadedJob 三呼叫改道（helper 呼叫恰 3）、原 invokevirtual 歸零",
                countCallsToOwner(pAdd, csiCls) == 3
                && countExactCalls(pAdd, Opcodes.INVOKESTATIC, csiCls, "getChunk",
                        "(L" + ccrRef + ";)L" + chunkRef + ";") == 1
                && countExactCalls(pAdd, Opcodes.INVOKESTATIC, csiCls, "getByteBuffer",
                        "(L" + ccrRef + ";L" + chunkRef + ";)V") == 1
                && countExactCalls(pAdd, Opcodes.INVOKESTATIC, csiCls, "releaseChunk",
                        "(L" + ccrRef + ";L" + chunkRef + ";)V") == 1
                && countExactCalls(pAdd, Opcodes.INVOKEVIRTUAL, ccrRef, "getChunk", getChunkDesc) == 0
                && countExactCalls(pAdd, Opcodes.INVOKEVIRTUAL, ccrRef, "getByteBuffer", chunkArgDesc) == 0
                && countExactCalls(pAdd, Opcodes.INVOKEVIRTUAL, ccrRef, "releaseChunk", chunkArgDesc) == 0);
        failed += check("W9 負對照：SaveLoadedTask.save 零 ChunkSaveIsolation 呼叫",
                countCallsToOwner(method(distJava, sltCls, "save", "()V"), csiCls) == 0);
        MethodNode pRel = method(distJava, sltCls, "release", "()V");
        failed += check("W9 手術後：release() releaseChunk 改道 x1、原呼叫歸零",
                countExactCalls(pRel, Opcodes.INVOKESTATIC, csiCls, "releaseChunk",
                        "(L" + ccrRef + ";L" + chunkRef + ";)V") == 1
                && countExactCalls(pRel, Opcodes.INVOKEVIRTUAL, ccrRef, "releaseChunk", chunkArgDesc) == 0);
        // 負對照：SaveChunkThread 其餘方法（addUnloadedJob/run/update/saveNow/saveLater/quit）零波及
        ClassNode pSctNode = classNode(distJava, sctCls);
        boolean sctClean = pSctNode.methods.stream()
                .filter(m -> !(m.name.equals("addLoadedJob") && m.desc.equals(addLoadedDesc)))
                .allMatch(m -> countCallsToOwner(m, csiCls) == 0);
        failed += check("W9 負對照：SaveChunkThread 除 addLoadedJob 外零 ChunkSaveIsolation 呼叫", sctClean);
        // helper off 路徑保真：kill switch（-Dmdc.chunkSaveIsolation=0）的委派路徑必須是原味
        // vanilla 呼叫——三個池 helper 各含恰 1 個對應 invokevirtual
        failed += check("W9 helper off 路徑：getChunk/getByteBuffer/releaseChunk 各含 vanilla 委派 x1",
                countExactCalls(method(distJava, csiCls, "getChunk", "(L" + ccrRef + ";)L" + chunkRef + ";"),
                        Opcodes.INVOKEVIRTUAL, ccrRef, "getChunk", getChunkDesc) == 1
                && countExactCalls(method(distJava, csiCls, "getByteBuffer", "(L" + ccrRef + ";L" + chunkRef + ";)V"),
                        Opcodes.INVOKEVIRTUAL, ccrRef, "getByteBuffer", chunkArgDesc) == 1
                && countExactCalls(method(distJava, csiCls, "releaseChunk", "(L" + ccrRef + ";L" + chunkRef + ";)V"),
                        Opcodes.INVOKEVIRTUAL, ccrRef, "releaseChunk", chunkArgDesc) == 1);

        // ---- 抑噪：GameServer.sendToxicBuilding 的 log 改道（只攔 log，封包段不得被動到）----
        String gsCls = "zombie/network/GameServer";
        String dlCls = "zombie/debug/DebugLog";
        String dlTypeDesc = "(Lzombie/debug/DebugType;Ljava/lang/String;)V";
        MethodNode vToxic = methodFromJar(jar, gsCls, "sendToxicBuilding", "(IIZ)V");
        // vanilla 前提：方法內恰一個 DebugLog.log(DebugType,String)，且封包段確實存在
        //（endPacket 是「真的在送封包」的錨——若 TIS 改寫成不送封包，抑噪的前提說明就過時了）
        failed += check("抑噪 vanilla 前提：sendToxicBuilding 恰一個 DebugLog.log(DebugType,String)＋封包段存在",
                countExactCalls(vToxic, Opcodes.INVOKESTATIC, dlCls, "log", dlTypeDesc) == 1
                && countCalls(vToxic, "zombie/network/PacketTypes$PacketType", "send") == 1);
        MethodNode pToxic = method(distJava, gsCls, "sendToxicBuilding", "(IIZ)V");
        failed += check("抑噪手術後：log 改道 x1、原 DebugLog.log 歸零、封包段逐項未變",
                countExactCalls(pToxic, Opcodes.INVOKESTATIC, "zombie/mdc/LogFilter", "logType", dlTypeDesc) == 1
                && countExactCalls(pToxic, Opcodes.INVOKESTATIC, dlCls, "log", dlTypeDesc) == 0
                && countCalls(pToxic, "zombie/network/PacketTypes$PacketType", "send")
                        == countCalls(vToxic, "zombie/network/PacketTypes$PacketType", "send")
                && countCalls(pToxic, "zombie/network/PacketTypes$PacketType", "doPacket")
                        == countCalls(vToxic, "zombie/network/PacketTypes$PacketType", "doPacket")
                && countCalls(pToxic, "zombie/core/network/ByteBufferWriter", "putInt")
                        == countCalls(vToxic, "zombie/core/network/ByteBufferWriter", "putInt")
                && countCalls(pToxic, "zombie/core/network/ByteBufferWriter", "putBoolean")
                        == countCalls(vToxic, "zombie/core/network/ByteBufferWriter", "putBoolean")
                && realInsnCount(pToxic) == realInsnCount(vToxic));
        // 負對照：GameServer 全 class 的其他 DebugLog.log(DebugType,String) 一律保持 vanilla。
        // 全 class 有 21 個同 descriptor 呼叫點，class-wide 誤改會誤攔另外 20 個。
        ClassNode vGs = classNodeFromJar(jar, gsCls);
        ClassNode pGs = classNode(distJava, gsCls);
        int vGsLog = classWideCalls(vGs, Opcodes.INVOKESTATIC, dlCls, "log", dlTypeDesc);
        failed += check("抑噪負對照：GameServer 其餘 DebugLog.log(DebugType,String) 全數保持 vanilla（20→19）",
                vGsLog == 20
                && classWideCalls(pGs, Opcodes.INVOKESTATIC, dlCls, "log", dlTypeDesc) == vGsLog - 1
                && classWideCalls(pGs, Opcodes.INVOKESTATIC, "zombie/mdc/LogFilter", "logType", dlTypeDesc) == 1);

        // 退役（2026-09-02）：食材重量記憶化（InventoryItem.getExtraItemsWeight 的
        // CreateItem 改道）的全部 vanilla 前提、負對照與 helper 契約斷言。observe 實測
        // 收益僅 0.06–0.18%，「永不啟用 on」已定案，刀與斷言一併移除。
        // 詳見 docs/patches.md 2w；復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

        // ---- W10 卡讀條根治（NetTimedAction.parse 例外攔截；W10-A 已於 42.21 官方修正後退役）----
        String ntaCls = "zombie/core/NetTimedAction";
        String ntaPktCls = "zombie/network/packets/NetTimedActionPacket";
        String ntaGuardCls = "zombie/mdc/NetTimedActionGuard";
        String luaCaller = "se/krka/kahlua/integration/LuaCaller";
        String pcDesc = "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)"
                + "Lse/krka/kahlua/integration/LuaReturn;";
        String pcHelperDesc = "(L" + luaCaller + ";Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;"
                + "[Ljava/lang/Object;)Lse/krka/kahlua/integration/LuaReturn;";
        String ntaParseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String bbwDesc = "(Lzombie/core/network/ByteBufferWriter;)V";
        String psDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String tsCls = "Lzombie/core/Transaction$TransactionState;";

        // B 刀的錨：parse 內恰一個 protectedCall（其餘同名呼叫在 getDuration/start/stop/perform，
        // 不在本方法；method-scope 鎖定＋下面的 class-wide 差值負對照一起堵住外洩）
        MethodNode vNtaParse = methodFromJar(jar, ntaCls, "parse", ntaParseDesc);
        failed += check("W10 vanilla 前提：NetTimedAction.parse 內 LuaCaller.protectedCall 恰 1 處",
                countExactCalls(vNtaParse, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc) == 1);
        // B 刀不新增失敗語意——它讓 vanilla 既有的 `action = null; return;` 真正被走到。
        // 那條路徑必須存在（ACONST_NULL → PUTFIELD action），否則本刀的前提就沒了。
        boolean vanillaNullsAction = false;
        for (AbstractInsnNode in = vNtaParse.instructions.getFirst(); in != null; in = in.getNext()) {
            if (in.getOpcode() == Opcodes.ACONST_NULL && nextReal(in) instanceof FieldInsnNode fi
                    && fi.getOpcode() == Opcodes.PUTFIELD && ntaCls.equals(fi.owner) && "action".equals(fi.name)) {
                vanillaNullsAction = true;
                break;
            }
        }
        failed += check("W10 vanilla 前提：parse 內存在 action=null 失敗路徑（B 刀的著力點，非新增語意）",
                vanillaNullsAction);

        // D 刀／B 刀的 Reject 出口：42.21 原版 processServer 對 act（slot 3）setState 後也以 act 序列化
        // （42.20.4 用 this.write 送出 Request state，當時由 W10-A 補正；官方修正後 A 刀退役）。
        // TIS 退回 this.write 時本條紅——那時 action=null 的 Reject 又會帶錯 state，需重估 A 刀。
        MethodNode vNtaProcess = methodFromJar(jar, ntaPktCls, "processServer", psDesc);
        int writeOnAct = 0;
        int writeTotal = 0;
        for (AbstractInsnNode in = vNtaProcess.instructions.getFirst(); in != null; in = in.getNext()) {
            if (!(in instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKEVIRTUAL
                    || !"write".equals(mi.name) || !bbwDesc.equals(mi.desc)) {
                continue;
            }
            writeTotal++;
            AbstractInsnNode receiver = prevReal(prevReal(in));   // receiver, bbw, write
            if (ntaCls.equals(mi.owner) && receiver instanceof VarInsnNode v
                    && v.getOpcode() == Opcodes.ALOAD && v.var != 0) {
                writeOnAct++;
            }
        }
        int setStateOnAct = 0;
        for (AbstractInsnNode in = vNtaProcess.instructions.getFirst(); in != null; in = in.getNext()) {
            if (!(in instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKEVIRTUAL
                    || !ntaCls.equals(mi.owner) || !"setState".equals(mi.name) || !("(" + tsCls + ")V").equals(mi.desc)) {
                continue;
            }
            AbstractInsnNode receiver = prevReal(prevReal(in));   // receiver, getstatic state, setState
            if (receiver instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var != 0) {
                setStateOnAct++;
            }
        }
        failed += check("W10 vanilla 前提（Reject 出口，W10-A 退役依據）：processServer 的 write 兩處與 setState 兩處"
                + " receiver 皆為 act（非 this）＝ action=null 的初始回覆帶 Reject state",
                writeTotal == 2 && writeOnAct == 2 && setStateOnAct == 2);

        // 手術後：兩處改道、原呼叫歸零、真指令數不變（1:1 同形替換）
        MethodNode pNtaParse = method(distJava, ntaCls, "parse", ntaParseDesc);
        failed += check("W10/D 手術後：parse headCall＋protectedCall 改道 x1、原呼叫歸零、真指令恰 +2",
                headCallOk(pNtaParse, ntaGuardCls, "beginParse", "(L" + ntaCls + ";)V")
                && countExactCalls(pNtaParse, Opcodes.INVOKESTATIC, ntaGuardCls, "protectedCall", pcHelperDesc) == 1
                && countExactCalls(pNtaParse, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc) == 0
                && realInsnCount(pNtaParse) == realInsnCount(vNtaParse) + 2);
        MethodNode pNtaProcess = method(distJava, ntaPktCls, "processServer", psDesc);
        failed += check("W10-A 退役：processServer 不經 NetTimedActionGuard、兩個 act.write 原樣保留",
                countCalls(pNtaProcess, ntaGuardCls, "write") == 0
                && countExactCalls(pNtaProcess, Opcodes.INVOKEVIRTUAL, ntaCls, "write", bbwDesc) == 2);

        // helper 契約 1：catch 型別鎖定 RuntimeException——Error（SOE／OOM）必須穿透，
        // 與 W6 同紀律。放寬成 Throwable 會把致命錯誤變成「靜默 reject」。
        MethodNode guardCall = method(distJava, ntaGuardCls, "protectedCall", pcHelperDesc);
        failed += check("W10 helper 契約：protectedCall 的 catch 恰一個且型別為 RuntimeException（Error 穿透）",
                guardCall.tryCatchBlocks != null && guardCall.tryCatchBlocks.size() == 1
                && "java/lang/RuntimeException".equals(guardCall.tryCatchBlocks.get(0).type));
        // helper 契約 2：委派回原方法恰 2 處（kill switch 直通＋try 內正常路徑），且 caller 只被呼叫這兩次
        failed += check("W10 helper 契約：protectedCall 委派原呼叫恰 2 處（off 直通＋on 正常路徑）",
                countExactCalls(guardCall, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc) == 2);

        // 負對照（相對 vanilla 差值，避免絕對零在 PZ 新增同名呼叫時誤報）：
        // NetTimedAction 只少一個 protectedCall（getDuration/start/stop/perform 逐一未動）。
        failed += check("W10 負對照：NetTimedAction 全 class protectedCall 恰少 1（其餘方法未動）",
                classWideCalls(classNode(distJava, ntaCls), Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc)
                        == classWideCalls(classNodeFromJar(jar, ntaCls), Opcodes.INVOKEVIRTUAL, luaCaller,
                                "protectedCall", pcDesc) - 1
                && classWideCalls(classNode(distJava, ntaCls), Opcodes.INVOKESTATIC, ntaGuardCls,
                        "protectedCall", pcHelperDesc) == 1);

        // W10-D：只在本次 NetTimedAction.parse 內處理參數解析失敗，不改共用 table decoder。
        String netTableCls = "zombie/network/PZNetKahluaTableImpl";
        String argsLoadDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String argsLoadHelperDesc = "(L" + netTableCls + ";Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        failed += check("W10-D vanilla：parse 的 load 恰 1 且先於 ctor，解析沒有自身 catch",
                countExactCalls(vNtaParse, Opcodes.INVOKEVIRTUAL, netTableCls, "load", argsLoadDesc) == 1
                && firstCallIndex(vNtaParse, Opcodes.INVOKEVIRTUAL, netTableCls, "load", argsLoadDesc)
                        < firstCallIndex(vNtaParse, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc)
                && vNtaParse.tryCatchBlocks.isEmpty());
        failed += check("W10-D：loadArgs 改道恰 1、原 load 歸零、beginParse 先於 loadArgs",
                countExactCalls(pNtaParse, Opcodes.INVOKESTATIC, ntaGuardCls, "loadArgs", argsLoadHelperDesc) == 1
                && countExactCalls(pNtaParse, Opcodes.INVOKEVIRTUAL, netTableCls, "load", argsLoadDesc) == 0
                && firstCallIndex(pNtaParse, Opcodes.INVOKESTATIC, ntaGuardCls, "beginParse", "(L" + ntaCls + ";)V")
                        < firstCallIndex(pNtaParse, Opcodes.INVOKESTATIC, ntaGuardCls, "loadArgs", argsLoadHelperDesc));
        MethodNode gLoadArgs = method(distJava, ntaGuardCls, "loadArgs", argsLoadHelperDesc);
        failed += check("W10-D：loadArgs 只攔 RuntimeException，Error 不降級",
                !gLoadArgs.tryCatchBlocks.isEmpty()
                && gLoadArgs.tryCatchBlocks.stream().allMatch(t -> "java/lang/RuntimeException".equals(t.type)));
        // W51（docs/patches.md 2bo）：共用 table decoder 只為觀測重新出貨。存在理由：原版 type 17 查不到 online ID
        // 就把 null 交給呼叫端、不留紀錄（TIS 補上紀錄或拒絕時紅＝重估）。手術：唯一 AnimalID.parse 同形改道，
        // 原呼叫在 helper 的 try 之外；其餘方法逐指令不變——W10-D2 的猜測改道不得回來。
        // 42.22：typed decoder 從 load(…B) 改成帶巢狀深度的 load(…BI)（舊方法刪除），type 17 語境不變。
        String animalIdCls = "zombie/network/fields/character/AnimalID";
        String typedLoadDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;BI)Ljava/lang/Object;";
        String parseAnimalIdDesc = "(L" + animalIdCls + ";" + argsLoadDesc.substring(1);
        MethodNode vTypedLoad = methodFromJar(jar, netTableCls, "load", typedLoadDesc);
        AbstractInsnNode vAnimalParse = null;
        for (AbstractInsnNode in : vTypedLoad.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, animalIdCls, "parse", argsLoadDesc)) vAnimalParse = in;
        }
        AbstractInsnNode vAfterParse = vAnimalParse == null ? null : nextReal(nextReal(vAnimalParse));
        failed += check("W51 vanilla：AnimalID.parse 只以 AnimalInstanceManager.get 查 online ID；load(…BI) 恰 1 處 parse，之後直接回 getAnimal()",
                methodText(methodFromJar(jar, animalIdCls, "parse", argsLoadDesc)).contains(
                        "INVOKEVIRTUAL zombie/popman/animal/AnimalInstanceManager.get (S)Lzombie/characters/animals/IsoAnimal;")
                && countExactCalls(vTypedLoad, Opcodes.INVOKEVIRTUAL, animalIdCls, "parse", argsLoadDesc) == 1
                && isCall(vAfterParse, Opcodes.INVOKEVIRTUAL, animalIdCls, "getAnimal", "()Lzombie/characters/animals/IsoAnimal;")
                && nextReal(vAfterParse).getOpcode() == Opcodes.ARETURN);
        failed += check("W51 load(…BI) 唯一 AnimalID.parse 同形改道 NetTimedActionGuard.parseAnimalId，其餘指令與 frames 保留",
                methodText(vTypedLoad).replace("INVOKEVIRTUAL " + animalIdCls + ".parse " + argsLoadDesc,
                        "INVOKESTATIC " + ntaGuardCls + ".parseAnimalId " + parseAnimalIdDesc)
                        .equals(methodText(method(distJava, netTableCls, "load", typedLoadDesc))));
        int netTableDiffs = 0;
        for (MethodNode original : classNodeFromJar(jar, netTableCls).methods) {
            if ((original.name + original.desc).equals("load" + typedLoadDesc)) continue;
            if (!methodText(original).equals(methodText(method(distJava, netTableCls, original.name, original.desc)))) netTableDiffs++;
        }
        failed += check("W51 PZNetKahluaTableImpl 其餘方法逐指令不變（W10-D2 的 loadComponent 猜測改道不得回來）", netTableDiffs == 0);
        MethodNode gParseAnimal = method(distJava, ntaGuardCls, "parseAnimalId", parseAnimalIdDesc);
        failed += check("W51 helper 契約：parseAnimalId 恰委派 1 次原 parse，且不在任何 try 內（解析例外照原版外傳）",
                countExactCalls(gParseAnimal, Opcodes.INVOKEVIRTUAL, animalIdCls, "parse", argsLoadDesc) == 1
                && callsInsideTryRange(gParseAnimal, Opcodes.INVOKEVIRTUAL, animalIdCls, "parse", argsLoadDesc) == 0);

        // D1 診斷只能回讀已確定由 loadComponent 消費的 long＋short；不是猜 payload 內容。
        String componentLoadDesc = "(Ljava/nio/ByteBuffer;Lzombie/network/IConnection;)Lzombie/entity/Component;";
        MethodNode componentLoad = methodFromJar(jar, netTableCls, "loadComponent", componentLoadDesc);
        AbstractInsnNode[] componentWire = firstReal(componentLoad, 14);
        failed += check("W10-D 診斷：loadComponent 恰先讀 long/short，再查 entity/type 並解參考，無其他 buffer 操作",
                realInsnCount(componentLoad) == 14 && componentLoad.tryCatchBlocks.isEmpty()
                && isVar(componentWire[0], Opcodes.ALOAD, 0)
                && isCall(componentWire[1], Opcodes.INVOKEVIRTUAL, "java/nio/ByteBuffer", "getLong", "()J")
                && isVar(componentWire[2], Opcodes.LSTORE, 2)
                && isVar(componentWire[3], Opcodes.ALOAD, 0)
                && isCall(componentWire[4], Opcodes.INVOKEVIRTUAL, "java/nio/ByteBuffer", "getShort", "()S")
                && isVar(componentWire[5], Opcodes.ISTORE, 4)
                && isVar(componentWire[6], Opcodes.LLOAD, 2)
                && isCall(componentWire[7], Opcodes.INVOKESTATIC, "zombie/entity/GameEntityManager",
                        "GetEntity", "(J)Lzombie/entity/GameEntity;")
                && isVar(componentWire[8], Opcodes.ASTORE, 5)
                && isVar(componentWire[9], Opcodes.ALOAD, 5)
                && isVar(componentWire[10], Opcodes.ILOAD, 4)
                && isCall(componentWire[11], Opcodes.INVOKESTATIC, "zombie/entity/ComponentType",
                        "FromId", "(S)Lzombie/entity/ComponentType;")
                && isCall(componentWire[12], Opcodes.INVOKEVIRTUAL, "zombie/entity/GameEntity",
                        "getComponent", "(Lzombie/entity/ComponentType;)Lzombie/entity/Component;")
                && componentWire[13].getOpcode() == Opcodes.ARETURN);
        failed += check("W10-D 診斷：parse 配置原版 table，上拋鏈沒有 catch/finally 改動 reader",
                countNew(vNtaParse, netTableCls) == 1
                && methodFromJar(jar, netTableCls, "load", argsLoadDesc).tryCatchBlocks.isEmpty()
                && methodFromJar(jar, netTableCls, "load",
                        "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;I)V").tryCatchBlocks.isEmpty()
                && methodFromJar(jar, netTableCls, "load", typedLoadDesc).tryCatchBlocks.isEmpty());

        // ---- W11 動物聲音排序活鎖捕手 ----
        String basCls = "zombie/characters/BaseAnimalSoundManager";
        String asgCls = "zombie/mdc/AnimalSortGuard";
        String sortDesc = "(Ljava/util/Comparator;)V";
        String sortHelperDesc = "(Ljava/util/ArrayList;Ljava/util/Comparator;)V";
        // vanilla 前提 1：update()V 內恰 1 個 ArrayList.sort callsite
        MethodNode vBasUpdate = methodFromJar(jar, basCls, "update", "()V");
        failed += check("W11 vanilla 前提：update()V 內 ArrayList.sort 恰 1 處",
                countExactCalls(vBasUpdate, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "sort", sortDesc) == 1);
        // vanilla 前提 2（活鎖機制的錨）：sort 在 clear 之前——TIS 若把 clear 移進 finally
        // 或移到 sort 前，活鎖機制消失，本刀該重新評估（此條會紅提醒）。
        failed += check("W11 vanilla 前提：sort 先於 characters.clear()（活鎖機制的順序錨）",
                firstCallIndex(vBasUpdate, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "sort", sortDesc)
                        < firstCallIndex(vBasUpdate, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "clear", "()V"));
        // 手術後：改道 x1、原 sort 歸零、真指令數不變（1:1 同形替換）
        MethodNode pBasUpdate = method(distJava, basCls, "update", "()V");
        failed += check("W11 手術後：update 改道 x1、原 sort 歸零、真指令數不變",
                countExactCalls(pBasUpdate, Opcodes.INVOKESTATIC, asgCls, "sort", sortHelperDesc) == 1
                && countExactCalls(pBasUpdate, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "sort", sortDesc) == 0
                && realInsnCount(pBasUpdate) == realInsnCount(vBasUpdate));
        // helper 契約：catch 恰 1 個且型別鎖 IllegalArgumentException（其他 RuntimeException
        // 與 Error 必須穿透——放寬成 RuntimeException 會把未知錯誤降級成安靜的順序退化）
        MethodNode guardSort = method(distJava, asgCls, "sort", sortHelperDesc);
        failed += check("W11 helper 契約：catch 恰 1 個且型別為 IllegalArgumentException",
                guardSort.tryCatchBlocks != null && guardSort.tryCatchBlocks.size() == 1
                && "java/lang/IllegalArgumentException".equals(guardSort.tryCatchBlocks.get(0).type));
        // helper 契約：委派原 sort 恰 2 處（kill switch 直通＋try 內正常路徑）
        failed += check("W11 helper 契約：sort 委派恰 2 處（off 直通＋on 正常路徑）",
                countExactCalls(guardSort, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "sort", sortDesc) == 2);
        // 負對照：全 class 只少這一個 sort callsite
        failed += check("W11 負對照：BaseAnimalSoundManager 全 class ArrayList.sort 恰少 1、改道恰 1",
                classWideCalls(classNode(distJava, basCls), Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "sort", sortDesc)
                        == classWideCalls(classNodeFromJar(jar, basCls), Opcodes.INVOKEVIRTUAL, "java/util/ArrayList",
                                "sort", sortDesc) - 1
                && classWideCalls(classNode(distJava, basCls), Opcodes.INVOKESTATIC, asgCls, "sort", sortHelperDesc) == 1);

        // ---- W13 動物同步範圍對齊 ----
        String asmCls = "zombie/popman/animal/AnimalSynchronizationManager";
        String argCls = "zombie/mdc/AnimalRelevancyGate";
        String udpCls = "zombie/core/raknet/UdpConnection";
        String sendDesc = "(L" + udpCls + ";ZLjava/util/HashSet;)V";
        String relDesc = "(FFF)Z";
        String relHelperDesc = "(L" + udpCls + ";FFF)Z";
        MethodNode vSend = methodFromJar(jar, asmCls, "sendUpdateToClient", sendDesc);
        MethodNode vOnScreen = methodFromJar(jar, asmCls, "isAnimalOnScreen",
                "(L" + udpCls + ";Lzombie/characters/animals/IsoAnimal;)Z");
        // vanilla 前提 1：sendUpdateToClient 內恰 1 個 RelevantTo callsite（offset 242）
        failed += check("W13 vanilla 前提：sendUpdateToClient 內 RelevantTo 恰 1 處",
                countExactCalls(vSend, Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc) == 1);
        // vanilla 前提 2（缺陷的結構事實）：relevancy 半徑由 getRelevantRange 導出，
        // 而 client 實際載入範圍是 chunkGridWidth ——vanilla 在這個方法裡從不讀後者。
        // TIS 若改用 chunkGridWidth（或把常數對齊）本條會紅，提醒重估／撤刀。
        failed += check("W13 vanilla 前提：半徑源自 getRelevantRange 恰 1、且不讀 getChunkGridWidth",
                countExactCalls(vSend, Opcodes.INVOKEVIRTUAL, udpCls, "getRelevantRange", "()B") == 1
                && countExactCalls(vSend, Opcodes.INVOKEVIRTUAL, udpCls, "getChunkGridWidth", "()I") == 0);
        // vanilla 前提 3：isAnimalOnScreen 有同形的 (relevantRange-2)*10 幾何但不經 RelevantTo
        // ——確認 redirect 不會誤改 800/1000ms 節拍判定（constChange 的取捨理由見 patches.md 2aa）。
        failed += check("W13 vanilla 前提：isAnimalOnScreen 不呼叫 RelevantTo（redirect 不會誤改節拍）",
                countExactCalls(vOnScreen, Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc) == 0
                && countExactCalls(vOnScreen, Opcodes.INVOKEVIRTUAL, udpCls, "getRelevantRange", "()B") == 1);
        // 手術後：改道 x1、原 RelevantTo 歸零、真指令數不變（1:1 同形替換）
        MethodNode pSend = method(distJava, asmCls, "sendUpdateToClient", sendDesc);
        failed += check("W13 手術後：sendUpdateToClient 改道 x1、原 RelevantTo 歸零、真指令數不變",
                countExactCalls(pSend, Opcodes.INVOKESTATIC, argCls, "relevantTo", relHelperDesc) == 1
                && countExactCalls(pSend, Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc) == 0
                && realInsnCount(pSend) == realInsnCount(vSend));
        // 手術後：節拍判定完全未被碰到（isAnimalOnScreen 逐指令與 vanilla 相同）
        MethodNode pOnScreen = method(distJava, asmCls, "isAnimalOnScreen",
                "(L" + udpCls + ";Lzombie/characters/animals/IsoAnimal;)Z");
        failed += check("W13 手術後：isAnimalOnScreen 未被改動（真指令數與 getRelevantRange 皆同）",
                realInsnCount(pOnScreen) == realInsnCount(vOnScreen)
                && countExactCalls(pOnScreen, Opcodes.INVOKEVIRTUAL, udpCls, "getRelevantRange", "()B") == 1
                && countExactCalls(pOnScreen, Opcodes.INVOKESTATIC, argCls, "relevantTo", relHelperDesc) == 0);
        // helper 契約：半徑必須來自 server 保存的 client-reported chunk-grid width，
        // 且三條 vanilla 委派路徑都在
        MethodNode gateEntry = method(distJava, argCls, "relevantTo", relHelperDesc);
        MethodNode gateAligned = method(distJava, argCls, "alignedRadius", "(L" + udpCls + ";)F");
        MethodNode gateVanilla = method(distJava, argCls, "vanilla", "(L" + udpCls + ";FFF)Z");
        failed += check("W13 helper 契約：對齊半徑讀 getChunkGridWidth 恰 1（幾何唯一來源）",
                countExactCalls(gateAligned, Opcodes.INVOKEVIRTUAL, udpCls, "getChunkGridWidth", "()I") == 1);
        failed += check("W13 helper 契約：入口 3 條 vanilla 委派＋2 次夾過半徑判定，vanilla() 內恰 1 次原呼叫",
                countExactCalls(gateEntry, Opcodes.INVOKESTATIC, argCls, "vanilla", "(L" + udpCls + ";FFF)Z") == 3
                && countExactCalls(gateEntry, Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc) == 2
                && countExactCalls(gateVanilla, Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc) == 1);
        // helper 契約：載具排除必須存在且真的走 vanilla（W13 blocking 修正的核心——
        // IsoChunkMap.ProcessChunkPos 在載具內把 chunk 中心前移，server 無從得知，
        // 任何以玩家為中心的半徑在載具情境都會同時誤擋前側、誤放後側）
        MethodNode gateVehicle = method(distJava, argCls, "anyPlayerInVehicle", "(L" + udpCls + ";)Z");
        failed += check("W13 helper 契約：載具排除讀 getPlayerAt 與 getVehicle 各恰 1",
                countExactCalls(gateVehicle, Opcodes.INVOKEVIRTUAL, udpCls, "getPlayerAt",
                        "(I)Lzombie/characters/IsoPlayer;") == 1
                && countExactCalls(gateVehicle, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer",
                        "getVehicle", "()Lzombie/vehicles/BaseVehicle;") == 1);
        failed += check("W13 helper 契約：入口在夾取前呼叫載具排除恰 1 次",
                countExactCalls(gateEntry, Opcodes.INVOKESTATIC, argCls, "anyPlayerInVehicle",
                        "(L" + udpCls + ";)Z") == 1);

        // 負對照：全 class 只少這一個 RelevantTo callsite
        failed += check("W13 負對照：AnimalSynchronizationManager 全 class RelevantTo 恰少 1、改道恰 1",
                classWideCalls(classNode(distJava, asmCls), Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc)
                        == classWideCalls(classNodeFromJar(jar, asmCls), Opcodes.INVOKEVIRTUAL, udpCls,
                                "RelevantTo", relDesc) - 1
                && classWideCalls(classNode(distJava, asmCls), Opcodes.INVOKESTATIC, argCls,
                        "relevantTo", relHelperDesc) == 1);

        // ---- W14 動物 requested 冷卻＋範圍閘 ----
        String reqCls = "zombie/mdc/AnimalRequestGate";
        String aupCls = "zombie/network/packets/character/AnimalUpdatePacket";
        String aimCls = "zombie/popman/animal/AnimalInstanceManager";
        String getPacketDesc = "(Lzombie/network/PacketTypes$PacketType;)Lzombie/network/packets/INetworkPacket;";
        String getPacketHelperDesc = "(L" + udpCls + ";Lzombie/network/PacketTypes$PacketType;)Lzombie/network/packets/INetworkPacket;";
        String mapGetDesc = "(Ljava/lang/Object;)Ljava/lang/Object;";
        String filterDesc = "(Ljava/util/HashMap;Ljava/lang/Object;)Ljava/lang/Object;";
        // vanilla 前提 1：sendUpdateToClient 內 HashMap.get 恰 3（offset 83 requests.get(Long guid)
        // ＋ offset 370/419 timerUpdateAnimal.get(Short)）、UdpConnection.getPacket 恰 2
        // （reliable/unreliable 分支）。任一數目漂移＝TIS 改了填充邏輯，runtime 分流假設要重估。
        failed += check("W14 vanilla 前提：sendUpdateToClient 內 HashMap.get 恰 3、getPacket 恰 2",
                countExactCalls(vSend, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "get", mapGetDesc) == 3
                && countExactCalls(vSend, Opcodes.INVOKEVIRTUAL, udpCls, "getPacket", getPacketDesc) == 2);
        // vanilla 前提 1b（ThreadLocal 捕獲的時序錨）：兩個 getPacket 分支都必須先於
        // requests.get(Long)。若 TIS 保留呼叫數卻把 requested 填充移到 getPacket 之前，
        // 捕獲就會缺失——本刀的設計是「缺失＝null＝跳過範圍檢查」（fail-open 到保守側），
        // 但那等於範圍閘靜默失效，故釘成前提讓建置紅、而不是默默降級。
        failed += check("W14 vanilla 前提：getPacket（兩分支最晚者）先於 requests.get(Long)（捕獲時序錨）",
                lastCallIndex(vSend, Opcodes.INVOKEVIRTUAL, udpCls, "getPacket", getPacketDesc)
                        < firstCallIndex(vSend, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "get", mapGetDesc));
        // vanilla 前提 2：client 端 sendRequestToServer 走 invokeinterface IConnection.getPacket
        // （不同 opcode＋owner）——這是「redirect 不會誤中 client 路徑」的結構事實。
        MethodNode vSendReq = methodFromJar(jar, asmCls, "sendRequestToServer",
                "(Lzombie/network/IConnection;)V");
        failed += check("W14 vanilla 前提：sendRequestToServer 用 invokeinterface IConnection.getPacket（redirect 不會誤中）",
                countExactCalls(vSendReq, Opcodes.INVOKEINTERFACE, "zombie/network/IConnection", "getPacket", getPacketDesc) == 1
                && countExactCalls(vSendReq, Opcodes.INVOKEVIRTUAL, udpCls, "getPacket", getPacketDesc) == 0);
        // vanilla 前提 3：AnimalUpdatePacket.write 的 requested 區對 animal==null 直接跳過、
        // requestedCount 由實際寫入數回填（AnimalInstanceManager.get 恰 2：requested＋updated 迴圈）
        // ——這是「過濾 requested 集合 wire-safe」的結構依據。
        MethodNode vWrite = methodFromJar(jar, aupCls, "write", "(Lzombie/core/network/ByteBufferWriter;)V");
        failed += check("W14 vanilla 前提：AnimalUpdatePacket.write 內 AnimalInstanceManager.get 恰 2（null 跳過＝wire-safe 依據）",
                countExactCalls(vWrite, Opcodes.INVOKEVIRTUAL, aimCls, "get", "(S)Lzombie/characters/animals/IsoAnimal;") == 2);
        // 手術後：getPacket 改道 x2、HashMap.get 改道 x3、原呼叫歸零、真指令數不變（1:1 x6 含 W13）
        failed += check("W14 手術後：sendUpdateToClient getPacket 改道 x2、HashMap.get 改道 x3、原呼叫歸零、真指令數不變",
                countExactCalls(pSend, Opcodes.INVOKESTATIC, reqCls, "getPacket", getPacketHelperDesc) == 2
                && countExactCalls(pSend, Opcodes.INVOKEVIRTUAL, udpCls, "getPacket", getPacketDesc) == 0
                && countExactCalls(pSend, Opcodes.INVOKESTATIC, reqCls, "filterRequests", filterDesc) == 3
                && countExactCalls(pSend, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "get", mapGetDesc) == 0
                && realInsnCount(pSend) == realInsnCount(vSend));
        // 手術後：AnimalUpdatePacket 與 sendRequestToServer 逐項未被碰（wire 格式與 client 路徑零改動）
        failed += check("W14 手術後：AnimalUpdatePacket.write 與 sendRequestToServer 未被改動",
                realInsnCount(method(distJava, asmCls, "sendRequestToServer", "(Lzombie/network/IConnection;)V"))
                        == realInsnCount(vSendReq)
                && classWideCalls(classNode(distJava, asmCls), Opcodes.INVOKESTATIC, reqCls, "getPacket", getPacketHelperDesc) == 2
                && classWideCalls(classNode(distJava, asmCls), Opcodes.INVOKESTATIC, reqCls, "filterRequests", filterDesc) == 3);
        // helper 契約：filterRequests 恰 1 次原 HashMap.get 委派（timer 直通與 raw 讀共用同一次）
        // ＋恰 1 次存在性查詢（`AnimalInstanceManager.get(S)`）——後者刻意與 RANGE_MODE 無關，
        // 是「不存在的 ID 一律不 mark」的實作依據（堵大量假 ID 灌爆 bucket 清冷卻的路徑）；
        // 範圍閘本身只做幾何（animal 由呼叫端解析），故 RelevantTo／getRelevantRange 各恰 1。
        MethodNode gateFilter = method(distJava, reqCls, "filterRequests", filterDesc);
        MethodNode gateRange = method(distJava, reqCls, "allowRange",
                "(L" + udpCls + ";Lzombie/characters/animals/IsoAnimal;)Z");
        failed += check("W14 helper 契約：filterRequests 內原 HashMap.get 委派恰 1、存在性查詢恰 1",
                countExactCalls(gateFilter, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "get", mapGetDesc) == 1
                && countExactCalls(gateFilter, Opcodes.INVOKEVIRTUAL, aimCls, "get",
                        "(S)Lzombie/characters/animals/IsoAnimal;") == 1);
        failed += check("W14 helper 契約：範圍閘只做幾何（RelevantTo／getRelevantRange 各恰 1、零存在性查詢）",
                countExactCalls(gateRange, Opcodes.INVOKEVIRTUAL, udpCls, "RelevantTo", relDesc) == 1
                && countExactCalls(gateRange, Opcodes.INVOKEVIRTUAL, udpCls, "getRelevantRange", "()B") == 1
                && countExactCalls(gateRange, Opcodes.INVOKEVIRTUAL, aimCls, "get",
                        "(S)Lzombie/characters/animals/IsoAnimal;") == 0);
        // helper 契約：連線捕獲恰 1 次 ThreadLocal.set ＋ 恰 1 次原 getPacket 委派
        MethodNode gateCapture = method(distJava, reqCls, "getPacket", getPacketHelperDesc);
        failed += check("W14 helper 契約：getPacket 捕獲恰 1 次 ThreadLocal.set＋恰 1 次原委派",
                countExactCalls(gateCapture, Opcodes.INVOKEVIRTUAL, "java/lang/ThreadLocal", "set", "(Ljava/lang/Object;)V") == 1
                && countExactCalls(gateCapture, Opcodes.INVOKEVIRTUAL, udpCls, "getPacket", getPacketDesc) == 1);
        // 負對照：全 class 的 getPacket/HashMap.get 差額全部落在 sendUpdateToClient
        failed += check("W14 負對照：全 class getPacket 恰少 2、HashMap.get 恰少 3（其餘方法未動）",
                classWideCalls(classNode(distJava, asmCls), Opcodes.INVOKEVIRTUAL, udpCls, "getPacket", getPacketDesc)
                        == classWideCalls(classNodeFromJar(jar, asmCls), Opcodes.INVOKEVIRTUAL, udpCls,
                                "getPacket", getPacketDesc) - 2
                && classWideCalls(classNode(distJava, asmCls), Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "get", mapGetDesc)
                        == classWideCalls(classNodeFromJar(jar, asmCls), Opcodes.INVOKEVIRTUAL, "java/util/HashMap",
                                "get", mapGetDesc) - 3);

        // ---- W15 主迴圈凍結看門狗 ----
        String wdCls = "zombie/mdc/MainLoopWatchdog";
        String smCls = "zombie/network/ServerMap";
        String wdTickDesc = "(L" + smCls + ";)V";
        // vanilla 前提：GameServer.main 主迴圈對 preupdate 恰 1 個 callsite——「幀齡」語意
        // 建立在「每圈恰一次」上；TIS 改成多處呼叫或移除時建置紅、重選掛點而非默默失真。
        MethodNode vGsMain = methodFromJar(jar, "zombie/network/GameServer", "main",
                "([Ljava/lang/String;)V");
        failed += check("W15 vanilla 前提：GameServer.main 內 ServerMap.preupdate 恰 1 處（每幀恰一次）",
                countExactCalls(vGsMain, Opcodes.INVOKEVIRTUAL, smCls, "preupdate", "()V") == 1);
        // 手術後：preupdate 頭部全序 aload_0→tick（helper 呼叫全方法恰一次），真指令數恰 +2
        MethodNode pPreupdate = method(distJava, smCls, "preupdate", "()V");
        MethodNode vPreupdate = methodFromJar(jar, smCls, "preupdate", "()V");
        failed += check("W15 手術後：preupdate 頭部 headCall 全序、真指令數恰 +2（原體未動）",
                headCallOk(pPreupdate, wdCls, "tick", wdTickDesc)
                && realInsnCount(pPreupdate) == realInsnCount(vPreupdate) + 2);
        // helper 契約：tick 熱路徑恰 1 次 nanoTime、零快照呼叫；快照走單執行緒 getStackTrace
        // （恰 1 處、且全 class 零 getAllStackTraces——全執行緒快照貴一個量級，釘死不許誤用）。
        MethodNode wdTick = method(distJava, wdCls, "tick", wdTickDesc);
        failed += check("W15 helper 契約：tick 恰 1 次 nanoTime、快照只用單執行緒 getStackTrace",
                countExactCalls(wdTick, Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J") == 1
                && countExactCalls(wdTick, Opcodes.INVOKEVIRTUAL, "java/lang/Thread",
                        "getStackTrace", "()[Ljava/lang/StackTraceElement;") == 0
                && classWideCalls(classNode(distJava, wdCls), Opcodes.INVOKEVIRTUAL, "java/lang/Thread",
                        "getStackTrace", "()[Ljava/lang/StackTraceElement;") == 1
                && classWideCalls(classNode(distJava, wdCls), Opcodes.INVOKESTATIC, "java/lang/Thread",
                        "getAllStackTraces", "()Ljava/util/Map;") == 0);
        // 版本橫幅唯一入口（2026-09-02 退役 W4-1 時橫幅隨 ChunkRequestPacker 一起消失的回歸鎖）：
        // tick 內 announceOnce 恰 1，且位於 MODE 檢查之前（首條真指令），kill switch 不影響橫幅。
        AbstractInsnNode[] tickHead = firstReal(wdTick, 1);
        failed += check("W15 版本橫幅：tick 首條真指令＝PatchInfo.announceOnce（恰 1，先於 kill switch）",
                countExactCalls(wdTick, Opcodes.INVOKESTATIC, "zombie/mdc/PatchInfo", "announceOnce", "()V") == 1
                && tickHead[0] instanceof MethodInsnNode th && th.name.equals("announceOnce"));

        // 退役（2026-09-02）：W16 動物卸載接手守衛 observe 的全部 census、掛點與 helper
        // 契約斷言。8 天正式服全零遺失 ⇒ vanilla 卸載接手鏈無辜、觀測結論已達；
        // heartbeat 每 256 unload 一行佔正式服 log 7.3%，刀與斷言一併移除。
        // 詳見 docs/patches.md 2ad；復活方式：從退役前最後一版 13650e1 取回（`git checkout 13650e1 -- <檔案>`＋回填 PatchConfig／SmokeCheck／build.ps1 對應段）。

        // ---- W17 hutch 載入回傳檢查：2026-11-10 42.22.2 退役（docs/patches.md 2ae）----
        // 退役依據（紅＝TIS 改回「失敗就丟」，從 3f79700 取回 W17）：load 對每隻動物先 addAnimalInside(animal,false)，回 false
        // 時改走 addAnimalInsideFirstFreePosition(animal)（順序掃空位直接放入），兩者都 false 才 warn；load 不再丟掉回傳值。
        String isoAnimalCls = "zombie/characters/animals/IsoAnimal";
        String hutchCls = "zombie/iso/objects/IsoHutch";
        String addInsideDesc = "(L" + isoAnimalCls + ";Z)Z";
        MethodNode vHutchLoad = methodFromJar(jar, hutchCls, "load", "(Ljava/nio/ByteBuffer;IZ)V");
        AbstractInsnNode w17Add = null;
        for (AbstractInsnNode in : vHutchLoad.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, hutchCls, "addAnimalInside", addInsideDesc)) w17Add = in;
        }
        AbstractInsnNode w17Jump = w17Add == null ? null : nextReal(w17Add);
        AbstractInsnNode w17Fallback = w17Jump == null ? null : nextReal(nextReal(nextReal(w17Jump)));
        failed += check("W17 退役前提：IsoHutch.load 恰 1 個 addAnimalInside(animal,false)，回 false（IFNE）時接 "
                        + "addAnimalInsideFirstFreePosition(animal)，回傳值不再被 POP 丟掉",
                countExactCalls(vHutchLoad, Opcodes.INVOKEVIRTUAL, hutchCls, "addAnimalInside", addInsideDesc) == 1
                && w17Jump != null && w17Jump.getOpcode() == Opcodes.IFNE
                && isCall(w17Fallback, Opcodes.INVOKEVIRTUAL, hutchCls, "addAnimalInsideFirstFreePosition",
                        "(L" + isoAnimalCls + ";)Z")
                && !Files.exists(distJava.resolve("zombie/mdc/HutchLoadGuard.class")));

        // ---- W26 雞舍自發同步收件人過濾（IsoHutch.update 的兩個 sync）----
        String hsgCls = "zombie/mdc/HutchSyncGate";
        // 收件判定與 teleport 豁免簿記自 W36 起移到共用的 RecipientWindow。
        String rwCls = "zombie/mdc/RecipientWindow";
        String tpCls = "zombie/network/packets/TeleportPacket";
        String w26Iso = "zombie/iso/IsoObject";
        String w26Udp = "zombie/core/raknet/UdpConnection";
        String w26Pkt = "zombie/network/PacketTypes$PacketType";
        // 42.22 起 TeleportPacket 的身分欄位是 OnlinePlayer（42.21 是 PlayerID）；getPlayer／player 欄位在基底 Player。
        String w26Pid = "zombie/network/fields/character/OnlinePlayer";
        String w26PlayerBase = "zombie/network/fields/character/Player";
        String w26BbwDesc = "(Lzombie/core/network/ByteBufferWriter;)V";
        String w26UpdDesc = "(L" + hutchCls + ";)V";
        String w26TpHelperDesc = "(L" + w26Pid + ";Lzombie/core/network/ByteBufferWriter;)V";
        String w26StartDesc = "()Lzombie/core/network/ByteBufferWriter;";
        String w26SendDesc = "(Lzombie/network/IConnection;)V";
        String w26SyncIsoDesc = "(ZBL" + w26Udp + ";Lzombie/core/network/ByteBufferReader;)V";
        String w26UpdInsideDesc = "(L" + isoAnimalCls + ";Z)V";
        String w26ReleaseDesc = "(Lzombie/iso/IsoGridSquare;L" + isoAnimalCls + ";)V";
        String w26NestBoxDesc = "(L" + isoAnimalCls + ";)Z";
        MethodNode vHutchUpd = methodFromJar(jar, hutchCls, "update", "()V");
        MethodNode pHutchUpd = method(distJava, hutchCls, "update", "()V");
        ClassNode vHutchNode = classNodeFromJar(jar, hutchCls);
        ClassNode pHutchNode = classNode(distJava, hutchCls);
        // vanilla 前提①：本刀只認 update 內那兩個「server 自發」sync——一個在 hutchDirt
        // 累加之後（髒污即刻廣播），一個在 sendUpdate 分支內且先於 animalInsideSize 回寫
        // （週期／隻數變動廣播）。語境是「哪些 sync 可以過濾收件人」的唯一依據。
        failed += check("W26 vanilla：update 內 sync 恰 2，語境為 hutchDirt putfield 後／sendUpdate 分支內且 size 回寫前",
                hutchSyncSites(vHutchUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V", hutchCls));
        // 其餘 5 個 sync 包含操作、下蛋與動物狀態更新，一律不過濾。
        // 總數＋逐方法分佈雙鎖，堵「舊點消失＋新點出現」互抵。
        failed += check("W26 vanilla census：IsoHutch 全 class sync 恰 7（update 2／updateAnimalInside 2／releaseAnimal 1／addAnimalInNestBox 1／addAnimalInside 1）",
                classWideCalls(vHutchNode, Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 7
                && countExactCalls(methodFromJar(jar, hutchCls, "updateAnimalInside", w26UpdInsideDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 2
                && countExactCalls(methodFromJar(jar, hutchCls, "releaseAnimal", w26ReleaseDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 1
                && countExactCalls(methodFromJar(jar, hutchCls, "addAnimalInNestBox", w26NestBoxDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 1
                && countExactCalls(methodFromJar(jar, hutchCls, "addAnimalInside", addInsideDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 1);
        // vanilla 前提③：helper 重寫的是 sync()→sync(0)→syncIsoObject 的 server 廣播分支。
        // client 分支在 server 分支之前（故 helper 必須先讓 GameClient.client 直通）、
        // square/getObjectIndex 早退在兩者之前、每個分支恰一組 startPacket→doPacket→
        // syncIsoObjectSend→send（共 3 組）、flagForHotSave 恰 1 且在所有 send 之後。
        // 下方另鎖 server 非 remote 分支的完整指令形狀；上游變更時必須重驗。
        MethodNode vIsoSync = methodFromJar(jar, w26Iso, "sync", "()V");
        MethodNode vIsoSyncI = methodFromJar(jar, w26Iso, "sync", "(I)V");
        MethodNode vSyncIso = methodFromJar(jar, w26Iso, "syncIsoObject", w26SyncIsoDesc);
        failed += check("W26 vanilla 前提：sync()→sync(0)→syncIsoObject；廣播三組四步、hot-save 恰 1 且在最後、client 分支先於 server",
                countExactCalls(vIsoSync, Opcodes.INVOKEVIRTUAL, w26Iso, "sync", "(I)V") == 1
                && countExactCalls(vIsoSyncI, Opcodes.INVOKEVIRTUAL, w26Iso, "syncIsoObject", w26SyncIsoDesc) == 1
                && countExactCalls(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Udp, "startPacket", w26StartDesc) == 3
                && countExactCalls(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Pkt, "doPacket", w26BbwDesc) == 3
                && countExactCalls(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Iso, "syncIsoObjectSend", w26BbwDesc) == 3
                && countExactCalls(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc) == 3
                && countExactCalls(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Iso, "flagForHotSave", "()V") == 1
                && countExactCalls(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Iso, "getObjectIndex", "()I") == 1
                && lastCallIndex(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc)
                        < firstCallIndex(vSyncIso, Opcodes.INVOKEVIRTUAL, w26Iso, "flagForHotSave", "()V")
                && firstFieldIndex(vSyncIso, Opcodes.GETSTATIC, "zombie/network/GameClient", "client", "Z")
                        < firstFieldIndex(vSyncIso, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z")
                && hutchServerBroadcast(vSyncIso));

        // 手術後：兩處在同一語境 1:1 改道、原 sync 歸零、真指令數不變。
        failed += check("W26 patched：update 兩處同語境改道 x2、原 sync 歸零、真指令數不變",
                hutchSyncSites(pHutchUpd, Opcodes.INVOKESTATIC, hsgCls, "syncUpdate", w26UpdDesc, hutchCls)
                && countExactCalls(pHutchUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 0
                && realInsnCount(pHutchUpd) == realInsnCount(vHutchUpd));
        // 負對照：全 class sync 恰少 2、改道恰 2 且全在 update；操作觸發的 4 個 caller 逐一
        // 保留原呼叫；全 class 真指令總數與 vanilla 相同，
        // 且 load／save／syncIsoObjectSend／syncIsoObjectReceive 零 HutchSyncGate 呼叫
        // ——初次載入、存檔與 wire 序列化都不在本刀範圍。
        failed += check("W26 負對照：全 class sync 恰少 2、改道恰 2 全在 update、其餘 4 caller 原樣、真指令總數不變、load/save/sync 收發零 helper",
                classWideCalls(pHutchNode, Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V")
                        == classWideCalls(vHutchNode, Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") - 2
                && classWideCalls(pHutchNode, Opcodes.INVOKESTATIC, hsgCls, "syncUpdate", w26UpdDesc) == 2
                && countExactCalls(pHutchUpd, Opcodes.INVOKESTATIC, hsgCls, "syncUpdate", w26UpdDesc) == 2
                && countExactCalls(method(distJava, hutchCls, "updateAnimalInside", w26UpdInsideDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 2
                && countExactCalls(method(distJava, hutchCls, "releaseAnimal", w26ReleaseDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 1
                && countExactCalls(method(distJava, hutchCls, "addAnimalInNestBox", w26NestBoxDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 1
                && countExactCalls(method(distJava, hutchCls, "addAnimalInside", addInsideDesc),
                        Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 1
                && classRealInsnCount(pHutchNode) == classRealInsnCount(vHutchNode)
                && countCallsToOwner(method(distJava, hutchCls, "load", "(Ljava/nio/ByteBuffer;IZ)V"), hsgCls) == 0
                && countCallsToOwner(method(distJava, hutchCls, "save", "(Ljava/nio/ByteBuffer;Z)V"), hsgCls) == 0
                && countCallsToOwner(method(distJava, hutchCls, "syncIsoObjectSend", w26BbwDesc), hsgCls) == 0
                // 42.22 起 syncIsoObjectReceive 多帶 UdpConnection
                && countCallsToOwner(method(distJava, hutchCls, "syncIsoObjectReceive",
                        "(Lzombie/core/network/ByteBufferReader;L" + w26Udp + ";)V"), hsgCls) == 0);
        // 本刀不得在 IsoObject 留下任何呼叫，四步廣播與 hot-save 的形狀也必須與 vanilla 逐項相同——
        // 否則「只改誰收、不改怎麼送」的承諾就破了，其他上萬個 IsoObject 的 wire 一起被牽動。
        // 42.21 抑噪 #9 退役後 IsoObject 不再出貨（＝逐位元 vanilla）；日後若有刀重新改 IsoObject，改驗 dist 版。
        boolean w26IsoShipped = Files.exists(distJava.resolve(w26Iso + ".class"));
        MethodNode pSyncIso = w26IsoShipped ? method(distJava, w26Iso, "syncIsoObject", w26SyncIsoDesc) : vSyncIso;
        ClassNode pIsoObjNode = w26IsoShipped ? classNode(distJava, w26Iso) : classNodeFromJar(jar, w26Iso);
        failed += check("W26 負對照：IsoObject 全 class 零 HutchSyncGate／RecipientWindow 改道、syncIsoObject 四步／hot-save 與 vanilla 同、sync 鏈真指令數不變",
                classWideCalls(pIsoObjNode, Opcodes.INVOKESTATIC, hsgCls, "syncUpdate", w26UpdDesc) == 0
                && classWideCalls(pIsoObjNode, Opcodes.INVOKESTATIC, rwCls,
                        "writeTeleportPlayer", w26TpHelperDesc) == 0
                && countExactCalls(pSyncIso, Opcodes.INVOKEVIRTUAL, w26Udp, "startPacket", w26StartDesc) == 3
                && countExactCalls(pSyncIso, Opcodes.INVOKEVIRTUAL, w26Pkt, "doPacket", w26BbwDesc) == 3
                && countExactCalls(pSyncIso, Opcodes.INVOKEVIRTUAL, w26Iso, "syncIsoObjectSend", w26BbwDesc) == 3
                && countExactCalls(pSyncIso, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc) == 3
                && countExactCalls(pSyncIso, Opcodes.INVOKEVIRTUAL, w26Iso, "flagForHotSave", "()V") == 1
                && realInsnCount(pSyncIso) == realInsnCount(vSyncIso)
                && realInsnCount(w26IsoShipped ? method(distJava, w26Iso, "sync", "()V") : vIsoSync)
                        == realInsnCount(vIsoSync)
                && realInsnCount(w26IsoShipped ? method(distJava, w26Iso, "sync", "(I)V") : vIsoSyncI)
                        == realInsnCount(vIsoSyncI));

        // helper 契約①：被選中的連線仍走原版四步（startPacket→doPacket→syncIsoObjectSend→send）
        // 各恰 1；直通委派涵蓋 off/非 server/client/子類、簿記故障、無效物件。
        // hot-save 必須在 send 之後（收件人全被過濾也不能漏存），且不得再觸發通用廣播。
        MethodNode gSyncUpd = method(distJava, hsgCls, "syncUpdate", w26UpdDesc);
        failed += check("W26 helper：原版四步各 1、vanilla 委派 3（off/子類・簿記故障・無效物件）、flagForHotSave 1 且在 send 後、零 IsoObject 廣播",
                countExactCalls(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Udp, "startPacket", w26StartDesc) == 1
                && countExactCalls(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "doPacket", w26BbwDesc) == 1
                && countExactCalls(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "syncIsoObjectSend", w26BbwDesc) == 1
                && countExactCalls(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc) == 1
                && countExactCalls(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "sync", "()V") == 3
                && countExactCalls(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "flagForHotSave", "()V") == 1
                && firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Udp, "startPacket", w26StartDesc)
                        < firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "doPacket", w26BbwDesc)
                && firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "doPacket", w26BbwDesc)
                        < firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "syncIsoObjectSend", w26BbwDesc)
                && firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "syncIsoObjectSend", w26BbwDesc)
                        < firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc)
                && lastCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc)
                        < firstCallIndex(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls, "flagForHotSave", "()V")
                && countCallsToOwner(gSyncUpd, w26Iso) == 0);
        // 只有新增的範圍判定可 fail-open；送包例外仍由原 caller 處理。
        // 實際失敗行為另由 HutchSyncGateTest 的序列化／送出失敗案例驗證。
        failed += check("W26 helper：shouldSend 在 try 內恰 1、四步送包零 try 保護、catch 型別全為 RuntimeException",
                callsInsideTryRange(gSyncUpd, Opcodes.INVOKESTATIC, hsgCls, "shouldSend",
                        "(L" + w26Udp + ";FF)Z") == 1
                && callsInsideTryRange(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Udp, "startPacket", w26StartDesc) == 0
                && callsInsideTryRange(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "doPacket", w26BbwDesc) == 0
                && callsInsideTryRange(gSyncUpd, Opcodes.INVOKEVIRTUAL, hutchCls,
                        "syncIsoObjectSend", w26BbwDesc) == 0
                && callsInsideTryRange(gSyncUpd, Opcodes.INVOKEVIRTUAL, w26Pkt, "send", w26SendDesc) == 0
                && gSyncUpd.tryCatchBlocks != null && !gSyncUpd.tryCatchBlocks.isEmpty()
                && gSyncUpd.tryCatchBlocks.stream()
                        .allMatch(t -> "java/lang/RuntimeException".equals(t.type)));
        // 幾何、載具／noclip／teleport 與全域降級由行為測試驗證，不釘 helper 私有欄位讀取次數。
        String mapPutDesc = "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
        // 共用 helper 契約④：豁免名單必須是 weak-key（強引用會把退役角色永久釘在堆上、豁免永不
        // 到期）且自帶同步（writeTeleportPlayer 的公開入口可能不在世界更新緒）；
        // 全 class 只有一個寫入點＝送出 teleport，判定端恰 1 次 containsKey。
        MethodNode gRwClinit = method(distJava, rwCls, "<clinit>", "()V");
        failed += check("W26 共用 helper：EXEMPT＝WeakHashMap＋synchronizedMap 各 1、全 class put 恰 1（唯一寫入＝送出 teleport）、containsKey 恰 1；HutchSyncGate 不再自帶名單（唯一 put 在 payload 變化量測）",
                countNew(gRwClinit, "java/util/WeakHashMap") == 1
                && countExactCalls(gRwClinit, Opcodes.INVOKESTATIC, "java/util/Collections",
                        "synchronizedMap", "(Ljava/util/Map;)Ljava/util/Map;") == 1
                && classWideCalls(classNode(distJava, rwCls), Opcodes.INVOKEINTERFACE,
                        "java/util/Map", "put", mapPutDesc) == 1
                && classWideCalls(classNode(distJava, rwCls), Opcodes.INVOKEINTERFACE,
                        "java/util/Map", "containsKey", "(Ljava/lang/Object;)Z") == 1
                && classWideCalls(classNode(distJava, hsgCls), Opcodes.INVOKEINTERFACE,
                        "java/util/Map", "put", mapPutDesc) == 1
                && countExactCalls(method(distJava, hsgCls, "samePayload",
                        "(Lzombie/iso/objects/IsoHutch;Lzombie/core/network/ByteBufferWriter;I)Z"),
                        Opcodes.INVOKEINTERFACE, "java/util/Map", "put", mapPutDesc) == 1);

        // ---- W26-2 teleport 豁免掛點（TeleportPacket.write 的唯一 OnlinePlayer.write；42.21 是 PlayerID.write）----
        // vanilla 前提：write 只有一個 OnlinePlayer.write，且在 3 個 putFloat 之前（wire 順序）。
        MethodNode vTpWrite = methodFromJar(jar, tpCls, "write", w26BbwDesc);
        MethodNode pTpWrite = method(distJava, tpCls, "write", w26BbwDesc);
        String putFloatDesc = "(F)V";
        String w26Bbw = "zombie/core/network/ByteBufferWriter";
        failed += check("W26-2 vanilla：TeleportPacket.write OnlinePlayer.write 恰 1 且先於 3 個 putFloat",
                countExactCalls(vTpWrite, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc) == 1
                && countExactCalls(vTpWrite, Opcodes.INVOKEVIRTUAL, w26Bbw, "putFloat", putFloatDesc) == 3
                && lastCallIndex(vTpWrite, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc)
                        < firstCallIndex(vTpWrite, Opcodes.INVOKEVIRTUAL, w26Bbw, "putFloat", putFloatDesc));
        // 手術後：改道 1、原呼叫歸零、真指令數不變、XYZ 三個 putFloat 仍在改道之後（wire 不變）。
        failed += check("W26-2 patched：write 改道 x1、原 OnlinePlayer.write 歸零、真指令不變、XYZ putFloat 仍在其後",
                countExactCalls(pTpWrite, Opcodes.INVOKESTATIC, rwCls, "writeTeleportPlayer", w26TpHelperDesc) == 1
                && countExactCalls(pTpWrite, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc) == 0
                && realInsnCount(pTpWrite) == realInsnCount(vTpWrite)
                && countExactCalls(pTpWrite, Opcodes.INVOKEVIRTUAL, w26Bbw, "putFloat", putFloatDesc) == 3
                && lastCallIndex(pTpWrite, Opcodes.INVOKESTATIC, rwCls, "writeTeleportPlayer", w26TpHelperDesc)
                        < firstCallIndex(pTpWrite, Opcodes.INVOKEVIRTUAL, w26Bbw, "putFloat", putFloatDesc));
        // 負對照：全 class OnlinePlayer.write 恰少 1、改道恰 1（只此一處）、真指令總數不變；
        // parse（wire 的對稱另一半）逐項未動——豁免簿記不得改變任何線路位元。
        ClassNode vTpNode = classNodeFromJar(jar, tpCls);
        ClassNode pTpNode = classNode(distJava, tpCls);
        String tpParseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        failed += check("W26-2 負對照：全 class OnlinePlayer.write 恰少 1、改道恰 1、真指令總數不變、parse 未被改動",
                classWideCalls(pTpNode, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc)
                        == classWideCalls(vTpNode, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc) - 1
                && classWideCalls(pTpNode, Opcodes.INVOKESTATIC, rwCls, "writeTeleportPlayer", w26TpHelperDesc) == 1
                && classRealInsnCount(pTpNode) == classRealInsnCount(vTpNode)
                && realInsnCount(method(distJava, tpCls, "parse", tpParseDesc))
                        == realInsnCount(methodFromJar(jar, tpCls, "parse", tpParseDesc))
                && countExactCalls(method(distJava, tpCls, "parse", tpParseDesc),
                        Opcodes.INVOKEVIRTUAL, w26Pid, "parse", tpParseDesc) == 1);
        // 豁免簿記與原 ID 寫入的例外邊界不能混合；全域降級由故障後的收件行為驗證。
        MethodNode gWriteTp = method(distJava, rwCls, "writeTeleportPlayer", w26TpHelperDesc);
        failed += check("W26-2 helper：OnlinePlayer.write 委派 1 且在 try 外、RETURN 恰 1、catch 僅 RuntimeException、put 1",
                countExactCalls(gWriteTp, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc) == 1
                && callsInsideTryRange(gWriteTp, Opcodes.INVOKEVIRTUAL, w26Pid, "write", w26BbwDesc) == 0
                && countOpcode(gWriteTp, Opcodes.RETURN) == 1
                && gWriteTp.tryCatchBlocks != null && !gWriteTp.tryCatchBlocks.isEmpty()
                && gWriteTp.tryCatchBlocks.stream()
                        .allMatch(t -> "java/lang/RuntimeException".equals(t.type))
                && countExactCalls(gWriteTp, Opcodes.INVOKEINTERFACE,
                        "java/util/Map", "put", mapPutDesc) == 1);

        // 身分前提：豁免記的是 set 進來的 IsoPlayer 實例本身——OnlinePlayer.set 以原參數呼叫 setPlayer、基底 Player.setPlayer
        // 直接寫欄位、getPlayer 直接回傳（OnlinePlayer 不覆寫），不依 ID 反查。
        String w26PlayerDesc = "Lzombie/characters/IsoPlayer;";
        MethodNode vPidSet = methodFromJar(jar, w26Pid, "set", "(" + w26PlayerDesc + ")V");
        MethodInsnNode vPidSetPlayer = findExactCall(vPidSet, Opcodes.INVOKEVIRTUAL, w26Pid, "setPlayer", "(" + w26PlayerDesc + ")V");
        MethodNode vBaseSetPlayer = methodFromJar(jar, w26PlayerBase, "setPlayer", "(" + w26PlayerDesc + ")V");
        MethodNode vPidGet = methodFromJar(jar, w26PlayerBase, "getPlayer", "()" + w26PlayerDesc);
        AbstractInsnNode[] vPidGetBody = firstReal(vPidGet, 3);
        failed += check("W26-2 身分前提：OnlinePlayer.set 以原參數 setPlayer、Player.setPlayer 直接寫欄位、getPlayer 直接回傳（OnlinePlayer 不覆寫）而非依 ID 反查",
                countExactCalls(vPidSet, Opcodes.INVOKEVIRTUAL, w26Pid, "setPlayer", "(" + w26PlayerDesc + ")V") == 1
                && vPidSetPlayer != null && isVar(prevReal(vPidSetPlayer), Opcodes.ALOAD, 1)
                && countExactFields(vBaseSetPlayer, Opcodes.PUTFIELD, w26PlayerBase, "player", w26PlayerDesc) == 1
                && classNodeFromJar(jar, w26Pid).methods.stream().noneMatch(m -> m.name.equals("getPlayer"))
                && realInsnCount(vPidGet) == 3
                && isVar(vPidGetBody[0], Opcodes.ALOAD, 0)
                && isField(vPidGetBody[1], Opcodes.GETFIELD, w26PlayerBase, "player", w26PlayerDesc)
                && vPidGetBody[2].getOpcode() == Opcodes.ARETURN);

        // ---- W18 動物 LOS 節流閘 ----
        String algCls = "zombie/mdc/AnimalLosGate";
        // vanilla 前提：updateInternal 內 updateLOS 呼叫恰 1（掛點）；updateLOS 本體
        // getObjectList():Set 恰 1（資料來源，TIS 改型別/來源時此條紅=撤刀重估）＋
        // 零 lastSpotted 引用（動物版無玩家尾段——TIS 若下放玩家消費邏輯到動物版，
        // skip 的 spottedList 陳舊語意不再零差，此條紅=撤刀重估）。
        MethodNode vAniUpdInt = methodFromJar(jar, isoAnimalCls, "updateInternal", "()V");
        MethodNode vAniLos = methodFromJar(jar, isoAnimalCls, "updateLOS", "()V");
        failed += check("W18 vanilla：updateInternal 掛點1、updateLOS getObjectList(Set)1、零 lastSpotted",
                countExactCalls(vAniUpdInt, Opcodes.INVOKEVIRTUAL,
                        isoAnimalCls, "updateLOS", "()V") == 1
                && countExactCalls(vAniLos, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell",
                        "getObjectList", "()Ljava/util/Set;") == 1
                && countFieldTouches(vAniLos, isoAnimalCls, "lastSpotted") == 0
                && countFieldTouches(vAniLos, "zombie/characters/IsoPlayer", "lastSpotted") == 0);

        // patched：updateInternal 原呼叫歸零、改道 1、真指令數不變、class 差恰 1
        // （updateLOS 本體的 a4 spotted 改道與本刀不同方法，互不影響差額）。
        MethodNode pAniUpdInt = method(distJava, isoAnimalCls, "updateInternal", "()V");
        failed += check("W18 patched：改道1、原call歸零、真指令不變、class差1",
                countExactCalls(pAniUpdInt, Opcodes.INVOKESTATIC, algCls, "updateLOS",
                        "(L" + isoAnimalCls + ";)V") == 1
                && countExactCalls(pAniUpdInt, Opcodes.INVOKEVIRTUAL,
                        isoAnimalCls, "updateLOS", "()V") == 0
                && realInsnCount(pAniUpdInt) == realInsnCount(vAniUpdInt)
                && classWideCalls(classNode(distJava, isoAnimalCls), Opcodes.INVOKEVIRTUAL,
                        isoAnimalCls, "updateLOS", "()V")
                        == classWideCalls(classNodeFromJar(jar, isoAnimalCls), Opcodes.INVOKEVIRTUAL,
                                isoAnimalCls, "updateLOS", "()V") - 1);

        // helper 契約（W18-2 疊加後）：Gate off 仍直通 vanilla 一次；forward 路徑改為
        // AnimalLosScan 靜態委派恰 1。幀源/LOD fail-open/零配置/例外型別紀律原樣。
        MethodNode gAlgUpd = method(distJava, algCls, "updateLOS", "(L" + isoAnimalCls + ";)V");
        String scanCls = "zombie/mdc/AnimalLosScan";
        String aniRecvDesc = "(L" + isoAnimalCls + ";)V";
        failed += check("W18 helper：vanilla直通1＋Scan委派1、幀源1、LOD fail-open、零NEW零Rand",
                countExactCalls(gAlgUpd, Opcodes.INVOKEVIRTUAL,
                        isoAnimalCls, "updateLOS", "()V") == 1
                && countExactCalls(gAlgUpd, Opcodes.INVOKESTATIC,
                        scanCls, "updateLOS", aniRecvDesc) == 1
                && countExactCalls(gAlgUpd, Opcodes.INVOKEVIRTUAL,
                        "zombie/MovingObjectUpdateScheduler", "getFrameCounter", "()J") == 1
                && classNode(distJava, algCls).methods.stream()
                        .mapToInt(m -> countExactCalls(m, Opcodes.INVOKEVIRTUAL,
                                isoAnimalCls, "getCurrentSimulationLevel",
                                "()Lzombie/UpdateSchedulerSimulationLevel;")).sum() == 1
                && classNode(distJava, algCls).methods.stream()
                        .mapToInt(m -> countExactCalls(m, Opcodes.INVOKEVIRTUAL,
                                "zombie/UpdateSchedulerSimulationLevel", "getFrameMod", "()I")).sum() == 1
                && countOpcode(gAlgUpd, Opcodes.NEW) == 0
                && classNode(distJava, algCls).methods.stream()
                        .mapToInt(m -> countCallsToOwner(m, "zombie/core/random/Rand")).sum() == 0
                && gAlgUpd.tryCatchBlocks != null
                && gAlgUpd.tryCatchBlocks.stream().allMatch(
                        tcb -> tcb.type == null || "java/lang/RuntimeException".equals(tcb.type)));

        // W18-2 Scan：vanilla 迴圈殼語境指紋＋jar-wide caller census＋helper delegate 契約。
        // 任一紅＝TIS 改了 updateLOS，fast-path 等價性必須重證，不能只改命中數放行。
        // 42.23：updateLOS 移除未使用的 Type.tryCastTo(chr, IsoPlayer.class)（tryCastTo 3→2）
        failed += check("W18-2 vanilla指紋：objectList1/DistanceTo1/tryCastTo2/prefilter2/caller1",
                countExactCalls(vAniLos, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell",
                        "getObjectList", "()Ljava/util/Set;") == 1
                && countCallsToOwner(vAniLos, "zombie/iso/IsoUtils") == 1
                && countCallsToOwner(vAniLos, "zombie/util/Type") == 2
                && countExactCalls(method(distJava, isoAnimalCls, "updateLOS", "()V"),
                        Opcodes.INVOKESTATIC,
                        "zombie/characters/animals/behavior/AnimalSpottedPrefilter",
                        "spotted",
                        "(Lzombie/characters/animals/behavior/BaseAnimalBehavior;"
                                + "Lzombie/iso/IsoMovingObject;ZF)V") == 2
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL,
                        isoAnimalCls, "updateLOS", "()V") == 1);
        MethodNode scanUpd = method(distJava, scanCls, "updateLOS", aniRecvDesc);
        failed += check("W18-2 Scan helper：fallback3/prefilter2/live-threshold/DistanceTo/前綴/零Rand/catch型別",
                countExactCalls(scanUpd, Opcodes.INVOKEVIRTUAL,
                        isoAnimalCls, "updateLOS", "()V") == 3
                && countExactCalls(scanUpd, Opcodes.INVOKESTATIC,
                        "zombie/characters/animals/behavior/AnimalSpottedPrefilter",
                        "spotted",
                        "(Lzombie/characters/animals/behavior/BaseAnimalBehavior;"
                                + "Lzombie/iso/IsoMovingObject;ZF)V") == 2
                && countExactCalls(scanUpd, Opcodes.INVOKESTATIC,
                        "zombie/characters/animals/behavior/AnimalSpottedPrefilter",
                        "thresholdOf", "(I)F") == 1
                && countExactCalls(scanUpd, Opcodes.INVOKESTATIC,
                        "zombie/iso/IsoUtils", "DistanceTo", "(FFFF)F") == 1
                && countExactCalls(scanUpd, Opcodes.INVOKESTATIC,
                        "zombie/GameTime", "getInstance", "()Lzombie/GameTime;") == 1
                && countExactCalls(scanUpd, Opcodes.INVOKEVIRTUAL,
                        "zombie/GameTime", "getMultiplier", "()F") == 1
                && countFieldTouches(scanUpd,
                        "zombie/characters/animals/behavior/BaseAnimalBehavior", "lastAlerted") >= 4
                && countFieldTouches(scanUpd, isoAnimalCls, "spottedChr") >= 1
                && classNode(distJava, scanCls).methods.stream()
                        .mapToInt(m -> countCallsToOwner(m, "zombie/core/random/Rand")).sum() == 0
                && scanUpd.tryCatchBlocks.stream()
                        .allMatch(tcb -> "java/lang/RuntimeException".equals(tcb.type)));

        // W47 動物視線空間預篩（docs/patches.md 2bj）。原版前提（任一紅＝等價論證要重做）：
        // ① spotted() 開頭先清 spottedChr（候選前的遠距前綴可省略的依據）；② BaseAnimalBehavior
        // 全類不讀寫 spottedList（只放自己）；③ addMovingObject 在更新期間延後加入（快照順序＝當下迭代順序）。
        String babCls = "zombie/characters/animals/behavior/BaseAnimalBehavior";
        String spottedPrefilterCls = "zombie/characters/animals/behavior/AnimalSpottedPrefilter";
        AbstractInsnNode[] spHead = firstReal(methodFromJar(jar, babCls, "spotted", "(Lzombie/iso/IsoMovingObject;ZF)V"), 4);
        boolean noSpottedList = classNodeFromJar(jar, babCls).methods.stream().allMatch(m -> {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof FieldInsnNode fi && fi.name.equals("spottedList")
                        || in instanceof MethodInsnNode mi && mi.name.equals("getSpottedList")) {
                    return false;
                }
            }
            return true;
        });
        MethodNode vAddMoving = methodFromJar(jar, "zombie/iso/IsoCell", "addMovingObject", "(Lzombie/iso/IsoMovingObject;)V");
        failed += check("W47 原版前提：spotted() 先清 spottedChr、BaseAnimalBehavior 不碰 spottedList、addMovingObject 更新期間延後加入",
                spHead[0] instanceof VarInsnNode v0 && v0.getOpcode() == Opcodes.ALOAD && v0.var == 0
                && spHead[1] instanceof FieldInsnNode f1 && f1.getOpcode() == Opcodes.GETFIELD && f1.name.equals("parent")
                && spHead[2].getOpcode() == Opcodes.ACONST_NULL
                && spHead[3] instanceof FieldInsnNode f3 && f3.getOpcode() == Opcodes.PUTFIELD
                        && f3.owner.equals(isoAnimalCls) && f3.name.equals("spottedChr")
                && noSpottedList
                && countExactCalls(vAddMoving, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "isSafeToAdd", "()Z") == 1
                && countFieldTouches(vAddMoving, "zombie/iso/IsoCell", "addList") == 1);
        String losIdxCls = "zombie/mdc/AnimalLosIndex";
        String tryDesc = "(L" + isoAnimalCls + ";L" + babCls + ";Ljava/util/Set;Ljava/util/Stack;)Z";
        MethodNode idxTry = method(distJava, losIdxCls, "handle", tryDesc); // tryHandle 只做重入保護後轉呼叫 handle
        MethodNode idxStep = method(distJava, losIdxCls, "step", "(L" + isoAnimalCls + ";L" + babCls + ";Lzombie/iso/IsoMovingObject;ZFF)I");
        int idxClear = firstCallIndex(idxTry, Opcodes.INVOKEVIRTUAL, "java/util/Stack", "clear", "()V");
        failed += check("W47 helper：快照／候選／比對都在清 spottedList 之前；單一目標處理與 W18-2 同一組委派；零 Rand",
                idxClear != Integer.MAX_VALUE
                && firstCallIndex(idxTry, Opcodes.INVOKESTATIC, losIdxCls, "ensureSnapshot", "(Ljava/util/Set;)Z") < idxClear
                && firstCallIndex(idxTry, Opcodes.INVOKESTATIC, losIdxCls, "collect", "(FFF)I") < idxClear
                && firstCallIndex(idxTry, Opcodes.INVOKESTATIC, losIdxCls, "audit", "(L" + isoAnimalCls + ";FFF)V") < idxClear
                && countExactCalls(idxStep, Opcodes.INVOKESTATIC, spottedPrefilterCls, "spotted",
                        "(L" + babCls + ";Lzombie/iso/IsoMovingObject;ZF)V") == 2
                && countExactCalls(idxStep, Opcodes.INVOKESTATIC, spottedPrefilterCls, "thresholdOf", "(I)F") == 1
                && countExactCalls(idxStep, Opcodes.INVOKESTATIC, "zombie/iso/IsoUtils", "DistanceTo", "(FFFF)F") == 1
                && countExactCalls(idxStep, Opcodes.INVOKEVIRTUAL, "zombie/GameTime", "getMultiplier", "()F") == 1
                && classNode(distJava, losIdxCls).methods.stream()
                        .mapToInt(m -> countCallsToOwner(m, "zombie/core/random/Rand")).sum() == 0);
        failed += check("W47 掛點：AnimalLosScan 恰 1 次 tryHandle，且在完整掃描清 spottedList 之前",
                countExactCalls(scanUpd, Opcodes.INVOKESTATIC, losIdxCls, "tryHandle", tryDesc) == 1
                && firstCallIndex(scanUpd, Opcodes.INVOKESTATIC, losIdxCls, "tryHandle", tryDesc)
                        < firstCallIndex(scanUpd, Opcodes.INVOKEVIRTUAL, "java/util/Stack", "clear", "()V"));

        // 承重前提釘（review B1；grok 前輪 BLOCKING 的失效類）：enforce 的「Δframe 恆 1 ⇒
        // 無 gcd 剩餘類失明」不是數學免疫，而是「server ⇒ FULL ⇒ frameMod==1 ⇒ 每 tick 全跑」
        // 這條 42.20.3 前提鏈。五支結構釘＋helper 端 runtime fail-open 雙保險；任一紅＝
        // TIS 動了排程結構，重驗 gcd 面再出貨。
        // 註（review r2）：這些是「存在性＋計數＋位置」錨，不含分支語意——ifeq 反轉之類的
        // 語意改寫抓不到；該失效面由 fail-open（frameMod≠1 直接 forward）與 client 側的
        // desync 防線（釘⑦）分別兜底，釘的角色是「結構變了就逼人重看」而非證明語意。
        // ① server ⇒ FULL 短路存在性：getUpdateSchedulerSimulationLevelForObject 內
        //    GETSTATIC GameServer.server 恰 1、GETSTATIC FULL ≥ 2（短路回傳＋比較各一）。
        MethodNode vLevelFor = methodFromJar(jar, "zombie/MovingObjectUpdateScheduler",
                "getUpdateSchedulerSimulationLevelForObject",
                "(Lzombie/iso/IsoMovingObject;F)Lzombie/UpdateSchedulerSimulationLevel;");
        // ② 分級節拍：getFrameMod 仍為 1 << getUpdateOrderIndex（真指令恰 5：ICONST_1/ALOAD_0/呼叫/ISHL/IRETURN）。
        MethodNode vGetFrameMod = methodFromJar(jar, "zombie/UpdateSchedulerSimulationLevel",
                "getFrameMod", "()I");
        // ③ 幀計數增量：startFrame 的 frameCounter 更新仍為 lconst_1/ladd（增量改 2 ⇒ gcd(2,N)>1）。
        MethodNode vStartFrame = methodFromJar(jar, "zombie/MovingObjectUpdateScheduler",
                "startFrame", "()V");
        // ④ 子桶分派：bucket.add 仍以 getID() % frameMod 入桶（失明剩餘類的來源形狀）。
        MethodNode vBucketAdd = methodFromJar(jar, "zombie/MovingObjectUpdateSchedulerUpdateBucket",
                "add", "(Lzombie/iso/IsoMovingObject;)V");
        failed += check("W18 承重前提：server⇒FULL 短路、frameMod=1<<idx、startFrame +1、bucket getID%mod",
                countExactFields(vLevelFor, Opcodes.GETSTATIC,
                        "zombie/network/GameServer", "server", "Z") == 1
                && countExactFields(vLevelFor, Opcodes.GETSTATIC,
                        "zombie/UpdateSchedulerSimulationLevel", "FULL",
                        "Lzombie/UpdateSchedulerSimulationLevel;") >= 2
                && realInsnCount(vGetFrameMod) == 5
                && countOpcode(vGetFrameMod, Opcodes.ICONST_1) == 1
                && countOpcode(vGetFrameMod, Opcodes.ISHL) == 1
                && countOpcode(vStartFrame, Opcodes.LCONST_1) == 1
                && countOpcode(vStartFrame, Opcodes.LADD) == 1
                && countExactCalls(vBucketAdd, Opcodes.INVOKEVIRTUAL,
                        "zombie/iso/IsoMovingObject", "getID", "()I") == 1
                && countOpcode(vBucketAdd, Opcodes.IREM) == 1);

        // ⑤ 每幀全桶掃描（review r2 residual——雙保險的共同盲區）：MOUS.update() 每幀對
        //    simulationLevels 全長迴圈各呼叫一次 bucket.update((int)frameCounter)。TIS 若改成
        //    隔幀呼叫，Δframe 變 2 而 frameMod 仍 1 ⇒ fail-open 不觸發、gcd 失明重現——
        //    釘住「update() 內 bucket.update 恰 1（迴圈體）＋getfield simulationLevels 恰 1
        //    ＋getfield frameCounter 恰 1」的迴圈形狀。誠實標記（r3）：這是計數錨——以
        //    frameCounter 取模的隔幀改法會多讀 frameCounter（抓得到），但獨立 boolean toggle
        //    式隔幀（三計數全不變）抓不到，且該失效面 fail-open 依定義不觸發（frameMod 仍 1）
        //    ＝雙保險的殘餘共同盲區；接受理由：TIS 動排程節奏大概率碰 frameCounter/桶結構。
        MethodNode vMousUpdate = methodFromJar(jar, "zombie/MovingObjectUpdateScheduler",
                "update", "()V");
        failed += check("W18 承重前提⑤：MOUS.update 每幀全桶掃描形狀",
                countExactCalls(vMousUpdate, Opcodes.INVOKEVIRTUAL,
                        "zombie/MovingObjectUpdateSchedulerUpdateBucket", "update", "(I)V") == 1
                && countExactFields(vMousUpdate, Opcodes.GETFIELD,
                        "zombie/MovingObjectUpdateScheduler", "simulationLevels",
                        "[Lzombie/MovingObjectUpdateSchedulerUpdateBucket;") == 1
                && countExactFields(vMousUpdate, Opcodes.GETFIELD,
                        "zombie/MovingObjectUpdateScheduler", "frameCounter", "J") == 1);

        // client 支配釘（review I3；前案 §2 表 #1 的不變式落實）：updateInternal 的
        // GameClient.client 短路必須存在且位於 redirect callsite 之前——TIS 把 updateLOS
        // 移出守衛區時此條紅（server-only enforce 會產生 client desync，2n 受精蛋案教訓）。
        failed += check("W18 client 支配：GameClient.client 恰 1 且在 callsite 前",
                countExactFields(vAniUpdInt, Opcodes.GETSTATIC,
                        "zombie/network/GameClient", "client", "Z") == 1
                && firstFieldIndex(vAniUpdInt, Opcodes.GETSTATIC,
                        "zombie/network/GameClient", "client", "Z")
                        < firstCallIndex(vAniUpdInt, Opcodes.INVOKEVIRTUAL,
                                isoAnimalCls, "updateLOS", "()V"));

        // 完備性回歸釘（前案 docs/isoanimal-updatelos-design-v1.md §2 七呼叫點表 #2）：
        // IsoPlayer.updateInternal1 的 isAnimal 短路是「動物走不到玩家版 updateLOS」的結構
        // 前提——isAnimal 恰 1、IsoLivingCharacter.update 恰 2（動物分支＋非動物分支）、
        // IsoPlayer.updateLOS 恰 1（非動物側）。TIS 拆掉分流時此條紅＝W18 只剩半套，重估。
        MethodNode vUpdInt1 = methodFromJar(jar, "zombie/characters/IsoPlayer",
                "updateInternal1", "()V");
        failed += check("W18 完備性：IsoPlayer.updateInternal1 isAnimal 短路仍在",
                countExactCalls(vUpdInt1, Opcodes.INVOKEVIRTUAL,
                        "zombie/characters/IsoPlayer", "isAnimal", "()Z") == 1
                && countExactCalls(vUpdInt1, Opcodes.INVOKESPECIAL,
                        "zombie/characters/IsoLivingCharacter", "update", "()V") == 2
                && countExactCalls(vUpdInt1, Opcodes.INVOKEVIRTUAL,
                        "zombie/characters/IsoPlayer", "updateLOS", "()V") == 1);

        // ---- W19 車輛永久移除授權守衛（observe）----
        String vrgCls = "zombie/mdc/VehicleRemoveGuard";
        String bvCls = "zombie/vehicles/BaseVehicle";
        // vanilla census：全 jar permanentlyRemove 呼叫點恰 4 且逐類分佈釘死（總數＋分佈
        // 雙鎖堵「舊點消失＋新點出現」互抵）。TIS 新增 caller＝observe 分類器過時＝建置紅。
        failed += check("W19 census：全 jar permanentlyRemove 呼叫點恰 4（GlobalObject/RWB/VehicleManager/setSmashed 各 1）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, bvCls, "permanentlyRemove", "()V") == 4
                && classWideCalls(classNodeFromJar(jar, "zombie/Lua/LuaManager$GlobalObject"),
                        Opcodes.INVOKEVIRTUAL, bvCls, "permanentlyRemove", "()V") == 1
                && classWideCalls(classNodeFromJar(jar, "zombie/randomizedWorld/RandomizedWorldBase"),
                        Opcodes.INVOKEVIRTUAL, bvCls, "permanentlyRemove", "()V") == 1
                && classWideCalls(classNodeFromJar(jar, "zombie/vehicles/VehicleManager"),
                        Opcodes.INVOKEVIRTUAL, bvCls, "permanentlyRemove", "()V") == 1
                && classWideCalls(classNodeFromJar(jar, bvCls),
                        Opcodes.INVOKEVIRTUAL, bvCls, "permanentlyRemove", "()V") == 1);
        // vanilla 前提：GlobalObject.removeVehicle 的 server 死路徑守衛（!GameServer.server
        // 才直呼 permanentlyRemove）。TIS 拿掉守衛＝該路徑在 server 復活，caller 分類重驗。
        MethodNode vGoRemove = methodFromJar(jar, "zombie/Lua/LuaManager$GlobalObject",
                "removeVehicle", "(Lzombie/characters/IsoPlayer;Lzombie/vehicles/BaseVehicle;)V");
        failed += check("W19 vanilla 前提：GlobalObject.removeVehicle 有 GameServer.server 守衛（server 死路徑）",
                countExactFields(vGoRemove, Opcodes.GETSTATIC,
                        "zombie/network/GameServer", "server", "Z") == 1
                && countExactCalls(vGoRemove, Opcodes.INVOKEVIRTUAL,
                        bvCls, "permanentlyRemove", "()V") == 1);
        // 手術後：permanentlyRemove 頭部 headCall 全序、真指令恰 +2（原體未動）。
        MethodNode pPermRemove = method(distJava, bvCls, "permanentlyRemove", "()V");
        MethodNode vPermRemove = methodFromJar(jar, bvCls, "permanentlyRemove", "()V");
        failed += check("W19 手術後：permanentlyRemove 頭部 headCall 全序、真指令恰 +2",
                headCallOk(pPermRemove, vrgCls, "onRemove", "(L" + bvCls + ";)V")
                && realInsnCount(pPermRemove) == realInsnCount(vPermRemove) + 2);
        // helper 契約：onRemove 零 permanentlyRemove 呼叫（防遞迴）、getStackTrace 恰 1、
        // 觀測唯讀——onRemove 與 claimStateOf 皆零 KahluaTable.rawset（不寫 modData）。
        MethodNode gVrgOnRemove = method(distJava, vrgCls, "onRemove", "(L" + bvCls + ";)V");
        MethodNode gVrgClaim = method(distJava, vrgCls, "claimStateOf",
                "(Lse/krka/kahlua/vm/KahluaTable;)Ljava/lang/String;");
        failed += check("W19 helper 契約：零遞迴、getStackTrace 恰 1、claim/onRemove 零 rawset（唯讀）",
                countExactCalls(gVrgOnRemove, Opcodes.INVOKEVIRTUAL, bvCls, "permanentlyRemove", "()V") == 0
                && countExactCalls(gVrgOnRemove, Opcodes.INVOKEVIRTUAL, "java/lang/Thread",
                        "getStackTrace", "()[Ljava/lang/StackTraceElement;") == 1
                && countExactCalls(gVrgOnRemove, Opcodes.INVOKEINTERFACE,
                        "se/krka/kahlua/vm/KahluaTable", "rawset",
                        "(Ljava/lang/Object;Ljava/lang/Object;)V") == 0
                && countExactCalls(gVrgClaim, Opcodes.INVOKEINTERFACE,
                        "se/krka/kahlua/vm/KahluaTable", "rawset",
                        "(Ljava/lang/Object;Ljava/lang/Object;)V") == 0);

        // ---- W20 衣物同步觀測（(c) SyncVisuals mismatch）----
        String csgCls = "zombie/mdc/ClothingSyncGuard";
        String idCls = "zombie/network/packets/SyncClothingPacket$ItemDescription";
        String svpCls = "zombie/network/packets/SyncVisualsPacket";
        String ivCls = "zombie/core/skinnedmodel/visual/ItemVisual";
        String w20Ic = "zombie/core/ImmutableColor";
        String cpCls = "zombie/network/fields/character/ConnectionPlayer";
        // (a) ContainerIdProbe 已於 2026-09-27 退役（每 session 0–3 次 square-null，原版低頻現象）。
        String svpParseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String getPlayerDesc = "()Lzombie/characters/IsoPlayer;";
        // (b) tint 修復＋W20-2＋onClothingSet 於 42.22.2 對版退役：原版 ctor 只取一次 getVisual（存區域變數）、
        // null 時 baseTexture/textureChoice 給 -1，之後 tint 為 null 補 ImmutableColor.white＝本刀 enforce 的行為。
        // 此錨紅＝TIS 又改了這段，重估是否復活 (b)。
        MethodNode vIdCtor = methodFromJar(jar, idCls, "<init>", "(Lzombie/characters/WornItems/WornItem;)V");
        failed += check("W20 (b) 退役依據：ItemDescription ctor getVisual=1、IFNULL=1、getTint=1、white 補值=1；ItemDescription 不出貨"
                        + "（SyncClothingPacket 只有 W115 的 parse／parseClothing 改道，其餘方法不變由 W115 段驗）",
                countExactCalls(vIdCtor, Opcodes.INVOKEVIRTUAL, "zombie/inventory/InventoryItem",
                        "getVisual", "()L" + ivCls + ";") == 1
                && countOpcode(vIdCtor, Opcodes.IFNULL) == 1
                && countExactCalls(vIdCtor, Opcodes.INVOKEVIRTUAL, ivCls, "getTint", "()L" + w20Ic + ";") == 1
                && countExactFields(vIdCtor, Opcodes.GETSTATIC, w20Ic, "white", "L" + w20Ic + ";") == 1
                && !Files.exists(distJava.resolve(idCls + ".class")));
        // vanilla 前提 (c)：parse 內 getPlayer 恰 1（42.22 起存進區域變數）、error(Object) 恰 1、getItemVisuals 恰 1
        // （server 本地重建 vs wire count 的比對結構）。
        MethodNode vSvpParse = methodFromJar(jar, svpCls, "parse", svpParseDesc);
        failed += check("W20 vanilla (c)：parse ConnectionPlayer.getPlayer=1、DebugType.error(Object)=1、getItemVisuals=1",
                countExactCalls(vSvpParse, Opcodes.INVOKEVIRTUAL, cpCls, "getPlayer", getPlayerDesc) == 1
                && countExactCalls(vSvpParse, Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType",
                        "error", "(Ljava/lang/Object;)V") == 1
                && countExactCalls(vSvpParse, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer",
                        "getItemVisuals", "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V") == 1);
        MethodNode pSvpParse = method(distJava, svpCls, "parse", svpParseDesc);
        failed += check("W20 手術後 (c)：parse parsePlayer x1＋onVisualsMismatch x1、原呼叫歸零、真指令不變",
                countExactCalls(pSvpParse, Opcodes.INVOKESTATIC, csgCls, "parsePlayer",
                        "(L" + cpCls + ";)Lzombie/characters/IsoPlayer;") == 1
                && countExactCalls(pSvpParse, Opcodes.INVOKESTATIC, csgCls, "onVisualsMismatch",
                        "(Lzombie/debug/DebugType;Ljava/lang/Object;)V") == 1
                && countExactCalls(pSvpParse, Opcodes.INVOKEVIRTUAL, cpCls, "getPlayer", getPlayerDesc) == 0
                && countExactCalls(pSvpParse, Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType",
                        "error", "(Ljava/lang/Object;)V") == 0
                && realInsnCount(pSvpParse) == realInsnCount(vSvpParse));
        // 負對照：redirect 是 method-scope——write 未動。
        MethodNode vSvpWrite = methodFromJar(jar, svpCls, "write",
                "(Lzombie/core/network/ByteBufferWriter;)V");
        MethodNode pSvpWrite = method(distJava, svpCls, "write",
                "(Lzombie/core/network/ByteBufferWriter;)V");
        failed += check("W20 負對照：SyncVisualsPacket.write 未被改動（getPlayer 數與真指令數同）",
                countExactCalls(pSvpWrite, Opcodes.INVOKEVIRTUAL, cpCls, "getPlayer", getPlayerDesc)
                        == countExactCalls(vSvpWrite, Opcodes.INVOKEVIRTUAL, cpCls, "getPlayer", getPlayerDesc)
                && realInsnCount(pSvpWrite) == realInsnCount(vSvpWrite));
        // helper 契約：onVisualsMismatch 的 error 委派恰 1（唯一出口，off/observe 同一 sink）；
        // parsePlayer 的 getPlayer 委派恰 1。
        MethodNode gMismatch = method(distJava, csgCls, "onVisualsMismatch",
                "(Lzombie/debug/DebugType;Ljava/lang/Object;)V");
        MethodNode gParsePlayer = method(distJava, csgCls, "parsePlayer",
                "(L" + cpCls + ";)Lzombie/characters/IsoPlayer;");
        failed += check("W20 helper 契約：mismatch error 出口1；parsePlayer 委派1",
                countExactCalls(gMismatch, Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType",
                        "error", "(Ljava/lang/Object;)V") == 1
                && countExactCalls(gParsePlayer, Opcodes.INVOKEVIRTUAL, cpCls, "getPlayer", getPlayerDesc) == 1);

        // 42.21.0 官方已修：IsoThumpable.setHealth 加 getObjectIndex 守衛，抑噪 #9（syncIsoObject println 改道）
        // 與其結構斷言隨 patch 退役。

        // ---- W34 伺服器角色聲音參數跳過（IsoGameCharacter.updateEmitter）----
        // vanilla 前提：updateEmitter 內 FMODParameterList.update 恰 1 且為 class 唯一呼叫點。
        // （server emitter 為 Dummy＝跳過無讀者的依據，由 docs/patches.md 2aw 反編譯出處記錄。）
        String fplCls = "zombie/audio/FMODParameterList";
        String epgCls = "zombie/mdc/EmitterParamGate";
        String epgDesc = "(L" + fplCls + ";)V";
        MethodNode vEmit = methodFromJar(jar, igcCls, "updateEmitter", "()V");
        failed += check("W34 vanilla 前提：updateEmitter 內 FMODParameterList.update=1、class-wide=1",
                countExactCalls(vEmit, Opcodes.INVOKEVIRTUAL, fplCls, "update", "()V") == 1
                && classWideCalls(vIgcNode, Opcodes.INVOKEVIRTUAL, fplCls, "update", "()V") == 1);
        MethodNode pEmit = method(distJava, igcCls, "updateEmitter", "()V");
        failed += check("W34 手術後：updateEmitter 改道 x1、原呼叫歸零、真指令不變；class-wide 改道恰 1",
                countExactCalls(pEmit, Opcodes.INVOKESTATIC, epgCls, "update", epgDesc) == 1
                && countExactCalls(pEmit, Opcodes.INVOKEVIRTUAL, fplCls, "update", "()V") == 0
                && realInsnCount(pEmit) == realInsnCount(vEmit)
                && classWideCalls(pIgcNode, Opcodes.INVOKESTATIC, epgCls, "update", epgDesc) == 1);
        MethodNode gEmit = method(distJava, epgCls, "update", epgDesc);
        failed += check("W34 helper 契約：update 零 NEW、零 DebugLog（心跳在獨立方法）、跳過條件讀 GameServer.server",
                countOpcode(gEmit, Opcodes.NEW) == 0
                && countCallsToOwner(gEmit, "zombie/debug/DebugLog") == 0
                && countExactFields(gEmit, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z") == 1);

        // ---- W35 使用中玩家索引（GameEntity usingPlayer 寫入點＋UsingPlayerUpdateSystem.update）----
        // vanilla 前提（索引完整性的根據）：usingPlayer 是 private，全 class 恰 7 個 putfield——
        // setUsingPlayer 1、receiveUpdateUsingPlayer 3、receiveSyncEntity 2、reset 1（寫 null）。
        // TIS 新增寫入點時此條紅＝索引會漏，必須補追蹤點。
        String geCls = "zombie/entity/GameEntity";
        String upiCls = "zombie/entity/MdcUsingPlayerIndex";
        String upDesc = "Lzombie/characters/IsoPlayer;";
        String rcvDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        ClassNode vGe = classNodeFromJar(jar, geCls);
        int vPut = vGe.methods.stream().mapToInt(m -> countExactFields(m, Opcodes.PUTFIELD, geCls, "usingPlayer", upDesc)).sum();
        failed += check("W35 vanilla 前提：usingPlayer 為 private、全 class putfield 恰 7（set 1／receiveUpdate 3／receiveSync 2／reset 1）",
                vGe.fields.stream().anyMatch(f -> f.name.equals("usingPlayer") && (f.access & Opcodes.ACC_PRIVATE) != 0)
                && vPut == 7
                && countExactFields(methodFromJar(jar, geCls, "setUsingPlayer", "(" + upDesc + ")V"), Opcodes.PUTFIELD, geCls, "usingPlayer", upDesc) == 1
                && countExactFields(methodFromJar(jar, geCls, "receiveUpdateUsingPlayer", rcvDesc), Opcodes.PUTFIELD, geCls, "usingPlayer", upDesc) == 3
                && countExactFields(methodFromJar(jar, geCls, "receiveSyncEntity", rcvDesc), Opcodes.PUTFIELD, geCls, "usingPlayer", upDesc) == 2
                && countExactFields(methodFromJar(jar, geCls, "reset", "()V"), Opcodes.PUTFIELD, geCls, "usingPlayer", upDesc) == 1);
        MethodNode vUpsUpd = methodFromJar(jar, "zombie/entity/UsingPlayerUpdateSystem", "update", "()V");
        MethodNode pUpsUpd = method(distJava, "zombie/entity/UsingPlayerUpdateSystem", "update", "()V");
        failed += check("W35 update：getEntities vanilla 恰 1→改道 x1、原呼叫歸零、真指令不變",
                countExactCalls(vUpsUpd, Opcodes.INVOKEVIRTUAL, "zombie/entity/EntityBucket", "getEntities", "()Lzombie/entity/util/ImmutableArray;") == 1
                && countExactCalls(pUpsUpd, Opcodes.INVOKEVIRTUAL, "zombie/entity/EntityBucket", "getEntities", "()Lzombie/entity/util/ImmutableArray;") == 0
                && countExactCalls(pUpsUpd, Opcodes.INVOKESTATIC, upiCls, "entities", "(Lzombie/entity/EntityBucket;)Lzombie/entity/util/ImmutableArray;") == 1
                && realInsnCount(pUpsUpd) == realInsnCount(vUpsUpd));
        ClassNode pGe = classNode(distJava, geCls);
        failed += check("W35 GameEntity 追蹤點：setUsingPlayer headCall 1、receiveUpdate tail 1、receiveSync tail 2、class-wide 合計 4",
                countExactCalls(method(distJava, geCls, "setUsingPlayer", "(" + upDesc + ")V"), Opcodes.INVOKESTATIC, upiCls, "onSetUsingPlayer", "(L" + geCls + ";" + upDesc + ")V") == 1
                && countExactCalls(method(distJava, geCls, "receiveUpdateUsingPlayer", rcvDesc), Opcodes.INVOKESTATIC, upiCls, "afterReceive", "(L" + geCls + ";)V") == 1
                && countExactCalls(method(distJava, geCls, "receiveSyncEntity", rcvDesc), Opcodes.INVOKESTATIC, upiCls, "afterReceive", "(L" + geCls + ";)V") == 2
                && classWideCalls(pGe, Opcodes.INVOKESTATIC, upiCls, "onSetUsingPlayer", "(L" + geCls + ";" + upDesc + ")V")
                   + classWideCalls(pGe, Opcodes.INVOKESTATIC, upiCls, "afterReceive", "(L" + geCls + ";)V") == 4);

        // ---- W36 GameEntity 廣播收件範圍＋CraftLogic 同步變化閘 ----
        String genCls = "zombie/entity/GameEntityNetwork";
        String inpCls = "zombie/network/packets/INetworkPacket";
        String gebCls = "zombie/mdc/GameEntityBroadcastGate";
        String clCls = "zombie/entity/components/crafting/CraftLogic";
        String clsCls = "zombie/entity/components/crafting/CraftLogicSystem";
        String dclCls = "zombie/entity/components/crafting/DryingCraftLogic";
        String craftSyncCls = "zombie/entity/components/crafting/MdcCraftSyncGate";
        String crdCls = "zombie/entity/components/crafting/recipe/CraftRecipeData";
        String sendAllDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/network/IConnection;[Ljava/lang/Object;)V";
        String sendOneDesc = "(Lzombie/network/IConnection;Lzombie/network/PacketTypes$PacketType;[Ljava/lang/Object;)V";
        String spdDesc = "(Lzombie/entity/network/EntityPacketData;Lzombie/entity/GameEntity;Lzombie/entity/Component;"
                + "Lzombie/network/IConnection;Z)V";
        String clUpdDesc = "(L" + crdCls + ";)V";
        String clStopDesc = "(L" + clCls + ";L" + crdCls + ";ZLzombie/entity/components/resources/ResourceGroup;)V";
        String clHelperDesc = "(L" + clCls + ";)V";
        MethodNode vSpd = methodFromJar(jar, genCls, "sendPacketData", spdDesc);
        MethodNode pSpd = method(distJava, genCls, "sendPacketData", spdDesc);
        // vanilla 前提：廣播分支唯一 sendToAll 的 values＝{data, entity, component}、排除連線＝參數 3、
        // 型別 GameEntity；helper 以 values[1] 取實體座標、values[0] 量 payload。release 在其後。
        failed += check("W36 vanilla：sendPacketData 的 sendToAll 恰 1（class-wide 1）、args＝GameEntity／slot3／{0,1,2}、release 在其後",
                countExactCalls(vSpd, Opcodes.INVOKESTATIC, inpCls, "sendToAll", sendAllDesc) == 1
                && classWideCalls(classNodeFromJar(jar, genCls), Opcodes.INVOKESTATIC, inpCls, "sendToAll", sendAllDesc) == 1
                && gameEntitySendToAllArgs(vSpd, inpCls, sendAllDesc)
                && lastCallIndex(vSpd, Opcodes.INVOKESTATIC, inpCls, "sendToAll", sendAllDesc)
                        < firstCallIndex(vSpd, Opcodes.INVOKESTATIC, "zombie/entity/network/EntityPacketData",
                                "release", "(Lzombie/entity/network/EntityPacketData;)V"));
        // helper 複製的是原版 sendToAll 迴圈的收件條件：排除 GUID、fully-connected、逐連線 send，原版不看距離。
        MethodNode vSendAll = methodFromJar(jar, inpCls, "sendToAll", sendAllDesc);
        failed += check("W36 vanilla：INetworkPacket.sendToAll 只有 GUID 排除＋isFullyConnected＋send、零 relevancy 判定",
                countExactCalls(vSendAll, Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "getConnectedGUID", "()J") == 1
                && countExactCalls(vSendAll, Opcodes.INVOKEINTERFACE, "zombie/network/IConnection", "getConnectedGUID", "()J") == 1
                && countExactCalls(vSendAll, Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "isFullyConnected", "()Z") == 1
                && countExactCalls(vSendAll, Opcodes.INVOKESTATIC, inpCls, "send", sendOneDesc) == 1
                && countCalls(vSendAll, "zombie/core/raknet/UdpConnection", "isRelevantTo") == 0
                && countCalls(vSendAll, "zombie/core/raknet/UdpConnection", "RelevantTo") == 0);
        failed += check("W36 patched：sendPacketData 改道 x1、原 sendToAll 歸零、client／單連線 send 原樣、真指令不變",
                countExactCalls(pSpd, Opcodes.INVOKESTATIC, gebCls, "sendToAll", sendAllDesc) == 1
                && countExactCalls(pSpd, Opcodes.INVOKESTATIC, inpCls, "sendToAll", sendAllDesc) == 0
                && countExactCalls(pSpd, Opcodes.INVOKESTATIC, inpCls, "send", "(Lzombie/network/PacketTypes$PacketType;[Ljava/lang/Object;)V") == 1
                && countExactCalls(pSpd, Opcodes.INVOKESTATIC, inpCls, "send", sendOneDesc) == 1
                && realInsnCount(pSpd) == realInsnCount(vSpd)
                && classRealInsnCount(classNode(distJava, genCls)) == classRealInsnCount(classNodeFromJar(jar, genCls)));
        // helper：逐連線 send 恰 1 且不在 try 內（送包例外語意同原版）；原版委派 3（off／簿記停用／位置不可信）；
        // 收件條件與原版同（GUID 排除＋fully-connected），範圍判定在 try 內且 catch 僅 RuntimeException。
        MethodNode gGeb = method(distJava, gebCls, "sendToAll", sendAllDesc);
        failed += check("W36 helper：send 1 不在 try、sendToAll 委派 3、GUID／fully-connected 條件同原版、verdict 在 try 內、catch 僅 RuntimeException",
                countExactCalls(gGeb, Opcodes.INVOKESTATIC, inpCls, "send", sendOneDesc) == 1
                && callsInsideTryRange(gGeb, Opcodes.INVOKESTATIC, inpCls, "send", sendOneDesc) == 0
                && countExactCalls(gGeb, Opcodes.INVOKESTATIC, inpCls, "sendToAll", sendAllDesc) == 3
                && countExactCalls(gGeb, Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "getConnectedGUID", "()J") == 1
                && countExactCalls(gGeb, Opcodes.INVOKEINTERFACE, "zombie/network/IConnection", "getConnectedGUID", "()J") == 1
                && countExactCalls(gGeb, Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "isFullyConnected", "()Z") == 1
                && callsInsideTryRange(gGeb, Opcodes.INVOKESTATIC, rwCls, "verdict", "(Lzombie/core/raknet/UdpConnection;FF)I") == 1
                && gGeb.tryCatchBlocks.stream().allMatch(t -> "java/lang/RuntimeException".equals(t.type)));
        // 「遠方玩家進入範圍時的狀態」前提：chunk 下載以 live 序列化（SaveLoadedChunk）送出，
        // IsoObject.save→saveEntity→Component.save；CraftLogic.save 含 in-progress 清單、
        // DryingCraftLogic.save 追加濕度。TIS 改掉任一環，被略過的連線就可能拿到舊狀態＝撤刀重估。
        failed += check("W36 vanilla：chunk 帶 live CraftLogic 狀態（SaveLoadedChunk／saveEntity／Component.save／in-progress／濕度）",
                countExactCalls(methodFromJar(jar, "zombie/network/PlayerDownloadServer", "update", "()V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk", "SaveLoadedChunk",
                        "(Lzombie/network/ClientChunkRequest$Chunk;Ljava/util/zip/CRC32;)V") == 1
                && countExactCalls(methodFromJar(jar, "zombie/iso/IsoObject", "save", "(Ljava/nio/ByteBuffer;Z)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoObject", "saveEntity", "(Ljava/nio/ByteBuffer;)V") == 1
                && countExactCalls(methodFromJar(jar, "zombie/entity/GameEntity", "saveEntity", "(Ljava/nio/ByteBuffer;)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/entity/Component", "save", "(Ljava/nio/ByteBuffer;)V") == 1
                && countExactCalls(methodFromJar(jar, clCls, "save", "(Ljava/nio/ByteBuffer;)V"),
                        Opcodes.INVOKEVIRTUAL, clCls, "saveInProgessCraftData", "(Ljava/nio/ByteBuffer;)V") == 1
                && countExactCalls(methodFromJar(jar, dclCls, "save", "(Ljava/nio/ByteBuffer;)V"),
                        Opcodes.INVOKEVIRTUAL, "java/nio/ByteBuffer", "putDouble", "(D)Ljava/nio/ByteBuffer;") == 1);
        // CraftLogic 前提：週期同步只在 onUpdate（limit.Check 之後），明確同步只在 CraftLogicSystem.stop
        // （finaliseRecipe 之後）；全 jar Java 呼叫點恰 2。同步內容＝整份 save＋server 廣播出口。
        // DryingCraftLogic 不自送、onUpdate 走 super；濕度只在 private temporaryWetnesses（helper 反射讀）。
        MethodNode vClUpd = methodFromJar(jar, clCls, "onUpdate", clUpdDesc);
        MethodNode vClStop = methodFromJar(jar, clsCls, "stop", clStopDesc);
        MethodNode vClSync = methodFromJar(jar, clCls, "sendCraftLogicSync", "()V");
        failed += check("W36 vanilla：sendCraftLogicSync 全 jar 2 處（onUpdate 在 Check 後／stop 在 finalise 後）、內容＝save＋sendServerPacket、Drying 不自送且有 temporaryWetnesses",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 2
                && countExactCalls(vClUpd, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 1
                && firstCallIndex(vClUpd, Opcodes.INVOKEVIRTUAL, "zombie/core/utils/UpdateLimit", "Check", "()Z")
                        < firstCallIndex(vClUpd, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V")
                && countExactCalls(vClStop, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 1
                && firstCallIndex(vClStop, Opcodes.INVOKEVIRTUAL, clCls, "finaliseRecipe", clUpdDesc)
                        < firstCallIndex(vClStop, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V")
                && countExactCalls(vClSync, Opcodes.INVOKEVIRTUAL, clCls, "save", "(Ljava/nio/ByteBuffer;)V") == 1
                && countExactCalls(vClSync, Opcodes.INVOKEVIRTUAL, clCls, "sendServerPacket",
                        "(Lzombie/entity/network/EntityPacketData;Lzombie/core/raknet/UdpConnection;)V") == 1
                && classWideCalls(classNodeFromJar(jar, dclCls), Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 0
                && classWideCalls(classNodeFromJar(jar, dclCls), Opcodes.INVOKEVIRTUAL, dclCls, "sendCraftLogicSync", "()V") == 0
                && countExactCalls(methodFromJar(jar, dclCls, "onUpdate", clUpdDesc), Opcodes.INVOKESPECIAL, clCls, "onUpdate", clUpdDesc) == 1
                && hasField(classNodeFromJar(jar, dclCls), "temporaryWetnesses", "Ljava/util/HashMap;"));
        MethodNode pClUpd = method(distJava, clCls, "onUpdate", clUpdDesc);
        MethodNode pClStop = method(distJava, clsCls, "stop", clStopDesc);
        failed += check("W36 patched：onUpdate→periodicSync、stop→explicitSync 各 x1、原呼叫歸零、兩 class 真指令總數不變",
                countExactCalls(pClUpd, Opcodes.INVOKESTATIC, craftSyncCls, "periodicSync", clHelperDesc) == 1
                && countExactCalls(pClUpd, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 0
                && countExactCalls(pClStop, Opcodes.INVOKESTATIC, craftSyncCls, "explicitSync", clHelperDesc) == 1
                && countExactCalls(pClStop, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 0
                && classRealInsnCount(classNode(distJava, clCls)) == classRealInsnCount(classNodeFromJar(jar, clCls))
                && classRealInsnCount(classNode(distJava, clsCls)) == classRealInsnCount(classNodeFromJar(jar, clsCls)));
        // helper：週期路徑的原版送出 3 處（off／簽章失敗／內容變化）；明確同步先送再記基準；
        // 基準表是 WeakHashMap（不釘住已釋放的 component），類內零 HashMap 配置。
        MethodNode gPeriodic = method(distJava, craftSyncCls, "periodicSync", clHelperDesc);
        MethodNode gExplicit = method(distJava, craftSyncCls, "explicitSync", clHelperDesc);
        MethodNode gCsgClinit = method(distJava, craftSyncCls, "<clinit>", "()V");
        failed += check("W36 helper：periodicSync 送出 3、explicitSync 送出 1 且先於 signature、基準表 WeakHashMap 1、零 HashMap",
                countExactCalls(gPeriodic, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 3
                && countExactCalls(gExplicit, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V") == 1
                && firstCallIndex(gExplicit, Opcodes.INVOKEVIRTUAL, clCls, "sendCraftLogicSync", "()V")
                        < firstCallIndex(gExplicit, Opcodes.INVOKESTATIC, craftSyncCls, "signature", "(L" + clCls + ";)J")
                && countNew(gCsgClinit, "java/util/WeakHashMap") == 1
                && classNode(distJava, craftSyncCls).methods.stream().allMatch(m -> countNew(m, "java/util/HashMap") == 0));

        // ---- W10-C 靜默打斷觀測（processServer 的 stopPlayerActions）；C／R 兩點於 42.21 對版退役 ----
        String taProbeCls = "zombie/core/MdcTimedActionProbe";
        String amCls = "zombie/core/ActionManager";
        String isoPlayerCls = "zombie/characters/IsoPlayer";
        String connPlayerCls = "zombie/network/fields/character/ConnectionPlayer";
        String stopDesc = "(L" + isoPlayerCls + ";)V";
        String amRemoveDesc = "(L" + isoPlayerCls + ";B)V";
        // vanilla 前提 (B)：processServer 內 stopPlayerActions 恰 1；ActionManager.remove 的 server 分支零封包
        // （42.22 起 client 分支也不送，整個 remove 零 startPacket）＝「打斷時不通知 client」的結構事實。
        // TIS 在 remove 補通知時此條紅＝enforce 補送 Reject 撤刀訊號。
        MethodNode vAmRemove = methodFromJar(jar, amCls, "remove", amRemoveDesc);
        failed += check("W10-C vanilla (B)：processServer stopPlayerActions=1；ActionManager.remove 零 startPacket（server 分支不通知 client）",
                countExactCalls(vNtaProcess, Opcodes.INVOKESTATIC, amCls, "stopPlayerActions", stopDesc) == 1
                && countCalls(vAmRemove, "zombie/core/raknet/UdpConnection", "startPacket") == 0
                && countExactFields(vAmRemove, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z") == 1);
        failed += check("W10-C 手術後：stopPlayerActions 改道 x1、原呼叫歸零",
                countExactCalls(pNtaProcess, Opcodes.INVOKESTATIC, taProbeCls, "stopPlayerActions", stopDesc) == 1
                && countExactCalls(pNtaProcess, Opcodes.INVOKESTATIC, amCls, "stopPlayerActions", stopDesc) == 0
                && realInsnCount(pNtaProcess) == realInsnCount(vNtaProcess));
        // 退役（42.21 對版）：C 的 start tailCall、R 的 update 三改道；W10-E 的 stop 手術（官方已修）。
        // ActionManager 因此不再出貨；NetTimedAction.start 回到原版。
        failed += check("W10-C (C)/(R)＋W10-E 退役：ActionManager 不出貨、NetTimedAction.start 與原版同指令數且不呼叫 helper",
                !Files.exists(distJava.resolve(amCls + ".class"))
                && realInsnCount(method(distJava, ntaCls, "start", "()V"))
                        == realInsnCount(methodFromJar(jar, ntaCls, "start", "()V"))
                && countCalls(method(distJava, ntaCls, "start", "()V"), taProbeCls, "onStart") == 0);
        // helper 契約：stopPlayerActions 委派恰 1；enforce 補送 Reject 的 write 恰 1（sendReject）且與 vanilla
        // 同一組 doPacket/send API。
        MethodNode gStop = method(distJava, taProbeCls, "stopPlayerActions", stopDesc);
        MethodNode gSendReject = method(distJava, taProbeCls, "sendReject", "(Lzombie/core/Action;)Z");
        failed += check("W10-C helper 契約：stopPlayerActions 委派 1；sendReject write=1/doPacket=1/send=1",
                countExactCalls(gStop, Opcodes.INVOKESTATIC, amCls, "stopPlayerActions", stopDesc) == 1
                && countExactCalls(gSendReject, Opcodes.INVOKEVIRTUAL, "zombie/core/Action", "write",
                        "(Lzombie/core/network/ByteBufferWriter;)V") == 1
                && countCalls(gSendReject, "zombie/network/PacketTypes$PacketType", "doPacket") == 1
                && countCalls(gSendReject, "zombie/network/PacketTypes$PacketType", "send") == 1);

        // W10-E 退役依據（42.21 官方修正，42.22 改以 IsoPlayer 分鍵）：stop 以 (action.player 的玩家, id) 呼叫 remove；
        // remove 的兩個 lambda 同時比 id 與 isActionOf（onlineID）；GeneralActionPacket.setData 寫入發送者。退回只比 id 時本條紅＝重估 W10-E。
        String actionCls = "zombie/core/Action";
        String amStopDesc = "(L" + actionCls + ";)V";
        String isActionOfDesc = "(L" + actionCls + ";L" + isoPlayerCls + ";)Z";
        MethodNode vAmStop = methodFromJar(jar, amCls, "stop", amStopDesc);
        ClassNode vAmNode = classNodeFromJar(jar, amCls);
        int removeLambdas = 0;
        boolean removeLambdaOwnerKeyed = true;
        for (MethodNode m : vAmNode.methods) {
            if (!m.name.startsWith("lambda$remove$")) {
                continue;
            }
            removeLambdas++;
            removeLambdaOwnerKeyed &= countExactFields(m, Opcodes.GETFIELD, actionCls, "id", "B") == 1
                    && countExactCalls(m, Opcodes.INVOKESTATIC, amCls, "isActionOf", isActionOfDesc) == 1;
        }
        String generalPacketCls = "zombie/network/packets/GeneralActionPacket";
        MethodNode vSetData = methodFromJar(jar, generalPacketCls, "setData", "([Ljava/lang/Object;)V");
        failed += check("W10-E 退役依據：stop→remove(IsoPlayer,B) 恰 1、remove lambda 以 (id, isActionOf) 分鍵、isActionOf 比兩邊 onlineID、"
                        + "GeneralActionPacket.setData 寫入發送者",
                countExactCalls(vAmStop, Opcodes.INVOKESTATIC, amCls, "remove", amRemoveDesc) == 1
                && countExactFields(vAmStop, Opcodes.GETFIELD, actionCls, "player", "L" + connPlayerCls + ";") == 1
                && removeLambdas == 2 && removeLambdaOwnerKeyed
                && countExactCalls(methodFromJar(jar, amCls, "isActionOf", isActionOfDesc),
                        Opcodes.INVOKEVIRTUAL, isoPlayerCls, "getOnlineID", "()S") == 2
                && countExactCalls(vSetData, Opcodes.INVOKEVIRTUAL, connPlayerCls, "set", "(L" + isoPlayerCls + ";)V") == 1);

        // 動作封包 owner 檢查退役依據（2026-11-10，42.22.2 官方已修）：伺服器只從送出的連線解析動作封包的玩家。
        // Action.parse → ConnectionPlayer.parse：先由 Player.parse 清成 null，伺服器分支 isInvalidIndex 就 return，否則
        // connection.getPlayerAt(index)、id 改成該玩家的 onlineID，不查全服 IDToPlayerMap；Action.isConsistent 委派 Player.isConsistent
        // （玩家 null 就 false），四種動作封包都不另寫 isConsistent。TIS 退回查全服表或放寬一致性時本條紅＝復活 owner 檢查。
        String playerFieldCls = "zombie/network/fields/character/Player";
        String fieldParseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String consistentDesc = "(Lzombie/network/IConnection;)Z";
        MethodNode vConnParse = methodFromJar(jar, connPlayerCls, "parse", fieldParseDesc);
        MethodNode vFieldParse = methodFromJar(jar, playerFieldCls, "parse", fieldParseDesc);
        MethodNode vFieldConsistent = methodFromJar(jar, playerFieldCls, "isConsistent", consistentDesc);
        boolean actionFamilyDelegates = true;
        for (String c : new String[]{"zombie/core/GeneralAction", generalPacketCls, ntaCls, ntaPktCls,
                "zombie/core/BuildAction", "zombie/network/packets/BuildActionPacket",
                "zombie/core/FishingAction", "zombie/network/packets/FishingActionPacket"}) {
            MethodNode own = declaredMethod(classNodeFromJar(jar, c), "isConsistent", consistentDesc);
            actionFamilyDelegates &= own == null || (realInsnCount(own) == 4
                    && countExactCalls(own, Opcodes.INVOKESPECIAL, actionCls, "isConsistent", consistentDesc) == 1);
        }
        failed += check("owner 檢查退役依據：ConnectionPlayer.parse 伺服器只以 getPlayerAt 解析並改寫 id、不讀 GameServer.IDToPlayerMap；"
                        + "Player.parse 先清 null；Action.parse／isConsistent 走 ConnectionPlayer；四種動作封包不另寫 isConsistent",
                countExactCalls(vConnParse, Opcodes.INVOKESPECIAL, playerFieldCls, "parse", fieldParseDesc) == 1
                && firstCallIndex(vConnParse, Opcodes.INVOKESPECIAL, playerFieldCls, "parse", fieldParseDesc)
                        < firstCallIndex(vConnParse, Opcodes.INVOKEINTERFACE, "zombie/network/IConnection", "getPlayerAt",
                                "(I)L" + isoPlayerCls + ";")
                && countExactCalls(vConnParse, Opcodes.INVOKESTATIC, connPlayerCls, "isInvalidIndex", "(S)Z") == 1
                && countExactCalls(vConnParse, Opcodes.INVOKEINTERFACE, "zombie/network/IConnection", "getPlayerAt",
                        "(I)L" + isoPlayerCls + ";") == 1
                && countExactCalls(vConnParse, Opcodes.INVOKEVIRTUAL, isoPlayerCls, "getOnlineID", "()S") == 1
                && countExactCalls(vConnParse, Opcodes.INVOKEVIRTUAL, connPlayerCls, "setId", "(S)V") == 1
                && countExactFields(vConnParse, Opcodes.GETSTATIC, "zombie/network/GameServer", "IDToPlayerMap", "Ljava/util/HashMap;") == 0
                && methodText(vFieldParse).contains("ACONST_NULL\n    INVOKEVIRTUAL " + playerFieldCls + ".setPlayer")
                && countCalls(vFieldConsistent, playerFieldCls, "getPlayer") == 1
                && countExactCalls(methodFromJar(jar, actionCls, "parse", fieldParseDesc),
                        Opcodes.INVOKEVIRTUAL, connPlayerCls, "parse", fieldParseDesc) == 1
                && countExactCalls(methodFromJar(jar, actionCls, "isConsistent", consistentDesc),
                        Opcodes.INVOKEVIRTUAL, connPlayerCls, "isConsistent", consistentDesc) == 1
                && actionFamilyDelegates);
        MethodNode vGapProcess = methodFromJar(jar, generalPacketCls, "processServer", psDesc);
        failed += check("動作封包取消入口：GeneralActionPacket 取消恰一個 ActionManager.stop",
                countExactCalls(vGapProcess, Opcodes.INVOKESTATIC, amCls, "stop", amStopDesc) == 1);
        for (String cancelPacket : new String[]{"BuildActionPacket", "FishingActionPacket", "NetTimedActionPacket"}) {
            MethodNode cancel = methodFromJar(jar, "zombie/network/packets/" + cancelPacket, "processServer", psDesc);
            failed += check("動作封包取消入口：" + cancelPacket + " 取消恰一個 ActionManager.stop",
                    countExactCalls(cancel, Opcodes.INVOKESTATIC, amCls, "stop", amStopDesc) == 1);
        }

        String packetTypeCls = "zombie/network/PacketTypes$PacketType";
        String networkPacketCls = "zombie/network/packets/INetworkPacket";
        String parseServerDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;)V";
        String dispatchDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;J)V";
        String dispatchHelperDesc = "(L" + networkPacketCls + ";" + psDesc.substring(1);
        MethodNode vDispatch = methodFromJar(jar, packetTypeCls, "onServerPacket", dispatchDesc);
        MethodNode pDispatch = method(distJava, packetTypeCls, "onServerPacket", dispatchDesc);
        // 42.23：anticheat 的 DebugType.warn 移進 AntiCheat.isValid 內部（onServerPacket 內為 0）
        failed += check("派送 bridge 負對照：onServerPacket 不經 LogFilter，兩個 sync 出口保留",
                countCalls(vDispatch, "zombie/debug/DebugType", "warn") == 0
                && countCalls(pDispatch, "zombie/debug/DebugType", "warn") == 0
                && countCalls(pDispatch, "zombie/mdc/LogFilter", "warnFmt") == 0
                && countCalls(vDispatch, networkPacketCls, "sync") == 2
                && countCalls(pDispatch, networkPacketCls, "sync") == 2);
        failed += check("派送 bridge：原版唯一 processServer，在授權、parse、一致性與反作弊檢查之後",
                countExactCalls(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc) == 1
                && countCalls(vDispatch, "zombie/network/PacketTypes$PacketAuthorization", "isAuthorized") == 1
                && countCalls(vDispatch, networkPacketCls, "parseServer") == 1
                && countCalls(vDispatch, networkPacketCls, "isConsistent") == 1
                && countCalls(vDispatch, "zombie/network/anticheats/AntiCheat", "isValid") == 1
                && firstCallIndex(vDispatch, Opcodes.INVOKESTATIC, "zombie/network/PacketTypes$PacketAuthorization",
                        "isAuthorized", "(Lzombie/core/raknet/UdpConnection;L" + packetTypeCls + ";)Z")
                        < firstCallIndex(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc)
                && firstCallIndex(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "parseServer", parseServerDesc)
                        < firstCallIndex(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc)
                && firstCallIndex(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls,
                        "isConsistent", "(Lzombie/network/IConnection;)Z")
                        < firstCallIndex(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc)
                && firstCallIndex(vDispatch, Opcodes.INVOKEVIRTUAL, "zombie/network/anticheats/AntiCheat",
                        "isValid", "(Lzombie/core/raknet/UdpConnection;L" + packetTypeCls + ";L" + networkPacketCls + ";)Z")
                        >= 0
                && firstCallIndex(vDispatch, Opcodes.INVOKEVIRTUAL, "zombie/network/anticheats/AntiCheat",
                        "isValid", "(Lzombie/core/raknet/UdpConnection;L" + packetTypeCls + ";L" + networkPacketCls + ";)Z")
                        < firstCallIndex(vDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc));
        failed += check("派送 bridge：receiver-first bridge 恰 1、原呼叫歸零、真指令數不變",
                countExactCalls(pDispatch, Opcodes.INVOKESTATIC, taProbeCls, "processServer", dispatchHelperDesc) == 1
                && countExactCalls(pDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc) == 0
                && realInsnCount(pDispatch) == realInsnCount(vDispatch));
        MethodNode gDispatch = method(distJava, taProbeCls, "processServer", dispatchHelperDesc);
        failed += check("派送 bridge：保留原封包虛擬派送、Request 上下文以 finally 收尾，且不自行停止動作（取消與 Reject 後續全交原版）",
                countExactCalls(gDispatch, Opcodes.INVOKEINTERFACE, networkPacketCls, "processServer", psDesc) >= 1
                && gDispatch.tryCatchBlocks.stream().anyMatch(t -> t.type == null)
                && countCalls(gDispatch, amCls, "stop") == 0
                && countCalls(gDispatch, amCls, "remove") == 0);
        String clientDispatchDesc = "(Lzombie/core/network/ByteBufferReader;)V";
        failed += check("派送 bridge 負對照：client 派送方法不改動",
                realInsnCount(method(distJava, packetTypeCls, "onClientPacket", clientDispatchDesc))
                        == realInsnCount(methodFromJar(jar, packetTypeCls, "onClientPacket", clientDispatchDesc)));

        // ---- W23 帳號上限登入期執法：兩個登入封包各改道 x1、原呼叫歸零、真指令不變；helper 委派 vanilla 恰 1 ----
        String swdbCls = "zombie/network/ServerWorldDatabase";
        String authDesc = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JI)L" + swdbCls + "$LogonResult;";
        String gateCls = "zombie/network/MdcAccountGate";
        String pktDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        for (String pkt : new String[]{"LoginPacket", "GoogleAuthKeyPacket"}) {
            String cls = "zombie/network/packets/connection/" + pkt;
            MethodNode vPs = methodFromJar(jar, cls, "processServer", pktDesc);
            MethodNode pPs = method(distJava, cls, "processServer", pktDesc);
            failed += check("W23 " + pkt + "：vanilla authClient=1；手術後改道 x1、原呼叫歸零、真指令不變",
                    countExactCalls(vPs, Opcodes.INVOKEVIRTUAL, swdbCls, "authClient", authDesc) == 1
                    && countExactCalls(pPs, Opcodes.INVOKESTATIC, gateCls, "authClient", "(L" + swdbCls + ";" + authDesc.substring(1)) == 1
                    && countExactCalls(pPs, Opcodes.INVOKEVIRTUAL, swdbCls, "authClient", authDesc) == 0
                    && realInsnCount(pPs) == realInsnCount(vPs));
        }
        MethodNode gAuth = method(distJava, gateCls, "authClient", "(L" + swdbCls + ";" + authDesc.substring(1));
        failed += check("W23 helper 契約：委派 vanilla authClient 恰 1",
                countExactCalls(gAuth, Opcodes.INVOKEVIRTUAL, swdbCls, "authClient", authDesc) == 1);

        // ---- W25 序列化物件池執行緒隔離：BitHeader 四池＋ByteBlock 一池的 poll/offer/contains 全數改道 ----
        String ioPool = "zombie/mdc/IoPoolIsolation";
        String cld = "java/util/concurrent/ConcurrentLinkedDeque";
        String bhCls = "zombie/util/io/BitHeader";
        String bbCls = "zombie/core/utils/ByteBlock";
        String pollDesc = "()Ljava/lang/Object;";
        String objBoolDesc = "(Ljava/lang/Object;)Z";
        String hPollDesc = "(L" + cld + ";)Ljava/lang/Object;";
        String hObjBoolDesc = "(L" + cld + ";Ljava/lang/Object;)Z";
        String getHeaderDesc = "(L" + bhCls + "$HeaderSize;Ljava/nio/ByteBuffer;Z)L" + bhCls + "$BitHeaderBase;";
        ClassNode vBh = classNodeFromJar(jar, bhCls);
        ClassNode pBh = classNode(distJava, bhCls);
        MethodNode vGetHeader = methodFromJar(jar, bhCls, "getHeader", getHeaderDesc);
        MethodNode pGetHeader = method(distJava, bhCls, "getHeader", getHeaderDesc);
        // vanilla 前提：getHeader 內 CLD.poll 恰 4，且四個池欄位各讀 1（poll 的 receiver 就是它們）；
        // class-wide poll 全在 getHeader（其他方法無 poll／offer 可漏改）
        failed += check("W25 vanilla 前提：BitHeader.getHeader CLD.poll=4、pool_byte/short/int/long 各 getstatic 1；class-wide poll=4、offer=0",
                countExactCalls(vGetHeader, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 4
                && countFieldReads(vGetHeader, bhCls, "pool_byte") == 1
                && countFieldReads(vGetHeader, bhCls, "pool_short") == 1
                && countFieldReads(vGetHeader, bhCls, "pool_int") == 1
                && countFieldReads(vGetHeader, bhCls, "pool_long") == 1
                && classWideCalls(vBh, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 4
                && classWideCalls(vBh, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 0);
        failed += check("W25 手術後：getHeader 改道 x4、原 poll 歸零、真指令不變；getstatic 池欄位保留 x4（helper 吃 receiver 做 identity 分槽）",
                countExactCalls(pGetHeader, Opcodes.INVOKESTATIC, ioPool, "poll", hPollDesc) == 4
                && classWideCalls(pBh, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 0
                && realInsnCount(pGetHeader) == realInsnCount(vGetHeader)
                && countFieldReads(pGetHeader, bhCls, "pool_byte") + countFieldReads(pGetHeader, bhCls, "pool_short")
                        + countFieldReads(pGetHeader, bhCls, "pool_int") + countFieldReads(pGetHeader, bhCls, "pool_long") == 4);
        String[] hdrKinds = {"Byte", "Short", "Int", "Long"};
        String[] hdrPools = {"pool_byte", "pool_short", "pool_int", "pool_long"};
        for (int i = 0; i < hdrKinds.length; i++) {
            String cls = bhCls + "$BitHeader" + hdrKinds[i];
            MethodNode vHdrRel = methodFromJar(jar, cls, "release", "()V");
            MethodNode pHdrRel = method(distJava, cls, "release", "()V");
            failed += check("W25 " + hdrKinds[i] + ".release：vanilla 全序 reset→getstatic " + hdrPools[i]
                            + "→aload_0→offer→pop；手術後 offer 改道 x1、原呼叫歸零、真指令不變",
                    matchOpcodeSeq(vHdrRel, new int[]{Opcodes.ALOAD, Opcodes.INVOKEVIRTUAL, Opcodes.GETSTATIC,
                            Opcodes.ALOAD, Opcodes.INVOKEVIRTUAL, Opcodes.POP, Opcodes.RETURN})
                    && countFieldReads(vHdrRel, bhCls, hdrPools[i]) == 1
                    && countExactCalls(vHdrRel, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 1
                    && countExactCalls(pHdrRel, Opcodes.INVOKESTATIC, ioPool, "offer", hObjBoolDesc) == 1
                    && countExactCalls(pHdrRel, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 0
                    && realInsnCount(pHdrRel) == realInsnCount(vHdrRel));
            // 全 jar 池欄位讀取普查：getHeader＋release＋debug_print.size 各 1＝3；多出來的就是
            // TIS 新增的共用池消費者（會與私有池不一致），建置紅提醒重評
            failed += check("W25 全 jar " + hdrPools[i] + " getstatic 普查=3（getHeader/release/debug_print）",
                    jarWideFieldReadCensus(jar, Opcodes.GETSTATIC, bhCls, hdrPools[i]) == 3);
        }
        String bbStartDesc = "(Ljava/nio/ByteBuffer;L" + bbCls + "$Mode;)L" + bbCls + ";";
        String bbEndDesc = "(Ljava/nio/ByteBuffer;L" + bbCls + ";)V";
        ClassNode vBb = classNodeFromJar(jar, bbCls);
        ClassNode pBb = classNode(distJava, bbCls);
        MethodNode vBbStart = methodFromJar(jar, bbCls, "Start", bbStartDesc);
        MethodNode vBbEnd = methodFromJar(jar, bbCls, "End", bbEndDesc);
        MethodNode pBbStart = method(distJava, bbCls, "Start", bbStartDesc);
        MethodNode pBbEnd = method(distJava, bbCls, "End", bbEndDesc);
        failed += check("W25 vanilla 前提：ByteBlock.Start poll=1、End contains=1+offer=1；class-wide CLD poll/offer/contains 恰 1/1/1；全 jar pool_data_block getstatic=3",
                countExactCalls(vBbStart, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 1
                && countExactCalls(vBbEnd, Opcodes.INVOKEVIRTUAL, cld, "contains", objBoolDesc) == 1
                && countExactCalls(vBbEnd, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 1
                && classWideCalls(vBb, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 1
                && classWideCalls(vBb, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 1
                && classWideCalls(vBb, Opcodes.INVOKEVIRTUAL, cld, "contains", objBoolDesc) == 1
                && jarWideFieldReadCensus(jar, Opcodes.GETSTATIC, bbCls, "pool_data_block") == 3);
        failed += check("W25 手術後：ByteBlock Start 改道 x1、End 改道 x2、class-wide 原 CLD 呼叫歸零、真指令不變",
                countExactCalls(pBbStart, Opcodes.INVOKESTATIC, ioPool, "poll", hPollDesc) == 1
                && countExactCalls(pBbEnd, Opcodes.INVOKESTATIC, ioPool, "contains", hObjBoolDesc) == 1
                && countExactCalls(pBbEnd, Opcodes.INVOKESTATIC, ioPool, "offer", hObjBoolDesc) == 1
                && classWideCalls(pBb, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 0
                && classWideCalls(pBb, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 0
                && classWideCalls(pBb, Opcodes.INVOKEVIRTUAL, cld, "contains", objBoolDesc) == 0
                && realInsnCount(pBbStart) == realInsnCount(vBbStart)
                && realInsnCount(pBbEnd) == realInsnCount(vBbEnd));
        // helper 契約：三個改道目標各恰一處委派 vanilla（off／分槽溢位路徑）、熱路徑零 NEW、零 DebugLog
        MethodNode gPoll = method(distJava, ioPool, "poll", hPollDesc);
        MethodNode gOffer = method(distJava, ioPool, "offer", hObjBoolDesc);
        MethodNode gContains = method(distJava, ioPool, "contains", hObjBoolDesc);
        failed += check("W25 helper 契約：poll/offer/contains 各委派 CLD 恰 1、零 NEW、零 DebugLog",
                countExactCalls(gPoll, Opcodes.INVOKEVIRTUAL, cld, "poll", pollDesc) == 1
                && countExactCalls(gOffer, Opcodes.INVOKEVIRTUAL, cld, "offer", objBoolDesc) == 1
                && countExactCalls(gContains, Opcodes.INVOKEVIRTUAL, cld, "contains", objBoolDesc) == 1
                && countOpcode(gPoll, Opcodes.NEW) + countOpcode(gOffer, Opcodes.NEW) + countOpcode(gContains, Opcodes.NEW) == 0
                && countCallsToOwner(gPoll, "zombie/debug/DebugLog") + countCallsToOwner(gOffer, "zombie/debug/DebugLog")
                        + countCallsToOwner(gContains, "zombie/debug/DebugLog") == 0);

        // 42.21.0 官方已修：ACKWasReceived 迴圈改 `i < size`（offset 15 if_icmpge），W27 兩條斷言隨 patch 退役。

        // W29：接收入口整包驗證；依賴的上游協定一變就重驗，不猜新格式。
        String animalIngress = "zombie/mdc/AnimalUpdateGuard";
        String netDataDesc = "(Lzombie/network/ZomboidNetData;)V";
        String ingressDesc = "(L" + packetTypeCls + ";" + dispatchDesc.substring(1);
        MethodNode vNetData = methodFromJar(jar, gsCls, "mainLoopDealWithNetData", netDataDesc);
        MethodNode pNetData = method(distJava, gsCls, "mainLoopDealWithNetData", netDataDesc);
        failed += check("W29 原版入口：全 jar 恰一個 onServerPacket，位於 GameServer 網路處理方法",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, packetTypeCls, "onServerPacket", dispatchDesc) == 1
                && countExactCalls(vNetData, Opcodes.INVOKEVIRTUAL, packetTypeCls, "onServerPacket", dispatchDesc) == 1);
        failed += check("W29 改道：單一接收呼叫替換；其他指令、frames、例外處理與封包回收完全保留",
                countExactCalls(pNetData, Opcodes.INVOKESTATIC, animalIngress, "onServerPacket", ingressDesc) == 1
                && countExactCalls(pNetData, Opcodes.INVOKEVIRTUAL, packetTypeCls, "onServerPacket", dispatchDesc) == 0
                && methodText(vNetData).replace("INVOKEVIRTUAL " + packetTypeCls + ".onServerPacket " + dispatchDesc,
                        "INVOKESTATIC " + animalIngress + ".onServerPacket " + ingressDesc).equals(methodText(pNetData)));
        MethodNode gIngress = method(distJava, animalIngress, "onServerPacket", ingressDesc);
        failed += check("W29 正常委派：原 onServerPacket 恰一次、不捕獲其例外、入口零配置且不自行踢人",
                countExactCalls(gIngress, Opcodes.INVOKEVIRTUAL, packetTypeCls, "onServerPacket", dispatchDesc) == 1
                && gIngress.tryCatchBlocks.isEmpty()
                && countOpcode(gIngress, Opcodes.NEW) == 0
                && countCalls(gIngress, "zombie/core/raknet/UdpConnection", "forceDisconnect") == 0);
        // 固定共用 wire 實作及兩個側別宣告；TIS 修改時人工判定是否撤刀或更新契約。
        // 指紋取去 debug（行號／區域變數／SourceFile）的整類文字：含 @PacketSetting、欄位與全部方法，
        // 只因上游插碼造成的行號位移不再誤報。42.21 對版：AnimalUpdatePacket 只差 client 分支的
        // setSquare(null)，上行 wire 與伺服器 parse 逐指令未變（docs/patches.md 2aq）。42.22.2 對版：只差 parse 多一項原版
        // 權限前提（下一條）與 client 分支 Prediction.z 改成 float；上行 wire 與其餘解析逐指令未變，W29 的形狀檢查照舊成立。
        // 42.23.0-RC2 對版：AnimalUpdatePacket 僅 InnerClasses 的 IsoHutch$NestBox 加上 static final，所有方法與欄位零變更。
        String[][] animalProtocol = {
            {"zombie/network/packets/character/AnimalUpdatePacket", "ea45271183323df9861cc9e81de59fa16dee3cf34cf4471ef85a44110dbea46c"},
            {"zombie/network/packets/character/AnimalUpdateReliablePacket", "1e4a0964828ef29a3cc76129f7d0e9cd3bd38ec2424e3848458b077d3af420af"},
            {"zombie/network/packets/character/AnimalUpdateUnreliablePacket", "4938c2a522682c53724cd30db5fb98b178dbffffa1bebf032c882889699deefe"},
        };
        for (String[] entry : animalProtocol) {
            failed += check("W29 上游協定及側別未漂移：" + entry[0],
                    sha256Hex(debuglessClassText(jar, entry[0])).equals(entry[1]));
            failed += check("W29 不覆寫動物同步協定類別：" + entry[0],
                    !Files.exists(distJava.resolve(entry[0] + ".class")));
        }
        // 42.22.2 原版自己補上的權限前提（W29 存在理由的一部分；細節同 2aq，不在公開檔描述）。
        // 紅＝原版又改了這段，重估 W29 要不要撤刀（docs/patches.md 2aq「42.22.2 對版」）。
        MethodNode w29Parse = methodFromJar(jar, "zombie/network/packets/character/AnimalUpdatePacket", "parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        failed += check("W29 原版前提（42.22.2）：AnimalUpdatePacket.parse 的權限前提在移除之前",
                countExactFields(w29Parse, Opcodes.GETSTATIC, "zombie/characters/Capability", "AnimalCheats",
                        "Lzombie/characters/Capability;") == 1
                && countExactCalls(w29Parse, Opcodes.INVOKEVIRTUAL, "zombie/characters/Role", "hasCapability",
                        "(Lzombie/characters/Capability;)Z") == 1
                && countExactCalls(w29Parse, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal", "remove", "()V") == 1
                && firstFieldIndex(w29Parse, Opcodes.GETSTATIC, "zombie/characters/Capability", "AnimalCheats",
                        "Lzombie/characters/Capability;")
                        < firstCallIndex(w29Parse, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal", "remove", "()V"));
        failed += check("W29 client 接收入口不改動",
                methodText(methodFromJar(jar, packetTypeCls, "onClientPacket", clientDispatchDesc))
                        .equals(methodText(method(distJava, packetTypeCls, "onClientPacket", clientDispatchDesc))));

        // W31：不只數命中；原方法、lambda body、側別與 decoder 漂移即要求重新驗證。
        // 指紋取去 debug 的 methodText（行號位移不算漂移；42.20.4 與 42.21 值相同）。
        // （W30 的 IsoCell 三條契約隨 W30 退役移除；processItems 的前提改由下方 W45 守門。）
        String[][] batchContracts = {
            {"zombie/network/GameServer", "transmitFishingData", "(IILgnu/trove/map/hash/TLongIntHashMap;Lgnu/trove/map/hash/TLongObjectHashMap;)V", "967b94d94daac05f9d641d6db44d4e1525636e9cf94c8495722ced523ae78c96"},
            {"zombie/network/GameServer", "lambda$transmitFishingData$0", "(Lzombie/core/network/ByteBufferWriter;J)Z", "d3590ace917c3ccaac257f757dd4053fd9eeb1fe0fdb1c7a3f085dcd36ba5c11"},
            {"zombie/network/GameServer", "lambda$transmitFishingData$1", "(Lzombie/core/network/ByteBufferWriter;JLzombie/iso/FishSchoolManager$ChumData;)Z", "56d9129cae1b88469fb451272015db02bdbda617d311decbd731e4e2db7bd1c4"},
            {"zombie/iso/FishSchoolManager", "updateSeed", "()V", "fe255e44ad29d16664f273b46b09ea392a3e2bc9e71e44083c2e432316065829"},
            {"zombie/iso/FishSchoolManager", "updateFishingData", "()V", "5ecdda31a5f3ba4666b080fc93ced5e1f33ec38d098691e93f4599e03ffece4a"},
            {"zombie/iso/FishSchoolManager", "receiveFishingData", "(Lzombie/core/network/ByteBufferReader;)V", "bc09f1e14dbd2710effe11f49f2a7536534fb670d48b28244df9a0dd879cefd1"}
        };
        for (String[] contract : batchContracts) {
            failed += check("W31 上游契約未漂移：" + contract[0] + "." + contract[1],
                    sha256Hex(debuglessMethodText(jar, contract[0], contract[1], contract[2])).equals(contract[3]));
        }
        failed += check("W31 ByteBufferWriter 維持 final，無自訂 writer 回呼改變批次資料",
                (classNodeFromJar(jar, "zombie/core/network/ByteBufferWriter").access & Opcodes.ACC_FINAL) != 0);
        String fishCls = "zombie/iso/FishSchoolManager";
        String fishHelper = "zombie/mdc/FishingDataBroadcast";
        String fishDesc = "(IILgnu/trove/map/hash/TLongIntHashMap;Lgnu/trove/map/hash/TLongObjectHashMap;)V";
        for (String caller : new String[]{"updateSeed", "updateFishingData"}) {
            MethodNode original = methodFromJar(jar, fishCls, caller, "()V");
            MethodNode patched = method(distJava, fishCls, caller, "()V");
            failed += check("W31 " + caller + " 唯一廣播改道，側別、更新順序與 frames 保留",
                    countExactCalls(original, Opcodes.INVOKESTATIC, gsCls, "transmitFishingData", fishDesc) == 1
                    && countExactCalls(patched, Opcodes.INVOKESTATIC, fishHelper, "transmitFishingData", fishDesc) == 1
                    && methodText(original).replace(
                            "INVOKESTATIC " + gsCls + ".transmitFishingData " + fishDesc,
                            "INVOKESTATIC " + fishHelper + ".transmitFishingData " + fishDesc).equals(methodText(patched)));
        }
        failed += check("W31 廣播入口全 jar 恰兩處，原方法保留供停用直通",
                jarWideCallsiteCensus(jar, Opcodes.INVOKESTATIC, gsCls, "transmitFishingData", fishDesc) == 2
                && methodText(methodFromJar(jar, gsCls, "transmitFishingData", fishDesc))
                        .equals(methodText(method(distJava, gsCls, "transmitFishingData", fishDesc))));
        for (MethodNode original : classNodeFromJar(jar, fishCls).methods) {
            if (original.name.equals("updateSeed") || original.name.equals("updateFishingData")) continue;
            failed += check("W31 非目標方法不變：" + original.name + original.desc,
                    methodText(original).equals(methodText(method(distJava, fishCls, original.name, original.desc))));
        }

        // W32：動物離線補算觀測。doMeta 兩個 callsite 同形改道；vanilla 以 zone.hourLastSeen 推算時數的
        // 事實一併釘住（TIS 改用動物自身時間戳時此條紅＝重估本刀）。42.22.2 起 fromWorker 不再呼叫 updateStatsAway
        // （畜牧區內的設 fromMeta 等 doMeta），chunk 路徑改掛 getAdvancedAnimator／OnAnimDataChanged（見下方 W32 fromWorker 檢查）。
        String awayMainCls = "zombie/characters/animals/AnimalManagerMain";
        String awayHelper = "zombie/mdc/AnimalAwayProbe";
        String awayDesc = "(Lzombie/characters/animals/IsoAnimal;I)V";
        MethodNode vFromWorker = methodFromJar(jar, awayMainCls, "fromWorker", "(Ljava/util/ArrayList;)V");
        MethodNode pFromWorker = method(distJava, awayMainCls, "fromWorker", "(Ljava/util/ArrayList;)V");
        failed += check("W32 updateStatsAway 全 jar 恰兩個呼叫點（doMeta 2；42.22.2 fromWorker 不再補算）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal",
                        "updateStatsAway", "(I)V") == 2
                && countExactCalls(vFromWorker, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal",
                        "updateStatsAway", "(I)V") == 0);
        String zoneCls = "zombie/iso/areas/DesignationZoneAnimal";
        MethodNode vMeta = methodFromJar(jar, zoneCls, "doMeta", "(I)V");
        MethodNode pMeta = method(distJava, zoneCls, "doMeta", "(I)V");
        failed += check("W32 doMeta 兩處改道、原 updateStatsAway 呼叫歸零",
                countExactCalls(pMeta, Opcodes.INVOKESTATIC, awayHelper, "updateStatsAwayZone", awayDesc) == 2
                && countExactCalls(pMeta, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal",
                        "updateStatsAway", "(I)V") == 0);
        // W42：存在理由＝vanilla 只在 unloaded()／存檔載入／補算迴圈寫動物時鐘，活著的每小時不刷新
        // （AnimalData 全 class 零寫入）；update() 內唯一 hourGrow 同形改道。
        String animalDataCls = "zombie/characters/animals/datas/AnimalData";
        int clockWrites = 0;
        for (MethodNode m : classNodeFromJar(jar, animalDataCls).methods) {
            clockWrites += countExactFields(m, Opcodes.PUTFIELD, "zombie/characters/animals/IsoAnimal",
                    "timeSinceLastUpdate", "J");
        }
        MethodNode vDataUpdate = methodFromJar(jar, animalDataCls, "update", "()V");
        failed += check("W42 vanilla AnimalData 不寫動物時鐘，update 內 hourGrow 恰 1",
                clockWrites == 0
                && countExactCalls(vDataUpdate, Opcodes.INVOKEVIRTUAL, animalDataCls, "hourGrow", "(Z)V") == 1);
        failed += check("W42 AnimalData.update 唯一 hourGrow 同形改道，其餘指令與 frames 保留",
                methodText(vDataUpdate).replace("INVOKEVIRTUAL " + animalDataCls + ".hourGrow (Z)V",
                        "INVOKESTATIC " + awayHelper + ".liveHourGrow (L" + animalDataCls + ";Z)V")
                        .equals(methodText(method(distJava, animalDataCls, "update", "()V"))));
        // ---- W72 雞舍內動物產蛋不搜尋畜牧區雞舍（docs/patches.md 2cg）----
        // 等價依據：checkEggs 第 1 個 getRegionHutch 後的 IFNULL、第 2 個之後 isDoorClosed 的 IFNE、讀 parent.hutch 的 IFNONNULL
        // 三個跳轉同一個目標（addEgg(false) 那段），所以 parent.hutch != null 時搜尋結果不影響走向；搜尋一路沒有欄位寫入、
        // 只呼叫清單與字串方法，略過不改任何狀態。任一條紅＝TIS 改了流程或搜尋，先重估再談，不改斷言。
        String w72Data = "zombie/characters/animals/datas/AnimalData";
        String w72Animal = "zombie/characters/animals/IsoAnimal";
        String w72HutchCls = "zombie/iso/objects/IsoHutch";
        String w72Zone = "zombie/iso/areas/DesignationZoneAnimal";
        String w72Helper = "zombie/mdc/HutchEggRegion";
        String w72Desc = "(Lzombie/util/PZCalendar;Z)V";
        String w72Region = "()L" + w72HutchCls + ";";
        MethodNode w72Vanilla = methodFromJar(jar, w72Data, "checkEggs", w72Desc);
        List<AbstractInsnNode> w72Sites = new ArrayList<>();
        for (AbstractInsnNode in : w72Vanilla.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w72Data, "getRegionHutch", w72Region)) {
                w72Sites.add(in);
            }
        }
        LabelNode w72Target = null;
        boolean w72SameTarget = false;
        if (w72Sites.size() == 4) {
            AbstractInsnNode a = nextReal(w72Sites.get(0));
            AbstractInsnNode door = nextReal(w72Sites.get(1));
            AbstractInsnNode b = door == null ? null : nextReal(door);
            AbstractInsnNode load = b == null ? null : nextReal(b);
            AbstractInsnNode parentGet = load == null ? null : nextReal(load);
            AbstractInsnNode hutchGet = parentGet == null ? null : nextReal(parentGet);
            AbstractInsnNode c = hutchGet == null ? null : nextReal(hutchGet);
            if (a instanceof JumpInsnNode ja && ja.getOpcode() == Opcodes.IFNULL
                    && isCall(door, Opcodes.INVOKEVIRTUAL, w72HutchCls, "isDoorClosed", "()Z")
                    && b instanceof JumpInsnNode jb && jb.getOpcode() == Opcodes.IFNE
                    && load instanceof VarInsnNode lv && lv.getOpcode() == Opcodes.ALOAD && lv.var == 0
                    && parentGet instanceof FieldInsnNode pf && pf.getOpcode() == Opcodes.GETFIELD
                    && pf.owner.equals(w72Data) && pf.name.equals("parent")
                    && hutchGet instanceof FieldInsnNode hf && hf.getOpcode() == Opcodes.GETFIELD
                    && hf.owner.equals(w72Animal) && hf.name.equals("hutch")
                    && c instanceof JumpInsnNode jc && jc.getOpcode() == Opcodes.IFNONNULL
                    && ja.label == jb.label && jb.label == jc.label
                    && w72Vanilla.instructions.indexOf(jc) < w72Vanilla.instructions.indexOf(w72Sites.get(2))) {
                w72Target = ja.label;
                AbstractInsnNode t0 = nextReal(w72Target);
                AbstractInsnNode t1 = t0 == null ? null : nextReal(t0);
                AbstractInsnNode t2 = t1 == null ? null : nextReal(t1);
                AbstractInsnNode t3 = t2 == null ? null : nextReal(t2);
                w72SameTarget = t0 instanceof VarInsnNode v0 && v0.getOpcode() == Opcodes.ALOAD && v0.var == 0
                        && t1 instanceof FieldInsnNode f1 && f1.name.equals("parent")
                        && t2 != null && t2.getOpcode() == Opcodes.ICONST_0
                        && isCall(t3, Opcodes.INVOKEVIRTUAL, w72Animal, "addEgg", "(Z)Z");
            }
        }
        failed += check("W72 vanilla 前提：checkEggs 恰 4 個 getRegionHutch；第 1 個後 IFNULL、第 2 個後 isDoorClosed 的 IFNE、"
                        + "讀 parent.hutch 的 IFNONNULL 跳同一個目標（addEgg(false)），且第 3、4 個在 IFNONNULL 之後",
                w72Sites.size() == 4 && w72SameTarget);
        String[][] w72Pure = {
                {w72Data, "getRegionHutch", w72Region},
                {w72Zone, "getHutchsConnected", "()Ljava/util/ArrayList;"},
                {w72Zone, "getAllDZones", "(Ljava/util/ArrayList;L" + w72Zone + ";L" + w72Zone + ";)Ljava/util/ArrayList;"},
                {w72Zone, "getZone", "(III)L" + w72Zone + ";"},
                {w72Animal, "getConnectedDZone", "()Ljava/util/ArrayList;"},
                {w72HutchCls, "isDoorClosed", "()Z"}};
        Set<String> w72Allowed = Set.of("java/util/ArrayList.<init>", "java/util/ArrayList.size", "java/util/ArrayList.get",
                "java/util/ArrayList.isEmpty", "java/util/ArrayList.add", "java/util/ArrayList.addAll",
                "java/util/ArrayList.contains", "java/util/ArrayList.clear", "java/lang/String.equals",
                w72Animal + ".getConnectedDZone", w72Zone + ".getHutchsConnected", w72Zone + ".getAllDZones",
                w72Zone + ".getZone");
        List<String> w72Impure = new ArrayList<>();
        for (String[] p : w72Pure) {
            for (AbstractInsnNode in : methodFromJar(jar, p[0], p[1], p[2]).instructions) {
                int op = in.getOpcode();
                if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC || op == Opcodes.INVOKEDYNAMIC
                        || op == Opcodes.INVOKEINTERFACE
                        || in instanceof MethodInsnNode mi && !w72Allowed.contains(mi.owner + "." + mi.name)) {
                    w72Impure.add(p[1] + ":" + op);
                }
            }
        }
        failed += check("W72 vanilla 前提：getRegionHutch→getHutchsConnected→getAllDZones→getZone、getConnectedDZone、"
                        + "isDoorClosed 沒有欄位寫入，只呼叫清單與 String.equals（" + w72Impure + "）",
                w72Impure.isEmpty());
        failed += check("W72 手術後：checkEggs 4 個 getRegionHutch 同形改道 HutchEggRegion.regionHutch，其餘指令與 frames 保留",
                methodText(w72Vanilla).replace("INVOKEVIRTUAL " + w72Data + ".getRegionHutch " + w72Region,
                        "INVOKESTATIC " + w72Helper + ".regionHutch (L" + w72Data + ";)L" + w72HutchCls + ";")
                        .equals(methodText(method(distJava, w72Data, "checkEggs", w72Desc))));
        MethodNode w72HelperMethod = method(distJava, w72Helper, "regionHutch", "(L" + w72Data + ";)L" + w72HutchCls + ";");
        failed += check("W72 helper 契約：regionHutch 只讀 AnimalData.parent 與 IsoAnimal.hutch、沒有 PUTFIELD、委派原版 getRegionHutch",
                countExactFields(w72HelperMethod, Opcodes.GETFIELD, w72Animal, "hutch", "L" + w72HutchCls + ";") == 1
                        && countFieldTouchesOfOwner(w72HelperMethod, w72Animal) == 1
                        && countFieldTouchesOfOwner(w72HelperMethod, w72Data) == 1
                        && java.util.stream.StreamSupport.stream(w72HelperMethod.instructions.spliterator(), false)
                                .noneMatch(in -> in.getOpcode() == Opcodes.PUTFIELD)
                        && countExactCalls(w72HelperMethod, Opcodes.INVOKEVIRTUAL, w72Data, "getRegionHutch", w72Region) >= 1);
        // W38 已於 42.23.0-RC2 退役（官方已修：doMeta 移除幼體外層重複迴圈，只走一輪成體、一輪幼體）
        // W39：OnDeath 頭部帳本（純觀測）。
        MethodNode vOnDeath = methodFromJar(jar, "zombie/characters/animals/IsoAnimal", "OnDeath", "()V");
        MethodNode pOnDeath = method(distJava, "zombie/characters/animals/IsoAnimal", "OnDeath", "()V");
        failed += check("W39 OnDeath 頭部 aload_0→AnimalDeathLedger.onDeath、真指令恰 +2",
                headCallSlotsOk(pOnDeath, "zombie/mdc/AnimalDeathLedger", "onDeath",
                        "(Lzombie/characters/animals/IsoAnimal;)V", 0)
                && realInsnCount(pOnDeath) == realInsnCount(vOnDeath) + 2);
        failed += checkAnimalCatchUpAndHookSave(jar, distJava);
        failed += checkCatchUpDefer(jar, distJava);
        // W40：存在理由＝原版 ProcessItems 對 processItems.get(n) 不做 null 檢查（TIS 補檢查時會紅＝撤刀）。
        String isoCellCls = "zombie/iso/IsoCell";
        String piGuard = "zombie/mdc/ProcessItemsGuard";
        MethodNode vProcessItems = methodFromJar(jar, isoCellCls, "ProcessItems", "(Ljava/util/Iterator;)V");
        int nullChecks = 0;
        for (AbstractInsnNode in : vProcessItems.instructions) {
            if (in.getOpcode() == Opcodes.IFNULL || in.getOpcode() == Opcodes.IFNONNULL) nullChecks++;
        }
        failed += check("W40 vanilla ProcessItems 無 null 檢查，InventoryItem.update／finishupdate 各恰 1",
                nullChecks == 0
                && countExactCalls(vProcessItems, Opcodes.INVOKEVIRTUAL, "zombie/inventory/InventoryItem", "update", "()V") == 1
                && countExactCalls(vProcessItems, Opcodes.INVOKEVIRTUAL, "zombie/inventory/InventoryItem", "finishupdate", "()Z") == 1);
        MethodNode pProcessItems = method(distJava, isoCellCls, "ProcessItems", "(Ljava/util/Iterator;)V");
        String cellDesc = "(L" + isoCellCls + ";)V";
        failed += check("W40／W41 ProcessItems 兩處 1:1 改道、頭部 beginPass、唯一 RETURN 前 endPass、真指令恰 +4",
                countExactCalls(pProcessItems, Opcodes.INVOKESTATIC, piGuard, "update", "(Lzombie/inventory/InventoryItem;)V") == 1
                && countExactCalls(pProcessItems, Opcodes.INVOKESTATIC, piGuard, "finishupdate", "(Lzombie/inventory/InventoryItem;)Z") == 1
                && countExactCalls(pProcessItems, Opcodes.INVOKEVIRTUAL, "zombie/inventory/InventoryItem", "update", "()V") == 0
                && countExactCalls(pProcessItems, Opcodes.INVOKEVIRTUAL, "zombie/inventory/InventoryItem", "finishupdate", "()Z") == 0
                && headCallSlotsOk(pProcessItems, piGuard, "beginPass", cellDesc, 0)
                && tailCallOk(pProcessItems, piGuard, "endPass", cellDesc)
                && realInsnCount(pProcessItems) == realInsnCount(vProcessItems) + 4);
        String[][] piWriters = {
                {"addToProcessItems", "(Lzombie/inventory/InventoryItem;)V", "touchAdd", cellDesc},
                {"addToProcessItems", "(Ljava/util/ArrayList;)V", "touchAddAll",
                        "(L" + isoCellCls + ";Ljava/util/ArrayList;)V"},
                {"addToProcessItemsRemove", "(Lzombie/inventory/InventoryItem;)V", "touch", cellDesc},
                {"addToProcessItemsRemove", "(Ljava/util/ArrayList;)V", "touch", cellDesc}};
        java.util.Set<String> piTargets = new java.util.HashSet<>();
        piTargets.add("ProcessItems(Ljava/util/Iterator;)V");
        piTargets.add("<init>(II)V");   // W45 FieldPutWrap；形狀由下方 W45 守門鎖住
        // W73：ProcessIsoObject 與兩個 addToProcessIsoObject* 的形狀由下方 W73 守門（checkIsoObjectGate）鎖住。
        piTargets.add("ProcessIsoObject()V");
        piTargets.add("addToProcessIsoObject(Lzombie/iso/IsoObject;)V");
        piTargets.add("addToProcessIsoObjectRemove(Lzombie/iso/IsoObject;)V");
        // W92：ProcessObjects 的 Set.iterator 改道由 checkAnimalCuts 鎖住。
        piTargets.add("ProcessObjects(Ljava/util/Iterator;)V");
        for (String[] w : piWriters) {
            piTargets.add(w[0] + w[1]);
            MethodNode vW = methodFromJar(jar, isoCellCls, w[0], w[1]);
            MethodNode pW = method(distJava, isoCellCls, w[0], w[1]);
            int[] slots = w[2].equals("touchAddAll") ? new int[]{0, 1} : new int[]{0};
            failed += check("W40 " + w[0] + w[1] + " 頭部 " + w[2] + "、真指令恰 +" + (slots.length + 1),
                    headCallSlotsOk(pW, piGuard, w[2], w[3], slots)
                    && realInsnCount(pW) == realInsnCount(vW) + slots.length + 1);
        }
        int piUntouchedDiffs = 0;
        for (MethodNode original : classNodeFromJar(jar, isoCellCls).methods) {
            if (piTargets.contains(original.name + original.desc)) continue;
            if (!methodText(original).equals(methodText(method(distJava, isoCellCls, original.name, original.desc)))) piUntouchedDiffs++;
        }
        failed += check("W40 IsoCell 其餘方法逐指令不變", piUntouchedDiffs == 0);
        // W45：processItems 身分索引（docs/patches.md 2bh）。存在理由：原版 addToProcessItems 兩個多載各恰 1 個
        // ArrayList.contains（線性）、IsoCell 沒有 processItems 的伴生集合、ProcessRemoveItems 不先檢查 isEmpty 就
        // removeAll——TIS 補上伴生 Set（如同 processIsoObjectSet）時這幾條會紅＝撤刀。
        String piIndex = "zombie/mdc/ProcessItemsIndex";
        String listDesc = "Ljava/util/ArrayList;";
        ClassNode vCellNode = classNodeFromJar(jar, isoCellCls);
        org.objectweb.asm.tree.FieldNode piField = null;
        int piCompanions = 0;
        for (org.objectweb.asm.tree.FieldNode f : vCellNode.fields) {
            if (f.name.equals("processItems")) {
                piField = f;
            } else if (f.name.startsWith("processItems") && !f.name.equals("processItemsRemove")) {
                piCompanions++;
            }
        }
        int privateFinal = Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL;
        failed += check("W45 原版 processItems 為 private final ArrayList，且無伴生索引欄位",
                piField != null && piField.desc.equals(listDesc)
                && (piField.access & privateFinal) == privateFinal && piCompanions == 0);
        // 42.23：addToProcessItems(ArrayList) 改為逐筆委派給 addToProcessItems(InventoryItem)（該多載仍做線性 ArrayList.contains）
        failed += check("W45 原版 addToProcessItems(InventoryItem) 恰 1 個線性 ArrayList.contains，ArrayList 多載委派給它",
                countExactCalls(methodFromJar(jar, isoCellCls, "addToProcessItems", "(Lzombie/inventory/InventoryItem;)V"),
                        Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "contains", "(Ljava/lang/Object;)Z") == 1
                && countExactCalls(methodFromJar(jar, isoCellCls, "addToProcessItems", "(Ljava/util/ArrayList;)V"),
                        Opcodes.INVOKEVIRTUAL, isoCellCls, "addToProcessItems", "(Lzombie/inventory/InventoryItem;)V") == 1);
        MethodNode vRemoveItems = methodFromJar(jar, isoCellCls, "ProcessRemoveItems", "(Ljava/util/Iterator;)V");
        failed += check("W45 原版 ProcessRemoveItems 不檢查 isEmpty 就對兩份清單 removeAll（每幀全掃）",
                countExactCalls(vRemoveItems, Opcodes.INVOKEINTERFACE, "java/util/Set", "isEmpty", "()Z") == 0
                && countExactCalls(vRemoveItems, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "removeAll",
                        "(Ljava/util/Collection;)Z") == 2);
        int piInnerGets = 0;
        for (MethodNode m : vCellNode.methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD
                        && fi.owner.equals(isoCellCls) && fi.name.equals("processItems")) {
                    piInnerGets++;
                }
            }
        }
        failed += check("W45 全 jar processItems 欄位：PUTFIELD 恰 1、GETFIELD 全在 IsoCell 內（其他類別只能經 getter 拿到同一個清單物件）",
                jarWideFieldReadCensus(jar, Opcodes.PUTFIELD, isoCellCls, "processItems") == 1
                && jarWideFieldReadCensus(jar, Opcodes.GETFIELD, isoCellCls, "processItems") == piInnerGets);
        MethodNode vCellInit = methodFromJar(jar, isoCellCls, "<init>", "(II)V");
        MethodNode pCellInit = method(distJava, isoCellCls, "<init>", "(II)V");
        String wrapDesc = "(" + listDesc + ")" + listDesc;
        String setDesc = "Ljava/util/Set;";
        String objWrapDesc = "(" + setDesc + ")" + setDesc;
        failed += check("W45／W47 建構子唯一 PUTFIELD processItems／objectList：原版前為 new ArrayList()／new HashSet()，"
                        + "手術後其間各緊接 wrap、真指令恰 +2、移除兩個 wrap 後逐字不變",
                countFieldTouches(vCellInit, isoCellCls, "processItems") == 1
                && countFieldTouches(vCellInit, isoCellCls, "objectList") == 1
                && putWrapOk(vCellInit, pCellInit, isoCellCls, "processItems", "java/util/ArrayList", piIndex, "wrap", wrapDesc)
                && putWrapOk(vCellInit, pCellInit, isoCellCls, "objectList", "java/util/HashSet",
                        "zombie/mdc/AnimalLosIndex", "wrapObjectList", objWrapDesc)
                && wrapsStripToVanilla(vCellInit, pCellInit, new String[][]{{piIndex, "wrap", wrapDesc},
                        {"zombie/mdc/AnimalLosIndex", "wrapObjectList", objWrapDesc}})
                && realInsnCount(pCellInit) == realInsnCount(vCellInit) + 2);
        failed += check("W47 全 jar objectList 欄位：PUTFIELD 恰 1（包裝後的集合就是唯一一份）",
                jarWideFieldReadCensus(jar, Opcodes.PUTFIELD, isoCellCls, "objectList") == 1);
        failed += check("W45 守門負對照：NEW 與 PUTFIELD 間有合流點（部分路徑沿用既有清單）時拒絕",
                !putWrapOk(mergeShape(null, null, null), mergeShape(piIndex, "wrap", wrapDesc),
                        "T", "f", "java/util/ArrayList", piIndex, "wrap", wrapDesc));
        failed += checkInventoryItemIdentity(jar);

        // W46：VehicleCollide 歸還後強制重送授權（docs/patches.md 2bi）。存在理由（TIS 修好即紅＝撤刀）：
        // shouldSend 只在授權與該連線快取不同時才帶 8192；processServer 只改車輛授權、不碰任何連線快取；
        // client 撞車時在本機自設 LocalCollide（不等伺服器）。
        String svsCls = "zombie/vehicles/BaseVehicle$ServerVehicleState";
        String vcpCls = "zombie/network/packets/vehicle/VehicleCollidePacket";
        String vcrCls = "zombie/network/packets/vehicle/MdcVehicleCollideResync";
        String vcpDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        MethodNode vShouldSend = methodFromJar(jar, svsCls, "shouldSend", "(Lzombie/vehicles/BaseVehicle;)Z");
        MethodNode vVcProcess = methodFromJar(jar, vcpCls, "processServer", vcpDesc);
        MethodNode vClientCollide = methodFromJar(jar, "zombie/vehicles/BaseVehicle",
                "authorizationClientCollide", "(Lzombie/characters/IsoPlayer;)V");
        failed += check("W46 原版：shouldSend 以連線快取 netPlayerId 比對才帶 8192；processServer 只呼叫 authorizationServerCollide、不碰連線快取；client 本機自設 LocalCollide",
                countExactFields(vShouldSend, Opcodes.GETFIELD, svsCls, "netPlayerId", "S") == 1
                && methodText(vShouldSend).contains("SIPUSH 8192")
                && countExactCalls(vVcProcess, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle",
                        "authorizationServerCollide", "(SZ)V") == 1
                && !methodText(vVcProcess).contains("ServerVehicleState")
                && !methodText(vVcProcess).contains("vehicleStates")
                && methodText(vClientCollide).contains("GETSTATIC zombie/vehicles/BaseVehicle$Authorization.LocalCollide"));
        MethodNode pVcProcess = method(distJava, vcpCls, "processServer", vcpDesc);
        String vcrDesc = "(L" + vcpCls + ";Lzombie/core/raknet/UdpConnection;)V";
        failed += check("W46 手術後：processServer 頭部 aload_0／aload_2／invokestatic 全序、真指令恰 +3",
                headCallSlotsOk(pVcProcess, vcrCls, "onProcessServer", vcrDesc, 0, 2)
                && realInsnCount(pVcProcess) == realInsnCount(vVcProcess) + 3);
        MethodNode gVcr = method(distJava, vcrCls, "onProcessServer", vcrDesc);
        failed += check("W46 helper 契約：只改既有快取的 netPlayerId 恰 1 處、不經 getVehicleState 新建快取",
                countExactFields(gVcr, Opcodes.PUTFIELD, svsCls, "netPlayerId", "S") == 1
                && countExactCalls(gVcr, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/VehicleManager", "getVehicleState",
                        "(Lzombie/core/raknet/UdpConnection;Lzombie/vehicles/BaseVehicle;)L" + svsCls + ";") == 0);

        // W99：沒人開的車被客戶端搬動的觀測（docs/patches.md 2dg）。上游指紋（官方改了就紅＝重估）：helper 判讀依據的五個原版方法
        // 本體 SHA 鎖（VehiclePhysicsPacket.processServer、hasAuthorization 與 W89 的 IDLE_VEHICLE_LOCKED 重複，紅了兩刀都要重估）；
        // 另釘唯一的 setClientForce 在 hasAuthorization 與時間檢查之後、setX 之前（helper 靠它讀舊位置）。
        String uvwCls = "zombie/network/packets/vehicle/MdcUnseatedVehicleWatch";
        String vppCls = "zombie/network/packets/vehicle/VehiclePhysicsPacket";
        failed += shaLocks(jar, "W99", UNSEATED_VEHICLE_LOCKED);
        MethodNode vVpProcess = methodFromJar(jar, vppCls, "processServer", vcpDesc);
        String vVpText = methodText(vVpProcess);
        int iAuth = vVpText.indexOf("zombie/vehicles/BaseVehicle.hasAuthorization");
        int iTime = vVpText.indexOf("zombie/GameTime.getServerTimeMills");
        int iForce = vVpText.indexOf("zombie/vehicles/BaseVehicle.setClientForce");
        int iSetX = vVpText.indexOf("zombie/vehicles/BaseVehicle.setX");
        failed += check("W99 上游指紋：processServer 唯一的 setClientForce 在授權與時間檢查之後、setX 之前",
                countExactCalls(vVpProcess, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "setClientForce", "(F)V") == 1
                && countCalls(vVpProcess, "zombie/vehicles/BaseVehicle", "setX") == 1
                && iAuth >= 0 && iTime > iAuth && iForce > iTime && iSetX > iForce);
        MethodNode pVpProcess = method(distJava, vppCls, "processServer", vcpDesc);
        failed += check("W99 手術後：processServer 頭部 aload_0／aload_2→begin、setClientForce 改道恰 1、真指令恰 +3",
                headCallSlotsOk(pVpProcess, uvwCls, "begin", "(L" + vppCls + ";Lzombie/core/raknet/UdpConnection;)V", 0, 2)
                && countExactCalls(pVpProcess, Opcodes.INVOKESTATIC, uvwCls, "setClientForce", "(Lzombie/vehicles/BaseVehicle;F)V") == 1
                && countExactCalls(pVpProcess, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "setClientForce", "(F)V") == 0
                && realInsnCount(pVpProcess) == realInsnCount(vVpProcess) + 3);
        MethodNode gUvForce = method(distJava, uvwCls, "setClientForce", "(Lzombie/vehicles/BaseVehicle;F)V");
        failed += check("W99 helper 契約：setClientForce 恰呼叫原版一次；W46 helper 第一個呼叫是 onCollide 恰一次",
                countExactCalls(gUvForce, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "setClientForce", "(F)V") == 1
                && countExactCalls(gVcr, Opcodes.INVOKESTATIC, uvwCls, "onCollide", vcrDesc) == 1
                && methodText(gVcr).indexOf(uvwCls + ".onCollide") >= 0
                && methodText(gVcr).indexOf(uvwCls + ".onCollide") < methodText(gVcr).indexOf(vcrCls + ".ENABLED"));
        String uvwLog = logHandlerViolations(classNode(distJava, uvwCls));
        failed += check("W99 helper 契約：每個 DebugLog.log 都在 try 內、handler 恰為 RuntimeException＋LinkageError，沒有 Throwable／Error／catch-all" + uvwLog,
                uvwLog.isEmpty());
        // W99 擋兩種申請：W46 同一個 processServer 唯一的 authorizationServerCollide 同形改道；原版本體已由 UNSEATED_VEHICLE_LOCKED 鎖。
        String uvwAscDesc = "(Lzombie/vehicles/BaseVehicle;SZ)V";
        failed += check("W99 手術後：VehicleCollidePacket.processServer＝頭部 aload_0／aload_2／onProcessServer＋原版文字只把 authorizationServerCollide 換成 MdcUnseatedVehicleWatch 改道（恰 1、原呼叫 0）",
                countExactCalls(pVcProcess, Opcodes.INVOKESTATIC, uvwCls, "authorizationServerCollide", uvwAscDesc) == 1
                && countExactCalls(pVcProcess, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "authorizationServerCollide", "(SZ)V") == 0
                && methodText(pVcProcess).equals("    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + vcrCls + ".onProcessServer " + vcrDesc + "\n"
                        + methodText(vVcProcess).replace("INVOKEVIRTUAL zombie/vehicles/BaseVehicle.authorizationServerCollide (SZ)V",
                                "INVOKESTATIC " + uvwCls + ".authorizationServerCollide " + uvwAscDesc)));
        MethodNode gUvAsc = method(distJava, uvwCls, "authorizationServerCollide", uvwAscDesc);
        MethodNode gUvCollide = method(distJava, uvwCls, "onCollide", vcrDesc);
        failed += check("W99 helper 契約：改道方法呼叫原版 authorizationServerCollide 恰 2 處（通過照原樣、歸還改不指名）且都不在 try 內；onCollide 不呼叫原版",
                countExactCalls(gUvAsc, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "authorizationServerCollide", "(SZ)V") == 2
                && callsInTry(gUvAsc, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle", "authorizationServerCollide", "(SZ)V") == 0
                && countCalls(gUvCollide, "zombie/vehicles/BaseVehicle", "authorizationServerCollide") == 0);

        // W64：卡進地下的車交回伺服器時抬回地面（docs/patches.md 2ca）。存在理由（TIS 修好即紅＝撤刀）：
        // VehiclePhysicsPacket.processServer 把客戶端回報的高度直接寫進 setZ／jniTransform，不夾樓層；
        // 原版只有 BaseVehicle.load 以 PZMath.clamp 把存檔高度夾回樓層；伺服器授權交回 Server 都經 setNetPlayerAuthorization；
        // shouldSend 併入 vehicle.updateFlags（helper 以 Full 要求完整更新）。helper 的停放高度照 CarController 建構子。
        // 翻覆而且低於地板一層以上的車另外扶正：原版 load 照存檔旋轉放車，save 與完整更新從 jniTransform 取旋轉。
        String w64Veh = "zombie/vehicles/BaseVehicle";
        String w64AuthDesc = "(Lzombie/vehicles/BaseVehicle$Authorization;I)V";
        String w64Helper = "zombie/mdc/VehicleSinkRestore";
        String w64HelperDesc = "(Lzombie/vehicles/BaseVehicle;Lzombie/vehicles/BaseVehicle$Authorization;)V";
        MethodNode w64Physics = methodFromJar(jar, "zombie/network/packets/vehicle/VehiclePhysicsPacket", "processServer", vcpDesc);
        MethodNode w64Load = methodFromJar(jar, w64Veh, "load", "(Ljava/nio/ByteBuffer;IZ)V");
        MethodNode w64Car = methodFromJar(jar, "zombie/core/physics/CarController", "<init>", "(L" + w64Veh + ";)V");
        String w64Script = "zombie/scripting/objects/VehicleScript";
        failed += check("W64 vanilla 前提：VehiclePhysicsPacket.processServer 直接 setZ 客戶端高度、不夾樓層；只有 load 以 PZMath.clamp 夾回；"
                        + "CarController 停放高度讀模型偏移、輪子、重心與車身高",
                countExactCalls(w64Physics, Opcodes.INVOKEVIRTUAL, w64Veh, "setZ", "(F)F") == 1
                && countExactCalls(w64Physics, Opcodes.INVOKESTATIC, "zombie/core/math/PZMath", "clamp", "(FFF)F") == 0
                && countExactCalls(w64Load, Opcodes.INVOKESTATIC, "zombie/core/math/PZMath", "clamp", "(FFF)F") >= 1
                && countExactCalls(w64Car, Opcodes.INVOKEVIRTUAL, w64Script, "getModelOffset", "()Lorg/joml/Vector3f;") == 1
                && countExactCalls(w64Car, Opcodes.INVOKEVIRTUAL, w64Script, "getCenterOfMassOffset", "()Lorg/joml/Vector3f;") == 1
                && countExactCalls(w64Car, Opcodes.INVOKEVIRTUAL, w64Script, "getExtents", "()Lorg/joml/Vector3f;") == 1
                && countExactCalls(w64Car, Opcodes.INVOKEVIRTUAL, w64Script, "getWheel",
                        "(I)Lzombie/scripting/objects/VehicleScript$Wheel;") == 2);
        failed += check("W64 vanilla 前提：下車／換座（authorizationServerOnSeat）、碰撞歸還（authorizationServerCollide）、斷線（disconnectPlayer）"
                        + "都經 setNetPlayerAuthorization 交回；shouldSend 併入 vehicle.updateFlags",
                countExactCalls(methodFromJar(jar, w64Veh, "authorizationServerOnSeat", "(Lzombie/characters/IsoPlayer;Z)V"),
                        Opcodes.INVOKEVIRTUAL, w64Veh, "setNetPlayerAuthorization", w64AuthDesc) >= 1
                && countExactCalls(methodFromJar(jar, w64Veh, "authorizationServerCollide", "(SZ)V"),
                        Opcodes.INVOKEVIRTUAL, w64Veh, "setNetPlayerAuthorization", w64AuthDesc) >= 1
                && countExactCalls(methodFromJar(jar, "zombie/network/GameServer", "disconnectPlayer",
                        "(Lzombie/characters/IsoPlayer;Lzombie/network/IConnection;)V"),
                        Opcodes.INVOKEVIRTUAL, w64Veh, "setNetPlayerAuthorization", w64AuthDesc) == 1
                && countExactFields(vShouldSend, Opcodes.GETFIELD, w64Veh, "updateFlags", "S") == 1);
        MethodNode vW64Auth = methodFromJar(jar, w64Veh, "setNetPlayerAuthorization", w64AuthDesc);
        MethodNode pW64Auth = method(distJava, w64Veh, "setNetPlayerAuthorization", w64AuthDesc);
        failed += check("W64 手術後：setNetPlayerAuthorization 頭部 aload_0／aload_1／invokestatic 全序、真指令恰 +3",
                headCallSlotsOk(pW64Auth, w64Helper, "onSetAuthorization", w64HelperDesc, 0, 1)
                && realInsnCount(pW64Auth) == realInsnCount(vW64Auth) + 3);
        failed += check("W64 helper 契約：只在 BaseVehicle 上寫 updateFlags 一處（Full），不改授權欄位",
                countExactFields(method(distJava, w64Helper, "restore", "(L" + w64Veh + ";)Z"), Opcodes.PUTFIELD,
                        w64Veh, "updateFlags", "S") == 1
                && countFieldTouches(method(distJava, w64Helper, "restore", "(L" + w64Veh + ";)Z"), w64Veh,
                        "netPlayerAuthorization") == 0);
        String w64Xfrm = "zombie/core/physics/Transform";
        String w64GetWt = "(L" + w64Xfrm + ";)L" + w64Xfrm + ";";
        String w64GetRot = "(Lorg/joml/Quaternionf;)Lorg/joml/Quaternionf;";
        MethodNode w64Save = methodFromJar(jar, w64Veh, "save", "(Ljava/nio/ByteBuffer;Z)V");
        MethodNode w64Interp = methodFromJar(jar, "zombie/vehicles/VehicleInterpolationData", "set", "(L" + w64Veh + ";)V");
        MethodNode w64FullWrite = methodFromJar(jar, "zombie/network/packets/vehicle/VehicleFullUpdatePacket", "write",
                "(Lzombie/core/network/ByteBufferWriter;)V");
        failed += check("W64 vanilla 前提（扶正翻覆深陷的車）：load 照存檔旋轉放車、不呼叫 flipUpright；save 與 VehicleInterpolationData.set "
                        + "都從 getWorldTransform 取旋轉，VehicleFullUpdatePacket.write 經 save 送出（伺服器改 jniTransform 的旋轉會進存檔與完整更新）",
                countExactCalls(w64Load, Opcodes.INVOKEVIRTUAL, w64Xfrm, "setRotation", "(Lorg/joml/Quaternionf;)V") == 1
                && countExactCalls(w64Load, Opcodes.INVOKEVIRTUAL, w64Veh, "flipUpright", "()V") == 0
                && countExactCalls(w64Save, Opcodes.INVOKEVIRTUAL, w64Veh, "getWorldTransform", w64GetWt) == 1
                && countExactCalls(w64Save, Opcodes.INVOKEVIRTUAL, w64Xfrm, "getRotation", w64GetRot) == 1
                && countExactCalls(w64Interp, Opcodes.INVOKEVIRTUAL, w64Veh, "getWorldTransform", w64GetWt) == 1
                && countExactCalls(w64Interp, Opcodes.INVOKEVIRTUAL, w64Xfrm, "getRotation", w64GetRot) == 1
                && countExactCalls(w64FullWrite, Opcodes.INVOKEVIRTUAL, w64Veh, "save", "(Ljava/nio/ByteBuffer;)V") == 1);

        // W52：分割畫面與重生的名稱冒用守衛（docs/patches.md 2bp）。存在理由（TIS 修好即紅＝撤刀）：stage 1 唯一 getUTF
        // 的名稱存進 slot 4，兩個 setUserName 都直接拿它；parse 不比對連線登入名、不查帳號；receivePlayerConnect 把名稱參數
        // 設成 player.username；首次進場的 ConnectPacket 傳的是連線登入名（0 號改用登入名的依據）。
        String ccpCls = "zombie/network/packets/connection/ConnectCoopPacket";
        String ccgCls = "zombie/network/packets/connection/MdcCoopNameGuard";
        String bbrCls = "zombie/core/network/ByteBufferReader";
        String connItf = "zombie/network/IConnection";
        String swdCls = "zombie/network/ServerWorldDatabase";
        String ccpDesc = "(L" + bbrCls + ";L" + connItf + ";)V";
        String utfDesc = "()Ljava/lang/String;";
        MethodNode vCoopParse = methodFromJar(jar, ccpCls, "parse", ccpDesc);
        failed += check("W52 原版：parse 唯一 getUTF 存入 slot 4，兩個 setUserName 都直接載入它，slot 4 另外只有 stage 2 寫一次；"
                        + "不比對連線登入名、不查帳號",
                coopNameFlowOk(vCoopParse, bbrCls, connItf)
                && countExactCalls(vCoopParse, Opcodes.INVOKEINTERFACE, connItf, "getUserName", utfDesc) == 0
                && !methodText(vCoopParse).contains(swdCls));
        MethodNode vReceiveConnect = methodFromJar(jar, "zombie/network/GameServer", "receivePlayerConnect",
                "(L" + bbrCls + ";L" + connItf + ";Ljava/lang/String;)Z");
        AbstractInsnNode connectCall = null;
        for (AbstractInsnNode in : methodFromJar(jar, "zombie/network/packets/connection/ConnectPacket", "parse",
                ccpDesc).instructions) {
            if (in instanceof MethodInsnNode mi && mi.name.equals("receivePlayerConnect")) {
                connectCall = in;
            }
        }
        failed += check("W52 原版：receivePlayerConnect 把名稱參數設成 player.username；首次進場 ConnectPacket 傳連線登入名",
                putFieldFromLocal(vReceiveConnect, "zombie/characters/IsoPlayer", "username", 2)
                && connectCall != null && prevReal(connectCall) instanceof MethodInsnNode login
                && login.owner.equals(connItf) && login.name.equals("getUserName") && login.desc.equals(utfDesc));
        MethodNode pCoopParse = method(distJava, ccpCls, "parse", ccpDesc);
        String beginDesc = "(L" + ccpCls + ";L" + connItf + ";)V";
        String readDesc = "(L" + bbrCls + ";)Ljava/lang/String;";
        failed += check("W52 手術後：頭部 aload_0／aload_2／begin 全序、唯一 getUTF 改道 readName、四個 println 改道 LogLineGuard（W131），其餘指令與 frames 不變",
                headCallSlotsOk(pCoopParse, ccgCls, "begin", beginDesc, 0, 2)
                && methodText(pCoopParse).equals("    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + ccgCls + ".begin "
                        + beginDesc + "\n" + methodText(vCoopParse).replace(
                                "INVOKEVIRTUAL " + bbrCls + ".getUTF " + utfDesc,
                                "INVOKESTATIC " + ccgCls + ".readName " + readDesc).replace(
                                "INVOKEVIRTUAL zombie/debug/DebugType.println (Ljava/lang/String;[Ljava/lang/Object;)V",
                                "INVOKESTATIC zombie/mdc/LogLineGuard.println (Lzombie/debug/DebugType;Ljava/lang/String;[Ljava/lang/Object;)V"))
                && classRealInsnCount(classNode(distJava, ccpCls))
                        == classRealInsnCount(classNodeFromJar(jar, ccpCls)) + 3);
        ClassNode gCoop = classNode(distJava, ccgCls);
        MethodNode gReadName = method(distJava, ccgCls, "readName", readDesc);
        int coopDbCalls = 0;
        int coopNameWrites = 0;
        for (MethodNode m : gCoop.methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode mi) {
                    coopDbCalls += mi.owner.equals(swdCls) ? 1 : 0;
                    coopNameWrites += mi.name.equals("setUserName") ? 1 : 0;
                }
            }
        }
        failed += check("W52 helper 契約：readName 恰讀 1 次名稱且不在 try 內；資料庫只查 containsCaseinsensitiveUser；不寫任何名稱",
                countExactCalls(gReadName, Opcodes.INVOKEVIRTUAL, bbrCls, "getUTF", utfDesc) == 1
                && callsInsideTryRange(gReadName, Opcodes.INVOKEVIRTUAL, bbrCls, "getUTF", utfDesc) == 0
                && coopDbCalls == 1
                && classWideCalls(gCoop, Opcodes.INVOKEVIRTUAL, swdCls, "containsCaseinsensitiveUser",
                        "(Ljava/lang/String;)Z") == 1
                && coopNameWrites == 0);

        // W53：步行時縮小車輛相關範圍（docs/patches.md 2bq）。存在理由（TIS 改即紅＝重估）：sendVehicles 與
        // VehicleRequestPacket.processServer 各只有一個 isRelevantTo(FF)Z，前者決定送不送、後者判 false 就送
        // VehicleRemove；範圍是 relevantRange 的正方形（isRelevantTo 讀 relevantRange 兩次）。
        String vmCls = "zombie/vehicles/VehicleManager";
        String vrpCls = "zombie/network/packets/vehicle/VehicleRequestPacket";
        String relGateCls = "zombie/mdc/VehicleRelevancyGate";
        String w53Udp = "zombie/core/raknet/UdpConnection";
        String sendVehDesc = "(L" + w53Udp + ";)V";
        String vrpDesc = "(Lzombie/network/PacketTypes$PacketType;L" + w53Udp + ";)V";
        String isRelDesc = "(FF)Z";
        String gateDesc = "(L" + w53Udp + ";FF)Z";
        String isRelText = "INVOKEVIRTUAL " + w53Udp + ".isRelevantTo " + isRelDesc;
        MethodNode vSendVeh = methodFromJar(jar, vmCls, "sendVehicles", sendVehDesc);
        MethodNode vVrp = methodFromJar(jar, vrpCls, "processServer", vrpDesc);
        MethodInsnNode sendSite = null;
        MethodInsnNode keepSite = null;
        for (AbstractInsnNode in : vSendVeh.instructions) {
            if (in instanceof MethodInsnNode mi && mi.name.equals("isRelevantTo")) {
                sendSite = mi;
            }
        }
        for (AbstractInsnNode in : vVrp.instructions) {
            if (in instanceof MethodInsnNode mi && mi.name.equals("isRelevantTo")) {
                keepSite = mi;
            }
        }
        failed += check("W53 原版：sendVehicles 唯一 isRelevantTo（車 getX／getY 為參數）後接 IFEQ 跳過送出，方法內送 VehicleFullUpdate",
                countExactCalls(vSendVeh, Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 1
                && classWideCalls(classNodeFromJar(jar, vmCls), Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo",
                        isRelDesc) == 1
                && sendSite != null && nextReal(sendSite).getOpcode() == Opcodes.IFEQ
                && prevReal(sendSite) instanceof MethodInsnNode sendY && sendY.name.equals("getY")
                && sendY.owner.equals("zombie/vehicles/BaseVehicle")
                && methodText(vSendVeh).contains("GETSTATIC zombie/network/PacketTypes$PacketType.VehicleFullUpdate"));
        failed += check("W53 原版：processServer 唯一 isRelevantTo 在 16384 分支，false 才送 VehicleRemove",
                countExactCalls(vVrp, Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 1
                && classWideCalls(classNodeFromJar(jar, vrpCls), Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo",
                        isRelDesc) == 1
                && keepSite != null && nextReal(keepSite).getOpcode() == Opcodes.IFNE
                && nextReal(nextReal(keepSite)) instanceof VarInsnNode keepLoad && keepLoad.var == 2
                && nextReal(keepLoad) instanceof FieldInsnNode removeType && removeType.name.equals("VehicleRemove")
                && methodText(vVrp).contains("SIPUSH 16384"));
        failed += check("W53 原版：isRelevantTo 的半徑來自 relevantRange（兩軸各讀一次），不讀 chunkGridWidth",
                countExactFields(methodFromJar(jar, w53Udp, "isRelevantTo", isRelDesc), Opcodes.GETFIELD, w53Udp,
                        "relevantRange", "B") == 2
                && countExactFields(methodFromJar(jar, w53Udp, "isRelevantTo", isRelDesc), Opcodes.GETFIELD, w53Udp,
                        "chunkGridWidth", "I") == 0);
        MethodNode pSendVeh = method(distJava, vmCls, "sendVehicles", sendVehDesc);
        MethodNode pVrp = method(distJava, vrpCls, "processServer", vrpDesc);
        failed += check("W53 手術後：sendVehicles 唯一 isRelevantTo 改道 sendRelevant，其餘指令與 frames 不變；全 class 真指令數不變",
                methodText(pSendVeh).equals(methodText(vSendVeh).replace(isRelText,
                        "INVOKESTATIC " + relGateCls + ".sendRelevant " + gateDesc))
                && countExactCalls(pSendVeh, Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 0
                && realInsnCount(pSendVeh) == realInsnCount(vSendVeh)
                && classRealInsnCount(classNode(distJava, vmCls)) == classRealInsnCount(classNodeFromJar(jar, vmCls)));
        failed += check("W53 手術後：processServer 唯一 isRelevantTo 改道 keepRelevant，其餘指令與 frames 不變；全 class 真指令數不變",
                methodText(pVrp).equals(methodText(vVrp).replace(isRelText,
                        "INVOKESTATIC " + relGateCls + ".keepRelevant " + gateDesc))
                && countExactCalls(pVrp, Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 0
                && realInsnCount(pVrp) == realInsnCount(vVrp)
                && classRealInsnCount(classNode(distJava, vrpCls)) == classRealInsnCount(classNodeFromJar(jar, vrpCls)));
        failed += check("W53 負對照：兩個 class 的 isRelevantTo 都恰少 1（歸零）、各自只改道到自己的 helper 入口",
                classWideCalls(classNode(distJava, vmCls), Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 0
                && classWideCalls(classNode(distJava, vrpCls), Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 0
                && classWideCalls(classNode(distJava, vmCls), Opcodes.INVOKESTATIC, relGateCls, "sendRelevant", gateDesc) == 1
                && classWideCalls(classNode(distJava, vmCls), Opcodes.INVOKESTATIC, relGateCls, "keepRelevant", gateDesc) == 0
                && classWideCalls(classNode(distJava, vrpCls), Opcodes.INVOKESTATIC, relGateCls, "keepRelevant", gateDesc) == 1
                && classWideCalls(classNode(distJava, vrpCls), Opcodes.INVOKESTATIC, relGateCls, "sendRelevant", gateDesc) == 0);
        String decideDesc = "(L" + w53Udp + ";FFLjava/util/concurrent/atomic/AtomicLong;Ljava/util/concurrent/atomic/AtomicLong;)Z";
        MethodNode gDecide = method(distJava, relGateCls, "decide", decideDesc);
        MethodNode gInVehicle = method(distJava, relGateCls, "vehicleState", "(L" + w53Udp + ";)I");
        MethodNode gStill = method(distJava, relGateCls, "isStill",
                "(Lzombie/characters/IsoPlayer;Lzombie/vehicles/BaseVehicle;J)Z");
        failed += check("W53 helper 契約：兩個入口共用同一個 decide；decide 先呼叫原版 isRelevantTo 恰 1 次（只縮不放），"
                        + "並各查一次 connectArea／半徑／車內；停車判定只讀一次車速",
                countExactCalls(method(distJava, relGateCls, "sendRelevant", gateDesc), Opcodes.INVOKESTATIC, relGateCls,
                        "decide", decideDesc) == 1
                && countExactCalls(method(distJava, relGateCls, "keepRelevant", gateDesc), Opcodes.INVOKESTATIC, relGateCls,
                        "decide", decideDesc) == 1
                && classWideCalls(classNode(distJava, relGateCls), Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo",
                        isRelDesc) == 1
                && countExactCalls(gDecide, Opcodes.INVOKEVIRTUAL, w53Udp, "isRelevantTo", isRelDesc) == 1
                && countExactCalls(gDecide, Opcodes.INVOKESTATIC, relGateCls, "anyConnectArea", "(L" + w53Udp + ";)Z") == 1
                && countExactCalls(gDecide, Opcodes.INVOKESTATIC, relGateCls, "withinRadius", gateDesc) == 1
                && countExactCalls(gDecide, Opcodes.INVOKESTATIC, relGateCls, "vehicleState",
                        "(L" + w53Udp + ";)I") == 1
                && countExactCalls(gInVehicle, Opcodes.INVOKEVIRTUAL, w53Udp, "getPlayerAt",
                        "(I)Lzombie/characters/IsoPlayer;") == 1
                && countExactCalls(gInVehicle, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getVehicle",
                        "()Lzombie/vehicles/BaseVehicle;") == 1
                && countExactCalls(gStill, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/BaseVehicle",
                        "getCurrentAbsoluteSpeedKmHour", "()F") == 1);
        MethodNode vCheckStreamed = methodFromJar(jar, "zombie/iso/areas/DesignationZone", "checkStreamed", "()V");
        int w32LastSeen = firstFieldIndex(vCheckStreamed, Opcodes.GETFIELD, "zombie/iso/areas/DesignationZone", "hourLastSeen", "I");
        int w32DoMeta = firstCallIndex(vCheckStreamed, Opcodes.INVOKEVIRTUAL, "zombie/iso/areas/DesignationZone", "doMeta", "(I)V");
        failed += check("W32 vanilla 以 zone.hourLastSeen 推算離線時數（DesignationZone.checkStreamed：讀 hourLastSeen 後呼叫 doMeta）",
                w32LastSeen >= 0 && w32DoMeta > w32LastSeen);
        // chunk 路徑掛點（42.22.2）：42.21 原版在 OnAnimDataChanged 之後、objectList／AnimalInstanceManager 登記之前補算；
        // 42.22.2 拿掉那次補算，同一段剩 addToWorld → getAdvancedAnimator → OnAnimDataChanged → objectList.add。
        String w32Animator = "zombie/core/skinnedmodel/advancedanimation/AdvancedAnimator";
        String w32Animal = "zombie/characters/animals/IsoAnimal";
        int w32Add = firstCallIndex(vFromWorker, Opcodes.INVOKEVIRTUAL, w32Animal, "addToWorld", "()V");
        int w32Get = firstCallIndex(vFromWorker, Opcodes.INVOKEVIRTUAL, w32Animal, "getAdvancedAnimator", "()L" + w32Animator + ";");
        int w32Changed = firstCallIndex(vFromWorker, Opcodes.INVOKEVIRTUAL, w32Animator, "OnAnimDataChanged", "(Z)V");
        int w32ObjAdd = firstCallIndex(vFromWorker, Opcodes.INVOKEINTERFACE, "java/util/Set", "add", "(Ljava/lang/Object;)Z");
        int w32FromMeta = firstFieldIndex(vFromWorker, Opcodes.PUTFIELD, w32Animal, "fromMeta", "Z");
        failed += check("W32 vanilla fromWorker（42.22.2）：fromMeta 只對畜牧區內設、在 addToWorld 前；addToWorld → getAdvancedAnimator → "
                        + "OnAnimDataChanged → objectList.add 各恰 1",
                countExactCalls(vFromWorker, Opcodes.INVOKEVIRTUAL, w32Animal, "addToWorld", "()V") == 1
                && countExactCalls(vFromWorker, Opcodes.INVOKEVIRTUAL, w32Animal, "getAdvancedAnimator", "()L" + w32Animator + ";") == 1
                && countExactCalls(vFromWorker, Opcodes.INVOKEVIRTUAL, w32Animator, "OnAnimDataChanged", "(Z)V") == 1
                && countExactFields(vFromWorker, Opcodes.PUTFIELD, w32Animal, "fromMeta", "Z") == 1
                && methodText(vFromWorker).contains("INSTANCEOF zombie/iso/areas/DesignationZoneAnimal")
                && w32FromMeta >= 0 && w32FromMeta < w32Add && w32Add < w32Get && w32Get < w32Changed && w32Changed < w32ObjAdd);
        failed += check("W32 fromWorker 兩個改道同形（getAdvancedAnimator／OnAnimDataChanged），其餘指令與 frames 保留",
                methodText(vFromWorker)
                        .replace("INVOKEVIRTUAL " + w32Animal + ".getAdvancedAnimator ()L" + w32Animator + ";",
                                "INVOKESTATIC " + awayHelper + ".fromWorkerAnimator (L" + w32Animal + ";)L" + w32Animator + ";")
                        .replace("INVOKEVIRTUAL " + w32Animator + ".OnAnimDataChanged (Z)V",
                                "INVOKESTATIC " + awayHelper + ".fromWorkerAnimDataChanged (L" + w32Animator + ";Z)V")
                        .equals(methodText(pFromWorker)));
        MethodNode gAnimDataChanged = method(distJava, awayHelper, "fromWorkerAnimDataChanged", "(L" + w32Animator + ";Z)V");
        failed += check("W32 helper：fromWorkerAnimDataChanged 先照原版 OnAnimDataChanged 一次再補算（chunkCatchUp），原呼叫不在 try 內",
                countExactCalls(gAnimDataChanged, Opcodes.INVOKEVIRTUAL, w32Animator, "OnAnimDataChanged", "(Z)V") == 1
                && callsInsideTryRange(gAnimDataChanged, Opcodes.INVOKEVIRTUAL, w32Animator, "OnAnimDataChanged", "(Z)V") == 0
                && firstCallIndex(gAnimDataChanged, Opcodes.INVOKEVIRTUAL, w32Animator, "OnAnimDataChanged", "(Z)V")
                        < firstCallIndex(gAnimDataChanged, Opcodes.INVOKESTATIC, awayHelper, "chunkCatchUp", "(L" + w32Animal + ";)V")
                && countExactCalls(method(distJava, awayHelper, "fromWorkerAnimator", "(L" + w32Animal + ";)L" + w32Animator + ";"),
                        Opcodes.INVOKEVIRTUAL, w32Animal, "getAdvancedAnimator", "()L" + w32Animator + ";") == 1);


        // W33：分娩品種守衛。原版 addBaby 以 getBreedByName 結果直接建構（無 null 檢查）是本刀存在理由；
        // TIS 補上檢查時該條會紅＝撤刀。
        String adCls = "zombie/characters/animals/datas/AnimalData";
        String babyDesc = "()Lzombie/characters/animals/IsoAnimal;";
        String babyHelper = "zombie/mdc/BabyBreedGuard";
        failed += check("W33 addBaby 全 jar 恰 4 個呼叫點（分娩 1＋生成故事 3，後者刻意不動）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/IsoAnimal",
                        "addBaby", babyDesc) == 4);
        String vAddBaby = methodText(methodFromJar(jar, "zombie/characters/animals/IsoAnimal", "addBaby", babyDesc));
        failed += check("W33 vanilla addBaby 將 getBreedByName 結果直接交給建構子",
                java.util.regex.Pattern.compile(
                        "INVOKEVIRTUAL zombie/characters/animals/AnimalDefinitions\\.getBreedByName [^\\n]*\\n\\s*"
                        + "INVOKESPECIAL zombie/characters/animals/IsoAnimal\\.<init>").matcher(vAddBaby).find());
        failed += check("W33 checkPregnancy 唯一改道同形，其餘指令與 frames 保留",
                methodText(methodFromJar(jar, adCls, "checkPregnancy", "()V")).replace(
                        "INVOKEVIRTUAL zombie/characters/animals/IsoAnimal.addBaby " + babyDesc,
                        "INVOKESTATIC " + babyHelper + ".addBaby (Lzombie/characters/animals/IsoAnimal;)Lzombie/characters/animals/IsoAnimal;")
                        .equals(methodText(method(distJava, adCls, "checkPregnancy", "()V"))));

        // W37：動物半建構物件守衛＋apop 先序列化再開檔。存在理由三條（TIS 修好時會紅＝撤刀）：
        // super() 先把角色加進 cell 與格子、IsoAnimal 建構子之後才做兩項會跳過 init 的檢查、AnimalCell.save
        // 先開檔（截斷）才序列化。42.21 起加入 cell 改經 IsoCell.addMovingObject、chickenpocalypse 多一個
        // replacingAnimal 參數（建構子傳 null）；afterCtor 撤的是 addMovingObject 兩分支＋setMovingSquareNow。
        String animalCls = "zombie/characters/animals/IsoAnimal";
        String spawnHelper = "zombie/mdc/AnimalSpawnGuard";
        String afterCtorDesc = "(L" + animalCls + ";)V";
        MethodNode vCharCtor = methodFromJar(jar, "zombie/characters/IsoGameCharacter", "<init>", "(Lzombie/iso/IsoCell;FFF)V");
        failed += check("W37 vanilla IsoGameCharacter 建構子先把物件加入 cell（addMovingObject 恰 1）與格子（setMovingSquareNow 恰 1）",
                countExactCalls(vCharCtor, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "addMovingObject",
                        "(Lzombie/iso/IsoMovingObject;)V") == 1
                && countExactCalls(vCharCtor, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoGameCharacter",
                        "setMovingSquareNow", "()V") == 1);
        // afterCtor 的逆操作依據：addMovingObject 只有 isSafeToAdd→objectList.add／addList.add 兩分支，別無登記。
        // vAddMoving 沿用 W47 段已載入的同一個 vanilla 方法。
        failed += check("W37 vanilla IsoCell.addMovingObject 只有 isSafeToAdd→objectList／addList 兩分支",
                countExactCalls(vAddMoving, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "isSafeToAdd", "()Z") == 1
                && countExactFields(vAddMoving, Opcodes.GETFIELD, "zombie/iso/IsoCell", "objectList", "Ljava/util/Set;") == 1
                && countExactFields(vAddMoving, Opcodes.GETFIELD, "zombie/iso/IsoCell", "addList", "Ljava/util/Set;") == 1
                && countExactCalls(vAddMoving, Opcodes.INVOKEINTERFACE, "java/util/Set", "add", "(Ljava/lang/Object;)Z") == 2
                && countOpcode(vAddMoving, Opcodes.INVOKEVIRTUAL) + countOpcode(vAddMoving, Opcodes.INVOKEINTERFACE)
                        + countOpcode(vAddMoving, Opcodes.INVOKESTATIC) + countOpcode(vAddMoving, Opcodes.INVOKESPECIAL) == 3);
        String[] w37Ctors = {
                "(Lzombie/iso/IsoCell;IIILjava/lang/String;Ljava/lang/String;)V",
                "(Lzombie/iso/IsoCell;IIILjava/lang/String;Ljava/lang/String;Z)V",
                "(Lzombie/iso/IsoCell;IIILjava/lang/String;Lzombie/characters/animals/datas/AnimalBreed;)V",
                "(Lzombie/iso/IsoCell;IIILjava/lang/String;Lzombie/characters/animals/datas/AnimalBreed;Z)V"};
        for (String ctorDesc : w37Ctors) {
            MethodNode vCtor = methodFromJar(jar, animalCls, "<init>", ctorDesc);
            MethodNode pCtor = method(distJava, animalCls, "<init>", ctorDesc);
            int returns = 0;
            for (AbstractInsnNode in : vCtor.instructions) {
                if (in.getOpcode() == Opcodes.RETURN) returns++;
            }
            failed += check("W37 vanilla 建構子 " + ctorDesc + " 含 chickenpocalypse＋water 兩項檢查",
                    countExactCalls(vCtor, Opcodes.INVOKEVIRTUAL, animalCls, "checkForChickenpocalypse", "(L" + animalCls + ";)Z") == 1
                    && countExactCalls(vCtor, Opcodes.INVOKEVIRTUAL, animalCls, "checkForWater", "()Z") == 1);
            failed += check("W37／W129 建構子 " + ctorDesc + " 每個 RETURN 前 afterCtor、真指令恰 +2×RETURN 再加 handler 3 條",
                    tailCallOk(pCtor, spawnHelper, "afterCtor", afterCtorDesc)
                    && realInsnCount(pCtor) == realInsnCount(vCtor) + 2 * returns + 3);
            failed += check("W129 建構子 " + ctorDesc + " 原版沒有 try-catch；手術後唯一的 catch-any 從 super() 返回處包到方法結尾，"
                            + "handler＝aload_0、ctorThrew、athrow 且在最後",
                    vCtor.tryCatchBlocks.isEmpty() && ctorCatchOk(pCtor, "zombie/characters/IsoPlayer", spawnHelper, "ctorThrew",
                            "(Ljava/lang/Throwable;L" + animalCls + ";)Ljava/lang/Throwable;"));
        }
        // W129：存在理由＝品種不存在時抽 Rand.Next(0, breeds.size() + 1)（TIS 拿掉 +1 就紅＝撤刀）。
        String breedCtorDesc = "(L" + animalCls + ";Lzombie/characters/animals/datas/AnimalBreed;)V";
        MethodNode vBreedCtor = methodFromJar(jar, adCls, "<init>", breedCtorDesc);
        boolean offByOne = false;
        for (AbstractInsnNode in : vBreedCtor.instructions) {
            if (isCall(in, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "Next", "(II)I")) {
                AbstractInsnNode add = prevReal(in), one = prevReal(add);
                offByOne = add.getOpcode() == Opcodes.IADD && one.getOpcode() == Opcodes.ICONST_1
                        && isCall(prevReal(one), Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "size", "()I")
                        && isCall(nextReal(in), Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "get", "(I)Ljava/lang/Object;");
            }
        }
        failed += check("W129 vanilla AnimalData 建構子以 breeds.get(Rand.Next(0, breeds.size() + 1)) 挑品種（多抽一個）", offByOne);
        failed += check("W129 AnimalData 建構子唯一 Rand.Next(II)I 同形改道，其餘指令與 frames 保留",
                methodText(vBreedCtor).replace("INVOKESTATIC zombie/core/random/Rand.Next (II)I",
                        "INVOKESTATIC " + spawnHelper + ".breedIndex (II)I")
                        .equals(methodText(method(distJava, adCls, "<init>", breedCtorDesc))));
        failed += check("W37 checkStages 唯一 grow 同形改道，其餘指令與 frames 保留",
                methodText(methodFromJar(jar, adCls, "checkStages", "()V")).replace(
                        "INVOKEVIRTUAL " + adCls + ".grow (Ljava/lang/String;)V",
                        "INVOKESTATIC " + spawnHelper + ".grow (L" + adCls + ";Ljava/lang/String;)V")
                        .equals(methodText(method(distJava, adCls, "checkStages", "()V"))));
        String cellCls = "zombie/characters/animals/AnimalCell";
        String cellHelper = "zombie/characters/animals/MdcAnimalCellSave";
        String vCellSave = methodText(methodFromJar(jar, cellCls, "save", "()V"));
        int fosAt = vCellSave.indexOf("INVOKESPECIAL java/io/FileOutputStream.<init>");
        int serAt = vCellSave.indexOf("INVOKEVIRTUAL " + cellCls + ".save (Ljava/nio/ByteBuffer;)V");
        failed += check("W37 vanilla AnimalCell.save 先開檔（截斷）才序列化",
                fosAt >= 0 && serAt > fosAt);
        failed += check("W37 AnimalCell.save() 全 jar 恰 2 個呼叫點（worker.save＋cell.unload）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, cellCls, "save", "()V") == 2);
        String[][] cellSaveCallers = {{cellCls, "unload"}, {"zombie/characters/animals/AnimalManagerWorker", "save"}};
        for (String[] caller : cellSaveCallers) {
            failed += check("W37 " + caller[1] + " 的 AnimalCell.save 同形改道，其餘指令與 frames 保留",
                    methodText(methodFromJar(jar, caller[0], caller[1], "()V")).replace(
                            "INVOKEVIRTUAL " + cellCls + ".save ()V",
                            "INVOKESTATIC " + cellHelper + ".save (L" + cellCls + ";)V")
                            .equals(methodText(method(distJava, caller[0], caller[1], "()V"))));
        }
        // 聲音觀測只包既有已認證派送，不修改 wire class 或任何聲音／魚群方法。
        String soundProbe = "zombie/network/packets/sound/MdcWorldSoundProbe";
        String soundPacket = "zombie/network/packets/sound/WorldSoundPacket";
        String soundDispatchDesc = "(L" + soundPacket
                + ";Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        MethodNode observedDispatch = method(distJava, "zombie/core/MdcTimedActionProbe", "processServer",
                "(Lzombie/network/packets/INetworkPacket;Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V");
        failed += check("WorldSound 觀測只由既有派送器呼叫一次",
                countExactCalls(observedDispatch, Opcodes.INVOKESTATIC, soundProbe,
                        "processServer", soundDispatchDesc) == 1);
        failed += check("WorldSound 原 wire class 未被覆蓋",
                !Files.exists(distJava.resolve(soundPacket + ".class")));
        failed += check("WorldSound 批次在既有主迴圈掛點收尾",
                countExactCalls(method(distJava, wdCls, "tick", wdTickDesc),
                        Opcodes.INVOKESTATIC, soundProbe, "onTick", "()V") == 1);
        failed += check("WorldSound 進行中呼叫由既有看門狗取樣",
                countExactCalls(method(distJava, wdCls, "dump", "(JI)V"),
                        Opcodes.INVOKESTATIC, soundProbe, "describeActive", "()Ljava/lang/String;") == 1);

        // ---- W58 SyncIsoObject 洪流觀測（docs/patches.md 2bv）----
        // receiveSyncIsoObject 內唯一的 IsoObject.syncIsoObject 同形改道；helper 照原版呼叫原方法恰一次。
        String w58Gs = "zombie/network/GameServer";
        String w58Iso = "zombie/iso/IsoObject";
        String w58Probe = "zombie/mdc/SyncIsoObjectProbe";
        String w58Desc = "(ZBLzombie/core/raknet/UdpConnection;Lzombie/core/network/ByteBufferReader;)V";
        String w58ProbeDesc = "(L" + w58Iso + ";" + w58Desc.substring(1);
        String w58RecvDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V";
        MethodNode w58VRecv = methodFromJar(jar, w58Gs, "receiveSyncIsoObject", w58RecvDesc);
        MethodNode w58PRecv = method(distJava, w58Gs, "receiveSyncIsoObject", w58RecvDesc);
        failed += check("W58 vanilla 前提：receiveSyncIsoObject 內恰 1 個 IsoObject.syncIsoObject，且是 GameServer 全 class 唯一",
                countExactCalls(w58VRecv, Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 1
                && classWideCalls(classNodeFromJar(jar, w58Gs), Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 1);
        failed += check("W58 手術後：唯一 syncIsoObject 同形改道 SyncIsoObjectProbe.syncIsoObject，其餘指令與 frames 保留",
                methodText(w58VRecv).replace("INVOKEVIRTUAL " + w58Iso + ".syncIsoObject " + w58Desc,
                        "INVOKESTATIC " + w58Probe + ".syncIsoObject " + w58ProbeDesc).equals(methodText(w58PRecv))
                && classWideCalls(classNode(distJava, w58Gs), Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 0
                && classWideCalls(classNode(distJava, w58Gs), Opcodes.INVOKESTATIC, w58Probe, "syncIsoObject", w58ProbeDesc) == 1);
        failed += check("W58 helper 契約：原方法在 helper 內恰呼叫 1 次",
                countExactCalls(method(distJava, w58Probe, "syncIsoObject", w58ProbeDesc),
                        Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 1
                && classWideCalls(classNode(distJava, w58Probe), Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 1);

        // ---- W110 門同步回送閘（docs/patches.md 2dr）----
        // 不加手術：掛在 W58 helper 裡、原方法之前。預讀照 syncIsoObjectSend／NetObject.parse 的格式，same 判定照原版遠端分支會蓋的欄位；
        // 任一 SHA 或欄位變紅＝封包格式或套用邏輯變了，重新核對分類再改鎖，不改鎖讓它變綠。
        String w110Door = "zombie/iso/objects/IsoDoor";
        String w110Thump = "zombie/iso/objects/IsoThumpable";
        String w110Guard = "zombie/mdc/DoorSyncGuard";
        failed += shaLocks(jar, "W110", new String[][]{
                {w110Door, "syncIsoObject", w58Desc, "c84eb7c59e328e078da55ce3b264a3ef8afdcdf6140f6bbf625d6c5b43e932bd"},
                {w110Door, "syncIsoObjectSend", "(Lzombie/core/network/ByteBufferWriter;)V", "f9e042d9c410533705d5b1bbcc50055f742117fc4e2f3548d9769f8e71960251"},
                {w110Door, "setLockedByKey", "(Z)V", "5477d062560a0a1843301bf37d2464ebf4d392f74344aa2f6d9a9177e13893f1"},
                {w110Door, "setLockedByKey", "(ZZ)V", "c6a86f8e67a2498564fdee3e9bdd91e78808a2a1107bb0217693036cf165f173"},
                {w110Door, "changeSprite", "(L" + w110Door + ";)V", "eed3ba20b8c671068a79c88a35a529bfb6e36a95081038b95defc25b2d94d03b"},
                {w110Thump, "setLockedByKey", "(Z)V", "108f2fcaeff8966a1c24930d81f5c34d97e3a742e17cc8442fdc09a0b57e402b"},
                {w110Thump, "setLockedByKey", "(ZZ)V", "dc2601d279d9c945387c5c8c236fca587732ff9ff38107a09d65335d6be8a466"},
                {w110Thump, "changeSprite", "(L" + w110Thump + ";)V", "4b4a389d5d1a94cf40b99490cfdfa2c823791ab3938c891da7ad6c3086e4fb04"},
                {"zombie/network/fields/NetObject", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                        "1c3602a6527ea3e79f95646e6eb96f0503edb9c81eb192d0bd2f7a5019a84115"},
                {"zombie/network/fields/NetObject", "getObject", "()Lzombie/iso/IsoObject;", "d1b522626b77f6d8d604bfaa4cf6e2ea027a806b984efe5a8b30f576c0518e8b"},
                // same／flip 判定讀的狀態：getter 與 setter 改了＝欄位語意可能變了
                {w110Door, "isOpen", "()Z", "63d1e8b96a2c3e1eadc4586067c222c8427ce82ca8bcd314473de0c062f79a58"},
                {w110Door, "setOpen", "(Z)V", "1b03163641cede49688b9e5ef71b22ab008e97ff8d8185f81681081d10a71e20"},
                {w110Door, "isLocked", "()Z", "5c38da705c993e2f70122d13e5b01928a2b9c8341a534ff4a64b0f6c7281e437"},
                {w110Door, "setIsLocked", "(Z)V", "52c4f9c2fe0a6c8f9a8b40fd1297839167c16da08554e86057549322226f0dff"},
                {w110Door, "isLockedByKey", "()Z", "8b33bf42d2b946b8316e603a5b550f63a5ff3f9248e57f2d80d1c5aa511dee6c"},
                {w110Door, "getOpenSprite", "()Lzombie/iso/sprite/IsoSprite;", "b7515ab48974cfb6941b89fe63544c2bf46fcb11b6b96fcecde2925729896be2"},
                {w110Thump, "isLocked", "()Z", "e6fe4621cc20d58dcca6d71b221f4b3471441ad23d727cc64021d1a54d62101e"},
                {w110Thump, "setIsLocked", "(Z)V", "fe198dff229fb3beee9a0f93a3eea8bb64e9fc9c2bbea4ea29b21f6cb1b26c9f"},
                {w110Thump, "isLockedByKey", "()Z", "724c80523f8e602f3017fc678fc3f9d0bd1d19f139b9b3f168c1c16dc8a130bb"}});
        String w110Sprite = "Lzombie/iso/sprite/IsoSprite;";
        ClassNode w110DoorNode = classNodeFromJar(jar, w110Door);
        ClassNode w110ThumpNode = classNodeFromJar(jar, w110Thump);
        failed += check("W110 vanilla 前提：IsoDoor.lastPlayerOnlineId 是 short、closedSprite 是 IsoSprite；IsoThumpable.closedSprite 是 IsoSprite、open／openSprite 是 public",
                hasField(w110DoorNode, "lastPlayerOnlineId", "S") && hasField(w110DoorNode, "closedSprite", w110Sprite)
                        && hasField(w110ThumpNode, "closedSprite", w110Sprite)
                        && w110ThumpNode.fields.stream().filter(f -> (f.access & Opcodes.ACC_PUBLIC) != 0
                                && (f.name.equals("open") && f.desc.equals("Z") || f.name.equals("openSprite") && f.desc.equals(w110Sprite))).count() == 2);
        String w110AllowDesc = "(L" + w58Iso + ";ZLzombie/core/raknet/UdpConnection;Lzombie/core/network/ByteBufferReader;)Z";
        MethodNode w110Probe = method(distJava, w58Probe, "syncIsoObject", w58ProbeDesc);
        MethodNode w110Flush = method(distJava, w110Guard, "flushResyncs", "()V");
        // 主動同步對收包的 IsoDoor（owner 是 IsoDoor）：IsoDoor 的 syncIsoObjectSend 帶整條鏈；不得以 IsoObject 呼叫。
        // 補同步要帶這一包套用後的狀態：flushResyncs 在原方法之後；原方法不在 try 內（它丟例外時不 flush）
        ClassNode w110GuardNode = classNode(distJava, w110Guard);
        int w110Orig = firstCallIndex(w110Probe, Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc);
        failed += check("W110 helper 契約：W58 helper 恰呼叫 allow 1 次（原方法之前）、flushResyncs 1 次（原方法之後），兩者與原方法都不在 try 內；"
                        + "主動同步恰 1 處、在 flushResyncs 內、對 IsoDoor 呼叫、在 try 內（handler 型別由下一條鎖）",
                countExactCalls(w110Probe, Opcodes.INVOKESTATIC, w110Guard, "allow", w110AllowDesc) == 1
                        && firstCallIndex(w110Probe, Opcodes.INVOKESTATIC, w110Guard, "allow", w110AllowDesc) < w110Orig
                        && countExactCalls(w110Probe, Opcodes.INVOKESTATIC, w110Guard, "flushResyncs", "()V") == 1
                        && firstCallIndex(w110Probe, Opcodes.INVOKESTATIC, w110Guard, "flushResyncs", "()V") > w110Orig
                        && callsInTry(w110Probe, Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 0
                        && callsInTry(w110Probe, Opcodes.INVOKESTATIC, w110Guard, "allow", w110AllowDesc) == 0
                        && callsInTry(w110Probe, Opcodes.INVOKESTATIC, w110Guard, "flushResyncs", "()V") == 0
                        && classWideCalls(w110GuardNode, Opcodes.INVOKEVIRTUAL, w110Door, "syncIsoObject", w58Desc) == 1
                        && classWideCalls(w110GuardNode, Opcodes.INVOKEVIRTUAL, w58Iso, "syncIsoObject", w58Desc) == 0
                        && countExactCalls(w110Flush, Opcodes.INVOKEVIRTUAL, w110Door, "syncIsoObject", w58Desc) == 1
                        && callsInTry(w110Flush, Opcodes.INVOKEVIRTUAL, w110Door, "syncIsoObject", w58Desc) == 1);
        String w110Log = logHandlerViolations(w110GuardNode);
        failed += check("W110 helper 契約：每個 DebugLog.log 都在 try 內、handler 恰為 RuntimeException＋LinkageError，沒有 Throwable／Error／catch-all" + w110Log,
                w110Log.isEmpty());

        // ---- W59 世界地圖隊友點錯位（docs/patches.md 2bw）----
        // GameServer 送出計數的兩個 getChangeCount 同形改道；客戶端唯一讀點是 receiveWorldMapPlayerPosition 的相等比較。
        String w59Gs = "zombie/network/GameServer";
        String w59Wm = "zombie/worldMap/WorldMapRemotePlayer";
        String w59Helper = "zombie/mdc/WorldMapChangeCount";
        String w59HelperDesc = "(L" + w59Wm + ";)S";
        String[][] w59Methods = {
                {"sendWorldMapPlayerPosition", "(Lzombie/core/raknet/UdpConnection;)V"},
                {"receiveWorldMapPlayerPosition", "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V"}};
        boolean w59Vanilla = classWideCalls(classNodeFromJar(jar, w59Gs), Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S") == 2
                && classWideCalls(classNodeFromJar(jar, "zombie/network/GameClient"),
                        Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S") == 1
                && countExactCalls(methodFromJar(jar, "zombie/network/GameClient", "receiveWorldMapPlayerPosition",
                        "(Lzombie/core/network/ByteBufferReader;S)V"), Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S") == 1;
        boolean w59Patched = classWideCalls(classNode(distJava, w59Gs), Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S") == 0
                && classWideCalls(classNode(distJava, w59Gs), Opcodes.INVOKESTATIC, w59Helper, "getChangeCount", w59HelperDesc) == 2;
        for (String[] w59M : w59Methods) {
            MethodNode w59V = methodFromJar(jar, w59Gs, w59M[0], w59M[1]);
            boolean w59ToWire = false;
            for (AbstractInsnNode in : w59V.instructions) {
                if (isCall(in, Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S")) {
                    w59ToWire = isCall(nextReal(in), Opcodes.INVOKEVIRTUAL, "zombie/core/network/ByteBufferWriter", "putShort", "(S)V");
                }
            }
            w59Vanilla &= countExactCalls(w59V, Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S") == 1 && w59ToWire;
            w59Patched &= methodText(w59V).replace("INVOKEVIRTUAL " + w59Wm + ".getChangeCount ()S",
                    "INVOKESTATIC " + w59Helper + ".getChangeCount " + w59HelperDesc)
                    .equals(methodText(method(distJava, w59Gs, w59M[0], w59M[1])));
        }
        failed += check("W59 vanilla 前提：GameServer 恰 2 個 getChangeCount（兩個送出方法各 1，下一條是 putShort），GameClient 只在 receiveWorldMapPlayerPosition 讀 1 次",
                w59Vanilla);
        failed += check("W59 手術後：兩個 getChangeCount 同形改道 WorldMapChangeCount.getChangeCount，其餘指令與 frames 保留",
                w59Patched);
        failed += check("W59 helper 契約：原計數在 helper 內恰讀 1 次",
                countExactCalls(method(distJava, w59Helper, "getChangeCount", w59HelperDesc),
                        Opcodes.INVOKEVIRTUAL, w59Wm, "getChangeCount", "()S") == 1);

        // ---- W60 動物遺失／複製觀測（docs/patches.md 2bx）----
        // 兩個方法各自的原呼叫同形改道 AnimalLossProbe；放下動物的三個呼叫必須依序 copyFrom → get → add（helper 靠這個順序配對）。
        String w60Probe = "zombie/mdc/AnimalLossProbe";
        String w60Animal = "zombie/characters/animals/IsoAnimal";
        String w60Aim = "zombie/popman/animal/AnimalInstanceManager";
        String w60Chunk = "zombie/iso/IsoChunk";
        String w60AnimalArg = "(L" + w60Animal + ";)";
        // {class, method, desc, owner, callee, calleeDesc, helper, helperDesc}
        String[][] w60Sites = {
                {"zombie/iso/IsoGridSquare", "AddWorldInventoryItem", "(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;",
                        w60Animal, "copyFrom", w60AnimalArg + "V", "dropCopy", "(L" + w60Animal + ";L" + w60Animal + ";)V"},
                {"zombie/iso/IsoGridSquare", "AddWorldInventoryItem", "(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;",
                        w60Aim, "get", "(S)L" + w60Animal + ";", "dropLookup", "(L" + w60Aim + ";S)L" + w60Animal + ";"},
                {"zombie/iso/IsoGridSquare", "AddWorldInventoryItem", "(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;",
                        w60Aim, "add", "(L" + w60Animal + ";S)V", "dropRegister", "(L" + w60Aim + ";L" + w60Animal + ";S)V"},
                {"zombie/characters/animals/datas/AnimalData", "grow", "(Ljava/lang/String;)V",
                        w60Animal, "checkForChickenpocalypse", w60AnimalArg + "Z", "growDuplicate", "(L" + w60Animal + ";L" + w60Animal + ";)Z"}};
        boolean w60Vanilla = true;
        boolean w60Helper = true;
        // 方法 → {class, name, desc, 預期手術後文字}；同一個方法的多個改道依序套到同一份文字上
        java.util.Map<String, String[]> w60Expected = new java.util.LinkedHashMap<>();
        for (String[] s : w60Sites) {
            MethodNode v = methodFromJar(jar, s[0], s[1], s[2]);
            w60Vanilla &= countExactCalls(v, Opcodes.INVOKEVIRTUAL, s[3], s[4], s[5]) == 1;
            String[] exp = w60Expected.computeIfAbsent(s[0] + "." + s[1] + s[2], k -> new String[]{s[0], s[1], s[2], methodText(v)});
            exp[3] = exp[3].replace("INVOKEVIRTUAL " + s[3] + "." + s[4] + " " + s[5], "INVOKESTATIC " + w60Probe + "." + s[6] + " " + s[7]);
            w60Helper &= countExactCalls(method(distJava, w60Probe, s[6], s[7]), Opcodes.INVOKEVIRTUAL, s[3], s[4], s[5]) == 1;
        }
        // 放下動物的順序
        int w60Copy = -1, w60Get = -1, w60Add = -1, w60I = 0;
        for (AbstractInsnNode in : methodFromJar(jar, "zombie/iso/IsoGridSquare", "AddWorldInventoryItem",
                "(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;").instructions) {
            w60I++;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Animal, "copyFrom", w60AnimalArg + "V")) w60Copy = w60I;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Aim, "get", "(S)L" + w60Animal + ";")) w60Get = w60I;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Aim, "add", "(L" + w60Animal + ";S)V")) w60Add = w60I;
        }
        failed += check("W60 vanilla 前提：兩個方法各恰 1 個被觀測的呼叫；放下動物依序 copyFrom → get → add",
                w60Vanilla && 0 < w60Copy && w60Copy < w60Get && w60Get < w60Add);
        // W60 之二（chunk 卸載存檔中重載）2026-11-10 42.22.2 退役依據：LoaderThread 的 LoadChunk 第三個參數是
        // SaveChunkThread.getPendingChunkData(wx, wy)（佇列中或正在寫的卸載存檔資料），不再先 saveNow 再讀檔。
        // 紅＝TIS 改回讀檔，從 3f79700 取回 W60 之二。
        MethodNode w60Run = methodFromJar(jar, "zombie/network/ServerChunkLoader$LoaderThread", "run", "()V");
        MethodInsnNode w60LoadCall = findExactCall(w60Run, Opcodes.INVOKEVIRTUAL, w60Chunk, "LoadChunk", "(IILjava/nio/ByteBuffer;)Z");
        // LoaderThread 自 42.22.2 起由 W8 載入側出貨（LoadChunk 改道 ChunkWriteGuard.loadChunk），故這裡改釘「不帶 W60 的
        // AnimalLossProbe 呼叫」；SaveUnloadedTask 仍不出貨。
        failed += check("W60 之二退役前提：LoaderThread.run 唯一 LoadChunk 的資料來源是 getPendingChunkData、零 saveNow；"
                        + "出貨的 LoaderThread 零 AnimalLossProbe 呼叫、SaveUnloadedTask 不再出貨",
                countExactCalls(w60Run, Opcodes.INVOKEVIRTUAL, w60Chunk, "LoadChunk", "(IILjava/nio/ByteBuffer;)Z") == 1
                && w60LoadCall != null && isCall(prevReal(w60LoadCall), Opcodes.INVOKEVIRTUAL,
                        "zombie/network/ServerChunkLoader$SaveChunkThread", "getPendingChunkData", "(II)Ljava/nio/ByteBuffer;")
                && countExactCalls(w60Run, Opcodes.INVOKEVIRTUAL, "zombie/network/ServerChunkLoader$SaveChunkThread", "saveNow", "(II)V") == 0
                && classNode(distJava, "zombie/network/ServerChunkLoader$LoaderThread").methods.stream()
                        .allMatch(m -> countCallsToOwner(m, w60Probe) == 0)
                && !Files.exists(distJava.resolve("zombie/network/ServerChunkLoader$SaveUnloadedTask.class")));
        // W37 (3)(4)：同一個 AddWorldInventoryItem 另有兩個改道（dropPlace、dropSend）與兩個欄位改道（dropX、dropY），
        // 一起算進手術後的預期文字。存在理由（TIS 改掉時紅＝重估）：動物分支先在放下的格子 new IsoAnimal（座標參數是
        // 這一格的 x、y 欄位，方法內各恰 1 個 GETFIELD、都在 NEW 與 <init> 之間、都讀 this），之後才 setMovingSquareNow
        // 放回格子、sendToRelative 告訴客戶端，各恰 1；IsoGameCharacter.removeFromWorld 呼叫 releaseRagdollController（沒建構
        // 完成的動物在這裡 NPE）；IsoChunk.removeFromWorld 有兩個 IsoMovingObject.removeFromWorld（movingObjects／staticMovingObjects）。
        String w37Helper = "zombie/mdc/AnimalSpawnGuard";
        String w37Net = "zombie/network/packets/INetworkPacket";
        String w37Sq = "zombie/iso/IsoGridSquare";
        String w37RelDesc = "(Lzombie/network/PacketTypes$PacketType;FF[Ljava/lang/Object;)V";
        String w37DropDesc = "(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;";
        MethodNode vDrop = methodFromJar(jar, w37Sq, "AddWorldInventoryItem", w37DropDesc);
        int w37NewObj = -1, w37GetX = -1, w37GetY = -1, w37New = -1, w37Place = -1, w37Send = -1;
        boolean w37CoordsFromThis = true;
        w60I = 0;
        for (AbstractInsnNode in : vDrop.instructions) {
            w60I++;
            if (in instanceof TypeInsnNode w37Type && w37Type.getOpcode() == Opcodes.NEW && w37Type.desc.equals(w60Animal)) w37NewObj = w60I;
            if (isField(in, Opcodes.GETFIELD, w37Sq, "x", "I")) w37GetX = w60I;
            if (isField(in, Opcodes.GETFIELD, w37Sq, "y", "I")) w37GetY = w60I;
            if (isField(in, Opcodes.GETFIELD, w37Sq, "x", "I") || isField(in, Opcodes.GETFIELD, w37Sq, "y", "I")) {
                w37CoordsFromThis &= isVar(prevReal(in), Opcodes.ALOAD, 0);
            }
            if (isCall(in, Opcodes.INVOKESPECIAL, w60Animal, "<init>",
                    "(Lzombie/iso/IsoCell;IIILjava/lang/String;Lzombie/characters/animals/datas/AnimalBreed;)V")) w37New = w60I;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Animal, "setMovingSquareNow", "()V")) w37Place = w60I;
            if (isCall(in, Opcodes.INVOKESTATIC, w37Net, "sendToRelative", w37RelDesc)) w37Send = w60I;
        }
        failed += check("W37 vanilla 前提：放下動物先 new IsoAnimal（座標參數讀這一格的 x、y 欄位，各恰 1），再 setMovingSquareNow、"
                        + "sendToRelative 各恰 1；IsoGameCharacter.removeFromWorld 呼叫 releaseRagdollController；"
                        + "IsoChunk.removeFromWorld 有 2 個 removeFromWorld",
                countExactFields(vDrop, Opcodes.GETFIELD, w37Sq, "x", "I") == 1
                && countExactFields(vDrop, Opcodes.GETFIELD, w37Sq, "y", "I") == 1
                && w37CoordsFromThis && 0 < w37NewObj && w37NewObj < w37GetX && w37GetX < w37GetY && w37GetY < w37New
                && countExactCalls(vDrop, Opcodes.INVOKEVIRTUAL, w60Animal, "setMovingSquareNow", "()V") == 1
                && countExactCalls(vDrop, Opcodes.INVOKESTATIC, w37Net, "sendToRelative", w37RelDesc) == 1
                && 0 < w37New && w37New < w37Place && w37Place < w37Send
                && countExactCalls(methodFromJar(jar, "zombie/characters/IsoGameCharacter", "removeFromWorld", "()V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoGameCharacter", "releaseRagdollController", "()V") == 1
                && countExactCalls(methodFromJar(jar, w60Chunk, "removeFromWorld", "()V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoMovingObject", "removeFromWorld", "()V") == 2);
        String[] w37Drop = w60Expected.get(w37Sq + ".AddWorldInventoryItem" + w37DropDesc);
        w37Drop[3] = w37Drop[3]
                .replace("GETFIELD " + w37Sq + ".x : I", "INVOKESTATIC " + w37Helper + ".dropX (L" + w37Sq + ";)I")
                .replace("GETFIELD " + w37Sq + ".y : I", "INVOKESTATIC " + w37Helper + ".dropY (L" + w37Sq + ";)I")
                .replace("INVOKEVIRTUAL " + w60Animal + ".setMovingSquareNow ()V",
                        "INVOKESTATIC " + w37Helper + ".dropPlace (L" + w60Animal + ";)V")
                // 原呼叫是介面靜態方法（Textifier 標 (itf)），改道後是一般類別的 INVOKESTATIC
                .replace("INVOKESTATIC " + w37Net + ".sendToRelative " + w37RelDesc + " (itf)",
                        "INVOKESTATIC " + w37Helper + ".dropSend " + w37RelDesc);
        failed += check("W37 helper 契約：dropPlace／dropSend／chunkRemove 各委派原呼叫恰 1 次；dropX／dropY 各經 landFor 讀 getX／getY 恰 1 次",
                countExactCalls(method(distJava, w37Helper, "dropPlace", "(L" + w60Animal + ";)V"),
                        Opcodes.INVOKEVIRTUAL, w60Animal, "setMovingSquareNow", "()V") == 1
                && countExactCalls(method(distJava, w37Helper, "dropSend", w37RelDesc),
                        Opcodes.INVOKESTATIC, w37Net, "sendToRelative", w37RelDesc) == 1
                && countExactCalls(method(distJava, w37Helper, "chunkRemove", "(Lzombie/iso/IsoMovingObject;)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoMovingObject", "removeFromWorld", "()V") == 1
                && countExactCalls(method(distJava, w37Helper, "dropX", "(L" + w37Sq + ";)I"),
                        Opcodes.INVOKESTATIC, w37Helper, "landFor", "(L" + w37Sq + ";)L" + w37Sq + ";") == 1
                && countExactCalls(method(distJava, w37Helper, "dropX", "(L" + w37Sq + ";)I"),
                        Opcodes.INVOKEVIRTUAL, w37Sq, "getX", "()I") == 1
                && countExactCalls(method(distJava, w37Helper, "dropY", "(L" + w37Sq + ";)I"),
                        Opcodes.INVOKESTATIC, w37Helper, "landFor", "(L" + w37Sq + ";)L" + w37Sq + ";") == 1
                && countExactCalls(method(distJava, w37Helper, "dropY", "(L" + w37Sq + ";)I"),
                        Opcodes.INVOKEVIRTUAL, w37Sq, "getY", "()I") == 1);
        boolean w60Patched = true;
        for (String[] exp : w60Expected.values()) {
            w60Patched &= exp[3].equals(methodText(method(distJava, exp[0], exp[1], exp[2])));
        }
        failed += check("W60 手術後：四個呼叫同形改道 AnimalLossProbe（AddWorldInventoryItem 另含 W37 兩個呼叫、兩個欄位改道），其餘指令與 frames 保留", w60Patched);
        failed += check("W60 helper 契約：每個原方法在 helper 內恰呼叫 1 次", w60Helper);

        // ---- W109 長大撞同號只刪同物種（docs/patches.md 2dq）----
        // 沿用 W60 的 grow 改道，不加手術；growDuplicate 開頭的 spare 照原版的起點、範圍與過濾找同號者，全是確定異種才不呼叫原版、回 false。
        // 依據：helper 照抄 checkForChickenpocalypse／getAnimals；grow 回 false 才走 checkForWater→addToWorld；grow 只在伺服器跑。
        // 任一 SHA 或呼叫鏈變紅＝重新核對等價或撤刀，不改鎖讓它變綠。
        String w109Data = "zombie/characters/animals/datas/AnimalData";
        String w109Sq = "zombie/iso/IsoGridSquare";
        String w109PairDesc = "(L" + w60Animal + ";L" + w60Animal + ";)Z";
        failed += shaLocks(jar, "W109", new String[][]{
                {w60Animal, "checkForChickenpocalypse", w60AnimalArg + "Z", "34d5a325d06ae9163890d24f976fb3cd85459e445591b31157df6fa307fe5f52"},
                {w109Sq, "getAnimals", "()Ljava/util/ArrayList;", "aed216d8717479d5d6191c87f52dda28ec54037eda21051408bd1213abcf20e8"},
                {w109Sq, "getAnimals", "(Ljava/util/ArrayList;)Ljava/util/ArrayList;", "9322dbc6a7b9a0d6be3d2d6b3907f4ab5d677716209fb1bc8aa4b22feae91a27"},
                {w109Data, "grow", "(Ljava/lang/String;)V", "5c951db8f18e94ece7935b688867f8567be40e4c2ba148bc535c7106cad55ef5"},
                {w109Data, "checkStages", "()V", "f116074c33ced9e86402d3f341640e1b920fc842c084d525bca85e1de66a0244"},
                {w60Animal, "updateInternal", "()V", "93e1488dd3d465e2b130dd85cce15c71dffca010910b1628d2d41fd07bbca091"}});
        failed += check("W109 server-only 依據：grow 唯一呼叫者 checkStages、checkStages 唯一呼叫者 AnimalData.update、AnimalData.update 唯一呼叫者 IsoAnimal.updateInternal",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, w109Data, "grow", "(Ljava/lang/String;)V").equals(List.of(w109Data + ".checkStages()V"))
                        && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, w109Data, "checkStages", "()V").equals(List.of(w109Data + ".update()V"))
                        && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, w109Data, "update", "()V").equals(List.of(w60Animal + ".updateInternal()V")));
        // updateInternal：唯一的 GameClient.client 讀取後 IFEQ L；L 之前那條是 RETURN、client 分支內的跳轉都不越過 L；AnimalData.update 在 L 之後。
        MethodNode w109Upd = methodFromJar(jar, w60Animal, "updateInternal", "()V");
        AbstractInsnNode w109Client = null;
        int w109ClientReads = 0;
        for (AbstractInsnNode in : w109Upd.instructions) {
            if (isField(in, Opcodes.GETSTATIC, "zombie/network/GameClient", "client", "Z")) {
                w109Client = in;
                w109ClientReads++;
            }
        }
        boolean w109ServerOnly = false;
        if (w109ClientReads == 1 && nextReal(w109Client) instanceof JumpInsnNode w109Ifeq && w109Ifeq.getOpcode() == Opcodes.IFEQ) {
            int w109From = w109Upd.instructions.indexOf(w109Ifeq);
            int w109To = w109Upd.instructions.indexOf(w109Ifeq.label);
            boolean w109Contained = prevReal(w109Ifeq.label).getOpcode() == Opcodes.RETURN;
            for (int i = w109From + 1; i < w109To; i++) {
                AbstractInsnNode in = w109Upd.instructions.get(i);
                w109Contained &= !(in instanceof JumpInsnNode j && w109Upd.instructions.indexOf(j.label) >= w109To)
                        && !(in instanceof TableSwitchInsnNode) && !(in instanceof LookupSwitchInsnNode);
            }
            MethodInsnNode w109UpdCall = findExactCall(w109Upd, Opcodes.INVOKEVIRTUAL, w109Data, "update", "()V");
            w109ServerOnly = w109Contained && w109UpdCall != null && w109Upd.instructions.indexOf(w109UpdCall) > w109To
                    && countExactCalls(w109Upd, Opcodes.INVOKEVIRTUAL, w109Data, "update", "()V") == 1;
        }
        failed += check("W109 server-only 依據：updateInternal 只在 GameClient.client 為 false 的分支呼叫 AnimalData.update（client 分支以 RETURN 結束）", w109ServerOnly);
        // grow：setAnimalID < checkForChickenpocalypse < checkForWater < addToWorld；checkForChickenpocalypse 後緊接 IFNE（true 跳去刪新動物），
        // false 才落到 checkForWater，其 IFEQ 落空處就是 IFNE 的目標（同一段刪新動物）。
        MethodNode w109Grow = methodFromJar(jar, w109Data, "grow", "(Ljava/lang/String;)V");
        int w109Set = -1, w109Chk = -1, w109Water = -1, w109Add = -1, w109I = 0;
        boolean w109Branch = false;
        for (AbstractInsnNode in : w109Grow.instructions) {
            w109I++;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Animal, "setAnimalID", "(I)V")) w109Set = w109I;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Animal, "checkForChickenpocalypse", w60AnimalArg + "Z")) w109Chk = w109I;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Animal, "checkForWater", "()Z")) w109Water = w109I;
            if (isCall(in, Opcodes.INVOKEVIRTUAL, w60Animal, "addToWorld", "()V")) w109Add = w109I;
        }
        MethodInsnNode w109ChkCall = findExactCall(w109Grow, Opcodes.INVOKEVIRTUAL, w60Animal, "checkForChickenpocalypse", w60AnimalArg + "Z");
        MethodInsnNode w109WaterCall = findExactCall(w109Grow, Opcodes.INVOKEVIRTUAL, w60Animal, "checkForWater", "()Z");
        if (w109ChkCall != null && w109WaterCall != null && nextReal(w109ChkCall) instanceof JumpInsnNode w109Ifne
                && w109Ifne.getOpcode() == Opcodes.IFNE && nextReal(w109WaterCall) instanceof JumpInsnNode w109WaterIfeq
                && w109WaterIfeq.getOpcode() == Opcodes.IFEQ) {
            AbstractInsnNode w109DelNew = nextReal(w109Ifne.label);
            w109Branch = w109DelNew == nextReal(w109WaterIfeq) && w109DelNew != null
                    && isCall(nextReal(w109DelNew), Opcodes.INVOKEVIRTUAL, w60Animal, "delete", "()V");
        }
        failed += check("W109 vanilla 前提：grow 依序 setAnimalID → checkForChickenpocalypse → checkForWater → addToWorld（各恰 1）；"
                        + "checkForChickenpocalypse 後緊接 IFNE 跳去刪新動物，回 false 才落到 checkForWater",
                w109Branch && 0 < w109Set && w109Set < w109Chk && w109Chk < w109Water && w109Water < w109Add
                        && countExactCalls(w109Grow, Opcodes.INVOKEVIRTUAL, w60Animal, "setAnimalID", "(I)V") == 1
                        && countExactCalls(w109Grow, Opcodes.INVOKEVIRTUAL, w60Animal, "checkForWater", "()Z") == 1
                        && countExactCalls(w109Grow, Opcodes.INVOKEVIRTUAL, w60Animal, "addToWorld", "()V") == 1);
        ClassNode w109Def = classNodeFromJar(jar, "zombie/characters/animals/AnimalDefinitions");
        ClassNode w109AnimalCn = classNodeFromJar(jar, w60Animal);
        failed += check("W109 vanilla 前提：AnimalDefinitions.group 是 public String、IsoAnimal.adef 是 public AnimalDefinitions",
                w109Def.fields.stream().anyMatch(f -> f.name.equals("group") && f.desc.equals("Ljava/lang/String;")
                        && (f.access & Opcodes.ACC_PUBLIC) != 0 && (f.access & Opcodes.ACC_STATIC) == 0)
                        && w109AnimalCn.fields.stream().anyMatch(f -> f.name.equals("adef")
                        && f.desc.equals("Lzombie/characters/animals/AnimalDefinitions;") && (f.access & Opcodes.ACC_PUBLIC) != 0));
        // helper 契約：spare 不刪、不改號、不呼叫原版；growDuplicate 最前面就是 SPARE && spare(parent, newAnimal) → return false。
        MethodNode w109Spare = method(distJava, w60Probe, "spare", w109PairDesc);
        boolean w109NoSide = true;
        for (AbstractInsnNode in : w109Spare.instructions) {
            w109NoSide &= !(in instanceof MethodInsnNode mi && Set.of("checkForChickenpocalypse", "delete", "setAnimalID",
                    "removeFromWorld", "removeFromSquare").contains(mi.name));
        }
        AbstractInsnNode[] w109Head = firstReal(method(distJava, w60Probe, "growDuplicate", w109PairDesc), 8);
        boolean w109HeadOk = isField(w109Head[0], Opcodes.GETSTATIC, w60Probe, "SPARE", "Z") && w109Head[1].getOpcode() == Opcodes.IFEQ
                && isVar(w109Head[2], Opcodes.ALOAD, 0) && isVar(w109Head[3], Opcodes.ALOAD, 1)
                && isCall(w109Head[4], Opcodes.INVOKESTATIC, w60Probe, "spare", w109PairDesc) && w109Head[5].getOpcode() == Opcodes.IFEQ
                && w109Head[6].getOpcode() == Opcodes.ICONST_0 && w109Head[7].getOpcode() == Opcodes.IRETURN;
        failed += check("W109 helper 契約：spare 零個 checkForChickenpocalypse／delete／setAnimalID／removeFrom* 呼叫；"
                        + "growDuplicate 開頭是 SPARE && spare(parent, newAnimal) → return false", w109NoSide && w109HeadOk);
        failed += check("W109 行為測試前提：出貨的 IsoAnimal.checkForChickenpocalypse 與原版文字相同（測試替身經 super 走的就是原版本體）",
                methodText(method(distJava, w60Animal, "checkForChickenpocalypse", w60AnimalArg + "Z"))
                        .equals(methodText(methodFromJar(jar, w60Animal, "checkForChickenpocalypse", w60AnimalArg + "Z"))));

        // ---- W66 畜牧區同步修補（docs/patches.md 2cb）----
        // 存在理由：SyncZonePacket 的 Zone 分支（setData／parse 非畜牧區）不清畜牧區欄位、write 先看 designationZone；
        // 全 jar 只有 removeGrass 用 SyncZone 送草地再生；DesignationZone 建構子以暫時 id 查重。TIS 修掉任一條時紅＝重估撤刀。
        String w66Packet = "zombie/network/packets/SyncZonePacket";
        String w66Zone = "zombie/iso/areas/DesignationZone";
        String w66ZoneDesc = "L" + w66Zone + ";";
        String w66Net = "zombie/network/packets/INetworkPacket";
        String w66PacketType = "zombie/network/PacketTypes$PacketType";
        String w66RelDesc = "(L" + w66PacketType + ";FF[Ljava/lang/Object;)V";
        String w66LoadDesc = "(Ljava/nio/ByteBuffer;I)" + w66ZoneDesc;
        String w66SendDesc = "(L" + w66PacketType + ";Lzombie/core/raknet/UdpConnection;)V";
        String w66Guard = "zombie/mdc/ZoneSyncGuard";
        String w66Log = "zombie/network/packets/MdcSyncZoneLog";
        MethodNode w66SetData = methodFromJar(jar, w66Packet, "setData", "([Ljava/lang/Object;)V");
        MethodNode w66Parse = methodFromJar(jar, w66Packet, "parse",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V");
        MethodNode w66Write = methodFromJar(jar, w66Packet, "write", "(Lzombie/core/network/ByteBufferWriter;)V");
        int w66LastZonePut = -1, w66FirstXPut = Integer.MAX_VALUE, w66ZonePuts = 0, w66I = 0;
        for (AbstractInsnNode in : w66Parse.instructions) {
            if (in.getOpcode() < 0) continue;
            w66I++;
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.owner.equals(w66Packet)) {
                if (f.name.equals("designationZone")) { w66ZonePuts++; w66LastZonePut = w66I; }
                if (f.name.equals("x")) w66FirstXPut = Math.min(w66FirstXPut, w66I);
            }
        }
        int w66SetDataZonePuts = 0;
        for (AbstractInsnNode in : w66SetData.instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.owner.equals(w66Packet)
                    && f.name.equals("designationZone")) w66SetDataZonePuts++;
        }
        AbstractInsnNode w66WriteFirstGet = null;
        for (AbstractInsnNode in : w66Write.instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD) { w66WriteFirstGet = in; break; }
        }
        failed += check("W66 vanilla 前提：SyncZonePacket 的 Zone 分支不清畜牧區欄位（parse 兩個 designationZone 寫入都在 x 之前、setData 只在畜牧區分支寫一次），write 先讀 designationZone",
                w66ZonePuts == 2 && w66LastZonePut < w66FirstXPut && w66SetDataZonePuts == 1
                        && w66WriteFirstGet instanceof FieldInsnNode w66F && w66F.name.equals("designationZone"));
        MethodNode w66Grass = methodFromJar(jar, "zombie/iso/IsoGridSquare", "removeGrass", "()Z");
        java.util.List<String> w66GrassTypes = new java.util.ArrayList<>();
        String w66LastType = null;
        for (AbstractInsnNode in : w66Grass.instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals(w66PacketType)) w66LastType = f.name;
            if (isCall(in, Opcodes.INVOKESTATIC, w66Net, "sendToRelative", w66RelDesc)) w66GrassTypes.add(w66LastType);
        }
        java.util.Map<String, Integer> w66SyncZoneRefs = jarWideFieldRefs(jar, Opcodes.GETSTATIC, w66PacketType, "SyncZone");
        w66SyncZoneRefs.keySet().removeIf(w66Key -> w66Key.startsWith(w66PacketType + "."));
        failed += check("W66 vanilla 前提：removeGrass 恰 2 個 sendToRelative，依序 RegisterZone、SyncZone；全 jar 用 SyncZone 的只有 removeGrass×1、DesignationZone.sync×2、SyncZonePacket.processServer×1（實際 "
                        + w66SyncZoneRefs + "）",
                w66GrassTypes.equals(java.util.List.of("RegisterZone", "SyncZone"))
                        && w66SyncZoneRefs.equals(java.util.Map.of("zombie/iso/IsoGridSquare.removeGrass", 1,
                                w66Zone + ".sync", 2, w66Packet + ".processServer", 1)));
        MethodNode w66Ctor = methodFromJar(jar, w66Zone, "<init>", "(Ljava/lang/String;Ljava/lang/String;IIIIIZ)V");
        MethodInsnNode w66ById = findExactCall(w66Ctor, Opcodes.INVOKESTATIC, w66Zone, "getZoneById", "(Ljava/lang/Double;)" + w66ZoneDesc);
        boolean w66AnimalCtorStraight = true;
        for (AbstractInsnNode in : methodFromJar(jar, "zombie/iso/areas/DesignationZoneAnimal", "<init>",
                "(Ljava/lang/String;IIIIIZ)V").instructions) {
            if (in instanceof JumpInsnNode) w66AnimalCtorStraight = false;
        }
        failed += check("W66 vanilla 前提：DesignationZone 建構子先 Rand.Next 抽暫時 id、getZoneById 不為 null 就跳過 allZones；DesignationZoneAnimal 建構子無條件加進 designationAnimalZoneList",
                countExactCalls(w66Ctor, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "Next", "(I)I") == 1
                        && firstCallIndex(w66Ctor, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "Next", "(I)I")
                                < firstCallIndex(w66Ctor, Opcodes.INVOKESTATIC, w66Zone, "getZoneById", "(Ljava/lang/Double;)" + w66ZoneDesc)
                        && w66ById != null && nextReal(w66ById).getOpcode() == Opcodes.IFNONNULL
                        && w66AnimalCtorStraight);
        MethodNode w66Process = methodFromJar(jar, w66Packet, "processServer", "(L" + w66PacketType + ";Lzombie/core/raknet/UdpConnection;)V");
        failed += check("W66 vanilla 前提：全 jar 恰 3 個 DesignationZone.load（IsoMetaGrid.load、SyncZonePacket.parse、client 的 MetaDataPacket.parse）；processServer 恰 1 個 sendToClients 且在 removeDesignationZone 之前",
                jarWideCallsiteCensus(jar, w66Zone, "load", w66LoadDesc) == 3
                        && countExactCalls(methodFromJar(jar, "zombie/iso/IsoMetaGrid", "load", "(Ljava/nio/ByteBuffer;)V"),
                                Opcodes.INVOKESTATIC, w66Zone, "load", w66LoadDesc) == 1
                        && countExactCalls(w66Parse, Opcodes.INVOKESTATIC, w66Zone, "load", w66LoadDesc) == 1
                        && countExactCalls(methodFromJar(jar, "zombie/network/packets/connection/MetaDataPacket", "parse",
                                "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V"),
                                Opcodes.INVOKESTATIC, w66Zone, "load", w66LoadDesc) == 1
                        && countExactCalls(w66Process, Opcodes.INVOKEVIRTUAL, w66Packet, "sendToClients", w66SendDesc) == 1
                        && firstCallIndex(w66Process, Opcodes.INVOKEVIRTUAL, w66Packet, "sendToClients", w66SendDesc)
                                < firstCallIndex(w66Process, Opcodes.INVOKEVIRTUAL, w66Packet, "removeDesignationZone", "()V"));
        // {class, method, desc, 原呼叫, 改道後}
        String[][] w66Sites = {
                {w66Packet, "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                        "INVOKESTATIC " + w66Zone + ".load " + w66LoadDesc, "INVOKESTATIC " + w66Log + ".load " + w66LoadDesc},
                {w66Packet, "processServer", "(L" + w66PacketType + ";Lzombie/core/raknet/UdpConnection;)V",
                        "INVOKEVIRTUAL " + w66Packet + ".sendToClients " + w66SendDesc,
                        "INVOKESTATIC " + w66Log + ".sendToClients (L" + w66Packet + ";L" + w66PacketType + ";Lzombie/core/raknet/UdpConnection;)V"},
                {"zombie/iso/IsoGridSquare", "removeGrass", "()Z",
                        // 原呼叫是介面靜態方法（Textifier 標 (itf)），改道後是一般類別的 INVOKESTATIC
                        "INVOKESTATIC " + w66Net + ".sendToRelative " + w66RelDesc + " (itf)", "INVOKESTATIC " + w66Guard + ".sendToRelative " + w66RelDesc},
                {"zombie/iso/IsoMetaGrid", "load", "(Ljava/nio/ByteBuffer;)V",
                        "INVOKESTATIC " + w66Zone + ".load " + w66LoadDesc, "INVOKESTATIC " + w66Guard + ".load " + w66LoadDesc}};
        boolean w66Patched = true;
        for (String[] s : w66Sites) {
            w66Patched &= methodText(methodFromJar(jar, s[0], s[1], s[2])).replace(s[3], s[4])
                    .equals(methodText(method(distJava, s[0], s[1], s[2])));
        }
        failed += check("W66 手術後：parse、processServer、removeGrass×2、IsoMetaGrid.load 同形改道，其餘指令與 frames 保留", w66Patched);
        failed += check("W66 helper 契約：每個原方法在 helper 內恰呼叫 1 次；封包載入經 ZoneSyncGuard.load、不直接呼叫原 load",
                countExactCalls(method(distJava, w66Guard, "sendToRelative", w66RelDesc), Opcodes.INVOKESTATIC, w66Net, "sendToRelative", w66RelDesc) == 1
                        && countExactCalls(method(distJava, w66Guard, "load", w66LoadDesc), Opcodes.INVOKESTATIC, w66Zone, "load", w66LoadDesc) == 1
                        && countExactCalls(method(distJava, w66Log, "load", w66LoadDesc), Opcodes.INVOKESTATIC, w66Guard, "load", w66LoadDesc) == 1
                        && countExactCalls(method(distJava, w66Log, "load", w66LoadDesc), Opcodes.INVOKESTATIC, w66Zone, "load", w66LoadDesc) == 0
                        && countExactCalls(method(distJava, w66Log, "sendToClients",
                                "(L" + w66Packet + ";L" + w66PacketType + ";Lzombie/core/raknet/UdpConnection;)V"),
                                Opcodes.INVOKEVIRTUAL, w66Packet, "sendToClients", w66SendDesc) == 1);

        // ---- W67 安全屋內的畜牧區只有成員能刪（docs/patches.md 2cc；掛在 W66 改道的 processServer.sendToClients 上）----
        // 拒絕靠的是原版 processServer 在轉發之後才讀 zoneAdded：helper 設成 true，原版就不呼叫 removeDesignationZone。
        String w67Guard = "zombie/mdc/ZoneDeleteGuard";
        String w67House = "zombie/iso/areas/SafeHouse";
        int w67ZoneAddedGets = 0, w67GetAt = -1, w67I = 0;
        boolean w67Ifne = false;
        for (AbstractInsnNode in : w66Process.instructions) {
            if (in.getOpcode() < 0) continue;
            w67I++;
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals(w66Packet) && f.name.equals("zoneAdded")) {
                w67ZoneAddedGets++;
                w67GetAt = w67I;
                w67Ifne = nextReal(in) != null && nextReal(in).getOpcode() == Opcodes.IFNE;
            }
        }
        failed += check("W67 vanilla 前提：processServer 恰一個 zoneAdded 讀取，在 sendToClients 之後、removeDesignationZone 之前，緊接 ifne",
                w67ZoneAddedGets == 1 && w67Ifne
                        && firstCallIndex(w66Process, Opcodes.INVOKEVIRTUAL, w66Packet, "sendToClients", w66SendDesc) < w67GetAt
                        && w67GetAt < firstCallIndex(w66Process, Opcodes.INVOKEVIRTUAL, w66Packet, "removeDesignationZone", "()V"));
        boolean w67Vanilla;
        try {
            MethodNode w67Allowed = methodFromJar(jar, w67House, "playerAllowed", "(Ljava/lang/String;)Z");
            MethodNode w67SetData = methodFromJar(jar, w66Packet, "setData", "([Ljava/lang/Object;)V");
            int w67AddedPuts = 0;
            boolean w67BoolCast = false;
            for (AbstractInsnNode in : w67SetData.instructions) {
                if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.name.equals("zoneAdded")) w67AddedPuts++;
                if (in instanceof TypeInsnNode t && t.getOpcode() == Opcodes.CHECKCAST && t.desc.equals("java/lang/Boolean")) w67BoolCast = true;
            }
            methodFromJar(jar, "zombie/network/chat/ChatServer", "sendMessageToServerChat", "(Lzombie/core/raknet/UdpConnection;Ljava/lang/String;)V");
            w67Vanilla = countExactCalls(w67Allowed, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "contains", "(Ljava/lang/Object;)Z") == 1
                    && countExactCalls(w67Allowed, Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z") == 1
                    && w67AddedPuts == 1 && w67BoolCast
                    && countExactCalls(w66Write, Opcodes.INVOKEVIRTUAL, w66Zone, "save", "(Ljava/nio/ByteBuffer;)V") == 1;
        } catch (java.util.NoSuchElementException | NullPointerException e) {
            w67Vanilla = false;
        }
        failed += check("W67 vanilla 前提：SafeHouse.playerAllowed(String) 只看成員名單與屋主；setData 以 values[1] 設 zoneAdded、write 用 DesignationZone.save 送整筆；ChatServer.sendMessageToServerChat(連線, 文字) 存在",
                w67Vanilla);
        MethodNode w67Send = method(distJava, w66Log, "sendToClients",
                "(L" + w66Packet + ";L" + w66PacketType + ";Lzombie/core/raknet/UdpConnection;)V");
        int w67AddedWrites = 0;
        for (AbstractInsnNode in : w67Send.instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.owner.equals(w66Packet) && f.name.equals("zoneAdded")) w67AddedWrites++;
        }
        String w67DenialDesc = "(L" + w66Zone + ";Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;";
        String w67RejectDesc = "(L" + w66Zone + ";Lzombie/core/raknet/UdpConnection;)V";
        ClassNode w67GuardClass = classNode(distJava, w67Guard);
        MethodNode w67Reject = method(distJava, w67Guard, "reject", w67RejectDesc);
        int w67Caps = 0;
        for (AbstractInsnNode in : method(distJava, w67Guard, "denial", w67DenialDesc).instructions) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals("zombie/characters/Capability")
                    && f.name.equals("CanSetupSafehouses")) w67Caps++;
        }
        failed += check("W67 helper 契約：轉發前恰一次 denial、拒絕時恰一次寫 zoneAdded 與一次 reject；reject 逐塊 setData＋sendToClient 補送、一次聊天提示；成員判斷只走 playerAllowed、管理員看 CanSetupSafehouses",
                countExactCalls(w67Send, Opcodes.INVOKESTATIC, w67Guard, "denial", w67DenialDesc) == 1
                        && countExactCalls(w67Send, Opcodes.INVOKESTATIC, w67Guard, "reject", w67RejectDesc) == 1
                        && w67AddedWrites == 1
                        && firstCallIndex(w67Send, Opcodes.INVOKESTATIC, w67Guard, "denial", w67DenialDesc)
                                < firstCallIndex(w67Send, Opcodes.INVOKEVIRTUAL, w66Packet, "sendToClients", w66SendDesc)
                        && countExactCalls(w67Reject, Opcodes.INVOKEVIRTUAL, w66Packet, "setData", "([Ljava/lang/Object;)V") == 1
                        && countExactCalls(w67Reject, Opcodes.INVOKEVIRTUAL, w66Packet, "sendToClient",
                                "(L" + w66PacketType + ";Lzombie/network/IConnection;)V") == 1
                        && countExactCalls(w67Reject, Opcodes.INVOKEVIRTUAL, "zombie/network/chat/ChatServer", "sendMessageToServerChat",
                                "(Lzombie/core/raknet/UdpConnection;Ljava/lang/String;)V") == 1
                        && classWideCalls(w67GuardClass, Opcodes.INVOKEVIRTUAL, w67House, "playerAllowed", "(Ljava/lang/String;)Z") == 1
                        && w67Caps == 1);

        // ---- W69 實體 ID 撞號時照常移除（docs/patches.md 2ce；掛在 W35 的 GameEntity ClassPatch）----
        // 存在理由（42.22.2 重估）：42.21 的「地板一律算序號 0」與「ID 表沒有它就 return、不離開 engine」已由 TIS 修掉
        // （getEntityNetID 不再呼叫 isFloor；UnregisterEntity 開頭先 Engine.removeEntity）。同格物件被移走、序號往前移也
        // 不撞號（checkEntityIDChange 換號遇到新號被佔會先讓佔號物件自己換號，MdcEntityIdGuardTest 釘住）。仍成立的是：
        // 真的撞號（ID 表那一格存的是別的實體；42.22.2 只剩推論中的來源、沒有實例）時原版丟 Stored entity mismatch
        // （佔號物件的登記被拿掉）；ID 未登記時原版離開 engine 但不取消登記、不轉存。
        // 下列任一條紅＝TIS 又改了這段，重估撤刀。
        String w69Mgr = "zombie/entity/GameEntityManager";
        String w69Ge = "zombie/entity/GameEntity";
        String w69Guard = "zombie/entity/MdcEntityIdGuard";
        String w69Desc = "(L" + w69Ge + ";Z)V";
        MethodNode w69Unreg = methodFromJar(jar, w69Mgr, "UnregisterEntity", w69Desc);
        int w69Mismatch = 0;
        boolean w69Throws = false;
        for (AbstractInsnNode in : w69Unreg.instructions) {
            if (in instanceof LdcInsnNode l && "Stored entity mismatch".equals(l.cst)) {
                w69Mismatch++;
                AbstractInsnNode w69Next = nextReal(nextReal(in));
                w69Throws = isCall(nextReal(in), Opcodes.INVOKESPECIAL, "java/lang/RuntimeException", "<init>", "(Ljava/lang/String;)V")
                        && w69Next != null && w69Next.getOpcode() == Opcodes.ATHROW;
            }
        }
        failed += check("W69 vanilla 前提：UnregisterEntity(GameEntity,Z) 恰一處 new RuntimeException(\"Stored entity mismatch\") 並 athrow，兩條分支各一次 LongMap.remove，開頭先 Engine.removeEntity 一次",
                w69Mismatch == 1 && w69Throws
                        && countExactCalls(w69Unreg, Opcodes.INVOKEVIRTUAL, "zombie/entity/util/LongMap", "remove", "(J)Ljava/lang/Object;") == 2
                        && countExactCalls(w69Unreg, Opcodes.INVOKEVIRTUAL, "zombie/entity/Engine", "removeEntity", "(L" + w69Ge + ";)V") == 1);
        MethodNode w69NetId = methodFromJar(jar, "zombie/iso/IsoObject", "getEntityNetID", "()J");
        MethodNode w69Change = methodFromJar(jar, w69Mgr, "checkEntityIDChange", "(L" + w69Ge + ";JJ)V");
        failed += check("W69 vanilla 前提：getEntityNetID 不再看 isFloor（42.22 地板用實際序號），序號變了才經 checkEntityIDChange 換號；換號遇到新號被佔只記錯誤（put 恰 1、error 恰 2）",
                countExactCalls(w69NetId, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoObject", "isFloor", "()Z") == 0
                        && countExactCalls(w69NetId, Opcodes.INVOKESTATIC, w69Mgr, "checkEntityIDChange", "(L" + w69Ge + ";JJ)V") == 1
                        && countExactCalls(w69Change, Opcodes.INVOKEVIRTUAL, "zombie/entity/util/LongMap", "put", "(JLjava/lang/Object;)Ljava/lang/Object;") == 1
                        && countExactCalls(w69Change, Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType", "error", "(Ljava/lang/String;[Ljava/lang/Object;)V") == 2);
        List<String> w69Callers = jarWideCallers(jar, Opcodes.INVOKESTATIC, w69Mgr, "UnregisterEntity", w69Desc);
        failed += check("W69 呼叫點清冊：全 jar 對 UnregisterEntity(GameEntity,Z) 只有 GameEntity.removeFromWorld(Z) 與單參數多載各 1（實際 " + w69Callers + "）",
                w69Callers.equals(List.of(w69Ge + ".removeFromWorld(Z)V", w69Mgr + ".UnregisterEntity(L" + w69Ge + ";)V")));
        failed += check("W69 手術後：removeFromWorld(Z) 的 UnregisterEntity 同形改道 MdcEntityIdGuard.unregister，其餘指令與 frames 保留",
                methodText(methodFromJar(jar, w69Ge, "removeFromWorld", "(Z)V"))
                        .replace("INVOKESTATIC " + w69Mgr + ".UnregisterEntity " + w69Desc, "INVOKESTATIC " + w69Guard + ".unregister " + w69Desc)
                        .equals(methodText(method(distJava, w69Ge, "removeFromWorld", "(Z)V"))));
        MethodNode w69Helper = method(distJava, w69Guard, "unregister", w69Desc);
        failed += check("W69 helper 契約：unregister 內呼叫原版 UnregisterEntity(GameEntity,Z)（直通與修補兩條路），不呼叫單參數多載、不自己丟例外",
                countExactCalls(w69Helper, Opcodes.INVOKESTATIC, w69Mgr, "UnregisterEntity", w69Desc) == 3
                        && countExactCalls(w69Helper, Opcodes.INVOKESTATIC, w69Mgr, "UnregisterEntity", "(L" + w69Ge + ";)V") == 0
                        && countNew(w69Helper, "java/lang/RuntimeException") == 0);

        // ---- W70 Bandit Raid 劇情無限迴圈（docs/patches.md 2cf）----
        // 存在理由：randomizeDeadSurvivor 唯一 Math.floor 算出 size（d2i／istore s），之後的外層迴圈 iload i／iload s／if_icmpge，
        // 迴圈體內又有 iconst_0／istore i（內層放屍體迴圈重用同一個計數器）＝50–100 間房永遠跑不完。TIS 修掉時紅＝重估撤刀。
        String w70Raid = "zombie/randomizedWorld/randomizedDeadSurvivor/RDSBanditRaid";
        String w70Guard = "zombie/mdc/BanditRaidLoopGuard";
        String w70Desc = "(Lzombie/iso/BuildingDef;)V";
        MethodNode w70Vanilla = methodFromJar(jar, w70Raid, "randomizeDeadSurvivor", w70Desc);
        AbstractInsnNode w70Floor = firstCall(w70Vanilla, Opcodes.INVOKESTATIC, "java/lang/Math", "floor", "(D)D");
        AbstractInsnNode w70D2i = w70Floor == null ? null : nextReal(w70Floor);
        AbstractInsnNode w70Store = w70D2i == null ? null : nextReal(w70D2i);
        int w70SizeSlot = w70D2i != null && w70D2i.getOpcode() == Opcodes.D2I && w70Store instanceof VarInsnNode w70S
                && w70S.getOpcode() == Opcodes.ISTORE ? w70S.var : -1;
        int w70Counter = -1;
        LabelNode w70Exit = null;
        boolean w70Reused = false;
        for (AbstractInsnNode in = w70Store; in != null; in = in.getNext()) {
            if (w70Exit == null && in instanceof VarInsnNode a && a.getOpcode() == Opcodes.ILOAD
                    && nextReal(a) instanceof VarInsnNode b && b.getOpcode() == Opcodes.ILOAD && b.var == w70SizeSlot
                    && nextReal(b) instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IF_ICMPGE) {
                w70Counter = a.var;
                w70Exit = j.label;
                in = j;
            } else if (w70Exit != null && in == w70Exit) {
                break;
            } else if (w70Exit != null && in.getOpcode() == Opcodes.ICONST_0
                    && nextReal(in) instanceof VarInsnNode s && s.getOpcode() == Opcodes.ISTORE && s.var == w70Counter) {
                w70Reused = true;
            }
        }
        failed += check("W70 vanilla 前提：randomizeDeadSurvivor 恰一個 Math.floor 算出 size，之後的外層迴圈體內有內層迴圈把同一個計數器歸零（slot "
                        + w70Counter + "）",
                countExactCalls(w70Vanilla, Opcodes.INVOKESTATIC, "java/lang/Math", "floor", "(D)D") == 1
                        && w70SizeSlot >= 0 && w70Counter >= 0 && w70Reused);
        failed += check("W70 手術後：唯一 Math.floor 同形改道 BanditRaidLoopGuard.floor，其餘指令與 frames 保留；RDSBanditRaid 其餘方法不變",
                methodText(w70Vanilla).replace("INVOKESTATIC java/lang/Math.floor (D)D", "INVOKESTATIC " + w70Guard + ".floor (D)D")
                        .equals(methodText(method(distJava, w70Raid, "randomizeDeadSurvivor", w70Desc)))
                        && classNodeFromJar(jar, w70Raid).methods.stream()
                                .filter(m -> !(m.name + m.desc).equals("randomizeDeadSurvivor" + w70Desc))
                                .allMatch(m -> {
                                    try {
                                        return methodText(m).equals(methodText(method(distJava, w70Raid, m.name, m.desc)));
                                    } catch (Exception e) {
                                        return false;
                                    }
                                }));
        failed += check("W70 helper 契約：floor 內恰一次 Math.floor",
                countExactCalls(method(distJava, w70Guard, "floor", "(D)D"), Opcodes.INVOKESTATIC, "java/lang/Math", "floor", "(D)D") == 1);
        failed += checkIsoObjectGate(jar, distJava);
        failed += checkIsoObjectRemoveDefer(jar, distJava);
        failed += checkActionValidation(jar, distJava);
        failed += checkZombieReuseOwner(jar, distJava);
        // W82（checkLightSettings）已於 42.23.0-RC2 退役（官方已修）
        failed += checkItemModDataGuard(jar, distJava);
        failed += checkItemStatsGuard(jar, distJava);
        failed += checkItemRangeGuard(jar, distJava);
        failed += checkReadPagesGuard(jar, distJava);
        failed += checkClothingStateGuard(jar, distJava);
        failed += checkObjectModDataGuard(jar, distJava);
        // W103（checkWornItemGuard）已於 42.23.0-RC2 退役（官方已修：SyncClothingPacket.process 僅 client 才 CreateItem，
        // lambda$process$0 保留伺服器端繃帶／傷口，processServer 轉發前改由 this.set(player) 重建）
        failed += checkTransactionExtraGuard(jar, distJava);
        failed += checkEntityEngineGuard(jar, distJava);
        failed += checkPlayerLosFilter(jar, distJava);
        failed += checkVehicleScope(jar, distJava);
        failed += checkWorldMapVisibilityIndex(jar, distJava);
        failed += checkMapFolderGuard(jar, distJava);
        failed += checkPveDeathLog(jar, distJava);
        failed += checkFallDirtSync(jar, distJava);
        failed += checkBleedBloodSync(jar, distJava);
        failed += checkCommandLogGuard(jar, distJava);
        failed += checkLogRotate(jar, distJava);
        failed += checkLogLineGuard(jar, distJava);
        failed += checkNameGuard(jar, distJava);
        failed += checkHutchUnload(jar, distJava);
        failed += checkDiceCardReply(jar, distJava);
        failed += checkListingQuery(jar, distJava);
        failed += checkVehicleUpdateCuts(jar, distJava);
        failed += checkAnimalCuts(jar, distJava);
        failed += checkTeleportWatch(jar, distJava);
        failed += checkSteamIpBan(jar, distJava);
        failed += surfaceOffsetChecks(distJava, jar, false);
        failed += checkAnimalSyncLock(jar, distJava);
        failed += checkZoneNetMemo(jar, distJava);
        failed += checkCorpseItemBuffer(jar, distJava, false);

        // ---- W74 尋路執行緒觀測（docs/patches.md 2ci）----
        // 存在理由：判讀依賴原版每輪先跑 chunk／格子／載具／請求四個任務佇列（8 個 poll）、再 PathfindNative.update()、
        // 之後最多 2 個請求（iconst_2／istore_2 緊接 update），Sync 週期 50 ms；findPath(PathFindRequest) 是唯一 native
        // 尋路入口，PathRequestTask.execute 是唯一把請求放進優先佇列的地方。任一前提變了，beat 的輪次與重建分組要重新解讀。
        String w74Pkg = "zombie/pathfind/nativeCode/";
        String w74Thread = w74Pkg + "PathfindNativeThread";
        String w74Task = w74Pkg + "PathRequestTask";
        String w74Native = w74Pkg + "PathfindNative";
        String w74Probe = w74Pkg + "MdcPathfindProbe";
        String w74Req = "L" + w74Pkg + "PathFindRequest;";
        String w74Clq = "java/util/concurrent/ConcurrentLinkedQueue";
        String w74FindDesc = "(" + w74Req + "Ljava/nio/ByteBuffer;Z)I";
        String w74AddDesc = "(" + w74Req + "I)V";
        MethodNode w74UpdateVanilla = methodFromJar(jar, w74Thread, "updateThread", "()V");
        MethodNode w74FindVanilla = methodFromJar(jar, w74Thread, "findPath", "(" + w74Req + ")V");
        MethodNode w74ExecVanilla = methodFromJar(jar, w74Task, "execute", "()V");
        AbstractInsnNode w74UpdateCall = firstCall(w74UpdateVanilla, Opcodes.INVOKESTATIC, w74Native, "update", "()V");
        AbstractInsnNode w74Two = w74UpdateCall == null ? null : nextReal(w74UpdateCall);
        AbstractInsnNode w74Store = w74Two == null ? null : nextReal(w74Two);
        failed += check("W74 vanilla 前提：updateThread 恰 8 個 ConcurrentLinkedQueue.poll、1 個 PathfindNative.update 緊接 requestsPerUpdate = 2"
                        + "（iconst_2／istore），每輪恰 1 個 RequestQueue.isEmpty 迴圈",
                countExactCalls(w74UpdateVanilla, Opcodes.INVOKEVIRTUAL, w74Clq, "poll", "()Ljava/lang/Object;") == 8
                        && countExactCalls(w74UpdateVanilla, Opcodes.INVOKESTATIC, w74Native, "update", "()V") == 1
                        && w74Two != null && w74Two.getOpcode() == Opcodes.ICONST_2
                        && w74Store instanceof VarInsnNode w74S && w74S.getOpcode() == Opcodes.ISTORE
                        && countExactCalls(w74UpdateVanilla, Opcodes.INVOKEVIRTUAL, w74Pkg + "RequestQueue", "isEmpty", "()Z") == 1);
        failed += check("W74 vanilla 前提：Sync.endFrame 週期 50,000,000 ns（20 輪/s）",
                countLongConst(methodFromJar(jar, w74Thread + "$Sync", "endFrame", "()V"), 50_000_000L) == 1);
        failed += check("W74 vanilla 前提：findPath(PathFindRequest) 恰 1 個 PathfindNative.findPath；PathRequestTask.execute 恰 1 個 addRequest",
                countExactCalls(w74FindVanilla, Opcodes.INVOKEVIRTUAL, w74Native, "findPath", w74FindDesc) == 1
                        && countExactCalls(w74ExecVanilla, Opcodes.INVOKEVIRTUAL, w74Thread, "addRequest", w74AddDesc) == 1);
        String w74PollVanilla = "INVOKEVIRTUAL " + w74Clq + ".poll ()Ljava/lang/Object;";
        String w81Gate = w74Pkg + "MdcPathfindGate";
        String w74PollGate = "INVOKESTATIC " + w81Gate + ".poll (L" + w74Clq + ";)Ljava/lang/Object;";
        Set<String> w74Touched = Set.of(w74Thread + ".updateThread()V", w74Thread + ".findPath(" + w74Req + ")V",
                w74Task + ".execute()V");
        boolean w74OthersSame = true;
        for (String w74Cls : List.of(w74Thread, w74Task)) {
            for (MethodNode w74M : classNodeFromJar(jar, w74Cls).methods) {
                if (!w74Touched.contains(w74Cls + "." + w74M.name + w74M.desc)) {
                    w74OthersSame &= methodText(w74M).equals(methodText(method(distJava, w74Cls, w74M.name, w74M.desc)));
                }
            }
        }
        failed += check("W74／W81 手術後：updateThread 8 個 poll 與 update 同形改道 MdcPathfindGate，findPath 的 native findPath、"
                        + "execute 的 addRequest 同形改道 MdcPathfindProbe，其餘指令與 frames 保留；兩個 class 其餘方法不變",
                methodText(w74UpdateVanilla).replace(w74PollVanilla, w74PollGate)
                        .replace("INVOKESTATIC " + w74Native + ".update ()V", "INVOKESTATIC " + w81Gate + ".update ()V")
                        .equals(methodText(method(distJava, w74Thread, "updateThread", "()V")))
                        && methodText(w74FindVanilla).replace("INVOKEVIRTUAL " + w74Native + ".findPath " + w74FindDesc,
                                "INVOKESTATIC " + w74Probe + ".findPath (L" + w74Native + ";" + w74FindDesc.substring(1))
                        .equals(methodText(method(distJava, w74Thread, "findPath", "(" + w74Req + ")V")))
                        && methodText(w74ExecVanilla).replace("INVOKEVIRTUAL " + w74Thread + ".addRequest " + w74AddDesc,
                                "INVOKESTATIC " + w74Probe + ".addRequest (L" + w74Thread + ";" + w74AddDesc.substring(1))
                        .equals(methodText(method(distJava, w74Task, "execute", "()V")))
                        && w74OthersSame);
        failed += check("W74 helper 契約：poll／update／addRequest 各恰一次呼叫原版，findPath 的 on／off 兩條路各一次",
                countExactCalls(method(distJava, w74Probe, "poll", "(L" + w74Clq + ";)Ljava/lang/Object;"),
                        Opcodes.INVOKEVIRTUAL, w74Clq, "poll", "()Ljava/lang/Object;") == 1
                        && countExactCalls(method(distJava, w74Probe, "update", "()V"), Opcodes.INVOKESTATIC, w74Native, "update", "()V") == 1
                        && countExactCalls(method(distJava, w74Probe, "findPath", "(L" + w74Native + ";" + w74FindDesc.substring(1)),
                                Opcodes.INVOKEVIRTUAL, w74Native, "findPath", w74FindDesc) == 2
                        && countExactCalls(method(distJava, w74Probe, "addRequest", "(L" + w74Thread + ";" + w74AddDesc.substring(1)),
                                Opcodes.INVOKEVIRTUAL, w74Thread, "addRequest", w74AddDesc) == 1);

        // ---- W81 尋路世界變動批次化閘門（docs/patches.md 2cp）----
        // 存在理由：閘門開的輪次在 helper 裡照原版 chunk 迴圈本體（execute、taskReturnQueue.add）排空、拿掉每輪 10 個
        // ChunkUpdateTask 的上限；關閉時讓 shouldWait 回 false、以 Sync 20 Hz 空轉。任一前提變了，排空與空轉成本要重估。
        AbstractInsnNode[] w81Head = firstReal(w74UpdateVanilla, 2);
        AbstractInsnNode w81Store2 = w74Store;
        failed += check("W81 vanilla 前提：updateThread offset 0 是 bipush 10／istore_1（每輪 10 個 ChunkUpdateTask），"
                        + "chunk 迴圈恰 1 個 instanceof ChunkUpdateTask 與 iinc 1 -1；請求迴圈 iconst_2／istore_2",
                w81Head[0] instanceof IntInsnNode w81B && w81B.getOpcode() == Opcodes.BIPUSH && w81B.operand == 10
                        && w81Head[1] instanceof VarInsnNode w81S1 && w81S1.getOpcode() == Opcodes.ISTORE && w81S1.var == 1
                        && countInsns(w74UpdateVanilla, in -> in instanceof TypeInsnNode t && t.getOpcode() == Opcodes.INSTANCEOF
                                && t.desc.equals(w74Pkg + "ChunkUpdateTask")) == 1
                        && countInsns(w74UpdateVanilla, in -> in instanceof org.objectweb.asm.tree.IincInsnNode ii
                                && ii.var == 1 && ii.incr == -1) == 1
                        && w81Store2 instanceof VarInsnNode w81S2 && w81S2.var == 2);
        MethodNode w81SyncInit = methodFromJar(jar, w74Thread + "$Sync", "<init>", "()V");
        AbstractInsnNode w81Period = null;
        for (AbstractInsnNode in = w81SyncInit.instructions.getFirst(); in != null; in = in.getNext()) {
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.name.equals("period")) {
                w81Period = prevReal(in);
            }
        }
        failed += check("W81 vanilla 前提：PathfindNativeThread$Sync.period 仍是 50000000L（閘門關閉時空轉 20 Hz）",
                w81Period instanceof LdcInsnNode w81L && Long.valueOf(50_000_000L).equals(w81L.cst));
        failed += check("W81 vanilla 前提：shouldWait 只看 stop、四個任務佇列與 RequestQueue（閘門關閉而佇列非空時不睡）",
                countExactCalls(methodFromJar(jar, w74Thread, "shouldWait", "()Z"), Opcodes.INVOKEVIRTUAL, w74Clq, "isEmpty", "()Z") == 4);
        String w81PollDesc = "(L" + w74Clq + ";)Ljava/lang/Object;";
        MethodNode w81Poll = method(distJava, w81Gate, "poll", w81PollDesc);
        MethodNode w81Update = method(distJava, w81Gate, "update", "()V");
        failed += check("W81 helper 契約：gate.poll 只經 MdcPathfindProbe.poll 取任務（不直接 CLQ.poll）、排空恰 1 個 execute＋1 個 add，"
                        + "沒有 catch；gate.update 恰 1 次 MdcPathfindProbe.update、不直接呼叫 native update",
                countExactCalls(w81Poll, Opcodes.INVOKEVIRTUAL, w74Clq, "poll", "()Ljava/lang/Object;") == 0
                        && countExactCalls(w81Poll, Opcodes.INVOKESTATIC, w74Probe, "poll", w81PollDesc) == 4
                        && countExactCalls(w81Poll, Opcodes.INVOKEINTERFACE, w74Pkg + "IPathfindTask", "execute", "()V") == 1
                        && countExactCalls(w81Poll, Opcodes.INVOKEVIRTUAL, w74Clq, "add", "(Ljava/lang/Object;)Z") == 1
                        && w81Poll.tryCatchBlocks.isEmpty()
                        && countExactCalls(w81Update, Opcodes.INVOKESTATIC, w74Probe, "update", "()V") == 1
                        && countExactCalls(w81Update, Opcodes.INVOKESTATIC, w74Native, "update", "()V") == 0);

        if (failed > 0) {
            System.exit(1);
        }
        System.out.println("守衛語意驗證全數通過");
    }

    /**
     * Client patch 驗證。相容版（client-compat，PatchConfig.clientCompat）只含 BaseVehicle、VehiclePacket、VirtualVehicle、
     * SymbolsRenderData、WorldMapBaseSymbol、InventoryItem 的修補；PZ_Optimization 也換的 class（貼圖、WorldStreamer、
     * AnimationPlayer、IsoChunk 等）只在完整版驗。
     */
    static int clientChecks(Path distJava, Path jar, boolean lowmem, boolean compat) throws Exception {
        int failed = compat ? 0 : textureAndStreamChecks(distJava, jar, lowmem);
        failed += check("PatchInfo 版本指紋已生成且四個常數非空（client）",
                patchInfoOk(distJava, "client"));
        failed += vehicleChecks(distJava, jar, compat);
        failed += mapSymbolMemoChecks(distJava, jar);
        failed += checkCorpseItemBuffer(jar, distJava, true);
        if (!compat) {
            failed += metaGridLockChecks(distJava, jar);
            failed += bloodSplatChecks(distJava, jar);
            failed += surfaceOffsetChecks(distJava, jar, true);
            failed += heldItemEquipChecks(distJava, jar);
            failed += vehicleLightIdChecks(distJava, jar);
        }
        return failed;
    }

    /**
     * TextureIDAssetManager.waitFileTask 門檻＋觀測改道、貼圖洩漏根治、chunk 串流觀測（完整版）：
     * vanilla 前提守門（jar 內恰一個 getBytesAllocated＋恰一個 52428800L，PZ 改寫此方法
     * 時建置失敗而非默默錯位）、patched 全序鎖、helper 常數與 bytecode 常數連動、
     * 以及 helper passthrough 對真實 DirectBufferAllocator 水位的行為 smoke。
     */
    static int textureAndStreamChecks(Path distJava, Path jar, boolean lowmem) throws Exception {
        int failed = 0;
        String texCls = "zombie/core/textures/TextureIDAssetManager";
        String guardCls = "zombie/mdc/TexturePipelineGuard";
        String dba = "zombie/core/utils/DirectBufferAllocator";
        // variant 分流（顯式 mode，與 Patcher 的 client/client-lowmem 同源）：
        // lowmem＝不做 constChange（門檻維持 vanilla 64MB）＋redirect 指向 LowMem 入口
        // （effective 門檻烘進 helper，橫幅/stall 分類以實際生效值計）。
        String observedName = lowmem ? "bytesAllocatedObservedLowMem" : "bytesAllocatedObserved";
        long effectiveConst = lowmem ? 67108864L : 4294967296L;

        MethodNode vanillaWait = methodFromJar(jar, texCls, "waitFileTask", "()V");
        failed += check("vanilla 前提：waitFileTask 恰一個 getBytesAllocated 與 67108864L",
                countExactCalls(vanillaWait, Opcodes.INVOKESTATIC, dba, "getBytesAllocated", "()J") == 1
                && countLongConst(vanillaWait, 67108864L) == 1
                && countLongConst(vanillaWait, 4294967296L) == 0);

        MethodNode wait = method(distJava, texCls, "waitFileTask", "()V");
        failed += check("觀測改道恰一次（" + observedName + "）且原 getBytesAllocated 歸零",
                countExactCalls(wait, Opcodes.INVOKESTATIC, guardCls, observedName, "()J") == 1
                && countExactCalls(wait, Opcodes.INVOKESTATIC, dba, "getBytesAllocated", "()J") == 0);
        failed += check(lowmem ? "lowmem：門檻維持 64MB 且無 4GB" : "門檻常數已改 4GB 且 64MB 歸零",
                countLongConst(wait, effectiveConst) == 1
                && countLongConst(wait, lowmem ? 4294967296L : 67108864L) == 0);

        AbstractInsnNode obsCall = firstCall(wait, Opcodes.INVOKESTATIC, guardCls, observedName, "()J");
        AbstractInsnNode w1 = obsCall == null ? null : nextReal(obsCall);
        AbstractInsnNode w2 = w1 == null ? null : nextReal(w1);
        AbstractInsnNode w3 = w2 == null ? null : nextReal(w2);
        boolean seq = obsCall != null
                && w1 instanceof LdcInsnNode l1 && l1.cst instanceof Long lv && lv == effectiveConst
                && w2 != null && w2.getOpcode() == Opcodes.LCMP
                && w3 != null && w3.getOpcode() == Opcodes.IFLE;
        failed += check("waitFileTask 全序鎖（observed→effective 門檻→lcmp→ifle）", seq);
        failed += check("sleep(20) 迴圈保留",
                countExactCalls(wait, Opcodes.INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V") == 1
                && countLongConst(wait, 20L) == 1);
        failed += check("InterruptedException handler 區間保留（vanilla 與 patched 各恰一個）",
                vanillaWait.tryCatchBlocks != null && vanillaWait.tryCatchBlocks.size() == 1
                && "java/lang/InterruptedException".equals(vanillaWait.tryCatchBlocks.get(0).type)
                && wait.tryCatchBlocks != null && wait.tryCatchBlocks.size() == 1
                && "java/lang/InterruptedException".equals(wait.tryCatchBlocks.get(0).type));

        try (URLClassLoader patched = new URLClassLoader(
                new URL[]{ distJava.toUri().toURL(), jar.toUri().toURL() },
                ClassLoader.getPlatformClassLoader())) {
            Class<?> guard = Class.forName("zombie.mdc.TexturePipelineGuard", true, patched);
            failed += check("helper 門檻常數與 bytecode 常數連動（64MB/4GB）",
                    guard.getDeclaredField("VANILLA_LIMIT_BYTES").getLong(null) == 67108864L
                    && guard.getDeclaredField("PATCHED_LIMIT_BYTES").getLong(null) == 4294967296L);

            Class<?> alloc = Class.forName("zombie.core.utils.DirectBufferAllocator", true, patched);
            Method observed = guard.getMethod("bytesAllocatedObserved");
            Method direct = alloc.getMethod("getBytesAllocated");
            long before = (Long)observed.invoke(null);
            Object wrapped = alloc.getMethod("allocate", int.class).invoke(null, 1024 * 1024);
            long during = (Long)observed.invoke(null);
            long directDuring = (Long)direct.invoke(null);
            wrapped.getClass().getMethod("dispose").invoke(wrapped);
            long after = (Long)observed.invoke(null);
            failed += check("helper passthrough 與真實水位一致（allocate 1MB → dispose 歸零）",
                    before == 0L && during == directDuring && during >= 1024 * 1024 && after == 0L);
        }

        // ---- v2.0 貼圖洩漏根治：vanilla 前提守門＋head-call 全序＋avatar redirect ----
        String leakGuard = "zombie/core/textures/MinidoracatTextureLeakGuard";
        String imgCls = "zombie/core/textures/ImageData";
        String tidCls = "zombie/core/textures/TextureID";
        String imgHelperDesc = "(Lzombie/core/textures/ImageData;)V";
        String avatarDesc = "(J)Lzombie/core/textures/ImageData;";

        MethodNode vDispose = methodFromJar(jar, imgCls, "dispose", "()V");
        MethodNode vGetData = methodFromJar(jar, imgCls, "getData", "()Lzombie/core/textures/MipMapLevel;");
        MethodNode vFree = methodFromJar(jar, tidCls, "freeMemory", "()V");
        MethodNode vAvatar = methodFromJar(jar, tidCls, "createSteamAvatar",
                "(J)Lzombie/core/textures/TextureID;");
        failed += check("vanilla 前提：dispose 未觸碰 frames（TIS 未自行修復）",
                countFieldTouches(vDispose, imgCls, "frames") == 0);
        failed += check("vanilla 前提：getData 含固定 64MB 配置、freeMemory 僅斷引用、avatar 呼叫恰一",
                countIntConst(vGetData, 67108864) == 1
                && countFieldTouches(vFree, tidCls, "data") == 1
                && countExactCalls(vFree, Opcodes.INVOKEVIRTUAL,
                        "zombie/core/textures/ImageData", "dispose", "()V") == 0
                && countExactCalls(vAvatar, Opcodes.INVOKESTATIC, imgCls,
                        "createSteamAvatar", avatarDesc) == 1);

        MethodNode pDispose = method(distJava, imgCls, "dispose", "()V");
        MethodNode pGetData = method(distJava, imgCls, "getData", "()Lzombie/core/textures/MipMapLevel;");
        MethodNode pMipCount = method(distJava, imgCls, "getMipMapCount", "()I");
        MethodNode pFree = method(distJava, tidCls, "freeMemory", "()V");
        MethodNode pAvatar = method(distJava, tidCls, "createSteamAvatar",
                "(J)Lzombie/core/textures/TextureID;");
        failed += check("dispose/getData/getMipMapCount/freeMemory 四個 head-call 全序（aload_0→helper 恰一次）",
                headCallOk(pDispose, leakGuard, "disposeFrames", imgHelperDesc)
                && headCallOk(pGetData, leakGuard, "ensureData", imgHelperDesc)
                && headCallOk(pMipCount, leakGuard, "ensureData", imgHelperDesc)
                && headCallOk(pFree, leakGuard, "onFreeMemory", "(Lzombie/core/textures/TextureID;)V"));
        failed += check("avatar redirect 恰一次且原呼叫歸零",
                countExactCalls(pAvatar, Opcodes.INVOKESTATIC, leakGuard,
                        "createSteamAvatarFixed", avatarDesc) == 1
                && countExactCalls(pAvatar, Opcodes.INVOKESTATIC, imgCls,
                        "createSteamAvatar", avatarDesc) == 0);
        failed += check("dispose 原體保留（MipMapLevel.dispose 呼叫數未變＝head-call 未破壞原邏輯）",
                countExactCalls(pDispose, Opcodes.INVOKEVIRTUAL,
                        "zombie/core/textures/MipMapLevel", "dispose", "()V")
                == countExactCalls(vDispose, Opcodes.INVOKEVIRTUAL,
                        "zombie/core/textures/MipMapLevel", "dispose", "()V"));

        // ---- v3.0 chunk 串流觀測（WorldStreamer 四 headCall；42.20.3 起含 ChunkNotReady）----
        String wsCls = "zombie/iso/WorldStreamer";
        String csoCls = "zombie/mdc/ChunkStreamObserver";
        String csoDesc = "(Lzombie/iso/WorldStreamer;)V";
        String bbrDesc = "(Lzombie/core/network/ByteBufferReader;)V";
        MethodNode vUm = methodFromJar(jar, wsCls, "updateMain", "()V");
        failed += check("vanilla 前提：updateMain 錨定（觸碰 GameClient.connection）且無既存 observer 呼叫",
                countFieldTouches(vUm, "zombie/network/GameClient", "connection") >= 1
                && countExactCalls(vUm, Opcodes.INVOKESTATIC, csoCls, "onUpdateMain", csoDesc) == 0);
        MethodNode pUm = method(distJava, wsCls, "updateMain", "()V");
        MethodNode pRcp = method(distJava, wsCls, "receiveChunkPart", bbrDesc);
        MethodNode pRnr = method(distJava, wsCls, "receiveNotRequired", bbrDesc);
        MethodNode pRnrd = method(distJava, wsCls, "receiveChunkNotReady", "(I)V");
        failed += check("ChunkStream 四個 head-call 全序（aload_0→helper 恰一次）",
                headCallOk(pUm, csoCls, "onUpdateMain", csoDesc)
                && headCallOk(pRcp, csoCls, "onReceiveChunkPart", csoDesc)
                && headCallOk(pRnr, csoCls, "onReceiveNotRequired", csoDesc)
                && headCallOk(pRnrd, csoCls, "onReceiveChunkNotReady", csoDesc));
        MethodNode vRnrd = methodFromJar(jar, wsCls, "receiveChunkNotReady", "(I)V");
        failed += check("vanilla 前提：receiveChunkNotReady 存在（42.20.3 新協定）且無既存 observer 呼叫",
                vRnrd != null
                && countExactCalls(vRnrd, Opcodes.INVOKESTATIC, csoCls, "onReceiveChunkNotReady", csoDesc) == 0);
        // 42.21 起 sentRequests→pendingRequests 的 drain 移到 udpUpdate()，receive 兩方法觸碰
        // sentRequests=0（原釘退化成 0==0）——改釘兩方法都仍在配對的 pendingRequests。
        MethodNode vRcp = methodFromJar(jar, wsCls, "receiveChunkPart", bbrDesc);
        MethodNode vRnr = methodFromJar(jar, wsCls, "receiveNotRequired", bbrDesc);
        failed += check("receiveChunkPart/receiveNotRequired 原體保留（pendingRequests 觸碰數未變且非零）",
                countFieldTouches(vRcp, wsCls, "pendingRequests") > 0
                && countFieldTouches(pRcp, wsCls, "pendingRequests")
                        == countFieldTouches(vRcp, wsCls, "pendingRequests")
                && countFieldTouches(vRnr, wsCls, "pendingRequests") > 0
                && countFieldTouches(pRnr, wsCls, "pendingRequests")
                        == countFieldTouches(vRnr, wsCls, "pendingRequests"));
        // sendGate 標示的前提：42.21 sendRequests 頭部無條件 pendingRequests1.size() <= 20 才送
        //（getfield pendingRequests1 → size → bipush 20 → if_icmple），helper 門檻常數連動
        MethodNode vSend = methodFromJar(jar, wsCls, "sendRequests", "()V");
        boolean gateOk = false;
        for (AbstractInsnNode in : vSend.instructions) {
            if (in instanceof IntInsnNode push && push.getOpcode() == Opcodes.BIPUSH && push.operand == 20) {
                AbstractInsnNode size = prevReal(push);
                AbstractInsnNode owner = size == null ? null : prevReal(size);
                AbstractInsnNode cmp = nextReal(push);
                gateOk = size instanceof MethodInsnNode mi && mi.name.equals("size")
                        && owner instanceof FieldInsnNode fi && fi.owner.equals(wsCls)
                        && fi.name.equals("pendingRequests1")
                        && cmp != null && cmp.getOpcode() == Opcodes.IF_ICMPLE;
            }
        }
        ClassNode pCso = classNode(distJava, csoCls);
        boolean helperGate = pCso.fields.stream().anyMatch(f -> f.name.equals("SEND_GATE_PENDING1")
                && f.value instanceof Integer v && v == 20);
        failed += check("vanilla 前提：sendRequests 停送 gate＝pendingRequests1.size()<=20（恰一個 20）且 helper 常數連動",
                gateOk && countIntConst(vSend, 20) == 1 && helperGate);
        // helper 反射依賴的六個私有欄位契約：名稱＋descriptor 逐一鎖進建置期
        //（漂移時 helper 會 fail-quiet 降級僅計數——這道守門把「默默降級」變成建置失敗）。
        // 42.21 刪除 requestingLargeArea／largeAreaDownloads，helper 同步不再反射。
        ClassNode vWs = classNodeFromJar(jar, wsCls);
        failed += check("ChunkStream 反射欄位契約（6 欄位名稱＋型別）",
                hasField(vWs, "pendingRequests", "Ljava/util/ArrayList;")
                && hasField(vWs, "pendingRequests1", "Ljava/util/ArrayList;")
                && hasField(vWs, "chunkRequests0", "Ljava/util/concurrent/ConcurrentLinkedQueue;")
                && hasField(vWs, "chunkRequests1", "Ljava/util/ArrayList;")
                && hasField(vWs, "sentRequests", "Ljava/util/concurrent/ConcurrentLinkedQueue;")
                && hasField(vWs, "requestNumber", "I"));

        return failed;
    }

    /** 車輛（W54、W61–W63、W65、W108）：完整版與相容版都有；W55、W57 只在完整版。 */
    static int vehicleChecks(Path distJava, Path jar, boolean compat) throws Exception {
        int failed = 0;
        String playerCls = "zombie/characters/IsoPlayer";

        // ---- W54 車輛靜止姿勢跳過（docs/patches.md 2br）----
        // 前提：updateAnimationPlayer 只由 postupdate 呼叫（2 次，車身＋models 迴圈），方法內恰一個 Update 且在
        // getModelInfoForPart（窗時間、playPartAnim 的善後）之前；沒在播放的 track 時間不前進；renderer 只在
        // SkinTransformData.dirty 時才重算蒙皮矩陣（不跑 Update 就沿用上一次）。
        String vehCls = "zombie/vehicles/BaseVehicle";
        String apCls = "zombie/core/skinnedmodel/animation/AnimationPlayer";
        String trackCls = "zombie/core/skinnedmodel/animation/AnimationTrack";
        String uapDesc = "(L" + apCls + ";Lzombie/vehicles/VehiclePart;)V";
        String gateCls = "zombie/mdc/VehicleAnimGate";
        MethodNode vUap = methodFromJar(jar, vehCls, "updateAnimationPlayer", uapDesc);
        ClassNode vVeh = classNodeFromJar(jar, vehCls);
        int uapCallers = 0;
        int uapCallersInPostupdate = 0;
        for (MethodNode m : vVeh.methods) {
            int n = countExactCalls(m, Opcodes.INVOKEVIRTUAL, vehCls, "updateAnimationPlayer", uapDesc);
            uapCallers += n;
            if (m.name.equals("postupdate") && m.desc.equals("()V")) {
                uapCallersInPostupdate += n;
            }
        }
        failed += check("W54 vanilla 前提：updateAnimationPlayer 只在 postupdate 被呼叫 2 次（車身＋models 迴圈）",
                uapCallers == 2 && uapCallersInPostupdate == 2 && (vUap.access & Opcodes.ACC_PRIVATE) != 0);
        failed += check("W54 vanilla 前提：updateAnimationPlayer 恰一個 Update(F)V，且在 getModelInfoForPart 之前",
                countExactCalls(vUap, Opcodes.INVOKEVIRTUAL, apCls, "Update", "(F)V") == 1
                && firstCallIndex(vUap, Opcodes.INVOKEVIRTUAL, apCls, "Update", "(F)V")
                        < firstCallIndex(vUap, Opcodes.INVOKEVIRTUAL, vehCls, "getModelInfoForPart",
                                "(Lzombie/vehicles/VehiclePart;)Lzombie/vehicles/BaseVehicle$ModelInfo;"));
        failed += check("W54 vanilla 前提：tickCurrentTimeInternal 讀 isPlaying（沒在播放時間不前進）、"
                        + "getSkinTransforms 只在 dirty 時重算",
                countFieldTouches(methodFromJar(jar, trackCls, "tickCurrentTimeInternal", "(F)V"),
                        trackCls, "isPlaying") == 1
                && countFieldTouches(methodFromJar(jar, apCls, "getSkinTransforms",
                        "(Lzombie/core/skinnedmodel/model/SkinningData;)[Lorg/lwjgl/util/vector/Matrix4f;"),
                        apCls + "$SkinTransformData", "dirty") == 2);
        MethodNode pUap = method(distJava, vehCls, "updateAnimationPlayer", uapDesc);
        failed += check("W54 updateAnimationPlayer 唯一 Update 同形改道 VehicleAnimGate.update，其餘指令與 frames 保留",
                countExactCalls(pUap, Opcodes.INVOKEVIRTUAL, apCls, "Update", "(F)V") == 0
                && countExactCalls(pUap, Opcodes.INVOKESTATIC, gateCls, "update", "(L" + apCls + ";F)V") == 1
                && methodText(vUap).replace("INVOKEVIRTUAL " + apCls + ".Update (F)V",
                        "INVOKESTATIC " + gateCls + ".update (L" + apCls + ";F)V").equals(methodText(pUap)));
        failed += check("W54 負對照：postupdate 與 playPartAnim 未改動",
                methodText(method(distJava, vehCls, "postupdate", "()V"))
                        .equals(methodText(methodFromJar(jar, vehCls, "postupdate", "()V")))
                && methodText(method(distJava, vehCls, "playPartAnim", "(Lzombie/vehicles/VehiclePart;Ljava/lang/String;)V"))
                        .equals(methodText(methodFromJar(jar, vehCls, "playPartAnim",
                                "(Lzombie/vehicles/VehiclePart;Ljava/lang/String;)V"))));

        if (!compat) {
            failed += boneReparentChecks(distJava, jar);
            failed += staleRoomChecks(distJava, jar);
            failed += itemModelNullChecks(distJava, jar);
        }
        String chunkCls = "zombie/iso/IsoChunk";

        // ---- W61 車輛被夾回過期 chunk 的瞬移（docs/patches.md 2by）----
        // 存在理由：update() 在 sq == null 時只看 this.chunk.refs 非空就夾回（不看 loaded、不看車在不在它的清單、不看距離）；
        // chunk 卸載與 resetForStore 回收都不解除車上的 chunk，LoadChunk 從 chunkStore 取回物件後先 refs.add 才排入載入。
        // TIS 補上任一檢查、或在卸載時解除車的參照＝轉紅、重估撤刀。helper 的 EDGE 與原版夾回常數連動。
        String clampCls = "zombie/mdc/VehicleClampGuard";
        String transformCls = "zombie/core/physics/Transform";
        String stwDesc = "(L" + transformCls + ";)V";
        MethodNode vVehUpdate = methodFromJar(jar, vehCls, "update", "()V");
        List<AbstractInsnNode> vehUpdateReal = new ArrayList<>();
        for (AbstractInsnNode in : vVehUpdate.instructions) {
            if (in.getOpcode() >= 0) {
                vehUpdateReal.add(in);
            }
        }
        int clampFrom = -1;
        int clampTo = -1;
        for (int i = 0; i < vehUpdateReal.size() && clampTo < 0; i++) {
            AbstractInsnNode in = vehUpdateReal.get(i);
            if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && fi.owner.equals(chunkCls)
                    && fi.name.equals("refs")) {
                clampFrom = i;
            } else if (in instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && mi.owner.equals(vehCls) && mi.name.equals("setWorldTransform") && mi.desc.equals(stwDesc)) {
                clampTo = i;
            }
        }
        boolean clampOnlyRefs = clampFrom >= 6 && clampTo > clampFrom + 2
                && vehUpdateReal.get(clampFrom - 6).getOpcode() == Opcodes.IFNONNULL
                && vehUpdateReal.get(clampFrom - 5) instanceof VarInsnNode self0 && self0.getOpcode() == Opcodes.ALOAD && self0.var == 0
                && vehUpdateReal.get(clampFrom - 4) instanceof FieldInsnNode own0 && own0.owner.equals(vehCls) && own0.name.equals("chunk")
                && vehUpdateReal.get(clampFrom - 3).getOpcode() == Opcodes.IFNULL
                && vehUpdateReal.get(clampFrom - 2) instanceof VarInsnNode self && self.getOpcode() == Opcodes.ALOAD && self.var == 0
                && vehUpdateReal.get(clampFrom - 1) instanceof FieldInsnNode own && own.owner.equals(vehCls) && own.name.equals("chunk")
                && vehUpdateReal.get(clampFrom + 1) instanceof MethodInsnNode empty && empty.owner.equals("java/util/ArrayList")
                        && empty.name.equals("isEmpty")
                && vehUpdateReal.get(clampFrom + 2).getOpcode() == Opcodes.IFNE;
        int clampEdges = 0;
        int clampChunkBounds = 0;
        int clampExtraGuards = 0;
        for (int i = clampFrom + 3; clampOnlyRefs && i < clampTo; i++) {
            AbstractInsnNode in = vehUpdateReal.get(i);
            if (in instanceof LdcInsnNode ldc && ldc.cst instanceof Float edge && edge == 5.0E-4F) {
                clampEdges++;
            } else if (in instanceof FieldInsnNode fi && fi.owner.equals(chunkCls)) {
                if (fi.name.equals("wx") || fi.name.equals("wy")) {
                    clampChunkBounds++;
                } else {
                    clampExtraGuards++;
                }
            } else if (in instanceof MethodInsnNode mi && mi.owner.equals("java/util/ArrayList")) {
                clampExtraGuards++;
            }
        }
        failed += check("W61 vanilla 前提：update 恰一個 setWorldTransform，在 sq==null 後只看 chunk.refs.isEmpty 的夾回區塊內，"
                        + "夾法只讀 wx、wy 與 5.0E-4f（不讀 loaded、vehicles），且與 helper EDGE 連動",
                countExactCalls(vVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "setWorldTransform", stwDesc) == 1
                && clampOnlyRefs && clampChunkBounds == 2 && clampExtraGuards == 0 && clampEdges >= 4
                && classNode(distJava, clampCls).fields.stream().anyMatch(f -> f.name.equals("EDGE")
                        && f.value instanceof Float v && v == 5.0E-4F));
        boolean resetClearsVehicles = false;
        boolean resetClearsRefs = false;
        for (AbstractInsnNode in : methodFromJar(jar, chunkCls, "resetForStore", "()V").instructions) {
            if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && fi.owner.equals(chunkCls)
                    && nextReal(in) instanceof MethodInsnNode clear && clear.owner.equals("java/util/ArrayList")
                    && clear.name.equals("clear")) {
                resetClearsVehicles |= fi.name.equals("vehicles");
                resetClearsRefs |= fi.name.equals("refs");
            }
        }
        int vehicleChunkWrites = 0;
        boolean expectedChunkWrites = true;
        for (String owner : List.of(chunkCls, "zombie/iso/IsoChunkMap")) {
            for (MethodNode m : classNodeFromJar(jar, owner).methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD && fi.owner.equals(vehCls)
                            && fi.name.equals("chunk")) {
                        vehicleChunkWrites++;
                        boolean updateSelf = owner.equals(chunkCls) && m.name.equals("update")
                                && prevReal(in) instanceof VarInsnNode value && value.getOpcode() == Opcodes.ALOAD && value.var == 0;
                        boolean removeNull = owner.equals(chunkCls) && m.name.equals("removeFromWorld")
                                && prevReal(in) != null && prevReal(in).getOpcode() == Opcodes.ACONST_NULL;
                        expectedChunkWrites &= (updateSelf || removeNull);
                    }
                }
            }
        }
        MethodNode vLoadChunk = methodFromJar(jar, "zombie/iso/IsoChunkMap", "LoadChunk", "(IIII)V");
        int loadAddJob = firstCallIndex(vLoadChunk, Opcodes.INVOKEVIRTUAL, "zombie/iso/WorldStreamer", "addJob",
                "(L" + chunkCls + ";IIZ)V");
        int loadLastRefsAdd = Integer.MAX_VALUE;
        int loadIndex = 0;
        for (AbstractInsnNode in : vLoadChunk.instructions) {
            if (in.getOpcode() >= 0) {
                loadIndex++;
                if (in instanceof MethodInsnNode add && add.owner.equals("java/util/ArrayList") && add.name.equals("add")
                        && prevReal(in) instanceof VarInsnNode && prevReal(prevReal(in)) instanceof FieldInsnNode refs
                        && refs.owner.equals(chunkCls) && refs.name.equals("refs") && loadIndex < loadAddJob) {
                    loadLastRefsAdd = loadIndex;
                }
            }
        }
        failed += check("W61 vanilla 前提：resetForStore 清空 vehicles 與 refs；IsoChunk／IsoChunkMap 只在 IsoChunk.update 指回自己、"
                        + "42.23 起 removeFromWorld 設 null（resetForStore 仍不解除，update 夾回仍只看 refs.isEmpty）；LoadChunk 先 refs.add 再 WorldStreamer.addJob",
                resetClearsVehicles && resetClearsRefs && vehicleChunkWrites == 2 && expectedChunkWrites
                && countFieldTouches(vLoadChunk, "zombie/iso/IsoChunkMap", "chunkStore") >= 1
                && loadAddJob != Integer.MAX_VALUE && loadLastRefsAdd < loadAddJob);
        // 規則 3（相鄰都沒載入就不放車）依賴原版自己停掉物理：每個物理子步對每台車 checkSurroundingChunks，
        // hasChunksAllAround 以 IsoCell.getChunk＋loaded 查周圍 3×3，不齊就設旗標並 setPhysicsActive；setPhysicsActive 讀旗標強制 false。
        String freezeFlag = "disableSimulationDueToLackOfSurroundingChunks";
        MethodNode vSurround = methodFromJar(jar, vehCls, "checkSurroundingChunks", "()V");
        MethodNode vAllAround = methodFromJar(jar, vehCls, "hasChunksAllAround", "()Z");
        failed += check("W61 vanilla 前提：WorldSimulation.updateVehiclePhysics 每子步呼叫 checkSurroundingChunks；周圍 3×3 有未載入的 chunk 就停掉車的物理",
                countExactCalls(methodFromJar(jar, "zombie/core/physics/WorldSimulation", "updateVehiclePhysics", "()V"),
                        Opcodes.INVOKEVIRTUAL, vehCls, "checkSurroundingChunks", "()V") == 1
                && countExactCalls(vAllAround, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "getChunk", "(II)L" + chunkCls + ";") == 1
                && countFieldTouches(vAllAround, chunkCls, "loaded") == 1
                && countExactCalls(vSurround, Opcodes.INVOKEVIRTUAL, vehCls, "hasChunksAllAround", "()Z") == 1
                && countFieldTouches(vSurround, vehCls, freezeFlag) >= 2
                && countExactCalls(vSurround, Opcodes.INVOKEVIRTUAL, vehCls, "setPhysicsActive", "(Z)V") >= 1
                && countFieldTouches(methodFromJar(jar, vehCls, "setPhysicsActive", "(ZZ)V"), vehCls, freezeFlag) == 1);
        String clampDesc = "(L" + vehCls + ";L" + transformCls + ";)V";
        MethodNode pVehUpdate = method(distJava, vehCls, "update", "()V");
        // W65 存在理由：update 在從物理回寫 x、y 並設好樓層 z（最後一個 setZ）、夾回區塊之後，唯一一次呼叫 updateTransform；
        // 整個方法只用物理高度推算樓層，不把物理高度放回地板以上（唯一的 setWorldTransform 在 sq==null 的夾回區塊）。
        // TIS 在這段補上地板夾回＝重估撤刀。helper 放在 zombie/vehicles 才能呼叫 protected 的 updateTransform。
        String sinkCls = "zombie/vehicles/MdcVehicleSinkGuard";
        String sinkDesc = "(L" + vehCls + ";)V";
        int vUpdateTransformAt = firstCallIndex(vVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "updateTransform", "()V");
        failed += check("W65 vanilla 前提：update 恰一個 updateTransform，在最後一個 setZ 與夾回的 setWorldTransform 之後；"
                        + "updateTransform 是 protected",
                countExactCalls(vVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "updateTransform", "()V") == 1
                && lastCallIndex(vVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "setZ", "(F)F") < vUpdateTransformAt
                && firstCallIndex(vVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "setWorldTransform", stwDesc) < vUpdateTransformAt
                && (methodFromJar(jar, vehCls, "updateTransform", "()V").access & Opcodes.ACC_PROTECTED) != 0);
        failed += check("W61／W65 update：setWorldTransform 1 個、updateTransform 1 個同形改道，其餘指令與 frames 保留",
                countExactCalls(pVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "setWorldTransform", stwDesc) == 0
                && countExactCalls(pVehUpdate, Opcodes.INVOKESTATIC, clampCls, "setWorldTransform", clampDesc) == 1
                && countExactCalls(pVehUpdate, Opcodes.INVOKEVIRTUAL, vehCls, "updateTransform", "()V") == 0
                && countExactCalls(pVehUpdate, Opcodes.INVOKESTATIC, sinkCls, "updateTransform", sinkDesc) == 1
                && methodText(vVehUpdate)
                        .replace("INVOKEVIRTUAL " + vehCls + ".setWorldTransform " + stwDesc,
                                "INVOKESTATIC " + clampCls + ".setWorldTransform " + clampDesc)
                        .replace("INVOKEVIRTUAL " + vehCls + ".updateTransform ()V",
                                "INVOKESTATIC " + sinkCls + ".updateTransform " + sinkDesc)
                        .equals(methodText(pVehUpdate)));
        failed += check("W61 負對照：setWorldTransform 本體與 flipUpright（另一個呼叫點）未改動",
                methodText(method(distJava, vehCls, "setWorldTransform", stwDesc))
                        .equals(methodText(methodFromJar(jar, vehCls, "setWorldTransform", stwDesc)))
                && methodText(method(distJava, vehCls, "flipUpright", "()V"))
                        .equals(methodText(methodFromJar(jar, vehCls, "flipUpright", "()V"))));

        // W62／W63 已於 42.23.0-RC2 退役（官方已修：BaseVehicle.update 遇空 refs 先清 chunk 並檢查 isLocalPlayerInVehicle；
        // VehiclePacket.doRemove 遇 Local／LocalCollide 直接 return false）

        // W108 已於 42.23.0-RC2 退役（官方已修：BaseVehicle.adoptParts 尾段自行重綁 models 的 ModelInfo.part）
        return failed;
    }

    /** W55 isBoneReparented 快速路徑（AnimationPlayer；PZ_Optimization 也換這個 class，相容版不裝）。 */
    static int boneReparentChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String apCls = "zombie/core/skinnedmodel/animation/AnimationPlayer";
        // ---- W55 isBoneReparented 快速路徑（docs/patches.md 2bs）----
        // 存在理由：原版每次呼叫都 Lambda.predicate＋PZArrayUtil.contains（TIS 自己加快速路徑時轉紅＝重估撤刀）；
        // helper 以 VarHandle 讀 private final ArrayList reparentedBoneBindings（名稱與型別鎖進建置期）。
        String reparentCls = "zombie/mdc/BoneReparentFastPath";
        String boneLoopName = "updateMultiTrackBoneTransformsInternal";
        MethodNode vReparented = methodFromJar(jar, apCls, "isBoneReparented", "(I)Z");
        failed += check("W55 vanilla 前提：isBoneReparented 以 Lambda.predicate＋PZArrayUtil.contains 掃 reparentedBoneBindings",
                countExactCalls(vReparented, Opcodes.INVOKESTATIC, "zombie/util/Lambda", "predicate",
                        "(Ljava/lang/Object;Lzombie/util/lambda/Predicates$Params1$ICallback;)Ljava/util/function/Predicate;") == 1
                && countExactCalls(vReparented, Opcodes.INVOKESTATIC, "zombie/util/list/PZArrayUtil", "contains",
                        "(Ljava/util/List;Ljava/util/function/Predicate;)Z") == 1
                && countFieldTouches(vReparented, apCls, "reparentedBoneBindings") == 1
                && hasField(classNodeFromJar(jar, apCls), "reparentedBoneBindings", "Ljava/util/ArrayList;"));
        int reparentCallers = 0;
        for (MethodNode m : classNodeFromJar(jar, apCls).methods) {
            reparentCallers += countExactCalls(m, Opcodes.INVOKEVIRTUAL, apCls, "isBoneReparented", "(I)Z");
        }
        MethodNode vBoneLoop = methodFromJar(jar, apCls, boneLoopName, "(F)V");
        MethodNode pBoneLoop = method(distJava, apCls, boneLoopName, "(F)V");
        failed += check("W55 vanilla 前提：AnimationPlayer 內唯一的 isBoneReparented 呼叫在 " + boneLoopName,
                reparentCallers == 1
                && countExactCalls(vBoneLoop, Opcodes.INVOKEVIRTUAL, apCls, "isBoneReparented", "(I)Z") == 1);
        failed += check("W55 " + boneLoopName + " 唯一 isBoneReparented 同形改道，其餘指令與 frames 保留",
                countExactCalls(pBoneLoop, Opcodes.INVOKEVIRTUAL, apCls, "isBoneReparented", "(I)Z") == 0
                && methodText(vBoneLoop).replace("INVOKEVIRTUAL " + apCls + ".isBoneReparented (I)Z",
                        "INVOKESTATIC " + reparentCls + ".isBoneReparented (L" + apCls + ";I)Z")
                        .equals(methodText(pBoneLoop)));
        failed += check("W55 負對照：isBoneReparented 本體未改動",
                methodText(method(distJava, apCls, "isBoneReparented", "(I)Z")).equals(methodText(vReparented)));
        return failed;
    }

    /** W100／W101 沒有模型名稱的武器類物品（ItemModelRenderer、ModelManager；相容版不裝）。 */
    static int itemModelNullChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String rendererCls = "zombie/core/skinnedmodel/model/ItemModelRenderer";
        String managerCls = "zombie/scripting/ScriptManager";
        String guardCls = "zombie/mdc/ItemModelNullGuard";
        String hasModelDesc = "(Lzombie/inventory/InventoryItem;)Z";
        String modelScriptDesc = "(Ljava/lang/String;)Lzombie/scripting/objects/ModelScript;";
        MethodNode vHasModel = methodFromJar(jar, rendererCls, "itemHasModel", hasModelDesc);
        // 存在理由：武器分支把 getStaticModel() 的回傳值直接交給 getModelScript，getScript 一進來就對名稱呼叫 contains。
        // TIS 在任一處補上 null 檢查時轉紅＝重估撤刀。
        boolean unchecked = false;
        for (AbstractInsnNode in : vHasModel.instructions) {
            if (in instanceof MethodInsnNode call && call.name.equals("getStaticModel")
                    && call.getNext() instanceof MethodInsnNode next && next.owner.equals(managerCls)
                    && next.name.equals("getModelScript")) {
                unchecked = true;
            }
        }
        AbstractInsnNode firstUse = null;
        for (AbstractInsnNode in : methodFromJar(jar, "zombie/scripting/ScriptBucketCollection", "getScript",
                "(Ljava/lang/String;)Lzombie/scripting/objects/BaseScriptObject;").instructions) {
            if (in.getOpcode() == Opcodes.IFNULL || in.getOpcode() == Opcodes.IFNONNULL
                    || in instanceof MethodInsnNode) {
                // 第一個方法呼叫是 scriptType.hasFlag，第二個就是對名稱的 contains
                if (in instanceof MethodInsnNode call && call.name.equals("hasFlag")) {
                    continue;
                }
                firstUse = in;
                break;
            }
        }
        failed += check("W100 vanilla 前提：itemHasModel 把 getStaticModel() 直接交給 getModelScript，"
                        + "getScript 不檢查 null 就對名稱呼叫 String.contains",
                unchecked
                && countExactCalls(vHasModel, Opcodes.INVOKEVIRTUAL, managerCls, "getModelScript", modelScriptDesc) == 2
                && firstUse instanceof MethodInsnNode use && use.owner.equals("java/lang/String") && use.name.equals("contains"));
        MethodNode pHasModel = method(distJava, rendererCls, "itemHasModel", hasModelDesc);
        failed += check("W100 itemHasModel 兩個 getModelScript 同形改道 ItemModelNullGuard，其餘指令與 frames 保留",
                countExactCalls(pHasModel, Opcodes.INVOKEVIRTUAL, managerCls, "getModelScript", modelScriptDesc) == 0
                && methodText(vHasModel).replace("INVOKEVIRTUAL " + managerCls + ".getModelScript " + modelScriptDesc,
                        "INVOKESTATIC " + guardCls + ".getModelScript (L" + managerCls + ";Ljava/lang/String;)"
                                + "Lzombie/scripting/objects/ModelScript;").equals(methodText(pHasModel)));
        int otherChanged = 0;
        ClassNode vanilla = classNodeFromJar(jar, rendererCls);
        for (MethodNode m : classNode(distJava, rendererCls).methods) {
            if (m.name.equals("itemHasModel")) {
                continue;
            }
            MethodNode v = vanilla.methods.stream().filter(x -> x.name.equals(m.name) && x.desc.equals(m.desc))
                    .findFirst().orElseThrow();
            if (!methodText(v).equals(methodText(m))) {
                otherChanged++;
            }
        }
        failed += check("W100 負對照：ItemModelRenderer 其他方法未改動", otherChanged == 0);

        // ---- W101 沒有模型名稱的武器拿在手上（docs/patches.md 2di）----
        String mmCls = "zombie/core/skinnedmodel/ModelManager";
        String slotDesc = "Lzombie/core/skinnedmodel/ModelManager$ModelSlot;";
        String equippedDesc = "(Lzombie/characters/IsoGameCharacter;" + slotDesc + "Lzombie/inventory/InventoryItem;"
                + "Ljava/lang/String;Lzombie/scripting/objects/ItemReplacement;Z)Lzombie/core/skinnedmodel/model/ModelInstance;";
        String castDesc = "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;";
        MethodNode vEquipped = methodFromJar(jar, mmCls, "addEquippedModelInstance", equippedDesc);
        // 存在理由：武器分支把 getStaticModel() 存起來就交給 addStatic，中間沒有任何檢查；addStaticForcedTex 第一個呼叫是
        // getItemName，getItemName 第一個呼叫是對名稱的 String.indexOf。TIS 在任一處補上檢查時轉紅＝重估撤刀。
        boolean straightToAddStatic = false;
        for (AbstractInsnNode in : vEquipped.instructions) {
            if (in instanceof MethodInsnNode call && call.name.equals("getStaticModel")
                    && call.owner.equals("zombie/inventory/types/HandWeapon")) {
                AbstractInsnNode next = call.getNext();
                while (next != null && !(next instanceof MethodInsnNode) && !(next instanceof JumpInsnNode)) {
                    next = next.getNext();
                }
                straightToAddStatic = next instanceof MethodInsnNode use && use.name.equals("addStatic");
                break;
            }
        }
        failed += check("W101 vanilla 前提：addEquippedModelInstance 把武器的 getStaticModel() 不經檢查交給 addStatic，"
                        + "addStaticForcedTex 先呼叫 getItemName，getItemName 先對名稱呼叫 String.indexOf",
                straightToAddStatic
                && firstCall(methodFromJar(jar, mmCls, "addStaticForcedTex", "(" + slotDesc
                        + "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Lzombie/core/skinnedmodel/model/ModelInstance;"))
                        .equals("zombie/scripting/ScriptManager.getItemName")
                && firstCall(methodFromJar(jar, "zombie/scripting/ScriptManager", "getItemName",
                        "(Ljava/lang/String;)Ljava/lang/String;")).equals("java/lang/String.indexOf"));
        MethodNode pEquipped = method(distJava, mmCls, "addEquippedModelInstance", equippedDesc);
        failed += check("W101 addEquippedModelInstance 唯一的 Type.tryCastTo 同形改道 ItemModelNullGuard，其餘指令與 frames 保留",
                countExactCalls(vEquipped, Opcodes.INVOKESTATIC, "zombie/util/Type", "tryCastTo", castDesc) == 1
                && countExactCalls(pEquipped, Opcodes.INVOKESTATIC, "zombie/util/Type", "tryCastTo", castDesc) == 0
                && methodText(vEquipped).replace("INVOKESTATIC zombie/util/Type.tryCastTo " + castDesc,
                        "INVOKESTATIC " + guardCls + ".tryCastTo " + castDesc).equals(methodText(pEquipped)));
        int mmChanged = 0;
        ClassNode vManager = classNodeFromJar(jar, mmCls);
        for (MethodNode m : classNode(distJava, mmCls).methods) {
            if (m.name.equals("addEquippedModelInstance")) {
                continue;
            }
            MethodNode v = vManager.methods.stream().filter(x -> x.name.equals(m.name) && x.desc.equals(m.desc))
                    .findFirst().orElseThrow();
            if (!methodText(v).equals(methodText(m))) {
                mmChanged++;
            }
        }
        failed += check("W101 負對照：ModelManager 其他方法未改動", mmChanged == 0);
        return failed;
    }

    /** 方法內第一個方法呼叫的 owner.name（沒有就空字串）。 */
    static String firstCall(MethodNode method) {
        for (AbstractInsnNode in : method.instructions) {
            if (in instanceof MethodInsnNode call) {
                return call.owner + "." + call.name;
            }
        }
        return "";
    }

    /** W57 自建房 chunk 載入斷線（IsoChunk；PZ_Optimization 也換這個 class，相容版不裝）。 */
    static int staleRoomChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String squareCls = "zombie/iso/IsoGridSquare";
        // ---- W57 自建房 chunk 載入斷線（docs/patches.md 2bu）----
        // 存在理由：格子在 World Streamer 執行緒反序列化時綁房間（LoadFromDiskOrBufferInternal 唯一的 setRoomID），
        // IsoRoom.clear 把 def 設成 null，hasLightSwitches 讀 def.objects 不檢查 null（TIS 改了任一處就轉紅＝重估撤刀）。
        // helper 以 MethodHandle 呼叫 updateSquares 的兩個 lambda 並照抄 chunk 收尾：名稱、順序與收尾內容鎖進建置期。
        String chunkCls = "zombie/iso/IsoChunk";
        String roomCls = "zombie/iso/areas/IsoRoom";
        String wrtmgCls = "zombie/iso/areas/isoregion/metagrid/WorldRegionToMetaGrid";
        String lightSwitchCls = "zombie/iso/objects/IsoLightSwitch";
        String staleCls = "zombie/mdc/StaleRoomGuard";
        String chunkArg = "(L" + chunkCls + ";)V";
        String squareArg = "(L" + squareCls + ";)V";
        MethodNode vHasSwitches = methodFromJar(jar, roomCls, "hasLightSwitches", "()Z");
        boolean clearNullsDef = false;
        for (AbstractInsnNode in : methodFromJar(jar, roomCls, "clear", "(Z)V").instructions) {
            if (in.getOpcode() == Opcodes.ACONST_NULL && nextReal(in) instanceof FieldInsnNode put
                    && put.getOpcode() == Opcodes.PUTFIELD && put.owner.equals(roomCls) && put.name.equals("def")) {
                clearNullsDef = true;
            }
        }
        failed += check("W57 vanilla 前提：chunk 在 streamer 執行緒綁房間、IsoRoom.clear 把 def 設 null、hasLightSwitches 讀 def.objects 不檢查 null",
                countExactCalls(methodFromJar(jar, chunkCls, "LoadFromDiskOrBufferInternal", "(Ljava/nio/ByteBuffer;)V"),
                        Opcodes.INVOKEVIRTUAL, squareCls, "setRoomID", "(J)V") == 1
                && clearNullsDef
                && countFieldTouches(vHasSwitches, "zombie/iso/RoomDef", "objects") > 0
                && countOpcode(vHasSwitches, Opcodes.IFNULL) + countOpcode(vHasSwitches, Opcodes.IFNONNULL) == 0);
        MethodNode vUpdateSquares = methodFromJar(jar, wrtmgCls, "updateSquares", "()V");
        List<String> squareSteps = new ArrayList<>();
        for (AbstractInsnNode in : vUpdateSquares.instructions) {
            if (in instanceof InvokeDynamicInsnNode indy && indy.bsmArgs.length > 1 && indy.bsmArgs[1] instanceof Handle step) {
                squareSteps.add(step.getOwner() + "." + step.getName() + step.getDesc()
                        + (step.getTag() == Opcodes.H_INVOKESTATIC ? " static" : ""));
            }
        }
        failed += check("W57 vanilla 前提：updateSquares 只走 ChunkMap，依序以 static lambda$updateSquares$0（setRoomID）、$1（RecalcProperties）走訪，收尾 2112L＋cutaway＋lighting 且與 helper 常數連動",
                countExactCalls(vUpdateSquares, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunkMap", "getChunk", "(II)L" + chunkCls + ";") == 1
                && squareSteps.equals(List.of(wrtmgCls + ".lambda$updateSquares$0" + squareArg + " static",
                        wrtmgCls + ".lambda$updateSquares$1" + squareArg + " static"))
                && countExactCalls(methodFromJar(jar, wrtmgCls, "lambda$updateSquares$0", squareArg),
                        Opcodes.INVOKEVIRTUAL, squareCls, "setRoomID", "(J)V") == 1
                && countExactCalls(methodFromJar(jar, wrtmgCls, "lambda$updateSquares$1", squareArg),
                        Opcodes.INVOKEVIRTUAL, squareCls, "RecalcProperties", "()V") == 1
                && countLongConst(vUpdateSquares, 2112L) == 1
                && countExactCalls(vUpdateSquares, Opcodes.INVOKEVIRTUAL, chunkCls, "invalidateRenderChunkLevels", "(J)V") == 1
                && countExactCalls(vUpdateSquares, Opcodes.INVOKEVIRTUAL,
                        "zombie/iso/fboRenderChunk/FBORenderCutaways$ChunkLevelsData", "invalidateAll", "()V") == 1
                && countExactCalls(vUpdateSquares, Opcodes.INVOKEVIRTUAL, chunkCls, "checkLightingLater_AllPlayers_AllLevels", "()V") == 1
                && classNode(distJava, staleCls).fields.stream().anyMatch(f -> f.name.equals("RENDER_DIRTY_FLAGS")
                        && f.value instanceof Long v && v == 2112L));
        MethodNode vMainLoad = methodFromJar(jar, chunkCls, "loadInMainThread", "()V");
        MethodNode pMainLoad = method(distJava, chunkCls, "loadInMainThread", "()V");
        failed += check("W57 loadInMainThread 唯一 IsoLightSwitch.chunkLoaded 同形改道 StaleRoomGuard.chunkLoaded，其餘指令與 frames 保留",
                countExactCalls(vMainLoad, Opcodes.INVOKESTATIC, lightSwitchCls, "chunkLoaded", chunkArg) == 1
                && countExactCalls(pMainLoad, Opcodes.INVOKESTATIC, lightSwitchCls, "chunkLoaded", chunkArg) == 0
                && methodText(vMainLoad).replace("INVOKESTATIC " + lightSwitchCls + ".chunkLoaded " + chunkArg,
                        "INVOKESTATIC " + staleCls + ".chunkLoaded " + chunkArg).equals(methodText(pMainLoad)));
        failed += check("W57 負對照：IsoChunk.recalcNeighboursNow（另一個 chunkLoaded 呼叫點）未改動",
                methodText(method(distJava, chunkCls, "recalcNeighboursNow", "()V"))
                        .equals(methodText(methodFromJar(jar, chunkCls, "recalcNeighboursNow", "()V"))));
        return failed;
    }

    /**
     * W68 metagrid 房間表鎖（docs/patches.md 2cd）。
     * 存在理由：IsoMetaCell.isoRooms／isoBuildings 是一般 HashMap；getRoomByID（streamer 反序列化 chunk 時經 IsoChunk.getRoom）
     * 沒有鎖就補房間，recalculateBuildingAndRoomIDs 複製兩張表的 values 後清空重填。TIS 換成並行安全的表或自己加鎖＝轉紅、重估撤刀。
     * 不死結的依據也鎖進建置期：getRoomByID 的遞移呼叫不拿 jar 內的鎖、不呼叫 JDK 阻塞 API；streamer 走到 getRoom 的每一層都不持鎖；
     * 重建（DataRoot、WorldRegionToMetaGrid）不碰 WorldStreamer。
     */
    static int metaGridLockChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String lockCls = "zombie/mdc/MetaGridLock";
        String gridCls = "zombie/iso/IsoMetaGrid";
        String cellCls = "zombie/iso/IsoMetaCell";
        String rebuildCls = "zombie/iso/areas/isoregion/metagrid/WorldRegionToMetaGrid";
        String dataRootCls = "zombie/iso/areas/isoregion/data/DataRoot";
        String roomDesc = "(J)Lzombie/iso/areas/IsoRoom;";
        String rebuildDesc = "(Ljava/util/ArrayList;)V";
        String hashPut = "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
        MethodNode vGetRoom = methodFromJar(jar, gridCls, "getRoomByID", roomDesc);
        MethodNode vRecalc = methodFromJar(jar, rebuildCls, "recalculateBuildingAndRoomIDs", "(L" + cellCls + ";)V");
        ClassNode vCell = classNodeFromJar(jar, cellCls);
        failed += check("W68 vanilla 前提：isoRooms／isoBuildings 是 HashMap；getRoomByID 沒有鎖、put 兩張表；"
                        + "recalculateBuildingAndRoomIDs 複製兩張表的 values 後清空重填",
                hasField(vCell, "isoRooms", "Ljava/util/HashMap;") && hasField(vCell, "isoBuildings", "Ljava/util/HashMap;")
                && (vGetRoom.access & Opcodes.ACC_SYNCHRONIZED) == 0 && countOpcode(vGetRoom, Opcodes.MONITORENTER) == 0
                && countExactCalls(vGetRoom, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "put", hashPut) == 2
                && countExactCalls(vRecalc, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "values", "()Ljava/util/Collection;") == 2
                && countExactCalls(vRecalc, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "clear", "()V") == 3
                && countExactCalls(vRecalc, Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "put", hashPut) == 3
                && countOpcode(vRecalc, Opcodes.MONITORENTER) == 0);
        failed += check("W68 vanilla 前提：streamer 反序列化 chunk 時 setRoomID 經 IsoChunk.getRoom 呼叫 getRoomByID",
                countExactCalls(methodFromJar(jar, "zombie/iso/IsoGridSquare", "setRoomID", "(J)V"),
                        Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoChunk", "getRoom", roomDesc) == 1);

        // jar 內每一個 getRoomByID 都要經過鎖：呼叫點清冊釘死，新增或搬走都轉紅。
        List<String> roomCallers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, gridCls, "getRoomByID", roomDesc);
        List<String[]> roomSites = List.of(
                new String[]{"zombie/iso/IsoChunk", "getRoom", roomDesc},
                new String[]{"zombie/iso/RoomDef", "getIsoRoom", "()Lzombie/iso/areas/IsoRoom;"},
                new String[]{"zombie/iso/areas/IsoBuilding", "CreateFrom", "(Lzombie/iso/BuildingDef;L" + cellCls + ";)V"},
                new String[]{"zombie/iso/fboRenderChunk/FBORenderCutaways", "CalculateBuildingsToCollapse", "()Z"},
                new String[]{"zombie/network/packets/MetaGridPacket", "processClient", "(Lzombie/core/raknet/UdpConnection;)V"});
        List<String> expectedCallers = new ArrayList<>();
        for (String[] site : roomSites) {
            expectedCallers.add(site[0] + "." + site[1] + site[2]);
        }
        java.util.Collections.sort(expectedCallers);
        failed += check("W68 vanilla 前提：jar 內 getRoomByID 恰 5 個呼叫點（IsoChunk.getRoom、RoomDef.getIsoRoom、IsoBuilding.CreateFrom、"
                        + "FBORenderCutaways.CalculateBuildingsToCollapse、MetaGridPacket.processClient），各 1 個",
                roomCallers.equals(expectedCallers));
        String vRoomCall = "INVOKEVIRTUAL " + gridCls + ".getRoomByID " + roomDesc;
        String pRoomCall = "INVOKESTATIC " + lockCls + ".getRoomByID (L" + gridCls + ";J)Lzombie/iso/areas/IsoRoom;";
        boolean roomSitesLocked = true;
        for (String[] site : roomSites) {
            MethodNode vSite = methodFromJar(jar, site[0], site[1], site[2]);
            MethodNode pSite = method(distJava, site[0], site[1], site[2]);
            if (!methodText(vSite).replace(vRoomCall, pRoomCall).equals(methodText(pSite))
                    || countExactCalls(pSite, Opcodes.INVOKEVIRTUAL, gridCls, "getRoomByID", roomDesc) != 0) {
                System.out.println("  !! 未同形改道: " + site[0] + "." + site[1]);
                roomSitesLocked = false;
            }
        }
        failed += check("W68 五個 getRoomByID 呼叫點同形改道 MetaGridLock.getRoomByID，其餘指令與 frames 保留", roomSitesLocked);
        MethodNode vDataRoot = methodFromJar(jar, dataRootCls, "clientProcessBuildings", "()V");
        MethodNode pDataRoot = method(distJava, dataRootCls, "clientProcessBuildings", "()V");
        failed += check("W68 clientProcessBuildings 唯一呼叫點（DataRoot.clientProcessBuildings）同形改道 MetaGridLock，其餘指令與 frames 保留",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, rebuildCls, "clientProcessBuildings", rebuildDesc)
                        .equals(List.of(dataRootCls + ".clientProcessBuildings()V"))
                && methodText(vDataRoot).replace("INVOKEVIRTUAL " + rebuildCls + ".clientProcessBuildings " + rebuildDesc,
                        "INVOKESTATIC " + lockCls + ".clientProcessBuildings (L" + rebuildCls + ";" + rebuildDesc.substring(1))
                        .equals(methodText(pDataRoot)));

        // 不死結的依據（docs/patches.md 2cd）。等鎖的執行緒只會停在上面 6 個改道點；死結要有「拿著鎖的執行緒在等一個等鎖的執行緒」。
        JarIndex index = JarIndex.load(jar);
        List<String> roomWaits = new ArrayList<>();
        Map<String, MethodNode> roomClosure = index.closure(gridCls, "getRoomByID", roomDesc, true, 200);
        if (roomClosure == null) {
            roomWaits.add("閉包超過 200 個方法");
        } else {
            roomClosure.forEach((key, m) -> {
                if ((m.access & (Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_NATIVE)) != 0) {
                    roomWaits.add(key + " synchronized/native");
                }
                if (countOpcode(m, Opcodes.MONITORENTER) != 0) {
                    roomWaits.add(key + " monitorenter");
                }
                roomWaits.addAll(index.jdkWaits(key, m));
            });
        }
        roomWaits.forEach(v -> System.out.println("  !! " + v));
        failed += check("W68 依據：getRoomByID 的遞移呼叫（虛擬呼叫含 jar 內所有覆寫）不進 monitor／synchronized／native，不呼叫 JDK 等待 API",
                roomWaits.isEmpty());
        Map<String, List<String>> streamerFrames = Map.of(
                "zombie/iso/WorldStreamer", List.of("threadLoop", "loadReceivedChunks", "DoChunk", "DoChunkAlways"),
                "zombie/iso/IsoChunk", List.of("LoadChunk", "LoadOrCreate", "LoadFromDisk", "LoadFromBuffer", "LoadFromDiskOrBuffer",
                        "LoadFromDiskOrBufferInternal", "assignRoom", "ensureNotNull", "EnsureSurroundNotNull", "getRoom"),
                "zombie/iso/IsoGridSquare", List.of("setRoomID"),
                "zombie/iso/IsoCell", List.of("PlaceLot"));
        List<String> frameHolds = new ArrayList<>();
        for (var frame : streamerFrames.entrySet()) {
            for (MethodNode m : index.classes().get(frame.getKey()).methods) {
                if (frame.getValue().contains(m.name)) {
                    frameHolds.addAll(frameLocks(frame.getKey() + "." + m.name + m.desc, m));
                }
            }
        }
        for (MethodNode m : index.classes().get("zombie/iso/CellLoader").methods) {
            frameHolds.addAll(frameLocks("zombie/iso/CellLoader." + m.name + m.desc, m));
        }
        frameHolds.forEach(v -> System.out.println("  !! " + v));
        failed += check("W68 依據：streamer 從 threadLoop 到 IsoChunk.getRoom（含 CellLoader／PlaceLot 新 chunk 路徑）每一層都不拿著鎖往下呼叫",
                frameHolds.isEmpty());
        // 重建拿著鎖時可以進別的 monitor（等鎖的 streamer 手上沒有），但不能等 streamer：遞移呼叫（只走宣告的實作）不碰 WorldStreamer；
        // 會等待的 JDK 呼叫釘死成已審過的清單——全在 Lua 除錯器的巢狀畫面迴圈或伺服器送封包，客戶端重建走不到。清單一變就轉紅，重新稽核。
        Map<String, MethodNode> rebuildClosure = index.closure(rebuildCls, "clientProcessBuildings", rebuildDesc, false, 20000);
        Set<String> rebuildWaits = new java.util.TreeSet<>();
        List<String> streamerTouches = new ArrayList<>();
        if (rebuildClosure != null) {
            rebuildClosure.forEach((key, m) -> {
                rebuildWaits.addAll(index.jdkWaits(key, m));
                if (countCallsToOwner(m, "zombie/iso/WorldStreamer") + countFieldTouchesOfOwner(m, "zombie/iso/WorldStreamer") != 0) {
                    streamerTouches.add(key);
                }
            });
        }
        Set<String> reviewedRebuildWaits = Set.of(
                "zombie/core/SpriteRenderer.waitForReadySlotToOpen()V -> java/lang/Object.wait",
                "zombie/core/SpriteRenderer.waitForReadyState(Ljava/util/function/BooleanSupplier;)Z -> java/lang/Object.wait",
                "zombie/core/opengl/RenderContextQueueItem.waitUntilFinished(Ljava/util/function/BooleanSupplier;)V -> java/lang/Object.wait",
                "zombie/core/textures/TextureDraw.GetFutureResultNoThrow()V -> java/util/concurrent/Future.get",
                "zombie/core/textures/TextureDraw.GetFutureResultThrow()V -> java/util/concurrent/Future.get",
                "zombie/core/raknet/UdpConnection.startPacket()Lzombie/core/network/ByteBufferWriter; -> java/util/concurrent/locks/Lock.lock",
                "zombie/ui/UIManager$Sync.endFrame()V -> java/lang/Thread.sleep",
                "zombie/iso/sprite/IsoSpriteInstance.get(Lzombie/iso/sprite/IsoSprite;)Lzombie/iso/sprite/IsoSpriteInstance; -> java/lang/Thread.onSpinWait");
        if (!rebuildWaits.equals(reviewedRebuildWaits)) {
            rebuildWaits.stream().filter(w -> !reviewedRebuildWaits.contains(w)).forEach(w -> System.out.println("  !! 新的等待: " + w));
            reviewedRebuildWaits.stream().filter(w -> !rebuildWaits.contains(w)).forEach(w -> System.out.println("  !! 消失的等待: " + w));
        }
        streamerTouches.forEach(t -> System.out.println("  !! 碰 WorldStreamer: " + t));
        failed += check("W68 依據：重建（clientProcessBuildings 的遞移呼叫）不碰 WorldStreamer，會等待的 JDK 呼叫與已審清單相同（"
                        + (rebuildClosure == null ? "閉包過大" : rebuildClosure.size() + " 個方法") + "）",
                rebuildClosure != null && streamerTouches.isEmpty() && rebuildWaits.equals(reviewedRebuildWaits));

        MethodNode gRoom = method(distJava, lockCls, "getRoomByID", "(L" + gridCls + ";J)Lzombie/iso/areas/IsoRoom;");
        MethodNode gRebuild = method(distJava, lockCls, "clientProcessBuildings", "(L" + rebuildCls + ";" + rebuildDesc.substring(1));
        failed += check("W68 helper：開與關各呼叫原方法一次（共 2 個呼叫點），鎖是公平的 ReentrantLock",
                countExactCalls(gRoom, Opcodes.INVOKEVIRTUAL, gridCls, "getRoomByID", roomDesc) == 2
                && countExactCalls(gRebuild, Opcodes.INVOKEVIRTUAL, rebuildCls, "clientProcessBuildings", rebuildDesc) == 2
                && countExactCalls(method(distJava, lockCls, "<clinit>", "()V"), Opcodes.INVOKESPECIAL,
                        "java/util/concurrent/locks/ReentrantLock", "<init>", "(Z)V") == 1);
        return failed;
    }

    /** W84：42.21.0 原版 FBORenderCell.renderOneLevel_Blood 兩個多載的 debuglessMethodText SHA-256（候選等價性的依據；變了就重新核對）。 */
    static final String W84_BLOOD6_SHA = "cdadbc4821d67d776d5a7d4bd345bd5349c8090700840281b2829be5a173ffb8";
    static final String W84_BLOOD4_SHA = "8e2e806b683dc8fe4771c0b0c33f9952dbeaa0727b96e11cc06c49d96d9b81d6";
    /** W84：42.21.0 原版 BoundedQueue 整類的 debuglessClassText SHA-256（SplatQueue 覆寫的四個方法是全部會改內容的路徑；變了就重新稽核）。 */
    static final String W84_QUEUE_SHA = "806983e235c4608044ee5ad0d1b54ec94fdfeed58a83b9f500cbf28641cb5098";

    /**
     * W84 鄰居 chunk 血跡的位置索引（docs/patches.md 2cs；FBORenderCell 與 IsoChunk，PZ_Optimization 也換，相容版不裝）。
     * 存在理由：renderOneLevel 每畫一層呼叫 6 參數多載 1 次（自己）、4 參數多載 8 次（鄰居），4 參數版只把範圍換成本 chunk
     * 外擴 1 格再呼叫 6 參數版。TIS 改掉這個掃法時轉紅＝重估撤刀。
     * 等價性依據：兩個多載的文字以 SHA 整個釘住（掃描迴圈以 size()／get(i) 依序走 fade 與 floorBloodSplats、範圍以
     * i2f(cx)+b.x 比 i2f(min/max)、掃描時不改清單；這份文字變了就重新核對 BloodSplatIndex 的證明）；BoundedQueue 整類以 SHA
     * 釘住，會改內容的方法正好是 SplatQueue 覆寫的四個；血跡的 x、y 只在 IsoFloorBloodSplat 建構子與 load 寫入，load 全 jar
     * 只在 IsoChunk 讀檔時對剛建好的物件呼叫一次（放進清單前）；兩份清單只在 IsoChunk 兩個建構子以空的原版實作建立。
     */
    static int bloodSplatChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String cellCls = "zombie/iso/fboRenderChunk/FBORenderCell";
        String chunkCls = "zombie/iso/IsoChunk";
        String queueCls = "zombie/core/utils/BoundedQueue";
        String splatCls = "zombie/iso/IsoFloorBloodSplat";
        String index = "zombie/mdc/BloodSplatIndex";
        String desc6 = "(L" + chunkCls + ";IIIII)V";
        String desc4 = "(L" + chunkCls + ";III)V";
        String levelDesc = "(L" + chunkCls + ";IIJLzombie/core/opengl/Shader;Lzombie/core/opengl/Shader;)V";
        MethodNode vLevel = methodFromJar(jar, cellCls, "renderOneLevel", levelDesc);
        MethodNode v6 = methodFromJar(jar, cellCls, "renderOneLevel_Blood", desc6);
        MethodNode v4 = methodFromJar(jar, cellCls, "renderOneLevel_Blood", desc4);
        failed += check("W84 存在理由：renderOneLevel 每層呼叫 6 參數多載 1 次、4 參數（鄰居）8 次；4 參數版只呼叫 6 參數版 1 次",
                countExactCalls(vLevel, Opcodes.INVOKEVIRTUAL, cellCls, "renderOneLevel_Blood", desc6) == 1
                && countExactCalls(vLevel, Opcodes.INVOKEVIRTUAL, cellCls, "renderOneLevel_Blood", desc4) == 8
                && countExactCalls(v4, Opcodes.INVOKEVIRTUAL, cellCls, "renderOneLevel_Blood", desc6) == 1
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, cellCls, "renderOneLevel_Blood", desc6).size() == 2);
        failed += check("W84 等價性依據：原版兩個 renderOneLevel_Blood 的文字與核對過的 42.21.0 相同（SHA-256）",
                sha256Hex(debuglessMethodText(jar, cellCls, "renderOneLevel_Blood", desc6)).equals(W84_BLOOD6_SHA)
                && sha256Hex(debuglessMethodText(jar, cellCls, "renderOneLevel_Blood", desc4)).equals(W84_BLOOD4_SHA));
        failed += check("W84 等價性依據：IsoFloorBloodSplat 的 x、y 只在建構子與 load 寫入",
                jarWideFieldRefs(jar, Opcodes.PUTFIELD, splatCls, "x").equals(Map.of(splatCls + ".<init>", 1, splatCls + ".load", 1))
                && jarWideFieldRefs(jar, Opcodes.PUTFIELD, splatCls, "y").equals(Map.of(splatCls + ".<init>", 1, splatCls + ".load", 1)));
        String loadDesc = "(Ljava/nio/ByteBuffer;I)V";
        String loaderDesc = "(Ljava/nio/ByteBuffer;)V";
        String loaderText = debuglessMethodText(jar, chunkCls, "LoadFromDiskOrBufferInternal", loaderDesc);
        java.util.regex.Matcher freshLoad = java.util.regex.Pattern.compile("    NEW " + splatCls + "\n    DUP\n    INVOKESPECIAL "
                + splatCls + ".<init> \\(\\)V\n    ASTORE (\\d+)\n    ALOAD \\1\n    ALOAD \\d+\n    ILOAD \\d+\n    INVOKEVIRTUAL "
                + splatCls + ".load \\(Ljava/nio/ByteBuffer;I\\)V\n").matcher(loaderText);
        int freshLoads = 0;
        while (freshLoad.find()) {
            freshLoads++;
        }
        failed += check("W84 等價性依據：IsoFloorBloodSplat.load 全 jar 只有 IsoChunk.LoadFromDiskOrBufferInternal 呼叫一次，"
                        + "對象是前一行 new 出來的物件（還沒放進清單）",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, splatCls, "load", loadDesc)
                        .equals(List.of(chunkCls + ".LoadFromDiskOrBufferInternal" + loaderDesc))
                && freshLoads == 1);
        String queuePut = "    PUTFIELD " + chunkCls + ".floorBloodSplats : L" + queueCls + ";\n";
        String fadePut = "    PUTFIELD " + chunkCls + ".floorBloodSplatsFade : Ljava/util/ArrayList;\n";
        String[] ctorDescs = {"(Lzombie/iso/IsoCell;)V", "(Lzombie/iso/WorldReuserThread;)V"};
        boolean ctorsVanilla = jarWideFieldRefs(jar, Opcodes.PUTFIELD, chunkCls, "floorBloodSplats").equals(Map.of(chunkCls + ".<init>", 2))
                && jarWideFieldRefs(jar, Opcodes.PUTFIELD, chunkCls, "floorBloodSplatsFade").equals(Map.of(chunkCls + ".<init>", 2));
        boolean ctorsPatched = true;
        for (String ctorDesc : ctorDescs) {
            String vText = methodText(methodFromJar(jar, chunkCls, "<init>", ctorDesc));
            ctorsVanilla &= vText.contains("    NEW " + queueCls + "\n    DUP\n    SIPUSH 1000\n    INVOKESPECIAL " + queueCls
                    + ".<init> (I)V\n" + queuePut)
                    && vText.contains("    NEW java/util/ArrayList\n    DUP\n    INVOKESPECIAL java/util/ArrayList.<init> ()V\n" + fadePut);
            ctorsPatched &= methodText(method(distJava, chunkCls, "<init>", ctorDesc)).equals(vText
                    .replace(queuePut, "    INVOKESTATIC " + index + ".wrapQueue (L" + queueCls + ";)L" + queueCls + ";\n" + queuePut)
                    .replace(fadePut, "    INVOKESTATIC " + index + ".wrapFade (Ljava/util/ArrayList;)Ljava/util/ArrayList;\n" + fadePut));
        }
        failed += check("W84 等價性依據：兩份清單只在 IsoChunk 兩個建構子各寫一次，都是剛建好的空 BoundedQueue(1000)／ArrayList", ctorsVanilla);
        ClassNode vQueue = classNodeFromJar(jar, queueCls);
        List<String> mutators = new ArrayList<>();
        for (MethodNode m : vQueue.methods) {
            boolean writes = !m.name.equals("<init>") && (countOpcode(m, Opcodes.AASTORE) > 0 || countOpcode(m, Opcodes.PUTFIELD) > 0);
            if (writes) {
                mutators.add(m.name + m.desc);
            }
        }
        java.util.Collections.sort(mutators);
        ClassNode gQueue = classNode(distJava, index + "$SplatQueue");
        boolean queueOverrides = mutators.stream().allMatch(sig -> gQueue.methods.stream().anyMatch(m -> (m.name + m.desc).equals(sig)));
        failed += check("W84 等價性依據：BoundedQueue 整類與核對過的 42.21.0 相同（SHA-256），會改內容的方法正好是 add／clear／remove／"
                        + "removeFirst，SplatQueue 全部覆寫（多記一次變動）",
                sha256Hex(debuglessClassText(jar, queueCls)).equals(W84_QUEUE_SHA)
                && (vQueue.access & Opcodes.ACC_FINAL) == 0
                && mutators.equals(List.of("add(Ljava/lang/Object;)V", "clear()V", "remove(I)Ljava/lang/Object;", "removeFirst()Ljava/lang/Object;"))
                && queueOverrides);
        ClassNode gFade = classNode(distJava, index + "$FadeList");
        failed += check("W84 helper：FadeList 記 set，replaceAll／sort／removeAll／retainAll／subList／reversed 呼叫前標成不可信",
                List.of("set(ILjava/lang/Object;)Ljava/lang/Object;", "replaceAll(Ljava/util/function/UnaryOperator;)V",
                        "sort(Ljava/util/Comparator;)V", "removeAll(Ljava/util/Collection;)Z", "retainAll(Ljava/util/Collection;)Z",
                        "subList(II)Ljava/util/List;", "reversed()Ljava/util/List;").stream()
                        .allMatch(sig -> gFade.methods.stream().anyMatch(m -> (m.name + m.desc).equals(sig))));

        String v6Text = methodText(v6);
        String expected6 = "    ALOAD 1\n    ILOAD 3\n    ILOAD 4\n    ILOAD 5\n    ILOAD 6\n    INVOKESTATIC " + index
                + ".enter (L" + chunkCls + ";IIII)V\n"
                + v6Text.replace("    INVOKEVIRTUAL java/util/ArrayList.size ()I\n",
                                "    INVOKESTATIC " + index + ".listSize (Ljava/util/ArrayList;)I\n")
                        .replace("    INVOKEVIRTUAL java/util/ArrayList.get (I)Ljava/lang/Object;\n",
                                "    INVOKESTATIC " + index + ".listGet (Ljava/util/ArrayList;I)Ljava/lang/Object;\n")
                        .replace("    INVOKEVIRTUAL " + queueCls + ".size ()I\n",
                                "    INVOKESTATIC " + index + ".queueSize (L" + queueCls + ";)I\n")
                        .replace("    INVOKEVIRTUAL " + queueCls + ".get (I)Ljava/lang/Object;\n",
                                "    INVOKESTATIC " + index + ".queueGet (L" + queueCls + ";I)Ljava/lang/Object;\n");
        boolean cellOthersSame = classNodeFromJar(jar, cellCls).methods.stream()
                .filter(m -> !(m.name.equals("renderOneLevel_Blood") && m.desc.equals(desc6))).allMatch(m -> {
                    try {
                        return methodText(m).equals(methodText(method(distJava, cellCls, m.name, m.desc)));
                    } catch (Exception e) {
                        return false;
                    }
                });
        failed += check("W84 手術後：6 參數 renderOneLevel_Blood 頭部 enter(chunk, minX, minY, maxX, maxY)，6 個 ArrayList.get、3 個 size、"
                        + "BoundedQueue.size／get 同形改道 BloodSplatIndex，其餘指令與 frames 不變；FBORenderCell 其餘方法不變",
                countExactCalls(v6, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "get", "(I)Ljava/lang/Object;") == 6
                && countExactCalls(v6, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "size", "()I") == 3
                && countExactCalls(v6, Opcodes.INVOKEVIRTUAL, queueCls, "size", "()I") == 1
                && countExactCalls(v6, Opcodes.INVOKEVIRTUAL, queueCls, "get", "(I)Ljava/lang/Object;") == 1
                && methodText(method(distJava, cellCls, "renderOneLevel_Blood", desc6)).equals(expected6)
                && cellOthersSame);
        Set<String> chunkPatched = Set.of("loadInMainThread()V", "getRoom(J)Lzombie/iso/areas/IsoRoom;",
                "<init>" + ctorDescs[0], "<init>" + ctorDescs[1]);
        boolean chunkOthersSame = classNodeFromJar(jar, chunkCls).methods.stream()
                .filter(m -> !chunkPatched.contains(m.name + m.desc)).allMatch(m -> {
                    try {
                        return methodText(m).equals(methodText(method(distJava, chunkCls, m.name, m.desc)));
                    } catch (Exception e) {
                        return false;
                    }
                });
        failed += check("W84 手術後：IsoChunk 兩個建構子在 PUTFIELD floorBloodSplats／floorBloodSplatsFade 之前各插 wrapQueue／wrapFade，"
                        + "其餘指令不變；IsoChunk 除了 W57、W68、W84 的四個方法都不變", ctorsPatched && chunkOthersSame);
        return failed;
    }

    /** W117：helper 依賴的原版本體（42.22.2，去 debug 的 methodText SHA-256）；迴圈本體與兩個查詢變了就要重新核對等價依據。 */
    static final String[][] MAP_SYMBOL_LOCKED = {
            {"zombie/worldMap/symbols/SymbolsRenderData", "renderMain", "(Lzombie/worldMap/UIWorldMap;Lzombie/worldMap/symbols/WorldMapSymbols;"
                    + "Lzombie/worldMap/symbols/SymbolsLayoutData;Lzombie/worldMap/styles/WorldMapStyle;)V",
                    "4051a82512734b73ced78c23fc6976884d1801897399f0b59cb788ff7a11980e"},
            {"zombie/worldMap/symbols/WorldMapSymbols", "isSymbolVisible",
                    "(Lzombie/worldMap/UIWorldMap;Lzombie/worldMap/symbols/WorldMapBaseSymbol;)Z",
                    "db464b133a0bb38150df4819e128ee2f568e33313c0b93e8fdfdac365091623a"},
            {"zombie/worldMap/symbols/WorldMapBaseSymbol", "isVisible", "(Lzombie/worldMap/UIWorldMap;)Z",
                    "e816a971075720b70ad0e32cd37350dc4ffb2a6984b96df0e5a97a8310c6e791"},
            {"zombie/worldMap/symbols/WorldMapBaseSymbol", "isAuthorLocalPlayer", "()Z",
                    "2acb43a2e4eafb5c72ba16954169c37ceb66c792b8fa321d398bb195525bd221"},
            {"zombie/worldMap/symbols/WorldMapBaseSymbol", "isOnScreen", "(Lzombie/worldMap/UIWorldMap;)Z",
                    "be82fa0a1e30093ca998d7d520960386a224514c0fd9e65208cf34c1a991ce01"},
            {"zombie/worldMap/symbols/WorldMapBaseSymbol", "widthScaled", "(Lzombie/worldMap/UIWorldMap;)F",
                    "a4e0ce79487629c645524cf87c0d800f440e11e05d1b7cbcf855a527140729fc"},
            {"zombie/worldMap/symbols/WorldMapBaseSymbol", "heightScaled", "(Lzombie/worldMap/UIWorldMap;)F",
                    "af005819c35180a46eef2146fafc905e668ea6082fb8ba05e6d388c6406d6ffa"},
            {"zombie/worldMap/symbols/WorldMapBaseSymbol", "getDisplayScale", "(Lzombie/worldMap/UIWorldMap;)F",
                    "197d87d2889670b55bf14718108d1dcba3e0aad33349ad300378e297dfefb7c1"},
            {"zombie/worldMap/symbols/WorldMapTextSymbol", "isVisible", "(Lzombie/worldMap/UIWorldMap;)Z",
                    "191300e92ec14addbd1aab0466cef2738cf71c5be47e6b0ae629bc68864eeb35"},
            {"zombie/worldMap/symbols/WorldMapTextSymbol", "widthScaled", "(Lzombie/worldMap/UIWorldMap;)F",
                    "9cefb91d0b60cf3e49e1695e53ff4db3d5896897a70c1e54f89c6776f65a7433"},
            {"zombie/worldMap/symbols/WorldMapTextSymbol", "heightScaled", "(Lzombie/worldMap/UIWorldMap;)F",
                    "0ad9f81155f19340f2516a3c207a79deaa267faf3602a3088551e0a79214edfa"},
            {"zombie/worldMap/symbols/WorldMapTextSymbol", "getDisplayScale", "(Lzombie/worldMap/UIWorldMap;)F",
                    "504cfc7e087dd0dae8c317aeaa8f9e854164a570ad647ed2a1e06d2422451854"},
            {"zombie/worldMap/symbols/WorldMapTextSymbol", "createCopy", "()Lzombie/worldMap/symbols/WorldMapBaseSymbol;",
                    "0e3af9e8e916ab24c296445ca5622e6e5e8c75fc2cf15a5eb09a402b11ef02d4"},
            {"zombie/worldMap/symbols/WorldMapTextureSymbol", "createCopy", "()Lzombie/worldMap/symbols/WorldMapBaseSymbol;",
                    "7025c1221290e988e0abc246f89fa16257ae981d33244c33ef14d018c3392e06"},
            {"zombie/worldMap/symbols/SymbolsLayoutData", "initMainThread", "(Lzombie/worldMap/symbols/WorldMapBaseSymbol;"
                    + "Lzombie/worldMap/symbols/WorldMapBaseSymbol;Lzombie/worldMap/symbols/SymbolsLayoutData;Lzombie/worldMap/styles/WorldMapStyle;)V",
                    "ef88057c127cb59511cbb088817d29a219198302dd8e2739ee5983cd056893ef"},
            {"zombie/iso/areas/SafeHouse", "hasSafehouse", "(Ljava/lang/String;)Lzombie/iso/areas/SafeHouse;",
                    "d2dfa9329e71743938da36ff30b71ef6ad4320b5447648d51ad5a455f549a4e2"},
            {"zombie/characters/Faction", "getPlayerFaction", "(Ljava/lang/String;)Lzombie/characters/Faction;",
                    "479a6807e2653a02be3238abc9bb990917077e677dd0afd54fd0df5adc19b3c2"},
    };

    /**
     * W117 地圖分享標記的查詢記憶（docs/patches.md 2dy；三個變體都裝）：存在理由（原版迴圈恰一個 isSymbolVisible、一個 isOnScreen，
     * isVisible 內 3＋3 個查詢）、手術後全文（renderMain 頭部 enter、offset 89 改道；isVisible 6 個同形改道；其餘指令、frames 與
     * 兩個 class 的其他方法不變）、原版本體 SHA 鎖（含負對照）。
     */
    static int mapSymbolMemoChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String pkg = "zombie/worldMap/symbols/";
        String memo = "zombie/mdc/MapSymbolMemo";
        String ui = "Lzombie/worldMap/UIWorldMap;";
        String renderDesc = MAP_SYMBOL_LOCKED[0][2];
        String symVisDesc = "(" + ui + "L" + pkg + "WorldMapBaseSymbol;)Z";
        String factionDesc = "(Ljava/lang/String;)Lzombie/characters/Faction;";
        String houseDesc = "(Ljava/lang/String;)Lzombie/iso/areas/SafeHouse;";
        MethodNode vRender = methodFromJar(jar, pkg + "SymbolsRenderData", "renderMain", renderDesc);
        MethodNode vVisible = methodFromJar(jar, pkg + "WorldMapBaseSymbol", "isVisible", "(" + ui + ")Z");
        failed += check("W117 存在理由：原版 renderMain 每則標記呼叫 isSymbolVisible、isOnScreen 各 1 次；isVisible 內 getPlayerFaction 3 次、"
                        + "hasSafehouse 3 次",
                countExactCalls(vRender, Opcodes.INVOKEVIRTUAL, pkg + "WorldMapSymbols", "isSymbolVisible", symVisDesc) == 1
                && countExactCalls(vRender, Opcodes.INVOKEVIRTUAL, pkg + "WorldMapBaseSymbol", "isOnScreen", "(" + ui + ")Z") == 1
                && countExactCalls(vVisible, Opcodes.INVOKESTATIC, "zombie/characters/Faction", "getPlayerFaction", factionDesc) == 3
                && countExactCalls(vVisible, Opcodes.INVOKESTATIC, "zombie/iso/areas/SafeHouse", "hasSafehouse", houseDesc) == 3);

        String expectedRender = "    ALOAD 0\n    INVOKESTATIC " + memo + ".enter (L" + pkg + "SymbolsRenderData;)V\n"
                + methodText(vRender).replace("    INVOKEVIRTUAL " + pkg + "WorldMapSymbols.isSymbolVisible " + symVisDesc + "\n",
                        "    INVOKESTATIC " + memo + ".isSymbolVisible (L" + pkg + "WorldMapSymbols;" + ui + "L" + pkg + "WorldMapBaseSymbol;)Z\n");
        String expectedVisible = methodText(vVisible)
                .replace("    INVOKESTATIC zombie/characters/Faction.getPlayerFaction " + factionDesc + "\n",
                        "    INVOKESTATIC " + memo + ".getPlayerFaction " + factionDesc + "\n")
                .replace("    INVOKESTATIC zombie/iso/areas/SafeHouse.hasSafehouse " + houseDesc + "\n",
                        "    INVOKESTATIC " + memo + ".hasSafehouse " + houseDesc + "\n");
        failed += check("W117 手術後：renderMain 頭部 enter(this)、isSymbolVisible 改道 MapSymbolMemo（isOnScreen 不動），isVisible 的 3 個 "
                        + "getPlayerFaction、3 個 hasSafehouse 同形改道，其餘指令與 frames 不變；兩個 class 的其他方法不變",
                methodText(method(distJava, pkg + "SymbolsRenderData", "renderMain", renderDesc)).equals(expectedRender)
                && methodText(method(distJava, pkg + "WorldMapBaseSymbol", "isVisible", "(" + ui + ")Z")).equals(expectedVisible)
                && othersSame(distJava, jar, pkg + "SymbolsRenderData", "renderMain" + renderDesc)
                && othersSame(distJava, jar, pkg + "WorldMapBaseSymbol", "isVisible(" + ui + ")Z"));
        failed += shaLocks(jar, "W117", MAP_SYMBOL_LOCKED);
        return failed;
    }

    /** 修補後的 class 除了 patched 那一個方法（name+desc），其餘方法的文字與 jar 原版相同。 */
    static boolean othersSame(Path distJava, Path jar, String cls, String patched) throws Exception {
        return classNodeFromJar(jar, cls).methods.stream().filter(m -> !(m.name + m.desc).equals(patched)).allMatch(m -> {
            try {
                return methodText(m).equals(methodText(method(distJava, cls, m.name, m.desc)));
            } catch (Exception e) {
                return false;
            }
        });
    }

    /** 全 jar 對 owner.name desc 的呼叫點清冊（「class.method desc」，每個呼叫點一筆，排序）。 */
    static List<String> jarWideCallers(Path jar, int opcode, String owner, String name, String desc) throws Exception {
        List<String> callers = new ArrayList<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e)).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (MethodNode m : cn.methods) {
                    for (int i = countExactCalls(m, opcode, owner, name, desc); i > 0; i--) {
                        callers.add(cn.name + "." + m.name + m.desc);
                    }
                }
            }
        }
        java.util.Collections.sort(callers);
        return callers;
    }

    /** 方法內對某個類別任何欄位的存取次數。 */
    static int countFieldTouchesOfOwner(MethodNode m, String owner) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof FieldInsnNode fi && fi.owner.equals(owner)) {
                count++;
            }
        }
        return count;
    }

    /** 整個 jar 的類別索引（W68 呼叫閉包用）。 */
    record JarIndex(Map<String, ClassNode> classes, Map<String, List<String>> subtypes) {

        static JarIndex load(Path jar) throws Exception {
            Map<String, ClassNode> classes = new HashMap<>();
            Map<String, List<String>> subtypes = new HashMap<>();
            try (ZipFile zf = new ZipFile(jar.toFile())) {
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.getName().endsWith(".class")) {
                        ClassNode cn = new ClassNode();
                        new ClassReader(zf.getInputStream(e)).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                        classes.put(cn.name, cn);
                    }
                }
            }
            for (ClassNode cn : classes.values()) {
                if (cn.superName != null) {
                    subtypes.computeIfAbsent(cn.superName, k -> new ArrayList<>()).add(cn.name);
                }
                for (String itf : cn.interfaces) {
                    subtypes.computeIfAbsent(itf, k -> new ArrayList<>()).add(cn.name);
                }
            }
            return new JarIndex(classes, subtypes);
        }

        /**
         * owner.name desc 在 jar 內的遞移呼叫閉包（鍵＝「class.method desc」）。cha＝虛擬／介面呼叫再加上 jar 內子型別的覆寫，
         * 否則只走宣告的實作；lambda 本體也算。走到超過 limit 個方法回 null（閉包變大＝要重新稽核）。
         */
        Map<String, MethodNode> closure(String owner, String name, String desc, boolean cha, int limit) {
            Map<String, MethodNode> seen = new java.util.LinkedHashMap<>();
            java.util.ArrayDeque<String[]> todo = new java.util.ArrayDeque<>();
            todo.add(new String[]{owner, name, desc});
            while (!todo.isEmpty()) {
                String[] k = todo.poll();
                String key = k[0] + "." + k[1] + k[2];
                MethodNode m = declaredMethod(classes.get(k[0]), k[1], k[2]);
                if (m == null || seen.containsKey(key)) {
                    continue;
                }
                seen.put(key, m);
                if (seen.size() > limit) {
                    return null;
                }
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof MethodInsnNode mi && classes.containsKey(mi.owner)) {
                        String impl = declaringClass(mi.owner, mi.name, mi.desc);
                        if (impl != null) {
                            todo.add(new String[]{impl, mi.name, mi.desc});
                        }
                        if (cha && (mi.getOpcode() == Opcodes.INVOKEVIRTUAL || mi.getOpcode() == Opcodes.INVOKEINTERFACE)) {
                            java.util.ArrayDeque<String> subs = new java.util.ArrayDeque<>(subtypes.getOrDefault(mi.owner, List.of()));
                            Set<String> visited = new HashSet<>();
                            while (!subs.isEmpty()) {
                                String sub = subs.poll();
                                if (visited.add(sub)) {
                                    if (declaredMethod(classes.get(sub), mi.name, mi.desc) != null) {
                                        todo.add(new String[]{sub, mi.name, mi.desc});
                                    }
                                    subs.addAll(subtypes.getOrDefault(sub, List.of()));
                                }
                            }
                        }
                    } else if (in instanceof InvokeDynamicInsnNode indy) {
                        for (Object arg : indy.bsmArgs) {
                            if (arg instanceof Handle h && classes.containsKey(h.getOwner())) {
                                String impl = declaringClass(h.getOwner(), h.getName(), h.getDesc());
                                if (impl != null) {
                                    todo.add(new String[]{impl, h.getName(), h.getDesc()});
                                }
                            }
                        }
                    }
                }
            }
            return seen;
        }

        /** 往父類別與介面找實際宣告這個方法的 jar 內類別。 */
        String declaringClass(String owner, String name, String desc) {
            java.util.ArrayDeque<String> todo = new java.util.ArrayDeque<>(List.of(owner));
            while (!todo.isEmpty()) {
                ClassNode cn = classes.get(todo.poll());
                if (cn == null) {
                    continue;
                }
                if (declaredMethod(cn, name, desc) != null) {
                    return cn.name;
                }
                if (cn.superName != null) {
                    todo.add(cn.superName);
                }
                todo.addAll(cn.interfaces);
            }
            return null;
        }

        /**
         * 方法內對 jar 外（JDK）會讓執行緒等待的呼叫：「key -> owner.name」。涵蓋 Object.wait、Thread.join／sleep／onSpinWait／yield、
         * j.u.c 的 lock／lockInterruptibly／限時 tryLock、await*、park*、acquire*、阻塞佇列的 put／take／限時 offer、poll、
         * Future／ForkJoinTask 的 get、join、Exchanger、invokeAll／Any，與 FileChannel.lock。JDK 同步容器（Vector 等）的方法鎖
         * 只鎖自己、不回呼，不算。
         */
        List<String> jdkWaits(String key, MethodNode m) {
            List<String> waits = new ArrayList<>();
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode mi && !classes.containsKey(mi.owner) && waits(mi.owner, mi.name, mi.desc)) {
                    waits.add(key + " -> " + mi.owner + "." + mi.name);
                }
            }
            return waits;
        }

        static boolean waits(String owner, String name, String desc) {
            if (owner.equals("java/lang/Object")) {
                return name.equals("wait");
            }
            if (owner.equals("java/lang/Thread")) {
                return name.equals("join") || name.equals("sleep") || name.equals("onSpinWait") || name.equals("yield");
            }
            if (owner.startsWith("java/nio/channels/")) {
                return name.equals("lock");
            }
            if (!owner.startsWith("java/util/concurrent/")) {
                return false;
            }
            boolean timed = desc.contains("Ljava/util/concurrent/TimeUnit;");
            return name.equals("lock") || name.equals("lockInterruptibly") || (name.equals("tryLock") && timed)
                    || name.startsWith("await") || name.contains("Await") || name.startsWith("park") || name.startsWith("acquire")
                    || name.equals("take") || (name.equals("put") && owner.contains("Blocking"))
                    || ((name.equals("offer") || name.equals("poll")) && timed)
                    || ((name.equals("get") || name.equals("join")) && (owner.contains("Future") || owner.contains("ForkJoinTask")))
                    || name.equals("exchange") || name.equals("invokeAll") || name.equals("invokeAny");
        }
    }

    /**
     * streamer 的一層呼叫框會不會拿著鎖往下呼叫：synchronized、monitorenter，或直接取得 j.u.c 鎖／號誌、FileChannel 鎖。
     * 框裡的 sleep 只是等時間、不拿著東西，不算。
     */
    static List<String> frameLocks(String key, MethodNode m) {
        List<String> holds = new ArrayList<>();
        if ((m.access & Opcodes.ACC_SYNCHRONIZED) != 0 || countOpcode(m, Opcodes.MONITORENTER) != 0) {
            holds.add(key + " synchronized/monitorenter");
        }
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi
                    && (mi.owner.startsWith("java/util/concurrent/") || mi.owner.startsWith("java/nio/channels/"))
                    && (mi.name.equals("lock") || mi.name.equals("lockInterruptibly") || mi.name.equals("tryLock")
                        || mi.name.startsWith("acquire"))) {
                holds.add(key + " -> " + mi.owner + "." + mi.name);
            }
        }
        return holds;
    }

    static MethodNode declaredMethod(ClassNode cn, String name, String desc) {
        if (cn == null) {
            return null;
        }
        for (MethodNode m : cn.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    /**
     * PatchInfo 是建置期生成的版本指紋——四個常數必須存在且非空，
     * 且 SIDE 要與本次建置的側別相符（生成失敗或寫錯側別＝log 會說謊，比沒版本號更糟）。
     */
    static boolean patchInfoOk(Path distJava, String expectedSide) throws Exception {
        ClassNode cn = classNode(distJava, "zombie/mdc/PatchInfo");
        for (String name : new String[]{"SIDE", "VERSION", "BUILT", "JAR"}) {
            String v = cn.fields.stream()
                    .filter(f -> f.name.equals(name) && f.desc.equals("Ljava/lang/String;"))
                    .map(f -> f.value instanceof String s ? s : null)
                    .findFirst().orElse(null);
            if (v == null || v.isBlank()) {
                return false;
            }
            if (name.equals("SIDE") && !v.equals(expectedSide)) {
                return false;
            }
        }
        return true;
    }

    static boolean hasField(ClassNode cn, String name, String desc) {
        return cn.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc));
    }

    static boolean finalField(ClassNode cn, String name, String desc) {
        return cn.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc) && (f.access & Opcodes.ACC_FINAL) != 0);
    }

    /** 讀 jar 內 vanilla class 的完整 ClassNode（欄位契約守門用）。 */
    static ClassNode classNodeFromJar(Path jar, String cls) throws Exception {
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            java.util.jar.JarEntry entry = jf.getJarEntry(cls + ".class");
            if (entry == null) {
                throw new IllegalStateException("jar 內找不到 " + cls + ".class（遊戲版本結構已變？）");
            }
            byte[] bytes = jf.getInputStream(entry).readAllBytes();
            ClassNode cn = new ClassNode();
            new ClassReader(bytes).accept(cn, 0);
            return cn;
        }
    }

    /** head-call 全序鎖：方法首兩條真指令＝aload_0；invokestatic helper，且該 helper 呼叫全方法恰一次。 */
    static boolean headCallOk(MethodNode m, String owner, String name, String desc) {
        AbstractInsnNode[] h = firstReal(m, 2);
        return h[0] instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == 0
                && h[1] instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC
                && mi.owner.equals(owner) && mi.name.equals(name) && mi.desc.equals(desc)
                && countExactCalls(m, Opcodes.INVOKESTATIC, owner, name, desc) == 1;
    }

    /** 多 slot head-call 全序鎖（W20 起）：首 N 條真指令＝依序 aload 各 slot；接 invokestatic helper 恰一次。 */
    static boolean headCallSlotsOk(MethodNode m, String owner, String name, String desc, int... slots) {
        AbstractInsnNode[] h = firstReal(m, slots.length + 1);
        for (int i = 0; i < slots.length; i++) {
            if (!(h[i] instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ALOAD || v.var != slots[i]) {
                return false;
            }
        }
        return h[slots.length] instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC
                && mi.owner.equals(owner) && mi.name.equals(name) && mi.desc.equals(desc)
                && countExactCalls(m, Opcodes.INVOKESTATIC, owner, name, desc) == 1;
    }

    /**
     * W52 名稱資料流：唯一 getUTF 緊接 ASTORE 4；兩個 IConnection.setUserName(I,String) 前一條都是 ALOAD 4；
     * slot 4 只另外被寫一次（stage 2 的 getUserName(I) 結果）——改道 getUTF 就等於決定兩個分支寫入的名稱。
     */
    static boolean coopNameFlowOk(MethodNode m, String readerCls, String connItf) {
        int utf = 0;
        int writes = 0;
        int stores = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi && mi.owner.equals(readerCls) && mi.name.equals("getUTF")) {
                utf++;
                if (!(nextReal(in) instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ASTORE || v.var != 4) {
                    return false;
                }
            } else if (in instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEINTERFACE
                    && mi.owner.equals(connItf) && mi.name.equals("setUserName") && mi.desc.equals("(ILjava/lang/String;)V")) {
                writes++;
                if (!(prevReal(in) instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ALOAD || v.var != 4) {
                    return false;
                }
            } else if (in instanceof VarInsnNode v && v.getOpcode() == Opcodes.ASTORE && v.var == 4) {
                stores++;
            }
        }
        return utf == 1 && writes == 2 && stores == 2;
    }

    /** 方法內 PUTFIELD owner.name 恰 1 處，且寫入值直接來自 ALOAD slot。 */
    static boolean putFieldFromLocal(MethodNode m, String owner, String name, int slot) {
        int puts = 0;
        boolean fromSlot = false;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD
                    && fi.owner.equals(owner) && fi.name.equals(name)) {
                puts++;
                fromSlot = prevReal(in) instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == slot;
            }
        }
        return puts == 1 && fromSlot;
    }

    /**
     * tail-call 全序鎖（W10-C 起）：每個 RETURN 的前兩條真指令＝aload_0；invokestatic helper，
     * 且該 helper 呼叫數＝RETURN 數（每個出口恰一次）。
     */
    static boolean tailCallOk(MethodNode m, String owner, String name, String desc) {
        int returns = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() != Opcodes.RETURN) {
                continue;
            }
            returns++;
            AbstractInsnNode call = prevReal(in);
            AbstractInsnNode load = call == null ? null : prevReal(call);
            if (!(call instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKESTATIC
                    || !mi.owner.equals(owner) || !mi.name.equals(name) || !mi.desc.equals(desc)
                    || !(load instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ALOAD || v.var != 0) {
                return false;
            }
        }
        return returns > 0 && countExactCalls(m, Opcodes.INVOKESTATIC, owner, name, desc) == returns;
    }

    /**
     * CtorCatch 結構鎖（W129 起）：恰一個 catch-any，範圍從 super 建構子呼叫的下一條真指令到 handler；
     * handler 是方法最後三條真指令 aload_0；invokestatic helper；athrow。
     */
    static boolean ctorCatchOk(MethodNode m, String superOwner, String owner, String name, String desc) {
        if (m.tryCatchBlocks.size() != 1) {
            return false;
        }
        var block = m.tryCatchBlocks.get(0);
        AbstractInsnNode load = nextReal(block.handler);
        AbstractInsnNode call = load == null ? null : nextReal(load);
        AbstractInsnNode last = call == null ? null : nextReal(call);
        return block.type == null && block.end == block.handler
                && prevReal(block.start) instanceof MethodInsnNode sup && sup.getOpcode() == Opcodes.INVOKESPECIAL
                && sup.owner.equals(superOwner) && sup.name.equals("<init>")
                && countExactCalls(m, Opcodes.INVOKESPECIAL, superOwner, "<init>", sup.desc) == 1
                && isVar(load, Opcodes.ALOAD, 0) && isCall(call, Opcodes.INVOKESTATIC, owner, name, desc)
                && last != null && last.getOpcode() == Opcodes.ATHROW && nextReal(last) == null;
    }

    /** 統計方法內對指定欄位的任何存取（GETFIELD/PUTFIELD/GETSTATIC/PUTSTATIC）。 */
    static int countFieldTouches(MethodNode m, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof FieldInsnNode fi && fi.owner.equals(owner) && fi.name.equals(name)) {
                count++;
            }
        }
        return count;
    }

    /** 統計方法內 LDC 的指定 int 常數出現次數。 */
    static int countIntConst(MethodNode m, int value) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i && i == value) {
                count++;
            } else if (in instanceof IntInsnNode push && push.operand == value
                    && (push.getOpcode() == Opcodes.BIPUSH || push.getOpcode() == Opcodes.SIPUSH)) {
                // 小整數常數編碼成 bipush/sipush 而非 ldc（例：isChunksFilled 的 bipush 20）
                count++;
            }
        }
        return count;
    }

    /** 回傳 true=拋了 NPE、false=正常返回；其他例外直接失敗拋出。 */
    static boolean invokeProcess(ClassLoader cl, String cls, boolean withArg) throws Exception {
        Class<?> c = Class.forName(cls, true, cl);
        Object o = c.getDeclaredConstructor().newInstance();
        if (withArg) {
            // Fall 座標為 0 時會在碰 character 前短路 return——設非零強制走到解參照路徑，
            // 負對照（原版必 NPE）才成立
            // 42.23 起 Fall 繼承 Position（x/y 為 protected 欄位在父類）
            for (String f : new String[]{ "x", "y" }) {
                var fld = c.getSuperclass().getDeclaredField(f);
                fld.setAccessible(true);
                fld.setFloat(o, 1.0f);
            }
        }
        Method m = withArg
                ? c.getMethod("process", Class.forName("zombie.characters.IsoGameCharacter", false, cl))
                : c.getMethod("process");
        try {
            if (withArg) {
                m.invoke(o, new Object[]{ null });
            } else {
                m.invoke(o);
            }
            return false;
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof NullPointerException) {
                return true;
            }
            throw e;
        }
    }

    static int expect(String what, boolean gotNpe, boolean wantNpe) {
        boolean ok = gotNpe == wantNpe;
        System.out.println((ok ? "smoke OK   " : "smoke FAIL ") + what);
        return ok ? 0 : 1;
    }

    static int invokeLootContainerCount(ClassLoader cl, boolean moved) throws Exception {
        Class<?> objectClass = Class.forName("zombie.iso.IsoObject", true, cl);
        Class<?> containerClass = Class.forName("zombie.inventory.ItemContainer", true, cl);
        Object object = objectClass.getDeclaredConstructor().newInstance();
        Object container = containerClass.getDeclaredConstructor().newInstance();
        objectClass.getMethod("setContainer", containerClass).invoke(object, container);
        objectClass.getMethod("setMovedThumpable", boolean.class).invoke(object, moved);
        Class<?> filter = Class.forName("zombie.mdc.LogFilter", true, cl);
        return (Integer)filter.getMethod("getLootRespawnContainerCount", objectClass).invoke(null, object);
    }

    static boolean checkLootZoneFallback(ClassLoader cl) throws Exception {
        Class<?> cellClass = Class.forName("zombie.iso.IsoCell", false, cl);
        Class<?> sliceClass = Class.forName("zombie.iso.SliceY", false, cl);
        Class<?> chunkClass = Class.forName("zombie.iso.IsoChunk", true, cl);
        Class<?> squareClass = Class.forName("zombie.iso.IsoGridSquare", true, cl);
        Class<?> objectClass = Class.forName("zombie.iso.IsoObject", true, cl);
        Class<?> containerClass = Class.forName("zombie.inventory.ItemContainer", true, cl);
        Class<?> zoneClass = Class.forName("zombie.iso.zones.Zone", true, cl);
        Class<?> filter = Class.forName("zombie.mdc.LogFilter", true, cl);

        Object chunk = chunkClass.getConstructor(cellClass).newInstance(new Object[]{ null });
        Object square = squareClass.getConstructor(cellClass, sliceClass, int.class, int.class, int.class)
                .newInstance(null, null, 0, 0, 0);
        squareClass.getField("chunk").set(square, chunk);
        chunkClass.getMethod("setSquare", int.class, int.class, int.class, squareClass)
                .invoke(chunk, 0, 0, 0, square);

        Object object = objectClass.getDeclaredConstructor().newInstance();
        Object container = containerClass.getDeclaredConstructor().newInstance();
        objectClass.getMethod("setContainer", containerClass).invoke(object, container);
        Object objects = squareClass.getMethod("getObjects").invoke(square);
        objects.getClass().getMethod("add", Object.class).invoke(objects, object);

        var zoneCtor = zoneClass.getConstructor(String.class, String.class,
                int.class, int.class, int.class, int.class, int.class);
        Object region = zoneCtor.newInstance("", "Region", 0, 0, 0, 1, 1);
        zoneClass.getField("hourLastSeen").setInt(region, 123);
        squareClass.getField("zone").set(square, region);
        Method effectiveZone = filter.getMethod("getLootRespawnZone", squareClass);

        Object fallback = effectiveZone.invoke(null, square);
        boolean fallbackOk = fallback != region
                && "TownZone".equals(zoneClass.getMethod("getType").invoke(fallback))
                && zoneClass.getField("hourLastSeen").getInt(fallback) == 123
                && !zoneClass.getField("haveConstruction").getBoolean(fallback);

        objectClass.getMethod("setMovedThumpable", boolean.class).invoke(object, true);
        boolean movedBlocked = effectiveZone.invoke(null, square) == region;

        objectClass.getMethod("setMovedThumpable", boolean.class).invoke(object, false);
        Object town = zoneCtor.newInstance("", "TownZone", 0, 0, 0, 1, 1);
        squareClass.getField("zone").set(square, town);
        boolean vanillaPassThrough = effectiveZone.invoke(null, square) == town;
        return fallbackOk && movedBlocked && vanillaPassThrough;
    }


    /**
     * W3-3 前綴指紋（code review MINOR-2 強化版）：GameClient.client 檢查之前，
     * putfield 序列（owner 限定）必須恰為 IsoAnimal.spottedChr → BaseAnimalBehavior.lastAlerted ×2、
     * invoke 僅 GameTime.getInstance/getMultiplier、分支恰為 IFLE→IFGE（守衛方向）
     * ——與 AnimalSpottedPrefilter 的重放版逐句同構。42.21 改前綴（含欄位搬家/守衛翻轉）即建置失敗。
     */
    static boolean checkSpottedPrefix(MethodNode m) {
        java.util.List<String> putfields = new ArrayList<>();
        java.util.List<String> invokes = new ArrayList<>();
        java.util.List<Integer> jumps = new ArrayList<>();
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
            if (in.getOpcode() == Opcodes.GETSTATIC) {
                FieldInsnNode fi = (FieldInsnNode) in;
                if (fi.owner.equals("zombie/network/GameClient") && fi.name.equals("client")) {
                    return putfields.equals(java.util.List.of(
                                    "zombie/characters/animals/IsoAnimal.spottedChr",
                                    "zombie/characters/animals/behavior/BaseAnimalBehavior.lastAlerted",
                                    "zombie/characters/animals/behavior/BaseAnimalBehavior.lastAlerted"))
                            && invokes.equals(java.util.List.of("getInstance", "getMultiplier"))
                            && jumps.equals(java.util.List.of(Opcodes.IFLE, Opcodes.IFGE));
                }
            } else if (in.getOpcode() == Opcodes.PUTFIELD) {
                FieldInsnNode fi = (FieldInsnNode) in;
                putfields.add(fi.owner + "." + fi.name);
            } else if (in instanceof MethodInsnNode mi) {
                invokes.add(mi.name);
            } else if (in instanceof JumpInsnNode) {
                jumps.add(in.getOpcode());
            }
        }
        return false;       // 找不到 GameClient.client 檢查＝前綴結構已變
    }

    /**
     * W3-3 常數包絡快照（code review MINOR-1 強化版）：spotted() 內全部 LDC float
     * 依指令順序的有序清單凍結於 42.20——「值在既有集合內互換」（如門檻 10→14）也會被抓。
     */
    static boolean checkSpottedConstEnvelope(MethodNode m) {
        java.util.List<Float> found = new ArrayList<>();
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
            if (in instanceof LdcInsnNode ldc && ldc.cst instanceof Float f) {
                found.add(f);
            }
        }
        // 42.23 快照：52 個 LDC float 依指令順序（比 42.20 多一個 70.0f：奔跑／衝刺分支加 stress < 70.0F 門檻）
        java.util.List<Float> expected = java.util.List.of(
                10.0f, 5.0E-4f, 6.0E-4f, 100.0f, 100.0f, 100.0f, 100.0f, 100.0f, 70.0f, 1000.0f,
                80.0f, 30.0f, 3.0f, 8000.0f, 800.0f, 500000.0f, 0.5f, 0.3f, 0.25f, 0.25f,
                -0.4f, 16.0f, -0.2f, 3.0f, -0.0f, 1.5f, 0.2f, 1.5f, 0.4f, 3.0f,
                0.6f, 11.0f, 0.8f, 24.0f, 44.0f, 3.0f, 3.0f, 3.0f, 3.0f, 3.0f,
                3.0f, 3.0f, 3.0f, 3.0f, 3.0f, 10.0f, 5.0E-5f, 9.0E-5f, 14.0f, 100.0f, 100.0f, 6.0f);
        if (!found.equals(expected)) {
            System.out.println("  !! spotted() float 常數序列漂移: " + found);
            return false;
        }
        return true;
    }

    /** W3-4 指紋：setTargetAlpha 頭三條真實指令＝getstatic GameServer.server → ifeq → return。 */
    static boolean checkServerGuardHead(MethodNode m) {
        int[] want = { Opcodes.GETSTATIC, Opcodes.IFEQ, Opcodes.RETURN };
        return matchHead(m, want);
    }

    /** W3-4 指紋：getTargetAlpha 頭四條＝getstatic server → ifeq → fconst_1 → freturn。 */
    static boolean checkGetTargetAlphaGuard(MethodNode m) {
        int[] want = { Opcodes.GETSTATIC, Opcodes.IFEQ, Opcodes.FCONST_1, Opcodes.FRETURN };
        return matchHead(m, want);
    }

    /**
     * 全 jar 呼叫點普查：計數整個 jar（不限 zombie/ 前綴）對 owner.name:desc 的
     * INVOKESTATIC 呼叫。W8 用它把 SafeWrite 呼叫點總數釘死——PZ 新增寫檔路徑＝
     * 出現閘門外的寫入＝建置失敗。搭配逐類分佈斷言堵「舊點消失＋新點出現互相抵銷」
     * 的 false-green（codex 審查修正）。
     */
    static int jarWideCallsiteCensus(Path jar, String owner, String name, String desc) throws Exception {
        return jarWideCallsiteCensus(jar, Opcodes.INVOKESTATIC, owner, name, desc);
    }

    /** opcode 參數版（W9 需要 INVOKEVIRTUAL 的 SaveLoadedChunk 序列化者清冊）。 */
    static int jarWideCallsiteCensus(Path jar, int opcode, String owner, String name, String desc) throws Exception {
        int count = 0;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e)).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (MethodNode m : cn.methods) {
                    count += countExactCalls(m, opcode, owner, name, desc);
                }
            }
        }
        return count;
    }

    /** 真指令序中第一個符合的呼叫位置（1 起算）；不存在＝MAX_VALUE（順序斷言自然失敗）。 */
    static int firstCallIndex(MethodNode m, int opcode, String owner, String name, String desc) {
        int i = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() < 0) {
                continue;
            }
            i++;
            if (in instanceof MethodInsnNode mi && mi.getOpcode() == opcode
                    && mi.owner.equals(owner) && mi.name.equals(name) && mi.desc.equals(desc)) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    /**
     * 真指令序中<b>最後</b>一個符合的呼叫位置（1 起算）；不存在＝MIN_VALUE。
     * 用於「所有分支都必須先於 X」這類時序鎖（取最晚者比較才涵蓋每一條分支）。
     */
    static int lastCallIndex(MethodNode m, int opcode, String owner, String name, String desc) {
        int i = 0;
        int last = Integer.MIN_VALUE;
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() < 0) {
                continue;
            }
            i++;
            if (in instanceof MethodInsnNode mi && mi.getOpcode() == opcode
                    && mi.owner.equals(owner) && mi.name.equals(name) && mi.desc.equals(desc)) {
                last = i;
            }
        }
        return last;
    }

    /** 是否存在「GETSTATIC owner.name 之後緊接指定跳轉 opcode」的指令對（W8 hot-save 閘方向鎖）。 */
    static boolean existsFieldReadThenJump(MethodNode m, String owner, String name, int jumpOpcode) {
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC
                    && fi.owner.equals(owner) && fi.name.equals(name)) {
                AbstractInsnNode next = nextReal(in);
                if (next != null && next.getOpcode() == jumpOpcode) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 是否存在「int 常數（bipush/sipush/iconst_N）之後 window 條真指令內出現
     * owner.name 呼叫」的語境（W8 格式 offset 鎖：17→CRC32.update、5→ByteBuffer.position）。
     */
    static boolean existsConstThenCall(MethodNode m, int constVal, String callOwner, String callName, int window) {
        for (AbstractInsnNode in : m.instructions) {
            boolean hit = (in instanceof IntInsnNode ii && ii.operand == constVal)
                    || (constVal >= -1 && constVal <= 5 && in.getOpcode() == Opcodes.ICONST_0 + constVal);
            if (!hit) {
                continue;
            }
            AbstractInsnNode cur = in;
            for (int step = 0; step < window && cur != null; step++) {
                cur = nextReal(cur);
                if (cur instanceof MethodInsnNode mi && mi.owner.equals(callOwner) && mi.name.equals(callName)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 方法體全序鎖：真指令（跳過 label／line／frame 等虛節點）的 opcode 序列必須與 want
     * <b>完全一致</b>，長度也要相同——比 matchHead 的前綴比對嚴格，用於本來就只有數條
     * 指令、任何漂移都該讓建置失敗的短方法（W7）。
     */
    static boolean matchOpcodeSeq(MethodNode m, int[] want) {
        int i = 0;
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
            if (in.getOpcode() < 0) {
                continue;
            }
            if (i >= want.length || in.getOpcode() != want[i]) {
                return false;
            }
            i++;
        }
        return i == want.length;
    }

    private static boolean matchHead(MethodNode m, int[] want) {
        int i = 0;
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null && i < want.length; in = in.getNext()) {
            if (in.getOpcode() < 0) {
                continue;
            }
            if (in.getOpcode() != want[i]) {
                return false;
            }
            if (i == 0) {
                FieldInsnNode fi = (FieldInsnNode) in;
                if (!fi.owner.equals("zombie/network/GameServer") || !fi.name.equals("server")) {
                    return false;
                }
            }
            i++;
        }
        return i == want.length;
    }

    /**
     * W49 離線補算根治＋W50 掛鉤屠體存檔（docs/patches.md 2bm／2bn）。存在理由各自釘在原版 jar 上（TIS 修好時紅＝重估），
     * 手術以「原版文字置換後與 dist 逐字相同」鎖同形改道。
     */
    static int checkAnimalCatchUpAndHookSave(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String animal = "zombie/characters/animals/IsoAnimal";
        String data = "zombie/characters/animals/datas/AnimalData";
        String probe = "zombie/mdc/AnimalAwayProbe";
        String saveHelper = "zombie/characters/animals/MdcAnimalSave";
        String cellHelper = "zombie/characters/animals/MdcAnimalCellSave";
        String cell = "zombie/characters/animals/AnimalCell";
        String chunk = "zombie/characters/animals/AnimalChunk";
        String virtual = "zombie/characters/animals/VirtualAnimal";
        String worker = "zombie/characters/animals/AnimalManagerWorker";
        String hutch = "zombie/iso/objects/IsoHutch";
        String buffer = "java/nio/ByteBuffer";

        // A1：原版 chunk 路徑補算不足。42.21 在 getZone() 為 null（connectedDZone 不存檔）時補 0；42.22.2 fromWorker 整個不補算
        // （畜牧區內的設 fromMeta 等 doMeta 以 hourLastSeen 補，畜牧區外的不補）。紅＝原版改成自己補，重估 W49 chunk 路徑。
        MethodNode vFromWorkerA1 = methodFromJar(jar, "zombie/characters/animals/AnimalManagerMain", "fromWorker",
                "(Ljava/util/ArrayList;)V");
        failed += check("W49 vanilla fromWorker（42.22.2）：chunk 路徑不補算（零 updateStatsAway、不讀 hourLastSeen、不讀動物時鐘）",
                countExactCalls(vFromWorkerA1, Opcodes.INVOKEVIRTUAL, animal, "updateStatsAway", "(I)V") == 0
                && !methodText(vFromWorkerA1).contains(".hourLastSeen")
                && countFieldTouches(vFromWorkerA1, animal, "timeSinceLastUpdate") == 0);

        // A3：原版存檔的時鐘欄位寫存檔當下，不讀動物時鐘。
        MethodNode vSave = methodFromJar(jar, animal, "save", "(Ljava/nio/ByteBuffer;ZZ)V");
        MethodNode pSave = method(distJava, animal, "save", "(Ljava/nio/ByteBuffer;ZZ)V");
        failed += check("W49 vanilla IsoAnimal.save 時鐘欄位寫存檔當下（getTimeInMillis 恰 1、不讀 timeSinceLastUpdate）",
                countExactCalls(vSave, Opcodes.INVOKEVIRTUAL, "zombie/util/PZCalendar", "getTimeInMillis", "()J") == 1
                && countFieldTouches(vSave, animal, "timeSinceLastUpdate") == 0);
        failed += check("W49 IsoAnimal.save 唯一 getTimeInMillis 同形改道 clockToWrite，其餘指令與 frames 保留",
                methodText(vSave).replace("INVOKEVIRTUAL zombie/util/PZCalendar.getTimeInMillis ()J",
                        "INVOKESTATIC " + saveHelper + ".clockToWrite (Lzombie/util/PZCalendar;)J")
                        .equals(methodText(pSave)));

        // A4：原版補算仍在每小時迴圈前一次性推進 hoursSurvived 與 setAge、只在日曆午夜 growUp
        // （42.23 改為 getHoursSurvived() + hours * mod 並以 newHours/24.0 設 age，仍早於迴圈一次設完）；載入中的成長公式是 helper 的複本。
        MethodNode vAway = methodFromJar(jar, animal, "updateStatsAway", "(I)V");
        MethodNode pAway = method(distJava, animal, "updateStatsAway", "(I)V");
        AbstractInsnNode setHours = firstCall(vAway, Opcodes.INVOKEVIRTUAL, animal, "setHoursSurvived", "(D)V");
        AbstractInsnNode setAge = firstCall(vAway, Opcodes.INVOKEVIRTUAL, data, "setAge", "(I)V");
        AbstractInsnNode d2i = prevRealOrNull(setAge);
        AbstractInsnNode ddiv = prevRealOrNull(d2i);
        AbstractInsnNode by24 = prevRealOrNull(ddiv);
        AbstractInsnNode growUp = firstCall(vAway, Opcodes.INVOKEVIRTUAL, data, "growUp", "(Z)V");
        AbstractInsnNode midnight = prevRealOrNull(prevRealOrNull(prevRealOrNull(prevRealOrNull(growUp))));
        failed += check("W49 vanilla updateStatsAway：迴圈前一次性 setHoursSurvived／setAge(newHours/24.0)、growUp 在 realHour==0 分支內、四個呼叫各恰 1",
                firstCallIndex(vAway, Opcodes.INVOKEVIRTUAL, animal, "setHoursSurvived", "(D)V")
                        < firstCallIndex(vAway, Opcodes.INVOKEVIRTUAL, data, "hourGrow", "(Z)V")
                && firstCallIndex(vAway, Opcodes.INVOKEVIRTUAL, data, "setAge", "(I)V")
                        < firstCallIndex(vAway, Opcodes.INVOKEVIRTUAL, data, "hourGrow", "(Z)V")
                && d2i != null && d2i.getOpcode() == Opcodes.D2I && ddiv != null && ddiv.getOpcode() == Opcodes.DDIV
                && by24 instanceof LdcInsnNode l24 && Double.valueOf(24.0D).equals(l24.cst)
                && midnight != null && midnight.getOpcode() == Opcodes.IFNE
                && countExactCalls(vAway, Opcodes.INVOKEVIRTUAL, animal, "setHoursSurvived", "(D)V") == 1
                && countExactCalls(vAway, Opcodes.INVOKEVIRTUAL, data, "setAge", "(I)V") == 1
                && countExactCalls(vAway, Opcodes.INVOKEVIRTUAL, data, "hourGrow", "(Z)V") == 1
                && countExactCalls(vAway, Opcodes.INVOKEVIRTUAL, data, "growUp", "(Z)V") == 1);
        String awayHead = "    ALOAD 0\n    ILOAD 1\n    INVOKESTATIC " + probe + ".entryHours (L" + animal + ";I)I\n"
                + "    ISTORE 1\n";
        String pAwayText = methodText(pAway);
        failed += check("W49 updateStatsAway 頭部 this＋hours→entryHours→istore 1（直接呼叫也受上限約束），"
                        + "四處同形改道累積語意 helper，其餘指令與 frames 保留",
                pAwayText.startsWith(awayHead)
                && realInsnCount(pAway) == realInsnCount(vAway) + 4
                && methodText(vAway)
                        .replace("INVOKEVIRTUAL " + animal + ".setHoursSurvived (D)V",
                                "INVOKESTATIC " + probe + ".accrualSetHoursSurvived (L" + animal + ";D)V")
                        .replace("INVOKEVIRTUAL " + data + ".setAge (I)V",
                                "INVOKESTATIC " + probe + ".accrualSetAge (L" + data + ";I)V")
                        .replace("INVOKEVIRTUAL " + data + ".hourGrow (Z)V",
                                "INVOKESTATIC " + probe + ".accrualHourGrow (L" + data + ";Z)V")
                        .replace("INVOKEVIRTUAL " + data + ".growUp (Z)V",
                                "INVOKESTATIC " + probe + ".accrualGrowUp (L" + data + ";Z)V")
                        .equals(pAwayText.substring(Math.min(awayHead.length(), pAwayText.length()))));
        failed += check("W49 vanilla AnimalData.update 載入中成長：age < daysSurvived 時 age＝daysSurvived＋(mod−1)、"
                        + "hoursSurvived＝age×24（accrualHourGrow 照抄這段）",
                containsRun(callNames(methodFromJar(jar, data, "update", "()V")),
                        data + ".getAge", data + ".getDaysSurvived", data + ".getAgeGrowModifier",
                        data + ".getDaysSurvived", "java/lang/Float.valueOf", "java/lang/Float.intValue",
                        data + ".setAge", data + ".getAge", animal + ".setHoursSurvived"));

        // 雞舍內每小時推進 hoursSurvived 但不刷新動物時鐘。
        MethodNode vInside = methodFromJar(jar, hutch, "updateAnimalInside", "(L" + animal + ";Z)V");
        MethodNode pInside = method(distJava, hutch, "updateAnimalInside", "(L" + animal + ";Z)V");
        failed += check("W49 vanilla 雞舍內 setHoursSurvived 恰 2、不碰動物時鐘",
                countExactCalls(vInside, Opcodes.INVOKEVIRTUAL, animal, "setHoursSurvived", "(D)V") == 2
                && countFieldTouches(vInside, animal, "timeSinceLastUpdate") == 0
                && countExactCalls(vInside, Opcodes.INVOKEVIRTUAL, animal, "updateLastTimeSinceUpdate", "()V") == 0);
        failed += check("W49 雞舍兩處 setHoursSurvived 同形改道 hutchHoursSurvived，其餘指令與 frames 保留",
                methodText(vInside).replace("INVOKEVIRTUAL " + animal + ".setHoursSurvived (D)V",
                        "INVOKESTATIC " + probe + ".hutchHoursSurvived (L" + animal + ";D)V").equals(methodText(pInside)));

        // W50 存在理由：原版只在 hook 參照有效時寫 onHook=1＋座標；尾端恰為 petTimer／wild／onlineID；
        // load 讀到 onHook 後接著讀三個 int 到 attachBackToHook。
        List<String> saveCalls = callNames(vSave);
        int n = saveCalls.size();
        failed += check("W50 vanilla IsoAnimal.save 以 hook 參照決定 onHook，尾端恰為 putFloat(petTimer)→put(wild)→putShort(onlineID)",
                countFieldTouches(vSave, animal, "hook") >= 1
                && countExactCalls(vSave, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoButcherHook", "getSquare",
                        "()Lzombie/iso/IsoGridSquare;") >= 1
                && n >= 5 && saveCalls.subList(n - 5, n).equals(List.of(buffer + ".putFloat", animal + ".isWild",
                        buffer + ".put", animal + ".getOnlineID", buffer + ".putShort"))
                && countExactFields(vSave, Opcodes.GETFIELD, animal, "petTimer", "F") == 1
                && lastReal(vSave).getOpcode() == Opcodes.RETURN);
        MethodNode vLoad = methodFromJar(jar, animal, "load", "(Ljava/nio/ByteBuffer;IZ)V");
        List<String> loadEvents = events(vLoad);
        failed += check("W50 vanilla IsoAnimal.load：setOnHook 後 onHook 為真即讀三個 int 到 attachBackToHookX／Y／Z",
                containsRun(loadEvents, "C:" + animal + ".setOnHook", "C:" + animal + ".isOnHook",
                        "C:" + buffer + ".getInt", "F:" + animal + ".attachBackToHookX",
                        "C:" + buffer + ".getInt", "F:" + animal + ".attachBackToHookY",
                        "C:" + buffer + ".getInt", "F:" + animal + ".attachBackToHookZ"));

        // W50 手術：apop 只經 VirtualAnimal.save 寫動物，其唯一 IsoAnimal.save 改道。
        MethodNode vVirtual = methodFromJar(jar, virtual, "save", "(Ljava/nio/ByteBuffer;)V");
        MethodNode pVirtual = method(distJava, virtual, "save", "(Ljava/nio/ByteBuffer;)V");
        MethodNode vChunk1 = methodFromJar(jar, chunk, "save", "(Ljava/nio/ByteBuffer;)V");
        MethodNode vChunk2 = methodFromJar(jar, chunk, "save", "(Ljava/nio/ByteBuffer;Ljava/util/ArrayList;)V");
        failed += check("W50 apop 只經 VirtualAnimal.save 寫動物（全 jar 呼叫者恰為 AnimalChunk 的 3 處、AnimalChunk 零 IsoAnimal.save）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, virtual, "save", "(Ljava/nio/ByteBuffer;)V") == 3
                && countExactCalls(vChunk1, Opcodes.INVOKEVIRTUAL, virtual, "save", "(Ljava/nio/ByteBuffer;)V") == 1
                && countExactCalls(vChunk2, Opcodes.INVOKEVIRTUAL, virtual, "save", "(Ljava/nio/ByteBuffer;)V") == 2
                && countCalls(vChunk1, animal, "save") + countCalls(vChunk2, animal, "save") == 0);
        failed += check("W50 VirtualAnimal.save 唯一 IsoAnimal.save 同形改道 MdcAnimalSave.save，其餘指令與 frames 保留",
                countExactCalls(vVirtual, Opcodes.INVOKEVIRTUAL, animal, "save", "(Ljava/nio/ByteBuffer;Z)V") == 1
                && methodText(vVirtual).replace("INVOKEVIRTUAL " + animal + ".save (Ljava/nio/ByteBuffer;Z)V",
                        "INVOKESTATIC " + saveHelper + ".save (L" + animal + ";Ljava/nio/ByteBuffer;Z)V")
                        .equals(methodText(pVirtual)));
        MethodNode vReattach = methodFromJar(jar, animal, "reattachBackToHook", "()V");
        MethodNode pReattach = method(distJava, animal, "reattachBackToHook", "()V");
        failed += check("W50 vanilla reattachBackToHook 掛回成功才清座標（afterReattach 以座標非零判斷未掛回）",
                countExactCalls(vReattach, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoButcherHook", "reattachAnimal",
                        "(L" + animal + ";)V") == 1
                && countExactFields(vReattach, Opcodes.PUTFIELD, animal, "attachBackToHookX", "I") == 1
                && countExactFields(vReattach, Opcodes.PUTFIELD, animal, "attachBackToHookY", "I") == 1
                && countExactFields(vReattach, Opcodes.PUTFIELD, animal, "attachBackToHookZ", "I") == 1
                && firstFieldIndex(vReattach, Opcodes.PUTFIELD, animal, "attachBackToHookX", "I")
                        > firstCallIndex(vReattach, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoButcherHook", "reattachAnimal",
                                "(L" + animal + ";)V"));
        failed += check("W50 reattachBackToHook 每個 RETURN（5）前 afterReattach、真指令恰 +10",
                countOpcode(vReattach, Opcodes.RETURN) == 5
                && tailCallOk(pReattach, saveHelper, "afterReattach", "(L" + animal + ";)V")
                && realInsnCount(pReattach) == realInsnCount(vReattach) + 10);

        // W37 重試不重複寫出：原版 saveRealAnimals 只追加快照，AnimalCell.save(ByteBuffer) 寫完全部 chunk 後才清。
        MethodNode vReal = methodFromJar(jar, worker, "saveRealAnimals", "(Ljava/util/ArrayList;)V");
        MethodNode pReal = method(distJava, worker, "saveRealAnimals", "(Ljava/util/ArrayList;)V");
        MethodNode vCellBuf = methodFromJar(jar, cell, "save", "(Ljava/nio/ByteBuffer;)V");
        failed += check("W50 存在理由：saveRealAnimals 只追加（零 clear）、AnimalCell.save 的清空在最後一次 chunk 寫出之後",
                countExactCalls(vReal, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "clear", "()V") == 0
                && countExactCalls(vReal, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "add", "(Ljava/lang/Object;)Z") >= 1
                && lastFieldIndex(vCellBuf, Opcodes.PUTFIELD, cell, "saveRealAnimalHack", "Ljava/util/ArrayList;")
                        > lastCallIndex(vCellBuf, Opcodes.INVOKEVIRTUAL, chunk, "save",
                                "(Ljava/nio/ByteBuffer;Ljava/util/ArrayList;)V"));
        failed += check("W50 saveRealAnimals 頭部 aload_0→clearStaleRealSnapshots、真指令恰 +2",
                headCallSlotsOk(pReal, cellHelper, "clearStaleRealSnapshots", "(L" + worker + ";)V", 0)
                && realInsnCount(pReal) == realInsnCount(vReal) + 2);
        return failed;
    }

    /**
     * W56 補算等畜牧區就緒（docs/patches.md 2bt）。存在理由釘在原版 jar 上（TIS 修好時紅＝重估）：槽卸載時移出畜牧區、
     * 進世界時不登記，只有 check()（兩角都載入才跑）重建；從離線載入的動物在 fromMeta 期間整段不更新（延後時凍結的依據）；
     * unloaded() 先把時鐘寫成現在（延後中卸載要還原的原因）。手術以「原版文字置換後與 dist 逐字相同」鎖同形改道，
     * 三個 class 其餘方法不變。
     */
    static int checkCatchUpDefer(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String animal = "zombie/characters/animals/IsoAnimal";
        String probe = "zombie/mdc/AnimalAwayProbe";
        String dza = "zombie/iso/areas/DesignationZoneAnimal";
        String troughCls = "zombie/iso/objects/IsoFeedingTrough";
        String worldCls = "zombie/iso/IsoWorld";
        String popCls = "zombie/characters/animals/AnimalPopulationManager";
        String chunkArg = "(Lzombie/iso/IsoChunk;)V";

        MethodNode vTroughRemove = methodFromJar(jar, troughCls, "removeFromWorld", "()V");
        MethodNode vTroughAdd = methodFromJar(jar, troughCls, "addToWorld", "()V");
        MethodNode vTroughCtor = methodFromJar(jar, troughCls, "<init>",
                "(Lzombie/iso/IsoGridSquare;Ljava/lang/String;Lzombie/iso/IsoGridSquare;)V");
        failed += check("W56 vanilla 槽 removeFromWorld 移出 zone.troughs；addToWorld 不登記（checkZone 全 jar 恰 2、都在建構子）",
                countExactFields(vTroughRemove, Opcodes.GETFIELD, dza, "troughs", "Ljava/util/ArrayList;") == 1
                && countExactCalls(vTroughRemove, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "remove",
                        "(Ljava/lang/Object;)Z") == 1
                && countExactCalls(vTroughAdd, Opcodes.INVOKEVIRTUAL, troughCls, "checkZone", "()V") == 0
                && countExactCalls(vTroughCtor, Opcodes.INVOKEVIRTUAL, troughCls, "checkZone", "()V") == 2
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, troughCls, "checkZone", "()V") == 2);
        MethodNode vCheckNode = methodFromJar(jar, dza, "check", "()V");
        AbstractInsnNode[] checkHead = firstReal(vCheckNode, 4);
        failed += check("W56 vanilla check()：開頭 isFullyStreamed() 為假就 return，之後才重建 troughs／foodOnGround／nearWaterSquares",
                checkHead[0] != null && checkHead[0].getOpcode() == Opcodes.ALOAD
                && checkHead[1] instanceof MethodInsnNode fs && fs.name.equals("isFullyStreamed") && fs.desc.equals("()Z")
                && checkHead[2] != null && checkHead[2].getOpcode() == Opcodes.IFNE
                && checkHead[3] != null && checkHead[3].getOpcode() == Opcodes.RETURN
                && countFieldTouches(vCheckNode, dza, "troughs") > 0
                && countFieldTouches(vCheckNode, dza, "foodOnGround") > 0
                && countFieldTouches(vCheckNode, dza, "nearWaterSquares") > 0);

        List<AbstractInsnNode> head = new ArrayList<>();
        for (AbstractInsnNode in : methodFromJar(jar, animal, "updateInternal", "()V").instructions) {
            if (in.getOpcode() >= 0 && head.size() < 4) {
                head.add(in);
            }
        }
        failed += check("W56 vanilla updateInternal 開頭 fromMeta 為真就整段 return（延後期間凍結、也不刷新時鐘）",
                head.size() == 4 && head.get(0).getOpcode() == Opcodes.ALOAD
                && head.get(1) instanceof FieldInsnNode fm && fm.getOpcode() == Opcodes.GETFIELD
                && fm.owner.equals(animal) && fm.name.equals("fromMeta")
                && head.get(2).getOpcode() == Opcodes.IFEQ && head.get(3).getOpcode() == Opcodes.RETURN);
        MethodNode vAnimalUpdate = methodFromJar(jar, animal, "update", "()V");
        failed += check("W56 vanilla IsoAnimal.update 在 updateInternal 外不碰時鐘、不跑 AnimalData.update；AnimalData.update 全 jar 恰 1（updateInternal）",
                countFieldTouches(vAnimalUpdate, animal, "timeSinceLastUpdate") == 0
                && countExactCalls(vAnimalUpdate, Opcodes.INVOKEVIRTUAL, animal, "updateLastTimeSinceUpdate", "()V") == 0
                && countExactCalls(vAnimalUpdate, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/datas/AnimalData",
                        "update", "()V") == 0
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, "zombie/characters/animals/datas/AnimalData",
                        "update", "()V") == 1);
        String dataCls = "zombie/characters/animals/datas/AnimalData";
        MethodNode vUpdateStatsAway = methodFromJar(jar, animal, "updateStatsAway", "(I)V");
        MethodNode vDataUpdate = methodFromJar(jar, dataCls, "update", "()V");
        failed += check("W56/W118 vanilla 前提：IsoAnimal.updateStatsAway 寫 AnimalData.lastHourCheck（PUTFIELD），AnimalData.update 讀 lastHourCheck（GETFIELD）並呼叫 GameTime.getHour（變紅代表 TIS 改了整點判定，要重估 restoreCrossedHour）",
                countExactFields(vUpdateStatsAway, Opcodes.PUTFIELD, dataCls, "lastHourCheck", "I") == 1
                && countExactFields(vDataUpdate, Opcodes.GETFIELD, dataCls, "lastHourCheck", "I") == 1
                && countExactCalls(vDataUpdate, Opcodes.INVOKEVIRTUAL, "zombie/GameTime", "getHour", "()I") >= 1);
        String vChunkRemove = methodText(methodFromJar(jar, "zombie/iso/IsoChunk", "removeFromWorld", "()V"));
        int handoffAt = vChunkRemove.indexOf("INVOKEVIRTUAL " + popCls + ".removeChunkFromWorld");
        int objRemoveAt = vChunkRemove.indexOf("INVOKEVIRTUAL zombie/iso/IsoMovingObject.removeFromWorld ()V");
        failed += check("W56 vanilla IsoChunk.removeFromWorld 先交給 AnimalPopulationManager（unloaded）再逐一 removeFromWorld",
                handoffAt >= 0 && objRemoveAt > handoffAt);
        String leaveHead = "    ALOAD 0\n    INVOKESTATIC " + probe + ".leavingWorld (L" + animal + ";)V\n";
        String pRemoveText = methodText(method(distJava, animal, "removeFromWorld", "()V"));
        failed += check("W56 IsoAnimal.removeFromWorld 頭部 aload_0→leavingWorld，其餘指令與 frames 保留",
                pRemoveText.startsWith(leaveHead) && methodText(methodFromJar(jar, animal, "removeFromWorld", "()V"))
                        .equals(pRemoveText.substring(leaveHead.length())));
        String vFromWorker = methodText(methodFromJar(jar, "zombie/characters/animals/AnimalManagerMain", "fromWorker",
                "(Ljava/util/ArrayList;)V"));
        int fromMetaAt = vFromWorker.indexOf("PUTFIELD " + animal + ".fromMeta : Z");
        failed += check("W56 vanilla fromWorker（42.22.2）：畜牧區內設 fromMeta=true（只有 updateStatsAway 會清），在 chunk 補算掛點 getAdvancedAnimator 之前",
                fromMetaAt >= 0 && vFromWorker.indexOf("INVOKEVIRTUAL " + animal + ".getAdvancedAnimator") > fromMetaAt
                && vFromWorker.indexOf("INSTANCEOF zombie/iso/areas/DesignationZoneAnimal") >= 0
                && vFromWorker.indexOf("INSTANCEOF zombie/iso/areas/DesignationZoneAnimal") < fromMetaAt);
        MethodNode vUnloaded = methodFromJar(jar, animal, "unloaded", "()V");
        List<String> unloadedCalls = callNames(vUnloaded);
        failed += check("W56 vanilla unloaded() 一開始就把時鐘寫成現在；全 jar 恰兩處呼叫（removeChunkFromWorld、virtualizeAnimal）",
                unloadedCalls.size() >= 3 && unloadedCalls.subList(0, 3).equals(List.of("zombie/GameTime.getInstance",
                        "zombie/GameTime.getCalender", "zombie/util/PZCalendar.getTimeInMillis"))
                && countExactFields(vUnloaded, Opcodes.PUTFIELD, animal, "timeSinceLastUpdate", "J") == 1
                && jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, animal, "unloaded", "()V") == 2);

        failed += check("W56 DesignationZone.update() 全 jar 恰一處呼叫（IsoWorld.update）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKESTATIC, "zombie/iso/areas/DesignationZone", "update", "()V") == 1);
        failed += check("W56 IsoWorld.update 唯一 DesignationZone.update 同形改道 zoneUpdate，其餘指令與 frames 保留",
                methodText(methodFromJar(jar, worldCls, "update", "()V"))
                        .replace("INVOKESTATIC zombie/iso/areas/DesignationZone.update ()V",
                                "INVOKESTATIC " + probe + ".zoneUpdate ()V")
                        .equals(methodText(method(distJava, worldCls, "update", "()V"))));
        failed += check("W56／W133 removeChunkFromWorld 唯一 unloaded()、唯一 setDefaultState() 同形改道，其餘指令與 frames 保留",
                methodText(methodFromJar(jar, popCls, "removeChunkFromWorld", chunkArg))
                        .replace("INVOKEVIRTUAL " + animal + ".unloaded ()V",
                                "INVOKESTATIC " + probe + ".unloaded (L" + animal + ";)V")
                        .replace("INVOKEVIRTUAL " + animal + ".setDefaultState ()V",
                                "INVOKESTATIC zombie/mdc/HutchUnloadGuard.setDefaultState (L" + animal + ";)V")
                        .equals(methodText(method(distJava, popCls, "removeChunkFromWorld", chunkArg))));
        failed += check("W56 槽 addToWorld 兩個 checkOverlayAfterAnimalEat 同形改道 troughAddedToWorld，其餘指令與 frames 保留",
                countExactCalls(vTroughAdd, Opcodes.INVOKEVIRTUAL, troughCls, "checkOverlayAfterAnimalEat", "()V") == 2
                && methodText(vTroughAdd)
                        .replace("INVOKEVIRTUAL " + troughCls + ".checkOverlayAfterAnimalEat ()V",
                                "INVOKESTATIC " + probe + ".troughAddedToWorld (L" + troughCls + ";)V")
                        .equals(methodText(method(distJava, troughCls, "addToWorld", "()V"))));
        String[][] targets = {{worldCls, "update", "()V"}, {popCls, "removeChunkFromWorld", chunkArg},
                {troughCls, "addToWorld", "()V"}};
        for (String[] t : targets) {
            ClassNode patched = classNode(distJava, t[0]);
            int changed = 0;
            int seen = 0;
            for (MethodNode original : classNodeFromJar(jar, t[0]).methods) {
                // W95 的 a0 也掛在 IsoWorld（updateThread），由 checkAnimalCuts 鎖住
                if (original.name.equals(t[1]) && original.desc.equals(t[2])
                        || t[0].equals(worldCls) && original.name.equals("updateThread") && original.desc.equals("()V")) {
                    continue;
                }
                seen++;
                String want = methodText(original);
                boolean same = patched.methods.stream().anyMatch(m -> m.name.equals(original.name)
                        && m.desc.equals(original.desc) && methodText(m).equals(want));
                if (!same) {
                    changed++;
                }
            }
            failed += check("W56 " + t[0] + " 非目標方法逐字不變（" + seen + " 個）", seen > 0 && changed == 0);
        }
        return failed;
    }

    /** 方法內依序的呼叫（owner.name）。 */
    static List<String> callNames(MethodNode m) {
        List<String> out = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi) {
                out.add(mi.owner + "." + mi.name);
            }
        }
        return out;
    }

    /** 方法內依序的呼叫（C:owner.name）與欄位寫入（F:owner.name）。 */
    static List<String> events(MethodNode m) {
        List<String> out = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi) {
                out.add("C:" + mi.owner + "." + mi.name);
            } else if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD) {
                out.add("F:" + fi.owner + "." + fi.name);
            }
        }
        return out;
    }

    /** list 內是否有一段連續元素恰為 run。 */
    static boolean containsRun(List<String> list, String... run) {
        return java.util.Collections.indexOfSubList(list, List.of(run)) >= 0;
    }

    static AbstractInsnNode firstCall(MethodNode m, int opcode, String owner, String name, String desc) {
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi && mi.getOpcode() == opcode
                    && mi.owner.equals(owner) && mi.name.equals(name) && mi.desc.equals(desc)) {
                return in;
            }
        }
        return null;
    }

    /** 前一條真指令；輸入為 null 或已到開頭時回 null（順序斷言自然失敗，不會拋例外）。 */
    static AbstractInsnNode prevRealOrNull(AbstractInsnNode in) {
        return in == null ? null : prevReal(in);
    }

    static AbstractInsnNode lastReal(MethodNode m) {
        AbstractInsnNode p = m.instructions.getLast();
        while (p != null && p.getOpcode() < 0) {
            p = p.getPrevious();
        }
        return p;
    }

    /** 真指令序中最後一個符合的欄位存取位置（1 起算）；不存在＝MIN_VALUE。 */
    static int lastFieldIndex(MethodNode method, int opcode, String owner, String name, String desc) {
        int index = 0;
        int last = Integer.MIN_VALUE;
        for (AbstractInsnNode in : method.instructions) {
            if (in.getOpcode() < 0) {
                continue;
            }
            index++;
            if (isField(in, opcode, owner, name, desc)) {
                last = index;
            }
        }
        return last;
    }

    /** W3-3 去虛擬化前提：BaseAnimalBehavior 全後代（全 jar walk）零 spotted 覆寫——改道後 static dispatch 等價。 */
    static int checkAnimalBehaviorDomain(Path jar) throws Exception {
        String base = "zombie/characters/animals/behavior/BaseAnimalBehavior";
        Map<String, String> superOf = new HashMap<>();
        Set<String> overrides = new HashSet<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e).readAllBytes())
                        .accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                superOf.put(cn.name, cn.superName);
                for (MethodNode m : cn.methods) {
                    if (m.name.equals("spotted") && m.desc.equals("(Lzombie/iso/IsoMovingObject;ZF)V")
                            && !cn.name.equals(base)) {
                        overrides.add(cn.name);
                        break;
                    }
                }
            }
        }
        int bad = 0;
        for (String cls : superOf.keySet()) {
            String cur = cls;
            while (cur != null && !cur.equals(base)) {
                cur = superOf.get(cur);
            }
            if (cur != null && overrides.contains(cls)) {
                System.out.println("  !! spotted 覆寫: " + cls);
                bad++;
            }
        }
        return check("W3-3 behavior domain：BaseAnimalBehavior 全後代零 spotted 覆寫（全 jar walk）", bad == 0);
    }

    /**
     * FieldPutWrap 形狀（W45／W47）：原版目標 PUTFIELD 恰 1 且前三條真指令＝NEW type／DUP／INVOKESPECIAL &lt;init&gt;()V；
     * 手術後 PUTFIELD 前緊接 INVOKESTATIC helper、再往前同樣三條。全文比對由 {@link #wrapsStripToVanilla} 負責。
     */
    static boolean putWrapOk(MethodNode vanilla, MethodNode patched, String owner, String field, String newType,
                             String helperOwner, String helperName, String helperDesc) {
        FieldInsnNode vPut = onlyPutField(vanilla, owner, field);
        FieldInsnNode pPut = onlyPutField(patched, owner, field);
        if (vPut == null || pPut == null || !newBefore(vanilla, vPut, newType)) {
            return false;
        }
        AbstractInsnNode wrap = prevReal(pPut);
        return wrap instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                && call.owner.equals(helperOwner) && call.name.equals(helperName) && call.desc.equals(helperDesc)
                && newBefore(patched, call, newType);
    }

    /** 移除 helpers（owner,name,desc）的 INVOKESTATIC 後與原版逐字相同，且每個 helper 恰被移除一次。 */
    static boolean wrapsStripToVanilla(MethodNode vanilla, MethodNode patched, String[][] helpers) {
        MethodNode copy = new MethodNode(Opcodes.ASM9, patched.access, patched.name, patched.desc,
                patched.signature, patched.exceptions.toArray(new String[0]));
        patched.accept(copy);
        int[] removed = new int[helpers.length];
        for (AbstractInsnNode in : copy.instructions.toArray()) {
            for (int i = 0; i < helpers.length; i++) {
                if (in instanceof MethodInsnNode m && m.getOpcode() == Opcodes.INVOKESTATIC && m.owner.equals(helpers[i][0])
                        && m.name.equals(helpers[i][1]) && m.desc.equals(helpers[i][2])) {
                    copy.instructions.remove(in);
                    removed[i]++;
                }
            }
        }
        for (int n : removed) {
            if (n != 1) {
                return false;
            }
        }
        return methodText(copy).equals(methodText(vanilla));
    }

    private static FieldInsnNode onlyPutField(MethodNode m, String owner, String field) {
        FieldInsnNode found = null;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD
                    && fi.owner.equals(owner) && fi.name.equals(field)) {
                if (found != null) {
                    return null;
                }
                found = fi;
            }
        }
        return found;
    }

    /**
     * in 之前三條真指令依序為 NEW type、DUP、INVOKESPECIAL type.&lt;init&gt;()V，
     * 且 NEW 到 in 之間沒有合流點（frame 或跳轉目標 label）——否則另一條路徑可能把既有清單送進 PUTFIELD，
     * wrap 會切斷原本的別名。
     */
    private static boolean newBefore(MethodNode m, AbstractInsnNode in, String type) {
        AbstractInsnNode init = prevReal(in);
        AbstractInsnNode dup = init == null ? null : prevReal(init);
        AbstractInsnNode neu = dup == null ? null : prevReal(dup);
        if (!(init instanceof MethodInsnNode c && c.getOpcode() == Opcodes.INVOKESPECIAL
                && c.owner.equals(type) && c.name.equals("<init>") && c.desc.equals("()V")
                && dup != null && dup.getOpcode() == Opcodes.DUP
                && neu instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW && t.desc.equals(type))) {
            return false;
        }
        Set<LabelNode> targets = new HashSet<>();
        for (AbstractInsnNode x : m.instructions) {
            if (x instanceof JumpInsnNode j) {
                targets.add(j.label);
            } else if (x instanceof TableSwitchInsnNode ts) {
                targets.add(ts.dflt);
                targets.addAll(ts.labels);
            } else if (x instanceof LookupSwitchInsnNode ls) {
                targets.add(ls.dflt);
                targets.addAll(ls.labels);
            }
        }
        for (TryCatchBlockNode tc : m.tryCatchBlocks) {
            targets.add(tc.handler);
        }
        for (AbstractInsnNode x = neu.getNext(); x != in; x = x.getNext()) {
            if (x instanceof FrameNode || (x instanceof LabelNode l && targets.contains(l))) {
                return false;
            }
        }
        return true;
    }

    /** W45 守門負對照（審查反例）：一條路徑 new ArrayList、另一條讀共用清單，兩者在 PUTFIELD 前合流。 */
    private static MethodNode mergeShape(String helperOwner, String helperName, String helperDesc) {
        MethodNode m = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, "<init>", "(Z)V", null, null);
        LabelNode fresh = new LabelNode();
        LabelNode put = new LabelNode();
        InsnList in = m.instructions;
        in.add(new VarInsnNode(Opcodes.ALOAD, 0));
        in.add(new VarInsnNode(Opcodes.ILOAD, 1));
        in.add(new JumpInsnNode(Opcodes.IFEQ, fresh));
        in.add(new FieldInsnNode(Opcodes.GETSTATIC, "T", "shared", "Ljava/util/ArrayList;"));
        in.add(new JumpInsnNode(Opcodes.GOTO, put));
        in.add(fresh);
        in.add(new TypeInsnNode(Opcodes.NEW, "java/util/ArrayList"));
        in.add(new InsnNode(Opcodes.DUP));
        in.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false));
        in.add(put);
        if (helperOwner != null) {
            in.add(new MethodInsnNode(Opcodes.INVOKESTATIC, helperOwner, helperName, helperDesc, false));
        }
        in.add(new FieldInsnNode(Opcodes.PUTFIELD, "T", "f", "Ljava/util/ArrayList;"));
        in.add(new InsnNode(Opcodes.RETURN));
        return m;
    }

    /**
     * W45 前提：InventoryItem 本身、全部後代與 jar 內祖先都沒有宣告 equals(Object)／hashCode()——identity 索引與
     * ArrayList.contains 的 equals 比對結果相同（全 jar walk）。TIS 將來覆寫時會紅，須重新評估索引語意。
     */
    static int checkInventoryItemIdentity(Path jar) throws Exception {
        String base = "zombie/inventory/InventoryItem";
        Map<String, String> superOf = new HashMap<>();
        Set<String> declares = new HashSet<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e).readAllBytes())
                        .accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                superOf.put(cn.name, cn.superName);
                for (MethodNode m : cn.methods) {
                    if ((m.name.equals("equals") && m.desc.equals("(Ljava/lang/Object;)Z"))
                            || (m.name.equals("hashCode") && m.desc.equals("()I"))) {
                        declares.add(cn.name);
                        break;
                    }
                }
            }
        }
        int family = 0;
        int bad = 0;
        for (String cls : superOf.keySet()) {
            String cur = cls;
            while (cur != null && !cur.equals(base)) {
                cur = superOf.get(cur);
            }
            if (cur == null) {
                continue;
            }
            family++;
            if (declares.contains(cls)) {
                System.out.println("  !! equals/hashCode 覆寫: " + cls);
                bad++;
            }
        }
        for (String cur = superOf.get(base); cur != null && superOf.containsKey(cur); cur = superOf.get(cur)) {
            if (declares.contains(cur)) {
                System.out.println("  !! 祖先 equals/hashCode 覆寫: " + cur);
                bad++;
            }
        }
        return check("W45 InventoryItem 繼承鏈（" + family + " 類＋jar 內祖先）無 equals/hashCode 覆寫（全 jar walk）",
                bad == 0 && family > 1);
    }

    static int check(String what, boolean ok) {
        System.out.println((ok ? "struct OK  " : "struct FAIL ") + what);
        return ok ? 0 : 1;
    }

    static MethodNode method(Path distJava, String cls, String name, String desc) throws Exception {
        ClassNode cn = classNode(distJava, cls);
        return cn.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow();
    }

    static ClassNode classNode(Path distJava, String cls) throws Exception {
        ClassNode cn = new ClassNode();
        new ClassReader(Files.readAllBytes(distJava.resolve(cls + ".class"))).accept(cn, 0);
        return cn;
    }

    /** 讀 jar 內 vanilla class 的方法（前提守門用——與 patched 版分開比對）。 */
    static MethodNode methodFromJar(Path jar, String cls, String name, String desc) throws Exception {
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            byte[] bytes = jf.getInputStream(jf.getEntry(cls + ".class")).readAllBytes();
            ClassNode cn = new ClassNode();
            new ClassReader(bytes).accept(cn, 0);
            return cn.methods.stream()
                    .filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow();
        }
    }

    /** 統計方法內 ldc2_w 的指定 long 常數出現次數。 */
    static int countLongConst(MethodNode m, long value) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof LdcInsnNode ldc && ldc.cst instanceof Long l && l == value) {
                count++;
            }
        }
        return count;
    }

    static boolean containsUtf8(Path distJava, String cls, String value) throws Exception {
        byte[] bytes = Files.readAllBytes(distJava.resolve(cls + ".class"));
        return new String(bytes, StandardCharsets.ISO_8859_1).contains(value);
    }

    /** 統計方法內指定 opcode 的出現次數（W16 clearMoving 熱路徑零配置＝零 NEW）。 */
    static int countOpcode(MethodNode m, int opcode) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() == opcode) {
                count++;
            }
        }
        return count;
    }

    static int countInsns(MethodNode m, java.util.function.Predicate<AbstractInsnNode> match) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (match.test(in)) {
                count++;
            }
        }
        return count;
    }

    static boolean staticFieldsAreWeakOrPrimitive(ClassNode node) {
        for (var field : node.fields) {
            if ((field.access & Opcodes.ACC_STATIC) == 0) {
                continue;
            }
            boolean primitive = field.desc.length() == 1
                    && "ZBCSIJFD".contains(field.desc);
            boolean weakRegistry = field.name.equals("STATES")
                    && field.desc.equals("Ljava/util/WeakHashMap;");
            if (!primitive && !weakRegistry) {
                return false;
            }
        }
        return true;
    }

    static boolean stateFieldsArePrimitiveOnly(ClassNode node) {
        for (var field : node.fields) {
            boolean primitive = field.desc.length() == 1
                    && "ZBCSIJFD".contains(field.desc);
            boolean primitiveCollection = field.desc.equals("Lgnu/trove/map/hash/TIntIntHashMap;")
                    || field.desc.equals("Lgnu/trove/set/hash/TIntHashSet;");
            if (!primitive && !primitiveCollection) {
                return false;
            }
        }
        return true;
    }

    static int countCalls(MethodNode method, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode in : method.instructions) {
            if (in instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)) {
                count++;
            }
        }
        return count;
    }

    static int countExactCalls(MethodNode method, int opcode, String owner, String name, String desc) {
        int count = 0;
        for (AbstractInsnNode in : method.instructions) {
            if (in instanceof MethodInsnNode call
                    && call.getOpcode() == opcode
                    && call.owner.equals(owner)
                    && call.name.equals(name)
                    && call.desc.equals(desc)) {
                count++;
            }
        }
        return count;
    }

    /** 全 class 累計某個精確 callsite 的出現次數（負對照用差值比對，避免絕對零的脆弱性）。 */
    static int classWideCalls(ClassNode cls, int opcode, String owner, String name, String desc) {
        int total = 0;
        for (MethodNode m : cls.methods) {
            total += countExactCalls(m, opcode, owner, name, desc);
        }
        return total;
    }

    static MethodInsnNode findExactCall(MethodNode method, int opcode, String owner, String name, String desc) {
        for (AbstractInsnNode in : method.instructions) {
            if (in instanceof MethodInsnNode call
                    && call.getOpcode() == opcode
                    && call.owner.equals(owner)
                    && call.name.equals(name)
                    && call.desc.equals(desc)) {
                return call;
            }
        }
        return null;
    }

    /** W36：sendToAll 前的參數建構＝GameEntity 型別、排除連線 slot 3、values＝{slot0, slot1, slot2}。 */
    static boolean gameEntitySendToAllArgs(MethodNode m, String owner, String desc) {
        MethodInsnNode call = findExactCall(m, Opcodes.INVOKESTATIC, owner, "sendToAll", desc);
        if (call == null) {
            return false;
        }
        AbstractInsnNode in = call;
        for (int slot = 2; slot >= 0; slot--) {
            in = prevReal(in);
            if (in == null || in.getOpcode() != Opcodes.AASTORE) {
                return false;
            }
            in = prevReal(in);
            if (!isVar(in, Opcodes.ALOAD, slot)) {
                return false;
            }
            in = prevReal(in);
            if (in == null || in.getOpcode() != Opcodes.ICONST_0 + slot) {
                return false;
            }
            in = prevReal(in);
            if (in == null || in.getOpcode() != Opcodes.DUP) {
                return false;
            }
        }
        in = prevReal(in);
        if (!(in instanceof TypeInsnNode t) || t.getOpcode() != Opcodes.ANEWARRAY || !t.desc.equals("java/lang/Object")) {
            return false;
        }
        in = prevReal(in);
        if (in == null || in.getOpcode() != Opcodes.ICONST_3) {
            return false;
        }
        in = prevReal(in);
        if (!isVar(in, Opcodes.ALOAD, 3)) {
            return false;
        }
        in = prevReal(in);
        return isField(in, Opcodes.GETSTATIC, "zombie/network/PacketTypes$PacketType", "GameEntity",
                "Lzombie/network/PacketTypes$PacketType;");
    }

    static int countFieldReads(MethodNode method, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode in : method.instructions) {
            if (in instanceof FieldInsnNode field
                    && field.getOpcode() == Opcodes.GETSTATIC
                    && field.owner.equals(owner)
                    && field.name.equals(name)) {
                count++;
            }
        }
        return count;
    }

    /** GETFIELD 版欄位讀取計數（countFieldReads 是 GETSTATIC 版）。 */
    static int countInstanceFieldReads(MethodNode method, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode in : method.instructions) {
            if (in instanceof FieldInsnNode field
                    && field.getOpcode() == Opcodes.GETFIELD
                    && field.owner.equals(owner)
                    && field.name.equals(name)) {
                count++;
            }
        }
        return count;
    }

    /** 全 jar 欄位存取普查（opcode 指定 GETFIELD／GETSTATIC／PUTFIELD）——fail-closed 耦合鎖用。 */
    static int jarWideFieldReadCensus(Path jar, int opcode, String owner, String name) throws Exception {
        int count = 0;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e)).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (MethodNode m : cn.methods) {
                    for (AbstractInsnNode in : m.instructions) {
                        if (in instanceof FieldInsnNode fi && fi.getOpcode() == opcode
                                && fi.owner.equals(owner) && fi.name.equals(name)) {
                            count++;
                        }
                    }
                }
            }
        }
        return count;
    }

    /** 同上，但逐方法計數（鍵＝「class.method」），新增或消失的使用者都看得出來。 */
    static Map<String, Integer> jarWideFieldRefs(Path jar, int opcode, String owner, String name) throws Exception {
        Map<String, Integer> refs = new java.util.TreeMap<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e)).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (MethodNode m : cn.methods) {
                    for (AbstractInsnNode in : m.instructions) {
                        if (in instanceof FieldInsnNode fi && fi.getOpcode() == opcode
                                && fi.owner.equals(owner) && fi.name.equals(name)) {
                            refs.merge(cn.name + "." + m.name, 1, Integer::sum);
                        }
                    }
                }
            }
        }
        return refs;
    }

    /**
     * W26 兩個「server 自發」sync 的語境全序（vanilla 與手術後同形，只差 opcode／target）：
     *   site1：PUTFIELD hutchDirt → ALOAD0 → call    （髒污累加後的即刻廣播）
     *   site2：GETFIELD sendUpdate → IFEQ → ALOAD0 → call，且唯一的 PUTFIELD
     *          animalInsideSize 在其後             （週期／隻數變動廣播）
     * 只數命中數擋不住「數量對但改到 updateAnimalInside 等操作觸發的 sync」——那些一律
     * 不過濾收件人。TIS 搬走髒污累加、拆掉 sendUpdate 分支、或把 size 回寫移到 sync 之前，
     * 本條就紅：「哪些 sync 可以過濾」的前提沒了，必須重估而非改命中數放行。
     */
    static boolean hutchSyncSites(MethodNode m, int opcode, String owner, String name,
                                  String desc, String hutchOwner) {
        ArrayList<AbstractInsnNode> sites = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (isCall(in, opcode, owner, name, desc)) {
                sites.add(in);
            }
        }
        if (sites.size() != 2) {
            return false;
        }
        for (AbstractInsnNode site : sites) {
            if (!isVar(prevReal(site), Opcodes.ALOAD, 0)) {
                return false;
            }
        }
        AbstractInsnNode dirty = prevReal(prevReal(sites.get(0)));
        AbstractInsnNode branch = prevReal(prevReal(sites.get(1)));
        return isField(dirty, Opcodes.PUTFIELD, hutchOwner, "hutchDirt", "F")
                && branch != null && branch.getOpcode() == Opcodes.IFEQ
                && isField(prevReal(branch), Opcodes.GETFIELD, hutchOwner, "sendUpdate", "Z")
                && countExactFields(m, Opcodes.PUTFIELD, hutchOwner, "animalInsideSize", "B") == 1
                && lastCallIndex(m, opcode, owner, name, desc)
                        < firstFieldIndex(m, Opcodes.PUTFIELD, hutchOwner, "animalInsideSize", "B");
    }

    /** helper 複製的 server 非 remote 分支；忽略 frames/行號，保留接收者與 buffer slot 關係。 */
    static boolean hutchServerBroadcast(MethodNode method) {
        AbstractInsnNode start = null;
        for (AbstractInsnNode in : method.instructions) {
            if (isField(in, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z")) {
                start = in;
                break;
            }
        }
        if (start == null || !(nextReal(start) instanceof JumpInsnNode server)
                || server.getOpcode() != Opcodes.IFEQ) {
            return false;
        }
        ArrayList<AbstractInsnNode> code = new ArrayList<>();
        for (AbstractInsnNode in = start; in != null && in != server.label; in = in.getNext()) {
            if (in.getOpcode() >= 0) code.add(in);
        }
        if (code.size() != 29 || !isVar(code.get(2), Opcodes.ILOAD, 1)
                || !(code.get(3) instanceof JumpInsnNode remote) || remote.getOpcode() != Opcodes.IFNE
                || remote.label != server.label
                || !(code.get(7) instanceof VarInsnNode iterator) || iterator.getOpcode() != Opcodes.ASTORE
                || !(code.get(14) instanceof VarInsnNode connection) || connection.getOpcode() != Opcodes.ASTORE
                || !(code.get(17) instanceof VarInsnNode writer) || writer.getOpcode() != Opcodes.ASTORE
                || !(code.get(10) instanceof JumpInsnNode empty) || empty.getOpcode() != Opcodes.IFEQ
                || !(code.get(27) instanceof JumpInsnNode again) || again.getOpcode() != Opcodes.GOTO
                || !(code.get(28) instanceof JumpInsnNode done) || done.getOpcode() != Opcodes.GOTO) {
            return false;
        }
        String udp = "zombie/core/raknet/UdpConnection";
        String packet = "zombie/network/PacketTypes$PacketType";
        String buffer = "(Lzombie/core/network/ByteBufferWriter;)V";
        return isField(code.get(4), Opcodes.GETSTATIC, "zombie/network/GameServer", "udpEngine",
                        "Lzombie/core/raknet/UdpEngine;")
                && isField(code.get(5), Opcodes.GETFIELD, "zombie/core/raknet/UdpEngine", "connections", "Ljava/util/List;")
                && isCall(code.get(6), Opcodes.INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;")
                && isVar(code.get(8), Opcodes.ALOAD, iterator.var)
                && isCall(code.get(9), Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z")
                && isVar(code.get(11), Opcodes.ALOAD, iterator.var)
                && isCall(code.get(12), Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;")
                && code.get(13) instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST && cast.desc.equals(udp)
                && isVar(code.get(15), Opcodes.ALOAD, connection.var)
                && isCall(code.get(16), Opcodes.INVOKEVIRTUAL, udp, "startPacket", "()Lzombie/core/network/ByteBufferWriter;")
                && isField(code.get(18), Opcodes.GETSTATIC, packet, "SyncIsoObject", "L" + packet + ";")
                && isVar(code.get(19), Opcodes.ALOAD, writer.var)
                && isCall(code.get(20), Opcodes.INVOKEVIRTUAL, packet, "doPacket", buffer)
                && isVar(code.get(21), Opcodes.ALOAD, 0)
                && isVar(code.get(22), Opcodes.ALOAD, writer.var)
                && isCall(code.get(23), Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoObject", "syncIsoObjectSend", buffer)
                && isField(code.get(24), Opcodes.GETSTATIC, packet, "SyncIsoObject", "L" + packet + ";")
                && isVar(code.get(25), Opcodes.ALOAD, connection.var)
                && isCall(code.get(26), Opcodes.INVOKEVIRTUAL, packet, "send", "(Lzombie/network/IConnection;)V")
                && nextReal(empty.label) == code.get(28)
                && nextReal(again.label) == code.get(8)
                && isVar(nextReal(done.label), Opcodes.ALOAD, 0)
                && isCall(nextReal(nextReal(done.label)), Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoObject",
                        "flagForHotSave", "()V");
    }

    /** 方法內 NEW 指定型別的次數（W26：豁免名單必須是 WeakHashMap，強引用＝角色永不退役）。 */
    static int countNew(MethodNode m, String type) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof TypeInsnNode ti && ti.getOpcode() == Opcodes.NEW
                    && ti.desc.equals(type)) {
                count++;
            }
        }
        return count;
    }

    /** 全 class 真指令總數（1:1 手術的整類鎖：任何方法被多改一條都會露出來）。 */
    static int classRealInsnCount(ClassNode cls) {
        int count = 0;
        for (MethodNode m : cls.methods) {
            count += realInsnCount(m);
        }
        return count;
    }

    static int countExactFields(MethodNode method, int opcode, String owner, String name, String desc) {
        int count = 0;
        for (AbstractInsnNode in : method.instructions) {
            if (isField(in, opcode, owner, name, desc)) {
                count++;
            }
        }
        return count;
    }

    static int firstFieldIndex(MethodNode method, int opcode, String owner, String name, String desc) {
        int index = 0;
        for (AbstractInsnNode in : method.instructions) {
            if (in.getOpcode() < 0) {
                continue;
            }
            index++;
            if (isField(in, opcode, owner, name, desc)) {
                return index;
            }
        }
        return Integer.MAX_VALUE;
    }

    /** 方法內對指定 owner 的呼叫總數（任何方法名／opcode；W9 負對照用）。 */
    static int countCallsToOwner(MethodNode m, String owner) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi && mi.owner.equals(owner)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 常數手術的語境鎖：找 float 常數 value，要求緊接 arithOpcode（-1＝不檢查），
     * 且其後 window 條真指令內出現 callOwner.callName。
     * 逐方法命中數守門只數常數個數，擋不住「數量對但改到同方法的另一條算式」——這裡連前後指令一起鎖。
     */
    static int countConstContext(MethodNode m, float value, int arithOpcode,
                                 String callOwner, String callName, int window) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof LdcInsnNode ldc)
                    || !(ldc.cst instanceof Float f)
                    || Float.floatToIntBits(f) != Float.floatToIntBits(value)) {
                continue;
            }
            AbstractInsnNode cursor = nextReal(ldc);
            if (arithOpcode >= 0) {
                if (cursor == null || cursor.getOpcode() != arithOpcode) {
                    continue;
                }
                cursor = nextReal(cursor);
            }
            for (int i = 0; i <= window && cursor != null; i++, cursor = nextReal(cursor)) {
                if (cursor instanceof MethodInsnNode call
                        && call.owner.equals(callOwner) && call.name.equals(callName)) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    /** 統計 float 常數 value 緊接 opcode 的次數；opcode＝-1 時只數該常數出現次數。 */
    static int countConstThen(MethodNode m, float value, int opcode) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof LdcInsnNode ldc)
                    || !(ldc.cst instanceof Float f)
                    || Float.floatToIntBits(f) != Float.floatToIntBits(value)) {
                continue;
            }
            if (opcode < 0) {
                count++;
                continue;
            }
            AbstractInsnNode next = nextReal(ldc);
            if (next != null && next.getOpcode() == opcode) {
                count++;
            }
        }
        return count;
    }

    static boolean isVar(AbstractInsnNode in, int opcode, int var) {
        return in instanceof VarInsnNode v && v.getOpcode() == opcode && v.var == var;
    }

    static boolean isField(AbstractInsnNode in, int opcode, String owner, String name, String desc) {
        return in instanceof FieldInsnNode f && f.getOpcode() == opcode
                && f.owner.equals(owner) && f.name.equals(name) && f.desc.equals(desc);
    }

    static boolean isCall(AbstractInsnNode in, int opcode, String owner, String name, String desc) {
        return in instanceof MethodInsnNode m && m.getOpcode() == opcode
                && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    static AbstractInsnNode nextReal(AbstractInsnNode instruction) {
        for (AbstractInsnNode next = instruction.getNext(); next != null; next = next.getNext()) {
            if (next.getOpcode() >= 0) {
                return next;
            }
        }
        return null;
    }

    static AbstractInsnNode prevReal(AbstractInsnNode instruction) {
        for (AbstractInsnNode prev = instruction.getPrevious(); prev != null; prev = prev.getPrevious()) {
            if (prev.getOpcode() >= 0) {
                return prev;
            }
        }
        return null;
    }

    /** 取前 n 條「真指令」（跳過 label/frame/line）。 */
    static AbstractInsnNode[] firstReal(MethodNode m, int n) {
        AbstractInsnNode[] out = new AbstractInsnNode[n];
        int i = 0;
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null && i < n; in = in.getNext()) {
            if (in.getOpcode() >= 0) {
                out[i++] = in;
            }
        }
        return out;
    }

    static String methodText(MethodNode method) {
        var textifier = new org.objectweb.asm.util.Textifier();
        method.accept(new org.objectweb.asm.util.TraceMethodVisitor(textifier));
        var output = new java.io.StringWriter();
        textifier.print(new java.io.PrintWriter(output));
        return output.toString();
    }

    /** W48-2：42.20.4 原版 WorldSoundManager.getSoundAnimal 的 methodText SHA-256（索引等價性的依據；變了就要重新核對）。 */
    static final String GET_SOUND_ANIMAL_SHA = "621614eac1cfd27a800f3bb14dd619a3bba7d4494d6deb305b074b2fe26787e1";

    static String sha256Hex(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 讀 jar 內 class 並略過 debug 資訊，產生的整類文字不含行號、區域變數表與 SourceFile（上游指紋用）。 */
    static String debuglessClassText(Path jar, String cls) throws Exception {
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            byte[] bytes = jf.getInputStream(jf.getJarEntry(cls + ".class")).readAllBytes();
            var textifier = new org.objectweb.asm.util.Textifier();
            new ClassReader(bytes).accept(new org.objectweb.asm.util.TraceClassVisitor(null, textifier, null),
                    ClassReader.SKIP_DEBUG);
            var output = new java.io.StringWriter();
            textifier.print(new java.io.PrintWriter(output));
            return output.toString();
        }
    }

    /** 同 {@link #methodText}，但來源 class 以 SKIP_DEBUG 讀入：行號位移不改變結果（上游指紋用）。 */
    static String debuglessMethodText(Path jar, String cls, String name, String desc) throws Exception {
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            byte[] bytes = jf.getInputStream(jf.getJarEntry(cls + ".class")).readAllBytes();
            ClassNode cn = new ClassNode();
            new ClassReader(bytes).accept(cn, ClassReader.SKIP_DEBUG);
            return methodText(cn.methods.stream()
                    .filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElseThrow());
        }
    }

    /** 方法內「真指令」總數（1:1 替換的手術後必須與 vanilla 相同）。 */
    static int realInsnCount(MethodNode m) {
        int count = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() >= 0) {
                count++;
            }
        }
        return count;
    }

    /**
     * 指定呼叫落在任何 try-catch 保護範圍內的次數。
     * 用於鎖住「原版 factory 的例外必須原樣外傳」——helper 若把 factory 包進 try，
     * 就有機會在 catch 裡重試或替換結果，而那是三份 review 同時定罪的缺陷形狀。
     * 行為測試在無 ScriptManager 的環境無法讓 factory 拋例外，只有這條結構鎖擋得住回歸。
     */
    static int callsInsideTryRange(MethodNode m, int opcode, String owner, String name, String desc) {
        if (m.tryCatchBlocks == null || m.tryCatchBlocks.isEmpty()) {
            return 0;
        }
        int inside = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof MethodInsnNode call) || call.getOpcode() != opcode
                    || !call.owner.equals(owner) || !call.name.equals(name) || !call.desc.equals(desc)) {
                continue;
            }
            int at = m.instructions.indexOf(in);
            for (TryCatchBlockNode tcb : m.tryCatchBlocks) {
                if (at >= m.instructions.indexOf(tcb.start) && at < m.instructions.indexOf(tcb.end)) {
                    inside++;
                    break;
                }
            }
        }
        return inside;
    }

    /** W73：原版 IsoThumpable.update()V（42.21.0 起未變）／IsoObject.getObjectIndex()I（42.22.2）的 debuglessMethodText SHA-256（跳過等價性的依據）。 */
    static final String W73_THUMP_UPDATE_SHA = "f5e87bcfbb5ebe99d9b9530c424f2395381db0c7beb5e9ee4bc5347c254881ce";
    // 42.22.2：getObjectIndex 改成 getObjects()Ljava/util/List; ＋ List.indexOf（42.21.0 是 PZArrayList，SHA f82a5485…），重估後換釘
    static final String W73_OBJECT_INDEX_SHA = "5add6b9bddb3755b66b8ca3034efd179166b31fad4a1ebeaf65a31c563945b8e";

    /**
     * W73 IsoObject 每幀更新閘（docs/patches.md 2ch；掛在 W40／W45 的 IsoCell ClassPatch）。
     * 存在理由：伺服器上 lifeLeft 不是 &gt; -1 的 IsoThumpable，原版 update 只走 getObjectIndex（無寫入）→
     * GameServer.server → getLifeLeft／ldc -1.0f／fcmpl／ifle → return。TIS 改動這條路徑、getObjectIndex／indexOf
     * 的無副作用、或在 IsoThumpable 家族加 equals／子類別時紅＝重評跳過條件，不要直接改釘。
     */
    static int checkIsoObjectGate(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String cell = "zombie/iso/IsoCell";
        String obj = "zombie/iso/IsoObject";
        String thump = "zombie/iso/objects/IsoThumpable";
        String gate = "zombie/mdc/IsoObjectUpdateGate";
        String cellDesc = "(L" + cell + ";)V";
        MethodNode vProcess = methodFromJar(jar, cell, "ProcessIsoObject", "()V");
        AbstractInsnNode vRemoveAll = firstCall(vProcess, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "removeAll", "(Ljava/util/Collection;)Z");
        int returns = 0;
        int nullChecks = 0;
        for (AbstractInsnNode in : vProcess.instructions) {
            if (in.getOpcode() == Opcodes.RETURN) returns++;
            if (in.getOpcode() == Opcodes.IFNONNULL) nullChecks++;
        }
        failed += check("W73 vanilla 前提：ProcessIsoObject 恰 1 個 IsoObject.update()、1 個 ArrayList.removeAll(processIsoObjectRemove)、1 個 null 檢查、單一 RETURN",
                countExactCalls(vProcess, Opcodes.INVOKEVIRTUAL, obj, "update", "()V") == 1
                && countExactCalls(vProcess, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "removeAll", "(Ljava/util/Collection;)Z") == 1
                && prevReal(vRemoveAll) instanceof FieldInsnNode rf && rf.getOpcode() == Opcodes.GETFIELD
                        && rf.owner.equals(cell) && rf.name.equals("processIsoObjectRemove")
                && nullChecks == 1 && returns == 1);

        MethodNode vUpdate = methodFromJar(jar, thump, "update", "()V");
        AbstractInsnNode[] h = firstReal(vUpdate, 7);
        boolean pathOk = h[0] instanceof VarInsnNode h0 && h0.getOpcode() == Opcodes.ALOAD && h0.var == 0
                && isCall(h[1], Opcodes.INVOKEVIRTUAL, thump, "getObjectIndex", "()I")
                && h[2].getOpcode() == Opcodes.ICONST_M1 && h[3].getOpcode() == Opcodes.IF_ICMPNE
                && h[4].getOpcode() == Opcodes.RETURN
                && h[5] instanceof FieldInsnNode sf && sf.getOpcode() == Opcodes.GETSTATIC
                        && sf.owner.equals("zombie/network/GameServer") && sf.name.equals("server")
                && h[6] instanceof JumpInsnNode toServer && toServer.getOpcode() == Opcodes.IFNE;
        if (pathOk) {
            AbstractInsnNode a = nextReal(((JumpInsnNode) h[6]).label);
            AbstractInsnNode b = a == null ? null : nextReal(a);
            AbstractInsnNode c = b == null ? null : nextReal(b);
            AbstractInsnNode d = c == null ? null : nextReal(c);
            AbstractInsnNode e = d == null ? null : nextReal(d);
            pathOk = a instanceof VarInsnNode av && av.getOpcode() == Opcodes.ALOAD && av.var == 0
                    && isCall(b, Opcodes.INVOKEVIRTUAL, thump, "getLifeLeft", "()F")
                    && c instanceof LdcInsnNode l && Float.valueOf(-1.0f).equals(l.cst)
                    && d != null && d.getOpcode() == Opcodes.FCMPL
                    && e instanceof JumpInsnNode skip && skip.getOpcode() == Opcodes.IFLE
                    && nextReal(skip.label) != null && nextReal(skip.label).getOpcode() == Opcodes.RETURN;
        }
        failed += check("W73 vanilla 前提：IsoThumpable.update 伺服器路徑＝getObjectIndex（-1 即 return）→ GameServer.server ifne → "
                        + "getLifeLeft／ldc -1.0f／fcmpl／ifle → return，且整個方法與 42.21.0 逐指令相同（SHA 釘）",
                pathOk && sha256Hex(debuglessMethodText(jar, thump, "update", "()V")).equals(W73_THUMP_UPDATE_SHA));
        AbstractInsnNode[] g = firstReal(methodFromJar(jar, thump, "getLifeLeft", "()F"), 4);
        failed += check("W73 vanilla 前提：getLifeLeft 是單純 getter（aload_0／getfield lifeLeft／freturn）",
                realInsnCount(methodFromJar(jar, thump, "getLifeLeft", "()F")) == 3
                && g[1] instanceof FieldInsnNode gf && gf.owner.equals(thump) && gf.name.equals("lifeLeft")
                && g[2].getOpcode() == Opcodes.FRETURN);
        // 42.22.2：PZArrayList 刪除，objects 改成 final List、建構時唯一一次 new ArrayList；ArrayList.indexOf 只呼叫
        // 參數（被查的 IsoThumpable）的 equals、無寫入——equals 由下一條的繼承鏈普查守住。
        String sqCls = "zombie/iso/IsoGridSquare";
        MethodNode getObjects = methodFromJar(jar, sqCls, "getObjects", "()Ljava/util/List;");
        AbstractInsnNode[] go = firstReal(getObjects, 3);
        ClassNode sqNode = classNodeFromJar(jar, sqCls);
        int objectsPuts = 0;
        boolean putIsNewArrayList = true;
        for (MethodNode m : sqNode.methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof FieldInsnNode pf && pf.getOpcode() == Opcodes.PUTFIELD && pf.owner.equals(sqCls) && pf.name.equals("objects")) {
                    objectsPuts++;
                    putIsNewArrayList &= m.name.equals("<init>")
                            && isCall(prevReal(in), Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "(I)V");
                }
            }
        }
        boolean objectsFinal = sqNode.fields.stream().anyMatch(f -> f.name.equals("objects")
                && f.desc.equals("Ljava/util/List;") && (f.access & Opcodes.ACC_FINAL) != 0);
        failed += check("W73 vanilla 前提：getObjectIndex（SHA 釘）→ IsoGridSquare.getObjects getter → final objects 只在建構子 new ArrayList 一次（ArrayList.indexOf 無寫入）",
                sha256Hex(debuglessMethodText(jar, obj, "getObjectIndex", "()I")).equals(W73_OBJECT_INDEX_SHA)
                && realInsnCount(getObjects) == 3 && go[1] instanceof FieldInsnNode of && of.name.equals("objects")
                && go[2].getOpcode() == Opcodes.ARETURN
                && objectsFinal && objectsPuts == 1 && putIsNewArrayList);

        Map<String, String> superOf = new HashMap<>();
        Set<String> declaresEquals = new HashSet<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (!ze.getName().endsWith(".class")) continue;
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(ze).readAllBytes())
                        .accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                superOf.put(cn.name, cn.superName);
                for (MethodNode m : cn.methods) {
                    if (m.name.equals("equals") && m.desc.equals("(Ljava/lang/Object;)Z")) declaresEquals.add(cn.name);
                }
            }
        }
        List<String> subclasses = new ArrayList<>();
        superOf.forEach((k, v) -> { if (thump.equals(v)) subclasses.add(k); });
        List<String> equalsInChain = new ArrayList<>();
        for (String cur = thump; cur != null && superOf.containsKey(cur); cur = superOf.get(cur)) {
            if (declaresEquals.contains(cur)) equalsInChain.add(cur);
        }
        failed += check("W73 vanilla 前提：全 jar 沒有 IsoThumpable 子類別（實際 " + subclasses + "），IsoThumpable 與 jar 內祖先沒有覆寫 equals（實際 "
                        + equalsInChain + "）",
                subclasses.isEmpty() && equalsInChain.isEmpty() && superOf.containsKey(thump));

        // ---- W73 第二刀：活躍子清單（-Dmdc.isoObjectActiveList）----
        String al = "java/util/ArrayList";
        List<AbstractInsnNode> alLoopCalls = new ArrayList<>();
        for (AbstractInsnNode in : vProcess.instructions) {
            if (in instanceof MethodInsnNode alMi && alMi.owner.equals(al) && (alMi.name.equals("size") || alMi.name.equals("get"))) {
                alLoopCalls.add(in);
            }
        }
        failed += check("W73 第二刀 vanilla 前提：ProcessIsoObject 恰 2 個 ArrayList.size()、1 個 ArrayList.get(int)，接收者都是 getfield processIsoObject",
                countExactCalls(vProcess, Opcodes.INVOKEVIRTUAL, al, "size", "()I") == 2
                && countExactCalls(vProcess, Opcodes.INVOKEVIRTUAL, al, "get", "(I)Ljava/lang/Object;") == 1
                && alLoopCalls.size() == 3
                && alLoopCalls.stream().allMatch(in -> {
                    AbstractInsnNode p = prevReal(in);
                    if (p instanceof VarInsnNode pv && pv.getOpcode() == Opcodes.ILOAD) p = prevReal(p);
                    return p instanceof FieldInsnNode pf && pf.getOpcode() == Opcodes.GETFIELD && pf.owner.equals(cell)
                            && pf.name.equals("processIsoObject");
                }));
        MethodNode vAdd = methodFromJar(jar, cell, "addToProcessIsoObject", "(L" + obj + ";)V");
        AbstractInsnNode alAdd = firstCall(vAdd, Opcodes.INVOKEVIRTUAL, al, "add", "(Ljava/lang/Object;)Z");
        failed += check("W73 第二刀 vanilla 前提：addToProcessIsoObject 恰 1 個 ArrayList.add，前面是 getfield processIsoObject／aload_1",
                countExactCalls(vAdd, Opcodes.INVOKEVIRTUAL, al, "add", "(Ljava/lang/Object;)Z") == 1
                && prevReal(alAdd) instanceof VarInsnNode alA1 && alA1.getOpcode() == Opcodes.ALOAD && alA1.var == 1
                && prevReal(prevReal(alAdd)) instanceof FieldInsnNode alAf && alAf.getOpcode() == Opcodes.GETFIELD
                        && alAf.name.equals("processIsoObject"));
        Map<String, Integer> alListGets = jarWideFieldRefs(jar, Opcodes.GETFIELD, cell, "processIsoObject");
        Map<String, Integer> alListPuts = jarWideFieldRefs(jar, Opcodes.PUTFIELD, cell, "processIsoObject");
        Map<String, Integer> alSetGets = jarWideFieldRefs(jar, Opcodes.GETFIELD, cell, "processIsoObjectSet");
        Map<String, Integer> alSetPuts = jarWideFieldRefs(jar, Opcodes.PUTFIELD, cell, "processIsoObjectSet");
        failed += check("W73 第二刀 vanilla 前提：processIsoObject 只在 IsoCell 的 <init>（寫）／ProcessIsoObject×4／addToProcessIsoObject／getProcessIsoObjects 存取，"
                        + "processIsoObjectSet 只在 IsoCell 存取（實際 " + alListGets + alListPuts + alSetGets + alSetPuts + "）",
                alListGets.equals(Map.of(cell + ".ProcessIsoObject", 4, cell + ".addToProcessIsoObject", 1, cell + ".getProcessIsoObjects", 1))
                && alListPuts.equals(Map.of(cell + ".<init>", 1))
                && alSetGets.keySet().stream().allMatch(k -> k.startsWith(cell + "."))
                && alSetPuts.equals(Map.of(cell + ".<init>", 1)));
        Map<String, Integer> alLifePuts = jarWideFieldRefs(jar, Opcodes.PUTFIELD, thump, "lifeLeft");
        boolean alCtorsMinusOne = true;
        int alCtorPuts = 0;
        for (MethodNode m : classNodeFromJar(jar, thump).methods) {
            if (!m.name.equals("<init>")) continue;
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof FieldInsnNode lf && lf.getOpcode() == Opcodes.PUTFIELD && lf.owner.equals(thump) && lf.name.equals("lifeLeft")) {
                    alCtorPuts++;
                    alCtorsMinusOne &= prevReal(in) instanceof LdcInsnNode ll && Float.valueOf(-1.0f).equals(ll.cst);
                }
            }
        }
        MethodNode vSetLife = methodFromJar(jar, thump, "setLifeLeft", "(F)V");
        AbstractInsnNode[] sl = firstReal(vSetLife, 4);
        failed += check("W73 第二刀 vanilla 前提：IsoThumpable.lifeLeft 只有 4 個建構子（寫 -1.0f）、setLifeLeft、loadChange 寫入（實際 " + alLifePuts
                        + "）；setLifeLeft＝aload_0／fload_1／putfield lifeLeft／return",
                alLifePuts.equals(Map.of(thump + ".<init>", 4, thump + ".setLifeLeft", 1, thump + ".loadChange", 1))
                && alCtorPuts == 4 && alCtorsMinusOne
                && realInsnCount(vSetLife) == 4
                && sl[0] instanceof VarInsnNode sl0 && sl0.getOpcode() == Opcodes.ALOAD && sl0.var == 0
                && sl[1] instanceof VarInsnNode sl1 && sl1.getOpcode() == Opcodes.FLOAD && sl1.var == 1
                && sl[2] instanceof FieldInsnNode sl2 && sl2.getOpcode() == Opcodes.PUTFIELD && sl2.name.equals("lifeLeft")
                && sl[3].getOpcode() == Opcodes.RETURN);
        // loadChange 是第三個寫入點：只由 ObjectChangePacket.parseObjectChange 呼叫，而它只在 ObjectChangePacket.parse（伺服器不處理這個封包）
        // 與單機的 SinglePlayerClient 被呼叫。任何一條改變＝伺服器可能在 setLifeLeft 以外點亮燈，子清單會漏，重評。
        String loadChangeDesc = "(Lzombie/core/properties/IsoObjectChange;Lzombie/core/network/ByteBufferReader;)V";
        String ocp = "zombie/network/packets/ObjectChangePacket";
        List<String> alLoadObj = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, obj, "loadChange", loadChangeDesc);
        List<String> alLoadThump = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, thump, "loadChange", loadChangeDesc);
        List<String> alParse = jarWideCallers(jar, Opcodes.INVOKESTATIC, ocp, "parseObjectChange",
                "(L" + obj + ";Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)L" + obj + ";");
        ClassNode ocpNode = classNodeFromJar(jar, ocp);
        Integer ocpHandling = null;
        if (ocpNode.visibleAnnotations != null) {
            for (org.objectweb.asm.tree.AnnotationNode an : ocpNode.visibleAnnotations) {
                if (an.desc.equals("Lzombie/network/PacketSetting;") && an.values != null) {
                    for (int i = 0; i + 1 < an.values.size(); i += 2) {
                        if ("handlingType".equals(an.values.get(i))) ocpHandling = (Integer) an.values.get(i + 1);
                    }
                }
            }
        }
        failed += check("W73 第二刀 vanilla 前提：IsoObject.loadChange 只由 ObjectChangePacket.parseObjectChange 呼叫（實際 " + alLoadObj + alLoadThump
                        + "），parseObjectChange 只由 ObjectChangePacket.parse 與 SinglePlayerClient.receiveObjectChange 呼叫（實際 " + alParse
                        + "），ObjectChangePacket 的 @PacketSetting handlingType 沒有伺服器位元 1（實際 " + ocpHandling + "）",
                alLoadObj.equals(List.of(ocp + ".parseObjectChange(L" + obj + ";Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)L" + obj + ";",
                        ocp + ".parseObjectChange(L" + obj + ";Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)L" + obj + ";"))
                && alLoadThump.isEmpty()
                && alParse.size() == 2
                && alParse.get(0).equals(ocp + ".parse(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V")
                && alParse.get(1).startsWith("zombie/spnetwork/SinglePlayerClient.receiveObjectChange(")
                && ocpHandling != null && (ocpHandling & 1) == 0);

        MethodNode pProcess = method(distJava, cell, "ProcessIsoObject", "()V");
        String defer = "zombie/mdc/IsoObjectRemoveDefer";   // W75 起兩個頭部呼叫改經 W75 helper（再轉呼叫 W73）
        failed += check("W73 手術後：ProcessIsoObject 的 update／removeAll／size×2／get 1:1 改道、頭部 beginPass（W75 起經 IsoObjectRemoveDefer）、唯一 RETURN 前 endPass、真指令恰 +4",
                countExactCalls(pProcess, Opcodes.INVOKESTATIC, gate, "update", "(L" + obj + ";)V") == 1
                && countExactCalls(pProcess, Opcodes.INVOKESTATIC, gate, "removeAll", "(Ljava/util/ArrayList;Ljava/util/Collection;)Z") == 1
                && countExactCalls(pProcess, Opcodes.INVOKESTATIC, gate, "size", "(Ljava/util/ArrayList;)I") == 2
                && countExactCalls(pProcess, Opcodes.INVOKESTATIC, gate, "get", "(Ljava/util/ArrayList;I)Ljava/lang/Object;") == 1
                && countExactCalls(pProcess, Opcodes.INVOKEVIRTUAL, obj, "update", "()V") == 0
                && countExactCalls(pProcess, Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "removeAll", "(Ljava/util/Collection;)Z") == 0
                && countExactCalls(pProcess, Opcodes.INVOKEVIRTUAL, al, "size", "()I") == 0
                && countExactCalls(pProcess, Opcodes.INVOKEVIRTUAL, al, "get", "(I)Ljava/lang/Object;") == 0
                && headCallSlotsOk(pProcess, defer, "beginPass", cellDesc, 0)
                && tailCallOk(pProcess, gate, "endPass", cellDesc)
                && realInsnCount(pProcess) == realInsnCount(vProcess) + 4);
        MethodNode pAdd = method(distJava, cell, "addToProcessIsoObject", "(L" + obj + ";)V");
        failed += check("W73／W75 addToProcessIsoObject 頭部 IsoObjectRemoveDefer.beforeAdd(cell, object)、ArrayList.add 1:1 改道 W73 add、真指令恰 +3",
                headCallSlotsOk(pAdd, defer, "beforeAdd", "(L" + cell + ";L" + obj + ";)V", 0, 1)
                && countExactCalls(pAdd, Opcodes.INVOKESTATIC, gate, "add", "(Ljava/util/ArrayList;Ljava/lang/Object;)Z") == 1
                && countExactCalls(pAdd, Opcodes.INVOKEVIRTUAL, al, "add", "(Ljava/lang/Object;)Z") == 0
                && realInsnCount(pAdd) == realInsnCount(vAdd) + 3);
        String lifeDesc = "(L" + thump + ";)V";
        MethodNode pSetLife = method(distJava, thump, "setLifeLeft", "(F)V");
        failed += check("W73 第二刀手術後：IsoThumpable.setLifeLeft 唯一 RETURN 前 aload_0＋afterLifeLeft、真指令恰 +2；IsoThumpable 其餘方法逐指令不變",
                tailCallOk(pSetLife, gate, "afterLifeLeft", lifeDesc)
                && realInsnCount(pSetLife) == realInsnCount(vSetLife) + 2
                && classNodeFromJar(jar, thump).methods.stream()
                        .filter(m -> !(m.name + m.desc).equals("setLifeLeft(F)V"))
                        .allMatch(m -> {
                            try {
                                return methodText(m).equals(methodText(method(distJava, thump, m.name, m.desc)));
                            } catch (Exception e) {
                                return false;
                            }
                        }));
        MethodNode vRem = methodFromJar(jar, cell, "addToProcessIsoObjectRemove", "(L" + obj + ";)V");
        MethodNode pRem = method(distJava, cell, "addToProcessIsoObjectRemove", "(L" + obj + ";)V");
        failed += check("W73 addToProcessIsoObjectRemove 頭部 touchRemove、真指令恰 +2",
                headCallSlotsOk(pRem, gate, "touchRemove", cellDesc, 0) && realInsnCount(pRem) == realInsnCount(vRem) + 2);
        MethodNode deferBegin = method(distJava, defer, "beginPass", cellDesc);
        MethodNode deferAdd = method(distJava, defer, "beforeAdd", "(L" + cell + ";L" + obj + ";)V");
        failed += check("W73 helper 鏈：IsoObjectRemoveDefer.beginPass 恰一次轉呼叫 W73 beginPass、beforeAdd 恰一次轉呼叫 W73 touchAdd",
                countExactCalls(deferBegin, Opcodes.INVOKESTATIC, gate, "beginPass", cellDesc) == 1
                && countExactCalls(deferAdd, Opcodes.INVOKESTATIC, gate, "touchAdd", cellDesc) == 1);

        MethodNode skippable = method(distJava, gate, "skippable", "(L" + obj + ";)Z");
        int fcmpl = 0, fcmpg = 0, thumpLdc = 0, serverGets = 0;
        for (AbstractInsnNode in : skippable.instructions) {
            if (in.getOpcode() == Opcodes.FCMPL) fcmpl++;
            if (in.getOpcode() == Opcodes.FCMPG) fcmpg++;
            if (in instanceof LdcInsnNode l && l.cst instanceof org.objectweb.asm.Type t && t.getInternalName().equals(thump)) thumpLdc++;
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals("zombie/network/GameServer")
                    && f.name.equals("server")) serverGets++;
        }
        failed += check("W73 helper 契約：skippable 讀 GameServer.server、精確類別比對 IsoThumpable.class（getClass）、getLifeLeft 以 fcmpl 比 -1（NaN 跳過，不得是 fcmpg）",
                serverGets == 1 && thumpLdc == 1 && fcmpl == 1 && fcmpg == 0
                && countExactCalls(skippable, Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;") == 1
                && countExactCalls(skippable, Opcodes.INVOKEVIRTUAL, thump, "getLifeLeft", "()F") == 1);
        failed += check("W73 helper 契約：removeAll 只呼叫原版 ArrayList.removeAll（off 與量測兩條路各 1）",
                countExactCalls(method(distJava, gate, "removeAll", "(Ljava/util/ArrayList;Ljava/util/Collection;)Z"),
                        Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "removeAll", "(Ljava/util/Collection;)Z") == 2);
        MethodNode alAddHelper = method(distJava, gate, "add", "(Ljava/util/ArrayList;Ljava/lang/Object;)Z");
        failed += check("W73 第二刀 helper 契約：add 第一個呼叫就是原版 ArrayList.add（真正清單一定先照原版加；另一個 add 是子清單）；"
                        + "get 只有兩個 ArrayList.get（子清單或真正清單二選一）",
                countExactCalls(alAddHelper, Opcodes.INVOKEVIRTUAL, al, "add", "(Ljava/lang/Object;)Z") == 2
                && callOrder(alAddHelper).get(0).equals(al + ".add")
                && callOrder(method(distJava, gate, "get", "(Ljava/util/ArrayList;I)Ljava/lang/Object;"))
                        .equals(List.of(al + ".get", al + ".get")));
        return failed;
    }

    /** 方法內所有 MethodInsn 依序的 owner.name（W75 用來比對呼叫順序）。 */
    static List<String> callOrder(MethodNode m) {
        List<String> out = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi) out.add(mi.owner + "." + mi.name);
        }
        return out;
    }

    /**
     * W75 非主執行緒 addToProcessIsoObjectRemove 排回主執行緒（docs/patches.md 2cj）。存在理由：原版 addToProcessIsoObjectRemove
     * 直接讀寫兩個 HashSet（contains→add），addToProcessIsoObject 先 Remove.remove 再 Set.add→ArrayList.add，ProcessIsoObject
     * 頭部 isEmpty→removeAll→removeAll→clear；全 jar 只有 IsoObject.removeFromWorld() 一個呼叫點。TIS 改動任一條時紅＝重評。
     */
    static int checkIsoObjectRemoveDefer(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String cell = "zombie/iso/IsoCell";
        String obj = "zombie/iso/IsoObject";
        String defer = "zombie/mdc/IsoObjectRemoveDefer";
        String objDesc = "(L" + obj + ";)V";
        String cellObjDesc = "(L" + cell + ";L" + obj + ";)V";
        failed += check("W75 vanilla 前提：addToProcessIsoObjectRemove＝processIsoObjectSet.contains → processIsoObjectRemove.add（只碰兩個 Set）",
                callOrder(methodFromJar(jar, cell, "addToProcessIsoObjectRemove", objDesc))
                        .equals(List.of("java/util/Set.contains", "java/util/Set.add"))
                && countFieldTouches(methodFromJar(jar, cell, "addToProcessIsoObjectRemove", objDesc), cell, "processIsoObjectSet") == 1
                && countFieldTouches(methodFromJar(jar, cell, "addToProcessIsoObjectRemove", objDesc), cell, "processIsoObjectRemove") == 1);
        MethodNode vAdd = methodFromJar(jar, cell, "addToProcessIsoObject", objDesc);
        failed += check("W75 vanilla 前提：addToProcessIsoObject＝processIsoObjectRemove.remove → processIsoObjectSet.add → processIsoObject.add（取消點）",
                callOrder(vAdd).equals(List.of("java/util/Set.remove", "java/util/Set.add", "java/util/ArrayList.add"))
                && countFieldTouches(vAdd, cell, "processIsoObjectRemove") == 1);
        failed += check("W75 vanilla 前提：ProcessIsoObject 頭部 Set.isEmpty → ArrayList.removeAll → Set.removeAll → Set.clear，之後才進迴圈（size／get／update）",
                callOrder(methodFromJar(jar, cell, "ProcessIsoObject", "()V")).subList(0, 5)
                        .equals(List.of("java/util/Set.isEmpty", "java/util/ArrayList.removeAll", "java/util/Set.removeAll",
                                "java/util/Set.clear", "java/util/ArrayList.size")));
        List<String> callers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, cell, "addToProcessIsoObjectRemove", objDesc);
        failed += check("W75 呼叫點清冊：全 jar 對 addToProcessIsoObjectRemove 只有 IsoObject.removeFromWorld() 一處（實際 " + callers + "）",
                callers.equals(List.of(obj + ".removeFromWorld()V")));
        MethodNode vRemove = methodFromJar(jar, obj, "removeFromWorld", "()V");
        failed += check("W75 手術後：IsoObject.removeFromWorld() 的 addToProcessIsoObjectRemove 同形改道 IsoObjectRemoveDefer，其餘指令與 frames 保留；IsoObject 其餘方法不變",
                methodText(vRemove).replace("INVOKEVIRTUAL " + cell + ".addToProcessIsoObjectRemove " + objDesc,
                                "INVOKESTATIC " + defer + ".addToProcessIsoObjectRemove " + cellObjDesc)
                        .equals(methodText(method(distJava, obj, "removeFromWorld", "()V")))
                && classNodeFromJar(jar, obj).methods.stream()
                        .filter(m -> !(m.name + m.desc).equals("removeFromWorld()V"))
                        .allMatch(m -> {
                            try {
                                return methodText(m).equals(methodText(method(distJava, obj, m.name, m.desc)));
                            } catch (Exception e) {
                                return false;
                            }
                        }));
        MethodNode begin = method(distJava, defer, "beginPass", "(L" + cell + ";)V");
        List<String> beginOrder = callOrder(begin);
        failed += check("W75／W75-2 helper 契約：beginPass 先 drain 再 W73 beginPass；drain 各恰一次呼叫原版 addToProcessIsoObjectRemove／addToProcessIsoObject；"
                        + "兩個改道入口各恰一次呼叫原版（直通與溢位共用），移除入口在呼叫原版之前取消待加入",
                beginOrder.indexOf(defer + ".drain") >= 0
                && beginOrder.indexOf(defer + ".drain") < beginOrder.indexOf("zombie/mdc/IsoObjectUpdateGate.beginPass")
                && countExactCalls(method(distJava, defer, "drain", "()V"), Opcodes.INVOKEVIRTUAL, cell, "addToProcessIsoObjectRemove", objDesc) == 1
                && countExactCalls(method(distJava, defer, "drain", "()V"), Opcodes.INVOKEVIRTUAL, cell, "addToProcessIsoObject", objDesc) == 1
                && countExactCalls(method(distJava, defer, "addToProcessIsoObjectRemove", cellObjDesc), Opcodes.INVOKEVIRTUAL, cell,
                        "addToProcessIsoObjectRemove", objDesc) == 1
                && countExactCalls(method(distJava, defer, "addToProcessIsoObject", cellObjDesc), Opcodes.INVOKEVIRTUAL, cell,
                        "addToProcessIsoObject", objDesc) == 1
                && callOrder(method(distJava, defer, "addToProcessIsoObjectRemove", cellObjDesc)).indexOf(defer + ".cancel")
                        < callOrder(method(distJava, defer, "addToProcessIsoObjectRemove", cellObjDesc)).indexOf(cell + ".addToProcessIsoObjectRemove")
                && countExactCalls(method(distJava, defer, "beforeAdd", cellObjDesc), Opcodes.INVOKESTATIC, defer, "cancel", "(L" + cell + ";L" + obj + ";Z)V") == 1);
        failed += checkButcherHookAddDefer(jar, distJava);
        return failed;
    }

    /**
     * W75-2：IsoButcherHook 的 addToProcessIsoObject 排回主執行緒（docs/patches.md 2ck）。存在理由：IsoButcherHook 恰三個
     * invokevirtual IsoCell.addToProcessIsoObject（兩個建構子與 load），其中 &lt;init&gt;(IsoCell) 是 IsoObject 讀檔工廠（classID 40）
     * 呼叫的建構子；工廠在 IsoGridSquare.load 裡呼叫（LoadChunk 執行緒）。TIS 改動時紅＝重評。
     */
    static int checkButcherHookAddDefer(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String hook = "zombie/iso/IsoButcherHook";
        String cell = "zombie/iso/IsoCell";
        String obj = "zombie/iso/IsoObject";
        String defer = "zombie/mdc/IsoObjectRemoveDefer";
        String objDesc = "(L" + obj + ";)V";
        String[][] sites = {{"<init>", "(Lzombie/iso/IsoGridSquare;)V"}, {"<init>", "(L" + cell + ";)V"}, {"load", "(Ljava/nio/ByteBuffer;IZ)V"}};
        List<String> callers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, cell, "addToProcessIsoObject", objDesc);
        long hookCallers = callers.stream().filter(c -> c.startsWith(hook + ".")).count();
        failed += check("W75-2 vanilla 前提：IsoButcherHook 恰三個 addToProcessIsoObject 呼叫點（兩個建構子、load 的 GameClient.client 分支），"
                        + "全 jar 共 " + callers.size() + " 個",
                hookCallers == 3
                && callers.contains(hook + ".<init>(Lzombie/iso/IsoGridSquare;)V")
                && callers.contains(hook + ".<init>(L" + cell + ";)V")
                && callers.contains(hook + ".load(Ljava/nio/ByteBuffer;IZ)V"));
        MethodNode vCellCtor = methodFromJar(jar, hook, "<init>", "(L" + cell + ";)V");
        AbstractInsnNode ctorAdd = firstCall(vCellCtor, Opcodes.INVOKEVIRTUAL, cell, "addToProcessIsoObject", objDesc);
        failed += check("W75-2 vanilla 前提：<init>(IsoCell) 在 super(cell) 之後以 aload_1／aload_0 呼叫 addToProcessIsoObject（cell 為 null 時跳過）",
                ctorAdd != null && prevReal(ctorAdd) instanceof VarInsnNode a0 && a0.var == 0
                && prevReal(prevReal(ctorAdd)) instanceof VarInsnNode a1 && a1.var == 1
                && firstCallIndex(vCellCtor, Opcodes.INVOKESPECIAL, obj, "<init>", "(L" + cell + ";)V")
                        < firstCallIndex(vCellCtor, Opcodes.INVOKEVIRTUAL, cell, "addToProcessIsoObject", objDesc));
        int hookFactory = 0;
        for (MethodNode m : classNodeFromJar(jar, "zombie/iso/IsoObject$40").methods) {
            hookFactory += countExactCalls(m, Opcodes.INVOKESPECIAL, hook, "<init>", "(L" + cell + ";)V");
        }
        failed += check("W75-2 vanilla 前提：讀檔工廠 IsoObject$40 建構 IsoButcherHook(IsoCell)；IsoGridSquare.load 呼叫 factoryFromFileInput",
                hookFactory == 1
                && countExactCalls(methodFromJar(jar, "zombie/iso/IsoGridSquare", "load", "(Ljava/nio/ByteBuffer;IZ)V"), Opcodes.INVOKESTATIC, obj,
                        "factoryFromFileInput", "(L" + cell + ";Ljava/nio/ByteBuffer;)L" + obj + ";") >= 1);
        boolean same = true;
        for (String[] s : sites) {
            same &= methodText(methodFromJar(jar, hook, s[0], s[1]))
                    .replace("INVOKEVIRTUAL " + cell + ".addToProcessIsoObject " + objDesc,
                            "INVOKESTATIC " + defer + ".addToProcessIsoObject (L" + cell + ";L" + obj + ";)V")
                    .equals(methodText(method(distJava, hook, s[0], s[1])));
        }
        java.util.Set<String> targets = new java.util.HashSet<>();
        for (String[] s : sites) targets.add(s[0] + s[1]);
        boolean othersSame = classNodeFromJar(jar, hook).methods.stream().filter(m -> !targets.contains(m.name + m.desc)).allMatch(m -> {
            try {
                return methodText(m).equals(methodText(method(distJava, hook, m.name, m.desc)));
            } catch (Exception e) {
                return false;
            }
        });
        failed += check("W75-2 手術後：IsoButcherHook 三個方法除了 addToProcessIsoObject 同形改道 IsoObjectRemoveDefer，文字與 frames 不變；其餘方法不變",
                same && othersSame);
        return failed;
    }

    /**
     * W77 占用格：42.22.2 原版本體（去 debug 的 methodText SHA-256）。helper 照 parse 的參數順序取 ISBuildIsoEntity:new 的
     * objectInfo、nSprite（客戶端的 write 送出同一份），照 getFace／GetFaceIdForString 的 face 索引、getTileInfo 的 [z][x][y]
     * 與 FaceInfo 建構子的格陣列大小算最近占用格。變紅＝重驗 helper 的 face 取法（Lua 端 new 的參數順序、getFace、
     * getOccupiedTiles 不在 jar 裡，遊戲更新 SOP 另外對）。
     */
    static final String[][] BUILD_FOOTPRINT_LOCKED = {
            {"zombie/core/BuildAction", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "76bfce42a08860b13b787a4bce0875f6c81780cc1bda79980f383408d3af68ba"},
            {"zombie/core/BuildAction", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "8e41416f9c8f787971c5cdbdd15a74b1d7154667ea048f080d552ec83c239f6e"},
            {"zombie/entity/components/spriteconfig/SpriteConfigManager$ObjectInfo", "getFace",
                    "(I)Lzombie/entity/components/spriteconfig/SpriteConfigManager$FaceInfo;",
                    "6aa4ac450b09a00b40d1fc4cc158acabb36f6ac007f50e2c2ebab9e4b2f06b4c"},
            {"zombie/entity/components/spriteconfig/SpriteConfigManager", "GetFaceIdForString", "(Ljava/lang/String;)I",
                    "b4524b03f8c0aac22c421491a08b37748cfa81acec1cde65071c766be4acb40f"},
            {"zombie/entity/components/spriteconfig/SpriteConfigManager$FaceInfo", "getTileInfo",
                    "(III)Lzombie/entity/components/spriteconfig/SpriteConfigManager$TileInfo;",
                    "a863d23b4987fc98ed916489b34b0c0284baeb2df7b54090fc4b27c6de136aa6"},
            {"zombie/entity/components/spriteconfig/SpriteConfigManager$FaceInfo", "<init>", "(Ljava/lang/String;III)V",
                    "96ca845b6a97097e95c2bed89be5b3f1f76c8a44a6c9f11d9034dae7fde1bb72"},
    };

    /**
     * W76、W77、W79 伺服器端請求驗證（docs/patches.md 2cl、2cn）：掛點語境與上游指紋（任一項變了＝重驗或重評撤刀）、
     * 同形手術、helper 契約；W78（2cm）42.22.2 官方已修而退役，這裡釘退役依據。
     */
    static int checkActionValidation(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String ba = "zombie/core/BuildAction";
        String bag = "zombie/core/MdcBuildActionGuard";
        String luaCaller = "se/krka/kahlua/integration/LuaCaller";
        String pcDesc = "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)Lse/krka/kahlua/integration/LuaReturn;";
        String pcHelperDesc = "(L" + luaCaller + ";" + pcDesc.substring(1);
        String parseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        MethodNode vParse = methodFromJar(jar, ba, "parse", parseDesc);
        java.util.Set<String> baFields = new java.util.HashSet<>();
        for (org.objectweb.asm.tree.FieldNode f : classNodeFromJar(jar, ba).fields) baFields.add(f.name + f.desc);
        failed += check("W76/W77 上游指紋：BuildAction.parse 恰 1 個 LuaCaller.protectedCall 且在 getFunctionObject 之後，"
                        + "之後 getFirst()==null 時 item=null；x/y/z（F）、objectType 與 spriteName 欄位存在；isValid 的全 jar 呼叫點數仍為 0",
                countExactCalls(vParse, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc) == 1
                && firstCallIndex(vParse, Opcodes.INVOKESTATIC, "zombie/Lua/LuaManager", "getFunctionObject", "(Ljava/lang/String;)Ljava/lang/Object;")
                        < firstCallIndex(vParse, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc)
                && methodText(vParse).contains("INVOKEVIRTUAL se/krka/kahlua/integration/LuaReturn.getFirst ()Ljava/lang/Object;\n    IFNONNULL")
                && methodText(vParse).contains("ACONST_NULL\n    PUTFIELD " + ba + ".item : Lse/krka/kahlua/vm/KahluaTable;")
                && baFields.containsAll(java.util.List.of("xF", "yF", "zF", "objectTypeLjava/lang/String;", "spriteNameLjava/lang/String;"))
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, ba, "isValid", "()Z").isEmpty()
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, "zombie/network/packets/BuildActionPacket", "isValid", "()Z").isEmpty()
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, "zombie/core/Action", "isValid", "()Z").isEmpty());
        MethodNode pParse = method(distJava, ba, "parse", parseDesc);
        boolean baOthersSame = classNodeFromJar(jar, ba).methods.stream()
                .filter(m -> !(m.name.equals("parse") && m.desc.equals(parseDesc))).allMatch(m -> {
                    try {
                        return methodText(m).equals(methodText(method(distJava, ba, m.name, m.desc)));
                    } catch (Exception e) {
                        return false;
                    }
                });
        failed += check("W76/W77 手術後：頭部 aload_0／beginParse、唯一 protectedCall 同形改道 MdcBuildActionGuard，其餘指令與 frames 不變；"
                        + "BuildAction 其餘方法不變",
                headCallOk(pParse, bag, "beginParse", "(L" + ba + ";)V")
                && methodText(pParse).equals("    ALOAD 0\n    INVOKESTATIC " + bag + ".beginParse (L" + ba + ";)V\n"
                        + methodText(vParse).replace("INVOKEVIRTUAL " + luaCaller + ".protectedCall " + pcDesc,
                                "INVOKESTATIC " + bag + ".protectedCall " + pcHelperDesc))
                && baOthersSame);
        MethodNode gCall = method(distJava, bag, "protectedCall", pcHelperDesc);
        failed += check("W76/W77 helper 契約：protectedCall 委派原呼叫恰 2 處（無 parse 上下文＋檢查通過），catch 只有 RuntimeException",
                countExactCalls(gCall, Opcodes.INVOKEVIRTUAL, luaCaller, "protectedCall", pcDesc) == 2
                && gCall.tryCatchBlocks.stream().allMatch(t -> "java/lang/RuntimeException".equals(t.type)));
        failed += shaLocks(jar, "W77", BUILD_FOOTPRINT_LOCKED);

        // W78 退役依據（2026-11-10，42.22.2 官方已修）：原版 processServer 的 Request 分支在 action 不是 null 之後，
        // 比 action.rawget("character") 與 player.getPlayer()，不同（含 nil）就跳到與 action==null 同一個 Reject 分支，
        // 而且在 stopPlayerActions 之前。TIS 拿掉這個比較時本條紅＝復活 W78。bridge 不再碰 action。
        String probe = "zombie/core/MdcTimedActionProbe";
        String psDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String ntaPkt = "zombie/network/packets/NetTimedActionPacket";
        String connPlayer = "zombie/network/fields/character/ConnectionPlayer";
        MethodNode vNtaProcess = methodFromJar(jar, ntaPkt, "processServer", psDesc);
        JumpInsnNode nullJump = null;
        JumpInsnNode characterJump = null;
        for (AbstractInsnNode in : vNtaProcess.instructions) {
            if (nullJump == null && in.getOpcode() == Opcodes.IFNULL
                    && isField(prevReal(in), Opcodes.GETFIELD, ntaPkt, "action", "Lse/krka/kahlua/vm/KahluaTable;")) {
                nullJump = (JumpInsnNode) in;
            }
            AbstractInsnNode getPlayer = prevReal(in);
            if (characterJump == null && in.getOpcode() == Opcodes.IF_ACMPNE
                    && isCall(getPlayer, Opcodes.INVOKEVIRTUAL, connPlayer, "getPlayer", "()Lzombie/characters/IsoPlayer;")
                    && isField(prevReal(getPlayer), Opcodes.GETFIELD, ntaPkt, "player", "L" + connPlayer + ";")
                    && isCall(prevReal(prevReal(prevReal(getPlayer))), Opcodes.INVOKEINTERFACE, "se/krka/kahlua/vm/KahluaTable",
                            "rawget", "(Ljava/lang/Object;)Ljava/lang/Object;")
                    && prevReal(prevReal(prevReal(prevReal(getPlayer)))) instanceof LdcInsnNode ldc && "character".equals(ldc.cst)) {
                characterJump = (JumpInsnNode) in;
            }
        }
        AbstractInsnNode stopCall = firstCall(vNtaProcess, Opcodes.INVOKESTATIC, "zombie/core/ActionManager", "stopPlayerActions",
                "(Lzombie/characters/IsoPlayer;)V");
        failed += check("W78 退役依據：processServer 先判 action==null，再比 action.character == player.getPlayer()，"
                        + "不同就跳同一個 Reject 分支，都在 stopPlayerActions 之前",
                nullJump != null && characterJump != null && stopCall != null && nullJump.label == characterJump.label
                && vNtaProcess.instructions.indexOf(nullJump) < vNtaProcess.instructions.indexOf(characterJump)
                && vNtaProcess.instructions.indexOf(characterJump) < vNtaProcess.instructions.indexOf(stopCall));
        MethodNode bridge = method(distJava, probe, "processServer",
                "(Lzombie/network/packets/INetworkPacket;" + psDesc.substring(1));
        failed += check("W78 退役：bridge 不寫 NetTimedActionPacket.action、probe 不再有 checkExecutor",
                countExactFields(bridge, Opcodes.PUTFIELD, ntaPkt, "action", "Lse/krka/kahlua/vm/KahluaTable;") == 0
                && classNode(distJava, probe).methods.stream().noneMatch(m -> m.name.equals("checkExecutor")));

        // W79：receiveUpdateItemSprite 唯一 getGridSquare(III) 之後 null 就 return；頭部綁連線、改道 SpriteUpdateGuard。
        String gs = "zombie/network/GameServer";
        String sug = "zombie/mdc/SpriteUpdateGuard";
        String cell = "zombie/iso/IsoCell";
        String gsqDesc = "(III)Lzombie/iso/IsoGridSquare;";
        String recvDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V";
        MethodNode vRecv = methodFromJar(jar, gs, "receiveUpdateItemSprite", recvDesc);
        AbstractInsnNode gsq = firstCall(vRecv, Opcodes.INVOKEVIRTUAL, cell, "getGridSquare", gsqDesc);
        failed += check("W79 上游指紋：receiveUpdateItemSprite 恰 1 個 IsoCell.getGridSquare(III)，存起來後 null 就跳過；"
                        + "方法內沒有讀 UdpConnection.players",
                countExactCalls(vRecv, Opcodes.INVOKEVIRTUAL, cell, "getGridSquare", gsqDesc) == 1
                && gsq != null && nextReal(gsq) instanceof VarInsnNode st && st.getOpcode() == Opcodes.ASTORE
                && nextReal(nextReal(gsq)) instanceof VarInsnNode ld && ld.var == st.var
                && nextReal(nextReal(nextReal(gsq))) instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IFNULL
                && !methodText(vRecv).contains("UdpConnection.players"));
        MethodNode pRecv = method(distJava, gs, "receiveUpdateItemSprite", recvDesc);
        String vRecvText = methodText(vRecv).replace("INVOKEVIRTUAL " + cell + ".getGridSquare " + gsqDesc,
                "INVOKESTATIC " + sug + ".getGridSquare (L" + cell + ";III)Lzombie/iso/IsoGridSquare;");
        int recvHead = 0;   // Textifier 先印 TRYCATCHBLOCK 宣告，頭部插入的指令接在它們之後
        while (vRecvText.startsWith("    TRYCATCHBLOCK", recvHead)) recvHead = vRecvText.indexOf('\n', recvHead) + 1;
        failed += check("W79 手術後：頭部 aload_0／aload_1／begin、唯一 getGridSquare 同形改道 SpriteUpdateGuard，其餘指令與 frames 不變",
                headCallSlotsOk(pRecv, sug, "begin", "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;)V", 0, 1)
                && methodText(pRecv).equals(vRecvText.substring(0, recvHead)
                        + "    ALOAD 0\n    ALOAD 1\n    INVOKESTATIC " + sug
                        + ".begin (Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;)V\n"
                        + vRecvText.substring(recvHead)));
        failed += check("W79 helper 契約：getGridSquare 恰一次呼叫原版 IsoCell.getGridSquare(III)",
                countExactCalls(method(distJava, sug, "getGridSquare", "(L" + cell + ";III)Lzombie/iso/IsoGridSquare;"),
                        Opcodes.INVOKEVIRTUAL, cell, "getGridSquare", gsqDesc) == 1);
        // W79 內容檢查的前提：wire 欄位順序（送出端與接收端）與字串格式（getUTF）、getGridSquare 在 6 個欄位讀完、附加圖數量之前；
        // 合法送出點只有這幾個圍籬方法，且新圖都取自反射讀的四張表；表是單例的 final 欄位、Reset 只 clear。任一項變紅＝重驗放行規則。
        String w79Broken = "zombie/iso/BrokenFences";
        String w79Bent = "zombie/iso/BentFences";
        String w79Obj = "zombie/iso/IsoObject";
        String w79Kt = "(Lse/krka/kahlua/j2se/KahluaTableImpl;)V";
        failed += shaLocks(jar, "W79", new String[][]{
                {gs, "receiveUpdateItemSprite", recvDesc, "186dfeec470086cd1696e9c6595cee040eff1cdadd01f61c0dc58f326d5a6d0b"},
                {w79Obj, "transmitUpdatedSpriteToServer", "()V", "579a86b8539813e5334f6bacbfeff282f12f2c2557619e66aeffb8977800a2e2"},
                {w79Obj, "transmitUpdatedSprite", "()V", "52a81d4cc681a65539be6f684b737e42e256aa21fb1f9faa7ad5fcd493e829d9"},
                {"zombie/iso/sprite/IsoSpriteManager", "getSprite", "(I)Lzombie/iso/sprite/IsoSprite;",
                        "b224efb3e6e99ffbdcde2e363c6a70d496cdf75f9112568843db9e80d152d7a9"},
                {"zombie/core/network/ByteBufferReader", "getUTF", "()Ljava/lang/String;",
                        "3aad5491260227f7ae28b27e314ec3a5fdd05842298bcfe8d3c17ed7bc92fb9e"},
                {w79Broken, "updateSprite", "(L" + w79Obj + ";ZZ)V", "861289b9564752306d8cfc748baf26186f8e940658ca4a1a226098c00eebd986"},
                {w79Broken, "addBrokenTiles", w79Kt, "2ba25488d5de7054c47b5843b9c95efd98aebaf8c79dd369b97f23b0a5b67d97"},
                {w79Broken, "Reset", "()V", "bb302eaae7a21032732935c76dc2f5d77a36a19627d6d05c4e800d93169aa89e"},
                // smash 規則的「舊圖是哪個物件」由這兩個方法決定
                {w79Broken, "getBreakableObject", "(Lzombie/iso/IsoGridSquare;Z)L" + w79Obj + ";",
                        "13f096d9f5de8b3e684e901c0d3e2222c6b528abba85831cf5c9bc7c7123d8dc"},
                {w79Bent, "getObjectForEntry", "(Lzombie/iso/IsoGridSquare;Ljava/util/ArrayList;I)L" + w79Obj + ";",
                        "289145060aa5a81aa790205c56b6880cf7efff7127f359a551f5cdd47cc074c7"},
                {w79Bent, "smashFence", "(L" + w79Obj + ";Lzombie/iso/IsoDirections;I)V",
                        "482877dae8c30341208e30aa30913d197d59f25452de62b5a7cb66d9d6cd46a9"},
                {w79Bent, "swapTiles", "(L" + w79Obj + ";Lzombie/iso/IsoDirections;ZI)V",
                        "704966b1a084e009f77f5b68025e479aac56f92bfd2c3b4a63e6c491cef61655"},
                {w79Bent, "splitCorner", "(L" + w79Obj + ";Lzombie/iso/IsoGridSquare;Lzombie/iso/BentFences$Entry;)V",
                        "5d86f6c562602fb5b46706661ce3ba727a1f1ac2236ff4a3f543504549100982"},
                {w79Bent, "resetFence", "(L" + w79Obj + ";)V", "34b80775e5729456d12b066ea2235e9ba68fa3f33d9b9b3f548ffd3071ef4f23"},
                {w79Bent, "addFenceTiles", "(I" + w79Kt.substring(1), "5bafc604d8fe2824a85fb9724f15faf71dd30e587e358350124097b3735d0230"},
                {w79Bent, "Reset", "()V", "75d78ffaeb94758cc7105809a3df19fe44b822266b5e31621a724251c00819ef"},
                {w79Bent + "$Entry", "isNorth", "()Z", "22a26ab4b4d8bc493c77b3e170e7f3b913fc4bab15b8fa807cc11606aa3557a9"},
        });
        JarIndex w79Idx = JarIndex.load(jar);
        Map<String, Integer> w79Senders = w79SenderCensus(w79Idx);
        String w79Sent = "→transmitUpdatedSprite";
        Map<String, Integer> w79SendersWant = Map.of(
                w79Bent + ".resetFence(L" + w79Obj + ";)V" + w79Sent, 1,
                w79Bent + ".smashFence(L" + w79Obj + ";Lzombie/iso/IsoDirections;I)V" + w79Sent, 1,
                w79Bent + ".splitCorner(L" + w79Obj + ";Lzombie/iso/IsoGridSquare;L" + w79Bent + "$Entry;)V" + w79Sent, 1,
                w79Bent + ".swapTiles(L" + w79Obj + ";Lzombie/iso/IsoDirections;ZI)V" + w79Sent, 1,
                w79Broken + ".updateSprite(L" + w79Obj + ";ZZ)V" + w79Sent, 1,
                "zombie/iso/IsoGridSquare.damageSpriteSheetRopeFromBottom()V" + w79Sent, 1,
                w79Obj + ".transmitUpdatedSprite()V→transmitUpdatedSpriteToServer", 1);
        failed += check("W79 vanilla 前提：jar 內送出換圖的 Java 呼叫點（owner 往上解析到 IsoObject 的 transmitUpdatedSprite／ToServer，"
                        + "任何 invoke 形式與方法參考）恰是 5 個圍籬方法＋伺服器的樹枝繩＋transmitUpdatedSprite 本身、各自次數不變（多了＝新的合法來源，先重驗放行規則）",
                w79Senders.equals(w79SendersWant));
        if (!w79Senders.equals(w79SendersWant)) {
            System.out.println("  實際：" + w79Senders);
        }
        Set<String> w79Subs = new HashSet<>();
        java.util.ArrayDeque<String> w79Todo = new java.util.ArrayDeque<>(w79Idx.subtypes().getOrDefault(w79Obj, List.of()));
        while (!w79Todo.isEmpty()) {
            String sub = w79Todo.poll();
            if (w79Subs.add(sub)) {
                w79Todo.addAll(w79Idx.subtypes().getOrDefault(sub, List.of()));
            }
        }
        List<String> w79Overrides = new ArrayList<>();
        java.util.TreeSet<String> w79Writers = new java.util.TreeSet<>();
        for (ClassNode cn : w79Idx.classes().values()) {
            for (MethodNode m : cn.methods) {
                if (w79Subs.contains(cn.name) && m.desc.equals("()V")
                        && (m.name.equals("transmitUpdatedSprite") || m.name.equals("transmitUpdatedSpriteToServer"))) {
                    w79Overrides.add(cn.name + "." + m.name);
                }
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC
                            && f.owner.equals("zombie/network/PacketTypes$PacketType") && f.name.equals("UpdateItemSprite")) {
                        w79Writers.add(cn.name + "." + m.name + m.desc);
                    }
                }
            }
        }
        java.util.TreeSet<String> w79WritersWant = new java.util.TreeSet<>(List.of(
                w79Obj + ".transmitUpdatedSpriteToClients(Lzombie/core/raknet/UdpConnection;)V",
                w79Obj + ".transmitUpdatedSpriteToServer()V",
                "zombie/network/PacketTypes$PacketType.$values()[Lzombie/network/PacketTypes$PacketType;"));
        failed += check("W79 vanilla 前提：IsoObject 的子類別（" + w79Subs.size() + " 個）沒有覆寫 transmitUpdatedSprite／ToServer，"
                        + "直接讀 PacketType.UpdateItemSprite 的方法恰是這幾個（多了＝不經 IsoObject 的新送出點）",
                w79Subs.size() > 10 && w79Overrides.isEmpty() && w79Writers.equals(w79WritersWant));
        if (!w79Overrides.isEmpty() || !w79Writers.equals(w79WritersWant)) {
            System.out.println("  覆寫：" + w79Overrides + " 讀封包類型：" + w79Writers);
        }
        String w79Thump = "zombie/iso/objects/IsoThumpable";
        ClassNode w79Probe = classNodeFromJar(jar, w79Thump);
        MethodNode w79ProbeM = new MethodNode(Opcodes.ACC_PUBLIC, "mdcCensusProbe", "()V", null, null);
        w79ProbeM.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        w79ProbeM.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, w79Thump, "transmitUpdatedSprite", "()V", false));
        w79ProbeM.instructions.add(new InvokeDynamicInsnNode("run", "(L" + w79Thump + ";)Ljava/lang/Runnable;",
                new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;"
                                + "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false),
                org.objectweb.asm.Type.getType("()V"),
                new Handle(Opcodes.H_INVOKEVIRTUAL, w79Thump, "transmitUpdatedSprite", "()V", false),
                org.objectweb.asm.Type.getType("()V")));
        w79ProbeM.instructions.add(new InsnNode(Opcodes.RETURN));
        w79Probe.methods.add(w79ProbeM);
        Map<String, ClassNode> w79Mutated = new HashMap<>(w79Idx.classes());
        w79Mutated.put(w79Thump, w79Probe);
        Map<String, Integer> w79ProbeCensus = w79SenderCensus(new JarIndex(w79Mutated, w79Idx.subtypes()));
        failed += check("W79 送出點普查負對照：子類別型別的變數呼叫 transmitUpdatedSprite（owner＝IsoThumpable）、方法參考 IsoThumpable::transmitUpdatedSprite 都數得到",
                w79ProbeCensus.containsKey(w79Thump + ".mdcCensusProbe()V→transmitUpdatedSprite")
                && w79ProbeCensus.containsKey(w79Thump + ".mdcCensusProbe()V→ref:transmitUpdatedSprite"));
        ClassNode w79BrokenNode = classNodeFromJar(jar, w79Broken);
        ClassNode w79TileNode = classNodeFromJar(jar, w79Broken + "$Tile");
        ClassNode w79BentNode = classNodeFromJar(jar, w79Bent);
        ClassNode w79EntryNode = classNodeFromJar(jar, w79Bent + "$Entry");
        failed += check("W79 反射欄位：BrokenFences.allMap（final THashMap）、Tile.self／left／right（ArrayList）、"
                        + "BentFences.fenceMap（final HashMap）、Entry.stages（HashMap）、Entry.dir（IsoDirections）都在；兩個單例是 static final（快取的表參考不會換掉）",
                finalField(w79BrokenNode, "allMap", "Lgnu/trove/map/hash/THashMap;")
                && hasField(w79TileNode, "self", "Ljava/util/ArrayList;") && hasField(w79TileNode, "left", "Ljava/util/ArrayList;")
                && hasField(w79TileNode, "right", "Ljava/util/ArrayList;")
                && finalField(w79BentNode, "fenceMap", "Ljava/util/HashMap;")
                && hasField(w79EntryNode, "stages", "Ljava/util/HashMap;")
                && hasField(w79EntryNode, "dir", "Lzombie/iso/IsoDirections;")
                && staticFinalField(w79BrokenNode, "instance", "L" + w79Broken + ";")
                && staticFinalField(w79BentNode, "instance", "L" + w79Bent + ";"));
        // 判定的 catch 多一個 ReflectiveOperationException（反射讀表）：只放行 <clinit> 與 contentAllowed 這兩處，其餘照 W92–W95 型別鎖
        String w79Clinit = " " + sug + ".<clinit> catch=java/lang/ReflectiveOperationException";
        String w79Judge = " " + sug + ".contentAllowed catch=java/lang/ReflectiveOperationException";
        ClassNode w79Guard = classNode(distJava, sug);
        String w79Log = logHandlerViolations(w79Guard);
        failed += check("W79 helper 契約：每個 DebugLog.log 都在 try 內、handler 恰為 RuntimeException＋LinkageError；"
                        + "ReflectiveOperationException 只在載表與判定兩處" + w79Log,
                w79Log.contains(w79Clinit) && w79Log.contains(w79Judge) && w79Log.replace(w79Clinit, "").replace(w79Judge, "").isEmpty());
        ClassNode w79Widened = classNode(distJava, sug);
        ClassNode w79Unguarded = classNode(distJava, sug);
        MethodNode w79Report = w79Widened.methods.stream().filter(m -> m.name.equals("reportContent")).findFirst().orElse(null);
        MethodNode w79Announce = declaredMethod(w79Unguarded, "announce", "()V");
        boolean w79Mutable = w79Report != null && !w79Report.tryCatchBlocks.isEmpty() && w79Announce != null
                && !w79Announce.tryCatchBlocks.isEmpty();
        if (w79Mutable) {
            w79Report.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            w79Announce.tryCatchBlocks.clear();
        }
        failed += check("W79 例外型別鎖負對照：reportContent 的 catch 放寬成 Throwable、announce 的 log 拿掉 try 都會紅",
                w79Mutable && !logHandlerViolations(w79Widened).replace(w79Clinit, "").replace(w79Judge, "").isEmpty()
                && !logHandlerViolations(w79Unguarded).replace(w79Clinit, "").replace(w79Judge, "").isEmpty());
        return failed;
    }

    static boolean staticFinalField(ClassNode cn, String name, String desc) {
        int both = Opcodes.ACC_STATIC | Opcodes.ACC_FINAL;
        return cn.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc) && (f.access & both) == both);
    }

    /** W79 送出換圖的呼叫點：任何 invoke 形式與 invokedynamic 的方法參考（鍵多 ref:），owner 往上解析到 IsoObject 宣告的
     *  transmitUpdatedSprite／ToServer，「類別.方法描述→被呼叫者」＝次數。 */
    static Map<String, Integer> w79SenderCensus(JarIndex idx) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (ClassNode cn : idx.classes().values()) {
            for (MethodNode m : cn.methods) {
                String at = cn.name + "." + m.name + m.desc + "→";
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof MethodInsnNode mi) {
                        w79Sender(idx, out, at, mi.owner, mi.name, mi.desc);
                    } else if (in instanceof InvokeDynamicInsnNode indy) {
                        for (Object arg : indy.bsmArgs) {
                            if (arg instanceof Handle h) {
                                w79Sender(idx, out, at + "ref:", h.getOwner(), h.getName(), h.getDesc());
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static void w79Sender(JarIndex idx, Map<String, Integer> out, String at, String owner, String name, String desc) {
        if (desc.equals("()V") && (name.equals("transmitUpdatedSprite") || name.equals("transmitUpdatedSpriteToServer"))
                && "zombie/iso/IsoObject".equals(idx.declaringClass(owner, name, desc))) {
            out.merge(at + name, 1, Integer::sum);
        }
    }

    /**
     * W80 回收的殭屍物件清掉上一輪的網路擁有者（docs/patches.md 2co）：存在理由（原版回收路徑不清擁有者；任一項變紅＝官方
     * 可能已修，先重估撤刀，不改斷言）、掛點語境、同形手術、helper 契約。
     */
    static int checkZombieReuseOwner(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String vzm = "zombie/VirtualZombieManager";
        String zombie = "zombie/characters/IsoZombie";
        String helper = "zombie/mdc/ZombieReuseOwner";
        String reuseDesc = "(L" + zombie + ";)V";
        MethodNode vReuse = methodFromJar(jar, vzm, "reuseZombie", reuseDesc);
        AbstractInsnNode reset = firstCall(vReuse, Opcodes.INVOKEVIRTUAL, zombie, "resetForReuse", "()V");
        AbstractInsnNode a0 = reset == null ? null : nextReal(reset);
        AbstractInsnNode a1 = a0 == null ? null : nextReal(a0);
        AbstractInsnNode add = a1 == null ? null : nextReal(a1);
        failed += check("W80 掛點：reuseZombie 恰 1 個 IsoZombie.resetForReuse()（前 aload_1，後 aload_0/aload_1/addToReusable）；"
                        + "全 jar 只有這一個 resetForReuse 呼叫點",
                countExactCalls(vReuse, Opcodes.INVOKEVIRTUAL, zombie, "resetForReuse", "()V") == 1
                && prevRealOrNull(reset) instanceof VarInsnNode r && r.getOpcode() == Opcodes.ALOAD && r.var == 1
                && a0 instanceof VarInsnNode l0 && l0.getOpcode() == Opcodes.ALOAD && l0.var == 0
                && a1 instanceof VarInsnNode l1 && l1.getOpcode() == Opcodes.ALOAD && l1.var == 1
                && add instanceof MethodInsnNode ad && ad.owner.equals(vzm) && ad.name.equals("addToReusable") && ad.desc.equals(reuseDesc)
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, zombie, "resetForReuse", "()V")
                        .equals(List.of(vzm + ".reuseZombie" + reuseDesc)));
        String nzc = "zombie/characters/component/NetworkZombieComponent";
        MethodNode vReset = methodFromJar(jar, zombie, "resetForReuse", "()V");
        MethodNode vCreate = methodFromJar(jar, vzm, "createZombieOutsideWorld", "(Lzombie/iso/IsoDirections;ZI)L" + zombie + ";");
        failed += check("W80 存在理由：原版 resetForReuse 與 createZombieOutsideWorld 都不呼叫 setOwner／setOwnerPlayer、不碰 NetworkZombieComponent",
                countCalls(vReset, zombie, "setOwner") + countCalls(vReset, zombie, "setOwnerPlayer") == 0
                && countCalls(vCreate, zombie, "setOwner") + countCalls(vCreate, zombie, "setOwnerPlayer") == 0
                && countCallsToOwner(vReset, nzc) + countCallsToOwner(vCreate, nzc) == 0
                && !methodText(vReset).contains(nzc) && !methodText(vCreate).contains(nzc));
        // 死掉的殭屍會帶著擁有者進池的上游前提：moveZombie 已死分支第一個 setOwner 只在 OnGround 時跑到，removeFromWorld 不直接清
        String nzm = "zombie/popman/NetworkZombieManager";
        MethodNode vMove = methodFromJar(jar, nzm, "moveZombie", "(L" + zombie + ";Lzombie/core/raknet/UdpConnection;Lzombie/characters/IsoPlayer;)V");
        AbstractInsnNode firstSetOwner = firstCall(vMove, Opcodes.INVOKEVIRTUAL, zombie, "setOwner", "(Lzombie/core/raknet/UdpConnection;)V");
        boolean onGroundGate = false;
        for (AbstractInsnNode in = firstSetOwner; in != null; in = in.getPrevious()) {
            if (in instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IF_ACMPNE
                    && prevReal(j) instanceof FieldInsnNode rs && rs.name.equals("realState")
                    && prevReal(prevReal(prevReal(j))) instanceof FieldInsnNode og && og.getOpcode() == Opcodes.GETSTATIC
                    && og.name.equals("OnGround")
                    && vMove.instructions.indexOf(j.label) > vMove.instructions.indexOf(firstSetOwner)) {
                onGroundGate = true;
                break;
            }
        }
        MethodNode vRemove = methodFromJar(jar, zombie, "removeFromWorld", "()V");
        failed += check("W80 存在理由：moveZombie 開頭是 isDead 分支、其第一個 setOwner 只在 realState==OnGround 時執行，全方法恰 3 個 setOwner"
                        + "（已死 OnGround、活著改歸、活著清空；多一個＝官方可能補清了，先重估撤刀）；IsoZombie.removeFromWorld 只經 moveZombie 處理擁有者、不直接 setOwner／setOwnerPlayer",
                firstCallIndex(vMove, Opcodes.INVOKEVIRTUAL, zombie, "isDead", "()Z") == 2 && firstSetOwner != null && onGroundGate
                && countCalls(vMove, zombie, "setOwner") == 3
                && countCalls(vRemove, zombie, "setOwner") + countCalls(vRemove, zombie, "setOwnerPlayer") == 0
                && countCalls(vRemove, nzm, "moveZombie") == 1);
        MethodNode pReuse = method(distJava, vzm, "reuseZombie", reuseDesc);
        boolean vzmOthersSame = classNodeFromJar(jar, vzm).methods.stream()
                .filter(m -> !(m.name.equals("reuseZombie") && m.desc.equals(reuseDesc))).allMatch(m -> {
                    try {
                        return methodText(m).equals(methodText(method(distJava, vzm, m.name, m.desc)));
                    } catch (Exception e) {
                        return false;
                    }
                });
        failed += check("W80 手術後：reuseZombie 唯一 resetForReuse 同形改道 ZombieReuseOwner，其餘指令與 frames 不變；VirtualZombieManager 其餘方法不變",
                methodText(pReuse).equals(methodText(vReuse).replace("INVOKEVIRTUAL " + zombie + ".resetForReuse ()V",
                        "INVOKESTATIC " + helper + ".resetForReuse (L" + zombie + ";)V"))
                && vzmOthersSame);
        MethodNode h = method(distJava, helper, "resetForReuse", reuseDesc);
        String setOwnerDesc = "(Lzombie/core/raknet/UdpConnection;)V";
        String setPlayerDesc = "(Lzombie/characters/IsoPlayer;)V";
        AbstractInsnNode resetCall = firstCall(h, Opcodes.INVOKEVIRTUAL, zombie, "resetForReuse", "()V");
        AbstractInsnNode setOwner = firstCall(h, Opcodes.INVOKEVIRTUAL, zombie, "setOwner", setOwnerDesc);
        AbstractInsnNode setPlayer = firstCall(h, Opcodes.INVOKEVIRTUAL, zombie, "setOwnerPlayer", setPlayerDesc);
        boolean resetOutsideTry = resetCall != null && h.tryCatchBlocks.stream().noneMatch(t ->
                h.instructions.indexOf(t.start) <= h.instructions.indexOf(resetCall)
                        && h.instructions.indexOf(resetCall) < h.instructions.indexOf(t.end));
        AbstractInsnNode recheck = firstCall(h, Opcodes.INVOKEVIRTUAL, nzm, "recheck", "(Lzombie/network/IConnection;)V");
        // recheck 的引數必須是清欄位前存進區域變數的舊擁有者（清完再 getOwner() 會是 null，清單不動）。
        // 只看存入到 recheck 之間沒被改寫：javac 會讓 catch 的例外變數重用同一個 slot。
        AbstractInsnNode getOwnerCall = firstCall(h, Opcodes.INVOKEVIRTUAL, zombie, "getOwner", "()Lzombie/core/raknet/UdpConnection;");
        AbstractInsnNode ownerStore = getOwnerCall == null ? null : nextReal(getOwnerCall);
        int ownerSlot = ownerStore instanceof VarInsnNode saved && saved.getOpcode() == Opcodes.ASTORE ? saved.var : -1;
        boolean ownerKept = ownerSlot >= 0 && recheck != null
                && h.instructions.indexOf(ownerStore) < h.instructions.indexOf(recheck);
        for (AbstractInsnNode in = ownerKept ? ownerStore.getNext() : null; in != null && in != recheck; in = in.getNext()) {
            if (in instanceof VarInsnNode v && v.getOpcode() == Opcodes.ASTORE && v.var == ownerSlot) {
                ownerKept = false;
            }
        }
        boolean recheckOldOwner = ownerKept
                && prevReal(recheck) instanceof VarInsnNode arg && arg.getOpcode() == Opcodes.ALOAD && arg.var == ownerSlot
                && setOwner != null && h.instructions.indexOf(getOwnerCall) < h.instructions.indexOf(setOwner);
        failed += check("W80 helper 契約：恰一次呼叫原版 resetForReuse（在任何 try 之外，例外原樣上拋），之後 setOwner(null)、setOwnerPlayer(null) 各一次，"
                        + "再以清欄位前存下的舊擁有者 recheck 一次（在 try 內）；catch 只有 RuntimeException",
                countExactCalls(h, Opcodes.INVOKEVIRTUAL, zombie, "resetForReuse", "()V") == 1
                && countCalls(h, zombie, "setOwner") == 1 && countCalls(h, zombie, "setOwnerPlayer") == 1
                && countCalls(h, nzm, "recheck") == 1
                && setOwner != null && setPlayer != null && recheck != null && resetOutsideTry && recheckOldOwner
                && callsInsideTryRange(h, Opcodes.INVOKEVIRTUAL, nzm, "recheck", "(Lzombie/network/IConnection;)V") == 1
                && h.instructions.indexOf(resetCall) < h.instructions.indexOf(setOwner)
                && h.instructions.indexOf(setOwner) < h.instructions.indexOf(setPlayer)
                && h.instructions.indexOf(setPlayer) < h.instructions.indexOf(recheck)
                && prevReal(setOwner).getOpcode() == Opcodes.ACONST_NULL
                && prevReal(setPlayer).getOpcode() == Opcodes.ACONST_NULL
                && h.tryCatchBlocks.stream().allMatch(t -> "java/lang/RuntimeException".equals(t.type)));
        return failed;
    }

    /**
     * W102：42.22.2 原版本體（去 debug 的 methodText SHA-256）。begin 靠 processModData「wipe 後逐鍵照封包那份寫回」的語意，
     * 也靠 parse 把封包的 modData 讀進新建的表、不碰伺服器那件物品的 modData（processServer 開頭伺服器那份還是原值）。
     */
    static final String[][] ITEM_MODDATA_LOCKED = {
            {"zombie/network/packets/SyncItemFieldsPacket", "processModData", "()V",
                    "4f40732f55084263be5452dd12f9893cc0675c771bced066738a665af289704e"},
            {"zombie/network/packets/SyncItemFieldsPacket", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "14052c9065c6265a0fa6c9112fe4bd46efc54e36de39e305be7ebe00659d1ed2"},
    };

    /**
     * W102 物品資料同步驗證：存在理由（processServer 把封包的 modData 整份套到伺服器物品、之後才轉發，轉發的 write 讀同一份表；
     * 變紅＝官方行為變了，先重估撤刀，不改斷言）、頭部 headCall、helper 契約。
     */
    static int checkItemModDataGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String pkt = "zombie/network/packets/SyncItemFieldsPacket";
        String guard = "zombie/network/packets/MdcItemModDataGuard";
        String serverDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String beginDesc = "(L" + pkt + ";Lzombie/core/raknet/UdpConnection;)V";
        String modGet = "GETFIELD " + pkt + ".moddata : Lse/krka/kahlua/vm/KahluaTable;";
        String vText = methodText(methodFromJar(jar, pkt, "processServer", serverDesc));
        int applyAt = vText.indexOf(pkt + ".processModData ()V");
        failed += check("W102 上游指紋：processServer 恰呼叫 processModData 1 次、在 sendToRelativeClients 之前；"
                        + "轉發用的 write 讀封包的 moddata",
                applyAt >= 0 && applyAt == vText.lastIndexOf(pkt + ".processModData ()V")
                && applyAt < vText.indexOf(pkt + ".sendToRelativeClients ")
                && methodText(methodFromJar(jar, pkt, "write", "(Lzombie/core/network/ByteBufferWriter;)V")).contains(modGet));
        failed += shaLocks(jar, "W102", ITEM_MODDATA_LOCKED);
        MethodNode pServer = method(distJava, pkt, "processServer", serverDesc);
        String entry = "zombie/network/packets/MdcItemStatsGuard";
        String sendRel = "INVOKEVIRTUAL " + pkt + ".sendToRelativeClients (Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V";
        String fwdCall = "INVOKESTATIC zombie/network/packets/MdcClothingStateGuard.forward (L" + pkt + ";Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V";
        String expectedServer = "    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + entry + ".fieldsBegin " + beginDesc + "\n"
                + vText.replace(insnLine(sendRel), insnLine(fwdCall));
        failed += check("W102 手術後：processServer 頭部 aload_0／aload_2／W112 的 MdcItemStatsGuard.fieldsBegin（它第一行呼叫 begin，見 W112 契約）、"
                        + "W115 的 sendToRelativeClients 改道 forward，其餘指令與 frames 不變；SyncItemFieldsPacket 除 processServer、parse（W112）、"
                        + "setAlreadyReadPagesForCharacter（W114）、processClothing（W115）外其餘方法不變",
                headCallSlotsOk(pServer, entry, "fieldsBegin", beginDesc, 0, 2)
                && methodText(pServer).equals(expectedServer)
                && otherMethodsSame(jar, distJava, pkt, "processServer", serverDesc,
                        "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                        "setAlreadyReadPagesForCharacter", "(Lzombie/inventory/InventoryItem;)V",
                        "processClothing", "(Lzombie/inventory/InventoryItem;)V"));
        ClassNode g = classNode(distJava, guard);
        String bad = teleportHandlerViolations(g);
        failed += check("W102 helper 契約：catch 只有 RuntimeException／LinkageError／ReflectiveOperationException（沒有 Throwable、Error、catch-all），"
                        + "每個 DebugLog.log 都在含 RuntimeException＋LinkageError 的 try 內；begin 失敗時把封包的 moddata 設成 null" + bad,
                bad.isEmpty() && !declaredMethod(g, "begin", beginDesc).tryCatchBlocks.isEmpty()
                && methodText(declaredMethod(g, "begin", beginDesc)).contains("ACONST_NULL\n    PUTFIELD " + pkt + ".moddata"));
        ClassNode widened = classNode(distJava, guard);
        ClassNode unguarded = classNode(distJava, guard);
        MethodNode wReport = widened.methods.stream().filter(m -> m.name.equals("report")).findFirst().orElse(null);
        MethodNode uAnnounce = declaredMethod(unguarded, "announce", "()V");
        boolean mutable = wReport != null && !wReport.tryCatchBlocks.isEmpty() && uAnnounce != null && !uAnnounce.tryCatchBlocks.isEmpty();
        if (mutable) {
            wReport.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            uAnnounce.tryCatchBlocks.clear();
        }
        failed += check("W102 例外型別鎖負對照：report 的 catch 放寬成 Throwable、announce 的 log 拿掉 try 都會紅",
                mutable && !teleportHandlerViolations(widened).isEmpty() && !teleportHandlerViolations(unguarded).isEmpty());
        return failed;
    }

    /**
     * W112：42.22.2 原版本體（去 debug 的 methodText SHA-256）。helper 靠 applyItemStats 的套用語意（condition、usedDelta 的
     * {@code (int)(getMaxUses()×usedDelta)} 換算、液體 setCapacity＋copyFluidsFrom、isFood 控制食物段、溫度與潮濕）、ItemStats
     * 的 parse／write 由同一組旗標控制（isFood、isFluidContainer=false 時轉發不帶那一段）、送出端 setData 把電量編成 uses×useDelta
     *（getCurrentUsesFloat）、SyncItemFields 的 parse（液體 load 的位置）與套用欄位、SyncItemActivated 的套用欄位、ContainerID.findObject
     * 把 PlayerInventory／InventoryContainer 解析成送出者自己的背包（「自己身上」的依據）、FluidContainer 的 load／adjustAmount／
     * copyFluidsFrom／setCapacity、getMaxUses、getUseDelta（helper 用它反算送出端的格數）與 setCurrentUses（基底與 DrainableComboItem 的覆寫）、
     * getDisplayName／isCustomName（食物名稱沒帶自訂旗標時換成伺服器這兩個值；setData 送的也是它們）、口渴／壓力／不開心／無聊的
     * …Unmodified() 與 setter（setData 改送底值，靠收到的一方原樣存成底值）。
     */
    static final String[][] ITEM_STATS_LOCKED = {
            {"zombie/network/packets/ItemStatsPacket", "applyItemStats", "(Lzombie/inventory/InventoryItem;)V",
                    "a1e1903728b3d9101ba954a60d6d1eed9e1183b277e775f75140dc01922ae7e0"},
            {"zombie/network/packets/ItemStatsPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "3d72adbb6ef79ab6b3ba711e3de3cd15a3ec9c6bf68b08f6033eab935a818335"},
            {"zombie/network/packets/ItemStatsPacket", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "674bbe006a243baab7899cedc0eea9f3f67bbe154b57246737fccb6ad8ffa983"},
            {"zombie/network/packets/ItemStatsPacket", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "491bf242bf7e18fa2d44a947fb924be5c3a3b773c0310af5ae480bcca245fe0b"},
            {"zombie/network/packets/SyncItemFieldsPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "9836b6f09a387163a24670d11cd37ed410b3c0fc0e00970a17dc0a7709c433a4"},
            {"zombie/network/packets/SyncItemActivatedPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "0d92f978ccfa9ca3ccf310b7fa80bab0207c68ebf57082de3ad24bc0bb7ec2b9"},
            {"zombie/entity/components/fluids/FluidContainer", "load", "(Ljava/nio/ByteBuffer;I)V",
                    "2f3f8dd324521899ff47683d55c2b388a7d6f4985f1547b83e40f8c5ff0f3104"},
            {"zombie/entity/components/fluids/FluidContainer", "adjustAmount", "(F)V",
                    "71e7780b00ab2641047cb3a0d44028bbacd372c1e5b8328976ea3a6e62d070b2"},
            {"zombie/entity/components/fluids/FluidContainer", "copyFluidsFrom", "(Lzombie/entity/components/fluids/FluidContainer;)V",
                    "729c5f0df7bbdc91338b71e0406cc709388d1149db1cbe9d063e72cc0422f2ad"},
            {"zombie/entity/components/fluids/FluidContainer", "setCapacity", "(F)V",
                    "e4da120e225343c807ec8a998fca15217794f249188f9df97daeac61d9b3fd3d"},
            {"zombie/inventory/types/DrainableComboItem", "getMaxUses", "()I",
                    "f103ba658bb06f10daaa76e5783736d8758c0bbcfd95507ab281b66a00d1e4a9"},
            {"zombie/inventory/types/DrainableComboItem", "getUseDelta", "()F",
                    "21a0f12530e8866401b558b447568ebabf5a04edc4736706b86003fe4c6ff266"},
            {"zombie/inventory/InventoryItem", "setCurrentUses", "(I)V",
                    "fdb1da5645a3cf53c470c636cf27790b135780229ef4330c6d00c053873bf864"},
            {"zombie/inventory/types/DrainableComboItem", "setCurrentUses", "(I)V",
                    "930ecd53ae8d07bce626eea07057bee96fe2975cf321cd4d5331268292213ee3"},
            {"zombie/inventory/types/DrainableComboItem", "getCurrentUsesFloat", "()F",
                    "adff96d5021b289234f9d2eaf069d3270ac02f3a8b330a0133313995761c60b9"},
            {"zombie/network/packets/ItemStatsPacket", "setData", "([Ljava/lang/Object;)V",
                    "e2c8f7caba0156ea7e3303c95e010188518eeceb1c8b77acbb72d603ad9e259d"},
            {"zombie/network/fields/ContainerID", "findObject", "()V",
                    "d15522ac4a865cb34ef2bedd068bd0f346cad171a0ebef5c085c215687ba60b1"},
            {"zombie/network/packets/SyncItemFieldsPacket", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "14052c9065c6265a0fa6c9112fe4bd46efc54e36de39e305be7ebe00659d1ed2"},
            {"zombie/inventory/InventoryItem", "getDisplayName", "()Ljava/lang/String;",
                    "6c5286146feb62ca41f81db0fd7e7e048e053505e5d53e0317bd84486c1fe868"},
            {"zombie/inventory/InventoryItem", "isCustomName", "()Z",
                    "26657bef7fad47d50ab77e35922d2028e960c533076c9e469b433fcd9aadb00d"},
            {"zombie/inventory/types/Food", "getThirstChangeUnmodified", "()F",
                    "60cf48663faaff8dc6b97f26535416286ad948cc92a28e53dc6a036c0862c654"},
            {"zombie/inventory/types/Food", "getStressChangeUnmodified", "()F",
                    "28dd71cfb10c28212836b0729dc93572a2a33e889683708b28e0efc7ef98fb74"},
            {"zombie/inventory/types/Food", "getUnhappyChangeUnmodified", "()F",
                    "e19f0f2f9f01664e4362c6c047f177446dbf6b062a25889fbd5210b4c426f8ac"},
            {"zombie/inventory/types/Food", "getBoredomChangeUnmodified", "()F",
                    "68dc6b0e8eca8a434e8c8e6db328d0b79ac1d6ffc354a28cf51687b0a812d917"},
            {"zombie/inventory/types/Food", "setThirstChange", "(F)V",
                    "85b63175e8612562a35f157d8aca8d95abbd1a06ee498462d7b57291d6276410"},
            {"zombie/inventory/InventoryItem", "setStressChange", "(F)V",
                    "64b19980e343181d3e6e603faa0a421feabb31ed259055cfee8917b875366ee1"},
            {"zombie/inventory/InventoryItem", "setUnhappyChange", "(F)V",
                    "a1d2d183ed09a1e41ac5c55f85c81f0647e9e4b6272fdf41a191b933d73e1cff"},
            {"zombie/inventory/InventoryItem", "setBoredomChange", "(F)V",
                    "374dbdf1736bd200292d57b5db533e2681b042b529472520f113a9e91851961d"},
    };

    /**
     * W112 物品數值同步驗證：存在理由（三個封包的套用語意與鎖定的原版本體相同；變紅＝官方行為變了，先重估撤刀，不改斷言）、
     * 四個掛點與 setData 四處改道的形狀、helper 契約（fieldsBegin 第一行呼叫 W102 的 begin、不在 try 內）、例外型別鎖的負對照。
     */
    static int checkItemStatsGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String guard = "zombie/network/packets/MdcItemStatsGuard";
        String serverDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String parseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String stats = "zombie/network/packets/ItemStatsPacket";
        String fields = "zombie/network/packets/SyncItemFieldsPacket";
        String act = "zombie/network/packets/SyncItemActivatedPacket";
        String load = "INVOKEVIRTUAL zombie/entity/components/fluids/FluidContainer.load (Ljava/nio/ByteBuffer;I)V";
        String find = "INVOKEVIRTUAL zombie/inventory/ItemContainer.getItemWithID (I)Lzombie/inventory/InventoryItem;";
        String vStats = methodText(methodFromJar(jar, stats, "processServer", serverDesc));
        String apply = stats + ".applyItemStats (Lzombie/inventory/InventoryItem;)V";
        int applyAt = vStats.indexOf(apply);
        String vParse = methodText(methodFromJar(jar, fields, "parse", parseDesc));
        String vAct = methodText(methodFromJar(jar, act, "processServer", serverDesc));
        String usesGet = "GETFIELD " + act + ".uses : I";
        failed += check("W112 上游指紋：ItemStats.processServer 恰呼叫 applyItemStats 1 次、在 sendToRelativeClients 之前；"
                        + "SyncItemFields.parse 恰 1 處 FluidContainer.load；SyncItemActivated.processServer 恰讀 uses 1 次、交給 setCurrentUses",
                applyAt >= 0 && applyAt == vStats.lastIndexOf(apply) && applyAt < vStats.indexOf(stats + ".sendToRelativeClients ")
                && vParse.indexOf(insnLine(load)) >= 0 && vParse.indexOf(insnLine(load)) == vParse.lastIndexOf(insnLine(load))
                && vAct.indexOf(usesGet) >= 0 && vAct.indexOf(usesGet) == vAct.lastIndexOf(usesGet)
                && vAct.indexOf("zombie/inventory/InventoryItem.setCurrentUses (I)V") > vAct.indexOf(usesGet));
        failed += shaLocks(jar, "W112", ITEM_STATS_LOCKED);
        String statsBegin = "(L" + stats + ";Lzombie/core/raknet/UdpConnection;)V";
        String actBegin = "(L" + act + ";Lzombie/core/raknet/UdpConnection;)V";
        String parseBegin = "(L" + fields + ";Lzombie/network/IConnection;)V";
        String setDataDesc = "([Ljava/lang/Object;)V";
        String vSetData = methodText(methodFromJar(jar, stats, "setData", setDataDesc));
        String wantSetData = vSetData;
        boolean onceEach = true;
        for (String getter : new String[]{"getThirstChange", "getStressChange", "getUnhappyChange", "getBoredomChange"}) {
            String line = insnLine("INVOKEVIRTUAL zombie/inventory/types/Food." + getter + " ()F");
            onceEach &= hasOnce(vSetData, line);
            wantSetData = wantSetData.replace(line, insnLine("INVOKESTATIC " + guard + "." + getter + " (Lzombie/inventory/types/Food;)F"));
        }
        failed += check("W112 手術後：ItemStats.setData 的口渴、壓力、不開心、無聊四個 getter 各恰 1 處、同形改道，其餘指令與 frames 不變",
                onceEach && methodText(method(distJava, stats, "setData", setDataDesc)).equals(wantSetData));
        MethodNode pStats = method(distJava, stats, "processServer", serverDesc);
        MethodNode pAct = method(distJava, act, "processServer", serverDesc);
        MethodNode pParse = method(distJava, fields, "parse", parseDesc);
        failed += check("W112 手術後：ItemStats 與 SyncItemActivated 的 processServer 頭部 aload_0／aload_2／statsBegin、activatedBegin，"
                        + "其餘指令與 frames 不變；兩個 class 其餘方法不變",
                headCallSlotsOk(pStats, guard, "statsBegin", statsBegin, 0, 2)
                && methodText(pStats).equals("    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + guard + ".statsBegin " + statsBegin + "\n" + vStats)
                && otherMethodsSame(jar, distJava, stats, "processServer", serverDesc, "setData", setDataDesc)
                && headCallSlotsOk(pAct, guard, "activatedBegin", actBegin, 0, 2)
                && methodText(pAct).equals("    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + guard + ".activatedBegin " + actBegin + "\n" + vAct)
                && otherMethodsSame(jar, distJava, act, "processServer", serverDesc));
        failed += check("W112 手術後：SyncItemFields.parse 頭部 aload_0／aload_2／parseBegin，唯一的 FluidContainer.load 同形改道 fluidLoad、"
                        + "唯一的 getItemWithID 同形改道 W127 的 fieldsItem，其餘指令與 frames 不變（processServer 頭部見 W102 檢查）",
                headCallSlotsOk(pParse, guard, "parseBegin", parseBegin, 0, 2)
                && methodText(pParse).equals(afterTryBlocks(vParse, "    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + guard + ".parseBegin " + parseBegin + "\n")
                        .replace(insnLine(load), insnLine("INVOKESTATIC " + guard
                        + ".fluidLoad (Lzombie/entity/components/fluids/FluidContainer;Ljava/nio/ByteBuffer;I)V"))
                        .replace(insnLine(find), insnLine("INVOKESTATIC zombie/network/packets/MdcItemRangeGuard"
                        + ".fieldsItem (Lzombie/inventory/ItemContainer;I)Lzombie/inventory/InventoryItem;"))));
        ClassNode g = classNode(distJava, guard);
        String bad = teleportHandlerViolations(g);
        MethodNode fb = declaredMethod(g, "fieldsBegin", "(L" + fields + ";Lzombie/core/raknet/UdpConnection;)V");
        MethodInsnNode first = null;
        for (AbstractInsnNode in = fb == null ? null : fb.instructions.getFirst(); in != null && first == null; in = in.getNext()) {
            if (in instanceof MethodInsnNode mi) {
                first = mi;
            }
        }
        boolean firstOutsideTry = first != null;
        for (TryCatchBlockNode t : fb == null ? List.<TryCatchBlockNode>of() : fb.tryCatchBlocks) {
            int at = fb.instructions.indexOf(first);
            if (fb.instructions.indexOf(t.start) <= at && at < fb.instructions.indexOf(t.end)) {
                firstOutsideTry = false;
            }
        }
        failed += check("W112 helper 契約：catch 只有 RuntimeException／LinkageError／ReflectiveOperationException（沒有 Throwable、Error、catch-all），"
                        + "每個 DebugLog.log 都在含 RuntimeException＋LinkageError 的 try 內；fieldsBegin 的第一個呼叫是 W102 的 begin、不在 try 內" + bad,
                bad.isEmpty() && first != null && first.getOpcode() == Opcodes.INVOKESTATIC
                && first.owner.equals("zombie/network/packets/MdcItemModDataGuard") && first.name.equals("begin")
                && first.desc.equals("(L" + fields + ";Lzombie/core/raknet/UdpConnection;)V") && firstOutsideTry);
        ClassNode widened = classNode(distJava, guard);
        MethodNode wStats = declaredMethod(widened, "statsBegin", statsBegin);
        boolean mutable = wStats != null && !wStats.tryCatchBlocks.isEmpty();
        if (mutable) {
            wStats.tryCatchBlocks.get(0).type = "java/lang/Throwable";
        }
        failed += check("W112 例外型別鎖負對照：statsBegin 的 catch 放寬成 Throwable 會紅", mutable && !teleportHandlerViolations(widened).isEmpty());
        ClassNode narrowed = classNode(distJava, guard);
        MethodNode nAnn = declaredMethod(narrowed, "announce", "()V");
        boolean cut = nAnn != null && nAnn.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        failed += check("W112 例外型別鎖負對照：announce 的 catch 收窄成只有 RuntimeException 會紅", cut && !teleportHandlerViolations(narrowed).isEmpty());
        ClassNode bare = classNode(distJava, guard);
        MethodNode bAnn = declaredMethod(bare, "announce", "()V");
        boolean cleared = bAnn != null && !bAnn.tryCatchBlocks.isEmpty();
        if (cleared) {
            bAnn.tryCatchBlocks.clear();
        }
        failed += check("W112 例外型別鎖負對照：announce 的 DebugLog.log 拿掉 try 會紅", cleared && !teleportHandlerViolations(bare).isEmpty());
        return failed;
    }

    /**
     * W127：42.23.0 原版本體（去 debug 的 methodText SHA-256）。不收的一包靠 {@code isConsistent} 看容器是不是「沒有」、
     * {@code ContainerID.copy} 整份換掉容器定位（含玩家）；位置靠 {@code getVehicle}（vid 找車）、{@code getOutermostContainer}＋
     * {@code ItemContainer.getVehicle}（車上的袋子找回車）、{@code IsoMovingObject.getSquare}（屍體）。兩個 {@code processServer}、
     * {@code parse} 與 {@code ContainerID.findObject} 已在 W112 的鎖（{@link #ITEM_STATS_LOCKED}）裡，W112 撤刀時要搬過來；
     * {@code PacketType.onServerPacket} 在 W113 的鎖裡。官方補上自己的檢查時，那幾個鎖會紅：先重估撤刀，不改斷言。
     */
    static final String[][] ITEM_RANGE_LOCKED = {
            {"zombie/network/packets/SyncItemFieldsPacket", "isConsistent", "(Lzombie/network/IConnection;)Z",
                    "585597726ded763b3f5c1971677ab9cf9ab550ecd3d0ed4fb9329cf415d00884"},
            {"zombie/network/fields/ContainerID", "copy", "(Lzombie/network/fields/ContainerID;)V",
                    "088ad163ecba1a26947ce2ff0bbfb7579f44a26331e1e7249a55d0824d3bd9c0"},
            {"zombie/network/fields/ContainerID", "getVehicle", "()Lzombie/vehicles/BaseVehicle;",
                    "0b4fe188991223381a20c452292bdc7fc01b27994ab4dc7f05d0f6acff80b96c"},
            {"zombie/network/fields/character/Player", "copy", "(Lzombie/network/fields/character/Player;)V",
                    "ef0ebbebc25d8d05e3d2aa42c7fa8ffd82c58c98e23ff522fc6101269c128c28"},
            {"zombie/inventory/ItemContainer", "getItemWithID", "(I)Lzombie/inventory/InventoryItem;",
                    "133f04f9fbce9318984590415a1fac0296b83fb90b29093c3456f31e18aca838"},
            {"zombie/inventory/ItemContainer", "getOutermostContainer", "()Lzombie/inventory/ItemContainer;",
                    "db3e8298f0fdb8b843131e30d073b4ff23913112ab19d84bc08104bf58beae63"},
            {"zombie/inventory/ItemContainer", "getVehicle", "()Lzombie/vehicles/BaseVehicle;",
                    "736dbf5ceba28c5b2d7b9a03750c7edf4927839d7991056dd46ef5e9b327fbe1"},
            {"zombie/iso/IsoMovingObject", "getSquare", "()Lzombie/iso/IsoGridSquare;",
                    "0e72758f631a45974ca0b938517c422d9ae3cf164935e760d1ea7355ac44f268"},
            {"zombie/iso/IsoObject", "getSquare", "()Lzombie/iso/IsoGridSquare;",
                    "9bf8335a7efbaa971a0f6c9958737b62c40bc1d749073707105c7e057494b234"},
            {"zombie/inventory/InventoryItem", "getWorldItem", "()Lzombie/iso/objects/IsoWorldInventoryObject;",
                    "9e6c394dfa593bce9b9130e2004df1b636d9d38ed45c16021a446d2fe5370aaf"},
    };

    /**
     * W127 物品同步封包的距離檢查：存在理由（SyncItemFields.parse 找到物品後就把地圖註記與液體寫進去，找物品只有一處）、改道點的形狀、
     * helper 契約（statsBegin 的第一個呼叫是 statsRefused、不在 try 內、前面沒有跳轉）、負對照。
     */
    static int checkItemRangeGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String guard = "zombie/network/packets/MdcItemRangeGuard";
        String fields = "zombie/network/packets/SyncItemFieldsPacket";
        String stats = "zombie/network/packets/ItemStatsPacket";
        String parseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String find = insnLine("INVOKEVIRTUAL zombie/inventory/ItemContainer.getItemWithID (I)Lzombie/inventory/InventoryItem;");
        String mapLoad = "zombie/inventory/types/MapItem.loadData (Ljava/nio/ByteBuffer;I)V";
        String vParse = methodText(methodFromJar(jar, fields, "parse", parseDesc));
        failed += check("W127 上游指紋：SyncItemFields.parse 恰 1 處 getItemWithID，之後才有 FluidContainer.load 與 MapItem.loadData",
                hasOnce(vParse, find) && vParse.indexOf(find) < vParse.indexOf("FluidContainer.load ")
                && vParse.indexOf(find) < vParse.indexOf(mapLoad));
        failed += shaLocks(jar, "W127", ITEM_RANGE_LOCKED);
        String pParse = methodText(method(distJava, fields, "parse", parseDesc));
        failed += check("W127 手術後：parse 裡沒有原版的 getItemWithID、恰 1 處 fieldsItem（整段形狀見 W112 檢查）",
                !pParse.contains(find) && hasOnce(pParse, insnLine("INVOKESTATIC " + guard
                        + ".fieldsItem (Lzombie/inventory/ItemContainer;I)Lzombie/inventory/InventoryItem;")));
        String beginDesc = "(L" + stats + ";Lzombie/core/raknet/UdpConnection;)V";
        MethodNode sb = declaredMethod(classNode(distJava, "zombie/network/packets/MdcItemStatsGuard"), "statsBegin", beginDesc);
        MethodInsnNode first = null;
        for (AbstractInsnNode in = sb == null ? null : sb.instructions.getFirst(); in != null && first == null; in = in.getNext()) {
            if (in instanceof MethodInsnNode mi) {
                first = mi;
            }
        }
        boolean outsideTry = first != null;
        for (TryCatchBlockNode t : sb == null ? List.<TryCatchBlockNode>of() : sb.tryCatchBlocks) {
            int at = sb.instructions.indexOf(first);
            if (sb.instructions.indexOf(t.start) <= at && at < sb.instructions.indexOf(t.end)) {
                outsideTry = false;
            }
        }
        ClassNode g = classNode(distJava, guard);
        String bad = teleportHandlerViolations(g);
        failed += check("W127 helper 契約：catch 只有 RuntimeException／LinkageError／ReflectiveOperationException（沒有 Throwable、Error、catch-all），"
                        + "每個 DebugLog.log 都在含 RuntimeException＋LinkageError 的 try 內；W112 statsBegin 的第一個呼叫是 statsRefused、"
                        + "不在 try 內、前面沒有跳轉或 return" + bad,
                bad.isEmpty() && first != null && first.getOpcode() == Opcodes.INVOKESTATIC && first.owner.equals(guard)
                && first.name.equals("statsRefused") && outsideTry && straightTo(sb, first));
        ClassNode widened = classNode(distJava, guard);
        ClassNode unguarded = classNode(distJava, guard);
        MethodNode wFields = widened.methods.stream().filter(m -> m.name.equals("fieldsItem")).findFirst().orElse(null);
        MethodNode uLine = unguarded.methods.stream().filter(m -> m.name.equals("line")).findFirst().orElse(null);
        boolean mutable = wFields != null && !wFields.tryCatchBlocks.isEmpty() && uLine != null && !uLine.tryCatchBlocks.isEmpty();
        if (mutable) {
            wFields.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            uLine.tryCatchBlocks.clear();
        }
        failed += check("W127 例外型別鎖負對照：fieldsItem 的 catch 放寬成 Throwable、line 的 log 拿掉 try 都會紅",
                mutable && !teleportHandlerViolations(widened).isEmpty() && !teleportHandlerViolations(unguarded).isEmpty());
        if (first != null) {
            sb.instructions.insertBefore(first, new InsnNode(Opcodes.RETURN));   // sb 是這次讀出的副本
        }
        failed += check("W127 頭部負對照：statsBegin 在 statsRefused 前插一個 return 會紅", first != null && !straightTo(sb, first));
        return failed;
    }

    /**
     * W114：42.22.2 原版本體（去 debug 的 methodText SHA-256）。helper 靠這些行為：{@code setAlreadyReadPagesForCharacter} 只在容器
     * parent 是角色時把封包的 alreadyReadPages 寫進那個角色的紀錄；角色紀錄的讀寫（找不到就新增一筆）；Literature 的頁數讀寫是單純欄位。
     * {@code SyncItemFieldsPacket.processServer} 與 {@code ContainerID.findObject} 已在 W112 的鎖（ITEM_STATS_LOCKED）裡，W112 撤刀時要搬過來；
     * W114 的入口 begin 也掛在 W112 的 fieldsBegin，並用到 MdcItemStatsGuard 的 own、exempt：撤 W112 時見 docs 2dt 退場段。{@code ContainerID.parse}：own 型的玩家由連線解析。
     */
    static final String[][] READ_PAGES_LOCKED = {
            {"zombie/network/packets/SyncItemFieldsPacket", "setAlreadyReadPagesForCharacter", "(Lzombie/inventory/InventoryItem;)V",
                    "1cbc4dd8902825da70cff8bcbc700ed304fb1d75e3da7af9360c9ad7daca148b"},
            {"zombie/characters/IsoGameCharacter", "getAlreadyReadPages", "(Ljava/lang/String;)I",
                    "2e112b6967789f324725820f887f2ad592b9b419808f49a08398e8b8b2d22838"},
            {"zombie/characters/IsoGameCharacter", "setAlreadyReadPages", "(Ljava/lang/String;I)V",
                    "01fb9cb009911a25fc118c6703976c6c5d091101d4c7b1202d0494d83f39f947"},
            {"zombie/inventory/types/Literature", "getAlreadyReadPages", "()I",
                    "80a34035fe34d00f74f771c6dc92deba924d8388868aeebcdc35101556754dd7"},
            {"zombie/inventory/types/Literature", "setAlreadyReadPages", "(I)V",
                    "973cfdc47be9ea1e90ea95cdacc922b5c75468524d5e6e86b16dd5a16af1bc32"},
            {"zombie/network/fields/ContainerID", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "7f7fd9ffff750dc17c162ee6516e4bcf590259ce4748b20dbb22031529f26a3b"},
    };

    /**
     * W114 書本已讀頁數同步驗證：存在理由（processServer 仍把封包的頁數寫進書、再交給 setAlreadyReadPagesForCharacter 寫角色紀錄；
     * 變紅＝官方行為變了，先重估撤刀，不改斷言）、改道點的形狀、helper 契約（fieldsBegin 第二個呼叫是 W114 的 begin、不在 try 內）、
     * 例外型別鎖的負對照。
     */
    static int checkReadPagesGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String guard = "zombie/network/packets/MdcReadPagesGuard";
        String pkt = "zombie/network/packets/SyncItemFieldsPacket";
        String serverDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String charDesc = "(Lzombie/inventory/InventoryItem;)V";
        String pagesGet = "GETFIELD " + pkt + ".alreadyReadPages : I";
        String bookSet = "INVOKEVIRTUAL zombie/inventory/types/Literature.setAlreadyReadPages (I)V";
        String charCall = pkt + ".setAlreadyReadPagesForCharacter " + charDesc;
        String charSet = "INVOKEVIRTUAL zombie/characters/IsoGameCharacter.setAlreadyReadPages (Ljava/lang/String;I)V";
        String vServer = methodText(methodFromJar(jar, pkt, "processServer", serverDesc));
        String vChar = methodText(methodFromJar(jar, pkt, "setAlreadyReadPagesForCharacter", charDesc));
        int getAt = vServer.indexOf(pagesGet);
        int callAt = vServer.indexOf(charCall);
        int charCalls = 0;
        int fromServer = 0;
        int fromClient = 0;
        for (MethodNode m : classNodeFromJar(jar, pkt).methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode mi && mi.owner.equals(pkt) && mi.name.equals("setAlreadyReadPagesForCharacter") && mi.desc.equals(charDesc)) {
                    charCalls++;
                    if (m.name.equals("processServer") && m.desc.equals(serverDesc)) {
                        fromServer++;
                    } else if (m.name.equals("processClient") && m.desc.equals("(Lzombie/core/raknet/UdpConnection;)V")) {
                        fromClient++;
                    }
                }
            }
        }
        failed += check("W114 上游指紋：processServer 恰讀 alreadyReadPages 1 次、緊接交給 Literature.setAlreadyReadPages，之後恰呼叫 "
                        + "setAlreadyReadPagesForCharacter 1 次（全 class 恰 2 處，processServer、processClient 各 1，實際 " + charCalls + "／"
                        + fromServer + "／" + fromClient + "）；該方法恰 1 處 IsoGameCharacter.setAlreadyReadPages，頁數取自封包欄位",
                getAt >= 0 && getAt == vServer.lastIndexOf(pagesGet)
                && vServer.contains(insnLine(pagesGet) + insnLine(bookSet))
                && callAt > getAt && callAt == vServer.lastIndexOf(charCall) && charCalls == 2 && fromServer == 1 && fromClient == 1
                && vChar.indexOf(insnLine(charSet)) >= 0 && vChar.indexOf(insnLine(charSet)) == vChar.lastIndexOf(insnLine(charSet))
                && vChar.indexOf(pagesGet) >= 0 && vChar.indexOf(pagesGet) < vChar.indexOf(insnLine(charSet)));
        failed += shaLocks(jar, "W114", READ_PAGES_LOCKED);
        MethodNode pChar = method(distJava, pkt, "setAlreadyReadPagesForCharacter", charDesc);
        failed += check("W114 手術後：setAlreadyReadPagesForCharacter 唯一的 IsoGameCharacter.setAlreadyReadPages 同形改道 charPages，"
                        + "其餘指令與 frames 不變（processServer 頭部見 W102 檢查）",
                methodText(pChar).equals(vChar.replace(insnLine(charSet), insnLine("INVOKESTATIC " + guard
                        + ".charPages (Lzombie/characters/IsoGameCharacter;Ljava/lang/String;I)V"))));
        ClassNode g = classNode(distJava, guard);
        String bad = teleportHandlerViolations(g);
        MethodNode fb = declaredMethod(classNode(distJava, "zombie/network/packets/MdcItemStatsGuard"), "fieldsBegin",
                "(L" + pkt + ";Lzombie/core/raknet/UdpConnection;)V");
        List<MethodInsnNode> calls = new ArrayList<>();
        for (AbstractInsnNode in = fb == null ? null : fb.instructions.getFirst(); in != null && calls.size() < 2; in = in.getNext()) {
            if (in instanceof MethodInsnNode mi) {
                calls.add(mi);
            }
        }
        MethodInsnNode second = calls.size() == 2 ? calls.get(1) : null;
        boolean secondOutsideTry = second != null;
        for (TryCatchBlockNode t : fb == null ? List.<TryCatchBlockNode>of() : fb.tryCatchBlocks) {
            int at = fb.instructions.indexOf(second);
            if (fb.instructions.indexOf(t.start) <= at && at < fb.instructions.indexOf(t.end)) {
                secondOutsideTry = false;
            }
        }
        boolean straight = second != null && straightTo(fb, second);   // 有人在方法開頭到 W114 的 begin 之間加 if … return 時要紅
        MethodNode begin = declaredMethod(g, "begin", "(L" + pkt + ";Lzombie/core/raknet/UdpConnection;)V");
        failed += check("W114 helper 契約：catch 只有 RuntimeException／LinkageError／ReflectiveOperationException（沒有 Throwable、Error、catch-all），"
                        + "每個 DebugLog.log 都在含 RuntimeException＋LinkageError 的 try 內，begin 有 try；"
                        + "W112 fieldsBegin 的第二個呼叫是 W114 的 begin、不在 try 內、方法開頭到它之間沒有跳轉或 return" + bad,
                bad.isEmpty() && begin != null && !begin.tryCatchBlocks.isEmpty()
                && second != null && second.getOpcode() == Opcodes.INVOKESTATIC && second.owner.equals(guard) && second.name.equals("begin")
                && second.desc.equals("(L" + pkt + ";Lzombie/core/raknet/UdpConnection;)V") && secondOutsideTry && straight);
        ClassNode widened = classNode(distJava, guard);
        MethodNode wBegin = declaredMethod(widened, "begin", "(L" + pkt + ";Lzombie/core/raknet/UdpConnection;)V");
        boolean mutable = wBegin != null && !wBegin.tryCatchBlocks.isEmpty();
        if (mutable) {
            wBegin.tryCatchBlocks.get(0).type = "java/lang/Throwable";
        }
        failed += check("W114 例外型別鎖負對照：begin 的 catch 放寬成 Throwable 會紅", mutable && !teleportHandlerViolations(widened).isEmpty());
        boolean inserted = second != null;
        if (inserted) {
            fb.instructions.insertBefore(second, new InsnNode(Opcodes.RETURN));   // fb 是這次讀出的副本，上面判完就拿來當負對照
        }
        failed += check("W114 頭部負對照：fieldsBegin 在 W114 的 begin 前插一個 return 會紅", inserted && !straightTo(fb, second));
        return failed;
    }

    /**
     * W115：42.22.2 原版本體（去 debug 的 methodText SHA-256）。
     * {@code SyncClothingPacket.parse} 與 {@code parseClothing} 原本在 W103 的鎖裡，W103 於 42.23.0 退役時搬過來；
     * {@code SyncItemFieldsPacket.processServer} 已在 W112 的鎖（{@link #ITEM_STATS_LOCKED}）裡；W115 的 {@code fields} 入口掛在
     * {@code MdcItemStatsGuard.fieldsBegin} 第三行，並共用 {@code MdcItemStatsGuard.own}／{@code exempt}。
     */
    static final String[][] CLOTHING_STATE_LOCKED = {
            {"zombie/network/packets/SyncItemFieldsPacket", "processClothing", "(Lzombie/inventory/InventoryItem;)V",
                    "1941cd0c12b4926df99ae3fa31b632103960c80ac0a3c713110ec655610eeeb8"},
            {"zombie/network/packets/SyncItemFieldsPacket", "setData", "([Ljava/lang/Object;)V",
                    "3de0fdcafadbbd24a3709c6658e4814b8bc9d4e4685eb1104eab0235cc983841"},
            {"zombie/network/packets/SyncVisualsPacket", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "f32fa81b3da25a1698c7e3afdc4e89131ea928aac77f16d9b40ccfe345cc7a82"},
            {"zombie/network/packets/SyncVisualsPacket", "parsePatches", "(Lzombie/core/network/ByteBufferReader;Lzombie/core/skinnedmodel/visual/ItemVisual;)V",
                    "c406b09c9b40fef0c1c27983046924a853d6fe4575d5c18c2d6a397fc09be114"},
            {"zombie/network/packets/SyncVisualsPacket", "isConsistent", "(Lzombie/network/IConnection;)Z",
                    "369e229840cba3f6afcbe682d11e05280a3128ac31120a7c745cf8e37b60cef5"},
            {"zombie/network/packets/SyncVisualsPacket", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "feefd809aa9c36308e1b2b88b7e9b2f12e1403162abbabd6f72e570f1959c00b"},
            {"zombie/network/packets/SyncVisualsPacket", "processServer", "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "9d1cf9c592f05cf2397e89a59a8f9fc801a6aea13b403c17ea372be302174a59"},
            {"zombie/inventory/types/Clothing", "removeAllPatches", "()V",
                    "bdef16a3fe54b893ae0a7f82c1a38b58601857e4aa20e91661bd8e53fdbf6d4b"},
            {"zombie/inventory/types/Clothing", "addPatchForSync", "(IIIZ)V",
                    "deb850886a9fd9aef2ed3a0bda4ddb3d026b0f75137d145b52113be7a76bd191"},
            {"zombie/inventory/types/Clothing", "getPatchType", "(Lzombie/characterTextures/BloodBodyPartType;)Lzombie/inventory/types/Clothing$ClothingPatch;",
                    "2eb71959003d8a063a9ec5453747b7ab75016e33ee64ced0a6864f504cad9252"},
            {"zombie/inventory/types/Clothing$ClothingPatch", "<init>", "(IIZ)V",
                    "a8e0be8f78605ea4d184cf3b24188b369aad356fc0027e2acbf4137345e86e92"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "copyBlood", "(Lzombie/core/skinnedmodel/visual/ItemVisual;)V",
                    "322ad5fd2b73a35cbfa804c393a985ad1f2c052d4e515622e83a0bd240b410a0"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "copyDirt", "(Lzombie/core/skinnedmodel/visual/ItemVisual;)V",
                    "09ef5ca37f257a8b5924cdc42033babbea01d2ecfa4c497daf389c5f74f37b04"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "copyHoles", "(Lzombie/core/skinnedmodel/visual/ItemVisual;)V",
                    "bfda00b49c09ef5612f85eac1fe04b6274eb2128a7fffaa5e67bf417bedf17d1"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "copyPatches", "(Lzombie/core/skinnedmodel/visual/ItemVisual;)V",
                    "a8f144dd880bfd7c8a68acde6831bffcbb2e1568437d9135e7255ff95009cff2"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getHole", "(Lzombie/characterTextures/BloodBodyPartType;)F",
                    "f076473518159ffc03153311bf97f2854bf2cebdce5eb70774fc06db8e2ddbfa"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "setHole", "(Lzombie/characterTextures/BloodBodyPartType;)V",
                    "55e0a5c4b2178521acfdf8a813c6c104e455299dd2c2a3371a292a01d05a849d"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "removeHole", "(I)V",
                    "7c85dd92c1b09c3a5253b82edb93eb51f0c5f8fb29a134f339994146d6d26fdf"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getBlood", "(Lzombie/characterTextures/BloodBodyPartType;)F",
                    "9f6ada4a747fcebe33fb2ce64ea991d232870ee6084cc3ee623db723dec42a30"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "setBlood", "(Lzombie/characterTextures/BloodBodyPartType;F)V",
                    "83b2b8bd83db6a3a9c717efb1b894a9c27009cb6c965e1e9e9953d6404778ad1"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getDirt", "(Lzombie/characterTextures/BloodBodyPartType;)F",
                    "1209c998b07ee936b81d547450b1a51799331c46bacdb6de97240d7916b4c37a"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "setDirt", "(Lzombie/characterTextures/BloodBodyPartType;F)V",
                    "2ab596313ae017eda8e63c4fca49bf9f237202c3c5c80c7bda5dd2b1d8760c7e"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getBasicPatch", "(Lzombie/characterTextures/BloodBodyPartType;)F",
                    "a1b2ffa788843c557ecd955fc3a7810816e3989564bddd7fef695b6e3b4d5283"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "setBasicPatch", "(Lzombie/characterTextures/BloodBodyPartType;)V",
                    "dd82138f028f691fb7ca89e215deb285e2294a959557657957f6b67421ea832a"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getDenimPatch", "(Lzombie/characterTextures/BloodBodyPartType;)F",
                    "a6d6cc2d682fc94a9af9dc2cfb182ad610904666219fa5728bab72e2e73039ac"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "setDenimPatch", "(Lzombie/characterTextures/BloodBodyPartType;)V",
                    "bcc880ab48adec3f5ac491f0bef78536b6ba4a270318cbb60578a4f0541fb1a3"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getLeatherPatch", "(Lzombie/characterTextures/BloodBodyPartType;)F",
                    "8f2f4002c1e639affc84ae97db9a256e693873bcdd8fa0d03ad40de7b4453cd0"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "setLeatherPatch", "(Lzombie/characterTextures/BloodBodyPartType;)V",
                    "b880ca0f4bce596ca86e2afcb42b725f1551eae53f81fee3b45f36cfe5bf745b"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "removePatch", "(I)V",
                    "67972b86fd6a0e5cdd6816048bdabe10ed91f9e600bcad90661c8ebb00bdb614"},
            {"zombie/core/skinnedmodel/visual/ItemVisual", "getInventoryItem", "()Lzombie/inventory/InventoryItem;",
                    "1d1a42fae4267e1c06e95631bc22178408c3928ae6b40c9ca2923d06dae94ef1"},
            {"zombie/characters/WornItems/WornItems", "getItemVisuals", "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V",
                    "c6d53f5a844cfd8f735727e136c886b5455d315cbfab53b69d91efaa268c9b3d"},
            {"zombie/characters/IsoPlayer", "getItemVisuals", "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V",
                    "951a6ccdb563238ff0a2df97639988c3873c12a77315928b50a6a0b32b835c92"},
            {"zombie/characterTextures/BloodClothingType", "calcTotalBloodLevel", "(Lzombie/inventory/types/Clothing;)V",
                    "b1de501b6eb49e82db7a911d75b526bc8987878ac893b4999b16655a95385262"},
            {"zombie/characterTextures/BloodClothingType", "calcTotalDirtLevel", "(Lzombie/inventory/types/Clothing;)V",
                    "66dafc4778374a1eec9d5b9aab2e88378b6fe80cff76e61006e41373e910d40d"},
            {"zombie/characterTextures/BloodClothingType", "addHole", "(Lzombie/characterTextures/BloodBodyPartType;Lzombie/core/skinnedmodel/visual/HumanVisual;Ljava/util/ArrayList;Z)Z",
                    "90ce7871d42691d7b72ad55b53f3812fa468f558d900d27ebd1ec9420f409a63"},
            {"zombie/inventory/InventoryItem", "setContainer", "(Lzombie/inventory/ItemContainer;)V",
                    "c0abfc3280dc7b59254b9a4c317aa908aa54e0f5eac9a366f99f1f68619ffa8f"},
            {"zombie/network/fields/ContainerID", "set", "(Lzombie/inventory/ItemContainer;)V",
                    "f1b622040fbb2fb9cbdeeb50ae8667727aa6adb514ea654f196bba52a82d0a15"},
            // W103 退役後搬回 W115 鎖定
            {"zombie/network/packets/SyncClothingPacket", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "6edd76aef2b1e2e5a44de9c968e94896d18af1224cd28b8696c9ecdbecd86fc9"},
            {"zombie/network/packets/SyncClothingPacket", "parseClothing", "(Lzombie/core/network/ByteBufferReader;I)V",
                    "4f56675ad7d39ff2395c449b290a0fd0caf54f0c53aa76d030f4c26ce57ae487"},
            {"zombie/inventory/types/Clothing", "getPatchesNumber", "()I",
                    "d36d96015bc544de0f480725c38ed417e0e9901d5a283faa3cb5099ab3c7b2b4"},
            {"zombie/network/GameServer", "getConnectionFromPlayer", "(Lzombie/characters/IsoPlayer;)Lzombie/core/raknet/UdpConnection;",
                    "0f54aebd799e245147c6ab52cd14feab3f2884ba7e36d3fb5fac7e2cb06936c8"},
            {"zombie/network/packets/SyncItemFieldsPacket", "writePatches", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "7bbd12dd5e233ea96b86688cb58ba222d865c628a1d9bf9af143fb506565dc5a"},
            {"zombie/network/packets/SyncItemFieldsPacket", "writeItemVisual", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "21bc5dd183ddada2656a370db9a9e9f7fa6dc2dd6b7f62dccb87a07378ff9a3c"},
            {"zombie/network/packets/INetworkPacket", "sendToRelativeClients",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V",
                    "f5f8a4d37be731171bac3de491aa358cdb3e08ffa5c4ab82fb15892b536a9e65"},
    };

    /**
     * W115 衣物狀態同步驗證：存在理由（三個封包仍直接寫伺服器衣物、onServerPacket 先 parseServer 再 processServer、
     * SyncVisuals／SyncClothing 轉發從伺服器重讀；變紅＝官方行為變了，先重估撤刀，不改斷言）、7 個手術掛點、
     * helper 契約（fieldsBegin 第三個呼叫是 MdcClothingStateGuard.fields、不在 try 內、無跳轉可達；五個改道各自委派 1 次）、
     * 負對照。
     */
    static int checkClothingStateGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String guard = "zombie/network/packets/MdcClothingStateGuard";
        String fields = "zombie/network/packets/SyncItemFieldsPacket";
        String cloth = "zombie/network/packets/SyncClothingPacket";
        String vis = "zombie/network/packets/SyncVisualsPacket";
        String serverDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String parseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String clothingType = "zombie/inventory/types/Clothing";
        String ivType = "zombie/core/skinnedmodel/visual/ItemVisual";
        String itemDesc = "(Lzombie/inventory/InventoryItem;)V";

        // 1. 上游指紋
        String vFieldsProc = methodText(methodFromJar(jar, fields, "processServer", serverDesc));
        String vFieldsCloth = methodText(methodFromJar(jar, fields, "processClothing", itemDesc));
        String rmAll = "INVOKEVIRTUAL " + clothingType + ".removeAllPatches ()V";
        String addPatch = "INVOKEVIRTUAL " + clothingType + ".addPatchForSync (IIIZ)V";
        String copyBlood = "INVOKEVIRTUAL " + ivType + ".copyBlood (L" + ivType + ";)V";
        String copyDirt = "INVOKEVIRTUAL " + ivType + ".copyDirt (L" + ivType + ";)V";
        String copyHoles = "INVOKEVIRTUAL " + ivType + ".copyHoles (L" + ivType + ";)V";
        String copyPatches = "INVOKEVIRTUAL " + ivType + ".copyPatches (L" + ivType + ";)V";
        int procClothAt = vFieldsProc.indexOf(fields + ".processClothing " + itemDesc);
        String sendRelSig = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V";
        String sendRel = "INVOKEVIRTUAL " + fields + ".sendToRelativeClients " + sendRelSig;
        int sendRelAt = vFieldsProc.indexOf(insnLine(sendRel));
        failed += check("W115 上游指紋 (SyncItemFields)：processServer 恰呼叫 processClothing 1 次與 sendToRelativeClients 1 次（後者在前者之後）；"
                        + "processClothing 恰 1 處 removeAllPatches、1 處 addPatchForSync 與四個 copy*",
                procClothAt >= 0 && procClothAt == vFieldsProc.lastIndexOf(fields + ".processClothing " + itemDesc)
                && hasOnce(vFieldsProc, insnLine(sendRel))
                && procClothAt < sendRelAt
                && hasOnce(vFieldsCloth, insnLine(rmAll))
                && hasOnce(vFieldsCloth, insnLine(addPatch))
                && hasOnce(vFieldsCloth, insnLine(copyBlood))
                && hasOnce(vFieldsCloth, insnLine(copyDirt))
                && hasOnce(vFieldsCloth, insnLine(copyHoles))
                && hasOnce(vFieldsCloth, insnLine(copyPatches)));

        String vClothParse = methodText(methodFromJar(jar, cloth, "parse", parseDesc));
        String vClothParseC = methodText(methodFromJar(jar, cloth, "parseClothing", "(Lzombie/core/network/ByteBufferReader;I)V"));
        String vClothWriteC = methodText(methodFromJar(jar, cloth, "writeClothing", "(Lzombie/core/network/ByteBufferWriter;I)V"));
        String getById = "INVOKEVIRTUAL zombie/inventory/ItemContainer.getItemWithID (I)Lzombie/inventory/InventoryItem;";
        String getPatchType = "INVOKEVIRTUAL " + clothingType + ".getPatchType (Lzombie/characterTextures/BloodBodyPartType;)Lzombie/inventory/types/Clothing$ClothingPatch;";
        failed += check("W115 上游指紋 (SyncClothing)：parse 恰呼叫 parseClothing 1 次；parseClothing 恰 1 處 getItemWithID、removeAllPatches、addPatchForSync；"
                        + "writeClothing 仍讀伺服器衣物與補丁",
                hasOnce(vClothParse, cloth + ".parseClothing ")
                && hasOnce(vClothParseC, insnLine(getById))
                && hasOnce(vClothParseC, insnLine(rmAll))
                && hasOnce(vClothParseC, insnLine(addPatch))
                && hasOnce(vClothWriteC, insnLine(getById))
                && hasOnce(vClothWriteC, insnLine(getPatchType)));

        String vVisParse = methodText(methodFromJar(jar, vis, "parse", parseDesc));
        String vVisServer = methodText(methodFromJar(jar, vis, "processServer", serverDesc));
        String vVisWrite = methodText(methodFromJar(jar, vis, "write", "(Lzombie/core/network/ByteBufferWriter;)V"));
        String getVisuals = "INVOKEVIRTUAL zombie/characters/IsoPlayer.getItemVisuals (Lzombie/core/skinnedmodel/visual/ItemVisuals;)V";
        String parsePatches = "INVOKEVIRTUAL " + vis + ".parsePatches (Lzombie/core/network/ByteBufferReader;Lzombie/core/skinnedmodel/visual/ItemVisual;)V";
        String setCondNoSound = "INVOKEVIRTUAL " + clothingType + ".setConditionNoSound (I)V";
        String onSrvPkt = methodText(methodFromJar(jar, "zombie/network/PacketTypes$PacketType", "onServerPacket",
                "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;J)V"));
        int psAt = onSrvPkt.indexOf("parseServer ");
        int procAt = onSrvPkt.indexOf("processServer ");
        failed += check("W115 上游指紋 (SyncVisuals & PacketTypes)：parse 恰 1 處 getItemVisuals／removeAllPatches／parsePatches／setConditionNoSound；"
                        + "processServer 恰 1 處 sendToClients；write 仍呼叫 getItemVisuals；onServerPacket 先 parseServer 再 processServer",
                hasOnce(vVisParse, insnLine(getVisuals))
                && hasOnce(vVisParse, insnLine(rmAll))
                && hasOnce(vVisParse, insnLine(parsePatches))
                && hasOnce(vVisParse, insnLine(setCondNoSound))
                && hasOnce(vVisServer, vis + ".sendToClients ")
                && hasOnce(vVisWrite, insnLine(getVisuals))
                && psAt >= 0 && procAt > psAt);

        // 2. SHA 鎖
        failed += shaLocks(jar, "W115", CLOTHING_STATE_LOCKED);

        // 3. 手術後逐方法檢查
        String fwdDesc = "(L" + fields + ";Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;FF)V";
        MethodNode pFieldsServer = method(distJava, fields, "processServer", serverDesc);
        failed += check("W115 手術後 (SyncItemFields.processServer)：恰 1 處 forward 改道、原 sendToRelativeClients 歸零",
                countExactCalls(pFieldsServer, Opcodes.INVOKESTATIC, guard, "forward", fwdDesc) == 1
                && countExactCalls(pFieldsServer, Opcodes.INVOKEVIRTUAL, fields, "sendToRelativeClients", sendRelSig) == 0);
        MethodNode pFieldsCloth = method(distJava, fields, "processClothing", itemDesc);
        String expectedFieldsCloth = vFieldsCloth
                .replace(insnLine(rmAll), insnLine("INVOKESTATIC " + guard + ".removeAllPatches (L" + clothingType + ";)V"))
                .replace(insnLine(addPatch), insnLine("INVOKESTATIC " + guard + ".addPatchForSync (L" + clothingType + ";IIIZ)V"));
        failed += check("W115 手術後 (SyncItemFields)：processClothing 恰 2 處改道、原呼叫歸零、其餘指令與 frames 不變",
                countExactCalls(pFieldsCloth, Opcodes.INVOKESTATIC, guard, "removeAllPatches", "(L" + clothingType + ";)V") == 1
                && countExactCalls(pFieldsCloth, Opcodes.INVOKESTATIC, guard, "addPatchForSync", "(L" + clothingType + ";IIIZ)V") == 1
                && countExactCalls(pFieldsCloth, Opcodes.INVOKEVIRTUAL, clothingType, "removeAllPatches", "()V") == 0
                && countExactCalls(pFieldsCloth, Opcodes.INVOKEVIRTUAL, clothingType, "addPatchForSync", "(IIIZ)V") == 0
                && methodText(pFieldsCloth).equals(expectedFieldsCloth));

        MethodNode pClothParse = method(distJava, cloth, "parse", parseDesc);
        MethodNode pClothParseC = method(distJava, cloth, "parseClothing", "(Lzombie/core/network/ByteBufferReader;I)V");
        String cpDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String ciDesc = "(Lzombie/inventory/ItemContainer;I)Lzombie/inventory/InventoryItem;";
        failed += check("W115 手術後 (SyncClothing)：parse 頭部 aload_1／aload_2／clothingParse，"
                        + "parseClothing 恰 1 處 getItemWithID 改道 clothingItem、原呼叫歸零、其餘指令與 frames 不變；SyncClothingPacket 其餘方法不變",
                headCallSlotsOk(pClothParse, guard, "clothingParse", cpDesc, 1, 2)
                && methodText(pClothParse).equals("    ALOAD 1\n    ALOAD 2\n    INVOKESTATIC " + guard + ".clothingParse " + cpDesc + "\n" + vClothParse)
                && countExactCalls(pClothParseC, Opcodes.INVOKESTATIC, guard, "clothingItem", ciDesc) == 1
                && countExactCalls(pClothParseC, Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer", "getItemWithID", "(I)Lzombie/inventory/InventoryItem;") == 0
                && methodText(pClothParseC).equals(vClothParseC.replace(insnLine(getById), insnLine("INVOKESTATIC " + guard + ".clothingItem " + ciDesc)))
                && otherMethodsSame(jar, distJava, cloth, "parse", parseDesc,
                        "parseClothing", "(Lzombie/core/network/ByteBufferReader;I)V"));

        MethodNode pVisParse = method(distJava, vis, "parse", parseDesc);
        MethodNode pVisServer = method(distJava, vis, "processServer", serverDesc);
        String vaDesc = "(L" + vis + ";Lzombie/core/raknet/UdpConnection;)V";
        String vlDesc = "(Lzombie/characters/IsoPlayer;Lzombie/core/skinnedmodel/visual/ItemVisuals;)V";
        String csgCls = "zombie/mdc/ClothingSyncGuard";
        String cpCls = "zombie/network/fields/character/ConnectionPlayer";
        String expectedVisParse = vVisParse
                .replace(insnLine("INVOKEVIRTUAL " + cpCls + ".getPlayer ()Lzombie/characters/IsoPlayer;"),
                        insnLine("INVOKESTATIC " + csgCls + ".parsePlayer (L" + cpCls + ";)Lzombie/characters/IsoPlayer;"))
                .replace(insnLine("INVOKEVIRTUAL zombie/debug/DebugType.error (Ljava/lang/Object;)V"),
                        insnLine("INVOKESTATIC " + csgCls + ".onVisualsMismatch (Lzombie/debug/DebugType;Ljava/lang/Object;)V"))
                .replace(insnLine(getVisuals), insnLine("INVOKESTATIC " + guard + ".visualsList " + vlDesc));
        failed += check("W115 手術後 (SyncVisuals)：parse 恰 1 處 visualsList（getItemVisuals 歸零）、processServer 頭部 aload_0／aload_2／visualsApply，"
                        + "其餘方法與指令不變",
                countExactCalls(pVisParse, Opcodes.INVOKESTATIC, guard, "visualsList", vlDesc) == 1
                && countExactCalls(pVisParse, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getItemVisuals",
                        "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V") == 0
                && methodText(pVisParse).equals(expectedVisParse)
                && headCallSlotsOk(pVisServer, guard, "visualsApply", vaDesc, 0, 2)
                && methodText(pVisServer).equals("    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + guard + ".visualsApply " + vaDesc + "\n" + vVisServer)
                && otherMethodsSame(jar, distJava, vis, "parse", parseDesc, "processServer", serverDesc));

        // 4. helper 契約 + 負對照
        ClassNode g = classNode(distJava, guard);
        String bad = teleportHandlerViolations(g);
        MethodNode mRm = declaredMethod(g, "removeAllPatches", "(L" + clothingType + ";)V");
        MethodNode mAdd = declaredMethod(g, "addPatchForSync", "(L" + clothingType + ";IIIZ)V");
        MethodNode mCi = declaredMethod(g, "clothingItem", ciDesc);
        MethodNode mVl = declaredMethod(g, "visualsList", vlDesc);
        MethodNode mFwd = declaredMethod(g, "forward", fwdDesc);
        boolean delegateOk = countExactCalls(mRm, Opcodes.INVOKEVIRTUAL, clothingType, "removeAllPatches", "()V") == 1
                && callsInTry(mRm, Opcodes.INVOKEVIRTUAL, clothingType, "removeAllPatches", "()V") == 0
                && countExactCalls(mAdd, Opcodes.INVOKEVIRTUAL, clothingType, "addPatchForSync", "(IIIZ)V") == 1
                && callsInTry(mAdd, Opcodes.INVOKEVIRTUAL, clothingType, "addPatchForSync", "(IIIZ)V") == 0
                && countExactCalls(mCi, Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer", "getItemWithID", "(I)Lzombie/inventory/InventoryItem;") == 1
                && callsInTry(mCi, Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer", "getItemWithID", "(I)Lzombie/inventory/InventoryItem;") == 0
                && countExactCalls(mVl, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getItemVisuals",
                        "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V") == 1
                && callsInTry(mVl, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getItemVisuals",
                        "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V") == 0
                && countExactCalls(mFwd, Opcodes.INVOKEVIRTUAL, fields, "sendToRelativeClients", sendRelSig) == 1
                && callsInTry(mFwd, Opcodes.INVOKEVIRTUAL, fields, "sendToRelativeClients", sendRelSig) == 0;

        MethodNode fb = declaredMethod(classNode(distJava, "zombie/network/packets/MdcItemStatsGuard"), "fieldsBegin",
                "(L" + fields + ";Lzombie/core/raknet/UdpConnection;)V");
        List<MethodInsnNode> fbCalls = new ArrayList<>();
        for (AbstractInsnNode in = fb == null ? null : fb.instructions.getFirst(); in != null && fbCalls.size() < 3; in = in.getNext()) {
            if (in instanceof MethodInsnNode mi) {
                fbCalls.add(mi);
            }
        }
        MethodInsnNode third = fbCalls.size() == 3 ? fbCalls.get(2) : null;
        boolean thirdOutsideTry = third != null;
        for (TryCatchBlockNode t : fb == null ? List.<TryCatchBlockNode>of() : fb.tryCatchBlocks) {
            int at = fb.instructions.indexOf(third);
            if (fb.instructions.indexOf(t.start) <= at && at < fb.instructions.indexOf(t.end)) {
                thirdOutsideTry = false;
            }
        }
        boolean straight = third != null && straightTo(fb, third);
        failed += check("W115 helper 契約：catch 只准 RuntimeException／LinkageError／ReflectiveOperationException、log 在雙型別 try 內、"
                        + "五個改道各委派原方法恰 1 次且在 try 外；fieldsBegin 第三個呼叫是 MdcClothingStateGuard.fields、不在 try 內、無跳轉可達" + bad,
                bad.isEmpty() && delegateOk && third != null
                && third.getOpcode() == Opcodes.INVOKESTATIC && third.owner.equals(guard) && third.name.equals("fields")
                && third.desc.equals("(L" + fields + ";Lzombie/core/raknet/UdpConnection;)V")
                && thirdOutsideTry && straight);

        // 負對照
        MethodNode pVisWrite = method(distJava, vis, "write", "(Lzombie/core/network/ByteBufferWriter;)V");
        MethodNode pClothWriteC = method(distJava, cloth, "writeClothing", "(Lzombie/core/network/ByteBufferWriter;I)V");
        failed += check("W115 負對照：SyncVisuals.write 的 getItemVisuals 與 SyncClothing.writeClothing 的 getItemWithID 未被改道",
                countExactCalls(pVisWrite, Opcodes.INVOKESTATIC, guard, "visualsList", vlDesc) == 0
                && countExactCalls(pVisWrite, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getItemVisuals",
                        "(Lzombie/core/skinnedmodel/visual/ItemVisuals;)V") == 1
                && countExactCalls(pClothWriteC, Opcodes.INVOKESTATIC, guard, "clothingItem", ciDesc) == 0
                && countExactCalls(pClothWriteC, Opcodes.INVOKEVIRTUAL, "zombie/inventory/ItemContainer", "getItemWithID",
                        "(I)Lzombie/inventory/InventoryItem;") == 1);

        ClassNode widened = classNode(distJava, guard);
        MethodNode wFields = declaredMethod(widened, "fields", "(L" + fields + ";Lzombie/core/raknet/UdpConnection;)V");
        boolean mutable = wFields != null && !wFields.tryCatchBlocks.isEmpty();
        if (mutable) {
            wFields.tryCatchBlocks.get(0).type = "java/lang/Throwable";
        }
        ClassNode unguarded = classNode(distJava, guard);
        MethodNode uAnn = declaredMethod(unguarded, "announce", "()V");
        boolean cleared = uAnn != null && !uAnn.tryCatchBlocks.isEmpty();
        if (cleared) {
            uAnn.tryCatchBlocks.clear();
        }
        boolean inserted = third != null;
        if (inserted) {
            fb.instructions.insertBefore(third, new InsnNode(Opcodes.RETURN));
        }
        failed += check("W115 負對照：fields 的 catch 放寬成 Throwable、announce 的 log 拿掉 try、fieldsBegin 在 fields 前插 return 都會紅",
                mutable && !teleportHandlerViolations(widened).isEmpty()
                && cleared && !teleportHandlerViolations(unguarded).isEmpty()
                && inserted && !straightTo(fb, third));
        return failed;
    }

    /** {@code text} 內恰出現 1 次 {@code sub}。 */
    static boolean hasOnce(String text, String sub) {
        int i = text.indexOf(sub);
        return i >= 0 && i == text.lastIndexOf(sub);
    }

    /** 方法開頭到 target 之間沒有跳轉、switch、return 或 throw：target 一定會執行到。 */
    static boolean straightTo(MethodNode m, AbstractInsnNode target) {
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null && in != target; in = in.getNext()) {
            int type = in.getType();
            int op = in.getOpcode();
            if (type == AbstractInsnNode.JUMP_INSN || type == AbstractInsnNode.TABLESWITCH_INSN || type == AbstractInsnNode.LOOKUPSWITCH_INSN
                    || op >= Opcodes.IRETURN && op <= Opcodes.RETURN || op == Opcodes.ATHROW) {
                return false;
            }
        }
        return true;
    }

    /** Textifier 把 TRYCATCHBLOCK 印在最前面：頭部插入的指令文字接在這些行之後。 */
    static String afterTryBlocks(String text, String head) {
        int at = 0;
        while (text.startsWith("    TRYCATCHBLOCK ", at)) {
            at = text.indexOf('\n', at) + 1;
        }
        return text.substring(0, at) + head + text.substring(at);
    }

    /**
     * W113：42.22.2 原版本體（去 debug 的 methodText SHA-256）。helper 靠這些行為：{@code KahluaTableImpl.load} 先清空再逐鍵寫、
     * 只丟 RuntimeException；三個封包的 {@code parse} 裡表是最後一個欄位（拒收時不讀也不會錯位）、{@code write} 重新序列化伺服器那張表
     *（轉發的是守門後的值）、{@code processServer} 只做轉發（格子封包另發 Lua 事件）；分派端 {@code onServerPacket} 依序 parse、
     * isConsistent、processServer（沒套用的包靠這個順序在 processServer 被認出來）；{@code MovingObject.getObject} 解析出目標物件；
     * {@code hasPlayer} 判斷玩家是不是這條連線的；封包在主迴圈單執行緒解析。
     */
    static final String[][] OBJECT_MODDATA_LOCKED = {
            {"se/krka/kahlua/j2se/KahluaTableImpl", "load", "(Ljava/nio/ByteBuffer;I)V",
                    "a6db8c07fd1a9e9795d2f3be382413cb5c6c7e7a77381003f1440c69fa4576ea"},
            {"se/krka/kahlua/j2se/KahluaTableImpl", "load", "(Ljava/nio/ByteBuffer;II)V",
                    "de6dd1f9da765c47ef8f957e4c9cf93e6f1e6e197ab5e52de7bab3f586b46fee"},
            {"se/krka/kahlua/j2se/KahluaTableImpl", "load", "(Ljava/nio/ByteBuffer;IBI)Ljava/lang/Object;",
                    "bb02bce878fd10ec9f4086e92ea7dd72c573cc3af6ee98116c5d41c01ab5a8c9"},
            {"se/krka/kahlua/j2se/KahluaTableImpl", "wipe", "()V",
                    "2e1e2bbe265f00c11125840511143c0bc71522ee4c8efa8091791548decbd920"},
            {"se/krka/kahlua/j2se/KahluaTableImpl", "iterator", "()Lse/krka/kahlua/vm/KahluaTableIterator;",
                    "31ae03fa34d52faf439c87c70fceb92e40c687bc15122253b11157fd955c701d"},
            {"zombie/network/packets/ObjectModDataPacket", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "49663113712b615385f5c090e3b8ad7365c81cb8dd0dbe6c573f516ecf095acf"},
            {"zombie/network/packets/service/ReceiveModDataPacket", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "89c060cbb07645b0d0389e687a725a4770c4e82e4a089846b3f18a22e65ae355"},
            {"zombie/network/packets/service/ReceiveModDataPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "95db92b5242d5ccc86d0410a32ef529d904cedf5d55115592cc947010f6b1480"},
            {"zombie/network/packets/service/ReceiveContainerModDataPacket", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "a792e21a9f9b5f0febf0a3606a9dc3c16e242e6ead89cf90c64300478849c457"},
            {"zombie/network/packets/ObjectModDataPacket", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "f9566b3e76a51c769938d0193f50950b79c066552d43df2130d721718fc7bed3"},
            {"zombie/network/packets/service/ReceiveModDataPacket", "parse",
                    "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "2788ed826253915aad366e8987bb8ee879d722ba017d79c68d6e61500c3ffd9f"},
            {"zombie/network/packets/service/ReceiveContainerModDataPacket", "parse",
                    "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "31b860a09ea0f4d60106a79e04aa6941531d277efe46f6231f0739979ff26d58"},
            {"zombie/network/packets/ObjectModDataPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "db4d04d42fa4a8f91f4963c678fc8b22ea664cb7bbbea6132d7cef68bf7f0993"},
            {"zombie/network/packets/service/ReceiveContainerModDataPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "a237aaed2267e600d15eae9d0776531978e332b4474ace1369f91ea73bd8c069"},
            {"zombie/network/PacketTypes$PacketType", "onServerPacket",
                    "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;J)V",
                    "76cccf54573191e94a8a1e0e0225a2a7327978edb58b2a4b7fb17d18d83c6790"},
            {"zombie/network/fields/MovingObject", "getObject", "()Lzombie/iso/IsoObject;",
                    "94191adf1bd3f8774acc704e34e33db7cd62f3b6114ce3cb2c0be06a374f0ce0"},
            {"zombie/core/raknet/UdpConnection", "hasPlayer", "(Lzombie/characters/IsoPlayer;)Z",
                    "53b8a73b45e321317ac86925f6dbcaf03f72180f803d6266b4dc405b4234b9fc"},
            {"zombie/inventory/ItemContainer", "getParent", "()Lzombie/iso/IsoObject;",
                    "eed15502e13ae92f2b166ebd83ecab5a35557e2c312654c67486569778dffadf"},
            {"zombie/network/GameServer", "mainLoopDealWithNetData", "(Lzombie/network/ZomboidNetData;)V",
                    "33229e50a7bf956185e568b5f19e60c74593e1cdd178f6e7baa4253a76ae062c"},
    };

    /**
     * W113 物件資料同步驗證：存在理由（三個封包伺服器仍收、parse 仍把封包內容直接載入伺服器的表；變紅＝官方行為變了，
     * 先重估撤刀，不改斷言）、三個 parse 的手術後指令、helper 契約。
     */
    static int checkObjectModDataGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String guard = "zombie/network/packets/MdcObjectModDataGuard";
        String parseDesc = "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String beginDesc = "(Lzombie/network/packets/INetworkPacket;Lzombie/network/IConnection;)V";
        String serverDesc = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String typeAndConn = "Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;";
        // processServer 裡改道的原版指令與改道後的指令（同序）
        String[][][] relays = {
                {{"INVOKEVIRTUAL zombie/network/packets/ObjectModDataPacket.sendToRelativeClients (" + typeAndConn + "FF)V",
                        "INVOKESTATIC " + guard + ".relayNear (Lzombie/network/packets/ObjectModDataPacket;" + typeAndConn + "FF)V"}},
                {{"INVOKESTATIC zombie/Lua/LuaEventManager.triggerEvent (Ljava/lang/String;Ljava/lang/Object;)V",
                        "INVOKESTATIC " + guard + ".event (Ljava/lang/String;Ljava/lang/Object;)V"},
                        {"INVOKEVIRTUAL zombie/core/raknet/UdpConnection.isRelevantTo (FF)Z",
                                "INVOKESTATIC " + guard + ".relevant (Lzombie/core/raknet/UdpConnection;FF)Z"}},
                {{"INVOKEVIRTUAL zombie/network/packets/service/ReceiveContainerModDataPacket.sendToClients (" + typeAndConn + ")V",
                        "INVOKESTATIC " + guard + ".relayAll (Lzombie/network/packets/service/ReceiveContainerModDataPacket;"
                                + typeAndConn + ")V"}},
        };
        String head = "    ALOAD 0\n    ALOAD 2\n    INVOKESTATIC " + guard + ".begin " + beginDesc + "\n";
        String vLoad = "INVOKEINTERFACE se/krka/kahlua/vm/KahluaTable.load (Ljava/nio/ByteBuffer;I)V (itf)";
        String pLoad = "INVOKESTATIC " + guard + ".load (Lse/krka/kahlua/vm/KahluaTable;Ljava/nio/ByteBuffer;I)V";
        // {class, 原版 load 次數, 第二個改道的原版指令, 改道後的指令}
        String[][] sites = {
                {"zombie/network/packets/ObjectModDataPacket", "1",
                        "INVOKEINTERFACE se/krka/kahlua/vm/KahluaTable.wipe ()V (itf)",
                        "INVOKESTATIC " + guard + ".wipe (Lse/krka/kahlua/vm/KahluaTable;)V"},
                {"zombie/network/packets/service/ReceiveModDataPacket", "2",
                        "INVOKEVIRTUAL zombie/network/ServerMap.getGridSquare (III)Lzombie/iso/IsoGridSquare;",
                        "INVOKESTATIC " + guard + ".square (Lzombie/network/ServerMap;III)Lzombie/iso/IsoGridSquare;"},
                {"zombie/network/packets/service/ReceiveContainerModDataPacket", "1",
                        "INVOKEVIRTUAL zombie/inventory/ItemContainer.getParent ()Lzombie/iso/IsoObject;",
                        "INVOKESTATIC " + guard + ".parent (Lzombie/inventory/ItemContainer;)Lzombie/iso/IsoObject;"},
        };
        for (int s = 0; s < sites.length; s++) {
            String[] site = sites[s];
            String cls = site[0];
            String name = cls.substring(cls.lastIndexOf('/') + 1);
            String vText = methodText(methodFromJar(jar, cls, "parse", parseDesc));
            Integer handling = null;
            ClassNode vNode = classNodeFromJar(jar, cls);
            if (vNode.visibleAnnotations != null) {
                for (org.objectweb.asm.tree.AnnotationNode an : vNode.visibleAnnotations) {
                    if (an.desc.equals("Lzombie/network/PacketSetting;") && an.values != null) {
                        for (int i = 0; i + 1 < an.values.size(); i += 2) {
                            if ("handlingType".equals(an.values.get(i))) handling = (Integer) an.values.get(i + 1);
                        }
                    }
                }
            }
            int loads = vText.split(java.util.regex.Pattern.quote(vLoad), -1).length - 1;
            int seconds = vText.split(java.util.regex.Pattern.quote(site[2]), -1).length - 1;
            failed += check("W113 上游指紋：" + name + " 伺服器仍收（@PacketSetting handlingType 有伺服器位元，實際 " + handling
                            + "），parse 把封包內容直接載入表（KahluaTable.load " + loads + " 次）、第二個改道點恰 1 處（實際 " + seconds + "）",
                    handling != null && (handling & 1) != 0 && loads == Integer.parseInt(site[1]) && seconds == 1);
            MethodNode pParse = method(distJava, cls, "parse", parseDesc);
            int body = 0;   // methodText 開頭是 TRYCATCHBLOCK 行，頭部呼叫插在它們之後
            while (vText.startsWith("    TRYCATCHBLOCK ", body)) {
                body = vText.indexOf('\n', body) + 1;
            }
            failed += check("W113 手術後：" + name + ".parse 頭部 aload_0／aload_2／begin，load 與第二個改道點換成 helper，其餘指令、try 範圍與 frames 不變",
                    headCallSlotsOk(pParse, guard, "begin", beginDesc, 0, 2)
                    && methodText(pParse).equals(vText.substring(0, body) + head
                            + vText.substring(body).replace(vLoad, pLoad).replace(site[2], site[3])));
            String vServer = methodText(methodFromJar(jar, cls, "processServer", serverDesc));
            String wantServer = vServer;
            boolean once = true;
            for (String[] relay : relays[s]) {
                once &= vServer.split(java.util.regex.Pattern.quote(relay[0]), -1).length - 1 == 1;
                wantServer = wantServer.replace(relay[0], relay[1]);
            }
            failed += check("W113 手術後：" + name + ".processServer 的轉發（格子封包另含 Lua 事件）原版各恰 1 處、換成 helper，其餘指令與 frames 不變；其餘方法不變",
                    once && methodText(method(distJava, cls, "processServer", serverDesc)).equals(wantServer)
                    && otherMethodsSame(jar, distJava, cls, "parse", parseDesc, "processServer", serverDesc));
        }
        failed += shaLocks(jar, "W113", OBJECT_MODDATA_LOCKED);
        // 靜態欄位（packet／sender／target／refused）靠「封包只從主迴圈一處同步分派」：W29 也查這件事，這裡自己查一次，W29 退役時不會跟著消失
        failed += check("W113 上游指紋：全 jar 恰一個 PacketType.onServerPacket 呼叫點（三個封包的 parse 與 processServer 同一執行緒依序跑）",
                jarWideCallsiteCensus(jar, Opcodes.INVOKEVIRTUAL, "zombie/network/PacketTypes$PacketType", "onServerPacket",
                        "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;J)V") == 1);
        ClassNode g = classNode(distJava, guard);
        String bad = logHandlerViolations(g);
        MethodNode guarded = declaredMethod(g, "guarded", "(Lse/krka/kahlua/vm/KahluaTable;Ljava/nio/ByteBuffer;I)V");
        String guardedText = guarded == null ? "" : methodText(guarded);
        failed += check("W113 helper 契約：catch 只有 RuntimeException／LinkageError，每個 DebugLog.log 都在含這兩種的 try 內；"
                        + "guarded 在原版丟例外時補回保留鍵後原樣重拋（settle 2 次、ATHROW 1 次）" + bad,
                bad.isEmpty() && guardedText.split("INVOKESTATIC " + guard + ".settle ", -1).length - 1 == 2
                && guardedText.split("    ATHROW\n", -1).length - 1 == 1);
        ClassNode widened = classNode(distJava, guard);
        ClassNode unguarded = classNode(distJava, guard);
        MethodNode wReport = widened.methods.stream().filter(m -> m.name.equals("report")).findFirst().orElse(null);
        MethodNode uAnnounce = declaredMethod(unguarded, "announce", "()V");
        boolean mutable = wReport != null && !wReport.tryCatchBlocks.isEmpty() && uAnnounce != null && !uAnnounce.tryCatchBlocks.isEmpty();
        if (mutable) {
            wReport.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            uAnnounce.tryCatchBlocks.clear();
        }
        failed += check("W113 例外型別鎖負對照：report 的 catch 放寬成 Throwable、announce 的 log 拿掉 try 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(unguarded).isEmpty());
        return failed;
    }

    // W103（WORN_ITEM_LOCKED／checkWornItemGuard）已於 42.23.0-RC2 退役（官方已修：SyncClothingPacket.process 的 CreateItem 僅限 GameClient.client，
    // lambda$process$0 保留伺服器端繃帶／傷口，processServer 轉發前改呼叫 this.set(player) 重建；parse 與 parseClothing 的 SHA 鎖已搬至 CLOTHING_STATE_LOCKED）

    /**
     * W104：42.22.2 原版本體。helper 靠 updateItem 換型分支的順序（移出背包→CreateItem→放回背包→結尾判斷）、
     * getClothingItemExtra 回腳本的清單；「原版客戶端的交易不帶 extra」靠 createItemTransaction；一致性檢查只看有沒有任何換型選項。
     * 換型動作那條路靠 NetTimedAction 的 set／parse：參數照建構子的參數順序送、伺服器照同一個順序交給建構子。
     *（建構子與 complete 在 media/lua 的 ISClothingExtraAction.lua，不在 jar 裡，建置期鎖不到；換版時用 E2E 情境 transaction-extra-mp 重驗。）
     */
    static final String[][] TX_EXTRA_LOCKED = {
            {"zombie/core/Transaction", "updateItem", "(Lzombie/core/Transaction$TransactionEntry;)Z",
                    "31768bfcfe5f1dd4e21fa110633b021ba8345d5c832f4e3e997031aba631a420"},
            {"zombie/core/TransactionManager", "createItemTransaction",
                    "(Lzombie/characters/IsoPlayer;Ljava/util/List;Lzombie/inventory/ItemContainer;Lzombie/inventory/ItemContainer;)B",
                    "8c82421d13e3344a897e24d385f7f4eadebf6ce35354b3e7117dcb5eb6cdf66c"},
            {"zombie/core/TransactionManager", "isConsistent",
                    "(ILzombie/inventory/InventoryItem;Lzombie/inventory/ItemContainer;Lzombie/inventory/ItemContainer;Ljava/lang/String;"
                            + "Lzombie/network/packets/ItemTransactionPacket;Lzombie/characters/IsoPlayer;)B",
                    "62ba539699db1dc6289ba57ee59fd61689c92236b82cfa5b0651d3a3d1923ff5"},
            {"zombie/inventory/InventoryItemFactory", "CreateItem",
                    "(Lzombie/inventory/InventoryItem;Ljava/lang/String;)Lzombie/inventory/InventoryItem;",
                    "431d1393d51593c76203a4282e6702938343c1989d53641c0ac07f9845e3f061"},
            {"zombie/inventory/InventoryItem", "getClothingItemExtra", "()Ljava/util/ArrayList;",
                    "9683ee78f2ede3d82e7e99d01aa74dd9af4b4c75a066242feea0f4be351bfa2a"},
            {"zombie/inventory/ItemContainer", "Remove", "(Lzombie/inventory/InventoryItem;)V",
                    "6c3703ca75e583ed4ebb5ff24538c6a6a654b5ec632a822c1f6435149b5c0b80"},
            // 拒絕時原物不會不見，靠的是原版接著 AddItem 把它放回背包
            {"zombie/inventory/ItemContainer", "AddItem", "(Lzombie/inventory/InventoryItem;)Lzombie/inventory/InventoryItem;",
                    "bbc2138676acaabb8d3e75d9b3fc44cadd196b716f3abac06b2439492a3e5669"},
            {"zombie/core/NetTimedAction", "parse", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "9d36318b3207e7d794433b4386bb7b1bf7284df59356037906cab6a22d661039"},
            {"zombie/core/NetTimedAction", "set", "(Lzombie/characters/IsoPlayer;Lse/krka/kahlua/vm/KahluaTable;)V",
                    "b6a8db8d27b4e7acfa4ccf4308e75616af7eccdf539789b80df95fac5fa7675d"},
    };

    /**
     * W104 衣物換型種類驗證（物品交易與換型動作，docs/patches.md 2dl）：上游指紋（任一項變紅＝官方行為變了，先重估撤刀，不改斷言）、同形手術、helper 契約。
     */
    static int checkTransactionExtraGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String tx = "zombie/core/Transaction";
        String guard = "zombie/core/MdcTransactionExtraGuard";
        String itemDesc = "(Lzombie/core/Transaction$TransactionEntry;)Z";
        String createDesc = "(Lzombie/inventory/InventoryItem;Ljava/lang/String;)Lzombie/inventory/InventoryItem;";
        String handsDesc = "(Lzombie/inventory/InventoryItem;)Z";
        String create = "INVOKESTATIC zombie/inventory/InventoryItemFactory.CreateItem " + createDesc;
        String hands = "INVOKEVIRTUAL zombie/characters/IsoPlayer.removeFromHands " + handsDesc;
        MethodNode vItem = methodFromJar(jar, tx, "updateItem", itemDesc);
        String vText = methodText(vItem);
        int createAt = vText.indexOf(create);
        failed += check("W104 上游指紋：updateItem 恰 1 處 CreateItem(item, 種類)、3 處 IsoPlayer.removeFromHands；CreateItem 前面是讀交易的 extra、"
                        + "在移出背包之後、放回背包之前",
                countExactCalls(vItem, Opcodes.INVOKESTATIC, "zombie/inventory/InventoryItemFactory", "CreateItem", createDesc) == 1
                && countExactCalls(vItem, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "removeFromHands", handsDesc) == 3
                && createAt > 0
                && vText.substring(0, createAt).endsWith("GETFIELD " + tx + ".extra : Ljava/lang/String;\n    ")
                && vText.substring(0, createAt).contains("INVOKEVIRTUAL zombie/inventory/ItemContainer.Remove (Lzombie/inventory/InventoryItem;)V")
                && vText.substring(createAt).contains("INVOKEVIRTUAL zombie/inventory/ItemContainer.AddItem "));
        failed += shaLocks(jar, "W104", TX_EXTRA_LOCKED);
        MethodNode pItem = method(distJava, tx, "updateItem", itemDesc);
        failed += check("W104 手術後：updateItem 只有那 4 個呼叫換成 helper（同形），其餘指令與 frames 不變；Transaction 其餘方法不變",
                methodText(pItem).equals(vText
                        .replace(create, "INVOKESTATIC " + guard + ".create " + createDesc)
                        .replace(hands, "INVOKESTATIC " + guard + ".removeFromHands (Lzombie/characters/IsoPlayer;Lzombie/inventory/InventoryItem;)Z"))
                && otherMethodsSame(jar, distJava, tx, "updateItem", itemDesc));
        ClassNode g = classNode(distJava, guard);
        String bad = teleportHandlerViolations(g);
        MethodNode gCreate = declaredMethod(g, "create", createDesc);
        MethodNode gHands = declaredMethod(g, "removeFromHands", "(Lzombie/characters/IsoPlayer;Lzombie/inventory/InventoryItem;)Z");
        failed += check("W104 helper 契約：catch 只有 RuntimeException／LinkageError，每個 DebugLog.log 都在含兩者的 try 內；"
                        + "create 與 removeFromHands 自己沒有 try（原版呼叫的例外照常外拋），各呼叫原版 1 次" + bad,
                bad.isEmpty() && gCreate.tryCatchBlocks.isEmpty() && gHands.tryCatchBlocks.isEmpty()
                && countExactCalls(gCreate, Opcodes.INVOKESTATIC, "zombie/inventory/InventoryItemFactory", "CreateItem", createDesc) == 1
                && countExactCalls(gHands, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "removeFromHands", handsDesc) == 1);
        String pcHelper = "(Lse/krka/kahlua/integration/LuaCaller;Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)"
                + "Lse/krka/kahlua/integration/LuaReturn;";
        MethodNode ntaCall = method(distJava, "zombie/mdc/NetTimedActionGuard", "protectedCall", pcHelper);
        MethodNode gAction = declaredMethod(g, "refuseAction", "([Ljava/lang/Object;)Z");
        boolean classCheckInTry = false;
        for (AbstractInsnNode in : gAction.instructions) {
            if (isCall(in, Opcodes.INVOKESTATIC, guard, "isExtraAction", "(Ljava/lang/Object;)Z")) {
                int at = gAction.instructions.indexOf(in);
                for (TryCatchBlockNode t : gAction.tryCatchBlocks) {
                    classCheckInTry |= gAction.instructions.indexOf(t.start) <= at && at < gAction.instructions.indexOf(t.end);
                }
            }
        }
        failed += check("W104 換型動作：NetTimedActionGuard.protectedCall 恰問 refuseAction 1 次、在呼叫 Lua 建構子之前；"
                        + "refuseAction 的類別辨認在 try 內（其餘的例外處理由 TransactionExtraGuardTest 的動作例外與 logthrow 案例驗）",
                countExactCalls(ntaCall, Opcodes.INVOKESTATIC, guard, "refuseAction", "([Ljava/lang/Object;)Z") == 1
                && firstCallIndex(ntaCall, Opcodes.INVOKESTATIC, guard, "refuseAction", "([Ljava/lang/Object;)Z")
                        < firstCallIndex(ntaCall, Opcodes.INVOKEVIRTUAL, "se/krka/kahlua/integration/LuaCaller", "protectedCall",
                                "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)Lse/krka/kahlua/integration/LuaReturn;")
                && classCheckInTry);
        ClassNode widened = classNode(distJava, guard);
        ClassNode unguarded = classNode(distJava, guard);
        MethodNode wReport = widened.methods.stream().filter(m -> m.name.equals("report")).findFirst().orElse(null);
        MethodNode uAnnounce = declaredMethod(unguarded, "announce", "()V");
        boolean mutable = wReport != null && !wReport.tryCatchBlocks.isEmpty() && uAnnounce != null && !uAnnounce.tryCatchBlocks.isEmpty();
        if (mutable) {
            wReport.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            uAnnounce.tryCatchBlocks.clear();
        }
        failed += check("W104 例外型別鎖負對照：report 的 catch 放寬成 Throwable、announce 的 log 拿掉 try 都會紅",
                mutable && !teleportHandlerViolations(widened).isEmpty() && !teleportHandlerViolations(unguarded).isEmpty());
        return failed;
    }

    /** methodText 的一行（Textifier 縮排 4 格）。 */
    static String insnLine(String insn) {
        return "    " + insn + "\n";
    }

    /** 手術後的方法＝原版把 from 恰 n 處換成 to，其餘逐指令相同。 */
    static boolean onlyRedirected(Path jar, Path distJava, String cls, String name, String desc, String from, String to, int n)
            throws Exception {
        String v = methodText(methodFromJar(jar, cls, name, desc));
        int count = 0;
        for (int at = v.indexOf(insnLine(from)); at >= 0; at = v.indexOf(insnLine(from), at + 1)) {
            count++;
        }
        return count == n && methodText(method(distJava, cls, name, desc)).equals(v.replace(insnLine(from), insnLine(to)));
    }

    /** W105–W107：42.22.2 原版本體。helper 靠這些方法的呼叫順序與執行緒假設（見 checkEntityEngineGuard）。 */
    static final String[][] ENTITY_ENGINE_LOCKED = {
            {"zombie/entity/GameEntityManager", "UnregisterEntity", "(Lzombie/entity/GameEntity;Z)V",
                    "87b74d9c23e4bc3193441f1c9c2f666a1842085fd03984456bc42d6ae32b0215"},
            {"zombie/entity/GameEntityManager", "RegisterEntity", "(Lzombie/entity/GameEntity;)V",
                    "9cd9eea6624a320b0511c79f3b00766c51319f90e9f440288f327471615005da"},
            {"zombie/entity/Engine", "addEntity", "(Lzombie/entity/GameEntity;)Z",
                    "cab93f888754632e1692cad8763199ced375a639f4326aafed2926c573d98c0f"},
            {"zombie/entity/Engine", "removeEntity", "(Lzombie/entity/GameEntity;)V",
                    "cb3279c9880af0a68d1f3a1cdd5a508db59b0146447f2ae98bb604fa9c1ce065"},
            {"zombie/entity/EngineEntityManager", "addEntity", "(Lzombie/entity/GameEntity;)V",
                    "e76fa1496ffd57cdb23d8f668deec3ec4f6d47458cccd1ddb258e95f9b66530b"},
            {"zombie/entity/EngineEntityManager", "removeEntity", "(Lzombie/entity/GameEntity;)V",
                    "0d4af4dcaac76b59a1ec98309e69d15cc903a3548b716c0a52f1f69cb2eb8eef"},
            {"zombie/entity/EngineEntityManager", "processPendingOperations", "()V",
                    "d77d6df098770bfc7457f5cdae7492d2aa14974911b5c17b3fa353b5a0857d64"},
            {"zombie/entity/EngineEntityManager", "addEntityInternal", "(Lzombie/entity/GameEntity;)V",
                    "ab0a738e6eff0fa53f9ded233117354264cbb57a77600f7320040d71da94a3d9"},
            {"zombie/entity/EngineEntityManager", "removeEntityInternal", "(Lzombie/entity/GameEntity;)V",
                    "68fc71db498d9b9f4da701f2a59165068aee2985df38b4e31b02cf9b8cfc17ed"},
            {"zombie/entity/EngineEntityManager$EntityOperation", "reset", "()V",
                    "0b7fe192bdeccf359ac7ba0e3fbe9c3935b66deeae2c0a9b8030b2448ce81c68"},
            {"zombie/entity/util/SingleThreadPool", "obtain", "()Ljava/lang/Object;",
                    "026e6f8d76efccea533adfc7b99afbcec683931c56fb9990f84133f320328f47"},
            {"zombie/entity/util/SingleThreadPool", "free", "(Ljava/lang/Object;)V",
                    "2f01c6cd984cc4c4005cdfa8b4292b8150f65eb55a5b12b838afd87b0b77028d"},
            {"zombie/vehicles/BaseVehicle", "addAnimalInTrailer", "(Lzombie/characters/animals/IsoAnimal;)V",
                    "6453efbb72750d9271a172d37bcb22db0b57118b21e76a80a8ecdb0a237f59c0"},
            {"zombie/vehicles/VehiclesDB2$MainThread", "update", "()V",
                    "6644e3ed9954c614a9f7c4e7ebb7d1de38f09625833879c32f2d8fcbe6127b81"},
            {"zombie/vehicles/VehiclesDB2$WorldStreamerThread", "update", "()V",
                    "e1b7a599a0192898d6871a59ebdf6c0139e703516f21fa227aab05aff552ebed"},
    };

    /**
     * W105 非主執行緒的 engine 登記／移除排回主執行緒、W106 待處理佇列單筆壞資料不卡主迴圈、W107 背景載車的拖車動物排回主執行緒
     * （docs/patches.md 2dm、2dn、2do）：存在理由（任一項變紅＝官方行為變了，先重估撤刀，不改斷言）、呼叫點清冊、同形手術、helper 契約。
     */
    static int checkEntityEngineGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String eng = "zombie/entity/Engine";
        String eem = "zombie/entity/EngineEntityManager";
        String mgr = "zombie/entity/GameEntityManager";
        String g = "zombie/entity/MdcEntityEngineGuard";
        String t = "zombie/mdc/TrailerAnimalDefer";
        String veh = "zombie/vehicles/BaseVehicle";
        String item = "zombie/vehicles/VehiclesDB2$QueueLoadChunk";
        String ge = "Lzombie/entity/GameEntity;";
        String unregDesc = "(" + ge + "Z)V";
        String unreg = methodText(methodFromJar(jar, mgr, "UnregisterEntity", unregDesc));
        int engRemoveAt = unreg.indexOf(insnLine("INVOKEVIRTUAL " + eng + ".removeEntity (" + ge + ")V"));
        failed += check("W105 存在理由：原版 UnregisterEntity 先呼叫 Engine.removeEntity、之後才讀 addedToEntityManager（不看是否登記過）",
                engRemoveAt >= 0 && engRemoveAt < unreg.indexOf("GETFIELD zombie/entity/GameEntity.addedToEntityManager"));
        failed += shaLocks(jar, "W105–W107", ENTITY_ENGINE_LOCKED);
        failed += check("W105 呼叫點清冊：Engine.addEntity／removeEntity／update 各只有 GameEntityManager 一處（改道點就是全部入口）",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, eng, "addEntity", "(" + ge + ")Z").equals(List.of(mgr + ".RegisterEntity(" + ge + ")V"))
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, eng, "removeEntity", "(" + ge + ")V").equals(List.of(mgr + ".UnregisterEntity" + unregDesc))
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, eng, "update", "()V").equals(List.of(mgr + ".Update()V")));
        failed += check("W106 死碼鎖：Engine.removeAllEntities 全 jar 沒有呼叫者（processPendingOperations 的 RemoveAll 分支不會跑）",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, eng, "removeAllEntities", "()V").isEmpty()
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, eem, "removeAllEntities", "()V").equals(List.of(eng + ".removeAllEntities()V"))
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, eem, "removeAllEntities", "(Lzombie/entity/util/ImmutableArray;)V")
                        .equals(List.of(eem + ".removeAllEntities()V")));
        String loadDesc = "(Ljava/nio/ByteBuffer;IZ)V";
        // 背景載車只有 QueueLoadChunk（伺服器）一條會在之後跑到 processMain 排空點；另兩條背景路徑只在單機／客戶端：
        // QueueLoadVehiclesInMeta 由 IngameState.enter 在 !GameServer.server 時排、WorldStreamerThread 由客戶端 WorldStreamer 呼叫；
        // VehicleFullUpdatePacket.parse 在主執行緒（照原版當下執行）。清冊變了就重估排空點。
        List<String> loaders = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, veh, "load", "(Ljava/nio/ByteBuffer;I)V");
        List<String> metaLoaders = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/VehiclesDB2", "loadVehiclesInMeta", "()V");
        List<String> streamLoaders = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, "zombie/vehicles/VehiclesDB2", "loadChunk", "(Lzombie/iso/IsoChunk;)V");
        String fullUpdate = "zombie/network/packets/vehicle/VehicleFullUpdatePacket.parse(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        String db2 = "zombie/vehicles/VehiclesDB2$";
        failed += check("W107 呼叫點清冊：BaseVehicle.load(ByteBuffer,int) 的呼叫者 " + loaders + "；loadVehiclesInMeta 的呼叫者 " + metaLoaders
                        + "；VehiclesDB2.loadChunk(IsoChunk) 的呼叫者 " + streamLoaders,
                loaders.equals(List.of(fullUpdate, fullUpdate, db2 + "QueueLoadChunk.vehicleLoaded(L" + db2 + "VehicleBuffer;)V",
                        db2 + "QueueLoadVehiclesInMeta.vehicleLoaded(L" + db2 + "VehicleBuffer;)V",
                        db2 + "WorldStreamerThread.vehicleLoaded(Lzombie/iso/IsoChunk;L" + db2 + "VehicleBuffer;)V"))
                && metaLoaders.equals(List.of("zombie/gameStates/IngameState.enter()V"))
                && !streamLoaders.isEmpty() && streamLoaders.stream().allMatch(c -> c.startsWith("zombie/iso/WorldStreamer.")));

        String mgrSave = methodText(methodFromJar(jar, mgr, "Save", "()V"));
        failed += check("W105 手術後：RegisterEntity 的 Engine.addEntity 改道，其餘指令不變",
                onlyRedirected(jar, distJava, mgr, "RegisterEntity", "(" + ge + ")V", "INVOKEVIRTUAL " + eng + ".addEntity (" + ge + ")Z",
                        "INVOKESTATIC " + g + ".addEntity (L" + eng + ";" + ge + ")Z", 1));
        failed += check("W105 手術後：UnregisterEntity 的 Engine.removeEntity 改道，其餘指令不變",
                onlyRedirected(jar, distJava, mgr, "UnregisterEntity", unregDesc, "INVOKEVIRTUAL " + eng + ".removeEntity (" + ge + ")V",
                        "INVOKESTATIC " + g + ".removeEntity (L" + eng + ";" + ge + ")V", 1));
        failed += check("W105 手術後：Update 的 Engine.update 改道，其餘指令不變",
                onlyRedirected(jar, distJava, mgr, "Update", "()V", "INVOKEVIRTUAL " + eng + ".update ()V",
                        "INVOKESTATIC " + g + ".update (L" + eng + ";)V", 1));
        failed += check("W105 手術後：Save 頭部恰一個 beforeSave，其餘指令不變；GameEntityManager 其餘方法不變",
                headCallSlotsOk(method(distJava, mgr, "Save", "()V"), g, "beforeSave", "()V")
                // Save 有 try-catch，methodText 開頭是 TRYCATCHBLOCK 列、頭部呼叫排在它們之後：拿掉那一行後與原版相同
                && methodText(method(distJava, mgr, "Save", "()V")).replace(insnLine("INVOKESTATIC " + g + ".beforeSave ()V"), "").equals(mgrSave)
                && otherMethodsSame(jar, distJava, mgr, "RegisterEntity", "(" + ge + ")V", "UnregisterEntity", unregDesc,
                        "Update", "()V", "Save", "()V"));
        String pending = methodText(methodFromJar(jar, eem, "processPendingOperations", "()V"));
        String applyDesc = "(L" + eem + ";" + ge + ")V";
        failed += check("W106 手術後：processPendingOperations 的 addEntityInternal 1 處、removeEntityInternal 2 處改道，其餘指令不變；"
                        + "EngineEntityManager 其餘方法不變（add/removeEntityInternal 另有 FastIdentityArrayRemoval 手術）",
                methodText(method(distJava, eem, "processPendingOperations", "()V")).equals(pending
                        .replace(insnLine("INVOKEVIRTUAL " + eem + ".addEntityInternal (" + ge + ")V"), insnLine("INVOKESTATIC " + g + ".applyAdd " + applyDesc))
                        .replace(insnLine("INVOKEVIRTUAL " + eem + ".removeEntityInternal (" + ge + ")V"), insnLine("INVOKESTATIC " + g + ".applyRemove " + applyDesc)))
                && countExactCalls(methodFromJar(jar, eem, "processPendingOperations", "()V"), Opcodes.INVOKEVIRTUAL, eem, "addEntityInternal", "(" + ge + ")V") == 1
                && countExactCalls(methodFromJar(jar, eem, "processPendingOperations", "()V"), Opcodes.INVOKEVIRTUAL, eem, "removeEntityInternal", "(" + ge + ")V") == 2
                && otherMethodsSame(jar, distJava, eem, "processPendingOperations", "()V", "addEntityInternal", "(" + ge + ")V",
                        "removeEntityInternal", "(" + ge + ")V"));
        String itemMain = methodText(methodFromJar(jar, item, "processMain", "()V"));
        failed += check("W107 手術後：BaseVehicle.load 的 2 個 addAnimalInTrailer(IsoAnimal) 改道、QueueLoadChunk.processMain 頭部 beforeLoadChunkMain，"
                        + "其餘指令不變；QueueLoadChunk 其餘方法不變",
                onlyRedirected(jar, distJava, veh, "load", loadDesc, "INVOKEVIRTUAL " + veh + ".addAnimalInTrailer (Lzombie/characters/animals/IsoAnimal;)V",
                        "INVOKESTATIC " + t + ".addAnimalInTrailer (L" + veh + ";Lzombie/characters/animals/IsoAnimal;)V", 2)
                && headCallSlotsOk(method(distJava, item, "processMain", "()V"), t, "beforeLoadChunkMain", "()V")
                && methodText(method(distJava, item, "processMain", "()V")).equals(insnLine("INVOKESTATIC " + t + ".beforeLoadChunkMain ()V") + itemMain)
                && otherMethodsSame(jar, distJava, item, "processMain", "()V"));

        for (String helper : new String[] {g, t}) {
            ClassNode hn = classNode(distJava, helper);
            String bad = logHandlerViolations(hn);
            failed += check(helper + " helper 契約：catch 只有 RuntimeException／LinkageError（沒有 Throwable、Error、catch-all），"
                    + "每個 DebugLog.log 都在 RuntimeException＋LinkageError 的 try 內" + bad, bad.isEmpty());
        }
        ClassNode gn = classNode(distJava, g);
        boolean onlyRte = true;
        for (String[] m : new String[][] {{"applyAdd", applyDesc}, {"applyRemove", applyDesc}, {"drain", "()V"}}) {
            MethodNode mn = declaredMethod(gn, m[0], m[1]);
            onlyRte &= mn != null && !mn.tryCatchBlocks.isEmpty()
                    && mn.tryCatchBlocks.stream().allMatch(tc -> "java/lang/RuntimeException".equals(tc.type));
        }
        MethodNode tDrain = declaredMethod(classNode(distJava, t), "drain", "()V");
        failed += check("W106／W107 包原版呼叫的 try 只接 RuntimeException（Error、LinkageError 照常外拋）",
                onlyRte && tDrain != null && tDrain.tryCatchBlocks.stream()
                        .filter(tc -> !"java/lang/LinkageError".equals(tc.type)).allMatch(tc -> "java/lang/RuntimeException".equals(tc.type)));
        ClassNode widened = classNode(distJava, g);
        ClassNode unguarded = classNode(distJava, g);
        MethodNode wApply = declaredMethod(widened, "applyRemove", applyDesc);
        MethodNode uBeat = declaredMethod(unguarded, "beat", "()V");
        boolean mutable = wApply != null && !wApply.tryCatchBlocks.isEmpty() && uBeat != null && !uBeat.tryCatchBlocks.isEmpty();
        if (mutable) {
            wApply.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            uBeat.tryCatchBlocks.clear();
        }
        failed += check("W105／W106 例外型別鎖負對照：applyRemove 的 catch 放寬成 Throwable、beat 的 log 拿掉 try 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(unguarded).isEmpty());
        return failed;
    }

    // W82（checkLightSettings）已於 42.23.0-RC2 退役（官方已修：SyncCustomLightSettingsPacket.parse 不再寫入 IsoLightSwitch，
    // processServer 只允許近距打掉燈泡並觸發 AntiCheat.HitLongDistance）

    /**
     * W83 原版本體 SHA 鎖（去 debug 的 methodText SHA-256，42.21）：{owner, name, desc, sha}。第一筆必須是 updateLOS（負對照用）。
     * 範圍＝視窗外物件在原版迴圈裡實際會到達的方法（javap 42.21 逐分支對過）：迴圈本身、ServerLOS 的視窗判斷／找 PlayerData／BusyInMain 包夾、
     * 迴圈頭的讀取（getX/Y/Z、DistanceTo、getCurrentSquare、tryCastTo）、isSeeEveryone、grapple-only 分支（isReanimatedForGrappleOnly、
     * getGrappledBy 經 IGrappleableWrapper default → getWrappedGrappleable → BaseGrappleable）、目標是玩家時讀的 ServerOptions 布林選項、
     * isAsleep、getDetectionRange 與它呼叫的三個讀取、getAttachedAnimals，以及遠處分支與 grapple-only 分支的 alpha 方法。
     * 42.22.2 對版：只有 updateLOS 變了（42.21 SHA 854e9828…），重估後換釘——迴圈前 lastNumChasingZombies／numChasingZombies
     * 兩筆寫入改在 !GameServer.server 守衛下（伺服器不再寫），迴圈內只有「看得到的殭屍」分支裡 music 統計四段的區塊排列對調
     * （moving／not-moving 判定與寫入欄位不變）；迴圈呼叫多重集合 66 個不變，視窗外物件到達的路徑不變。其餘 32 筆與 42.21 相同。
     */
    static final String[][] PLAYER_LOS_LOCKED = {
        {"zombie/characters/IsoPlayer", "updateLOS", "()V", "4dda69b3d9e9ba99535e35cb80e2c76042105126e8ee02882a2525fd080cd118"},
        {"zombie/network/ServerLOS", "isCouldSee", "(Lzombie/characters/IsoPlayer;Lzombie/iso/IsoGridSquare;)Z", "7c2e5124596645d58413540f8a35d00fa356abede60b0139f564bddf7394a456"},
        {"zombie/network/ServerLOS", "findData", "(Lzombie/characters/IsoPlayer;)Lzombie/network/ServerLOS$PlayerData;", "a37f7ed5bdff485ee61523be7c56aabc3286ea57ebc2fd8a3f6d632ca2525ff6"},
        {"zombie/network/ServerLOS", "updateLOS", "(Lzombie/characters/IsoPlayer;)V", "fb7dc6893c6b70523dbbc0c818340aa58053393c8a97bf7a96d49f2d2d9215b2"},
        {"zombie/iso/IsoObject", "getCell", "()Lzombie/iso/IsoCell;", "d7e199011eb1c053db4fb34410ab4e7ed4534c41402ce9b160b399bd251f844c"},
        {"zombie/iso/IsoCell", "getObjectList", "()Ljava/util/Set;", "6249da7f730e2a7ff2b3e3519d98248fc69b18312a9666ce75eb2464a9075461"},
        {"zombie/iso/IsoMovingObject", "getX", "()F", "edbc512096331d3265c0e040ca765aa6c20a7c70f3f1ff8f774ff854b0cd7b3c"},
        {"zombie/iso/IsoMovingObject", "getY", "()F", "03571cdb95c00cdc51ab7b673869061dc23a0bd5c745e2e996055cca8331b2bb"},
        {"zombie/iso/IsoMovingObject", "getZ", "()F", "028d6aafaa62a9a568ca08ea3ff8451fc3f7d53e5ba852f89b834f68912fca12"},
        {"zombie/iso/IsoMovingObject", "getCurrentSquare", "()Lzombie/iso/IsoGridSquare;", "0a067d261e92752fd248a434b46b9d5e364d026db227d8b9beb86af3f26bcb20"},
        {"zombie/iso/IsoUtils", "DistanceTo", "(FFFF)F", "320486c281cf7912407ef4fdf18bcd93db619e3735e58957ad27d3918b417525"},
        {"zombie/util/Type", "tryCastTo", "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", "7da8245a0ef96bbe1a2305b783c95efe2ca0dc4402a563fac7b76e4684de0f34"},
        {"zombie/characters/IsoPlayer", "isSeeEveryone", "()Z", "b478ec8eb6019eed035cc1bc9f41400172881efbbec96986eb209c8a6c146a6f"},
        {"zombie/characters/IsoPlayer", "getAttachedAnimals", "()Ljava/util/List;", "adfad63f8089a305a49f9a6efa301660bd46bddbef64c3e525f867d2786c7cf8"},
        {"zombie/characters/IsoPlayer", "getPlayerIndex", "()I", "9d52b10d0b82d967144351d75a29162126f00456565c1da587fb88e4c6a368b6"},
        {"zombie/characters/IsoGameCharacter", "isAsleep", "()Z", "421df3d5f552be9ee70370d8da649432e6ca12d9f0c8d43995ce8625539c39cd"},
        {"zombie/characters/IsoGameCharacter", "getDetectionRange", "()F", "d7ee1ff93517bba25e03930aeee9b0dc67739569c490359f5711030d0d5aafbf"},
        {"zombie/characters/IsoGameCharacter", "getWornItemsHearingMultiplier", "()F", "38d562eb28f9f90f39b914c664547765de9b393ebc7a75e0f11a85bdf622077e"},
        {"zombie/characters/traits/CharacterTraits", "get", "(Lzombie/scripting/objects/CharacterTrait;)Z", "a5f86fbbbb7f242d8b7d39340d2b3ee58429aec5aa79e103714f61b87efe7a26"},
        {"zombie/characters/Stats", "get", "(Lzombie/characters/CharacterStat;)F", "3542a17f74d28483eb328bd3fa211f76be9bb880c5a90642721e7cf86ff75d16"},
        {"zombie/characters/IsoZombie", "isReanimatedForGrappleOnly", "()Z", "de8ed6dcc1712907867193ab423eed868f919bd783701fee6dae7cc7b91b0197"},
        {"zombie/core/skinnedmodel/IGrappleableWrapper", "getGrappledBy", "()Lzombie/core/skinnedmodel/IGrappleable;", "30ee0a7eeef585397e5a45c20193a34f56aceace3bbb089a5ed17e9290f05037"},
        {"zombie/characters/IsoGameCharacter", "getWrappedGrappleable", "()Lzombie/core/skinnedmodel/IGrappleable;", "f1667e890f44701d4400c3afb9ab60e88a2f38cfc362b3d04a6ad63c4adffd72"},
        {"zombie/characters/IsoGameCharacter", "getWrappedGrappleable", "()Lzombie/core/skinnedmodel/BaseGrappleable;", "fd8f80972f9500402e00a4a3344c012e18b2655fbe2b803082ce08da3f054bd2"},
        {"zombie/core/skinnedmodel/BaseGrappleable", "getGrappledBy", "()Lzombie/core/skinnedmodel/IGrappleable;", "d6870eb809772ddd7002d4ac35b74b6566cea1aabf4fc1b73ea646bbf06083ba"},
        {"zombie/network/ServerOptions", "getInstance", "()Lzombie/network/ServerOptions;", "ed1c9669aaaab3bcc2574d00de87743a014a9d73491d1db19875001ed619038b"},
        {"zombie/config/BooleanConfigOption", "getValue", "()Z", "4266d7992c9660de67c01cad77064398d1cd32242cdb008275895899daa2a5da"},
        {"zombie/iso/IsoObject", "setAlpha", "(IF)V", "cdc30e75a73b9d37c34b1088f90e245ecba69d833bdee1a23e92c916cdb25a43"},
        {"zombie/iso/IsoObject", "setTargetAlpha", "(IF)V", "9a6de7749cd96465c91a68e17fbd7ea598c245469c3d9a9d4f41384dacc0d402"},
        {"zombie/iso/IsoObject", "setAlphaAndTarget", "(IF)V", "d4fca46bfd25232dd2cdc2f44fd4b31b2ef1ea8869d4a99409ce4502333ec409"},
        {"zombie/iso/IsoObject", "setAlphaAndTarget", "(F)V", "3fbff5c5a623ee2c07fb794125146b5059dbc16aafe867de649a89876ae81672"},
        {"zombie/iso/IsoObject", "getTargetAlpha", "(I)F", "e67c9faf3ea90e3dc28a926cf06c8351b8ea1d594929886d816e4c2eb1ae606b"},
        {"zombie/iso/IsoObject", "getTargetAlpha", "()F", "741df33d8771ab351d6d5290e5e35865a3c4abbfd6e694c99831bab38c91a402"},
    };

    /** W83 覆寫普查：IsoObject 子類（含 IsoObject 自己）中宣告這些方法的類別（42.21），{method, declarer}。 */
    static final String[][] PLAYER_LOS_DECLARERS = {
        {"getX()F", "zombie/iso/IsoObject"}, {"getX()F", "zombie/iso/IsoMovingObject"},
        {"getY()F", "zombie/iso/IsoObject"}, {"getY()F", "zombie/iso/IsoMovingObject"},
        {"getZ()F", "zombie/iso/IsoObject"}, {"getZ()F", "zombie/iso/IsoMovingObject"},
        {"getCurrentSquare()Lzombie/iso/IsoGridSquare;", "zombie/iso/IsoMovingObject"},
        {"setAlpha(IF)V", "zombie/iso/IsoObject"},
        {"setTargetAlpha(IF)V", "zombie/iso/IsoObject"},
        {"setAlphaAndTarget(IF)V", "zombie/iso/IsoObject"},
        {"setAlphaAndTarget(F)V", "zombie/iso/IsoObject"},
        {"getTargetAlpha(I)F", "zombie/iso/IsoObject"},
        {"getTargetAlpha()F", "zombie/iso/IsoObject"},
        {"getCell()Lzombie/iso/IsoCell;", "zombie/iso/IsoObject"},
        {"isReanimatedForGrappleOnly()Z", "zombie/characters/IsoZombie"},
        {"isAsleep()Z", "zombie/characters/IsoGameCharacter"},
        {"getDetectionRange()F", "zombie/characters/IsoGameCharacter"},
        {"getWornItemsHearingMultiplier()F", "zombie/characters/IsoGameCharacter"},
        {"getWrappedGrappleable()Lzombie/core/skinnedmodel/IGrappleable;", "zombie/characters/IsoGameCharacter"},
        // IsoDeadBody 也實作 IGrappleableWrapper，但 grapple-only 分支只對 tryCastTo(IsoZombie) 的結果呼叫 getGrappledBy（IsoZombie 是 final）
        {"getWrappedGrappleable()Lzombie/core/skinnedmodel/IGrappleable;", "zombie/iso/objects/IsoDeadBody"},
        {"isSeeEveryone()Z", "zombie/characters/IsoPlayer"},
        {"getAttachedAnimals()Ljava/util/List;", "zombie/characters/IsoPlayer"},
    };

    /**
     * W83：42.21 原版 updateLOS 迴圈本體（迭代器存入 slot 9 之後到迴圈出口）的呼叫多重集合（opcode 182 virtual／184 static／185 interface）。
     * 只當診斷：本體由 {@link #PLAYER_LOS_LOCKED} 的 SHA 鎖住（呼叫集合不變、多一筆欄位寫入也會紅）。
     */
    static final String PLAYER_LOS_LOOP_INVOKES = """
            182 java/util/Stack.add(Ljava/lang/Object;)Z
            182 java/util/Stack.add(Ljava/lang/Object;)Z
            182 java/util/Stack.contains(Ljava/lang/Object;)Z
            182 zombie/GameTime.setMultiplier(F)V
            182 zombie/characters/IsoGameCharacter.TestIfSeen(ILzombie/characters/IsoPlayer;)Z
            182 zombie/characters/IsoGameCharacter.isInvisible()Z
            182 zombie/characters/IsoGameCharacter.setAlphaAndTarget(IF)V
            182 zombie/characters/IsoGameCharacter.setTargetAlpha(IF)V
            182 zombie/characters/IsoPlayer.DistToProper(Lzombie/iso/IsoObject;)F
            182 zombie/characters/IsoPlayer.DistToProper(Lzombie/iso/IsoObject;)F
            182 zombie/characters/IsoPlayer.TestZombieSpotPlayer(Lzombie/iso/IsoMovingObject;)V
            182 zombie/characters/IsoPlayer.TestZombieSpotPlayer(Lzombie/iso/IsoMovingObject;)V
            182 zombie/characters/IsoPlayer.getAttachedAnimals()Ljava/util/List;
            182 zombie/characters/IsoPlayer.getCurrentSquare()Lzombie/iso/IsoGridSquare;
            182 zombie/characters/IsoPlayer.getDetectionRange()F
            182 zombie/characters/IsoPlayer.getRole()Lzombie/characters/Role;
            182 zombie/characters/IsoPlayer.isAsleep()Z
            182 zombie/characters/IsoPlayer.isGhostMode()Z
            182 zombie/characters/IsoPlayer.isSeeEveryone()Z
            182 zombie/characters/IsoPlayer.setTargetAlpha(IF)V
            182 zombie/characters/IsoZombie.canSeeHeadSquare(Lzombie/characters/IsoPlayer;)Z
            182 zombie/characters/IsoZombie.couldSeeHeadSquare(Lzombie/characters/IsoPlayer;)Z
            182 zombie/characters/IsoZombie.getGrappledBy()Lzombie/core/skinnedmodel/IGrappleable;
            182 zombie/characters/IsoZombie.isCurrentState(Lzombie/ai/State;)Z
            182 zombie/characters/IsoZombie.isCurrentState(Lzombie/ai/State;)Z
            182 zombie/characters/IsoZombie.isCurrentState(Lzombie/ai/State;)Z
            182 zombie/characters/IsoZombie.isFakeDead()Z
            182 zombie/characters/IsoZombie.isReanimatedForGrappleOnly()Z
            182 zombie/characters/IsoZombie.isSceneCulled()Z
            182 zombie/characters/Role.hasCapability(Lzombie/characters/Capability;)Z
            182 zombie/iso/IsoGridSquare.getCanSee(I)Z
            182 zombie/iso/IsoGridSquare.getRoom()Lzombie/iso/areas/IsoRoom;
            182 zombie/iso/IsoGridSquare.getRoom()Lzombie/iso/areas/IsoRoom;
            182 zombie/iso/IsoGridSquare.isCanSee(I)Z
            182 zombie/iso/IsoGridSquare.isCouldSee(I)Z
            182 zombie/iso/IsoMovingObject.getCurrentSquare()Lzombie/iso/IsoGridSquare;
            182 zombie/iso/IsoMovingObject.getTargetAlpha()F
            182 zombie/iso/IsoMovingObject.getTargetAlpha(I)F
            182 zombie/iso/IsoMovingObject.getX()F
            182 zombie/iso/IsoMovingObject.getY()F
            182 zombie/iso/IsoMovingObject.getZ()F
            182 zombie/iso/IsoMovingObject.setAlpha(IF)V
            182 zombie/iso/IsoMovingObject.setAlphaAndTarget(F)V
            182 zombie/iso/IsoMovingObject.setAlphaAndTarget(IF)V
            182 zombie/iso/IsoMovingObject.setTargetAlpha(IF)V
            182 zombie/network/ServerLOS.isCouldSee(Lzombie/characters/IsoPlayer;Lzombie/iso/IsoGridSquare;)Z
            182 zombie/network/ServerOptions$BooleanServerOption.getValue()Z
            182 zombie/ui/SpeedControls.SetCurrentGameSpeed(I)V
            184 zombie/ai/states/LungeState.instance()Lzombie/ai/states/LungeState;
            184 zombie/ai/states/PathFindState.instance()Lzombie/ai/states/PathFindState;
            184 zombie/ai/states/WalkTowardState.instance()Lzombie/ai/states/WalkTowardState;
            184 zombie/core/math/PZMath.fastfloor(F)I
            184 zombie/core/math/PZMath.fastfloor(F)I
            184 zombie/core/math/PZMath.fastfloor(F)I
            184 zombie/core/math/PZMath.fastfloor(F)I
            184 zombie/iso/IsoUtils.DistanceTo(FFFF)F
            184 zombie/network/ServerOptions.getInstance()Lzombie/network/ServerOptions;
            184 zombie/ui/UIManager.getSpeedControls()Lzombie/ui/SpeedControls;
            184 zombie/util/Type.tryCastTo(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            184 zombie/util/Type.tryCastTo(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            184 zombie/util/Type.tryCastTo(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            184 zombie/util/Type.tryCastTo(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            184 zombie/util/Type.tryCastTo(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;
            185 java/util/Iterator.hasNext()Z
            185 java/util/Iterator.next()Ljava/lang/Object;
            185 java/util/List.contains(Ljava/lang/Object;)Z""";

    /**
     * W83 玩家 LOS 過濾迭代器（docs/patches.md 2cr）：原版前提（任一項變紅＝TIS 改了 updateLOS／ServerLOS 的語意，先重新分析
     * 等價或撤刀，不改斷言讓它變綠）、同形手術、helper 契約。
     */
    static int checkPlayerLosFilter(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String player = "zombie/characters/IsoPlayer";
        String los = "zombie/network/ServerLOS";
        String pd = los + "$PlayerData";
        String status = los + "$UpdateStatus";
        String helper = "zombie/mdc/PlayerLosFilter";
        String cellDesc = "()Lzombie/iso/IsoCell;";
        String itDesc = "()Ljava/util/Iterator;";
        String iter = "java/util/Iterator";
        MethodNode v = methodFromJar(jar, player, "updateLOS", "()V");
        AbstractInsnNode getCell = firstCall(v, Opcodes.INVOKEVIRTUAL, player, "getCell", cellDesc);
        AbstractInsnNode objList = getCell == null ? null : nextReal(getCell);
        AbstractInsnNode setIt = objList == null ? null : nextReal(objList);
        AbstractInsnNode store9 = setIt == null ? null : nextReal(setIt);
        int astore9 = 0;
        boolean load9Ok = true;
        for (AbstractInsnNode in : v.instructions) {
            if (isVar(in, Opcodes.ASTORE, 9)) {
                astore9++;
            } else if (isVar(in, Opcodes.ALOAD, 9)) {
                AbstractInsnNode use = nextReal(in);
                load9Ok &= isCall(use, Opcodes.INVOKEINTERFACE, iter, "hasNext", "()Z")
                        || isCall(use, Opcodes.INVOKEINTERFACE, iter, "next", "()Ljava/lang/Object;");
            }
        }
        failed += check("W83 vanilla 前提：updateLOS 恰 1 個 IsoPlayer.getCell()、1 個 Set.iterator()，依序 aload_0→getCell→IsoCell.getObjectList"
                        + "→Set.iterator→astore 9（直線、無分支）；迭代器只存 slot 9 一次，每個 aload 9 緊接 Iterator.hasNext／next",
                countExactCalls(v, Opcodes.INVOKEVIRTUAL, player, "getCell", cellDesc) == 1
                && countExactCalls(v, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", itDesc) == 1
                && isVar(prevRealOrNull(getCell), Opcodes.ALOAD, 0)
                && isCall(objList, Opcodes.INVOKEVIRTUAL, "zombie/iso/IsoCell", "getObjectList", "()Ljava/util/Set;")
                && isCall(setIt, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", itDesc)
                && isVar(store9, Opcodes.ASTORE, 9) && astore9 == 1 && load9Ok);
        // 迴圈本體的呼叫多重集合（診斷用：SHA 鎖紅時印出它，看是不是呼叫變了）
        String loopText = playerLosLoopInvokes(v);
        failed += check("W83 vanilla 前提（診斷）：迴圈本體的呼叫多重集合與 42.21 相同（" + loopText.lines().count() + " 個）",
                loopText.equals(PLAYER_LOS_LOOP_INVOKES));
        if (!loopText.equals(PLAYER_LOS_LOOP_INVOKES)) {
            System.out.println("  實際迴圈呼叫：\n" + loopText);
        }
        // 原版本體 SHA 鎖：updateLOS 本身、ServerLOS 三個方法、略過路徑上會走到的讀取與 alpha 方法（去 debug 的 methodText）
        StringBuilder shaDrift = new StringBuilder();
        for (String[] m : PLAYER_LOS_LOCKED) {
            String got = sha256Hex(debuglessMethodText(jar, m[0], m[1], m[2]));
            if (!got.equals(m[3])) {
                shaDrift.append("\n    {\"").append(m[0]).append("\", \"").append(m[1]).append("\", \"").append(m[2])
                        .append("\", \"").append(got).append("\"},");
            }
        }
        failed += check("W83 vanilla 前提：" + PLAYER_LOS_LOCKED.length + " 個原版方法本體（去 debug 的 methodText SHA-256）與鎖定值相同（42.21 起；updateLOS 於 42.22.2 重估換釘）"
                        + "（變了＝重新分析略過的物件是否仍只有純讀取與伺服器 no-op，不改 SHA 讓它變綠）",
                shaDrift.length() == 0);
        if (shaDrift.length() > 0) {
            System.out.println("  漂移的方法（實際 SHA）：" + shaDrift);
        }
        // 負對照：在記憶體裡的原版 updateLOS 迴圈頭（astore 10 之後）插一筆欄位寫入，呼叫集合不變、SHA 鎖必須變紅
        ClassNode vNode = new ClassNode();
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            new ClassReader(jf.getInputStream(jf.getJarEntry(player + ".class")).readAllBytes()).accept(vNode, ClassReader.SKIP_DEBUG);
        }
        MethodNode mutated = declaredMethod(vNode, "updateLOS", "()V");
        String lockedSha = PLAYER_LOS_LOCKED[0][3];
        boolean shaBefore = sha256Hex(methodText(mutated)).equals(lockedSha);
        AbstractInsnNode store10 = null;
        for (AbstractInsnNode in : mutated.instructions) {
            if (isVar(in, Opcodes.ASTORE, 10) && store10 == null) {
                store10 = in;
            }
        }
        InsnList write = new InsnList();
        write.add(new VarInsnNode(Opcodes.ALOAD, 0));
        write.add(new InsnNode(Opcodes.ICONST_1));
        write.add(new FieldInsnNode(Opcodes.PUTFIELD, player, "ticksSinceSeenZombie", "I"));
        if (store10 != null) {
            mutated.instructions.insert(store10, write);
        }
        failed += check("W83 SHA 鎖負對照：原版 updateLOS 迴圈頭插一筆 putfield ticksSinceSeenZombie（呼叫多重集合照舊相同）→ SHA 鎖變紅",
                PLAYER_LOS_LOCKED[0][1].equals("updateLOS") && shaBefore && store10 != null
                        && playerLosLoopInvokes(mutated).equals(PLAYER_LOS_LOOP_INVOKES)
                        && !sha256Hex(methodText(mutated)).equals(lockedSha));
        // couldSee（slot 20）在伺服器路徑只來自 ServerLOS.isCouldSee(this, sq)；canSee（slot 21）先等於 couldSee，只在 bClient／!bServer 守衛下重寫
        AbstractInsnNode serverSee = firstCall(v, Opcodes.INVOKEVIRTUAL, los, "isCouldSee",
                "(L" + player + ";Lzombie/iso/IsoGridSquare;)Z");
        List<AbstractInsnNode> st21 = new ArrayList<>();
        for (AbstractInsnNode in : v.instructions) {
            if (isVar(in, Opcodes.ISTORE, 21)) {
                st21.add(in);
            }
        }
        boolean canSeeGuards = st21.size() == 4 && isVar(prevReal(st21.get(0)), Opcodes.ILOAD, 20)
                && guardedBy(v, st21.get(0), st21.get(1), 2, Opcodes.IFEQ, st21.get(1), st21.get(2))
                && guardedBy(v, st21.get(1), st21.get(2), 1, Opcodes.IFNE, st21.get(3), null);
        failed += check("W83 vanilla 前提：伺服器路徑 couldSee＝ServerLOS.isCouldSee(this, current)（恰 1 次，aload_0／aload 15 → istore 20），"
                        + "canSee（slot 21）先取 couldSee、其餘 3 次寫入只在 iload_2（bClient）ifeq 與 iload_1（bServer）ifne 守衛下",
                countCalls(v, los, "isCouldSee") == 1 && serverSee != null
                && isVar(prevReal(serverSee), Opcodes.ALOAD, 15) && isVar(prevReal(prevReal(serverSee)), Opcodes.ALOAD, 0)
                && isVar(nextReal(serverSee), Opcodes.ISTORE, 20) && canSeeGuards);
        // ServerLOS.isCouldSee 視窗指紋
        MethodNode see = methodFromJar(jar, los, "isCouldSee", "(L" + player + ";Lzombie/iso/IsoGridSquare;)Z");
        AbstractInsnNode sizeZ = null;
        for (AbstractInsnNode in : see.instructions) {
            if (isField(in, Opcodes.GETSTATIC, "zombie/iso/LosUtil", "sizeZ", "I") && sizeZ == null) {
                sizeZ = in;
            }
        }
        failed += check("W83 vanilla 前提：ServerLOS.isCouldSee 指紋——findData 1 次、bipush 48 ×2、bipush 96 ×2、LosUtil.sizeZ ×2（第一個接 iconst_2／idiv）、"
                        + "px／py／pz 與格子 x／y／z 各讀 1 次、visible 為 [[[Z",
                countExactCalls(see, Opcodes.INVOKEVIRTUAL, los, "findData", "(L" + player + ";)L" + pd + ";") == 1
                && countIntConst(see, 48) == 2 && countIntConst(see, 96) == 2
                && countExactFields(see, Opcodes.GETSTATIC, "zombie/iso/LosUtil", "sizeZ", "I") == 2
                && sizeZ != null && nextReal(sizeZ).getOpcode() == Opcodes.ICONST_2 && nextReal(nextReal(sizeZ)).getOpcode() == Opcodes.IDIV
                && countExactFields(see, Opcodes.GETFIELD, pd, "px", "I") == 1
                && countExactFields(see, Opcodes.GETFIELD, pd, "py", "I") == 1
                && countExactFields(see, Opcodes.GETFIELD, pd, "pz", "I") == 1
                && countExactFields(see, Opcodes.GETFIELD, "zombie/iso/IsoGridSquare", "x", "I") == 1
                && countExactFields(see, Opcodes.GETFIELD, "zombie/iso/IsoGridSquare", "y", "I") == 1
                && countExactFields(see, Opcodes.GETFIELD, "zombie/iso/IsoGridSquare", "z", "I") == 1
                && countExactFields(see, Opcodes.GETFIELD, pd, "visible", "[[[Z") == 1);
        ClassNode pdNode = classNodeFromJar(jar, pd);
        MethodNode findData = methodFromJar(jar, los, "findData", "(L" + player + ";)L" + pd + ";");
        failed += check("W83 vanilla 前提：PlayerData 欄位 player／status／px／py／pz／visible 型別不變、UpdateStatus.BusyInMain 存在、"
                        + "ServerLOS.playersMain 是 ArrayList；findData 由 0 往上取第一筆 player == p",
                hasField(pdNode, "player", "L" + player + ";") && hasField(pdNode, "status", "L" + status + ";")
                && hasField(pdNode, "px", "I") && hasField(pdNode, "py", "I") && hasField(pdNode, "pz", "I")
                && hasField(pdNode, "visible", "[[[Z")
                && hasField(classNodeFromJar(jar, status), "BusyInMain", "L" + status + ";")
                && hasField(classNodeFromJar(jar, los), "playersMain", "Ljava/util/ArrayList;")
                && hasField(classNodeFromJar(jar, los), "instance", "L" + los + ";")
                && firstReal(findData, 1)[0].getOpcode() == Opcodes.ICONST_0
                && countExactFields(findData, Opcodes.GETFIELD, pd, "player", "L" + player + ";") == 1
                && countOpcode(findData, Opcodes.IF_ACMPNE) == 1 && countOpcode(findData, Opcodes.IINC) == 1);
        // BusyInMain 只在 ServerLOS.updateLOS 呼叫 player.updateLOS() 期間；LOS 執行緒只對 WaitingInLOS 寫 px/py/pz
        MethodNode losUpdate = methodFromJar(jar, los, "updateLOS", "(L" + player + ";)V");
        AbstractInsnNode callLos = firstCall(losUpdate, Opcodes.INVOKEVIRTUAL, player, "updateLOS", "()V");
        AbstractInsnNode beforeCall = callLos == null ? null : prevReal(prevReal(callLos));
        AbstractInsnNode afterCall = callLos == null ? null : nextReal(nextReal(nextReal(callLos)));
        String losThread = los + "$LOSThread";
        MethodNode runInner = methodFromJar(jar, losThread, "runInner", "()V");
        AbstractInsnNode calc = firstCall(runInner, Opcodes.INVOKEVIRTUAL, losThread, "calcLOS", "(L" + pd + ";)V");
        boolean calcAfterWaiting = false;
        for (AbstractInsnNode in = calc; in != null; in = in.getPrevious()) {
            if (in instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IF_ACMPNE) {
                calcAfterWaiting = isField(prevReal(j), Opcodes.GETSTATIC, status, "WaitingInLOS", "L" + status + ";")
                        && runInner.instructions.indexOf(j.label) > runInner.instructions.indexOf(calc);
                break;
            }
        }
        Map<String, Integer> pxWriters = new java.util.TreeMap<>();
        for (String f : new String[]{"px", "py", "pz"}) {
            jarWideFieldRefs(jar, Opcodes.PUTFIELD, pd, f).forEach((k, n) -> pxWriters.merge(k, n, Integer::sum));
        }
        failed += check("W83 vanilla 前提：ServerLOS.updateLOS 在 player.updateLOS() 前把 status 設成 BusyInMain、之後設回 ReadyInMain，"
                        + "全 jar 只有它讀 BusyInMain；px／py／pz 只在 LOSThread.calcLOS 寫，calcLOS 只由 runInner 在 status==WaitingInLOS 時呼叫",
                callLos != null && countExactCalls(losUpdate, Opcodes.INVOKEVIRTUAL, player, "updateLOS", "()V") == 1
                && isField(beforeCall, Opcodes.PUTFIELD, pd, "status", "L" + status + ";")
                && isField(prevReal(beforeCall), Opcodes.GETSTATIC, status, "BusyInMain", "L" + status + ";")
                && isVar(prevReal(callLos), Opcodes.ALOAD, 1)
                && isField(afterCall, Opcodes.PUTFIELD, pd, "status", "L" + status + ";")
                && isField(prevReal(afterCall), Opcodes.GETSTATIC, status, "ReadyInMain", "L" + status + ";")
                && jarWideFieldRefs(jar, Opcodes.GETSTATIC, status, "BusyInMain")
                        .equals(Map.of(los + ".updateLOS", 1, status + ".$values", 1))
                && pxWriters.equals(Map.of(losThread + ".calcLOS", 3))
                && jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, losThread, "calcLOS", "(L" + pd + ";)V")
                        .equals(List.of(losThread + ".runInner()V"))
                && calcAfterWaiting);
        // 略過的物件在原版只做純讀取與伺服器 no-op：alpha 系列 server 守衛、getter 純讀取、全 jar IsoObject 子類零覆寫
        String obj = "zombie/iso/IsoObject";
        String mov = "zombie/iso/IsoMovingObject";
        MethodNode sat2 = methodFromJar(jar, obj, "setAlphaAndTarget", "(IF)V");
        MethodNode sat1 = methodFromJar(jar, obj, "setAlphaAndTarget", "(F)V");
        MethodNode gta0 = methodFromJar(jar, obj, "getTargetAlpha", "()F");
        failed += check("W83 vanilla 前提：setTargetAlpha(IF)／setAlpha(IF) 頭部 server guard、getTargetAlpha(I) server→1；setAlphaAndTarget(IF) 只呼叫"
                        + " setAlpha(IF)＋setTargetAlpha(IF)，setAlphaAndTarget(F)／getTargetAlpha() 只經 getPlayerIndex 轉呼叫兩參數版",
                checkServerGuardHead(methodFromJar(jar, obj, "setTargetAlpha", "(IF)V"))
                && checkServerGuardHead(methodFromJar(jar, obj, "setAlpha", "(IF)V"))
                && checkGetTargetAlphaGuard(methodFromJar(jar, obj, "getTargetAlpha", "(I)F"))
                && callNames(sat2).equals(List.of(obj + ".setAlpha", obj + ".setTargetAlpha"))
                && callNames(sat1).equals(List.of(player + ".getPlayerIndex", obj + ".setAlphaAndTarget"))
                && callNames(gta0).equals(List.of(player + ".getPlayerIndex", obj + ".getTargetAlpha")));
        List<String> watched = List.of("getX()F", "getY()F", "getZ()F", "getCurrentSquare()Lzombie/iso/IsoGridSquare;", "setAlpha(IF)V",
                "setTargetAlpha(IF)V", "setAlphaAndTarget(IF)V", "setAlphaAndTarget(F)V", "getTargetAlpha(I)F", "getTargetAlpha()F",
                "isReanimatedForGrappleOnly()Z", "isAsleep()Z", "getDetectionRange()F", "isSeeEveryone()Z",
                "getAttachedAnimals()Ljava/util/List;", "getCell()Lzombie/iso/IsoCell;",
                "getGrappledBy()Lzombie/core/skinnedmodel/IGrappleable;", "getWrappedGrappleable()Lzombie/core/skinnedmodel/IGrappleable;",
                "getWornItemsHearingMultiplier()F");
        JarIndex index = JarIndex.load(jar);
        Map<String, Set<String>> declarers = declarersUnder(index.classes(), obj, watched);
        Map<String, Set<String>> wantDeclarers = new java.util.TreeMap<>();
        for (String[] e : PLAYER_LOS_DECLARERS) {
            wantDeclarers.computeIfAbsent(e[0], k -> new java.util.TreeSet<>()).add(e[1]);
        }
        String grapple = "zombie/core/skinnedmodel/BaseGrappleable";
        Map<String, Set<String>> grappleDecl = declarersUnder(index.classes(), grapple,
                List.of("getGrappledBy()Lzombie/core/skinnedmodel/IGrappleable;"));
        // 迴圈讀的 ServerOptions 選項是 BooleanServerOption（直接繼承 BooleanConfigOption）：它與子類都不覆寫 getValue
        String boolOpt = "zombie/network/ServerOptions$BooleanServerOption";
        ClassNode boolNode = index.classes().get(boolOpt);
        Map<String, Set<String>> boolDecl = declarersUnder(index.classes(), boolOpt, List.of("getValue()Z"));
        boolean subOk = grappleDecl.equals(Map.of(watched.get(16), Set.of(grapple))) && boolDecl.isEmpty()
                && boolNode != null && "zombie/config/BooleanConfigOption".equals(boolNode.superName);
        boolean pureGetters = true;
        for (String[] g : new String[][]{{mov, "getX", "()F", "x"}, {mov, "getY", "()F", "y"}, {mov, "getZ", "()F", "z"},
                {mov, "getCurrentSquare", "()Lzombie/iso/IsoGridSquare;", "current"},
                {"zombie/iso/IsoCell", "getObjectList", "()Ljava/util/Set;", "objectList"}}) {
            MethodNode m = methodFromJar(jar, g[0], g[1], g[2]);
            AbstractInsnNode[] r = firstReal(m, 3);
            pureGetters &= realInsnCount(m) == 3 && isVar(r[0], Opcodes.ALOAD, 0)
                    && r[1] instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && fi.name.equals(g[3]);
        }
        failed += check("W83 vanilla 前提：全 jar IsoObject 子類（objectList 裡的 IsoMovingObject 都在內）對略過路徑上的讀取與 alpha 方法零覆寫"
                        + "（" + watched.size() + " 個方法的宣告者與 42.21 相同）、BaseGrappleable 子類不覆寫 getGrappledBy、"
                        + "ServerOptions$BooleanServerOption 直接繼承 BooleanConfigOption 且它與子類不覆寫 getValue；"
                        + "IsoMovingObject.getX/Y/Z／getCurrentSquare 與 IsoCell.getObjectList 是純欄位讀取",
                declarers.equals(wantDeclarers) && subOk && pureGetters);
        if (!declarers.equals(wantDeclarers) || !subOk) {
            System.out.println("  實際宣告者：" + declarers + "；BaseGrappleable 系：" + grappleDecl + "；BooleanServerOption 系：" + boolDecl
                    + "（super=" + (boolNode == null ? null : boolNode.superName) + "）");
        }
        // 負對照：多一個 IsoZombie 子類覆寫 setTargetAlpha(IF)V，普查必須抓到
        Map<String, ClassNode> withFake = new HashMap<>(index.classes());
        ClassNode fake = new ClassNode();
        fake.name = "zombie/mdc/W83FakeZombie";
        fake.superName = "zombie/characters/IsoZombie";
        fake.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "setTargetAlpha", "(IF)V", null, null));
        withFake.put(fake.name, fake);
        Map<String, Set<String>> fakeDecl = declarersUnder(withFake, obj, watched);
        failed += check("W83 覆寫普查負對照：多一個 IsoZombie 子類覆寫 setTargetAlpha(IF)V → 宣告者不同、普查變紅",
                !fakeDecl.equals(wantDeclarers) && fakeDecl.get("setTargetAlpha(IF)V").contains(fake.name));
        // 手術後：兩個呼叫同形改道，其餘指令與 frames 不變；IsoPlayer 其餘方法不變（updateInternal2 是 W91、postupdateInternal 是 W94 的命中點，
        // 分別由 checkVehicleUpdateCuts、checkAnimalCuts 鎖）
        MethodNode p = method(distJava, player, "updateLOS", "()V");
        String expected = methodText(v)
                .replace("INVOKEVIRTUAL " + player + ".getCell " + cellDesc,
                        "INVOKESTATIC " + helper + ".getCell (L" + player + ";)Lzombie/iso/IsoCell;")
                .replace("INVOKEINTERFACE java/util/Set.iterator " + itDesc + " (itf)",
                        "INVOKESTATIC " + helper + ".iterator (Ljava/util/Set;)Ljava/util/Iterator;");
        boolean othersSame = classNodeFromJar(jar, player).methods.stream()
                .filter(m -> !(m.name.equals("updateLOS") && m.desc.equals("()V"))
                        && !(m.name.equals("updateInternal2") && m.desc.equals("()Z"))
                        && !(m.name.equals("postupdateInternal") && m.desc.equals("()V"))).allMatch(m -> {
                    try {
                        return methodText(m).equals(methodText(method(distJava, player, m.name, m.desc)));
                    } catch (Exception e) {
                        return false;
                    }
                });
        failed += check("W83 手術後：updateLOS 的 getCell／Set.iterator 同形改道 PlayerLosFilter，其餘指令與 frames 不變；IsoPlayer 其餘方法"
                        + "（W91 的 updateInternal2、W94 的 postupdateInternal 除外）不變",
                !expected.equals(methodText(v)) && methodText(p).equals(expected) && othersSame);
        MethodNode hIt = method(distJava, helper, "iterator", "(Ljava/util/Set;)Ljava/util/Iterator;");
        MethodNode hCell = method(distJava, helper, "getCell", "(L" + player + ";)Lzombie/iso/IsoCell;");
        MethodNode hHas = method(distJava, helper + "$Filter", "hasNext", "()Z");
        MethodNode pHas = method(distJava, helper + "$Plain", "hasNext", "()Z");
        MethodNode pNext = method(distJava, helper + "$Plain", "next", "()Ljava/lang/Object;");
        failed += check("W83 helper 契約：iterator 第一個呼叫就是原版 Set.iterator（恰 1 次）、getCell 第一個呼叫就是 IsoPlayer.getCell（恰 1 次）；"
                        + "Filter.hasNext 只經底層 hasNext／next 各 1 處取元素、不呼叫 remove；Plain（原版計時）的 hasNext／next "
                        + "各只委派底層同名方法 1 次、不呼叫 ServerLOS",
                callNames(hIt).get(0).equals("java/util/Set.iterator") && countCalls(hIt, "java/util/Set", "iterator") == 1
                && callNames(hCell).get(0).equals(player + ".getCell") && countCalls(hCell, player, "getCell") == 1
                && countExactCalls(hHas, Opcodes.INVOKEINTERFACE, iter, "hasNext", "()Z") == 1
                && countExactCalls(hHas, Opcodes.INVOKEINTERFACE, iter, "next", "()Ljava/lang/Object;") == 1
                && countCalls(hHas, iter, "remove") == 0
                && countCallsToOwner(pHas, iter) == 1 && countExactCalls(pHas, Opcodes.INVOKEINTERFACE, iter, "hasNext", "()Z") == 1
                && countCallsToOwner(pNext, iter) == 1 && countExactCalls(pNext, Opcodes.INVOKEINTERFACE, iter, "next", "()Ljava/lang/Object;") == 1
                && countCallsToOwner(pHas, los) + countCallsToOwner(pNext, los) == 0);
        return failed;
    }

    /** W85：42.21 原版 PathfindNative.addVehicle／removeVehicle 本體（去 debug 的 methodText SHA-256），{name, sha}。 */
    static final String[][] VEHICLE_SCOPE_LOCKED = {
            {"addVehicle", "50687afb9c17da6c984012728ea3c68fc0d91e32beec3d7ac0a2a56cbe1c1b12"},
            {"removeVehicle", "03fa67e7408e4ebae8570b37df83c6b39f90cb02e1e9ffb865417ab55d365db2"},
    };

    /**
     * W85 只把動物附近的載具送進 native（docs/patches.md 2ct）：原版前提（任一項變紅＝TIS 改了載具進出 native 的方式，
     * 先重新分析，不改斷言讓它變綠）、同形手術、helper 契約。
     */
    static int checkVehicleScope(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String pkg = "zombie/pathfind/nativeCode/";
        String pfn = pkg + "PathfindNative";
        String helper = pkg + "MdcPathfindVehicleScope";
        String veh = "zombie/vehicles/BaseVehicle";
        String vehDesc = "(L" + veh + ";)V";
        String cell = "zombie/iso/IsoCell";
        String setDesc = "()Ljava/util/Set;";
        int virt = Opcodes.INVOKEVIRTUAL;
        MethodNode vReload = methodFromJar(jar, veh, "scriptReloaded", "(Z)V");
        MethodNode vAdd = methodFromJar(jar, veh, "addToWorld", "(Z)V");
        MethodNode vRemove = methodFromJar(jar, veh, "removeFromWorld", "()V");
        MethodNode vCheck = methodFromJar(jar, pfn, "checkUseNativeCode", "()V");
        MethodNode vMain = methodFromJar(jar, pfn, "updateMain", "()V");
        // 呼叫點普查：全 jar 只有這 5 個 add／remove，每個方法恰一個，receiver 是 PathfindNative.instance（checkUseNativeCode 是 this）
        AbstractInsnNode reRemove = firstCall(vReload, virt, pfn, "removeVehicle", vehDesc);
        AbstractInsnNode reAdd = firstCall(vReload, virt, pfn, "addVehicle", vehDesc);
        AbstractInsnNode[] instanceSites = {reRemove, reAdd, firstCall(vAdd, virt, pfn, "addVehicle", vehDesc),
                firstCall(vRemove, virt, pfn, "removeVehicle", vehDesc)};
        boolean receivers = true;
        for (AbstractInsnNode site : instanceSites) {
            AbstractInsnNode arg = site == null ? null : prevReal(site);
            receivers &= isVar(arg, Opcodes.ALOAD, 0)
                    && isField(prevReal(arg), Opcodes.GETSTATIC, pfn, "instance", "L" + pfn + ";");
        }
        AbstractInsnNode checkAdd = firstCall(vCheck, virt, pfn, "addVehicle", vehDesc);
        AbstractInsnNode checkArg = checkAdd == null ? null : prevReal(checkAdd);
        receivers &= checkArg instanceof VarInsnNode && checkArg.getOpcode() == Opcodes.ALOAD
                && isVar(prevReal(checkArg), Opcodes.ALOAD, 0);
        failed += check("W85 vanilla 前提：全 jar PathfindNative.addVehicle 恰 3 處（BaseVehicle.scriptReloaded／addToWorld、"
                        + "PathfindNative.checkUseNativeCode 各 1）、removeVehicle 恰 2 處（scriptReloaded／removeFromWorld 各 1）；"
                        + "BaseVehicle 的 receiver 是 PathfindNative.instance、參數 this，scriptReloaded 先 remove 緊接 add",
                jarWideCallsiteCensus(jar, virt, pfn, "addVehicle", vehDesc) == 3
                        && jarWideCallsiteCensus(jar, virt, pfn, "removeVehicle", vehDesc) == 2
                        && countExactCalls(vReload, virt, pfn, "addVehicle", vehDesc) == 1
                        && countExactCalls(vReload, virt, pfn, "removeVehicle", vehDesc) == 1
                        && countExactCalls(vAdd, virt, pfn, "addVehicle", vehDesc) == 1
                        && countExactCalls(vRemove, virt, pfn, "removeVehicle", vehDesc) == 1
                        && countExactCalls(vCheck, virt, pfn, "addVehicle", vehDesc) == 1
                        && receivers && reRemove != null && nextReal(nextReal(reRemove)) != null
                        && nextReal(nextReal(nextReal(reRemove))) == reAdd);
        // updateMain：唯一 getVehicles 接 Set.iterator；迴圈裡 vehicleState.get 為 null 或 check() 為 false 都跳過 updateVehicle
        AbstractInsnNode getVehicles = firstCall(vMain, virt, cell, "getVehicles", setDesc);
        AbstractInsnNode stateGet = firstCall(vMain, virt, "java/util/HashMap", "get", "(Ljava/lang/Object;)Ljava/lang/Object;");
        AbstractInsnNode[] loop = new AbstractInsnNode[10];
        AbstractInsnNode cur = stateGet;
        for (int i = 0; i < loop.length && cur != null; i++) {
            cur = nextReal(cur);
            loop[i] = cur;
        }
        boolean skipsStateless = stateGet != null
                && isField(prevReal(prevReal(stateGet)), Opcodes.GETFIELD, pfn, "vehicleState", "Ljava/util/HashMap;")
                && loop[0] instanceof TypeInsnNode cast && cast.desc.equals(pkg + "VehicleState")
                && loop[1] instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE
                && isVar(loop[2], Opcodes.ALOAD, store.var)
                && loop[3] instanceof JumpInsnNode ifNull && ifNull.getOpcode() == Opcodes.IFNULL
                && isVar(loop[4], Opcodes.ALOAD, store.var)
                && isCall(loop[5], virt, pkg + "VehicleState", "check", "()Z")
                && loop[6] instanceof JumpInsnNode ifEq && ifEq.getOpcode() == Opcodes.IFEQ && ifEq.label == ifNull.label
                && isVar(loop[7], Opcodes.ALOAD, 0)
                && isCall(loop[9], virt, pfn, "updateVehicle", vehDesc);
        failed += check("W85 vanilla 前提：updateMain 恰 1 個 IsoCell.getVehicles（緊接 Set.iterator）、1 個 vehicleState 讀取、"
                        + "1 個 updateVehicle，沒有 native 狀態（get 回 null）的車跳過 updateVehicle",
                countExactCalls(vMain, virt, cell, "getVehicles", setDesc) == 1 && getVehicles != null
                        && isCall(nextReal(getVehicles), Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", "()Ljava/util/Iterator;")
                        && countInsns(vMain, in -> isField(in, Opcodes.GETFIELD, pfn, "vehicleState", "Ljava/util/HashMap;")) == 1
                        && countExactCalls(vMain, virt, pfn, "updateVehicle", vehDesc) == 1
                        && skipsStateless);
        // 原版 addVehicle／removeVehicle 本體 SHA 鎖：add 一定建狀態並送 VehicleAddTask；remove 一定丟狀態，執行緒在就送
        // VehicleRemoveTask（沒有狀態也送）。vehNative 的鏡像與「沒送過的車不必 remove」都靠這兩個本體。
        ClassNode vNative = new ClassNode();
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            new ClassReader(jf.getInputStream(jf.getJarEntry(pfn + ".class")).readAllBytes()).accept(vNative, ClassReader.SKIP_DEBUG);
        }
        for (String[] lock : VEHICLE_SCOPE_LOCKED) {
            MethodNode body = declaredMethod(vNative, lock[0], vehDesc);
            String got = sha256Hex(methodText(body));
            failed += check("W85 vanilla 前提：PathfindNative." + lock[0] + " 本體（去 debug 的 methodText SHA-256）與 42.21 相同",
                    got.equals(lock[1]));
            if (!got.equals(lock[1])) {
                System.out.println("  實際 SHA：" + got);
            }
            // 負對照：把本體第一個 null 判斷反過來（add：狀態已存在才新建；remove：沒有狀態才 release）→ SHA 鎖必須變紅
            JumpInsnNode firstNullJump = null;
            for (AbstractInsnNode in : body.instructions) {
                if (firstNullJump == null && in instanceof JumpInsnNode j
                        && (j.getOpcode() == Opcodes.IFNULL || j.getOpcode() == Opcodes.IFNONNULL)) {
                    firstNullJump = j;
                }
            }
            boolean flipped = firstNullJump != null;
            if (flipped) {
                body.instructions.set(firstNullJump, new JumpInsnNode(
                        firstNullJump.getOpcode() == Opcodes.IFNULL ? Opcodes.IFNONNULL : Opcodes.IFNULL, firstNullJump.label));
            }
            failed += check("W85 SHA 鎖負對照：PathfindNative." + lock[0] + " 第一個 null 判斷反過來 → SHA 鎖變紅",
                    got.equals(lock[1]) && flipped && !sha256Hex(methodText(body)).equals(lock[1]));
        }
        // 手術後：5 個 add／remove 與 getVehicles 同形改道，其餘指令與 frames 不變；兩個 class 其餘方法不變
        String addOld = "INVOKEVIRTUAL " + pfn + ".addVehicle " + vehDesc;
        String removeOld = "INVOKEVIRTUAL " + pfn + ".removeVehicle " + vehDesc;
        String addNew = "INVOKESTATIC " + helper + ".addVehicle (L" + pfn + ";L" + veh + ";)V";
        String removeNew = "INVOKESTATIC " + helper + ".removeVehicle (L" + pfn + ";L" + veh + ";)V";
        String gvOld = "INVOKEVIRTUAL " + cell + ".getVehicles " + setDesc;
        String gvNew = "INVOKESTATIC " + helper + ".getVehicles (L" + cell + ";)Ljava/util/Set;";
        List<String> drift = new ArrayList<>();
        for (MethodNode v : List.of(vReload, vAdd, vRemove)) {
            String want = methodText(v).replace(addOld, addNew).replace(removeOld, removeNew);
            if (want.equals(methodText(v)) || !want.equals(methodText(method(distJava, veh, v.name, v.desc)))) {
                drift.add(veh + "." + v.name + v.desc);
            }
        }
        // checkUseNativeCode 自己也有一個 getVehicles（offset 192，啟動迴圈的來源），只改 add；updateMain 只改 getVehicles
        for (MethodNode v : List.of(vCheck, vMain)) {
            String want = v == vCheck ? methodText(v).replace(addOld, addNew) : methodText(v).replace(gvOld, gvNew);
            if (want.equals(methodText(v)) || !want.equals(methodText(method(distJava, pfn, v.name, v.desc)))) {
                drift.add(pfn + "." + v.name + v.desc);
            }
        }
        // 同一個 BaseVehicle ClassPatch 上的其他刀：W3-4 update、W19 permanentlyRemove 頭部、W64 setNetPlayerAuthorization 頭部、
        // W107 load(ByteBuffer,int,boolean) 的 addAnimalInTrailer（checkEntityEngineGuard 驗）
        Set<String> touched = Set.of(veh + ".scriptReloaded(Z)V", veh + ".addToWorld(Z)V", veh + ".removeFromWorld()V",
                veh + ".update()V", veh + ".permanentlyRemove()V", veh + ".load(Ljava/nio/ByteBuffer;IZ)V",
                veh + ".setNetPlayerAuthorization(L" + veh + "$Authorization;I)V",
                pfn + ".checkUseNativeCode()V", pfn + ".updateMain()V");
        for (String cls : List.of(veh, pfn)) {
            ClassNode distNode = classNode(distJava, cls);
            for (MethodNode m : classNodeFromJar(jar, cls).methods) {
                if (!touched.contains(cls + "." + m.name + m.desc)) {
                    MethodNode d = declaredMethod(distNode, m.name, m.desc);
                    if (d == null || !methodText(m).equals(methodText(d))) {
                        drift.add(cls + "." + m.name + m.desc);
                    }
                }
            }
        }
        if (!drift.isEmpty()) {
            System.out.println("  不符的方法：" + drift);
        }
        failed += check("W85 手術後：scriptReloaded／addToWorld／removeFromWorld／checkUseNativeCode 的 add／remove 與 updateMain 的 "
                        + "getVehicles 同形改道 MdcPathfindVehicleScope，其餘指令與 frames 不變；BaseVehicle 其餘方法（W3-4、W19、W64 "
                        + "的三個方法除外）與 PathfindNative 其餘方法不變",
                drift.isEmpty());
        MethodNode hAdd = method(distJava, helper, "addVehicle", "(L" + pfn + ";L" + veh + ";)V");
        MethodNode hRemove = method(distJava, helper, "removeVehicle", "(L" + pfn + ";L" + veh + ";)V");
        MethodNode hGet = method(distJava, helper, "getVehicles", "(L" + cell + ";)Ljava/util/Set;");
        MethodNode hRoute = method(distJava, helper, "route", "(IL" + veh + ";)Z");
        MethodNode hDrain = method(distJava, helper, "drain", "()V");
        failed += check("W85 helper 契約：addVehicle／removeVehicle 各只有 1 處呼叫原版同名方法、不呼叫另一個；route（決定送不送、"
                        + "背景呼叫排隊）不直接呼叫原版；drain（主執行緒排空佇列）add／remove 各 1 處；getVehicles 第一個呼叫"
                        + "就是 IsoCell.getVehicles（恰 1 次）",
                countExactCalls(hAdd, virt, pfn, "addVehicle", vehDesc) == 1 && countCalls(hAdd, pfn, "removeVehicle") == 0
                        && countExactCalls(hRemove, virt, pfn, "removeVehicle", vehDesc) == 1 && countCalls(hRemove, pfn, "addVehicle") == 0
                        && countCalls(hRoute, pfn, "addVehicle") + countCalls(hRoute, pfn, "removeVehicle") == 0
                        && countExactCalls(hDrain, virt, pfn, "addVehicle", vehDesc) == 1
                        && countExactCalls(hDrain, virt, pfn, "removeVehicle", vehDesc) == 1
                        && callNames(hGet).get(0).equals(cell + ".getVehicles") && countCalls(hGet, cell, "getVehicles") == 1);
        return failed;
    }

    /** {@code [from, to)} 之間最後一個「iload slot; jumpOp L」守衛，L 落在 {@code skipPast} 之後（且在 {@code before} 之前，null＝不限）。 */
    static boolean guardedBy(MethodNode m, AbstractInsnNode from, AbstractInsnNode to, int slot, int jumpOp,
            AbstractInsnNode skipPast, AbstractInsnNode before) {
        JumpInsnNode guard = null;
        for (AbstractInsnNode in = from; in != null && in != to; in = in.getNext()) {
            if (in instanceof JumpInsnNode j && j.getOpcode() == jumpOp && isVar(prevReal(j), Opcodes.ILOAD, slot)) {
                guard = j;
            }
        }
        int target = guard == null ? -1 : m.instructions.indexOf(guard.label);
        return guard != null && target > m.instructions.indexOf(skipPast)
                && (before == null || target < m.instructions.indexOf(before));
    }

    /** W83：updateLOS 迭代器存入 slot 9 之後到 hasNext 的 ifeq 出口之間的呼叫多重集合（排序後，一行一個「opcode owner.name desc」）。 */
    static String playerLosLoopInvokes(MethodNode v) {
        AbstractInsnNode store9 = null;
        for (AbstractInsnNode in : v.instructions) {
            if (isVar(in, Opcodes.ASTORE, 9) && store9 == null) {
                store9 = in;
            }
        }
        AbstractInsnNode hasNext = store9 == null ? null : nextReal(nextReal(store9));
        AbstractInsnNode exitJump = hasNext == null ? null : nextReal(hasNext);
        List<String> loopInvokes = new ArrayList<>();
        if (exitJump instanceof JumpInsnNode ej && ej.getOpcode() == Opcodes.IFEQ
                && isCall(hasNext, Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z")) {
            for (AbstractInsnNode in = store9; in != null && in != ej.label; in = in.getNext()) {
                if (in instanceof MethodInsnNode mi) {
                    loopInvokes.add(mi.getOpcode() + " " + mi.owner + "." + mi.name + mi.desc);
                }
            }
        }
        java.util.Collections.sort(loopInvokes);
        return String.join("\n", loopInvokes);
    }

    /**
     * W86：42.21 原版本體（去 debug 的 methodText SHA-256），{class, name, desc, sha}。helper 重做的兩個查詢與它們讀的 getter、
     * 原版每次比對都呼叫的 getUsername，以及等價論證依賴的這一輪呼叫圖（送出入口、逐連線、可見性判斷、派系／安全屋兩層）。
     * 鎖的是 jar 原版；W59 對 sendWorldMapPlayerPosition(UdpConnection) 的手術不影響。
     */
    static final String[][] WORLD_MAP_INDEX_LOCKED = {
            {"zombie/characters/Faction", "getPlayerFaction", "(Lzombie/characters/IsoPlayer;)Lzombie/characters/Faction;",
                    "01dd0bc6b794e50eae4171d629a9ab7260f1115c1630bda56404a55689cedc4e"},
            {"zombie/characters/Faction", "getOwner", "()Ljava/lang/String;",
                    "e8bbe5af870c008a2434a36d63cb2962ffffa893704cc7237ab74f81a1369cf6"},
            {"zombie/characters/Faction", "getPlayers", "()Ljava/util/ArrayList;",
                    "a2888b68e388a3bf3df04e633175f11dcc678fa8a2e43765d998f13abdf14bd3"},
            {"zombie/iso/areas/SafeHouse", "isInSameSafehouse", "(Ljava/lang/String;Ljava/lang/String;)Z",
                    "f143771941a65b757bce357203ddfc750f81d6fce17aabe1d26530c3f5193534"},
            {"zombie/iso/areas/SafeHouse", "playerAllowed", "(Ljava/lang/String;)Z",
                    "f2aa0936cc931a0853eddbf8ee64ec59292490c64014547af967e66509a9e2a7"},
            {"zombie/iso/areas/SafeHouse", "getOwner", "()Ljava/lang/String;",
                    "602c4a1b818a2bd5157578f17b8da7ecbfe6e7f619f8785bac1900bc64bdd1a9"},
            {"zombie/iso/areas/SafeHouse", "getPlayers", "()Ljava/util/ArrayList;",
                    "bcbb756e405fdd452c136288513f1295a36b7f469495f14084b14d6907a97b34"},
            {"zombie/iso/areas/SafeHouse", "getSafehouseList", "()Ljava/util/ArrayList;",
                    "7b349383f7a52cb46add4f1651f9b0aae5a9fd00af11b6602f1812a837bed330"},
            {"zombie/characters/IsoPlayer", "getUsername", "()Ljava/lang/String;",
                    "dfca414979f2d3be6228ec8fcf0267feb39da88f18eb6d95c3fd0bd31817d05a"},
            {"zombie/characters/IsoPlayer", "getUsername", "(Ljava/lang/Boolean;Ljava/lang/Boolean;)Ljava/lang/String;",
                    "1b517fe59ecf84d858d202514e3f772731988ee60fafb0abe18501a7c7b87e3c"},
            {"zombie/network/GameServer", "sendWorldMapPlayerPosition", "()V",
                    "06683b65be8c706cff81ed90459fc72f237bb1d78fdeddb70cdf43dbbb0ea039"},
            {"zombie/network/GameServer", "sendWorldMapPlayerPosition", "(Lzombie/core/raknet/UdpConnection;)V",
                    "422e9505070197da696a60010435b7a75481b6b44081f244edcc5b8c5a7ef30e"},
            {"zombie/network/GameServer", "shouldSendWorldMapPlayerPosition",
                    "(Lzombie/core/raknet/UdpConnection;Lzombie/characters/IsoPlayer;)Z",
                    "36dfb53103ac5814036a644b5caedda454343a023743ea5bb6ff110a8eabdf02"},
            {"zombie/network/GameServer", "isAnyPlayerInSameFaction",
                    "(Lzombie/core/raknet/UdpConnection;Lzombie/characters/IsoPlayer;)Z",
                    "4a69cc43d0646adf2f5ec659fb45730f37e91d6276d1a373ad2283de106fddc4"},
            {"zombie/network/GameServer", "isInSameFaction", "(Lzombie/characters/IsoPlayer;Lzombie/characters/IsoPlayer;)Z",
                    "3f03bf8393fe6e18a2d0bcb45fa9d2b9b9986a7704d474d28ff21bf7f4e7a422"},
            {"zombie/network/GameServer", "isAnyPlayerInSameSafehouse",
                    "(Lzombie/core/raknet/UdpConnection;Lzombie/characters/IsoPlayer;)Z",
                    "8b0b3397ee8560b0dc5fed3c18909d00a85f532fc4fa881b18b3036b71977abf"},
    };

    /** W86（docs/patches.md 2cu）：GameServer 三個方法四處同形改道 WorldMapVisibilityIndex，語境與其餘指令不變。 */
    static int checkWorldMapVisibilityIndex(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String gs = "zombie/network/GameServer";
        String helper = "zombie/mdc/WorldMapVisibilityIndex";
        String player = "zombie/characters/IsoPlayer";
        String faction = "zombie/characters/Faction";
        String safe = "zombie/iso/areas/SafeHouse";
        String facDesc = "(L" + player + ";)L" + faction + ";";
        String shDesc = "(Ljava/lang/String;Ljava/lang/String;)Z";
        String mainDesc = "([Ljava/lang/String;)V";
        // {方法, desc, 原 owner, 原 name, 原 desc（＝helper desc）, helper name}
        String[][] sites = {
                {"main", mainDesc, gs, "sendWorldMapPlayerPosition", "()V", "round"},
                {"isInSameFaction", "(L" + player + ";L" + player + ";)Z", faction, "getPlayerFaction", facDesc, "getPlayerFaction"},
                {"isAnyPlayerInSameSafehouse", "(Lzombie/core/raknet/UdpConnection;L" + player + ";)Z", safe, "isInSameSafehouse",
                        shDesc, "isInSameSafehouse"}};
        int[] hits = {1, 2, 1};
        ClassNode vGs = classNodeFromJar(jar, gs);
        ClassNode pGs = classNode(distJava, gs);
        boolean vanillaOk = jarWideCallers(jar, Opcodes.INVOKESTATIC, gs, "sendWorldMapPlayerPosition", "()V")
                .equals(List.of(gs + ".main" + mainDesc))
                && classWideCalls(vGs, Opcodes.INVOKESTATIC, faction, "getPlayerFaction", facDesc) == 2
                && classWideCalls(vGs, Opcodes.INVOKESTATIC, safe, "isInSameSafehouse", shDesc) == 1
                && classWideCalls(vGs, Opcodes.INVOKESTATIC, gs, sites[1][0], sites[1][1]) == 1
                && classWideCalls(vGs, Opcodes.INVOKESTATIC, gs, sites[2][0], sites[2][1]) == 1;
        boolean patchedOk = true;
        for (int i = 0; i < sites.length; i++) {
            String[] s = sites[i];
            MethodNode v = methodFromJar(jar, gs, s[0], s[1]);
            MethodNode p = method(distJava, gs, s[0], s[1]);
            vanillaOk &= wmIndexContextOk(v, s[2], s[3], s[4], hits[i]);
            patchedOk &= wmIndexContextOk(p, helper, s[5], s[4], hits[i])
                    && countExactCalls(p, Opcodes.INVOKESTATIC, s[2], s[3], s[4]) == 0
                    && classWideCalls(pGs, Opcodes.INVOKESTATIC, helper, s[5], s[4]) == hits[i];
            String expected = methodText(v).replace("INVOKESTATIC " + s[2] + "." + s[3] + " " + s[4],
                    "INVOKESTATIC " + helper + "." + s[5] + " " + s[4]);
            patchedOk &= !expected.equals(methodText(v)) && expected.equals(methodText(p));
        }
        failed += check("W86 vanilla 前提：sendWorldMapPlayerPosition() 全 jar 只有 GameServer.main 呼叫 1 次（前面 limiter.Check→ifeq、後面 goto、"
                        + "恰被一個 Exception 例外區塊包住）；isInSameFaction 兩個 getPlayerFaction 接 astore_2／astore_3；isAnyPlayerInSameSafehouse "
                        + "唯一 isInSameSafehouse 前面是兩個 getUsername、後面 ifeq；兩個私有方法各只有 1 個呼叫點",
                vanillaOk);
        failed += check("W86 手術後：四處同形改道 WorldMapVisibilityIndex（round／getPlayerFaction×2／isInSameSafehouse），語境、例外區塊與其餘指令不變",
                patchedOk);
        MethodNode round = method(distJava, helper, "round", "()V");
        failed += check("W86 helper 契約：round 恰呼叫原版 sendWorldMapPlayerPosition() 1 次，只有 finally、不吞例外",
                countExactCalls(round, Opcodes.INVOKESTATIC, gs, "sendWorldMapPlayerPosition", "()V") == 1
                && !round.tryCatchBlocks.isEmpty() && round.tryCatchBlocks.stream().allMatch(t -> t.type == null));
        // 原版本體 SHA 鎖（任一變紅＝原版查詢或這一輪的呼叫圖改了，先重新核對等價，不改 SHA 讓它變綠）。
        // 負對照：有條件跳轉的方法把第一個條件跳轉反過來，沒有的（getter）把第一條指令換成 NOP，SHA 都必須變紅。
        Map<String, ClassNode> lockClasses = new HashMap<>();
        for (String[] lock : WORLD_MAP_INDEX_LOCKED) {
            ClassNode cn = lockClasses.get(lock[0]);
            if (cn == null) {
                cn = new ClassNode();
                try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
                    new ClassReader(jf.getInputStream(jf.getJarEntry(lock[0] + ".class")).readAllBytes())
                            .accept(cn, ClassReader.SKIP_DEBUG);
                }
                lockClasses.put(lock[0], cn);
            }
            String what = lock[0].substring(lock[0].lastIndexOf('/') + 1) + "." + lock[1] + lock[2];
            MethodNode body = declaredMethod(cn, lock[1], lock[2]);
            String got = body == null ? "missing" : sha256Hex(methodText(body));
            failed += check("W86 vanilla 前提：" + what + " 本體（去 debug 的 methodText SHA-256）與 42.21 相同", got.equals(lock[3]));
            if (!got.equals(lock[3])) {
                System.out.println("  實際 SHA：" + got);
            }
            String mutation = body == null ? "none" : wmIndexMutate(body);
            failed += check("W86 SHA 鎖負對照：" + what + " " + mutation + " → SHA 鎖變紅",
                    got.equals(lock[3]) && !mutation.equals("none") && !sha256Hex(methodText(body)).equals(lock[3]));
        }
        return failed;
    }

    /** W86 命中點語境；vanilla 與手術後共用，只換被呼叫者。 */
    static boolean wmIndexContextOk(MethodNode m, String owner, String name, String desc, int want) {
        List<AbstractInsnNode> calls = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (isCall(in, Opcodes.INVOKESTATIC, owner, name, desc)) {
                calls.add(in);
            }
        }
        if (calls.size() != want) {
            return false;
        }
        AbstractInsnNode c = calls.get(0);
        switch (m.name) {
            case "main": {
                AbstractInsnNode ifeq = prevReal(c);
                AbstractInsnNode check = prevReal(ifeq);
                AbstractInsnNode after = nextReal(c);
                int guarded = 0;
                for (TryCatchBlockNode t : m.tryCatchBlocks) {
                    if (nextReal(t.start) == c && nextReal(t.end) == after && "java/lang/Exception".equals(t.type)
                            && isVar(nextReal(t.handler), Opcodes.ASTORE, 26)) {
                        guarded++;
                    }
                }
                return ifeq.getOpcode() == Opcodes.IFEQ
                        && isCall(check, Opcodes.INVOKEVIRTUAL, "zombie/core/utils/UpdateLimit", "Check", "()Z")
                        && isField(prevReal(check), Opcodes.GETSTATIC, "zombie/network/GameServer",
                                "sendWorldMapPlayerPositionLimiter", "Lzombie/core/utils/UpdateLimit;")
                        && after.getOpcode() == Opcodes.GOTO && guarded == 1;
            }
            case "isInSameFaction":
                return isVar(prevReal(c), Opcodes.ALOAD, 0) && isVar(nextReal(c), Opcodes.ASTORE, 2)
                        && isVar(prevReal(calls.get(1)), Opcodes.ALOAD, 1) && isVar(nextReal(calls.get(1)), Opcodes.ASTORE, 3);
            default: {
                String getName = "()Ljava/lang/String;";
                AbstractInsnNode u2 = prevReal(c);
                AbstractInsnNode u1 = prevReal(prevReal(u2));
                return isCall(u2, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getUsername", getName)
                        && isVar(prevReal(u2), Opcodes.ALOAD, 1)
                        && isCall(u1, Opcodes.INVOKEVIRTUAL, "zombie/characters/IsoPlayer", "getUsername", getName)
                        && isVar(prevReal(u1), Opcodes.ALOAD, 3)
                        && nextReal(c).getOpcode() == Opcodes.IFEQ;
            }
        }
    }

    /** W86 SHA 鎖負對照：第一個條件跳轉反過來；沒有條件跳轉就把第一條真指令換成 NOP。回傳做了什麼。 */
    static String wmIndexMutate(MethodNode m) {
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof JumpInsnNode j && j.getOpcode() != Opcodes.GOTO && j.getOpcode() != Opcodes.JSR) {
                int op = j.getOpcode();
                int flipped = op == Opcodes.IFNULL ? Opcodes.IFNONNULL : op == Opcodes.IFNONNULL ? Opcodes.IFNULL
                        : (op - Opcodes.IFEQ) % 2 == 0 ? op + 1 : op - 1;
                m.instructions.set(j, new JumpInsnNode(flipped, j.label));
                return "第一個條件跳轉反過來";
            }
        }
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() >= 0) {
                m.instructions.set(in, new InsnNode(Opcodes.NOP));
                return "第一條指令換成 NOP";
            }
        }
        return "none";
    }

    /**
     * W87：42.21 原版本體（去 debug 的 methodText SHA-256），{class, name, desc, sha}。helper 照抄 CreateStep1 略過資料夾的判斷；
     * 改寫後的清單靠 getLotDirectories 的「;」清單分支解析（伺服器與客戶端同一個方法），經 writeGameMap 送出、TestTCP 收下；
     * 存在理由是 higherPriority300x300CellExists 拿 priority 當 IsoLot.MapFiles 的索引。
     */
    static final String[][] MAP_FOLDER_LOCKED = {
            {"zombie/iso/IsoMetaGrid", "CreateStep1", "()V",
                    "25818e049ce08e32f26346125aa09269dc4db3c5a09681769fa2ca3c0d4e8df9"},
            {"zombie/iso/IsoMetaGrid", "getLotDirectories", "()Ljava/util/ArrayList;",
                    "81f249173ec0f2f823f2392d2250b2604fc59f00719f6e913c61cdda4c1f30a0"},
            {"zombie/iso/IsoMetaGrid", "higherPriority300x300CellExists", "(III)Z",
                    "2fe77364d81adb723fd7137f2ae4a8235f1951060f07847eb2d0f91bdb01d812"},
            {"zombie/network/ConnectionDetails", "writeGameMap", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "c0caf478a9602a97855ea79f32d73bcf9bc8d53acb8fbef0f79cb39d05652450"},
            {"zombie/gameStates/ConnectToServerState", "TestTCP", "()V",
                    "34a51c754962027a9fbbc59cb3a6ba7796cfb4f0d60d00277f54f9b1199e6d3a"},
    };

    /** W87（docs/patches.md 2cv）：IsoMetaGrid.CreateStep1 唯一 getLotDirectories() 同形改道 MapFolderGuard，其餘指令不變。 */
    static int checkMapFolderGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String grid = "zombie/iso/IsoMetaGrid";
        String helper = "zombie/mdc/MapFolderGuard";
        String gs = "zombie/network/GameServer";
        String listDesc = "()Ljava/util/ArrayList;";
        String helperDesc = "(L" + grid + ";)Ljava/util/ArrayList;";
        MethodNode v = methodFromJar(jar, grid, "CreateStep1", "()V");
        MethodNode p = method(distJava, grid, "CreateStep1", "()V");
        AbstractInsnNode call = null;
        AbstractInsnNode ctor = null;
        boolean counter = false;
        for (AbstractInsnNode in : v.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, grid, "getLotDirectories", listDesc)) {
                call = in;
            } else if (isCall(in, Opcodes.INVOKESPECIAL, "zombie/iso/MapFiles", "<init>",
                    "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V")) {
                ctor = in;
            } else if (in instanceof IincInsnNode inc && inc.var == 4 && inc.incr == 1) {
                counter = true;
            }
        }
        failed += check("W87 vanilla 前提：CreateStep1 恰一個 getLotDirectories()（aload_0 → 呼叫 → astore_3），MapFiles 建構子恰一個、"
                        + "priority 參數是迴圈計數 iload 4（iinc 4 1）",
                countExactCalls(v, Opcodes.INVOKEVIRTUAL, grid, "getLotDirectories", listDesc) == 1
                        && isVar(prevReal(call), Opcodes.ALOAD, 0) && isVar(nextReal(call), Opcodes.ASTORE, 3)
                        && countExactCalls(v, Opcodes.INVOKESPECIAL, "zombie/iso/MapFiles", "<init>",
                                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V") == 1
                        && isVar(prevReal(ctor), Opcodes.ILOAD, 4) && counter);
        // 改寫 GameServer.gameMap 等於改送給客戶端的清單：讀者與寫者清冊釘死，新增讀者（例如開服後才讀的）或之後再寫都轉紅。
        Map<String, Integer> gets = jarWideFieldRefs(jar, Opcodes.GETSTATIC, gs, "gameMap");
        Map<String, Integer> puts = jarWideFieldRefs(jar, Opcodes.PUTSTATIC, gs, "gameMap");
        failed += check("W87 vanilla 前提：GameServer.gameMap 的讀者只有 main、IsoMetaGrid／MapFiles 的 getLotDirectories、"
                        + "ConnectionDetails.writeGameMap，寫者只有 <clinit> 與 main（實際 讀 " + gets + " 寫 " + puts + "）",
                gets.equals(Map.of(gs + ".main", 2, grid + ".getLotDirectories", 1, "zombie/iso/MapFiles.getLotDirectories", 1,
                        "zombie/network/ConnectionDetails.writeGameMap", 1))
                        && puts.equals(Map.of(gs + ".<clinit>", 1, gs + ".main", 1)));
        String expected = methodText(v).replace("INVOKEVIRTUAL " + grid + ".getLotDirectories " + listDesc,
                "INVOKESTATIC " + helper + ".getLotDirectories " + helperDesc);
        failed += check("W87 手術後：CreateStep1 唯一 getLotDirectories() 同形改道 MapFolderGuard，其餘指令與 frames 保留",
                !expected.equals(methodText(v)) && expected.equals(methodText(p))
                        && countExactCalls(p, Opcodes.INVOKEVIRTUAL, grid, "getLotDirectories", listDesc) == 0);
        MethodNode h = method(distJava, helper, "getLotDirectories", helperDesc);
        boolean callInTry = false;
        for (AbstractInsnNode in : h.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, grid, "getLotDirectories", listDesc)) {
                int at = h.instructions.indexOf(in);
                for (TryCatchBlockNode t : h.tryCatchBlocks) {
                    callInTry |= h.instructions.indexOf(t.start) <= at && at < h.instructions.indexOf(t.end);
                }
            }
        }
        failed += check("W87 helper 契約：改道目標恰呼叫原版 getLotDirectories() 1 次，不在 try 內（例外照原版上拋）",
                countExactCalls(h, Opcodes.INVOKEVIRTUAL, grid, "getLotDirectories", listDesc) == 1 && !callInTry);
        // 原版本體 SHA 鎖（任一變紅＝原版算 priority、解析清單或送清單的方式改了，先重新核對；TIS 修掉 priority 時也會紅＝重估撤刀）。
        Map<String, ClassNode> lockClasses = new HashMap<>();
        for (String[] lock : MAP_FOLDER_LOCKED) {
            ClassNode cn = lockClasses.get(lock[0]);
            if (cn == null) {
                cn = new ClassNode();
                try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
                    new ClassReader(jf.getInputStream(jf.getJarEntry(lock[0] + ".class")).readAllBytes())
                            .accept(cn, ClassReader.SKIP_DEBUG);
                }
                lockClasses.put(lock[0], cn);
            }
            String what = lock[0].substring(lock[0].lastIndexOf('/') + 1) + "." + lock[1] + lock[2];
            MethodNode body = declaredMethod(cn, lock[1], lock[2]);
            String got = body == null ? "missing" : sha256Hex(methodText(body));
            failed += check("W87 vanilla 前提：" + what + " 本體（去 debug 的 methodText SHA-256）與 42.21 相同", got.equals(lock[3]));
            if (!got.equals(lock[3])) {
                System.out.println("  實際 SHA：" + got);
            }
            String mutation = body == null ? "none" : wmIndexMutate(body);
            failed += check("W87 SHA 鎖負對照：" + what + " " + mutation + " → SHA 鎖變紅",
                    got.equals(lock[3]) && !mutation.equals("none") && !sha256Hex(methodText(body)).equals(lock[3]));
        }
        return failed;
    }

    /**
     * W89 閒置車降頻的原版前提（去 debug 的 methodText SHA-256），{class, name, desc, sha}。研究 §4c 的 1–8 項：startFrame 與伺服器
     * 回 FULL（1、2）、update／postupdate 走同一個 bucket（3）、跳過的四段本體與 ECS frameStep（4）、會動就會讓 isEnable 變 true（5）、
     * 授權是 Server 就沒有客戶端能推（6）、Idle 引擎沒有每幀工作、耗電照遊戲時間（7）、車仍釘在 FULL（8）；再加閒置條件讀的 getter
     * （純讀取、沒有副作用）與 O(全部車) 的拖車重連。
     * 2026-11-10 42.22.2 重核後換值的 6 個：startFrame（新增殭屍追擊計數，車的 add 語境不變）、BaseVehicle.update（新增等著重掛拖車
     * 5 秒放棄的牆鐘計時＝閒置條件加 isWaitingToReattachTowingPartner；constraintChangedTime 在物理沒開時續期＝只會更不閒置）、
     * constraintChanged（setPhysicsActive 改看 CarController.shouldBeActive）、VehiclePhysicsPacket.processServer（hasAuthorization 仍在最前，
     * 只多丟舊包與時差 ≥1 秒的包）、hitCharacter（速度抽成等價的 getImpactVelocity）、tryReconnectToTowedVehicle（周圍 chunk 不足時早退）。
     */
    static final String[][] IDLE_VEHICLE_LOCKED = {
            {"zombie/MovingObjectUpdateScheduler", "startFrame", "()V", "ea171492c27615efbbf09af745e203f974deba65f2ee581cae11735887b3cf36"},
            {"zombie/MovingObjectUpdateScheduler", "getUpdateSchedulerSimulationLevelForObject",
                    "(Lzombie/iso/IsoMovingObject;F)Lzombie/UpdateSchedulerSimulationLevel;",
                    "7d2479cb7a9264fbdfe7b6609be27b9a213c89994cbcdd8f623ca667c52cbe00"},
            {"zombie/UpdateSchedulerSimulationLevel", "getFrameMod", "()I", "f0fe31180d7d5fd02b18765a3f19b03c4d5b8d58bd5e39a2c8386874dcc1b6bd"},
            {"zombie/MovingObjectUpdateScheduler", "update", "()V", "ab998fda2eec1bb15e6f419e5be622277fa5adf469754b15126a46ba9c1705d4"},
            {"zombie/MovingObjectUpdateScheduler", "postupdate", "()V", "8e6908375728f9a6cf89e95a50762f1d57705742e120b9e3fb2e292f19562c0f"},
            {"zombie/MovingObjectUpdateSchedulerUpdateBucket", "update", "(I)V", "81d074ad97fd3acc442dcd0972b4993cc1f58ec16b2f97e25be88605de60c9c1"},
            {"zombie/MovingObjectUpdateSchedulerUpdateBucket", "postupdate", "(I)V",
                    "e7f8937e47e7fa7cbc233d6a33f8ac4a23edcfd0ef0846edfb51bdc1931248c3"},
            {"zombie/MovingObjectUpdateSchedulerUpdateBucket", "add", "(Lzombie/iso/IsoMovingObject;)V",
                    "fadacf1cfbccb4a72b18454fb3efafad0282ddc55a01ca54f9bc93abbc7c03ee"},
            {"zombie/vehicles/BaseVehicle", "update", "()V", "ab9bde13964b8664edb732ed5acd6e1aab54a9b0ba76832b099c1cf0fffab236"},
            {"zombie/vehicles/BaseVehicle", "postupdate", "()V", "9a0cebc19da0cb45e57b66bb24bbb7b851a357f1e2f73dc0906e4e110a550666"},
            {"zombie/vehicles/BaseVehicle", "shouldAnimRecorderBeActive", "()Z", "6e966828a2229cf8a69cab2b2befef73dd79c4aaea70ea132309e225ecb0eb66"},
            {"zombie/iso/IsoMovingObject", "update", "()V", "608cfb0faa8c2dab03e692960b1773ac130a9241ea1478807e305df0dcfa0ef5"},
            {"zombie/iso/IsoMovingObject", "preupdate", "()V", "4ed2e793ab60e4acaeeb6c836345a39fb76032759bdf9588c8b88c69075ebab4"},
            {"zombie/characters/ecs/ECSEntity", "frameStep", "()V", "678fed6cbfdac91045dc89576aafdcb0975a93cbc09b09cdcd4d70f6b803b1a4"},
            {"zombie/vehicles/BaseVehicle", "setPhysicsActive", "(Z)V", "5e88424e48e11f2f92ca7b0d7948c0d8f921a6f460a6ca4fb663153cb1e6ba03"},
            {"zombie/vehicles/BaseVehicle", "setPhysicsActive", "(ZZ)V", "07017fb998f7a78942cc3df1c16390aedff124039adcc7b7bcb5a8b2b806edf0"},
            {"zombie/vehicles/BaseVehicle", "constraintChanged", "()V", "efad755a5f7981d93d231e387787a31fc6bb33a4ae515e92a4901c15697f668d"},
            {"zombie/vehicles/BaseVehicle", "applyImpulseFromHitObject", "(Lzombie/iso/IsoObject;F)V",
                    "1b99b9eb3692fec3a29c8bbf5d43162d2a79276b0b58dfb91df224e68f421b30"},
            {"zombie/vehicles/BaseVehicle", "applyImpulseFromHitPlant", "(Lzombie/iso/IsoObject;F)V",
                    "926fae758c1b654c1788a16df50f851ca1cce7fab24e4ef8a063e03019c3b361"},
            {"zombie/vehicles/BaseVehicle", "applyImpulseGeneric", "(FFFFFFF)V", "0bbccb865607d384f8642ec61ff6a2efb518b1c078973fdea911c99c931f65b7"},
            {"zombie/network/packets/vehicle/VehiclePhysicsPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "b2f68fa0b6c2917d164b67d7c7f2d6f7eda8e6d845a0281ffb5781590f8eb67f"},
            {"zombie/vehicles/BaseVehicle", "hasAuthorization", "(Lzombie/core/raknet/UdpConnection;)Z",
                    "a44e5e352cf853f5bcf3a60c6e2bca4a1c0b1167fac864de59ba46adcae85587"},
            {"zombie/vehicles/VehicleEngine", "update", "()V", "a526764eacec764e5da52ba3a3db1fbc2fec07c46a4a6d8c86a34a497e4cfcaa"},
            {"zombie/vehicles/VehicleAlarm", "update", "()V", "578d26d2b9bb65a8d05eaf11e4682dffbe5b2c722ba2094578c4c53b2c8beb07"},
            {"zombie/vehicles/VehicleAlarm", "isActive", "()Z", "aa0f1b665a3691f8598937d587d6973fc2c10db40af35c88d2ed7b344090c94a"},
            {"zombie/vehicles/BaseVehicle", "drainBatteryUpdateHack", "()V", "93a14c4cd464b8773ee19c7b698db36f251fe024ab73e285c8b8fd23997266a9"},
            {"zombie/vehicles/VehicleParts", "updatePart", "(Lzombie/vehicles/VehiclePart;)Z",
                    "66595b44924398ff1c0f17721775a1f36b1ad9c04150e1cc247724ba084be8da"},
            {"zombie/radio/devices/DeviceData", "update", "(ZZ)V", "4d864f7f62bb3a2a43bdd1a2d0cb0dda6fcc497c7521a3af4e2d788000d465bc"},
            // 收音機／CD 的每幀計數器（開著就不算閒置）與 devicesOn 的零件迴圈
            {"zombie/vehicles/VehiclePart", "updateSignalDevice", "()V", "6e0e9cce1c46794d6cc1d6bfedd498b65301ba28674fb329b69e1988f4fc1318"},
            {"zombie/radio/devices/DeviceData", "updateSimple", "()V", "340bf2968e90cc28c453cbc138048be37a5e127db43a6da6fb9c66e3b70c93a7"},
            {"zombie/radio/devices/DeviceData", "updateMediaPlaying", "()V", "39cbd44cec405416891892428465b72463e5cc6eaf830ce51dba4f365c014aff"},
            {"zombie/radio/devices/DeviceData", "updateStaticSounds", "()V", "9e7b7abbc4ad09cb74cd2d5f8bb863d375052c6c7a4ab63086088179bf917632"},
            {"zombie/vehicles/BaseVehicle", "getParts", "()Lzombie/vehicles/VehicleParts;", "57203f3a4b390214a1c23a4378ecb29977211504113549f6d39abeced0526caf"},
            {"zombie/vehicles/VehicleParts", "size", "()I", "2d272320927ea62dacfd016d2916ba98e540ac5b5cf233e02602071fe65e9dec"},
            {"zombie/vehicles/VehicleParts", "get", "(I)Lzombie/vehicles/VehiclePart;", "662ec47d5652e125749fd3b87ad6c8203a2b2314a3c3c680c181708bac0eb3b5"},
            {"zombie/vehicles/VehicleParts", "getPartCount", "()I", "30a06426e2a35448504665850b78f8b55d911272c779afb8379e82671cedb7e5"},
            {"zombie/vehicles/VehicleParts", "getPartByIndex", "(I)Lzombie/vehicles/VehiclePart;",
                    "56be93115c2be8e832fefb46a7b146508b10feec924d997bfb671a95b7140c05"},
            {"zombie/vehicles/VehiclePart", "getDeviceData", "()Lzombie/radio/devices/DeviceData;",
                    "69f35dd8fb6cb1afc0f366dd05639d114f36f77f14f0e9fe99686b312494fb05"},
            {"zombie/radio/devices/DeviceData", "getIsTurnedOn", "()Z", "5b98df040c85fe11de46a41518a85aad01347bba10fe39ae56209e7fda2a6c04"},
            // 接觸時鐘（暖機 5 秒的理由）與「閒置車速度 < 0.05 不新增接觸」
            {"zombie/vehicles/VehiclePedestrianContactTracking", "postUpdate",
                    "(Lzombie/vehicles/BaseVehicle;Lzombie/util/lambda/Invokers$Params2$ICallback;)V",
                    "31ecce83f7c82fee82519c5e31cfb9e04826ba54e73b14c0f73ba010c23a92d7"},
            {"zombie/vehicles/VehiclePedestrianContactTracking", "updateTimeNow", "()V", "eb8df1319199e2eb80ae6e963e3d3f7381e5b51a09a1f3cf65ea81bd6b8890c1"},
            {"zombie/vehicles/VehiclePedestrianContactTracking", "clearOldContacts", "()V", "44ca74eea8281c7efbfaeabe243ecbdb4b8049c92ce742b0ca7223c6a2ec594f"},
            {"zombie/vehicles/BaseVehicle", "hitCharacter", "(Lzombie/characters/IsoGameCharacter;Lzombie/iso/Vector2;)F",
                    "815b191f43d74aebe0616c95f2969e4bb13be430ab4baa76f23a2ce6857bba06"},
            {"zombie/vehicles/BaseVehicle", "getImpactVelocity", "()F", "1e834402229ec44b5674cdaa9c9ab72e9dba9436b324230653d3c4a9104674d4"},
            {"zombie/vehicles/BaseVehicle", "hitAnimal", "(Lzombie/characters/animals/IsoAnimal;)V",
                    "d93001de17ea33ff1704d5a0214d683b80182427141087cd9c035b62dc0c8273"},
            // 暖機累加的物理秒＝接觸時鐘 updateTimeNow 每次加的值
            {"zombie/GameTime", "getPhysicsSecondsSinceLastUpdate", "()F", "d1bf720cdccc1b1818607c5d0bdffa53e7a54c2ccd24594270505860d3607e99"},
            {"zombie/GameTime", "getRealworldSecondsSinceLastUpdate", "()F", "b7dc25014b2e2b8cb8f7f45d158cc1bdd625b3246b833b7d051992d3e411bae8"},
            {"zombie/vehicles/BaseVehicle", "getMinimumSimulationLevel", "()Lzombie/UpdateSchedulerSimulationLevel;",
                    "8d7cdda40ffacf8be6e3c6239ecb2699f6bbc1a287fe46a0edaa8dee4c895c07"},
            {"zombie/vehicles/BaseVehicle", "getController", "()Lzombie/core/physics/CarController;",
                    "c548763eb88c0c7c3ec9b8b6bc2350687942a18164a6900ac48a3a97bf73a2cf"},
            {"zombie/vehicles/BaseVehicle", "getMaxPassengers", "()I", "2b99195df3cb7bf734f0e254cd46445b2b7dfde00b5ff27466d934aa707e58da"},
            {"zombie/vehicles/BaseVehicle", "getPassenger", "(I)Lzombie/vehicles/BaseVehicle$Passenger;",
                    "682a0d355a613c86c41acc4194d905e1bac1cb8b67db5997f5f6a439881845a0"},
            {"zombie/vehicles/BaseVehicle", "getAnimals", "()Ljava/util/ArrayList;", "20c208c49c4eceadd7aa0278d3e4114525510a4ea05f155a4c1ad1369e27c00c"},
            {"zombie/vehicles/BaseVehicle", "getVehicleTowing", "()Lzombie/vehicles/BaseVehicle;",
                    "15ff74f09b3e701d2dc50d97484d0dc69cd5b45b6caa9d7b81203108ed4ebe9b"},
            {"zombie/vehicles/BaseVehicle", "getVehicleTowedBy", "()Lzombie/vehicles/BaseVehicle;",
                    "587b5b281b793b841a449fb1a1e69d3f0c46e4592479167ae741a6b7a70f917b"},
            {"zombie/vehicles/BaseVehicle", "getEngineState", "()Lzombie/vehicles/BaseVehicle$engineStateTypes;",
                    "1cf6170850acbcc3d3e9dbc8bed5bc4a41dd0b89f53389fc70f40f8759b2e5e4"},
            {"zombie/vehicles/VehiclePartOwner", "getEngine", "()Lzombie/vehicles/VehiclePart;",
                    "bb3aa49f295f9f1df1099d6ebe15c4df847060f2ea1f102e7d9b4b3bcce3b154"},
            {"zombie/vehicles/VehicleParts", "getEngine", "()Lzombie/vehicles/VehiclePart;",
                    "cf76e078351e58f5315d0bdc34b06ab480eec7a4b48c355c05f0ad5602df7cba"},
            {"zombie/vehicles/VehicleEngine", "getState", "()Lzombie/vehicles/BaseVehicle$engineStateTypes;",
                    "6afd9f7b645075bb10709d5413ce6c0745c94fa447ac04f518b09237d510f40c"},
            {"zombie/vehicles/BaseVehicle", "getVehicleAlarmObject", "()Lzombie/vehicles/VehicleAlarm;",
                    "48e3bbde383456e9c4ba5221028a0ad19e5da05c81b1adbd1937390629664e46"},
            {"zombie/vehicles/BaseVehicle", "needPartsUpdate", "()Z", "95b86ed772669b71295bf05a9eba0fd61bcdaedf8025702b4d73e5d59d8e41ee"},
            {"zombie/vehicles/BaseVehicle", "isMechanicUIOpen", "()Z", "f46ffac9ad5498971b0afed79a74aff5c4a40c6c6c2def74366280e6c717ed6e"},
            {"zombie/vehicles/BaseVehicle", "isRemovedFromWorld", "()Z", "c9d27babecec56077ee8d278281d3424b4cb02a408819aa4e8824a5e7ba398d4"},
            {"zombie/vehicles/LightbarLightsMode", "isEnable", "()Z", "1df2c8c528f8d9f9756c207bfac08263f18e16b1bd969d8aecad760f3a8c09e1"},
            {"zombie/vehicles/LightbarSirenMode", "isEnable", "()Z", "34c10999b8dfe5d4224dae3f7b24b3b2c09f21a4a9cc61ae2211b131bb02b644"},
            {"zombie/vehicles/BaseVehicle", "tryReconnectToTowedVehicle", "()V", "84f70866007cfd781904ade985f26e168fe95a822bfdc57d62f31e4d3937d1db"},
            // 42.22.2：等著重掛拖車的放棄計時（閒置條件讀的 getter，與累加牆鐘秒數的那個方法）
            {"zombie/vehicles/BaseVehicle", "isWaitingToReattachTowingPartner", "()Z", "f6a95a383c96dee5fd0e0d8ded3d59468597991c73f8e4779e0bae408be1fa95"},
            {"zombie/vehicles/BaseVehicle", "shouldAbandonReattachingTowingPartner", "()Z",
                    "842ab024698456e4a142585f6b7648b16c0e6c15a9c788698f1e2a22eb194960"},
    };

    // W90（VEHICLE_SOUND_LOCKED）已於 42.23.0-RC2 退役（官方已修：Manager 新增 activeVehicles 預篩）

    /** W91 的原版前提：checkIsNearVehicle 只在 sneaking 時寫 nearWallCrouching，isSneaking／isNearWallCrouching 是純讀取，DistTo 純計算。 */
    static final String[][] NEAR_VEHICLE_LOCKED = {
            {"zombie/characters/IsoGameCharacter", "checkIsNearVehicle", "()Z", "5c0bcde0612b709c59c296661383d3dd8f2598b67114af59357f6eadba771562"},
            {"zombie/characters/IsoGameCharacter", "isSneaking", "()Z", "a3be7234328eafcbc8b0aa212294ded6bdce373a9ee7111f3e4874191c48af45"},
            {"zombie/characters/IsoGameCharacter", "isNearWallCrouching", "()Z", "280ad5eb6afb0840791692f57315e22038553f4c48fff48b61fc591f20aabcdc"},
            {"zombie/iso/IsoMovingObject", "DistTo", "(Lzombie/iso/IsoMovingObject;)F", "87ab4d70da6a28fdd1c19e707f703a18db4e557aa8212a69630c09289b005179"},
            {"zombie/iso/IsoCell", "getVehicles", "()Ljava/util/Set;", "d6336fcf5a324308e46c5271b179cdb91d1cf5d5d42c88040901dec9db072961"},
    };

    /** W89（2cx）／W90（2cy）／W91（2cz）：原版前提、同形手術、helper 契約。任一前提變紅＝先重新分析等價或撤刀，不改斷言讓它變綠。 */
    static int checkVehicleUpdateCuts(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String sched = "zombie/MovingObjectUpdateScheduler";
        String bucket = "zombie/MovingObjectUpdateSchedulerUpdateBucket";
        String mov = "zombie/iso/IsoMovingObject";
        String veh = "zombie/vehicles/BaseVehicle";
        String addDesc = "(L" + mov + ";)V";
        String throttle = "zombie/mdc/IdleVehicleThrottle";
        String throttleDesc = "(L" + bucket + ";L" + mov + ";)V";
        JarIndex index = JarIndex.load(jar);

        // ---- W89 ----
        MethodNode vStart = methodFromJar(jar, sched, "startFrame", "()V");
        AbstractInsnNode add = firstCall(vStart, Opcodes.INVOKEVIRTUAL, bucket, "add", addDesc);
        AbstractInsnNode aa = add == null ? null : prevReal(prevReal(add));
        failed += check("W89 vanilla 前提：bucket.add 全 jar 只有 startFrame 呼叫 1 次（getUpdateOrderIndex→aaload→aload_3→add→goto）",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, bucket, "add", addDesc).equals(List.of(sched + ".startFrame()V"))
                        && add != null && isVar(prevReal(add), Opcodes.ALOAD, 3) && aa.getOpcode() == Opcodes.AALOAD
                        && isCall(prevReal(aa), Opcodes.INVOKEVIRTUAL, "zombie/UpdateSchedulerSimulationLevel", "getUpdateOrderIndex", "()I")
                        && nextReal(add).getOpcode() == Opcodes.GOTO);
        // frameStep 對車只更新 FrameKeeperComponent.frameNo（只有 frameStep 自己讀）並巡訪 ECSFrameStep 元件；全 jar 只有 CharacterInputComponent
        // 實作 ECSFrameStep，BaseVehicle 是 final、它與 IsoMovingObject／IsoObject 都不覆寫 frameStep／registerECSComponents。
        String frameStepIf = "zombie/characters/ecs/componentmods/ECSFrameStep";
        Set<String> frameSteppers = frameStepImplementers(index.classes(), frameStepIf);
        boolean ecsOk = frameSteppers.equals(Set.of("zombie/characters/component/CharacterInputComponent"))
                && (index.classes().get(veh).access & Opcodes.ACC_FINAL) != 0;
        for (String c : List.of(veh, mov, "zombie/iso/IsoObject")) {
            ecsOk &= declaredMethod(index.classes().get(c), "frameStep", "()V") == null
                    && declaredMethod(index.classes().get(c), "registerECSComponents", "()V") == null;
        }
        failed += check("W89 vanilla 前提：ECSFrameStep 只有 CharacterInputComponent 實作（實際 " + frameSteppers + "）；BaseVehicle 是 final，"
                        + "它與 IsoMovingObject／IsoObject 不覆寫 frameStep／registerECSComponents（跳過 frameStep 只讓 frameNo 落後）",
                ecsOk);
        Map<String, ClassNode> withFake = new HashMap<>(index.classes());
        ClassNode fakeStep = new ClassNode();
        fakeStep.name = "zombie/mdc/W89FakeFrameStep";
        fakeStep.superName = "java/lang/Object";
        fakeStep.interfaces.add(frameStepIf);
        withFake.put(fakeStep.name, fakeStep);
        failed += check("W89 ECSFrameStep 普查負對照：多一個實作 ECSFrameStep 的類別 → 普查變紅",
                !frameStepImplementers(withFake, frameStepIf).equals(frameSteppers));
        MethodNode pStart = method(distJava, sched, "startFrame", "()V");
        String startExpected = methodText(vStart).replace("INVOKEVIRTUAL " + bucket + ".add " + addDesc,
                "INVOKESTATIC " + throttle + ".add " + throttleDesc);
        failed += check("W89 手術後：startFrame 唯一的 bucket.add 同形改道 IdleVehicleThrottle.add，其餘指令與 frames 不變；"
                        + "MovingObjectUpdateScheduler 其餘方法不變",
                !startExpected.equals(methodText(vStart)) && startExpected.equals(methodText(pStart))
                        && otherMethodsSame(jar, distJava, sched, "startFrame", "()V"));
        MethodNode hAdd = method(distJava, throttle, "add", throttleDesc);
        failed += check("W89 helper 契約：add 呼叫原版 bucket.add 2 處（off／一般路徑與判斷後），都不在 try 內（例外照原版上拋）",
                countExactCalls(hAdd, Opcodes.INVOKEVIRTUAL, bucket, "add", addDesc) == 2
                        && callsInTry(hAdd, Opcodes.INVOKEVIRTUAL, bucket, "add", addDesc) == 0);
        failed += shaLocks(jar, "W89", IDLE_VEHICLE_LOCKED);
        // 暖機在 startFrame（newFrame）讀一次物理秒，接觸時鐘在同一幀的 postupdate 讀，兩邊必須是同一個值。fpsMultiplier 的寫入者
        // （javap 逐一看過）：GameServer.main 在主迴圈每幀寫一次（世界更新之外）、GameTime.<init>、FPSTracking.frameStep（只有
        // 客戶端 GameWindow 呼叫）；AnimatedModel 三個方法與 IsoDeadBody.reanimate 是「存→設→呼叫動畫更新→finally 還原」，
        // 呼叫結束就還原。寫入者或次數變了就紅，要重新分析。
        Map<String, Integer> fpsWriters = jarWideFieldRefs(jar, Opcodes.PUTFIELD, "zombie/GameTime", "fpsMultiplier");
        List<String> fpsTrackCallers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, "zombie/FPSTracking", "frameStep", "()J");
        failed += check("W89 vanilla 前提：GameTime.fpsMultiplier 的寫入者與 42.21 相同（實際 " + fpsWriters + "；FPSTracking.frameStep 的呼叫者 "
                        + fpsTrackCallers + " 都在 GameWindow）；暖機讀的物理秒與同一幀 postupdate 接觸時鐘加的相同",
                fpsWriters.equals(Map.of("zombie/FPSTracking.frameStep", 2, "zombie/GameTime.<init>", 1,
                        "zombie/core/skinnedmodel/advancedanimation/AnimatedModel.renderMain", 3,
                        "zombie/core/skinnedmodel/advancedanimation/AnimatedModel.setModelData", 3,
                        "zombie/core/skinnedmodel/advancedanimation/AnimatedModel.updateInternal", 5,
                        "zombie/iso/objects/IsoDeadBody.reanimate", 3, "zombie/network/GameServer.main", 1))
                        && !fpsTrackCallers.isEmpty() && fpsTrackCallers.stream().allMatch(c -> c.startsWith("zombie/GameWindow.")));

        // W90 已於 42.23.0-RC2 退役（官方已修）

        // ---- W91 ----
        String player = "zombie/characters/IsoPlayer";
        String gate = "zombie/mdc/NearVehicleSneakGate";
        MethodNode vInt2 = methodFromJar(jar, player, "updateInternal2", "()Z");
        failed += check("W91 vanilla 前提：updateInternal2 恰 2 個 checkIsNearVehicle()，前後語境都是 checkIsNearWall→pop→aload_0→呼叫→pop→aload_0→updateExt"
                        + "（回傳值沒人用）",
                nearVehicleCtx(vInt2));
        MethodNode int2Mutated = methodFromJar(jar, player, "updateInternal2", "()Z");
        AbstractInsnNode firstNear = firstCall(int2Mutated, Opcodes.INVOKEVIRTUAL, player, "checkIsNearVehicle", "()Z");
        int2Mutated.instructions.set(nextReal(firstNear), new InsnNode(Opcodes.NOP));
        failed += check("W91 語境負對照：第一個 checkIsNearVehicle 後面的 pop 換成 NOP（回傳值被用到）→ 語境鎖變紅",
                !nearVehicleCtx(int2Mutated));
        List<String> nearWatched = List.of("isSneaking()Z", "checkIsNearVehicle()Z", "isNearWallCrouching()Z");
        Map<String, Set<String>> nearDecl = declarersUnder(index.classes(), player, nearWatched);
        failed += check("W91 vanilla 前提：IsoPlayer 與全 jar 子類（含 IsoAnimal）不覆寫 isSneaking／checkIsNearVehicle／isNearWallCrouching"
                        + "（實際 " + nearDecl + "）；BaseVehicle 不覆寫 DistTo(IsoMovingObject)",
                nearDecl.isEmpty() && declaredMethod(index.classes().get(veh), "DistTo", "(L" + mov + ";)F") == null);
        Map<String, ClassNode> withFakePlayer = new HashMap<>(index.classes());
        ClassNode fakePlayer = new ClassNode();
        fakePlayer.name = "zombie/mdc/W91FakeAnimal";
        fakePlayer.superName = "zombie/characters/animals/IsoAnimal";
        fakePlayer.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "isSneaking", "()Z", null, null));
        withFakePlayer.put(fakePlayer.name, fakePlayer);
        failed += check("W91 覆寫普查負對照：多一個 IsoAnimal 子類覆寫 isSneaking()Z → 普查變紅",
                !declarersUnder(withFakePlayer, player, nearWatched).isEmpty());
        String int2Expected = methodText(vInt2).replace("INVOKEVIRTUAL " + player + ".checkIsNearVehicle ()Z",
                "INVOKESTATIC " + gate + ".checkIsNearVehicle (L" + player + ";)Z");
        failed += check("W91 手術後：updateInternal2 兩處 checkIsNearVehicle 同形改道 NearVehicleSneakGate，其餘指令與 frames 不變",
                !int2Expected.equals(methodText(vInt2)) && int2Expected.equals(methodText(method(distJava, player, "updateInternal2", "()Z"))));
        MethodNode hNear = method(distJava, gate, "checkIsNearVehicle", "(L" + player + ";)Z");
        failed += check("W91 helper 契約：原版 checkIsNearVehicle 4 處（off、停用、潛行、抽查），都不在 try 內；跳過前先呼叫 isSneaking",
                countExactCalls(hNear, Opcodes.INVOKEVIRTUAL, player, "checkIsNearVehicle", "()Z") == 4
                        && callsInTry(hNear, Opcodes.INVOKEVIRTUAL, player, "checkIsNearVehicle", "()Z") == 0
                        && countExactCalls(hNear, Opcodes.INVOKEVIRTUAL, player, "isSneaking", "()Z") == 1);
        failed += shaLocks(jar, "W91", NEAR_VEHICLE_LOCKED);
        return failed;
    }

    /**
     * W92 的原版前提：迴圈本體與它呼叫的動物方法、伺服器上 start 到不了（isListenerInRange）、eventInstance 只由 start／stop 寫、
     * 動物 emitter 在伺服器是 Dummy（建構子的選擇與 playVocals 回 0）。
     */
    static final String[][] LOOP_SOUND_LOCKED = {
            {"zombie/iso/IsoCell", "ProcessObjects", "(Ljava/util/Iterator;)V", "482151bcdc4bf7d5855220eb77360ab2e252fa7d09eeed0639fb93285adc1763"},
            {"zombie/characters/animals/IsoAnimal", "isOnHook", "()Z", "40afe5947fa50a1e539164ccc0d19239e1b4c0b259019018a2718cd915545a5c"},
            {"zombie/characters/animals/IsoAnimal", "updateVocalProperties", "()V", "513f9b2b9aec11fcf16426160dc8a5b600fc50d0ec48cd76402d2394911c0836"},
            {"zombie/characters/animals/IsoAnimal", "updateLoopingSounds", "()V", "a01a611a329684939829ebff66b1b55b599175c177a7eebd5a68a46f157128d8"},
            {"zombie/characters/animals/IsoAnimal", "updateRunLoopingSound", "()V", "eb5292f5372e8c4d3ab8b4492b8d407d0520c5bebd944f8716ceb9745e7bfe64"},
            {"zombie/characters/animals/IsoAnimal", "updateWalkLoopingSound", "()V", "b3818a2c1e8eae6e0839bf04b3dd46b9fe883d3c9ac7802f0a86d5e2b64229ee"},
            {"zombie/characters/animals/IsoAnimal", "getAnimalSoundState", "(Ljava/lang/String;)Lzombie/characters/animals/AnimalSoundState;", "ab3bb18a876a70b0399698abc8c256c6b0c423804ac3402c318133255ff54e2a"},
            {"zombie/characters/animals/AnimalSoundState", "isPlaying", "()Z", "caeec2a6255f04240aeadc3c2c94ac9a8fbec79ea0d725bd40f15eda19de6732"},
            {"zombie/characters/animals/AnimalSoundState", "start", "(Ljava/lang/String;I)J", "c8d7ca0925f884b53debe8a3638a9199666bdf7c43726b48db713935c36cd47e"},
            {"zombie/characters/animals/AnimalSoundState", "stop", "()V", "eb9c01e227eacf410e71e0359edd7fd06275b6198043c0296cc89b8420a9fff6"},
            {"zombie/SoundManager", "isListenerInRange", "(FFF)Z", "07f932a50e7f593d3c38da44776b3b88fe5c32677dc9e098d24e5faaf287ad29"},
            {"zombie/characters/DummyCharacterSoundEmitter", "playVocals", "(Ljava/lang/String;)J", "20773656392e552ad141f354903e4a432daae528422f28c91d5ba8608de4e43e"},
            // 42.22.2 重驗（2026-11-10）：只多 climbData／primaryHandMask／secondaryHandMask 初值、hitInfoList 改 ArrayList，emitter 二選一不變。
            {"zombie/characters/IsoGameCharacter", "<init>", "(Lzombie/iso/IsoCell;FFF)V", "166ed2a4e65adafa1b92d9b0156287ab55158111a88c082428617049653da041"},
            {"zombie/characters/IsoGameCharacter", "getEmitter", "()Lzombie/characters/BaseCharacterSoundEmitter;", "ca3aa85b43398ac29388493af6ccff4ea4a7cca855c05501c8706f686ae5f7b8"},
    };

    /** W93 的原版前提：sendUpdateToClient 本體（getPacket 在動物迴圈前、迴圈內沒有改連線狀態的呼叫）與 helper 讀的連線／玩家 getter。 */
    static final String[][] RELEVANCY_HOIST_LOCKED = {
            {"zombie/popman/animal/AnimalSynchronizationManager", "sendUpdateToClient",
                    "(Lzombie/core/raknet/UdpConnection;ZLjava/util/HashSet;)V", "3803f9185b7e510af262d8cee0d282ad98d7c2ca9c083e8a5d2a0df8d34896c4"},
            {"zombie/core/raknet/UdpConnection", "RelevantTo", "(FFF)Z", "6ee3d2031937ef6897a9f4513a429039a61a4511403a9cdaffcdca9e9de08273"},
            {"zombie/core/raknet/UdpConnection", "getChunkGridWidth", "()I", "8cfa349a2b067a71ae784c43b887f994081878b67fc483e97fa94bbda180bca3"},
            {"zombie/core/raknet/UdpConnection", "getRelevantRange", "()B", "79615f201e2b67752f474e56e3bf4d6aefba18bd29dd2fa0d2316ac93ed36bd6"},
            {"zombie/core/raknet/UdpConnection", "getPlayerAt", "(I)Lzombie/characters/IsoPlayer;", "d8167c53b7dfcdddf8781bab7a748053411e68931d103ed62b849926791022ec"},
            {"zombie/characters/IsoGameCharacter", "getVehicle", "()Lzombie/vehicles/BaseVehicle;", "57811147b9f5538d8340ee925d432682bf6af61dd1e7094f874075e26c820079"},
    };

    /** W94 的原版前提：呼叫點所在方法、寫入、唯一讀者（42.23 起伺服器會讀）與唯一呼叫者（排除 IsoAnimal）。42.23.0 重驗（2026-12-14）。 */
    static final String[][] BODY_LAST_STATE_LOCKED = {
            // 前三個與 42.22.2 相同；Bandages.update 開頭改成 GameClient.client，updateBandages 開頭排除 IsoAnimal。
            {"zombie/characters/IsoPlayer", "postupdateInternal", "()V", "96bd4f6465bca9538efd24ce676a7109da2210e1057e4899ce5a9fc0fb3fdb29"},
            {"zombie/characters/BodyDamage/BodyDamage", "setBodyPartsLastState", "()V", "83020399854cb89d462b901e3483ad6186e50c6c47b2032ec1983e4948933278"},
            {"zombie/characters/BodyDamage/BodyDamage", "getBodyPartsLastState",
                    "(Lzombie/characters/BodyDamage/BodyPartType;)Lzombie/characters/BodyDamage/BodyPartLast;", "b9c37d1a8cafc32228660eefc68298ed0c62ca560bef3a708f0d292ae405381d"},
            {"zombie/characters/IsoGameCharacter$Bandages", "update", "(Lzombie/characters/IsoGameCharacter;)V", "2d73ca344b6afd54040031349351f88aeb7a945efbfe777528d2126658443d8b"},
            {"zombie/characters/IsoGameCharacter", "updateBandages", "()V", "90066072ebb91a338881547faf7e1990db7e302074bd2fe49bbb53086cdd6090"},
    };

    /** W95 探針判讀依據：idle＝沒有遷徙定義就 return；迴圈只對 rainCatcher > 0 做事；sim 用原版送出半徑；汽油集雨與降水幀用的原版讀取器。 */
    static final String[][] ANIMAL_PROBES_LOCKED = {
            {"zombie/characters/animals/AnimalZones", "updateVirtualAnimals", "()V", "8b6433916ddeba143aac12bb118334cbc4ebf658a04c2f974a7418c230272034"},
            {"zombie/characters/animals/VirtualAnimal", "update", "()V", "4d555295abfeffcbe02bee4f8ab875cce581781efae100eb10f9fa55ce5726dc"},
            {"zombie/entity/components/fluids/FluidContainerUpdateSystem", "updateSimulation", "()V", "96cd16cb8eb068aa74730a841c6612094099b870ddf27cadd713c41574181aa1"},
            {"zombie/entity/components/fluids/FluidContainerUpdateSystem", "updateEntity",
                    "(Lzombie/entity/GameEntity;Lzombie/entity/components/fluids/FluidContainer;Z)V", "dcecab3e7c1207a7c5fe50e49772b06c54030902c927b3ee363b1ca4ee8684a3"},
            {"zombie/entity/components/fluids/FluidContainer", "getRainCatcher", "()F", "f129591e1357f00533b0872bf260f9f84d12b420ca2f36a403bbcb3dbe9f25e1"},
            {"zombie/entity/components/fluids/FluidContainer", "isQualifiesForMetaStorage", "()Z", "a4a193ac443a72866b22e922b9e2800c06d1f78ee7d96c5c45b828fa8180da40"},
            {"zombie/entity/components/fluids/FluidContainer", "canPlayerEmpty", "()Z", "b18b094b0f68a0a956445aad9d911531f7d764e43fb19853bf0c0baee5d079f2"},
            {"zombie/entity/components/fluids/FluidContainer", "isEmpty", "()Z", "f11f6a4af729f8dc47976ae23297b8611da3986895721a7c73d7c4f592fb9ff7"},
            {"zombie/entity/components/fluids/FluidContainer", "getPrimaryFluid", "()Lzombie/entity/components/fluids/Fluid;", "eb8f2a8ec3e56d9d5560143a0d0bbd7404a36e59fe837414362905c8f097eb5e"},
            {"zombie/entity/components/fluids/Fluid", "getFluidTypeString", "()Ljava/lang/String;", "9c5e24f4a1b1f5a0e515cd727223e8884359cdccdb726797ae07235d4637e743"},
            // 探針自己算 isEmpty＋primary 時只呼叫這幾個 getter：本體只有 getfield＋return（不重算快取）
            {"zombie/entity/components/fluids/FluidInstance", "getAmount", "()F", "ce761074fc071ffc27d9e34be8f2b27ecff969d8137f3997e28d8e93c52e4977"},
            {"zombie/entity/components/fluids/FluidInstance", "getFluid", "()Lzombie/entity/components/fluids/Fluid;", "e0df8b8219caa7e57bec601afdd9602c02da3496b000fe950691fd28a0fdf652"},
            {"zombie/entity/components/fluids/FluidContainer", "getCapacity", "()F", "0221a05215138da71b93498ae6248fa144237b8b8c2c54c710959603f3e60fd0"},
            // 探針照抄的加總順序（由尾到頭）與容量夾值（capacity - amount < 0.001F → amount = capacity）
            {"zombie/entity/components/fluids/FluidContainer", "recalculateCaches", "(ZZ)V", "6f2a3731d700ac2b9a1104c1133363e412d7611d7821159f282bd5bda880e5d5"},
            {"zombie/iso/weather/ClimateManager", "getPrecipitationIntensity", "()F", "76ef2a89be20e37b51d2a91b50a4da16798aa14bd8e7a6d9a5e024a77c786846"},
    };

    /**
     * W111（2ds）：S 的入口（addComponent、bucket listener）、成員判斷、原版迴圈每件判斷與 View 覆寫所依賴的原版本體
     * （W95 的 ANIMAL_PROBES_LOCKED 已鎖 updateSimulation／updateEntity 與幾個 FluidContainer 讀取者，這裡不重複）。
     */
    static final String[][] FLUID_DRY_SKIP_LOCKED = {
            {"zombie/entity/GameEntity", "addComponent", "(Lzombie/entity/Component;)Z", "b88c5caff19e69f14a2780866ee9de22d94fe1e8a6c96f5cb310c14573eebdc3"},
            {"zombie/entity/GameEntity", "isValidEngineEntity", "()Z", "1fb5b6c8decc22132f6d3943f664db07d10f7f859079fb816ec926d17d4da9c0"},
            {"zombie/entity/GameEntity", "hasComponents", "()Z", "eb961a9b00f04671ffd7a52bd0efc7e60124a9b98f0f62d960050690dc5c3ecb"},
            {"zombie/entity/GameEntity", "getBucketBits", "()Lzombie/entity/util/BitSet;", "50dcf836c474c2648b799416ec61da73e26ae8244ffa4b34fc7a28ca4600624f"},
            {"zombie/entity/GameEntity", "getFluidContainer", "()Lzombie/entity/components/fluids/FluidContainer;", "16d876e215bd09411c77ae47ecaa5ba8afcc4c0206032201cbe31ca470a4a67e"},
            {"zombie/entity/Component", "getGameEntity", "()Lzombie/entity/GameEntity;", "99a2ceda3736e0063a463a69191078873a9b79b56652ee819b0b4007763471aa"},
            {"zombie/entity/Component", "isValid", "()Z", "6a8d8a3dce6f8cb4b392fe22d7b4520eba6f7c5ef35b43e9260ae99d67b2bee9"},
            {"zombie/entity/EntityBucket", "addListener", "(ILzombie/entity/IBucketListener;)V", "2f10abef5bf6656674809e96c3b6e4d26448460c7310c84cd517378e9f8c55a5"},
            {"zombie/entity/EntityBucket", "updateMembership", "(Lzombie/entity/GameEntity;)V", "b1acc29ff98da50baca82fab1455ee2a36f5921b6aceafc2edfa94554fb95937"},
            {"zombie/entity/EntityBucket", "getEntities", "()Lzombie/entity/util/ImmutableArray;", "bac72a6776ae73069793e31cddeb7316204ff816778715cf9f6574c9827d8de2"},
            {"zombie/entity/components/fluids/FluidContainerUpdateSystem", "isValidEntity", "(Lzombie/entity/GameEntity;)Z", "028c2753eee4f84266f1507aee26319401783812aa77ff8d27533d925b00beab"},
            {"zombie/entity/components/fluids/FluidContainer", "getAmount", "()F", "71ef26bb4dbabc4f57f52dffa3eab90b93dbfaf9ce8436399f4b3106e695ac0a"},
            {"zombie/entity/components/fluids/FluidContainer", "recalculateCaches", "()V", "5eeed7068b518765298d7531bc703f0a94fe354ec63d2f9225aca38ae61b8876"},
            {"zombie/entity/components/fluids/FluidContainer", "isMultiTileMoveable", "()Z", "9b7dda6f202ba52a9fd2c02ba980671514ee54aaffbd79fe1c605319e8623e71"},
            // View 覆寫 get 記游標、pick／follow 用 indexOf 找原版位置：原版迴圈每圈 invokevirtual get／size
            {"zombie/entity/util/ImmutableArray", "get", "(I)Ljava/lang/Object;", "a360d515cc6c767b8450730f4c793a3a7c507515c0c1f656ab20790ef557a7d2"},
            {"zombie/entity/util/ImmutableArray", "size", "()I", "e5ad25523e38866f49830a7c36101ab63ab524fee4c4e4c5902727113729c996"},
            {"zombie/entity/util/ImmutableArray", "indexOf", "(Ljava/lang/Object;Z)I", "7761bf791c70cfae0e05fed85ac70528ed87795d71881a46f1ffd7efebdd0ae0"},
            // ImmutableArray 委派的本體、helper 組 OUT（add／truncate／clear）與切後綴時直接用到的 Array 方法
            {"zombie/entity/util/Array", "indexOf", "(Ljava/lang/Object;Z)I", "35f7cf5a43a3a8b6d11065e9de2345356c348effcc1b65ce9472478512ae110b"},
            {"zombie/entity/util/Array", "get", "(I)Ljava/lang/Object;", "d055e39bd0adcb21372240a9930965cc65ecf16b3044426b14fd162e3a6156b2"},
            {"zombie/entity/util/Array", "add", "(Ljava/lang/Object;)V", "5c9f64cdfe2fada4a96984ca796555c80b76275ed666281db0058311c94e6a20"},
            {"zombie/entity/util/Array", "truncate", "(I)V", "00360a3070db9976db39ab2e6f33bf7e01d4e55a1daf203541391cec878507d7"},
            {"zombie/entity/util/Array", "clear", "()V", "6a5f496cf74e2e6ab34f00270ac4ff2c7edb753e7053198f49434c8a86e2159b"},
            {"zombie/entity/util/Array", "resize", "(I)[Ljava/lang/Object;", "954d0548997ec5ac8872196ca16db70e21331cb2dec5ed3921d9b1d1d0408dae"},
    };

    /** W92（2da）／W93（2db）／W94（2dc）／W95（2dd）／W111（2ds）：原版前提、同形手術、helper 契約。任一前提變紅＝先重新分析等價或撤刀，不改斷言讓它變綠。 */
    static int checkAnimalCuts(Path jar, Path distJava) throws Exception {
        int failed = 0;
        JarIndex index = JarIndex.load(jar);
        String animal = "zombie/characters/animals/IsoAnimal";

        // ---- W92 ----
        String cell = "zombie/iso/IsoCell";
        String loopGate = "zombie/mdc/AnimalLoopSoundGate";
        String itDesc = "()Ljava/util/Iterator;";
        MethodNode vProc = methodFromJar(jar, cell, "ProcessObjects", "(Ljava/util/Iterator;)V");
        AbstractInsnNode setIt = firstCall(vProc, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", itDesc);
        failed += check("W92 vanilla 前提：ProcessObjects 恰 1 個 Set.iterator（aload_0→getfield objectList→呼叫→astore_2），迴圈只呼叫 "
                        + "isOnHook／updateVocalProperties／updateLoopingSounds",
                countExactCalls(vProc, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", itDesc) == 1 && setIt != null
                        && isField(prevReal(setIt), Opcodes.GETFIELD, cell, "objectList", "Ljava/util/Set;")
                        && isVar(prevReal(prevReal(setIt)), Opcodes.ALOAD, 0) && isVar(nextReal(setIt), Opcodes.ASTORE, 2)
                        && countExactCalls(vProc, Opcodes.INVOKEVIRTUAL, animal, "isOnHook", "()Z") == 1
                        && countExactCalls(vProc, Opcodes.INVOKEVIRTUAL, animal, "updateVocalProperties", "()V") == 1
                        && countExactCalls(vProc, Opcodes.INVOKEVIRTUAL, animal, "updateLoopingSounds", "()V") == 1);
        List<String> loopWatched = List.of("isOnHook()Z", "updateVocalProperties()V", "updateLoopingSounds()V", "updateRunLoopingSound()V",
                "updateWalkLoopingSound()V", "getAnimalSoundState(Ljava/lang/String;)Lzombie/characters/animals/AnimalSoundState;");
        Map<String, Set<String>> loopDecl = declarersUnder(index.classes(), animal, loopWatched);
        boolean onlyAnimal = loopDecl.size() == loopWatched.size() && loopDecl.values().stream().allMatch(s -> s.equals(Set.of(animal)));
        failed += check("W92 vanilla 前提：IsoAnimal 的子類別不覆寫迴圈呼叫的方法（實際 " + loopDecl + "）", onlyAnimal);
        Map<String, ClassNode> withFakeAnimal = new HashMap<>(index.classes());
        ClassNode fakeAnimal = new ClassNode();
        fakeAnimal.name = "zombie/mdc/W92FakeAnimal";
        fakeAnimal.superName = animal;
        fakeAnimal.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "updateLoopingSounds", "()V", null, null));
        withFakeAnimal.put(fakeAnimal.name, fakeAnimal);
        failed += check("W92 覆寫普查負對照：多一個 IsoAnimal 子類覆寫 updateLoopingSounds → 普查變紅",
                !declarersUnder(withFakeAnimal, animal, loopWatched).equals(loopDecl));
        String ass = "zombie/characters/animals/AnimalSoundState";
        ClassNode vAss = classNodeFromJar(jar, ass);
        int eiStart = countExactFields(declaredMethod(vAss, "start", "(Ljava/lang/String;I)J"), Opcodes.PUTFIELD, ass, "eventInstance", "J");
        int eiStop = countExactFields(declaredMethod(vAss, "stop", "()V"), Opcodes.PUTFIELD, ass, "eventInstance", "J");
        failed += check("W92 vanilla 前提：eventInstance 全 jar 恰 3 個 putfield（start 1、stop 2）",
                jarWideFieldReadCensus(jar, Opcodes.PUTFIELD, ass, "eventInstance") == 3 && eiStart == 1 && eiStop == 2);
        String igc = "zombie/characters/IsoGameCharacter";
        String emDesc = "Lzombie/characters/BaseCharacterSoundEmitter;";
        boolean emitterFinal = classNodeFromJar(jar, igc).fields.stream()
                .anyMatch(f -> f.name.equals("emitter") && (f.access & Opcodes.ACC_FINAL) != 0);
        failed += check("W92 vanilla 前提：IsoGameCharacter.emitter 是 final，全 jar 恰 2 個 putfield、都在 <init>(IsoCell,FFF)（Dummy／真 emitter 二選一）",
                emitterFinal && jarWideFieldReadCensus(jar, Opcodes.PUTFIELD, igc, "emitter") == 2
                        && countExactFields(methodFromJar(jar, igc, "<init>", "(Lzombie/iso/IsoCell;FFF)V"), Opcodes.PUTFIELD, igc, "emitter", emDesc) == 2);
        MethodNode vGsMain = methodFromJar(jar, "zombie/network/GameServer", "main", "([Ljava/lang/String;)V");
        AbstractInsnNode smPut = null;
        for (AbstractInsnNode in : vGsMain.instructions) {
            if (isField(in, Opcodes.PUTSTATIC, "zombie/SoundManager", "instance", "Lzombie/BaseSoundManager;")) {
                smPut = in;
            }
        }
        failed += check("W92 vanilla 前提：SoundManager.instance 全 jar 恰 2 個寫入（GameServer.main 與客戶端 GameWindow），GameServer.main 那個是 new SoundManager()",
                jarWideFieldReadCensus(jar, Opcodes.PUTSTATIC, "zombie/SoundManager", "instance") == 2 && smPut != null
                        && isCall(prevReal(smPut), Opcodes.INVOKESPECIAL, "zombie/SoundManager", "<init>", "()V")
                        && prevReal(prevReal(smPut)).getOpcode() == Opcodes.DUP
                        && prevReal(prevReal(prevReal(smPut))) instanceof TypeInsnNode tNew && tNew.getOpcode() == Opcodes.NEW
                        && tNew.desc.equals("zombie/SoundManager"));
        String procExpected = methodText(vProc).replace("INVOKEINTERFACE java/util/Set.iterator " + itDesc + " (itf)",
                "INVOKESTATIC " + loopGate + ".iterator (Ljava/util/Set;)Ljava/util/Iterator;");
        failed += check("W92 手術後：ProcessObjects 唯一的 Set.iterator 同形改道 AnimalLoopSoundGate.iterator，其餘指令與 frames 不變",
                !procExpected.equals(methodText(vProc))
                        && procExpected.equals(methodText(method(distJava, cell, "ProcessObjects", "(Ljava/util/Iterator;)V"))));
        MethodNode hIt = method(distJava, loopGate, "iterator", "(Ljava/util/Set;)Ljava/util/Iterator;");
        failed += check("W92 helper 契約：先判斷 GameServer.server；回空 iterator 只有 1 處；原版 set.iterator() 2 處（off／其餘，含抽樣量時間），"
                        + "都不在 try 內；回空 iterator 前必經稽核與停用判斷",
                countExactFields(hIt, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z") == 1
                        && countExactCalls(hIt, Opcodes.INVOKESTATIC, "java/util/Collections", "emptyIterator", itDesc) == 1
                        && countExactCalls(hIt, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", itDesc) == 2
                        && callsInTry(hIt, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", itDesc) == 0
                        && firstCallIndex(hIt, Opcodes.INVOKESTATIC, loopGate, "audit", "(Ljava/util/Set;)V")
                                < firstCallIndex(hIt, Opcodes.INVOKESTATIC, "java/util/Collections", "emptyIterator", itDesc));
        failed += shaLocks(jar, "W92", LOOP_SOUND_LOCKED);

        // ---- W93 ----
        String asm = "zombie/popman/animal/AnimalSynchronizationManager";
        String udp = "zombie/core/raknet/UdpConnection";
        String sendDesc = "(L" + udp + ";ZLjava/util/HashSet;)V";
        String getPacketDesc = "(Lzombie/network/PacketTypes$PacketType;)Lzombie/network/packets/INetworkPacket;";
        MethodNode vSend = methodFromJar(jar, asm, "sendUpdateToClient", sendDesc);
        Set<String> udpCalls = new java.util.TreeSet<>();
        for (AbstractInsnNode in : vSend.instructions) {
            if (in instanceof MethodInsnNode mi && mi.owner.equals(udp)) {
                udpCalls.add(mi.name + mi.desc);
            }
        }
        Set<String> wantUdp = Set.of("getConnectedGUID()J", "getPacket" + getPacketDesc, "getRelevantRange()B", "RelevantTo(FFF)Z");
        failed += check("W93 vanilla 前提：sendUpdateToClient 兩個 getPacket 都在 RelevantTo 之前；對連線只呼叫 getConnectedGUID／getPacket／"
                        + "getRelevantRange／RelevantTo（實際 " + udpCalls + "），沒有改連線狀態的呼叫",
                lastCallIndex(vSend, Opcodes.INVOKEVIRTUAL, udp, "getPacket", getPacketDesc)
                        < firstCallIndex(vSend, Opcodes.INVOKEVIRTUAL, udp, "RelevantTo", "(FFF)Z")
                        && udpCalls.equals(wantUdp));
        MethodNode hGetPacket = method(distJava, "zombie/mdc/AnimalRequestGate", "getPacket", "(L" + udp + ";" + getPacketDesc.substring(1));
        String relGate = "zombie/mdc/AnimalRelevancyGate";
        failed += check("W93 helper 契約：AnimalRequestGate.getPacket 恰 1 次 beginConnection，在原版 getPacket 之前",
                countExactCalls(hGetPacket, Opcodes.INVOKESTATIC, relGate, "beginConnection", "(L" + udp + ";)V") == 1
                        && firstCallIndex(hGetPacket, Opcodes.INVOKESTATIC, relGate, "beginConnection", "(L" + udp + ";)V")
                                < firstCallIndex(hGetPacket, Opcodes.INVOKEVIRTUAL, udp, "getPacket", getPacketDesc));
        MethodNode hBegin = method(distJava, relGate, "beginConnection", "(L" + udp + ";)V");
        MethodNode hMatch = method(distJava, relGate, "hoistMatches", "(L" + udp + ";)Z");
        failed += check("W93 helper 契約：beginConnection 與 hoistMatches 都各算一次 alignedRadius／anyPlayerInVehicle（同一份算法，不另寫）",
                countExactCalls(hBegin, Opcodes.INVOKESTATIC, relGate, "alignedRadius", "(L" + udp + ";)F") == 1
                        && countExactCalls(hBegin, Opcodes.INVOKESTATIC, relGate, "anyPlayerInVehicle", "(L" + udp + ";)Z") == 1
                        && countExactCalls(hMatch, Opcodes.INVOKESTATIC, relGate, "alignedRadius", "(L" + udp + ";)F") == 1
                        && countExactCalls(hMatch, Opcodes.INVOKESTATIC, relGate, "anyPlayerInVehicle", "(L" + udp + ";)Z") == 1);
        failed += shaLocks(jar, "W93", RELEVANCY_HOIST_LOCKED);

        // ---- W94 ----
        String player = "zombie/characters/IsoPlayer";
        String bd = "zombie/characters/BodyDamage/BodyDamage";
        String bdDesc = "()L" + bd + ";";
        String chr = "zombie/characters/IsoGameCharacter";
        MethodNode vPost = methodFromJar(jar, player, "postupdateInternal", "()V");
        AbstractInsnNode setLast = firstCall(vPost, Opcodes.INVOKEVIRTUAL, bd, "setBodyPartsLastState", "()V");
        failed += check("W94 vanilla 前提：postupdateInternal 恰 1 個 setBodyPartsLastState（aload_0→getBodyDamage→呼叫→return）",
                countExactCalls(vPost, Opcodes.INVOKEVIRTUAL, bd, "setBodyPartsLastState", "()V") == 1 && setLast != null
                        && isCall(prevReal(setLast), Opcodes.INVOKEVIRTUAL, player, "getBodyDamage", bdDesc)
                        && isVar(prevReal(prevReal(setLast)), Opcodes.ALOAD, 0) && nextReal(setLast).getOpcode() == Opcodes.RETURN);
        String bandages = chr + "$Bandages";
        String bandUpdate = "(L" + chr + ";)V";
        String lastDesc = "(Lzombie/characters/BodyDamage/BodyPartType;)Lzombie/characters/BodyDamage/BodyPartLast;";
        List<String> readers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, bd, "getBodyPartsLastState", lastDesc);
        List<String> writers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, bd, "setBodyPartsLastState", "()V");
        List<String> bandCallers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, bandages, "update", bandUpdate);
        List<String> updBandCallers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, chr, "updateBandages", "()V");
        Set<String> fieldUsers = new java.util.TreeSet<>();
        for (MethodNode m : classNodeFromJar(jar, bd).methods) {
            if (countExactFields(m, Opcodes.GETFIELD, bd, "bodyPartsLastState", "Ljava/util/ArrayList;") > 0
                    || countExactFields(m, Opcodes.PUTFIELD, bd, "bodyPartsLastState", "Ljava/util/ArrayList;") > 0) {
                fieldUsers.add(m.name);
            }
        }
        // 只跳過動物的等價：讀者只有 Bandages.update，Bandages.update 只經 IsoGameCharacter.updateBandages 呼叫，updateBandages 開頭排除 IsoAnimal。
        // 寫入者有 4 個（建構子、load、postupdateInternal、BodyDamageSync.startSendingUpdates 對另一份 bdSent）；清冊釘住，多一個新的就重新核對。
        failed += check("W94 vanilla 前提：getBodyPartsLastState 全 jar 只有 Bandages.update 呼叫（實際 " + readers + "）；Bandages.update 只有 "
                        + "IsoGameCharacter.updateBandages 呼叫（實際 " + bandCallers + "）；setBodyPartsLastState 的呼叫者恰為 "
                        + "BodyDamage.<init>／load、IsoPlayer.postupdateInternal、BodyDamageSync.startSendingUpdates（實際 " + writers + "）；"
                        + "bodyPartsLastState 欄位只在建構子與這兩個方法（實際 " + fieldUsers + "）",
                readers.size() >= 1 && readers.stream().allMatch(r -> r.equals(bandages + ".update" + bandUpdate))
                        && bandCallers.equals(List.of(chr + ".updateBandages()V"))
                        && writers.equals(List.of(bd + ".<init>(L" + chr + ";)V", bd + ".load(Ljava/nio/ByteBuffer;I)V",
                                player + ".postupdateInternal()V", "zombie/network/BodyDamageSync.startSendingUpdates(SS)V"))
                        && fieldUsers.equals(Set.of("<init>", "getBodyPartsLastState", "setBodyPartsLastState")));
        MethodNode vUpdBand = methodFromJar(jar, chr, "updateBandages", "()V");
        AbstractInsnNode[] updHead = firstReal(vUpdBand, 4);
        boolean overridden = false;
        for (String sub : new String[]{player, "zombie/characters/animals/IsoAnimal", "zombie/characters/IsoZombie", "zombie/characters/IsoSurvivor"}) {
            overridden |= declaredMethod(classNodeFromJar(jar, sub), "updateBandages", "()V") != null;
        }
        failed += check("W94 vanilla 前提：IsoGameCharacter.updateBandages 開頭 aload_0→instanceof IsoAnimal→ifeq→return（動物這份沒有讀者），"
                        + "IsoPlayer／IsoAnimal／IsoZombie／IsoSurvivor 都沒有覆寫（呼叫點 " + updBandCallers + "）",
                isVar(updHead[0], Opcodes.ALOAD, 0)
                        && updHead[1] instanceof TypeInsnNode ti && ti.getOpcode() == Opcodes.INSTANCEOF
                        && ti.desc.equals("zombie/characters/animals/IsoAnimal")
                        && updHead[2] != null && updHead[2].getOpcode() == Opcodes.IFEQ
                        && updHead[3] != null && updHead[3].getOpcode() == Opcodes.RETURN && !overridden);
        MethodNode vBand = methodFromJar(jar, bandages, "update", bandUpdate);
        AbstractInsnNode[] bandHead = firstReal(vBand, 3);
        failed += check("W94 vanilla 前提：Bandages.update 開頭 getstatic GameClient.client→ifeq→return（42.23 起伺服器會讀玩家這份，所以玩家不能跳）",
                isField(bandHead[0], Opcodes.GETSTATIC, "zombie/network/GameClient", "client", "Z")
                        && bandHead[1] != null && bandHead[1].getOpcode() == Opcodes.IFEQ
                        && bandHead[2] != null && bandHead[2].getOpcode() == Opcodes.RETURN);
        String lastGate = "zombie/mdc/BodyLastStateGate";
        String postExpected = methodText(vPost).replace("INVOKEVIRTUAL " + bd + ".setBodyPartsLastState ()V",
                "INVOKESTATIC " + lastGate + ".setBodyPartsLastState (L" + bd + ";)V");
        failed += check("W94 手術後：postupdateInternal 唯一的 setBodyPartsLastState 同形改道 BodyLastStateGate，其餘指令與 frames 不變",
                !postExpected.equals(methodText(vPost)) && postExpected.equals(methodText(method(distJava, player, "postupdateInternal", "()V"))));
        MethodNode hLast = method(distJava, lastGate, "setBodyPartsLastState", "(L" + bd + ";)V");
        long animalChecks = countInsns(hLast, in -> in instanceof TypeInsnNode t && t.getOpcode() == Opcodes.INSTANCEOF
                && t.desc.equals("zombie/characters/animals/IsoAnimal"));
        failed += check("W94 helper 契約：先判斷 GameServer.server；恰 1 個 instanceof IsoAnimal；原版 setBodyPartsLastState 4 處"
                        + "（off／客戶端、玩家、動物 observe、抽樣量時間），都不在 try 內",
                countExactFields(hLast, Opcodes.GETSTATIC, "zombie/network/GameServer", "server", "Z") == 1 && animalChecks == 1
                        && countExactCalls(hLast, Opcodes.INVOKEVIRTUAL, bd, "setBodyPartsLastState", "()V") == 4
                        && callsInTry(hLast, Opcodes.INVOKEVIRTUAL, bd, "setBodyPartsLastState", "()V") == 0);
        failed += shaLocks(jar, "W94", BODY_LAST_STATE_LOCKED);

        // ---- W95 ----
        String world = "zombie/iso/IsoWorld";
        String zones = "zombie/characters/animals/AnimalZones";
        String probes = "zombie/characters/animals/MdcAnimalProbes";
        MethodNode vThread = methodFromJar(jar, world, "updateThread", "()V");
        AbstractInsnNode va = firstCall(vThread, Opcodes.INVOKESTATIC, zones, "updateVirtualAnimals", "()V");
        failed += check("W95 vanilla 前提：updateThread 恰 1 個 updateVirtualAnimals（\"Update VA\" profile→astore_2→呼叫→aload_2）；全 jar 只有這裡呼叫",
                countExactCalls(vThread, Opcodes.INVOKESTATIC, zones, "updateVirtualAnimals", "()V") == 1 && va != null
                        && isVar(prevReal(va), Opcodes.ASTORE, 2) && isVar(nextReal(va), Opcodes.ALOAD, 2)
                        && prevReal(prevReal(prevReal(va))) instanceof LdcInsnNode ldc && "Update VA".equals(ldc.cst)
                        && jarWideCallers(jar, Opcodes.INVOKESTATIC, zones, "updateVirtualAnimals", "()V").equals(List.of(world + ".updateThread()V")));
        String threadExpected = methodText(vThread).replace("INVOKESTATIC " + zones + ".updateVirtualAnimals ()V",
                "INVOKESTATIC " + probes + ".updateVirtualAnimals ()V");
        failed += check("W95 手術後：updateThread 唯一的 updateVirtualAnimals 同形改道 MdcAnimalProbes，其餘指令與 frames 不變",
                !threadExpected.equals(methodText(vThread))
                        && threadExpected.equals(methodText(method(distJava, world, "updateThread", "()V"))));
        String fus = "zombie/entity/components/fluids/FluidContainerUpdateSystem";
        String bucket = "zombie/entity/EntityBucket";
        String entDesc = "()Lzombie/entity/util/ImmutableArray;";
        MethodNode vSim = methodFromJar(jar, fus, "updateSimulation", "()V");
        AbstractInsnNode ge = firstCall(vSim, Opcodes.INVOKEVIRTUAL, bucket, "getEntities", entDesc);
        failed += check("W95 vanilla 前提：updateSimulation 恰 1 個 getEntities（aload_0→getfield fluidContainerEntities→呼叫→astore_2）",
                countExactCalls(vSim, Opcodes.INVOKEVIRTUAL, bucket, "getEntities", entDesc) == 1 && ge != null
                        && isField(prevReal(ge), Opcodes.GETFIELD, fus, "fluidContainerEntities", "L" + bucket + ";")
                        && isVar(nextReal(ge), Opcodes.ASTORE, 2));
        String drySkip = "zombie/entity/MdcFluidDrySkip";
        String afterLoopDesc = "(L" + fus + ";)V";
        String simExpected = methodText(vSim).replace("INVOKEVIRTUAL " + bucket + ".getEntities " + entDesc,
                        "INVOKESTATIC " + drySkip + ".entities (L" + bucket + ";)Lzombie/entity/util/ImmutableArray;")
                .replace("\n    RETURN\n", "\n    ALOAD 0\n    INVOKESTATIC " + drySkip + ".afterLoop " + afterLoopDesc + "\n    RETURN\n");
        MethodNode pSim = method(distJava, fus, "updateSimulation", "()V");
        failed += check("W95／W111 手術後：updateSimulation 唯一的 getEntities 同形改道 MdcFluidDrySkip.entities（W111 起由它轉呼叫 MdcAnimalProbes.fluidEntities）、"
                        + "三個 RETURN 前各 aload_0→afterLoop，其餘指令與 frames 不變；FluidContainerUpdateSystem 其餘方法不變",
                countOpcode(vSim, Opcodes.RETURN) == 3 && !simExpected.equals(methodText(vSim)) && simExpected.equals(methodText(pSim))
                        && tailCallOk(pSim, drySkip, "afterLoop", afterLoopDesc)
                        && otherMethodsSame(jar, distJava, fus, "updateSimulation", "()V"));
        MethodNode hVa = method(distJava, probes, "updateVirtualAnimals", "()V");
        MethodNode hFluid = method(distJava, probes, "fluidEntities", "(L" + bucket + ";)Lzombie/entity/util/ImmutableArray;");
        boolean simReadOnly = true;
        for (String[] m : new String[][]{{"sim", "(L" + animal + ";)V"}, {"unseen", "(L" + animal + ";)Z"}, {"still", "(L" + animal + ";)Z"}}) {
            MethodNode h = method(distJava, probes, m[0], m[1]);
            simReadOnly &= countOpcode(h, Opcodes.PUTFIELD) == 0 && callNames(h).stream().noneMatch(n -> n.contains(".set"));
        }
        MethodNode hAdd = method(distJava, "zombie/mdc/IdleVehicleThrottle", "add",
                "(Lzombie/MovingObjectUpdateSchedulerUpdateBucket;Lzombie/iso/IsoMovingObject;)V");
        failed += check("W95 helper 契約：a0 原版 updateVirtualAnimals 2 處、F1 原版 getEntities 1 處，都不在 try 內；sim／unseen／still 不寫物件欄位、"
                        + "不呼叫 setter；W89 add 在第一個 bucket.add 之前呼叫 sim 恰 1 次",
                countExactCalls(hVa, Opcodes.INVOKESTATIC, zones, "updateVirtualAnimals", "()V") == 2
                        && callsInTry(hVa, Opcodes.INVOKESTATIC, zones, "updateVirtualAnimals", "()V") == 0
                        && countExactCalls(hFluid, Opcodes.INVOKEVIRTUAL, bucket, "getEntities", entDesc) == 1
                        && callsInTry(hFluid, Opcodes.INVOKEVIRTUAL, bucket, "getEntities", entDesc) == 0
                        && simReadOnly
                        && countExactCalls(hAdd, Opcodes.INVOKESTATIC, probes, "sim", "(L" + animal + ";)V") == 1
                        && firstCallIndex(hAdd, Opcodes.INVOKESTATIC, probes, "sim", "(L" + animal + ";)V")
                                < firstCallIndex(hAdd, Opcodes.INVOKEVIRTUAL, "zombie/MovingObjectUpdateSchedulerUpdateBucket", "add",
                                        "(Lzombie/iso/IsoMovingObject;)V"));
        failed += shaLocks(jar, "W95", ANIMAL_PROBES_LOCKED);
        // F1 不得走會重算快取的 getter（getAmount→recalculateCaches 寫回欄位並呼叫 onFluidContainerUpdate）：改讀 private fluids
        String fcCls = "zombie/entity/components/fluids/FluidContainer";
        ClassNode probesNode = classNode(distJava, probes);
        failed += check("W95 F1 不碰液體快取：FluidContainer.fluids 仍是 ArrayList；探針整個 class 不呼叫 FluidContainer.isEmpty／getPrimaryFluid／getAmount",
                hasField(classNodeFromJar(jar, fcCls), "fluids", "Ljava/util/ArrayList;")
                        && classWideCalls(probesNode, Opcodes.INVOKEVIRTUAL, fcCls, "isEmpty", "()Z") == 0
                        && classWideCalls(probesNode, Opcodes.INVOKEVIRTUAL, fcCls, "getPrimaryFluid", "()Lzombie/entity/components/fluids/Fluid;") == 0
                        && classWideCalls(probesNode, Opcodes.INVOKEVIRTUAL, fcCls, "getAmount", "()F") == 0);
        // 診斷碼不得把日誌鏈的例外帶進原版流程，也不得吞掉 Error（docs/patches.md「Error 必須保持致命且可見」）：
        // 四個 helper 的每個 DebugLog.log 都在 try 內，涵蓋它的 handler 型別恰為 {RuntimeException, LinkageError}；
        // 四個 helper 全部 try-catch 也只准這兩種（比照 W6／W10 把型別釘在 exception table 上）。
        StringBuilder logViolations = new StringBuilder();
        for (String h : new String[]{loopGate, relGate, lastGate, probes}) {
            logViolations.append(logHandlerViolations(classNode(distJava, h)));
        }
        failed += check("W92–W95 helper 契約：每個 DebugLog.log 都在 try 內、handler 恰為 RuntimeException＋LinkageError，"
                        + "四個 helper 沒有 Throwable／Error／catch-all（Error 穿透）" + logViolations, logViolations.length() == 0);
        ClassNode widened = classNode(distJava, loopGate);
        ClassNode narrowed = classNode(distJava, loopGate);
        MethodNode wLog = widened.methods.stream().filter(m -> m.name.equals("log")).findFirst().orElseThrow();
        MethodNode nLog = narrowed.methods.stream().filter(m -> m.name.equals("log")).findFirst().orElseThrow();
        boolean mutable = wLog.tryCatchBlocks.size() == 2 && nLog.tryCatchBlocks.size() == 2;
        if (mutable) {
            wLog.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            nLog.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        }
        failed += check("W92–W95 日誌 handler 型別鎖負對照：AnimalLoopSoundGate.log 的 catch 放寬成 Throwable、收窄成只有 RuntimeException 都會紅",
                mutable && logHandlerViolations(widened).length() > 0 && logHandlerViolations(narrowed).length() > 0);

        // ---- W111 ----
        // 前提：FluidContainer 的 cacheInvalidated 只在 FluidContainer 自己寫（private、nest 只有 $1），寫 true 的 6 個方法＋直接 fluids.add 的 load 都掛 touch；
        // fluids 只在 addFluid／load 加 instance；沒有子類別；Component 掛上 entity 只經 GameEntity.addComponent（setOwner 普查）。
        ClassNode vFc = classNodeFromJar(jar, fcCls);
        Set<String> dirtyTrue = fcCacheWriters(vFc, Opcodes.ICONST_1);
        Set<String> dirtyFalse = fcCacheWriters(vFc, Opcodes.ICONST_0);
        Set<String> dirtyOther = fcCacheWriters(vFc, -1);
        Map<String, Integer> listAdds = fcListAdds(vFc);
        String fl = "zombie/entity/components/fluids/";
        Set<String> wantTrue = Set.of("invalidateColor()V", "setCapacity(F)V", "adjustAmount(F)V", "adjustSpecificFluidAmount(L" + fl + "Fluid;F)V",
                "addFluid(L" + fl + "FluidInstance;F)V", "removeFluid(FZL" + fl + "FluidConsume;)L" + fl + "FluidConsume;");
        Set<String> owners = setOwnerSites(index.classes().values());
        int cacheWrites = 0;
        for (ClassNode cn : index.classes().values()) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD && fi.owner.equals(fcCls) && fi.name.equals("cacheInvalidated")) {
                        cacheWrites++;
                    }
                }
            }
        }
        failed += check("W111 vanilla 前提：cacheInvalidated 全 jar " + cacheWrites + " 處寫入都在 FluidContainer，寫 true 的恰是掛 touch 的 6 個方法、寫 false 的只有 reset／recalculateCaches"
                        + "（true=" + dirtyTrue + " false=" + dirtyFalse + " other=" + dirtyOther + "）",
                cacheWrites == 8 && dirtyTrue.equals(wantTrue) && dirtyOther.isEmpty() && dirtyFalse.equals(Set.of("reset()V", "recalculateCaches(ZZ)V")));
        ClassNode fcMut = classNodeFromJar(jar, fcCls);
        MethodNode fcReset = declaredMethod(fcMut, "reset", "()V");
        boolean fcMutable = false;
        for (AbstractInsnNode in : fcReset == null ? List.<AbstractInsnNode>of() : List.of(fcReset.instructions.toArray())) {
            if (in instanceof FieldInsnNode fi && fi.name.equals("cacheInvalidated") && prevReal(in).getOpcode() == Opcodes.ICONST_0) {
                fcReset.instructions.set(prevReal(in), new InsnNode(Opcodes.ICONST_1));
                fcMutable = true;
            }
        }
        failed += check("W111 普查負對照：reset 改成寫 cacheInvalidated=true → 寫 true 的方法集合不再等於掛 touch 的 6 個",
                fcMutable && !fcCacheWriters(fcMut, Opcodes.ICONST_1).equals(wantTrue));
        Map<String, Integer> wantAdds = Map.of("addFluid(L" + fl + "FluidInstance;F)V#ArrayList.add", 1, "load(Ljava/nio/ByteBuffer;I)V#ArrayList.add", 2,
                "DoTooltip(Lzombie/ui/ObjectTooltip;Lzombie/ui/ObjectTooltip$Layout;)V#ArrayList.addAll", 1);
        failed += check("W111 vanilla 前提：FluidContainer 只在 addFluid(FluidInstance,F)（1 處）與 load（2 處）對 ArrayList／List／Collection／Collections／ListIterator 加元素"
                        + "（add／addAll／addFirst／addLast／set／replaceAll／fill／copy），另一處是 DoTooltip 把 fluids 抄進暫存清單（addAll）（" + listAdds + "）",
                listAdds.equals(wantAdds));
        ClassNode fcAddMut = classNodeFromJar(jar, fcCls);
        MethodNode fcAddReset = declaredMethod(fcAddMut, "reset", "()V");
        if (fcAddReset != null) {
            fcAddReset.instructions.insert(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/List", "addLast", "(Ljava/lang/Object;)V", true));
        }
        failed += check("W111 普查負對照：reset 多一個 List.addLast → ArrayList 加元素普查變紅", fcAddReset != null && !fcListAdds(fcAddMut).equals(wantAdds));
        // fluidsFlow 放行 ArrayList.add 當接收者（只看值往哪流）：寫入點普查也要涵蓋唯一的 nest member $1，它不得對 fluids 加元素（$1 沒有掛 touch）
        ClassNode vFc1 = classNodeFromJar(jar, fcCls + "$1");
        Map<String, Integer> listAdds1 = fcListAdds(vFc1);
        failed += check("W111 vanilla 前提：FluidContainer$1 沒有對 ArrayList／List／Collection／Collections／ListIterator 加元素（" + listAdds1 + "）", listAdds1.isEmpty());
        ClassNode fc1Mut = classNodeFromJar(jar, fcCls + "$1");
        MethodNode am = new MethodNode(Opcodes.ACC_STATIC, "mdc$add", "(L" + fcCls + ";Ljava/lang/Object;)V", null, null);
        am.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        am.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, fcCls, "fluids", "Ljava/util/ArrayList;"));
        am.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
        am.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "add", "(Ljava/lang/Object;)Z", false));
        am.instructions.add(new InsnNode(Opcodes.POP));
        am.instructions.add(new InsnNode(Opcodes.RETURN));
        am.maxStack = 2;
        am.maxLocals = 2;
        fc1Mut.methods.add(am);
        Map<String, Integer> neg1Adds = fcListAdds(fc1Mut);
        failed += check("W111 普查負對照：$1 多一個對 fluids 的 ArrayList.add → $1 寫入點普查變紅（" + neg1Adds + "）",
                neg1Adds.containsKey("mdc$add(L" + fcCls + ";Ljava/lang/Object;)V#ArrayList.add"));
        Set<String> fluidsUsed = new java.util.TreeSet<>();
        Set<String> fluidsEsc = fluidsFlow(fluidsUsed, vFc, classNodeFromJar(jar, fcCls + "$1"));
        failed += check("W111 vanilla 前提：FluidContainer 讀出的 fluids（含 iterator 等視圖、存進區域變數再讀出的）只交給白名單裡的 java/util 方法與位置，"
                        + "不 return、不存欄位、不傳給遊戲方法、不當 Collections 的寫入目的地（" + fluidsEsc + "）", fluidsEsc.isEmpty());
        failed += check("W111 vanilla 前提：原版實際用到的「方法#位置」恰為白名單（白名單沒有多餘項）（" + fluidsUsed + "）", fluidsUsed.equals(FLUIDS_USES));
        ClassNode fcEscMut = classNodeFromJar(jar, fcCls);
        boolean escMutable = false;
        for (MethodNode m : fcEscMut.methods) {
            for (AbstractInsnNode in : m.instructions.toArray()) {
                if (!escMutable && in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && fi.name.equals("fluids")) {
                    InsnList leak = new InsnList();
                    leak.add(new InsnNode(Opcodes.DUP));
                    leak.add(new FieldInsnNode(Opcodes.PUTSTATIC, "zombie/mdc/Leak", "fluids", "Ljava/util/ArrayList;"));
                    m.instructions.insert(in, leak);
                    escMutable = true;
                }
            }
        }
        failed += check("W111 外流檢查負對照：第一個 getfield fluids 後插 dup＋putstatic → 外流檢查變紅", escMutable && !fluidsEscapes(fcEscMut).isEmpty());
        ClassNode fcNeg = classNodeFromJar(jar, fcCls);
        String fcDesc = "Ljava/util/ArrayList;";
        String[] negNames = {"mdc$subList", "mdc$listIterator", "mdc$iterator", "mdc$iteratorLocal", "mdc$fill", "mdc$addAll"};
        for (String neg : negNames) {
            boolean ret = !neg.equals("mdc$iteratorLocal") && !neg.equals("mdc$fill") && !neg.equals("mdc$addAll");
            MethodNode nm = new MethodNode(Opcodes.ACC_PUBLIC, neg, ret ? "()Ljava/lang/Object;" : "()V", null, null);
            InsnList il = nm.instructions;
            il.add(new VarInsnNode(Opcodes.ALOAD, 0));
            il.add(new FieldInsnNode(Opcodes.GETFIELD, fcCls, "fluids", fcDesc));
            switch (neg) {
                case "mdc$subList" -> {
                    il.add(new InsnNode(Opcodes.ICONST_0));
                    il.add(new InsnNode(Opcodes.ICONST_0));
                    il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "subList", "(II)Ljava/util/List;", false));
                }
                case "mdc$listIterator" -> il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "listIterator", "()Ljava/util/ListIterator;", false));
                case "mdc$iterator" -> il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "iterator", "()Ljava/util/Iterator;", false));
                case "mdc$iteratorLocal" -> {
                    il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/ArrayList", "iterator", "()Ljava/util/Iterator;", false));
                    il.add(new VarInsnNode(Opcodes.ASTORE, 1));
                    il.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    il.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "remove", "()V", true));
                }
                case "mdc$fill" -> {
                    il.add(new InsnNode(Opcodes.ACONST_NULL));
                    il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Collections", "fill", "(Ljava/util/List;Ljava/lang/Object;)V", false));
                }
                default -> {
                    il.add(new InsnNode(Opcodes.ICONST_0));
                    il.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
                    il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Collections", "addAll", "(Ljava/util/Collection;[Ljava/lang/Object;)Z", false));
                    il.add(new InsnNode(Opcodes.POP));
                }
            }
            il.add(new InsnNode(ret ? Opcodes.ARETURN : Opcodes.RETURN));
            nm.maxStack = 4;
            nm.maxLocals = 2;
            fcNeg.methods.add(nm);
        }
        Set<String> negEsc = fluidsEscapes(fcNeg);
        List<String> negMissed = new ArrayList<>();
        for (String neg : negNames) {
            if (negEsc.stream().noneMatch(s -> s.startsWith("FluidContainer." + neg + "("))) {
                negMissed.add(neg);
            }
        }
        failed += check("W111 外流檢查負對照：回傳 subList／listIterator／iterator、iterator 存區域變數後 remove、Collections.fill／addAll 寫進 fluids → 6 個都變紅"
                + "（漏抓 " + negMissed + "）", negMissed.isEmpty());
        Map<String, Integer> negAdds = fcListAdds(fcNeg);
        failed += check("W111 普查負對照：Collections.fill／addAll 寫進 fluids → ArrayList 加元素普查變紅（" + negAdds.keySet().stream().filter(k -> k.startsWith("mdc$")).toList() + "）",
                negAdds.containsKey("mdc$fill()V#Collections.fill") && negAdds.containsKey("mdc$addAll()V#Collections.addAll"));
        Set<String> fluidWriters = fluidInstanceWriters(index.classes().values());
        Set<String> wantFluidWriters = Set.of("FluidInstance.Alloc(L" + fl + "Fluid;)L" + fl + "FluidInstance;", "FluidInstance.copy()L" + fl + "FluidInstance;",
                "FluidInstance.load(Ljava/nio/ByteBuffer;I)L" + fl + "FluidInstance;", "FluidInstance.reset()V");
        failed += check("W111 vanilla 前提：PUTFIELD FluidInstance.fluid 全 jar 只在 FluidInstance 的 Alloc／copy／load／reset（新 instance 或讀檔，"
                        + "不會讓已在容器裡的 instance 換成汽油而不經 touch）（" + fluidWriters + "）", fluidWriters.equals(wantFluidWriters));
        ClassNode fcFluidMut = classNodeFromJar(jar, fcCls);
        MethodNode fcFluidReset = declaredMethod(fcFluidMut, "reset", "()V");
        if (fcFluidReset != null) {
            InsnList put = new InsnList();
            put.add(new InsnNode(Opcodes.ACONST_NULL));
            put.add(new InsnNode(Opcodes.ACONST_NULL));
            put.add(new FieldInsnNode(Opcodes.PUTFIELD, fl + "FluidInstance", "fluid", "L" + fl + "Fluid;"));
            fcFluidReset.instructions.insert(put);
        }
        Set<String> fluidWritersMut = new java.util.TreeSet<>(fluidWriters);
        fluidWritersMut.addAll(fluidInstanceWriters(List.of(fcFluidMut)));
        failed += check("W111 普查負對照：FluidContainer.reset 多一個 PUTFIELD FluidInstance.fluid → 寫入點普查變紅",
                fcFluidReset != null && !fluidWritersMut.equals(wantFluidWriters));
        failed += check("W111 vanilla 前提：FluidContainer 沒有子類別、nest 只有 $1；Component.setOwner(非 null) 全 jar 只在 GameEntity.addComponent（" + owners + "）",
                index.subtypes().getOrDefault(fcCls, List.of()).isEmpty() && List.of(fcCls + "$1").equals(vFc.nestMembers)
                        && nonNullOwners(owners).equals(List.of("zombie/entity/GameEntity.addComponent(Lzombie/entity/Component;)Z")));
        ClassNode ccMut = classNodeFromJar(jar, "zombie/entity/ComponentContainer");
        boolean ccMutable = false;
        for (MethodNode m : ccMut.methods) {
            for (AbstractInsnNode in : m.instructions.toArray()) {
                if (in instanceof MethodInsnNode mi && mi.name.equals("setOwner") && prevReal(in).getOpcode() == Opcodes.ACONST_NULL) {
                    m.instructions.set(prevReal(in), new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    ccMutable = true;
                }
            }
        }
        failed += check("W111 普查負對照：ComponentContainer 的 setOwner(null) 改成 setOwner(aload_0) → 普查多出非 null 呼叫點",
                ccMutable && !nonNullOwners(setOwnerSites(List.of(ccMut))).isEmpty());
        failed += shaLocks(jar, "W111", FLUID_DRY_SKIP_LOCKED);
        String touchDesc = "(L" + fcCls + ";)V";
        String[] touched = {"invalidateColor", "()V", "setCapacity", "(F)V", "adjustAmount", "(F)V", "adjustSpecificFluidAmount", "(L" + fl + "Fluid;F)V",
                "addFluid", "(L" + fl + "FluidInstance;F)V", "removeFluid", "(FZL" + fl + "FluidConsume;)L" + fl + "FluidConsume;", "load", "(Ljava/nio/ByteBuffer;I)V"};
        boolean touchShape = true;
        for (int i = 0; i < touched.length; i += 2) {
            MethodNode p = method(distJava, fcCls, touched[i], touched[i + 1]);
            touchShape &= headCallSlotsOk(p, drySkip, "touch", touchDesc, 0)
                    && methodText(p).equals("    ALOAD 0\n    INVOKESTATIC " + drySkip + ".touch " + touchDesc + "\n"
                    + methodText(methodFromJar(jar, fcCls, touched[i], touched[i + 1])));
        }
        failed += check("W111 手術後：FluidContainer 七個方法頭恰 aload_0→touch，其餘指令不變；FluidContainer 其他方法不變",
                touchShape && otherMethodsSame(jar, distJava, fcCls, touched));
        String ent = "zombie/entity/GameEntity";
        String addDesc = "(Lzombie/entity/Component;)Z";
        String onAddDesc = "(L" + ent + ";Lzombie/entity/Component;)V";
        MethodNode pAddComp = method(distJava, ent, "addComponent", addDesc);
        failed += check("W111 手術後：GameEntity.addComponent 頭部 aload_0／aload_1→onAddComponent，其餘指令不變",
                headCallSlotsOk(pAddComp, drySkip, "onAddComponent", onAddDesc, 0, 1)
                        && methodText(pAddComp).equals("    ALOAD 0\n    ALOAD 1\n    INVOKESTATIC " + drySkip + ".onAddComponent " + onAddDesc + "\n"
                        + methodText(methodFromJar(jar, ent, "addComponent", addDesc))));
        ClassNode dsNode = classNode(distJava, drySkip);
        MethodNode hEnt = declaredMethod(dsNode, "entities", "(L" + bucket + ";)Lzombie/entity/util/ImmutableArray;");
        String feDesc = "(L" + bucket + ";)Lzombie/entity/util/ImmutableArray;";
        failed += check("W111 helper 契約：entities 呼叫 MdcAnimalProbes.fluidEntities 恰 1 次且不在 try 內（探針照舊每輪跑、例外原樣上拋）；整個 helper 不直接呼叫 getEntities，"
                        + "也不呼叫 FluidContainer.isEmpty／getPrimaryFluid／getAmount（不重算快取）",
                hEnt != null && countExactCalls(hEnt, Opcodes.INVOKESTATIC, probes, "fluidEntities", feDesc) == 1
                        && callsInTry(hEnt, Opcodes.INVOKESTATIC, probes, "fluidEntities", feDesc) == 0
                        && classWideCalls(dsNode, Opcodes.INVOKESTATIC, probes, "fluidEntities", feDesc) == 1
                        && classWideCalls(dsNode, Opcodes.INVOKEVIRTUAL, bucket, "getEntities", entDesc) == 0
                        && classWideCalls(dsNode, Opcodes.INVOKEVIRTUAL, fcCls, "isEmpty", "()Z") == 0
                        && classWideCalls(dsNode, Opcodes.INVOKEVIRTUAL, fcCls, "getPrimaryFluid", "()L" + fl + "Fluid;") == 0
                        && classWideCalls(dsNode, Opcodes.INVOKEVIRTUAL, fcCls, "getAmount", "()F") == 0);
        String dsLog = logHandlerViolations(dsNode) + logHandlerViolations(classNode(distJava, drySkip + "$Listener"))
                + logHandlerViolations(classNode(distJava, drySkip + "$View"));
        failed += check("W111 helper 契約：每個 DebugLog.log 都在 try 內、handler 恰為 RuntimeException＋LinkageError，主類別、$Listener、$View 沒有 Throwable／Error／catch-all" + dsLog,
                dsLog.isEmpty());
        ClassNode dsWidened = classNode(distJava, drySkip);
        MethodNode dsTouch = declaredMethod(dsWidened, "touch", touchDesc);
        boolean dsMutable = dsTouch != null && !dsTouch.tryCatchBlocks.isEmpty();
        if (dsMutable) {
            dsTouch.tryCatchBlocks.forEach(t -> t.type = "java/lang/Throwable");
        }
        failed += check("W111 例外型別鎖負對照：touch 的 catch 放寬成 Throwable 會紅", dsMutable && !logHandlerViolations(dsWidened).isEmpty());
        return failed;
    }

    /** W111：FluidContainer 內對 ArrayList／List／Collection／Collections／ListIterator 加元素或整批改寫的呼叫，鍵為「方法#owner簡名.呼叫名」。 */
    static Map<String, Integer> fcListAdds(ClassNode fc) {
        Set<String> owners = Set.of("java/util/ArrayList", "java/util/List", "java/util/Collection", "java/util/Collections", "java/util/ListIterator");
        Set<String> names = Set.of("add", "addAll", "addFirst", "addLast", "set", "replaceAll", "fill", "copy");
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (MethodNode m : fc.methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode mi && owners.contains(mi.owner) && names.contains(mi.name)) {
                    out.merge(m.name + m.desc + "#" + mi.owner.substring(mi.owner.lastIndexOf('/') + 1) + "." + mi.name, 1, Integer::sum);
                }
            }
        }
        return out;
    }

    /** W111：PUTFIELD FluidInstance.fluid 所在的方法（簡短類名.方法名描述）。 */
    static Set<String> fluidInstanceWriters(Collection<ClassNode> classes) {
        Set<String> out = new java.util.TreeSet<>();
        for (ClassNode cn : classes) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD && fi.owner.equals("zombie/entity/components/fluids/FluidInstance")
                            && fi.name.equals("fluid")) {
                        out.add(cn.name.substring(cn.name.lastIndexOf('/') + 1) + "." + m.name + m.desc);
                    }
                }
            }
        }
        return out;
    }

    /** W111：Component.setOwner(GameEntity) 的呼叫點，引數是 aconst_null 的加註「(null)」。 */
    static Set<String> setOwnerSites(Collection<ClassNode> classes) {
        Set<String> out = new java.util.TreeSet<>();
        for (ClassNode cn : classes) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof MethodInsnNode mi && mi.name.equals("setOwner") && mi.desc.equals("(Lzombie/entity/GameEntity;)V")) {
                        out.add(cn.name + "." + m.name + m.desc + (prevReal(in).getOpcode() == Opcodes.ACONST_NULL ? "(null)" : ""));
                    }
                }
            }
        }
        return out;
    }

    static List<String> nonNullOwners(Set<String> sites) {
        return sites.stream().filter(s -> !s.endsWith("(null)")).toList();
    }

    /**
     * W111：fluids 交給 java/util 時允許的「owner.方法描述#位置」（位置 0＝接收者；靜態方法從 0 數參數），照原版 FluidContainer 實際用法列。
     * 只有讀取、原版本來就有掛 touch 的改寫（add／remove／clear 在七個 mutator 內，另有普查）與抄出去（addAll、ArrayList 建構子的參數）。
     */
    static final Set<String> FLUIDS_USES = Set.of(
            "java/util/ArrayList.<init>(Ljava/util/Collection;)V#1",
            "java/util/ArrayList.add(Ljava/lang/Object;)Z#0",
            "java/util/ArrayList.addAll(Ljava/util/Collection;)Z#1",
            "java/util/ArrayList.clear()V#0",
            "java/util/ArrayList.get(I)Ljava/lang/Object;#0",
            "java/util/ArrayList.getFirst()Ljava/lang/Object;#0",
            "java/util/ArrayList.isEmpty()Z#0",
            "java/util/ArrayList.iterator()Ljava/util/Iterator;#0",
            "java/util/ArrayList.remove(Ljava/lang/Object;)Z#0",
            "java/util/ArrayList.size()I#0",
            "java/util/Iterator.hasNext()Z#0",
            "java/util/Iterator.next()Ljava/lang/Object;#0");
    /** 接收者是 fluids 時，回傳值仍是 fluids 的視圖（照樣追蹤）。 */
    static final Set<String> FLUIDS_VIEWS = Set.of("iterator", "listIterator", "subList", "stream", "parallelStream", "spliterator", "reversed",
            "descendingIterator");

    static Set<String> fluidsEscapes(ClassNode... nodes) throws Exception {
        return fluidsFlow(new java.util.TreeSet<>(), nodes);
    }

    /**
     * W111：FluidContainer（與 nest）每個 getfield fluids 讀出的值被誰消費（SourceInterpreter 資料流，追到定點）。追蹤的值：getfield fluids、
     * 接收者被追蹤時的視圖方法回傳值（{@link #FLUIDS_VIEWS}）、存進區域變數再讀出的、dup、checkcast。方法呼叫要在 {@link #FLUIDS_USES}，
     * 另允許 null／型別比較與 pop；其他（return、存欄位、陣列、throw、invokedynamic、非白名單呼叫）都列出。{@code used} 收集實際用到的「方法#位置」。
     */
    static Set<String> fluidsFlow(Set<String> used, ClassNode... nodes) throws Exception {
        String fc = "zombie/entity/components/fluids/FluidContainer";
        Set<String> out = new java.util.TreeSet<>();
        for (ClassNode cn : nodes) {
            for (MethodNode m : cn.methods) {
                Set<AbstractInsnNode> taint = new HashSet<>();
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && fi.owner.equals(fc) && fi.name.equals("fluids")) {
                        taint.add(in);
                    }
                }
                if (taint.isEmpty()) {
                    continue;
                }
                org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames =
                        new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.SourceInterpreter()).analyze(cn.name, m);
                AbstractInsnNode[] insns = m.instructions.toArray();
                Set<String> esc = new java.util.TreeSet<>();
                Set<String> uses = new java.util.TreeSet<>();
                boolean grew = true;
                while (grew) {
                    grew = false;
                    esc.clear();
                    uses.clear();
                    for (int i = 0; i < insns.length; i++) {
                        org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue> f = frames[i];
                        AbstractInsnNode in = insns[i];
                        int op = in.getOpcode();
                        if (f == null || op < 0) {
                            continue;
                        }
                        if (op == Opcodes.ALOAD && tainted(f.getLocal(((VarInsnNode) in).var), taint)) {
                            grew |= taint.add(in);
                        }
                        int consumed = switch (op) {
                            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKEINTERFACE, Opcodes.INVOKESPECIAL ->
                                    org.objectweb.asm.Type.getArgumentTypes(((MethodInsnNode) in).desc).length + 1;
                            case Opcodes.INVOKESTATIC -> org.objectweb.asm.Type.getArgumentTypes(((MethodInsnNode) in).desc).length;
                            case Opcodes.INVOKEDYNAMIC -> org.objectweb.asm.Type.getArgumentTypes(((InvokeDynamicInsnNode) in).desc).length;
                            case Opcodes.PUTFIELD, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE, Opcodes.SWAP, Opcodes.DUP_X1, Opcodes.AALOAD -> 2;
                            case Opcodes.AASTORE, Opcodes.DUP_X2, Opcodes.DUP2_X1 -> 3;
                            case Opcodes.ARETURN, Opcodes.ATHROW, Opcodes.ASTORE, Opcodes.PUTSTATIC, Opcodes.CHECKCAST, Opcodes.INSTANCEOF,
                                    Opcodes.IFNULL, Opcodes.IFNONNULL, Opcodes.MONITORENTER, Opcodes.MONITOREXIT, Opcodes.POP, Opcodes.DUP,
                                    Opcodes.GETFIELD, Opcodes.ARRAYLENGTH, Opcodes.DUP2, Opcodes.POP2 -> 1;
                            default -> 0;
                        };
                        for (int k = 0; k < consumed && k < f.getStackSize(); k++) {
                            if (!tainted(f.getStack(f.getStackSize() - 1 - k), taint)) {
                                continue;
                            }
                            String bad = null;
                            if (in instanceof MethodInsnNode mi) {
                                int pos = consumed - 1 - k;
                                String key = mi.owner + "." + mi.name + mi.desc + "#" + pos;
                                uses.add(key);
                                if (!FLUIDS_USES.contains(key)) {
                                    bad = key;
                                } else if (pos == 0 && op != Opcodes.INVOKESTATIC && FLUIDS_VIEWS.contains(mi.name)) {
                                    grew |= taint.add(in);
                                }
                            } else if (op == Opcodes.ASTORE || op == Opcodes.DUP || op == Opcodes.CHECKCAST) {
                                grew |= taint.add(in);
                            } else if (op != Opcodes.IFNULL && op != Opcodes.IFNONNULL && op != Opcodes.INSTANCEOF && op != Opcodes.IF_ACMPEQ
                                    && op != Opcodes.IF_ACMPNE && op != Opcodes.POP) {
                                bad = org.objectweb.asm.util.Printer.OPCODES[op];
                            }
                            if (bad != null) {
                                esc.add(cn.name.substring(cn.name.lastIndexOf('/') + 1) + "." + m.name + m.desc + "@" + i + ":" + bad);
                            }
                        }
                    }
                }
                out.addAll(esc);
                used.addAll(uses);
            }
        }
        return out;
    }

    static boolean tainted(org.objectweb.asm.tree.analysis.SourceValue v, Set<AbstractInsnNode> taint) {
        for (AbstractInsnNode s : v.insns) {
            if (taint.contains(s)) {
                return true;
            }
        }
        return false;
    }

    /** W111：FluidContainer 內寫 cacheInvalidated 的方法（name+desc），依寫入前的常數分 ICONST_1／ICONST_0／其他（-1）。 */
    static Set<String> fcCacheWriters(ClassNode fc, int constOp) {
        Set<String> out = new java.util.TreeSet<>();
        for (MethodNode m : fc.methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD && fi.owner.equals(fc.name) && fi.name.equals("cacheInvalidated")) {
                    int v = prevReal(in).getOpcode();
                    if (v == constOp || (constOp == -1 && v != Opcodes.ICONST_0 && v != Opcodes.ICONST_1)) {
                        out.add(m.name + m.desc);
                    }
                }
            }
        }
        return out;
    }

    /** 直接宣告實作 iface 的類別。 */
    static Set<String> frameStepImplementers(Map<String, ClassNode> classes, String iface) {
        Set<String> out = new java.util.TreeSet<>();
        for (ClassNode cn : classes.values()) {
            if (cn.interfaces.contains(iface)) {
                out.add(cn.name);
            }
        }
        return out;
    }

    /** cls 除了 skip（name, desc 成對）以外的方法，手術後與原版逐指令相同。 */
    static boolean otherMethodsSame(Path jar, Path distJava, String cls, String... skip) throws Exception {
        for (MethodNode m : classNodeFromJar(jar, cls).methods) {
            boolean skipped = false;
            for (int i = 0; i < skip.length; i += 2) {
                skipped |= m.name.equals(skip[i]) && m.desc.equals(skip[i + 1]);
            }
            if (!skipped && !methodText(m).equals(methodText(method(distJava, cls, m.name, m.desc)))) {
                return false;
            }
        }
        return true;
    }

    /** 涵蓋指令 in 的 handler 型別。 */
    static Set<String> handlersAt(MethodNode m, AbstractInsnNode in) {
        int at = m.instructions.indexOf(in);
        Set<String> types = new java.util.TreeSet<>();
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            if (m.instructions.indexOf(t.start) <= at && at < m.instructions.indexOf(t.end)) {
                types.add(String.valueOf(t.type));
            }
        }
        return types;
    }

    /**
     * W92–W95 日誌 handler 型別鎖：回傳違規描述（空字串＝通過）。每個 {@code DebugLog.log(String)} 至少在一個 try 內，
     * 涵蓋它的 handler 型別集合恰為 {RuntimeException, LinkageError}；整個 class 的 try-catch 只准這兩種型別。
     */
    static String logHandlerViolations(ClassNode cn) {
        Set<String> allowed = Set.of("java/lang/RuntimeException", "java/lang/LinkageError");
        StringBuilder out = new StringBuilder();
        for (MethodNode m : cn.methods) {
            for (TryCatchBlockNode t : m.tryCatchBlocks) {
                if (!allowed.contains(t.type)) {
                    out.append(' ').append(cn.name).append('.').append(m.name).append(" catch=").append(t.type);
                }
            }
            for (AbstractInsnNode in : m.instructions) {
                if (!isCall(in, Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V")) {
                    continue;
                }
                Set<String> types = handlersAt(m, in);
                if (!types.equals(allowed)) {
                    out.append(' ').append(cn.name).append('.').append(m.name).append(" log handlers=").append(types);
                }
            }
        }
        return out.toString();
    }

    /** 落在任一 try 區塊內的精確呼叫數。 */
    static int callsInTry(MethodNode m, int opcode, String owner, String name, String desc) {
        int n = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (isCall(in, opcode, owner, name, desc)) {
                int at = m.instructions.indexOf(in);
                for (TryCatchBlockNode t : m.tryCatchBlocks) {
                    if (m.instructions.indexOf(t.start) <= at && at < m.instructions.indexOf(t.end)) {
                        n++;
                        break;
                    }
                }
            }
        }
        return n;
    }

    /** 原版本體 SHA 鎖，每個鎖配 {@link #wmIndexMutate} 負對照（W86 寫法）。 */
    static int shaLocks(Path jar, String tag, String[][] locks) throws Exception {
        int failed = 0;
        Map<String, ClassNode> cache = new HashMap<>();
        for (String[] lock : locks) {
            ClassNode cn = cache.get(lock[0]);
            if (cn == null) {
                cn = new ClassNode();
                try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
                    java.util.jar.JarEntry entry = jf.getJarEntry(lock[0] + ".class");
                    if (entry != null) {   // class 不見：留空的 ClassNode，下面照 missing 記紅，不讓 NPE 中斷整個 SmokeCheck
                        new ClassReader(jf.getInputStream(entry).readAllBytes()).accept(cn, ClassReader.SKIP_DEBUG);
                    }
                }
                cache.put(lock[0], cn);
            }
            String what = lock[0].substring(lock[0].lastIndexOf('/') + 1) + "." + lock[1] + lock[2];
            MethodNode body = declaredMethod(cn, lock[1], lock[2]);
            String got = body == null ? "missing" : sha256Hex(methodText(body));
            failed += check(tag + " vanilla 前提：" + what + " 本體（去 debug 的 methodText SHA-256）與鎖定的原版相同", got.equals(lock[3]));
            if (!got.equals(lock[3])) {
                System.out.println("  實際 SHA：" + got);
            }
            String mutation = body == null ? "none" : wmIndexMutate(body);
            failed += check(tag + " SHA 鎖負對照：" + what + " " + mutation + " → SHA 鎖變紅",
                    got.equals(lock[3]) && !mutation.equals("none") && !sha256Hex(methodText(body)).equals(lock[3]));
        }
        return failed;
    }

    static int checkListingQuery(Path jar, Path distJava) throws Exception {
        String util = "zombie/util/PublicServerUtil", map = "zombie/network/ServerMap";
        String flag = "zombie/config/BooleanConfigOption", helper = "zombie/mdc/ListingQuery";
        String[][] locks = {
            {util, "init", "()V", "7286c0f6e79ccb87f78e840afda6cf9d2d277d36d7842069d3f8a2b8f77ee140"},
            {util, "checkHacking", "(Ljava/lang/String;)Ljava/lang/String;", "f95fc56c8981ca548abaa738145e03fd62b7a72651923a65d392cf41cfb692a4"},
            {util, "isPublic", "()Z", "484bc46b6ef2eadd20e3b05ea6c6a453feb5b3f55b27e8f8f6c2617d8e9a0bd7"},
            {util, "insertOrUpdate", "()V", "0f230d7c49789e64147132eb2abc11bba7507ad166752783f4309a75f813f04a"},
            {util, "insertDatas", "()V", "978b15eea606e5112b69e066e08f95ca39705a389d5c57c114ff5586ec12888e"},
            {util, "updatePlayerCountIfChanged", "()V", "9e9289fbbe479ce8c410d837d6c9f39efe7a2c101147d035001bb895a6e3b887"},
            {util, "updatePlayers", "()V", "3ea2fbaa9479c220be9f7892eafe8a90ad090e8a9aa0fa055365c466a6f5f399"},
            {util, "callUrl", "(Ljava/lang/String;)V", "3710e11106acf5a2d6c1e2973b89145feca45cc33b84cc802e0086a0c34f2951"},
            {util, "readResponse", "(Ljava/net/HttpURLConnection;)Ljava/lang/String;", "0f116ed33c86d70031b0be4aea82164cf13472952cdef6dff9ca4c689ebaf696"},
            {util, "lambda$callUrl$0", "(Ljava/lang/String;)V", "52e35e8bddd8d7ea8c548e6913596efacd39d09a290d34d9574d8955537e8d5c"},
            {util, "update", "()V", "d3971c4cd3de4dccb88df6a89ac572500aecd381f557c8dde848cdbbe48a94d9"},
            {flag, "setValue", "(Z)V", "45632a830613fcae3dfcd1df02c6a9e59463a86d1d048f908b3c392ffb4f624f"},
            {flag, "parse", "(Ljava/lang/String;)V", "1a552b11214458fb5b59371b3fa411a25a8b2bea4ad6b2515f0a5e932ede0b7b"},
            {flag, "setValueFromObject", "(Ljava/lang/Object;)V", "4704977e4a9801579e488eba48355cfb1bafcc47ee4a0ce18b80c7cab02148d0"},
            {flag, "resetToDefault", "()V", "7bce6aa14d452405b8d695bf6bfbd5e587de526317e10e42ae7f2680edb28ee7"},
            {map, "init", "(Lzombie/iso/IsoMetaGrid;)V", "4700ae443a2c9627ea915af7cc155cf844f71b999565a9877e616e5245ec966e"},
            {map, "QueueQuit", "()V", "677745f9fb67a994e917c3ae8f7234669fb7785abedc539aacc486c4d37c7d5f"},
            {map, "QueuedQuit", "()V", "8431ce5c123a9e709f985c77c0423f6b028ef90f362fd0bf0201ce6d6cf682c3"}
        };
        int failed = shaLocks(jar, "W125", locks);
        // 收件與送件只在 GameServer.main 的週期 update；多一個呼叫點就有未改道的同步查詢。
        failed += check("W125 vanilla 前提：PublicServerUtil.update() 全 jar 只有 GameServer.main 呼叫 1 次",
                jarWideCallers(jar, Opcodes.INVOKESTATIC, util, "update", "()V")
                        .equals(List.of("zombie/network/GameServer.main([Ljava/lang/String;)V")));
        // 作廢掛點在 BooleanConfigOption 本身：子類覆寫這四個入口就會繞過它。
        failed += checkNoBooleanOptionOverrides(jar, flag);
        for (String[] lock : locks) {
            String v = methodText(methodFromJar(jar, lock[0], lock[1], lock[2]));
            String call = "    INVOKESTATIC " + helper + ".";
            String[] sites = switch (lock[1]) {
                case "update" -> new String[]{"    GETSTATIC " + util + ".updateTick : J", "    INVOKESTATIC " + util + ".init ()V"};
                case "callUrl" -> new String[]{"    INVOKESTATIC zombie/util/Lambda.invoker "};
                case "readResponse" -> new String[]{"    INVOKEVIRTUAL java/net/HttpURLConnection.getResponseCode ()I"};
                case "lambda$callUrl$0" -> new String[]{"    INVOKEVIRTUAL java/lang/String.equals (Ljava/lang/Object;)Z"};
                default -> new String[0];
            };
            for (String site : sites) {
                failed += check("W125 vanilla 前提：" + lock[1] + " 內 " + site.trim() + " 恰 1 處", occurrences(v, site) == 1);
            }
            String expected = switch (lock[1]) {
                case "update" -> v.replace("    GETSTATIC " + util + ".updateTick : J",
                                "    GETSTATIC " + util + ".updateTick : J\n" + call + "gate (J)J")
                        .replace("    INVOKESTATIC " + util + ".init ()V", call + "begin ()V");
                case "callUrl" -> v.replace("    INVOKESTATIC zombie/util/Lambda.invoker ", call + "invoker ");
                case "readResponse" -> v.replace("    INVOKEVIRTUAL java/net/HttpURLConnection.getResponseCode ()I",
                        call + "responseCode (Ljava/net/HttpURLConnection;)I");
                case "lambda$callUrl$0" -> v.replace("    INVOKEVIRTUAL java/lang/String.equals (Ljava/lang/Object;)Z",
                        call + "success (Ljava/lang/String;Ljava/lang/Object;)Z");
                case "setValue" -> afterTryBlocks(v, "    ALOAD 0\n    ILOAD 1\n" + call + "option (L" + flag + ";I)V\n");
                case "QueueQuit", "QueuedQuit" -> afterTryBlocks(v, call + "close ()V\n");
                case "init" -> lock[0].equals(map) ? afterTryBlocks(v, call + "restart ()V\n") : v;
                default -> v;
            };
            failed += check("W125 逐指令核對 " + lock[0] + "." + lock[1],
                    expected.equals(methodText(method(distJava, lock[0], lock[1], lock[2]))));
        }
        failed += check("W125 三個 patched class 其餘方法與原版相同",
                otherMethodsSame(jar, distJava, util, "update", "()V", "callUrl", "(Ljava/lang/String;)V",
                        "readResponse", "(Ljava/net/HttpURLConnection;)Ljava/lang/String;", "lambda$callUrl$0", "(Ljava/lang/String;)V")
                && otherMethodsSame(jar, distJava, flag, "setValue", "(Z)V")
                && otherMethodsSame(jar, distJava, map, "preupdate", "()V", "QueueQuit", "()V", "QueuedQuit", "()V",
                        "init", "(Lzombie/iso/IsoMetaGrid;)V"));
        return failed;
    }

    /** W125 前提：全 jar 沒有 BooleanConfigOption 的子類覆寫 setValue／parse／setValueFromObject／resetToDefault。 */
    static int checkNoBooleanOptionOverrides(Path jar, String base) throws Exception {
        Set<String> entries = Set.of("setValue(Z)V", "parse(Ljava/lang/String;)V",
                "setValueFromObject(Ljava/lang/Object;)V", "resetToDefault()V");
        Map<String, String> superOf = new HashMap<>();
        Set<String> declares = new HashSet<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) {
                    continue;
                }
                ClassNode cn = new ClassNode();
                new ClassReader(zf.getInputStream(e).readAllBytes())
                        .accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                superOf.put(cn.name, cn.superName);
                if (cn.methods.stream().anyMatch(m -> entries.contains(m.name + m.desc))) {
                    declares.add(cn.name);
                }
            }
        }
        int family = 0;
        int bad = 0;
        for (String cls : superOf.keySet()) {
            String cur = superOf.get(cls);
            while (cur != null && !cur.equals(base)) {
                cur = superOf.get(cur);
            }
            if (cur == null) {
                continue;
            }
            family++;
            if (declares.contains(cls)) {
                System.out.println("  !! BooleanConfigOption 子類覆寫作廢入口: " + cls);
                bad++;
            }
        }
        return check("W125 vanilla 前提：BooleanConfigOption 的 " + family + " 個子類都不覆寫 setValue／parse／setValueFromObject／resetToDefault",
                bad == 0 && family >= 2);
    }

    /** W116：42.22.2 原版 IsoGridSquare.fixPlacedItemRenderOffsets() 以 SKIP_DEBUG 讀入的 methodText SHA-256。 */
    static final String FIX_PLACED_OFFSETS_SHA = "fa04c1fb9fc96d6cfa535d1c4b30d2f90984540b56d5a41f2047ec2e43774dc3";
    /** W116：helper 不清緩衝，靠這兩個原版方法只看前 count 格（42.22.2 原版本體，同上算法）。 */
    static final String PZ_ARRAY_CONTAINS_INT_SHA = "af9a2258c06d609e3e76e31c89f7203fa8857b42aa392394460363584e604fd3";
    static final String PZ_ARRAY_INDEXOF_INT_SHA = "fad2f14b7c80289b0cd6379fcf99d1ce37d7ad573a586a8a12c38d9a62149b1a";

    /**
     * W116 同一格超過 8 種檯面高度時 fixPlacedItemRenderOffsets 越界（docs/patches.md 2dx），server 與 client 共用：
     * 存在理由（{@code <clinit>} 的 {@code new int[8]} 與 helper 的 VANILLA_LENGTH 連動；紅＝官方可能已改，先重估撤刀）、
     * SURFACE_OFFSETS 讀寫普查（含負對照）、原版本體 SHA 鎖（helper 依賴它每次先寫後讀、寫入位置小於物件數、第 9 格只寫正值，
     * 以及 PZArrayUtil.contains／indexOf 只看前 count 格，所以緩衝不必清零；含負對照）、手術後全文、IsoGridSquare 其餘方法不變、
     * helper 契約（含日誌 handler 型別鎖負對照）。
     */
    static int surfaceOffsetChecks(Path distJava, Path jar, boolean client) throws Exception {
        int failed = 0;
        String sq = "zombie/iso/IsoGridSquare";
        String helper = "zombie/mdc/SurfaceOffsetGuard";
        String tag = client ? "W116（client）" : "W116";
        ClassNode vSq = classNodeFromJar(jar, sq);
        ClassNode hNode = classNode(distJava, helper);
        Object vanillaLength = hNode.fields.stream().filter(f -> f.name.equals("VANILLA_LENGTH")).map(f -> f.value).findFirst().orElse(null);
        int puts = 0;
        boolean intArray = false;
        for (AbstractInsnNode in : declaredMethod(vSq, "<clinit>", "()V").instructions) {
            if (isField(in, Opcodes.PUTSTATIC, sq, "SURFACE_OFFSETS", "[I")) {
                puts++;
                AbstractInsnNode newArray = prevReal(in);
                AbstractInsnNode length = newArray == null ? null : prevReal(newArray);
                intArray = newArray instanceof IntInsnNode na && na.getOpcode() == Opcodes.NEWARRAY && na.operand == Opcodes.T_INT
                        && length instanceof IntInsnNode li && li.getOpcode() == Opcodes.BIPUSH && Integer.valueOf(li.operand).equals(vanillaLength);
            }
        }
        boolean privateStatic = vSq.fields.stream().anyMatch(f -> f.name.equals("SURFACE_OFFSETS") && f.desc.equals("[I")
                && f.access == (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL));
        failed += check(tag + " vanilla 前提：SURFACE_OFFSETS 是 private static final int[]，<clinit> 恰一次 bipush " + vanillaLength
                        + "＋newarray int＋putstatic（helper VANILLA_LENGTH 與它相同）", privateStatic && puts == 1 && intArray);

        List<ClassNode> nest = new ArrayList<>(List.of(vSq));
        for (String member : vSq.nestMembers == null ? List.<String>of() : vSq.nestMembers) {
            nest.add(classNodeFromJar(jar, member));
        }
        Map<String, Integer> wantTouches = Map.of("GETSTATIC " + sq + ".fixPlacedItemRenderOffsets()V", 7, "PUTSTATIC " + sq + ".<clinit>()V", 1);
        Map<String, Integer> touches = surfaceOffsetTouches(nest);
        failed += check(tag + " vanilla 前提：SURFACE_OFFSETS 在 IsoGridSquare 與它的 nest（" + (nest.size() - 1) + " 個）只被 fixPlacedItemRenderOffsets 讀 7 次、"
                + "<clinit> 寫 1 次（實際 " + touches + "）", touches.equals(wantTouches));
        ClassNode touchMut = classNodeFromJar(jar, sq);
        MethodNode removeTile = declaredMethod(touchMut, "RemoveTileObject", "(Lzombie/iso/IsoObject;Z)I");
        if (removeTile != null) {
            removeTile.instructions.insert(new FieldInsnNode(Opcodes.GETSTATIC, sq, "SURFACE_OFFSETS", "[I"));
        }
        failed += check(tag + " 普查負對照：RemoveTileObject 多讀一次 SURFACE_OFFSETS → 普查變紅",
                removeTile != null && !surfaceOffsetTouches(List.of(touchMut)).equals(wantTouches));

        failed += shaLocks(jar, tag, new String[][]{
                {sq, "fixPlacedItemRenderOffsets", "()V", FIX_PLACED_OFFSETS_SHA},
                {"zombie/util/list/PZArrayUtil", "contains", "([III)Z", PZ_ARRAY_CONTAINS_INT_SHA},
                {"zombie/util/list/PZArrayUtil", "indexOf", "([III)I", PZ_ARRAY_INDEXOF_INT_SHA}});

        MethodNode vFix = declaredMethod(vSq, "fixPlacedItemRenderOffsets", "()V");
        MethodNode pFix = method(distJava, sq, "fixPlacedItemRenderOffsets", "()V");
        String vText = methodText(vFix);
        String sizeCall = "INVOKEINTERFACE java/util/List.size ()I (itf)\n";
        String offsetsRead = "GETSTATIC " + sq + ".SURFACE_OFFSETS : [I\n";
        String ret = "    RETURN\n";
        String want = vText.replace(sizeCall, "INVOKESTATIC " + helper + ".size (Ljava/util/List;)I\n")
                .replace(offsetsRead, offsetsRead + "    INVOKESTATIC " + helper + ".offsets ([I)[I\n")
                .replace(ret, "    ALOAD 0\n    INVOKESTATIC " + helper + ".after (L" + sq + ";)V\n" + ret);
        failed += check(tag + " 手術後：唯一 List.size 同形改道 size、7 個 getstatic SURFACE_OFFSETS 後各接 offsets、唯一 RETURN 前 aload_0＋after，其餘指令與 frames 不變",
                occurrences(vText, sizeCall) == 1 && occurrences(vText, offsetsRead) == 7 && occurrences(vText, ret) == 1
                        && vFix.tryCatchBlocks.isEmpty() && want.equals(methodText(pFix)));
        ClassNode pSq = classNode(distJava, sq);
        List<String> skip = new ArrayList<>(List.of("fixPlacedItemRenderOffsets()V"));
        if (!client) {
            // 伺服器的同一個 ClassPatch 另有 W60／W37（AddWorldInventoryItem）與 W66（removeGrass），各自的段落驗
            skip.add("AddWorldInventoryItem(Lzombie/inventory/InventoryItem;FFFZZ)Lzombie/inventory/InventoryItem;");
            skip.add("removeGrass()Z");
        }
        List<String> changed = new ArrayList<>();
        for (MethodNode v : vSq.methods) {
            if (skip.contains(v.name + v.desc)) {
                continue;
            }
            MethodNode p = declaredMethod(pSq, v.name, v.desc);
            if (p == null || !methodText(v).equals(methodText(p))) {
                changed.add(v.name + v.desc);
            }
        }
        failed += check(tag + " 負對照：IsoGridSquare 其餘方法（含三個呼叫者 AddSpecialObject、AddTileObject、RemoveTileObject 與 <clinit>）不變"
                + (changed.isEmpty() ? "" : "（變了 " + changed + "）"), changed.isEmpty() && pSq.methods.size() == vSq.methods.size());

        MethodNode hSize = declaredMethod(hNode, "size", "(Ljava/util/List;)I");
        String logViolations = logHandlerViolations(hNode);
        failed += check(tag + " helper 契約：size 恰呼叫一次原版 List.size 且不在 try 內；DebugLog.log 在 try 內、handler 恰為 RuntimeException＋LinkageError（Error 穿透）"
                + logViolations, hSize != null && countExactCalls(hSize, Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I") == 1
                && callsInTry(hSize, Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I") == 0 && logViolations.isEmpty());
        ClassNode widened = classNode(distJava, helper);
        ClassNode narrowed = classNode(distJava, helper);
        MethodNode wAfter = declaredMethod(widened, "after", "(L" + sq + ";)V");
        MethodNode nAfter = declaredMethod(narrowed, "after", "(L" + sq + ";)V");
        boolean mutable = wAfter != null && nAfter != null && wAfter.tryCatchBlocks.size() == 2 && nAfter.tryCatchBlocks.size() == 2;
        if (mutable) {
            wAfter.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            nAfter.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        }
        failed += check(tag + " 日誌 handler 型別鎖負對照：after 的 catch 放寬成 Throwable、收窄成只有 RuntimeException 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(narrowed).isEmpty());
        return failed;
    }

    /** W124：42.22.2 原版本體（SKIP_DEBUG 讀入的 methodText SHA-256）。 */
    static final String TRY_DROP_HELD_SHA = "e5412db666ae0aa8bcc08ebb084f4eaa9a0bc19b4c8f17109da8d900d9893bdd";
    static final String EQUIP_SET_DATA_SHA = "0c0dd2618eab0d0dce422180d36e6275e5d48e03d488bdcec1301b2af226985f";
    static final String PACKET_SEND_CONN_SHA = "2d80dbe3d6e1905eb6b68f475089d3dc0977067b32ef3f542ee323a13dcd72c0";
    static final String PACKET_SEND_CLIENT_SHA = "90b20eb8edebb36e60be068a8b8806e00386dbb5acf33f203b13ea9e9ff8fc5a";

    /**
     * W124 非玩家角色放下手上物品時送出殘留的 Equip（docs/patches.md 2eg，client，相容版不裝）：存在理由（tryPerformDropHeldItem
     * 以 this 送 Equip、不檢查 IsoPlayer；setData 拒收時不重設快取、send 照樣送出；任一 SHA 鎖變紅＝官方可能已修，先重估撤刀）、
     * jar 內讀 PacketType.Equip 的方法普查（多了＝新的送出口，先重審）、手術後全文、IsoGameCharacter 其餘方法不變、helper 契約。
     */
    static int heldItemEquipChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String chr = "zombie/characters/IsoGameCharacter";
        String helper = "zombie/mdc/HeldItemEquipGuard";
        String pkt = "zombie/network/packets/INetworkPacket";
        String type = "zombie/network/PacketTypes$PacketType";
        String sendDesc = "(L" + type + ";[Ljava/lang/Object;)V";
        String dropDesc = "(Ljava/util/function/Predicate;)Z";
        failed += shaLocks(jar, "W124", new String[][]{
                {chr, "tryPerformDropHeldItem", dropDesc, TRY_DROP_HELD_SHA},
                {"zombie/network/packets/EquipPacket", "setData", "([Ljava/lang/Object;)V", EQUIP_SET_DATA_SHA},
                {pkt, "send", "(Lzombie/network/IConnection;L" + type + ";[Ljava/lang/Object;)V", PACKET_SEND_CONN_SHA},
                {pkt, "send", sendDesc, PACKET_SEND_CLIENT_SHA}});

        ClassNode vChr = classNodeFromJar(jar, chr);
        MethodNode vDrop = declaredMethod(vChr, "tryPerformDropHeldItem", dropDesc);
        boolean checksPlayer = false;
        for (AbstractInsnNode in : vDrop.instructions) {
            checksPlayer |= in instanceof TypeInsnNode t && t.getOpcode() == Opcodes.INSTANCEOF && t.desc.equals("zombie/characters/IsoPlayer");
        }
        String vText = methodText(vDrop);
        String sendCall = "INVOKESTATIC " + pkt + ".send " + sendDesc + " (itf)\n";
        failed += check("W124 vanilla 前提：tryPerformDropHeldItem 恰一次讀 PacketType.Equip、恰一個 INetworkPacket.send(PacketType,Object[])，"
                        + "方法內沒有 instanceof IsoPlayer",
                !checksPlayer && occurrences(vText, "GETSTATIC " + type + ".Equip : L" + type + ";\n") == 1
                        && occurrences(vText, sendCall) == 1);

        JarIndex index = JarIndex.load(jar);
        Map<String, Integer> want = new java.util.TreeMap<>(Map.of(
                chr + ".preupdate()V", 1,
                chr + ".updateHandEquips()V", 2,
                chr + ".tryPerformDropHeldItem" + dropDesc, 1,
                "zombie/network/FakeClientManager$Client.sendEquip()V", 1,
                type + ".$values()[L" + type + ";", 1,   // enum 本身的 values 陣列
                "zombie/network/GameServer.sendPlayerConnected(Lzombie/characters/IsoPlayer;Lzombie/network/IConnection;)V", 1,
                "zombie/network/packets/EquipPacket.processClient(Lzombie/core/raknet/UdpConnection;)V", 1,
                "zombie/network/packets/EquipPacket.processServer(L" + type + ";Lzombie/core/raknet/UdpConnection;)V", 1,
                "zombie/network/packets/character/PlayerDropHeldItemsPacket.processServer(L" + type + ";Lzombie/core/raknet/UdpConnection;)V", 1,
                "zombie/network/packets/vehicle/VehicleExitPacket.processServer(L" + type + ";Lzombie/core/raknet/UdpConnection;)V", 1));
        Map<String, Integer> readers = equipReaders(index.classes().values());
        failed += check("W124 vanilla 前提：jar 內讀 PacketType.Equip 的方法與次數不變（多了＝新的 Equip 送出口，先重審放行條件）", readers.equals(want));
        if (!readers.equals(want)) {
            System.out.println("  實際：" + readers);
        }
        ClassNode probe = classNodeFromJar(jar, chr);
        MethodNode probeDrop = declaredMethod(probe, "dropHandItems", "()V");
        if (probeDrop != null) {
            probeDrop.instructions.insert(new FieldInsnNode(Opcodes.GETSTATIC, type, "Equip", "L" + type + ";"));
        }
        failed += check("W124 普查負對照：dropHandItems 多讀一次 PacketType.Equip → 普查變紅",
                probeDrop != null && !equipReaders(List.of(probe)).equals(equipReaders(List.of(vChr))));

        MethodNode pDrop = method(distJava, chr, "tryPerformDropHeldItem", dropDesc);
        failed += check("W124 手術後：tryPerformDropHeldItem 唯一的 INetworkPacket.send 同形改道 HeldItemEquipGuard.send，其餘指令與 frames 不變",
                vText.replace(sendCall, "INVOKESTATIC " + helper + ".send " + sendDesc + "\n").equals(methodText(pDrop)));
        ClassNode pChr = classNode(distJava, chr);
        List<String> changed = new ArrayList<>();
        for (MethodNode v : vChr.methods) {
            if (v.name.equals("tryPerformDropHeldItem") && v.desc.equals(dropDesc)) {
                continue;
            }
            MethodNode p = declaredMethod(pChr, v.name, v.desc);
            if (p == null || !methodText(v).equals(methodText(p))) {
                changed.add(v.name + v.desc);
            }
        }
        failed += check("W124 負對照：IsoGameCharacter 其餘方法（含呼叫者 dropHandItems、dropHeavyItems、dropPrimaryHandItem、dropSecondaryHandItem）不變"
                + (changed.isEmpty() ? "" : "（變了 " + changed + "）"), changed.isEmpty() && pChr.methods.size() == vChr.methods.size());

        ClassNode hNode = classNode(distJava, helper);
        MethodNode hSend = declaredMethod(hNode, "send", sendDesc);
        String logViolations = logHandlerViolations(hNode);
        failed += check("W124 helper 契約：send 恰呼叫一次原版 INetworkPacket.send 且不在 try 內；DebugLog.log 在 try 內、handler 恰為 RuntimeException＋LinkageError"
                + logViolations, hSend != null && countExactCalls(hSend, Opcodes.INVOKESTATIC, pkt, "send", sendDesc) == 1
                && callsInTry(hSend, Opcodes.INVOKESTATIC, pkt, "send", sendDesc) == 0 && logViolations.isEmpty());
        ClassNode widened = classNode(distJava, helper);
        ClassNode narrowed = classNode(distJava, helper);
        MethodNode wLog = declaredMethod(widened, "log", "(Ljava/lang/String;)V");
        MethodNode nLog = declaredMethod(narrowed, "log", "(Ljava/lang/String;)V");
        boolean mutable = wLog != null && nLog != null && wLog.tryCatchBlocks.size() == 2 && nLog.tryCatchBlocks.size() == 2;
        if (mutable) {
            wLog.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            nLog.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        }
        failed += check("W124 日誌 handler 型別鎖負對照：log 的 catch 放寬成 Throwable、收窄成只有 RuntimeException 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(narrowed).isEmpty());
        return failed;
    }

    /**
     * W126 車燈編號間隔（docs/patches.md 2ej，client，相容版不裝）：存在理由（checkLights 以 4096 + vehicleId * 10 + 序號編號，
     * 而且 vehicleId 是 short；任一不符＝官方改了編號，先重估撤刀）、手術後只有那個常數不同、LightingJNI 其餘方法不變，
     * 以及相鄰兩台車、第一台 12 顆燈時編號會不會重疊。
     */
    static int vehicleLightIdChecks(Path distJava, Path jar) throws Exception {
        int failed = 0;
        String cls = "zombie/iso/LightingJNI";
        ClassNode vCls = classNodeFromJar(jar, cls);
        ClassNode pCls = classNode(distJava, cls);
        MethodNode vLights = declaredMethod(vCls, "checkLights", "()V");
        MethodNode pLights = declaredMethod(pCls, "checkLights", "()V");
        int vStride = vehicleLightStride(vLights);
        int pStride = vehicleLightStride(pLights);
        boolean shortId = classNodeFromJar(jar, "zombie/vehicles/BaseVehicle").fields.stream()
                .anyMatch(f -> f.name.equals("vehicleId") && f.desc.equals("S"));
        failed += check("W126 vanilla 前提：checkLights 恰一個 10，語境是 checkTorch(part, 4096 + vehicleId * 10 + 序號)，vehicleId 是 short",
                vStride == 10 && countIntConst(vLights, 10) == 1 && shortId);

        ClassNode moved = classNodeFromJar(jar, cls);
        MethodNode mLights = declaredMethod(moved, "checkLights", "()V");
        for (AbstractInsnNode in : mLights.instructions) {
            if (in instanceof IntInsnNode push && push.getOpcode() == Opcodes.SIPUSH && push.operand == 4096) {
                push.operand = 4097;
            }
        }
        failed += check("W126 語境負對照：起始編號不是 4096 → 認不出間隔", vehicleLightStride(mLights) == -1);

        failed += check("W126 手術後：checkLights 只有間隔 10 → 100，其餘指令與 frames 不變",
                pStride == 100 && methodText(vLights).replace("BIPUSH 10\n", "BIPUSH 100\n").equals(methodText(pLights)));
        List<String> changed = new ArrayList<>();
        for (MethodNode v : vCls.methods) {
            MethodNode p = declaredMethod(pCls, v.name, v.desc);
            if (v != vLights && (p == null || !methodText(v).equals(methodText(p)))) {
                changed.add(v.name + v.desc);
            }
        }
        failed += check("W126 負對照：LightingJNI 其餘方法不變" + (changed.isEmpty() ? "" : "（變了 " + changed + "）"),
                changed.isEmpty() && pCls.methods.size() == vCls.methods.size());
        // 第一台車 id=7 的第 12 顆燈（序號 11）與下一台車 id=8 的第一顆燈；最大編號不溢位
        failed += check("W126 編號：12 顆燈的車與下一台車，原版重疊、手術後不重疊；最大編號 " + (4096 + Short.MAX_VALUE * 100 + 99) + " 不溢位",
                7 * vStride + 11 >= 8 * vStride && 7 * pStride + 11 < 8 * pStride && 4096L + Short.MAX_VALUE * (long) pStride + 99 <= Integer.MAX_VALUE);
        return failed;
    }

    /** checkLights 內 checkTorch(VehiclePart,I) 編號的車輛間隔；語境不是 4096 + vehicleId * 間隔 + 序號，或呼叫不只一個就回 -1。 */
    static int vehicleLightStride(MethodNode m) {
        int stride = -1;
        for (AbstractInsnNode in : m.instructions) {
            if (!isCall(in, Opcodes.INVOKESTATIC, "zombie/iso/LightingJNI", "checkTorch", "(Lzombie/vehicles/VehiclePart;I)V")) {
                continue;
            }
            // 由呼叫往回：iadd、iload 序號、iadd、imul、bipush 間隔、getfield vehicleId、aload 車、sipush 4096、aload 零件
            AbstractInsnNode[] back = new AbstractInsnNode[9];
            AbstractInsnNode at = in;
            for (int i = 0; i < back.length && at != null; i++) {
                back[i] = at = prevReal(at);
            }
            if (stride != -1 || at == null || back[0].getOpcode() != Opcodes.IADD || back[1].getOpcode() != Opcodes.ILOAD
                    || back[2].getOpcode() != Opcodes.IADD || back[3].getOpcode() != Opcodes.IMUL
                    || !(back[4] instanceof IntInsnNode push) || push.getOpcode() != Opcodes.BIPUSH
                    || !(back[5] instanceof FieldInsnNode f) || f.getOpcode() != Opcodes.GETFIELD
                    || !f.owner.equals("zombie/vehicles/BaseVehicle") || !f.name.equals("vehicleId")
                    || back[6].getOpcode() != Opcodes.ALOAD
                    || !(back[7] instanceof IntInsnNode base) || base.getOpcode() != Opcodes.SIPUSH || base.operand != 4096
                    || back[8].getOpcode() != Opcodes.ALOAD) {
                return -1;
            }
            stride = push.operand;
        }
        return stride;
    }

    /** 讀 PacketType.Equip 的次數，key＝「類別.方法描述」。 */
    static Map<String, Integer> equipReaders(java.util.Collection<ClassNode> classes) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (ClassNode cn : classes) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC
                            && fi.owner.equals("zombie/network/PacketTypes$PacketType") && fi.name.equals("Equip")) {
                        out.merge(cn.name + "." + m.name + m.desc, 1, Integer::sum);
                    }
                }
            }
        }
        return out;
    }

    /** SURFACE_OFFSETS 的 GETSTATIC／PUTSTATIC 次數，key＝「opcode 類別.方法描述」。 */
    static Map<String, Integer> surfaceOffsetTouches(List<ClassNode> classes) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (ClassNode cn : classes) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.owner.equals("zombie/iso/IsoGridSquare") && fi.name.equals("SURFACE_OFFSETS")) {
                        out.merge((fi.getOpcode() == Opcodes.GETSTATIC ? "GETSTATIC " : fi.getOpcode() == Opcodes.PUTSTATIC ? "PUTSTATIC " : "OTHER ")
                                + cn.name + "." + m.name + m.desc, 1, Integer::sum);
                    }
                }
            }
        }
        return out;
    }

    static int occurrences(String text, String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            n++;
        }
        return n;
    }

    /** W91：updateInternal2 恰 2 個 checkIsNearVehicle()，每個都在 checkIsNearWall→pop→aload_0→呼叫→pop→aload_0→updateExt 之間。 */
    static boolean nearVehicleCtx(MethodNode m) {
        String player = "zombie/characters/IsoPlayer";
        List<AbstractInsnNode> calls = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, player, "checkIsNearVehicle", "()Z")) {
                calls.add(in);
            }
        }
        boolean ok = calls.size() == 2;
        for (AbstractInsnNode c : calls) {
            AbstractInsnNode before = prevReal(prevReal(c));
            ok &= isVar(prevReal(c), Opcodes.ALOAD, 0) && nextReal(c).getOpcode() == Opcodes.POP
                    && before.getOpcode() == Opcodes.POP
                    && isCall(prevReal(before), Opcodes.INVOKEVIRTUAL, player, "checkIsNearWall", "()F")
                    && isVar(nextReal(nextReal(c)), Opcodes.ALOAD, 0)
                    && isCall(nextReal(nextReal(nextReal(c))), Opcodes.INVOKEVIRTUAL, player, "updateExt", "()V");
        }
        return ok;
    }

    /** root 本身與它在 classes 裡的所有子類別中，宣告 watched（name+desc）各方法的類別。 */
    static Map<String, Set<String>> declarersUnder(Map<String, ClassNode> classes, String root, List<String> watched) {
        Map<String, Set<String>> out = new java.util.TreeMap<>();
        for (ClassNode cn : classes.values()) {
            boolean under = false;
            for (String s = cn.name; s != null && !under; ) {
                under = s.equals(root);
                ClassNode up = classes.get(s);
                s = up == null ? null : up.superName;
            }
            if (under) {
                for (MethodNode m : cn.methods) {
                    if (watched.contains(m.name + m.desc)) {
                        out.computeIfAbsent(m.name + m.desc, k -> new java.util.TreeSet<>()).add(cn.name);
                    }
                }
            }
        }
        return out;
    }

    /** W88：42.21.0 原版 IsoGameCharacter.DoDeath(HandWeapon, IsoGameCharacter, boolean) 以 SKIP_DEBUG 讀入的 methodText SHA-256。 */
    static final String DO_DEATH_SHA = "8368c451bf729bcaba4241073f862010373c5e8cb47459e864e505a24a0f79e8";

    /**
     * W88 PVP=false 時玩家死亡不歸給玩家（docs/patches.md 2cw）：存在理由（原版 DoDeath 只看 attackedBy 是不是 IsoPlayer、不讀 PVP；
     * 任一項變紅＝官方可能已修，先重估撤刀，不改斷言）、原版本體 SHA 鎖（含負對照）、掛點語境、同形手術、helper 契約。
     */
    static int checkPveDeathLog(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String gc = "zombie/characters/IsoGameCharacter";
        String player = "zombie/characters/IsoPlayer";
        String helper = "zombie/mdc/PveDeathLog";
        String deathDesc = "(Lzombie/inventory/types/HandWeapon;L" + gc + ";Z)V";
        String getDesc = "()L" + gc + ";";
        String logKillDesc = "(L" + player + ";L" + player + ";)V";
        MethodNode vDeath = methodFromJar(jar, gc, "DoDeath", deathDesc);
        List<MethodInsnNode> gets = new ArrayList<>();
        for (AbstractInsnNode in : vDeath.instructions) {
            if (in instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL && mi.owner.equals(gc)
                    && mi.name.equals("getAttackedBy") && mi.desc.equals(getDesc)) {
                gets.add(mi);
            }
        }
        boolean firstOk = false;
        boolean secondOk = false;
        LabelNode elseLabel = null;
        if (gets.size() == 2) {
            MethodInsnNode g1 = gets.get(0);
            MethodInsnNode g2 = gets.get(1);
            AbstractInsnNode t1 = nextReal(g1);
            AbstractInsnNode j1 = t1 == null ? null : nextReal(t1);
            firstOk = prevReal(g1) instanceof VarInsnNode l && l.getOpcode() == Opcodes.ALOAD && l.var == 0
                    && t1 instanceof TypeInsnNode io && io.getOpcode() == Opcodes.INSTANCEOF && io.desc.equals(player)
                    && j1 instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFEQ;
            if (firstOk) {
                elseLabel = ((JumpInsnNode) j1).label;
            }
            AbstractInsnNode c1 = nextReal(g2);
            AbstractInsnNode a0 = c1 == null ? null : nextReal(c1);
            AbstractInsnNode c2 = a0 == null ? null : nextReal(a0);
            AbstractInsnNode kill = c2 == null ? null : nextReal(c2);
            secondOk = prevReal(g2) instanceof VarInsnNode l2 && l2.getOpcode() == Opcodes.ALOAD && l2.var == 0
                    && c1 instanceof TypeInsnNode cc1 && cc1.getOpcode() == Opcodes.CHECKCAST && cc1.desc.equals(player)
                    && a0 instanceof VarInsnNode l3 && l3.getOpcode() == Opcodes.ALOAD && l3.var == 0
                    && c2 instanceof TypeInsnNode cc2 && cc2.getOpcode() == Opcodes.CHECKCAST && cc2.desc.equals(player)
                    && kill instanceof MethodInsnNode lk && lk.getOpcode() == Opcodes.INVOKESTATIC
                    && lk.owner.equals("zombie/network/PVPLogTool") && lk.name.equals("logKill") && lk.desc.equals(logKillDesc)
                    && vDeath.instructions.indexOf(g2) < vDeath.instructions.indexOf(elseLabel == null ? g2 : elseLabel);
        }
        failed += check("W88 掛點：DoDeath 恰 2 個 invokevirtual getAttackedBy()；第 1 個 aload_0 → instanceof IsoPlayer → ifeq（non pvp 分支），"
                        + "第 2 個在該分支之前、aload_0 → checkcast IsoPlayer → aload_0 → checkcast IsoPlayer → PVPLogTool.logKill",
                gets.size() == 2 && firstOk && secondOk);
        boolean elseOk = false;
        if (elseLabel != null) {
            int from = vDeath.instructions.indexOf(elseLabel);
            boolean user = false;
            boolean write = false;
            boolean announce = false;
            boolean chat = false;
            for (AbstractInsnNode in = elseLabel; in != null; in = in.getNext()) {
                if (in instanceof LdcInsnNode ldc && "user".equals(ldc.cst)) {
                    user = true;
                } else if (in instanceof MethodInsnNode mi && mi.owner.equals("zombie/core/logger/ZLogger") && mi.name.equals("write")) {
                    write = user;
                } else if (in instanceof FieldInsnNode fi && fi.owner.equals("zombie/network/ServerOptions") && fi.name.equals("announceDeath")) {
                    announce = write;
                } else if (in instanceof MethodInsnNode mi && mi.owner.equals("zombie/network/chat/ChatServer")
                        && mi.name.equals("sendMessageToServerChat") && mi.desc.equals("(Ljava/lang/String;)V")) {
                    chat = announce;
                    break;
                }
            }
            elseOk = from > 0 && user && write && announce && chat;
        }
        failed += check("W88 存在理由：ifeq 跳到的 non pvp 分支依序有 ldc \"user\"→ZLogger.write、ServerOptions.announceDeath→sendMessageToServerChat；"
                        + "DoDeath 不讀 ServerOptions.pvp；全 jar 只有 DoDeath 呼叫 PVPLogTool.logKill（多了＝有別的路徑要重估）",
                elseOk && !methodText(vDeath).contains("zombie/network/ServerOptions.pvp")
                && jarWideCallers(jar, Opcodes.INVOKESTATIC, "zombie/network/PVPLogTool", "logKill", logKillDesc)
                        .equals(List.of(gc + ".DoDeath" + deathDesc)));
        // 原版本體鎖：helper 依賴「回 null 就走 non pvp 分支」的整段語意。負對照：把第一個條件跳轉反轉，SHA 必須變。
        String vText = debuglessMethodText(jar, gc, "DoDeath", deathDesc);
        ClassNode vNoDebug = new ClassNode();
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile())) {
            new ClassReader(jf.getInputStream(jf.getJarEntry(gc + ".class")).readAllBytes()).accept(vNoDebug, ClassReader.SKIP_DEBUG);
        }
        MethodNode mutated = vNoDebug.methods.stream().filter(m -> m.name.equals("DoDeath") && m.desc.equals(deathDesc))
                .findFirst().orElseThrow();
        boolean flipped = false;
        for (AbstractInsnNode in : mutated.instructions) {
            if (in instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IFEQ) {
                j.setOpcode(Opcodes.IFNE);
                flipped = true;
                break;
            }
        }
        failed += check("W88 原版 DoDeath 本體與核對時相同（sha256 " + DO_DEATH_SHA.substring(0, Math.min(12, DO_DEATH_SHA.length()))
                        + "…，實際 " + sha256Hex(vText).substring(0, 12) + "…）；負對照：反轉第一個 ifeq 後 SHA 不同",
                sha256Hex(vText).equals(DO_DEATH_SHA) && flipped && !sha256Hex(methodText(mutated)).equals(DO_DEATH_SHA));
        MethodNode pDeath = method(distJava, gc, "DoDeath", deathDesc);
        String from = "INVOKEVIRTUAL " + gc + ".getAttackedBy " + getDesc;
        String to = "INVOKESTATIC " + helper + ".getAttackedBy (L" + gc + ";)L" + gc + ";";
        String vDeathText = methodText(vDeath);
        Set<String> patchedHere = Set.of("DoDeath" + deathDesc, "setForwardDirectionFromIsoDirection()V", "updateEmitter()V",
                "fallenOnKnees(Z)V");
        ClassNode pGc = classNode(distJava, gc);
        boolean othersSame = classNodeFromJar(jar, gc).methods.stream()
                .filter(m -> !patchedHere.contains(m.name + m.desc)).allMatch(m -> pGc.methods.stream()
                        .filter(p -> p.name.equals(m.name) && p.desc.equals(m.desc)).findFirst()
                        .map(p -> methodText(p).equals(methodText(m))).orElse(false));
        failed += check("W88 手術後：DoDeath 兩個 getAttackedBy 同形改道 PveDeathLog，其餘指令與 frames 不變；IsoGameCharacter 除 W7／W34／W88／W122 四個方法外不變",
                vDeathText.split(java.util.regex.Pattern.quote(from), -1).length == 3
                && methodText(pDeath).equals(vDeathText.replace(from, to)) && othersSame);
        MethodNode h = method(distJava, helper, "getAttackedBy", "(L" + gc + ";)L" + gc + ";");
        int nullReturns = 0;
        for (AbstractInsnNode in : h.instructions) {
            if (in.getOpcode() == Opcodes.ACONST_NULL && nextReal(in) != null && nextReal(in).getOpcode() == Opcodes.ARETURN) {
                nullReturns++;
            }
        }
        // 判斷不得包在 try 裡、catch 不得改變回傳值：否則兩個呼叫點可能一個回玩家、一個回 null（logKill 拿到 null）。
        // try 只包 log；全方法恰 2 個 areturn（return attacker、return null），catch 裡多一個 return 就紅。
        boolean onlyLogInTry = !h.tryCatchBlocks.isEmpty()
                && callsInsideTryRange(h, Opcodes.INVOKEVIRTUAL, player, "isAnimal", "()Z") == 0
                && callsInsideTryRange(h, Opcodes.INVOKEVIRTUAL, gc, "getAttackedBy", getDesc) == 0
                && callsInsideTryRange(h, Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V") == 1
                && countOpcode(h, Opcodes.ARETURN) == 2;
        failed += check("W88 helper 契約：恰一次呼叫原版 getAttackedBy（不經改道）、讀 ServerOptions.pvp 與 isAnimal、恰一處 return null；"
                        + "唯一的 try 只包 DebugLog.log、判斷在 try 外、全方法恰 2 個 areturn（log 失敗不改變結果）",
                countExactCalls(h, Opcodes.INVOKEVIRTUAL, gc, "getAttackedBy", getDesc) == 1
                && countCalls(h, helper, "getAttackedBy") == 0
                && methodText(h).contains("GETFIELD zombie/network/ServerOptions.pvp")
                && countCalls(h, player, "isAnimal") == 1
                && nullReturns == 1 && onlyLogInTry);
        return failed;
    }

    /**
     * W122：helper 依賴的原版本體。fallenOnKnees 的髒污迴圈在 getPerkLevel 之前、沒中破洞就 return；addDirt 只改伺服器那份；
     * IsoPlayer.syncVisuals 在伺服器整組送出（GameServer.syncVisuals 的 SyncClothing＋SyncVisuals、syncHumanVisual 的 HumanVisual，
     * 兩者自己擋 onlineId == -1、用 sendToRelative；這三個 syncVisuals 鎖由 W123 沿用，撤 W122 時要搬到 BLEED_BLOOD_LOCKED）。
     * 42.22.2 原版以 SKIP_DEBUG 讀入的 methodText SHA-256。
     */
    static final String[][] FALL_DIRT_LOCKED = {
            {"zombie/characters/IsoGameCharacter", "fallenOnKnees", "(Z)V",
                    "077a92922f8a24a096b0f869c419bd2615a645e525b39fcea67ad0ab27711c1b"},
            {"zombie/characters/IsoGameCharacter", "addDirt", "(Lzombie/characterTextures/BloodBodyPartType;Ljava/lang/Integer;Z)V",
                    "1fc4f0a57745d25bc70752b1bff259db4e46db31d2f97ab05f32df071f1d067d"},
            {"zombie/characters/IsoPlayer", "syncVisuals", "()V", "f251f256413e8331abae30c196369a807893d83cc917599ba874e8936de4e752"},
            {"zombie/network/GameServer", "syncVisuals", "(Lzombie/characters/IsoPlayer;)V",
                    "99a3c33cb3be6f98873f35d0621bf8c9c0df584e2cfa80a76e796c7c5d9665c0"},
            {"zombie/network/GameServer", "syncHumanVisual", "(Lzombie/characters/IsoPlayer;)V",
                    "bb68a3c2e045df2df55d607a5a1266ee4810fd445931981496b5d29ebc8b789f"},
    };

    /**
     * W122 跌倒後把髒污送給本人與附近玩家（docs/patches.md 2ee）：存在理由（原版髒污迴圈之後、getPerkLevel 接 NextBool 沒中就
     * return，只有破洞分支 syncVisuals；任一項變紅＝官方可能已修，先重估撤刀，不改斷言）、原版本體 SHA 鎖（含負對照）、同形手術、
     * helper 契約（含日誌 handler 型別鎖負對照）。
     */
    static int checkFallDirtSync(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String gc = "zombie/characters/IsoGameCharacter";
        String player = "zombie/characters/IsoPlayer";
        String helper = "zombie/mdc/FallDirtSync";
        String perkDesc = "(Lzombie/characters/skills/PerkFactory$Perk;)I";
        String dirtDesc = "(Lzombie/characterTextures/BloodBodyPartType;Ljava/lang/Integer;Z)V";
        MethodNode vFall = methodFromJar(jar, gc, "fallenOnKnees", "(Z)V");
        int dirtAt = -1;
        int perkAt = -1;
        int syncAt = -1;
        boolean tailOk = false;
        for (AbstractInsnNode in : vFall.instructions) {
            int at = vFall.instructions.indexOf(in);
            if (isCall(in, Opcodes.INVOKEVIRTUAL, gc, "addDirt", dirtDesc)) {
                dirtAt = at;
            } else if (isCall(in, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V")) {
                syncAt = at;
            } else if (isCall(in, Opcodes.INVOKEVIRTUAL, gc, "getPerkLevel", perkDesc)) {
                perkAt = at;
                AbstractInsnNode add = nextReal(in);
                AbstractInsnNode roll = add == null ? null : nextReal(add);
                AbstractInsnNode jump = roll == null ? null : nextReal(roll);
                AbstractInsnNode ret = jump == null ? null : nextReal(jump);
                tailOk = add != null && add.getOpcode() == Opcodes.IADD
                        && roll != null && isCall(roll, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z")
                        && jump != null && jump.getOpcode() == Opcodes.IFNE && ret != null && ret.getOpcode() == Opcodes.RETURN;
            }
        }
        failed += check("W122 存在理由：原版 fallenOnKnees(Z)V 的 addDirt、getPerkLevel、IsoPlayer.syncVisuals 各恰 1 個、依序出現；"
                        + "getPerkLevel 之後依序 IADD → Rand.NextBool(I)Z → IFNE → RETURN（沒中破洞就不同步）；Rand.NextBool(I)Z 恰 4 個",
                countExactCalls(vFall, Opcodes.INVOKEVIRTUAL, gc, "addDirt", dirtDesc) == 1
                && countExactCalls(vFall, Opcodes.INVOKEVIRTUAL, gc, "getPerkLevel", perkDesc) == 1
                && countExactCalls(vFall, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 1
                && countExactCalls(vFall, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z") == 4
                && dirtAt >= 0 && dirtAt < perkAt && perkAt < syncAt && tailOk);
        failed += shaLocks(jar, "W122", FALL_DIRT_LOCKED);
        String fallFrom = "INVOKEVIRTUAL " + gc + ".getPerkLevel " + perkDesc;
        String fallTo = "INVOKESTATIC " + helper + ".getPerkLevel (L" + gc + ";Lzombie/characters/skills/PerkFactory$Perk;)I";
        String rollFrom = "INVOKESTATIC zombie/core/random/Rand.NextBool (I)Z";
        String rollTo = "INVOKESTATIC " + helper + ".nextBool (I)Z";
        String vFallText = methodText(vFall);
        failed += check("W122 手術後：fallenOnKnees 唯一的 getPerkLevel 與 4 個 Rand.NextBool 同形改道 FallDirtSync，其餘指令與 frames 不變",
                vFallText.split(java.util.regex.Pattern.quote(fallFrom), -1).length == 2
                && vFallText.split(java.util.regex.Pattern.quote(rollFrom), -1).length == 5
                && methodText(method(distJava, gc, "fallenOnKnees", "(Z)V"))
                        .equals(vFallText.replace(fallFrom, fallTo).replace(rollFrom, rollTo)));
        ClassNode fds = classNode(distJava, helper);
        String fdsBad = logHandlerViolations(fds);
        MethodNode fdsGet = declaredMethod(fds, "getPerkLevel", "(L" + gc + ";Lzombie/characters/skills/PerkFactory$Perk;)I");
        MethodNode fdsArm = declaredMethod(fds, "arm", "(L" + gc + ";)V");
        MethodNode fdsRoll = declaredMethod(fds, "nextBool", "(I)Z");
        MethodNode fdsTake = declaredMethod(fds, "take", "()L" + player + ";");
        MethodNode fdsAfter = declaredMethod(fds, "afterRoll", "(L" + player + ";Z)Z");
        MethodNode fdsReq = declaredMethod(fds, "request", "(L" + player + ";)V");
        String armText = fdsArm == null ? "" : methodText(fdsArm);
        failed += check("W122 helper 契約：catch 只有 RuntimeException／LinkageError、每個 DebugLog.log 都在含這兩種的 try 內；"
                        + "getPerkLevel 沒有 try、恰 1 個回傳與 1 次原版 getPerkLevel（例外照原樣外拋）；"
                        + "nextBool 恰為 take → ILOAD 0 → Rand.NextBool(I)Z → afterRoll → IRETURN（先清記號再取亂數、亂數原樣交回）；"
                        + "arm 排除 IsoAnimal 與 onlineId、不呼叫 syncVisuals；take 不同步；afterRoll 只經 request 同步；"
                        + "request 恰 1 次 IsoPlayer.syncVisuals 且在 try 內" + fdsBad,
                fdsBad.isEmpty() && fdsGet != null && fdsGet.tryCatchBlocks.isEmpty() && countOpcode(fdsGet, Opcodes.IRETURN) == 1
                && countExactCalls(fdsGet, Opcodes.INVOKEVIRTUAL, gc, "getPerkLevel", perkDesc) == 1
                && countCalls(fdsGet, helper, "getPerkLevel") == 0
                && fallRollFlow(fdsRoll, helper, player)
                && fdsArm != null && armText.contains("INSTANCEOF zombie/characters/animals/IsoAnimal")
                && armText.contains("GETFIELD " + player + ".onlineId")
                && countExactCalls(fdsArm, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0
                && fdsTake != null && countCalls(fdsTake, helper, "request") == 0
                && countExactCalls(fdsTake, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0
                && fdsAfter != null && countExactCalls(fdsAfter, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0
                && countCalls(fdsAfter, helper, "request") == 1
                && fdsReq != null && countExactCalls(fdsReq, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 1
                && callsInTry(fdsReq, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 1);
        MethodNode flipped = declaredMethod(classNode(distJava, helper), "nextBool", "(I)Z");
        MethodNode swapped = declaredMethod(classNode(distJava, helper), "nextBool", "(I)Z");
        boolean rollMutable = fallRollFlow(flipped, helper, player) && fallRollFlow(swapped, helper, player);
        if (rollMutable) {
            AbstractInsnNode ret = flipped.instructions.getLast();
            while (ret.getOpcode() != Opcodes.IRETURN) {
                ret = ret.getPrevious();
            }
            flipped.instructions.insertBefore(ret, new InsnNode(Opcodes.ICONST_1));
            flipped.instructions.insertBefore(ret, new InsnNode(Opcodes.IXOR));
            AbstractInsnNode take = swapped.instructions.getFirst();
            while (take.getOpcode() != Opcodes.INVOKESTATIC) {
                take = take.getNext();
            }
            AbstractInsnNode roll = take.getNext();
            while (!isCall(roll, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z")) {
                roll = roll.getNext();
            }
            // 可執行的改寫：先取亂數再 take，SWAP 把兩個參數排回 afterRoll(玩家, 結果) 的順序
            swapped.instructions.remove(take);
            swapped.instructions.insert(roll, take);
            swapped.instructions.insert(take, new InsnNode(Opcodes.SWAP));
        }
        failed += check("W122 nextBool 資料流負對照：回傳值翻轉、take 改在亂數之後（SWAP 補參數順序）都會紅",
                rollMutable && !fallRollFlow(flipped, helper, player) && !fallRollFlow(swapped, helper, player));
        ClassNode fdsWide = classNode(distJava, helper);
        ClassNode fdsBare = classNode(distJava, helper);
        MethodNode wideLog = declaredMethod(fdsWide, "log", "(Ljava/lang/String;)V");
        MethodNode bareAnnounce = declaredMethod(fdsBare, "announce", "()V");
        boolean fdsMutable = wideLog != null && !wideLog.tryCatchBlocks.isEmpty()
                && bareAnnounce != null && !bareAnnounce.tryCatchBlocks.isEmpty();
        if (fdsMutable) {
            wideLog.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            bareAnnounce.tryCatchBlocks.clear();
        }
        failed += check("W122 例外型別鎖負對照：log 的 catch 放寬成 Throwable、announce 的 log 拿掉 try 都會紅",
                fdsMutable && !logHandlerViolations(fdsWide).isEmpty() && !logHandlerViolations(fdsBare).isEmpty());
        return failed;
    }

    /** W122 nextBool 的實際指令恰為 take、ILOAD 0、Rand.NextBool(I)Z、afterRoll、IRETURN，沒有 try。 */
    static boolean fallRollFlow(MethodNode m, String helper, String player) {
        if (m == null || !m.tryCatchBlocks.isEmpty()) {
            return false;
        }
        List<AbstractInsnNode> real = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() >= 0) {
                real.add(in);
            }
        }
        return real.size() == 5
                && isCall(real.get(0), Opcodes.INVOKESTATIC, helper, "take", "()L" + player + ";")
                && real.get(1) instanceof VarInsnNode load && load.getOpcode() == Opcodes.ILOAD && load.var == 0
                && isCall(real.get(2), Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z")
                && isCall(real.get(3), Opcodes.INVOKESTATIC, helper, "afterRoll", "(L" + player + ";Z)Z")
                && real.get(4).getOpcode() == Opcodes.IRETURN;
    }

    /**
     * W123：helper 依賴的原版本體。BodyPart.DamageUpdate 未包紮流血時機率呼叫 addBlood；BodyDamage.Update 非 god mode
     * 分支迴圈前呼叫唯一的 getNumPartsBleeding、迴圈後緊接唯一的 calculateOverallHealth；getNumPartsBleeding 計流血部位數；
     * calculateOverallHealth 重算總血量；IsoGameCharacter.addBlood 只改伺服器這份。三個 syncVisuals（IsoPlayer.syncVisuals、
     * GameServer.syncVisuals、GameServer.syncHumanVisual）沿用 {@link #FALL_DIRT_LOCKED}，日後撤 W122 時要搬到這裡。
     * 42.22.2 原版以 SKIP_DEBUG 讀入的 methodText SHA-256。
     */
    static final String[][] BLEED_BLOOD_LOCKED = {
            {"zombie/characters/BodyDamage/BodyPart", "DamageUpdate", "()V",
                    "3ddef242abf5cc3dfa666fffcb363f6a51ba1235fb0eca35a2a724283b0a1286"},
            {"zombie/characters/BodyDamage/BodyDamage", "Update", "()V",
                    "79bc11d5f3f5abf8b80f583510e7d1d38dc1f5ea0a5c7f1678a7ff45cbcd1fe1"},
            {"zombie/characters/BodyDamage/BodyDamage", "getNumPartsBleeding", "()I",
                    "ec5e455b9b2ba155ba44f37cd59c71706a5735e950550ade24d0afd31f282e28"},
            {"zombie/characters/BodyDamage/BodyDamage", "calculateOverallHealth", "()V",
                    "299cd0b0b16e941e67c78ea3ad28b99ff98211391724ee0664e12b157b92c290"},
            {"zombie/characters/IsoGameCharacter", "addBlood", "(Lzombie/characterTextures/BloodBodyPartType;ZZZ)V",
                    "5c83b32b9e1ffcc7d84bc5399908ac7562181c563af5421b5f46a8875a15831f"},
    };

    /**
     * W123 流血沾到衣物的血送回本人與附近玩家（docs/patches.md 2ef）：存在理由（DamageUpdate 流血加血不送外觀、Update 入口
     * 語境 getNumPartsBleeding 在 isGodMod 後與 DamageUpdate 迴圈前、迴圈後緊接 calculateOverallHealth 且全 jar 只有 Update
     * 呼叫 DamageUpdate；任一項變紅＝官方可能已修，先重估撤刀，不改斷言）、原版本體 SHA 鎖（含負對照）、同形手術、helper 契約
     * （含 getNumPartsBleeding 入口清除、calculateOverallHealth 資料流與日誌 handler 型別鎖負對照）。
     */
    static int checkBleedBloodSync(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String bp = "zombie/characters/BodyDamage/BodyPart";
        String bd = "zombie/characters/BodyDamage/BodyDamage";
        String gc = "zombie/characters/IsoGameCharacter";
        String player = "zombie/characters/IsoPlayer";
        String helper = "zombie/mdc/BleedBloodSync";
        String addDesc = "(Lzombie/characterTextures/BloodBodyPartType;ZZZ)V";

        ClassNode vBpCls = classNodeFromJar(jar, bp);
        MethodNode vDmg = declaredMethod(vBpCls, "DamageUpdate", "()V");
        AbstractInsnNode addCall = null;
        boolean argsOk = false;
        AbstractInsnNode nextBoolCall = null;
        boolean jumpOk = false;
        for (AbstractInsnNode in : vDmg.instructions) {
            if (isCall(in, Opcodes.INVOKEVIRTUAL, gc, "addBlood", addDesc)) {
                addCall = in;
                AbstractInsnNode a3 = prevReal(in);
                AbstractInsnNode a2 = a3 == null ? null : prevReal(a3);
                AbstractInsnNode a1 = a2 == null ? null : prevReal(a2);
                argsOk = a1 != null && a1.getOpcode() == Opcodes.ICONST_0
                        && a2 != null && a2.getOpcode() == Opcodes.ICONST_0
                        && a3 != null && a3.getOpcode() == Opcodes.ICONST_1;
            } else if (isCall(in, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z")) {
                nextBoolCall = in;
            }
        }
        if (nextBoolCall != null && addCall != null) {
            AbstractInsnNode jmp = nextReal(nextBoolCall);
            AbstractInsnNode afterAdd = nextReal(addCall);
            jumpOk = jmp instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IFEQ
                    && afterAdd != null && nextReal(j.label) == afterAdd;
        }
        failed += check("W123 存在理由：原版 BodyPart.DamageUpdate()V 恰 1 個 IsoGameCharacter.addBlood（全 class 也恰 1 個）、"
                        + "前三個指令 ICONST_0／ICONST_0／ICONST_1；恰 1 個 Rand.NextBool(I)Z 後接 IFEQ 跳到 addBlood 下一條；"
                        + "DamageUpdate 內 0 個 IsoPlayer.syncVisuals",
                countExactCalls(vDmg, Opcodes.INVOKEVIRTUAL, gc, "addBlood", addDesc) == 1
                        && classWideCalls(vBpCls, Opcodes.INVOKEVIRTUAL, gc, "addBlood", addDesc) == 1
                        && argsOk
                        && countExactCalls(vDmg, Opcodes.INVOKESTATIC, "zombie/core/random/Rand", "NextBool", "(I)Z") == 1
                        && jumpOk
                        && countExactCalls(vDmg, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0);

        ClassNode vBdCls = classNodeFromJar(jar, bd);
        MethodNode vUpd = declaredMethod(vBdCls, "Update", "()V");
        int godModAt = -1;
        int entryAt = -1;
        int dmgAt = -1;
        boolean entrySeqOk = false;
        boolean loopSeqOk = false;
        for (AbstractInsnNode in : vUpd.instructions) {
            int at = vUpd.instructions.indexOf(in);
            if (isCall(in, Opcodes.INVOKEVIRTUAL, gc, "isGodMod", "()Z")) {
                godModAt = at;
            } else if (isCall(in, Opcodes.INVOKEVIRTUAL, bd, "getNumPartsBleeding", "()I")) {
                entryAt = at;
                AbstractInsnNode load0 = prevReal(in);
                AbstractInsnNode c2 = nextReal(in);
                AbstractInsnNode mul = c2 == null ? null : nextReal(c2);
                entrySeqOk = load0 instanceof VarInsnNode v0 && v0.getOpcode() == Opcodes.ALOAD && v0.var == 0
                        && c2 != null && c2.getOpcode() == Opcodes.ICONST_2
                        && mul != null && mul.getOpcode() == Opcodes.IMUL;
            } else if (isCall(in, Opcodes.INVOKEVIRTUAL, bp, "DamageUpdate", "()V")) {
                dmgAt = at;
                AbstractInsnNode inc = nextReal(in);
                AbstractInsnNode go = inc == null ? null : nextReal(inc);
                AbstractInsnNode load0 = go == null ? null : nextReal(go);
                AbstractInsnNode calc = load0 == null ? null : nextReal(load0);
                loopSeqOk = inc instanceof IincInsnNode ii && ii.incr == 1
                        && go != null && go.getOpcode() == Opcodes.GOTO
                        && load0 instanceof VarInsnNode v0 && v0.getOpcode() == Opcodes.ALOAD && v0.var == 0
                        && isCall(calc, Opcodes.INVOKEVIRTUAL, bd, "calculateOverallHealth", "()V");
            }
        }
        List<String> dmgCallers = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, bp, "DamageUpdate", "()V");
        failed += check("W123 存在理由：原版 BodyDamage.Update()V 恰 1 個 isGodMod、1 個 getNumPartsBleeding（全 class 也恰 1 個，順序 "
                        + "ALOAD 0 → getNumPartsBleeding → ICONST_2 → IMUL，位在 isGodMod 之後、DamageUpdate 迴圈之前）、1 個 BodyPart.DamageUpdate "
                        + "與 1 個 calculateOverallHealth（順序 DamageUpdate → IINC → GOTO → ALOAD 0 → calculateOverallHealth），內 0 個 syncVisuals；"
                        + "全 jar 呼叫 BodyPart.DamageUpdate 的只有 BodyDamage.Update" + dmgCallers,
                countExactCalls(vUpd, Opcodes.INVOKEVIRTUAL, gc, "isGodMod", "()Z") == 1
                        && countExactCalls(vUpd, Opcodes.INVOKEVIRTUAL, bd, "getNumPartsBleeding", "()I") == 1
                        && classWideCalls(vBdCls, Opcodes.INVOKEVIRTUAL, bd, "getNumPartsBleeding", "()I") == 1
                        && entrySeqOk
                        && godModAt >= 0 && entryAt > godModAt && dmgAt > entryAt
                        && countExactCalls(vUpd, Opcodes.INVOKEVIRTUAL, bp, "DamageUpdate", "()V") == 1
                        && countExactCalls(vUpd, Opcodes.INVOKEVIRTUAL, bd, "calculateOverallHealth", "()V") == 1
                        && loopSeqOk
                        && countExactCalls(vUpd, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0
                        && dmgCallers.equals(List.of(bd + ".Update()V")));

        failed += shaLocks(jar, "W123", BLEED_BLOOD_LOCKED);

        String addFrom = "INVOKEVIRTUAL " + gc + ".addBlood " + addDesc;
        String addTo = "INVOKESTATIC " + helper + ".addBlood (L" + gc + ";" + addDesc.substring(1);
        String vDmgText = methodText(vDmg);
        String entryFrom = "INVOKEVIRTUAL " + bd + ".getNumPartsBleeding ()I";
        String entryTo = "INVOKESTATIC " + helper + ".getNumPartsBleeding (L" + bd + ";)I";
        String calcFrom = "INVOKEVIRTUAL " + bd + ".calculateOverallHealth ()V";
        String calcTo = "INVOKESTATIC " + helper + ".calculateOverallHealth (L" + bd + ";)V";
        String vUpdText = methodText(vUpd);
        ClassNode pBdCls = classNode(distJava, bd);
        failed += check("W123 手術後：DamageUpdate 只換 addBlood、Update 只換 getNumPartsBleeding 與 calculateOverallHealth，其餘指令與 frames 不變，"
                        + "兩 class 其餘方法不變；整個 BodyDamage class 裡 BleedBloodSync.getNumPartsBleeding 與 calculateOverallHealth 各恰 1 個",
                vDmgText.split(java.util.regex.Pattern.quote(addFrom), -1).length == 2
                        && methodText(method(distJava, bp, "DamageUpdate", "()V")).equals(vDmgText.replace(addFrom, addTo))
                        && otherMethodsSame(jar, distJava, bp, "DamageUpdate", "()V")
                        && vUpdText.split(java.util.regex.Pattern.quote(entryFrom), -1).length == 2
                        && vUpdText.split(java.util.regex.Pattern.quote(calcFrom), -1).length == 2
                        && methodText(method(distJava, bd, "Update", "()V")).equals(
                                vUpdText.replace(entryFrom, entryTo).replace(calcFrom, calcTo))
                        && otherMethodsSame(jar, distJava, bd, "Update", "()V")
                        && classWideCalls(pBdCls, Opcodes.INVOKESTATIC, helper, "getNumPartsBleeding", "(L" + bd + ";)I") == 1
                        && classWideCalls(pBdCls, Opcodes.INVOKESTATIC, helper, "calculateOverallHealth", "(L" + bd + ";)V") == 1);

        ClassNode bbs = classNode(distJava, helper);
        String bbsBad = logHandlerViolations(bbs);
        MethodNode bbsEntry = declaredMethod(bbs, "getNumPartsBleeding", "(L" + bd + ";)I");
        MethodNode bbsAdd = declaredMethod(bbs, "addBlood", "(L" + gc + ";" + addDesc.substring(1));
        MethodNode bbsArm = declaredMethod(bbs, "arm", "(L" + gc + ";)V");
        MethodNode bbsCalc = declaredMethod(bbs, "calculateOverallHealth", "(L" + bd + ";)V");
        MethodNode bbsReq = declaredMethod(bbs, "request", "(L" + player + ";)V");
        MethodNode bbsLogAnom = declaredMethod(bbs, "logAnomaly", "(Ljava/lang/String;J)V");
        String armText = bbsArm == null ? "" : methodText(bbsArm);
        String logAnomText = bbsLogAnom == null ? "" : methodText(bbsLogAnom);
        int rateAt = -1;
        int syncAt = -1;
        if (bbsReq != null) {
            for (AbstractInsnNode in : bbsReq.instructions) {
                int at = bbsReq.instructions.indexOf(in);
                if (isCall(in, Opcodes.INVOKESTATIC, "zombie/mdc/FallDirtSync", "allowRate", "(J)Z")) {
                    rateAt = at;
                } else if (isCall(in, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V")) {
                    syncAt = at;
                }
            }
        }
        failed += check("W123 helper 契約：catch 只有 RuntimeException／LinkageError、每個 DebugLog.log 都在含這兩種的 try 內；"
                        + "getNumPartsBleeding 沒有 try，恰為 ACONST_NULL → PUTSTATIC pending → ALOAD 0 → 原版 getNumPartsBleeding → IRETURN；"
                        + "addBlood 沒有 try、恰 1 次原版 addBlood、0 個 syncVisuals；"
                        + "arm 有 INSTANCEOF IsoAnimal、GETFIELD onlineId、寫 pending、0 個 syncVisuals；"
                        + "calculateOverallHealth 沒有 try，順序 GETSTATIC pending → ACONST_NULL／PUTSTATIC pending（清除）→ 原版呼叫 → request；"
                        + "request 恰 1 次 FallDirtSync.allowRate(J)Z 且在唯一的、位於 try 內的 syncVisuals 之前，catch 呼叫 logAnomaly；"
                        + "logAnomaly 以 anomalyLogged 放行首次 anomaly、其後經 lineDue 共用閘" + bbsBad,
                bbsBad.isEmpty()
                        && bleedEntryFlow(bbsEntry, helper, bd, player)
                        && bbsAdd != null && bbsAdd.tryCatchBlocks.isEmpty()
                        && countExactCalls(bbsAdd, Opcodes.INVOKEVIRTUAL, gc, "addBlood", addDesc) == 1
                        && countCalls(bbsAdd, helper, "addBlood") == 0
                        && countExactCalls(bbsAdd, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0
                        && countCalls(bbsAdd, helper, "request") == 0
                        && bbsArm != null && armText.contains("INSTANCEOF zombie/characters/animals/IsoAnimal")
                        && armText.contains("GETFIELD " + player + ".onlineId")
                        && armText.contains("PUTSTATIC " + helper + ".pending : L" + player + ";")
                        && countExactCalls(bbsArm, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 0
                        && countCalls(bbsArm, helper, "request") == 0
                        && bleedFlushFlow(bbsCalc, helper, bd, player)
                        && bbsReq != null
                        && countExactCalls(bbsReq, Opcodes.INVOKESTATIC, "zombie/mdc/FallDirtSync", "allowRate", "(J)Z") == 1
                        && countExactCalls(bbsReq, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 1
                        && callsInTry(bbsReq, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V") == 1
                        && countExactCalls(bbsReq, Opcodes.INVOKESTATIC, helper, "logAnomaly", "(Ljava/lang/String;J)V") == 1
                        && rateAt >= 0 && rateAt < syncAt
                        && bbsLogAnom != null
                        && logAnomText.contains("GETSTATIC " + helper + ".anomalyLogged : Z")
                        && logAnomText.contains("PUTSTATIC " + helper + ".anomalyLogged : Z")
                        && countExactCalls(bbsLogAnom, Opcodes.INVOKESTATIC, helper, "lineDue", "(J)Z") == 1
                        && countExactCalls(bbsLogAnom, Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V") == 1);

        // 入口清除負對照：拿掉清除、把 ACONST_NULL 換成別的值（保留數量與位置），兩種突變各自讓 bleedEntryFlow 變紅
        MethodNode entryNoClear = declaredMethod(classNode(distJava, helper), "getNumPartsBleeding", "(L" + bd + ";)I");
        boolean entryNoClearMutated = bleedEntryFlow(entryNoClear, helper, bd, player);
        if (entryNoClearMutated) {
            AbstractInsnNode putPending = null;
            for (AbstractInsnNode in : entryNoClear.instructions) {
                if (isField(in, Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")) {
                    putPending = in;
                }
            }
            AbstractInsnNode pushNull = putPending == null ? null : prevReal(putPending);
            if (putPending != null && pushNull != null && pushNull.getOpcode() == Opcodes.ACONST_NULL) {
                entryNoClear.instructions.remove(pushNull);
                entryNoClear.instructions.remove(putPending);
            } else {
                entryNoClearMutated = false;
            }
        }
        failed += check("W123 getNumPartsBleeding 入口負對照（1/2）：拿掉入口清除會紅",
                entryNoClearMutated && !bleedEntryFlow(entryNoClear, helper, bd, player));

        MethodNode entryNonNull = declaredMethod(classNode(distJava, helper), "getNumPartsBleeding", "(L" + bd + ";)I");
        boolean entryNonNullMutated = bleedEntryFlow(entryNonNull, helper, bd, player);
        if (entryNonNullMutated) {
            AbstractInsnNode putPending = null;
            for (AbstractInsnNode in : entryNonNull.instructions) {
                if (isField(in, Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")) {
                    putPending = in;
                }
            }
            AbstractInsnNode pushNull = putPending == null ? null : prevReal(putPending);
            if (putPending != null && pushNull != null && pushNull.getOpcode() == Opcodes.ACONST_NULL) {
                entryNonNull.instructions.set(pushNull, new FieldInsnNode(Opcodes.GETSTATIC, helper, "pending", "L" + player + ";"));
            } else {
                entryNonNullMutated = false;
            }
        }
        failed += check("W123 getNumPartsBleeding 入口負對照（2/2）：把 ACONST_NULL 換成非 null 值（保留指令數與 PUTSTATIC 位置）會紅",
                entryNonNullMutated && !bleedEntryFlow(entryNonNull, helper, bd, player));

        // calculateOverallHealth 順序與清零負對照：每一種突變單獨驗證會讓 bleedFlushFlow 變紅
        MethodNode clearAfterOrig = declaredMethod(classNode(distJava, helper), "calculateOverallHealth", "(L" + bd + ";)V");
        boolean clearAfterMutated = bleedFlushFlow(clearAfterOrig, helper, bd, player);
        if (clearAfterMutated) {
            AbstractInsnNode origCall = null;
            AbstractInsnNode putPending = null;
            for (AbstractInsnNode in : clearAfterOrig.instructions) {
                if (isCall(in, Opcodes.INVOKEVIRTUAL, bd, "calculateOverallHealth", "()V")) {
                    origCall = in;
                } else if (isField(in, Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")) {
                    putPending = in;
                }
            }
            AbstractInsnNode pushNull = putPending == null ? null : prevReal(putPending);
            if (origCall != null && putPending != null && pushNull != null && pushNull.getOpcode() == Opcodes.ACONST_NULL) {
                clearAfterOrig.instructions.remove(pushNull);
                clearAfterOrig.instructions.remove(putPending);
                clearAfterOrig.instructions.insert(origCall, pushNull);
                clearAfterOrig.instructions.insert(pushNull, putPending);
            } else {
                clearAfterMutated = false;
            }
        }
        failed += check("W123 calculateOverallHealth 順序負對照（1/4）：把清除搬到原版呼叫之後會紅",
                clearAfterMutated && !bleedFlushFlow(clearAfterOrig, helper, bd, player));

        MethodNode reqBeforeOrig = declaredMethod(classNode(distJava, helper), "calculateOverallHealth", "(L" + bd + ";)V");
        boolean reqBeforeMutated = bleedFlushFlow(reqBeforeOrig, helper, bd, player);
        if (reqBeforeMutated) {
            AbstractInsnNode origCall = null;
            AbstractInsnNode reqCall = null;
            for (AbstractInsnNode in : reqBeforeOrig.instructions) {
                if (isCall(in, Opcodes.INVOKEVIRTUAL, bd, "calculateOverallHealth", "()V")) {
                    origCall = in;
                } else if (isCall(in, Opcodes.INVOKESTATIC, helper, "request", "(L" + player + ";)V")) {
                    reqCall = in;
                }
            }
            if (origCall != null && reqCall != null) {
                reqBeforeOrig.instructions.remove(reqCall);
                reqBeforeOrig.instructions.insertBefore(origCall, reqCall);
            } else {
                reqBeforeMutated = false;
            }
        }
        failed += check("W123 calculateOverallHealth 順序負對照（2/4）：把 request 搬到原版呼叫之前會紅",
                reqBeforeMutated && !bleedFlushFlow(reqBeforeOrig, helper, bd, player));

        MethodNode flushNonNull = declaredMethod(classNode(distJava, helper), "calculateOverallHealth", "(L" + bd + ";)V");
        boolean flushNonNullMutated = bleedFlushFlow(flushNonNull, helper, bd, player);
        if (flushNonNullMutated) {
            AbstractInsnNode putPending = null;
            for (AbstractInsnNode in : flushNonNull.instructions) {
                if (isField(in, Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")) {
                    putPending = in;
                }
            }
            AbstractInsnNode pushNull = putPending == null ? null : prevReal(putPending);
            if (putPending != null && pushNull != null && pushNull.getOpcode() == Opcodes.ACONST_NULL) {
                flushNonNull.instructions.set(pushNull, new VarInsnNode(Opcodes.ALOAD, 1));
            } else {
                flushNonNullMutated = false;
            }
        }
        failed += check("W123 calculateOverallHealth 順序負對照（3/4）：把清記號的 ACONST_NULL 換成非 null 值（保留指令數與 PUTSTATIC 位置）會紅",
                flushNonNullMutated && !bleedFlushFlow(flushNonNull, helper, bd, player));

        MethodNode noClear = declaredMethod(classNode(distJava, helper), "calculateOverallHealth", "(L" + bd + ";)V");
        boolean noClearMutated = bleedFlushFlow(noClear, helper, bd, player);
        if (noClearMutated) {
            AbstractInsnNode putPending = null;
            for (AbstractInsnNode in : noClear.instructions) {
                if (isField(in, Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")) {
                    putPending = in;
                }
            }
            if (putPending != null) {
                noClear.instructions.remove(putPending);
            } else {
                noClearMutated = false;
            }
        }
        failed += check("W123 calculateOverallHealth 順序負對照（4/4）：拿掉清記號的 PUTSTATIC 會紅",
                noClearMutated && !bleedFlushFlow(noClear, helper, bd, player));

        ClassNode bbsWide = classNode(distJava, helper);
        ClassNode bbsBare = classNode(distJava, helper);
        MethodNode wideLog = declaredMethod(bbsWide, "logAnomaly", "(Ljava/lang/String;J)V");
        MethodNode bareAnnounce = declaredMethod(bbsBare, "announce", "()V");
        boolean bbsMutable = wideLog != null && !wideLog.tryCatchBlocks.isEmpty()
                && bareAnnounce != null && !bareAnnounce.tryCatchBlocks.isEmpty();
        if (bbsMutable) {
            wideLog.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            bareAnnounce.tryCatchBlocks.clear();
        }
        failed += check("W123 例外型別鎖負對照：logAnomaly 的 catch 放寬成 Throwable、announce 的 log 拿掉 try 都會紅",
                bbsMutable && !logHandlerViolations(bbsWide).isEmpty() && !logHandlerViolations(bbsBare).isEmpty());
        return failed;
    }

    /**
     * W123 getNumPartsBleeding 入口清除：沒有 try，實際指令恰為 5 條：
     * {@code ACONST_NULL → PUTSTATIC pending → ALOAD 0 → INVOKEVIRTUAL BodyDamage.getNumPartsBleeding()I → IRETURN}。
     */
    static boolean bleedEntryFlow(MethodNode m, String helper, String bd, String player) {
        if (m == null || !m.tryCatchBlocks.isEmpty()) {
            return false;
        }
        List<AbstractInsnNode> real = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() >= 0) {
                real.add(in);
            }
        }
        return real.size() == 5
                && real.get(0).getOpcode() == Opcodes.ACONST_NULL
                && isField(real.get(1), Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")
                && real.get(2) instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 0
                && isCall(real.get(3), Opcodes.INVOKEVIRTUAL, bd, "getNumPartsBleeding", "()I")
                && real.get(4).getOpcode() == Opcodes.IRETURN;
    }

    /**
     * W123 calculateOverallHealth：沒有 try，順序為 GETSTATIC pending → ACONST_NULL／PUTSTATIC pending（清除）
     * → 原版 calculateOverallHealth → request，本身不直接呼叫 syncVisuals。
     */
    static boolean bleedFlushFlow(MethodNode m, String helper, String bd, String player) {
        if (m == null || !m.tryCatchBlocks.isEmpty()) {
            return false;
        }
        List<AbstractInsnNode> real = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() >= 0) {
                real.add(in);
            }
        }
        int getCount = 0;
        int clearCount = 0;
        int origCount = 0;
        int reqCount = 0;
        int getAt = -1;
        int clearAt = -1;
        int origAt = -1;
        int reqAt = -1;
        for (int i = 0; i < real.size(); i++) {
            AbstractInsnNode in = real.get(i);
            if (isField(in, Opcodes.GETSTATIC, helper, "pending", "L" + player + ";")) {
                getCount++;
                getAt = i;
            } else if (isField(in, Opcodes.PUTSTATIC, helper, "pending", "L" + player + ";")) {
                clearCount++;
                if (i > 0 && real.get(i - 1).getOpcode() == Opcodes.ACONST_NULL) {
                    clearAt = i;
                }
            } else if (isCall(in, Opcodes.INVOKEVIRTUAL, bd, "calculateOverallHealth", "()V")) {
                origCount++;
                origAt = i;
            } else if (isCall(in, Opcodes.INVOKESTATIC, helper, "request", "(L" + player + ";)V")) {
                reqCount++;
                reqAt = i;
            } else if (isCall(in, Opcodes.INVOKEVIRTUAL, player, "syncVisuals", "()V")) {
                return false;
            }
        }
        return getCount == 1 && clearCount == 1 && origCount == 1 && reqCount == 1
                && getAt >= 0 && clearAt > getAt
                && origAt > clearAt && reqAt > origAt;
    }

    /** W96：helper 依賴的原版本體（取樣器的取樣、重設與車輛判斷；AntiCheatSpeed 先 resetMovable 再比速度；登入時間；原版踢人）。 */
    static final String[][] TELEPORT_WATCH_LOCKED = {
            {"zombie/characters/NetworkCharacterAI$SpeedChecker", "set", "(FFZLzombie/vehicles/BaseVehicle;)V",
                    "a0e3825c3b82dce5de4ba4d55d03a7898d071964a18209481e32ec979580ecae"},
            {"zombie/characters/NetworkCharacterAI$SpeedChecker", "reset", "()V", "c6b5f922b877407883587366df472669aecf94653b66000c198825d23f07241d"},
            {"zombie/characters/NetworkCharacterAI$SpeedChecker", "isVehicle", "()Z", "dc8c235a6ffc7c6ba383fe669ea329375232dd0d3d21a8d972986c3968221eb5"},
            {"zombie/characters/NetworkCharacterAI", "resetSpeedLimiter", "()V", "2d6e85cd681b0799bdfe9605ac65eaf449bfc8d3266dd7642e2b89232666db12"},
            {"zombie/network/anticheats/AntiCheatSpeed", "validate",
                    "(Lzombie/core/raknet/UdpConnection;Lzombie/network/packets/INetworkPacket;)Lzombie/network/anticheats/Result;",
                    "0c9c62d23d807a5ed556e43fa0a7dba2d764d5ffd202dec0cffde9fb7462c7b8"},
            {"zombie/network/packets/character/PlayerPacket", "resetMovable", "()V", "762956aa378fe8666434b3e33c5cf5f4c25a08cb54545410dd5aecabaec1a7ce"},
            {"zombie/core/raknet/UdpConnection", "setFullyConnected", "()V", "7c44a6e8c5deefcf3c15aebf27240662b3bd241569ead2197d38dc8c655122f2"},
            {"zombie/network/anticheats/AntiCheat", "doKickUser", "(Lzombie/core/raknet/UdpConnection;Ljava/lang/String;Ljava/lang/String;)V",
                    "f6fdffd5675beaa3f93291b40caa7f9e8136498232d5d1cd86c9841a775f367f"},
    };

    /**
     * W96 步行瞬移觀測與踢人（docs/patches.md 2de）：存在理由（取樣器只有步行與車輛兩個呼叫點、伺服器傳送只有 sendTeleport 重設玩家的取樣器、
     * 登入時間只有建構子與 setFullyConnected 寫）、原版本體 SHA 鎖、兩個掛點的同形手術、helper 契約（原版 set／resetSpeedLimiter 在 try 外、
     * 例外型別、每個 log 都在 try 內）。任一前提變紅＝先重新核對判斷，不改斷言。
     */
    static int checkTeleportWatch(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String sc = "zombie/characters/NetworkCharacterAI$SpeedChecker";
        String setDesc = "(FFZLzombie/vehicles/BaseVehicle;)V";
        String pp = "zombie/network/packets/character/PlayerPacket";
        String gs = "zombie/network/GameServer";
        String npa = "zombie/characters/NetworkPlayerAI";
        String helper = "zombie/mdc/TeleportWatch";
        String tpDesc = "(Lzombie/characters/IsoPlayer;FFF)V";
        failed += check("W96 存在理由：全 jar 呼叫 SpeedChecker.set 的只有 PlayerPacket.resetMovable 與 VehiclePhysicsPacket.resetMovable（多了＝新的取樣來源要重估）",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, sc, "set", setDesc).equals(List.of(
                        pp + ".resetMovable()V", "zombie/network/packets/vehicle/VehiclePhysicsPacket.resetMovable()V")));
        failed += check("W96 存在理由：全 jar 對 NetworkPlayerAI.resetSpeedLimiter 的呼叫只有 GameServer.sendTeleport（伺服器傳送都經過它）",
                jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, npa, "resetSpeedLimiter", "()V").equals(List.of(gs + ".sendTeleport" + tpDesc)));
        List<String> stamp = jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, "zombie/core/raknet/UdpConnection", "setConnectionTimestamp", "(J)V");
        failed += check("W96 存在理由：全 jar 呼叫 UdpConnection.setConnectionTimestamp 的只有建構子與 setFullyConnected（login＝connectionTimestamp−15000）" + stamp,
                stamp.size() == 2 && stamp.contains("zombie/core/raknet/UdpConnection.setFullyConnected()V")
                        && stamp.stream().filter(s -> s.startsWith("zombie/core/raknet/UdpConnection.<init>")).count() == 1);
        for (String sub : new String[]{pp + "Reliable", pp + "Unreliable"}) {
            failed += check("W96 存在理由：" + sub.substring(sub.lastIndexOf('/') + 1) + " 沒有覆寫 resetMovable（兩種步行封包都走 PlayerPacket 的掛點）",
                    declaredMethod(classNodeFromJar(jar, sub), "resetMovable", "()V") == null);
        }
        String acs = "zombie/network/anticheats/AntiCheatSpeed";
        String validateDesc = "(Lzombie/core/raknet/UdpConnection;Lzombie/network/packets/INetworkPacket;)Lzombie/network/anticheats/Result;";
        failed += check("W96 存在理由：全 jar 呼叫 resetMovable 的只有 AntiCheatSpeed.validate（begin 掛在它頭部，記下的連線就是送出這包的連線）",
                jarWideCallers(jar, Opcodes.INVOKEINTERFACE, "zombie/network/packets/INetworkPacket", "resetMovable", "()V").equals(List.of(acs + ".validate" + validateDesc)));
        for (String owner : new String[]{pp, pp + "Reliable", pp + "Unreliable"}) {
            failed += check("W96 存在理由：沒有人以具體型別 " + owner.substring(owner.lastIndexOf('/') + 1) + " 直接呼叫 resetMovable（那種呼叫不經過 begin）",
                    jarWideCallers(jar, Opcodes.INVOKEVIRTUAL, owner, "resetMovable", "()V").isEmpty());
        }
        failed += shaLocks(jar, "W96", TELEPORT_WATCH_LOCKED);

        MethodNode vReset = methodFromJar(jar, pp, "resetMovable", "()V");
        MethodNode pReset = method(distJava, pp, "resetMovable", "()V");
        String fromSet = "INVOKEVIRTUAL " + sc + ".set " + setDesc;
        String toSet = "INVOKESTATIC " + helper + ".set (L" + sc + ";FFZLzombie/vehicles/BaseVehicle;)V";
        failed += check("W96 手術後：resetMovable 唯一的 SpeedChecker.set 同形改道 TeleportWatch.set，其餘指令不變；PlayerPacket 其他方法不變",
                methodText(vReset).split(java.util.regex.Pattern.quote(fromSet), -1).length == 2
                        && methodText(pReset).equals(methodText(vReset).replace(fromSet, toSet))
                        && otherMethodsSame(jar, distJava, pp, "resetMovable", "()V"));
        String beginDesc = "(Lzombie/core/raknet/UdpConnection;Lzombie/network/packets/INetworkPacket;)V";
        MethodNode pValidate = method(distJava, acs, "validate", validateDesc);
        failed += check("W96 手術後：AntiCheatSpeed.validate 頭部 aload_1／aload_2→TeleportWatch.begin，其餘指令不變；AntiCheatSpeed 其他方法不變",
                headCallSlotsOk(pValidate, helper, "begin", beginDesc, 1, 2)
                        && methodText(pValidate).equals("    ALOAD 1\n    ALOAD 2\n    INVOKESTATIC " + helper + ".begin " + beginDesc + "\n"
                        + methodText(methodFromJar(jar, acs, "validate", validateDesc)))
                        && otherMethodsSame(jar, distJava, acs, "validate", validateDesc));
        String fromReset = "INVOKEVIRTUAL " + npa + ".resetSpeedLimiter ()V";
        String toReset = "INVOKESTATIC " + helper + ".resetSpeedLimiter (L" + npa + ";)V";
        String vTp = methodText(methodFromJar(jar, gs, "sendTeleport", tpDesc));
        failed += check("W96 手術後：sendTeleport 唯一的 resetSpeedLimiter 同形改道 TeleportWatch.resetSpeedLimiter，其餘指令不變",
                vTp.split(java.util.regex.Pattern.quote(fromReset), -1).length == 2
                        && methodText(method(distJava, gs, "sendTeleport", tpDesc)).equals(vTp.replace(fromReset, toReset)));

        ClassNode h = classNode(distJava, helper);
        MethodNode hSet = declaredMethod(h, "set", "(L" + sc + ";FFZLzombie/vehicles/BaseVehicle;)V");
        MethodNode hReset = declaredMethod(h, "resetSpeedLimiter", "(L" + npa + ";)V");
        failed += check("W96 helper 契約：set 的三條路徑各呼叫原版 SpeedChecker.set 一次（off、反射不成立、正常）且都不在 try 內；"
                        + "resetSpeedLimiter 呼叫原版恰一次、不在 try 內；全 class 只有 judge 呼叫 AntiCheat.doKickUser 兩次（自己的跳動、foreign 的送出者）",
                hSet != null && countExactCalls(hSet, Opcodes.INVOKEVIRTUAL, sc, "set", setDesc) == 3
                        && callsInTry(hSet, Opcodes.INVOKEVIRTUAL, sc, "set", setDesc) == 0
                        && hReset != null && countExactCalls(hReset, Opcodes.INVOKEVIRTUAL, npa, "resetSpeedLimiter", "()V") == 1
                        && callsInTry(hReset, Opcodes.INVOKEVIRTUAL, npa, "resetSpeedLimiter", "()V") == 0
                        && classWideCalls(h, Opcodes.INVOKESTATIC, "zombie/network/anticheats/AntiCheat", "doKickUser",
                                "(Lzombie/core/raknet/UdpConnection;Ljava/lang/String;Ljava/lang/String;)V") == 2);
        String bad = teleportHandlerViolations(h);
        failed += check("W96 helper 契約：catch 只有 RuntimeException／LinkageError／ReflectiveOperationException／NumberFormatException（沒有 Throwable、Error、catch-all），"
                + "每個 DebugLog.log 都在含 RuntimeException＋LinkageError 的 try 內" + bad, bad.isEmpty());
        ClassNode widened = classNode(distJava, helper);
        ClassNode unguarded = classNode(distJava, helper);
        MethodNode wSet = declaredMethod(widened, "set", "(L" + sc + ";FFZLzombie/vehicles/BaseVehicle;)V");
        MethodNode uBeat = declaredMethod(unguarded, "beat", "(J)V");
        boolean mutable = wSet != null && !wSet.tryCatchBlocks.isEmpty() && uBeat != null && !uBeat.tryCatchBlocks.isEmpty();
        if (mutable) {
            wSet.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            uBeat.tryCatchBlocks.clear();
        }
        failed += check("W96 例外型別鎖負對照：set 的 catch 放寬成 Throwable、beat 的 log 拿掉 try 都會紅",
                mutable && !teleportHandlerViolations(widened).isEmpty() && !teleportHandlerViolations(unguarded).isEmpty());
        return failed;
    }

    /**
     * W96 例外型別：診斷碼只吞 RuntimeException／LinkageError（反射讀欄位另加 ReflectiveOperationException，解析旗標用
     * NumberFormatException），Error 照常外拋；每個 DebugLog.log 都在含 RuntimeException＋LinkageError 的 try 內。回傳違規描述（空字串＝通過）。
     */
    static String teleportHandlerViolations(ClassNode cn) {
        Set<String> allowed = Set.of("java/lang/RuntimeException", "java/lang/LinkageError", "java/lang/ReflectiveOperationException",
                "java/lang/NumberFormatException");
        StringBuilder bad = new StringBuilder();
        for (MethodNode m : cn.methods) {
            for (TryCatchBlockNode t : m.tryCatchBlocks) {
                if (!allowed.contains(t.type)) {
                    bad.append(' ').append(m.name).append(" catch=").append(t.type);
                }
            }
            for (AbstractInsnNode in : m.instructions) {
                if (isCall(in, Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V")) {
                    int at = m.instructions.indexOf(in);
                    Set<String> types = new java.util.TreeSet<>();
                    for (TryCatchBlockNode t : m.tryCatchBlocks) {
                        if (m.instructions.indexOf(t.start) <= at && at < m.instructions.indexOf(t.end)) {
                            types.add(String.valueOf(t.type));
                        }
                    }
                    if (!types.contains("java/lang/RuntimeException") || !types.contains("java/lang/LinkageError")) {
                        bad.append(' ').append(m.name).append(" log handlers=").append(types);
                    }
                }
            }
        }
        return bad.toString();
    }

    /** W99：helper 判讀依據的原版方法（授權交接、送出條件、收申請）。 */
    static final String[][] UNSEATED_VEHICLE_LOCKED = {
            {"zombie/network/packets/vehicle/VehicleCollidePacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V", "66f6feb3abb4ebebebb7db9d800f0f1b94d45aa02745d0f5f113cfe42b1cb7fd"},
            {"zombie/vehicles/BaseVehicle", "authorizationServerCollide", "(SZ)V",
                    "9dd8ec63c2e7698fbad4d3b33af1517747fda3f45d2da270425479eb7eae833d"},
            {"zombie/core/physics/WorldSimulation", "updateInternal", "()V",
                    "548ecf4742eb7f63594ae66996bc2e47dd591ffbe8549c5cae34691ee9c64b12"},
            {"zombie/network/packets/vehicle/VehiclePhysicsPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "b2f68fa0b6c2917d164b67d7c7f2d6f7eda8e6d845a0281ffb5781590f8eb67f"},
            {"zombie/vehicles/BaseVehicle", "hasAuthorization", "(Lzombie/core/raknet/UdpConnection;)Z",
                    "a44e5e352cf853f5bcf3a60c6e2bca4a1c0b1167fac864de59ba46adcae85587"},
    };

    /** W97：helper 照抄原版 authClient 的 bannedip 查詢、沿用 LoginPacket 對封鎖結果的處理、Relay 判斷同 BanSystem。 */
    static final String[][] STEAM_IP_BAN_LOCKED = {
            {"zombie/network/ServerWorldDatabase", "authClient",
                    "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JI)Lzombie/network/ServerWorldDatabase$LogonResult;",
                    "563a966351e8fdcd348351f323a58d8c2d2563f209b5267341a627f94edf928d"},
            {"zombie/network/packets/connection/LoginPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "afdf18318f89d24b3cb4c1eb26bf496dfc4360798a0c8bfe2f1e98a544252b7e"},
            {"zombie/network/packets/connection/GoogleAuthKeyPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "8dd8c7521e3a647461a4b7002cca58a7cd37b4165654681dd94fd6093b450f88"},
            {"zombie/network/BanSystem", "isIpUsedBySteamRelayConnection", "(Ljava/lang/String;)Z",
                    "267464e92c0d3f37d0a152d996a1671aa4787adbd887177d94aae11bf637b291"},
    };

    /**
     * W97 Steam 模式也擋 bannedip（docs/patches.md 2df）：存在理由（原版 authClient 的 bannedip 查詢在 isSteamModeEnabled 為真時跳過）、
     * 原版本體 SHA 鎖、helper 用同一句 SQL、W23 gate 先判 W97 再委派原版。
     */
    static int checkSteamIpBan(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String swdb = "zombie/network/ServerWorldDatabase";
        String authDesc = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JI)L" + swdb + "$LogonResult;";
        String sql = "SELECT reason FROM bannedip WHERE ip = ?";
        MethodNode auth = methodFromJar(jar, swdb, "authClient", authDesc);
        MethodInsnNode firstSteam = null;
        LdcInsnNode query = null;
        for (AbstractInsnNode in : auth.instructions) {
            if (firstSteam == null && in instanceof MethodInsnNode mi
                    && isCall(mi, Opcodes.INVOKESTATIC, "zombie/core/znet/SteamUtils", "isSteamModeEnabled", "()Z")) {
                firstSteam = mi;
            } else if (in instanceof LdcInsnNode ldc && sql.equals(ldc.cst)) {
                query = ldc;
            }
        }
        boolean guarded = false;
        if (firstSteam != null && query != null && nextReal(firstSteam) instanceof JumpInsnNode j && j.getOpcode() == Opcodes.IFNE) {
            int q = auth.instructions.indexOf(query);
            guarded = auth.instructions.indexOf(firstSteam) < q && q < auth.instructions.indexOf(j.label);
        }
        failed += check("W97 存在理由：原版 authClient 第一個 isSteamModeEnabled 接 ifne，跳過「" + sql + "」（Steam 模式不查 IP；官方改成也查就撤刀）",
                guarded);
        failed += shaLocks(jar, "W97", STEAM_IP_BAN_LOCKED);
        MethodNode reason = method(distJava, "zombie/network/MdcSteamIpBan", "bannedReason", "(L" + swdb + ";Ljava/lang/String;)Ljava/lang/String;");
        boolean sameSql = false;
        for (AbstractInsnNode in : reason.instructions) {
            sameSql |= in instanceof LdcInsnNode ldc && sql.equals(ldc.cst);
        }
        failed += check("W97 helper 用原版同一句 SQL", sameSql);
        MethodNode gate = method(distJava, "zombie/network/MdcAccountGate", "authClient", "(L" + swdb + ";" + authDesc.substring(1));
        String checkDesc = "(L" + swdb + ";Ljava/lang/String;Ljava/lang/String;J)L" + swdb + "$LogonResult;";
        failed += check("W97 W23 gate：先呼叫 MdcSteamIpBan.check 恰一次、在委派原版 authClient 之前",
                countExactCalls(gate, Opcodes.INVOKESTATIC, "zombie/network/MdcSteamIpBan", "check", checkDesc) == 1
                        && firstCallIndex(gate, Opcodes.INVOKESTATIC, "zombie/network/MdcSteamIpBan", "check", checkDesc)
                        < firstCallIndex(gate, Opcodes.INVOKEVIRTUAL, swdb, "authClient", authDesc));
        return failed;
    }

    /** W119：動物同步 sendToClients 的寫入者與更新鎖，改版轉紅須重估。 */
    static final String[][] ANIMAL_SYNC_LOCKED = {
            {"zombie/popman/animal/AnimalSynchronizationManager", "update", "()V",
                    "b213c42c91f470ca020b2a59473a560daba2f5cfb8942e6b0e7f55944404521d"},
            {"zombie/popman/animal/AnimalSynchronizationManager", "setSendToClients", "(Ljava/lang/Short;)V",
                    "a127100fe05a218669efa62a5bd42b82fa61d207965553e1f3c752e2941916d1"},
            {"zombie/popman/animal/AnimalSynchronizationManager", "setSendToClients", "(Ljava/util/HashSet;)V",
                    "9a043baeecb2e8aeb08ed3f583b7c029082000ed0d67ee2b7da9948da7966e07"},
    };

    /** W119 動物同步 sendToClients 寫入加鎖（docs/patches.md 2dz）。 */
    static int checkAnimalSyncLock(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String asmCls = "zombie/popman/animal/AnimalSynchronizationManager";
        String lockCls = "zombie/mdc/AnimalSyncLock";
        failed += shaLocks(jar, "W119", ANIMAL_SYNC_LOCKED);

        MethodNode vOne = methodFromJar(jar, asmCls, "setSendToClients", "(Ljava/lang/Short;)V");
        MethodNode pOne = method(distJava, asmCls, "setSendToClients", "(Ljava/lang/Short;)V");
        String addVanilla = "INVOKEVIRTUAL java/util/HashSet.add (Ljava/lang/Object;)Z";
        String addPatched = "INVOKESTATIC " + lockCls + ".add (Ljava/util/HashSet;Ljava/lang/Object;)Z";
        String wantOne = methodText(vOne).replace(addVanilla, addPatched);
        failed += check("W119 手術後：setSendToClients(Short) 恰 1 個 AnimalSyncLock.add、0 個 HashSet.add，其餘指令與 frames 不變",
                countExactCalls(pOne, Opcodes.INVOKESTATIC, lockCls, "add", "(Ljava/util/HashSet;Ljava/lang/Object;)Z") == 1
                        && countExactCalls(pOne, Opcodes.INVOKEVIRTUAL, "java/util/HashSet", "add", "(Ljava/lang/Object;)Z") == 0
                        && wantOne.equals(methodText(pOne)));
        failed += check("W119 負對照：原版 setSendToClients(Short) 跑手術後斷言必失敗",
                !wantOne.equals(methodText(vOne)));

        MethodNode vAll = methodFromJar(jar, asmCls, "setSendToClients", "(Ljava/util/HashSet;)V");
        MethodNode pAll = method(distJava, asmCls, "setSendToClients", "(Ljava/util/HashSet;)V");
        String addAllVanilla = "INVOKEVIRTUAL java/util/HashSet.addAll (Ljava/util/Collection;)Z";
        String addAllPatched = "INVOKESTATIC " + lockCls + ".addAll (Ljava/util/HashSet;Ljava/util/Collection;)Z";
        String wantAll = methodText(vAll).replace(addAllVanilla, addAllPatched);
        failed += check("W119 手術後：setSendToClients(HashSet) 恰 1 個 AnimalSyncLock.addAll、0 個 HashSet.addAll，其餘指令與 frames 不變",
                countExactCalls(pAll, Opcodes.INVOKESTATIC, lockCls, "addAll", "(Ljava/util/HashSet;Ljava/util/Collection;)Z") == 1
                        && countExactCalls(pAll, Opcodes.INVOKEVIRTUAL, "java/util/HashSet", "addAll", "(Ljava/util/Collection;)Z") == 0
                        && wantAll.equals(methodText(pAll)));
        failed += check("W119 負對照：原版 setSendToClients(HashSet) 跑手術後斷言必失敗",
                !wantAll.equals(methodText(vAll)));

        ClassNode hNode = classNode(distJava, lockCls);
        // add/addAll 裡的 synchronized (set) 會產生 type==null 的 monitorexit try-catch，不含 DebugLog.log；驗證後移除以便套用 logHandlerViolations
        boolean syncTryOnly = true;
        for (MethodNode m : hNode.methods) {
            if ("add".equals(m.name) || "addAll".equals(m.name)) {
                syncTryOnly &= !m.tryCatchBlocks.isEmpty()
                        && m.tryCatchBlocks.stream().allMatch(t -> t.type == null)
                        && countExactCalls(m, Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V") == 0;
                m.tryCatchBlocks.clear();
            } else {
                syncTryOnly &= m.tryCatchBlocks.stream().noneMatch(t -> t.type == null);
            }
        }
        String logViolations = logHandlerViolations(hNode);
        failed += check("W119 helper 契約：add/addAll 只有 synchronized 的 null handler（無 DebugLog.log）；DebugLog.log 在 try 內且 handler 恰為 RuntimeException＋LinkageError"
                + logViolations, syncTryOnly && logViolations.isEmpty());
        ClassNode widened = classNode(distJava, lockCls);
        ClassNode narrowed = classNode(distJava, lockCls);
        for (ClassNode c : List.of(widened, narrowed)) {
            for (MethodNode m : c.methods) {
                if ("add".equals(m.name) || "addAll".equals(m.name)) {
                    m.tryCatchBlocks.clear();
                }
            }
        }
        MethodNode wBeat = declaredMethod(widened, "maybeBeat", "(ZJJ[Ljava/lang/String;)V");
        MethodNode nBeat = declaredMethod(narrowed, "maybeBeat", "(ZJJ[Ljava/lang/String;)V");
        boolean mutable = wBeat != null && nBeat != null && wBeat.tryCatchBlocks.size() == 2 && nBeat.tryCatchBlocks.size() == 2;
        if (mutable) {
            wBeat.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            nBeat.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        }
        failed += check("W119 日誌 handler 型別鎖負對照：maybeBeat 放寬成 Throwable、收窄成只有 RuntimeException 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(narrowed).isEmpty());
        MethodNode pBeat = declaredMethod(hNode, "maybeBeat", "(ZJJ[Ljava/lang/String;)V");
        boolean beatLockFree = pBeat != null;
        if (beatLockFree) {
            for (AbstractInsnNode in : pBeat.instructions) {
                if (in instanceof FieldInsnNode fi && lockCls.equals(fi.owner)
                        && ("THREADS".equals(fi.name) || "threadCount".equals(fi.name)
                                || "calls".equals(fi.name) || "offThread".equals(fi.name)
                                || "announced".equals(fi.name) || "lastBeatNs".equals(fi.name))) {
                    beatLockFree = false;
                }
            }
        }
        failed += check("W119 helper 契約：maybeBeat 出鎖後不再讀取共用的計數或執行緒陣列", beatLockFree);
        return failed;
    }

    /** W118-2：相連畜牧區純函數與呼叫端原版本體 SHA 鎖，改版轉紅須重估。 */
    static final String[][] ZONE_NET_MEMO_LOCKED = {
            {"zombie/iso/areas/DesignationZoneAnimal", "getAllDZones",
                    "(Ljava/util/ArrayList;Lzombie/iso/areas/DesignationZoneAnimal;Lzombie/iso/areas/DesignationZoneAnimal;)Ljava/util/ArrayList;",
                    "d703ef0d0e61347b54d20b79defa3d3087d3468c96f6fefe7f42aad4b2c40d1e"},
            {"zombie/iso/areas/DesignationZoneAnimal", "getZone", "(III)Lzombie/iso/areas/DesignationZoneAnimal;",
                    "da14f57eb83c22145c6faf048771743cadd9edfc953dfc254b43b841abc24998"},
            {"zombie/iso/areas/DesignationZoneAnimal", "getFullZoneSize", "()I",
                    "67b98b3129ef2d3ed860d1d1e30f84c9679fb40fbe85baa609e1739f955d4381"},
            {"zombie/iso/areas/DesignationZoneAnimal", "getHutchsConnected", "()Ljava/util/ArrayList;",
                    "848bb94c6bd00f0df99fd5d5e9f79110d1c5dc0716b359e297983505d25e8faf"},
    };

    /** W118-2 相連畜牧區記憶化（docs/patches.md 2ea）。 */
    static int checkZoneNetMemo(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String dza = "zombie/iso/areas/DesignationZoneAnimal";
        String memo = "zombie/mdc/ZoneNetMemo";
        String probe = "zombie/mdc/AnimalAwayProbe";
        String allDesc = "(Ljava/util/ArrayList;L" + dza + ";L" + dza + ";)Ljava/util/ArrayList;";
        failed += shaLocks(jar, "W118-2", ZONE_NET_MEMO_LOCKED);

        String vCall = "INVOKESTATIC " + dza + ".getAllDZones " + allDesc;
        String pCall = "INVOKESTATIC " + memo + ".allDZones " + allDesc;
        MethodNode vSize = methodFromJar(jar, dza, "getFullZoneSize", "()I");
        MethodNode pSize = method(distJava, dza, "getFullZoneSize", "()I");
        String wantSize = methodText(vSize).replace(vCall, pCall);
        failed += check("W118-2 手術後：getFullZoneSize 恰 1 個 ZoneNetMemo.allDZones、0 個殘留 getAllDZones，其餘指令與 frames 不變",
                countExactCalls(pSize, Opcodes.INVOKESTATIC, memo, "allDZones", allDesc) == 1
                        && countExactCalls(pSize, Opcodes.INVOKESTATIC, dza, "getAllDZones", allDesc) == 0
                        && wantSize.equals(methodText(pSize)));
        failed += check("W118-2 負對照：原版 getFullZoneSize 跑手術後斷言必失敗",
                !wantSize.equals(methodText(vSize)));

        MethodNode vHutch = methodFromJar(jar, dza, "getHutchsConnected", "()Ljava/util/ArrayList;");
        MethodNode pHutch = method(distJava, dza, "getHutchsConnected", "()Ljava/util/ArrayList;");
        String wantHutch = methodText(vHutch).replace(vCall, pCall);
        failed += check("W118-2 手術後：getHutchsConnected 恰 1 個 ZoneNetMemo.allDZones、0 個殘留 getAllDZones，其餘指令與 frames 不變",
                countExactCalls(pHutch, Opcodes.INVOKESTATIC, memo, "allDZones", allDesc) == 1
                        && countExactCalls(pHutch, Opcodes.INVOKESTATIC, dza, "getAllDZones", allDesc) == 0
                        && wantHutch.equals(methodText(pHutch)));
        failed += check("W118-2 負對照：原版 getHutchsConnected 跑手術後斷言必失敗",
                !wantHutch.equals(methodText(vHutch)));

        ClassNode vCls = classNodeFromJar(jar, dza);
        ClassNode pCls = classNode(distJava, dza);
        Set<String> touched = Set.of("doMeta(I)V", "getFullZoneSize()I", "getHutchsConnected()Ljava/util/ArrayList;");
        List<String> changed = new ArrayList<>();
        for (MethodNode vm : vCls.methods) {
            if (touched.contains(vm.name + vm.desc)) {
                continue;
            }
            MethodNode pm = declaredMethod(pCls, vm.name, vm.desc);
            if (pm == null || !methodText(vm).equals(methodText(pm))) {
                changed.add(vm.name + vm.desc);
            }
        }
        failed += check("W118-2 負對照：DesignationZoneAnimal 其餘方法不變" + (changed.isEmpty() ? "" : "（變了 " + changed + "）"),
                changed.isEmpty() && pCls.methods.size() == vCls.methods.size());

        MethodNode pDelegate = method(distJava, probe, "delegate", "(Lzombie/characters/animals/IsoAnimal;I)V");
        MethodNode pLive = method(distJava, probe, "liveHourGrow", "(Lzombie/characters/animals/datas/AnimalData;Z)V");
        failed += check("W118-2 範圍契約：AnimalAwayProbe.delegate 與 liveHourGrow 各呼叫 ZoneNetMemo.begin() 與 end(Z) 至少一次",
                countExactCalls(pDelegate, Opcodes.INVOKESTATIC, memo, "begin", "()Z") == 1
                        && countExactCalls(pDelegate, Opcodes.INVOKESTATIC, memo, "end", "(Z)V") >= 1
                        && countExactCalls(pLive, Opcodes.INVOKESTATIC, memo, "begin", "()Z") == 1
                        && countExactCalls(pLive, Opcodes.INVOKESTATIC, memo, "end", "(Z)V") >= 1);

        ClassNode hNode = classNode(distJava, memo);
        String logViolations = logHandlerViolations(hNode);
        failed += check("W118-2 helper 契約：DebugLog.log 在 try 內且 handler 恰為 RuntimeException＋LinkageError" + logViolations,
                logViolations.isEmpty());
        ClassNode widened = classNode(distJava, memo);
        ClassNode narrowed = classNode(distJava, memo);
        MethodNode wBeat = declaredMethod(widened, "maybeBeat", "()V");
        MethodNode nBeat = declaredMethod(narrowed, "maybeBeat", "()V");
        boolean mutable = wBeat != null && nBeat != null && wBeat.tryCatchBlocks.size() == 2 && nBeat.tryCatchBlocks.size() == 2;
        if (mutable) {
            wBeat.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            nBeat.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        }
        failed += check("W118-2 日誌 handler 型別鎖負對照：maybeBeat 放寬成 Throwable、收窄成只有 RuntimeException 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(narrowed).isEmpty());
        return failed;
    }

    /** W120：storeInByteData 原版本體 SHA 鎖，改版轉紅須重估。 */
    static final String[][] CORPSE_BUFFER_LOCKED = {
            {"zombie/inventory/InventoryItem", "storeInByteData", "(Lzombie/iso/IsoObject;)V",
                    "fe841c708d4d532adfbb68a9d6e4473d29865c7f3ff996db6cc6db0949f6b781"},
    };
    static final String[][] CORPSE_BUFFER_CLIENT_LOCKED = {
            {"zombie/network/PZNetKahluaTableImpl", "saveInventoryItem",
                    "(Ljava/nio/ByteBuffer;Lzombie/inventory/InventoryItem;)V",
                    "3c136ef871a1d6f675691f8ea68c28745996678c9572c65ad9f21744180a92f2"},
            {"zombie/core/NetTimedAction", "set",
                    "(Lzombie/characters/IsoPlayer;Lse/krka/kahlua/vm/KahluaTable;)V",
                    "b6a8db8d27b4e7acfa4ccf4308e75616af7eccdf539789b80df95fac5fa7675d"},
            {"zombie/ai/states/GrappledThrownIntoContainerState", "OnAnimEvent_DepositInContainer",
                    "(Lzombie/characters/IsoGameCharacter;)V",
                    "b4b17224b4c52da915a3c0c5a8b2e4eda253cc5bd497482a9b173ef1307abe9f"},
            {"zombie/iso/objects/IsoDeadBody", "getItem", "()Lzombie/inventory/InventoryItem;",
                    "a5750143ecdb792c83d15171c5fb48ac09c6aca4a81980c00996b1c56fd9182a"},
            // 抬屍請求的參數是 IsoDeadBody：getValueByte 判成型別 16，save 的 case 16 只寫 getObjectID()
            {"zombie/network/PZNetKahluaTableImpl", "save", "(Ljava/nio/ByteBuffer;BLjava/lang/Object;)V",
                    "fc630b01490c71e8b585e5475c4ede4ac23291bce5deeb720acfa8cc4fdf0414"},
            {"zombie/network/PZNetKahluaTableImpl", "getValueByte", "(Ljava/lang/Object;)B",
                    "0705e5d33fad2a6f02c818b0f4310a2ef65b40a66feaf079bd1a63b678e44319"},
            // IItemProvider.getItem() 的 13 個介面呼叫點只處理地上物品：清單只從 square.getWorldObjects() 來，這個前提靠這三個本體
            {"zombie/iso/ISWorldObjectContextMenuLogic", "getWorldObjectsInRadius",
                    "(IIILse/krka/kahlua/vm/KahluaTable;FLse/krka/kahlua/vm/KahluaTable;)V",
                    "f575fe1a16be423a631791c530e41b566ef273f6ade7d427d961cb8cd314727a"},
            {"zombie/iso/ISWorldObjectContextMenuLogic", "handleInteraction",
                    "(IIZLzombie/ui/ISUIWrapper/ISContextMenuWrapper;Lse/krka/kahlua/vm/KahluaTable;Lzombie/characters/IsoPlayer;"
                            + "Lzombie/inventory/ItemContainer;)Z",
                    "9c578a1556457a666e857a2ba08e1d22a04928db857bbe816ff0f1da9dd8fdde"},
            {"zombie/iso/ISWorldObjectContextMenuLogic", "handleGrabWorldItem",
                    "(Lse/krka/kahlua/vm/KahluaTable;IIZLzombie/ui/ISUIWrapper/ISContextMenuWrapper;Lse/krka/kahlua/vm/KahluaTable;"
                            + "Lzombie/characters/IsoPlayer;Lzombie/inventory/ItemContainer;)Z",
                    "22f886576417a3094f81cc75d6c76e503e6960e86210d6ef2c31dcc20434afd5"},
            // 送出鏈剩下的兩環，以及「連線的 client 不跑 complete()」的根據
            {"zombie/core/NetTimedAction", "write", "(Lzombie/core/network/ByteBufferWriter;)V",
                    "104861bc5c960b12beb7d1734eb5b69ea9e567217bc199ad61cccbb5eaeb4f2b"},
            {"zombie/network/PZNetKahluaTableImpl", "save", "(Ljava/nio/ByteBuffer;)V",
                    "88973d9c51306d58ff552e037ff08c8ccc0f9640fa569d13828bb4ed2f9028a3"},
            {"zombie/characters/CharacterTimedActions/LuaTimedActionNew", "complete", "()V",
                    "53431a9907679ef55649600a8016973e581a3e3c3c7a34881886d6b6314f355a"},
    };

    /** sub 是否就是 sup，或沿父類別與介面往上到得了 sup（只看 jar 內類別）。 */
    static boolean isSubtype(JarIndex idx, String sub, String sup) {
        java.util.ArrayDeque<String> todo = new java.util.ArrayDeque<>(List.of(sub));
        Set<String> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            String name = todo.poll();
            if (name.equals(sup)) {
                return true;
            }
            ClassNode cn = idx.classes().get(name);
            if (cn != null && seen.add(name)) {
                if (cn.superName != null) {
                    todo.add(cn.superName);
                }
                todo.addAll(cn.interfaces);
            }
        }
        return false;
    }

    /** 沿父類別鏈找第一個宣告 name desc 的類別（不看介面：類別的方法優先於介面的）。 */
    static String implClass(JarIndex idx, String cls, String name, String desc) {
        for (ClassNode cn = idx.classes().get(cls); cn != null; cn = cn.superName == null ? null : idx.classes().get(cn.superName)) {
            if (declaredMethod(cn, name, desc) != null) {
                return cn.name;
            }
        }
        return null;
    }

    /**
     * owner.name desc 這個呼叫執行期到不到得了 target（類別）宣告的方法。owner 沿父類別鏈解析到 target 就算（owner 是 target 或沒覆寫的子類別）；
     * 動態分派（dynamic：INVOKEVIRTUAL／INVOKEINTERFACE）另看接收者：target 與沒覆寫它的子類別裡，有一個是 owner 的子型別就算
     * （owner 是 target 的父類別／介面，或只有那個子類別才實作的介面）。
     */
    static boolean reaches(JarIndex idx, String target, String name, String desc, boolean dynamic, String owner, String callName, String callDesc) {
        if (!callName.equals(name) || !callDesc.equals(desc)) {
            return false;
        }
        if (target.equals(implClass(idx, owner, name, desc))) {
            return true;
        }
        java.util.ArrayDeque<String> receivers = new java.util.ArrayDeque<>();
        if (dynamic) {
            receivers.add(target);
        }
        while (!receivers.isEmpty()) {
            String recv = receivers.poll();
            if (target.equals(implClass(idx, recv, name, desc))) {   // 覆寫了的子類別（與它底下的）分派不到 target
                if (isSubtype(idx, recv, owner)) {
                    return true;
                }
                receivers.addAll(idx.subtypes().getOrDefault(recv, List.of()));
            }
        }
        return false;
    }

    /**
     * 掃描 classes 內可能執行到 target.name desc 的呼叫點（「class.method desc」，每個呼叫點一筆，排序）：invoke 指令，以及
     * invokedynamic 引數與 ldc 載入的方法 handle。反射與 Lua 的呼叫不在 bytecode 裡，看不到。
     */
    static List<String> callersIn(JarIndex idx, java.util.Collection<ClassNode> classes, String target, String name, String desc) {
        List<String> callers = new ArrayList<>();
        for (ClassNode cn : classes) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    int hits = 0;
                    if (in instanceof MethodInsnNode mi) {
                        boolean dynamic = mi.getOpcode() == Opcodes.INVOKEVIRTUAL || mi.getOpcode() == Opcodes.INVOKEINTERFACE;
                        hits = reaches(idx, target, name, desc, dynamic, mi.owner, mi.name, mi.desc) ? 1 : 0;
                    }
                    Object[] consts = in instanceof InvokeDynamicInsnNode indy ? indy.bsmArgs
                            : in instanceof LdcInsnNode ldc ? new Object[]{ldc.cst} : new Object[0];
                    for (Object c : consts) {
                        if (c instanceof Handle h && reaches(idx, target, name, desc,
                                h.getTag() == Opcodes.H_INVOKEVIRTUAL || h.getTag() == Opcodes.H_INVOKEINTERFACE,
                                h.getOwner(), h.getName(), h.getDesc())) {
                            hits++;
                        }
                    }
                    for (; hits > 0; hits--) {
                        callers.add(cn.name + "." + m.name + m.desc);
                    }
                }
            }
        }
        java.util.Collections.sort(callers);
        return callers;
    }

    /**
     * 普查負對照：hostCls 多一個引用 owner.name desc 的探針方法（mdcCensusProbe）時，普查在 hostCls 裡看到的呼叫者。
     * opcode 是 invoke 指令；LDC／INVOKEDYNAMIC 表示改用方法 handle（H_INVOKEVIRTUAL）引用。探針只給普查掃，不載入。
     */
    static List<String> censusWithProbe(JarIndex idx, Path jar, String hostCls, int opcode, String owner, String target, String name, String desc)
            throws Exception {
        ClassNode host = classNodeFromJar(jar, hostCls);
        MethodNode probe = new MethodNode(Opcodes.ACC_PRIVATE, "mdcCensusProbe", "()V", null, null);
        Handle handle = new Handle(Opcodes.H_INVOKEVIRTUAL, owner, name, desc, false);
        probe.instructions.add(switch (opcode) {
            case Opcodes.LDC -> new LdcInsnNode(handle);
            case Opcodes.INVOKEDYNAMIC -> new InvokeDynamicInsnNode("mdcProbe", "()V", handle, handle);
            default -> new MethodInsnNode(opcode, owner, name, desc, opcode == Opcodes.INVOKEINTERFACE);
        });
        probe.instructions.add(new InsnNode(Opcodes.RETURN));
        host.methods.add(probe);
        return callersIn(idx, List.of(host), target, name, desc);
    }

    /** 存取 InventoryItem.tempBuffer（GETSTATIC／PUTSTATIC）的方法集合。 */
    static Set<String> tempBufferUsers(java.util.Collection<ClassNode> classes, String itemCls) {
        Set<String> users = new java.util.TreeSet<>();
        for (ClassNode cn : classes) {
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode fi && fi.owner.equals(itemCls) && fi.name.equals("tempBuffer")) {
                        users.add(cn.name + "." + m.name + m.desc);
                    }
                }
            }
        }
        return users;
    }

    /** W120 屍體物品暫存緩衝（docs/patches.md 2ec），server 與 client 共用。 */
    static int checkCorpseItemBuffer(Path jar, Path distJava, boolean client) throws Exception {
        int failed = 0;
        String itemCls = "zombie/inventory/InventoryItem";
        String helper = "zombie/mdc/CorpseItemBuffer";
        String tag = client ? "W120（client）" : "W120";
        failed += shaLocks(jar, tag, CORPSE_BUFFER_LOCKED);
        JarIndex idx = JarIndex.load(jar);
        String probe = ".mdcCensusProbe()V";
        Set<String> bufUsers = tempBufferUsers(idx.classes().values(), itemCls);
        failed += check(tag + " 普查：存取 InventoryItem.tempBuffer 的方法恰為 <clinit>、storeInByteData 與 createCloneItem（debug 複製物品）（實際 "
                + bufUsers + "）", bufUsers.equals(Set.of(itemCls + ".<clinit>()V", itemCls + ".createCloneItem()L" + itemCls + ";",
                        itemCls + ".storeInByteData(Lzombie/iso/IsoObject;)V")));
        ClassNode bufProbe = classNodeFromJar(jar, itemCls);
        MethodNode bufProbeM = new MethodNode(Opcodes.ACC_PRIVATE, "mdcCensusProbe", "()V", null, null);
        bufProbeM.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, itemCls, "tempBuffer", "Ljava/nio/ByteBuffer;"));
        bufProbeM.instructions.add(new InsnNode(Opcodes.RETURN));
        bufProbe.methods.add(bufProbeM);
        failed += check(tag + " 普查負對照：多一個讀 tempBuffer 的方法 → 普查變紅",
                tempBufferUsers(List.of(bufProbe), itemCls).contains(itemCls + probe));
        if (client) {
            failed += shaLocks(jar, tag, CORPSE_BUFFER_CLIENT_LOCKED);
            String storeDesc = "(Lzombie/iso/IsoObject;)V";
            String foodCls = "zombie/inventory/types/Food";
            List<String> storeWant = List.of(
                    itemCls + ".createAndStoreDefaultDeadBody(Lzombie/iso/IsoGridSquare;)Lzombie/iso/objects/IsoDeadBody;",
                    "zombie/iso/objects/IsoDeadBody.getItem()Lzombie/inventory/InventoryItem;");
            List<String> storeCallers = callersIn(idx, idx.classes().values(), itemCls, "storeInByteData", storeDesc);
            failed += check(tag + " 普查：InventoryItem.storeInByteData 呼叫者恰為 createAndStoreDefaultDeadBody 與 IsoDeadBody.getItem（實際 "
                    + storeCallers + "）", storeCallers.equals(storeWant));
            failed += check(tag + " 普查負對照：多一個 storeInByteData 呼叫者（owner 寫 InventoryItem，或寫子類別 Food 的繼承呼叫）→ 普查變紅",
                    censusWithProbe(idx, jar, itemCls, Opcodes.INVOKEVIRTUAL, itemCls, itemCls, "storeInByteData", storeDesc).contains(itemCls + probe)
                            && censusWithProbe(idx, jar, foodCls, Opcodes.INVOKEVIRTUAL, foodCls, itemCls, "storeInByteData", storeDesc)
                                    .contains(foodCls + probe));
            // 只有子類別才實作的介面（方法本體繼承自 InventoryItem）：jar 裡沒有現成的例子，用合成的型別索引驗
            ClassNode probeItf = new ClassNode();
            probeItf.name = "mdc/CensusProbeItf";
            probeItf.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
            probeItf.superName = "java/lang/Object";
            probeItf.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "storeInByteData", storeDesc, null, null));
            ClassNode probeSub = new ClassNode();
            probeSub.name = "mdc/CensusProbeSub";
            probeSub.superName = itemCls;
            probeSub.interfaces.add(probeItf.name);
            Map<String, ClassNode> synthClasses = new HashMap<>(idx.classes());
            synthClasses.put(probeItf.name, probeItf);
            synthClasses.put(probeSub.name, probeSub);
            Map<String, List<String>> synthSubs = new HashMap<>(idx.subtypes());
            List<String> itemSubs = new ArrayList<>(synthSubs.getOrDefault(itemCls, List.of()));
            itemSubs.add(probeSub.name);
            synthSubs.put(itemCls, itemSubs);
            JarIndex synth = new JarIndex(synthClasses, synthSubs);
            boolean viaSubItf = reaches(synth, itemCls, "storeInByteData", storeDesc, true, probeItf.name, "storeInByteData", storeDesc);
            probeSub.methods.add(new MethodNode(Opcodes.ACC_PUBLIC, "storeInByteData", storeDesc, null, null));
            failed += check(tag + " 普查負對照：只有子類別才實作的介面（方法繼承自 InventoryItem）也算呼叫者；那個子類別覆寫後不算",
                    viaSubItf && !reaches(synth, itemCls, "storeInByteData", storeDesc, true, probeItf.name, "storeInByteData", storeDesc));

            String deadBodyCls = "zombie/iso/objects/IsoDeadBody";
            String charCls = "zombie/characters/IsoGameCharacter";
            String menuCls = "zombie/iso/ISWorldObjectContextMenuLogic";
            String getItemDesc = "()Lzombie/inventory/InventoryItem;";
            String becomeDesc = "(Lzombie/inventory/ItemContainer;Lzombie/characters/IsoGameCharacter;)Lzombie/inventory/InventoryItem;";
            String becomeBodyDesc = "(Z)Lzombie/inventory/InventoryItem;";
            String menuArgs = "Lzombie/ui/ISUIWrapper/ISContextMenuWrapper;Lse/krka/kahlua/vm/KahluaTable;Lzombie/characters/IsoPlayer;"
                    + "Lzombie/inventory/ItemContainer;)Z";
            // IItemProvider.getItem() 的介面呼叫執行期可能分派到 IsoDeadBody：ISWorldObjectContextMenuLogic 的 13 個呼叫點只處理
            // square.getWorldObjects() 收的地上物品（IsoWorldInventoryObject），列為基線；前提由上面三個本體的 SHA 鎖守著
            List<String> getItemWant = new ArrayList<>(List.of(
                    charCls + ".becomeCorpseItem" + becomeDesc,
                    "zombie/core/Transaction.updateItem(Lzombie/core/Transaction$TransactionEntry;)Z",
                    deadBodyCls + ".becomeCorpseItem" + becomeBodyDesc));
            getItemWant.addAll(java.util.Collections.nCopies(11, menuCls + ".handleGrabWorldItem(Lse/krka/kahlua/vm/KahluaTable;IIZ" + menuArgs));
            getItemWant.addAll(java.util.Collections.nCopies(2, menuCls + ".handleInteraction(IIZ" + menuArgs));
            java.util.Collections.sort(getItemWant);
            List<String> getItemCallers = callersIn(idx, idx.classes().values(), deadBodyCls, "getItem", getItemDesc);
            failed += check(tag + " 普查：可能執行到 IsoDeadBody.getItem() 的 Java 呼叫點恰為三個屍體方法＋ISWorldObjectContextMenuLogic 的 13 個 IItemProvider 介面呼叫"
                    + (getItemCallers.equals(getItemWant) ? "" : "（實際 " + getItemCallers + "）"), getItemCallers.equals(getItemWant));
            failed += check(tag + " 普查負對照：多一個 getItem 呼叫者（owner 寫 IsoDeadBody、經 IItemProvider 介面、ldc 或 invokedynamic 的方法 handle）→ 普查變紅",
                    censusWithProbe(idx, jar, deadBodyCls, Opcodes.INVOKEVIRTUAL, deadBodyCls, deadBodyCls, "getItem", getItemDesc)
                            .contains(deadBodyCls + probe)
                            && censusWithProbe(idx, jar, deadBodyCls, Opcodes.INVOKEINTERFACE, "zombie/iso/IItemProvider", deadBodyCls, "getItem",
                                    getItemDesc).contains(deadBodyCls + probe)
                            && censusWithProbe(idx, jar, deadBodyCls, Opcodes.LDC, deadBodyCls, deadBodyCls, "getItem", getItemDesc)
                                    .contains(deadBodyCls + probe)
                            && censusWithProbe(idx, jar, deadBodyCls, Opcodes.INVOKEDYNAMIC, deadBodyCls, deadBodyCls, "getItem", getItemDesc)
                                    .contains(deadBodyCls + probe));

            List<String> becomeCallers = callersIn(idx, idx.classes().values(), charCls, "becomeCorpseItem", becomeDesc);
            List<String> becomeBodyCallers = callersIn(idx, idx.classes().values(), deadBodyCls, "becomeCorpseItem", becomeBodyDesc);
            failed += check(tag + " 普查：becomeCorpseItem 的呼叫者恰為 OnAnimEvent_DepositInContainer（IsoGameCharacter 版）與 IsoGameCharacter.becomeCorpseItem"
                    + "（IsoDeadBody 版）（實際 " + becomeCallers + "／" + becomeBodyCallers + "）",
                    becomeCallers.equals(List.of(
                            "zombie/ai/states/GrappledThrownIntoContainerState.OnAnimEvent_DepositInContainer(Lzombie/characters/IsoGameCharacter;)V"))
                            && becomeBodyCallers.equals(List.of(charCls + ".becomeCorpseItem" + becomeDesc)));
            failed += check(tag + " 普查負對照：多一個 becomeCorpseItem 呼叫者（兩個多載各一）→ 普查變紅",
                    censusWithProbe(idx, jar, charCls, Opcodes.INVOKEVIRTUAL, charCls, charCls, "becomeCorpseItem", becomeDesc)
                            .contains(charCls + probe)
                            && censusWithProbe(idx, jar, deadBodyCls, Opcodes.INVOKEVIRTUAL, deadBodyCls, deadBodyCls, "becomeCorpseItem",
                                    becomeBodyDesc).contains(deadBodyCls + probe));
        }

        MethodNode vClinit = methodFromJar(jar, itemCls, "<clinit>", "()V");
        int putCount = 0;
        boolean seqOk = false;
        for (AbstractInsnNode in : vClinit.instructions) {
            if (isField(in, Opcodes.PUTSTATIC, itemCls, "tempBuffer", "Ljava/nio/ByteBuffer;")) {
                putCount++;
                AbstractInsnNode alloc = prevReal(in);
                AbstractInsnNode size = alloc == null ? null : prevReal(alloc);
                seqOk = isCall(alloc, Opcodes.INVOKESTATIC, "java/nio/ByteBuffer", "allocate", "(I)Ljava/nio/ByteBuffer;")
                        && size instanceof IntInsnNode si && si.getOpcode() == Opcodes.SIPUSH && si.operand == 20_000;
            }
        }
        failed += check(tag + " vanilla 前提：InventoryItem.<clinit> 恰 1 次 sipush 20000 → ByteBuffer.allocate → putstatic tempBuffer",
                putCount == 1 && seqOk);

        MethodNode pClinit = method(distJava, itemCls, "<clinit>", "()V");
        String putInsn = "PUTSTATIC " + itemCls + ".tempBuffer : Ljava/nio/ByteBuffer;";
        String wrapCall = "INVOKESTATIC " + helper + ".tempBuffer (Ljava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;";
        String wantClinit = methodText(vClinit).replace(putInsn, wrapCall + "\n    " + putInsn);
        failed += check(tag + " 手術後：<clinit> 恰 1 個 CorpseItemBuffer.tempBuffer 插在 putstatic tempBuffer 之前，其餘指令與 frames 不變",
                countExactCalls(pClinit, Opcodes.INVOKESTATIC, helper, "tempBuffer", "(Ljava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;") == 1
                        && wantClinit.equals(methodText(pClinit)));
        failed += check(tag + " 負對照：原版 <clinit> 跑手術後斷言必失敗",
                !wantClinit.equals(methodText(vClinit)));

        MethodNode vStore = methodFromJar(jar, itemCls, "storeInByteData", "(Lzombie/iso/IsoObject;)V");
        MethodNode pStore = method(distJava, itemCls, "storeInByteData", "(Lzombie/iso/IsoObject;)V");
        String ret = "    RETURN\n";
        String wantStore = methodText(vStore).replace(ret,
                "    ALOAD 0\n    INVOKESTATIC " + helper + ".afterStore (L" + itemCls + ";)V\n" + ret);
        failed += check(tag + " 手術後：storeInByteData 唯一 RETURN 前恰插 aload_0＋CorpseItemBuffer.afterStore，其餘指令與 frames 不變",
                occurrences(methodText(vStore), ret) == 1
                        && countExactCalls(pStore, Opcodes.INVOKESTATIC, helper, "afterStore", "(L" + itemCls + ";)V") == 1
                        && wantStore.equals(methodText(pStore)));
        failed += check(tag + " 負對照：原版 storeInByteData 跑手術後斷言必失敗",
                !wantStore.equals(methodText(vStore)));

        ClassNode vCls = classNodeFromJar(jar, itemCls);
        ClassNode pCls = classNode(distJava, itemCls);
        Set<String> touched = Set.of("<clinit>()V", "storeInByteData(Lzombie/iso/IsoObject;)V");
        List<String> changed = new ArrayList<>();
        for (MethodNode vm : vCls.methods) {
            if (touched.contains(vm.name + vm.desc)) {
                continue;
            }
            MethodNode pm = declaredMethod(pCls, vm.name, vm.desc);
            if (pm == null || !methodText(vm).equals(methodText(pm))) {
                changed.add(vm.name + vm.desc);
            }
        }
        failed += check(tag + " 負對照：InventoryItem 其餘方法不變" + (changed.isEmpty() ? "" : "（變了 " + changed + "）"),
                changed.isEmpty() && pCls.methods.size() == vCls.methods.size());

        ClassNode hNode = classNode(distJava, helper);
        MethodNode hClinit = declaredMethod(hNode, "<clinit>", "()V");
        boolean cleanClinit = hClinit != null;
        if (cleanClinit) {
            for (AbstractInsnNode in : hClinit.instructions) {
                if (in instanceof MethodInsnNode mi && mi.owner.startsWith("zombie/") && !mi.owner.equals(helper)) {
                    cleanClinit = false;
                } else if (in instanceof FieldInsnNode fi && fi.owner.startsWith("zombie/") && !fi.owner.equals(helper)) {
                    cleanClinit = false;
                } else if (in instanceof TypeInsnNode ti && ti.desc.startsWith("zombie/") && !ti.desc.equals(helper)) {
                    cleanClinit = false;
                }
            }
        }
        String logViolations = logHandlerViolations(hNode);
        failed += check(tag + " helper 契約：CorpseItemBuffer.<clinit> 不碰任何 zombie/* 遊戲類別；DebugLog.log 在 try 內且 handler 恰為 RuntimeException＋LinkageError"
                + logViolations, cleanClinit && logViolations.isEmpty());
        ClassNode widened = classNode(distJava, helper);
        ClassNode narrowed = classNode(distJava, helper);
        MethodNode wAfter = declaredMethod(widened, "afterStore", "(L" + itemCls + ";)V");
        MethodNode nAfter = declaredMethod(narrowed, "afterStore", "(L" + itemCls + ";)V");
        boolean mutable = wAfter != null && nAfter != null && wAfter.tryCatchBlocks.size() == 2 && nAfter.tryCatchBlocks.size() == 2;
        if (mutable) {
            wAfter.tryCatchBlocks.get(0).type = "java/lang/Throwable";
            nAfter.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        }
        failed += check(tag + " 日誌 handler 型別鎖負對照：afterStore 的 catch 放寬成 Throwable、收窄成只有 RuntimeException 都會紅",
                mutable && !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(narrowed).isEmpty());
        return failed;
    }

    /** W128：helper 重做紀錄行的字串串接，並靠這些原版方法決定一行的外框、只換一次行與何時清空檔案。 */
    static final String[][] COMMAND_LOG_LOCKED = {
            {"zombie/network/GameServer", "receiveClientCommand",
                    "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V",
                    "63478e7fee976643bb6a0da7aca6d421592907e36962f36e47be32be9191db4e"},
            {"zombie/core/logger/ZLogger", "write", "(Ljava/lang/String;)V",
                    "db30ac00a6877b6f5958257ee5f6452c75c6715db14c283bb2a0327888c00221"},
            {"zombie/core/logger/ZLogger", "write", "(Ljava/lang/String;Ljava/lang/String;)V",
                    "42d6c8c2e97adfb3ef8ab1585225c2e935f3863aad70ac66783f21823e6b8eb3"},
            {"zombie/core/logger/ZLogger", "write", "(Ljava/lang/String;Ljava/lang/String;Z)V",
                    "a2c198f73e73d5688088ba5442d9b53e1039bc001f917d421873fff23046b4d1"},
            {"zombie/core/logger/ZLogger", "writeUnsafe", "(Ljava/lang/String;Ljava/lang/String;Z)V",
                    "894d34abe338da7900387992c99b4f1797cdc4cdc5b175bae9150f1869255f96"},
            {"zombie/core/logger/ZLogger$OutputStreams", "println", "(Ljava/lang/String;)V",
                    "4e0d618a2bd194e2408dc7f4c97394b54e79f7c925b6402ccf3d49b380f05f6b"},
            {"zombie/core/logger/ZLogger", "checkSizeUnsafe", "()V",
                    "a677ba2f3814dfaac76b2848b02c6e6c76d5059541d885d9625882afab65cb18"},
            {"zombie/core/logger/ZLogger", "recreateLogFileUnsafe", "()V",
                    "7fde390690b531d13bc72017a2e2bfd62434a3a5949795f087644184b7c95b58"},
    };

    /** W128 指令紀錄檔的格式守門（docs/patches.md 2el）。 */
    static int checkCommandLogGuard(Path jar, Path distJava) throws Exception {
        int failed = 0;
        String gs = "zombie/network/GameServer";
        String log = "zombie/core/logger/ZLogger";
        String helper = "zombie/mdc/CommandLogGuard";
        String desc = "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V";
        String lineDesc = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;III)Ljava/lang/String;";
        failed += shaLocks(jar, "W128", COMMAND_LOG_LOCKED);

        String vanilla = methodText(methodFromJar(jar, gs, "receiveClientCommand", desc));
        String patched = methodText(method(distJava, gs, "receiveClientCommand", desc));
        String write = insnLine("INVOKEVIRTUAL " + log + ".write (Ljava/lang/String;)V");
        int from = vanilla.indexOf("    INVOKEDYNAMIC makeConcatWithConstants" + lineDesc);
        int to = from < 0 ? -1 : vanilla.indexOf("    ]\n", from) + "    ]\n".length();
        failed += check("W128 vanilla 前提：receiveClientCommand 恰 1 個字串串接、恰 1 個 ZLogger.write，兩者相鄰，recipe 與 helper 寫的格式相同",
                from >= 0 && vanilla.startsWith(write, to) && hasOnce(vanilla, "INVOKEDYNAMIC") && hasOnce(vanilla, write)
                        && vanilla.substring(from, to).contains("\"\\u0001 \\\"\\u0001\\\" \\u0001.\\u0001 @ \\u0001,\\u0001,\\u0001\""));
        String want = from < 0 ? "" : vanilla.substring(0, from) + insnLine("INVOKESTATIC " + helper + ".line " + lineDesc)
                + insnLine("INVOKESTATIC " + helper + ".write (L" + log + ";Ljava/lang/String;)V") + vanilla.substring(to + write.length());
        failed += check("W128 手術後：串接與寫檔同形改道 CommandLogGuard.line／write，其餘指令與 frames 不變（OnClientCommand 派送照舊）",
                patched.equals(want));
        failed += check("W128 負對照：原版 receiveClientCommand 跑手術後斷言必失敗", !vanilla.equals(want));
        List<String> refs = new ArrayList<>();
        for (ClassNode cn : JarIndex.load(jar).classes().values()) {
            refs.addAll(ClientModuleCheck.refs(cn, gs, "receiveClientCommand"));
        }
        failed += check("W128 vanilla 前提：全 jar 只有 PacketType 的封包表引用 receiveClientCommand（主執行緒收包，helper 才不必加鎖）；實際=" + refs,
                refs.equals(List.of("zombie/network/PacketTypes$PacketType.<clinit>()V indy")));

        ClassNode h = classNode(distJava, helper);
        MethodNode hWrite = declaredMethod(h, "write", "(L" + log + ";Ljava/lang/String;)V");
        MethodNode hLine = declaredMethod(h, "line", lineDesc);
        failed += check("W128 helper 契約：write 恰一次原版 ZLogger.write(String)、不在 try 內；line 沒有 try",
                hWrite != null && countExactCalls(hWrite, Opcodes.INVOKEVIRTUAL, log, "write", "(Ljava/lang/String;)V") == 1
                        && callsInTry(hWrite, Opcodes.INVOKEVIRTUAL, log, "write", "(Ljava/lang/String;)V") == 0
                        && hLine != null && hLine.tryCatchBlocks.isEmpty());
        String bad = commandLogHandlerViolations(h);
        failed += check("W128 helper 契約：catch 只有 RuntimeException＋LinkageError，涵蓋 DebugLog.log、write 的記帳與 tick 的補寫" + bad, bad.isEmpty());
        boolean red = true;
        for (String name : new String[]{"write", "tick", "say"}) {
            ClassNode widened = classNode(distJava, helper);
            ClassNode narrowed = classNode(distJava, helper);
            for (MethodNode m : widened.methods) {
                if (m.name.equals(name)) {
                    m.tryCatchBlocks.get(0).type = "java/lang/Throwable";
                }
            }
            for (MethodNode m : narrowed.methods) {
                if (m.name.equals(name)) {
                    m.tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
                }
            }
            red &= !commandLogHandlerViolations(widened).isEmpty() && !commandLogHandlerViolations(narrowed).isEmpty();
        }
        failed += check("W128 例外型別鎖負對照：write、tick、say 的 catch 放寬成 Throwable、收窄成只有 RuntimeException 都會紅", red);
        return failed;
    }

    /** {@link #logHandlerViolations} 再加：記帳（overLimit）與補寫（sweep）也要被兩種 handler 涵蓋。 */
    private static String commandLogHandlerViolations(ClassNode h) {
        StringBuilder out = new StringBuilder(logHandlerViolations(h));
        int guarded = 0;
        for (MethodNode m : h.methods) {
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode c && c.owner.equals(h.name) && (c.name.equals("overLimit") || c.name.equals("sweep"))) {
                    guarded++;
                    Set<String> types = handlersAt(m, in);
                    if (!types.equals(Set.of("java/lang/RuntimeException", "java/lang/LinkageError"))) {
                        out.append(' ').append(m.name).append("→").append(c.name).append(" handlers=").append(types);
                    }
                }
            }
        }
        return guarded == 2 ? out.toString() : out + " overLimit／sweep 呼叫點=" + guarded;
    }

    /** W130：helper 靠這些原版方法決定何時清空、段檔叫什麼、下次開服會不會一起搬走；checkSizeUnsafe 本體另由 W128 鎖。 */
    static final String[][] LOG_ROTATE_LOCKED = {
            {"zombie/core/logger/LoggerManager", "getLogFilePath", "(Ljava/lang/String;)Ljava/lang/String;", "8de623c0a1f772d086334f8ec69c22ba8e57c05c7188c7aac3067bcc2a00c03c"},
            {"zombie/core/logger/LoggerManager", "backupOldLogFiles", "()V", "8d861793d568b353f5d65d30fe702710d8f94c31d9b6472c3c99b2fa0ef38088"},
            {"zombie/debug/DebugLog", "getDebugLogFileName", "()Ljava/lang/String;", "009740ff0062306617cf52c8960cc54b694daf3db5dcf1a71e31bbaa08dadd86"},
            {"zombie/core/logger/ZLogger", "write", "(Ljava/lang/Throwable;)V", "e09a19aba8e478c4bc66bf349509342c64d765585ee3866c2f2a2e03e44f7e2a"},
            {"zombie/core/logger/ZLogger", "checkSize", "()V", "598866239e0cf2636bb81e3b046bd849d1e8e73ff28dc191fafc0d24c61e6c68"},
    };

    /** W130 紀錄檔寫滿時留舊檔（docs/patches.md 2em）。 */
    static int checkLogRotate(Path jar, Path distJava) throws Exception {
        String log = "zombie/core/logger/ZLogger";
        String helper = "zombie/mdc/LogRotate";
        int failed = shaLocks(jar, "W130", LOG_ROTATE_LOCKED);
        String from = "INVOKEVIRTUAL " + log + ".recreateLogFileUnsafe ()V";
        String to = "INVOKESTATIC " + helper + ".roll (L" + log + ";)V";
        failed += check("W130 手術後：checkSizeUnsafe 只把 recreateLogFileUnsafe 同形改道，量大小、門檻與 frames 不變",
                onlyRedirected(jar, distJava, log, "checkSizeUnsafe", "()V", from, to, 1));
        failed += check("W130 負對照：原版 checkSizeUnsafe 裡沒有改道後的呼叫",
                !methodText(methodFromJar(jar, log, "checkSizeUnsafe", "()V")).contains(insnLine(to)));
        failed += check("W130 vanilla 前提：checkSizeUnsafe 是 synchronized（複製時同一個 ZLogger 不會有別的執行緒在寫）",
                (method(distJava, log, "checkSizeUnsafe", "()V").access & Opcodes.ACC_SYNCHRONIZED) != 0);
        List<String> fields = new ArrayList<>();
        for (String owner : new String[]{log, log + "$OutputStreams"}) {
            JarIndex.load(jar).classes().get(owner).fields.forEach(f -> fields.add(f.name + " " + f.desc));
        }
        failed += check("W130 vanilla 前提：helper 用到的私有欄位名稱與型別沒變",
                fields.containsAll(List.of("file Ljava/io/File;", "outputStreams L" + log + "$OutputStreams;", "file Ljava/io/PrintStream;")));
        String bad = logRotateViolations(classNode(distJava, helper));
        failed += check("W130 helper 契約：DebugLog 只在 tick 呼叫（持有紀錄檔的鎖時不寫 log）、被 RuntimeException＋LinkageError 兩種 catch 涵蓋；"
                + "rotate 的 catch 恰為 IOException 加這兩種；roll 只有 finally" + bad, bad.isEmpty());
        boolean red = true;
        for (String name : new String[]{"rotate", "tick"}) {
            ClassNode widened = classNode(distJava, helper), narrowed = classNode(distJava, helper);
            method(widened, name).tryCatchBlocks.getFirst().type = "java/lang/Throwable";
            method(narrowed, name).tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
            red &= !logRotateViolations(widened).isEmpty() && !logRotateViolations(narrowed).isEmpty();
        }
        ClassNode logging = classNode(distJava, helper);
        method(logging, "roll").instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V", false));
        failed += check("W130 helper 契約負對照：rotate、tick 的 catch 放寬成 Throwable、拿掉 LinkageError，或在 roll 裡寫 log 都會紅",
                red && !logRotateViolations(logging).isEmpty());
        return failed;
    }

    private static MethodNode method(ClassNode cn, String name) {
        return cn.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static String logRotateViolations(ClassNode h) {
        Set<String> both = Set.of("java/lang/RuntimeException", "java/lang/LinkageError");
        StringBuilder out = new StringBuilder();
        for (MethodNode m : h.methods) {
            Set<String> want = switch (m.name) {
                case "rotate" -> Set.of("java/io/IOException", "java/lang/RuntimeException", "java/lang/LinkageError");
                case "tick" -> both;
                case "roll" -> Set.of("null");
                case "copy" -> Set.of("java/lang/Throwable");   // try-with-resources：關檔後照樣往外丟
                case "<clinit>" -> Set.of("java/lang/ReflectiveOperationException");
                default -> Set.of();
            };
            Set<String> got = new HashSet<>();
            m.tryCatchBlocks.forEach(t -> got.add(String.valueOf(t.type)));
            if (!got.equals(want)) {
                out.append(' ').append(m.name).append(" catch=").append(got);
            }
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode c && c.owner.startsWith("zombie/debug/") && !(m.name.equals("tick") && handlersAt(m, in).equals(both))) {
                    out.append(' ').append(m.name).append("→").append(c.owner).append(" handlers=").append(handlersAt(m, in));
                }
            }
        }
        return out.toString();
    }

    /** W131：helper 靠這些原版方法決定檔名、主紀錄怎麼寫、四行分割畫面紀錄的參數順序；{@code write}／{@code writeUnsafe} 本體另由 W128 鎖。 */
    static final String[][] LOG_LINE_LOCKED = {
            {"zombie/core/logger/ZLogger", "<init>", "(Ljava/lang/String;Z)V", "68f6a0681081ac0ad360e15d5d7b4c749c6fa5d328f0fd6d8a26a0e23f60d34d"},
            {"zombie/core/logger/LoggerManager", "getLogger", "(Ljava/lang/String;)Lzombie/core/logger/ZLogger;", "780fe09cf2b12f9c2c43e124a59dca2ff6e4e14ffffb0d7906c94ca666159d02"},
            {"zombie/core/logger/LoggerManager", "createLogger", "(Ljava/lang/String;Z)V", "11257b9f05bc729c6d4774e537b126af59411756bc35f2489805f3d2ff76d8f0"},
            {"zombie/network/packets/connection/ConnectCoopPacket", "parse",
                    "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V", "5a50afe4f7c3424cb8af62497bd27f7f333803ead84ae8f5765d62f567204b40"},
            {"zombie/debug/DebugType", "println", "(Ljava/lang/String;[Ljava/lang/Object;)V", "5a2493a08c09f565c6899a563a963edbc96993c84f836c63d4afa8e045c62242"},
    };

    /** W131 引擎紀錄檔一筆一行（docs/patches.md 2en）。 */
    static int checkLogLineGuard(Path jar, Path distJava) throws Exception {
        String log = "zombie/core/logger/ZLogger";
        String manager = "zombie/core/logger/LoggerManager";
        String helper = "zombie/mdc/LogLineGuard";
        String pvp = "zombie/network/PVPLogTool";
        String desc = "(Ljava/lang/String;Ljava/lang/String;Z)V";
        int failed = shaLocks(jar, "W131", LOG_LINE_LOCKED);
        String from = "INVOKEVIRTUAL " + log + ".writeUnsafe " + desc;
        String to = "INVOKESTATIC " + helper + ".write (L" + log + ";Ljava/lang/String;Ljava/lang/String;Z)V";
        failed += check("W131 手術後：write(String,String,boolean) 只把 writeUnsafe 同形改道，接住例外的範圍與 frames 不變",
                onlyRedirected(jar, distJava, log, "write", desc, from, to, 1));
        failed += check("W131 負對照：原版 write 裡沒有改道後的呼叫", !methodText(methodFromJar(jar, log, "write", desc)).contains(insnLine(to)));
        failed += check("W131 vanilla 前提：writeUnsafe 是 synchronized（helper 沒有共用狀態，不必自己加鎖）",
                (method(distJava, log, "writeUnsafe", desc).access & Opcodes.ACC_SYNCHRONIZED) != 0);
        var classes = JarIndex.load(jar).classes();
        failed += check("W131 vanilla 前提：ZLogger.name 是 private final String", classes.get(log).fields.stream()
                .anyMatch(f -> f.name.equals("name") && f.desc.equals("Ljava/lang/String;") && f.access == (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)));

        List<String> unsafe = new ArrayList<>();
        Set<String> names = new java.util.TreeSet<>();
        Set<String> dynamic = new java.util.TreeSet<>();
        List<String> levels = new ArrayList<>();
        Set<String> direct = new java.util.TreeSet<>();
        for (ClassNode cn : classes.values()) {
            unsafe.addAll(ClientModuleCheck.refs(cn, log, "writeUnsafe"));
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (isCall(in, Opcodes.INVOKESTATIC, manager, "getLogger", "(Ljava/lang/String;)L" + log + ";")) {
                        if (prevReal(in) instanceof LdcInsnNode ldc) {
                            names.add((String) ldc.cst);
                        } else {
                            dynamic.add(cn.name.substring(cn.name.lastIndexOf('/') + 1) + "." + m.name);
                        }
                    } else if ((isCall(in, Opcodes.INVOKEVIRTUAL, log, "write", "(Ljava/lang/String;Ljava/lang/String;)V")
                            || isCall(in, Opcodes.INVOKESTATIC, pvp, "log", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"))
                            && !(prevReal(in) instanceof LdcInsnNode) && prevReal(in).getOpcode() != Opcodes.ACONST_NULL) {
                        levels.add(cn.name + "." + m.name);
                    } else if (isCall(in, Opcodes.INVOKEVIRTUAL, log, "write", desc)) {
                        direct.add(cn.name.substring(cn.name.lastIndexOf('/') + 1) + "." + m.name);
                    }
                }
            }
        }
        failed += check("W131 vanilla 前提：writeUnsafe 只有 write 與主紀錄（DebugLog.echoToLogFile）呼叫；實際=" + unsafe, unsafe.stream().sorted().toList().equals(List.of(
                log + ".write" + desc + " call", "zombie/debug/DebugLog.echoToLogFile(Ljava/lang/String;)V call")));
        failed += check("W131 vanilla 前提：引擎用固定名稱開的紀錄檔就是 helper 處理的七個，加 cmd（W128）與預設不寫的 checksum；實際=" + names,
                names.equals(Set.of("admin", "chat", "checksum", "cmd", "connections", "item", "map", "pvp", "user")));
        failed += check("W131 vanilla 前提：名稱不固定的紀錄檔只有已知幾處；實際=" + dynamic, dynamic.equals(Set.of("AddUserToSafehouseCommand.Command",
                "ChatManager.init", "ChecksumPacket.parseServer", "ChecksumPacket.sendFileMismatch", "DebugLog.init", "LuaManager$GlobalObject.writeLog",
                "KickUserFromSafehouseCommand.Command", "ReleaseSafehouseCommand.Command")));
        failed += check("W131 vanilla 前提：write(字, 等級) 的等級全是寫死的字串或 null（所以等級不必處理），PVPLogTool.log 轉手的也是；不是的只有轉手那一處=" + levels,
                levels.equals(List.of(pvp + ".log")));
        failed += check("W131 vanilla 前提：直接用 write(字, 等級, 接續) 的只有 ZLogger 自己與 checksum；實際=" + direct,
                direct.equals(Set.of("ChecksumPacket.parseServer", "ZLogger.write")));

        ClassNode h = classNode(distJava, helper);
        MethodNode write = method(h, "write");
        failed += check("W131 helper 契約：write 恰一次原版 writeUnsafe、沒有 try；println 恰一次原版 println、沒有 try",
                countExactCalls(write, Opcodes.INVOKEVIRTUAL, log, "writeUnsafe", desc) == 1 && write.tryCatchBlocks.isEmpty()
                        && countExactCalls(method(h, "println"), Opcodes.INVOKEVIRTUAL, "zombie/debug/DebugType", "println", "(Ljava/lang/String;[Ljava/lang/Object;)V") == 1
                        && method(h, "println").tryCatchBlocks.isEmpty());
        String bad = logLineViolations(h);
        failed += check("W131 helper 契約：DebugLog 只在 tick 呼叫、被 RuntimeException＋LinkageError 兩種 catch 涵蓋" + bad, bad.isEmpty());
        ClassNode widened = classNode(distJava, helper), narrowed = classNode(distJava, helper), logging = classNode(distJava, helper);
        method(widened, "tick").tryCatchBlocks.getFirst().type = "java/lang/Throwable";
        method(narrowed, "tick").tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        method(logging, "write").instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V", false));
        failed += check("W131 helper 契約負對照：tick 的 catch 放寬成 Throwable、拿掉 LinkageError，或在 write 裡寫 log 都會紅",
                !logLineViolations(widened).isEmpty() && !logLineViolations(narrowed).isEmpty() && !logLineViolations(logging).isEmpty());
        return failed;
    }

    private static String logLineViolations(ClassNode h) {
        StringBuilder out = new StringBuilder();
        for (MethodNode m : h.methods) {
            if (m.name.equals("<clinit>")) {
                continue;
            }
            Set<String> got = new HashSet<>();
            m.tryCatchBlocks.forEach(t -> got.add(String.valueOf(t.type)));
            Set<String> both = Set.of("java/lang/RuntimeException", "java/lang/LinkageError");
            if (!got.equals(m.name.equals("tick") ? both : Set.of())) {
                out.append(' ').append(m.name).append(" catch=").append(got);
            }
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode c && c.owner.equals("zombie/debug/DebugLog") && !(m.name.equals("tick") && handlersAt(m, in).equals(both))) {
                    out.append(' ').append(m.name).append("→DebugLog handlers=").append(handlersAt(m, in));
                }
            }
        }
        return out.toString();
    }

    /** W132：LoginPacket.processServer、GoogleAuthKeyPacket.processServer 與 authClient 由 W97 鎖，ConnectCoopPacket.parse 由 W131 鎖。 */
    static final String[][] NAME_LOCKED = {
            {"zombie/network/ServerWorldDatabase", "isValidUserName", "(Ljava/lang/String;)Z",
                    "8ec9497724e1046a15e5e411820084f0c642d50394aa31ca7fb49dcf4148fefb"},
            {"zombie/network/ServerWorldDatabase", "googleAuthClient", "(Ljava/lang/String;Ljava/lang/String;)Lzombie/network/ServerWorldDatabase$LogonResult;",
                    "ad1415d64cdbc1d230cb52d3237f64bb254953fdb1c74593d48c871c05732325"},
            {"zombie/network/packets/connection/GoogleAuthPacket", "processServer",
                    "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V",
                    "2c94af37d60c6351be0959f699ff808f366baba210023d77540920727fe735a2"},
            {"zombie/network/packets/connection/LoginPacket", "parse",
                    "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
                    "5993775fb8272568455080d16d42f1cc009cbd12cfff30beb06d3d5fd9dda805"},
            {"zombie/network/ServerWorldDatabase$LogonResult", "<init>", "(Lzombie/network/ServerWorldDatabase;)V",
                    "990bb3f7b850521558937437f478fe231ab5172cfa9b69ff116dd8ce45a3b847"},
    };

    /** W132 強化伺服器端驗證（docs/patches.md 2eo）。 */
    static int checkNameGuard(Path jar, Path distJava) throws Exception {
        String db = "zombie/network/ServerWorldDatabase";
        String result = "Lzombie/network/ServerWorldDatabase$LogonResult;";
        String gate = "zombie/network/MdcAccountGate";
        String coop = "zombie/network/packets/connection/MdcCoopNameGuard";
        String helper = "zombie/mdc/NameGuard";
        String connection = "zombie/network/packets/connection/";
        String process = "(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V";
        String auth = "(Ljava/lang/String;Ljava/lang/String;)" + result;
        String login = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JI)" + result;
        String refuse = "(Ljava/lang/String;Ljava/lang/String;)Z";
        int failed = shaLocks(jar, "W132", NAME_LOCKED);
        String from = "INVOKEVIRTUAL " + db + ".googleAuthClient " + auth;
        String to = "INVOKESTATIC " + gate + ".googleAuthClient (L" + db + ";" + auth.substring(1);
        failed += check("W132 手術後：GoogleAuthPacket.processServer 只把 googleAuthClient 同形改道，frames 不變",
                onlyRedirected(jar, distJava, connection + "GoogleAuthPacket", "processServer", process, from, to, 1));
        failed += check("W132 負對照：原版 GoogleAuthPacket 裡沒有改道後的呼叫",
                !methodText(methodFromJar(jar, connection + "GoogleAuthPacket", "processServer", process)).contains(insnLine(to)));
        String udp = "zombie/core/raknet/UdpConnection";
        String key = methodText(methodFromJar(jar, connection + "GoogleAuthKeyPacket", "processServer", process));
        String nameFrom = insnLine("INVOKEVIRTUAL " + udp + ".setUserName (Ljava/lang/String;)V");
        String authFrom = insnLine("INVOKEVIRTUAL " + db + ".authClient " + login);
        failed += check("W132 手術後：GoogleAuthKeyPacket.processServer 只把 setUserName 與 authClient 各一處同形改道，frames 與先後順序不變",
                key.indexOf(nameFrom) > 0 && key.indexOf(nameFrom) == key.lastIndexOf(nameFrom) && key.indexOf(nameFrom) < key.indexOf(authFrom)
                        && methodText(method(distJava, connection + "GoogleAuthKeyPacket", "processServer", process)).equals(
                        key.replace(nameFrom, insnLine("INVOKESTATIC " + gate + ".setUserName (L" + udp + ";Ljava/lang/String;)V"))
                                .replace(authFrom, insnLine("INVOKESTATIC " + gate + ".authClient (L" + db + ";" + login.substring(1)))));

        // 名字從哪裡進來：多一處放名字或驗證帳號的參照就紅，回來看要不要一起檢查
        List<String> names = new ArrayList<>(), slots = new ArrayList<>(), callers = new ArrayList<>();
        for (ClassNode cn : JarIndex.load(jar).classes().values()) {
            names.addAll(ClientModuleCheck.refs(cn, udp, "setUserName"));
            names.addAll(ClientModuleCheck.refs(cn, "zombie/network/IConnection", "setUserName"));
            callers.addAll(ClientModuleCheck.refs(cn, db, "authClient"));
            callers.addAll(ClientModuleCheck.refs(cn, db, "googleAuthClient"));
            for (String at : new java.util.TreeSet<>(ClientModuleCheck.refs(cn, udp, "usernames"))) {
                MethodNode m = cn.methods.stream().filter(x -> at.startsWith(cn.name + "." + x.name + x.desc + " ")).findFirst().orElseThrow();
                int stores = countOpcode(m, Opcodes.AASTORE);
                if (stores > 0) {
                    slots.add(at + " aastore=" + stores);
                }
            }
        }
        names.sort(null);
        slots.sort(null);
        callers.sort(null);
        String coopParse = connection + "ConnectCoopPacket.parse(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V";
        failed += check("W132 vanilla 前提：把名字放上連線的參照逐筆相同；實際=" + names, names.equals(List.of(
                "zombie/GameWindow.exit()V call", "zombie/network/GameClient.sendPlayerConnect(Lzombie/characters/IsoPlayer;)V call",
                "zombie/network/GameServer.disconnectPlayer(Lzombie/characters/IsoPlayer;Lzombie/network/IConnection;)V call",
                "zombie/network/packets/KickedPacket.processClient(L" + udp + ";)V call", coopParse + " call", coopParse + " call",
                connection + "GoogleAuthKeyPacket.processServer" + process + " call", connection + "GoogleAuthPacket.processServer" + process + " call",
                connection + "LoginPacket.processServer" + process + " call", connection + "LoginPacket.processServer" + process + " call",
                "zombie/util/AddCoopPlayer.update()V call")));
        failed += check("W132 vanilla 前提：碰 usernames 又寫陣列的方法與寫入次數相同；實際=" + slots, slots.equals(List.of(
                udp + ".<init>(Lzombie/core/raknet/UdpEngine;JI)V field aastore=1", udp + ".setUserName(ILjava/lang/String;)V field aastore=1",
                "zombie/network/GameServer.disconnect(L" + udp + ";Ljava/lang/String;)V field aastore=5", coopParse + " field aastore=9",
                connection + "GoogleAuthPacket.processServer" + process + " field aastore=2",
                connection + "LoginPacket.processServer" + process + " field aastore=17")));
        failed += check("W132 vanilla 前提：驗證帳號的參照逐筆相同（任何多載；1 參數的只看 Steam ID）；實際=" + callers, callers.equals(List.of(
                "zombie/core/znet/SteamUtils.clientInitiateConnectionCallback(J)I call", connection + "GoogleAuthKeyPacket.processServer" + process + " call",
                connection + "GoogleAuthPacket.processServer" + process + " call", connection + "LoginPacket.processServer" + process + " call"))
                && countExactCalls(methodFromJar(jar, "zombie/core/znet/SteamUtils", "clientInitiateConnectionCallback", "(J)I"),
                        Opcodes.INVOKEVIRTUAL, db, "authClient", "(J)" + result) == 1);

        MethodNode first = method(distJava, gate, "authClient", "(L" + db + ";" + login.substring(1));
        MethodNode second = method(distJava, gate, "googleAuthClient", "(L" + db + ";" + auth.substring(1));
        MethodNode name = method(distJava, coop, "readName", "(Lzombie/core/network/ByteBufferReader;)Ljava/lang/String;");
        failed += check("W132 helper 契約：authClient 第一個呼叫就是 NameGuard.refuse（在 W97、W23 與原版之前），googleAuthClient 先問再委派原版、各恰一次",
                firstCall(first).equals(helper + ".refuse")
                        && countExactCalls(first, Opcodes.INVOKESTATIC, helper, "refuse", refuse) == 1
                        && firstCall(second).equals(helper + ".refuse")
                        && countExactCalls(second, Opcodes.INVOKESTATIC, helper, "refuse", refuse) == 1
                        && countExactCalls(second, Opcodes.INVOKEVIRTUAL, db, "googleAuthClient", auth) == 1);
        List<String> order = callOrder(name);
        failed += check("W132 helper 契約：readName 讀完名稱→W52（adoptedName）→NameGuard.refuse→提示，前三個各恰一次；提示只送那一條連線、包在 RuntimeException＋LinkageError 裡",
                order.indexOf(coop + ".adoptedName") > 0 && order.indexOf(helper + ".refuse") > order.indexOf(coop + ".adoptedName")
                        && order.indexOf("zombie/network/chat/ChatServer.sendMessageToServerChat") > order.indexOf(helper + ".refuse")
                        && java.util.Collections.frequency(order, coop + ".adoptedName") == 1 && java.util.Collections.frequency(order, helper + ".refuse") == 1
                        && countExactCalls(name, Opcodes.INVOKEVIRTUAL, "zombie/network/chat/ChatServer", "sendMessageToServerChat",
                                "(L" + udp + ";Ljava/lang/String;)V") == 1
                        && java.util.Arrays.stream(name.instructions.toArray())
                                .filter(in -> in instanceof MethodInsnNode c && c.owner.equals("zombie/network/chat/ChatServer"))
                                .allMatch(in -> handlersAt(name, in).equals(Set.of("java/lang/RuntimeException", "java/lang/LinkageError"))));
        MethodNode put = method(distJava, gate, "setUserName", "(L" + udp + ";Ljava/lang/String;)V");
        failed += check("W132 helper 契約：setUserName 先問 NameGuard.blocks，再照原版放一次",
                callOrder(put).equals(List.of(helper + ".blocks", udp + ".setUserName")));
        ClassNode h = classNode(distJava, helper);
        String bad = nameGuardViolations(h);
        failed += check("W132 helper 契約：看名字與寫 log 各自被 RuntimeException＋LinkageError 兩種 catch 涵蓋，沒有更寬的" + bad, bad.isEmpty());
        ClassNode widened = classNode(distJava, helper), narrowed = classNode(distJava, helper), logging = classNode(distJava, helper);
        method(widened, "flagged").tryCatchBlocks.getFirst().type = "java/lang/Throwable";
        method(narrowed, "say").tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        method(logging, "refuse").instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, "zombie/debug/DebugLog", "log", "(Ljava/lang/String;)V", false));
        failed += check("W132 helper 契約負對照：catch 放寬成 Throwable、拿掉 LinkageError，或在 refuse 裡直接寫 log 都會紅",
                !nameGuardViolations(widened).isEmpty() && !nameGuardViolations(narrowed).isEmpty() && !nameGuardViolations(logging).isEmpty());
        return failed;
    }

    private static String nameGuardViolations(ClassNode h) {
        return handlerViolations(h, Set.of("flagged", "say"), c -> c.owner.equals("zombie/debug/DebugLog")
                || c.name.equals("field") || c.name.equals("charAt") || c.name.equals("length"));
    }

    /** 只有 {@code catching} 這幾個方法有 catch、恰好是 RuntimeException＋LinkageError，而且 {@code guarded} 的呼叫都包在裡面。 */
    private static String handlerViolations(ClassNode h, Set<String> catching, java.util.function.Predicate<MethodInsnNode> guarded) {
        Set<String> both = Set.of("java/lang/RuntimeException", "java/lang/LinkageError");
        StringBuilder out = new StringBuilder();
        for (MethodNode m : h.methods) {
            Set<String> got = new HashSet<>();
            m.tryCatchBlocks.forEach(t -> got.add(String.valueOf(t.type)));
            if (!got.equals(catching.contains(m.name) ? both : Set.of())) {
                out.append(' ').append(m.name).append(" catch=").append(got);
            }
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode c && guarded.test(c) && !handlersAt(m, in).equals(both)) {
                    out.append(' ').append(m.name).append("→").append(c.name).append(" handlers=").append(handlersAt(m, in));
                }
            }
        }
        return out.toString();
    }

    /** W133：卸載時「先存、再切狀態、切狀態時進雞舍」這條路上的原版方法（最後四個是切狀態到 exit 的那一段），改版轉紅須重估。 */
    static final String[][] HUTCH_UNLOAD_LOCKED = {
            {"zombie/characters/animals/AnimalPopulationManager", "removeChunkFromWorld", "(Lzombie/iso/IsoChunk;)V",
                    "ac88a06830c551ac81c1d750cf65509dfc7b373d088163afa65ae8ead86c7425"},
            {"zombie/characters/animals/behavior/BaseAnimalBehavior", "doBehaviorAction", "()V",
                    "a38bd509c794d740333fc74246ffae347a52771268ec59391ddbba9c4452d3de"},
            {"zombie/characters/animals/behavior/BaseAnimalBehavior", "enterHutch", "()V",
                    "1e0fbee23d2249d21d3971782d2d39a8dc80e876fd0d18463962f097153eac7c"},
            {"zombie/characters/animals/behavior/BaseAnimalBehavior", "resetBehaviorAction", "()V",
                    "212bebb18d9d7a4fedc868b7ce1e4dc7f79a90f4028d2a46138fe46574bc751a"},
            {"zombie/characters/animals/behavior/BaseAnimalBehavior", "setDoingBehavior", "(Z)V",
                    "88b9ace32885e629347f91fbfe7497312ffeaca8e29689c373a85c51b1d6d129"},
            {"zombie/ai/states/animals/AnimalPathFindState", "exit", "(Lzombie/characters/IsoGameCharacter;)V",
                    "36b57d6dee4b7b14d19f9184553b683bbc19534d1f9100e55055042a9d22ded1"},
            {"zombie/ai/states/animals/AnimalWalkState", "exit", "(Lzombie/characters/IsoGameCharacter;)V",
                    "35f1aae6f68118b1e13955495f09970ef6c8212a71576a7342754c0bfe156e83"},
            {"zombie/ai/states/animals/AnimalFollowWallState", "exit", "(Lzombie/characters/IsoGameCharacter;)V",
                    "b51f64e3f5926e776635c1e9293bd99eafaab93a5c6ff018e7c2023509a8dc25"},
            {"zombie/characters/component/StateMachineComponent", "setDefaultState", "()V",
                    "2ddb8ee6c3cd123278338a3d71e9914a1819fa13e378df8b2854b73a8eec5e28"},
            {"zombie/characters/component/StateMachineComponent", "ensureActionContextSyncedToAIState", "()V",
                    "bfa7c56ea1dd88d04ecd058503b9b43ab625e43b01fd0a3270217aecae96068e"},
            {"zombie/ai/StateMachine", "changeRootState", "(Lzombie/ai/State;Z)V",
                    "2d9476f5bee10c644b58bb2311193c23cda0c227e35add7f71f8061a80fb3f74"},
            {"zombie/ai/StateMachine", "stateExit", "(Lzombie/ai/State;)V",
                    "c67d72404604b90312ec6a8d5a40805eed7526fca3035d1ff1a50ffb15cdde05"},
    };

    /** W133 區塊卸載時正要進雞舍的動物不再存兩份（docs/patches.md 2ep）。 */
    static int checkHutchUnload(Path jar, Path distJava) throws Exception {
        String pop = "zombie/characters/animals/AnimalPopulationManager";
        String animal = "zombie/characters/animals/IsoAnimal";
        String behavior = "zombie/characters/animals/behavior/BaseAnimalBehavior";
        String helper = "zombie/mdc/HutchUnloadGuard";
        String chunkArg = "(Lzombie/iso/IsoChunk;)V";
        String owned = "(L" + animal + ";)V";
        int failed = shaLocks(jar, "W133", HUTCH_UNLOAD_LOCKED);
        MethodNode vanilla = methodFromJar(jar, pop, "removeChunkFromWorld", chunkArg);
        int stored = firstCallIndex(vanilla, Opcodes.INVOKEVIRTUAL, pop, "n_addAnimal", owned);
        failed += check("W133 存在理由：原版卸載時先 n_addAnimal 再 setDefaultState（各恰一次；順序變了就重估，HutchUnloadGuardTest vanilla 不再多一份、也不再跳過才撤刀）",
                countExactCalls(vanilla, Opcodes.INVOKEVIRTUAL, pop, "n_addAnimal", owned) == 1
                        && countExactCalls(vanilla, Opcodes.INVOKEVIRTUAL, animal, "setDefaultState", "()V") == 1
                        && stored >= 0 && stored < firstCallIndex(vanilla, Opcodes.INVOKEVIRTUAL, animal, "setDefaultState", "()V"));
        List<String> runners = new ArrayList<>();
        for (ClassNode cn : JarIndex.load(jar).classes().values()) {
            runners.addAll(ClientModuleCheck.refs(cn, behavior, "doBehaviorAction"));
        }
        runners.sort(null);
        String exit = ".exit(Lzombie/characters/IsoGameCharacter;)V call";
        String zone = "(Lzombie/iso/areas/DesignationZoneAnimal;)Z call";
        // BaseAnimalBehavior.try* 是站在食物或水旁邊當場吃喝，執行的是自己剛設的待辦，不會是 ENTERHUTCH
        failed += check("W133 vanilla 前提：執行待辦的只有三個走路類狀態的 exit 與七個當場吃喝的 try*（逐筆相同；多一處要重看會不會進雞舍、atDoor 要不要補）；實際=" + runners,
                runners.equals(List.of("zombie/ai/states/animals/AnimalFollowWallState" + exit,
                        "zombie/ai/states/animals/AnimalPathFindState" + exit, "zombie/ai/states/animals/AnimalWalkState" + exit,
                        behavior + ".tryDrinkFromGround" + zone, behavior + ".tryDrinkFromPuddle()Z call", behavior + ".tryDrinkFromRiver()Z call",
                        behavior + ".tryDrinkFromTrough()Z call", behavior + ".tryEatFromGround" + zone, behavior + ".tryEatFromTrough()Z call",
                        behavior + ".tryEatGrass()Z call")));
        MethodNode entry = method(distJava, helper, "setDefaultState", owned);
        List<String> order = callOrder(entry);
        failed += check("W133 helper 契約：先 cancelEnterHutch 再照原版 setDefaultState 恰一次、是最後一個呼叫、不包 try",
                order.contains(helper + ".cancelEnterHutch") && order.getLast().equals(animal + ".setDefaultState")
                        && java.util.Collections.frequency(order, animal + ".setDefaultState") == 1 && entry.tryCatchBlocks.isEmpty());
        MethodNode cancel = method(distJava, helper, "cancelEnterHutch", owned);
        failed += check("W133 helper 契約：只認 ENTERHUTCH；setDoingBehavior(false) 後 resetBehaviorAction 各恰一次",
                countExactFields(cancel, Opcodes.GETSTATIC, "zombie/characters/animals/behavior/BehaviorAction", "ENTERHUTCH",
                        "Lzombie/characters/animals/behavior/BehaviorAction;") == 1
                        && countExactCalls(cancel, Opcodes.INVOKEVIRTUAL, behavior, "setDoingBehavior", "(Z)V") == 1
                        && countExactCalls(cancel, Opcodes.INVOKEVIRTUAL, behavior, "resetBehaviorAction", "()V") == 1
                        && firstCallIndex(cancel, Opcodes.INVOKEVIRTUAL, behavior, "setDoingBehavior", "(Z)V")
                        < firstCallIndex(cancel, Opcodes.INVOKEVIRTUAL, behavior, "resetBehaviorAction", "()V"));
        String bad = hutchUnloadViolations(classNode(distJava, helper));
        failed += check("W133 helper 契約：取消待辦與寫 log 各自包在 RuntimeException＋LinkageError 裡，其他方法沒有 catch" + bad, bad.isEmpty());
        for (String m : List.of("cancelEnterHutch", "say")) {
            ClassNode widened = classNode(distJava, helper), narrowed = classNode(distJava, helper), bare = classNode(distJava, helper);
            method(widened, m).tryCatchBlocks.getFirst().type = "java/lang/Throwable";
            method(narrowed, m).tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
            method(bare, m).tryCatchBlocks.clear();
            failed += check("W133 helper 契約負對照：" + m + " 的 catch 放寬成 Throwable、收窄成只有 RuntimeException、整個拿掉都會紅",
                    !hutchUnloadViolations(widened).isEmpty() && !hutchUnloadViolations(narrowed).isEmpty() && !hutchUnloadViolations(bare).isEmpty());
        }
        return failed;
    }

    private static String hutchUnloadViolations(ClassNode h) {
        return handlerViolations(h, Set.of("cancelEnterHutch", "say"), c -> c.owner.equals("zombie/debug/DebugLog")
                || c.owner.equals("zombie/characters/animals/behavior/BaseAnimalBehavior") || c.name.equals("vanillaWouldEnter"));
    }

    /** W134：哪裡產生結果、之後直接返回、依序比對兩個指令名、兩條回覆各送給誰，helper 都靠這些原版本體。 */
    static final String[][] DICE_CARD_LOCKED = {
            {"zombie/network/GameServer", "handleClientCommand", "(Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;",
                    "2bf82f77d441683310656702c9cfa13996ca870f4c633c5d100375a8b01fdda4"},
            {"zombie/network/GameServer", "receiveReceiveCommand", "(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V",
                    "44b94ebdbbc7b915c787c6e4572f0f56140dae625ca2ff2baaa8be148585896d"},
            {"zombie/network/chat/ChatServer", "sendMessageToServerChat", "(Ljava/lang/String;)V",
                    "a36ee46af5fd7f9e2bef3aa617677485d6ae8a83fbbf4b697fcc3942238a065d"},
            {"zombie/network/chat/ChatServer", "sendMessageToServerChat", "(Lzombie/core/raknet/UdpConnection;Ljava/lang/String;)V",
                    "83369a175060030ee353454c9437f24c07fb6aee598bce66b2d5d3d739e817d8"},
    };

    /** W134 骰子與抽牌指令的回覆範圍（docs/patches.md 2eq）。 */
    static int checkDiceCardReply(Path jar, Path distJava) throws Exception {
        String gs = "zombie/network/GameServer";
        String helper = "zombie/mdc/DiceCardReply";
        String make = DICE_CARD_LOCKED[0][2];
        String receive = DICE_CARD_LOCKED[1][2];
        String str = "Ljava/lang/String;";
        String card = insnLine("INVOKESTATIC zombie/network/ServerOptions.getRandomCard ()" + str);
        String roll = insnLine("INVOKESTATIC zombie/core/random/Rand.Next (I)I");
        int failed = shaLocks(jar, "W134", DICE_CARD_LOCKED);
        String vanilla = methodText(methodFromJar(jar, gs, "handleClientCommand", make));
        String want = vanilla.replace(card, insnLine("INVOKESTATIC " + helper + ".card ()" + str)).replace(roll, insnLine("INVOKESTATIC " + helper + ".roll (I)I"));
        failed += check("W134 手術後：handleClientCommand 只把 getRandomCard 與 Rand.Next(int) 各恰一處同形改道，其餘指令與 frames 不變",
                hasOnce(vanilla, card) && hasOnce(vanilla, roll) && methodText(method(distJava, gs, "handleClientCommand", make)).equals(want));
        failed += check("W134 手術後：receiveReceiveCommand 只把兩個 startsWith 同形改道，其餘指令與 frames 不變", onlyRedirected(jar, distJava, gs,
                "receiveReceiveCommand", receive, "INVOKEVIRTUAL java/lang/String.startsWith (" + str + ")Z", "INVOKESTATIC " + helper + ".startsWith (" + str + str + ")Z", 2));
        failed += check("W134 負對照：原版兩個方法跑手術後斷言必失敗", !vanilla.equals(want)
                && !methodText(methodFromJar(jar, gs, "receiveReceiveCommand", receive)).contains(helper));
        List<String> made = new ArrayList<>(), received = new ArrayList<>(), dealt = new ArrayList<>();
        for (ClassNode cn : JarIndex.load(jar).classes().values()) {
            made.addAll(ClientModuleCheck.refs(cn, gs, "handleClientCommand"));
            received.addAll(ClientModuleCheck.refs(cn, gs, "receiveReceiveCommand"));
            dealt.addAll(ClientModuleCheck.refs(cn, gs, "mainLoopDealWithNetData"));
        }
        String main = gs + ".main([Ljava/lang/String;)V call";
        failed += check("W134 vanilla 前提：全 jar 只有 receiveReceiveCommand 呼叫 handleClientCommand，它只由封包表引用；收包的 mainLoopDealWithNetData 只有主迴圈呼叫"
                + "（同一個執行緒，記號才不必分執行緒）；實際=" + made + received + dealt, made.equals(List.of(gs + ".receiveReceiveCommand" + receive + " call"))
                && received.equals(List.of("zombie/network/PacketTypes$PacketType.<clinit>()V indy")) && dealt.equals(List.of(main, main, main)));

        ClassNode h = classNode(distJava, helper);
        String mark = "PUTSTATIC " + helper + ".result : " + str;
        String[] rolls = {"ILOAD 0", roll.strip(), "ISTORE 1", "LDC \"roll\"", mark, "ILOAD 1", "IRETURN"};
        failed += check("W134 helper 契約：roll、card 只有「參數原樣交給原版、記號、原樣傳回」這幾條指令，沒有 try；記 log 只接 RuntimeException＋LinkageError" + logHandlerViolations(h),
                onlyInsns(declaredMethod(h, "roll", "(I)I"), rolls)
                        && onlyInsns(declaredMethod(h, "card", "()" + str), card.strip(), "ASTORE 0", "LDC \"card\"", mark, "ALOAD 0", "ARETURN")
                        && logHandlerViolations(h).isEmpty());
        ClassNode widened = classNode(distJava, helper), narrowed = classNode(distJava, helper);
        method(widened, "announce").tryCatchBlocks.getFirst().type = "java/lang/Throwable";
        method(narrowed, "announce").tryCatchBlocks.removeIf(t -> "java/lang/LinkageError".equals(t.type));
        boolean red = !logHandlerViolations(widened).isEmpty() && !logHandlerViolations(narrowed).isEmpty();
        for (int slot : new int[]{0, 1}) {   // 交給原版的上限、傳回的點數各換成常數
            MethodNode fixed = declaredMethod(classNode(distJava, helper), "roll", "(I)I");
            for (AbstractInsnNode in : fixed.instructions) {
                if (in.getOpcode() == Opcodes.ILOAD && ((org.objectweb.asm.tree.VarInsnNode) in).var == slot) {
                    fixed.instructions.set(in, new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                    break;
                }
            }
            red &= !onlyInsns(fixed, rolls);
        }
        failed += check("W134 helper 契約負對照：上限或點數換成常數、catch 放寬成 Throwable、拿掉 LinkageError 都會紅", red);
        return failed;
    }

    /** 方法恰好是這幾條指令（不看行號與堆疊大小；有 try 也不相同）。 */
    private static boolean onlyInsns(MethodNode m, String... want) {
        return methodText(m).lines().filter(l -> l.startsWith("    ") && !l.matches(" +(LINENUMBER|MAX).*")).map(String::strip).toList().equals(List.of(want));
    }

    private SmokeCheck() {}
}
