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
    # auto＝記住的語言 > 系統語言；12 語代碼不分大小寫；zh＝CH、en＝EN 是舊值
    [ValidateSet('auto', 'zh', 'CH', 'CN', 'EN', 'JP', 'KO', 'RU', 'ES', 'PTBR', 'TR', 'FR', 'PL', 'DE')]
    [string]$Lang = 'auto',
    [string]$MemoryMb
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------- 語言
# 字串在 i18n\common、i18n\win 的 <代碼>.json（安裝包），找不到再看 repo 的 ..\i18n\installer（測試用）。
# 先載 EN 再疊所選語言：缺鍵退 EN，EN 也沒有就顯示 [鍵名]。讀檔一律 ReadAllText（5.1 的 Get-Content 會把無 BOM 的 UTF-8 當 ANSI）。
function Get-MdcCatalogFile([string]$part, [string]$code) {
    foreach ($base in @((Join-Path $PSScriptRoot 'i18n'), (Join-Path $PSScriptRoot '..\i18n\installer'))) {
        $p = Join-Path $base "$part\$code.json"
        if (Test-Path -LiteralPath $p -PathType Leaf) { return $p }
    }
    return $null
}

function Read-MdcCatalog([string]$code, [hashtable]$into) {
    $found = 0
    foreach ($part in 'common', 'win') {
        $p = Get-MdcCatalogFile $part $code
        if (-not $p) { continue }
        try { $obj = [IO.File]::ReadAllText($p) | ConvertFrom-Json } catch { continue }
        foreach ($prop in $obj.PSObject.Properties) { $into[$prop.Name] = [string]$prop.Value }
        $found++
    }
    return $found
}

function Set-MdcLang([string]$code) {
    $msg = @{}
    if ((Read-MdcCatalog 'EN' $msg) -lt 2) {
        Write-Host 'Cannot read the installer text files (i18n\common\EN.json, i18n\win\EN.json). Extract the whole package again.'
        exit 6
    }
    if ($code -ne 'EN') { [void](Read-MdcCatalog $code $msg) }
    $script:Msg = $msg
    $script:UiLang = $code
}

function T([string]$key, [hashtable]$vars) {
    $s = $script:Msg[$key]
    if ($null -eq $s) { return "[$key]" }
    if (-not $vars) { return $s }
    # 一次掃完：代入的值裡就算有 {x} 也不會再被替換
    $sb = New-Object System.Text.StringBuilder
    $pos = 0
    foreach ($m in [regex]::Matches($s, '\{([a-z][a-z0-9]*)\}')) {
        [void]$sb.Append($s, $pos, $m.Index - $pos)
        $name = $m.Groups[1].Value
        if ($vars.ContainsKey($name)) { [void]$sb.Append([string]$vars[$name]) } else { [void]$sb.Append($m.Value) }
        $pos = $m.Index + $m.Length
    }
    [void]$sb.Append($s, $pos, $s.Length - $pos)
    return $sb.ToString()
}

# 語言偵測：build-client.ps1 把這個 region 原樣塞進一行指令（install-online.ps1 的 @LANG_DETECT@），
# 所以只能用 ASCII、只定義函式、不呼叫 region 外的東西。對照表在 i18n/installer/detect-cases.tsv。
#region mdc-lang-detect
# Tag -> one of the 12 codes, 'ZH' (Chinese, script unknown) or $null.
function ConvertTo-MdcLangCode([string]$Tag) {
    $t = ($Tag -split '[.@]')[0].Replace('_', '-').ToLowerInvariant()
    if ($t -match '^zh-(hant|tw|hk|mo)(-|$)') { return 'CH' }
    if ($t -match '^zh-(hans|cn|sg)(-|$)') { return 'CN' }
    $map = @{ zh = 'ZH'; en = 'EN'; ja = 'JP'; ko = 'KO'; ru = 'RU'; es = 'ES'; pt = 'PTBR'; tr = 'TR'; fr = 'FR'; pl = 'PL'; de = 'DE' }
    return $map[($t -split '-')[0]]
}

# First tag that maps wins; 'ZH' alone asks PZ's options.ini (language=CN -> CN, anything else -> CH); none -> EN.
function Select-MdcLang([string[]]$Tags, [string]$OptionsIni) {
    foreach ($tag in $Tags) {
        if (-not $tag) { continue }
        $c = ConvertTo-MdcLangCode $tag
        if ($c -eq 'ZH') {
            try {
                if ($OptionsIni -and [IO.File]::Exists($OptionsIni)) {
                    foreach ($line in [IO.File]::ReadAllLines($OptionsIni)) {
                        if ($line -match '^\s*language\s*=\s*CN\s*$') { return 'CN' }
                    }
                }
            } catch { }
            return 'CH'
        }
        if ($c) { return $c }
    }
    return 'EN'
}

function Test-MdcLangCode([string]$Code) {
    return @('CH', 'CN', 'EN', 'JP', 'KO', 'RU', 'ES', 'PTBR', 'TR', 'FR', 'PL', 'DE') -ccontains $Code
}

# Windows display languages in order (registry), then the UI culture, then the regional format.
# PowerShell 5.1 on a UTF-8 console reports en-US as CurrentUICulture, so the registry goes first.
# MDC_PATCHES_TEST_LANGS (comma list, '-' = empty) replaces the registry list in tests.
function Get-MdcSystemLang {
    $tags = @()
    if ($env:MDC_PATCHES_TEST_LANGS) {
        if ($env:MDC_PATCHES_TEST_LANGS -ne '-') { $tags += $env:MDC_PATCHES_TEST_LANGS -split ',' }
    } else {
        try {
            $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Control Panel\International\User Profile')
            if ($key) { $tags += @($key.GetValue('Languages')); $key.Close() }
        } catch { }
    }
    $tags += [Globalization.CultureInfo]::CurrentUICulture.Name, [Globalization.CultureInfo]::CurrentCulture.Name
    return (Select-MdcLang $tags ([IO.Path]::Combine([string]$env:USERPROFILE, 'Zomboid', 'options.ini')))
}

function Get-MdcLangFile {
    if (-not $env:LOCALAPPDATA) { return $null }
    return [IO.Path]::Combine($env:LOCALAPPDATA, 'MinidoracatPatches', 'lang')
}

# The language picked with [L] in the menu; a missing or unknown code counts as none.
function Read-MdcSavedLang {
    $f = Get-MdcLangFile
    try {
        if ($f -and [IO.File]::Exists($f)) {
            $c = ([IO.File]::ReadAllText($f)).Trim().ToUpperInvariant()
            if (Test-MdcLangCode $c) { return $c }
        }
    } catch { }
    return $null
}

# -Lang value ('' or auto = not given; zh/en = CH/EN) > saved language > system language > EN.
function Resolve-MdcLang([string]$Requested) {
    $r = ([string]$Requested).Trim().ToUpperInvariant()
    if ($r -eq 'ZH') { $r = 'CH' }
    if (Test-MdcLangCode $r) { return $r }
    $saved = Read-MdcSavedLang
    if ($saved) { return $saved }
    return (Get-MdcSystemLang)
}
#endregion mdc-lang-detect

# 選單 [L] 選了就記住；寫不進去就只在這次有效
function Save-MdcLang([string]$code) {
    $f = Get-MdcLangFile
    if (-not $f) { return }
    try {
        [void][System.IO.Directory]::CreateDirectory([System.IO.Path]::GetDirectoryName($f))
        [System.IO.File]::WriteAllText($f, "$code`n")
    } catch { }
}

$script:LangExplicit = $Lang -ne 'auto'
Set-MdcLang (Resolve-MdcLang $(if ($script:LangExplicit) { $Lang } else { '' }))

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
# 設了 NO_COLOR 就不上色（https://no-color.org）；顏色只是輔助，標記本身就看得懂
# 翻譯文字用 \n 預先斷行（目錄每行 ≤ 72 欄）；續行補空白，對齊第一行文字開頭（標記與開頭縮排之後）。
# 只算前綴寬度：前綴只有 ASCII 標記與縮排，U+1100 以上算 2 欄是保險。
function Format-Wrapped([string]$m, [string]$prefix = '') {
    if (-not $m.Contains("`n")) { return $m }
    $w = $m.Length - $m.TrimStart(' ').Length
    foreach ($ch in $prefix.ToCharArray()) { $w += $(if ([int]$ch -ge 0x1100) { 2 } else { 1 }) }
    return ($m -replace "`r?`n", ("`n" + (' ' * $w)))
}
# 三個平台同一張顏色表（Java 與 manage-server.sh 用註解裡的 ANSI 碼）。用一般亮度不用亮色：亮黃、亮青在白底終端機幾乎看不見
$UI_COLOR = @{
    Title = 'DarkCyan'    # 36 標題
    Key = 'DarkCyan'      # 36 選項按鍵 [1] [Y]
    Next = 'DarkGreen'    # 32 建議的那個按鍵
    Ok = 'DarkGreen'      # 32 [OK]、[已安裝]、正常
    Warn = 'DarkYellow'   # 33 [!]、沒有啟用
    Bad = 'DarkRed'       # 31 [X]、異常
    Info = 'DarkCyan'     # 36 [i]
    Detail = 'DarkGray'   # 90 SHA256、模組代號、互斥組
}
function Write-Color([string]$m, [string]$color) {
    if ($env:NO_COLOR) { Write-Host $m } else { Write-Host $m -ForegroundColor $color }
}
function Write-Head([string]$m) { Write-Host ''; Write-Color (Format-Wrapped $m) $UI_COLOR.Title }
function Write-Info([string]$m) { Write-Host (Format-Wrapped $m) }
function Write-Good([string]$m) { Write-Color (Format-Wrapped $m) $UI_COLOR.Ok }
# 警告與錯誤用和新畫面同一套標記（程式常數，不翻）；只上標記，文字用一般顏色
function Write-Warn2([string]$m) { Write-Mark '[!]' $m }
function Write-Bad([string]$m) { Write-Mark '[X]' $m }
# 片段上色：@(片段, 顏色, …) 照片段在行內的先後給。從行尾往前找（名稱在前、代號與結果在後，名稱裡剛好有同樣的字也不會被標到），
# 找不到、空的片段或沒給顏色的略過，其餘照印
function Write-Styled([string]$m, [object[]]$spans) {
    $m = Format-Wrapped $m
    if ($env:NO_COLOR) { Write-Host $m; return }
    $hits = New-Object System.Collections.ArrayList
    $end = $m.Length
    for ($i = $spans.Count - 2; $i -ge 0; $i -= 2) {
        $s = [string]$spans[$i]
        if (-not $s -or -not $spans[$i + 1]) { continue }
        $k = $m.Substring(0, $end).LastIndexOf($s, [StringComparison]::Ordinal)
        if ($k -lt 0) { continue }
        $hits.Insert(0, @($k, $s, $spans[$i + 1]))
        $end = $k
    }
    $at = 0
    foreach ($h in $hits) {
        Write-Host $m.Substring($at, $h[0] - $at) -NoNewline
        Write-Host $h[1] -ForegroundColor $h[2] -NoNewline
        $at = $h[0] + $h[1].Length
    }
    Write-Host $m.Substring($at)
}
# 選項：[1]、[Y] 這類按鍵（1–2 個英數字，12 語都寫在字串裡）上青色；$next 那個按鍵上綠色
function Write-Option([string]$m, [string]$next = '') {
    $m = Format-Wrapped $m
    if ($env:NO_COLOR) { Write-Host $m; return }
    $at = 0
    foreach ($k in [regex]::Matches($m, '\[[0-9A-Z]{1,2}\]')) {
        Write-Host $m.Substring($at, $k.Index - $at) -NoNewline
        Write-Host $k.Value -ForegroundColor $(if ($k.Value -ceq "[$next]") { $UI_COLOR.Next } else { $UI_COLOR.Key }) -NoNewline
        $at = $k.Index + $k.Length
    }
    Write-Host $m.Substring($at)
}
# 新畫面的四種標記（程式常數，不翻）：[OK] 完成、[!] 注意、[X] 沒做到、[i] 說明
$MARK_COLOR = @{ '[OK]' = $UI_COLOR.Ok; '[!]' = $UI_COLOR.Warn; '[X]' = $UI_COLOR.Bad; '[i]' = $UI_COLOR.Info }
function Write-Mark([string]$mark, [string]$m, [string]$prefix = '') {
    $m = Format-Wrapped $m "$prefix$mark "
    if ($env:NO_COLOR) { Write-Host "$prefix$mark $m"; return }
    Write-Host $prefix -NoNewline
    Write-Host $mark -ForegroundColor $MARK_COLOR[$mark] -NoNewline
    Write-Host " $m"
}
# 多行文字的續行補縮排（翻譯文字裡的 \n）
function Write-Indented([string]$m, [string]$first = '', [string]$rest = '  ') {
    $i = 0
    foreach ($line in ($m -split "`n")) { Write-Host "$(if ($i++ -eq 0) { $first } else { $rest })$line" }
}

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
        Fail $EXIT_CONFLICT (T 'win.sha256.cannot-read-file-it-may' @{ path = $path; message = $($_.Exception.Message) })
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
    if (Test-Path -LiteralPath $path -PathType Container) { throw (T 'win.file.target-is-not-file' @{ path = $path }) }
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
        if ($ExpectedSha -and (Get-Sha256 $tmp) -ne $ExpectedSha) { throw (T 'win.file.checksum-mismatch-before-writing' @{ path = $path }) }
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
            catch { Write-Warn2 (T 'win.file.could-not-remove-temporary-file' @{ tmp = $tmp; message = $($_.Exception.Message) }) }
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
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.contains-empty-path' @{ origin = $origin })
    }
    if ($rel -match '[\\]') {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-must-use-forward-slashes' @{ origin = $origin; rel = $rel })
    }
    if ($rel -match '^[/]' -or $rel -match '^[A-Za-z]:') {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-must-not-be-absolute' @{ origin = $origin; rel = $rel })
    }
    if ($rel -match '(^|/)\.\.(/|$)' -or $rel -match '(^|/)\.(/|$)') {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-escapes-its-folder-refused' @{ origin = $origin; rel = $rel })
    }
    if ($rel -match '//' -or $rel.EndsWith('/')) {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-has-empty-segment' @{ origin = $origin; rel = $rel })
    }
    # 區段結尾的點與空白會被 Windows 吃掉（a./b 等於 a/b），等於同一個檔案的另一種寫法；
    # 所有權比對是逐字串比的，接受別名就等於放行沒被登記過的檔案。
    if ($rel -match '[ .](/|$)') {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-segments-must-not-end' @{ origin = $origin; rel = $rel })
    }
    if ($rel -match '[\x00-\x1f:*?"<>|]') {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-contains-invalid-characters' @{ origin = $origin; rel = $rel })
    }
    foreach ($segment in ($rel -split '/')) {
        if ($segment -match '^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9¹²³]|LPT[1-9¹²³])(\.|$)') {
            Fail $EXIT_CONFLICT (T 'win.safe-rel-base.path-contains-reserved-windows-device' @{ origin = $origin; rel = $rel })
        }
    }
}

