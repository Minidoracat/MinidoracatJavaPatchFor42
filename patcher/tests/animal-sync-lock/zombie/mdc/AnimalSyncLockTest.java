package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import zombie.core.random.RandStandard;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.GameServer;
import zombie.popman.animal.AnimalSynchronizationManager;

/**
 * W119 動物同步 {@code sendToClients} 寫入端加鎖行為驗證。
 * 用法：{@code AnimalSyncLockTest on|off|vanilla}（{@code off} 須帶 {@code -Dmdc.animalSyncLock=off}；
 * {@code vanilla} 之 classpath 不含 {@code dist\java}）。
 *
 * <p>鎖：
 * <ul>
 *   <li>T1（主執行緒）持有 {@code sendToClients} 鎖時，T2 呼叫 {@code setSendToClients(Short)} 與
 *       {@code setSendToClients(HashSet)}：on 時 T2 進入 {@code BLOCKED} 且集合尚未寫入，放鎖後才完成寫入、
 *       {@code offThread} 遞增、{@code threads} 含 T2 名稱；off 與 vanilla 在持鎖期間即已寫入。</li>
 *   <li>兩個多載在集合寫入後照原樣處理重複／新增語意，{@code setSendToClients((HashSet) null)} 原樣拋 {@code NullPointerException}。</li>
 *   <li>最後印出無競爭鎖（主執行緒）的微基準耗時（只印不設門檻）。</li>
 * </ul>
 */
public final class AnimalSyncLockTest {

    private static final PrintStream OUT = System.out;
    private static int failed;

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "on";
        boolean isVanilla = "vanilla".equals(mode);
        boolean expectOn = "on".equals(mode);
        if (!isVanilla) {
            expect("旗標與 argv 相符（" + mode + "）", AnimalSyncLock.enabledForTest() == expectOn);
            expect("parseEnabled 驗證：null/1/on/bogus→true、0/off/ OFF →false",
                    AnimalSyncLock.parseEnabled(null)
                            && AnimalSyncLock.parseEnabled("1")
                            && AnimalSyncLock.parseEnabled("on")
                            && AnimalSyncLock.parseEnabled("bogus")
                            && !AnimalSyncLock.parseEnabled("0")
                            && !AnimalSyncLock.parseEnabled("off")
                            && !AnimalSyncLock.parseEnabled(" OFF "));
        }

        AnimalSynchronizationManager mgr = AnimalSynchronizationManager.getInstance();
        Field sendField = AnimalSynchronizationManager.class.getDeclaredField("sendToClients");
        sendField.setAccessible(true);
        HashSet<Short> sendSet = (HashSet<Short>) sendField.get(null);
        sendSet.clear();

        // G2：從乾淨狀態驗證「mainThread == null → 背景執行緒 → 主執行緒」心跳輸出與首次標記
        ByteArrayOutputStream logBuf = null;
        if (expectOn) {
            RandStandard.INSTANCE.init();
            GameServer.server = true;
            logBuf = new ByteArrayOutputStream();
            DebugType.General.setLogSeverity(LogSeverity.All);
            DebugLog.getInstance().setStdOut(logBuf);

            GameServer.mainThread = null;
            mgr.setSendToClients(Short.valueOf((short) 88));
            expect("G2-1 mainThread == null：計數 calls == 1、不計 offThread、不記錄執行緒名、不印心跳",
                    AnimalSyncLock.callsForTest() == 1L
                            && AnimalSyncLock.offThreadForTest() == 0L
                            && AnimalSyncLock.threadsForTest().length == 0
                            && animalSyncLockLines(logBuf).isEmpty());

            GameServer.mainThread = Thread.currentThread();
            Throwable[] earlyErr = new Throwable[1];
            Thread earlyWorker = new Thread(() -> {
                try {
                    mgr.setSendToClients(Short.valueOf((short) 89));
                } catch (Throwable t) {
                    earlyErr[0] = t;
                }
            }, "TestWorker-Early");
            earlyWorker.start();
            earlyWorker.join(2000L);
            expect("G2-2 背景執行緒先寫入：無例外、calls == 2、offThread == 1、threads 含 TestWorker-Early、不印心跳",
                    !earlyWorker.isAlive() && earlyErr[0] == null
                            && AnimalSyncLock.callsForTest() == 2L
                            && AnimalSyncLock.offThreadForTest() == 1L
                            && java.util.Arrays.asList(AnimalSyncLock.threadsForTest()).contains("TestWorker-Early")
                            && animalSyncLockLines(logBuf).isEmpty());

            mgr.setSendToClients(Short.valueOf((short) 90));
            List<String> beats = animalSyncLockLines(logBuf);
            expect("G2-3 主執行緒首次寫入：剛好印 1 行且帶「首次生效」標記、calls=3、offThread=1、含 TestWorker-Early",
                    beats.size() == 1
                            && beats.get(0).contains("首次生效（-Dmdc.animalSyncLock=0|off 停用）")
                            && beats.get(0).contains("calls=3 ")
                            && beats.get(0).contains("offThread=1 ")
                            && beats.get(0).contains("TestWorker-Early")
                            && AnimalSyncLock.logErrorsForTest() == 0L);

            mgr.setSendToClients(Short.valueOf((short) 91));
            expect("G2-4 緊接著主執行緒再次寫入：不重複印心跳",
                    animalSyncLockLines(logBuf).size() == 1);
            sendSet.clear();
        }
        GameServer.mainThread = Thread.currentThread();

