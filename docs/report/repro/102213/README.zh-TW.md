# 重現 102213：chunk 載入時 `IsoRoom.hasLightSwitches` 丟出 NPE

（`README.md` 的完整繁體中文翻譯。）

論壇主題 102213。單人、原版 42.22.2、`-debug`。重現包是一個很小的 Lua MOD。只用原版 API，沒有相依。

## 它證明什麼

玩家自建的房間可能留下一些格子，指向 `def` 已經是 null 的房間。這種格子所在的 chunk 被載入時，`IsoLightSwitch.chunkLoaded` 會對那個房間呼叫 `IsoRoom.hasLightSwitches`。NPE 在 `IngameState.updateInternal` 被接住。接著遊戲存檔並退回主選單。

## 安裝

1. 把 `Repro102213` 資料夾複製到 `%UserProfile%\Zomboid\mods\`（Linux／macOS：`~/Zomboid/mods/`）。結果是 `Zomboid/mods/Repro102213/42/mod.info`。
2. 用 `-debug` 啟動參數開遊戲。
3. 在主選單開 Mods，啟用「Repro 102213 (IsoRoom.hasLightSwitches NPE)」。不要啟用其他 MOD。

## 執行

1. 用 `-debug` 時，主選單的畫面中間有一份 debug 情境清單。點「Repro 102213 - stale player-built room」。
2. 什麼都不用做。遊戲載入完成後腳本會自己開始。這個情境關掉了殭屍。

腳本每一步印一行 console。每一行都以 `[Repro102213]` 開頭。

1. 等 6 秒讓區域載入。
2. 在 14322,4969 蓋 8 間封閉的 3x3 房間。每間房有木牆（`walls_exterior_wooden_01_40`／`_41`），並在 z=1 鋪地板當屋頂（`carpentry_02_58`）。每間房各在一個 chunk，離玩家 20 到 50 格。
3. 等到房間被辨識（`rooms recognized 8/8`）。
4. 傳送到 10758,9772（大約 4000 格外），等 6 秒。
5. 傳回 14322,4969。接下來 8 秒，每個 tick 在 14325,4972 加上或拆掉一面牆。
6. 重複步驟 4 和 5，最多 12 個循環。

## 預期結果

在 42.22.2，第一次傳回之後遊戲馬上退回主選單。這發生在遊戲載入完成後不到 30 秒。`console.txt` 會有：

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

行號來自 42.22.2（build 3d39148846）。

如果 12 個循環都跑完，最後一行是`[Repro102213] DONE 12 cycles without a crash (not reproduced)`。大約要 4 分鐘（12 個循環各約 14 秒，加上前置）。

可能看到的其他行：

- `ABORT room squares did not load within 60 s` 或 `ABORT only N/8 rooms recognized`：前置失敗。請把 `console.txt` 傳給我們。

## 不裝 MOD 的做法（debug 主控台）

整份腳本放不進 debug 主控台的 Lua 指令列（上限 256 個字元）。改成從磁碟載入檔案：

1. 把 `Repro102213/42/media/lua/client/Repro102213.lua` 複製到 `%UserProfile%\Zomboid\Lua\Repro102213.lua`。
2. 用 `-debug` 啟動遊戲，不啟用任何 MOD，開一個單人遊戲。腳本會自己把玩家傳送到 14322,4969。
3. 在 debug 主控台的 Lua 指令列執行：

   ```
   reloadLuaFile(getMyDocumentFolder().."/Lua/Repro102213.lua") Repro102213.start()
   ```

   `Repro102213.start()` 要寫在同一行或之後再呼叫，不能寫在檔案裡面：檔案執行期間，`reloadLuaFile` 會忽略 `Events.*.Add`。

預期結果和上面相同。

## 備註

- 觸發點是加牆、拆牆。每次變動都會讓 IsoRegions 的重建清掉玩家自建的房間。還排在 `loadInMainThread` 佇列裡的 chunk，格子仍然指向那些已被清掉的房間。
- 我們在原版 42.22.2 的結果，都是玩家從 14322,4969 開始、殭屍關閉：
  - debug 情境：3 輪中 3 輪在第一次傳回時崩潰。
  - 上面那一行主控台指令，照主控台的做法用 `loadstring` 執行：1 輪中 1 輪在第一次傳回時崩潰。
- 在 42.21.0，這個情境較早的版本 2 輪中 2 輪崩潰。
