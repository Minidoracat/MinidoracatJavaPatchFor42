package zombie.mdc;

import java.util.HashMap;
import java.util.Locale;

import zombie.characters.Faction;
import zombie.debug.DebugLog;
import zombie.iso.areas.SafeHouse;
import zombie.worldMap.UIWorldMap;
import zombie.worldMap.symbols.SymbolsRenderData;
import zombie.worldMap.symbols.WorldMapBaseSymbol;
import zombie.worldMap.symbols.WorldMapSymbols;

/**
 * W117 地圖分享標記的查詢記憶（client；docs/patches.md 2dy）。
 *
 * <p>原版 {@code SymbolsRenderData.renderMain} 每畫一次小地圖或世界地圖，對每一則標記呼叫
 * {@code WorldMapSymbols.isSymbolVisible}→{@code WorldMapBaseSymbol.isVisible}。分享給陣營或安全屋的標記，每則要呼叫
 * {@code Faction.getPlayerFaction(名字)}、{@code SafeHouse.hasSafehouse(名字)} 各 1 或 3 次，每次從頭掃全部陣營與安全屋。
 * 名字只有自己與幾十位作者，同一次 renderMain 裡同一個名字的答案都一樣，卻被重算上千次。
 *
 * <p>做法：
 * <ul>
 * <li>{@code renderMain} 方法頭呼叫 {@link #enter}，世代加一。</li>
 * <li>{@code renderMain} 內唯一的 {@code isSymbolVisible} 改道到 {@link #isSymbolVisible}：照原版先判尺寸，再在 try/finally
 * 範圍內呼叫原版 {@code isVisible}。</li>
 * <li>{@code isVisible} 內 3 個 {@code getPlayerFaction}、3 個 {@code hasSafehouse} 改道到同名方法：在這個範圍內，同一世代
 * 第一次查某個名字照原版算並記下，之後直接回記下的值；範圍外（hitTest、Lua、別的執行緒）照原版。</li>
 * </ul>
 *
 * <p>等價依據：兩個查詢只讀陣營與安全屋清單，答案只取決於名字內容與清單當下的狀態；記憶的壽命是一次 renderMain，填入到讀出
 * 之間只跑迴圈本體，不改這兩份清單。所以同一迴圈內同名查詢的結果與每次重查相同，求值順序與原版逐呼叫相同。
 *
 * <p>每 {@value #SAMPLE_EVERY} 次命中抽 1 次重查原版，不同就本次啟動永久回原版。{@code -Dmdc.mapSymbolMemo=on|verify|off}：
 * verify 每次命中都重查、回原版的值；off 全走原版。只在第一個呼叫 {@link #enter} 的執行緒（主執行緒）運作。
 */
public final class MapSymbolMemo {

    static final int MODE_OFF = 0;
    static final int MODE_ON = 1;
    static final int MODE_VERIFY = 2;
    static final String RAW_MODE = System.getProperty("mdc.mapSymbolMemo");
    static final int MODE = parseMode(RAW_MODE);
    static final int SAMPLE_EVERY = 1024;
    /** 表超過這麼多個名字就整張清掉（正式服 12-06 約 40 個）。 */
    static final int MAX_NAMES = 4096;
    private static final long BEAT_INTERVAL_MS = 300_000L;

    private static final HashMap<String, Slot> FACTIONS = new HashMap<>();
    private static final HashMap<String, Slot> HOUSES = new HashMap<>();
    private static long gen;
    private static boolean inLoop;
    private static Thread owner;
    private static boolean disabled;
    private static boolean announced;
    private static long nextBeatMs;
    private static int sampleCountdown = SAMPLE_EVERY;

    static long renders;
    static long hits;
    static long scans;
    static long sampled;
    static long mismatches;
    static long foreignThread;

    private MapSymbolMemo() {}

    static int parseMode(String raw) {
        if (raw == null) {
            return MODE_ON;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "off", "0" -> MODE_OFF;
            case "verify", "2" -> MODE_VERIFY;
            default -> MODE_ON;
        };
    }

    /** renderMain 方法頭：換世代，上一次 renderMain 記下的答案全部作廢。 */
    public static void enter(SymbolsRenderData data) {
        if (!announced) {
            announce();
        }
        if (MODE == MODE_OFF || disabled) {
            return;
        }
        Thread current = Thread.currentThread();
        if (owner == null) {
            owner = current;
        } else if (owner != current) {
            foreignThread++;
            return;
        }
        gen++;
        renders++;
        beat();
    }

