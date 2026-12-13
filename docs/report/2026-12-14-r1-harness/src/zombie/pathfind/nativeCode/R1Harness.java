package zombie.pathfind.nativeCode;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Minimal standalone harness driving vanilla libPZPathFind64.so (Linux) or
 * PZPathFind64.dll (Windows smoke test) to reproduce the R1 VehicleCluster::merge
 * leak without loading projectzomboid.jar or any mod.
 *
 * Usage:
 *   java --enable-native-access=ALL-UNNAMED -Xmx512m -jar r1harness.jar \
 *       <path-to-native-lib> <merge|control> [rebuilds=2000] [report_every=200]
 */
public final class R1Harness {
    private static final String SHA_LINUX_42_22_2 =
            "e4c7d5c7f236be53cce9ac38fb655d626f15b25e018a422ea824f3b50fbf07d2";
    private static final String SHA_LINUX_42_23_0_RC4 =
            "af8da29d5e571bb2002fb81c37b9cef52bf491dcf26743cf596876478695eb68";
    private static final String SHA_WIN_42_22_2 =
            "4452e035ff024dd373c5bae3a8ec431e82c607312aaf34ac375692448bf897b2";
    private static final String SHA_WIN_42_23_0_RC4 =
            "30ecc9730ffbbcd3243b07b9b6d1926d5d39c879850c8414fbf838997492a86a";

    private static final ValueLayout.OfLong LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private enum Profile {
        LINUX_42_22_2("42.22.2-linux", true, false),
        LINUX_42_23_0_RC4("42.23.0-rc4-linux", true, true),
        WIN_42_22_2("42.22.2-windows-smoke", false, false),
        WIN_42_23_0_RC4("42.23.0-rc4-windows-smoke", false, false);

        final String label;
        final boolean linuxCounters;
        final boolean unorderedSetPool;

        Profile(String label, boolean linuxCounters, boolean unorderedSetPool) {
            this.label = label;
            this.linuxCounters = linuxCounters;
            this.unorderedSetPool = unorderedSetPool;
        }
    }

    private record PoolSnapshot(
            int vcTotalAlloc,
            long vcFree,
            long vcAllocated, // -1 on 42.22.2 deque pool (no allocated set)
            int vrTotalAlloc,
            long vrFree,
            long vrAllocated  // -1 on 42.22.2 deque pool
    ) {}

    private record MapEntry(long start, long end, String perms, long offset, String path) {}

    private static final class LinuxPoolReader {
        // 42.22.2 (libstdc++ std::deque<T*> + int total_alloc at +0x50)
        private static final long OFF_22_VC_POOL = 0x84ae0L;
        private static final long OFF_22_VR_POOL = 0x84b40L;
        private static final long DEQUE_SIZE_BYTES = 0x54L;

        // 42.23.0-RC4 (two libstdc++ std::unordered_set<T*> + int total_alloc at +0x70)
        private static final long OFF_RC4_VC_POOL = 0x8ae60L;
        private static final long OFF_RC4_VR_POOL = 0x8aee0L;
        private static final long USET_POOL_SIZE_BYTES = 0x74L;

        private final Profile profile;
        private final long baseAddr;
        private final MemorySegment vcSeg;
        private final MemorySegment vrSeg;

        LinuxPoolReader(Profile profile, Path realSoPath) throws IOException {
            this.profile = profile;
            List<MapEntry> maps = parseProcMaps();
            String target = realSoPath.toString();

            long foundBase = -1L;
            for (MapEntry e : maps) {
                if (e.offset == 0L && target.equals(e.path)) {
                    foundBase = e.start;
                    break;
                }
            }
            if (foundBase < 0L) {
                throw new IllegalStateException(
                        "Cannot find base mapping (offset 0) for " + target + " in /proc/self/maps");
            }
            this.baseAddr = foundBase;

            long vcOff = profile.unorderedSetPool ? OFF_RC4_VC_POOL : OFF_22_VC_POOL;
            long vrOff = profile.unorderedSetPool ? OFF_RC4_VR_POOL : OFF_22_VR_POOL;
            long segSize = profile.unorderedSetPool ? USET_POOL_SIZE_BYTES : DEQUE_SIZE_BYTES;

            long vcAddr = baseAddr + vcOff;
            long vrAddr = baseAddr + vrOff;

            verifyReadableWritable(maps, vcAddr, segSize, "VehicleCluster::pool");
            verifyReadableWritable(maps, vrAddr, segSize, "VehicleRect::pool");

            this.vcSeg = MemorySegment.ofAddress(vcAddr).reinterpret(segSize);
            this.vrSeg = MemorySegment.ofAddress(vrAddr).reinterpret(segSize);

            sanityCheckPool(vcSeg, "VehicleCluster::pool");
            sanityCheckPool(vrSeg, "VehicleRect::pool");
        }