        // 驗證 setSendToClients(Short) 競爭與鎖行為
        testSingleOverload(mgr, sendSet, isVanilla, expectOn);

        // 驗證 setSendToClients(HashSet) 競爭與鎖行為
        testBulkOverload(mgr, sendSet, isVanilla, expectOn);

        // 驗證 addAll(null) 的 NPE 照原樣外拋
        boolean npeThrown = false;
        try {
            mgr.setSendToClients((HashSet<Short>) null);
        } catch (NullPointerException expected) {
            npeThrown = true;
        }
        expect("setSendToClients(null) 照原樣拋出 NullPointerException", npeThrown);

        if (expectOn) {
            expect("三次背景呼叫後 offThread == 3 且 threads 包含三個執行緒名稱",
                    AnimalSyncLock.offThreadForTest() == 3L
                            && java.util.Arrays.asList(AnimalSyncLock.threadsForTest()).contains("TestWorker-Early")
                            && java.util.Arrays.asList(AnimalSyncLock.threadsForTest()).contains("TestWorker-Single")
                            && java.util.Arrays.asList(AnimalSyncLock.threadsForTest()).contains("TestWorker-Bulk"));
            long offBefore = AnimalSyncLock.offThreadForTest();
            long callsBefore = AnimalSyncLock.callsForTest();
            int beatsBefore = animalSyncLockLines(logBuf).size();
            GameServer.mainThread = null;
            try {
                mgr.setSendToClients(Short.valueOf((short) 92));
                expect("公告後 mainThread == null：計數 calls +1、不計 offThread、不記錄執行緒名、不印心跳",
                        AnimalSyncLock.callsForTest() == callsBefore + 1L
                                && AnimalSyncLock.offThreadForTest() == offBefore
                                && AnimalSyncLock.threadsForTest().length == 3
                                && animalSyncLockLines(logBuf).size() == beatsBefore);
            } finally {
                GameServer.mainThread = Thread.currentThread();
            }
        } else if (!isVanilla) {
            expect("off 模式 offThread == 0 且 calls == 0",
                    AnimalSyncLock.offThreadForTest() == 0L && AnimalSyncLock.callsForTest() == 0L);
        }

        // 微基準：主執行緒無競爭下呼叫 setSendToClients(Short)
        runBenchmark(mgr, sendSet, mode);

