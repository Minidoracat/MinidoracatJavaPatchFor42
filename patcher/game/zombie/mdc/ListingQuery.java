package zombie.mdc;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Objects;
import zombie.config.BooleanConfigOption;
import zombie.debug.DebugLog;
import zombie.debug.DebugOptions;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.GameServer;
import zombie.network.ServerOptions;
import zombie.util.Lambda;
import zombie.util.PublicServerUtil;
import zombie.util.lambda.Invokers;

/** W125：只把週期 serverVar 的網路 I/O 移出專服主線。 */
public final class ListingQuery {
    private ListingQuery() {}
    private static final String MODE = System.getProperty("mdc.listingQuery", "on").trim();
    private static final boolean ON = !"0".equals(MODE) && !"off".equalsIgnoreCase(MODE);
    private static final int MAX_BYTES = 16 * 1024;
    private static volatile Pending pending;
    private static volatile boolean closed;
    // 關閉時丟掉整份遊戲快照；名額獨立於快照，只有確認 Thread 已終止才能再用。
    private static Thread worker;
    // 逾期作廢時工人還在跑的那一筆：只等它退出後補記錯誤原因，不再套用。
    private static Fetch late;
    private static long sequence;
    private static volatile long retiredThrough;
    private static final ThreadLocal<Proof> dispatch = new ThreadLocal<>();
    private static final ThreadLocal<Proof> response = new ThreadLocal<>();

    // openUrl 可跨週期重疊；只交給它本次序號，不保留設定、下載內容或遊戲快照。
    private static final class Proof {
        final long seq = ++sequence; // 只在持有 ListingQuery.class 時建立
        int http;
        boolean ack;

        void log(String event) {
            ListingQuery.log("[W125] periodic seq=" + seq + " " + event);
        }
    }