        long baseAddr() {
            return baseAddr;
        }

        private static List<MapEntry> parseProcMaps() throws IOException {
            List<String> lines = Files.readAllLines(Path.of("/proc/self/maps"));
            List<MapEntry> out = new ArrayList<>(lines.size());
            for (String line : lines) {
                String[] parts = line.trim().split("\\s+", 6);
                if (parts.length < 5) {
                    continue;
                }
                int dash = parts[0].indexOf('-');
                if (dash < 0) {
                    continue;
                }
                long start = Long.parseUnsignedLong(parts[0].substring(0, dash), 16);
                long end = Long.parseUnsignedLong(parts[0].substring(dash + 1), 16);
                String perms = parts[1];
                long offset = Long.parseUnsignedLong(parts[2], 16);
                String path = parts.length >= 6 ? parts[5].trim() : "";
                out.add(new MapEntry(start, end, perms, offset, path));
            }
            return out;
        }

        private static void verifyReadableWritable(List<MapEntry> maps, long addr, long len, String name) {
            long end = addr + len;
            for (MapEntry e : maps) {
                if (Long.compareUnsigned(addr, e.start) >= 0 && Long.compareUnsigned(end, e.end) <= 0) {
                    if (e.perms.startsWith("rw")) {
                        return;
                    }
                    throw new IllegalStateException(
                            name + " at 0x" + Long.toHexString(addr) + " is in non-rw mapping: " + e.perms);
                }
            }
            throw new IllegalStateException(
                    name + " at 0x" + Long.toHexString(addr) + " is not inside any /proc/self/maps segment");
        }

        private void sanityCheckPool(MemorySegment seg, String name) {
            if (profile.unorderedSetPool) {
                long freeBuckets = seg.get(LE_LONG, 0x00);
                long freeBucketCount = seg.get(LE_LONG, 0x08);
                long allocBuckets = seg.get(LE_LONG, 0x38);
                long allocBucketCount = seg.get(LE_LONG, 0x40);
                if (freeBuckets == 0 || freeBucketCount <= 0 || allocBuckets == 0 || allocBucketCount <= 0) {
                    throw new IllegalStateException(String.format(
                            Locale.ROOT,
                            "Sanity check failed for %s (unordered_set): freeBuckets=0x%x freeBC=%d allocBuckets=0x%x allocBC=%d",
                            name, freeBuckets, freeBucketCount, allocBuckets, allocBucketCount));
                }
            } else {
                long mapPtr = seg.get(LE_LONG, 0x00);
                long mapSize = seg.get(LE_LONG, 0x08);
                long startFirst = seg.get(LE_LONG, 0x18);
                long startLast = seg.get(LE_LONG, 0x20);
                long finishFirst = seg.get(LE_LONG, 0x38);
                long finishLast = seg.get(LE_LONG, 0x40);
                if (mapPtr == 0 || mapSize < 8 || (startLast - startFirst) != 0x200L || (finishLast - finishFirst) != 0x200L) {
                    throw new IllegalStateException(String.format(
                            Locale.ROOT,
                            "Sanity check failed for %s (deque): map=0x%x mapSize=%d startSpan=0x%x finishSpan=0x%x",
                            name, mapPtr, mapSize, (startLast - startFirst), (finishLast - finishFirst)));
                }
            }
        }

