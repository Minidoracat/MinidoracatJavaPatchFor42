package zombie.mdc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

import zombie.Lua.Event;
import zombie.Lua.LuaEventManager;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.component.CharacterInputComponent;
import zombie.debug.DebugLog;
import zombie.network.GameServer;

/**
 * 伺服器上每隻動物每幀白做的兩件事（2026-12-26；docs/patches.md 2es、2et）。兩個開關各自獨立，結果都和原版相同。
 *
 * <p><b>W136 動物不查鍵盤</b>（{@code -Dmdc.animalInputSkip}）：動物繼承玩家的 {@code CharacterInputComponent}，{@code frameStep()} 每幀
 * 更新 11 個按鍵計時器（各讀一次系統時間、查幾次按鍵）。伺服器沒有鍵盤，結果恆為「沒按」；有模組設過三個 force 旗標時照原版更新，讓原版清掉。
 * {@code frameStep} 唯一的 {@code updateToggleButtons()} 同形改道到 {@link #updateToggleButtons}，動物不呼叫；其他元件與玩家不動。
 *
 * <p><b>W137 推不動的小動物不找鄰居</b>（{@code -Dmdc.smallAnimalSeparateSkip}）：{@code IsoMovingObject.separate()} 掃 9 格找重疊的角色把自己推開，
 * 但種類定義 {@code collidable=false}（雞、兔、鼠、浣熊、火雞、仔豬、羔羊…）的動物 {@code isPushedByForSeparate} 恆為 false，掃到了也不移動。
 * 剩下的效果只有兩個：觸發 Lua 事件 {@code OnCharacterCollide}，以及碰到可推動物件（{@code IsoPushableObject}）時登記碰撞。有模組監聽這個事件，
 * 或世界裡有可推動物件時照原版掃。別人掃到牠（玩家、殭屍、大型動物的 {@code separate}）完全不變。
 *
 * <p>兩個開關：預設 on；{@code 0|off} 原版；需重啟。客戶端不生效。
 */
public final class AnimalUpdateCuts {

    static final boolean INPUT_ON = enabled(System.getProperty("mdc.animalInputSkip"));
    static final boolean SEPARATE_ON = enabled(System.getProperty("mdc.smallAnimalSeparateSkip"));

    private static final String TAG = "[MinidoracatJavaPatch][AnimalUpdateCuts] ";

    private static boolean inputLogged, separateLogged, scanLogged;
    private static Event collide;

    static boolean enabled(String raw) {
        if (raw == null) {
            return true;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return !v.equals("0") && !v.equals("off");
    }

    /** {@code CharacterInputComponent.frameStep()} 唯一的 {@code updateToggleButtons()}。 */
    public static void updateToggleButtons(CharacterInputComponent c) {
        if (INPUT_ON && GameServer.server && c.getECSOwnerEntity() instanceof IsoAnimal && !c.isForceAim() && !c.isForceRun() && !c.isForceSprint()) {
            if (!inputLogged) {
                inputLogged = true;
                log("W136 首次生效：動物不更新按鍵狀態（-Dmdc.animalInputSkip=0|off 原版）");
            }
            return;
        }
        c.updateToggleButtons();
    }

    /** {@code IsoAnimal.updateInternal()} 的兩個 {@code separate()}（客戶端與伺服器分支各一）。 */
    public static void separate(IsoAnimal a) {
        if (SEPARATE_ON && GameServer.server && !a.adef.collidable) {
            if (!scanHasEffect(a)) {
                if (!separateLogged) {
                    separateLogged = true;
                    log("W137 首次生效：推不動的小動物不找鄰居（-Dmdc.smallAnimalSeparateSkip=0|off 原版）");
                }
                return;
            }
            if (!scanLogged) {
                scanLogged = true;
                log("W137 照原版找鄰居：有模組監聽 OnCharacterCollide，或世界裡有可推動物件");
            }
        }
        a.separate();
    }

    /** 推不動的動物掃鄰居仍有的效果：有人監聽 {@code OnCharacterCollide}，或世界裡有可推動物件。 */
    static boolean scanHasEffect(IsoAnimal a) {
        Event e = collide;
        if (e == null) {
            HashMap<String, Event> events = new HashMap<>();
            LuaEventManager.getEvents(new ArrayList<>(), events);
            collide = e = events.get("OnCharacterCollide");
        }
        return e == null || !e.callbacks.isEmpty() || !a.getCell().getPushableObjectList().isEmpty();
    }

    private static void log(String s) {
        try {
            DebugLog.log(TAG + s);
        } catch (RuntimeException | LinkageError ignored) {
            // 日誌鏈壞掉不影響動物更新
        }
    }

    private AnimalUpdateCuts() {}
}
