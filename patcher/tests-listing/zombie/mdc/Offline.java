package zombie.mdc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.*;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.nio.charset.StandardCharsets;
import java.security.Security;
import java.util.Arrays;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

// All modes use the same in-memory transport. No URLConnection here owns a socket.
public final class Offline extends InetAddressResolverProvider implements InetAddressResolver {
    static final String HOST = "b.projectzomboid.com";
    static volatile Sample current;
    static volatile Throwable uncaught;
    static Thread main;
    static final AtomicInteger active = new AtomicInteger();
    static final class Sample {
        final String id;
        final int dnsDelay, readDelay;
        final AtomicInteger requests = new AtomicInteger(), writes = new AtomicInteger();
        final CountDownLatch registrationStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        int codes;
        volatile Thread io, registration;
        volatile String query;
        volatile int dns, peak, readTimeout = -1, connectTimeout = -1, closed;
        volatile long dnsNs, dnsTicks, begin, startTick, ioNs, ioTicks;
        Sample(String id) {
            this.id = id;
            dnsDelay = switch (id) {
                case "slow" -> 3250;
                case "heldDns", "slowUnknown" -> 5350;
                case "unknownIpChange" -> 600;
                default -> 0;
            };
            readDelay = switch (id) {
                case "late" -> 5350;
                case "readSlow", "unchanged", "ipChange", "optionChange", "descriptionChange", "burst",
                        "privateFlip", "adminFlip", "resetFlip", "debugFlip", "threadFlip", "threadClose",
                        "queuedQuit", "restart", "replace", "shutdown", "close" -> 600;
                case "delayedPickup" -> 10;
                case "readyThenClose" -> 15;
                default -> 0;
            };
        }
        void verifyRegistration() throws InterruptedException {
            // This observer is outside the measured loop; starting openUrl does not imply it has run yet.
            if (!registrationStarted.await(1, TimeUnit.SECONDS)) throw new AssertionError("registration missing: " + id);
            registration.join(1000);
            assert !registration.isAlive() && query.contains("name=Listing&description=Demo&")
                    && query.contains("&players=0&hostname=192.0.2.41&ip=192.0.2.41&") : "registration " + id;
        }
        String body() {
            if (id.equals("emptyQuery")) return "";
            if (id.equals("drip")) return "x".repeat(25000);
            String body = "allowed=" + !id.equals("denied") + "<br>updateTick=" + (id.equals("afterRestart") ? 350 : 45000) + "<br>updatePlayerTick="
                    + (id.equals("malformed") ? "broken" : "15000") + "<br>ip="
                    + (id.equals("local") ? "127.0.0.1" : "192.0.2.41") + "\n";
            if (id.equals("limit") || id.equals("oversize"))
                return body + "<br>" + "x".repeat(16380 - body.length() + (id.equals("oversize") ? 1 : 0));
            return body;
        }
    }