        private static long readDequeSize(MemorySegment seg) {
            long startCur = seg.get(LE_LONG, 0x10);
            long startLast = seg.get(LE_LONG, 0x20);
            long startNode = seg.get(LE_LONG, 0x28);
            long finishCur = seg.get(LE_LONG, 0x30);
            long finishFirst = seg.get(LE_LONG, 0x38);
            long finishNode = seg.get(LE_LONG, 0x48);
            if (startCur == finishCur) {
                return 0L;
            }
            long nodeDiff = (finishNode - startNode) / 8L;
            long finishPart = (finishCur - finishFirst) / 8L;
            long startPart = (startLast - startCur) / 8L;
            return (nodeDiff - 1L) * 64L + finishPart + startPart;
        }

        PoolSnapshot read() {
            if (profile.unorderedSetPool) {
                long vcFree = vcSeg.get(LE_LONG, 0x18);
                long vcAllocated = vcSeg.get(LE_LONG, 0x50);
                int vcTotalAlloc = vcSeg.get(LE_INT, 0x70);

                long vrFree = vrSeg.get(LE_LONG, 0x18);
                long vrAllocated = vrSeg.get(LE_LONG, 0x50);
                int vrTotalAlloc = vrSeg.get(LE_INT, 0x70);

                return new PoolSnapshot(vcTotalAlloc, vcFree, vcAllocated, vrTotalAlloc, vrFree, vrAllocated);
            } else {
                long vcFree = readDequeSize(vcSeg);
                int vcTotalAlloc = vcSeg.get(LE_INT, 0x50);

                long vrFree = readDequeSize(vrSeg);
                int vrTotalAlloc = vrSeg.get(LE_INT, 0x50);

                return new PoolSnapshot(vcTotalAlloc, vcFree, -1L, vrTotalAlloc, vrFree, -1L);
            }
        }
    }

    private static String sha256Hex(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] bytes = Files.readAllBytes(p);
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static Profile identifyProfile(String sha256, boolean isLinux) {
        if (SHA_LINUX_42_22_2.equals(sha256)) {
            if (!isLinux) {
                throw new IllegalArgumentException("Loaded Linux 42.22.2 .so on non-Linux OS");
            }
            return Profile.LINUX_42_22_2;
        }
        if (SHA_LINUX_42_23_0_RC4.equals(sha256)) {
            if (!isLinux) {
                throw new IllegalArgumentException("Loaded Linux 42.23.0-RC4 .so on non-Linux OS");
            }
            return Profile.LINUX_42_23_0_RC4;
        }
        if (SHA_WIN_42_22_2.equals(sha256)) {
            if (isLinux) {
                throw new IllegalArgumentException("Loaded Windows 42.22.2 DLL on Linux OS");
            }
            return Profile.WIN_42_22_2;
        }
        if (SHA_WIN_42_23_0_RC4.equals(sha256)) {
            if (isLinux) {
                throw new IllegalArgumentException("Loaded Windows 42.23.0-RC4 DLL on Linux OS");
            }
            return Profile.WIN_42_23_0_RC4;
        }
        return null;
    }

    private static void writeAxisAlignedPoly(ByteBuffer bb, float x, float y, float w, float h, float z) {
        // Matches VehiclePoly.toByteBuffer(): x1, y1, x2, y2, x3, y3, x4, y4, z + 32.0f
        bb.putFloat(x);
        bb.putFloat(y);
        bb.putFloat(x + w);
        bb.putFloat(y);
        bb.putFloat(x + w);
        bb.putFloat(y + h);
        bb.putFloat(x);
        bb.putFloat(y + h);
        bb.putFloat(z + 32.0f);
    }

    private static void packVehicle(ByteBuffer bb, int vehicleId, float x, float y, float w, float h, float z) {
        // Matches VehicleAddTask.init() / VehicleUpdateTask.init():
        // int id, VehiclePoly poly, VehiclePoly polyPlusRadius, float upVectorDot, byte crawlCount, float[crawlCount]
        bb.clear();
        bb.putInt(vehicleId);
        writeAxisAlignedPoly(bb, x, y, w, h, z);
        writeAxisAlignedPoly(bb, x, y, w, h, z);
        bb.putFloat(1.0f); // upVectorDot (upright)
        bb.put((byte) 0);  // crawlOffsets.size() = 0
    }

