package zombie.network;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import se.krka.kahlua.j2se.KahluaTableImpl;
import zombie.characters.IsoPlayer;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.TilePropertyAliasMap;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.BentFences;
import zombie.iso.BrokenFences;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoWorld;
import zombie.iso.sprite.IsoSprite;
import zombie.iso.sprite.IsoSpriteInstance;
import zombie.iso.sprite.IsoSpriteManager;

/**
 * W79 {@code UpdateItemSprite} 伺服器端驗證（SpriteUpdateGuard）行為驗證。走 dist 內手術後的真
 * {@code GameServer.receiveUpdateItemSprite}（同 package 直接呼叫）：真 wire（sprite id、名稱、x、y、z、物件索引、附加圖），
 * 真 {@code IsoCell} 的伺服器分支轉給 {@code ServerMap.instance}，換成記錄 {@code getGridSquare} 呼叫的替身。
 * 看原版跑完後物件的主圖與附加圖，以及轉發給其他連線的那一包（替身收件端記錄 {@code transmitUpdatedSpriteToClients} 寫的內容）。
 * 圍籬表用原版 {@code addBrokenTiles}／{@code addFenceTiles} 餵小表。
 * argv：{@code on}／{@code off}（spriteUpdateRange=off）／{@code observe}／{@code checkoff}（spriteUpdateCheck）／
 * {@code logthrow}（日誌串流一寫就拋例外：判定照做、Error 照常外拋），自驗旗標。
 */
