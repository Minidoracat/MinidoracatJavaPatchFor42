# 客戶端修補包：安裝說明

[English](client.en.md) | **繁體中文** · [回到 README](../README.zh-TW.md)

修補包修了哪些問題：重點在 [README](../README.zh-TW.md#客戶端修補修了什麼)，每一項修補在[修補目錄](catalog.md#客戶端修補發布包)。


給玩家使用。關閉遊戲，打開 PowerShell（按 Windows 鍵，輸入 `PowerShell`，按 Enter），貼上這一行按 Enter：

```powershell
irm https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-windows.ps1 | iex
```

它會從最新的發布下載 `MinidoracatClientPatches-<遊戲版本>-<包版本>.zip`，用腳本內建的值比對 SHA-256，解壓到暫存資料夾再開安裝器的選單；暫存資料夾用完就刪。選單有 12 種語言（繁體中文、简体中文、English、日本語、한국어、Русский、Español、Português (Brasil)、Türkçe、Français、Polski、Deutsch），預設跟著 Windows 的語言（依序看語言喜好設定、顯示語言、地區格式；只看得出是中文、分不出繁簡時看遊戲的語言設定，再分不出就用繁體中文；不是這 12 種就用英文）。主選單按 `L` 換語言，選過會記在 `%LOCALAPPDATA%\MinidoracatPatches\lang`，下次直接用；在語言畫面按 `A` 改回跟著系統。繁體中文與英文以外的翻譯由機器產生，意思有出入時以英文或繁體中文為準。主選單最上面會寫目前狀態、原因和下一步。安裝或更新：輸入 `1`，安裝器列出一張安裝計畫：建議的版本（已裝過就沿用那個版本；沒裝過時 32GB 以上 RAM 選標準版，其餘選省記憶體版；遊戲資料夾裡已有其他 MOD 替換完整版要修補的 class 時改選相容版）、把遊戲記憶體上限調到建議值，以及會改動哪些檔案。按 `V` 改選標準／省記憶體／相容版、`M` 改成不調記憶體、`D` 加裝 DevProfiler（進階），輸入 `Y` 開始安裝，`N` 取消；完成後按 Enter，再輸入 `0` 離開。遊戲還開著時安裝器會停下來，關掉遊戲後按 `R` 重新檢查。要全部移除或看狀態，貼同一行，在選單選 `3`（全部移除，先列出會移除的東西再確認）或 `4`（查看狀態）。

**調整遊戲記憶體上限（0.3.7 起）。** 主選單的 `5` 會顯示目前的上限和這台電腦的建議值。選 `5` 之後輸入 `1` 改成建議值、`2` 自己輸入（MB 整數，至少 3072、不能超過電腦的記憶體，超過一半會提醒）、`3` 恢復遊戲預設的 3072 MB，再輸入 `Y` 確認。它只改 `ProjectZomboid64.json`（macOS 是 `Info.plist`）的 `-Xmx`，有沒有裝修補都能用，下次開遊戲生效。移除修補不會改回；Steam 的「驗證遊戲檔案的完整性」會回到 3072 MB。Windows 與 Linux 裝了 PZ_Optimization 時，它可能在遊戲啟動時自己改掉這個值。

要直接執行某個動作而不開選單，改用 `& ([scriptblock]::Create((irm <上面的網址>))) status` 這種寫法，最後的參數原樣交給安裝器（例如 `status`、`uninstall -All`；只加 `-Lang EN` 會用英文開選單，代碼還有 `CH`、`CN`、`JP`、`KO`、`RU`、`ES`、`PTBR`、`TR`、`FR`、`PL`、`DE`）。這行指令執行的是本 repo 發布頁上的 `install-windows.ps1`，用它就是信任這個 repo 和 GitHub；比對 SHA-256 只能擋下載損壞或版本不同步，擋不了 repo 被盜用。想先看內容可以只執行 `irm <那個網址>`。要裝舊版，把網址裡的 `releases/latest/download` 換成 `releases/download/client-v<包版本>`（0.3.5 起才有這個檔；0.3.5 不帶參數時會直接安裝，不開選單）。

**中國大陸打不開 GitHub（鏡像）**：把這頁指令裡的 `https://github.com/Minidoracat/MinidoracatJavaPatchFor42` 換成 `https://mdc-javapatch.pages.dev`，其餘照舊（macOS、Linux 與舊版的網址也一樣）；簡體中文的說明頁在 <https://mdc-javapatch.pages.dev>。鏡像是作者在 Cloudflare Pages 上維護的轉送站：三支腳本與安裝包都轉自本 repo 的 Releases，腳本只把 GitHub 的網址換成鏡像網址、其餘逐位元組相同，安裝包照樣比對腳本內建的 SHA-256。用鏡像時，除了本 repo 與 GitHub，還要信任作者的 Cloudflare 帳號。發布頁本身沒有鏡像，不貼指令的下載方式仍要連 GitHub。

不想貼指令：從 [Releases](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases) 下載 `MinidoracatClientPatches-<遊戲版本>-<包版本>.zip`，並與 `SHA256SUMS.txt` 比對（`Get-FileHash .\MinidoracatClientPatches-*.zip`）。

1. 關閉遊戲，把整個 zip 解壓縮到任何資料夾（桌面、下載都可以，不必放進遊戲目錄）。安裝程式會自己透過 Steam
   找到遊戲目錄，遊戲裝在別的硬碟也找得到；找不到時才會請你貼上路徑（也可以用 `-GameDir "<路徑>"` 指定）。
2. 執行 `Install-Patches.bat`，輸入 `1`（安裝或更新）。
3. 看過安裝計畫（建議的版本、把遊戲記憶體上限調到建議值）後輸入 `Y` 開始安裝；要改選標準／省記憶體／相容版按 `V`，不想調記憶體按 `M`。

安裝器的語言規則同上（主選單按 `L` 或加 `-Lang <代碼>` 切換）。它只接受對應的遊戲版本，會比對 `projectzomboid.jar` 與包內檔案的 SHA-256。0.3.0 起修補以 Java agent 載入（42.22 起官方 jar 加了簽章，以前把 `.class` 檔放進遊戲資料夾的做法會讓遊戲起不來）：安裝器把 `MinidoracatClientPatches.jar` 和一個小小的載入器 `mdc-agent-loader.dll`（遊戲的啟動器要靠它才載入得了 Java agent，原始碼在 `patcher/agent-loader/`）放進遊戲資料夾的 `.mdc-patches`，並在 `ProjectZomboid64.json` 加一條 `-agentpath:` 啟動參數，遊戲本身的檔案不動；卸載時只拿掉那一條，其他設定（例如自己改過的 `-Xmx`）原樣保留，安裝時同意調高的記憶體上限也一樣保留（要回到 3072 MB 用 Steam 驗證遊戲檔案的完整性），中斷的安裝也能復原。**遊戲更新前不必先移除**：jar 換了，修補會自動停用、照原版執行。Steam 更新常把 `ProjectZomboid64.json` 換回原版，這時修補沒有啟用（安裝器查看狀態會顯示「已安裝但沒有啟用」），等對應新版的包發布後再貼一次一行指令（或重新執行 `Install-Patches.bat`）即可。不要手動刪 `.mdc-patches` 資料夾：啟動參數還在而檔案不在時，遊戲起不來；要移除請再貼一次一行指令選 `3`，或執行 `Uninstall-Patches.bat`（選 `A`）。移除只看遊戲資料夾裡的安裝紀錄，用比較新的安裝器也能移除舊版，所以用 zip 安裝的也不必留著解壓縮的資料夾（刪掉了就貼一行指令）。從 `ProjectZomboid64.bat` 或 `ShowConsole.bat` 啟動不會讀 `ProjectZomboid64.json`，修補不會載入。從 0.2.x 升級：關閉遊戲，直接用一行指令或新版 `Install-Patches.bat` 安裝，舊版放進遊戲資料夾的 `.class` 檔會在同一次安裝裡移除；只附 `uninstall.bat` 的舊版 TexPipeline v3.0 也認得。

| 模組 | 用途 |
|---|---|
| `core` | 共用 Lua bridge、安裝指紋驗證與啟動狀態；自動安裝 |
| `client-fixes-standard` | 貼圖洩漏修復、4 GiB 貼圖等待門檻、chunk 串流紀錄、自建房斷線修正（兩項）、車輛動畫加速、開車瞬移修正、車被推到地板下修正、地上血跡加速、沒有模型的地上物品修正、同一格疊太多層家具時放上或拿走東西丟例外的修正、分享地圖標記加速、物品很多的屍體抬起時跳錯誤與單機放不進容器的修正、殭屍爬窗時自己的武器被卸回背包的修正、車燈的修正（旁邊的車燈很多時大燈全暗或閃爍；單人沒熄火走遠回來後大燈開關失靈）（32GB 以上 RAM） |
| `client-fixes-lowmem` | 同一組修正，保留原版 64 MiB 貼圖門檻；與其他版本互斥 |
| `client-fixes-compat` | 只含車輛修正（車輛動畫加速、開車瞬移、車被推到地板下、單人沒熄火走遠回來後大燈開關失靈）、分享地圖標記加速與物品很多的屍體的修正，修補的 class 比較少，和替換遊戲 class 的 MOD 撞到的機會較低（仍可能撞到，安裝器會核對）；與其他版本互斥 |
| `profiler` | 給模組開發者的 DevProfiler（平常就在看：剛才卡的那一下是哪個 MOD、最近一分鐘誰最吃效能；要精確數字再錄製：Java → Lua 呼叫計時、最長的五幀與那幾幀跑得最多的 Lua、CSV／JFR 匯出）；介面是另一個 mod `MinidoracatDevProfilerFor42` |

<a id="mods-that-replace-game-classes"></a>

**和替換遊戲 class 的 MOD 一起用。** 有些 MOD 會替換遊戲的 class：把 `.class` 檔放進遊戲資料夾，或像 PZ_Optimization 在 42.22 起改用 Java agent（啟動參數 `-javaagent:pzopt/agent/pzopt-agent.jar`，換掉 `pzopt/overrides/` 底下的 class，並預設把 `pzopt/branches/` 底下的改寫併進遊戲的 class）。它替換了本包要修補的 class 時，本包對那個 class 的修補不會生效，安裝器會以 code 7 停止、不改任何檔案。不要只刪除它列出的檔案：那個 MOD 的其他檔案還需要它們，刪掉後遊戲會在進服時直接關閉（[issue #1](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/issues/1)）。**2026-12-18 起的 PZ_Optimization（42.23.0，release `4ac50dc2` 以後，核對到 2026-12-21 的 `2585ec6a`）連本包每個模組都要用的 `Core` 都換，所以任何版本都裝不上，相容版也一樣**；只能二選一。它的版本更新很快，以安裝器當場核對的結果為準。相容版沒有撞到時，可以保留那個 MOD、改裝 `client-fixes-compat`（安裝器會建議）；撞到時只能用那個 MOD 自己的卸載器把它移除（PZ_Optimization：遊戲資料夾裡的 `Uninstall-PZ-Optimization.cmd`）後裝完整版。相容版沒有撞到的 PZ_Optimization 版本，兩個 agent 誰排前面都可以，兩邊的安裝器都會把自己排在最前面（0.3.8 起；用它 42.22.2 版的 revision 3d39148846 在 Java 載入層實測兩種順序，本包排前面的順序另在單機實機跑過）。0.3.7 以前的本包排在它前面時，會讓它整個以原版執行（它的 `agent.log` 寫 `already loaded … zombie.ai.State … the game runs stock`），請更新到 0.3.8。先裝完整版、之後才裝 PZ_Optimization 時，本包會整包不啟用、照原版跑，或只套上一部分；安裝器的狀態查詢會警告，並依核對結果請你改裝相容版，或二選一移除一個。PZ_Optimization 的「Warm-start cache (Java AOT)」選項開著時，遊戲從它的快取載入 class，安裝器會拒絕安裝；先關掉它（下次啟動才生效，所以關掉後要再開一次遊戲到主選單、再關閉）。另外，42.22 起和官方 class 同 package 的 `.class` 檔本身就會讓 Java 丟 `SecurityException`（安裝器看到會提醒），為 42.21 做的這類 MOD 要等作者更新。

**PZO 可以一起裝。** PZO（Project Zomboid Optimizer，Workshop 3787481250）在啟動設定的 classpath 多放一個自己的 `PZOptimEngine.jar`（macOS 放在 `Contents/Java`），裡面沒有遊戲的 class。本包 0.3.19 以前看到 `projectzomboid.jar` 前面有別的 jar 就以代碼 7 停止，還因為檔名也是 PZOpt 開頭，把它誤說成 PZ_Optimization 的快取；之後的版本會打開那個 jar 看，確定沒有遊戲的 class 才放行，所以誰先裝都可以（PZO V5.6.1、Windows 實測；macOS 與 Linux 的安裝器用同一條規則，沒有在遊戲裡測過）。DevProfiler 和 PZO 的分析器同時錄會互相墊高數字，平常只錄一邊。

**Chad Optimizer 不能一起用，相容版也一樣。** Chad Optimizer（Workshop 3850632691）也是 Java agent（啟動參數 `-javaagent:chadboot/ChadBoot.jar`），它會先改掉本包要修補的同一批遊戲 class，本包看到 class 已被改過就不套用，誰排前面都一樣。2026-12-09 用本包 0.3.11 和 Chad Optimizer 當天的版本在 Java 載入層實測：相容版 8 個 class 只套上 5 個（`Core`、`BaseVehicle`、`InventoryItem` 沒套上），還有效的只剩駕駛被拉回舊位置、沒熄火下車走遠後車門打不開、分享地圖標記加速三項；標準版 23 個 class 只套上 10 個。這時主選單不會出現本包的狀態框（連 `CHECK FAILED` 也不會出現），只有 console 看得到 `[mdc-agent] NOT APPLIED`。0.3.12 起，安裝器看到啟動設定裡有它的啟動參數就以 code 7 停止、不改任何檔案；只剩 `chadboot/ChadBoot.jar`、啟動設定沒有它的參數（例如 Steam 更新把啟動設定換回原版）時，警告後照裝；狀態查詢也會警告。0.3.11 以前的安裝器不檢查。請二選一：要用本包，先用 Chad Optimizer 自己的方式移除它（遊戲內 Chad Optimizer 選單的移除（UNINSTALL）；它附的移除指令，Windows 是 `install.ps1 -Uninstall`、Linux 是 `install.sh --uninstall`，在 Steam 收藏庫的 `steamapps/workshop/content/108600/3850632691/mods/ChadOptimizer/payload/`；或取消訂閱後開一次遊戲到主選單），再執行本安裝器；要用 Chad Optimizer，就不要裝本包。不要手動刪 `chadboot` 資料夾：啟動設定還指著它時，遊戲會開不起來；已經開不起來時，用 Steam 的「驗證遊戲檔案的完整性」把啟動設定換回原版，再執行本安裝器。安裝器看不到這幾種情況：經 ZombieBuddy 載入它、還沒寫進啟動設定的那一次（之後 ZombieBuddy 也可能在下次開遊戲時把它裝回來），以及把它的參數寫在 Steam 啟動選項。

**Windows 智慧型應用程式控制。** 修補靠一個沒有程式碼簽章的小 DLL（`mdc-agent-loader.dll`）載入。Windows 11 的智慧型應用程式控制在強制模式的電腦上，Windows 會擋下它，遊戲完全開不起來（在一台這樣的電腦上用 0.3.1 實測）。0.3.2 起安裝器會先檢查，遇到就以代碼 11 停止、不變更任何檔案；評估模式照常安裝並警告。安裝後它才轉成強制模式、遊戲開不起來時，再貼一次一行指令選 `3`，或執行 `Uninstall-Patches.bat` 全部移除。我們不會要你去改那個 Windows 設定。

**macOS。** 結束遊戲，打開「終端機」（應用程式 › 工具程式），貼上這一行按 Return：

```sh
/bin/bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-mac.sh)"
```

它會從最新的發布下載 `MinidoracatClientPatches-<遊戲版本>-<包版本>-macOS.zip`，用腳本內建的值比對 SHA-256，再開安裝器的選單（和 Windows 版相同）。選單跟著 macOS 的偏好語言（取清單裡第一個屬於那 12 種的語言，都不是就用英文），按 `L` 換語言，選過會記在 `~/Library/Application Support/MinidoracatPatches/lang`。安裝或更新：輸入 `1`，看過安裝計畫後輸入 `Y`（`V` 改選標準／省記憶體／相容版、`M` 不調記憶體）；完成後按 Return，再輸入 `0` 離開。全部移除也是貼同一行，選 `3`。同一行最後加一個空格和 `status` 或 `uninstall --all` 會直接執行那個動作、不開選單；加 `--lang EN` 會用英文開選單（代碼和 Windows 版相同）。只看到一行 `curl:` 開頭的英文就是沒下載成功，再貼一次即可。這行指令執行的是本 repo 發布頁上的 `install-mac.sh`，用它就是信任這個 repo 和 GitHub；比對 SHA-256 只能擋下載損壞或版本不同步，擋不了 repo 被盜用。想先看內容可以執行 `curl -fsSL <那個網址> | less`。要裝舊版，把網址裡的 `releases/latest/download/install-mac.sh` 換成 `releases/download/client-v<包版本>/install-mac.sh`（0.3.5 以前不帶參數時會直接安裝，不開選單）。

主選單的 `5` 可以調整遊戲記憶體上限，用法和 Windows 版相同（見上方）。

不想貼指令：下載 `-macOS.zip`（可用 `shasum -a 256` 比對），雙擊解壓縮，打開「終端機」，輸入 `bash `（後面有一個空格），把解壓出來的 `Install-Patches.command` 拖進視窗再按 Return；之後的選單和 Windows 版相同。直接雙擊 `Install-Patches.command` 不行，macOS 會擋下沒有經過公證的腳本。

安裝器用遊戲自帶的 Java 執行，會透過 Steam 找到 `Project Zomboid.app`（找不到時請你拖進視窗，也可以用 `PZ_APP` 指定），把同一個 `MinidoracatClientPatches.jar` 放進 `Project Zomboid.app/Contents/Java/.mdc-patches`，並在 `Project Zomboid.app/Contents/Info.plist` 的 `JVMOptions` 加一條 `-javaagent:` 啟動參數。Mac 的啟動器可以直接載入 Java agent，所以不需要載入器 DLL。遊戲預設最多只用 3 GB Java 記憶體（`-Xmx3072m`），MOD 多的伺服器不夠用，連線幾分鐘後會以 `OutOfMemoryError` 閃退；上限低於這台 Mac 的建議值時（記憶體 32 GB 以上建議 8 GB、16 GB 以上 6 GB、12 GB 以上 4 GB；只有 8 GB 在遊戲裡實測過），安裝計畫會把它調高（不想調就按 `M`）。除了記憶體上限，`Info.plist` 只會多那一行啟動參數，全部移除（選單 `3`）後逐位元組回到原本的檔案；調高過的記憶體上限是遊戲本身的設定，移除時不會改回。Steam 更新或「驗證遊戲檔案的完整性」可能把 `Info.plist` 換回原版（記憶體也回到 3 GB），這時狀態會顯示「已安裝但沒有啟用」，再安裝一次就會恢復，安裝計畫也會再把記憶體調高。在 Apple 晶片的 Mac 上測試過（原生，以及用 Rosetta 2 跑 Intel（x86_64）版）；還沒有在 Intel Mac 上實測。

<a id="linux"></a>

**Linux 原生 Steam 客戶端。** 結束遊戲，打開終端機，貼上這一行按 Enter：

```sh
bash -c "$(curl -fsSL https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-linux.sh)"
```

沒有 `curl` 時，把 `curl -fsSL` 換成 `wget -qO-`。它會從最新的發布下載 `MinidoracatClientPatches-<遊戲版本>-<包版本>-Linux.tar.gz`，用腳本內建的值比對 SHA-256，再開安裝器的選單（和 Windows 版相同）。選單語言看 `LC_ALL`、`LC_MESSAGES`、`LANG` 第一個有設定的值：是 `C` 或 `POSIX` 就用英文，否則先看 `LANGUAGE` 列的語言，再看那個值本身，取第一個屬於那 12 種的語言（都不是就用英文）。按 `L` 換語言，選過會記在 `${XDG_CONFIG_HOME:-~/.config}/minidoracat-patches/lang`。安裝、全部移除、主選單 `5` 調整記憶體上限，以及在同一行最後加 `status`、`uninstall --all`、`--lang EN` 的用法都和 macOS 相同（見上方）。不要用 `sudo` 或 root 執行：裝出來的檔案會變成 root 的，之後 Steam 更新不了，所以安裝器會直接拒絕。要裝舊版，把網址裡的 `releases/latest/download/install-linux.sh` 換成 `releases/download/client-v<包版本>/install-linux.sh`（0.3.9 起才有這個檔）。

安裝器用遊戲自帶的 Java（`projectzomboid/jre64/bin/java`）執行。它會在這些 Steam 資料夾，以及它們的 `libraryfolders.vdf` 列出的其他資料庫找遊戲：`~/.local/share/Steam`、`~/.steam/steam`（還有 `root`、`debian-installation`）、Flatpak 版的 `~/.var/app/com.valvesoftware.Steam/`、Snap 版的 `~/snap/steam/common/`。找不到時會請你貼上路徑，也可以用環境變數 `PZ_DIR` 指定（小寫的 `projectzomboid` 資料夾或上一層的 `ProjectZomboid` 都可以）。它把 `MinidoracatClientPatches.jar` 放進 `projectzomboid/.mdc-patches`，並在 `ProjectZomboid64.json` 最外層 `vmArgs` 的最前面加一條 `-javaagent:` 啟動參數；Linux 的啟動器可以直接載入 Java agent，不需要載入器 DLL。除了你同意調高的記憶體上限，`ProjectZomboid64.json` 只會多那一行，全部移除後逐位元組回到原本的檔案。上限低於這台電腦的建議值時（建議值和 Windows 版相同），安裝計畫會把它調高（不想調就按 `M`）。之前照下面的手動步驟裝過的，可以直接改用這一行，安裝器會接手。Steam 啟動選項裡如果也加過本修補的 `-javaagent`（寫在 `--` 前面），請拿掉，`ProjectZomboid64.json` 那一條就夠了：0.3.10 起多的那一條會被忽略（`~/Zomboid/projectzomboid.sh.log` 印 `[mdc-agent] IGNORED`），0.3.9 以前會讓主選單顯示 `CHECK FAILED`。啟動選項 `--` 前面的 `-Xmx` 也會蓋過 `ProjectZomboid64.json` 與選單 `5` 設的上限。0.3.10 起，別的使用者的行程和從另一個 Project Zomboid 資料夾執行的遊戲或專用伺服器不會擋安裝；判斷不出是哪一份的仍然會擋。

**只支援原生版。** Steam 對 Project Zomboid 強制使用 Proton 時，裝的是 Windows 版（遊戲資料夾裡是 `ProjectZomboid64.exe`），安裝器會停下來說明怎麼改：在 Steam 對 Project Zomboid 按右鍵 →「內容」→「相容性」，取消強制使用 Steam Play 相容性工具，等 Steam 下載 Linux 版後再執行一次。安裝器跑不動遊戲自帶的 Java 時（例如 NixOS 這類不照一般 Linux 目錄結構的系統），改用下面的手動步驟。

**Linux 手動安裝。** 不想用安裝器時，原生 Linux Steam 啟動器也可以直接載入發布包裡的 Java agent（手動步驟已在 x86-64 Linux 上以 0.3.8 和 Project Zomboid 42.22.2 測試，當時用的是 `-macOS.zip`）。開始前請先結束遊戲。

1. 從[最新版本](https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest)下載 `MinidoracatClientPatches-<遊戲版本>-<包版本>-Linux.tar.gz` 和 `SHA256SUMS.txt`。執行 `sha256sum MinidoracatClientPatches-<遊戲版本>-<包版本>-Linux.tar.gz`，與 `SHA256SUMS.txt` 中這個檔案的值比對，相符後在一個新資料夾裡用 `tar -xzf` 解開。確認遊戲版本與修補包對應：在 Steam 選「管理 → 瀏覽本機檔案」，開啟含有 `ProjectZomboid64.json` 的小寫 `projectzomboid` 資料夾，在那裡執行 `sha256sum projectzomboid.jar`，並與解開的資料夾裡 `jq -r .jarSha256 manifest.json` 的結果比對，兩者相符才繼續。
2. 在解開的資料夾內，用 `jq` 依照要載入的模組產生安裝紀錄。記憶體少於 32 GB 時，請將下方指令和啟動參數中的 `client-fixes-standard` **都改成** `client-fixes-lowmem`。只需要車輛、地圖標記與搬屍體的修補，或有裝其他替換遊戲 class 的 MOD 而相容版沒有撞到時，兩處都改用 `client-fixes-compat`；手動安裝會略過安裝器的衝突檢查，撞到的 class 不會套用修補，主選單會顯示 `CHECK FAILED`；連每個模組都要用的 `Core` 也撞到，或整包沒有啟用時，狀態框根本不會出現，只有 console 看得到 `[mdc-agent] NOT APPLIED` 或 `DISARMED`；2026-12-18 起的 PZ_Optimization 連相容版都會撞到（見[和替換遊戲 class 的 MOD 一起用](#mods-that-replace-game-classes)）。

   ```sh
   jq -e --arg variant client-fixes-standard '{
     schemaVersion, packageVersion, jarSha256,
     agent: {path: ".mdc-patches/MinidoracatClientPatches.jar", sha256: .agent.sha256},
     modules: [.modules[] | select(.id == "core" or .id == $variant) | {id, name, version, requires}]
   } | select(.schemaVersion == 2 and (.modules | length) == 2)' manifest.json > state.json
   ```

3. 指令成功後，在小寫的 `projectzomboid` 資料夾內建立 `.mdc-patches`，將 `MinidoracatClientPatches.jar` 和剛產生的 `state.json` 複製進去。
4. 備份 `ProjectZomboid64.json`。在最外層的 `"vmArgs"` 陣列中，緊接著開頭的 `[` 加入以下這行，排在原有參數之前：

   ```json
   "-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core,client-fixes-standard",
   ```

從 Steam 啟動遊戲。主選單的狀態框應列出 `core` 和所選的客戶端修補。也可以在 `~/Zomboid/console.txt` 找到含有 `compatible=true` 的 `[MinidoracatPatches]` 訊息，以及兩行 `installed=`。若 agent 顯示 `ARMED`，主選單卻出現 `CHECK FAILED`，狀態框下一行會指出原因。

更新：換新的修補包版本時，結束遊戲，下載並驗證新壓縮檔（步驟 1），再替換 `MinidoracatClientPatches.jar` 並從新的 `manifest.json` 重新產生 `state.json`（步驟 2 和 3；只換新 jar 而沿用舊 `state.json` 會以 `patch file mismatch` 失敗）。狀態框的訊息提到 patch manager（例如 `run the patch manager`）時，手動安裝就是重做步驟 1 到 3，並確認啟動參數寫的是同一個版本；若訊息是 `classes not patched`，兩處都改成 `client-fixes-compat`；改了還是一樣，就是那個 MOD 也換了相容版要的 class，兩個只能留一個。遊戲更新後修補會自動停用，直到對應新版的修補包發布為止。

移除：結束遊戲，**先移除剛加入的啟動參數**，再刪除複製到 `.mdc-patches` 的兩個檔案。Steam 更新或「驗證遊戲檔案的完整性」可能會還原 `ProjectZomboid64.json`；重新啟用前請再次比對 `projectzomboid.jar` 與 `manifest.json` 的雜湊值。

也可以用 `build-client.ps1` 自行建置（另外需要 MinGW-w64 gcc，用來編譯小小的 agent 載入器 DLL；以及 Git for Windows 的 bash，用來測 macOS 與 Linux 的啟動腳本、打包 Linux 的 tar.gz）。安裝器測試：`powershell -NoProfile -ExecutionPolicy Bypass -File patcher/tests-client-installer/Run-InstallerTests.ps1`（Project Zomboid 的 JVM 執行中不要跑）。