    private static void packFindPathRequest(
            ByteBuffer bb, float sx, float sy, float sz, float tx, float ty, float tz) {
        // Matches PathfindNative.findPath(PathFindRequest, ByteBuffer, boolean), exact 47 bytes
        bb.clear();
        bb.putFloat(sx);
        bb.putFloat(sy);
        bb.putFloat(sz + 32.0f);
        bb.putFloat(tx);
        bb.putFloat(ty);
        bb.putFloat(tz + 32.0f);
        bb.putInt(2);       // moverType = 2 (zombie)
        bb.put((byte) 0);   // bNPC
        bb.put((byte) 0);   // canCrawl
        bb.put((byte) 0);   // crawling
        bb.put((byte) 0);   // ignoreCrawlCost
        bb.put((byte) 0);   // canThump
        bb.put((byte) 0);   // canClimbFences
        bb.put((byte) 0);   // hasTarget
        bb.put((byte) 0);   // canBend
        bb.putInt(0);       // minLevel = 0
        bb.putInt(63);      // maxLevel = 63
        bb.put((byte) 0);   // bRender
        bb.put((byte) 0);   // canClimbTallFences
        bb.put((byte) 0);   // avoidFarmingPlants
    }

    private static void printRow(String phase, int rebuild, int fpRet, PoolSnapshot snap) {
        if (snap == null) {
            System.out.printf(Locale.ROOT, "%s\t%d\t%d\t-\t-\t-\t-\t-\t-%n", phase, rebuild, fpRet);
            return;
        }
        String vcAllocStr = snap.vcAllocated >= 0 ? Long.toString(snap.vcAllocated) : "n/a";
        String vrAllocStr = snap.vrAllocated >= 0 ? Long.toString(snap.vrAllocated) : "n/a";
        System.out.printf(
                Locale.ROOT,
                "%s\t%d\t%d\t%d\t%d\t%s\t%d\t%d\t%s%n",
                phase, rebuild, fpRet,
                snap.vcTotalAlloc, snap.vcFree, vcAllocStr,
                snap.vrTotalAlloc, snap.vrFree, vrAllocStr);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 4) {
            System.out.println("Usage: R1Harness <path-to-libPZPathFind64> <merge|control> [rebuilds=2000] [report_every=200]");
            System.exit(2);
        }

        Path libPath = Path.of(args[0]).toAbsolutePath().normalize();
        if (!Files.isRegularFile(libPath)) {
            System.out.println("ERROR: library not found: " + libPath);
            System.exit(2);
        }
        Path realLibPath = libPath.toRealPath();

        String mode = args[1].toLowerCase(Locale.ROOT);
        if (!mode.equals("merge") && !mode.equals("control")) {
            System.out.println("ERROR: mode must be 'merge' or 'control', got: " + args[1]);
            System.exit(2);
        }

        int rebuilds = args.length >= 3 ? Integer.parseInt(args[2]) : 2000;
        if (rebuilds < 1) {
            System.out.println("ERROR: rebuilds must be >= 1, got: " + rebuilds);
            System.exit(2);
        }
        int reportEvery = args.length >= 4 ? Integer.parseInt(args[3]) : Math.max(1, Math.min(200, rebuilds / 10));
        if (reportEvery < 1) {
            reportEvery = 1;
        }

        String osName = System.getProperty("os.name", "");
        boolean isLinux = osName.toLowerCase(Locale.ROOT).contains("linux");
        String sha256 = sha256Hex(realLibPath);
        Profile profile = identifyProfile(sha256, isLinux);
        if (profile == null) {
            System.out.println("ERROR: unrecognized library sha256 (refusing to guess offsets): " + sha256);
            System.out.println("  expected Linux 42.22.2    : " + SHA_LINUX_42_22_2);
            System.out.println("  expected Linux 42.23.0-RC4: " + SHA_LINUX_42_23_0_RC4);
            System.out.println("  expected Win   42.22.2    : " + SHA_WIN_42_22_2);
            System.out.println("  expected Win   42.23.0-RC4: " + SHA_WIN_42_23_0_RC4);
            System.exit(2);
        }

