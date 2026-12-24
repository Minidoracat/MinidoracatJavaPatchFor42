package zombie.mdc;

/** 讓 {@code zombie.characters.animals.HutchUnloadGuardTest} 讀到 helper 的 package-private 成員；vanilla 模式不會載入它呼叫的 helper。 */
public final class HutchUnloadGuardAccess {
    public static final long INTERVAL_NS = 5L * 60L * 1_000_000_000L;

    public static boolean enabled() {
        return HutchUnloadGuard.ENABLED;
    }

    public static boolean parse(String raw) {
        return HutchUnloadGuard.parseEnabled(raw);
    }

    public static void report(String what, long now) {
        HutchUnloadGuard.report(what, now);
    }

    public static long cancelled() {
        return HutchUnloadGuard.cancelledForTest();
    }

    public static long atDoor() {
        return HutchUnloadGuard.atDoorForTest();
    }

    public static long anomalies() {
        return HutchUnloadGuard.anomaliesForTest();
    }

    private HutchUnloadGuardAccess() {}
}
