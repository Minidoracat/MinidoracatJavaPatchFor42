package zombie.mdc;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;

import zombie.core.random.RandStandard;
import zombie.inventory.InventoryItem;
import zombie.iso.IsoObject;

/**
 * W120 屍體物品 20 KB 緩衝重現與驗證測試。
 * 用法：{@code CorpseItemBufferTest on|off|vanilla}（{@code off} 須帶 {@code -Dmdc.corpseItemBuffer=off}；
 * {@code vanilla} 之 classpath 不含 {@code dist\java}）。
 *
 * <p>使用覆寫 {@code save(ByteBuffer, boolean)} 寫入精確 N bytes 的 {@code IsoObject} 子類呼叫真實
 * {@code InventoryItem.storeInByteData(IsoObject)}：
 * <ul>
 *   <li>{@code vanilla}／{@code off}：{@code tempBuffer} 容量為 20,000，寫入 20,000 通過、20,001 拋 {@code BufferOverflowException}。</li>
 *   <li>{@code on}：{@code tempBuffer} 容量為 65,536，寫入 20,000 通過且 {@code over20k == 0}；20,001 通過、
 *       {@code byteData} 為 {@code WVER}＋版本 int（251）＋去掉前 2 bytes 的資料（逐位元比對）且 {@code over20k == 1}；
 *       65,536 通過且 {@code over20k == 2}；65,537 仍拋 {@code BufferOverflowException}。</li>
 * </ul>
 */
public final class CorpseItemBufferTest {

    private static int failed;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "on";
        boolean isVanilla = "vanilla".equals(mode);
        boolean expectOn = "on".equals(mode);


        if (!isVanilla) {
            expect("旗標與 argv 相符（" + mode + "）", CorpseItemBuffer.enabledForTest() == expectOn);
            expect("parseEnabled 驗證：null/1/on/bogus→true、0/off/ OFF →false",
                    CorpseItemBuffer.parseEnabled(null)
                            && CorpseItemBuffer.parseEnabled("1")
                            && CorpseItemBuffer.parseEnabled("on")
                            && CorpseItemBuffer.parseEnabled("bogus")
                            && !CorpseItemBuffer.parseEnabled("0")
                            && !CorpseItemBuffer.parseEnabled("off")
                            && !CorpseItemBuffer.parseEnabled(" OFF "));
        }

        Field tbField = InventoryItem.class.getDeclaredField("tempBuffer");
        tbField.setAccessible(true);
        ByteBuffer tb = (ByteBuffer) tbField.get(null);
        int wantCap = expectOn ? 65_536 : 20_000;
        expect("InventoryItem.tempBuffer 容量 == " + wantCap + "（實際 " + tb.capacity() + "）",
                tb != null && tb.capacity() == wantCap);

        InventoryItem item = (InventoryItem) raw(InventoryItem.class);
        Field fullTypeField = InventoryItem.class.getDeclaredField("fullType");
        fullTypeField.setAccessible(true);
        fullTypeField.set(item, "Base.CorpseMale");

        // 20,000 bytes：三種模式都應通過，on 時 over20k 仍為 0
        byte[] p20k = pattern(20_000);
        item.storeInByteData(fakeCorpse(p20k));
        verifyByteData("20,000 bytes", item.getByteData(), p20k);
        if (expectOn) {
            expect("on：20,000 bytes（limit=20006）不計入 over20k",
                    CorpseItemBuffer.over20kForTest() == 0L);
        }

        // 20,001 bytes：vanilla/off 拋 BufferOverflowException（確定性重現）；on 成功且逐位元吻合
        byte[] p20k1 = pattern(20_001);
        if (!expectOn) {
            boolean overflowed = false;
            try {
                item.storeInByteData(fakeCorpse(p20k1));
            } catch (BufferOverflowException expected) {
                overflowed = true;
            }
            expect(mode + "：20,001 bytes 拋出 BufferOverflowException（原版負對照）", overflowed);
            if (!isVanilla) {
                expect("off：over20k == 0", CorpseItemBuffer.over20kForTest() == 0L);
            }
        } else {
            item.storeInByteData(fakeCorpse(p20k1));
            verifyByteData("20,001 bytes", item.getByteData(), p20k1);
            expect("on：20,001 bytes 後 over20k == 1、maxBytes == 20007、logErrors == 0",
                    CorpseItemBuffer.over20kForTest() == 1L
                            && CorpseItemBuffer.maxBytesForTest() == 20_007
                            && CorpseItemBuffer.logErrorsForTest() == 0L);

            // 65,536 bytes 上限邊界：通過
            byte[] p64k = pattern(65_536);
            item.storeInByteData(fakeCorpse(p64k));
            verifyByteData("65,536 bytes", item.getByteData(), p64k);
            expect("on：65,536 bytes 後 over20k == 2、maxBytes == 65542",
                    CorpseItemBuffer.over20kForTest() == 2L
                            && CorpseItemBuffer.maxBytesForTest() == 65_542);

            // 65,537 bytes：仍照原版拋 BufferOverflowException
            boolean overflow64k = false;
            try {
                item.storeInByteData(fakeCorpse(pattern(65_537)));
            } catch (BufferOverflowException expected) {
                overflow64k = true;
            }
            expect("on：65,537 bytes 照樣拋出 BufferOverflowException", overflow64k);
            expect("on：溢位中斷未進 TailCall，over20k 仍為 2", CorpseItemBuffer.over20kForTest() == 2L);
        }

        if (failed > 0) {
            System.exit(1);
        }
        System.out.println("CorpseItemBufferTest 全數通過（" + mode + "）");
    }

    private static void verifyByteData(String label, ByteBuffer bd, byte[] src) {
        if (bd == null) {
            expect(label + "：byteData 不為 null", false);
            return;
        }
        int wantLimit = src.length - 2 + 8;
        boolean headerOk = bd.limit() == wantLimit
                && bd.get(0) == 'W' && bd.get(1) == 'V' && bd.get(2) == 'E' && bd.get(3) == 'R'
                && bd.getInt(4) == zombie.iso.IsoWorld.WorldVersion;
        boolean bodyOk = headerOk;
        if (bodyOk) {
            for (int i = 2; i < src.length; i++) {
                if (bd.get(8 + i - 2) != src[i]) {
                    bodyOk = false;
                    break;
                }
            }
        }
        expect(label + "：byteData 長度 " + bd.limit() + "（預期 " + wantLimit + "）、WVER+" + zombie.iso.IsoWorld.WorldVersion + " 與內容逐位元一致",
                headerOk && bodyOk);
    }

    private static byte[] pattern(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        return b;
    }

    private static FakeCorpse fakeCorpse(byte[] data) throws Exception {
        FakeCorpse fc = (FakeCorpse) raw(FakeCorpse.class);
        fc.payload = data;
        return fc;
    }

    public static class FakeCorpse extends IsoObject {
        byte[] payload;

        @Override
        public void save(ByteBuffer out, boolean saveFlags) {
            out.put(payload);
        }
    }

    private static Object raw(Class<?> type) throws Exception {
        Constructor<Object> objCtor = Object.class.getDeclaredConstructor();
        Constructor<?> alloc = sun.reflect.ReflectionFactory.getReflectionFactory()
                .newConstructorForSerialization(type, objCtor);
        alloc.setAccessible(true);
        return alloc.newInstance();
    }

    private static void expect(String what, boolean ok) {
        System.out.println((ok ? "cib pass  " : "cib FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private CorpseItemBufferTest() {
    }
}
