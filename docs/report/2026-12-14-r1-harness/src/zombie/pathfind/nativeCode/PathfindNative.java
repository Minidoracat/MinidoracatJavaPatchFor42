package zombie.pathfind.nativeCode;

import java.nio.ByteBuffer;

/**
 * Minimal stand-in for vanilla zombie.pathfind.nativeCode.PathfindNative so the
 * unmodified libPZPathFind64.so / PZPathFind64.dll can bind all JNI entry points
 * and reverse callbacks without loading projectzomboid.jar.
 *
 * Verified against both 42.22.2 and 42.23.0-RC4 decompiled snapshots and .so exports:
 * - All 11 native methods have identical signatures across 42.22.2 and 42.23.0-RC4.
 * - 42.23.0-RC4 initWorld() additionally resolves static callbacks writeToStdErr(String)
 *   and writeToLog(int, String) on this class via GetStaticMethodID.
 */
public class PathfindNative {
    public static volatile int nativeLogCount = 0;
    public static volatile int nativeStdErrCount = 0;

    public static void loadLibrary(String absolutePath) {
        System.load(absolutePath);
    }

    public static native void initWorld(int minX, int minY, int width, int height, boolean bServer);

    public static native void destroyWorld();

    public static native void freeMemoryAtExit();

    public static native void update();

    public static native void updateChunk(int loadId, int wx, int wy, ByteBuffer bb);

    public static native void removeChunk(int wx, int wy);

    public static native void updateSquare(
            int x, int y, int z, int flags, long bits, short cost, int slopeDir, float slopeMin, float slopeMax);

    public static native void addVehicle(ByteBuffer bb);

    public static native void removeVehicle(int vehicleId);

    public static native void teleportVehicle(ByteBuffer bb);

    public static native int findPath(ByteBuffer requestBb, ByteBuffer pathBb);

    @SuppressWarnings("unused")
    private static void writeToStdErr(String message) {
        nativeStdErrCount++;
        System.out.println("# native-stderr: " + message);
    }

    @SuppressWarnings("unused")
    private static void writeToLog(int severity, String message) {
        nativeLogCount++;
        System.out.println("# native-log[" + severity + "]: " + message);
    }
}
