#Requires -Version 5.1
<#
    Manage-Patches.ps1 — Minidoracat client patch 模組化安裝／卸載器（Windows PowerShell 5.1）

    設計要點（契約：deploy-client 安裝包契約）
      * 讀 manifest.json（build-client.ps1 產生，schemaVersion=2）：一個 agent jar（所有模組）＋agent 載入器＋模組清單。
      * 42.22 起 projectzomboid.jar 簽章，手術後的 class 不能再以 loose 檔放在遊戲資料夾（SecurityException）。
        安裝＝把 agent jar 與 agent 載入器（mdc-agent-loader.dll）放到 <遊戲根>\.mdc-patches\，並在 ProjectZomboid64.json 頂層 vmArgs 放一條
        -agentpath:.mdc-patches/mdc-agent-loader.dll=.mdc-patches/MinidoracatClientPatches.jar=modules=<選的模組>；卸載＝拿掉那一條與檔案。
        不直接用 -javaagent：遊戲啟動器自己載入 jvm.dll，JVM 為 -javaagent 載入 jre64\bin\instrument.dll 時找不到同資料夾的
        java.dll／jli.dll，遊戲會起不來；載入器先以完整路徑載入那兩個 DLL，再把呼叫原樣轉給 instrument.dll。
        只動自己那一條：其他 vmArgs、windows 區段與使用者的修改照原文保留；寫入前重新 parse 驗證。
        唯一例外：玩家同意時改頂層 vmArgs 裡 -Xmx 的值（移除時不改回）。主選單 [5] 只改這個值：單檔原子替換、不經交易，不碰 state.json。
      * 安裝狀態寫在 <遊戲根>\.mdc-patches\state.json（schemaVersion=2），runtime 與 installer 的同一份真相。
        0.2.x 的 schemaVersion=1（loose class 清單）讀得懂：升級或移除時在同一筆交易刪掉那些 loose class。
      * install 是「加裝」：保留已安裝的其它模組；同 exclusiveGroup 的新變體才會替換舊變體。
      * quick（一行指令後面加 quick 時才用；預設開選單）：沿用已裝的客戶端修復變體，沒裝過依記憶體選，再走 install 的計畫、記憶體詢問與 Y 確認。
      * uninstall 只移除所選；仍被保留模組依賴的模組（例如 core）自動保留。
      * 所有影像經暫存檔驗 SHA 後原子替換；交易先備份→journal→寫→刪→state→已完成終態。
        復原只接受交易前／後影像；未知現況保留。終態落地前不刪備份，清理中斷可重入。
      * status／開選單一律唯讀，只會提醒有未完成交易；復原只發生在 install／uninstall／主選單 [5] 調記憶體，
        而且順序固定：拿遊戲目錄鎖 → 確認遊戲沒在跑 → 復原 → 才重新讀 state 或啟動設定。
      * 只碰 .mdc-patches\ 底下的 agent jar／state、ProjectZomboid64.json 的自己那一條（與玩家同意時的 -Xmx），以及要清掉的自家舊版 loose class；
        遊戲 jar／exe／存檔不改。SHA 用於辨識損毀或過期內容，不是簽章；同權限者同時偽造 metadata 與檔案不在防護範圍。
      * 啟動設定讀不到、格式不符、classpath 上 projectzomboid.jar 前面還有別的 jar（如 PZ_Optimization AOT 快取）時拒裝；
        別人的 loose class 蓋掉本包要換的 class 時拒裝，其餘別人的 loose class 只警告（42.22 起它們本身就會讓遊戲丟 SecurityException）。
      * 持鎖期間遊戲 exe 不能啟動（系統顯示檔案使用中）；外部 Java 啟動仍由行程檢查擋下。

    不需要 Python／JDK／任何第三方 MOD。