    // InetAddress substitutes loopback if the localhost probe throws UnknownHostException.
    private static final class StopAtLookup extends Error {}
    public String name() { return "listing-offline"; }
    public InetAddressResolver get(Configuration conf) { return this; }
    public String lookupByAddress(byte[] address) throws UnknownHostException { throw new UnknownHostException(); }
    public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
        if (host.equals("localhost")) throw new StopAtLookup();
        // The original registration (not the query) calls getLocalHost. Never resolve the real host.
        if (!host.equals(HOST)) {
            if (Arrays.stream(Thread.currentThread().getStackTrace()).noneMatch(f -> f.getMethodName().equals("getMacAddress")))
                throw new AssertionError("unplanned lookup");
            return Stream.of(InetAddress.getByAddress("offline", new byte[]{(byte)192, 0, 2, 44}));
        }
        Sample s = current;
        assert Thread.currentThread() == s.io;
        s.dns++;
        long t = System.nanoTime(), ticks = MainLoopWatchdog.tickCount();
        delay(s.dnsDelay);
        s.dnsNs = System.nanoTime() - t;
        s.dnsTicks = MainLoopWatchdog.tickCount() - ticks;
        if (s.id.equals("unknown") || s.id.equals("slowUnknown") || s.id.equals("unknownIpChange")) throw new UnknownHostException("injected");
        return Stream.of(InetAddress.getByAddress(host, new byte[]{(byte)192, 0, 2, 42}));
    }
    static void delay(int ms) {
        if (ms == 0) return;
        try { Thread.sleep(ms); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
    static void install() throws Exception {
        main = Thread.currentThread();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> { uncaught = ex; ex.printStackTrace(); });
        Security.setProperty("networkaddress.cache.ttl", "0");
        Security.setProperty("networkaddress.cache.negative.ttl", "0");
        if (System.getProperty("jdk.net.hosts.file") != null || ServiceLoader.load(InetAddressResolverProvider.class)
                .findFirst().orElseThrow().getClass() != Offline.class) throw new AssertionError("resolver missing");
        URLStreamHandler handler = new URLStreamHandler() {
            protected URLConnection openConnection(URL url) {
                if (!url.getHost().equals(HOST) || !url.getProtocol().equals("https")) throw new AssertionError("unexpected endpoint");
                return switch (url.getPath()) {
                    case "/scripts/serverVar.php" -> new Response(url, current);
                    case "/scripts/write.php" -> new Registration(url, current);
                    case "/scripts/updatePlayers.php" -> {
                        if (!current.id.equals("players")) throw new AssertionError("unexpected player update");
                        yield new Registration(url, current);
                    }
                    default -> throw new AssertionError("unexpected path");
                };
            }
        };
        URL.setURLStreamHandlerFactory(p -> p.equals("http") || p.equals("https") ? handler : null);
        try {
            InetAddress.getByName("localhost");
            throw new AssertionError("resolver guard bypassed");
        } catch (StopAtLookup expected) { /* No platform resolver was selected. */ }
        // Check the selected HTTPS handler before any game code can use it.
        try {
            URI.create("https://offline.invalid/").toURL().openConnection();
            throw new AssertionError("handler bypassed");
        } catch (AssertionError e) {
            if (!"unexpected endpoint".equals(e.getMessage())) throw e;
        }
    }

    static final class Response extends HttpURLConnection {
        final Sample s;
        boolean ended;
        public boolean usingProxy() { return false; }
        public void disconnect() { end(); connected = false; }
        Response(URL url, Sample s) {
            super(url);
            this.s = s;
            s.io = Thread.currentThread();
            s.begin = System.nanoTime();
            s.startTick = MainLoopWatchdog.tickCount();
            s.peak = Math.max(s.peak, active.incrementAndGet());
            if (s.requests.incrementAndGet() != 1 || s.peak != 1) throw new AssertionError("duplicate query");
        }
        void end() {
            if (ended) return;
            ended = true;
            assert Thread.currentThread() == s.io;
            s.ioTicks = MainLoopWatchdog.tickCount() - s.startTick;
            s.ioNs = System.nanoTime() - s.begin;
            assert active.decrementAndGet() == 0;
        }
        public void connect() throws IOException {
            s.connectTimeout = getConnectTimeout();
            s.readTimeout = getReadTimeout();
            try {
                if (new InetSocketAddress(url.getHost(), 443).isUnresolved()) throw new UnknownHostException("injected");
                if (s.id.equals("connect")) {
                    delay(getConnectTimeout());
                    throw new SocketTimeoutException("injected connect");
                }
                connected = true;
            } catch (IOException e) {
                end();
                throw e;
            }
        }
        public InputStream getInputStream() {
            assert connected && Thread.currentThread() == s.io;
            return new InputStream() {
                final InputStream data = new ByteArrayInputStream(s.body().getBytes(StandardCharsets.UTF_8));
                boolean first = true;
                public int read() { throw new AssertionError("expected buffered read"); }
                public int read(byte[] bytes, int start, int length) throws IOException {
                    assert Thread.currentThread() == s.io;
                    if (s.id.equals("oversize")) assert length <= 16385;
                    if (first) {
                        first = false;
                        if (s.id.equals("read")) {
                            // Vanilla has no method-level read timeout: inject the same exception from the peer.
                            delay(s.readTimeout == 0 ? 3000 : s.readTimeout);
                            end();
                            throw new SocketTimeoutException("injected read");
                        }
                        delay(s.readDelay); // 'late' deliberately ignores the client timeout.
                    }
                    if (s.id.equals("drip")) { delay(300); length = 1; }
                    int count = data.read(bytes, start, length);
                    if (count == -1) end();
                    return count;
                }
                public void close() { s.closed++; end(); }
            };
        }
    }

    static final class Registration extends HttpURLConnection {
        final Sample s;
        Registration(URL url, Sample s) {
            super(url);
            this.s = s;
            s.registration = Thread.currentThread();
            assert s.registration != main && s.registration.getName().equals("openUrl");
            assert s.registration.getThreadGroup() == zombie.core.ThreadGroups.Workers && !s.registration.isDaemon();
            assert url.getPath().endsWith("/updatePlayers.php") == s.id.equals("players");
            assert active.get() == 0;
            s.query = url.getQuery();
            s.registrationStarted.countDown();
        }
        public void connect() { connected = true; }
        public boolean usingProxy() { return false; }
        public void disconnect() { connected = false; }
        public int getResponseCode() throws IOException {
            assert getConnectTimeout() == 15000 && getReadTimeout() == 15000;
            if (++s.codes == 1 && s.writes.incrementAndGet() != 1) throw new AssertionError("duplicate registration");
            return switch (s.id) {
                case "broken" -> throw new IOException("injected transport");
                case "redirect" -> 302;
                case "forbidden", "heldFailure" -> 403;
                case "badCode" -> -1;
                case "changedCode" -> s.codes == 1 ? 403 : 200;
                default -> 200;
            };
        }
        public InputStream getErrorStream() { return getInputStream(); }
        public InputStream getInputStream() {
            if (s.id.equals("heldAck") || s.id.equals("heldFailure")) {
                try {
                    if (!s.release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release missing");
                } catch (InterruptedException e) { throw new AssertionError(e); }
            }
            String text = switch (s.id) {
                case "mixed" -> "Success";
                case "extra" -> "SUCCESS!";
                case "blank", "redirect" -> "";
                case "padded" -> " \r\nSUCCESS\t ";
                default -> "SUCCESS";
            };
            return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