    // 全域 BooleanConfigOption setter 可能在遊戲靜態初始化期間執行，不能由它解析這些欄位。
    private static final class Fields {
        static final VarHandle ENABLED, PERIOD, PLAYERS, STAMP, DONE;
        static final Method CLEAN, PUBLIC;
        static final String ENDPOINT;
        static {
            try {
                var type = PublicServerUtil.class;
                var lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup());
                ENABLED = lookup.findStaticVarHandle(type, "isEnabled", boolean.class);
                PERIOD = lookup.findStaticVarHandle(type, "updateTick", long.class);
                PLAYERS = lookup.findStaticVarHandle(type, "updatePlayerTick", long.class);
                STAMP = lookup.findStaticVarHandle(type, "timestampForUpdate", long.class);
                ENDPOINT = (String) lookup.findStaticVarHandle(type, "SERVER_VAR", String.class).get();
                DONE = MethodHandles.privateLookupIn(GameServer.class, MethodHandles.lookup())
                        .findStaticVarHandle(GameServer.class, "done", boolean.class);
                CLEAN = type.getDeclaredMethod("checkHacking", String.class);
                PUBLIC = type.getDeclaredMethod("isPublic");
                CLEAN.setAccessible(true);
                PUBLIC.setAccessible(true);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    private record Pending(Fetch fetch, BooleanConfigOption visible, BooleanConfigOption debug,
                           Thread owner, String server, String name, String description, String ip,
                           long stamp, long period, long players) {
        boolean current() throws ReflectiveOperationException {
            var options = ServerOptions.instance;
            return owner == Thread.currentThread() && owner == GameServer.mainThread && GameServer.server
                    && Objects.equals(server, GameServer.serverName) && Objects.equals(ip, GameServer.ip)
                    && visible == options.isPublic && debug == DebugOptions.instance.network.publicServerUtil.enabled
                    && debug.getValue() && Objects.equals(name, options.publicName.getValue())
                    && Objects.equals(description, options.publicDescription.getValue()) && (boolean) Fields.PUBLIC.invoke(null)
                    && !PublicServerUtil.isEnabled() && stamp == (long) Fields.STAMP.get()
                    && period == (long) Fields.PERIOD.get() && players == (long) Fields.PLAYERS.get();
        }
    }

    public static void option(BooleanConfigOption option, int value) {
        Pending p = pending;
        if (value == 0 && p != null && (option == p.visible || option == p.debug)) {
            synchronized (ListingQuery.class) {
                if (pending == p) discard();
            }
        }
    }

    private static void discard() {
        if (pending != null) {
            pending.fetch.cancelled = true;
            pending = null;
        }
        if (worker != null && !worker.isAlive()) worker = null;
    }

    public static synchronized void close() {
        closed = true;
        retiredThrough = sequence;
        late = null;
        discard();
    }

    public static synchronized void restart() {
        retiredThrough = sequence;
        late = null;
        discard();
        closed = false;
    }

    /** 比較用的 elapsed 已經上堆疊；收件可能重記時間，不能用舊 elapsed 再觸發一次。 */
    public static synchronized long gate(long interval) {
        if (!ON) return interval;
        if ((boolean) Fields.DONE.getVolatile()) close();
        if (closed) return Long.MAX_VALUE;
        if (worker == null) return interval;
        Pending p = pending;
        if (worker.isAlive()) {
            if (p != null && p.fetch.expired()) {
                // 不用 discard()：工人剛好在這之間退出時它會清掉 worker，留下沒人收的 late。
                late = p.fetch;
                late.cancelled = true;
                pending = null;
                log("[W125] listing reply expired; waiting for worker exit before next query");
            }
            return Long.MAX_VALUE;
        }
        worker = null;
        Fetch gone = late;
        late = null;
        if (p == null) {
            // 工人退出後才讀欄位：Thread 終止對 isAlive()==false 有 happens-before。
            if (gone != null && gone.error != null) failure(gone.error, gone.connecting, true);
            return Long.MAX_VALUE;
        }
        try {
            Fetch f = p.fetch;
            if (f.expired()) {
                if (f.error != null) failure(f.error, f.connecting, true);
                else log("[W125] discarded expired listing reply");
            } else if (f.error != null) {
                failure(f.error, f.connecting, false);
            } else if (!p.current()) {
                log("[W125] discarded stale listing reply");
            } else if (!f.complete) {
                log("[W125] listing worker stopped without a reply");
            } else {
                apply(f);
            }
        } catch (Exception e) {
            Fields.ENABLED.set(false);
            failure(e, false, false);
        } finally {
            // 套用前保持選項掛點可見，讓停用與收件用同一把鎖定序。工人不取鎖。
            pending = null;
        }
        return Long.MAX_VALUE;
    }

    /** 原版 update 已經記下到期時間；首啟與 off 仍用原本的 init。 */
    public static void begin() {
        if (!ON) {
            PublicServerUtil.init();
            return;
        }
        Fields.ENABLED.set(false);
        var debug = DebugOptions.instance.network.publicServerUtil.enabled;
        if (closed || (boolean) Fields.DONE.getVolatile() || !debug.getValue()
                || !GameServer.server || Thread.currentThread() != GameServer.mainThread) return;
        try {
            var options = ServerOptions.instance;
            for (String key : new String[]{"PublicName", "PublicDescription"}) {
                options.changeOption(key, (String) Fields.CLEAN.invoke(null, options.getOption(key)));
            }
            if (!(boolean) Fields.PUBLIC.invoke(null)) return;
            Fetch fetch = new Fetch(Fields.ENDPOINT);
            Thread next = new Thread(null, fetch, "ListingQuery", 0, false);
            next.setDaemon(true);
            synchronized (ListingQuery.class) {
                if (closed || (boolean) Fields.DONE.getVolatile() || worker != null
                        || !options.isPublic.getValue() || !debug.getValue()) return;
                log("connecting to public server list");
                pending = new Pending(fetch, options.isPublic, debug, Thread.currentThread(), GameServer.serverName,
                        options.publicName.getValue(), options.publicDescription.getValue(), GameServer.ip, (long) Fields.STAMP.get(),
                        (long) Fields.PERIOD.get(), (long) Fields.PLAYERS.get());
                fetch.proof = new Proof();
                fetch.proof.log("start");
                worker = next;
                next.start();
            }
        } catch (Exception e) {
            synchronized (ListingQuery.class) { discard(); }
            failure(e, false, false);
        }
    }

    private static void apply(Fetch f) throws IOException {
        // 同原版：不良欄位讓註冊停用，但保留它之前已讀到的週期與 IP。
        var text = new StringBuilder(f.length);
        try (var reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(f.bytes, 0, f.length)))) {
            for (String line; (line = reader.readLine()) != null;) text.append(line).append('\n');
        }
        boolean allowed = false;
        for (String field : text.toString().split("<br>")) {
            if (field.contains("allowed") && field.contains("true")) allowed = true;
            if (field.contains("updateTick")) Fields.PERIOD.set(Long.parseLong(value(field)));
            if (field.contains("updatePlayerTick")) Fields.PLAYERS.set(Long.parseLong(value(field)));
            if (field.contains("ip")) {
                GameServer.ip = value(field);
                if (GameServer.ip.contains(":")) DebugType.DetailedInfo.warn("IPv6: check "
                        + ServerOptions.instance.serverBrowserAnnouncedIp.getName());
            }
        }
        Fields.ENABLED.set(allowed);
        if (!allowed) {
            PublicServerUtil.insertOrUpdate();
            return;
        }
        f.proof.log("applied");
        dispatch.set(f.proof);
        try {
            PublicServerUtil.insertOrUpdate();
        } finally {
            dispatch.remove();
        }
    }