#>
[CmdletBinding()]
param(
    [ValidateSet('menu', 'status', 'install', 'uninstall', 'quick')]
    [string]$Action = 'menu',
    [string]$GameDir,
    [string]$PackageDir,
    [string[]]$Modules,
    [switch]$All,
    [switch]$NonInteractive,
    [ValidateSet('auto', 'zh', 'en')]
    [string]$Lang = 'auto',
    [string]$MemoryMb
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------- 語言
# auto：Windows 顯示語言或地區格式是中文就用中文，其它一律英文。選單可用 [L] 切換。
# 主控台字碼頁不是該語言自己的那個（例如 chcp 65001）時，5.1 會把 CurrentUICulture 降成 en-US，所以也看 CurrentCulture。
if ($Lang -eq 'auto') {
    $script:Lang = if (@([System.Globalization.CultureInfo]::CurrentUICulture.Name, [System.Globalization.CultureInfo]::CurrentCulture.Name) -like 'zh*') { 'zh' } else { 'en' }
}

function L([string]$zh, [string]$en) {
    if ($script:Lang -eq 'en') { return $en }
    return $zh
}

# ---------------------------------------------------------------- 結束代碼
# 每個失敗都有專屬非 0 代碼，批次檔／自動化可以據此分辨原因。
$EXIT_OK = 0        # 成功
$EXIT_INTERNAL = 1  # 非預期錯誤
$EXIT_USAGE = 2     # 參數錯誤
$EXIT_GAMEDIR = 3   # 找不到／不合法的遊戲目錄
$EXIT_RUNNING = 4   # 遊戲或其 JVM 使用中（含行程檢查失敗＝fail-closed）
$EXIT_JAR = 5       # 遊戲版本（projectzomboid.jar SHA256）不符
$EXIT_PACKAGE = 6   # 安裝包本身有問題（manifest／payload 缺檔或指紋不符）
$EXIT_CONFLICT = 7  # 外來 loose 檔衝突／無法辨識的舊版 patch／路徑不安全／啟動設定讀不到或格式不符／啟動設定有 Chad Optimizer
$EXIT_TAMPERED = 8  # 自家已安裝檔案被變造，拒絕刪除
$EXIT_ROLLEDBACK = 9      # 交易失敗，已回復到動作前狀態
$EXIT_ROLLBACKFAILED = 10 # 交易失敗且回復也失敗，需要人工處理
$EXIT_APPCONTROL = 11     # Windows 智慧型應用程式控制在強制模式：會擋下未簽章的 agent 載入器，裝了遊戲起不來

$script:FailCode = $null

$STATE_DIRNAME = '.mdc-patches'
$STATE_REL = '.mdc-patches/state.json'
$JOURNAL_REL = '.mdc-patches/journal.json'
$BACKUP_REL = '.mdc-patches/backup'
# 與 MdcPatchRuntime.AGENT_REL 相同；啟動參數裡的路徑相對遊戲資料夾（遊戲以它為工作目錄，-Djava.library.path=win64/;. 也靠這點）
$AGENT_REL = '.mdc-patches/MinidoracatClientPatches.jar'
$LOADER_REL = '.mdc-patches/mdc-agent-loader.dll'
# 本包放進遊戲資料夾的檔案：manifest.json／state.json 裡的欄位名 → 位置
$PACKAGE_FILES = [ordered]@{ agent = $AGENT_REL; loader = $LOADER_REL }
$LAUNCHER_REL = 'ProjectZomboid64.json'
# 原版 ProjectZomboid64.json 的 -Xmx（42.22.2）；-Xmx／-Xms 認得的寫法
$VANILLA_MEMORY_MB = 3072
$HEAP_ARG = '^-Xm[xs](\d{1,7}[mM]|\d{1,5}[gG])$'

# ---------------------------------------------------------------- 輸出
function Write-Head([string]$m) { Write-Host ''; Write-Host $m -ForegroundColor Cyan }
function Write-Info([string]$m) { Write-Host $m }
function Write-Good([string]$m) { Write-Host $m -ForegroundColor Green }
function Write-Warn2([string]$m) { Write-Host "$(L '[警告]' '[Warning]') $m" -ForegroundColor Yellow }
function Write-Bad([string]$m) { Write-Host "$(L '[錯誤]' '[Error]') $m" -ForegroundColor Red }

function Fail([int]$code, [string]$message) {
    $script:FailCode = $code
    throw $message
}

# ---------------------------------------------------------------- 小工具
function ConvertTo-Array($value) {
    if ($null -eq $value) { return @() }
    return @($value)
}

function Get-Prop($obj, [string]$name, $default = $null) {
    if ($null -eq $obj) { return $default }
    # journal 在記憶體裡是 [ordered]@{}，從磁碟讀回來是 PSCustomObject——兩種都要能取值
    if ($obj -is [System.Collections.IDictionary]) {
        if (-not $obj.Contains($name)) { return $default }
        if ($null -eq $obj[$name]) { return $default }
        return $obj[$name]
    }
    $p = $obj.PSObject.Properties[$name]
    if ($null -eq $p -or $null -eq $p.Value) { return $default }
    return $p.Value
}

function Get-Sha256([string]$path) {
    try {
        return (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
    } catch {
        # 讀不到就無法判斷該不該碰它——當成「目錄狀態不允許動作」處理，不要往下猜
        Fail $EXIT_CONFLICT (L "無法讀取檔案（可能被其它程式佔用或權限不足）：$path`n  $($_.Exception.Message)" "Cannot read file (it may be in use by another program, or access is denied): $path`n  $($_.Exception.Message)")
    }
}

function ConvertTo-JsonBytes($object) {
    return ,(New-Object System.Text.UTF8Encoding($false)).GetBytes((ConvertTo-Json -InputObject $object -Depth 12))
}

function Get-BytesSha256([byte[]]$bytes) {
    $hash = [System.Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($hash.ComputeHash($bytes))).Replace('-', '').ToLowerInvariant() }
    finally { $hash.Dispose() }
}

# 發布完整影像，不原地覆寫 leaf；hardlink 的其他名稱仍保留原內容。
function Publish-File([string]$path, [byte[]]$bytes, [string]$SourcePath, [string]$ExpectedSha) {
    if (Test-Path -LiteralPath $path -PathType Container) { throw (L "目標不是檔案：$path" "Target is not a file: $path") }
    $dir = Split-Path -Parent $path
    if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    $tmp = Join-Path $dir ([Guid]::NewGuid().ToString('N') + '.tmp')
    $created = $false
    try {
        $stream = [System.IO.File]::Open($tmp, [System.IO.FileMode]::CreateNew,
            [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        $created = $true
        try {
            if ($SourcePath) {
                $inputStream = [System.IO.File]::OpenRead($SourcePath)
                try { $inputStream.CopyTo($stream) } finally { $inputStream.Dispose() }
            } else {
                $stream.Write($bytes, 0, $bytes.Length)
            }
            $stream.Flush($true)
        } finally { $stream.Dispose() }
        if ($ExpectedSha -and (Get-Sha256 $tmp) -ne $ExpectedSha) { throw (L "發布前指紋不符：$path" "Checksum mismatch before writing: $path") }
        if (Test-Path -LiteralPath $path -PathType Leaf) {
            # 防毒或索引服務會短暫開著剛寫過的檔（實測 ProjectZomboid64.json 偶發 "Unable to remove the file to be replaced"）；
            # 有限次重試，仍失敗就照常拋出，由交易回復
            for ($attempt = 1; ; $attempt++) {
                try {
                    # ReplaceFile 錯誤 1176／1177 時原檔可能已被移走、暫存檔還在原名：下一輪直接搬上去
                    if (-not [System.IO.File]::Exists($path)) { [System.IO.File]::Move($tmp, $path) }
                    else { [System.IO.File]::Replace($tmp, $path, [NullString]::Value) }
                    break
                } catch { if ($attempt -ge 5) { throw }; Start-Sleep -Milliseconds 200 }
            }
        } else {
            [System.IO.File]::Move($tmp, $path)
        }
    } finally {
        if ($created -and [System.IO.File]::Exists($tmp)) {
            try { [System.IO.File]::Delete($tmp) }
            catch { Write-Warn2 (L "暫存檔未能清除（$tmp）：$($_.Exception.Message)" "Could not remove temporary file ($tmp): $($_.Exception.Message)") }
        }
    }
}

function Write-JsonFile([string]$path, $object) {
    Publish-File -path $path -bytes (ConvertTo-JsonBytes $object)
}

function Read-JsonFile([string]$path) {
    $raw = [System.IO.File]::ReadAllText($path)
    return ($raw | ConvertFrom-Json)
}

# ---------------------------------------------------------------- 路徑安全
# manifest／state／journal 內的 path 一律是「遊戲根相對、正斜線」；檔案再多一條 .class 限制。
function Assert-SafeRelBase([string]$rel, [string]$origin) {
    if ([string]::IsNullOrWhiteSpace($rel)) {
        Fail $EXIT_CONFLICT (L "$origin 有空白路徑。" "$origin contains an empty path.")
    }
    if ($rel -match '[\\]') {
        Fail $EXIT_CONFLICT (L "$origin 的路徑必須用正斜線：$rel" "$origin path must use forward slashes: $rel")
    }
    if ($rel -match '^[/]' -or $rel -match '^[A-Za-z]:') {
        Fail $EXIT_CONFLICT (L "$origin 的路徑不可為絕對路徑：$rel" "$origin path must not be absolute: $rel")
    }
    if ($rel -match '(^|/)\.\.(/|$)' -or $rel -match '(^|/)\.(/|$)') {
        Fail $EXIT_CONFLICT (L "$origin 的路徑含相對跳脫，拒絕處理：$rel" "$origin path escapes its folder; refused: $rel")
    }
    if ($rel -match '//' -or $rel.EndsWith('/')) {
        Fail $EXIT_CONFLICT (L "$origin 的路徑含空白區段：$rel" "$origin path has an empty segment: $rel")
    }
    # 區段結尾的點與空白會被 Windows 吃掉（a./b 等於 a/b），等於同一個檔案的另一種寫法；
    # 所有權比對是逐字串比的，接受別名就等於放行沒被登記過的檔案。
    if ($rel -match '[ .](/|$)') {
        Fail $EXIT_CONFLICT (L "$origin 的路徑區段結尾不可為空白或點：$rel" "$origin path segments must not end with a space or dot: $rel")
    }
    if ($rel -match '[\x00-\x1f:*?"<>|]') {
        Fail $EXIT_CONFLICT (L "$origin 的路徑含非法字元：$rel" "$origin path contains invalid characters: $rel")
    }
    foreach ($segment in ($rel -split '/')) {
        if ($segment -match '^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9¹²³]|LPT[1-9¹²³])(\.|$)') {
            Fail $EXIT_CONFLICT (L "$origin 的路徑含 Windows 保留裝置名稱：$rel" "$origin path contains a reserved Windows device name: $rel")
        }
    }
}

# 舊版（0.2.x state、v3.0 legacy 包）的 loose class 路徑：只允許 .class，擋掉借舊紀錄刪 jar／exe／設定檔的可能
function Assert-SafeRelPath([string]$rel, [string]$origin) {
    Assert-SafeRelBase $rel $origin
    if ($rel -notmatch '\.class$') {
        Fail $EXIT_CONFLICT (L "$origin 只允許 .class 檔，拒絕處理：$rel" "$origin only allows .class files; refused: $rel")
    }
}

# 交易能碰的目標：舊版 loose class，或固定的 state／agent jar／agent 載入器／啟動設定
function Assert-TransactionPath([string]$rel, [string]$origin) {
    if ($rel -ceq $STATE_REL -or $rel -ceq $LAUNCHER_REL -or @($PACKAGE_FILES.Values) -ccontains $rel) { return }
    Assert-SafeRelPath $rel $origin
}

function Get-FullTargetPath([string]$gameRoot, [string]$rel) {
    $full = [System.IO.Path]::GetFullPath((Join-Path $gameRoot ($rel -replace '/', '\')))
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot)
    if (-not $rootFull.EndsWith('\')) { $rootFull += '\' }
    if (-not $full.StartsWith($rootFull, [System.StringComparison]::OrdinalIgnoreCase)) {
        Fail $EXIT_CONFLICT (L "路徑解析後跑出遊戲目錄，拒絕處理：$rel" "Path resolves outside the game folder; refused: $rel")
    }
    return $full
}

function Assert-NoReparsePoint([string]$gameRoot, [string]$rel) {
    # 目錄接點／符號連結可以把寫入導到遊戲目錄外面，逐層擋掉。
    $cur = [System.IO.Path]::GetFullPath($gameRoot)
    foreach ($seg in ($rel -split '/')) {
        $cur = Join-Path $cur $seg
        if (Test-Path -LiteralPath $cur) {
            $item = Get-Item -LiteralPath $cur -Force
            if ($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) {
                Fail $EXIT_CONFLICT (L "路徑上有符號連結／接點（$cur），拒絕處理：$rel" "Path contains a symbolic link or junction ($cur); refused: $rel")
            }
        }
    }
}

function Remove-EmptyAncestor([string]$gameRoot, [string]$rel) {
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot).TrimEnd('\')
    $dir = Split-Path -Parent (Get-FullTargetPath $gameRoot $rel)
    while ($dir -and $dir.TrimEnd('\').Length -gt $rootFull.Length -and (Test-Path -LiteralPath $dir)) {
        if (@(Get-ChildItem -LiteralPath $dir -Force).Count -ne 0) { break }
        Remove-Item -LiteralPath $dir -Force -ErrorAction SilentlyContinue
        if (Test-Path -LiteralPath $dir) { break }
        $dir = Split-Path -Parent $dir
    }
}

# ---------------------------------------------------------------- 遊戲目錄
function Find-SteamGameDir {
    try {
        $steam = (Get-ItemProperty 'HKCU:\Software\Valve\Steam' -ErrorAction SilentlyContinue).SteamPath
    } catch { $steam = $null }
    if (-not $steam) { return $null }
    $roots = @($steam)
    $vdf = Join-Path $steam 'steamapps\libraryfolders.vdf'
    if (Test-Path -LiteralPath $vdf) {
        $matches2 = (Select-String -Path $vdf -Pattern '"path"\s+"([^"]+)"' -AllMatches).Matches
        foreach ($m in $matches2) { $roots += $m.Groups[1].Value.Replace('\\', '\') }
    }
    $fallback = $null
    foreach ($r in $roots) {
        $g = Join-Path $r 'steamapps\common\ProjectZomboid'
        if (Test-Path -LiteralPath (Join-Path $g 'ProjectZomboid64.exe')) {
            $full = (Get-Item -LiteralPath $g).FullName
            # 優先選同一個收藏庫裡有 appmanifest_108600.acf 的那一份（Steam 目前啟用中的安裝）
            if (Test-Path -LiteralPath (Join-Path $r 'steamapps\appmanifest_108600.acf') -PathType Leaf) {
                return $full
            }
            if (-not $fallback) { $fallback = $full }
        }
    }
    return $fallback
}

function Test-GameDir([string]$dir) {
    if ([string]::IsNullOrWhiteSpace($dir)) { return $false }
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) { return $false }
    return (Test-Path -LiteralPath (Join-Path $dir 'ProjectZomboid64.exe'))
}

function Resolve-GameDir([string]$explicit, [string]$scriptDir, [bool]$interactive) {
    if ($explicit) {
        if (Test-GameDir $explicit) { return (Get-Item -LiteralPath $explicit).FullName }
        Fail $EXIT_GAMEDIR (L "指定的 -GameDir 不是 Project Zomboid 遊戲目錄（找不到 ProjectZomboid64.exe）：$explicit" "The -GameDir folder is not a Project Zomboid game folder (ProjectZomboid64.exe not found): $explicit")
    }
    $candidates = @()
    if ($env:PZ_GAMEDIR) { $candidates += $env:PZ_GAMEDIR }
    if ($scriptDir) { $candidates += $scriptDir; $candidates += (Split-Path -Parent $scriptDir) }
    foreach ($c in $candidates) {
        if (Test-GameDir $c) { return (Get-Item -LiteralPath $c).FullName }
    }
    Write-Info (L '正在透過 Steam 尋找 Project Zomboid...' 'Looking for Project Zomboid through Steam...')
    $steamDir = Find-SteamGameDir
    if ($steamDir) { return $steamDir }
    if (-not $interactive) {
        Fail $EXIT_GAMEDIR (L '找不到 Project Zomboid 遊戲目錄。請用 -GameDir 指定，或設定環境變數 PZ_GAMEDIR。' 'Project Zomboid game folder not found. Pass it with -GameDir, or set the PZ_GAMEDIR environment variable.')
    }
    Write-Warn2 (L '自動偵測失敗。遊戲目錄可從 Steam → Project Zomboid → 管理 → 瀏覽本機檔案 取得。' 'Could not find the game automatically. In Steam, right-click Project Zomboid > Manage > Browse local files to find the game folder.')
    while ($true) {
        $ans = Read-Host (L '請貼上遊戲目錄完整路徑（直接按 Enter 取消）' 'Paste the full path of the game folder (press Enter to cancel)')
        if ([string]::IsNullOrWhiteSpace($ans)) {
            Fail $EXIT_GAMEDIR (L '使用者取消：沒有提供遊戲目錄。' 'Cancelled: no game folder was given.')
        }
        $ans = $ans.Trim('"').Trim()
        if (Test-GameDir $ans) { return (Get-Item -LiteralPath $ans).FullName }
        Write-Bad (L "「$ans」裡沒有 ProjectZomboid64.exe，請再試一次。" "ProjectZomboid64.exe was not found in `"$ans`". Please try again.")
    }
}

# ---------------------------------------------------------------- 行程檢查
function Assert-GameNotRunning([string]$gameRoot) {
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot).TrimEnd('\')
    $rootPrefix = $rootFull + '\'
    try {
        $procs = @(Get-Process -ErrorAction Stop)
    } catch {
        # 列舉失敗就 fail-closed：寧可不裝，也不要在遊戲跑的時候動 class 檔
        Fail $EXIT_RUNNING (L "無法列舉系統行程，無法確認遊戲已關閉（fail-closed）：$($_.Exception.Message)" "Cannot list running processes, so cannot confirm the game is closed (fail-closed): $($_.Exception.Message)")
    }
    $blockNames = @('ProjectZomboid64', 'ProjectZomboid32', 'ProjectZomboid', 'PZLauncher')
    $hits = @()
    $javaProcs = @()
    foreach ($p in $procs) {
        if ($blockNames -contains $p.ProcessName) { $hits += "$($p.ProcessName) (PID $($p.Id))"; continue }
        if ($p.ProcessName -eq 'java' -or $p.ProcessName -eq 'javaw') { $javaProcs += $p }
    }

    # 遊戲也可能是被遊戲目錄外的 JDK（Temurin／scoop／IDE／專用伺服器腳本）啟動的，
    # 這時 Process.Path 不在遊戲根，只能看命令列。讀不到資訊一律 fail-closed，
    # 不可以把「查不到」當成「沒在跑」。
    if ($javaProcs.Count -gt 0) {
        $info = @{}
        try {
            foreach ($w in @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction Stop)) {
                $info[[int]$w.ProcessId] = @{ Cmd = [string]$w.CommandLine; Exe = [string]$w.ExecutablePath }
            }
        } catch {
            Fail $EXIT_RUNNING ((L "有 java／javaw 行程在跑，但無法查詢它們的命令列以判斷是不是 Project Zomboid（fail-closed）：" "A java/javaw process is running, but its command line cannot be read to tell whether it is Project Zomboid (fail-closed): ") +
                $_.Exception.Message)
        }
        foreach ($p in $javaProcs) {
            $meta = $info[[int]$p.Id]
            # 正在啟動或結束的短命 java（建置工具、IDE）在那一瞬間查不到執行檔與命令列：
            # 隔 300 ms 重查最多三次，行程已經結束就略過；仍查不到才 fail-closed
            for ($retry = 0; $retry -lt 3 -and ($null -eq $meta -or ([string]::IsNullOrWhiteSpace($meta.Cmd) -and [string]::IsNullOrWhiteSpace($meta.Exe))); $retry++) {
                Start-Sleep -Milliseconds 300
                if ($null -eq (Get-Process -Id $p.Id -ErrorAction SilentlyContinue)) { $meta = 'gone'; break }
                $w = Get-CimInstance Win32_Process -Filter "ProcessId=$([int]$p.Id)" -ErrorAction SilentlyContinue
                if ($w) { $meta = @{ Cmd = [string]$w.CommandLine; Exe = [string]$w.ExecutablePath } }
            }
            if ($meta -is [string]) { continue }
            if ($null -eq $meta -or ([string]::IsNullOrWhiteSpace($meta.Cmd) -and [string]::IsNullOrWhiteSpace($meta.Exe))) {
                Fail $EXIT_RUNNING (L ("讀不到 $($p.ProcessName) (PID $($p.Id)) 的執行檔／命令列，無法確認它不是 Project Zomboid" +
                    "（fail-closed）。請關閉所有 java 行程，或用系統管理員身分再執行一次。") ("Cannot read the program path or command line of $($p.ProcessName) (PID $($p.Id)), so cannot confirm it is not Project Zomboid" +
                    " (fail-closed). Close all java processes, or run this again as administrator."))
            }
            $isPz = $false
            if ($meta.Exe -and $meta.Exe.StartsWith($rootPrefix, [System.StringComparison]::OrdinalIgnoreCase)) { $isPz = $true }
            if (-not $isPz -and $meta.Cmd) {
                if ($meta.Cmd.IndexOf($rootFull, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $isPz = $true }
                elseif ($meta.Cmd -match 'zombie\.gameStates\.MainScreenState' -or
                        $meta.Cmd -match 'zombie\.network\.GameServer' -or
                        $meta.Cmd -match 'zombie\.core\.raknet\.RakNetPeerInterface') { $isPz = $true }
            }
            if ($isPz) { $hits += "$($p.ProcessName) (PID $($p.Id))" }
        }
    }
    if ($hits.Count -gt 0) {
        Fail $EXIT_RUNNING ((L "Project Zomboid 或它的 JVM 還在執行，請先完全關閉遊戲：" "Project Zomboid or its Java process is still running. Close the game completely first: ") + ($hits -join ', '))
    }
}

# ---------------------------------------------------------------- 同遊戲目錄互斥
# 兩個管理器同時開著的話，會互相把對方正在進行的 journal 當成「中斷的交易」去復原。
# 鎖定既有必要 exe 的檔案物件：跨 session／目錄別名互斥，持鎖期間也不能啟動它。
function Enter-GameRootLock([string]$gameRoot) {
    try {
        return [System.IO.File]::Open((Join-Path $gameRoot 'ProjectZomboid64.exe'),
            [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::None)
    } catch {
        Fail $EXIT_RUNNING (L "遊戲程式或另一個管理器正在使用此目錄，或無法取得獨占鎖：$gameRoot`n$($_.Exception.Message)" "The game or another copy of this manager is using this folder, or an exclusive lock could not be taken: $gameRoot`n$($_.Exception.Message)")
    }
}

function Exit-GameRootLock($lock) {
    if ($lock) { $lock.Dispose() }
}

# ---------------------------------------------------------------- 啟動設定（ProjectZomboid64.json）
# 讀：ConvertFrom-Json 驗證格式。寫：只替換頂層 "vmArgs" 陣列那一段文字（其餘位元組照原檔），再 parse 一次確認
# 除了自己那一條以外全部相同。遊戲啟動器讀這個檔組 JVM 參數（Steam 更新會把它換回原版）。
# 本包那一條：-agentpath:<agent 載入器>=<agent jar>=modules=<模組>。直接以 -javaagent: 指向本包 agent jar 的也算
# （手動加的，或沒發布過的早期建置寫的）：留著它，同一個 agent 會被載入兩次。
function Test-OurAgentArg([string]$arg) {
    foreach ($form in @(@('-agentpath:', $LOADER_REL), @('-javaagent:', $AGENT_REL))) {
        if (-not $arg.StartsWith($form[0], [System.StringComparison]::OrdinalIgnoreCase)) { continue }
        $path = $arg.Substring($form[0].Length)
        $eq = $path.IndexOf('=')
        if ($eq -ge 0) { $path = $path.Substring(0, $eq) }
        $path = $path.Trim('"').Replace('\', '/')
        if ($path -ieq $form[1] -or $path.EndsWith('/' + $form[1], [System.StringComparison]::OrdinalIgnoreCase)) { return $true }
    }
    return $false
}

function Get-AgentArg([string[]]$moduleIds) { return "-agentpath:$LOADER_REL=$AGENT_REL=modules=$(@($moduleIds) -join ',')" }

# 頂層物件裡 "<key>": [ ... ] 的 [ 與 ] 位置；找不到或不是陣列回 $null
function Find-TopLevelArray([string]$text, [string]$key) {
    $n = $text.Length
    $depth = 0
    $i = 0
    while ($i -lt $n) {
        $c = $text[$i]
        if ($c -eq '"') {
            $start = $i
            $i++
            while ($i -lt $n -and $text[$i] -ne '"') { if ($text[$i] -eq '\') { $i++ }; $i++ }
            $raw = $text.Substring($start, [Math]::Min($i, $n - 1) - $start + 1)
            $i++
            if ($depth -ne 1 -or $raw -cne "`"$key`"") { continue }
            $j = $i
            while ($j -lt $n -and [char]::IsWhiteSpace($text[$j])) { $j++ }
            if ($j -ge $n -or $text[$j] -ne ':') { continue }
            $j++
            while ($j -lt $n -and [char]::IsWhiteSpace($text[$j])) { $j++ }
            if ($j -ge $n -or $text[$j] -ne '[') { return $null }
            $open = $j
            $d = 0
            while ($j -lt $n) {
                $ch = $text[$j]
                if ($ch -eq '"') {
                    $j++
                    while ($j -lt $n -and $text[$j] -ne '"') { if ($text[$j] -eq '\') { $j++ }; $j++ }
                } elseif ($ch -eq '[' -or $ch -eq '{') { $d++ }
                elseif ($ch -eq ']' -or $ch -eq '}') { $d--; if ($d -eq 0) { return @{ Open = $open; Close = $j } } }
                $j++
            }
            return $null
        }
        if ($c -eq '{' -or $c -eq '[') { $depth++ } elseif ($c -eq '}' -or $c -eq ']') { $depth-- }
        $i++
    }
    return $null
}

function ConvertTo-JsonStringLiteral([string]$s) {
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.Append('"')
    foreach ($ch in $s.ToCharArray()) {
        $code = [int]$ch
        if ($code -eq 0x22) { [void]$sb.Append('\"') }
        elseif ($code -eq 0x5C) { [void]$sb.Append('\\') }
        elseif ($code -lt 0x20) { [void]$sb.Append(('\u{0:x4}' -f $code)) }
        else { [void]$sb.Append($ch) }
    }
    [void]$sb.Append('"')
    return $sb.ToString()
}

function Get-JsonArrayOfStrings($value) {
    if ($value -isnot [array]) { return $null }
    foreach ($v in $value) { if ($v -isnot [string]) { return $null } }
    return ,@($value)
}

# ---------------------------------------------------------------- 遊戲記憶體上限（-Xmx）
function Get-HeapMb([string]$opt) {   # 呼叫端先確認符合 $HEAP_ARG
    $n = [int]$opt.Substring(4, $opt.Length - 5)
    if ($opt -match '[gG]$') { return $n * 1024 }
    return $n
}

# 與 PatchInstaller.recommendedMb 同一張表，要一起改；只有 8192 在 32 GB 的 Mac 連正式服實測過
function Get-RecommendedMb([int]$ramGb) {
    if ($ramGb -ge 32) { return 8192 }
    if ($ramGb -ge 16) { return 6144 }
    if ($ramGb -ge 12) { return 4096 }
    return 0
}

# MDC_PATCHES_TEST_RAM_GB 只給安裝器測試用
function Get-RamGb {
    if ($env:MDC_PATCHES_TEST_RAM_GB) { return [int]$env:MDC_PATCHES_TEST_RAM_GB }
    try { return [int][Math]::Round((Get-CimInstance Win32_ComputerSystem -ErrorAction Stop).TotalPhysicalMemory / 1GB) } catch { return 0 }
}

# 改成 $mb 會讓 JVM 起不來（初始堆積大於上限，或認不得）時回原因，否則 $null
function Get-MemoryBlocker($launcher, [int]$mb) {
    foreach ($o in $launcher.HeapFloor) {
        if (-not ($o -cmatch $HEAP_ARG -and $o.StartsWith('-Xms') -and (Get-HeapMb $o) -le $mb)) {
            return (L "ProjectZomboid64.json 的 $o 大於 $mb MB 或認不得，改成這個上限遊戲會開不起來。" "ProjectZomboid64.json has $o, which is larger than $mb MB or not understood; the game would not start with that limit.")
        }
    }
    return $null
}

# 要把 -Xmx 改成多少 MB；0＝不動。-MemoryMb 照做（會讓 JVM 起不來時 code 7）；互動時目前值低於建議值才問，Enter 或 Y＝調高
function Get-MemoryChoice($launcher, [bool]$interactive) {
    if ($script:MemoryTarget) {
        if (-not $launcher.Xmx) {
            Fail $EXIT_CONFLICT (L 'ProjectZomboid64.json 找不到可以調整的記憶體上限（頂層 vmArgs 要剛好一條 -Xmx，格式像 -Xmx3072m，windows 區段沒有別的 -Xmx），沒辦法用 -MemoryMb。' 'ProjectZomboid64.json has no memory limit this installer can change (exactly one -Xmx in the top-level vmArgs, like -Xmx3072m, and none in the windows section), so -MemoryMb cannot be used.')
        }
        $why = Get-MemoryBlocker $launcher $script:MemoryTarget
        if ($why) { Fail $EXIT_CONFLICT $why }
        if ($script:MemoryTarget -eq (Get-HeapMb $launcher.Xmx)) { return 0 }
        return $script:MemoryTarget
    }
    if (-not $interactive -or -not $launcher.Xmx) { return 0 }
    $cur = Get-HeapMb $launcher.Xmx
    $ramGb = Get-RamGb
    $rec = Get-RecommendedMb $ramGb
    if ($rec -le $cur) { return 0 }
    Write-Head (L '遊戲記憶體上限' 'Game memory limit')
    Write-Info (L "  遊戲目前最多只用 $cur MB 記憶體（ProjectZomboid64.json 的 $($launcher.Xmx)）。MOD 多的伺服器可能不夠用：不夠時遊戲會變卡，嚴重時閃退（console 出現 OutOfMemoryError）。" "  The game can use at most $cur MB of memory now ($($launcher.Xmx) in ProjectZomboid64.json). On a server with many mods that may not be enough: the game gets laggy, and in bad cases closes (OutOfMemoryError in the console).")
    Write-Info (L "  這台電腦約有 $ramGb GB 記憶體，建議調到 $rec MB。這是遊戲本身的設定：移除修補時不會改回；Steam 更新或驗證遊戲檔案後會回到 $VANILLA_MEMORY_MB MB，到時再執行一次安裝會再問。" "  This PC has about $ramGb GB RAM; $rec MB is recommended. It is the game's own setting: removing the patches does not change it back; a Steam update or file verification resets it to $VANILLA_MEMORY_MB MB, and installing again asks again.")
    $a = Read-Choice (L '要調高嗎？直接按 Enter 或輸入 Y＝調高，輸入 N＝不調' 'Raise it? Press Enter or type Y to raise it, N to keep it') @('Y', 'N') 'Y'
    if ($a -eq 'Y') { return $rec }
    return 0
}

function Write-MemoryKeptNote($launcher) {
    if (-not $launcher -or -not $launcher.Xmx) { return }
    $mb = Get-HeapMb $launcher.Xmx
    if ($mb -eq $VANILLA_MEMORY_MB) { return }
    Write-Info (L "  遊戲記憶體上限維持 $mb MB：這是遊戲本身的設定，移除修補不會改它。要回到原本的 $VANILLA_MEMORY_MB MB，用 Steam 驗證遊戲檔案的完整性。" "  The game memory limit stays at $mb MB: it is the game's own setting, and removing the patches does not change it. To go back to $VANILLA_MEMORY_MB MB, verify the game files with Steam.")
}

# 回傳 @{ Problem; Missing; Editable; Pzopt; Text; Bom; Span; VmArgs; Ours; OursElsewhere; OtherAgents; Xmx; HeapFloor }
# Problem 非空＝不能依它安裝；Editable＝頂層 vmArgs 找得到、可以安全改寫（卸載只需要這個）
# OursElsewhere＝非頂層區段（例如 windows.*.vmArgs）裡的本包啟動參數；Xmx＝可以調整的那一條頂層 -Xmx（認不得就是 $null）；HeapFloor＝所有初始堆積參數（-Xms 等）
function Get-NestedVmArgs($node) {
    $list = @()
    if ($node -is [System.Management.Automation.PSCustomObject]) {
        foreach ($p in $node.PSObject.Properties) {
            if ($p.Name -ceq 'vmArgs') {
                foreach ($item in (ConvertTo-Array $p.Value)) {
                    if ($item -is [string]) { $list += $item }
                }
            } else {
                $list += @(Get-NestedVmArgs $p.Value)
            }
        }
    } elseif ($node -is [array]) {
        foreach ($item in $node) { $list += @(Get-NestedVmArgs $item) }
    }
    return $list
}

function Assert-NoOursElsewhere($launcher) {
    if ($null -eq $launcher -or @($launcher.OursElsewhere).Count -eq 0) { return }
    $list = @($launcher.OursElsewhere) -join ' '
    Fail $EXIT_CONFLICT (L "ProjectZomboid64.json 的其他區段也有本包的啟動參數（$list），這個安裝器只改頂層的 vmArgs，不會動那裡。請手動刪掉那一條後再執行一次。" "ProjectZomboid64.json has this package's launch option in another section too ($list); this installer only edits the top-level vmArgs and will not touch it there. Delete that entry by hand, then run this again.")
}

function Read-Launcher([string]$gameRoot) {
    $r = @{ Problem = $null; Missing = $false; Editable = $false; Pzopt = $false; Text = $null; Bom = $false; Span = $null; VmArgs = @(); Ours = @(); OursElsewhere = @(); OtherAgents = @(); Xmx = $null; HeapFloor = @() }
    Assert-NoReparsePoint $gameRoot $LAUNCHER_REL
    $path = Get-FullTargetPath $gameRoot $LAUNCHER_REL
    $restore = L '請用 Steam 還原它（Project Zomboid → 內容 → 已安裝的檔案 → 驗證遊戲檔案的完整性）後再執行一次。' 'Restore it with Steam (Project Zomboid > Properties > Installed Files > Verify integrity of game files), then run this again.'
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        $r.Missing = $true
        $r.Problem = (L '遊戲資料夾裡沒有 ProjectZomboid64.json（遊戲的啟動設定），無法加上修補的啟動參數。' 'ProjectZomboid64.json (the game''s launch settings) is missing from the game folder, so the patch launch option cannot be added. ') + $restore
        return $r
    }
    try {
        $bytes = [System.IO.File]::ReadAllBytes($path)
        $r.Bom = $bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF
        $skip = if ($r.Bom) { 3 } else { 0 }
        $r.Text = (New-Object System.Text.UTF8Encoding($false, $true)).GetString($bytes, $skip, $bytes.Length - $skip)
        $json = $r.Text | ConvertFrom-Json
    } catch {
        $r.Problem = (L "ProjectZomboid64.json 無法解析：$($_.Exception.Message)。" "ProjectZomboid64.json cannot be read: $($_.Exception.Message). ") + $restore
        return $r
    }
    $cp = $null; $vm = $null
    if ($json -is [System.Management.Automation.PSCustomObject]) {
        # 直接取屬性值：經函式 return 的陣列會被展開，單一元素就不再是陣列
        $cp = Get-JsonArrayOfStrings $json.PSObject.Properties['classpath'].Value
        $vm = Get-JsonArrayOfStrings $json.PSObject.Properties['vmArgs'].Value
        $r.Span = Find-TopLevelArray $r.Text 'vmArgs'
    }
    if ($null -eq $cp -or $null -eq $vm -or $null -eq $r.Span) {
        $r.Problem = (L 'ProjectZomboid64.json 的格式和原版不同（找不到 classpath 與 vmArgs 字串陣列），不知道怎麼安全地加上啟動參數。' 'ProjectZomboid64.json does not look like the game''s own file (no classpath and vmArgs string arrays), so the launch option cannot be added safely. ') + $restore
        return $r
    }
    $r.Editable = $true
    $r.VmArgs = @($vm)
    $r.Ours = @($vm | Where-Object { Test-OurAgentArg $_ })
    $elsewhere = @()
    foreach ($p in $json.PSObject.Properties) {
        if ($p.Name -cne 'vmArgs') { $elsewhere += @(Get-NestedVmArgs $p.Value) }
    }
    $r.OursElsewhere = @($elsewhere | Where-Object { Test-OurAgentArg $_ })
    $all = @($vm) + @($elsewhere)
    $r.OtherAgents = @($all | Where-Object { $_ -is [string] -and $_ -match '^-(javaagent|agentlib|agentpath):' -and -not (Test-OurAgentArg $_) })
    # 啟動器把命令列與 windows 區段排在頂層之後，JVM 取最後一條：別處另有一條時改頂層沒有用，不認得就不碰
    $heap = @($all | Where-Object { $_ -is [string] -and $_ -cmatch '^-(Xmx|XX:MaxHeapSize)' })
    if ($heap.Count -eq 1 -and @($vm) -ccontains $heap[0] -and $heap[0] -cmatch $HEAP_ARG) { $r.Xmx = $heap[0] }
    $r.HeapFloor = @($all | Where-Object { $_ -is [string] -and $_ -cmatch '^-(Xms|XX:InitialHeapSize|XX:MinHeapSize)' })
    # agent 以 classpath 上第一個 projectzomboid.jar 比對建置基準；它前面只能是遊戲資料夾（.），
    # 前面另有 jar（PZ_Optimization AOT 快取的 pzopt/aot/pzopt.jar）時，那裡面的 class 會先載入、換不到。
    $jarAt = -1
    for ($i = 0; $i -lt $cp.Count; $i++) { if ($cp[$i] -ieq 'projectzomboid.jar') { $jarAt = $i; break } }
    $before = @(if ($jarAt -gt 0) { $cp[0..($jarAt - 1)] | Where-Object { $_ -ne '.' } })
    if ($jarAt -lt 0 -or $before.Count -gt 0) {
        if (@($cp -match 'pzopt').Count -gt 0) {
            $r.Pzopt = $true
            $r.Problem = L 'PZ_Optimization 的 AOT 快取（Warm-start cache）開著：遊戲先從 pzopt/aot/pzopt.jar 載入 class，本包要換的 class 若在裡面就換不到。請開遊戲，在選項的 PZ Optimization 分頁關掉「Warm-start cache (Java AOT)」後關閉遊戲；再開一次遊戲，等到主選單後關閉（這個選項下次啟動才把啟動設定改回來），然後再執行本安裝器。也可以在遊戲資料夾的 pzopt.properties 加一行 aotCache=false，開遊戲到主選單後關閉，再執行本安裝器。' 'PZ_Optimization''s AOT cache (warm-start cache) is on: the game loads classes from pzopt/aot/pzopt.jar first, so classes this package patches cannot be replaced if they are in there. Start the game, turn off "Warm-start cache (Java AOT)" in the PZ Optimization options and close the game. Then start the game once more, wait for the main menu and close it (the option changes the launch settings at the next start), then run this installer again. Or add the line aotCache=false to pzopt.properties in the game folder, start the game to the main menu, close it, and run this installer again.'
        } else {
            $now = ConvertTo-Json -InputObject @($cp) -Compress
            $r.Problem = (L "ProjectZomboid64.json 的 classpath 不是遊戲原本的形狀（目前：$now；原版是 [`".`",`"projectzomboid.jar`"]），修補無法確認遊戲版本。" "The classpath in ProjectZomboid64.json is not the game's own (now: $now; the game's is [`".`",`"projectzomboid.jar`"]), so the patches cannot check the game version. ") + $restore
        }
    }
    return $r
}

# 頂層 vmArgs 換成「拿掉自己那一條、需要時在最前面補一條 $newArg」，$xmxMb 非 0 時把 $launcher.Xmx 換成 -Xmx<$xmxMb>m；
# -KeepOurs（主選單 [5] 只改記憶體）時自己那幾條原樣原位保留。沒有變動回 $null，否則回新的檔案 bytes。
# 排最前面：JVM 照啟動參數的順序載入各 agent、跑 premain（環境變數 JAVA_TOOL_OPTIONS 裡的更早），本包先跑，別的 agent
# 就來不及在本包檢查之前載入要換的 class（那樣本包會整包不啟用，DISARMED）。和別的 agent 同改一個 class 的組合不支援：
# retransformation incapable 的 transformer（不論它的 agent 排在哪裡）與排在本包之前的 capable transformer 改過的 class
# 本包不換（NOT APPLIED）；排在之後的 capable transformer（Java 或 native agent 的）改的是修補版，本包看不到。
# 本包 premain 只載入錨點與 helper 的父型別（都是不連帶載入別的遊戲 class 的葉 class），排第一也不會讓後面的 agent
# 以為它要換的 class 已被載入；建置期 AgentLoadCheck 的 -Dmdc.check.preload 驗這件事。
function New-LauncherBytes($launcher, [string]$newArg, [int]$xmxMb = 0, [switch]$KeepOurs) {
    $kept = @(if ($KeepOurs) { $launcher.VmArgs } else { $launcher.VmArgs | Where-Object { -not (Test-OurAgentArg $_) } })
    if ($xmxMb) { $kept = @($kept | ForEach-Object { if ($_ -ceq $launcher.Xmx) { "-Xmx${xmxMb}m" } else { $_ } }) }
    $desired = @(if ($newArg) { @($newArg) + @($kept) } else { $kept })
    if (($desired -join "`n") -ceq (@($launcher.VmArgs) -join "`n") -and $desired.Count -eq @($launcher.VmArgs).Count) { return $null }
    $text = $launcher.Text
    $open = $launcher.Span.Open
    $close = $launcher.Span.Close
    $nl = if ($text.Contains("`r`n")) { "`r`n" } else { "`n" }
    $lineStart = $text.LastIndexOf("`n", $close) + 1
    $closeIndent = $text.Substring($lineStart, $close - $lineStart)
    if ($closeIndent.Trim().Length -gt 0) { $closeIndent = '' }
    # 元素縮排沿用原陣列第一個元素那一行；空陣列或寫在同一行時用「收尾縮排＋一個 tab」
    $itemIndent = $closeIndent + "`t"
    $m = [regex]::Match($text.Substring($open + 1, $close - $open - 1), '\n([ \t]*)\S')
    if ($m.Success) { $itemIndent = $m.Groups[1].Value }
    $arrayText = if ($desired.Count -eq 0) { '[]' } else {
        '[' + $nl + (($desired | ForEach-Object { $itemIndent + (ConvertTo-JsonStringLiteral $_) }) -join (',' + $nl)) + $nl + $closeIndent + ']'
    }
    $newText = $text.Substring(0, $open) + $arrayText + $text.Substring($close + 1)
    # 驗證：新檔 parse 得起來、vmArgs 正好是預期、其餘內容與原檔相同
    $ok = $false
    try {
        $after = $newText | ConvertFrom-Json
        $before = $text | ConvertFrom-Json
        $before.vmArgs = @($desired)
        $ok = (@($after.vmArgs) -join "`n") -ceq ($desired -join "`n") -and @($after.vmArgs).Count -eq $desired.Count -and
            (ConvertTo-Json -InputObject $after -Depth 32 -Compress) -ceq (ConvertTo-Json -InputObject $before -Depth 32 -Compress)
    } catch { $ok = $false }
    if (-not $ok) {
        Fail $EXIT_CONFLICT (L 'ProjectZomboid64.json 改寫後的驗證不通過（只該變動本包那一條啟動參數與記憶體上限），沒有寫入。請用 Steam 驗證遊戲檔案的完整性還原它後再試。' 'The rewritten ProjectZomboid64.json did not pass the check (only this package''s launch option and the memory limit may change), so nothing was written. Restore it with Steam (Verify integrity of game files) and try again.')
    }
    $body = (New-Object System.Text.UTF8Encoding($false)).GetBytes($newText)
    if (-not $launcher.Bom) { return ,$body }
    return ,([byte[]](@(0xEF, 0xBB, 0xBF) + $body))
}

# ---------------------------------------------------------------- 遊戲資料夾裡的 loose class
# 42.22 起官方 jar 簽章：jar 裡有的 package，資料夾裡只要有一個 loose class，載入時就丟 SecurityException（遊戲 JRE 實測）。
# 讀不出 jar 的內容就不能判斷衝突：中止，不當成「jar 裡沒有任何 package」繼續。
function Get-JarPackages([string]$jarPath) {
    $set = @{}
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
        try {
            foreach ($e in $zip.Entries) {
                $n = $e.FullName
                $slash = $n.LastIndexOf('/')
                if ($slash -gt 0 -and $n.EndsWith('.class') -and -not $n.StartsWith('META-INF/')) { $set[$n.Substring(0, $slash)] = $true }
            }
        } finally { $zip.Dispose() }
    } catch {
        Fail $EXIT_JAR (L "讀不出 projectzomboid.jar 的內容（$($_.Exception.Message)），無法檢查遊戲資料夾裡的 class 檔會不會衝突。請用 Steam 驗證遊戲檔案的完整性後再試。" "Cannot read the contents of projectzomboid.jar ($($_.Exception.Message)), so class files in the game folder cannot be checked for conflicts. Verify the game files with Steam and try again.")
    }
    if ($set.Count -eq 0) {
        Fail $EXIT_JAR (L 'projectzomboid.jar 裡沒有任何 class，無法檢查衝突。請用 Steam 驗證遊戲檔案的完整性後再試。' 'projectzomboid.jar has no classes in it, so conflicts cannot be checked. Verify the game files with Steam and try again.')
    }
    return $set
}

# jar 裡有的頂層 package 目錄底下所有 .class（遊戲根相對、正斜線）
function Get-LooseClasses([string]$gameRoot, $jarPackages) {
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot).TrimEnd('\')
    $tops = @{}
    foreach ($p in $jarPackages.Keys) { $tops[$p.Split('/')[0]] = $true }
    $found = @()
    foreach ($t in $tops.Keys) {
        $dir = Join-Path $rootFull $t
        if (-not (Test-Path -LiteralPath $dir -PathType Container)) { continue }
        foreach ($f in @(Get-ChildItem -LiteralPath $dir -Recurse -File -Filter '*.class' -Force -ErrorAction SilentlyContinue)) {
            $found += $f.FullName.Substring($rootFull.Length + 1).Replace('\', '/')
        }
    }
    return @($found | Sort-Object)
}

# PZ_Optimization（42.22 起是 Java agent：pzopt/agent/pzopt-agent.jar 換掉 pzopt/overrides/ 底下的 class）。
# 它換的 class（X.class／X$*.class，大小寫不分）落在本包要修補的 class 上＝衝突：兩個一起載入時本包整包不啟用或部分換不上。
# agent jar 不在（卸載殘留）就不算。回傳帶 pzopt/overrides/ 前綴的路徑。
function Get-PzoptOverlaps([string]$gameRoot, $patched) {
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot).TrimEnd('\')
    $dir = Join-Path $rootFull 'pzopt\overrides'
    if (-not (Test-Path -LiteralPath (Join-Path $rootFull 'pzopt\agent\pzopt-agent.jar') -PathType Leaf) -or
        -not (Test-Path -LiteralPath $dir -PathType Container)) { return @() }
    $found = @()
    foreach ($f in @(Get-ChildItem -LiteralPath $dir -Recurse -File -Filter '*.class' -Force -ErrorAction SilentlyContinue)) {
        $cls = $f.FullName.Substring($dir.Length + 1).Replace('\', '/') -replace '\.class$', ''
        if ($patched.ContainsKey($cls.Split('$')[0])) { $found += "pzopt/overrides/$cls.class" }
    }
    return @($found | Sort-Object)
}

# Chad Optimizer（Workshop 3850632691）是 Java agent，啟動參數 -javaagent:chadboot/ChadBoot.jar（三個平台同一條）。它有大量
# retransformation incapable 的 transformer，先改掉本包要修補的 class，本包看到就不套（NOT APPLIED），誰排前面都一樣：
# 相容版 8 個 class 只套上 5 個；沒套上的含 Core，所以主選單狀態框整個不出現。啟動設定有它的參數＝active（下次啟動一定載入，擋）；
# 只剩 chadboot/ChadBoot.jar＝files（現在不載入：Steam 換回原版 json、或它沒移除乾淨，警告後照裝，不叫玩家刪資料夾）。
$CHAD_ARG = '^-javaagent:(.*[/\\"])?chadboot\.jar'
function Get-ChadState([string]$gameRoot, $launcher) {
    $arg = @($launcher.OtherAgents | Where-Object { $_ -match $CHAD_ARG })
    if ($arg.Count -gt 0) { return @{ Level = 'active'; Arg = $arg[0] } }
    if (Test-Path -LiteralPath (Join-Path $gameRoot 'chadboot\ChadBoot.jar') -PathType Leaf) { return @{ Level = 'files' } }
    return $null
}
function Get-ChadText($chad, [switch]$Install) {
    if ($chad.Level -eq 'files') {
        return L '遊戲資料夾裡還有 Chad Optimizer 的檔案（chadboot/ChadBoot.jar），但啟動設定裡沒有它的啟動參數，所以它現在不會載入（常見原因：Steam 更新或驗證遊戲檔案把啟動設定換回原版，或它移除後檔案沒清乾淨）。它和本包不能一起用，相容版也一樣：之後若重新啟用它（重跑它的安裝，或經 ZombieBuddy 裝回去），本包多數修補就不會生效。只打算用其中一個再繼續。' 'The game folder still has Chad Optimizer''s files (chadboot/ChadBoot.jar), but the launch settings do not have its launch option, so it does not load now (usually because a Steam update or file verification put the original launch settings back, or its files were left after it was removed). It and this package cannot be used together, not even the compatible version: if you turn it on again (by running its installer again, or through ZombieBuddy), most of this package''s fixes stop taking effect. Continue only if you plan to use just one of them.'
    }
    $t = L "偵測到 Chad Optimizer（啟動設定裡有 $($chad.Arg)）。它和本包不能一起用，相容版也一樣：它會先改掉本包要修補的遊戲 class，本包看到 class 已被改過就不套用，誰排前面都一樣。結果是多數修補不生效（例如開車瞬移、車掉到地板下、搬屍體），主選單也不會出現本包的狀態框，看不出來沒生效（console 會有 [mdc-agent] NOT APPLIED）。請二選一：要用本包，先用 Chad Optimizer 自己的方式移除它（遊戲內 Chad Optimizer 選單裡的移除（UNINSTALL），或取消訂閱後開一次遊戲到主選單再關閉），再執行本安裝器；要用 Chad Optimizer 就不要裝本包，已經裝了的話，$(Get-RemoveAllHint)。不要手動刪 chadboot 資料夾：啟動設定還指著它時，遊戲會開不起來；已經開不起來時，用 Steam 的「驗證遊戲檔案的完整性」把啟動設定換回原版，再執行本安裝器。" "Chad Optimizer was found (the launch settings have $($chad.Arg)). It and this package cannot be used together, not even the compatible version: it changes the game classes this package patches first, and this package skips a class that was already changed, whichever loads first. Most fixes then do not take effect (for example vehicle teleports, vehicles under the floor, carrying corpses), and the main menu does not show this package's status box, so you cannot tell (the console shows [mdc-agent] NOT APPLIED). Pick one: to use this package, first remove Chad Optimizer its own way (Uninstall in the in-game Chad Optimizer menu, or unsubscribe and start the game once to the main menu, then close it), then run this installer again; to use Chad Optimizer, do not install this package, and if it is already installed, $(Get-RemoveAllHint). Do not delete the chadboot folder by hand: while the launch settings still point to it, the game does not start; if it already does not start, use Steam's Verify integrity of game files to put the original launch settings back, then run this installer again."
    if ($Install) { $t += L '這次沒有安裝，也沒有變更任何檔案。' ' This time nothing was installed and no file was changed.' }
    return $t
}

# ---------------------------------------------------------------- 安裝包
function Resolve-PackageDir([string]$explicit, [string]$scriptDir) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    else {
        $candidates += $scriptDir
        $candidates += (Join-Path $scriptDir 'package')
        $candidates += (Split-Path -Parent $scriptDir)
    }
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath (Join-Path $c 'manifest.json'))) {
            return (Get-Item -LiteralPath $c).FullName
        }
    }
    if ($explicit) {
        Fail $EXIT_PACKAGE (L "指定的 -PackageDir 裡沒有 manifest.json：$explicit" "No manifest.json in the -PackageDir folder: $explicit")
    }
    return $null
}

function Read-Manifest([string]$packageDir) {
    $path = Join-Path $packageDir 'manifest.json'
    try { $m = Read-JsonFile $path } catch { Fail $EXIT_PACKAGE (L "manifest.json 無法解析：$($_.Exception.Message)" "manifest.json cannot be read: $($_.Exception.Message)") }
    if ([int](Get-Prop $m 'schemaVersion' 0) -ne 2) {
        Fail $EXIT_PACKAGE (L "manifest.json 的 schemaVersion 不是 2（實際：$(Get-Prop $m 'schemaVersion' '(缺)')）——請換用對應版本的安裝器。" "manifest.json schemaVersion is not 2 (found: $(Get-Prop $m 'schemaVersion' '(missing)')). Use the matching installer version.")
    }
    if (-not (Get-Prop $m 'jarSha256')) { Fail $EXIT_PACKAGE (L 'manifest.json 缺 jarSha256。' 'manifest.json is missing jarSha256.') }
    foreach ($key in $PACKAGE_FILES.Keys) {
        $file = Get-Prop $m $key
        $source = [string](Get-Prop $file 'source')
        if (-not $source -or [string](Get-Prop $file 'sha256') -notmatch '^[0-9a-fA-F]{64}$') {
            Fail $EXIT_PACKAGE (L "manifest.json 的 $key 缺 source 或 sha256。" "manifest.json $key is missing source or sha256.")
        }
        # source 是複製的來源路徑，不准跳出安裝包資料夾
        Assert-SafeRelBase $source (L "manifest.json 的 $key source" "manifest.json $key source")
    }
    $mods = ConvertTo-Array (Get-Prop $m 'modules')
    if ($mods.Count -eq 0) { Fail $EXIT_PACKAGE (L 'manifest.json 沒有任何 module。' 'manifest.json has no modules.') }
    $seenId = @{}
    foreach ($mod in $mods) {
        $id = [string](Get-Prop $mod 'id')
        # id 會寫進啟動參數（-agentpath:…=modules=<id>,…），只准小寫英數與連字號
        if ($id -cnotmatch '^[a-z0-9-]+$') { Fail $EXIT_PACKAGE (L "manifest.json 有 module 的 id 缺漏或含不允許的字元：$id" "manifest.json has a module with a missing or invalid id: $id") }
        if ($seenId.ContainsKey($id)) { Fail $EXIT_PACKAGE (L "manifest.json 有重複的 module id：$id" "manifest.json has a duplicate module id: $id") }
        $seenId[$id] = $true
        foreach ($c in (ConvertTo-Array (Get-Prop $mod 'patchedClasses'))) {
            if ([string]$c -notmatch '^[A-Za-z0-9_$]+(/[A-Za-z0-9_$]+)+$') {
                Fail $EXIT_PACKAGE (L "manifest.json 的 module「$id」有不合法的 class 名稱：$c" "manifest.json module '$id' has an invalid class name: $c")
            }
        }
    }
    foreach ($mod in $mods) {
        foreach ($req in (ConvertTo-Array (Get-Prop $mod 'requires'))) {
            if (-not $seenId.ContainsKey($req)) {
                Fail $EXIT_PACKAGE (L "manifest.json 的 module「$(Get-Prop $mod 'id')」依賴不存在的 $req。" "manifest.json module '$(Get-Prop $mod 'id')' requires missing module $req.")
            }
        }
    }
    return $m
}

function Get-Module($manifest, [string]$id) {
    foreach ($m in (ConvertTo-Array (Get-Prop $manifest 'modules'))) {
        if ((Get-Prop $m 'id') -eq $id) { return $m }
    }
    return $null
}

# 英文模式的模組顯示名：nameEn 優先（state.json 不存 nameEn，可由 $manifest 補），其次是已知 id 的內建英文名，最後退回 name。
$script:ModuleNamesEn = @{
    'core'                  = 'Core components'
    'profiler'              = 'DevProfiler (for mod developers)'
    'client-fixes-standard' = 'Client fixes - standard (32 GB RAM or more)'
    'client-fixes-lowmem'   = 'Client fixes - low memory (less than 32 GB RAM)'
    'client-fixes-compat'   = 'Client fixes - compatible (vehicle, map marker and corpse-carrying fixes only)'
}

function Get-ModuleName($mod, [string]$id, $manifest = $null) {
    if ($script:Lang -eq 'en') {
        $en = Get-Prop $mod 'nameEn'
        if (-not $en) { $en = Get-Prop (Get-Module $manifest $id) 'nameEn' }
        if ($en) { return $en }
        if ($script:ModuleNamesEn.ContainsKey($id)) { return $script:ModuleNamesEn[$id] }
    }
    return (Get-Prop $mod 'name' $id)
}

function Get-ModuleLabel($manifest, [string]$id) {
    $m = Get-Module $manifest $id
    if ($m) {
        $n = Get-ModuleName $m $id
        return "$n ($id)"
    }
    return $id
}

function Assert-PayloadIntact($manifest, [string]$packageDir) {
    foreach ($key in $PACKAGE_FILES.Keys) {
        $file = Get-Prop $manifest $key
        $sourceRel = Get-Prop $file 'source'
        Assert-NoReparsePoint $packageDir $sourceRel
        $src = Get-FullTargetPath $packageDir $sourceRel
        if (-not (Test-Path -LiteralPath $src -PathType Leaf)) {
            Fail $EXIT_PACKAGE (L "安裝包缺檔：$sourceRel——請重新完整解壓縮 zip。" "Package file missing: $sourceRel. Extract the whole zip again.")
        }
        if ((Get-Sha256 $src) -ne (Get-Prop $file 'sha256').ToLowerInvariant()) {
            Fail $EXIT_PACKAGE (L "安裝包檔案損毀：$sourceRel——請重新完整解壓縮 zip。" "Package file is damaged: $sourceRel. Extract the whole zip again.")
        }
    }
}

# ---------------------------------------------------------------- 安裝狀態
# schemaVersion 2：agent jar（path／sha256）＋模組（id／name／version／requires）。
# schemaVersion 1：0.2.x 的 loose class 安裝（每個模組列出自己的 .class）；讀得懂，升級或移除時整組刪掉。
function Read-State([string]$gameRoot) {
    $path = Get-FullTargetPath $gameRoot $STATE_REL
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return $null }
    try { $s = Read-JsonFile $path } catch {
        Fail $EXIT_INTERNAL (L "$STATE_REL 無法解析（$($_.Exception.Message)）——請手動檢查 $path。" "$STATE_REL cannot be read ($($_.Exception.Message)). Please check $path manually.")
    }
    $schema = [int](Get-Prop $s 'schemaVersion' 0)
    if ($schema -ne 1 -and $schema -ne 2) {
        Fail $EXIT_INTERNAL (L "$STATE_REL 的 schemaVersion 是 $schema，這個安裝器不認得，請用對應版本處理。" "$STATE_REL schemaVersion is $schema, which this installer does not understand. Use the matching installer version.")
    }
    if ($schema -eq 2) {
        foreach ($key in $PACKAGE_FILES.Keys) {
            if ([string](Get-Prop (Get-Prop $s $key) 'path') -cne $PACKAGE_FILES[$key]) {
                Fail $EXIT_CONFLICT (L "$STATE_REL 記錄的 $key 路徑不是 $($PACKAGE_FILES[$key])，拒絕依它動檔案。" "$STATE_REL records a path for $key other than $($PACKAGE_FILES[$key]); no files will be changed based on it.")
            }
        }
    }
    return $s
}

function Test-LegacyState($state) { return ($state -and [int](Get-Prop $state 'schemaVersion' 0) -eq 1) }

function Get-StateModuleIds($state) {
    if (-not $state) { return @() }
    return @(ConvertTo-Array (Get-Prop $state 'modules') | ForEach-Object { Get-Prop $_ 'id' })
}

# 0.2.x（schemaVersion 1）登記的 loose class：path -> @{ Sha; ModuleId }；schemaVersion 2 沒有
function Get-StateLooseFiles($state) {
    $map = @{}
    if (-not (Test-LegacyState $state)) { return $map }
    foreach ($m in (ConvertTo-Array (Get-Prop $state 'modules'))) {
        foreach ($f in (ConvertTo-Array (Get-Prop $m 'files'))) {
            $map[(Get-Prop $f 'path')] = @{ Sha = (Get-Prop $f 'sha256').ToLowerInvariant(); ModuleId = (Get-Prop $m 'id') }
        }
    }
    return $map
}

# $shaSource：manifest.json（安裝）或現有的 state.json（部分卸載）；兩者的 agent／loader 都有 sha256
function New-StateObject([string]$jarSha, [string]$packageVersion, $shaSource, $moduleEntries) {
    $s = [ordered]@{ schemaVersion = 2; jarSha256 = $jarSha; packageVersion = $packageVersion }
    foreach ($key in $PACKAGE_FILES.Keys) {
        $s[$key] = [ordered]@{ path = $PACKAGE_FILES[$key]; sha256 = ([string](Get-Prop (Get-Prop $shaSource $key) 'sha256')).ToLowerInvariant() }
    }
    $s['modules'] = @($moduleEntries)
    return $s
}

# 舊版 loose class 的刪除清單：內容等於紀錄的才刪，不等的列為變造（不刪）
function Get-LooseDeletes([string]$gameRoot, $looseFiles) {
    $deletes = @(); $tampered = @()
    foreach ($p in @($looseFiles.Keys | Sort-Object)) {
        Assert-SafeRelPath $p 'state.json'
        Assert-NoReparsePoint $gameRoot $p
        $full = Get-FullTargetPath $gameRoot $p
        if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { continue }
        if ((Get-Sha256 $full) -ne $looseFiles[$p].Sha) { $tampered += $p; continue }
        $deletes += $p
    }
    return @{ Deletes = $deletes; Tampered = $tampered }
}

# ---------------------------------------------------------------- 舊版包辨識
# legacyPackages 必須「整組」精確吻合才算辨識成功：standard 與 lowmem 有 6/8 個檔案指紋相同，
# 只看單檔會誤判成另一個變體。辨識只看檔案指紋、不看目前的 jar：最需要清掉舊版包的時候，
# 正是遊戲已經更新、舊 class 留在新 jar 旁邊的時候。
function Find-LegacyPackages($manifest, [string]$gameRoot) {
    $identified = @()
    $touchedPaths = @{}
    $known = @{}
    $evidence = @{}
    foreach ($lp in (ConvertTo-Array (Get-Prop $manifest 'legacyPackages'))) {
        $files = ConvertTo-Array (Get-Prop $lp 'files')
        $allMatch = $files.Count -gt 0
        $anyPresent = $false
        foreach ($f in $files) {
            $p = Get-Prop $f 'path'
            Assert-SafeRelPath $p (L "manifest.json 的 legacyPackage「$(Get-Prop $lp 'id')」" "manifest.json legacyPackage '$(Get-Prop $lp 'id')'")
            $known[$p] = $true
            $full = Get-FullTargetPath $gameRoot $p
            if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { $allMatch = $false; continue }
            $anyPresent = $true
            $sha = Get-Sha256 $full
            if ($sha -ne (Get-Prop $f 'sha256').ToLowerInvariant()) { $allMatch = $false }
            # 舊版包留下的證據：自家 helper（zombie/mdc/…、Minidoracat…），或內容就是舊版包的那一份。
            # 原版 class 路徑上內容不同的檔案是別的 MOD 的（PZ_Optimization 也換 TextureIDAssetManager 等），交給一般衝突檢查。
            if ($p -match '^zombie/mdc/' -or $p -match '/Minidoracat[^/]*\.class$' -or $sha -eq (Get-Prop $f 'sha256').ToLowerInvariant()) {
                $evidence[$p] = $true
            }
        }
        if ($allMatch) {
            $identified += $lp
            foreach ($f in $files) { $touchedPaths[(Get-Prop $f 'path')] = $true }
        } elseif ($anyPresent) {
            # 記錄下來，衝突處理時用得到（部分吻合＝不明狀態，一律不覆蓋）
        }
    }
    return @{
        Packages      = $identified
        AdoptedPaths  = $touchedPaths
        KnownPaths    = $known
        EvidencePaths = $evidence
    }
}

# ---------------------------------------------------------------- 交易
function Get-JournalPath([string]$gameRoot) { return (Get-FullTargetPath $gameRoot $JOURNAL_REL) }

# SHA 是影像辨識，不是簽章授權。同權限者連同檔案、metadata 一起改寫不在威脅模型內。
# 路徑仍限 loose class／固定 state；無法辨認的現況保留，不依路徑名稱猜所有權。
function Assert-JournalSafe([string]$gameRoot, $journal) {
    if ([int](Get-Prop $journal 'schemaVersion' 0) -ne 1) {
        Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的 schemaVersion 不是 1，這個安裝器不認得，請手動檢查後再試。" "$JOURNAL_REL schemaVersion is not 1, which this installer does not understand. Check it manually, then try again.")
    }
    $txId = [string](Get-Prop $journal 'txId' '')
    if ($txId -notmatch '^[0-9a-f]{12}$') {
        Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的 txId 格式不合法（必須是 12 位小寫十六進位），拒絕依它動檔案。" "$JOURNAL_REL has an invalid txId (must be 12 lowercase hex digits); no files will be changed based on it.")
    }
    Assert-NoReparsePoint $gameRoot "$BACKUP_REL/$txId"
    $entries = @(ConvertTo-Array (Get-Prop $journal 'entries'))
    if ($entries.Count -eq 0) {
        Fail $EXIT_CONFLICT (L "$JOURNAL_REL 沒有任何 entries，無法判斷該復原什麼，拒絕動檔案。" "$JOURNAL_REL has no entries, so there is no way to tell what to restore; no files will be changed.")
    }
    $committed = Get-Prop $journal 'committed'
    if ($committed -isnot [bool]) {
        Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的 committed 必須是布林值，拒絕猜測交易狀態。" "$JOURNAL_REL committed must be true or false; refusing to guess the transaction state.")
    }
    $entryDirs = @{}
    $seen = @{}
    foreach ($e in $entries) {
        $rel = [string](Get-Prop $e 'path' '')
        # 只准碰舊版 loose class 與固定的 state／agent jar／agent 載入器／啟動設定
        Assert-TransactionPath $rel (L "$JOURNAL_REL 的 entries" "$JOURNAL_REL entries")
        Assert-NoReparsePoint $gameRoot $rel
        if ($seen.ContainsKey($rel)) { Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的目標重複：$rel" "$JOURNAL_REL lists the same target twice: $rel") }
        $seen[$rel] = $true
        foreach ($field in @('backupSha256', 'sha256')) {
            $present = if ($e -is [System.Collections.IDictionary]) { $e.Contains($field) } else { $null -ne $e.PSObject.Properties[$field] }
            if (-not $present) {
                Fail $EXIT_CONFLICT (L "$JOURNAL_REL 缺少 $field，無法辨識交易影像：$rel" "$JOURNAL_REL is missing $field, so the transaction files cannot be identified: $rel")
            }
            $sha = Get-Prop $e $field
            if ($null -ne $sha -and [string]$sha -cnotmatch '^[0-9a-f]{64}$') {
                Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的 $field 不合法：$rel" "$JOURNAL_REL has an invalid $field`: $rel")
            }
        }
        $parent = $rel
        while ($parent.Contains('/')) {
            $parent = $parent.Substring(0, $parent.LastIndexOf('/'))
            $entryDirs[$parent] = $true
        }
        $backup = Get-Prop $e 'backup'
        if (($null -eq $backup) -ne ($null -eq (Get-Prop $e 'backupSha256'))) {
            Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的備份與指紋不一致：$rel" "$JOURNAL_REL backup and checksum do not match: $rel")
        }
        if ($null -ne $backup) {
            # 備份一律存成 backup/<txId>/<原路徑>；不一致就是被改過的 journal
            if ([string]$backup -ne $rel) {
                Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的備份路徑與目標路徑不符（$backup 對 $rel），拒絕依它動檔案。" "$JOURNAL_REL backup path does not match its target ($backup vs $rel); no files will be changed based on it.")
            }
            Assert-NoReparsePoint $gameRoot "$BACKUP_REL/$txId/$rel"
        }
        if (-not $committed) { $null = Get-EntryImage $gameRoot $e }
    }
    foreach ($d in (ConvertTo-Array (Get-Prop $journal 'createdDirs'))) {
        Assert-SafeRelBase ([string]$d) (L "$JOURNAL_REL 的 createdDirs" "$JOURNAL_REL createdDirs")
        Assert-NoReparsePoint $gameRoot ([string]$d)
        if (-not $entryDirs.ContainsKey([string]$d)) {
            Fail $EXIT_CONFLICT (L "$JOURNAL_REL 的 createdDirs 包含與交易檔案無關的目錄 $d，拒絕刪除。" "$JOURNAL_REL createdDirs lists folder $d, which is unrelated to the transaction files; it will not be deleted.")
        }
    }
}

function Get-EntryImage([string]$gameRoot, $entry) {
    $rel = Get-Prop $entry 'path'
    Assert-NoReparsePoint $gameRoot $rel
    $target = Get-FullTargetPath $gameRoot $rel
    if (Test-Path -LiteralPath $target -PathType Container) {
        Fail $EXIT_CONFLICT (L "復原目標變成目錄，已保留交易與備份：$rel" "The file to restore is now a folder; transaction record and backup were kept: $rel")
    }
    if (-not (Test-Path -LiteralPath $target -PathType Leaf)) { return 'absent' }
    $sha = Get-Sha256 $target
    if ($sha -eq (Get-Prop $entry 'backupSha256')) { return 'pre' }
    if ($sha -eq (Get-Prop $entry 'sha256')) { return 'post' }
    Fail $EXIT_CONFLICT (L "檔案既非交易前影像也非交易後影像，不會覆寫或刪除：$rel。請保留 journal 與備份，人工確認。" "File matches neither the before nor the after version, so it will not be overwritten or deleted: $rel. Keep the journal and backup and check it manually.")
}

function Restore-Transaction([string]$gameRoot, $journal) {
    $problems = @()
    $entries = @(ConvertTo-Array (Get-Prop $journal 'entries'))
    $backupRoot = Get-FullTargetPath $gameRoot "$BACKUP_REL/$(Get-Prop $journal 'txId')"
    # 整批備份與現況先驗完，任何一筆不可信都不開始復原。
    foreach ($entry in $entries) {
        $rel = Get-Prop $entry 'path'
        try {
            $null = Get-EntryImage $gameRoot $entry
            if (Get-Prop $entry 'backup') {
                Assert-NoReparsePoint $backupRoot $rel
                $backup = Get-FullTargetPath $backupRoot $rel
                if (-not (Test-Path -LiteralPath $backup -PathType Leaf) -or
                        (Get-Sha256 $backup) -ne (Get-Prop $entry 'backupSha256')) {
                    throw (L "備份檔遺失或指紋不符：$rel" "Backup file is missing or its checksum does not match: $rel")
                }
            }
        } catch { $problems += $_.Exception.Message }
    }
    if ($problems.Count -gt 0) { return @($problems) }
    for ($i = $entries.Count - 1; $i -ge 0; $i--) {
        $entry = $entries[$i]
        $rel = Get-Prop $entry 'path'
        try {
            $image = Get-EntryImage $gameRoot $entry
            if ($image -eq 'pre') { continue }
            $target = Get-FullTargetPath $gameRoot $rel
            if (Get-Prop $entry 'backup') {
                Publish-File -path $target -SourcePath (Get-FullTargetPath $backupRoot $rel) `
                    -ExpectedSha (Get-Prop $entry 'backupSha256')
                if ((Get-Sha256 $target) -ne (Get-Prop $entry 'backupSha256')) { throw (L "復原後指紋不符：$rel" "Checksum mismatch after restore: $rel") }
            } elseif ($image -eq 'post') {
                Remove-Item -LiteralPath $target -Force
            }
        } catch { $problems += (L "還原 $rel 失敗：$($_.Exception.Message)" "Failed to restore $rel`: $($_.Exception.Message)") }
    }
    $dirs = @(ConvertTo-Array (Get-Prop $journal 'createdDirs'))
    for ($i = $dirs.Count - 1; $i -ge 0; $i--) {
        try {
            $d = Get-FullTargetPath $gameRoot ([string]$dirs[$i])
            if (-not (Test-Path -LiteralPath $d)) { continue }
            if (@(Get-ChildItem -LiteralPath $d -Force).Count -eq 0) { Remove-Item -LiteralPath $d -Force }
        } catch { $problems += (L "移除交易新建的目錄失敗：$($_.Exception.Message)" "Failed to remove a folder created by the transaction: $($_.Exception.Message)") }
    }
    if ($problems.Count -eq 0) {
        try {
            $journal.committed = $true
            Write-JsonFile (Get-JournalPath $gameRoot) $journal
        } catch { $problems += (L "無法發布已復原終態：$($_.Exception.Message)" "Could not record that the restore finished: $($_.Exception.Message)") }
        if ($problems.Count -eq 0) { $problems += Clear-TransactionArtifacts $gameRoot $journal }
    }
    return @($problems)
}

# 只有 committed=true 的終態能進此處；清理中斷後重跑不再依賴備份。
function Clear-TransactionArtifacts([string]$gameRoot, $journal) {
    $problems = @()
    $backupParent = Join-Path $gameRoot ($BACKUP_REL -replace '/', '\')
    $backupRoot = Join-Path $backupParent (Get-Prop $journal 'txId')
    if (Test-Path -LiteralPath $backupRoot) {
        try {
            Remove-Item -LiteralPath $backupRoot -Recurse -Force -ErrorAction Stop
        } catch {
            $problems += (L "無法刪除交易備份目錄（$backupRoot）：$($_.Exception.Message)" "Could not delete the transaction backup folder ($backupRoot): $($_.Exception.Message)")
        }
    }
    if ($problems.Count -gt 0) { return @($problems) }
    if ((Test-Path -LiteralPath $backupParent) -and @(Get-ChildItem -LiteralPath $backupParent -Force).Count -eq 0) {
        Remove-Item -LiteralPath $backupParent -Force -ErrorAction SilentlyContinue
    }
    $jp = Get-JournalPath $gameRoot
    if (Test-Path -LiteralPath $jp) {
        try {
            Remove-Item -LiteralPath $jp -Force -ErrorAction Stop
        } catch {
            $problems += (L "無法刪除交易紀錄（$jp）：$($_.Exception.Message)" "Could not delete the transaction record ($jp): $($_.Exception.Message)")
        }
    }
    return @($problems)
}

function Test-PendingTransaction([string]$gameRoot) {
    return (Test-Path -LiteralPath (Get-JournalPath $gameRoot) -PathType Leaf)
}

# 只有 install／uninstall 這種本來就要動檔案的路徑才可以呼叫，而且必須先確認遊戲沒在跑。
function Resume-PendingTransaction([string]$gameRoot) {
    # 狀態目錄本身也可能被換成接點，把 state／journal／備份整組導到遊戲目錄外面。
    # 這裡是動檔案前的第一站，先擋掉再讀任何東西。
    Assert-NoReparsePoint $gameRoot $STATE_REL
    Assert-NoReparsePoint $gameRoot $BACKUP_REL
    Assert-NoReparsePoint $gameRoot $JOURNAL_REL
    $jp = Get-JournalPath $gameRoot
    if (-not (Test-Path -LiteralPath $jp -PathType Leaf)) {
        # 缺少 journal 不能證明備份已無用途；保留未知交易資料，不為清理殘留而冒誤刪風險。
        $orphan = Get-FullTargetPath $gameRoot $BACKUP_REL
        if (Test-Path -LiteralPath $orphan) {
            Write-Warn2 (L "發現沒有 journal 的備份，已保留供人工確認：$orphan" "Found a backup without a journal; kept for manual review: $orphan")
        }
        return
    }
    try { $journal = Read-JsonFile $jp } catch {
        Fail $EXIT_ROLLBACKFAILED (L "偵測到未完成的交易紀錄但無法解析（$jp）。請手動檢查 $gameRoot\$STATE_DIRNAME 後再試。" "Found an unfinished transaction record that cannot be read ($jp). Check $gameRoot\$STATE_DIRNAME manually, then try again.")
    }
    Assert-JournalSafe $gameRoot $journal
    if ([bool](Get-Prop $journal 'committed' $false)) {
        $problems = Clear-TransactionArtifacts $gameRoot $journal
        if ($problems.Count -gt 0) {
            Write-Bad ($problems -join [Environment]::NewLine)
            Fail $EXIT_ROLLBACKFAILED (L "上一次的交易已完成，但清不掉它的暫存檔，請依上述訊息手動處理後再試。" "The previous operation finished, but its temporary files could not be removed. Fix the problem above, then try again.")
        }
        Write-Info (L '已清除上一次已完成交易的暫存備份。' 'Removed the temporary backup of the previous finished operation.')
        return
    }
    Write-Warn2 (L '偵測到上一次未完成的安裝／卸載（可能被中斷或當機），正在復原...' 'The previous install/uninstall did not finish (it may have been interrupted or crashed). Restoring...')
    $problems = Restore-Transaction $gameRoot $journal
    if ($problems.Count -gt 0) {
        Write-Bad ((L '復原失敗：' 'Restore failed:') + [Environment]::NewLine + ($problems -join [Environment]::NewLine))
        Fail $EXIT_ROLLBACKFAILED (L ("無法完成上一次交易的復原或清理。尚需的紀錄與備份保留在" +
            " $gameRoot\$STATE_DIRNAME；依上述訊息排除問題後再執行。") ("Could not finish restoring or cleaning up the previous operation. The records and backups are kept in" +
            " $gameRoot\$STATE_DIRNAME. Fix the problems above, then run this again."))
    }
    Write-Good (L '已復原到上一次動作前的狀態。' 'Restored to the state before the previous operation.')
}

# 互動流程得先把已安裝模組列出來給使用者選，所以在列清單之前就得先復原，
# 否則選到的是復原前的舊清單。順序照舊：鎖 → 行程檢查 → 復原。
function Invoke-Recover([string]$gameRoot) {
    if (-not (Test-PendingTransaction $gameRoot)) { return }
    $lock = Enter-GameRootLock $gameRoot
    try {
        Assert-GameNotRunning $gameRoot
        Resume-PendingTransaction $gameRoot
    } finally {
        Exit-GameRootLock $lock
    }
}

<#
  執行一筆交易。
    Writes  : @( @{ Path=<rel>; Source=<來源完整路徑> 或 Bytes=<byte[]>; Sha=<期望 sha> } )（依序寫）
    Deletes : @( <rel> )
    NewState: state.json 物件；$null 代表刪除 state.json（全部卸載）
  順序：備份 → journal(pending) → 寫 → 刪 → state.json → journal(committed) → 清備份
  先寫後刪：卸載時先把啟動設定改好才刪 agent jar——反過來中斷時，啟動設定指著不存在的 jar，JVM 起不來。
#>
function Invoke-PatchTransaction {
    param(
        [string]$GameRoot,
        [array]$Writes,
        [string[]]$Deletes,
        $NewState
    )
    Assert-GameNotRunning $GameRoot

    $txId = [Guid]::NewGuid().ToString('N').Substring(0, 12)
    $backupRoot = Join-Path (Join-Path $GameRoot ($BACKUP_REL -replace '/', '\')) $txId

    $touched = New-Object System.Collections.Generic.List[string]
    foreach ($w in $Writes) { [void]$touched.Add($w.Path) }
    foreach ($d in $Deletes) { [void]$touched.Add($d) }
    [void]$touched.Add($STATE_REL)

    # 需要新建的目錄（淺到深），journal 先記好，回復時才刪得掉
    $needDirs = New-Object System.Collections.Generic.List[string]
    foreach ($w in $Writes) {
        $segs = @($w.Path -split '/')
        $acc = @()
        for ($i = 0; $i -lt $segs.Count - 1; $i++) {
            $acc += $segs[$i]
            $relDir = ($acc -join '/')
            $fullDir = [System.IO.Path]::GetFullPath((Join-Path $GameRoot ($relDir -replace '/', '\')))
            if (-not (Test-Path -LiteralPath $fullDir) -and -not $needDirs.Contains($relDir)) {
                [void]$needDirs.Add($relDir)
            }
        }
    }
    $stateDirFull = Join-Path $GameRoot $STATE_DIRNAME
    if ($NewState -and -not (Test-Path -LiteralPath $stateDirFull) -and -not $needDirs.Contains($STATE_DIRNAME)) {
        [void]$needDirs.Add($STATE_DIRNAME)
    }
    $sortedDirs = @($needDirs | Sort-Object { ($_ -split '/').Count }, { $_ })
    $after = @{}
    foreach ($write in $Writes) { $after[$write.Path] = $write.Sha }
    $stateBytes = $null
    if ($NewState) {
        $stateBytes = ConvertTo-JsonBytes $NewState
        $after[$STATE_REL] = Get-BytesSha256 $stateBytes
    }

    # --- 備份階段（失敗只需清掉備份目錄，遊戲目錄還沒被動過）
    New-Item -ItemType Directory -Path $backupRoot -Force | Out-Null
    $entries = @()
    try {
        foreach ($rel in $touched) {
            $full = Get-FullTargetPath $GameRoot $rel
            Assert-NoReparsePoint $GameRoot $rel
            if (Test-Path -LiteralPath $full -PathType Container) { throw (L "目標變成目錄：$rel" "Target is now a folder: $rel") }
            if (Test-Path -LiteralPath $full -PathType Leaf) {
                $bak = Join-Path $backupRoot ($rel -replace '/', '\')
                $bakDir = Split-Path -Parent $bak
                if (-not (Test-Path -LiteralPath $bakDir)) { New-Item -ItemType Directory -Path $bakDir -Force | Out-Null }
                $before = Get-Sha256 $full
                Publish-File -path $bak -SourcePath $full -ExpectedSha $before
                $entries += [ordered]@{ path = $rel; backup = $rel; backupSha256 = $before; sha256 = $after[$rel] }
            } else {
                $entries += [ordered]@{ path = $rel; backup = $null; backupSha256 = $null; sha256 = $after[$rel] }
            }
        }
    } catch {
        Remove-Item -LiteralPath $backupRoot -Recurse -Force -ErrorAction SilentlyContinue
        Fail $EXIT_INTERNAL (L "建立備份失敗，沒有變更任何檔案：$($_.Exception.Message)" "Could not create a backup; no files were changed: $($_.Exception.Message)")
    }

    $journal = [ordered]@{
        schemaVersion = 1
        txId          = $txId
        startedUtc    = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
        committed     = $false
        entries       = @($entries)
        createdDirs   = @($sortedDirs)
    }
    $journalPath = Get-JournalPath $GameRoot
    Write-JsonFile $journalPath $journal

    # --- 變更階段
    try {
        foreach ($relDir in $sortedDirs) {
            $fullDir = [System.IO.Path]::GetFullPath((Join-Path $GameRoot ($relDir -replace '/', '\')))
            if (-not (Test-Path -LiteralPath $fullDir)) { New-Item -ItemType Directory -Path $fullDir -Force | Out-Null }
        }
        foreach ($w in $Writes) {
            $full = Get-FullTargetPath $GameRoot $w.Path
            if ($w.Bytes) { Publish-File -path $full -bytes $w.Bytes -ExpectedSha $w.Sha }
            else { Publish-File -path $full -SourcePath $w.Source -ExpectedSha $w.Sha }
        }
        foreach ($rel in $Deletes) {
            $full = Get-FullTargetPath $GameRoot $rel
            if (Test-Path -LiteralPath $full -PathType Leaf) { Remove-Item -LiteralPath $full -Force }
        }
        # metadata 最後提交：在這之前中斷都算未安裝
        $statePath = Get-FullTargetPath $GameRoot $STATE_REL
        if ($NewState) {
            Publish-File -path $statePath -bytes $stateBytes -ExpectedSha $after[$STATE_REL]
        } elseif (Test-Path -LiteralPath $statePath -PathType Leaf) {
            Remove-Item -LiteralPath $statePath -Force
        }
        $journal.committed = $true
        Write-JsonFile $journalPath $journal
    } catch {
        $why = $_.Exception.Message
        Write-Bad (L "變更失敗，正在回復到動作前的狀態：$why" "Changes failed; restoring the previous state: $why")
        $problems = Restore-Transaction $GameRoot $journal
        if ($problems.Count -gt 0) {
            Write-Bad ($problems -join [Environment]::NewLine)
            Fail $EXIT_ROLLBACKFAILED (L ("變更失敗，且復原或清理尚未完成。所需紀錄與備份保留在" +
                " $GameRoot\$STATE_DIRNAME；依上述訊息排除問題後再執行。原因：$why") ("Changes failed, and restoring or cleanup did not finish. The records and backups are kept in" +
                " $GameRoot\$STATE_DIRNAME. Fix the problems above, then run this again. Reason: $why"))
        }
        Write-Good (L '已回復到動作前的狀態，沒有留下半套安裝。' 'Restored the previous state; nothing was left half-installed.')
        Fail $EXIT_ROLLEDBACK (L "安裝／卸載失敗（已完整回復）：$why" "Install/uninstall failed (fully restored): $why")
    }

    foreach ($c in (Clear-TransactionArtifacts $GameRoot $journal)) { Write-Warn2 $c }

    foreach ($rel in $Deletes) { Remove-EmptyAncestor $GameRoot $rel }
    if (-not $NewState) {
        $sd = Join-Path $GameRoot $STATE_DIRNAME
        if ((Test-Path -LiteralPath $sd) -and @(Get-ChildItem -LiteralPath $sd -Force).Count -eq 0) {
            Remove-Item -LiteralPath $sd -Force -ErrorAction SilentlyContinue
        }
    }
}

# ---------------------------------------------------------------- 規劃：install
function Resolve-InstallModules($manifest, [string[]]$installed, [string[]]$requested) {
    $all = ConvertTo-Array (Get-Prop $manifest 'modules')
    foreach ($r in $requested) {
        if (-not (Get-Module $manifest $r)) {
            Fail $EXIT_USAGE ((L "未知的模組 id：$r（可用：" "Unknown module id: $r (available: ") + (($all | ForEach-Object { Get-Prop $_ 'id' }) -join ', ') + (L '）' ')'))
        }
    }
    $requested = @($requested | ForEach-Object { Get-Prop (Get-Module $manifest $_) 'id' } | Select-Object -Unique)
    # 加裝：已安裝的保留
    $target = New-Object System.Collections.Generic.List[string]
    foreach ($i in $installed) { if (-not $target.Contains($i)) { [void]$target.Add($i) } }
    foreach ($r in $requested) { if (-not $target.Contains($r)) { [void]$target.Add($r) } }

    # 互斥組：明示選了同組的新變體，就替換掉舊變體
    $groups = @{}
    foreach ($m in $all) {
        $g = Get-Prop $m 'exclusiveGroup'
        if ($g) {
            if (-not $groups.ContainsKey($g)) { $groups[$g] = @() }
            $groups[$g] += (Get-Prop $m 'id')
        }
    }
    $replaced = @()
    foreach ($g in $groups.Keys) {
        $inGroup = @($groups[$g])
        $req = @($requested | Where-Object { $inGroup -contains $_ })
        if ($req.Count -gt 1) {
            Fail $EXIT_USAGE (L "互斥組「$g」一次只能選一個變體，但收到：$($req -join ', ')" "Only one variant of group '$g' can be chosen at a time, but got: $($req -join ', ')")
        }
        if ($req.Count -eq 1) {
            foreach ($other in $inGroup) {
                if ($other -ne $req[0] -and $target.Contains($other)) {
                    [void]$target.Remove($other)
                    $replaced += $other
                }
            }
        }
    }

    # 依賴閉包
    $changed = $true
    while ($changed) {
        $changed = $false
        foreach ($id in @($target)) {
            foreach ($req in (ConvertTo-Array (Get-Prop (Get-Module $manifest $id) 'requires'))) {
                $req = Get-Prop (Get-Module $manifest $req) 'id'
                if (-not $target.Contains($req)) { [void]$target.Add($req); $changed = $true }
            }
        }
    }
    # 依 manifest 順序輸出，確保 core 之類的基礎模組排前面
    $ordered = @($all | ForEach-Object { Get-Prop $_ 'id' } | Where-Object { $target.Contains($_) })
    return @{ Modules = $ordered; Replaced = $replaced }
}

# 選定模組換掉的原版 class（內部名稱，不分大小寫）。巢狀 class（X$Y）連外層 X 一起登記：
# 衝突檢查以外層名稱比對，資料夾裡的 X.class／X$*.class 都算蓋掉。
function Get-PatchedClassSet($manifest, [string[]]$targetIds) {
    $set = @{}
    foreach ($id in $targetIds) {
        foreach ($c in (ConvertTo-Array (Get-Prop (Get-Module $manifest $id) 'patchedClasses'))) {
            $set[[string]$c] = $true
            $set[([string]$c).Split('$')[0]] = $true
        }
    }
    return $set
}

# $launcher 為 $null 時不規劃啟動設定（只算衝突的唯讀試算用）
function Get-InstallPlan($manifest, [string]$packageDir, [string]$gameRoot, [string[]]$targetIds, $state, $legacy, $launcher, $jarPackages) {
    $writes = @(); $conflicts = @(); $repairs = @(); $warnings = @()

    # agent jar 與 agent 載入器（.mdc-patches 是本包專用資料夾，內容不對就換掉；與紀錄不符時提示是修復）
    foreach ($key in $PACKAGE_FILES.Keys) {
        $rel = $PACKAGE_FILES[$key]
        $file = Get-Prop $manifest $key
        $sha = (Get-Prop $file 'sha256').ToLowerInvariant()
        Assert-NoReparsePoint $gameRoot $rel
        $full = Get-FullTargetPath $gameRoot $rel
        if (Test-Path -LiteralPath $full -PathType Container) {
            $conflicts += @{ Path = $rel; Text = (L "$rel 位置上是一個資料夾，無法安裝。" "$rel is a folder, so it cannot be installed.") }
            continue
        }
        $cur = $null
        if (Test-Path -LiteralPath $full -PathType Leaf) { $cur = Get-Sha256 $full }
        if ($cur -ne $sha) {
            $recorded = ''
            if ($state -and -not (Test-LegacyState $state)) { $recorded = ([string](Get-Prop (Get-Prop $state $key) 'sha256')).ToLowerInvariant() }
            if ($cur -and $recorded -and $cur -ne $recorded) { $repairs += $rel }
            $writes += @{ Path = $rel; Source = (Get-FullTargetPath $packageDir (Get-Prop $file 'source')); Sha = $sha }
        }
    }

    # 啟動設定：自己那一條換成這次的模組
    if ($launcher) {
        $bytes = New-LauncherBytes $launcher (Get-AgentArg $targetIds)
        if ($bytes) { $writes += @{ Path = $LAUNCHER_REL; Bytes = $bytes; Sha = (Get-BytesSha256 $bytes) } }
    }

    # 0.2.x 的 loose class 與整組吻合的 v3.0 舊版包：42.22 起留在資料夾會讓遊戲丟 SecurityException，同一筆交易刪掉
    $loose = Get-StateLooseFiles $state
    $lr = Get-LooseDeletes $gameRoot $loose
    $deletes = @($lr.Deletes)
    $tampered = @($lr.Tampered)
    foreach ($p in @($legacy.AdoptedPaths.Keys | Sort-Object)) {
        if ($loose.ContainsKey($p)) { continue }
        Assert-SafeRelPath $p 'legacyPackages'
        Assert-NoReparsePoint $gameRoot $p
        if (Test-Path -LiteralPath (Get-FullTargetPath $gameRoot $p) -PathType Leaf) { $deletes += $p }   # 已逐檔驗過指紋
    }

    # 認不出的舊版 patch：還有它自己的檔案在場時，它已知路徑上的陌生內容一律擋下
    $legacyUnknown = @($legacy.EvidencePaths.Keys | Where-Object { -not ($legacy.AdoptedPaths.ContainsKey($_) -or $loose.ContainsKey($_)) })
    if ($legacyUnknown.Count -gt 0) {
        foreach ($p in $legacy.KnownPaths.Keys) {
            if ($legacy.AdoptedPaths.ContainsKey($p) -or $loose.ContainsKey($p)) { continue }
            if (Test-Path -LiteralPath (Get-FullTargetPath $gameRoot $p) -PathType Leaf) {
                $conflicts += @{ Path = $p; Text = (L "$p 是舊版 patch 的檔案但整組指紋對不上（版本不明），不敢動它。" "$p belongs to an old patch version, but the full set does not match any known version; it will not be touched.") }
            }
        }
    }

    # 別人的 loose class：蓋掉本包要換的 class（X.class／X$*.class）＝衝突（遊戲先載入資料夾那一份，agent 換不到）；
    # 本包自己的 package（zombie/mdc）底下沒有紀錄的 .class ＝衝突（會蓋掉 agent jar 的同名 class，agent 看到就整包不啟用）；
    # 其餘在 jar 裡有的 package ＝警告（42.22 起它們自己就讓遊戲丟 SecurityException）
    $patched = Get-PatchedClassSet $manifest $targetIds
    foreach ($p in @(Get-LooseClasses $gameRoot $jarPackages)) {
        if ($loose.ContainsKey($p) -or $legacy.AdoptedPaths.ContainsKey($p)) { continue }
        if ($legacyUnknown.Count -gt 0 -and $legacy.KnownPaths.ContainsKey($p)) { continue }
        $cls = $p -replace '\.class$', ''
        $outer = $cls.Split('$')[0]
        if ($patched.ContainsKey($outer)) {
            $conflicts += @{ Path = $p; Text = (L "$p 不是本安裝器裝的檔案，它蓋掉本包要修補的 class（$outer）：遊戲會先載入資料夾裡這一份，修補就換不到。" "$p was not installed by this installer and shadows a class this package patches ($outer): the game loads the copy in the folder first, so the patch cannot be applied.") }
        } elseif ($cls.StartsWith('zombie/mdc/', [System.StringComparison]::OrdinalIgnoreCase)) {
            $conflicts += @{ Path = $p; Text = (L "$p 是舊版 Minidoracat 修補留下的檔案，但不在安裝紀錄裡：留著會蓋掉本包同名的 class，本包看到它就整包不啟用。請用當初那個版本附的 uninstall.bat 移除，或確認後手動刪除遊戲資料夾裡的 zombie\mdc 資料夾，再執行本安裝器。" "$p is a leftover of an older Minidoracat patch that is not in the install record: it would shadow this package's own classes, and this package turns itself off when it finds it. Remove it with the uninstall.bat that came with that version, or check and delete the zombie\mdc folder in the game folder by hand, then run this installer again.") }
        } else {
            $slash = $cls.LastIndexOf('/')
            if ($slash -gt 0 -and $jarPackages.ContainsKey($cls.Substring(0, $slash))) { $warnings += $p }
        }
    }
    foreach ($p in @(Get-PzoptOverlaps $gameRoot $patched)) {
        $outer = ($p.Substring('pzopt/overrides/'.Length) -replace '\.class$', '').Split('$')[0]
        $conflicts += @{ Path = $p; Text = (L "${p}：PZ_Optimization 也換本包要修補的 class（$outer），而且它先換，本包換不上。" "${p}: PZ_Optimization also replaces a class this package patches ($outer), and it does so first, so the patch cannot be applied.") }
    }

    return @{
        Writes    = $writes
        Deletes   = $deletes
        Conflicts = $conflicts
        Tampered  = $tampered
        Repairs   = $repairs
        Warnings  = $warnings
    }
}

function Write-ForeignLooseWarning([string[]]$paths) {
    if (@($paths).Count -eq 0) { return }
    Write-Warn2 ((L "遊戲資料夾裡有 $(@($paths).Count) 個不是本安裝器裝的 class 檔（例如 $(@($paths)[0])）。42.22 起遊戲 jar 有簽章，這類檔案會讓遊戲在載入它們時丟 SecurityException（不管有沒有裝本包）；請用它所屬 MOD 自己的卸載器移除。" "The game folder has $(@($paths).Count) class file(s) this installer did not install (for example $(@($paths)[0])). Since 42.22 the game jar is signed, and such files make the game throw a SecurityException when it loads them (with or without this package); remove them with the uninstaller of the mod they came from."))
}

function Write-OtherAgentsNote([string[]]$agents) {
    if (@($agents).Count -eq 0) { return }
    Write-Info ((L '  啟動設定裡另有其他 Java agent（本包不動它們）：' '  The launch settings also load other Java agents (this package leaves them alone): ') + (@($agents) -join ' '))
    if (@($agents | Where-Object { $_ -match 'pzopt-agent\.jar' }).Count -gt 0) {
        Write-Info (L '  PZ_Optimization：相容版可以和它一起用，誰排前面都可以；完整版（標準版、省記憶體版）和它換同一批 class，不能一起用。' '  PZ_Optimization: the compatible version works with it, in either order; the full versions (standard, low memory) replace the same classes as it does and cannot be used with it.')
    }
    Write-Info (L '  本包不支援和別的 agent 修改同一個 class：console 印 [mdc-agent] NOT APPLIED（遊戲內狀態顯示 CHECK FAILED）＝那個 class 已被別人改過、本包沒換；印 [mdc-agent] DISARMED＝本包啟動時要修補的 class 已經被載入，整包照原版跑；別的 agent 在本包之後才改的，本包偵測不到。' '  Changing the same class as another agent is not supported: [mdc-agent] NOT APPLIED in the console (CHECK FAILED in the in-game status) means another agent changed that class first and this package skipped it; [mdc-agent] DISARMED means a class to patch was already loaded when this package started, so the whole package stays off; changes another agent makes after this package cannot be detected.')
}

function New-StateModuleEntries($manifest, [string[]]$targetIds) {
    $entries = @()
    foreach ($id in $targetIds) {
        $mod = Get-Module $manifest $id
        $entries += [ordered]@{
            id       = $id
            name     = (Get-Prop $mod 'name' $id)
            version  = (Get-Prop $mod 'version' '')
            requires = @(ConvertTo-Array (Get-Prop $mod 'requires'))
        }
    }
    return $entries
}

# 已安裝集合 ＝ state 紀錄 ＋ 整組精確辨識出的舊版包對應的模組。
# 少了後者，只加裝 profiler 會把舊版的客戶端修復當成「不再需要」而刪掉。
function Get-InstalledModules($manifest, $state, $legacy) {
    $installed = @(Get-StateModuleIds $state)
    foreach ($lp in $legacy.Packages) {
        foreach ($lm in (ConvertTo-Array (Get-Prop $lp 'modules'))) {
            if ((Get-Module $manifest $lm) -and $installed -notcontains $lm) { $installed += $lm }
        }
    }
    return $installed
}

# 唯讀試算：請求裡的完整版客戶端修復換成相容版（client-fixes-compat）後，這個目錄就沒有衝突時回 $true。
function Test-CompatFits($manifest, [string]$packageDir, [string]$gameRoot, [string[]]$installed, [string[]]$requested, $state, $legacy, $jarPackages) {
    $compat = 'client-fixes-compat'
    if (-not (Get-Module $manifest $compat)) { return $false }
    if (@($requested | Where-Object { $_ -like 'client-fixes-*' -and $_ -ne $compat }).Count -eq 0) { return $false }
    $swapped = @($requested | ForEach-Object { if ($_ -like 'client-fixes-*') { $compat } else { $_ } })
    $ids = @((Resolve-InstallModules $manifest $installed $swapped).Modules)
    return (@((Get-InstallPlan $manifest $packageDir $gameRoot $ids $state $legacy $null $jarPackages).Conflicts).Count -eq 0)
}

# 選單用（不復原交易、不動檔案，算不出來就當沒事）：請求會撞到的衝突，而且換成相容版就裝得上時才回傳。
function Get-CompatAdvice($manifest, [string]$packageDir, [string]$gameRoot, [string[]]$requested) {
    try {
        $state = Read-State $gameRoot
        $legacy = Find-LegacyPackages $manifest $gameRoot
        $jarPackages = Get-JarPackages (Join-Path $gameRoot 'projectzomboid.jar')
        $installed = @(Get-InstalledModules $manifest $state $legacy)
        $ids = @((Resolve-InstallModules $manifest $installed $requested).Modules)
        $conflicts = @((Get-InstallPlan $manifest $packageDir $gameRoot $ids $state $legacy $null $jarPackages).Conflicts)
        if ($conflicts.Count -gt 0 -and (Test-CompatFits $manifest $packageDir $gameRoot $installed $requested $state $legacy $jarPackages)) { return $conflicts }
    } catch { $script:FailCode = $null }
    return @()
}

# ---------------------------------------------------------------- 動作：install
# -All 的互斥組預設：該組已經裝了某個變體就沿用它。install 的契約是「加裝」，
# 只有使用者明示選了新變體才替換——否則 lowmem 使用者跑一次 -All 就被換成 standard。
function Get-AllInstallTargets($manifest, [string[]]$installed) {
    $mods = ConvertTo-Array (Get-Prop $manifest 'modules')
    $chosen = [ordered]@{}
    foreach ($m in $mods) {
        $g = Get-Prop $m 'exclusiveGroup'
        if ($g -and ($installed -contains (Get-Prop $m 'id')) -and -not $chosen.Contains($g)) {
            $chosen[$g] = (Get-Prop $m 'id')
        }
    }
    $targets = @()
    foreach ($m in $mods) {
        $id = Get-Prop $m 'id'
        $g = Get-Prop $m 'exclusiveGroup'
        if (-not $g) { $targets += $id; continue }
        # 這組還沒裝過任何變體，才取 manifest 裡的第一個當預設
        if (-not $chosen.Contains($g)) { $chosen[$g] = $id }
    }
    foreach ($g in $chosen.Keys) { $targets += $chosen[$g] }
    return @($targets)
}

# quick 動作（一行指令後面加 quick 時才用；規則和 PatchInstaller.quickTargets 相同，要一起改）：已裝的客戶端修復變體照舊，
# 沒裝過就依記憶體選；完整版被別的 MOD 擋住而相容版裝得上時改相容版。
# 只回傳變體：其他已裝的模組由 install 的「加裝」契約保留。
function Get-QuickTargets($manifest, [string]$packageDir, [string]$gameRoot, [string[]]$installed) {
    $variant = @($installed | Where-Object { $_ -like 'client-fixes-*' -and (Get-Module $manifest $_) })[0]
    if (-not $variant) { $variant = if ((Get-RamGb) -ge 32) { 'client-fixes-standard' } else { 'client-fixes-lowmem' } }
    if (@(Get-CompatAdvice $manifest $packageDir $gameRoot @($variant)).Count -gt 0) {
        $variant = 'client-fixes-compat'
        Write-Info (L '遊戲資料夾裡已有其他 MOD 替換的遊戲 class，改裝相容版（只含車輛、地圖標記與搬屍體的修補）。' 'Another mod already replaces game classes; installing the compatible version (vehicle, map marker and corpse-carrying fixes only).')
    }
    return @($variant)
}

# 叫玩家「全部移除」時的說法：用 zip 裝的有 Uninstall-Patches.bat，用一行指令裝的再貼一次那行指令就會開選單
function Get-RemoveAllHint {
    L '請用安裝器的「全部移除」（執行 Uninstall-Patches.bat 輸入 A；用一行指令安裝的，再貼一次那行指令選 [3]）' 'use the installer''s "Remove everything" (run Uninstall-Patches.bat and type A; if you installed with the one-line command, paste it again and choose [3])'
}

# Windows 11 的智慧型應用程式控制（Smart App Control）：0＝關、1＝強制、2＝評估。強制模式會擋下未簽章的 mdc-agent-loader.dll，
# -agentpath 載入失敗＝JVM 不啟動，遊戲開不起來（2026-11-13 在一台強制模式的機器實測 0.3.1）。讀不到就當成沒有這個功能。
# MDC_PATCHES_TEST_SAC 只給安裝器測試模擬狀態用。
function Get-SmartAppControlState {
    if ($env:MDC_PATCHES_TEST_SAC) { return [int]$env:MDC_PATCHES_TEST_SAC }
    try {
        $value = (Get-ItemProperty -LiteralPath 'HKLM:\SYSTEM\CurrentControlSet\Control\CI\Policy' -ErrorAction Stop).VerifiedAndReputablePolicyState
        if ($null -eq $value) { return 0 }
        return [int]$value
    } catch { return 0 }
}
function Get-AppControlBlockedText {
    return (L "這台電腦的 Windows「智慧型應用程式控制」在強制模式，會擋下本包的載入器 $LOADER_REL（沒有程式碼簽章），裝了之後遊戲會開不起來。" "Windows Smart App Control is enforcing on this PC. It blocks this package's loader $LOADER_REL (it is not code-signed), so the game would not start after installing.")
}

function Invoke-Install {
    param($Manifest, [string]$PackageDir, [string]$GameRoot, [string[]]$Requested, [bool]$RequestAll, [bool]$Interactive, [bool]$Quick)

    if (-not $RequestAll -and -not $Quick -and @($Requested).Count -eq 0) {
        Fail $EXIT_USAGE (L '沒有指定要安裝的模組。請用 -Modules id[,id...] 或 -All。' 'No modules to install were given. Use -Modules id[,id...] or -All.')
    }

    # 順序本身就是契約：先拿目錄鎖 → 確認遊戲沒在跑 → 復原未完成交易 → 最後才讀 state 規劃。
    # 顛倒過來會拿到復原前的舊 state，或在遊戲執行中覆蓋正在用的 class。
    $lock = Enter-GameRootLock $GameRoot
    try {
        Assert-GameNotRunning $GameRoot
        Resume-PendingTransaction $GameRoot
        $launcher = Read-Launcher $GameRoot
        if ($launcher.Problem) { Fail $EXIT_CONFLICT $launcher.Problem }
        Assert-NoOursElsewhere $launcher
        $chad = Get-ChadState $GameRoot $launcher
        if ($chad -and $chad.Level -eq 'active') { Fail $EXIT_CONFLICT (Get-ChadText $chad -Install) }

        $jarPath = Join-Path $GameRoot 'projectzomboid.jar'
        if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) {
            Fail $EXIT_GAMEDIR (L "遊戲目錄裡找不到 projectzomboid.jar：$GameRoot" "projectzomboid.jar was not found in the game folder: $GameRoot")
        }
        $jarSha = Get-Sha256 $jarPath
        $wantJar = (Get-Prop $Manifest 'jarSha256').ToLowerInvariant()
        if ($jarSha -ne $wantJar) {
            Fail $EXIT_JAR ((L "遊戲版本不符——本安裝包只適用 $(Get-Prop $Manifest 'gameVersion' '(未標示)')。" "Game version mismatch. This package only works with $(Get-Prop $Manifest 'gameVersion' '(not specified)').") +
                [Environment]::NewLine + (L "  期望 jar SHA256：$wantJar" "  Expected jar SHA256: $wantJar") +
                [Environment]::NewLine + (L "  實際 jar SHA256：$jarSha" "  Actual jar SHA256:   $jarSha"))
        }

        $appControl = Get-SmartAppControlState
        if ($appControl -eq 1) {
            Fail $EXIT_APPCONTROL ((Get-AppControlBlockedText) + [Environment]::NewLine +
                (L "  所以不安裝，沒有變更任何檔案。已經裝過而遊戲開不起來時，$(Get-RemoveAllHint)。" "  Nothing was installed and no file was changed. If the patches are already installed and the game does not start, $(Get-RemoveAllHint)."))
        } elseif ($appControl -eq 2) {
            Write-Warn2 (L "這台電腦的 Windows「智慧型應用程式控制」在評估模式。Windows 之後可能自己轉成強制模式，那時會擋下 $LOADER_REL、遊戲開不起來：遇到時$(Get-RemoveAllHint)。" "Windows Smart App Control is in evaluation mode on this PC. Windows may switch it to enforcing later; it would then block $LOADER_REL and the game would not start. If that happens, $(Get-RemoveAllHint).")
        }

        # 復原完才讀，state 與 legacy 都必須是「現在」的磁碟狀態
        $state = Read-State $GameRoot
        $legacy = Find-LegacyPackages $Manifest $GameRoot

        $installed = @(Get-InstalledModules $Manifest $state $legacy)

        if ($RequestAll) { $Requested = Get-AllInstallTargets $Manifest $installed }
        if ($Quick) { $Requested = Get-QuickTargets $Manifest $PackageDir $GameRoot $installed }
        if (@($Requested).Count -eq 0) {
            Fail $EXIT_USAGE (L '沒有指定要安裝的模組。請用 -Modules id[,id...] 或 -All。' 'No modules to install were given. Use -Modules id[,id...] or -All.')
        }

        if ($state -and (Get-Prop $state 'jarSha256')) {
            if ((Get-Prop $state 'jarSha256').ToLowerInvariant() -ne $jarSha) {
                Write-Warn2 (L '偵測到既有安裝是給不同遊戲版本用的，將整組更新為目前版本。' 'The existing install was made for a different game version; everything will be updated for the current version.')
            }
        }

        $resolved = Resolve-InstallModules $Manifest $installed $Requested
        $targetIds = @($resolved.Modules)
        $null = Assert-PayloadIntact $Manifest $PackageDir
        $jarPackages = Get-JarPackages $jarPath

        $plan = Get-InstallPlan $Manifest $PackageDir $GameRoot $targetIds $state $legacy $launcher $jarPackages

        $sep = L '、' ', '
        Write-Head (L '安裝計畫' 'Install plan')
        Write-Info (L "  遊戲目錄：$GameRoot" "  Game folder: $GameRoot")
        Write-Info (L "  安裝包版本：$(Get-Prop $Manifest 'packageVersion' '(未標示)')（遊戲 $(Get-Prop $Manifest 'gameVersion' '?')）" "  Package version: $(Get-Prop $Manifest 'packageVersion' '(not specified)') (game $(Get-Prop $Manifest 'gameVersion' '?'))")
        Write-Info ((L '  最終模組：' '  Modules after install: ') + (($targetIds | ForEach-Object { Get-ModuleLabel $Manifest $_ }) -join $sep))
        if ($resolved.Replaced.Count -gt 0) {
            Write-Info ((L '  取代變體：' '  Replacing: ') + (($resolved.Replaced | ForEach-Object { Get-ModuleLabel $Manifest $_ }) -join $sep))
        }
        if ($legacy.Packages.Count -gt 0) {
            Write-Info ((L '  接管舊版包：' '  Taking over old package: ') + (($legacy.Packages | ForEach-Object { Get-Prop $_ 'id' }) -join $sep))
        }
        if (Test-LegacyState $state) {
            Write-Info (L "  移除舊版 $(Get-Prop $state 'packageVersion' '0.2.x') 放在遊戲資料夾的 loose class（42.22 起會讓遊戲丟 SecurityException）" "  Removing the loose class files of old version $(Get-Prop $state 'packageVersion' '0.2.x') from the game folder (since 42.22 they make the game throw a SecurityException)")
        }
        Write-Info (L "  修補檔：$AGENT_REL、$LOADER_REL；啟動參數：$(Get-AgentArg $targetIds)" "  Patch files: $AGENT_REL, $LOADER_REL; launch option: $(Get-AgentArg $targetIds)")
        foreach ($r in $plan.Repairs) { Write-Warn2 (L "自家檔案 $r 內容與紀錄不符，將重新寫入修復。" "Installed file $r does not match the record; it will be rewritten to repair it.") }
        Write-ForeignLooseWarning $plan.Warnings
        Write-OtherAgentsNote $launcher.OtherAgents
        if ($chad) { Write-Warn2 (Get-ChadText $chad) }

        if ($plan.Conflicts.Count -gt 0) {
            Write-Head (L '偵測到衝突，已中止（沒有任何檔案被更動）' 'Conflict found; stopped (no files were changed)')
            foreach ($c in $plan.Conflicts) { Write-Bad $c.Text }
            $why = L '遊戲資料夾裡有不是本安裝器裝的 class 檔（直接放在遊戲資料夾，或在 PZ_Optimization 的 pzopt/overrides 裡），通常來自另一個替換遊戲 class 的 MOD（例如 PZ_Optimization）。不要只刪除上面列出的檔案：那個 MOD 的其他檔案還需要它們，刪掉後遊戲會在進服時直接關閉。' 'The game folder has class files this installer did not install (directly in the game folder, or in PZ_Optimization''s pzopt/overrides), usually from another mod that replaces game classes (for example PZ_Optimization). Do not delete just the files listed above: that mod''s other files still need them, and the game closes when you join a server. '
            if (Test-CompatFits $Manifest $PackageDir $GameRoot $installed $Requested $state $legacy $jarPackages) {
                Fail $EXIT_CONFLICT ($why + (L '要和它一起用，請改裝相容版（只含車輛、地圖標記與搬屍體的修補，不換這些 class）：在安裝選單選相容版，或用 -Modules client-fixes-compat。要完整版，請先用那個 MOD 自己的卸載器把它完整移除。若是舊版 Minidoracat patch，請用舊版的 uninstall.bat 移除。' 'To use both, install the compatible version instead (vehicle, map marker and corpse-carrying fixes only; it does not replace these classes): choose it in the install menu, or use -Modules client-fixes-compat. For the full version, first remove that mod completely with its own uninstaller. If they are from an old Minidoracat patch, remove them with that version''s uninstall.bat.'))
            }
            Fail $EXIT_CONFLICT ($why + (L '請先用那個 MOD 自己的卸載器把它完整移除後再安裝，或保留它、不裝本包。若是舊版 Minidoracat patch，請用舊版的 uninstall.bat 移除。' 'Remove that mod completely with its own uninstaller, then install again; or keep it and do not install this package. If they are from an old Minidoracat patch, remove them with that version''s uninstall.bat.'))
        }
        if ($plan.Tampered.Count -gt 0) {
            Write-Head (L '自家檔案被變造，已中止（沒有任何檔案被更動）' 'Installed files were modified; stopped (no files were changed)')
            foreach ($t in $plan.Tampered) { Write-Bad (L "$t 內容與安裝紀錄不符，不敢自動刪除。" "$t does not match the install record, so it will not be deleted automatically.") }
            Fail $EXIT_TAMPERED (L '請手動確認上述檔案後再重試。' 'Check the files above manually, then try again.')
        }

        $newMb = Get-MemoryChoice $launcher $Interactive
        if ($newMb) {
            $bytes = New-LauncherBytes $launcher (Get-AgentArg $targetIds) $newMb
            $plan.Writes = @(@($plan.Writes | Where-Object { $_.Path -ne $LAUNCHER_REL }) + @(@{ Path = $LAUNCHER_REL; Bytes = $bytes; Sha = (Get-BytesSha256 $bytes) }))
            Write-Info (L "  遊戲記憶體上限：$(Get-HeapMb $launcher.Xmx) → $newMb MB" "  Game memory limit: $(Get-HeapMb $launcher.Xmx) -> $newMb MB")
        }
        Write-Info (L "  寫入 $($plan.Writes.Count) 個檔案、移除 $($plan.Deletes.Count) 個檔案" "  Writing $($plan.Writes.Count) file(s), removing $($plan.Deletes.Count) file(s)")

        # 「不需要變更」必須連 state.json 都已經是最終內容才算數。只比對 class 檔的話，
        # 接管內容剛好相同的舊版包、或紀錄裡的指紋／版本過期，都會被當成完工收工，
        # 留下沒有安裝紀錄的遊戲目錄——之後卸載會把它當成無主舊版 patch 而拒絕處理。
        $newState = New-StateObject $jarSha (Get-Prop $Manifest 'packageVersion' '') $Manifest (New-StateModuleEntries $Manifest $targetIds)
        $statePath = Get-FullTargetPath $GameRoot $STATE_REL
        $curStateJson = ''
        if (Test-Path -LiteralPath $statePath -PathType Leaf) { $curStateJson = [System.IO.File]::ReadAllText($statePath) }
        if ($plan.Writes.Count -eq 0 -and $plan.Deletes.Count -eq 0 -and
            (ConvertTo-Json -InputObject $newState -Depth 12) -eq $curStateJson) {
            Write-Good (L '目前狀態已經是目標狀態，不需要任何變更。' 'Already up to date; nothing to change.')
            return
        }

        if ($Interactive) {
            $ans = Read-Host (L '確定要安裝嗎？輸入 Y 按 Enter 開始（輸入 N 取消）' 'Install now? Type Y and press Enter to start (N to cancel)')
            if ($ans -notmatch '^[Yy]') { Write-Info (L '已取消。' 'Cancelled.'); return }
        }

        Invoke-PatchTransaction -GameRoot $GameRoot -Writes $plan.Writes -Deletes $plan.Deletes -NewState $newState
        Write-Good (L "完成：已安裝 $($targetIds.Count) 個模組。直接啟動遊戲即可（從 Steam 或 ProjectZomboid64.exe 啟動；ProjectZomboid64.bat 不讀啟動設定，不會載入修補）。" "Done: $($targetIds.Count) module(s) installed. You can start the game now (from Steam or ProjectZomboid64.exe; ProjectZomboid64.bat does not read the launch settings and does not load the patches).")
    } finally {
        Exit-GameRootLock $lock
    }
}

# ---------------------------------------------------------------- 動作：uninstall
# 沒有 state.json 不代表目錄是乾淨的：舊版（v3.x 及更早）patch 就是一堆沒有紀錄的 loose class。
# 整組指紋吻合的舊版包交給呼叫端移除；認不出來的殘檔必須明確拒絕並指回舊版 uninstaller，
# 不能回一句「沒東西要卸載」讓使用者以為卸乾淨了。
function Assert-NoUnknownLegacy($manifest, [string]$gameRoot) {
    $hits = @()
    $legacy = @{ Packages = @(); AdoptedPaths = @{}; KnownPaths = @{}; EvidencePaths = @{} }
    if ($manifest) {
        $legacy = Find-LegacyPackages $manifest $gameRoot
        # 只有舊版包自己的檔案還在時才算殘檔；原版 class 路徑上別的 MOD 的檔案（例如 PZ_Optimization）不算
        if (@($legacy.EvidencePaths.Keys | Where-Object { -not $legacy.AdoptedPaths.ContainsKey($_) }).Count -gt 0) {
            foreach ($p in $legacy.KnownPaths.Keys) {
                if ($legacy.AdoptedPaths.ContainsKey($p)) { continue }
                if (Test-Path -LiteralPath (Get-FullTargetPath $gameRoot $p) -PathType Leaf) { $hits += $p }
            }
        }
    }
    # 沒有 manifest（例如不是從安裝包資料夾執行）時，至少看自家 namespace
    $mdcDir = Join-Path ([System.IO.Path]::GetFullPath($gameRoot)) 'zombie\mdc'
    if (Test-Path -LiteralPath $mdcDir -PathType Container) {
        $stray = @(Get-ChildItem -LiteralPath $mdcDir -Filter '*.class' -Force -ErrorAction SilentlyContinue |
            Where-Object { -not $legacy.AdoptedPaths.ContainsKey("zombie/mdc/$($_.Name)") })
        if ($stray.Count -gt 0) {
            $hits += (L 'zombie/mdc/ 底下還有 .class（自家 namespace，但沒有安裝紀錄）' 'zombie/mdc/ still has .class files (our own namespace, but no install record)')
        }
    }
    if ($hits.Count -eq 0) { return $legacy }
    Write-Head (L '偵測到不是這個安裝器裝上去的 Minidoracat 檔案' 'Found Minidoracat files that were not installed by this installer')
    foreach ($h in ($hits | Sort-Object -Unique)) { Write-Bad $h }
    Fail $EXIT_CONFLICT (L '這些檔案沒有 state.json 可對照，也對不上任何已知的舊版包（版本不明或內容被改過），本安裝器不會亂刪。請改用當初那個版本附的 uninstall.bat 移除，或自行確認後手動刪除。' 'These files have no state.json record and do not match any known old package (unknown version or modified content), so this installer will not delete them. Remove them with the uninstall.bat that came with that version, or check and delete them by hand.')
}

function Invoke-Uninstall {
    param($Manifest, [string]$GameRoot, [string[]]$Requested, [bool]$RemoveAll, [bool]$Interactive)
    $launcher = $null

    # 與 install 同一套順序：鎖 → 行程檢查 → 復原 → 才讀 state
    $lock = Enter-GameRootLock $GameRoot
    try {
        Assert-GameNotRunning $GameRoot
        Resume-PendingTransaction $GameRoot
        $launcher = Read-Launcher $GameRoot
        Assert-NoOursElsewhere $launcher

        $state = Read-State $GameRoot
        if (-not $state -or (Get-StateModuleIds $state).Count -eq 0) {
            $legacy = Assert-NoUnknownLegacy $Manifest $GameRoot
            # 安裝紀錄不見了（例如 .mdc-patches 被手動刪掉）但啟動設定還留著本包那一條，或 .mdc-patches 裡的檔案還在：清掉
            $orphanWrites = @()
            if ($launcher.Editable) {
                if ($launcher.Ours.Count -gt 0) {
                    $bytes = New-LauncherBytes $launcher $null
                    if ($bytes) { $orphanWrites += @{ Path = $LAUNCHER_REL; Bytes = $bytes; Sha = (Get-BytesSha256 $bytes) } }
                }
            } elseif (-not $launcher.Missing -and ($null -eq $launcher.Text -or @($PACKAGE_FILES.Values | Where-Object {
                        $launcher.Text.IndexOf([System.IO.Path]::GetFileNameWithoutExtension($_), [System.StringComparison]::OrdinalIgnoreCase) -ge 0 }).Count -gt 0)) {
                # 讀不出來，或讀得出文字、裡面提到本包的 jar 或載入器卻解析不了：不能確定啟動參數清掉了沒，不回報「沒有東西需要卸載」
                Fail $EXIT_CONFLICT $launcher.Problem
            }
            $orphanDeletes = @()
            $orphanTampered = @()
            foreach ($key in $PACKAGE_FILES.Keys) {
                $rel = $PACKAGE_FILES[$key]
                Assert-NoReparsePoint $GameRoot $rel
                $full = Get-FullTargetPath $GameRoot $rel
                if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { continue }
                $curSha = Get-Sha256 $full
                $stateSha = if ($state -and -not (Test-LegacyState $state)) { ([string](Get-Prop (Get-Prop $state $key) 'sha256')).ToLowerInvariant() } else { '' }
                $pkgSha = if ($Manifest) { ([string](Get-Prop (Get-Prop $Manifest $key) 'sha256')).ToLowerInvariant() } else { '' }
                if (($stateSha -and $curSha -eq $stateSha) -or ($pkgSha -and $curSha -eq $pkgSha)) {
                    $orphanDeletes += $rel
                } else {
                    $orphanTampered += $rel
                }
            }
            if ($orphanTampered.Count -gt 0) {
                Write-Head (L '自家檔案被變造，已中止（沒有任何檔案被更動）' 'Installed files were modified; stopped (no files were changed)')
                foreach ($t in $orphanTampered) {
                    Write-Bad (L "$t 的內容和安裝紀錄、這個安裝包都不同，不會自動刪除。請手動確認並刪除，之後再執行一次「全部移除」拿掉 ProjectZomboid64.json 的啟動參數。" "$t matches neither the install record nor this package, so it will not be deleted automatically. Check it and delete it by hand, then run \"Remove everything\" again to take the launch option out of ProjectZomboid64.json.")
                }
                Fail $EXIT_TAMPERED (L '請手動確認上述檔案後再重試。' 'Check the files above manually, then try again.')
            }
            $stateDirPath = Join-Path $GameRoot $STATE_DIRNAME
            $hasStateDir = Test-Path -LiteralPath $stateDirPath -PathType Container
            if ($legacy.Packages.Count -eq 0) {
                if ($orphanWrites.Count -eq 0 -and $orphanDeletes.Count -eq 0 -and $null -eq $state -and -not $hasStateDir) {
                    Write-Info (L '目前沒有偵測到本安裝器管理的模組，沒有東西需要卸載。' 'No modules managed by this installer were found; nothing to remove.')
                    return
                }
                # 沒有模組可挑，只能整條拿掉：比照舊版包，非互動要明示 -All（先檢查再印計畫）
                if (-not $RemoveAll -and -not $Interactive) {
                    Fail $EXIT_USAGE (L '沒有安裝紀錄，但還留著本包的啟動參數或檔案；只能整個拿掉：請用 -All。' 'There is no install record, but this package''s launch option or files are still present. It can only be removed as a whole. Use -All.')
                }
                Write-Head (L '卸載計畫' 'Removal plan')
                Write-Info (L "  遊戲目錄：$GameRoot" "  Game folder: $GameRoot")
                if ($orphanWrites.Count -gt 0) {
                    Write-Info (L '  沒有安裝紀錄，但 ProjectZomboid64.json 還留著本包的啟動參數：拿掉它' '  There is no install record, but ProjectZomboid64.json still has this package''s launch option: removing it')
                }
                if ($orphanDeletes.Count -gt 0 -or $hasStateDir) {
                    Write-Info (L "  清除 $STATE_DIRNAME 裡本包的殘留檔案（$($orphanDeletes.Count) 個）" "  Removing remaining package files in $STATE_DIRNAME ($($orphanDeletes.Count) file(s))")
                }
                if ($Interactive) {
                    $ans = Read-Host (L '確定要移除嗎？輸入 Y 按 Enter 開始（輸入 N 取消）' 'Remove now? Type Y and press Enter to start (N to cancel)')
                    if ($ans -notmatch '^[Yy]') { Write-Info (L '已取消。' 'Cancelled.'); return }
                }
                Invoke-PatchTransaction -GameRoot $GameRoot -Writes $orphanWrites -Deletes $orphanDeletes -NewState $null
                if (Test-Path -LiteralPath $stateDirPath -PathType Container) {
                    Write-Warn2 (L "$STATE_DIRNAME 裡還有不是本包的檔案，資料夾保留：$stateDirPath" "$STATE_DIRNAME still has files that are not from this package; the folder is kept: $stateDirPath")
                }
                Write-Good (L '完成：已全部移除，遊戲回到原版狀態。' 'Done: everything was removed; the game is back to vanilla.')
                Write-MemoryKeptNote $launcher
                return
            }
            # loose class 刪了就生效；啟動設定只在還留著本包那一條時一起拿掉
            # 舊版包沒有模組可挑，只能整組移除
            if (-not $RemoveAll -and -not $Interactive) {
                Fail $EXIT_USAGE (L '偵測到舊版包，只能整組移除：請用 -All。' 'An old package was found; it can only be removed as a whole. Use -All.')
            }
            $deletes = @(@($legacy.AdoptedPaths.Keys) + @($orphanDeletes) | Sort-Object -Unique)
            foreach ($p in $deletes) { Assert-NoReparsePoint $GameRoot $p }
            Write-Head (L '卸載計畫' 'Removal plan')
            Write-Info (L "  遊戲目錄：$GameRoot" "  Game folder: $GameRoot")
            Write-Info ((L '  移除舊版包：' '  Removing old package: ') + (($legacy.Packages | ForEach-Object { Get-Prop $_ 'id' }) -join (L '、' ', ')))
            Write-Info (L "  刪除 $($deletes.Count) 個檔案" "  Deleting $($deletes.Count) file(s)")
            if ($Interactive) {
                $ans = Read-Host (L '確定要移除嗎？輸入 Y 按 Enter 開始（輸入 N 取消）' 'Remove now? Type Y and press Enter to start (N to cancel)')
                if ($ans -notmatch '^[Yy]') { Write-Info (L '已取消。' 'Cancelled.'); return }
            }
            Invoke-PatchTransaction -GameRoot $GameRoot -Writes $orphanWrites -Deletes $deletes -NewState $null
            if (Test-Path -LiteralPath $stateDirPath -PathType Container) {
                Write-Warn2 (L "$STATE_DIRNAME 裡還有不是本包的檔案，資料夾保留：$stateDirPath" "$STATE_DIRNAME still has files that are not from this package; the folder is kept: $stateDirPath")
            }
            Write-Good (L '完成：已移除舊版包，遊戲回到原版狀態。' 'Done: the old package was removed; the game is back to vanilla.')
            Write-MemoryKeptNote $launcher
            return
        }

        $installed = @(Get-StateModuleIds $state)
        $legacyState = Test-LegacyState $state
        if ($legacyState -and -not $RemoveAll) {
            # 0.2.x 的 loose class 在 42.22 留下任何一部分都會讓遊戲壞掉，只能整組移除
            if (-not $Interactive) {
                Fail $EXIT_USAGE (L '偵測到舊版（0.2.x）loose class 安裝，只能整組移除：請用 -All。' 'An old (0.2.x) loose-class install was found; it can only be removed as a whole. Use -All.')
            }
            Write-Warn2 (L '偵測到舊版（0.2.x）loose class 安裝，只能整組移除。' 'An old (0.2.x) loose-class install was found; it can only be removed as a whole.')
            $RemoveAll = $true
        }
        if ($RemoveAll) {
            $Requested = @($installed)
        } elseif (@($Requested).Count -eq 0) {
            Fail $EXIT_USAGE (L '沒有指定要卸載的模組。請用 -Modules id[,id...] 或 -All。' 'No modules to remove were given. Use -Modules id[,id...] or -All.')
        } else {
            $unknown = @($Requested | Where-Object { $installed -notcontains $_ })
            if ($unknown.Count -eq @($Requested).Count) {
                Fail $EXIT_USAGE (L "指定的模組都沒有安裝：$($unknown -join ', ')（已安裝：$($installed -join ', ')）" "None of the given modules are installed: $($unknown -join ', ') (installed: $($installed -join ', '))")
            }
            foreach ($u in $unknown) { Write-Warn2 (L "模組 $u 未安裝，略過。" "Module $u is not installed; skipped.") }
        }

        $keep = New-Object System.Collections.Generic.List[string]
        foreach ($id in $installed) { if ($Requested -notcontains $id) { [void]$keep.Add($id) } }

        # 仍被保留模組需要的依賴一律留下（例如 core）
        $stateModules = @{}
        foreach ($m in (ConvertTo-Array (Get-Prop $state 'modules'))) { $stateModules[(Get-Prop $m 'id')] = $m }
        $retained = @()
        $changed = $true
        while ($changed) {
            $changed = $false
            foreach ($id in @($keep)) {
                foreach ($req in (ConvertTo-Array (Get-Prop $stateModules[$id] 'requires'))) {
                    if ($installed -contains $req -and -not $keep.Contains($req)) {
                        [void]$keep.Add($req); $retained += $req; $changed = $true
                    }
                }
            }
        }
        # state.json 不一定記 requires（契約只要求 id/name/version/files），
        # 對已知的固定 module id 補上依賴關係，避免拔掉 core 讓其它模組變成半殘。
        if ($keep.Count -gt 0 -and -not $keep.Contains('core') -and $installed -contains 'core') {
            $needsCore = @($keep | Where-Object { $_ -ne 'core' })
            if ($needsCore.Count -gt 0) {
                [void]$keep.Add('core'); $retained += 'core'
            }
        }
        foreach ($r in ($retained | Sort-Object -Unique)) {
            Write-Warn2 (L "模組 $r 仍被其它保留的模組需要，因此保留不移除。" "Module $r is still needed by other modules being kept, so it stays installed.")
        }

        $writes = @()
        $deletes = @()
        $tampered = @()
        if ($legacyState) {
            $lr = Get-LooseDeletes $GameRoot (Get-StateLooseFiles $state)
            $deletes = @($lr.Deletes)
            $tampered = @($lr.Tampered)
        } else {
            # 啟動設定：全部移除就拿掉自己那一條；保留部分模組時只在那一條還在時改成剩下的模組（被 Steam 換回原版就不再補回）
            if ($launcher.Editable) {
                $arg = $null
                if ($keep.Count -gt 0 -and $launcher.Ours.Count -gt 0) { $arg = Get-AgentArg @($installed | Where-Object { $keep.Contains($_) }) }
                if ($keep.Count -eq 0 -or $launcher.Ours.Count -gt 0) {
                    $bytes = New-LauncherBytes $launcher $arg
                    if ($bytes) { $writes += @{ Path = $LAUNCHER_REL; Bytes = $bytes; Sha = (Get-BytesSha256 $bytes) } }
                }
            } elseif (-not $launcher.Missing) {
                # 讀不懂就不能確定它有沒有指著 agent jar；刪了 jar 而設定還指著它，JVM 會起不來
                Fail $EXIT_CONFLICT $launcher.Problem
            }
            if ($keep.Count -eq 0) {
                foreach ($key in $PACKAGE_FILES.Keys) {
                    $rel = $PACKAGE_FILES[$key]
                    Assert-NoReparsePoint $GameRoot $rel
                    $full = Get-FullTargetPath $GameRoot $rel
                    if (Test-Path -LiteralPath $full -PathType Leaf) {
                        if ((Get-Sha256 $full) -ne ([string](Get-Prop (Get-Prop $state $key) 'sha256')).ToLowerInvariant()) { $tampered += $rel }
                        else { $deletes += $rel }
                    }
                }
            }
        }

        $sep = L '、' ', '
        Write-Head (L '卸載計畫' 'Removal plan')
        Write-Info (L "  遊戲目錄：$GameRoot" "  Game folder: $GameRoot")
        $removing = @($installed | Where-Object { -not $keep.Contains($_) })
        Write-Info ((L '  移除模組：' '  Removing modules: ') + (($removing | ForEach-Object { "$($_)" }) -join $sep))
        if ($keep.Count -gt 0) { Write-Info ((L '  保留模組：' '  Keeping modules: ') + ($keep -join $sep)) }
        Write-Info (L "  刪除 $($deletes.Count) 個檔案$(if ($writes.Count -gt 0) { '，改寫 ProjectZomboid64.json 的本包啟動參數' })" "  Deleting $($deletes.Count) file(s)$(if ($writes.Count -gt 0) { ', updating this package''s launch option in ProjectZomboid64.json' })")

        if ($tampered.Count -gt 0) {
            Write-Head (L '自家檔案被變造，已中止（沒有任何檔案被更動）' 'Installed files were modified; stopped (no files were changed)')
            foreach ($t in $tampered) { Write-Bad (L "$t 內容與安裝紀錄不符，不刪除。" "$t does not match the install record; not deleted.") }
            Fail $EXIT_TAMPERED (L '請確認上述檔案是否為你自行替換的版本；確認可刪除後再手動移除，或重新安裝一次讓紀錄同步。' 'Check whether the files above are versions you replaced yourself. Delete them by hand once you are sure, or install again to bring the record back in sync.')
        }

        if ($Interactive) {
            $ans = Read-Host (L '確定要移除嗎？輸入 Y 按 Enter 開始（輸入 N 取消）' 'Remove now? Type Y and press Enter to start (N to cancel)')
            if ($ans -notmatch '^[Yy]') { Write-Info (L '已取消。' 'Cancelled.'); return }
        }

        $newState = $null
        if ($keep.Count -gt 0) {
            $entries = @()
            foreach ($id in $installed) {
                if ($keep.Contains($id)) { $entries += $stateModules[$id] }
            }
            $newState = New-StateObject (Get-Prop $state 'jarSha256' '') (Get-Prop $state 'packageVersion' '') $state $entries
        }
        Invoke-PatchTransaction -GameRoot $GameRoot -Writes $writes -Deletes $deletes -NewState $newState
        if ($keep.Count -gt 0) {
            Write-Good (L "完成：已移除 $($removing.Count) 個模組，保留 $($keep.Count) 個。" "Done: removed $($removing.Count) module(s), kept $($keep.Count).")
        } else {
            Write-Good (L '完成：已移除所有 Minidoracat 模組，遊戲回到原版狀態。' 'Done: all Minidoracat modules removed; the game is back to vanilla.')
            Write-MemoryKeptNote $launcher
        }
    } finally {
        Exit-GameRootLock $lock
    }
}

# ---------------------------------------------------------------- 動作：status
function Invoke-Status {
    param($Manifest, [string]$GameRoot)

    Write-Head (L 'Minidoracat client patch 狀態' 'Minidoracat client patch status')
    Write-Info (L "  遊戲目錄：$GameRoot" "  Game folder: $GameRoot")
    if (Test-PendingTransaction $GameRoot) {
        # status 是唯讀的：只報告，不復原（復原要動檔案，得先確認遊戲已關閉）
        Write-Warn2 (L '偵測到未完成的安裝／卸載交易。status 不會修改任何檔案；請關閉遊戲後執行安裝、卸載或調整記憶體，屆時會自動先復原。' 'An unfinished install/uninstall was detected. Status does not change any files; close the game and run install, uninstall or the memory change, which will restore it automatically first.')
    }
    $launcher = Read-Launcher $GameRoot
    if ($launcher.Problem) { Write-Warn2 $launcher.Problem }

    $jarPath = Join-Path $GameRoot 'projectzomboid.jar'
    $jarSha = $null
    if (Test-Path -LiteralPath $jarPath -PathType Leaf) {
        $jarSha = Get-Sha256 $jarPath
        Write-Info (L "  遊戲 jar SHA256：$jarSha" "  Game jar SHA256: $jarSha")
    } else {
        Write-Warn2 (L '找不到 projectzomboid.jar。' 'projectzomboid.jar not found.')
    }
    if ($launcher.Editable) {
        $mem = if ($launcher.Xmx) { "$(Get-HeapMb $launcher.Xmx) MB" } else { L '無法判斷' 'unknown' }
        Write-Info (L "  遊戲記憶體上限：$mem" "  Game memory limit: $mem")
    }

    $state = Read-State $GameRoot
    $ids = @(Get-StateModuleIds $state)
    if (@($launcher.OursElsewhere).Count -gt 0) {
        Write-Warn2 ((L 'ProjectZomboid64.json 的其他區段也有本包的啟動參數，這個安裝器不會動那裡；請手動刪掉：' 'ProjectZomboid64.json has this package''s launch option in another section, which this installer does not edit; delete it by hand: ') + (@($launcher.OursElsewhere) -join ' '))
    }
    if ($ids.Count -eq 0) {
        Write-Info (L '  安裝狀態：未安裝任何模組' '  Install status: no modules installed')
        if (@($launcher.Ours).Count -gt 0) {
            Write-Warn2 ((L 'ProjectZomboid64.json 還留著本包的啟動參數，但沒有安裝紀錄：遊戲可能開不起來，請重新安裝或執行「全部移除」。' 'ProjectZomboid64.json still has this package''s launch option, but there is no install record: the game may not start; install again or run "Remove everything". ') + (@($launcher.Ours) -join ' '))
        }
    } elseif (Test-LegacyState $state) {
        Write-Info (L "  安裝包版本：$(Get-Prop $state 'packageVersion' '(未標示)')（舊版 loose class 安裝）" "  Package version: $(Get-Prop $state 'packageVersion' '(not specified)') (old loose-class install)")
        foreach ($m in (ConvertTo-Array (Get-Prop $state 'modules'))) { Write-Info "    [$(L '舊版' 'Old')] $(Get-ModuleName $m (Get-Prop $m 'id') $Manifest) ($(Get-Prop $m 'id')) $(Get-Prop $m 'version' '')" }
        Write-Warn2 (L '這是 0.2.x 的舊版安裝（class 檔直接放在遊戲資料夾）。42.22 起遊戲 jar 有簽章，這些檔案會讓遊戲丟 SecurityException 而無法遊玩：請用新版安裝包重新安裝（會自動移除舊檔），或全部移除。' 'This is an old 0.2.x install (class files placed directly in the game folder). Since 42.22 the game jar is signed and these files make the game throw a SecurityException, so it cannot be played: install again with a new package (the old files are removed automatically), or remove everything.')
    } else {
        Write-Info (L "  安裝包版本：$(Get-Prop $state 'packageVersion' '(未標示)')" "  Package version: $(Get-Prop $state 'packageVersion' '(not specified)')")
        $filesOk = $true
        foreach ($key in $PACKAGE_FILES.Keys) {
            $full = Get-FullTargetPath $GameRoot $PACKAGE_FILES[$key]
            if (-not (Test-Path -LiteralPath $full -PathType Leaf) -or
                (Get-Sha256 $full) -ne ([string](Get-Prop (Get-Prop $state $key) 'sha256')).ToLowerInvariant()) { $filesOk = $false }
        }
        $jarOk = -not $jarSha -or ([string](Get-Prop $state 'jarSha256')).ToLowerInvariant() -eq $jarSha
        $expected = Get-AgentArg $ids
        $argOk = @($launcher.Ours).Count -eq 1 -and @($launcher.Ours)[0] -ceq $expected
        $mark = if ($filesOk -and $jarOk -and $argOk) { L '正常' 'OK' } elseif (-not $filesOk) { L '異常（修補檔缺少或被改過）' 'PROBLEM (patch file missing or modified)' } else { L '沒有啟用' 'not active' }
        foreach ($m in (ConvertTo-Array (Get-Prop $state 'modules'))) {
            Write-Info (L "    [已安裝] $(Get-Prop $m 'name' (Get-Prop $m 'id')) ($(Get-Prop $m 'id')) $(Get-Prop $m 'version' '') — $mark" "    [Installed] $(Get-ModuleName $m (Get-Prop $m 'id') $Manifest) ($(Get-Prop $m 'id')) $(Get-Prop $m 'version' '') - $mark")
        }
        if (-not $filesOk) {
            Write-Warn2 (L "$AGENT_REL 或 $LOADER_REL 缺少或內容與安裝紀錄不符。啟動設定還指著它時遊戲會起不來；請重新安裝，或全部移除。" "$AGENT_REL or $LOADER_REL is missing or does not match the install record. While the launch settings still point to it the game will not start; install again, or remove everything.")
        }
        if (-not $jarOk) {
            Write-Warn2 (L '遊戲已經更新（projectzomboid.jar 與安裝時不同）：修補比對到不同的 jar 就不啟用、照原版跑。遊戲更新後要重新安裝對應新版的修補包。' 'The game has been updated (projectzomboid.jar differs from install time): the patches do not switch on for a different jar, so the game runs unpatched. After a game update, install the package for the new version.')
        }
        if (@($launcher.Ours).Count -eq 0 -and $launcher.Editable) {
            Write-Warn2 (L '已安裝但沒有啟用：ProjectZomboid64.json 裡沒有本包的啟動參數（通常是遊戲更新把它換回原版）。遊戲更新後要重新安裝對應新版的修補包；版本沒變的話，重新安裝一次就會補回去。' 'Installed but not active: ProjectZomboid64.json does not have this package''s launch option (usually because a game update put the original file back). After a game update, install the package for the new version; if the version did not change, installing again puts the option back.')
        } elseif (-not $argOk -and $launcher.Editable) {
            Write-Warn2 ((L '啟動參數與安裝紀錄不符，請重新安裝一次。目前：' 'The launch option does not match the install record; install again. Now: ') + (@($launcher.Ours) -join ' '))
        } elseif ($argOk -and $filesOk -and $jarOk) {
            Write-Info (L "  啟用狀態：已啟用（$expected）" "  Active: yes ($expected)")
        }
        if (@($launcher.Ours).Count -gt 0 -and (Get-SmartAppControlState) -eq 1) {
            Write-Warn2 ((Get-AppControlBlockedText) + (L "$(Get-RemoveAllHint)，遊戲才開得起來。" " To make the game start again, $(Get-RemoveAllHint)."))
        }
    }
    $jarPackages = if ($jarSha) { Get-JarPackages $jarPath } else { @{} }
    $loose = Get-StateLooseFiles $state
    Write-ForeignLooseWarning @(Get-LooseClasses $GameRoot $jarPackages | Where-Object {
            $c = $_ -replace '\.class$', ''; $s = $c.LastIndexOf('/')
            -not $loose.ContainsKey($_) -and $s -gt 0 -and $jarPackages.ContainsKey($c.Substring(0, $s)) })
    Write-OtherAgentsNote $launcher.OtherAgents
    $chad = Get-ChadState $GameRoot $launcher
    if ($chad) { Write-Warn2 (Get-ChadText $chad) }

    if ($Manifest) {
        # 0.2.x 的舊版安裝不是這個包裝的，清單裡不標成已安裝
        $installed = if ($state -and -not (Test-LegacyState $state)) { @(Get-StateModuleIds $state) } else { @() }
        $pzopt = @(if ($installed.Count -gt 0) { Get-PzoptOverlaps $GameRoot (Get-PatchedClassSet $Manifest $installed) })
        if ($pzopt.Count -gt 0) {
            $hasFullFix = @($installed | Where-Object { $_ -like 'client-fixes-*' -and $_ -ne 'client-fixes-compat' }).Count -gt 0
            $compatOk = $false
            if ($hasFullFix -and (Get-Module $Manifest 'client-fixes-compat')) {
                $swapped = @($installed | ForEach-Object { if ($_ -like 'client-fixes-*') { 'client-fixes-compat' } else { $_ } })
                if (@(Get-PzoptOverlaps $GameRoot (Get-PatchedClassSet $Manifest $swapped)).Count -eq 0) { $compatOk = $true }
            }
            if ($compatOk) {
                Write-Warn2 (L "PZ_Optimization 也換已安裝的修補要換的 class（例如 $($pzopt[0])）：兩個一起用時本包會整包不啟用或部分換不上。請重新執行安裝器，改裝相容版（只含車輛、地圖標記與搬屍體的修補，可以和它一起用）。" "PZ_Optimization also replaces classes the installed patches replace (for example $($pzopt[0])): with both, this package stays off or is only partly applied. Run the installer again and install the compatible version instead (vehicle, map marker and corpse-carrying fixes only; it works with PZ_Optimization).")
            } else {
                Write-Warn2 (L "PZ_Optimization 也換已安裝的修補要換的 class（例如 $($pzopt[0])）：兩個一起用時本包會整包不啟用或部分換不上。請先移除 PZ_Optimization，或移除衝突的本包模組。" "PZ_Optimization also replaces classes the installed patches replace (for example $($pzopt[0])): with both, this package stays off or is only partly applied. Remove PZ_Optimization first, or remove the conflicting module(s) from this package.")
            }
        }
        Write-Info (L "  安裝包可提供：$(Get-Prop $Manifest 'packageVersion' '(未標示)')（遊戲 $(Get-Prop $Manifest 'gameVersion' '?')）" "  This package offers: $(Get-Prop $Manifest 'packageVersion' '(not specified)') (game $(Get-Prop $Manifest 'gameVersion' '?'))")
        foreach ($m in (ConvertTo-Array (Get-Prop $Manifest 'modules'))) {
            $id = Get-Prop $m 'id'
            $tag = if ($installed -contains $id) { L '已安裝' 'Installed' } else { L '可安裝' 'Available' }
            $grp = Get-Prop $m 'exclusiveGroup'
            $grpTxt = if ($grp) { L "（互斥組 $grp）" " (group $grp, pick one)" } else { '' }
            Write-Info "    [$tag] $(Get-ModuleName $m $id) ($id) $(Get-Prop $m 'version' '')$grpTxt"
        }
        if ($jarSha) {
            if ($jarSha -ne (Get-Prop $Manifest 'jarSha256' '').ToLowerInvariant()) {
                Write-Warn2 (L '目前遊戲版本與這個安裝包不符，無法安裝（請取得對應版本的安裝包）。' 'The current game version does not match this package, so it cannot be installed (get the package for your game version).')
            }
            $legacy = Find-LegacyPackages $Manifest $GameRoot
            foreach ($lp in $legacy.Packages) {
                Write-Info (L "  偵測到舊版包（可自動接管）：$(Get-Prop $lp 'id') -> $((ConvertTo-Array (Get-Prop $lp 'modules')) -join '、')" "  Old package found (can be taken over automatically): $(Get-Prop $lp 'id') -> $((ConvertTo-Array (Get-Prop $lp 'modules')) -join ', ')")
            }
        }
    } else {
        Write-Info (L '  （這次執行沒有找到 manifest.json，只顯示已安裝狀態；安裝請從解壓後的安裝包資料夾執行。）' '  (No manifest.json found this time, so only the installed state is shown. To install, run this from the extracted package folder.)')
    }
}

# ---------------------------------------------------------------- 動作：調整遊戲記憶體上限（主選單 [5]）
# 主選單那行括號裡的字；讀不到或認不得都只說無法判斷（主選單不因此失敗）
function Get-MemoryLabel([string]$gameRoot, [int]$ramGb) {
    $cur = $null
    try {
        $l = Read-Launcher $gameRoot
        if ($l.Editable -and $l.Xmx) { $cur = Get-HeapMb $l.Xmx }
    } catch { $script:FailCode = $null }
    if ($null -eq $cur) { return (L '目前：無法判斷' 'now: unknown') }
    $rec = Get-RecommendedMb $ramGb
    if ($rec) { return (L "目前 $cur MB，建議 $rec MB" "now $cur MB, recommended $rec MB") }
    return (L "目前 $cur MB" "now $cur MB")
}

# 只改頂層 -Xmx：不需要安裝包或安裝紀錄，沒裝修補也能改；單檔原子替換只有新舊兩態，不經交易（交易一定會寫 state.json）
function Invoke-Memory {
    param([string]$GameRoot, [int]$RamGb)
    $lock = Enter-GameRootLock $GameRoot
    try {
        Assert-GameNotRunning $GameRoot
        # 未完成交易的 journal 記著 json 的前後 SHA；不先復原就改，之後就復原不了
        Resume-PendingTransaction $GameRoot
        $launcher = Read-Launcher $GameRoot
        if (-not $launcher.Editable) { Fail $EXIT_CONFLICT ((L '沒辦法調整記憶體上限：' 'Cannot change the memory limit: ') + $launcher.Problem) }
        if (-not $launcher.Xmx) {
            Fail $EXIT_CONFLICT (L 'ProjectZomboid64.json 找不到可以調整的記憶體上限（頂層 vmArgs 要剛好一條 -Xmx，格式像 -Xmx3072m，windows 區段沒有別的 -Xmx）。要回到原版的 3072 MB，用 Steam 驗證遊戲檔案的完整性。' 'ProjectZomboid64.json has no memory limit this installer can change (exactly one -Xmx in the top-level vmArgs, like -Xmx3072m, and none in the windows section). To go back to the game''s 3072 MB, verify the game files with Steam.')
        }
        $cur = Get-HeapMb $launcher.Xmx
        $rec = Get-RecommendedMb $RamGb
        Write-Head (L '調整遊戲記憶體上限' 'Change the game memory limit')
        Write-Info (L "  目前最多用 $cur MB（ProjectZomboid64.json 的 $($launcher.Xmx)）。" "  The game can use at most $cur MB now ($($launcher.Xmx) in ProjectZomboid64.json).")
        if ($rec) { Write-Info (L "  這台電腦約有 $RamGb GB 記憶體，建議 $rec MB。" "  This PC has about $RamGb GB RAM; $rec MB is recommended.") }
        elseif ($RamGb -gt 0) { Write-Info (L "  這台電腦約有 $RamGb GB 記憶體，沒有建議調高的值。" "  This PC has about $RamGb GB RAM; raising the limit is not recommended.") }
        Write-Info (L "  這是遊戲本身的設定：移除修補不會改回；Steam 更新或驗證遊戲檔案後會回到 $VANILLA_MEMORY_MB MB。" "  It is the game's own setting: removing the patches does not change it back; a Steam update or file verification resets it to $VANILLA_MEMORY_MB MB.")
        # 2026-10-20 實測：PZ_Optimization 啟動時會自己改寫這個 json 的 -Xmx（gcHeap=auto）
        $hasPzoptAgent = @($launcher.OtherAgents | Where-Object { $_ -match 'pzopt-agent\.jar' }).Count -gt 0 -or
            (Test-Path -LiteralPath (Join-Path $GameRoot 'pzopt\agent\pzopt-agent.jar') -PathType Leaf)
        if ($launcher.Pzopt -or $hasPzoptAgent -or @($launcher.VmArgs | Where-Object { $_ -like '-Dpzopt.*' }).Count -gt 0) {
            Write-Warn2 (L '偵測到 PZ_Optimization：它會在遊戲啟動時自己調整這個值，這裡改的可能被它改回去；請改用它自己的記憶體設定。' 'PZ_Optimization was detected: it adjusts this value itself when the game starts, so a change made here may be undone; use its own memory setting instead.')
        }
        $opts = @('0')
        if ($rec) { Write-Info (L "  [1] 改成建議值 $rec MB" "  [1] Use the recommended $rec MB"); $opts += '1' }
        Write-Info (L '  [2] 自訂' '  [2] Enter a custom value')
        Write-Info (L "  [3] 恢復預設 $VANILLA_MEMORY_MB MB" "  [3] Restore the default $VANILLA_MEMORY_MB MB")
        Write-Info (L '  [0] 返回' '  [0] Back')
        $opts += '2', '3'
        $c = Read-Choice (L '請輸入數字後按 Enter' 'Type a number and press Enter') $opts
        if ($c -eq '0') { return }
        $mb = if ($c -eq '1') { $rec } else { $VANILLA_MEMORY_MB }
        if ($c -eq '2') {
            Write-Info (L "  輸入 MB 數：$VANILLA_MEMORY_MB 以上的整數，例如 8192（8 GB）。直接按 Enter 取消。" "  Enter a whole number of MB, at least $VANILLA_MEMORY_MB, for example 8192 (8 GB). Press Enter alone to cancel.")
            while ($true) {
                $ans = Read-Host 'MB'
                if ($null -eq $ans -or $ans.Trim() -eq '') { Write-Info (L '已取消。' 'Cancelled.'); return }
                $ans = $ans.Trim()
                if ($ans -notmatch '^[0-9]{1,7}$' -or [int]$ans -lt $VANILLA_MEMORY_MB) {
                    $why = L "請輸入 $VANILLA_MEMORY_MB 以上的整數（單位是 MB，不要加 g 或 m）。" "Enter a whole number of MB, at least $VANILLA_MEMORY_MB (no g or m)."
                } elseif ($RamGb -gt 0 -and [int]$ans -gt $RamGb * 1024) {
                    $why = L "這台電腦只有約 $RamGb GB 記憶體（$($RamGb * 1024) MB），上限不能比它大。" "This PC has only about $RamGb GB of RAM ($($RamGb * 1024) MB); the limit cannot be larger than that."
                } else { $why = Get-MemoryBlocker $launcher ([int]$ans) }
                if (-not $why) { $mb = [int]$ans; break }
                Write-Bad $why
            }
        } else {
            $why = Get-MemoryBlocker $launcher $mb
            if ($why) { Fail $EXIT_CONFLICT $why }
        }
        if ($mb -eq $cur) { Write-Good (L "目前已經是 $cur MB，不需要變更。" "It is already $cur MB; nothing to change."); return }
        Write-Info (L "  遊戲記憶體上限：$cur → $mb MB" "  Game memory limit: $cur -> $mb MB")
        # shortcut: 「過半」是經驗值（建議值表最高是 RAM 的 37.5%），沒實測；有玩家回報再調
        if ($c -eq '2' -and $RamGb -gt 0 -and $mb -gt $RamGb * 512) {
            Write-Warn2 (L "$mb MB 超過這台電腦記憶體（約 $RamGb GB）的一半。遊戲的貼圖和其他程式也要用記憶體，設太高整台電腦會變慢。" "$mb MB is more than half of this PC's RAM (about $RamGb GB). The game's textures and other programs need memory too; setting it too high slows the whole PC down.")
        }
        $ans = Read-Host (L '確定要修改嗎？輸入 Y 按 Enter 開始（輸入 N 取消）' 'Change it now? Type Y and press Enter to start (N to cancel)')
        if ($ans -notmatch '^[Yy]') { Write-Info (L '已取消。' 'Cancelled.'); return }
        $bytes = New-LauncherBytes $launcher $null $mb -KeepOurs
        $jsonPath = Get-FullTargetPath $GameRoot $LAUNCHER_REL
        try { Publish-File -path $jsonPath -bytes $bytes -ExpectedSha (Get-BytesSha256 $bytes) }
        catch {
            if (-not (Test-Path -LiteralPath $jsonPath -PathType Leaf)) {
                Fail $EXIT_INTERNAL ((L 'ProjectZomboid64.json 不見了，請用 Steam 驗證遊戲檔案的完整性：' 'ProjectZomboid64.json is gone; verify the game files with Steam: ') + $_.Exception.Message)
            }
            Fail $EXIT_INTERNAL ((L '寫不進 ProjectZomboid64.json，沒有變更任何檔案：' 'Could not write ProjectZomboid64.json; nothing was changed: ') + $_.Exception.Message)
        }
        Write-Good (L "完成：遊戲記憶體上限已改成 $mb MB，下次啟動遊戲生效。" "Done: the game memory limit is now $mb MB. It takes effect the next time the game starts.")
    } finally {
        Exit-GameRootLock $lock
    }
}

# ---------------------------------------------------------------- 互動選單
function Read-Choice([string]$prompt, [string[]]$valid, [string]$default = '') {
    while ($true) {
        $ans = (Read-Host $prompt).Trim()
        if ($ans -eq '' -and $default) { return $default }
        if ($valid -contains $ans) { return $ans }
        Write-Bad (L "請輸入：$($valid -join ' / ')" "Please enter: $($valid -join ' / ')")
    }
}

function Select-InstallModules($Manifest, [string]$PackageDir, [string]$GameRoot) {
    # 啟動設定有 Chad Optimizer 時先擋，不讓玩家答完兩題才被拒（權威檢查在 Invoke-Install 的鎖內；這裡讀不到就交給它）
    $l = $null
    try { $l = Read-Launcher $GameRoot } catch { $script:FailCode = $null }
    $chad = if ($l) { Get-ChadState $GameRoot $l }
    if ($chad -and $chad.Level -eq 'active') { Fail $EXIT_CONFLICT (Get-ChadText $chad -Install) }
    $ids = @((ConvertTo-Array (Get-Prop $Manifest 'modules')) | ForEach-Object { Get-Prop $_ 'id' })
    $hasProfiler = $ids -contains 'profiler'
    $variants = @($ids | Where-Object { $_ -like 'client-fixes-*' })

    Write-Head (L '要安裝什麼？' 'What do you want to install?')
    $opts = @('0')
    if ($variants.Count -gt 0) { Write-Info (L '  [1] 客戶端修復：隱形、自建房斷線、開車瞬移等（一般玩家選這個）' '  [1] Client fixes: invisible entities, player-built room disconnects, vehicle teleports and more (choose this)'); $opts += '1' }
    if ($hasProfiler) { Write-Info (L '  [2] 開發者工具 DevProfiler（一般玩家不用裝）' '  [2] DevProfiler developer tool (not needed for players)'); $opts += '2' }
    if ($hasProfiler -and $variants.Count -gt 0) { Write-Info (L '  [3] 兩個都裝（開發者用）' '  [3] Both (developers)'); $opts += '3' }
    Write-Info (L '  [0] 返回' '  [0] Back')
    $c = Read-Choice (L '請輸入數字後按 Enter' 'Type a number and press Enter') $opts
    if ($c -eq '0') { return @() }

    $picked = @()
    if ($c -eq '2' -or $c -eq '3') { $picked += 'profiler' }
    if ($c -eq '1' -or $c -eq '3') {
        $ramGb = Get-RamGb
        Write-Head (L '要用哪個版本？' 'Which version?')
        $vopts = @()
        $recommend = ''
        $compatPick = ''
        $i = 0
        foreach ($v in $variants) {
            $i++
            $text = if ($v -eq 'client-fixes-standard') { L '標準版（電腦記憶體 32GB 以上）' 'Standard (32 GB RAM or more)' } elseif ($v -eq 'client-fixes-lowmem') { L '省記憶體版（電腦記憶體 32GB 以下）' 'Low-memory (less than 32 GB RAM)' } elseif ($v -eq 'client-fixes-compat') { L '相容版：只含車輛、地圖標記與搬屍體的修補（遊戲資料夾裡已有其他 MOD 替換的遊戲 class 時選這個，例如 PZ_Optimization）' 'Compatible: vehicle, map marker and corpse-carrying fixes only (choose this if another mod, such as PZ_Optimization, already replaces game classes in the game folder)' } else { Get-ModuleLabel $Manifest $v }
            Write-Info "  [$i] $text"
            $vopts += "$i"
            if ($v -eq 'client-fixes-compat') { $compatPick = "$i" }
            if (($ramGb -ge 32 -and $v -eq 'client-fixes-standard') -or ($ramGb -gt 0 -and $ramGb -lt 32 -and $v -eq 'client-fixes-lowmem')) { $recommend = "$i" }
        }
        # 記憶體推薦的完整版（不知道記憶體就是省記憶體版）會撞到別的 MOD、相容版卻裝得上時，改推相容版
        $blocked = @()
        if ($compatPick) {
            $full = if ($recommend) { $variants[[int]$recommend - 1] } else { 'client-fixes-lowmem' }
            $blocked = @(Get-CompatAdvice $Manifest $PackageDir $GameRoot (@($picked) + $full))
        }
        if ($blocked.Count -gt 0) {
            $recommend = $compatPick
            Write-Info (L "  遊戲資料夾裡已有其他 MOD 替換的遊戲 class（$($blocked.Count) 個，例如 $($blocked[0].Path)），完整版裝不上；建議選 [$recommend] 相容版，直接按 Enter 就會選它。" "  Another mod already replaces $($blocked.Count) game class file(s) the full version needs (for example $($blocked[0].Path)); option [$recommend], the compatible version, is recommended - just press Enter.")
        } elseif ($recommend) {
            Write-Info (L "  你的電腦記憶體約 $ramGb GB，建議選 [$recommend]，直接按 Enter 就會選它。" "  Your PC has about $ramGb GB RAM; option [$recommend] is recommended - just press Enter.")
        } else {
            Write-Info (L '  不知道記憶體多大就選省記憶體版。' '  If unsure about your RAM, choose low-memory.')
        }
        $vc = Read-Choice (L '請輸入數字後按 Enter' 'Type a number and press Enter') $vopts $recommend
        $picked += $variants[[int]$vc - 1]
    }
    return $picked
}

function Select-UninstallModules([string[]]$installed) {
    Write-Head (L '要移除哪些修補？' 'Which patches do you want to remove?')
    $names = @{ 'core' = (L '核心元件' 'Core components'); 'client-fixes-standard' = (L '客戶端修復（標準版）' 'Client fixes (standard)'); 'client-fixes-lowmem' = (L '客戶端修復（省記憶體版）' 'Client fixes (low-memory)'); 'client-fixes-compat' = (L '客戶端修復（相容版）' 'Client fixes (compatible)'); 'profiler' = (L '開發者工具 DevProfiler' 'DevProfiler developer tool') }
    $i = 0
    foreach ($id in $installed) { $i++; $label = if ($names.ContainsKey($id)) { $names[$id] } else { $id }; Write-Info "  [$i] $label" }
    Write-Info (L '  [A] 全部移除' '  [A] Remove everything')
    Write-Info (L '  [0] 返回' '  [0] Back')
    while ($true) {
        $ans = (Read-Host (L '請輸入 A 或編號後按 Enter' 'Type A or a number and press Enter')).Trim()
        if ($ans -eq '0') { return @() }
        if ($ans -match '^[Aa]$') { return @($installed) }
        $picked = @()
        $ok = $true
        foreach ($tok in ($ans -split ',')) {
            $t = $tok.Trim()
            if ($t -notmatch '^[0-9]{1,9}$' -or [int]$t -lt 1 -or [int]$t -gt $installed.Count) { $ok = $false; break }
            $picked += $installed[[int]$t - 1]
        }
        if ($ok -and $picked.Count -gt 0) { return @($picked | Sort-Object -Unique) }
        Write-Bad (L '輸入格式不對，請重新輸入。' 'Invalid input, please try again.')
    }
}

function Invoke-Menu {
    param($Manifest, [string]$PackageDir, [string]$GameRoot)
    $ramGb = Get-RamGb   # CIM 查一次就好
    while ($true) {
        Write-Head (L 'Minidoracat Project Zomboid 客戶端模組管理' 'Minidoracat Project Zomboid client patch manager')
        Write-Info (L "  遊戲目錄：$GameRoot" "  Game folder: $GameRoot")
        if (Test-PendingTransaction $GameRoot) {
            # 光是開選單不會動任何檔案；復原一律等到真的要安裝／卸載／調整記憶體時才做
            Write-Warn2 (L '偵測到未完成的安裝／卸載交易，執行安裝、卸載或調整記憶體時會先自動復原（請先關閉遊戲）。' 'An unfinished install/uninstall was detected; it will be restored automatically the next time you install, remove or change the memory limit (close the game first).')
        }
        Write-Info (L '  [1] 安裝或更新修補' '  [1] Install or update patches')
        Write-Info (L '  [2] 移除部分修補' '  [2] Remove some patches')
        Write-Info (L '  [3] 全部移除' '  [3] Remove everything')
        Write-Info (L '  [4] 查看目前安裝狀態' '  [4] Show installation status')
        $memLabel = Get-MemoryLabel $GameRoot $ramGb
        Write-Info (L "  [5] 調整遊戲記憶體上限（$memLabel）" "  [5] Change the game memory limit ($memLabel)")
        Write-Info (L '  [L] English' '  [L] 中文')
        Write-Info (L '  [0] 離開' '  [0] Exit')
        $c = Read-Choice (L '請輸入數字後按 Enter' 'Type a number and press Enter') @('0', '1', '2', '3', '4', '5', 'L')
        if ($c -eq 'L') {
            # 切換語言後直接重畫選單，不需要「按 Enter 回到主選單」
            $script:Lang = if ($script:Lang -eq 'en') { 'zh' } else { 'en' }
            continue
        }
        try {
            switch ($c) {
                '1' {
                    if (-not $Manifest) {
                        Write-Bad (L '找不到 manifest.json——安裝必須從解壓後的安裝包資料夾執行 Install-Patches.bat。' 'manifest.json not found. To install, run Install-Patches.bat from the extracted package folder.')
                        break
                    }
                    $picked = Select-InstallModules $Manifest $PackageDir $GameRoot
                    if ($picked.Count -eq 0) { break }
                    Invoke-Install -Manifest $Manifest -PackageDir $PackageDir -GameRoot $GameRoot -Requested $picked -RequestAll $false -Interactive $true
                }
                '2' {
                    Invoke-Recover $GameRoot
                    $st = Read-State $GameRoot
                    $ids = @(Get-StateModuleIds $st)
                    if ($ids.Count -eq 0) {
                        Invoke-Uninstall -Manifest $Manifest -GameRoot $GameRoot -Requested @() -RemoveAll $false -Interactive $true
                        break
                    }
                    $picked = Select-UninstallModules $ids
                    if ($picked.Count -eq 0) { break }
                    Invoke-Uninstall -Manifest $Manifest -GameRoot $GameRoot -Requested $picked -RemoveAll $false -Interactive $true
                }
                '3' { Invoke-Uninstall -Manifest $Manifest -GameRoot $GameRoot -Requested @() -RemoveAll $true -Interactive $true }
                '4' { Invoke-Status -Manifest $Manifest -GameRoot $GameRoot }
                '5' { Invoke-Memory -GameRoot $GameRoot -RamGb $ramGb }
                '0' { return }
            }
        } catch {
            # 選單模式下單一動作失敗不該直接關掉視窗，讓使用者能看訊息並改選
            Write-Bad $_.Exception.Message
            Write-Info (L "（代碼 $(if ($script:FailCode) { $script:FailCode } else { $EXIT_INTERNAL })）" "(code $(if ($script:FailCode) { $script:FailCode } else { $EXIT_INTERNAL }))")
            $script:FailCode = $null
        }
        Write-Info ''
        Read-Host (L '按 Enter 回到主選單' 'Press Enter to return to the main menu') | Out-Null
    }
}

# ---------------------------------------------------------------- 主流程
function Main {
    $scriptDir = $PSScriptRoot
    $interactive = -not $NonInteractive

    $requested = @()
    foreach ($m in (ConvertTo-Array $Modules)) {
        foreach ($part in ($m -split ',')) {
            $t = $part.Trim()
            if ($t) { $requested += $t }
        }
    }

    $script:MemoryTarget = 0
    if ($MemoryMb) {
        if ($MemoryMb -notmatch '^[0-9]{1,7}$' -or [int]$MemoryMb -lt $VANILLA_MEMORY_MB) {
            Fail $EXIT_USAGE (L "-MemoryMb 要是至少 $VANILLA_MEMORY_MB 的整數（MB）。" "-MemoryMb must be a whole number of MB, at least $VANILLA_MEMORY_MB.")
        }
        $script:MemoryTarget = [int]$MemoryMb
    }
    if ($Action -eq 'menu' -and $NonInteractive) {
        Fail $EXIT_USAGE (L '-NonInteractive 必須搭配 -Action status|install|uninstall。' '-NonInteractive requires -Action status|install|uninstall.')
    }

    $packageDir = Resolve-PackageDir $PackageDir $scriptDir
    $manifest = $null
    if ($packageDir) { $manifest = Read-Manifest $packageDir }
    if ($Action -in 'install', 'quick' -and -not $manifest) {
        Fail $EXIT_PACKAGE (L '找不到 manifest.json。請在解壓後的安裝包資料夾內執行，或用 -PackageDir 指定。' 'manifest.json not found. Run this from the extracted package folder, or pass -PackageDir.')
    }

    $gameRoot = Resolve-GameDir $GameDir $scriptDir $interactive
    # 這裡故意不復原：復原會動檔案，只有 install／uninstall 這種本來就要動檔案的
    # 動作才做（而且是在確認遊戲已關閉之後）。status／menu 一律唯讀。

    switch ($Action) {
        'status' { Invoke-Status -Manifest $manifest -GameRoot $gameRoot }
        'quick' { Invoke-Install -Manifest $manifest -PackageDir $packageDir -GameRoot $gameRoot -Requested @() -RequestAll $false -Interactive $interactive -Quick $true }
        'install' {
            $req = $requested
            if (-not $All -and $req.Count -eq 0 -and $interactive) {
                $req = Select-InstallModules $manifest $packageDir $gameRoot
                if ($req.Count -eq 0) { Write-Info (L '已取消。' 'Cancelled.'); return }
            }
            Invoke-Install -Manifest $manifest -PackageDir $packageDir -GameRoot $gameRoot -Requested @($req) -RequestAll ([bool]$All) -Interactive $interactive
        }
        'uninstall' {
            $req = $requested
            if (-not $All -and $req.Count -eq 0 -and $interactive) {
                # 先復原再列清單，否則使用者選的是復原前的舊模組清單
                Invoke-Recover $gameRoot
                $st = Read-State $gameRoot
                $ids = @(Get-StateModuleIds $st)
                if ($ids.Count -eq 0) {
                    Invoke-Uninstall -Manifest $manifest -GameRoot $gameRoot -Requested @() -RemoveAll $false -Interactive $true
                    return
                }
                $req = Select-UninstallModules $ids
                if ($req.Count -eq 0) { Write-Info (L '已取消。' 'Cancelled.'); return }
            }
            Invoke-Uninstall -Manifest $manifest -GameRoot $gameRoot -Requested @($req) -RemoveAll ([bool]$All) -Interactive $interactive
        }
        'menu' { Invoke-Menu -Manifest $manifest -PackageDir $packageDir -GameRoot $gameRoot }
    }
}

try {
    Main
    exit $EXIT_OK
} catch {
    $code = if ($script:FailCode) { $script:FailCode } else { $EXIT_INTERNAL }
    Write-Host ''
    Write-Bad $_.Exception.Message
    if ($code -eq $EXIT_INTERNAL) {
        Write-Host $_.ScriptStackTrace -ForegroundColor DarkGray
    }
    Write-Host (L "結束代碼：$code" "Exit code: $code") -ForegroundColor DarkGray
    exit $code
}