# 舊版（0.2.x state、v3.0 legacy 包）的 loose class 路徑：只允許 .class，擋掉借舊紀錄刪 jar／exe／設定檔的可能
function Assert-SafeRelPath([string]$rel, [string]$origin) {
    Assert-SafeRelBase $rel $origin
    if ($rel -notmatch '\.class$') {
        Fail $EXIT_CONFLICT (T 'win.safe-rel-path.only-allows-class-files-refused' @{ origin = $origin; rel = $rel })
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
        Fail $EXIT_CONFLICT (T 'win.full-target-path.path-resolves-outside-game-folder' @{ rel = $rel })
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
                Fail $EXIT_CONFLICT (T 'win.no-reparse-point.path-contains-symbolic-link-or' @{ cur = $cur; rel = $rel })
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
        Fail $EXIT_GAMEDIR (T 'win.game-dir.gamedir-folder-is-not-project' @{ explicit = $explicit })
    }
    $candidates = @()
    if ($env:PZ_GAMEDIR) { $candidates += $env:PZ_GAMEDIR }
    if ($scriptDir) { $candidates += $scriptDir; $candidates += (Split-Path -Parent $scriptDir) }
    foreach ($c in $candidates) {
        if (Test-GameDir $c) { return (Get-Item -LiteralPath $c).FullName }
    }
    Write-Info (T 'win.game-dir.looking-for-project-zomboid-through')
    $steamDir = Find-SteamGameDir
    if ($steamDir) { return $steamDir }
    if (-not $interactive) {
        Fail $EXIT_GAMEDIR (T 'win.game-dir.project-zomboid-game-folder-not')
    }
    Write-Warn2 (T 'win.game-dir.could-not-find-game-automatically')
    while ($true) {
        $ans = Read-Answer (T 'win.game-dir.paste-full-path-of-game')
        if ([string]::IsNullOrWhiteSpace($ans)) {
            Fail $EXIT_GAMEDIR (T 'win.game-dir.cancelled-no-game-folder-was')
        }
        $ans = $ans.Trim('"').Trim()
        if (Test-GameDir $ans) { return (Get-Item -LiteralPath $ans).FullName }
        Write-Bad (T 'win.game-dir.projectzomboid64-exe-was-not-found' @{ ans = $ans })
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
        $script:RunningReason = 'unknown'
        Fail $EXIT_RUNNING (T 'win.game-not-running.cannot-list-running-processes-so' @{ message = $($_.Exception.Message) })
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
            $script:RunningReason = 'unknown'
            Fail $EXIT_RUNNING ((T 'win.game-not-running.java-javaw-process-is-running') +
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
                $script:RunningReason = 'unknown'
                Fail $EXIT_RUNNING (T 'win.game-not-running.cannot-read-program-path-or' @{ processname = $($p.ProcessName); id = $($p.Id) })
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
        $script:RunningReason = 'game'
        Fail $EXIT_RUNNING ((T 'win.game-not-running.project-zomboid-or-its-java') + ($hits -join ', '))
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
        # 鎖不到＝遊戲 exe 開著（遊戲在跑）或另一個安裝器持鎖；互動畫面再用行程檢查分辨（Get-RunningBlocker）
        $script:RunningReason = 'locked'
        Fail $EXIT_RUNNING (T 'win.game-root-lock.game-or-another-copy-of' @{ gameroot = $gameRoot; message = $($_.Exception.Message) })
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
            return (T 'win.memory-blocker.projectzomboid64-json-has-which-is' @{ o = $o; mb = $mb })
        }
    }
    return $null
}

# 要把 -Xmx 改成多少 MB；0＝不動。-MemoryMb 照做（會讓 JVM 起不來時 code 7）；計畫卡已選好（$planMb -ge 0）就照它；
# 其餘互動時目前值低於建議值才問，Enter 或 Y＝調高
function Get-MemoryChoice($launcher, [bool]$interactive, [int]$planMb = -1) {
    if ($script:MemoryTarget) {
        if (-not $launcher.Xmx) {
            Fail $EXIT_CONFLICT (T 'win.memory-choice.projectzomboid64-json-has-no-memory')
        }
        $why = Get-MemoryBlocker $launcher $script:MemoryTarget
        if ($why) { Fail $EXIT_CONFLICT $why }
        if ($script:MemoryTarget -eq (Get-HeapMb $launcher.Xmx)) { return 0 }
        return $script:MemoryTarget
    }
    if (-not $interactive -or -not $launcher.Xmx) { return 0 }
    if ($planMb -ge 0) {
        # 計畫卡只會提議調高；卡片到寫入之間檔案被改高、或初始堆積擋著時就不動，不可調低或寫出開不起來的設定
        if ($planMb -gt (Get-HeapMb $launcher.Xmx) -and -not (Get-MemoryBlocker $launcher $planMb)) { return $planMb }
        return 0
    }
    $cur = Get-HeapMb $launcher.Xmx
    $ramGb = Get-RamGb
    $rec = Get-RecommendedMb $ramGb
    # 初始堆積（-Xms、-XX:InitialHeapSize）擋著時不問、不改，和計畫卡一致
    if ($rec -le $cur -or (Get-MemoryBlocker $launcher $rec)) { return 0 }
    Write-Head (T 'win.memory-choice.game-memory-limit')
    Write-Info (T 'win.memory-choice.game-can-use-at-most' @{ cur = $cur; xmx = $($launcher.Xmx) })
    Write-Info (T 'win.memory-choice.this-pc-has-about-gb' @{ ramgb = $ramGb; rec = $rec; vanillamemorymb = $VANILLA_MEMORY_MB })
    $a = Read-Choice (T 'win.memory-choice.raise-it-press-enter-or') @('Y', 'N') 'Y'
    if ($a -eq 'Y') { return $rec }
    return 0
}

function Write-MemoryKeptNote($launcher) {
    if (-not $launcher -or -not $launcher.Xmx) { return }
    $mb = Get-HeapMb $launcher.Xmx
    if ($mb -eq $VANILLA_MEMORY_MB) { return }
    Write-Info (T 'win.memory-kept-note.game-memory-limit-stays-at' @{ mb = $mb; vanillamemorymb = $VANILLA_MEMORY_MB })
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
    Fail $EXIT_CONFLICT (T 'win.no-ours-elsewhere.projectzomboid64-json-has-this-package' @{ list = $list })
}

# classpath 上排在遊戲 jar 前面的別的 jar 會不會蓋掉遊戲的 class：讀得開、裡面沒有遊戲 package 的 class（含多版本 jar 的
# META-INF/versions/）、也沒有用 Class-Path 再帶進別的 jar，才確定不會（PZO 的 PZOptimEngine.jar 就是這種）。
# 資料夾、萬用字元、不存在、讀不到的一律當會；PZ_Optimization 的 AOT jar 不看內容，照舊擋。
$PZOPT_CLASSPATH = '(^|[\\/])pzopt[\\/.]'
# 不看內容就擋：agent 把 classpath 上第一個叫 projectzomboid.jar 的檔案當遊戲 jar，不管它在哪個資料夾；
# 分號（classpath 的分隔字元）、\a.jar、D:a.jar 這些寫法，遊戲實際讀的檔案可能不是這裡打開的這一個；
# 結尾有空白的，這裡打得開、Java 會出錯，整包修補就不會啟用。
$UNSURE_CLASSPATH = '(^|[\\/])projectzomboid\.jar$|;|^[\\/](?![\\/])|^[a-z]:(?![\\/])| $'
function Test-HarmlessJar([string]$gameRoot, [string]$entry) {
    if ($entry -match $PZOPT_CLASSPATH -or $entry -match $UNSURE_CLASSPATH) { return $false }
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead([System.IO.Path]::Combine($gameRoot, $entry))
        try {
            foreach ($e in $zip.Entries) {
                if ($e.FullName -match '(^|/)(zombie|se/krka)/.*\.class/?$') { return $false } # JVM 也認結尾多一條斜線的項目
                if ($e.FullName -ieq 'META-INF/MANIFEST.MF') {
                    $reader = New-Object System.IO.StreamReader($e.Open())
                    try { if ($reader.ReadToEnd() -match '(^|[\r\n])Class-Path:') { return $false } } finally { $reader.Dispose() }
                }
            }
        } finally { $zip.Dispose() }
        return $true
    } catch { return $false }
}