        long t0 = System.nanoTime();
        PathfindNative.loadLibrary(realLibPath.toString());

        LinuxPoolReader reader = null;
        if (profile.linuxCounters) {
            reader = new LinuxPoolReader(profile, realLibPath);
        }

        System.out.println("# R1Harness");
        System.out.println("# os=" + osName + " java=" + System.getProperty("java.version"));
        System.out.println("# lib=" + realLibPath);
        System.out.println("# sha256=" + sha256);
        System.out.println("# profile=" + profile.label + " mode=" + mode
                + " rebuilds=" + rebuilds + " report_every=" + reportEvery);
        if (reader != null) {
            System.out.println("# base=0x" + Long.toHexString(reader.baseAddr())
                    + " pool_kind=" + (profile.unorderedSetPool ? "unordered_set(RC4)" : "deque(42.22.2)"));
        } else {
            System.out.println("# counters=disabled (Windows smoke mode)");
        }
        System.out.println("phase\trebuild\tfindPathRet\tvc_total_alloc\tvc_free\tvc_allocated\tvr_total_alloc\tvr_free\tvr_allocated");

        // World: 2x2 cells (512x512 squares), dedicated-server mode (bServer=true)
        PathfindNative.initWorld(0, 0, 2, 2, true);

        ByteBuffer vehBb = ByteBuffer.allocateDirect(256).order(ByteOrder.BIG_ENDIAN);
        ByteBuffer reqBb = ByteBuffer.allocateDirect(47).order(ByteOrder.BIG_ENDIAN);
        ByteBuffer pathBb = ByteBuffer.allocateDirect(3072).order(ByteOrder.BIG_ENDIAN);

        // 4 vehicles, each 2x2 at y=10..12, z=0.
        // World::vehicles is std::map<int, Vehicle*>, iterated by ascending vehicleId in createVehicleClusters().
        //
        // merge mode (adjacent row [10,12), [12,14), [14,16), [16,18)):
        //   id=1 at x=10 -> touches id=3 (x=12) -> creates Cluster A = {1, 3}
        //   id=2 at x=16 -> touches id=4 (x=14) -> creates Cluster B = {2, 4}
        //   id=3 at x=12 (in A) -> touches id=4 (x=14, in B) -> VehicleCluster::merge(A, B) -> B leaked!
        //
        // control mode (4 identical vehicles spaced 30 tiles apart, zero adjacency, zero merges):
        //   id=1 at x=10, id=2 at x=40, id=3 at x=70, id=4 at x=100
        float[] xs = mode.equals("merge")
                ? new float[] {10.0f, 16.0f, 12.0f, 14.0f}
                : new float[] {10.0f, 40.0f, 70.0f, 100.0f};

        for (int idx = 0; idx < xs.length; idx++) {
            packVehicle(vehBb, idx + 1, xs[idx], 10.0f, 2.0f, 2.0f, 0.0f);
            PathfindNative.addVehicle(vehBb);
        }

        PoolSnapshot snapBefore = reader != null ? reader.read() : null;
        printRow("init", 0, 0, snapBefore);

        PoolSnapshot snapFirst = null;
        PoolSnapshot snapLast = null;
        int lastFpRet = 0;

