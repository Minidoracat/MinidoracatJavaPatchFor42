# Client patch package: install guide

**English** | [繁體中文](client.md) · [Back to README](../README.md)

What the package fixes: the [README](../README.md#client-patches-what-they-fix) has the short list and the [patch catalog](catalog.en.md#client-patches-release-package) has every patch.


For players. Close the game, open PowerShell (press the Windows key, type `PowerShell`, press Enter), paste this line
and press Enter:

```powershell
irm https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-windows.ps1 | iex
```

It downloads `MinidoracatClientPatches-<game version>-<package version>.zip` from the latest release, checks its
SHA-256 against the value built into the script, extracts it to a temporary folder and opens the installer's menu; the
temporary folder is deleted afterwards. The menu comes in 12 languages (繁體中文, 简体中文, English, 日本語, 한국어,
Русский, Español, Português (Brasil), Türkçe, Français, Polski, Deutsch) and follows your Windows language by default
(the language preference list, then the display language, then the regional format; when it can only tell that the
language is Chinese, it looks at the game's language setting and falls back to Traditional Chinese; any other
language gets English). Press `L` in the main menu to switch; the choice is saved in
`%LOCALAPPDATA%\MinidoracatPatches\lang` and used next time, and `A` on the language screen goes back to following
the system. Languages other than English and Traditional Chinese are machine-translated; if a translation reads
wrong, English and Traditional Chinese are authoritative. The top of the main menu shows the current status, why,
and what to do next. To install or update, choose `1` and the installer shows an install plan: the recommended
variant (the one already installed, if any; otherwise standard for 32 GB RAM or more and low-memory below that;
compatible when another mod already replaces the game classes the full variants patch), the game's memory limit
raised to the recommended value, and which files change. Press `V` for another variant, `M` to keep the memory limit,
`D` to add DevProfiler (advanced), `Y` to install or `N` to cancel; when it is done, press Enter, then `0` to exit.
If the game is still running, the installer stops; close the game and press `R` to check again. To remove everything
or see the status, paste the same line and choose `3` (remove everything; it lists what will be removed and asks
first) or `4` (status).

**Changing the game memory limit (from 0.3.7).** Item `5` of the main menu shows the current limit and the
recommendation for your computer. Choose `5`, then `1` for the recommended value, `2` to type your own (whole MB, at
least 3072 and at most your RAM; it warns above half of your RAM) or `3` to restore the game's default 3072 MB, and
confirm with `Y`. It only changes `-Xmx` in `ProjectZomboid64.json` (`Info.plist` on macOS), works with or without the
patches installed, and takes effect the next time the game starts. Removing the patches keeps the value; Steam's
"Verify integrity of game files" puts 3072 MB back. On Windows and Linux, PZ_Optimization may change the value itself
when the game starts.

To run one action without the menu, use `& ([scriptblock]::Create((irm <the URL above>))) status`; the trailing
arguments go to the installer unchanged (`status`, `uninstall -All`; `-Lang EN` alone opens the menu in English, and
the other codes are `CH`, `CN`, `JP`, `KO`, `RU`, `ES`, `PTBR`, `TR`, `FR`, `PL`, `DE`). The
command runs `install-windows.ps1` from this repo's release page, so using it means trusting this repo and GitHub;
the SHA-256 check only catches a broken download or mismatched versions, not a hijacked repo. To read the script
first, run just `irm <that URL>`. For an older version, replace `releases/latest/download` with
`releases/download/client-v<package version>` (the file exists from 0.3.5 on; 0.3.5 installs right away instead of
opening the menu).

**If GitHub does not open in mainland China (mirror)**: replace `https://github.com/Minidoracat/MinidoracatJavaPatchFor42`
in the commands on this page with `https://mdc-javapatch.pages.dev` and keep the rest (the macOS, Linux and older-version
URLs work the same way); the Simplified Chinese help page is <https://mdc-javapatch.pages.dev>. The author runs the mirror
as a relay on Cloudflare Pages: the three scripts and the packages come from this repo's Releases, the scripts differ
from the originals only in the GitHub URLs, which point to the mirror, and the packages are still checked against the
SHA-256 built into the script. Using the mirror means trusting the author's Cloudflare account on top of this repo and
GitHub. The release page itself is not mirrored, so the download without the command still needs GitHub.

Without the command: download `MinidoracatClientPatches-<game version>-<package version>.zip` from
[Releases](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases) and check it against `SHA256SUMS.txt`
(`Get-FileHash .\MinidoracatClientPatches-*.zip`).

1. Close the game and extract the whole zip into any folder: your Desktop or Downloads is fine, it does not need
   to be in the game folder. The installer finds the game through Steam by itself, even on another drive, and
   asks you to paste the path only if it cannot (`-GameDir "<path>"` also works).
2. Run `Install-Patches.bat` and choose `1` (install or update).
3. Check the install plan (the recommended variant and the memory limit raised to the recommended value) and type
   `Y` to install; press `V` for another variant or `M` to keep the memory limit.

The installer picks its language as described above (press `L` in the main menu or add `-Lang <code>` to switch).
It only works on the exact game version it was built for and checks
the SHA-256 of `projectzomboid.jar` and of the package files. Since 0.3.0 the patches load as a Java agent (from
42.22 on the official jar is signed, and the old way of putting `.class` files into the game folder keeps the game
from starting): the installer puts `MinidoracatClientPatches.jar` and a small loader, `mdc-agent-loader.dll` (the
game's launcher needs it to load a Java agent; its source is in `patcher/agent-loader/`), into the game folder's
`.mdc-patches` and adds one `-agentpath:` launch option to `ProjectZomboid64.json`; the game's own files stay
untouched. Uninstalling removes only that option and keeps your other settings (a custom `-Xmx`, for example);
a memory limit you agreed to raise while installing is kept too (Steam's "Verify integrity of game files" puts 3072 MB
back). An interrupted install rolls
back. **No need to uninstall before a game update**: when the jar changes, the patches switch themselves off and the
game runs vanilla. Steam updates often restore the original `ProjectZomboid64.json`; the patches are then inactive
(the installer's status shows "installed but not active"), and pasting the command again (or running `Install-Patches.bat`
from the package for the new version) turns them back on. Do not delete the `.mdc-patches` folder by hand: with the
launch option still there and the files gone, the game does not start. Remove the patches by pasting the command
again and choosing `3`, or with `Uninstall-Patches.bat` (choose `A`). Removal only reads the install record in the game folder and a
newer installer can remove an older install, so you do not need to keep the extracted folder. Starting the game
through `ProjectZomboid64.bat` or `ShowConsole.bat` skips `ProjectZomboid64.json`, so the patches do not load.
Upgrading from 0.2.x: close the game and paste the command or run the new `Install-Patches.bat`; the `.class` files
the old version put into the game folder are removed in the same install. It also recognizes the old TexPipeline v3.0
package (the one that only came with `uninstall.bat`).

| Module | Purpose |
|---|---|
| `core` | Shared Lua bridge, installation fingerprint check and startup status; installed automatically |
| `client-fixes-standard` | Texture leak fixes, 4 GiB texture wait limit, chunk streaming log, player-built room disconnect fixes (two), vehicle animation speed-ups, vehicle teleport fix, vehicle-under-the-floor fix, floor blood speed-up, fix for ground items without a model, fix for errors when placing or removing things on a tile with furniture stacked too high, shared map marker speed-up, fix for the errors when picking up a corpse carrying a lot of items and for storing it in single player, fix for your own weapon going back into your inventory when a zombie climbs through a window, headlight fixes (dark or flickering next to a vehicle with many lights; a headlight switch that stops working in single player after you leave the car running and come back) (32 GB RAM or more) |
| `client-fixes-lowmem` | The same fixes with the vanilla 64 MiB texture limit; excludes the other variants |
| `client-fixes-compat` | Only the vehicle fixes (vehicle animation speed-up, the teleport fix, vehicle under the floor, the headlight switch after you leave a running car and come back in single player), the shared map marker speed-up and the fix for corpses carrying a lot of items. It patches fewer classes, so it is less likely to clash with a mod that replaces game classes (it still can; the installer checks); excludes the other variants |
| `profiler` | DevProfiler for mod developers (always watching: which mod caused the last freeze and which used the most time in the last minute; record for exact numbers: Java → Lua call timing, the five longest frames with the Lua that ran most in them, CSV/JFR export); its UI is the separate mod `MinidoracatDevProfilerFor42` |

<a id="mods-that-replace-game-classes"></a>

**Mods that replace game classes.** Some mods replace game classes: they put `.class` files into the game folder, or,
like PZ_Optimization from 42.22 on, use a Java agent (launch option `-javaagent:pzopt/agent/pzopt-agent.jar`, which
replaces the classes under `pzopt/overrides/` and, by default, merges the changes under `pzopt/branches/` into the
game's classes). If one of them replaces a class this package patches, our patch for
that class would not take effect, so the installer stops with code 7 and changes nothing. Do not delete just the files
it lists: the rest of that mod still needs them, and the game closes when you join a server
([issue #1](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/1)). **PZ_Optimization releases since
2026-12-18 (42.23.0, from release `4ac50dc2`; checked up to `2585ec6a` of 2026-12-21) also replace `Core`, which every
module of this package needs, so no variant can be installed next to them, not even the compatible one**: keep one of
the two. That mod is updated often, so go by what the installer finds on your PC. When the compatible variant does not
clash, you can keep that mod and install `client-fixes-compat` (the installer recommends it); when it does, the only way
is to remove that mod with its own uninstaller (PZ_Optimization: `Uninstall-PZ-Optimization.cmd` in the game folder) and
install a full variant. With PZ_Optimization versions the compatible variant does not clash with, either agent may come
first; both installers put their own first (from 0.3.8; both orders tested at the Java class-loading level with its
42.22.2 revision 3d39148846, and the order with this package first also run in single-player in the game). Up to 0.3.7, this package
placed before it made PZ_Optimization run entirely stock (its `agent.log` says
`already loaded … zombie.ai.State … the game runs stock`), so update to 0.3.8. If you installed a full variant first
and PZ_Optimization after it, this package switches itself off and the game runs unpatched, or only part of it applies;
the installer's status check warns you and, depending on what it finds, tells you to install the compatible version or
to remove one of the two. While PZ_Optimization's "Warm-start cache (Java AOT)" option is on,
the game loads classes from that cache and the installer refuses to install; turn it off first (it takes effect at the
next start, so start the game once more to the main menu and close it). Also, from 42.22 on, a `.class` file in the
same package as an official class makes Java throw `SecurityException` by itself (the installer warns about these),
so such mods built for 42.21 need an update from their authors.

**PZO can be installed next to this package.** PZO (Project Zomboid Optimizer, Workshop 3787481250) adds its own
`PZOptimEngine.jar` to the classpath in the launch settings (on macOS it goes into `Contents/Java`); that jar holds no
game classes. Up to 0.3.19 this installer stopped with code 7 whenever another jar stood before `projectzomboid.jar`,
and took this one, whose name also starts with PZOpt, for PZ_Optimization's cache. Later versions open that jar and only go on when it holds no game classes, so either
install order works (tested on Windows with PZO V5.6.1; the macOS and Linux installers use the same rule but were not
tested in the game). Recording with DevProfiler and PZO's profiler at the same time inflates both results, so record
with one at a time.

**Chad Optimizer cannot be used with this package, not even the compatible version.** Chad Optimizer (Workshop
3850632691) is a Java agent too (launch option `-javaagent:chadboot/ChadBoot.jar`). It changes the same game classes
this package patches first, and this package skips a class that was already changed, whichever loads first. Tested on
2026-12-09 at the Java class-loading level with this package 0.3.11 and that day's Chad Optimizer: the compatible
version gets 5 of its 8 classes (`Core`, `BaseVehicle` and `InventoryItem` are not patched), which leaves only the
fixes for the driver pulled back to an old position, car doors that will not open after walking away with the engine
running, and the shared map marker speed-up; the standard version gets 10 of its 23 classes. The main menu then does
not show this package's status box (not even `CHECK FAILED`); only the console shows `[mdc-agent] NOT APPLIED`. In
0.3.12 and later, the installer stops with code 7 and changes nothing when the launch settings have its
launch option; when only `chadboot/ChadBoot.jar` is left and the launch settings do not have the option (for example
after a Steam update put the original launch settings back), it warns and installs; the status check warns too.
Installers up to 0.3.11 do not check. Pick one: to use this package, first remove Chad Optimizer its own way
(Uninstall in the in-game Chad Optimizer menu; its removal command, `install.ps1 -Uninstall` on Windows or
`install.sh --uninstall` on Linux, in `steamapps/workshop/content/108600/3850632691/mods/ChadOptimizer/payload/` of
your Steam library; or unsubscribe and start the game once to the main menu), then run this installer; to use Chad
Optimizer, do not install this package. Do not delete the `chadboot` folder by hand: while the launch settings still
point to it, the game does not start; if it already does not start, use Steam's Verify integrity of game files to put
the original launch settings back, then run this installer. The installer cannot see these cases: the start where
ZombieBuddy loads it before it is written into the launch settings (ZombieBuddy may also put it back at the next
start), and its option placed in Steam's launch options.

**Windows Smart App Control.** The patches load through a small DLL (`mdc-agent-loader.dll`) that is not code-signed. On a PC where Windows 11 Smart App Control is enforcing, Windows blocks it and the game does not start at all (seen with 0.3.1 on one such PC). From 0.3.2 the installer checks this and stops with code 11 without changing anything; in evaluation mode it installs and warns. If the game stopped starting after Smart App Control switched to enforcing, remove everything by pasting the command again and choosing `3`, or with `Uninstall-Patches.bat`. We do not ask you to change that Windows setting.

**macOS.** Quit the game, open Terminal (Applications ▸ Utilities), paste this line and press Return:

```sh
/bin/bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)"
```

It downloads `MinidoracatClientPatches-<game version>-<package version>-macOS.zip` from the newest release, checks its SHA-256 against the value built into the script, and opens the installer's menu (the same as on Windows). The menu follows your macOS preferred languages (the first one in the list that is one of the 12, English if none is); press `L` to switch, and the choice is saved in `~/Library/Application Support/MinidoracatPatches/lang`. To install or update, choose `1`, check the install plan and type `Y` (`V` for another variant, `M` to keep the memory limit); when it is done, press Return, then `0` to exit. To remove everything, paste the same line and choose `3`. Adding a space and `status` or `uninstall --all` to the end of the line runs that action without the menu; `--lang EN` opens the menu in English (the codes are the same as on Windows). If you only see a line starting with `curl:`, the download failed; paste the line again. The line runs `install-mac.sh` from this repository's release page, so using it means trusting this repository and GitHub; the SHA-256 check catches broken or mismatched downloads, not a compromised repository. To read the script first, run `curl -fsSL <that URL> | less`. For an older package, use `releases/download/client-v<package version>/install-mac.sh` instead of `releases/latest/download/install-mac.sh` (up to 0.3.5 it installs right away instead of opening the menu).

Item `5` of the main menu changes the game memory limit, the same as on Windows (see above).

Without the command: download the `-macOS.zip` (check it with `shasum -a 256`), double-click it to extract it, open Terminal, type `bash ` (with a space), drag `Install-Patches.command` from the extracted folder into the window and press Return; the menus are the same as on Windows. Double-clicking `Install-Patches.command` does not work because macOS blocks scripts that are not notarized.

The installer runs with the Java that comes with the game, finds `Project Zomboid.app` through Steam (or asks you to drag it in, or reads `PZ_APP`), copies the same `MinidoracatClientPatches.jar` into `Project Zomboid.app/Contents/Java/.mdc-patches` and adds one `-javaagent:` option to `JVMOptions` in `Project Zomboid.app/Contents/Info.plist`. The Mac launcher loads a Java agent directly, so there is no loader DLL. The game starts with a 3 GB Java memory limit (`-Xmx3072m`), which is not enough on a server with many mods (the game closes a few minutes after joining with `OutOfMemoryError`); when the limit is below the recommendation for your Mac (8 GB with 32 GB of RAM or more, 6 GB with 16 GB, 4 GB with 12 GB; only 8 GB was tested in the real game), the install plan raises it (press `M` to keep it). Apart from that memory limit, only the one launch-option line of `Info.plist` changes, and removing everything (menu `3`) gives back the original file byte for byte; a memory limit you raised stays, because it is the game's own setting. A Steam update or "Verify integrity of game files" may put back the original `Info.plist` (and the 3 GB limit); the status then shows "installed but not active" and installing again turns the patches back on and the install plan raises the memory limit again. Tested on an Apple silicon Mac, natively and as the Intel (x86_64) build under Rosetta 2; not yet on an Intel Mac.

<a id="linux"></a>

**Linux (native Steam client).** Quit the game, open a terminal, paste this line and press Enter:

```sh
bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-linux.sh)"
```

Without `curl`, replace `curl -fsSL` with `wget -qO-`. It downloads `MinidoracatClientPatches-<game version>-<package version>-Linux.tar.gz` from the newest release, checks its SHA-256 against the value built into the script, and opens the installer's menu (the same as on Windows). The menu language follows the first of `LC_ALL`, `LC_MESSAGES` and `LANG` that is set: `C` or `POSIX` means English; otherwise the languages listed in `LANGUAGE` come first, then that value itself, and the first one that is one of the 12 wins (English if none is). Press `L` to switch; the choice is saved in `${XDG_CONFIG_HOME:-~/.config}/minidoracat-patches/lang`. Installing, removing everything, item `5` for the memory limit, and adding `status`, `uninstall --all` or `--lang EN` to the end of the line work the same as on macOS (see above). Do not run it with `sudo` or as root: the files would belong to root and Steam could not update them later, so the installer refuses. To install an older version, replace `releases/latest/download/install-linux.sh` in the URL with `releases/download/client-v<package version>/install-linux.sh` (the file exists from 0.3.9).

The installer runs with the Java that comes with the game (`projectzomboid/jre64/bin/java`). It looks for the game in these Steam folders and in the other libraries their `libraryfolders.vdf` lists: `~/.local/share/Steam`, `~/.steam/steam` (and `root`, `debian-installation`), `~/.var/app/com.valvesoftware.Steam/` for the Flatpak Steam and `~/snap/steam/common/` for the Snap Steam. If it cannot find the game it asks you to paste the path; you can also set `PZ_DIR` (the lowercase `projectzomboid` folder or the `ProjectZomboid` folder above it). It copies `MinidoracatClientPatches.jar` into `projectzomboid/.mdc-patches` and adds one `-javaagent:` option at the front of the top-level `vmArgs` in `ProjectZomboid64.json`; the Linux launcher loads a Java agent directly, so there is no loader DLL. Apart from a memory limit you agreed to raise, `ProjectZomboid64.json` only gains that one line, and removing everything restores the original file byte for byte. When the limit is below the recommendation for your computer (the same as on Windows), the install plan raises it (press `M` to keep it). If you installed with the manual steps below, you can switch to the command; the installer takes over. If the game's Steam launch options also load this package (`-javaagent` before `--`), remove it there; the entry in `ProjectZomboid64.json` is enough. From 0.3.10 the extra one is ignored (`~/Zomboid/projectzomboid.sh.log` says `[mdc-agent] IGNORED`); with 0.3.9 and older it made the main menu show `CHECK FAILED`. An `-Xmx` before `--` in the launch options also wins over the limit set in `ProjectZomboid64.json` and menu item `5`. From 0.3.10, processes of other users and a Project Zomboid or dedicated server started from another folder no longer block the installer; a process whose origin cannot be determined still does.

**Native build only.** When Steam forces Proton for Project Zomboid, it installs the Windows build (the game folder has `ProjectZomboid64.exe`), and the installer stops and explains the fix: in Steam, right-click Project Zomboid → **Properties** → **Compatibility**, turn off the forced Steam Play compatibility tool, wait for Steam to download the Linux build, and run it again. If the installer cannot run the game's own Java (for example on NixOS and other systems without the usual Linux directory layout), use the manual steps below.

**Linux manual install.** If you do not want the installer, the native Linux Steam launcher can also load the Java agent from the release package directly (the manual steps were tested with 0.3.8 on x86-64 Linux and Project Zomboid 42.22.2, using the `-macOS.zip` then). Quit the game before starting.

1. Download `MinidoracatClientPatches-<game version>-<package version>-Linux.tar.gz` and `SHA256SUMS.txt` from the [latest release](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest). Run `sha256sum MinidoracatClientPatches-<game version>-<package version>-Linux.tar.gz` and compare it with the file's entry in `SHA256SUMS.txt`, then unpack it with `tar -xzf` in a new folder. In Steam, choose **Manage → Browse local files**, open the lowercase `projectzomboid` folder containing `ProjectZomboid64.json`, and compare `sha256sum projectzomboid.jar` there with `jq -r .jarSha256 manifest.json` in the unpacked folder. Continue only if the two hashes match.
2. In the unpacked folder, use `jq` to generate the installation record for the modules you will load. For less than 32 GB of RAM, use `client-fixes-lowmem` in **both** the command and the launcher option below. For the vehicle, map marker and corpse-carrying fixes only, or if you run another mod that replaces game classes and the compatible variant does not clash with it, use `client-fixes-compat` in both places; the manual install skips the installer's conflict check: a class both sides replace is not patched and the main menu shows `CHECK FAILED`; when they also share `Core`, which every module needs, or the whole package stays off, the overlay does not appear at all and only the console shows `[mdc-agent] NOT APPLIED` or `DISARMED`. PZ_Optimization releases since 2026-12-18 clash even with the compatible variant (see [Mods that replace game classes](#mods-that-replace-game-classes)).

   ```sh
   jq -e --arg variant client-fixes-standard '{
     schemaVersion, packageVersion, jarSha256,
     agent: {path: ".mdc-patches/MinidoracatClientPatches.jar", sha256: .agent.sha256},
     modules: [.modules[] | select(.id == "core" or .id == $variant) | {id, name, version, requires}]
   } | select(.schemaVersion == 2 and (.modules | length) == 2)' manifest.json > state.json
   ```

3. After the command succeeds, create `.mdc-patches` inside the lowercase `projectzomboid` folder and copy `MinidoracatClientPatches.jar` and the generated `state.json` into it.
4. Back up `ProjectZomboid64.json`. Add this line immediately after the opening `[` of its top-level `"vmArgs"` array, before the existing options:

   ```json
   "-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core,client-fixes-standard",
   ```

Start the game from Steam. The main-menu overlay should list `core` and your client fixes. In `~/Zomboid/console.txt`, look for `[MinidoracatPatches]` with `compatible=true` and the two `installed=` lines. If the agent reports `ARMED` but the menu says `CHECK FAILED`, the next line in the overlay gives the reason.

Updating: for a new package version, quit the game, download and verify the new archive (step 1), then replace `MinidoracatClientPatches.jar` and regenerate `state.json` from the new `manifest.json` (steps 2 and 3; keeping an old `state.json` with a new jar fails with `patch file mismatch`). When an overlay message mentions the patch manager (for example `run the patch manager`), a manual install redoes steps 1–3 and makes sure the launcher option names the same variant; if the message is `classes not patched`, switch both to `client-fixes-compat`; if that changes nothing, the other mod also replaces classes the compatible variant needs, and you can keep only one of the two. After a game update, the patches switch themselves off until a matching package is released.

Uninstalling: quit the game and remove the added launcher line **first**, then remove the two files you copied into `.mdc-patches`. A Steam update or file verification can reset `ProjectZomboid64.json`; check `projectzomboid.jar` against `manifest.json` again before re-enabling the patch.

Build the package yourself with `build-client.ps1` (it also needs MinGW-w64 gcc, for the small agent loader DLL, and Git for Windows' bash, to test the macOS and Linux launcher scripts and to pack the Linux tar.gz); installer tests:
`powershell -NoProfile -ExecutionPolicy Bypass -File patcher/tests-client-installer/Run-InstallerTests.ps1`
(do not run them while a Project Zomboid JVM is running).
