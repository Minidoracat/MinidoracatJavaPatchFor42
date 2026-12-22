package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import zombie.FileRoot;
import zombie.GameTime;
import zombie.ZomboidFileSystem;
import zombie.config.BooleanConfigOption;
import zombie.core.Core;
import zombie.core.raknet.UdpEngine;
import zombie.core.stash.StashSystem;
import zombie.debug.DebugLog;
import zombie.debug.DebugOptions;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoMetaGrid;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.network.ServerOptions;
import zombie.util.PublicServerUtil;
import static zombie.mdc.MainLoopWatchdog.*;

public final class ListingCase {
    static String mode;
    static boolean on, proof;
    static Field stamp, sent, period, players, enabled, done, pending, worker;
    static ServerOptions options;
    static BooleanConfigOption debug;
    static Path ini;
    static Thread registeredBy;
    static IsoMetaGrid grid;

    static Field field(Class<?> owner, String key) throws Exception {
        Field f = owner.getDeclaredField(key);
        f.setAccessible(true);
        return f;
    }
    static boolean occupied() throws Exception {
        return on && (pending.get(null) != null || worker.get(null) instanceof Thread t && t.isAlive());
    }
    static void restart() throws Exception {
        done.setBoolean(null, false);
        ServerMap.instance.queuedQuit = false;
        ServerMap.instance.init(grid);
    }
    static void setup() throws Exception {
        if (!ListingCase.class.desiredAssertionStatus()) throw new AssertionError("requires -ea");
        Offline.install();
        Path root = Path.of("cache").toAbsolutePath();
        Files.createDirectories(root.resolve("Server"));
        ZomboidFileSystem.instance.setCacheDir(root.toString());
        GameServer.mainThread = Thread.currentThread();
        GameServer.server = true;
        GameServer.serverName = "offline";
        ini = Path.of(FileRoot.SERVER.resolveName("offline.ini"));
        assert ini.equals(root.resolve("Server/offline.ini"));
        // 不啟動 RakNet、Lua 或世界；保留真正的設定存檔、生命週期、查詢、收件與註冊方法。
        var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        GameServer.udpEngine = (UdpEngine) unsafe.allocateInstance(UdpEngine.class);
        field(UdpEngine.class, "connections").set(GameServer.udpEngine, List.of());
        grid = (IsoMetaGrid) unsafe.allocateInstance(IsoMetaGrid.class);
        StashSystem.possibleStashes = new java.util.ArrayList<>();
        GameTime.setInstance(null);
        options = ServerOptions.instance;
        options.serverBrowserAnnouncedIp = new ServerOptions.StringServerOption(options, "ListingFixtureIp", "", -1) {
            @Override public String getValue() {
                if (PublicServerUtil.isEnabled() && ("192.0.2.41".equals(GameServer.ip) || "127.0.0.1".equals(GameServer.ip))) {
                    assert Thread.currentThread() == Offline.main;
                    registeredBy = Thread.currentThread();
                    if (Offline.current.id.equals("beforeDispatch")) throw new IllegalStateException("injected");
                }
                return super.getValue();
            }
        };
        if (!proof) Core.debug = true;
        debug = DebugOptions.instance.network.publicServerUtil.enabled;
        stamp = field(PublicServerUtil.class, "timestampForUpdate");
        sent = field(PublicServerUtil.class, "sentPlayerCount");
        period = field(PublicServerUtil.class, "updateTick");
        players = field(PublicServerUtil.class, "updatePlayerTick");
        enabled = field(PublicServerUtil.class, "isEnabled");
        done = field(GameServer.class, "done");
        if (!mode.equals("vanilla")) {
            assert MdcAgent.state().equals("armed") : MdcAgent.status();
            assert field(ListingQuery.class, "ON").getBoolean(null) == on;
            pending = field(ListingQuery.class, "pending");
            worker = field(ListingQuery.class, "worker");
        }
        assert period.getLong(null) == 600000 && players.getLong(null) == 300000 && thresholdMs() == 2000;
        for (Class<?> cls : List.of(PublicServerUtil.class, ServerMap.class, BooleanConfigOption.class))
            assert cls.getSigners() != null && cls.getSigners().length > 0 : cls;
        restart();
        tick(null);
    }
    static void pace(long start) throws Exception {
        long left = 100_000_000L - (System.nanoTime() - start);
        if (left > 0) Thread.sleep(left / 1_000_000, (int)(left % 1_000_000));
        tick(null);
    }
    // 只跑真正的 QueuedQuit 入口，停在第一次存檔之前，不發封包或停用其他服務。
    private static final class BeforeSave extends Error {}
    private static final class QuitFixture extends ServerMap {
        @Override public void QueuedSaveAll(boolean quit) {
            assert quit;
            throw new BeforeSave();
        }
    }
    static void invalidateFromThread(String id) throws Exception {
        var control = new Thread(() -> {
            switch (id) {
                case "threadFlip" -> { options.isPublic.setValue(false); options.isPublic.setValue(true); }
                case "threadClose" -> ServerMap.instance.QueueQuit();
                case "queuedQuit" -> {
                    try {
                        new QuitFixture().QueuedQuit();
                        throw new AssertionError("missed save boundary");
                    } catch (BeforeSave expected) { /* reached the original method */ }
                }
                default -> throw new AssertionError(id);
            }
        });
        control.start();
        control.join(1000);
        assert !control.isAlive() && Offline.uncaught == null && Offline.active.get() == 1;
    }
    static void measure(String phase, String id) throws Exception {
        var s = new Offline.Sample(id);
        Offline.current = s;
        registeredBy = null;
        boolean async = on && !id.equals("startup");
        boolean invalidates = Set.of("privateFlip", "adminFlip", "resetFlip", "debugFlip", "threadFlip", "threadClose",
                "queuedQuit", "restart", "replace", "readyThenClose", "close").contains(id);
        boolean transition = invalidates || Set.of("shutdown", "ipChange", "optionChange", "descriptionChange", "unknownIpChange", "delayedPickup").contains(id);
        boolean skip = Set.of("notDue", "private", "empty", "debugOff").contains(id);
        boolean failure = Set.of("unknown", "slowUnknown", "unknownIpChange", "connect", "read", "malformed", "oversize").contains(id);
        boolean stale = async && (transition || Set.of("late", "heldDns", "drip").contains(id));
        boolean accepted = !(skip || failure || stale);
        boolean allow = accepted && !id.equals("denied");
        boolean register = allow && !id.equals("local");
        boolean burst = Set.of("burst", "late", "heldDns", "slowUnknown", "drip", "restart", "replace").contains(id);
        long initial = burst ? 40 : 600000;
        String expectedError = switch (id) {
            // 查詢出錯時資格也變了：記錯誤原因，不可只剩捨棄訊息。
            case "unknown", "unknownIpChange" -> "DNS lookup failed";
            case "connect" -> "connect timeout";
            case "read" -> "read timeout";
            // 工人在 5 秒期限後才失敗：原因仍要記下，不可只剩逾期訊息。
            case "slowUnknown" -> "DNS lookup failed; reply expired";
            case "ipChange", "optionChange", "descriptionChange" -> "discarded stale listing reply";
            default -> null;
        };
        var log = async && expectedError != null ? new ByteArrayOutputStream() : null;
        if (log != null) {
            DebugType.Network.setLogSeverity(LogSeverity.All);
            DebugType.General.setLogSeverity(LogSeverity.All);  // 捨棄訊息走 DebugLog.log（General）
            DebugLog.getInstance().setStdOut(log);
            DebugLog.getInstance().setStdErr(log);
        }
        restart();
        options.isPublic.setValue(!id.equals("private"));
        options.publicName.setValue(id.equals("empty") ? "--" : "List--ing");
        options.publicDescription.setValue("D--emo");
        debug.setValue(!id.equals("debugOff"));
        GameServer.ip = "192.0.2.99";
        period.setLong(null, initial);
        players.setLong(null, 300000L);
        enabled.setBoolean(null, !id.equals("notDue"));
        stamp.setLong(null, id.equals("notDue") ? System.currentTimeMillis() : 0L);
        sent.setInt(null, -1);
        long stalls = stallCount(), dumps = dumpCount(), gap = 0, maxCall = 0, first = 0, dueStamp = 0;
        long start = System.nanoTime(), dispatched = 0;
        int calls = 0, dueBusy = 0, liveAtStop = 0, expiredBusy = 0, applied = 0;
        String oldIp = GameServer.ip;
        tick(null);
        do {
            long previous = lastTickNanosForTest();
            if (occupied()) {
                if (System.currentTimeMillis() - dueStamp > initial) dueBusy++;
                if (System.nanoTime() - dispatched > 5_000_000_000L && Offline.active.get() == 1) expiredBusy++;
                assert GameServer.ip.equals(oldIp) && !PublicServerUtil.isEnabled() && stamp.getLong(null) == dueStamp;
                assert period.getLong(null) == initial && players.getLong(null) == 300000 && sent.getInt(null) == -1;
            }
            long call = System.nanoTime();
            if (id.equals("startup")) {
                PublicServerUtil.init();
                PublicServerUtil.insertOrUpdate();
            } else PublicServerUtil.update();
            long took = System.nanoTime() - call;
            if (calls++ == 0) { dispatched = System.nanoTime(); first = took; dueStamp = stamp.getLong(null); }
            maxCall = Math.max(maxCall, took);
            // 在第二個逾期 tick 當下核對名額，不可拿累計次數斷言下一次睡醒工人仍活著。
            if (async && id.equals("heldDns") && expiredBusy == 2) {
                assert pending.get(null) == null && occupied() && worker.get(null) == s.io;
            }
            if (!oldIp.equals(GameServer.ip)) applied++;
            PublicServerUtil.updatePlayerCountIfChanged();
            pace(previous);
            gap = Math.max(gap, lastTickNanosForTest() - previous);
            if (calls == 1 && async && (transition || id.equals("unchanged"))) {
                assert occupied();
                boolean ready = id.equals("readyThenClose") || id.equals("delayedPickup");
                if (ready) {
                    Thread io = (Thread) worker.get(null);
                    io.join(500);
                    assert !io.isAlive() && io == s.io;
                }
                liveAtStop = Offline.active.get();
                assert liveAtStop == (ready ? 0 : 1);
                switch (id) {
                    case "privateFlip" -> { options.isPublic.setValue(false); options.isPublic.setValue(true); }
                    case "adminFlip" -> {
                        options.changeOption("Public", "false");
                        assert !options.isPublic.getValue();
                        options.changeOption("Public", "true");
                        assert options.isPublic.getValue();
                    }
                    case "resetFlip" -> {
                        options.isPublic.resetToDefault();
                        assert !options.isPublic.getValue();
                        options.isPublic.setValueFromObject(true);
                        assert options.isPublic.getValue();
                    }
                    case "threadFlip", "threadClose", "queuedQuit" -> invalidateFromThread(id);
                    case "debugFlip" -> { debug.setValue(false); debug.setValue(true); }
                    case "unchanged" -> { options.isPublic.setValue(true); new BooleanConfigOption("Public", true).setValue(false); }
                    case "ipChange", "unknownIpChange" -> GameServer.ip = oldIp = "192.0.2.77";
                    case "optionChange" -> options.publicName.setValue("Renamed");
                    case "descriptionChange" -> options.publicDescription.setValue("Up--dated");
                    case "delayedPickup" -> {
                        assert !s.io.isAlive();
                        // 收件者持續有心跳，但 5 秒內沒有再進入 update。
                        for (int i = 0; i < 51; i++) pace(lastTickNanosForTest());
                    }
                    case "shutdown" -> done.setBoolean(null, true);
                    case "replace" -> restart();
                    case "restart" -> { for (int i = 0; i < 20; i++) { ServerMap.instance.QueueQuit(); restart(); } }
                    case "readyThenClose", "close" -> ServerMap.instance.QueueQuit();
                }
                if (invalidates) assert pending.get(null) == null;
            }
            assert System.nanoTime() - start < 9_000_000_000L : "no completion";
            if (Offline.uncaught != null) throw new AssertionError(Offline.uncaught);
        } while (occupied());
        // 工人逾期後才失敗：原因在它退出後的下一次收件才記。工人若在最後一輪 update() 前就退出，那一輪已收件；否則這裡補收。
        if (id.equals("slowUnknown")) {
            if (worker.get(null) != null) {
                long collected = ListingQuery.gate(0L);
                assert collected == Long.MAX_VALUE;
            }
            assert worker.get(null) == null;
        }
        long gapStalls = stallCount() - stalls, snapshots = dumpCount() - dumps;
        if (log != null) {
            DebugLog.getInstance().setStdOut(System.out);
            DebugLog.getInstance().setStdErr(System.err);
            assert log.toString().contains("[W125] " + expectedError) : log;
            assert expectedError.startsWith("discarded") || !log.toString().contains("discarded stale listing reply") : log;
        }
        if (register) s.verifyRegistration();
        assert Offline.active.get() == 0 && (!async || skip || !s.io.isAlive());
        assert s.requests.get() == (skip ? 0 : 1) && s.peak == s.requests.get() && s.dns == s.peak : id;
        assert s.writes.get() == (register ? 1 : 0) && sent.getInt(null) == (register ? 0 : -1) : id;
        assert registeredBy == (allow ? Offline.main : null);
        assert PublicServerUtil.isEnabled() == allow && applied == (accepted ? 1 : 0) : id;
        assert GameServer.ip.equals(accepted ? (id.equals("local") ? "127.0.0.1" : "192.0.2.41") : oldIp);
        long next = id.equals("afterRestart") ? 350L : 45000L;
        assert period.getLong(null) == (accepted || id.equals("malformed") ? next : initial);
        assert players.getLong(null) == (accepted ? 15000 : 300000);
        assert stamp.getLong(null) != 0 && (async && allow ? stamp.getLong(null) > dueStamp : stamp.getLong(null) == dueStamp);
        if (!skip) {
            assert (s.io != Offline.main) == async;
            assert s.connectTimeout == 3000 && s.readTimeout == (async ? 3000 : 0);
            assert s.dnsNs >= s.dnsDelay * 1_000_000L;
            if (async) {
                assert s.io.isDaemon() && s.io.getName().equals("ListingQuery");
                assert !burst || dueBusy >= 4;
                if (s.dnsDelay > 5000 || s.readDelay > 5000) assert expiredBusy >= 2;
                assert s.closed == (Set.of("heldDns", "unknown", "slowUnknown", "unknownIpChange", "connect").contains(id) ? 0 : 1);
            }
            assert Files.isRegularFile(ini) && options.publicName.getValue().equals(async && id.equals("optionChange") ? "Renamed" : "Listing")
                    && options.publicDescription.getValue().equals(async && id.equals("descriptionChange") ? "Up--dated" : "Demo");
        }
        if (async && Set.of("shutdown", "readyThenClose", "close", "threadClose", "queuedQuit").contains(id)) {
            stamp.setLong(null, 0L);
            PublicServerUtil.update();
            assert !occupied() && stamp.getLong(null) == 0 && s.requests.get() == 1;
            stamp.setLong(null, dueStamp);
        }
        assert gapStalls == snapshots && anomalyCount() == 0 && Offline.uncaught == null;
        if (async || s.ioNs < 2_000_000_000L) assert gap < 2_000_000_000L && gapStalls == 0;
        if (!async && s.ioNs >= 3_200_000_000L) assert gapStalls == 1 && s.ioTicks == 0;
        if (id.equals("slow")) {
            assert (gap < 2_000_000_000L && s.dnsTicks >= 25) == async;
            if (async) assert stamp.getLong(null) - dueStamp >= 3250;
        }
        if (id.equals("readSlow")) assert async ? s.ioTicks >= 4 : s.ioTicks == 0;
        System.out.printf(Locale.ROOT, "ROW mode=%s phase=%s case=%s injectDns=%d injectRead=%d first=%.3f maxCall=%.3f gap=%.3f calls=%d "
                + "dns=%.3f dnsTicks=%d io=%.3f ioTicks=%d stalls=%d dumps=%d requests=%d peak=%d dueBusy=%d expiredBusy=%d "
                + "ioThread=%s applyThread=%s apply=%d stale=%b liveAtStop=%d residual=%d streamClose=%d enabled=%s period=%d writes=%d%n",
                mode, phase, id, s.dnsDelay, s.readDelay, first/1e6, maxCall/1e6, gap/1e6, calls,
                s.dnsNs/1e6, s.dnsTicks, s.ioNs/1e6, s.ioTicks, gapStalls, snapshots, s.requests.get(), s.peak, dueBusy, expiredBusy,
                s.io == null ? "-" : s.io.getName(), applied == 0 ? "-" : Thread.currentThread().getName(), applied, stale, liveAtStop,
                Offline.active.get(), s.closed, PublicServerUtil.isEnabled(), period.getLong(null), s.writes.get());
        if (gapStalls > 0) for (int i = 0; i < 12; i++) pace(lastTickNanosForTest());
    }

