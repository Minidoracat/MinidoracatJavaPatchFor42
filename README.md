# MinidoracatJavaPatchFor42

**English** | [繁體中文](README.zh-TW.md)

Unofficial bytecode patches for **Project Zomboid Build 42** (currently **42.23.0**). They fix vanilla bugs and hot spots we found while running a busy multiplayer server. There are two parts:

- **Client patch package** for players (Windows, macOS and Linux): fixes invisible players and zombies, several disconnects and vehicle teleports. [What it fixes](#client-patches-what-they-fix) · [Install](#client-patches-install)
- **Server patches** for dedicated server owners: keep the main loop from freezing, stop chunks, animals and vehicles from being lost, and cut main-thread time and bandwidth. [What they fix](#server-patches-what-they-fix) · [Build and deploy](#server-build-and-deploy)

Both load as a Java agent; the official `projectzomboid.jar` is not modified. After a game update the patches switch themselves off until a version built for the new game is installed. Every patch has a written root-cause analysis: see [Documentation](#documentation).

> **For The Indie Stone developers**
>
> Everything here was diagnosed on a production server with thread dumps, JFR, heartbeat counters and packet captures, and every fix was checked instruction by instruction against the shipped `projectzomboid.jar`. Several of these issues were fixed in 42.20.2–42.23.0 (see [Fixed upstream](docs/catalog.en.md#fixed-upstream)); thank you. The **TIS** column of the [patch catalog](docs/catalog.en.md) shows which ones we have reported on the forum and which are still waiting. We are happy to share logs, packet statistics or test builds for any item: open an issue here or contact **Minidoracat** on the forum.

## Client patches: what they fix

<a id="client-patches-release-package"></a>

- **Invisible players, zombies and vehicles.** After playing for a while, only a shadow and a name tag show until the game is restarted. The package fixes the texture buffer leaks behind it; the standard variant also raises the texture limit. ([2j](docs/patches.en.md#2j))
- **Disconnects near player-built buildings.** Two different bugs disconnect you to the main menu when chunks load while someone builds or demolishes nearby. ([W57](docs/patches.en.md#2bu), [W68](docs/patches.en.md#2cd))
- **Vehicle teleports.** Driving into an area that has not loaded yet can throw the car tens or hundreds of tiles away into a stale chunk. ([W61](docs/patches.en.md#2by); W62–W63 were fixed upstream in 42.23.0)
- **Vehicle under the floor.** A collision can push the car under the floor, and the screen goes black. ([W65](docs/patches.en.md#2ca))
- **Frame rate.** Modded vehicles with moving parts (KI5 and others) are re-animated every frame even when parked; floor blood after a horde is scanned splat by splat; and on a server with many map markers shared with factions or safehouses, an open map searches every faction and safehouse on the server for every marker on every frame. ([W54](docs/patches.en.md#2br), [W55](docs/patches.en.md#2bs), [W84](docs/patches.en.md#2cs), [W117](docs/patches.en.md#2dy))
- **Error flood from an item without a model**, on the ground or in the hand. ([W100](docs/patches.en.md#2dh), [W101](docs/patches.en.md#2di))
- **Errors from tall furniture stacks.** Once one tile holds more than 8 different surface heights (for example, low crates stacked nine high), placing or removing anything there throws an error and items on the floor keep the wrong height. The server patches fix the server side too. ([W116](docs/patches.en.md#2dx))
- **Corpses carrying a lot of items.** Picking one up throws a run of Lua errors, and in single player it cannot be put into a trunk or container. On a server that step depends on the server; the server patches fix that side too. ([W120](docs/patches.en.md#2ec))
- **Your weapon jumps back into your inventory when a zombie climbs through a window** (multiplayer). When a zombie your game controls climbs through a window, the game sends an equip packet for it that carries leftover data from an earlier packet, and the server may put your primary weapon back into your inventory. The standard and low-memory variants no longer send that packet. ([W124](docs/patches.en.md#2eg))
- **Your headlights stay dark or flicker next to a vehicle with many lights.** Some mod vehicles carry more than 10 lights, and the extra ones take over another car's headlights, so the engine turns that car's headlights off. From 0.3.19 on, the standard and low-memory variants keep each vehicle's lights apart. ([W126](docs/patches.en.md#2ej))
- **The headlight switch stops working on a car you come back to** (single player). If you walk far away with the engine, siren or alarm still on, then when you return the headlights no longer light the ground, or the light stays on after you switch them off. Fixed in all three variants from 0.3.19 on. ([W135](docs/patches.en.md#2er))
- **Video memory keeps growing the longer you fight.** When blood, dirt or holes on a nearby character increase, the game redraws the textures and never gives the old ones back, so they pile up until you close the game. The standard and low-memory variants (after 0.3.20) reuse the old one; how things are drawn is unchanged. ([W150](docs/patches.en.md#2fg))

There are three variants and the installer recommends one: **standard** (32 GB of RAM or more), **low-memory** (the same fixes with vanilla's texture limit) and **compatible** (the vehicle, map marker and corpse-carrying fixes only; it changes fewer game classes, for when a full variant clashes with another mod that replaces game classes). Every client patch is in the [patch catalog](docs/catalog.en.md#client-patches-release-package).

## Client patches: install

**Windows**: close the game, open PowerShell (press the Windows key, type `PowerShell`, press Enter), paste this line and press Enter:

```powershell
irm https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-windows.ps1 | iex
```

**macOS**: quit the game, open Terminal (Applications ▸ Utilities), paste this line and press Return:

```sh
/bin/bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)"
```

**Linux** (native Steam client): quit the game, open a terminal, paste this line and press Enter (without `sudo`):

```sh
bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-linux.sh)"
```

**If GitHub does not open in mainland China**: in the lines above, replace `https://github.com/Minidoracat/MinidoracatJavaPatchFor42` with `https://mdc-javapatch.pages.dev` and keep the rest; the Simplified Chinese help page is <https://mdc-javapatch.pages.dev>. The author runs this mirror, and its scripts and packages come from this repo's Releases (details in the [install guide](docs/client.en.md)).

The menu uses your computer's language (12 languages; press `L` to switch, and your choice is remembered). Choose `1` (install or update) and the installer shows an install plan: the recommended variant and the game's memory limit raised to the recommended value. Type `Y` to install, or press the letters on screen to change the variant or the memory limit. If the package you run is older than what is installed, the plan says so before you confirm. To remove everything, paste the same line and choose `3`. Languages other than English and Traditional Chinese are machine-translated; if a translation reads wrong, English and Traditional Chinese are authoritative.

- You do not need to uninstall before a game update: when the game changes, the patches switch themselves off and the game runs vanilla. When a game update or Steam's file check has turned them off, paste the line again (for a new game version, once a package for it is released).
- If you use another mod that replaces game classes, the installer checks whether both replace the same class: when a full variant clashes and the compatible one does not, it recommends the compatible one; when both clash, it installs nothing. PZ_Optimization releases since 2026-12-18 clash even with the compatible variant, so keep one of the two ([details](docs/client.en.md#mods-that-replace-game-classes)).
- Chad Optimizer cannot be used with this package, not even the compatible variant; from 0.3.12 the installer stops when it finds Chad Optimizer in the launch settings.
- Linux: only the native build is supported. When Steam forces Proton, the game is the Windows build, and the installer stops and explains how to switch.

Download without the command, the game memory limit, mods that replace game classes, Windows Smart App Control, macOS and Linux details, manual install on Linux and building the package yourself: see the [client install guide](docs/client.en.md).

## Server patches: what they fix

<a id="patch-catalog"></a>

- **Freezes and livelocks.** Errors that used to stop the main loop for minutes or hours are caught or prevented: "Entity is already registered" during chunk loading, the animal sound sort, half-constructed animals, the Bandit Raid story loop, and background threads writing engine and cell lists. Large batches of queued livestock catch-ups are also split across frames to reduce stalls when a whole herd loads at once. ([stability](docs/catalog.en.md#stability-freezes-livelocks-and-crashes), [W118](docs/patches.en.md#2eb), [W118-2](docs/patches.en.md#2ea))
- **Lost data.** A write gate stops corrupt chunk saves before they wipe player builds. Offline catch-up for livestock is no longer doubled, skipped or cut short (unexplained deaths, slow growth, animals coming back unfed), and a young animal no longer vanishes when it grows up next to an animal of another species that happens to share its ID. Leaving while your poultry walks back to the hutch no longer doubles one bird and loses another. Also fixed: hooked carcasses coming back alive, ghost ground items, leftover objects that cannot be removed, cars parked in an area that was reset by moving its map files away staying invisible to the first player there, and buildings of whole maps disappearing when `Map=` lists a missing folder. ([data integrity](docs/catalog.en.md#data-integrity-lost-chunks-animals-and-vehicles), [W144](docs/patches.en.md#2fa))
- **Main-thread time.** Animal sight and hearing, item registration, player sight, parked vehicles and pathfinding rebuilds cost much less (for example animal hearing: 4.34 → 0.69 ms per frame). The register of reused objects no longer gets slower with use until the server is restarted. Most of these give the same results as vanilla; the riskier ones start in observe mode, which only measures. ([performance](docs/catalog.en.md#performance-main-thread-time), [W149](docs/patches.en.md#2ff))
- **Bandwidth.** Animal snapshot resends (38–40% of outbound traffic), crafting station broadcasts (17.5%) and a `VehicleCollide` loop (239 packets/s from one client). ([network](docs/catalog.en.md#network-bandwidth-and-resend-loops))
- **Multiplayer bugs.** Timed actions stuck at 100%, invisible zombies, teammates missing from the map, vehicles stuck under the floor, livestock zones lost or duplicated, PVE deaths announced as kills, corpses carrying many items that cannot be put into a trunk or container (within 64 KB), rotted animal corpses that stay on screen and block picking up or butchering animals that die on the same square later, corpses of animals that died while everyone was away staying invisible to the first player back, dirt from a fall or blood from bleeding that the player never sees on their own clothes, and `/roll 6` in chat only giving 0 to 5. ([multiplayer correctness](docs/catalog.en.md#multiplayer-correctness), [W120](docs/patches.en.md#2ec), [W122](docs/patches.en.md#2ee), [W123](docs/patches.en.md#2ef), [W139](docs/patches.en.md#2ev), [W142](docs/patches.en.md#2ey), [W143](docs/patches.en.md#2ez))
- **Accounts and abuse.** Server-side checks on more kinds of client requests (builds, object sprites, item data and stats, book read pages, object data, clothing state, vehicle collision authorization, login and split-screen names, and the position of synced items, which is only logged by default), replies to the dice and card commands shown only to the player who typed them unless they are a result, IP bans that also work in Steam mode, an account limit per Steam ID, and logs of walking teleports and of vehicles moved by someone who is not driving them. ([accounts and abuse](docs/catalog.en.md#accounts-and-abuse), [W134](docs/patches.en.md#2eq))
- **Log files.** When text sent by a player contains a line break, vanilla writes extra lines into the command, chat, login and other logs, so whoever reads them later can blame the wrong player. Now an entry takes at most one line, overlong text is shortened, and names with invisible characters of this kind cannot log in. When a log file reaches about 10 MB vanilla empties it; now the old part is kept first (up to a set number of copies, and not when the disk is nearly full). ([W128](docs/patches.en.md#2el), [W130](docs/patches.en.md#2em), [W131](docs/patches.en.md#2en), [W132](docs/patches.en.md#2eo))
- **Public server list.** A slow periodic listing query no longer holds up the game loop. A single read over 3 seconds or a whole query over 5 seconds skips that listing refresh, so repeated failures can make the server drop off the public list for a while. Logs show when a refresh is acknowledged, not whether the server is still listed. The initial query at startup is unchanged. On by default; to turn it off, add `-Dmdc.listingQuery=off` to the JVM arguments and restart (only `off` or `0` work; `false` still means on). ([W125](docs/patches.en.md#2eh))
- **Log noise.** Known spam is dropped; anticheat and unknown warnings still print. ([log noise](docs/catalog.en.md#log-noise))
- **Linux native crashes.** Guards for a crash and a memory leak in the pathfinding library and for an out-of-bounds read in Steam's networking library. ([native guards](docs/catalog.en.md#native-guards-linux-dedicated-server))

Every server patch has a `-Dmdc.*` switch that restores vanilla. Every patch, with its TIS report status, is in the [patch catalog](docs/catalog.en.md).

### Results on our server

Our server has daily peaks of 68–95 concurrent players (254 slots). The dedicated server's main loop is single-threaded and capped at 10 FPS, so every millisecond counts. Some examples of what changed:

| Area | Before | After |
|---|---|---|
| Console noise | `Send Toxic Building` alone was 45.5% of all console lines | gone; other noise patterns filtered, anticheat warnings kept |
| Chunk corruption ("Blam" wipes) | 43 player-built chunks wiped after `SANITY CHECK FAIL` | first night: 8 corrupt writes blocked, nothing lost; 0 flagged in 2.9 M writes after the root-cause fix |
| Main-loop freezes | 13-minute and 114-minute freezes, a server-wide livelock, 5–16 s stalls | no recurrence since the guards went live |
| Animal hearing scan | 4.34 ms per frame (4.3% of the main thread) | 0.69 ms (0.6%) |
| Animal line of sight | ~16 ms per frame (~9% of the main loop) at ~50 players | spatial prefilter, identical results (benchmark 4.8 ms → 0.25 ms per frame) |
| `processItems` registration | ~30k-item list scanned linearly on every registration (~6% of the main thread) | identity index (benchmark 43 µs → 0.3 µs) |
| Animal full snapshots | 38–40% of outbound traffic, 87% of it resends | radius aligned with the client's loaded area, per-animal cooldown |
| `VehicleCollide` loop | 239 packets/s from one client, 180k warning lines in 2 hours | 9.8 packets/s |
| Crafting station broadcasts | `GameEntity` packets were 17.5% of outbound UDP | nearby players only, sent when the visible state changes |

At ~63 players the main loop held 9.4–10.1 FPS with every patch counter reporting zero anomalies.

## Server: build and deploy

Requirements: JDK 25 (the 42.22 jar is class file version 69) and the server's `projectzomboid.jar`. The build scripts use `JAVA_HOME` if it points to a JDK 25, otherwise Scoop's `temurin25-jdk`; any other version is skipped (`scripts/find-jdk25.ps1`).

```powershell
copy <serverfiles>\java\projectzomboid.jar work\
.\build.ps1        # patch → hit counts → linkage, bytecode and behavior checks → agent jar → load check under the signed jar → dist/
bash patcher/tests/install-roundtrip.sh   # two install/uninstall rounds in a temporary serverfiles (WSL or Git Bash)
```

```bash
# copy the files in dist/ (not its java/ folder) into one folder on the server and run from there:
bash manage-server.sh   # menu: install or update, disable, status, language; uses the server's language
bash install.sh         # without the menu: agent SHA, jar identity and conflict gates; installs into serverfiles/mdc-javapatch/, active at the next start
bash uninstall.sh       # without the menu: moves that folder aside to patch-disabled-*; vanilla at the next start
```

When an older build is installed, the menu's "Install or update" replaces it in one step: the new package passes the three gates before it is swapped in, the old one is kept in `patch-disabled-*`, and if the swap fails the old package is moved back.

Start the server through `native-observer/deploy/run-with-pfguard.sh`: it adds `-javaagent` to `JAVA_TOOL_OPTIONS`
only after the agent jar and the game jar match their SHAs, and starts vanilla otherwise; the JVM configuration
file stays unchanged. Without that launch gate, add `-javaagent:<serverfiles>/mdc-javapatch/mdc-javapatch-agent.jar`
to the JVM options yourself (the agent also compares the jar SHA and stays off on a mismatch).

**Profiler build for test servers**: to see how much Lua time each mod and each Lua file on the server spends (all threads added together), build one yourself. For the profiler alone, without any of this package's fixes, run `.\build-server-profiler.ps1 -ProfilerOnly`; it produces `dist-server-profiler-only/`. For the full production package plus the profiler, run `build.ps1`, then `.\build-server-profiler.ps1`; it produces `dist-server-profiler/`. Copy its files (not the `java/` folder) to a separate folder on the server and run `bash manage-server.sh` there: it is the same menu, and it installs the profiler build, which adds the `mdcprofile` console command. After recording, copy the capture folder back and run `python tools/devprofiler/compare_profiles.py <capture folder>` to see the mods and files ranked by time ([how to use the tool](tools/devprofiler/README.md)). To go back, choose "install or update" again from the production package's folder. The menu installs to `/home/pzserver/serverfiles` by default and shows the target on its "Server:" line: if the test server lives elsewhere, use `PZ_SERVERFILES=<test server's serverfiles> bash manage-server.sh` both to install and to go back, and check it first when a production server runs on the same machine. Meant for test servers only; the production package does not include it. Usage, cost and limits: [docs/patches.en.md 2ei](docs/patches.en.md#2ei).

**After a game update** the agent sees the new jar and stays off, so the server runs vanilla instead of a new jar
with old patches. Rebuild against the new jar, check every patch site's context with `javap` (a matching hit count
does not prove the site means the same thing), then install again. Running `uninstall.sh` as soon as an update is
known is still recommended. Build-time checks and the deployment checklist are described in
[docs/patches.en.md §3](docs/patches.en.md#3).

How the patches work, recommended server settings, optional tools and the repository layout: see the [server guide](docs/server.en.md).

## Documentation

<a id="open-vanilla-issues"></a><a id="fixed-upstream"></a><a id="how-the-patches-work"></a>

| Document | Content |
|---|---|
| [Patch catalog](docs/catalog.en.md) | Every patch by area: what goes wrong in vanilla, what the patch does, TIS report status; vanilla bugs we have not patched; patches retired because TIS fixed the issue |
| [Client install guide](docs/client.en.md) | Every install option, the game memory limit, mods that replace game classes, Smart App Control, macOS and Linux details, manual install on Linux, building the package |
| [Server guide](docs/server.en.md) | How the patches work, recommended server settings, optional tools, repository layout |
| [docs/patches.en.md](docs/patches.en.md) | Technical details of every patch: incident, root cause with bytecode evidence, fix, safety argument, checks, kill switch, measured results |
| [docs/patches.md](docs/patches.md) | The same in Traditional Chinese (the original, most detailed version) |
| [docs/report/](docs/report/) | Bug reports written for the TIS forum |
| [docs/optimization-summary.md](docs/optimization-summary.md) | Operations overview and timeline (Traditional Chinese) |
| `docs/*-design-*.md` | Design notes for the larger patches (Traditional Chinese) |
| [docs/specs/](docs/specs/) | `javap` evidence for the early patches (JSON) |

## Support

The mods are free. If you want to support the server and mod development:

[![Ko-fi](https://raw.githubusercontent.com/Minidoracat/workshop-resources/refs/heads/main/badges/badge_kofi.png)](https://ko-fi.com/minidoracat)

## License and disclaimer

MIT, see [LICENSE](LICENSE).

Third-party: the build uses OW2 ASM 9.8 (BSD-3-Clause), redistributed in `lib/` with its notice in
[lib/LICENSE-ASM.txt](lib/LICENSE-ASM.txt). ASM is not included in any release package.

- This is an **unofficial** project with no affiliation with, or endorsement by, The Indie Stone. Project
  Zomboid and its assets are copyright The Indie Stone.
- The repository contains no game files. **Client release packages contain modified copies of a few classes
  from `projectzomboid.jar`**, produced by the patcher in this repository from the unmodified official jar of
  the stated game version. They only work with a legitimately owned copy of that exact version, and the
  installer refuses any other. If The Indie Stone asks us to stop distributing them, we will.
- Modifying game files is at your own risk. `bash uninstall.sh` (server) and the client installer's "Remove everything"
  remove the patches; back up your server before installing.
- Rebuild and re-verify after every Project Zomboid update. Never apply an old patch to a new game version.
