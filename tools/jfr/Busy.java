// jfr-record.sh 排練用的假 JVM：每 100 ms 忙 30 ms、睡 70 ms，跑 <秒> 後結束，模擬主迴圈的忙／閒節奏。
public class Busy {
    static volatile double sink;
    public static void main(String[] a) throws Exception {
        long end = System.currentTimeMillis() + Long.parseLong(a[0]) * 1000L;
        while (System.currentTimeMillis() < end) {
            long t = System.currentTimeMillis() + 30;
            while (System.currentTimeMillis() < t) sink += Math.sqrt(sink + 1.0);
            Thread.sleep(70);
        }
    }
}