        if (failed > 0) {
            System.exit(1);
        }
        OUT.println("AnimalSyncLockTest 全數通過（" + mode + "）");
    }

    private static void testSingleOverload(AnimalSynchronizationManager mgr, HashSet<Short> sendSet,
            boolean isVanilla, boolean expectOn) throws Exception {
        sendSet.clear();
        Short id = Short.valueOf((short) 42);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Throwable[] err = new Throwable[1];
        Thread t2 = new Thread(() -> {
            started.countDown();
            try {
                mgr.setSendToClients(id);
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                finished.countDown();
            }
        }, "TestWorker-Single");

        synchronized (sendSet) {
            t2.start();
            expect("T2 已啟動（Single）", started.await(2, TimeUnit.SECONDS));
            if (expectOn) {
                boolean blocked = waitBlocked(t2, 2000L);
                expect("on（Single）：T1 持鎖時 T2 進入 BLOCKED", blocked);
                expect("on（Single）：放鎖前集合不含該 ID", !sendSet.contains(id));
            } else {
                boolean done = finished.await(2, TimeUnit.SECONDS);
                expect(modeName(isVanilla) + "（Single）：T1 持鎖時 T2 已經完成寫入（負對照）",
                        done && sendSet.contains(id));
            }
        }
        expect("Single：放鎖後 T2 正常結束且無例外", finished.await(2, TimeUnit.SECONDS) && err[0] == null);
        expect("Single：放鎖後集合已包含該 ID", sendSet.contains(id));
        // 重複加入同一 ID 不應出錯
        mgr.setSendToClients(id);
        expect("Single：重複加入後大小仍為 1", sendSet.size() == 1);
    }

    private static void testBulkOverload(AnimalSynchronizationManager mgr, HashSet<Short> sendSet,
            boolean isVanilla, boolean expectOn) throws Exception {
        sendSet.clear();
        HashSet<Short> batch = new HashSet<>();
        batch.add(Short.valueOf((short) 101));
        batch.add(Short.valueOf((short) 102));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Throwable[] err = new Throwable[1];
        Thread t2 = new Thread(() -> {
            started.countDown();
            try {
                mgr.setSendToClients(batch);
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                finished.countDown();
            }
        }, "TestWorker-Bulk");

        synchronized (sendSet) {
            t2.start();
            expect("T2 已啟動（Bulk）", started.await(2, TimeUnit.SECONDS));
            if (expectOn) {
                boolean blocked = waitBlocked(t2, 2000L);
                expect("on（Bulk）：T1 持鎖時 T2 進入 BLOCKED", blocked);
                expect("on（Bulk）：放鎖前集合仍為空", sendSet.isEmpty());
            } else {
                boolean done = finished.await(2, TimeUnit.SECONDS);
                expect(modeName(isVanilla) + "（Bulk）：T1 持鎖時 T2 已經寫進兩筆（負對照）",
                        done && sendSet.containsAll(batch) && sendSet.size() == 2);
            }
        }
        expect("Bulk：放鎖後 T2 正常結束且無例外", finished.await(2, TimeUnit.SECONDS) && err[0] == null);
        expect("Bulk：放鎖後集合已包含兩筆 ID", sendSet.containsAll(batch) && sendSet.size() == 2);
    }

    private static void runBenchmark(AnimalSynchronizationManager mgr, HashSet<Short> sendSet, String mode) {
        sendSet.clear();
        Short fixed = Short.valueOf((short) 7);
        for (int i = 0; i < 100_000; i++) {
            mgr.setSendToClients(fixed);
        }
        int iters = 2_000_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            mgr.setSendToClients(fixed);
        }
        long elapsed = System.nanoTime() - t0;
        double nsPerOp = (double) elapsed / iters;
        OUT.printf(Locale.ROOT, "AnimalSyncLockTest bench (%s): %.2f ns/op (%d iters, %d ms)%n",
                mode, nsPerOp, iters, elapsed / 1_000_000L);
    }

    private static List<String> animalSyncLockLines(ByteArrayOutputStream buf) {
        String text = buf.toString(StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.contains("[AnimalSyncLock]")) {
                out.add(line);
            }
        }
        return out;
    }

    private static boolean waitBlocked(Thread t, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (t.getState() == Thread.State.BLOCKED) {
                return true;
            }
            Thread.sleep(1L);
        }
        return t.getState() == Thread.State.BLOCKED;
    }

    private static String modeName(boolean isVanilla) {
        return isVanilla ? "vanilla" : "off";
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "asl pass  " : "asl FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private AnimalSyncLockTest() {
    }
}