    /** 只把本次完整登記的關聯傳給原版 openUrl；首啟、人數與 off 直接回傳原工作。 */
    public static Runnable invoker(Object url, Invokers.Params1.ICallback<Object> callback) {
        Runnable task = Lambda.invoker(url, callback);
        if (!ON) return task;
        Proof proof = dispatch.get();
        if (proof == null) return task;
        dispatch.remove();
        if (!(url instanceof String s) || !s.startsWith("https://b.projectzomboid.com/scripts/write.php?")) return task;
        return () -> {
            response.set(proof);
            try {
                task.run();
            } finally {
                response.remove();
            }
            if (proof.seq > retiredThrough) proof.log("result http=" + proof.http + " ack=" + (proof.ack ? 1 : 0));
        };
    }

    public static int responseCode(HttpURLConnection connection) throws IOException {
        int code = connection.getResponseCode();
        Proof proof = ON ? response.get() : null;
        if (proof != null && code >= 100 && code <= 599) proof.http = code;
        return code;
    }

    /** 原版只在第二次檢查 HTTP 200 後才比較已 trim 的回覆。 */
    public static boolean success(String expected, Object reply) {
        boolean matches = expected.equals(reply);
        Proof proof = ON ? response.get() : null;
        if (proof != null) proof.ack = proof.http == 200 && matches;
        return matches;
    }

    private static String value(String field) { return field.split("=")[1].trim(); }

    /** 診斷失敗不能改變原版送件或判定，也不能從主迴圈拋出。 */
    private static void log(String line) {
        try {
            DebugLog.log(line);
        } catch (RuntimeException | LinkageError ignored) {
            // 同上。
        }
    }

    private static void failure(Exception e, boolean connecting, boolean expired) {
        String reason = switch (e) {
            case UnknownHostException ignored -> "DNS lookup failed";
            case SocketTimeoutException ignored -> connecting ? "connect timeout" : "read timeout";
            default -> connecting ? "connection failed" : "query failed";
        };
        try {
            DebugType.Network.printException(e, "[W125] " + reason + (expired ? "; reply expired" : ""), LogSeverity.Error);
        } catch (RuntimeException | LinkageError ignored) {
            // 同 log。
        }
    }

    private static final class Fetch implements Runnable {
        final String endpoint;
        final long submitted = System.nanoTime();
        volatile boolean cancelled;
        Proof proof;
        byte[] bytes;
        int length;
        boolean connecting, complete;
        Exception error;

        Fetch(String endpoint) { this.endpoint = endpoint; }
        boolean expired() { return System.nanoTime() - submitted >= 5_000_000_000L; }

        @Override public void run() {
            try {
                if (cancelled || expired()) return;
                var conn = (HttpURLConnection) URI.create(endpoint).toURL().openConnection();
                try {
                    conn.setConnectTimeout(3000);
                    conn.setReadTimeout(3000);
                    if (cancelled || expired()) return;
                    connecting = true;
                    conn.connect();
                    connecting = false;
                    if (cancelled || expired()) return;
                    try (var in = conn.getInputStream()) {
                        bytes = new byte[MAX_BYTES + 1];
                        while (!cancelled && !expired()) {
                            int n = in.read(bytes, length, bytes.length - length);
                            if (n < 0) { complete = true; return; }
                            length += n;
                            if (length > MAX_BYTES) throw new IOException("listing reply exceeds 16 KiB");
                        }
                    }
                } finally {
                    conn.disconnect();
                }
            } catch (Exception e) {
                error = e;
            }
        }
    }
}
