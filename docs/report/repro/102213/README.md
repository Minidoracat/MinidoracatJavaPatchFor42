# Repro 102213: NPE in `IsoRoom.hasLightSwitches` on chunk load

Forum topic 102213. Single player, vanilla 42.22.2, `-debug`. The repro is one small Lua mod.
It uses vanilla API only and has no dependencies.

## What it shows

Player-built rooms can leave squares that point to a room whose `def` is already null.
When such a square's chunk is loaded, `IsoLightSwitch.chunkLoaded` calls
`IsoRoom.hasLightSwitches` on that room. The NPE is caught in `IngameState.updateInternal`.
The game then saves and returns to the main menu.

## Install

1. Copy the folder `Repro102213` to `%UserProfile%\Zomboid\mods\`
   (Linux/macOS: `~/Zomboid/mods/`).
   The result is `Zomboid/mods/Repro102213/42/mod.info`.
2. Start the game with the `-debug` launch option.
3. In the main menu, open Mods and enable "Repro 102213 (IsoRoom.hasLightSwitches NPE)".
   Do not enable other mods.

## Run

1. With `-debug`, the main menu shows a debug scenario list in the middle of the screen.
   Click "Repro 102213 - stale player-built room".
2. Do nothing. The script starts by itself when the game has loaded.
   Zombies are off for this scenario.

The script prints one console line per step. All lines start with `[Repro102213]`.

1. Wait 6 s for the area to load.
2. At 14322,4969, build 8 closed 3x3 rooms.
   Each room has wooden walls (`walls_exterior_wooden_01_40` / `_41`) and a floor on z=1 as the roof
   (`carpentry_02_58`). Each room is in its own chunk, 20 to 50 tiles from the player.
3. Wait until the rooms are recognized (`rooms recognized 8/8`).
4. Teleport to 10758,9772 (about 4000 tiles away) and wait 6 s.
5. Teleport back to 14322,4969.
   For 8 s, add or remove one wall at 14325,4972 on every tick.
6. Repeat steps 4 and 5, up to 12 cycles.

## Expected result

On 42.22.2 the game returns to the main menu right after the first teleport back.
That is less than 30 s after the game has loaded.
`console.txt` shows:

```
[Repro102213] cycle 1/12: teleported back to 14322,4969, toggling the wall at 14325,4972 every tick for 8000 ms
ERROR: General      f:...> IngameState.updateInternal> Exception thrown
	java.lang.NullPointerException: Cannot read field "objects" because "this.def" is null at IsoRoom.hasLightSwitches(IsoRoom.java:604).
	Stack trace:
		zombie.iso.areas.IsoRoom.hasLightSwitches(IsoRoom.java:604)
		zombie.iso.objects.IsoLightSwitch.chunkLoaded(IsoLightSwitch.java:881)
		zombie.iso.IsoChunk.loadInMainThread(IsoChunk.java:2930)
		zombie.iso.IsoChunk.doLoadGridsquare(IsoChunk.java:3865)
		zombie.iso.IsoChunkMap.updateInternal(IsoChunkMap.java:218)
		...
		zombie.gameStates.IngameState.updateInternal(IngameState.java:1550)
...
STATE: exit zombie.gameStates.IngameState
```

Line numbers are from 42.22.2 (build 3d39148846).

If all 12 cycles finish, the last line is
`[Repro102213] DONE 12 cycles without a crash (not reproduced)`.
That should take about 4 minutes (12 cycles of about 14 s, plus setup).

Other lines you may see:

- `ABORT room squares did not load within 60 s` or `ABORT only N/8 rooms recognized`:
  the setup failed. Please send us `console.txt`.

## Without installing the mod (debug console)

The whole script does not fit in the debug console's Lua command line (256 characters).
Load the file from disk instead:

1. Copy `Repro102213/42/media/lua/client/Repro102213.lua` to `%UserProfile%\Zomboid\Lua\Repro102213.lua`.
2. Start the game with `-debug`, with no mods enabled, and start a single-player game.
   The script teleports the player to 14322,4969 by itself.
3. In the Lua command line of the debug console, run:

   ```
   reloadLuaFile(getMyDocumentFolder().."/Lua/Repro102213.lua") Repro102213.start()
   ```

   Call `Repro102213.start()` in the same line or later, not inside the file:
   `reloadLuaFile` ignores `Events.*.Add` while the file is running.

The expected result is the same as above.

## Notes

- The wall toggle is the trigger. Each change makes the IsoRegions rebuild clear the player-built rooms.
  Chunks that are still queued for `loadInMainThread` keep squares that point to those cleared rooms.
- Our results on vanilla 42.22.2, all with the player starting at 14322,4969 and zombies off:
  - Debug scenario: 3 runs out of 3 crashed on the first teleport back.
  - The console line above, run through `loadstring` like the console does: 1 run out of 1 crashed on the first teleport back.
- On 42.21.0, an earlier version of this scenario crashed in 2 runs out of 2.