    /** renderMain 內的 {@code symbols.isSymbolVisible(ui, symbol)}。 */
    public static boolean isSymbolVisible(WorldMapSymbols symbols, UIWorldMap ui, WorldMapBaseSymbol symbol) {
        // 原版 WorldMapSymbols.isSymbolVisible 的尺寸門檻（package-private，SmokeCheck 鎖它的本體）：寬先判、小於 10 就不判高；NaN 照原版放行
        if (symbol.widthScaled(ui) < 10.0F || symbol.heightScaled(ui) < 10.0F) {
            return false;
        }
        if (MODE == MODE_OFF || disabled || Thread.currentThread() != owner) {
            return symbol.isVisible(ui);
        }
        inLoop = true;
        try {
            return symbol.isVisible(ui);
        } finally {
            inLoop = false;
        }
    }

    /** isVisible 內的 {@code Faction.getPlayerFaction(name)}。 */
    public static Faction getPlayerFaction(String name) {
        if (!usable(name)) {
            return Faction.getPlayerFaction(name);
        }
        Slot slot = slot(FACTIONS, name);
        if (slot.gen != gen) {
            Faction value = Faction.getPlayerFaction(name);
            slot.value = value;
            slot.gen = gen;
            scans++;
            return value;
        }
        hits++;
        if (!audit()) {
            return (Faction) slot.value;
        }
        Faction fresh = Faction.getPlayerFaction(name);
        compare(slot.value, fresh, "faction");
        return fresh;
    }

    /** isVisible 內的 {@code SafeHouse.hasSafehouse(name)}。 */
    public static SafeHouse hasSafehouse(String name) {
        if (!usable(name)) {
            return SafeHouse.hasSafehouse(name);
        }
        Slot slot = slot(HOUSES, name);
        if (slot.gen != gen) {
            SafeHouse value = SafeHouse.hasSafehouse(name);
            slot.value = value;
            slot.gen = gen;
            scans++;
            return value;
        }
        hits++;
        if (!audit()) {
            return (SafeHouse) slot.value;
        }
        SafeHouse fresh = SafeHouse.hasSafehouse(name);
        compare(slot.value, fresh, "safehouse");
        return fresh;
    }

    /** 只有 owner 執行緒、在 renderMain 迴圈的 isVisible 內、名字不是 null、還沒停用時才記。 */
    private static boolean usable(String name) {
        return inLoop && name != null && !disabled && Thread.currentThread() == owner;
    }

    private static Slot slot(HashMap<String, Slot> table, String name) {
        Slot slot = table.get(name);
        if (slot == null) {
            if (table.size() >= MAX_NAMES) {
                table.clear();
            }
            slot = new Slot();
            table.put(name, slot);
        }
        return slot;
    }

    /** 這次命中要不要重查原版：verify 每次都查；on 每 SAMPLE_EVERY 次查 1 次。 */
    private static boolean audit() {
        if (MODE == MODE_VERIFY) {
            return true;
        }
        if (--sampleCountdown > 0) {
            return false;
        }
        sampleCountdown = SAMPLE_EVERY;
        return true;
    }

    private static void compare(Object remembered, Object fresh, String kind) {
        sampled++;
        if (remembered != fresh) {
            mismatches++;
            disabled = true;
            inLoop = false;
            log("mismatch kind=" + kind + " -> disabled until restart; " + counters());
        }
    }

    private static void announce() {
        announced = true;
        nextBeatMs = System.currentTimeMillis() + BEAT_INTERVAL_MS;
        log("active mode=" + (MODE == MODE_VERIFY ? "verify" : MODE == MODE_OFF ? "off" : "on")
                + (RAW_MODE == null ? "" : " (-Dmdc.mapSymbolMemo=" + RAW_MODE + ")") + " sampleEvery=" + SAMPLE_EVERY);
    }

    private static void beat() {
        long now = System.currentTimeMillis();
        if (now < nextBeatMs) {
            return;
        }
        nextBeatMs = now + BEAT_INTERVAL_MS;
        log(counters());
    }

    /** 只記計數，不記名字（公開 log）。 */
    static String counters() {
        return "renders=" + renders + " hits=" + hits + " scans=" + scans + " sampled=" + sampled + " mismatches=" + mismatches
                + " foreignThread=" + foreignThread + " disabled=" + disabled;
    }

    private static void log(String message) {
        try {
            DebugLog.log("[MinidoracatJavaPatch][MapSymbolMemo] " + message);
        } catch (RuntimeException | LinkageError ignored) {
            // 診斷行寫不出來也不能讓例外回到畫面路徑。
        }
    }

    static boolean isDisabled() {
        return disabled;
    }

    static boolean isInLoop() {
        return inLoop;
    }

    /** 行為測試用：下一次命中前還要幾次命中才抽樣（Integer.MAX_VALUE＝不抽）。 */
    static void sampleCountdownForTest(int n) {
        sampleCountdown = n;
    }

    /** 一個名字在某一世代的答案。 */
    static final class Slot {
        long gen = -1L;
        Object value;
    }
}
