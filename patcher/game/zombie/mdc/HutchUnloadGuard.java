package zombie.mdc;

import zombie.ai.states.animals.AnimalFollowWallState;
import zombie.ai.states.animals.AnimalPathFindState;
import zombie.ai.states.animals.AnimalWalkState;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.animals.behavior.BaseAnimalBehavior;
import zombie.characters.animals.behavior.BehaviorAction;
import zombie.debug.DebugLog;
import zombie.iso.objects.IsoHutch;

/**
 * W133 區塊卸載時，正要進雞舍的動物不再同時存進雞舍（docs/patches.md 2ep，issue #13）。
 *
 * <p><b>原版缺陷</b>：{@code AnimalPopulationManager.removeChunkFromWorld} 對格子上的每隻動物先 {@code n_addAnimal}（存進
 * 區塊外的動物資料），再 {@code setDefaultState()}。切狀態會跑走路類狀態的 {@code exit}，它呼叫 {@code doBehaviorAction()}：
 * 待辦是 {@code ENTERHUTCH}、又站在雞舍門口時，當場 {@code addAnimalInside} 再把自己移出格子。同一隻於是存了兩份；格子清單
 * 少一筆，外層用索引走訪，跳過下一隻，那一隻兩邊都沒存。
 *
 * <p><b>手術</b>：方法內唯一的 {@code invokevirtual IsoAnimal.setDefaultState()V} 同形改道 {@link #setDefaultState}。待辦是
 * {@code ENTERHUTCH} 時先取消，結果和原版雞舍拒收後相同（{@code isDoingBehavior=false}＋{@code resetBehaviorAction()}），再照
 * 原版切狀態。其他待辦不碰。動物留在外面那一份，載回後照原版重新走進雞舍。
 *
 * <p>{@code cancelled} 是取消的待辦數，{@code atDoor} 是其中符合原版進雞舍條件的次數（上限：同格連著兩隻時原版會跳過後一隻，
 * 剩下的位置都被佔住時原版也會拒收）。前 {@value #LOG_BURST} 筆逐筆印，之後每 5 分鐘最多一行累計。kill switch
 * {@code -Dmdc.hutchUnloadGuard=0|off}：照原版（需重啟）。
 */
public final class HutchUnloadGuard {
    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.hutchUnloadGuard"));
    private static final String TAG = "[MinidoracatJavaPatch][HutchUnloadGuard] ";
    static final int LOG_BURST = 20;
    static final long LOG_INTERVAL_NS = 5L * 60L * 1_000_000_000L;

    // 區塊只在主執行緒卸載：計數單執行緒寫。
    private static long cancelled;
    private static long atDoor;
    private static long anomalies;
    private static boolean announced;
    private static boolean unreported;
    private static int linesLogged;
    private static long lastLineNs;

    private HutchUnloadGuard() {
    }

    static boolean parseEnabled(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** {@code removeChunkFromWorld} 內 {@code setDefaultState} 的改道目標。原版呼叫不包 try：它的例外照原版外拋。 */
    public static void setDefaultState(IsoAnimal animal) {
        if (!announced) {
            announced = true;
            say("首次生效（-Dmdc.hutchUnloadGuard=0|off 照原版）mode=" + (ENABLED ? "on" : "off"));
        }
        if (ENABLED) {
            cancelEnterHutch(animal);
            if (unreported) {
                report("total", System.nanoTime());
            }
        }
        animal.setDefaultState();
    }

    private static void cancelEnterHutch(IsoAnimal animal) {
        try {
            BaseAnimalBehavior behavior = animal.getBehavior();   // 建構到一半的動物可能是 null
            if (behavior == null || !behavior.isDoingBehavior || behavior.behaviorAction != BehaviorAction.ENTERHUTCH) {
                return;
            }
            Object hutch = behavior.behaviorObject;
            behavior.setDoingBehavior(false);
            behavior.resetBehaviorAction();
            cancelled++;
            boolean entering = vanillaWouldEnter(animal, hutch);   // 取消之後才算：計數出錯也不會多一份
            if (entering) {
                atDoor++;
            }
            report("cancel animal=" + animal.getAnimalID() + " door=" + entering, System.nanoTime());
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            report("anomaly reason=" + e.getClass().getSimpleName(), System.nanoTime());
        }
    }

    /** 切狀態時只有三個走路類狀態的 {@code exit} 會跑待辦；其餘是 {@code BaseAnimalBehavior.enterHutch} 的條件。只供計數。 */
    private static boolean vanillaWouldEnter(IsoAnimal animal, Object target) {
        return target instanceof IsoHutch hutch
                && (animal.isCurrentState(AnimalPathFindState.instance())
                        || animal.isCurrentState(AnimalWalkState.instance()) && animal.isLocal()
                        || animal.isCurrentState(AnimalFollowWallState.instance()))
                && hutch.isOpen()
                && hutch.getSquare() != null
                && animal.getCurrentSquare() != null
                && hutch.getAnimalInside().size() < hutch.getMaxAnimals()
                && hutch.getSquare().DistToProper(animal.getCurrentSquare()) < 2.0F;
    }

    /** 前 {@value #LOG_BURST} 行立刻印，之後滿 5 分鐘才印下一行；沒印到的由下一次卸載補印累計。 */
    static void report(String what, long now) {
        if (linesLogged < LOG_BURST) {
            linesLogged++;
        } else if (now - lastLineNs < LOG_INTERVAL_NS) {
            unreported = true;
            return;
        }
        lastLineNs = now;
        unreported = false;
        say(what + " cancelled=" + cancelled + " atDoor=" + atDoor + " anomalies=" + anomalies);
    }

    private static void say(String line) {
        try {
            DebugLog.log(TAG + line);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    // ---- 測試 ----

    static long cancelledForTest() {
        return cancelled;
    }

    static long atDoorForTest() {
        return atDoor;
    }

    static long anomaliesForTest() {
        return anomalies;
    }
}