    static void naturalDueThenStop() throws Exception {
        long last = stamp.getLong(null);
        assert period.getLong(null) == 350L && PublicServerUtil.isEnabled();
        var s = new Offline.Sample("close");
        Offline.current = s;
        int skipped = 0;
        do {
            long previous = lastTickNanosForTest();
            PublicServerUtil.update();
            if (stamp.getLong(null) == last) {
                assert !occupied() && PublicServerUtil.isEnabled() && s.requests.get() == 0;
                skipped++;
            }
            pace(previous);
        } while (stamp.getLong(null) == last && skipped < 10);
        assert skipped >= 1 && skipped < 10 && stamp.getLong(null) - last > 350 && s.requests.get() == 1;
        long t = System.nanoTime();
        ServerMap.instance.QueueQuit();
        double closeMs = (System.nanoTime() - t) / 1e6;
        int live = Offline.active.get();
        assert live == (on ? 1 : 0);
        long stopTick = tickCount();
        if (on) {
            assert pending.get(null) == null;
            s.io.join(1500); // 只限驗收者；從關閉起沒有下一個 tick 收件。
        } else s.verifyRegistration();
        assert tickCount() == stopTick && Offline.active.get() == 0 && s.peak == 1 && !occupied();
        assert s.writes.get() == (on ? 0 : 1) && PublicServerUtil.isEnabled() != on;
        if (on) assert !s.io.isAlive() && period.getLong(null) == 350L;
        System.out.printf(Locale.ROOT, "EDGE mode=%s interval=350 skips=%d stopMs=%.3f activeAtClose=%d aliveAfter=0 writes=%d%n",
                mode, skipped, closeMs, live, s.writes.get());
    }
    static void recover() throws Exception {
        assert period.getLong(null) == 40 && !PublicServerUtil.isEnabled();
        var s = new Offline.Sample("recovered");
        Offline.current = s;
        for (int i = 0; i < 8 && !PublicServerUtil.isEnabled(); i++) {
            PublicServerUtil.update();
            pace(lastTickNanosForTest());
        }
        s.verifyRegistration();
        assert !occupied() && s.writes.get() == 1 && s.peak == 1 && period.getLong(null) == 45000;
        System.out.println("RECOVER without restart or timestamp reset: registered once");
    }
    public static void main(String[] args) throws Exception {
        mode = args[0];
        on = mode.equals("on");
        proof = args[1].equals("proof");
        setup();
        switch (args[1]) {
            case "proof" -> ProofCase.run();
            case "fast", "slow", "readSlow" -> { measure("cold", args[1]); measure("warm", args[1]); }
            case "suite" -> {
                measure("direct", "startup");
                for (String id : List.of("notDue", "private", "empty", "debugOff", "denied", "local", "unknown", "malformed",
                        "burst", "privateFlip", "adminFlip", "resetFlip", "debugFlip", "threadFlip", "threadClose", "queuedQuit", "unchanged",
                        "ipChange", "optionChange", "descriptionChange", "unknownIpChange", "delayedPickup", "restart", "replace", "shutdown", "readyThenClose", "close", "afterRestart"))
                    measure("warm", id);
                naturalDueThenStop();
            }
            case "timers" -> {
                for (String id : List.of("limit", "connect", "read", "late", "heldDns")) measure("timer", id);
                if (on) {
                    measure("timer", "slowUnknown");
                    recover();
                    measure("timer", "oversize");
                    measure("timer", "drip");
                    recover();
                }
            }
            default -> throw new AssertionError(args[1]);
        }
        assert !occupied() && Offline.active.get() == 0 && Offline.uncaught == null && anomalyCount() == 0;
        if (!mode.equals("vanilla")) assert MdcAgent.mismatched() == 0;
        System.out.println("PASS " + mode + " " + args[1]);
    }
}
