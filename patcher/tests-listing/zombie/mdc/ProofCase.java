package zombie.mdc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import zombie.core.Core;
import zombie.core.logger.LoggerManager;
import zombie.debug.DebugLog;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.util.PublicServerUtil;
import static zombie.mdc.ListingCase.*;

/** Non-debug component test. Read the game's log file, not a console imitation. */
final class ProofCase {
    private static final List<String> expected = new ArrayList<>();
    private static int seq;
    private static String registration;

    private static Offline.Sample query(String id, boolean applied) throws Exception {
        var s = Offline.current = new Offline.Sample(id);
        stamp.setLong(null, 0);
        sent.setInt(null, -1);
        GameServer.ip = "192.0.2.99";
        if (id.equals("startup")) {
            PublicServerUtil.init();
            PublicServerUtil.insertOrUpdate();
        } else {
            PublicServerUtil.update();
            if (on) {
                expected.add(++seq + " start");
                Thread fetch = (Thread) worker.get(null);
                fetch.join(4500);
                assert !fetch.isAlive() && fetch == s.io;
                if (id.equals("invalidate")) {
                    options.isPublic.setValue(false);
                    options.isPublic.setValue(true);
                }
                PublicServerUtil.update();
                if (applied) expected.add(seq + " applied");
            }
        }
        assert s.requests.get() == 1 && s.peak == 1 && !occupied() && Offline.active.get() == 0;
        assert (s.io == Offline.main) == (!on || id.equals("startup"));
        assert PublicServerUtil.isEnabled() == applied : id;
        boolean write = applied && !id.equals("local") && !id.equals("beforeDispatch");
        assert sent.getInt(null) == (write ? 0 : -1) : id;
        if (write) {
            assert s.registrationStarted.await(2, TimeUnit.SECONDS);
            if (registration == null) registration = s.query;
            assert registration.equals(s.query) : id;
        } else assert s.registration == null && s.writes.get() == 0 : id;
        return s;
    }

    private static void finish(Offline.Sample s, int number, int http, int ack, int calls) throws Exception {
        s.release.countDown();
        s.verifyRegistration();
        assert s.codes == calls && s.writes.get() == 1 && Offline.uncaught == null : s.id;
        if (on && number > 0) expected.add(number + " result http=" + http + " ack=" + ack);
    }

    private static void attempt(String id, int http, int ack, int calls) throws Exception {
        var s = query(id, true);
        finish(s, seq, http, ack, calls);
    }

    private static void players() throws Exception {
        var s = Offline.current = new Offline.Sample("players");
        field(PublicServerUtil.class, "timestampForPlayerUpdate").setLong(null, 0);
        sent.setInt(null, -1);
        PublicServerUtil.updatePlayerCountIfChanged();
        assert s.registrationStarted.await(2, TimeUnit.SECONDS);
        s.registration.join(2000);
        assert !s.registration.isAlive() && s.codes == 2 && s.writes.get() == 1 && s.requests.get() == 0;
        assert !s.query.contains("name=Listing") && s.query.contains("players=0&");
    }

    static void run() throws Exception {
        var out = System.out;
        assert !Core.debug && debug.getValue();
        DebugLog.getInstance().init();
        DebugLog.getInstance().loadDebugConfig(null);
        options.isPublic.setValue(true);
        options.publicName.setValue("Listing");
        options.publicDescription.setValue("Demo");
        finish(query("startup", true), 0, 200, 1, 2);
        // The vanilla reference is shared only inside this run's disposable directory.
        var baseline = Path.of("../registration.sha256");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(registration.getBytes(StandardCharsets.UTF_8));
        if (mode.equals("vanilla")) Files.write(baseline, digest);
        else {
            assert MessageDigest.isEqual(Files.readAllBytes(baseline), digest);
            assert ListingQuery.invoker("direct", x -> {}).getClass() == zombie.util.Lambda.invoker("direct", x -> {}).getClass();
        }
        query("denied", false);
        query("emptyQuery", false);
        query("local", true);
        query("beforeDispatch", true);
        finish(query("startup", true), 0, 200, 1, 2);
        if (on) query("invalidate", false);
        query("read", false);
        attempt("padded", 200, 1, 2);
        attempt("forbidden", 403, 0, 3);
        players();
        attempt("redirect", 302, 0, 3);
        for (String id : List.of("mixed", "extra", "blank")) attempt(id, 200, 0, 3);
        attempt("badCode", 0, 0, 3);
        attempt("broken", 0, 0, 1);
        attempt("changedCode", 403, 0, 2);
        var old = query("heldAck", true);
        int first = seq;
        attempt("forbidden", 403, 0, 3);
        players();
        finish(old, first, 200, 1, 2);
        old = query("heldFailure", true);
        first = seq;
        attempt("ok", 200, 1, 2);
        finish(old, first, 403, 0, 3);
        old = query("heldAck", true);
        ServerMap.instance.QueueQuit();
        restart();
        attempt("forbidden", 403, 0, 3);
        finish(old, 0, 200, 1, 2);
        attempt("ok", 200, 1, 2);

        Path log = Path.of(LoggerManager.getLogFilePath("DebugLog-server"));
        List<String> lines = Files.readAllLines(log);
        String prefix = "> [W125] periodic seq=";
        List<String> actual = new ArrayList<>();
        for (String line : lines) {
            if (!line.contains("[W125] periodic")) continue;
            assert line.contains("LOG  : General") && line.contains(prefix) && line.endsWith(".") : line;
            actual.add(line.substring(line.indexOf(prefix) + prefix.length(), line.length() - 1));
        }
        assert actual.equals(expected) : "expected=" + expected + " observed=" + actual;
        assert lines.stream().filter(l -> l.contains("responded 403: SUCCESS")).count() == 4;
        assert lines.stream().anyMatch(l -> l.contains("responded 200: Success"));
        assert lines.stream().anyMatch(l -> l.contains("injected transport"));
        assert lines.stream().anyMatch(l -> l.contains(on ? "[W125] read timeout" : "timeout trying to connect to public server list"));
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.contains(prefix) || line.contains("[W125] read timeout")) {
                if (line.contains("[W125] read timeout") && !line.startsWith("[")) out.println("PROOF_LOG " + lines.get(i - 1));
                out.println("PROOF_LOG " + line);
            }
        }
        out.println("PROOF mode=" + mode + " debug=" + Core.debug + " seq=" + seq + " events=" + actual.size()
                + " log=" + log.getFileName() + " queryBytesEqual=true");
    }
}
