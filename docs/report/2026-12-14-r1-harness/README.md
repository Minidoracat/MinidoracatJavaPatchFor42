# R1 harness: `VehicleCluster::merge()` leak in `libPZPathFind64.so`

A minimal Java 25 JNI harness that loads the **unmodified** Project Zomboid pathfinding library (`libPZPathFind64.so`) and shows that `VehicleCluster::merge()` never returns the absorbed cluster to `ObjectPool<VehicleCluster>`. It does not load `projectzomboid.jar` or any mod. Report: [2026-09-07-pathfind-vehiclecluster-leak-and-pool-poisoning-tis.md](../2026-09-07-pathfind-vehiclecluster-leak-and-pool-poisoning-tis.md).

## Files

- `src/zombie/pathfind/nativeCode/PathfindNative.java`: same-name class declaring the 11 vanilla JNI methods (identical in 42.22.2 and 42.23.0-RC4) plus the two static callbacks RC4 looks up in `initWorld` (`writeToStdErr(String)`, `writeToLog(int, String)`).
- `src/zombie/pathfind/nativeCode/R1Harness.java`: the driver, the SHA-256 allowlist of known library builds, and the Linux pool-counter reader (`/proc/self/maps` + FFM).
- `run-linux.sh`: runs the jar next to it; Java from `$JAVA` or `PATH`.

## Build

```bash
javac --release 25 -d out src/zombie/pathfind/nativeCode/*.java
jar --create --file r1harness.jar --main-class zombie.pathfind.nativeCode.R1Harness -C out .
```

## Run (Linux x86_64, Java 25)

```bash
./run-linux.sh <path-to-libPZPathFind64.so> merge   20000 5000
./run-linux.sh <path-to-libPZPathFind64.so> control 20000 5000
```

Arguments: `<library> <merge|control> [rebuilds=2000] [report_every=200]`. Output goes to stdout only.

The harness reads pool counters at fixed offsets, so it accepts only these exact builds and exits with code 2 on any other SHA-256:

| Build | SHA-256 |
|---|---|
| Linux 42.22.2 (same file as 42.21.0) | `e4c7d5c7f236be53cce9ac38fb655d626f15b25e018a422ea824f3b50fbf07d2` |
| Linux 42.23.0-RC4 | `af8da29d5e571bb2002fb81c37b9cef52bf491dcf26743cf596876478695eb68` |
| Windows 42.22.2 (smoke only, no counters) | `4452e035ff024dd373c5bae3a8ec431e82c607312aaf34ac375692448bf897b2` |
| Windows 42.23.0-RC4 (smoke only, no counters) | `30ecc9730ffbbcd3243b07b9b6d1926d5d39c879850c8414fbf838997492a86a` |

## What it does

- Four 2×2 vehicles. In `merge` mode they touch in a row, and the IDs are ordered so that every rebuild creates two clusters and then merges them once. In `control` mode they are 30 squares apart, so nothing merges.
- Each rebuild moves vehicle 1 (`teleportVehicle`), then calls `update()` and `findPath()`. `update()` does nothing in the native library; `findPath()` sees the dirty flag, releases the previous visibility graphs, and rebuilds the clusters.
- After the loop it removes all four vehicles and calls `findPath()` once more, so every cluster still in the list goes back to the pool. Whatever is still missing from the free pool after that has leaked.

## Output

Tab-separated rows (`init`, `step`, `drain`, `destroy`, `exit`) followed by one `# SUMMARY` line. `vc_*` columns are `ObjectPool<VehicleCluster>`, `vr_*` columns are `ObjectPool<VehicleRect>`: `total_alloc` is the number of objects ever created, `free` the number in the free pool, and `allocated` the RC4-only set of live objects. `vc_leaked_after_drain = vc_total_alloc - vc_free` after the drain.

## Results (2026-12-14, Linux x86_64, Java 25.0.5, 20,000 rebuilds)

| Library | Mode | `vc_total_alloc` | free after drain | leaked |
|---|---|---|---|---|
| 42.22.2 | merge | 20,001 | 1 | 20,000 |
| 42.22.2 | control | 4 | 4 | 0 |
| 42.23.0-RC4 | merge | 20,001 | 1 | 20,000 |
| 42.23.0-RC4 | control | 4 | 4 | 0 |

`ObjectPool<VehicleRect>` leaked 0 of 4 in all four runs.