function Read-Launcher([string]$gameRoot) {
    $r = @{ Problem = $null; Missing = $false; Editable = $false; Pzopt = $false; Text = $null; Bom = $false; Span = $null; VmArgs = @(); Ours = @(); OursElsewhere = @(); OtherAgents = @(); Xmx = $null; HeapFloor = @() }
    Assert-NoReparsePoint $gameRoot $LAUNCHER_REL
    $path = Get-FullTargetPath $gameRoot $LAUNCHER_REL
    $restore = T 'win.launcher.restore-it-with-steam-project'
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        $r.Missing = $true
        $r.Problem = (T 'win.launcher.projectzomboid64-json-game-launch-settings') + $restore
        return $r
    }
    try {
        $bytes = [System.IO.File]::ReadAllBytes($path)
        $r.Bom = $bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF
        $skip = if ($r.Bom) { 3 } else { 0 }
        $r.Text = (New-Object System.Text.UTF8Encoding($false, $true)).GetString($bytes, $skip, $bytes.Length - $skip)
        $json = $r.Text | ConvertFrom-Json
    } catch {
        $r.Problem = (T 'win.launcher.projectzomboid64-json-cannot-be-read' @{ message = $($_.Exception.Message) }) + $restore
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
        $r.Problem = (T 'win.launcher.projectzomboid64-json-does-not-look') + $restore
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
    # agent 以 classpath 上第一個 projectzomboid.jar 比對建置基準；它前面只能是遊戲資料夾（.）和確定沒有遊戲 class 的 jar，
    # 其他 jar（PZ_Optimization AOT 快取的 pzopt/aot/pzopt.jar）裡面的 class 會先載入、換不到。
    $jarAt = -1
    for ($i = 0; $i -lt $cp.Count; $i++) { if ($cp[$i] -ieq 'projectzomboid.jar') { $jarAt = $i; break } }
    $before = @(if ($jarAt -gt 0) { $cp[0..($jarAt - 1)] | Where-Object { $_ -ne '.' -and -not (Test-HarmlessJar $gameRoot $_) } })
    if ($jarAt -lt 0 -or $before.Count -gt 0) {
        if (@($cp -match $PZOPT_CLASSPATH).Count -gt 0) {
            $r.Pzopt = $true
            $r.Problem = T 'win.launcher.pz-optimization-aot-cache-warm'
        } else {
            $now = ConvertTo-Json -InputObject @($cp) -Compress
            $r.Problem = (T 'win.launcher.classpath-in-projectzomboid64-json-is' @{ now = $now }) + $restore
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
        Fail $EXIT_CONFLICT (T 'win.launcher-bytes.rewritten-projectzomboid64-json-did-not')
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
        Fail $EXIT_JAR (T 'win.jar-packages.cannot-read-contents-of-projectzomboid' @{ message = $($_.Exception.Message) })
    }
    if ($set.Count -eq 0) {
        Fail $EXIT_JAR (T 'win.jar-packages.projectzomboid-jar-has-no-classes')
    }
    return $set
}

# 掃 class 用的「在不在」與列目錄。讀不到就以代碼 7 停止：不能證明沒有衝突，不能當成裡面沒有檔案
function Test-ScanPath([string]$path, [string]$type) {
    try {
        return Test-Path -LiteralPath $path -PathType $type -ErrorAction Stop
    } catch {
        Fail $EXIT_CONFLICT (T 'win.conflict.unreadable' @{ path = "$path`n$($_.Exception.Message)" })
    }
}
function Get-ScanItems([string]$dir, [switch]$Recurse) {
    try {
        return @(Get-ChildItem -LiteralPath $dir -Recurse:$Recurse -Force -ErrorAction Stop)
    } catch {
        Fail $EXIT_CONFLICT (T 'win.conflict.unreadable' @{ path = "$dir`n$($_.Exception.Message)" })
    }
}

# jar 裡有的頂層 package 目錄底下所有 .class（遊戲根相對、正斜線）
function Get-LooseClasses([string]$gameRoot, $jarPackages) {
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot).TrimEnd('\')
    $tops = @{}
    foreach ($p in $jarPackages.Keys) { $tops[$p.Split('/')[0]] = $true }
    $found = @()
    foreach ($t in $tops.Keys) {
        $dir = Join-Path $rootFull $t
        if (-not (Test-ScanPath $dir Container)) { continue }
        foreach ($f in (Get-ScanItems $dir -Recurse)) {
            if (-not $f.PSIsContainer -and $f.Extension -eq '.class') { $found += $f.FullName.Substring($rootFull.Length + 1).Replace('\', '/') }
        }
    }
    return @($found | Sort-Object)
}

# PZ_Optimization（42.22 起是 Java agent：pzopt/agent/pzopt-agent.jar）換掉 pzopt/overrides/ 底下的 class，並把 pzopt/branches/
# 底下的改寫併進原版 class（它的 branches 設定預設開、玩家可以關；有檔案就當它會換，寧可多擋）。
# 這些 class（X.class／X$*.class，大小寫不分）落在本包要修補的 class 上＝衝突：兩個一起載入時本包整包不啟用或部分換不上。
# agent jar 不在（卸載殘留）就不算。兩個資料夾都有的 class 只列一次。這兩個資料夾和裡面的連結不跟；pzopt 本身或 agent jar 是連結時照算：
# JVM 會順著連結載入它，衝突是真的。回傳遊戲根相對路徑（pzopt/…）。
function Get-PzoptOverlaps([string]$gameRoot, $patched) {
    $rootFull = [System.IO.Path]::GetFullPath($gameRoot).TrimEnd('\')
    if (-not (Test-ScanPath (Join-Path $rootFull 'pzopt\agent\pzopt-agent.jar') Leaf)) { return @() }
    $found = @{}
    foreach ($sub in @('overrides', 'branches')) {
        $dir = Join-Path $rootFull "pzopt\$sub"
        if (-not (Test-ScanPath $dir Container)) { continue }
        # Windows PowerShell 5.1 的 -Recurse 會走進 junction，所以自己一層一層走
        $queue = New-Object System.Collections.Queue
        $queue.Enqueue((New-Object System.IO.DirectoryInfo $dir))
        while ($queue.Count -gt 0) {
            $item = $queue.Dequeue()
            if ($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) { continue }
            if ($item -is [System.IO.DirectoryInfo]) {
                foreach ($child in (Get-ScanItems $item.FullName)) { $queue.Enqueue($child) }
            } elseif ($item.Extension -eq '.class') {
                $cls = $item.FullName.Substring($dir.Length + 1).Replace('\', '/') -replace '\.class$', ''
                if ($patched.ContainsKey($cls.Split('$')[0]) -and -not $found.ContainsKey($cls)) { $found[$cls] = "pzopt/$sub/$cls.class" }
            }
        }
    }
    return @($found.Values | Sort-Object)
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
        return T 'win.chad-text.game-folder-still-has-chad'
    }
    $t = T 'win.chad-text.chad-optimizer-was-found-launch' @{ arg = $($chad.Arg); removeallhint = $(Get-RemoveAllHint) }
    if ($Install) { $t += T 'win.chad-text.this-time-nothing-was-installed' }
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
        Fail $EXIT_PACKAGE (T 'win.package-dir.no-manifest-json-in-packagedir' @{ explicit = $explicit })
    }
    return $null
}

function Read-Manifest([string]$packageDir) {
    $path = Join-Path $packageDir 'manifest.json'
    try { $m = Read-JsonFile $path } catch { Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-cannot-be-read' @{ message = $($_.Exception.Message) }) }
    if ([int](Get-Prop $m 'schemaVersion' 0) -ne 2) {
        Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-schemaversion-is-not' @{ schemaversion = $(Get-Prop $m 'schemaVersion' (T 'win.manifest.missing')) })
    }
    if (-not (Get-Prop $m 'jarSha256')) { Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-is-missing-jarsha256') }
    foreach ($key in $PACKAGE_FILES.Keys) {
        $file = Get-Prop $m $key
        $source = [string](Get-Prop $file 'source')
        if (-not $source -or [string](Get-Prop $file 'sha256') -notmatch '^[0-9a-fA-F]{64}$') {
            Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-is-missing-source' @{ key = $key })
        }
        # source 是複製的來源路徑，不准跳出安裝包資料夾
        Assert-SafeRelBase $source (T 'win.manifest.manifest-json-source' @{ key = $key })
    }
    $mods = ConvertTo-Array (Get-Prop $m 'modules')
    if ($mods.Count -eq 0) { Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-has-no-modules') }
    $seenId = @{}
    foreach ($mod in $mods) {
        $id = [string](Get-Prop $mod 'id')
        # id 會寫進啟動參數（-agentpath:…=modules=<id>,…），只准小寫英數與連字號
        if ($id -cnotmatch '^[a-z0-9-]+$') { Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-has-module-with' @{ id = $id }) }
        if ($seenId.ContainsKey($id)) { Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-has-duplicate-module' @{ id = $id }) }
        $seenId[$id] = $true
        foreach ($c in (ConvertTo-Array (Get-Prop $mod 'patchedClasses'))) {
            if ([string]$c -notmatch '^[A-Za-z0-9_$]+(/[A-Za-z0-9_$]+)+$') {
                Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-module-has-invalid' @{ id = $id; c = $c })
            }
        }
    }
    foreach ($mod in $mods) {
        foreach ($req in (ConvertTo-Array (Get-Prop $mod 'requires'))) {
            if (-not $seenId.ContainsKey($req)) {
                Fail $EXIT_PACKAGE (T 'win.manifest.manifest-json-module-requires-missing' @{ id = $(Get-Prop $mod 'id'); req = $req })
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

# 已知模組用目錄裡的譯名（每種語言都有）；不認得的 id 才用 manifest：CH 用 name，其他語言 nameEn 優先
# （state.json 不存 nameEn，可由 $manifest 補）。
$KNOWN_MODULES = @('core', 'profiler', 'client-fixes-standard', 'client-fixes-lowmem', 'client-fixes-compat')

function Get-ModuleName($mod, [string]$id, $manifest = $null) {
    if ($KNOWN_MODULES -contains $id) { return (T "module.name.$id") }
    if ($script:UiLang -ne 'CH') {
        $en = Get-Prop $mod 'nameEn'
        if (-not $en) { $en = Get-Prop (Get-Module $manifest $id) 'nameEn' }
        if ($en) { return $en }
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
            Fail $EXIT_PACKAGE (T 'win.payload-intact.package-file-missing-extract-whole' @{ sourcerel = $sourceRel })
        }
        if ((Get-Sha256 $src) -ne (Get-Prop $file 'sha256').ToLowerInvariant()) {
            Fail $EXIT_PACKAGE (T 'win.payload-intact.package-file-is-damaged-extract' @{ sourcerel = $sourceRel })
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
        Fail $EXIT_INTERNAL (T 'win.state.cannot-be-read-please-check' @{ staterel = $STATE_REL; message = $($_.Exception.Message); path = $path })
    }
    $schema = [int](Get-Prop $s 'schemaVersion' 0)
    if ($schema -ne 1 -and $schema -ne 2) {
        Fail $EXIT_INTERNAL (T 'win.state.schemaversion-is-which-this-installer' @{ staterel = $STATE_REL; schema = $schema })
    }
    if ($schema -eq 2) {
        foreach ($key in $PACKAGE_FILES.Keys) {
            if ([string](Get-Prop (Get-Prop $s $key) 'path') -cne $PACKAGE_FILES[$key]) {
                Fail $EXIT_CONFLICT (T 'win.state.records-path-for-other-than' @{ staterel = $STATE_REL; key = $key; packagefiles = $($PACKAGE_FILES[$key]) })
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
            Assert-SafeRelPath $p (T 'win.legacy-packages.manifest-json-legacypackage' @{ id = $(Get-Prop $lp 'id') })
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
        Fail $EXIT_CONFLICT (T 'win.journal-safe.schemaversion-is-not-1-which' @{ journalrel = $JOURNAL_REL })
    }
    $txId = [string](Get-Prop $journal 'txId' '')
    if ($txId -notmatch '^[0-9a-f]{12}$') {
        Fail $EXIT_CONFLICT (T 'win.journal-safe.has-invalid-txid-must-be' @{ journalrel = $JOURNAL_REL })
    }
    Assert-NoReparsePoint $gameRoot "$BACKUP_REL/$txId"
    $entries = @(ConvertTo-Array (Get-Prop $journal 'entries'))
    if ($entries.Count -eq 0) {
        Fail $EXIT_CONFLICT (T 'win.journal-safe.has-no-entries-so-there' @{ journalrel = $JOURNAL_REL })
    }
    $committed = Get-Prop $journal 'committed'
    if ($committed -isnot [bool]) {
        Fail $EXIT_CONFLICT (T 'win.journal-safe.committed-must-be-true-or' @{ journalrel = $JOURNAL_REL })
    }
    $entryDirs = @{}
    $seen = @{}
    foreach ($e in $entries) {
        $rel = [string](Get-Prop $e 'path' '')
        # 只准碰舊版 loose class 與固定的 state／agent jar／agent 載入器／啟動設定
        Assert-TransactionPath $rel (T 'win.journal-safe.entries' @{ journalrel = $JOURNAL_REL })
        Assert-NoReparsePoint $gameRoot $rel
        if ($seen.ContainsKey($rel)) { Fail $EXIT_CONFLICT (T 'win.journal-safe.lists-same-target-twice' @{ journalrel = $JOURNAL_REL; rel = $rel }) }
        $seen[$rel] = $true
        foreach ($field in @('backupSha256', 'sha256')) {
            $present = if ($e -is [System.Collections.IDictionary]) { $e.Contains($field) } else { $null -ne $e.PSObject.Properties[$field] }
            if (-not $present) {
                Fail $EXIT_CONFLICT (T 'win.journal-safe.is-missing-so-transaction-files' @{ journalrel = $JOURNAL_REL; field = $field; rel = $rel })
            }
            $sha = Get-Prop $e $field
            if ($null -ne $sha -and [string]$sha -cnotmatch '^[0-9a-f]{64}$') {
                Fail $EXIT_CONFLICT (T 'win.journal-safe.has-invalid' @{ journalrel = $JOURNAL_REL; field = $field; rel = $rel })
            }
        }
        $parent = $rel
        while ($parent.Contains('/')) {
            $parent = $parent.Substring(0, $parent.LastIndexOf('/'))
            $entryDirs[$parent] = $true
        }
        $backup = Get-Prop $e 'backup'
        if (($null -eq $backup) -ne ($null -eq (Get-Prop $e 'backupSha256'))) {
            Fail $EXIT_CONFLICT (T 'win.journal-safe.backup-and-checksum-do-not' @{ journalrel = $JOURNAL_REL; rel = $rel })
        }
        if ($null -ne $backup) {
            # 備份一律存成 backup/<txId>/<原路徑>；不一致就是被改過的 journal
            if ([string]$backup -ne $rel) {
                Fail $EXIT_CONFLICT (T 'win.journal-safe.backup-path-does-not-match' @{ journalrel = $JOURNAL_REL; backup = $backup; rel = $rel })
            }
            Assert-NoReparsePoint $gameRoot "$BACKUP_REL/$txId/$rel"
        }
        if (-not $committed) { $null = Get-EntryImage $gameRoot $e }
    }
    foreach ($d in (ConvertTo-Array (Get-Prop $journal 'createdDirs'))) {
        Assert-SafeRelBase ([string]$d) (T 'win.journal-safe.createddirs' @{ journalrel = $JOURNAL_REL })
        Assert-NoReparsePoint $gameRoot ([string]$d)
        if (-not $entryDirs.ContainsKey([string]$d)) {
            Fail $EXIT_CONFLICT (T 'win.journal-safe.createddirs-lists-folder-which-is' @{ journalrel = $JOURNAL_REL; d = $d })
        }
    }
}

function Get-EntryImage([string]$gameRoot, $entry) {
    $rel = Get-Prop $entry 'path'
    Assert-NoReparsePoint $gameRoot $rel
    $target = Get-FullTargetPath $gameRoot $rel
    if (Test-Path -LiteralPath $target -PathType Container) {
        Fail $EXIT_CONFLICT (T 'win.entry-image.file-to-restore-is-now' @{ rel = $rel })
    }
    if (-not (Test-Path -LiteralPath $target -PathType Leaf)) { return 'absent' }
    $sha = Get-Sha256 $target
    if ($sha -eq (Get-Prop $entry 'backupSha256')) { return 'pre' }
    if ($sha -eq (Get-Prop $entry 'sha256')) { return 'post' }
    Fail $EXIT_CONFLICT (T 'win.entry-image.file-matches-neither-before-nor' @{ rel = $rel })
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
                    throw (T 'win.transaction.backup-file-is-missing-or' @{ rel = $rel })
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
                if ((Get-Sha256 $target) -ne (Get-Prop $entry 'backupSha256')) { throw (T 'win.transaction.checksum-mismatch-after-restore' @{ rel = $rel }) }
            } elseif ($image -eq 'post') {
                Remove-Item -LiteralPath $target -Force
            }
        } catch { $problems += (T 'win.transaction.failed-to-restore' @{ rel = $rel; message = $($_.Exception.Message) }) }
    }
    $dirs = @(ConvertTo-Array (Get-Prop $journal 'createdDirs'))
    for ($i = $dirs.Count - 1; $i -ge 0; $i--) {
        try {
            $d = Get-FullTargetPath $gameRoot ([string]$dirs[$i])
            if (-not (Test-Path -LiteralPath $d)) { continue }
            if (@(Get-ChildItem -LiteralPath $d -Force).Count -eq 0) { Remove-Item -LiteralPath $d -Force }
        } catch { $problems += (T 'win.transaction.failed-to-remove-folder-created' @{ message = $($_.Exception.Message) }) }
    }
    if ($problems.Count -eq 0) {
        try {
            $journal.committed = $true
            Write-JsonFile (Get-JournalPath $gameRoot) $journal
        } catch { $problems += (T 'win.transaction.could-not-record-that-restore' @{ message = $($_.Exception.Message) }) }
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
            $problems += (T 'win.transaction-artifacts.could-not-delete-transaction-backup' @{ backuproot = $backupRoot; message = $($_.Exception.Message) })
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
            $problems += (T 'win.transaction-artifacts.could-not-delete-transaction-record' @{ jp = $jp; message = $($_.Exception.Message) })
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
            Write-Warn2 (T 'win.pending-transaction.found-backup-without-journal-kept' @{ orphan = $orphan })
        }
        return
    }
    try { $journal = Read-JsonFile $jp } catch {
        Fail $EXIT_ROLLBACKFAILED (T 'win.pending-transaction.found-unfinished-transaction-record-that' @{ jp = $jp; gameroot = $gameRoot; statedirname = $STATE_DIRNAME })
    }
    Assert-JournalSafe $gameRoot $journal
    if ([bool](Get-Prop $journal 'committed' $false)) {
        $problems = Clear-TransactionArtifacts $gameRoot $journal
        if ($problems.Count -gt 0) {
            Write-Bad ($problems -join [Environment]::NewLine)
            Fail $EXIT_ROLLBACKFAILED (T 'win.pending-transaction.previous-operation-finished-but-its')
        }
        Write-Info (T 'win.pending-transaction.removed-temporary-backup-of-previous')
        return
    }
    Write-Warn2 (T 'win.pending-transaction.previous-install-uninstall-did-not')
    $problems = Restore-Transaction $gameRoot $journal
    if ($problems.Count -gt 0) {
        Write-Bad ((T 'win.pending-transaction.restore-failed') + [Environment]::NewLine + ($problems -join [Environment]::NewLine))
        Fail $EXIT_ROLLBACKFAILED (T 'win.pending-transaction.could-not-finish-restoring-or' @{ gameroot = $gameRoot; statedirname = $STATE_DIRNAME })
    }
    Write-Good (T 'win.pending-transaction.restored-to-state-before-previous')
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
            if (Test-Path -LiteralPath $full -PathType Container) { throw (T 'win.patch-transaction.target-is-now-folder' @{ rel = $rel }) }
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
        Fail $EXIT_INTERNAL (T 'win.patch-transaction.could-not-create-backup-no' @{ message = $($_.Exception.Message) })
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
        Write-Bad (T 'win.patch-transaction.changes-failed-restoring-previous-state' @{ why = $why })
        $problems = Restore-Transaction $GameRoot $journal
        if ($problems.Count -gt 0) {
            Write-Bad ($problems -join [Environment]::NewLine)
            Fail $EXIT_ROLLBACKFAILED (T 'win.patch-transaction.changes-failed-and-restoring-or' @{ gameroot = $GameRoot; statedirname = $STATE_DIRNAME; why = $why })
        }
        Write-Good (T 'win.patch-transaction.restored-previous-state-nothing-was')
        Fail $EXIT_ROLLEDBACK (T 'win.patch-transaction.install-uninstall-failed-fully-restored' @{ why = $why })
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
            Fail $EXIT_USAGE ((T 'win.install-modules.unknown-module-id-available' @{ r = $r }) + (($all | ForEach-Object { Get-Prop $_ 'id' }) -join ', ') + (T 'win.install-modules.msg'))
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
            Fail $EXIT_USAGE (T 'win.install-modules.only-one-variant-of-group' @{ g = $g; req = $($req -join ', ') })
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
            $conflicts += @{ Path = $rel; Text = (T 'win.install-plan.is-folder-so-it-cannot' @{ rel = $rel }) }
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
                $conflicts += @{ Path = $p; Text = (T 'win.install-plan.belongs-to-old-patch-version' @{ p = $p }) }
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
            $conflicts += @{ Path = $p; Text = (T 'win.install-plan.was-not-installed-by-this' @{ p = $p; outer = $outer }) }
        } elseif ($cls.StartsWith('zombie/mdc/', [System.StringComparison]::OrdinalIgnoreCase)) {
            $conflicts += @{ Path = $p; Text = (T 'win.install-plan.is-leftover-of-older-minidoracat' @{ p = $p }) }
        } else {
            $slash = $cls.LastIndexOf('/')
            if ($slash -gt 0 -and $jarPackages.ContainsKey($cls.Substring(0, $slash))) { $warnings += $p }
        }
    }
    foreach ($p in @(Get-PzoptOverlaps $gameRoot $patched)) {
        $outer = ($p -replace '^pzopt/[^/]+/|\.class$', '').Split('$')[0]
        $conflicts += @{ Path = $p; Text = (T 'win.install-plan.pz-optimization-also-replaces-class' @{ p = ${p}; outer = $outer }) }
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
    Write-Warn2 ((T 'win.foreign-loose-warning.game-folder-has-class-file' @{ count = $(@($paths).Count); v = $(@($paths)[0]) }))
}

function Write-OtherAgentsNote([string[]]$agents) {
    if (@($agents).Count -eq 0) { return }
    Write-Info ((T 'win.other-agents-note.launch-settings-also-load-other') + (@($agents) -join ' '))
    if (@($agents | Where-Object { $_ -match 'pzopt-agent\.jar' }).Count -gt 0) {
        Write-Info (T 'win.other-agents-note.pz-optimization-checked-before-install')
    }
    Write-Info (T 'win.other-agents-note.changing-same-class-as-another')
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
        Write-Info (T 'win.quick-targets.another-mod-already-replaces-game')
    }
    return @($variant)
}

# 叫玩家「全部移除」時的說法：用 zip 裝的有 Uninstall-Patches.bat，用一行指令裝的再貼一次那行指令就會開選單
function Get-RemoveAllHint {
    T 'win.remove-all-hint.use-installer-remove-everything-run'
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
    return (T 'win.app-control-blocked-text.windows-smart-app-control-is' @{ loaderrel = $LOADER_REL })
}

# $Chosen＝計畫卡已經確認過的選擇（@{ MemoryMb }）：不再問、不再印計畫，改印進度與完成說明
# （不能叫 $Plan：PowerShell 變數不分大小寫，下面的 $plan 會蓋掉它）
function Invoke-Install {
    param($Manifest, [string]$PackageDir, [string]$GameRoot, [string[]]$Requested, [bool]$RequestAll, [bool]$Interactive, [bool]$Quick, [hashtable]$Chosen)

    if (-not $RequestAll -and -not $Quick -and @($Requested).Count -eq 0) {
        Fail $EXIT_USAGE (T 'win.install.no-modules-to-install-were')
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
            Fail $EXIT_GAMEDIR (T 'win.install.projectzomboid-jar-was-not-found' @{ gameroot = $GameRoot })
        }
        $jarSha = Get-Sha256 $jarPath
        $wantJar = (Get-Prop $Manifest 'jarSha256').ToLowerInvariant()
        if ($jarSha -ne $wantJar) {
            Fail $EXIT_JAR ((T 'win.install.game-version-mismatch-this-package' @{ gameversion = $(Get-Prop $Manifest 'gameVersion' (T 'win.install.not-specified')) }) +
                [Environment]::NewLine + (T 'win.install.expected-jar-sha256' @{ wantjar = $wantJar }) +
                [Environment]::NewLine + (T 'win.install.actual-jar-sha256' @{ jarsha = $jarSha }))
        }

        $appControl = Get-SmartAppControlState
        if ($appControl -eq 1) {
            Fail $EXIT_APPCONTROL ((Get-AppControlBlockedText) + [Environment]::NewLine +
                (T 'win.install.nothing-was-installed-and-no' @{ removeallhint = $(Get-RemoveAllHint) }))
        } elseif ($appControl -eq 2) {
            Write-Warn2 (T 'win.install.windows-smart-app-control-is' @{ loaderrel = $LOADER_REL; removeallhint = $(Get-RemoveAllHint) })
        }

        # 復原完才讀，state 與 legacy 都必須是「現在」的磁碟狀態
        $state = Read-State $GameRoot
        $legacy = Find-LegacyPackages $Manifest $GameRoot

        $installed = @(Get-InstalledModules $Manifest $state $legacy)

        if ($RequestAll) { $Requested = Get-AllInstallTargets $Manifest $installed }
        if ($Quick) { $Requested = Get-QuickTargets $Manifest $PackageDir $GameRoot $installed }
        if (@($Requested).Count -eq 0) {
            Fail $EXIT_USAGE (T 'win.install.no-modules-to-install-were')
        }

        if ($state -and (Get-Prop $state 'jarSha256')) {
            if ((Get-Prop $state 'jarSha256').ToLowerInvariant() -ne $jarSha) {
                Write-Warn2 (T 'win.install.existing-install-was-made-for')
            }
        }

        $resolved = Resolve-InstallModules $Manifest $installed $Requested
        $targetIds = @($resolved.Modules)
        $null = Assert-PayloadIntact $Manifest $PackageDir
        $jarPackages = Get-JarPackages $jarPath

        $plan = Get-InstallPlan $Manifest $PackageDir $GameRoot $targetIds $state $legacy $launcher $jarPackages

        $sep = T 'win.install.msg'
        if (-not $Chosen) {
            Write-Head (T 'win.install.install-plan')
            Write-Info (T 'win.install.game-folder' @{ gameroot = $GameRoot })
            Write-Info (T 'win.install.package-version-game' @{ packageversion = $(Get-Prop $Manifest 'packageVersion' (T 'win.install.not-specified')); gameversion = $(Get-Prop $Manifest 'gameVersion' '?') })
            Write-Info ((T 'win.install.modules-after-install') + (($targetIds | ForEach-Object { Get-ModuleLabel $Manifest $_ }) -join $sep))
            if ($resolved.Replaced.Count -gt 0) {
                Write-Info ((T 'win.install.replacing') + (($resolved.Replaced | ForEach-Object { Get-ModuleLabel $Manifest $_ }) -join $sep))
            }
            if ($legacy.Packages.Count -gt 0) {
                Write-Info ((T 'win.install.taking-over-old-package') + (($legacy.Packages | ForEach-Object { Get-Prop $_ 'id' }) -join $sep))
            }
            if (Test-LegacyState $state) {
                Write-Info (T 'win.install.removing-loose-class-files-of' @{ packageversion = $(Get-Prop $state 'packageVersion' '0.2.x') })
            }
            Write-Info (T 'win.install.patch-files-launch-option' @{ agentrel = $AGENT_REL; loaderrel = $LOADER_REL; agentarg = $(Get-AgentArg $targetIds) })
        }
        foreach ($r in $plan.Repairs) { Write-Warn2 (T 'win.install.installed-file-does-not-match' @{ r = $r }) }
        Write-ForeignLooseWarning $plan.Warnings
        Write-OtherAgentsNote $launcher.OtherAgents
        if ($chad) { Write-Warn2 (Get-ChadText $chad) }

        if ($plan.Conflicts.Count -gt 0) {
            Write-Head (T 'win.install.conflict-found-stopped-no-files')
            foreach ($c in $plan.Conflicts) { Write-Bad $c.Text }
            $why = T 'win.install.game-folder-has-class-files'
            if (Test-CompatFits $Manifest $PackageDir $GameRoot $installed $Requested $state $legacy $jarPackages) {
                Fail $EXIT_CONFLICT ($why + (T 'win.install.to-use-both-install-compatible'))
            }
            Fail $EXIT_CONFLICT ($why + (T 'win.install.remove-that-mod-completely-with'))
        }
        if ($plan.Tampered.Count -gt 0) {
            Write-Head (T 'win.install.installed-files-were-modified-stopped')
            foreach ($t in $plan.Tampered) { Write-Bad (T 'win.install.does-not-match-install-record' @{ t = $t }) }
            Fail $EXIT_TAMPERED (T 'win.install.check-files-above-manually-then')
        }

        $newMb = Get-MemoryChoice $launcher $Interactive $(if ($Chosen) { [int]$Chosen.MemoryMb } else { -1 })
        if ($newMb) {
            $bytes = New-LauncherBytes $launcher (Get-AgentArg $targetIds) $newMb
            $plan.Writes = @(@($plan.Writes | Where-Object { $_.Path -ne $LAUNCHER_REL }) + @(@{ Path = $LAUNCHER_REL; Bytes = $bytes; Sha = (Get-BytesSha256 $bytes) }))
            if (-not $Chosen) { Write-Info (T 'win.install.game-memory-limit-mb' @{ heapmb = $(Get-HeapMb $launcher.Xmx); newmb = $newMb }) }
        }
        if (-not $Chosen) { Write-Info (T 'win.install.writing-file-removing-file' @{ count = $($plan.Writes.Count); count2 = $($plan.Deletes.Count) }) }

        # 「不需要變更」必須連 state.json 都已經是最終內容才算數。只比對 class 檔的話，
        # 接管內容剛好相同的舊版包、或紀錄裡的指紋／版本過期，都會被當成完工收工，
        # 留下沒有安裝紀錄的遊戲目錄——之後卸載會把它當成無主舊版 patch 而拒絕處理。
        $newState = New-StateObject $jarSha (Get-Prop $Manifest 'packageVersion' '') $Manifest (New-StateModuleEntries $Manifest $targetIds)
        $statePath = Get-FullTargetPath $GameRoot $STATE_REL
        $curStateJson = ''
        if (Test-Path -LiteralPath $statePath -PathType Leaf) { $curStateJson = [System.IO.File]::ReadAllText($statePath) }
        if ($plan.Writes.Count -eq 0 -and $plan.Deletes.Count -eq 0 -and
            (ConvertTo-Json -InputObject $newState -Depth 12) -eq $curStateJson) {
            Write-Good (T 'win.install.already-up-to-date-nothing')
            return
        }

        if ($Chosen) {
            Write-Host ''
            Write-Mark '[OK]' (T 'progress.check') '[1/3] '
            # 修補檔、啟動設定與安裝紀錄在同一筆交易裡寫入，成功才一起報告
            Invoke-PatchTransaction -GameRoot $GameRoot -Writes $plan.Writes -Deletes $plan.Deletes -NewState $newState
            Write-Mark '[OK]' (T 'progress.write') '[2/3] '
            Write-Mark '[OK]' (T 'progress.record') '[3/3] '
            Write-Host ''
            $names = @($targetIds | Where-Object { $_ -ne 'core' } | ForEach-Object {
                    if ($_ -like 'client-fixes-*') { T 'win.done.fixes' @{ variant = (Get-VariantLabel $_) } } else { Get-VariantLabel $_ } })
            Write-Mark '[OK]' (T 'done.installed' @{ modules = ($names -join $sep) })
            if ($newMb) { Write-Mark '[OK]' (T 'done.memory' @{ mb = $newMb }) }
            Write-Info (T 'done.next-steam')
            Write-Info ('  ' + (T 'win.done.bat-note'))
            Write-Indented (T 'done.note-update')
            return
        }
        if ($Interactive) {
            $ans = Read-Answer (T 'win.install.install-now-type-y-and')
            if ($ans -notmatch '^[Yy]') { Write-Info (T 'win.install.cancelled'); return }
        }

        Invoke-PatchTransaction -GameRoot $GameRoot -Writes $plan.Writes -Deletes $plan.Deletes -NewState $newState
        Write-Good (T 'win.install.done-module-installed-you-can' @{ count = $($targetIds.Count) })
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
            $hits += (T 'win.no-unknown-legacy.zombie-mdc-still-has-class')
        }
    }
    if ($hits.Count -eq 0) { return $legacy }
    Write-Head (T 'win.no-unknown-legacy.found-minidoracat-files-that-were')
    foreach ($h in ($hits | Sort-Object -Unique)) { Write-Bad $h }
    Fail $EXIT_CONFLICT (T 'win.no-unknown-legacy.these-files-have-no-state')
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
                Write-Head (T 'win.install.installed-files-were-modified-stopped')
                foreach ($t in $orphanTampered) {
                    Write-Bad (T 'win.uninstall.matches-neither-install-record-nor' @{ t = $t })
                }
                Fail $EXIT_TAMPERED (T 'win.install.check-files-above-manually-then')
            }
            $stateDirPath = Join-Path $GameRoot $STATE_DIRNAME
            $hasStateDir = Test-Path -LiteralPath $stateDirPath -PathType Container
            if ($legacy.Packages.Count -eq 0) {
                if ($orphanWrites.Count -eq 0 -and $orphanDeletes.Count -eq 0 -and $null -eq $state -and -not $hasStateDir) {
                    Write-Info (T 'win.uninstall.no-modules-managed-by-this')
                    return
                }
                # 沒有模組可挑，只能整條拿掉：比照舊版包，非互動要明示 -All（先檢查再印計畫）
                if (-not $RemoveAll -and -not $Interactive) {
                    Fail $EXIT_USAGE (T 'win.uninstall.there-is-no-install-record')
                }
                Write-Head (T 'win.uninstall.removal-plan')
                Write-Info (T 'win.install.game-folder' @{ gameroot = $GameRoot })
                if ($orphanWrites.Count -gt 0) {
                    Write-Info (T 'win.uninstall.there-is-no-install-record-2')
                }
                if ($orphanDeletes.Count -gt 0 -or $hasStateDir) {
                    Write-Info (T 'win.uninstall.removing-remaining-package-files-in' @{ statedirname = $STATE_DIRNAME; count = $($orphanDeletes.Count) })
                }
                if ($Interactive) {
                    $ans = Read-Answer (T 'win.uninstall.remove-now-type-y-and')
                    if ($ans -notmatch '^[Yy]') { Write-Info (T 'win.install.cancelled'); return }
                }
                Invoke-PatchTransaction -GameRoot $GameRoot -Writes $orphanWrites -Deletes $orphanDeletes -NewState $null
                if (Test-Path -LiteralPath $stateDirPath -PathType Container) {
                    Write-Warn2 (T 'win.uninstall.still-has-files-that-are' @{ statedirname = $STATE_DIRNAME; statedirpath = $stateDirPath })
                }
                Write-Good (T 'win.uninstall.done-everything-was-removed-game')
                Write-MemoryKeptNote $launcher
                return
            }
            # loose class 刪了就生效；啟動設定只在還留著本包那一條時一起拿掉
            # 舊版包沒有模組可挑，只能整組移除
            if (-not $RemoveAll -and -not $Interactive) {
                Fail $EXIT_USAGE (T 'win.uninstall.old-package-was-found-it')
            }
            $deletes = @(@($legacy.AdoptedPaths.Keys) + @($orphanDeletes) | Sort-Object -Unique)
            foreach ($p in $deletes) { Assert-NoReparsePoint $GameRoot $p }
            Write-Head (T 'win.uninstall.removal-plan')
            Write-Info (T 'win.install.game-folder' @{ gameroot = $GameRoot })
            Write-Info ((T 'win.uninstall.removing-old-package') + (($legacy.Packages | ForEach-Object { Get-Prop $_ 'id' }) -join (T 'win.install.msg')))
            Write-Info (T 'win.uninstall.deleting-file' @{ count = $($deletes.Count) })
            if ($Interactive) {
                $ans = Read-Answer (T 'win.uninstall.remove-now-type-y-and')
                if ($ans -notmatch '^[Yy]') { Write-Info (T 'win.install.cancelled'); return }
            }
            Invoke-PatchTransaction -GameRoot $GameRoot -Writes $orphanWrites -Deletes $deletes -NewState $null
            if (Test-Path -LiteralPath $stateDirPath -PathType Container) {
                Write-Warn2 (T 'win.uninstall.still-has-files-that-are' @{ statedirname = $STATE_DIRNAME; statedirpath = $stateDirPath })
            }
            Write-Good (T 'win.uninstall.done-old-package-was-removed')
            Write-MemoryKeptNote $launcher
            return
        }

        $installed = @(Get-StateModuleIds $state)
        $legacyState = Test-LegacyState $state
        if ($legacyState -and -not $RemoveAll) {
            # 0.2.x 的 loose class 在 42.22 留下任何一部分都會讓遊戲壞掉，只能整組移除
            if (-not $Interactive) {
                Fail $EXIT_USAGE (T 'win.uninstall.old-0-2-x-loose')
            }
            Write-Warn2 (T 'win.uninstall.old-0-2-x-loose-2')
            $RemoveAll = $true
        }
        if ($RemoveAll) {
            $Requested = @($installed)
        } elseif (@($Requested).Count -eq 0) {
            Fail $EXIT_USAGE (T 'win.uninstall.no-modules-to-remove-were')
        } else {
            $unknown = @($Requested | Where-Object { $installed -notcontains $_ })
            if ($unknown.Count -eq @($Requested).Count) {
                Fail $EXIT_USAGE (T 'win.uninstall.none-of-given-modules-are' @{ unknown = $($unknown -join ', '); installed = $($installed -join ', ') })
            }
            foreach ($u in $unknown) { Write-Warn2 (T 'win.uninstall.module-is-not-installed-skipped' @{ u = $u }) }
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
            Write-Warn2 (T 'win.uninstall.module-is-still-needed-by' @{ r = $r })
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

        $sep = T 'win.install.msg'
        $removing = @($installed | Where-Object { -not $keep.Contains($_) })
        # 互動的全部移除改用「會移除／不會動」清單（契約的 removeall 畫面）；其餘照舊列計畫
        $card = $RemoveAll -and $Interactive
        if (-not $card) {
            Write-Head (T 'win.uninstall.removal-plan')
            Write-Info (T 'win.install.game-folder' @{ gameroot = $GameRoot })
            Write-Info ((T 'win.uninstall.removing-modules') + (($removing | ForEach-Object { "$($_)" }) -join $sep))
            if ($keep.Count -gt 0) { Write-Info ((T 'win.uninstall.keeping-modules') + ($keep -join $sep)) }
            Write-Info (T 'win.uninstall.deleting-file-2' @{ count = $($deletes.Count); v = $(if ($writes.Count -gt 0) { T 'win.uninstall.updating-this-package-launch-option' }) })
        }

        if ($tampered.Count -gt 0) {
            Write-Head (T 'win.install.installed-files-were-modified-stopped')
            foreach ($t in $tampered) { Write-Bad (T 'win.uninstall.does-not-match-install-record' @{ t = $t }) }
            Fail $EXIT_TAMPERED (T 'win.uninstall.check-whether-files-above-are')
        }

        if ($card) {
            Write-Head (T 'removeall.title')
            Write-Info (T 'removeall.will')
            Write-Info ('  ' + (T 'removeall.will-folder'))
            if ($writes.Count -gt 0) { Write-Info ('  ' + (T 'removeall.will-option' @{ launcher = $LAUNCHER_REL })) }
            Write-Info (T 'removeall.keep')
            Write-Info ('  ' + (T 'removeall.keep-game'))
            if ($launcher.Xmx) { Write-Info ('  ' + (T 'removeall.keep-memory' @{ mb = (Get-HeapMb $launcher.Xmx) })) }
            Write-Option ((T 'removeall.key-y') + '    ' + (T 'removeall.key-n'))
            $ans = Read-Answer (T 'removeall.prompt' @{ key = 'Enter' })
            if ($ans -notmatch '^[Yy]') { Write-Info (T 'win.install.cancelled'); return }
        } elseif ($Interactive) {
            $ans = Read-Answer (T 'win.uninstall.remove-now-type-y-and')
            if ($ans -notmatch '^[Yy]') { Write-Info (T 'win.install.cancelled'); return }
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
            Write-Good (T 'win.uninstall.done-removed-module-kept' @{ count = $($removing.Count); count2 = $($keep.Count) })
        } else {
            Write-Good (T 'win.uninstall.done-all-minidoracat-modules-removed')
            Write-MemoryKeptNote $launcher
        }
    } finally {
        Exit-GameRootLock $lock
    }
}

# ---------------------------------------------------------------- 動作：status
function Invoke-Status {
    param($Manifest, [string]$GameRoot)

    Write-Head (T 'win.status.minidoracat-client-patch-status')
    Write-Info (T 'win.install.game-folder' @{ gameroot = $GameRoot })
    if (Test-PendingTransaction $GameRoot) {
        # status 是唯讀的：只報告，不復原（復原要動檔案，得先確認遊戲已關閉）
        Write-Warn2 (T 'win.status.unfinished-install-uninstall-was-detected')
    }
    $launcher = Read-Launcher $GameRoot
    if ($launcher.Problem) { Write-Warn2 $launcher.Problem }

    $jarPath = Join-Path $GameRoot 'projectzomboid.jar'
    $jarSha = $null
    if (Test-Path -LiteralPath $jarPath -PathType Leaf) {
        $jarSha = Get-Sha256 $jarPath
        Write-Styled (T 'win.status.game-jar-sha256' @{ jarsha = $jarSha }) @($jarSha, $UI_COLOR.Detail)
    } else {
        Write-Warn2 (T 'win.status.projectzomboid-jar-not-found')
    }
    if ($launcher.Editable) {
        $mem = if ($launcher.Xmx) { "$(Get-HeapMb $launcher.Xmx) MB" } else { T 'win.status.unknown' }
        Write-Info (T 'win.status.game-memory-limit' @{ mem = $mem })
    }

    $state = Read-State $GameRoot
    $ids = @(Get-StateModuleIds $state)
    if (@($launcher.OursElsewhere).Count -gt 0) {
        Write-Warn2 ((T 'win.status.projectzomboid64-json-has-this-package') + (@($launcher.OursElsewhere) -join ' '))
    }
    if ($ids.Count -eq 0) {
        Write-Info (T 'win.status.install-status-no-modules-installed')
        if (@($launcher.Ours).Count -gt 0) {
            Write-Warn2 ((T 'win.status.projectzomboid64-json-still-has-this') + (@($launcher.Ours) -join ' '))
        }
    } elseif (Test-LegacyState $state) {
        Write-Info (T 'win.status.package-version-old-loose-class' @{ packageversion = $(Get-Prop $state 'packageVersion' (T 'win.install.not-specified')) })
        foreach ($m in (ConvertTo-Array (Get-Prop $state 'modules'))) { Write-Styled "    [$(T 'win.status.old')] $(Get-ModuleName $m (Get-Prop $m 'id') $Manifest) ($(Get-Prop $m 'id')) $(Get-Prop $m 'version' '')" @("($(Get-Prop $m 'id'))", $UI_COLOR.Detail) }
        Write-Warn2 (T 'win.status.this-is-old-0-2')
    } else {
        Write-Info (T 'win.status.package-version' @{ packageversion = $(Get-Prop $state 'packageVersion' (T 'win.install.not-specified')) })
        $filesOk = $true
        foreach ($key in $PACKAGE_FILES.Keys) {
            $full = Get-FullTargetPath $GameRoot $PACKAGE_FILES[$key]
            if (-not (Test-Path -LiteralPath $full -PathType Leaf) -or
                (Get-Sha256 $full) -ne ([string](Get-Prop (Get-Prop $state $key) 'sha256')).ToLowerInvariant()) { $filesOk = $false }
        }
        $jarOk = -not $jarSha -or ([string](Get-Prop $state 'jarSha256')).ToLowerInvariant() -eq $jarSha
        $expected = Get-AgentArg $ids
        $argOk = @($launcher.Ours).Count -eq 1 -and @($launcher.Ours)[0] -ceq $expected
        $mark = if ($filesOk -and $jarOk -and $argOk) { T 'win.status.ok' } elseif (-not $filesOk) { T 'win.status.problem-patch-file-missing-or' } else { T 'win.status.not-active' }
        $markColor = if ($filesOk -and $jarOk -and $argOk) { $UI_COLOR.Ok } elseif (-not $filesOk) { $UI_COLOR.Bad } else { $UI_COLOR.Warn }
        foreach ($m in (ConvertTo-Array (Get-Prop $state 'modules'))) {
            $id = Get-Prop $m 'id'
            $line = T 'win.status.installed' @{ name = $(Get-ModuleName $m $id $Manifest); id = $id; version = $(Get-Prop $m 'version' ''); mark = $mark }
            Write-Styled $line @(([regex]::Match($line, '\[[^\]]+\]')).Value, $UI_COLOR.Ok, "($id)", $UI_COLOR.Detail, $mark, $markColor)
        }
        if (-not $filesOk) {
            Write-Warn2 (T 'win.status.or-is-missing-or-does' @{ agentrel = $AGENT_REL; loaderrel = $LOADER_REL })
        }
        if (-not $jarOk) {
            Write-Warn2 (T 'win.status.game-has-been-updated-projectzomboid')
        }
        if (@($launcher.Ours).Count -eq 0 -and $launcher.Editable) {
            Write-Warn2 (T 'win.status.installed-but-not-active-projectzomboid64')
        } elseif (-not $argOk -and $launcher.Editable) {
            Write-Warn2 ((T 'win.status.launch-option-does-not-match') + (@($launcher.Ours) -join ' '))
        } elseif ($argOk -and $filesOk -and $jarOk) {
            Write-Styled (T 'win.status.active-yes' @{ expected = $expected }) @($expected, $UI_COLOR.Detail)
        }
        if (@($launcher.Ours).Count -gt 0 -and (Get-SmartAppControlState) -eq 1) {
            Write-Warn2 ((Get-AppControlBlockedText) + (T 'win.status.to-make-game-start-again' @{ removeallhint = $(Get-RemoveAllHint) }))
        }
    }
    $jarPackages = if ($jarSha) { Get-JarPackages $jarPath } else { @{} }
    $loose = Get-StateLooseFiles $state
    $foreign = $null   # $null＝讀不到：狀態照印，只是不能說相容版沒有衝突
    try {
        $foreign = @(Get-LooseClasses $GameRoot $jarPackages | Where-Object { -not $loose.ContainsKey($_) })
        Write-ForeignLooseWarning @($foreign | Where-Object {
                $c = $_ -replace '\.class$', ''; $s = $c.LastIndexOf('/')
                $s -gt 0 -and $jarPackages.ContainsKey($c.Substring(0, $s)) })
    } catch { $script:FailCode = $null; Write-Warn2 $_.Exception.Message }
    Write-OtherAgentsNote $launcher.OtherAgents
    $chad = Get-ChadState $GameRoot $launcher
    if ($chad) { Write-Warn2 (Get-ChadText $chad) }

    if ($Manifest) {
        # 0.2.x 的舊版安裝不是這個包裝的，清單裡不標成已安裝
        $installed = if ($state -and -not (Test-LegacyState $state)) { @(Get-StateModuleIds $state) } else { @() }
        $pzopt = @()
        try {
            if ($installed.Count -gt 0) { $pzopt = @(Get-PzoptOverlaps $GameRoot (Get-PatchedClassSet $Manifest $installed)) }
            if ($pzopt.Count -gt 0) {
                $hasFullFix = @($installed | Where-Object { $_ -like 'client-fixes-*' -and $_ -ne 'client-fixes-compat' }).Count -gt 0
                $compatOk = $false
                if ($hasFullFix -and $null -ne $foreign -and (Get-Module $Manifest 'client-fixes-compat')) {
                    $swapped = @($installed | ForEach-Object { if ($_ -like 'client-fixes-*') { 'client-fixes-compat' } else { $_ } })
                    $compatSet = Get-PatchedClassSet $Manifest $swapped
                    # 別人的 loose class 也會讓相容版裝不上（和安裝時同一套判斷）
                    $blocked = @($foreign | Where-Object { $_ -like 'zombie/mdc/*' -or $compatSet.ContainsKey(($_ -replace '\.class$', '').Split('$')[0]) })
                    $compatOk = $blocked.Count -eq 0 -and @(Get-PzoptOverlaps $GameRoot $compatSet).Count -eq 0
                }
                if ($compatOk) {
                    Write-Warn2 (T 'win.status.pz-optimization-also-replaces-classes' @{ pzopt = $($pzopt[0]) })
                } else {
                    Write-Warn2 (T 'win.status.pz-optimization-also-replaces-classes-2' @{ pzopt = $($pzopt[0]) })
                }
            }
        } catch { $script:FailCode = $null; Write-Warn2 $_.Exception.Message }
        Write-Info (T 'win.status.this-package-offers-game' @{ packageversion = $(Get-Prop $Manifest 'packageVersion' (T 'win.install.not-specified')); gameversion = $(Get-Prop $Manifest 'gameVersion' '?') })
        foreach ($m in (ConvertTo-Array (Get-Prop $Manifest 'modules'))) {
            $id = Get-Prop $m 'id'
            $tag = if ($installed -contains $id) { T 'win.status.installed-2' } else { T 'win.status.available' }
            $grp = Get-Prop $m 'exclusiveGroup'
            $grpTxt = if ($grp) { T 'win.status.group-pick-one' @{ grp = $grp } } else { '' }
            Write-Styled "    [$tag] $(Get-ModuleName $m $id) ($id) $(Get-Prop $m 'version' '')$grpTxt" @("[$tag]", $(if ($installed -contains $id) { $UI_COLOR.Ok }), "($id)", $UI_COLOR.Detail, $grpTxt, $UI_COLOR.Detail)
        }
        if ($jarSha) {
            if ($jarSha -ne (Get-Prop $Manifest 'jarSha256' '').ToLowerInvariant()) {
                Write-Warn2 (T 'win.status.current-game-version-does-not')
            }
            $legacy = Find-LegacyPackages $Manifest $GameRoot
            foreach ($lp in $legacy.Packages) {
                Write-Info (T 'win.status.old-package-found-can-be' @{ id = $(Get-Prop $lp 'id'); v = $((ConvertTo-Array (Get-Prop $lp 'modules')) -join (T 'win.install.msg')) })
            }
        }
    } else {
        Write-Info (T 'win.status.no-manifest-json-found-this')
    }
}

# ---------------------------------------------------------------- 動作：調整遊戲記憶體上限（主選單 [5]）
# 主選單 [5] 那一行；讀不到或認不得都只說無法判斷（主選單不因此失敗）
function Get-MemoryMenuLine([string]$gameRoot, [int]$ramGb) {
    $cur = $null
    try {
        $l = Read-Launcher $gameRoot
        if ($l.Editable -and $l.Xmx) { $cur = Get-HeapMb $l.Xmx }
    } catch { $script:FailCode = $null }
    if ($null -eq $cur) { return (T 'menu.item-5-unknown') }
    $rec = Get-RecommendedMb $ramGb
    if ($rec) { return (T 'menu.item-5' @{ current = $cur; suggested = $rec }) }
    return (T 'menu.item-5-nosuggest' @{ current = $cur })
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
        if (-not $launcher.Editable) { Fail $EXIT_CONFLICT ((T 'win.memory.cannot-change-memory-limit') + $launcher.Problem) }
        if (-not $launcher.Xmx) {
            Fail $EXIT_CONFLICT (T 'win.memory.projectzomboid64-json-has-no-memory')
        }
        $cur = Get-HeapMb $launcher.Xmx
        $rec = Get-RecommendedMb $RamGb
        Write-Head (T 'win.memory.change-game-memory-limit')
        Write-Info (T 'win.memory.game-can-use-at-most' @{ cur = $cur; xmx = $($launcher.Xmx) })
        if ($rec) { Write-Info (T 'win.memory.this-pc-has-about-gb' @{ ramgb = $RamGb; rec = $rec }) }
        elseif ($RamGb -gt 0) { Write-Info (T 'win.memory.this-pc-has-about-gb-2' @{ ramgb = $RamGb }) }
        Write-Info (T 'win.memory.it-is-game-own-setting' @{ vanillamemorymb = $VANILLA_MEMORY_MB })
        # 2026-10-20 實測：PZ_Optimization 啟動時會自己改寫這個 json 的 -Xmx（gcHeap=auto）
        $hasPzoptAgent = @($launcher.OtherAgents | Where-Object { $_ -match 'pzopt-agent\.jar' }).Count -gt 0 -or
            (Test-Path -LiteralPath (Join-Path $GameRoot 'pzopt\agent\pzopt-agent.jar') -PathType Leaf)
        if ($launcher.Pzopt -or $hasPzoptAgent -or @($launcher.VmArgs | Where-Object { $_ -like '-Dpzopt.*' }).Count -gt 0) {
            Write-Warn2 (T 'win.memory.pz-optimization-was-detected-it')
        }
        $opts = @('0')
        if ($rec) { Write-Option (T 'win.memory.1-use-recommended-mb' @{ rec = $rec }); $opts += '1' }
        Write-Option (T 'win.memory.2-enter-custom-value')
        Write-Option (T 'win.memory.3-restore-default-mb' @{ vanillamemorymb = $VANILLA_MEMORY_MB })
        Write-Option (T 'win.memory.0-back')
        $opts += '2', '3'
        $c = Read-Choice (T 'win.memory.type-number-and-press-enter') $opts
        if ($c -eq '0') { return }
        $mb = if ($c -eq '1') { $rec } else { $VANILLA_MEMORY_MB }
        if ($c -eq '2') {
            Write-Info (T 'win.memory.enter-whole-number-of-mb' @{ vanillamemorymb = $VANILLA_MEMORY_MB })
            while ($true) {
                $ans = Read-Answer 'MB'
                if ($null -eq $ans -or $ans.Trim() -eq '') { Write-Info (T 'win.install.cancelled'); return }
                $ans = $ans.Trim()
                if ($ans -notmatch '^[0-9]{1,7}$' -or [int]$ans -lt $VANILLA_MEMORY_MB) {
                    $why = T 'win.memory.enter-whole-number-of-mb-2' @{ vanillamemorymb = $VANILLA_MEMORY_MB }
                } elseif ($RamGb -gt 0 -and [int]$ans -gt $RamGb * 1024) {
                    $why = T 'win.memory.this-pc-has-only-about' @{ ramgb = $RamGb; ramgb2 = $($RamGb * 1024) }
                } else { $why = Get-MemoryBlocker $launcher ([int]$ans) }
                if (-not $why) { $mb = [int]$ans; break }
                Write-Bad $why
            }
        } else {
            $why = Get-MemoryBlocker $launcher $mb
            if ($why) { Fail $EXIT_CONFLICT $why }
        }
        if ($mb -eq $cur) { Write-Good (T 'win.memory.it-is-already-mb-nothing' @{ cur = $cur }); return }
        Write-Info (T 'win.memory.game-memory-limit-mb' @{ cur = $cur; mb = $mb })
        # shortcut: 「過半」是經驗值（建議值表最高是 RAM 的 37.5%），沒實測；有玩家回報再調
        if ($c -eq '2' -and $RamGb -gt 0 -and $mb -gt $RamGb * 512) {
            Write-Warn2 (T 'win.memory.mb-is-more-than-half' @{ mb = $mb; ramgb = $RamGb })
        }
        $ans = Read-Answer (T 'win.memory.change-it-now-type-y')
        if ($ans -notmatch '^[Yy]') { Write-Info (T 'win.install.cancelled'); return }
        $bytes = New-LauncherBytes $launcher $null $mb -KeepOurs
        $jsonPath = Get-FullTargetPath $GameRoot $LAUNCHER_REL
        try { Publish-File -path $jsonPath -bytes $bytes -ExpectedSha (Get-BytesSha256 $bytes) }
        catch {
            if (-not (Test-Path -LiteralPath $jsonPath -PathType Leaf)) {
                Fail $EXIT_INTERNAL ((T 'win.memory.projectzomboid64-json-is-gone-verify') + $_.Exception.Message)
            }
            Fail $EXIT_INTERNAL ((T 'win.memory.could-not-write-projectzomboid64-json') + $_.Exception.Message)
        }
        Write-Good (T 'win.memory.done-game-memory-limit-is' @{ mb = $mb })
    } finally {
        Exit-GameRootLock $lock
    }
}

# ---------------------------------------------------------------- 互動選單
# Read-Host 會在提示後面自己加「: 」；共用目錄的提示（menu.prompt 等）是給 Java／bash 原樣印的，
# 結尾已有冒號，不去掉會變成「Enter：:」
function Read-Answer([string]$prompt) {
    return Read-Host ($prompt -replace '\s*[:：]\s*$', '')
}

function Read-Choice([string]$prompt, [string[]]$valid, [string]$default = '') {
    while ($true) {
        $ans = (Read-Answer $prompt).Trim()
        if ($ans -eq '' -and $default) { return $default }
        if ($valid -contains $ans) { return $ans }
        Write-Bad (T 'win.choice.please-enter' @{ valid = $($valid -join ' / ') })
    }
}

function Select-UninstallModules([string[]]$installed) {
    Write-Head (T 'win.uninstall-modules.which-patches-do-you-want')
    $names = @{ 'core' = (T 'win.uninstall-modules.core-components'); 'client-fixes-standard' = (T 'win.uninstall-modules.client-fixes-standard'); 'client-fixes-lowmem' = (T 'win.uninstall-modules.client-fixes-low-memory'); 'client-fixes-compat' = (T 'win.uninstall-modules.client-fixes-compatible'); 'profiler' = (T 'win.uninstall-modules.devprofiler-developer-tool') }
    $i = 0
    foreach ($id in $installed) { $i++; $label = if ($names.ContainsKey($id)) { $names[$id] } else { $id }; Write-Option "  [$i] $label" }
    Write-Option (T 'win.uninstall-modules.remove-everything')
    Write-Option (T 'win.memory.0-back')
    while ($true) {
        $ans = (Read-Answer (T 'win.uninstall-modules.type-or-number-and-press')).Trim()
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
        Write-Bad (T 'win.uninstall-modules.invalid-input-please-try-again')
    }
}

# ---------------------------------------------------------------- 主選單：狀態摘要
# 遊戲 jar 的雜湊（約 65 MB、0.1 秒）主選單每次重畫都要，同一次執行只算一次。
# shortcut: 選單開著時 Steam 更新了遊戲就看不到，重開安裝器才重算；安裝本身照樣自己重算，不受影響
$script:JarShaCache = @{}
function Get-CachedJarSha([string]$gameRoot) {
    if (-not $script:JarShaCache.ContainsKey($gameRoot)) {
        $p = Join-Path $gameRoot 'projectzomboid.jar'
        $script:JarShaCache[$gameRoot] = if (Test-Path -LiteralPath $p -PathType Leaf) { Get-Sha256 $p } else { $null }
    }
    return $script:JarShaCache[$gameRoot]
}

# 安裝包版本：去掉開頭的 v、以 . 分段逐段比數字；任一邊不是這種形狀就回 $null（不說誰新）
function Compare-PackageVersion([string]$a, [string]$b) {
    $x = $a -replace '^[vV]', ''
    $y = $b -replace '^[vV]', ''
    if ($x -notmatch '^\d{1,9}(\.\d{1,9})*$' -or $y -notmatch '^\d{1,9}(\.\d{1,9})*$') { return $null }
    $xs = $x.Split('.'); $ys = $y.Split('.')
    for ($i = 0; $i -lt [Math]::Max($xs.Count, $ys.Count); $i++) {
        $u = if ($i -lt $xs.Count) { [int]$xs[$i] } else { 0 }
        $v = if ($i -lt $ys.Count) { [int]$ys[$i] } else { 0 }
        if ($u -ne $v) { if ($u -gt $v) { return 1 } else { return -1 } }
    }
    return 0
}

function Get-VariantLabel([string]$id) {
    switch ($id) {
        'client-fixes-standard' { return (T 'variant.standard') }
        'client-fixes-lowmem' { return (T 'variant.lowmem') }
        'client-fixes-compat' { return (T 'variant.compat') }
        'profiler' { return 'DevProfiler' }
    }
    return $id
}

# 主選單標題下的狀態、說明、建議（契約 §6）。判斷和 Invoke-Status 同一套（檔案、遊戲 jar、啟動參數）；
# 只讀：不復原、不拿鎖、不建 .mdc-patches。回傳 @{ Mark; Sum; Next; Why }
function Get-MenuSummary($Manifest, [string]$GameRoot) {
    $s = { param($mark, $sum, $next, $why) @{ Mark = $mark; Sum = $sum; Next = $next; Why = $why } }
    try {
        if (Test-PendingTransaction $GameRoot) { return (& $s '[!]' (T 'status.sum-pending') (T 'status.next-details')) }
        $unreadable = & $s '[!]' (T 'win.summary.unreadable') (T 'status.next-details')
        $broken = & $s '[X]' (T 'status.sum-broken') (T 'status.next-repair') (T 'status.why-broken')
        $state = Read-State $GameRoot
        $ids = @(Get-StateModuleIds $state)
        $launcher = Read-Launcher $GameRoot
        if ($launcher.Problem) { return $unreadable }
        # 其他區段（例如 windows.*.vmArgs）還有本包參數：按 1 會被擋（Assert-NoOursElsewhere），不能建議按 1
        if (@($launcher.OursElsewhere).Count -gt 0) { return (& $s '[X]' (T 'status.sum-elsewhere') (T 'status.next-details')) }
        # 強制模式的「智慧型應用程式控制」會擋下沒簽章的載入器，有本包參數遊戲就開不起來（和 [4] 的條件相同）。
        # 要在任何建議按 1 的返回之前：按 1 重裝會以代碼 11 被擋
        if (@($launcher.Ours).Count -gt 0 -and (Get-SmartAppControlState) -eq 1) { return (& $s '[X]' (T 'win.summary.app-control') (T 'status.next-details')) }
        # 沒有紀錄卻有自家參數：遊戲會去載不存在的修補檔
        if ($ids.Count -eq 0) {
            if (@($launcher.Ours).Count -gt 0) { return $broken }
            return (& $s '[i]' (T 'status.sum-none') (T 'status.next-install'))
        }
        if (Test-LegacyState $state) { return (& $s '[!]' (T 'status.sum-legacy') (T 'status.next-update')) }
        foreach ($key in $PACKAGE_FILES.Keys) {
            $full = Get-FullTargetPath $GameRoot $PACKAGE_FILES[$key]
            if (-not (Test-Path -LiteralPath $full -PathType Leaf) -or
                (Get-Sha256 $full) -ne ([string](Get-Prop (Get-Prop $state $key) 'sha256')).ToLowerInvariant()) {
                return $broken
            }
        }
        # 遊戲 jar 讀不到就不能比對，當成讀不懂，不可略過比對報 [OK]
        $jarSha = Get-CachedJarSha $GameRoot
        if (-not $jarSha) { return $unreadable }
        $pkgJar = if ($Manifest) { ([string](Get-Prop $Manifest 'jarSha256')).ToLowerInvariant() } else { '' }
        if (([string](Get-Prop $state 'jarSha256')).ToLowerInvariant() -ne $jarSha) {
            # 只有安裝包正好對應現在的遊戲才建議按 1；否則等新修補
            $next = if ($pkgJar -eq $jarSha) { T 'status.next-reinstall' } else { T 'status.next-wait' @{ game = (Get-Prop $Manifest 'gameVersion' '?') } }
            return (& $s '[!]' (T 'status.sum-game-changed') $next (T 'status.why-game-changed'))
        }
        if (-not (@($launcher.Ours).Count -eq 1 -and @($launcher.Ours)[0] -ceq (Get-AgentArg $ids))) {
            return (& $s '[!]' (T 'status.sum-off') (T 'status.next-reapply') (T 'status.why-off'))
        }
        $old = [string](Get-Prop $state 'packageVersion' '')
        $variant = @($ids | Where-Object { $_ -like 'client-fixes-*' })[0]
        if (-not $variant) { $variant = @($ids | Where-Object { $_ -ne 'core' })[0] }
        if (-not $variant) { $variant = 'core' }
        $active = T 'status.sum-active' @{ variant = (Get-VariantLabel $variant); version = $old }
        if ($Manifest) {
            $new = [string](Get-Prop $Manifest 'packageVersion' '')
            $cmp = Compare-PackageVersion $new $old
            if ($pkgJar -ne $jarSha) {
                # 修補仍然有效，只是這個安裝包是給別的遊戲版本的：不建議按 1；安裝器比已裝的舊就提醒取得最新的
                if ($cmp -eq -1) { return (& $s '[OK]' $active (T 'status.next-play') (T 'status.why-older-installer' @{ new = $new })) }
                return (& $s '[OK]' $active (T 'status.next-play') (T 'status.why-other-game' @{ version = $new; game = (Get-Prop $Manifest 'gameVersion' '?') }))
            }
            if ($cmp -eq 1) { return (& $s '[!]' (T 'status.sum-outdated' @{ new = $new; old = $old }) (T 'status.next-update')) }
            if ($cmp -eq -1) { return (& $s '[i]' (T 'status.sum-newer' @{ old = $old; new = $new }) (T 'status.next-newer')) }
        }
        return (& $s '[OK]' $active (T 'status.next-play'))
    } catch {
        # 安裝紀錄或啟動設定讀不懂：主選單照樣能用，細節看 [4]
        $script:FailCode = $null
        return (& $s '[!]' (T 'win.summary.unreadable') (T 'status.next-details'))
    }
}

# 「狀態：」這類標籤後面接文字：中文全形冒號後不加空白，其他語言加一個
function Join-Label([string]$label, [string]$text) {
    if ($label -match '[\x00-\x7F]$') { return "$label $text" }
    return "$label$text"
}

# 「建議」那一行對應的主選單按鍵（上綠色）；直接啟動遊戲、取得新安裝器、等新版這類沒有按鍵的不標
function Get-NextKey([string]$next) {
    foreach ($k in 'status.next-install', 'status.next-update', 'status.next-reapply', 'status.next-reinstall', 'status.next-repair') { if ($next -ceq (T $k)) { return '1' } }
    if ($next -ceq (T 'status.next-details')) { return '4' }
    return ''
}

# 印摘要，回傳建議的按鍵
function Write-MenuSummary($Manifest, [string]$GameRoot) {
    $s = Get-MenuSummary $Manifest $GameRoot
    $label = T 'menu.label-status'
    Write-Mark $s.Mark $s.Sum $(if ($label -match '[\x00-\x7F]$') { "$label " } else { $label })
    if ($s.Why) { Write-Indented (Join-Label (T 'menu.label-why') $s.Why) }
    Write-Info (Join-Label (T 'menu.label-next') $s.Next)
    return (Get-NextKey $s.Next)
}

# ---------------------------------------------------------------- 主選單 [L]：語言
$LANG_CODES = @('CH', 'CN', 'EN', 'JP', 'KO', 'RU', 'ES', 'PTBR', 'TR', 'FR', 'PL', 'DE')
$LANG_NAME_KEY = @{ CH = 'lang.name.ch'; CN = 'lang.name.cn'; EN = 'lang.name.en'; JP = 'lang.name.jp'; KO = 'lang.name.ko'; RU = 'lang.name.ru'
    ES = 'lang.name.es'; PTBR = 'lang.name.ptbr'; TR = 'lang.name.tr'; FR = 'lang.name.fr'; PL = 'lang.name.pl'; DE = 'lang.name.de' }

# 12 語清單：輸入編號或代碼就記住並切換；[A] 刪掉記住的語言、回到跟隨系統；[0] 不變
function Invoke-LanguageMenu {
    while ($true) {
        Write-Head (T 'lang.title')
        $name = T $LANG_NAME_KEY[$script:UiLang]
        # 按過 [A] 就是跟隨系統，即使記住檔刪不掉
        if ($script:LangExplicit -or (-not $script:LangForgotten -and (Read-MdcSavedLang))) { Write-Info (T 'lang.current' @{ name = $name }) }
        else { Write-Info (T 'lang.current-auto' @{ name = $name }) }
        Write-Info ''
        for ($i = 0; $i -lt $LANG_CODES.Count; $i++) {
            # 只對齊 ASCII 的編號與代碼欄，母語名稱放最後
            Write-Option ("[$($i + 1)]".PadLeft(4) + ' ' + $LANG_CODES[$i].PadRight(6) + (T $LANG_NAME_KEY[$LANG_CODES[$i]]))
        }
        Write-Option (' ' + (T 'lang.auto'))
        Write-Option (' ' + (T 'lang.back'))
        $raw = (Read-Answer (T 'lang.prompt')).Trim()
        $ans = $raw.ToUpperInvariant()
        if ($ans -eq '0') { return }
        if ($ans -eq 'A') {
            $f = Get-MdcLangFile
            if ($f) { try { [System.IO.File]::Delete($f) } catch { } }
            $script:LangExplicit = $false
            $script:LangForgotten = $true
            # 不用 Resolve-MdcLang：刪不掉時它會再讀回同一份記住檔
            Set-MdcLang (Get-MdcSystemLang)
            return
        }
        if ($ans -eq 'ZH') { $ans = 'CH' }   # 舊代碼
        $code = $null
        if ($ans -match '^[0-9]{1,2}$' -and [int]$ans -ge 1 -and [int]$ans -le $LANG_CODES.Count) { $code = $LANG_CODES[[int]$ans - 1] }
        elseif (Test-MdcLangCode $ans) { $code = $ans }
        if ($code) {
            # 記不住（寫不進去）也是這次手動選的
            Save-MdcLang $code
            $script:LangExplicit = $true
            $script:LangForgotten = $false
            Set-MdcLang $code
            return
        }
        Write-Mark '[X]' (T 'common.invalid-choice' @{ input = $raw })
    }
}

# ---------------------------------------------------------------- 主選單 [1]：計畫卡
# 代碼 4 的畫面：依原因說明，[R] 用和安裝同一套檢查（目錄鎖＋行程）重查，通過回 $true；[0] 回 $false
function Wait-GameClosed([string]$GameRoot, [string]$detail) {
    while ($true) {
        $reason = $script:RunningReason
        if ($reason -eq 'locked') {
            # 遊戲本身開著也會鎖住 exe：行程檢查找得到遊戲就說「遊戲正在執行」
            try { Assert-GameNotRunning $GameRoot } catch { $script:FailCode = $null; $reason = $script:RunningReason; $detail = $_.Exception.Message }
        }
        if ($reason -eq 'game') { $what = T 'err.running.game'; $next = T 'err.running.game-next' }
        elseif ($reason -eq 'locked') { $what = T 'err.running.locked'; $next = T 'err.running.locked-next' }
        else { $what = T 'err.running.unknown'; $next = T 'err.running.unknown-next' @{ detail = $detail } }
        Write-Host ''
        Write-Mark '[X]' (T 'win.plan.not-installed' @{ reason = $what })
        Write-Info (T 'err.nothing-changed')
        Write-Indented $next
        Write-Option ((T 'err.key-retry') + '  ' + (T 'err.key-back'))
        Write-Info (T 'err.code' @{ code = $EXIT_RUNNING })
        while ($true) {
            $ans = (Read-Answer (T 'err.prompt-retry' @{ key = 'Enter' })).Trim()
            if ($ans -eq '0') { return $false }
            if ($ans -match '^[Rr]$') { break }
            Write-Mark '[X]' (T 'common.invalid-choice' @{ input = $ans })
        }
        try {
            $lock = Enter-GameRootLock $GameRoot
            try { Assert-GameNotRunning $GameRoot } finally { Exit-GameRootLock $lock }
            return $true
        } catch {
            if ($script:FailCode -ne $EXIT_RUNNING) { throw }
            $script:FailCode = $null
            $detail = $_.Exception.Message
        }
    }
}

# 版本與記憶體先依這台電腦選好：已裝的版本 > 記憶體 32 GB 以上標準版、其餘（含查不到）省記憶體版；
# 完整版撞到別的 MOD 而相容版裝得上就相容版。記憶體上限低於建議值就預選調高。[V] [M] [D] 改選擇，[Y] 才動檔案。
function Invoke-PlanCard {
    param($Manifest, [string]$PackageDir, [string]$GameRoot, [int]$RamGb, [bool]$InMenu = $true)
    # 啟動設定有 Chad Optimizer 時先擋（權威檢查在 Invoke-Install 的鎖內；這裡讀不到就交給它）
    $l = $null
    try { $l = Read-Launcher $GameRoot } catch { $script:FailCode = $null }
    $chad = if ($l) { Get-ChadState $GameRoot $l }
    if ($chad -and $chad.Level -eq 'active') { Fail $EXIT_CONFLICT (Get-ChadText $chad -Install) }

    $variants = @((ConvertTo-Array (Get-Prop $Manifest 'modules')) | ForEach-Object { Get-Prop $_ 'id' } | Where-Object { $_ -like 'client-fixes-*' })
    $hasProfiler = [bool](Get-Module $Manifest 'profiler')
    $installed = @()
    $oldVer = ''
    try {
        $st = Read-State $GameRoot
        $oldVer = [string](Get-Prop $st 'packageVersion' '')
        $installed = @(Get-InstalledModules $Manifest $st (Find-LegacyPackages $Manifest $GameRoot))
    } catch { $script:FailCode = $null }
    $newVer = [string](Get-Prop $Manifest 'packageVersion' '')
    $variant = @($installed | Where-Object { $variants -contains $_ })[0]
    $why = $null
    if (-not $variant -and $variants.Count -gt 0) {
        $variant = if ($RamGb -ge 32) { 'client-fixes-standard' } else { 'client-fixes-lowmem' }
        if ($variants -notcontains $variant) { $variant = $variants[0] }
        $why = if ($RamGb -gt 0) { T 'plan.variant-why-ram' @{ gb = $RamGb } } else { T 'plan.variant-why-unknown' }
    }
    if ($variant -and $variant -ne 'client-fixes-compat' -and $variants -contains 'client-fixes-compat') {
        $clash = @(Get-CompatAdvice $Manifest $PackageDir $GameRoot @($variant))
        if ($clash.Count -gt 0) {
            $variant = 'client-fixes-compat'
            $mod = if ($clash[0].Path -like 'pzopt/*') { 'PZ_Optimization' } else { $clash[0].Path }
            $why = T 'plan.variant-why-clash' @{ mod = $mod }
        }
    }
    # 已裝的 DevProfiler 安裝時一律保留（安裝是「加裝」），[D] 只給還沒裝的時候；包裡只有它就直接裝它
    $profilerKept = $installed -contains 'profiler'
    $addProfiler = $hasProfiler -and -not $variant -and -not $profilerKept
    $cur = if ($l -and $l.Editable -and $l.Xmx) { Get-HeapMb $l.Xmx } else { 0 }
    $rec = Get-RecommendedMb $RamGb
    # 遊戲版本不符就不出計畫卡：直接交給 Invoke-Install 說明（代碼 5）
    $showCard = (Get-CachedJarSha $GameRoot) -eq ([string](Get-Prop $Manifest 'jarSha256')).ToLowerInvariant()
    # -MemoryMb 指定了就照它寫（Get-MemoryChoice 的 MemoryTarget 分支）：卡片顯示目標值、不給 [M]；
    # 沒有 -Xmx 或會開不起來就先以代碼 7 停下，不出卡片
    $target = [int]$script:MemoryTarget
    if ($showCard -and $target -and $l -and -not $l.Problem) { $null = Get-MemoryChoice $l $true }
    # 初始堆積（-Xms、-XX:InitialHeapSize）擋著時不提議調高
    $canRaise = -not $target -and $cur -gt 0 -and $rec -gt $cur -and -not (Get-MemoryBlocker $l $rec)
    $mb = if ($canRaise) { $rec } else { 0 }

    while ($true) {
        $ans = 'Y'
        if ($showCard) {
            Write-Head (T 'plan.title')
            Write-Info (T 'plan.versions-match' @{ game = (Get-Prop $Manifest 'gameVersion' '?'); version = $newVer })
            # 跑到舊的離線包：照裝，但先講清楚會降版（和主選單摘要同一個比較）
            if ($oldVer -and (Compare-PackageVersion $newVer $oldVer) -eq -1) { Write-Warn2 (T 'plan.downgrade' @{ old = $oldVer; new = $newVer }) }
            if ($variant) {
                Write-Info (T 'plan.variant' @{ variant = (Get-VariantLabel $variant) })
                if ($why) { Write-Indented $why '  ' }
            }
            # 有沒有辨識出 -Xmx 才是判斷（-Xmx0m 讀到 0 也算有現值），和寫入分支一致；啟動設定讀不懂時不讀現值（同 Java）
            if ($target -and $l -and -not $l.Problem -and $l.Xmx) {
                $now = Get-HeapMb $l.Xmx
                if ($target -ne $now) {
                    Write-Info (T 'plan.memory-raise' @{ from = $now; to = $target })
                    Write-Indented (T 'plan.memory-raise-note') '  '
                } else { Write-Info (T 'plan.memory-keep' @{ current = $now }) }
            } elseif ($canRaise -and $mb) {
                Write-Info (T 'plan.memory-raise' @{ from = $cur; to = $mb })
                Write-Indented (T 'plan.memory-raise-note') '  '
            } elseif ($canRaise) {
                Write-Info (T 'plan.memory-keep' @{ current = $cur })
            }
            if ($addProfiler -or $profilerKept) { Write-Info (T 'plan.devprof') }
            Write-Indented (T 'plan.changes' @{ launcher = $LAUNCHER_REL })
            Write-Info (T 'plan.untouched')
            Write-Option ((T 'plan.key-y') + $(if ($variants.Count -gt 1) { '    ' + (T 'plan.key-v') })) 'Y'
            if ($canRaise) { Write-Option $(if ($mb) { T 'plan.key-m-keep' @{ current = $cur } } else { T 'plan.key-m-raise' @{ to = $rec } }) }
            if ($hasProfiler -and $variant -and -not $profilerKept) { Write-Option $(if ($addProfiler) { T 'plan.key-d-drop' } else { T 'plan.key-d-add' }) }
            Write-Option (T 'plan.key-n')
            $ans = (Read-Answer (T 'plan.prompt' @{ key = 'Enter' })).Trim().ToUpperInvariant()
        }
        if ($ans -eq 'Y') {
            $req = @()
            if ($variant) { $req += $variant }
            # 包裡只有 DevProfiler 而且已裝：照樣交給安裝（回「已是最新」），不是代碼 2
            if ($addProfiler -or (-not $variant -and $profilerKept)) { $req += 'profiler' }
            try {
                # 沒出卡片就沒有人按過 Y：走一般流程（印計畫、問要不要裝；版本不符照舊代碼 5）
                if ($showCard) { Invoke-Install -Manifest $Manifest -PackageDir $PackageDir -GameRoot $GameRoot -Requested $req -RequestAll $false -Interactive $true -Chosen @{ MemoryMb = $mb } }
                else { Invoke-Install -Manifest $Manifest -PackageDir $PackageDir -GameRoot $GameRoot -Requested $req -RequestAll $false -Interactive $true }
                return
            } catch {
                # 不是從主選單進來（-Action install）就照舊以代碼 4 結束
                if (-not $InMenu -or $script:FailCode -ne $EXIT_RUNNING) { throw }
                $script:FailCode = $null
                # 通過重新檢查就回到計畫卡，選擇照舊、不直接寫檔；[0] 是自己選回主選單，不再要求按 Enter
                if (-not (Wait-GameClosed $GameRoot $_.Exception.Message)) { $script:BackToMenu = $true; return }
            }
        } elseif ($ans -eq 'V' -and $variants.Count -gt 1) {
            Write-Head (T 'variant.title')
            $suggested = ''
            for ($i = 0; $i -lt $variants.Count; $i++) {
                $mark = ''
                if ($variants[$i] -eq $variant) { $suggested = "$($i + 1)"; $mark = ' ' + (T 'variant.suggested') }
                Write-Option ("  [$($i + 1)] " + (T "module.name.$($variants[$i])") + $mark)
            }
            $pick = Read-Choice (T 'variant.prompt' @{ key = 'Enter' }) @(1..$variants.Count | ForEach-Object { "$_" }) $suggested
            if ($variants[[int]$pick - 1] -ne $variant) { $variant = $variants[[int]$pick - 1]; $why = $null }
        } elseif ($ans -eq 'M' -and $canRaise) {
            $mb = if ($mb) { 0 } else { $rec }
        } elseif ($ans -eq 'D' -and $hasProfiler -and $variant -and -not $profilerKept) {
            $addProfiler = -not $addProfiler
        } elseif ($ans -eq 'N') {
            Write-Info (T 'win.install.cancelled')
            $script:BackToMenu = $true
            return
        } else {
            Write-Mark '[X]' (T 'common.invalid-choice' @{ input = $ans })
        }
    }
}

function Invoke-Menu {
    param($Manifest, [string]$PackageDir, [string]$GameRoot)
    $ramGb = Get-RamGb   # CIM 查一次就好
    while ($true) {
        $title = T 'menu.title' @{ version = $(if ($Manifest) { Get-Prop $Manifest 'packageVersion' '' }) }
        Write-Head $title.TrimEnd()
        Write-Info (T 'menu.game' @{ path = $GameRoot })
        # 光是開選單不會動任何檔案；未完成的交易只在摘要裡說，復原等到真的要安裝／卸載／調整記憶體時才做
        $next = Write-MenuSummary $Manifest $GameRoot
        Write-Info ''
        Write-Option (T 'menu.item-1') $next
        Write-Option (T 'menu.item-2') $next
        Write-Option (T 'menu.item-3') $next
        Write-Option (T 'menu.item-4') $next
        Write-Option (Get-MemoryMenuLine $GameRoot $ramGb) $next
        Write-Option (T 'menu.item-l' @{ name = (T $LANG_NAME_KEY[$script:UiLang]) }) $next
        Write-Option (T 'menu.item-0') $next
        $c = Read-Choice (T 'menu.prompt' @{ key = 'Enter' }) @('0', '1', '2', '3', '4', '5', 'L')
        if ($c -eq 'L') {
            # 選完語言直接重畫選單，不需要「按 Enter 回主選單」
            Invoke-LanguageMenu
            continue
        }
        try {
            switch ($c) {
                '1' {
                    if (-not $Manifest) {
                        Write-Bad (T 'win.menu.manifest-json-not-found-to')
                        break
                    }
                    Invoke-PlanCard $Manifest $PackageDir $GameRoot $ramGb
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
            Write-Info (T 'win.menu.code' @{ v = $(if ($script:FailCode) { $script:FailCode } else { $EXIT_INTERNAL }) })
            $script:FailCode = $null
        }
        if ($script:BackToMenu) { $script:BackToMenu = $false; continue }
        Write-Info ''
        Read-Answer (T 'common.enter-back' @{ key = 'Enter' }) | Out-Null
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
            Fail $EXIT_USAGE (T 'win.main.memorymb-must-be-whole-number' @{ vanillamemorymb = $VANILLA_MEMORY_MB })
        }
        $script:MemoryTarget = [int]$MemoryMb
    }
    if ($Action -eq 'menu' -and $NonInteractive) {
        Fail $EXIT_USAGE (T 'win.main.noninteractive-requires-action-status-install')
    }

    $packageDir = Resolve-PackageDir $PackageDir $scriptDir
    $manifest = $null
    if ($packageDir) { $manifest = Read-Manifest $packageDir }
    if ($Action -in 'install', 'quick' -and -not $manifest) {
        Fail $EXIT_PACKAGE (T 'win.main.manifest-json-not-found-run')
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
                # 和主選單 [1] 同一張計畫卡
                Invoke-PlanCard $manifest $packageDir $gameRoot (Get-RamGb) $false
                return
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
                if ($req.Count -eq 0) { Write-Info (T 'win.install.cancelled'); return }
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
        Write-Color $_.ScriptStackTrace $UI_COLOR.Detail
    }
    Write-Color (T 'win.main.exit-code' @{ code = $code }) $UI_COLOR.Detail
    exit $code
}
