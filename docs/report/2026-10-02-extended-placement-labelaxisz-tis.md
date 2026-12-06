# TIS 回報草稿：延伸 3D 放置模式視窗讀了不存在的欄位，Z 軸標籤最寬時打不開（未送出）

- 狀態：草稿，不送出（2026-12-01 決定：原版字型與翻譯走不到這一行，做不出純原版重現）。本 repo 沒有對應修補：錯誤在原版 client 端的 Lua。我們的中文翻譯包 CatLangFor42 以 `ISExtendedPlacementUI_Flx.lua` 包裝 `adjust()`，執行前補上 `labelaxisz` 別名。
- 事件：2026-10-02 Player-M 在翻譯包的 Workshop 頁回報「延伸 3D 放置模式」一用就報錯，停用翻譯包就正常（純原版與只裝翻譯包各試過）。
- 資料來源：42.21.0 原版 Lua；原版與翻譯包的字型檔，照 `AngelCodeFont.getWidth` 的算法逐檔計算標籤寬度；實機 SP（非 debug、繁中）三輪：字級「中」修正前、字級「中」補上別名後、字級「小」對照。
- 已確認：(1) 原版 29 個語言、5 個字級，Z 軸標籤都不會比 X、Y 寬，純原版走不到這一行；(2) 翻譯包字型在字級「中」（`fontSize=3`，2x 圖集）的 `Z` 比 `X` 寬 1px，`UIFont.NewMedium` 量得 X/Y/Z＝38/37/39；(3) 經右鍵選單同一個 handler 實機重現，堆疊 `adjust:301` ← `initialise:132` ← `ISExtendedPlacementAction.perform:24`，視窗沒有出現，動作佇列照常清空；字級「小」正常；補上別名後字級「中」的視窗正常開啟，輸入框對齊在 Z 軸標籤之後。
- 影響範圍：任何讓 Z 軸標籤最寬的字型或翻譯 MOD。字級「隨視窗高度縮放」（預設）在視窗高 1212–1475 px 時會落到字級「中」。
- 順帶發現：掃過 42.21.0 全部 Lua，讀取從未賦值欄位的地方另有兩處，都找不到呼叫端（Lua 與 Java 都沒有），玩家碰不到，附在回報的 Notes。

```text
[42.21.0] ISExtendedPlacementUI:adjust() reads self.labelaxisz, which is never assigned; Extended 3D Placement fails to open when the Z Axis label is the widest

Version: 42.21.0, Windows client. Reproduced in single player; the code is client-side Lua.

Summary
In media/lua/client/ISUI/ISExtendedPlacementUI.lua, ISExtendedPlacementUI:adjust(), lines 300-301:

    if getTextManager():MeasureStringX(self.font, self.labelzmov.name) > biggestWidth then
        biggestWidth = getTextManager():MeasureStringX(self.font, self.labelaxisz.name);

Nothing in the game's Lua assigns self.labelaxisz. The Z Axis label is self.labelzmov. Line 301 only runs when the Z Axis label is wider than both the X Axis and Y Axis labels in UIFont.NewMedium. With the shipped fonts and translations that never happens: we computed the three label widths from the shipped font files for all 29 languages at all 5 font sizes, and the Z label is never the widest. So the bug cannot be seen in vanilla, but a font or translation mod can make the Z label the widest. Then initialise() throws before addToUIManager(), and choosing Extended 3D Placement only logs an error.

How we found it
Players of our Chinese translation mod reported that Extended 3D Placement stopped working and worked again when the mod was disabled. The mod ships its own font. At font size Medium (fontSize=3, the 2x atlas; the Auto setting also picks it for window heights from 1212 to 1475 px) its "Z" glyph is 1 px wider than its "X", and the three labels measure X=38, Y=37, Z=39.

Steps to reproduce
1. Make IGUI_ExtendedPlacement_ZAxis measure wider than the X and Y labels in UIFont.NewMedium, for example by giving it a longer text in a translation file.
2. Put an item on the ground, right-click it and choose Extended 3D Placement.

Result
The window does not open. The console shows:

    attempted index: name of non-table: null
    Lua(Vanilla).adjust(ISExtendedPlacementUI.lua:301)
    Lua(Vanilla).initialise(ISExtendedPlacementUI.lua:132)
    Lua(Vanilla).perform(ISExtendedPlacementAction.lua:24)

Suggested fix
On line 301, use self.labelzmov.name instead of self.labelaxisz.name.

Notes
While looking for similar typos we found two more reads of fields that are never assigned. We found no caller for either in Lua or Java, so players should not reach them:
- ISAdminPanelUI:onOptionMouseDown(), branch button.internal == "BUILDCHEAT", reads self.buildCheatBtn. No button uses that internal.
- ModListPanel:applyUnsupportedMods() reads self.unsupportedModsTickbox. Nothing calls the function.

We work around the main bug in our mod by setting self.labelaxisz = self.labelaxisz or self.labelzmov before the original adjust() runs. A vanilla fix would let us remove that.
```