        for (int i = 1; i <= rebuilds; i++) {
            // Alternate vehicle 1 slightly in Y (0.0 <-> 0.2) and call teleportVehicle() to set
            // PolygonalMap2::instance.bVehiclesDirty = 1. Both positions keep AABB x=[10,12),
            // touching id=3 at x=[12,14) and never touching id=2 or id=4.
            float y = ((i & 1) == 0) ? 10.0f : 10.2f;
            packVehicle(vehBb, 1, xs[0], y, 2.0f, 2.0f, 0.0f);
            PathfindNative.teleportVehicle(vehBb);

            // Call update() just like PathfindNativeThread (no-op in vanilla 42.22.2/RC4),
            // then findPath() which actually checks bVehiclesDirty, calls VisibilityGraph::release()
            // on the previous graphs, and runs PolygonalMap2::createVisibilityGraphs() ->
            // createVehicleClusters() -> createVehicleCluster() -> VehicleCluster::merge().
            PathfindNative.update();
            packFindPathRequest(reqBb, 10.5f, 10.5f, 0.0f, 17.5f, 10.5f, 0.0f);
            pathBb.clear();
            lastFpRet = PathfindNative.findPath(reqBb, pathBb);

            if (i == 1 || i == rebuilds || (i % reportEvery) == 0) {
                PoolSnapshot snap = reader != null ? reader.read() : null;
                if (i == 1) {
                    snapFirst = snap;
                }
                if (i == rebuilds) {
                    snapLast = snap;
                }
                printRow("step", i, lastFpRet, snap);
            }
        }

        // Drain all vehicles and trigger one final empty rebuild so every non-leaked
        // VehicleCluster and VehicleRect is returned to its free pool via VisibilityGraph::release().
        for (int idx = 0; idx < xs.length; idx++) {
            PathfindNative.removeVehicle(idx + 1);
        }
        packFindPathRequest(reqBb, 10.5f, 10.5f, 0.0f, 17.5f, 10.5f, 0.0f);
        pathBb.clear();
        int drainFpRet = PathfindNative.findPath(reqBb, pathBb);
        PoolSnapshot snapAfterDrain = reader != null ? reader.read() : null;
        printRow("drain", rebuilds, drainFpRet, snapAfterDrain);

        PathfindNative.destroyWorld();
        PoolSnapshot snapAfterDestroy = reader != null ? reader.read() : null;
        printRow("destroy", rebuilds, 0, snapAfterDestroy);

        PathfindNative.freeMemoryAtExit();
        PoolSnapshot snapAfterExit = reader != null ? reader.read() : null;
        printRow("exit", rebuilds, 0, snapAfterExit);

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        if (snapFirst != null && snapLast != null && snapAfterDrain != null) {
            int vcDelta = snapLast.vcTotalAlloc - snapFirst.vcTotalAlloc;
            long vcLeakedAfterDrain = snapAfterDrain.vcTotalAlloc - snapAfterDrain.vcFree;
            int vrDelta = snapLast.vrTotalAlloc - snapFirst.vrTotalAlloc;
            long vrLeakedAfterDrain = snapAfterDrain.vrTotalAlloc - snapAfterDrain.vrFree;
            System.out.printf(
                    Locale.ROOT,
                    "# SUMMARY profile=%s mode=%s rebuilds=%d elapsed_ms=%d "
                            + "vc_total_first=%d vc_total_last=%d vc_delta=%d vc_free_after_drain=%d "
                            + "vc_leaked_after_drain=%d vc_allocated_after_drain=%s "
                            + "vr_total_last=%d vr_delta=%d vr_free_after_drain=%d vr_leaked_after_drain=%d "
                            + "native_logs=%d native_stderr=%d%n",
                    profile.label, mode, rebuilds, elapsedMs,
                    snapFirst.vcTotalAlloc, snapLast.vcTotalAlloc, vcDelta,
                    snapAfterDrain.vcFree, vcLeakedAfterDrain,
                    snapAfterDrain.vcAllocated >= 0 ? Long.toString(snapAfterDrain.vcAllocated) : "n/a",
                    snapLast.vrTotalAlloc, vrDelta, snapAfterDrain.vrFree, vrLeakedAfterDrain,
                    PathfindNative.nativeLogCount, PathfindNative.nativeStdErrCount);
        } else {
            System.out.printf(
                    Locale.ROOT,
                    "# SUMMARY profile=%s mode=%s rebuilds=%d elapsed_ms=%d smoke=OK "
                            + "last_findPathRet=%d drain_findPathRet=%d native_logs=%d native_stderr=%d%n",
                    profile.label, mode, rebuilds, elapsedMs,
                    lastFpRet, drainFpRet, PathfindNative.nativeLogCount, PathfindNative.nativeStdErrCount);
        }
    }
}