public final class SpriteUpdateGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][SpriteUpdateGuard]";
    /** DebugLog 初始化後會把 System.out 換成自己的 log stream（擷取 log 時一起被收走）：結果行寫到原本的 stdout。 */
    private static final java.io.PrintStream OUT = System.out;

    private static int failed;
    private static int nextId = 900_001;
    /** 內容段的轉發收件端。 */
    private static ObserverConnection observer;
    /** logthrow：日誌串流改拋 OutOfMemoryError（證明 Error 不被吞）。 */
    private static boolean oom;

    public static void main(String[] args) throws Exception {
        zombie.core.random.RandStandard.INSTANCE.init();
        String mode = args.length > 0 ? args[0] : "on";
        boolean wantRange = !"off".equals(mode);
        int wantCheck = "observe".equals(mode) ? 1 : "checkoff".equals(mode) || "off".equals(mode) ? 0 : 2;
        expect("自驗：argv=" + mode + " 與實際旗標相符（range=" + flag() + " check=" + check() + "）",
                flag() == wantRange && ("off".equals(mode) || check() == wantCheck));
        boolean enforce = "on".equals(mode);
        boolean judged = "on".equals(mode) || "observe".equals(mode);
        GameServer.server = true;

        // IsoCell 是 final：用真 IsoCell（伺服器分支轉給 ServerMap.instance），把 ServerMap 換成記錄呼叫的子類別。
        RecordingMap map = alloc(RecordingMap.class);
        map.calls = new ArrayList<>();
        ServerMap.instance = map;
        IsoWorld.instance.currentCell = alloc(IsoCell.class);
        if ("logthrow".equals(mode)) {
            expect("圍籬表反射成功", "ok".equals(accessor("reflectForTest")));
            logThrow(map);
            finish(mode);
            return;
        }
        ByteArrayOutputStream log = captureLog();
        expect("圍籬表反射成功", "ok".equals(accessor("reflectForTest")));

        UdpConnection solo = conn(player((short) 3, "fixer", 100.5F, 200.5F, 0.0F));
        UdpConnection split = conn(player((short) 4, "host", 500.5F, 500.5F, 0.0F), player((short) 5, "couch", 100.5F, 200.5F, 0.0F));
        UdpConnection driver = conn(player((short) 6, "driver", 100.0F, 200.0F, 0.0F));

        // ---- 距離：範圍內照原版取格子 ----
        expectFetched(true, "玩家身旁同一格", solo, 100, 200, 0);
        expectFetched(true, "撞圍籬：車旁沿圍籬（每軸差 20 格，邊界）", driver, 120, 180, 0);
        expectFetched(true, "樓層差 1", solo, 101, 201, 1);
        expectFetched(true, "同機多人：任一位在範圍內就放行", split, 101, 199, 0);

        // ---- 距離：範圍外不取格子（原版會改）----
        int rangeCases = 0;
        expectFetched(!wantRange, "x 差 21 格", solo, 122, 200, 0);
        rangeCases++;
        expectFetched(!wantRange, "遠處（地圖另一頭）", solo, 9000, 9000, 0);
        rangeCases++;
        expectFetched(!wantRange, "樓層差 2", solo, 100, 200, 2);
        rangeCases++;
        expectFetched(!wantRange, "同機多人都不在範圍內", split, 9000, 100, 0);
        rangeCases++;
        expectFetched(!wantRange, "連線上沒有玩家", conn(), 100, 200, 0);
        rangeCases++;
        if (wantRange) {
            expect("距離計數恰 +" + rangeCases, refused() == rangeCases);
            expect("距離 log：refused 帶目標、連線玩家與位置",
                    rows(log).stream().anyMatch(r -> r.contains(TAG + " refused target=9000,9000,0 connectionPlayers=3:fixer"
                            + " at=100.5,200.5,0.0")));
            expect("首次生效行恰一行，帶 check 與 reflect=ok",
                    rows(log).stream().filter(r -> r.contains(" 首次生效 range=on")).count() == 1
                            && rows(log).stream().anyMatch(r -> r.contains(" 首次生效 range=on maxRange=20.0 maxDz=1.5 check="
                            + ("observe".equals(mode) ? "observe" : "checkoff".equals(mode) ? "off" : "on") + " reflect=ok.")));
        } else {
            expect("off：零計數、零 log", refused() == 0 && rows(log).isEmpty());
        }

        // ---- 內容 ----
        fences();
        IsoSprite objA = sprite("t_obj_a");
        IsoSprite objB = sprite("t_obj_b");
        IsoSprite att1 = sprite("t_att_1");
        IsoSprite att2 = sprite("t_att_2");
        IsoSprite att3 = sprite("t_att_3");
        IsoSprite fa0 = sp("t_fa_0");
        IsoSprite faL = sp("t_fa_l");
        IsoSprite faS = sp("t_fa_s");
        IsoSprite fb0a = sp("t_fb_0a");
        IsoSprite fb1a = sp("t_fb_1a");
        IsoSprite fb2b = sp("t_fb_2b");
        IsoSprite fc1 = sp("t_fc_1");
        IsoSprite fd0 = sp("t_fd_0");
        IsoSprite fd1 = sp("t_fd_1");
        IsoSprite fg0 = sp("t_fg_0");
        IsoSprite fg1 = sp("t_fg_1");
        IsoSprite cornerN = sp("t_corner_n");
        IsoSprite cornerW = sp("t_corner_w");
        IsoSprite fe0 = sp("t_fe_0");
        IsoSprite feL = sp("t_fe_l");
        expect("剔除用的 id 查不到 sprite", IsoSpriteManager.instance.getSprite(-1) == null);
        contentSquare(map);
        resetLogWindow();   // 距離段用掉了一部分 log 額度：內容段從新的時間窗開始
        long dropped0 = dropped();

        int contentRefusals = 0;
        // 圍籬：原版表內的轉換
        content(true, enforce, "BrokenFences：完好換成 left", solo, fa0, faL, List.of(), List.of());
        content(true, enforce, "BrokenFences：left 換成 self（倒）", solo, faL, faS, List.of(), List.of());
        content(true, enforce, "BrokenFences：完好換成 right", solo, fa0, sp("t_fa_r"), List.of(), List.of());
        content(false, enforce, "BrokenFences：self 已是終態，再換成 left", solo, faS, faL, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "BrokenFences：損壞圖設回完好（不是可彎圍籬）", solo, faL, fa0, List.of(), List.of());
        contentRefusals++;
        content(true, enforce, "smashFence：同一筆的損壞圖設回可彎圍籬第 0 階的完好圖", solo, feL, fe0, List.of(), List.of());
        content(false, enforce, "損壞圖換成另一筆的可彎圍籬第 0 階", solo, faL, fe0, List.of(), List.of());
        contentRefusals++;
        content(true, enforce, "BentFences：彎一階（stage 0→1）", solo, fb0a, fb1a, List.of(), List.of());
        content(true, enforce, "BentFences：扶正（stage 1→0）", solo, fb1a, fb0a, List.of(), List.of());
        content(true, enforce, "BentFences：同一道跨階、跨位置（reset／smash）", solo, fb0a, fb2b, List.of(), List.of());
        content(true, enforce, "BentFences：南北向的轉角拆分，原物件留 CornerNorthWall 屬性的圖", solo, fd0, cornerN, List.of(), List.of());
        content(false, enforce, "BentFences：南北向的轉角拆分，原物件換成 CornerWestWall 屬性的圖", solo, fd0, cornerW, List.of(), List.of());
        contentRefusals++;
        content(true, enforce, "BentFences：東西向的轉角拆分，原物件留 CornerWestWall 屬性的圖", solo, fg0, cornerW, List.of(), List.of());
        content(false, enforce, "BentFences：東西向的轉角拆分，原物件換成 CornerNorthWall 屬性的圖", solo, fg0, cornerN, List.of(), List.of());
        contentRefusals++;
        IsoObject o = place(fd0, List.of());
        int s = observer.sent.size();
        send(solo, cornerN.id, cornerN.name, 0, List.of(), -1);
        boolean first = o.sprite == cornerN && forwarded(s, o);
        send(solo, fd1.id, fd1.name, 0, List.of(), -1);
        expect("BentFences：轉角拆分的兩包（留下的那一半、再換成同一道的圖）各套用並轉發一次", first && o.sprite == fd1 && forwarded(s + 1, o));
        content(true, enforce, "BentFences：東西向轉角留下的那一半換成同一道的圖", solo, cornerW, fg1, List.of(), List.of());
        content(false, enforce, "BentFences：南北向轉角的另一半換成同一道的圖", solo, cornerW, fd1, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "BentFences：東西向轉角的另一半換成同一道的圖", solo, cornerN, fg1, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "BentFences：轉角單側圖換成另一道圍籬的圖", solo, cornerN, fc1, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "BentFences：換成另一道圍籬的圖", solo, fb0a, fc1, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "可破圍籬換成可彎圍籬的圖", solo, fa0, fb0a, List.of(), List.of());
        contentRefusals++;
        // 原版形狀的轉角：同一張轉角圖在南北向與東西向兩道的第 0 階，兩個半邊本身也在階段表裡；
        // 受損轉角只在東西向那道（兩個半邊不在表裡，第二包要靠 cornerIn），t_fh_10 在東向那道的第 0 階出現兩次（相鄰重複的 entry）
        IsoSprite fhC = sp("t_fh_c");
        IsoSprite fhDc = sp("t_fh_dc");
        content(true, enforce, "原版形狀轉角：南北向拆分，留 CornerNorthWall（半邊也在表裡）", solo, fhC, sp("t_fh_9"), List.of(), List.of());
        content(true, enforce, "原版形狀轉角：東西向拆分，留 CornerWestWall（半邊也在表裡）", solo, fhC, sp("t_fh_10"), List.of(), List.of());
        content(true, enforce, "原版形狀轉角：留下的那一半彎一階", solo, sp("t_fh_9"), sp("t_fh_n2"), List.of(), List.of());
        content(true, enforce, "受損轉角（東西向）：留 CornerWestWall", solo, fhDc, sp("t_fh_dw"), List.of(), List.of());
        content(false, enforce, "受損轉角（東西向）：換成 CornerNorthWall", solo, fhDc, sp("t_fh_dn"), List.of(), List.of());
        contentRefusals++;
        content(true, enforce, "受損轉角留下的那一半換成同一道的圖（那張圖的 entry 列表前面有相鄰重複）", solo, sp("t_fh_dw"), sp("t_fh_10"),
                List.of(), List.of());
        content(false, enforce, "受損轉角留下的那一半換成別道的圖", solo, sp("t_fh_dw"), sp("t_fh_e1"), List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "非圍籬換成相鄰重複 entry 的那張圖", solo, sp("t_fh_dn"), sp("t_fh_10"), List.of(), List.of());
        contentRefusals++;
        resetLogWindow();   // 上面的拒絕已用掉一半的 log 額度：下面要比對的記錄行從新的時間窗開始
        // 主圖：其他換圖
        content(false, enforce, "非圍籬換成圍籬圖", solo, objA, faL, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "換成另一張已登記的圖", solo, objA, objB, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "伺服器物件沒有主圖", solo, null, objB, List.of(), List.of());
        contentRefusals++;
        content(false, enforce, "兩張圖名字都是空字串、id 不同", solo, sprite(""), sprite(""), List.of(), List.of());
        contentRefusals++;
        o = place(objA, List.of());
        s = observer.sent.size();
        send(solo, 77, "", 0, List.of(), -1);
        expect("id 查不到、沒有名字：" + (enforce ? "拒絕、主圖不變、不轉發" : "照原版"),
                enforce ? o.sprite == objA && none(s) : o.sprite != objA);
        contentRefusals++;
        o = place(objA, List.of());
        s = observer.sent.size();
        send(solo, 77, objA.name, 0, List.of(), -1);
        expect("id 查不到、名字和舊圖相同：" + (enforce ? "拒絕、主圖仍是同一張、不轉發" : "照原版"),
                enforce ? o.sprite == objA && none(s) : o.sprite != objA);
        contentRefusals++;
        // 封包不在緩衝區開頭（前面 7 bytes 是別的資料）：絕對位置要從封包開頭算
        o = place(fa0, List.of());
        s = observer.sent.size();
        receive(solo, wire(7, faL.id, faL.name, 100, 200, 0, 0, List.of(), -1));
        expect("封包前面有別的資料：圍籬轉換照樣套用並轉發", o.sprite == faL && forwarded(s, o));
        o = place(objA, List.of());
        s = observer.sent.size();
        receive(solo, wire(7, objB.id, objB.name, 100, 200, 0, 0, List.of(), -1));
        expect("封包前面有別的資料：換成另一張圖" + (enforce ? "照樣拒絕、不轉發" : "照原版"),
                enforce ? o.sprite == objA && none(s) : o.sprite == objB);
        contentRefusals++;
        // 附加圖
        content(true, enforce, "主圖不變、附加圖少一個（清掃車）", solo, objA, objA, List.of(att1, att2), List.of(att1));
        o = place(objA, List.of(att1));
        int sent = observer.sent.size();
        ByteBufferReader r = send(solo, objA.id, objA.name, 0, List.of(att1, att3), -1);
        expect("主圖不變、多一個附加圖：" + (enforce ? "伺服器只留原本那個，轉發的也只有它" : "照原版加上並轉發"),
                attached(o).equals(enforce ? List.of(att1.name) : List.of(att1.name, att3.name)) && r.remaining() == 0
                        && forwarded(sent, o));
        o = place(objA, List.of(att1));
        s = observer.sent.size();
        send(solo, objA.id, objA.name, 0, List.of(att1, att1), -1);
        expect("同一張附加圖送兩份（多重集）：" + (enforce ? "只留一份" : "照原版兩份") + "，轉發的是伺服器的結果",
                attached(o).equals(enforce ? List.of(att1.name) : List.of(att1.name, att1.name)) && forwarded(s, o));
        content(true, enforce, "圍籬轉換、附加圖照舊", solo, fa0, faL, List.of(att3), List.of(att3));
        expect("附加圖剔除計數：" + (judged ? "2" : "0"), dropped() - dropped0 == (judged ? 2 : 0));
        // 格式與邊界
        o = place(objA, List.of(att1));
        s = observer.sent.size();
        send(solo, objA.id, objA.name, 0, List.of(att3), 3);
        expect("附加圖數量宣告 3、只帶 1 個：" + (enforce ? "拒絕，附加圖不動、不轉發" : "照原版"),
                enforce ? attached(o).equals(List.of(att1.name)) && none(s) : attached(o).equals(List.of(att3.name)));
        contentRefusals++;
        long before = refused() + observed();
        o = place(objA, List.of());
        s = observer.sent.size();
        send(solo, objB.id, objB.name, 5, List.of(), -1);
        expect("物件索引越界：交還原版（不改、不轉發、不計拒絕）", o.sprite == objA && none(s) && refused() + observed() == before);
        send(solo, objB.id, objB.name, -1, List.of(), -1);
        expect("物件索引負值：交還原版（不改、不轉發、不計拒絕）", o.sprite == objA && none(s) && refused() + observed() == before);
        String[] cut = {"只有 id", "名稱宣告 10 bytes、只帶 3 個", "名稱長度 -1、後面還有 24 bytes"};
        ByteBufferReader[] cutWire = {truncated(null, 0), truncated((short) 10, 3), truncated((short) -1, 24)};
        for (int i = 0; i < cut.length; i++) {
            Throwable thrown = null;
            try {
                receive(solo, cutWire[i]);
            } catch (RuntimeException e) {
                thrown = e;
            }
            expect("標頭讀不完（" + cut[i] + "）：原版在改道點之前拋例外（" + thrown + "），讀取器沒有留在上下文",
                    thrown != null && !readerHeld());
        }
        // 判斷出錯：拒絕那一包（fail-closed）
        long anomalies0 = anomalies();
        IsoSprite bad = sprite("t_bad_0");
        badEntry(bad.name);
        o = place(bad, List.of());
        s = observer.sent.size();
        send(solo, objB.id, objB.name, 0, List.of(), -1);
        expect("判斷出錯：" + (enforce ? "拒絕、不轉發" : "照原版") + "，anomalies " + (judged ? "+1" : "不變"),
                (enforce ? o.sprite == bad && none(s) : o.sprite == objB) && anomalies() - anomalies0 == (judged ? 1 : 0));
        contentRefusals++;
        expect("內容段跑完，上下文取用即清", !boundForTest());

        if (enforce) {
            expect("內容 log：refused reason=sprite 帶索引與新舊圖",
                    rows(log).stream().anyMatch(row -> row.contains(TAG + " refused reason=sprite target=100,200,0 index=0"
                            + " old=" + objA.name + " new=" + objB.name + " attached=-1 connectionPlayers=3:fixer")));
            expect("內容 log：dropped-attached 帶數量",
                    rows(log).stream().anyMatch(row -> row.contains(TAG + " dropped-attached target=100,200,0 index=0"
                            + " sprite=" + objA.name + " dropped=1/2")));
            expect("內容 log：reason=malformed、reason=error", rows(log).stream().anyMatch(row -> row.contains(" refused reason=malformed"))
                    && rows(log).stream().anyMatch(row -> row.contains(" refused reason=error")));
        } else if ("observe".equals(mode)) {
            expect("observe：只有 would-refuse／would-drop-attached，沒有內容 refused",
                    rows(log).stream().anyMatch(row -> row.contains(TAG + " would-refuse reason=sprite"))
                            && rows(log).stream().anyMatch(row -> row.contains(TAG + " would-drop-attached"))
                            && rows(log).stream().noneMatch(row -> row.contains(" refused reason=")));
        } else {
            expect("內容檢查關閉：沒有內容 log", rows(log).stream().noneMatch(row -> row.contains(" reason=")
                    || row.contains("drop-attached")));
        }
        expect("計數：refused=" + (wantRange ? rangeCases : 0) + "+" + (enforce ? contentRefusals : 0)
                        + " contentRefused=" + (enforce ? contentRefusals : 0)
                        + " observed=" + ("observe".equals(mode) ? contentRefusals : 0),
                refused() == (wantRange ? rangeCases : 0) + (enforce ? contentRefusals : 0)
                        && contentRefused() == (enforce ? contentRefusals : 0)
                        && observed() == ("observe".equals(mode) ? contentRefusals : 0));

        // log 被限流時判定照常
        long flood0 = refused() + observed();
        IsoObject last = null;
        for (int i = 0; i < 25; i++) {
            last = place(objA, List.of());
            send(solo, objB.id, objB.name, 0, List.of(), -1);
        }
        expect("連續 25 包：" + (judged ? "每包都判（計數 +25）" : "照原版") + "，最後一包" + (enforce ? "仍被擋" : "照原版"),
                refused() + observed() - flood0 == (judged ? 25 : 0) && (enforce ? last.sprite == objA : last.sprite == objB));
        expect("零 anomalies（判斷出錯那一包以外）", anomalies() == (judged ? 1 : 0));
        finish(mode);
    }

    private static void finish(String mode) {
        if (failed > 0) {
            OUT.println("sprite-update-guard FAIL " + failed + " 項");
            System.exit(1);
        }
        OUT.println("sprite-update-guard OK mode=" + mode);
    }

    /** 日誌鏈拋例外：首次生效、距離、內容、剔除的記錄都爆掉時判定照做、只計 anomalies；改拋 OutOfMemoryError 時照常外拋。 */
    private static void logThrow(RecordingMap map) throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                explode();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                explode();
            }
        });
        Throwable t = null;
        try {
            DebugLog.log("[SpriteUpdateGuardTest] self-check");
        } catch (Throwable e) {
            t = e;
        }
        expect("自驗：DebugLog.log 真的拋例外（" + t + "）", t instanceof IllegalStateException);
        UdpConnection solo = conn(player((short) 3, "fixer", 100.5F, 200.5F, 0.0F));
        expectFetched(false, "logthrow：首次生效與距離記錄拋例外，遠處照擋", solo, 9000, 9000, 0);
        fences();
        IsoSprite a = sprite("t_lt_a");
        IsoSprite b = sprite("t_lt_b");
        IsoSprite att1 = sprite("t_lt_1");
        IsoSprite att2 = sprite("t_lt_2");
        contentSquare(map);
        content(false, true, "logthrow：內容記錄拋例外，換成另一張圖照擋", solo, a, b, List.of(), List.of());
        IsoObject o = place(a, List.of(att1));
        int s = observer.sent.size();
        send(solo, a.id, a.name, 0, List.of(att1, att2), -1);
        expect("logthrow：剔除記錄拋例外，多的附加圖照剔除，轉發的也只有留下的", attached(o).equals(List.of(att1.name)) && forwarded(s, o));
        expect("logthrow：anomalies 恰 4（首次生效、距離、內容、剔除各一）、refused 2", anomalies() == 4 && refused() == 2);
        oom = true;
        t = null;
        try {
            place(a, List.of());
            send(solo, b.id, b.name, 0, List.of(), -1);
        } catch (Throwable e) {
            t = e;
        }
        expect("Error 照常外拋：日誌鏈拋 OutOfMemoryError 時從 receiveUpdateItemSprite 拋出（" + t + "）", t instanceof OutOfMemoryError);
    }

    private static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    private static void expectFetched(boolean fetched, String what, UdpConnection connection, int x, int y, int z) {
        List<int[]> calls = ((RecordingMap) ServerMap.instance).calls;
        int before = calls.size();
        receive(connection, wire(0, 12345, "fencing_01_8", x, y, z, 0, List.of(), -1));
        boolean got = calls.size() == before + 1 && calls.get(before)[0] == x && calls.get(before)[1] == y && calls.get(before)[2] == z;
        boolean none = calls.size() == before;
        expect((fetched ? "照原版取格子：" : "不取格子（拒絕）：") + what, fetched ? got : none);
    }

    /**
     * 一格一個物件：舊主圖與附加圖 → 送新主圖與附加圖；allowed＝規則允許，enforce 以外的模式一律照原版套用。
     * 套用時轉發恰一次、內容是伺服器套用後的狀態；拒絕時物件不變、不轉發。
     */
    private static void content(boolean allowed, boolean enforce, String what, UdpConnection c, IsoSprite from, IsoSprite to,
                                List<IsoSprite> fromAttached, List<IsoSprite> toAttached) {
        IsoObject o = place(from, fromAttached);
        int sent = observer.sent.size();
        send(c, to.id, to.name, 0, toAttached, -1);
        boolean applied = o.sprite == to && attached(o).equals(names(toAttached)) && forwarded(sent, o);
        boolean untouched = o.sprite == from && attached(o).equals(names(fromAttached)) && observer.sent.size() == sent;
        boolean expectApplied = allowed || !enforce;
        expect((expectApplied ? "套用並轉發：" : "拒絕、物件不變、不轉發：") + what, expectApplied ? applied : untouched);
    }

    private static IsoObject place(IsoSprite sprite, List<IsoSprite> attached) {
        IsoObject o;
        try {
            o = alloc(IsoObject.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        o.sprite = sprite;
        o.square = ((RecordingMap) ServerMap.instance).square;
        for (IsoSprite a : attached) {
            o.AttachExistingAnim(a, 0, 0, false, 0, false, 0.0F);
        }
        List<IsoObject> objects = ((RecordingMap) ServerMap.instance).square.getObjects();
        objects.clear();
        objects.add(o);
        return o;
    }

    private static ByteBufferReader send(UdpConnection c, int id, String name, int index, List<IsoSprite> attached, int declared) {
        ByteBufferReader r = wire(0, id, name, 100, 200, 0, index, attached, declared);
        receive(c, r);
        return r;
    }

    private static void receive(UdpConnection c, ByteBufferReader r) {
        GameServer.receiveUpdateItemSprite(r, c, PacketTypes.PacketType.UpdateItemSprite.getId());
    }

    /**
     * 客戶端 {@code IsoObject.transmitUpdatedSpriteToServer} 的 wire，從緩衝區的 prefix 位置開始（前面是別的資料）；
     * declared ≥ 0 時附加圖數量照它寫（格式不符的包）。
     */
    private static ByteBufferReader wire(int prefix, int id, String spriteName, int x, int y, int z, int index,
                                         List<IsoSprite> attached, int declared) {
        ByteBuffer bb = ByteBuffer.allocate(256);
        for (int i = 0; i < prefix; i++) {
            bb.put((byte) 0x5A);
        }
        bb.putInt(id);
        byte[] name = spriteName.getBytes(StandardCharsets.UTF_8);
        bb.putShort((short) name.length);
        bb.put(name);
        bb.putInt(x);
        bb.putInt(y);
        bb.putInt(z);
        bb.putInt(index);
        bb.put((byte) (declared >= 0 ? declared : attached.size()));
        for (IsoSprite a : attached) {
            bb.putInt(a.id);
        }
        bb.flip();
        bb.position(prefix);
        return new ByteBufferReader(bb);
    }

    /** 標頭讀不完的包：id 之後是名稱長度（null＝連長度欄位都沒有），再接 tail 個 0。 */
    private static ByteBufferReader truncated(Short nameLen, int tail) {
        ByteBuffer bb = ByteBuffer.allocate(64);
        bb.putInt(12345);
        if (nameLen != null) {
            bb.putShort(nameLen);
        }
        bb.put(new byte[tail]);
        bb.flip();
        return new ByteBufferReader(bb);
    }

    /** 這一包之後恰好轉發一次：封包類型、格子、物件索引，以及主圖 id、附加圖 id 都是伺服器物件套用後的狀態。 */
    private static boolean forwarded(int before, IsoObject o) {
        if (observer.sent.size() != before + 1 || o.sprite == null) {
            return false;
        }
        ByteBuffer f = ByteBuffer.wrap(observer.sent.get(before));
        boolean head = (f.get() & 255) == 134 && f.getShort() == PacketTypes.PacketType.UpdateItemSprite.getId();
        int id = f.getInt();
        int nameLen = f.getShort();
        f.position(f.position() + nameLen);   // 名稱
        boolean where = f.getInt() == 100 & f.getInt() == 200 & f.getInt() == 0 & f.getInt() == o.square.getObjects().indexOf(o);
        List<Integer> ids = new ArrayList<>();
        for (int n = f.get() & 255; n > 0; n--) {
            ids.add(f.getInt());
        }
        List<Integer> have = new ArrayList<>();
        if (o.getAttachedAnimSprite() != null) {
            for (IsoSpriteInstance inst : o.getAttachedAnimSprite()) {
                have.add(inst.parentSprite.id);
            }
        }
        return head && where && id == o.sprite.id && ids.equals(have);
    }

    private static boolean none(int before) {
        return observer.sent.size() == before;
    }

    private static List<String> attached(IsoObject o) {
        List<String> out = new ArrayList<>();
        if (o.getAttachedAnimSprite() != null) {
            for (IsoSpriteInstance inst : o.getAttachedAnimSprite()) {
                out.add(inst.parentSprite.name);
            }
        }
        return out;
    }

    private static List<String> names(List<IsoSprite> sprites) {
        List<String> out = new ArrayList<>();
        for (IsoSprite s : sprites) {
            out.add(s.name);
        }
        return out;
    }

    /** 原版 addBrokenTiles／addFenceTiles 餵小表：兩筆可破（t_fa；t_fe 同時是可彎圍籬第 0 階），四道可彎（t_fb 兩格三階、t_fc、
     *  兩個轉角屬性都有的 t_fd、t_fe）。 */
    private static void fences() throws Exception {
        sp("t_fa_0");
        sp("t_fa_r");
        sp("t_fe_0");
        sp("t_fe_l");
        KahluaTableImpl broken = table();
        broken.rawset("VERSION", 1.0);
        broken.rawset("t_fa_0", brokenTile("t_fa_s", "t_fa_l", "t_fa_r"));
        broken.rawset("t_fe_0", brokenTile("t_fe_s", "t_fe_l", "t_fe_r"));
        BrokenFences.getInstance().addBrokenTiles(broken);

        sp("t_fb_0b");
        sp("t_fb_1b");
        sp("t_fb_2a");
        sp("t_fc_0");
        sp("t_fd_1");
        sp("t_fg_1");
        sp("t_fe_1");
        // 屬性名與值要先登記在 TilePropertyAliasMap（正式服由 tile 定義載入時建表），否則 set 會被忽略
        Method register = TilePropertyAliasMap.class.getDeclaredMethod("register", String.class, ArrayList.class);
        register.setAccessible(true);
        register.invoke(TilePropertyAliasMap.instance, "CornerNorthWall", new ArrayList<>(List.of("t_corner_n", "t_fh_9", "t_fh_dn")));
        register.invoke(TilePropertyAliasMap.instance, "CornerWestWall", new ArrayList<>(List.of("t_corner_w", "t_fh_10", "t_fh_dw")));
        for (String corner : List.of("t_fd_0", "t_fg_0")) {
            sp(corner).getProperties().set("CornerNorthWall", "t_corner_n");
            sp(corner).getProperties().set("CornerWestWall", "t_corner_w");
        }
        sp("t_fh_c").getProperties().set("CornerNorthWall", "t_fh_9");
        sp("t_fh_c").getProperties().set("CornerWestWall", "t_fh_10");
        sp("t_fh_dc").getProperties().set("CornerNorthWall", "t_fh_dn");
        sp("t_fh_dc").getProperties().set("CornerWestWall", "t_fh_dw");
        expect("測試前提：轉角屬性讀得回來", "t_corner_n".equals(sp("t_fg_0").getProperties().get("CornerNorthWall"))
                && "t_corner_w".equals(sp("t_fg_0").getProperties().get("CornerWestWall"))
                && "t_fh_dw".equals(sp("t_fh_dc").getProperties().get("CornerWestWall")));
        KahluaTableImpl bent = table();
        bent.rawset(1.0, entry("N", stage(0, "t_fb_0a", "t_fb_0b"), stage(1, "t_fb_1a", "t_fb_1b"), stage(2, "t_fb_2a", "t_fb_2b")));
        bent.rawset(2.0, entry("N", stage(0, "t_fc_0"), stage(1, "t_fc_1")));
        bent.rawset(3.0, entry("N", stage(0, "t_fd_0"), stage(1, "t_fd_1")));
        bent.rawset(4.0, entry("N", stage(0, "t_fe_0"), stage(1, "t_fe_1")));
        bent.rawset(5.0, entry("W", stage(0, "t_fg_0"), stage(1, "t_fg_1")));
        bent.rawset(6.0, entry("E", stage(0, "t_fh_10", "t_fh_11", "t_fh_10"), stage(1, "t_fh_e1", "t_fh_e2", "t_fh_e3")));
        bent.rawset(7.0, entry("N", stage(0, "t_fh_c", "t_fh_9", "t_fh_8"), stage(1, "t_fh_n1", "t_fh_n2", "t_fh_n3")));
        bent.rawset(8.0, entry("W", stage(0, "t_fh_c", "t_fh_10", "t_fh_11"), stage(1, "t_fh_dc", "t_fh_w2", "t_fh_w3")));
        BentFences.getInstance().addFenceTiles(1, bent);
        expect("測試前提：t_fh_10 的 entry 列表是東、東、西（前兩個是同一個 entry）", fenceEntries("t_fh_10") == 3);
    }

    /** fenceMap 裡 name 的 entry 數；前兩個不是同一個 entry 時回 −1。 */
    @SuppressWarnings("unchecked")
    private static int fenceEntries(String name) throws Exception {
        Field f = BentFences.class.getDeclaredField("fenceMap");
        f.setAccessible(true);
        List<Object> list = ((Map<String, List<Object>>) f.get(BentFences.getInstance())).get(name);
        return list == null || list.size() < 2 || list.get(0) != list.get(1) ? -1 : list.size();
    }

    private static KahluaTableImpl brokenTile(String self, String left, String right) {
        KahluaTableImpl t = table();
        t.rawset("self", list(self));
        t.rawset("left", list(left));
        t.rawset("right", list(right));
        return t;
    }

    private static KahluaTableImpl entry(String dir, KahluaTableImpl... stages) {
        KahluaTableImpl e = table();
        e.rawset("dir", dir);
        KahluaTableImpl s = table();
        for (int i = 0; i < stages.length; i++) {
            s.rawset((double) (i + 1), stages[i]);
        }
        e.rawset("stages", s);
        return e;
    }

    private static KahluaTableImpl stage(int stage, String... tiles) {
        KahluaTableImpl s = table();
        s.rawset("stage", (double) stage);
        s.rawset("tiles", list(tiles));
        return s;
    }

    private static KahluaTableImpl list(String... values) {
        KahluaTableImpl t = table();
        for (int i = 0; i < values.length; i++) {
            t.rawset((double) (i + 1), values[i]);
        }
        return t;
    }

    private static KahluaTableImpl table() {
        return new KahluaTableImpl(new LinkedHashMap<>());
    }

    /** 判斷出錯的情境：fenceMap 裡放一個不是 Entry 的值，反射讀 stages 會拋例外。 */
    @SuppressWarnings("unchecked")
    private static void badEntry(String name) throws Exception {
        Field f = BentFences.class.getDeclaredField("fenceMap");
        f.setAccessible(true);
        List<Object> list = new ArrayList<>();
        list.add("not-an-entry");
        ((Map<String, Object>) f.get(BentFences.getInstance())).put(name, list);
    }

    /** 已登記（圍籬表或前面的案例用過）就回同一個，否則登記一張。 */
    private static IsoSprite sp(String name) {
        IsoSprite s = IsoSpriteManager.instance.namedMap.get(name);
        return s != null ? s : sprite(name);
    }

    private static IsoSprite sprite(String name) {
        IsoSprite s = new IsoSprite(IsoSpriteManager.instance);
        s.name = name;
        s.id = nextId++;
        IsoSpriteManager.instance.intMap.put(s.id, s);
        IsoSpriteManager.instance.namedMap.put(name, s);
        return s;
    }

    /** 內容段：替身回一格真的格子（物件放這裡）；轉發的收件端換成記錄用的連線。 */
    private static void contentSquare(RecordingMap map) throws Exception {
        map.square = alloc(IsoGridSquare.class);
        map.square.x = 100;
        map.square.y = 200;
        map.square.z = 0;
        Field objects = findField(IsoGridSquare.class, "objects");
        objects.setAccessible(true);
        objects.set(map.square, new ArrayList<IsoObject>());
        observer = alloc(ObserverConnection.class);
        observer.sent = new ArrayList<>();
        UdpEngine engine = alloc(UdpEngine.class);
        Field connections = UdpEngine.class.getDeclaredField("connections");
        connections.setAccessible(true);
        connections.set(engine, new ArrayList<>(List.of(observer)));
        GameServer.udpEngine = engine;
    }

    private static void resetLogWindow() throws Exception {
        Field f = guard().getDeclaredField("windowCount");
        f.setAccessible(true);
        f.setInt(null, 0);
    }

    private static boolean readerHeld() throws Exception {
        return (boolean) accessor("readerHeldForTest");
    }

    /** 轉發的收件端：記下 {@code transmitUpdatedSpriteToClients} 寫給它的每一包。用 allocateInstance 建，建構子不會執行。 */
    private static final class ObserverConnection extends UdpConnection {
        ByteBuffer buf;
        List<byte[]> sent;

        private ObserverConnection() {
            super(null, 0L, 0);
        }

        @Override
        public ByteBufferWriter startPacket() {
            buf = ByteBuffer.allocate(512);
            return new ByteBufferWriter(buf);
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            sent.add(java.util.Arrays.copyOf(buf.array(), buf.position()));
        }

        @Override
        public long getConnectedGUID() {
            return 4242L;
        }

        @Override
        public boolean isRelevantTo(float x, float y) {
            return true;
        }
    }

    /** 距離段沒有格子（回 null，原版之後什麼都不做），內容段只在測試那一格的座標回它；都記下被要了哪一格。 */
    private static final class RecordingMap extends ServerMap {
        List<int[]> calls;
        IsoGridSquare square;

        @Override
        public IsoGridSquare getGridSquare(int x, int y, int z) {
            calls.add(new int[]{x, y, z});
            return square != null && square.x == x && square.y == y && square.z == z ? square : null;
        }
    }

    private static IsoPlayer player(short id, String name, float x, float y, float z) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.onlineId = id;
        p.username = name;
        p.setX(x);
        p.setY(y);
        p.setZ(z);
        Field ecs = findField(p.getClass(), "ecsComponentMap");
        ecs.setAccessible(true);
        ecs.set(p, new HashMap<>());
        return p;
    }

    private static UdpConnection conn(IsoPlayer... players) throws Exception {
        UdpConnection c = alloc(UdpConnection.class);
        c.players = new IsoPlayer[4];
        for (int i = 0; i < players.length; i++) {
            c.players[i] = players[i];
        }
        return c;
    }

    // SpriteUpdateGuard 在 zombie.mdc，旗標與測試存取器是 package-private：反射讀。
    private static boolean flag() throws Exception {
        Field f = guard().getDeclaredField("ENABLED");
        f.setAccessible(true);
        return f.getBoolean(null);
    }

    private static int check() throws Exception {
        Field f = guard().getDeclaredField("CHECK");
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static long refused() throws Exception {
        return (long) accessor("refusedForTest");
    }

    private static long contentRefused() throws Exception {
        return (long) accessor("contentRefusedForTest");
    }

    private static long observed() throws Exception {
        return (long) accessor("observedForTest");
    }

    private static long dropped() throws Exception {
        return (long) accessor("attachedDroppedForTest");
    }

    private static long anomalies() throws Exception {
        return (long) accessor("anomaliesForTest");
    }

    private static boolean boundForTest() throws Exception {
        return (boolean) accessor("boundForTest");
    }

    private static Object accessor(String name) throws Exception {
        Method m = guard().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(null);
    }

    private static Class<?> guard() throws Exception {
        return Class.forName("zombie.mdc.SpriteUpdateGuard");
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    private static List<String> rows(ByteArrayOutputStream log) {
        List<String> out = new ArrayList<>();
        for (String line : log.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (line.contains(TAG)) {
                out.add(line);
            }
        }
        return out;
    }

    private static Field findField(Class<?> type, String name) throws Exception {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 往上找
            }
        }
        throw new NoSuchFieldException(name);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "sug pass  " : "sug FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private SpriteUpdateGuardTest() {}
}
