#Requires -Version 5.1
<#
    Run-InstallerTests.ps1 — deploy-client\Manage-Patches.ps1 的真實 CLI 往返測試

    完全在 %TEMP% 底下的合成遊戲目錄操作：假的 ProjectZomboid64.exe、用 zip 做的假 projectzomboid.jar
    （只有幾個 class 名稱，讓安裝器認得哪些 package 在 jar 裡）、原版格式的 ProjectZomboid64.json，
    ＋合成安裝包（agent jar 是純文字檔）。每個案例都真的用 `powershell.exe -File Manage-Patches.ps1 ...`
    跑一次，檢查結束代碼與磁碟結果（含啟動設定逐位元組比對）。

    絕對不會碰真實遊戲目錄或存檔：遊戲目錄路徑一律組在 [IO.Path]::GetTempPath() 底下，
    啟動前會再驗一次。

    用法：powershell -NoProfile -ExecutionPolicy Bypass -File .\Run-InstallerTests.ps1 [-KeepTemp]
#>
[CmdletBinding()]
param([switch]$KeepTemp)

$ErrorActionPreference = 'Stop'

# 從 PowerShell 7 終端機啟動時，PSModulePath 會把 pwsh 7 的模組目錄排在前面，
# Windows PowerShell 5.1 會撿到不相容的 Microsoft.PowerShell.Utility 而失去 Get-FileHash。
# 這裡（以及子行程）一律先剔除 pwsh 7 的項目。（.bat 用 set "PSModulePath=" 達到同樣效果）
$env:PSModulePath = (($env:PSModulePath -split ';') |
    Where-Object { $_ -and $_ -notmatch '(?i)\\PowerShell\\7\\' -and $_ -notmatch '(?i)\\Program Files\\PowerShell\\' -and $_ -notmatch '(?i)\\Documents\\PowerShell\\' }) -join ';'

$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$Installer = Join-Path $RepoRoot 'deploy-client\Manage-Patches.ps1'
if (-not (Test-Path -LiteralPath $Installer)) { throw "找不到安裝器：$Installer" }

$TempBase = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath())
$TempRoot = Join-Path $TempBase ('mdc-installer-tests-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
# 目錄名故意含空白、括號與中文：cmd／PowerShell 的路徑處理最常在這裡炸掉
$GameDir = Join-Path $TempRoot 'Project Zomboid (x86) 測試目錄'
if (-not ([System.IO.Path]::GetFullPath($GameDir)).StartsWith($TempBase, [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "安全檢查失敗：測試遊戲目錄不在 TEMP 底下（$GameDir）"
}

$AGENT_REL = '.mdc-patches/MinidoracatClientPatches.jar'
$LOADER_REL = '.mdc-patches/mdc-agent-loader.dll'
$LAUNCHER_REL = 'ProjectZomboid64.json'
$ARG_PREFIX = "-agentpath:$LOADER_REL=$AGENT_REL=modules="
$C_LOADER = 'agent-loader-dll'

# ---------------------------------------------------------------- 測試框架
$script:Passed = 0
$script:Failed = 0
$script:FailedNames = @()
$script:Case = ''

function Start-Case([string]$name) {
    $script:Case = $name
    Write-Host ''
    Write-Host "=== $name" -ForegroundColor Cyan
}
function Check([bool]$ok, [string]$desc) {
    if ($ok) {
        $script:Passed++
        Write-Host "    [PASS] $desc" -ForegroundColor Green
    } else {
        $script:Failed++
        $script:FailedNames += "$($script:Case) -> $desc"
        Write-Host "    [FAIL] $desc" -ForegroundColor Red
        if ($script:LastOut) {
            Write-Host '    ---- 最近一次安裝器輸出 ----' -ForegroundColor DarkYellow
            foreach ($line in ($script:LastOut -split "`r?`n")) { Write-Host "    | $line" -ForegroundColor DarkYellow }
        }
    }
}

# ---------------------------------------------------------------- 檔案工具
function Write-TextFile([string]$path, [string]$text) {
    $dir = Split-Path -Parent $path
    if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    [System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))
}
function Get-Sha([string]$path) { (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant() }
function Get-TextSha([string]$text) {
    $tmp = Join-Path $TempRoot ('sha-' + [Guid]::NewGuid().ToString('N').Substring(0, 8) + '.tmp')
    Write-TextFile $tmp $text
    $h = Get-Sha $tmp
    Remove-Item -LiteralPath $tmp -Force
    return $h
}
function GameFile([string]$rel) { return (Join-Path $GameDir ($rel -replace '/', '\')) }
function Test-GameFile([string]$rel) { return (Test-Path -LiteralPath (GameFile $rel) -PathType Leaf) }
function Get-GameText([string]$rel) { return [System.IO.File]::ReadAllText((GameFile $rel)) }
function Get-GameBytesSha([string]$rel) { return (Get-Sha (GameFile $rel)) }
function Test-GameFileIs([string]$rel, [string]$text) {
    if (-not (Test-GameFile $rel)) { return $false }
    return ((Get-GameText $rel) -eq $text)
}

# 假 projectzomboid.jar：真的 zip，只放 class 名稱（安裝器用它判斷哪些 package 在 jar 裡）
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
function New-FakeJar([string]$path, [string]$marker) {
    if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Force }
    $zip = [System.IO.Compression.ZipFile]::Open($path, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($n in @('META-INF/MANIFEST.MF', 'zombie/iso/IsoChunk.class', 'zombie/iso/WorldStreamer.class',
                'zombie/core/textures/TextureIDAssetManager.class', 'zombie/vehicles/BaseVehicle.class',
                'zombie/Lua/LuaManager$Exposer.class', 'zombie/core/Core.class', 'zombie/other/Vanilla.class',
                'se/krka/kahlua/integration/LuaCaller.class')) {
            $w = New-Object System.IO.StreamWriter($zip.CreateEntry($n).Open())
            try { $w.Write("$marker $n") } finally { $w.Dispose() }
        }
    } finally { $zip.Dispose() }
}

# classpath 上別的 MOD 的 jar：真的 zip，每個項目的內容就是值
function New-OtherJar([string]$rel, [System.Collections.IDictionary]$entries) {
    $path = GameFile $rel
    New-Item -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
    $zip = [System.IO.Compression.ZipFile]::Open($path, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($n in $entries.Keys) {
            $w = New-Object System.IO.StreamWriter($zip.CreateEntry($n).Open())
            try { $w.Write($entries[$n]) } finally { $w.Dispose() }
        }
    } finally { $zip.Dispose() }
}

# 原版 42.22.2 的 ProjectZomboid64.json（tab 縮排、LF）
$ORIG_JSON = "{`n`t`"mainClass`": `"zombie/gameStates/MainScreenState`",`n`t`"classpath`": [`n`t`t`".`",`n`t`t`"projectzomboid.jar`"`n`t],`n`t`"vmArgs`": [`n`t`t`"-Djava.awt.headless=true`",`n`t`t`"--enable-native-access=ALL-UNNAMED`",`n`t`t`"-Xmx3072m`",`n`t`t`"-Djava.library.path=win64/;.`"`n`t],`n`t`"windows`": {`n`t`t`"10.0.17134`": {`n`t`t`t`"vmArgs`": [`n`t`t`t`t`"-XX:+UseZGC`"`n`t`t`t]`n`t`t}`n`t}`n}`n"

function Reset-GameDir([string]$jar = $script:JarGood) {
    if (Test-Path -LiteralPath $GameDir) { Remove-Item -LiteralPath $GameDir -Recurse -Force }
    New-Item -ItemType Directory -Path $GameDir -Force | Out-Null
    Write-TextFile (Join-Path $GameDir 'ProjectZomboid64.exe') 'stub-exe'
    Copy-Item -LiteralPath $jar -Destination (Join-Path $GameDir 'projectzomboid.jar')
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON
}

function Get-InstalledState {
    $p = GameFile '.mdc-patches/state.json'
    if (-not (Test-Path -LiteralPath $p -PathType Leaf)) { return $null }
    return ([System.IO.File]::ReadAllText($p) | ConvertFrom-Json)
}
function Get-InstalledModuleIds {
    $s = Get-InstalledState
    if (-not $s) { return @() }
    if ($null -eq $s.modules) { return @() }
    return @(@($s.modules) | ForEach-Object { $_.id })
}
function Test-ModuleSet([string[]]$expected) {
    $actual = @(Get-InstalledModuleIds)
    return (((@($actual) | Sort-Object) -join ',') -eq ((@($expected) | Sort-Object) -join ','))
}
function Get-TopVmArgs { return @(([System.IO.File]::ReadAllText((GameFile $LAUNCHER_REL)) | ConvertFrom-Json).vmArgs) }
function Get-OurArgs { return @(Get-TopVmArgs | Where-Object { $_ -like '-agentpath:*mdc-agent-loader.dll*' }) }
# 啟動設定裡恰好一條自己的參數，模組清單（依 manifest 順序）正好是 $mods，而且排在頂層 vmArgs 最後
function Test-ArgModules([string]$mods) {
    $ours = @(Get-OurArgs)
    $all = @(Get-TopVmArgs)
    return ($ours.Count -eq 1 -and $ours[0] -ceq "$ARG_PREFIX$mods" -and $all[0] -ceq "$ARG_PREFIX$mods")
}
function Test-JsonIsOriginal { return ((Get-GameText $LAUNCHER_REL) -ceq $ORIG_JSON) }

# ---------------------------------------------------------------- 執行安裝器
# 設了 MDC_TEST_OUTLOG 就把每次安裝器輸出（沙箱路徑換成 <TMP>）附加到該檔，用來比對改版前後的輸出
function Write-OutLog([string]$what, [int]$code, [string]$out) {
    if (-not $env:MDC_TEST_OUTLOG) { return }
    [System.IO.File]::AppendAllText($env:MDC_TEST_OUTLOG, "### $($script:Case) | $what | exit $code`n$($out.Replace($TempRoot, '<TMP>'))`n", (New-Object System.Text.UTF8Encoding($false)))
}
# 預設 -Lang zh：中文斷言不受 Windows 顯示語言影響；英文案例明確傳 'en'。
# InputLines：互動案例依序餵給 Read-Host 的回答（stdin 讀完後 Read-Host 回 null，安裝器會以錯誤結束，不會卡住）。
# -Color：經 color-wrap.ps1 跑，Write-Host 指定了顏色的片段記成 <顏色>文字</>（沒指定的是主控台預設色，照字印）。
# 執行者環境的 NO_COLOR 不算數：加 -NoColor 才設
$COLOR_WRAP = @'
$inst, $rest = $args
$def = $Host.UI.RawUI.ForegroundColor
& $inst @rest 6>&1 | ForEach-Object {
    $d = $_.MessageData
    if ($d -is [System.Management.Automation.HostInformationMessage]) {
        $t = if ($null -ne $d.ForegroundColor -and $d.ForegroundColor -ne $def) { "<$($d.ForegroundColor)>$($d.Message)</>" } else { $d.Message }
        if ($d.NoNewLine) { [Console]::Out.Write($t) } else { [Console]::Out.WriteLine($t) }
    } else { [Console]::Out.WriteLine([string]$_) }
}
exit $LASTEXITCODE
'@
function Invoke-Installer([string[]]$Arguments, [string]$Lang = 'zh', [string[]]$InputLines, [switch]$Color, [switch]$NoColor) {
    # 參數驗證失敗會寫 stderr；Windows PowerShell 在 Stop 下會把 2>&1 的 stderr 當終止錯誤
    $ErrorActionPreference = 'Continue'
    $full = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $Installer) + $Arguments + @('-Lang', $Lang)
    $savedNoColor = $env:NO_COLOR
    if ($Color) {
        $wrap = Join-Path $TempRoot 'color-wrap.ps1'
        [System.IO.File]::WriteAllText($wrap, $COLOR_WRAP, (New-Object System.Text.UTF8Encoding($true)))
        $full = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $wrap, $Installer) + $Arguments + @('-Lang', $Lang)
        $env:NO_COLOR = $(if ($NoColor) { '1' } else { $null })
    }
    if ($InputLines) { $out = ($InputLines | & powershell.exe @full 2>&1 | Out-String) }
    else { $out = (& powershell.exe @full 2>&1 | Out-String) }
    $code = $LASTEXITCODE
    $env:NO_COLOR = $savedNoColor
    $script:LastOut = $out
    Write-OutLog "$($Arguments -join ' ') -Lang $Lang" $code $out
    Write-Host "  > Manage-Patches.ps1 $($Arguments -join ' ') -Lang $Lang  => exit $code" -ForegroundColor DarkGray
    return @{ Code = $code; Out = (ConvertTo-FlatText $out); Raw = $out }
}
# 翻譯文字用 \n 斷到 72 欄，斷言照整句比對：換行連同續行縮排攤平；前一字是中日韓寬字就直接接上（斷在寬字之後不吃字），
# 否則換成一個空白（斷在空白處）。要驗行結構的斷言用 .Raw。
$WIDE_BEFORE_NL = '(?<=[\u1100-\u115F\u2E80-\u303E\u3041-\u33FF\u3400-\u4DBF\u4E00-\u9FFF\uA000-\uA4CF\uAC00-\uD7A3\uF900-\uFAFF\uFE30-\uFE4F\uFF00-\uFF60\uFFE0-\uFFE6])\r?\n *(?=\S)'
function ConvertTo-FlatText([string]$s) {
    return ([regex]::Replace(([regex]::Replace($s, $WIDE_BEFORE_NL, '')), '\r?\n *', ' '))
}
function Invoke-Install([string[]]$mods, [string]$pkgDir) {
    return Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $pkgDir, '-Modules', ($mods -join ','))
}
function Invoke-Uninstall([string[]]$mods) {
    return Invoke-Installer @('-NonInteractive', '-Action', 'uninstall', '-GameDir', $GameDir, '-Modules', ($mods -join ','))
}
function Invoke-UninstallAll([string]$pkgDir) {
    $a = @('-NonInteractive', '-Action', 'uninstall', '-GameDir', $GameDir, '-All')
    if ($pkgDir) { $a += @('-PackageDir', $pkgDir) }
    return Invoke-Installer $a
}
function Invoke-Status([string]$pkgDir, [string]$Lang = 'zh') {
    $a = @('-NonInteractive', '-Action', 'status', '-GameDir', $GameDir)
    if ($pkgDir) { $a += @('-PackageDir', $pkgDir) }
    return Invoke-Installer $a $Lang
}

# ---------------------------------------------------------------- 合成安裝包
function New-TestPackage {
    param([string]$Dir, [string]$PackageVersion, [string]$JarSha, [string]$AgentText, [array]$ModuleSpecs, [array]$LegacySpecs)

    if (Test-Path -LiteralPath $Dir) { Remove-Item -LiteralPath $Dir -Recurse -Force }
    New-Item -ItemType Directory -Path $Dir -Force | Out-Null
    $agentSrc = 'agent/MinidoracatClientPatches.jar'
    $loaderSrc = 'agent/mdc-agent-loader.dll'
    Write-TextFile (Join-Path $Dir ($agentSrc -replace '/', '\')) $AgentText
    Write-TextFile (Join-Path $Dir ($loaderSrc -replace '/', '\')) $C_LOADER
    $mods = @()
    foreach ($m in $ModuleSpecs) {
        $entry = [ordered]@{ id = $m.id; name = $m.name; version = $m.version; requires = @($m.requires); patchedClasses = @($m.classes) }
        if ($m.group) { $entry['exclusiveGroup'] = $m.group }
        $mods += $entry
    }
    $manifest = [ordered]@{
        schemaVersion  = 2
        gameVersion    = '42.22.2-test'
        packageVersion = $PackageVersion
        jarSha256      = $JarSha
        agent          = [ordered]@{ source = $agentSrc; sha256 = (Get-TextSha $AgentText) }
        loader         = [ordered]@{ source = $loaderSrc; sha256 = (Get-TextSha $C_LOADER) }
        modules        = @($mods)
    }
    if ($LegacySpecs) {
        $legacy = @()
        foreach ($lp in $LegacySpecs) {
            $lf = @()
            foreach ($f in $lp.files) { $lf += [ordered]@{ path = $f.p; sha256 = (Get-TextSha $f.c) } }
            $legacy += [ordered]@{ id = $lp.id; modules = @($lp.modules); files = @($lf) }
        }
        $manifest['legacyPackages'] = @($legacy)
    }
    Write-TextFile (Join-Path $Dir 'manifest.json') (ConvertTo-Json -InputObject $manifest -Depth 12)
    return $Dir
}

# ---------------------------------------------------------------- 內容常數
$C_AGENT_V1 = 'agent-jar-v1'
$C_AGENT_V2 = 'agent-jar-v2-CHANGED'
$C_LEGACY_GUARD = 'legacy-v3.0-oldguard'
$C_LEGACY_TIDAM_STD = 'legacy-v3.0-standard-tidam'
$C_LEGACY_TIDAM_LOW = 'legacy-v3.0-lowmem-tidam'
$P_FIX_TIDAM = 'zombie/core/textures/TextureIDAssetManager.class'
$P_FIX_WS = 'zombie/iso/WorldStreamer.class'
$P_VEH = 'zombie/vehicles/BaseVehicle.class'
$P_LEGACY_GUARD = 'zombie/mdc/TexturePipelineGuard.class'
$JSON_AOT = '{"mainClass":"zombie/gameStates/MainScreenState","classpath":["pzopt/aot/pzopt.jar","projectzomboid.jar"],"vmArgs":["-Xmx4096m","-XX:AOTCacheOutput=pzopt/aot/pzopt.aot"]}'

$FullClasses = @('zombie/core/textures/TextureIDAssetManager', 'zombie/iso/WorldStreamer', 'zombie/iso/IsoChunk', 'zombie/vehicles/BaseVehicle')
$ModuleSpecs = @(
    @{ id = 'core'; name = '共用核心'; version = '0.1.0'; requires = @(); classes = @('zombie/Lua/LuaManager$Exposer', 'zombie/core/Core') }
    @{ id = 'profiler'; name = '開發效能分析器'; version = '0.1.0'; requires = @('core'); classes = @('se/krka/kahlua/integration/LuaCaller') }
    @{ id = 'client-fixes-standard'; name = '客戶端修復（標準）'; version = '3.0'; requires = @('core'); group = 'client-fixes'; classes = $FullClasses }
    @{ id = 'client-fixes-lowmem'; name = '客戶端修復（低記憶體）'; version = '3.0'; requires = @('core'); group = 'client-fixes'; classes = $FullClasses }
    @{ id = 'client-fixes-compat'; name = '客戶端修復・相容版'; version = '3.0'; requires = @('core'); group = 'client-fixes'; classes = @('zombie/vehicles/BaseVehicle') }
)
$LegacySpecs = @(
    @{ id = 'legacy-client-v3.0-standard'; modules = @('client-fixes-standard'); files = @(
            @{ p = $P_LEGACY_GUARD; c = $C_LEGACY_GUARD }
            @{ p = $P_FIX_TIDAM; c = $C_LEGACY_TIDAM_STD }
        )
    }
    @{ id = 'legacy-client-v3.0-lowmem'; modules = @('client-fixes-lowmem'); files = @(
            @{ p = $P_LEGACY_GUARD; c = $C_LEGACY_GUARD }
            @{ p = $P_FIX_TIDAM; c = $C_LEGACY_TIDAM_LOW }
        )
    }
)

# 0.2.x（state schemaVersion 1）的 loose class 安裝
$V1_FILES = @(
    @{ id = 'core'; files = @(@{ p = 'zombie/mdc/MdcPatchRuntime.class'; c = 'v1-runtime' }, @{ p = 'zombie/core/Core.class'; c = 'v1-core' }) }
    @{ id = 'client-fixes-lowmem'; files = @(@{ p = $P_FIX_TIDAM; c = 'v1-lowmem-tidam' }, @{ p = 'zombie/mdc/TexturePipelineGuard.class'; c = 'v1-guard' }) }
)
function Set-V1Install([string]$tamperPath) {
    $mods = @()
    foreach ($m in $V1_FILES) {
        $files = @()
        foreach ($f in $m.files) {
            Write-TextFile (GameFile $f.p) $f.c
            $files += [ordered]@{ path = $f.p; sha256 = (Get-TextSha $f.c) }
        }
        $mods += [ordered]@{ id = $m.id; name = $m.id; version = '0.2.11'; files = @($files) }
    }
    $state = [ordered]@{ schemaVersion = 1; jarSha256 = ('e1a69eb7' * 8); packageVersion = '0.2.11'; modules = @($mods) }
    Write-TextFile (GameFile '.mdc-patches/state.json') (ConvertTo-Json -InputObject $state -Depth 12)
    if ($tamperPath) { Write-TextFile (GameFile $tamperPath) 'hand-edited' }
}

# ---------------------------------------------------------------- 中斷交易佈景
# 模擬「安裝到一半被砍掉」：完整發布的新 agent jar ＋ 原檔備份 ＋ 未提交的 journal。
$TX_ID = 'deadbeefcafe'

function Set-PendingTransaction {
    param([switch]$SkipBackupFile, [string]$TxId = $TX_ID, $Entries = $null)
    if ($SkipBackupFile) {
        New-Item -ItemType Directory -Path (GameFile ".mdc-patches/backup/$TxId") -Force | Out-Null
    } else {
        Write-TextFile (GameFile ".mdc-patches/backup/$TxId/$AGENT_REL") $C_AGENT_V1
    }
    Write-TextFile (GameFile $AGENT_REL) $C_AGENT_V2
    if ($null -eq $Entries) {
        $Entries = @(
            [ordered]@{ path = $AGENT_REL; backup = $AGENT_REL
                backupSha256 = (Get-TextSha $C_AGENT_V1); sha256 = (Get-TextSha $C_AGENT_V2) }
            [ordered]@{ path = '.mdc-patches/state.json'; backup = $null; backupSha256 = $null; sha256 = $null }
        )
    }
    $journal = [ordered]@{
        schemaVersion = 1
        txId          = $TxId
        startedUtc    = '2026-01-01T00:00:00Z'
        committed     = $false
        entries       = @($Entries)
        createdDirs   = @()
    }
    Write-TextFile (GameFile '.mdc-patches/journal.json') (ConvertTo-Json -InputObject $journal -Depth 12)
}

# ---------------------------------------------------------------- 準備
New-Item -ItemType Directory -Path $TempRoot -Force | Out-Null
Write-Host "測試沙箱：$TempRoot" -ForegroundColor Yellow
# 記憶體詢問依實體記憶體決定問不問：固定成 8 GB（不問），只有 71 起的案例改大小
$env:MDC_PATCHES_TEST_RAM_GB = '8'
# 選單 [L] 記住的語言寫在 %LOCALAPPDATA%\MinidoracatPatches\lang：導到沙箱，不碰這台電腦真的設定
$OrigLocalAppData = $env:LOCALAPPDATA
$env:LOCALAPPDATA = Join-Path $TempRoot 'localappdata'
$LangFile = Join-Path $env:LOCALAPPDATA 'MinidoracatPatches\lang'
$script:JarGood = Join-Path $TempRoot 'jar-good.jar'
$script:JarOther = Join-Path $TempRoot 'jar-other.jar'
New-FakeJar $script:JarGood 'build-42.22.2'
New-FakeJar $script:JarOther 'build-42.23.0'
Reset-GameDir
$JarSha = Get-Sha (Join-Path $GameDir 'projectzomboid.jar')

$PkgV1 = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-v1') -PackageVersion 'v4.0' -JarSha $JarSha -AgentText $C_AGENT_V1 `
    -ModuleSpecs $ModuleSpecs -LegacySpecs $LegacySpecs
$PkgV2 = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-v2') -PackageVersion 'v4.1' -JarSha $JarSha -AgentText $C_AGENT_V2 `
    -ModuleSpecs $ModuleSpecs -LegacySpecs $LegacySpecs
$PkgSolo = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-solo') -PackageVersion 'v4.0-solo' -JarSha $JarSha -AgentText 'solo-agent' `
    -ModuleSpecs @(@{ id = 'solo'; name = '單一模組'; version = '0.1.0'; requires = @(); classes = @() })

try {
    # ------------------------------------------------------------ 1
    Start-Case '1. 乾淨目錄查狀態'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check ($r.Out -match '未安裝任何模組') '報告未安裝'
    Check ($r.Out -match '可安裝') '列出可安裝模組'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) 'status 不會建立任何狀態檔'
    Check (Test-JsonIsOriginal) 'status 不改啟動設定'

    # ------------------------------------------------------------ 2
    Start-Case '2. 選模組安裝（profiler 自動帶入 core）'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) 'agent jar 放進 .mdc-patches'
    Check (Test-GameFileIs $LOADER_REL $C_LOADER) 'agent 載入器放進 .mdc-patches'
    Check (Test-ArgModules 'core,profiler') '啟動設定加上一條 -agentpath（載入器＝agent jar＝core,profiler），排在頂層 vmArgs 最前面'
    $j = [System.IO.File]::ReadAllText((GameFile $LAUNCHER_REL)) | ConvertFrom-Json
    Check (@($j.windows.'10.0.17134'.vmArgs) -join ',' -ceq '-XX:+UseZGC') 'windows 區段沒動'
    Check ((@(Get-TopVmArgs) | Select-Object -Skip 1) -join ',' -ceq '-Djava.awt.headless=true,--enable-native-access=ALL-UNNAMED,-Xmx3072m,-Djava.library.path=win64/;.') '其他 vmArgs 原樣、原順序'
    Check (Test-ModuleSet @('core', 'profiler')) 'state.json 記錄 core + profiler'
    Check ((Get-InstalledState).schemaVersion -eq 2 -and (Get-InstalledState).agent.path -ceq $AGENT_REL) 'state.json 是 schemaVersion 2，記錄 agent 路徑'
    Check ((Get-InstalledState).agent.sha256 -eq (Get-TextSha $C_AGENT_V1)) 'state.json 記錄 agent SHA'
    Check ((Get-InstalledState).loader.path -ceq $LOADER_REL -and (Get-InstalledState).loader.sha256 -eq (Get-TextSha $C_LOADER)) 'state.json 記錄 agent 載入器的路徑與 SHA'
    Check ((Get-InstalledState).packageVersion -eq 'v4.0') 'state.json 記錄 packageVersion'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json'))) '沒有殘留 journal'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/backup'))) '沒有殘留備份'

    # ------------------------------------------------------------ 3
    Start-Case '3. 加裝 client-fixes-standard（保留既有模組）'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ArgModules 'core,profiler,client-fixes-standard') '啟動參數換成三個模組，仍只有一條'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-standard')) 'state.json 三個模組'

    # ------------------------------------------------------------ 4
    Start-Case '4. 切換互斥變體 standard -> lowmem'
    $r = Invoke-Install @('client-fixes-lowmem') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ArgModules 'core,profiler,client-fixes-lowmem') '啟動參數換成 lowmem'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-lowmem')) 'state.json 只留 lowmem 變體'

    # ------------------------------------------------------------ 5
    Start-Case '5. 卸載單一模組（profiler）不影響其它模組'
    $r = Invoke-Uninstall @('profiler')
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ArgModules 'core,client-fixes-lowmem') '啟動參數只剩 core + lowmem'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) 'agent jar 保留'
    Check (Test-ModuleSet @('core', 'client-fixes-lowmem')) 'state.json 只剩 core + lowmem'

    # ------------------------------------------------------------ 6
    Start-Case '6. 只卸 core：仍被依賴時自動保留'
    $r = Invoke-Uninstall @('core')
    Check ($r.Code -eq 0) '結束代碼 0'
    Check ($r.Out -match '仍被其它保留的模組需要') '有說明 core 被保留'
    Check (Test-ArgModules 'core,client-fixes-lowmem') '啟動參數不變'
    Check (Test-ModuleSet @('core', 'client-fixes-lowmem')) 'state.json 不變'

    # ------------------------------------------------------------ 7
    Start-Case '7. 全部卸載（-All）：啟動設定逐位元組回到原樣，不碰別人的檔案'
    Write-TextFile (GameFile 'zombie/other/SomeoneElseMod.class') 'third-party-file'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-JsonIsOriginal) 'ProjectZomboid64.json 與安裝前逐位元組相同'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '.mdc-patches（agent jar、state）已清掉'
    Check (Test-GameFileIs 'zombie/other/SomeoneElseMod.class' 'third-party-file') '第三方檔案原封不動'

    # ------------------------------------------------------------ 8
    Start-Case '8. 遊戲版本不符：拒裝且不寫任何檔案'
    Reset-GameDir $script:JarOther
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 5) '結束代碼 5（版本不符）'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有建立任何檔案'
    Check (Test-JsonIsOriginal) '啟動設定沒被改'

    # ------------------------------------------------------------ 9
    Start-Case '9. 外來 loose 檔蓋掉要修補的 class：拒裝'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_WS) 'another-patch-owns-this'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7（衝突）'
    Check ($r.Out -match '蓋掉本包要修補的 class') '說明是蓋掉要修補的 class'
    Check (Test-GameFileIs $P_FIX_WS 'another-patch-owns-this') '外來檔案沒有被動'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有建立狀態檔'
    Check (Test-JsonIsOriginal) '啟動設定沒被改'

    # ------------------------------------------------------------ 10
    Start-Case '10. 舊版 v3.0 包整組吻合：同一筆交易刪掉它的 loose class'
    Reset-GameDir
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    Write-TextFile (GameFile $P_FIX_TIDAM) $C_LEGACY_TIDAM_STD
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check ($r.Out -match 'legacy-client-v3\.0-standard') '有辨識出舊版包'
    Check (-not (Test-GameFile $P_FIX_TIDAM) -and -not (Test-GameFile $P_LEGACY_GUARD)) '舊版包的 loose class 全部刪掉'
    Check (-not (Test-Path -LiteralPath (GameFile 'zombie'))) '清空的目錄一併移除'
    Check (Test-ModuleSet @('core', 'client-fixes-standard')) 'state.json 正確'
    Check (Test-ArgModules 'core,client-fixes-standard') '啟動參數正確'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '接管後可以正常全部卸載'

    # ------------------------------------------------------------ 11
    Start-Case '11. 舊版包只吻合一部分：拒裝（不猜版本）'
    Reset-GameDir
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7（無法辨識的舊版 patch）'
    Check (Test-GameFileIs $P_LEGACY_GUARD $C_LEGACY_GUARD) '舊檔沒有被刪'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有安裝任何東西'
    Check ($r.Out -match 'uninstall') '有指引使用者用舊版 uninstaller'

    # ------------------------------------------------------------ 12
    Start-Case '12. agent jar 被變造：全部卸載拒絕刪除'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Write-TextFile (GameFile $AGENT_REL) 'user-hand-edited-this'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 8) '結束代碼 8（檔案被變造）'
    Check (Test-GameFileIs $AGENT_REL 'user-hand-edited-this') '變造的檔案沒有被刪'
    Check (Test-ArgModules 'core,profiler') '啟動設定沒被改（整筆中止）'
    Check (Test-ModuleSet @('core', 'profiler')) 'state.json 沒有被更動'

    # ------------------------------------------------------------ 13
    Start-Case '13. 寫入中途失敗：完整回復，既有安裝不毀'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝 v1 成功'
    $jsonBefore = Get-GameText $LAUNCHER_REL
    # 只拿 Read 存取＋FileShare.Read 開著啟動設定：讀得到（前置檢查與備份會過），但原子替換會被擋下，
    # 交易正好在新 agent jar 已寫入、啟動設定還沒換時失敗。
    $locked = [System.IO.File]::Open((GameFile $LAUNCHER_REL), [System.IO.FileMode]::Open,
        [System.IO.FileAccess]::Read, [System.IO.FileShare]::Read)
    try {
        $r = Invoke-Install @('client-fixes-standard') $PkgV2
    } finally {
        $locked.Close(); $locked.Dispose()
    }
    Check ($r.Code -eq 9) '結束代碼 9（已回復）'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) '先寫進去的 agent jar 已回復成安裝前內容'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $jsonBefore) '啟動設定維持原內容'
    Check ((Get-InstalledState).packageVersion -eq 'v4.0') 'state.json 仍是安裝前的版本'
    Check (Test-ModuleSet @('core', 'profiler')) 'state.json 模組清單不變'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json'))) 'journal 已清除'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/backup'))) '備份已清除'

    # ------------------------------------------------------------ 14
    Start-Case '14. 中斷的交易：status 唯讀不復原，install 才復原'
    Reset-GameDir
    Set-PendingTransaction
    $r = Invoke-Status
    Check ($r.Code -eq 0) 'status 結束代碼 0'
    Check ($r.Out -match '未完成') 'status 有提醒有未完成的交易'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) 'status 沒有動尚未提交的檔案'
    Check (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json')) 'status 沒有清掉 journal'
    Check (Test-Path -LiteralPath (GameFile ".mdc-patches/backup/$TX_ID")) 'status 沒有清掉備份'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) 'install 結束代碼 0'
    Check ($r.Out -match '復原') 'install 動手前先復原了上一次的中斷交易'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) 'agent jar 是這次安裝的內容'
    Check (Test-ModuleSet @('core', 'profiler')) '復原後照常完成安裝'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json'))) 'journal 已清除'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/backup'))) '備份目錄已清除'

    # ------------------------------------------------------------ 15
    Start-Case '15. 參數錯誤都給非 0 且可分辨的代碼'
    Reset-GameDir
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'menu', '-GameDir', $GameDir, '-PackageDir', $PkgV1)
    Check ($r.Code -eq 2) 'menu + -NonInteractive => 2'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1)
    Check ($r.Code -eq 2) 'install 未指定模組 => 2'
    $r = Invoke-Install @('no-such-module') $PkgV1
    Check ($r.Code -eq 2) '未知模組 id => 2'
    $r = Invoke-Install @('client-fixes-standard', 'client-fixes-lowmem') $PkgV1
    Check ($r.Code -eq 2) '同時指定兩個互斥變體 => 2'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'status', '-GameDir', (Join-Path $TempRoot 'not-a-game'))
    Check ($r.Code -eq 3) '不是遊戲目錄 => 3'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '所有參數錯誤都沒有寫入任何東西'

    # ------------------------------------------------------------ 16
    Start-Case '16. -All 安裝：互斥組取 manifest 預設變體'
    Reset-GameDir
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-All')
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-standard')) '裝到 core + profiler + 預設變體'
    Check (Test-ArgModules 'core,profiler,client-fixes-standard') '啟動參數正確'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-All')
    Check ($r.Code -eq 0) '重複執行不報錯'
    Check ($r.Out -match '不需要任何變更') '重複執行判定為無變更'

    # ------------------------------------------------------------ 17
    Start-Case '17. 卸載後可以重裝（往返一輪）'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal)) '全卸成功、啟動設定回原樣'
    $r = Invoke-Install @('profiler', 'client-fixes-lowmem') $PkgV1
    Check ($r.Code -eq 0) '重裝成功'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-lowmem')) '重裝後模組正確'
    Check (Test-ArgModules 'core,profiler,client-fixes-lowmem') '重裝後啟動參數正確'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0) 'status 成功'
    Check ($r.Out -match '正常' -and $r.Out -match '已啟用') 'status 回報安裝完整、已啟用'

    # ------------------------------------------------------------ 18
    Start-Case '18. 復原失敗：journal 與備份都保留，修好後可重跑'
    Reset-GameDir
    Set-PendingTransaction -SkipBackupFile
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 10) '結束代碼 10（回復失敗）'
    Check ($r.Out -match '備份檔遺失') '有指出備份檔遺失'
    Check (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json')) 'journal 保留著（還能重跑復原）'
    Check (Test-Path -LiteralPath (GameFile ".mdc-patches/backup/$TX_ID")) '備份目錄保留著'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) '沒有半套復原'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/state.json'))) '沒有寫入任何安裝狀態'
    Write-TextFile (GameFile ".mdc-patches/backup/$TX_ID/$AGENT_REL") $C_AGENT_V1
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '補回備份後重跑成功'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) '這次有復原成功並完成安裝'
    Check (Test-ModuleSet @('core', 'profiler')) '復原後完成安裝'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches/backup'))) '成功之後才清掉備份'

    # ------------------------------------------------------------ 19
    Start-Case '19. 被竄改的 journal（路徑跳出遊戲目錄）：拒絕依它動檔案'
    Reset-GameDir
    Set-PendingTransaction -Entries @(
        [ordered]@{ path = '../evil-outside.class'; backup = '../evil-outside.class' }
        [ordered]@{ path = $AGENT_REL; backup = $AGENT_REL }
    )
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7（路徑不安全）'
    Check (-not (Test-Path -LiteralPath (Join-Path $TempRoot 'evil-outside.class'))) '沒有寫到遊戲目錄外'
    Check (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json')) 'journal 留著給人工檢查'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) '一個檔案都沒動'
    Check (Test-JsonIsOriginal) '啟動設定沒動'

    # ------------------------------------------------------------ 20
    Start-Case '20. journal 的 txId 格式不合法：拒絕'
    Reset-GameDir
    Set-PendingTransaction -TxId 'ZZZZZZZZZZZZ'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7'
    Check ($r.Out -match 'txId') '有指出 txId 不合法'
    Check (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json')) 'journal 留著'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) '沒有動任何檔案'

    # ------------------------------------------------------------ 21
    Start-Case '21. journal 的 backup 指向別的路徑、或目標是別的檔案：拒絕'
    Reset-GameDir
    Set-PendingTransaction -Entries @(
        [ordered]@{ path = $AGENT_REL; backup = 'zombie/mdc/Other.class'
            backupSha256 = (Get-TextSha $C_AGENT_V1); sha256 = (Get-TextSha $C_AGENT_V2) }
        [ordered]@{ path = '.mdc-patches/state.json'; backup = $null; backupSha256 = $null; sha256 = $null }
    )
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '備份路徑不符：結束代碼 7'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) '沒有被亂還原成別的檔案內容'
    Reset-GameDir
    Set-PendingTransaction -Entries @(
        [ordered]@{ path = 'projectzomboid.jar'; backup = $null; backupSha256 = $null; sha256 = (Get-TextSha 'x') }
    )
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '目標是遊戲 jar：結束代碼 7（交易只准碰自己的檔案與啟動設定）'
    Check ((Get-Sha (GameFile 'projectzomboid.jar')) -eq $JarSha) '遊戲 jar 沒被動'

    # ------------------------------------------------------------ 22
    Start-Case '22. -All 不會把已安裝的 lowmem 換成預設 standard'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-lowmem') $PkgV1
    Check ($r.Code -eq 0) '前置：先裝 lowmem'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-All')
    Check ($r.Code -eq 0) '-All 結束代碼 0'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-lowmem')) '-All 沿用已安裝的變體並補上其它模組'
    Check (Test-ArgModules 'core,profiler,client-fixes-lowmem') '啟動參數仍是 lowmem'

    # ------------------------------------------------------------ 23
    Start-Case '23. 只加裝 profiler 不會丟掉辨識出的舊版客戶端修復'
    Reset-GameDir
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    Write-TextFile (GameFile $P_FIX_TIDAM) $C_LEGACY_TIDAM_LOW
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-lowmem')) '舊版修復被接管成對應模組，而不是被丟掉'
    Check (Test-ArgModules 'core,profiler,client-fixes-lowmem') '啟動參數含 lowmem'
    Check (-not (Test-GameFile $P_LEGACY_GUARD) -and -not (Test-GameFile $P_FIX_TIDAM)) '舊版 loose class 清掉'

    # ------------------------------------------------------------ 24
    Start-Case '24. 沒有 state.json：整組吻合的舊版包可卸載，認不出的殘檔明確拒絕'
    Reset-GameDir
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    Write-TextFile (GameFile $P_FIX_TIDAM) $C_LEGACY_TIDAM_STD
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'uninstall', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-Modules', 'profiler')
    Check ($r.Code -eq 2) '非互動又沒有 -All：舊版包只能整組移除（代碼 2）'
    Check (Test-GameFileIs $P_LEGACY_GUARD $C_LEGACY_GUARD) '被擋下時舊版檔沒有被刪'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0) '整組吻合：結束代碼 0'
    Check ($r.Out -match 'legacy-client-v3\.0-standard') '卸載計畫列出辨識到的舊版包'
    Check ($r.Out -notmatch '沒有東西需要卸載') '沒有回報「沒東西要卸載」'
    Check (-not (Test-GameFile $P_LEGACY_GUARD) -and -not (Test-GameFile $P_FIX_TIDAM)) '舊版包的檔案都已移除'
    Check (-not (Test-Path -LiteralPath (GameFile 'zombie'))) '清空的目錄一併移除'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有留下狀態目錄、啟動設定沒動'
    Reset-GameDir
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 7) '只吻合一部分：結束代碼 7（拒絕）'
    Check ($r.Out -match 'uninstall') '有指引使用者用舊版 uninstaller'
    Check (Test-GameFileIs $P_LEGACY_GUARD $C_LEGACY_GUARD) '舊版檔沒有被刪'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 7) '沒有 manifest 也一樣拒絕（自家 namespace 還有 class）'
    $r = Invoke-Installer @('-Action', 'uninstall', '-GameDir', $GameDir, '-PackageDir', $PkgV1)
    Check ($r.Code -eq 7) '雙擊卸載入口同樣拒絕，不能由空 state 分支回報成功'

    # ------------------------------------------------------------ 25
    Start-Case '25. 單模組的 state.json 仍是 JSON array'
    Reset-GameDir
    $r = Invoke-Install @('solo') $PkgSolo
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ModuleSet @('solo')) '只有一個模組'
    Check (Test-ArgModules 'solo') '啟動參數只有一個模組'
    $rawState = [System.IO.File]::ReadAllText((GameFile '.mdc-patches/state.json'))
    Check ($rawState -match '"modules"\s*:\s*\[') 'modules 是 JSON array（不是單一物件）'

    # ------------------------------------------------------------ 26
    Start-Case '26. 同一遊戲目錄的並行操作被鎖擋下'
    Reset-GameDir
    $alias = Join-Path $TempRoot 'game-alias'
    New-Item -ItemType Junction -Path $alias -Target $GameDir | Out-Null
    $otherLock = [System.IO.File]::Open((Join-Path $alias 'ProjectZomboid64.exe'),
        [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::None)
    try {
        $r = Invoke-Install @('profiler') $PkgV1
    } finally {
        $otherLock.Dispose()
        [System.IO.Directory]::Delete($alias)
    }
    Check ($r.Code -eq 4) '結束代碼 4（另一個安裝器正在處理同一個目錄）'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '被擋下時沒有寫入任何東西'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '鎖釋放後可以正常安裝'

    # ------------------------------------------------------------ 27
    # 沒辦法在測試裡真的開一份 Project Zomboid，但可以做出「行程名叫 java、
    # 命令列含遊戲目錄」的外部 JDK 情境——這正是只看 Process.Path 會漏掉的那條。
    Start-Case '27. 外部 JDK 執行中（命令列含遊戲目錄）：拒絕動檔案'
    Reset-GameDir
    $fakeJavaDir = Join-Path $TempRoot 'fake-jdk'
    New-Item -ItemType Directory -Path $fakeJavaDir -Force | Out-Null
    $fakeJava = Join-Path $fakeJavaDir 'java.exe'
    Copy-Item -LiteralPath (Join-Path $env:WINDIR 'System32\cmd.exe') -Destination $fakeJava -Force
    $fakeProc = Start-Process -FilePath $fakeJava -ArgumentList @('/k', "rem `"$GameDir`"") -PassThru -WindowStyle Hidden
    try {
        Start-Sleep -Milliseconds 800
        $r = Invoke-Install @('profiler') $PkgV1
    } finally {
        Stop-Process -Id $fakeProc.Id -Force -ErrorAction SilentlyContinue
    }
    Check ($r.Code -eq 4) '結束代碼 4（JVM 使用中）'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'

    Start-Case '28. journal 不能以復原名義刪除或覆寫第三方 class'
    foreach ($withBackup in @($false, $true)) {
        Reset-GameDir
        $foreign = 'zombie/other/SomeoneElseMod.class'
        Write-TextFile (GameFile $foreign) 'foreign-original'
        $backup = $null
        $backupSha = $null
        if ($withBackup) {
            $backup = $foreign
            Write-TextFile (GameFile ".mdc-patches/backup/$TX_ID/$foreign") 'foreign-replacement'
            $backupSha = Get-TextSha 'foreign-replacement'
        }
        Set-PendingTransaction -Entries @(
            [ordered]@{ path = $foreign; backup = $backup; backupSha256 = $backupSha; sha256 = (Get-TextSha 'intended-payload') }
            [ordered]@{ path = '.mdc-patches/state.json'; backup = $null; backupSha256 = $null; sha256 = $null }
        )
        $r = Invoke-Install @('profiler') $PkgV1
        Check ($r.Code -eq 7) "不明所有權拒絕（backup=$withBackup）"
        Check (Test-GameFileIs $foreign 'foreign-original') '第三方 class 原封不動'
        Check (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json')) '保留交易紀錄供檢查'
    }

    Start-Case '29. 單筆 state 復原不依賴已損毀的現況或安裝包'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '先建立完整安裝'
    $beforeState = Get-GameText '.mdc-patches/state.json'
    $afterState = $beforeState.Replace('v4.0', 'v4.1')
    $agentNow = Get-GameText $AGENT_REL
    Remove-Item -LiteralPath (GameFile $AGENT_REL)
    Set-PendingTransaction -Entries @([ordered]@{
        path = '.mdc-patches/state.json'; backup = '.mdc-patches/state.json'
        backupSha256 = (Get-TextSha $beforeState); sha256 = (Get-TextSha $afterState)
    })
    Write-TextFile (GameFile $AGENT_REL) $agentNow
    Write-TextFile (GameFile ".mdc-patches/backup/$TX_ID/.mdc-patches/state.json") $beforeState
    Write-TextFile (GameFile '.mdc-patches/state.json') $afterState
    $r = Invoke-Uninstall @('profiler')
    Check ($r.Code -eq 0) '無 manifest 也能以備份 state 復原再卸載'
    Check (Test-ModuleSet @('core')) '單筆交易還原後正確保留 core'
    Check (Test-ArgModules 'core') '啟動參數只剩 core'

    Start-Case '30. journal 不得清除與交易無關的空目錄'
    Reset-GameDir
    Set-PendingTransaction
    New-Item -ItemType Directory -Path (GameFile 'foreign-empty') | Out-Null
    $journalPath = GameFile '.mdc-patches/journal.json'
    $journal = [System.IO.File]::ReadAllText($journalPath) | ConvertFrom-Json
    $journal.createdDirs = @('foreign-empty')
    Write-TextFile $journalPath (ConvertTo-Json -InputObject $journal -Depth 12)
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '不相關目錄使整筆復原拒絕'
    Check (Test-Path -LiteralPath (GameFile 'foreign-empty') -PathType Container) '第三方空目錄仍存在'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) '拒絕發生在任何檔案復原之前'

    Start-Case '31. 檔案早已就位但沒有安裝紀錄：仍要寫下 state.json'
    Reset-GameDir
    Write-TextFile (GameFile $AGENT_REL) $C_AGENT_V1
    $r = Invoke-Install @('core') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ModuleSet @('core')) '寫下了 state.json'
    Check (Test-ArgModules 'core') '補上啟動參數'
    $r = Invoke-Install @('core') $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match '不需要任何變更') '再裝一次判定為無變更'

    Start-Case '32. 狀態目錄被換成目錄接點：拒絕，不寫到遊戲目錄外'
    Reset-GameDir
    $outsideState = Join-Path $TempRoot 'outside-state'
    if (Test-Path -LiteralPath $outsideState) { Remove-Item -LiteralPath $outsideState -Recurse -Force }
    New-Item -ItemType Directory -Path $outsideState -Force | Out-Null
    New-Item -ItemType Junction -Path (GameFile '.mdc-patches') -Target $outsideState | Out-Null
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7（路徑上有接點）'
    Check (@(Get-ChildItem -LiteralPath $outsideState -Force).Count -eq 0) '沒有把 agent jar／state／journal／備份寫到遊戲目錄外'
    Check (Test-JsonIsOriginal) '啟動設定沒動'
    # 只拆接點本身，不能讓後續的 Remove-Item -Recurse 穿過去砍掉目標目錄
    [System.IO.Directory]::Delete((GameFile '.mdc-patches'))

    Start-Case '33. manifest 的 agent source 指向安裝包外：拒絕'
    Reset-GameDir
    $PkgEvilSource = Join-Path $TempRoot 'pkg-evil-source'
    if (Test-Path -LiteralPath $PkgEvilSource) { Remove-Item -LiteralPath $PkgEvilSource -Recurse -Force }
    Copy-Item -LiteralPath $PkgSolo -Destination $PkgEvilSource -Recurse -Force
    Write-TextFile (Join-Path $TempRoot 'outside-agent.jar') 'solo-agent'
    $evilManifestPath = Join-Path $PkgEvilSource 'manifest.json'
    $evilManifest = [System.IO.File]::ReadAllText($evilManifestPath) | ConvertFrom-Json
    $evilManifest.agent.source = '../outside-agent.jar'
    Write-TextFile $evilManifestPath (ConvertTo-Json -InputObject $evilManifest -Depth 12)
    $r = Invoke-Install @('solo') $PkgEvilSource
    Check ($r.Code -eq 7) '結束代碼 7（來源路徑不安全）'
    Check (-not (Test-GameFile $AGENT_REL)) '沒有從安裝包外複製檔案進遊戲目錄'

    Start-Case '34. manifest 的模組 id 含會寫進啟動參數的特殊字元：以安裝包錯誤拒絕'
    Reset-GameDir
    $PkgBadId = Join-Path $TempRoot 'pkg-bad-id'
    if (Test-Path -LiteralPath $PkgBadId) { Remove-Item -LiteralPath $PkgBadId -Recurse -Force }
    Copy-Item -LiteralPath $PkgSolo -Destination $PkgBadId -Recurse -Force
    $badManifestPath = Join-Path $PkgBadId 'manifest.json'
    $badManifest = [System.IO.File]::ReadAllText($badManifestPath) | ConvertFrom-Json
    $badManifest.modules[0].id = 'solo,evil" -Xmx1m'
    Write-TextFile $badManifestPath (ConvertTo-Json -InputObject $badManifest -Depth 12)
    $r = Invoke-Install @('solo') $PkgBadId
    Check ($r.Code -eq 6) '結束代碼 6，而不是寫進啟動設定'
    Check ((Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有寫入任何東西'

    Start-Case '35. 沒有 journal 的備份：保留資料，不擅自當成可刪孤兒'
    Reset-GameDir
    Write-TextFile (GameFile ".mdc-patches/backup/$TX_ID/$AGENT_REL") $C_AGENT_V1
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-GameFileIs ".mdc-patches/backup/$TX_ID/$AGENT_REL" $C_AGENT_V1) '未辨識備份保留原內容'
    Check (Test-ModuleSet @('core', 'profiler')) '安裝照常完成'

    Start-Case '36. 舊版紀錄裡的 Windows 裝置名稱：在任何寫入前拒絕'
    Reset-GameDir
    $deviceState = [ordered]@{ schemaVersion = 1; jarSha256 = ('0' * 64); packageVersion = '0.2.11'
        modules = @([ordered]@{ id = 'core'; name = 'core'; version = '0.2.11'; files = @([ordered]@{ path = 'zombie/mdc/NUL.class'; sha256 = ('0' * 64) }) }) }
    Write-TextFile (GameFile '.mdc-patches/state.json') (ConvertTo-Json -InputObject $deviceState -Depth 12)
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '裝置路徑以不安全路徑拒絕'
    Check (-not (Test-GameFile $AGENT_REL) -and (Test-JsonIsOriginal)) '尚未寫入任何東西'

    Start-Case '37. 預測得到的暫存路徑連到其他檔案：不得截斷外部資料'
    Reset-GameDir
    $sentinel = Join-Path $TempRoot 'unrelated-sentinel.txt'
    Write-TextFile $sentinel 'unrelated original bytes'
    New-Item -ItemType Directory -Path (GameFile '.mdc-patches') -Force | Out-Null
    New-Item -ItemType HardLink -Path (GameFile '.mdc-patches/state.json.tmp') -Target $sentinel | Out-Null
    New-Item -ItemType HardLink -Path (GameFile '.mdc-patches/journal.json.tmp') -Target $sentinel | Out-Null
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '安裝成功'
    Check ([System.IO.File]::ReadAllText($sentinel) -eq 'unrelated original bytes') '外部資料完全保留'
    Check (Test-ModuleSet @('core', 'profiler')) '安裝紀錄完整'

    Start-Case '38. 明示遊戲目錄無效：不得改用有效的環境變數目錄'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '先建立可卸載的對照安裝'
    $previousGameDir = $env:PZ_GAMEDIR
    try {
        $env:PZ_GAMEDIR = $GameDir
        $r = Invoke-Installer @('-NonInteractive', '-Action', 'uninstall', '-All',
            '-GameDir', (Join-Path $TempRoot 'missing-game'))
        Check ($r.Code -eq 3) '無效明示路徑以 exit 3 拒絕'
        Check (Test-ModuleSet @('core', 'profiler')) '沒有卸載另一份有效遊戲'
        Check (Test-ArgModules 'core,profiler') '另一份遊戲的啟動設定不變'
    } finally { $env:PZ_GAMEDIR = $previousGameDir }

    Start-Case '39. CLI 大寫模組 ID：切換變體仍安裝指定的模組'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) '先安裝 standard'
    $r = Invoke-Install @('CLIENT-FIXES-LOWMEM') $PkgV1
    Check ($r.Code -eq 0) '大小寫不影響合法模組選擇'
    Check (Test-ModuleSet @('core', 'client-fixes-lowmem')) 'lowmem 確實取代 standard'
    Check (Test-ArgModules 'core,client-fixes-lowmem') '啟動參數用 manifest 的小寫 id'

    Start-Case '40. agent 來源子目錄是接點：SHA 相同仍不得離開套件'
    Reset-GameDir
    $PkgJunctionSource = Join-Path $TempRoot 'pkg-junction-source'
    Copy-Item -LiteralPath $PkgSolo -Destination $PkgJunctionSource -Recurse -Force
    $outsideAgent = Join-Path $TempRoot 'outside-agent-dir'
    Move-Item -LiteralPath (Join-Path $PkgJunctionSource 'agent') -Destination $outsideAgent
    New-Item -ItemType Junction -Path (Join-Path $PkgJunctionSource 'agent') -Target $outsideAgent | Out-Null
    try {
        $r = Invoke-Install @('solo') $PkgJunctionSource
        Check ($r.Code -eq 7) '來源接點以 exit 7 拒絕'
        Check (-not (Test-GameFile $AGENT_REL)) '沒有複製套件外的來源檔'
    } finally { [System.IO.Directory]::Delete((Join-Path $PkgJunctionSource 'agent')) }

    Start-Case '41. 已知 class 路徑上的第三方內容不能由 journal 冒認'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_WS) 'third-party-content'
    Set-PendingTransaction -Entries @(
        [ordered]@{ path = $P_FIX_WS; backup = $null; backupSha256 = $null; sha256 = (Get-TextSha 'our-old-worldstreamer') }
    )
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '內容不是該交易的影像，拒絕復原'
    Check (Test-GameFileIs $P_FIX_WS 'third-party-content') '已知路徑也不會刪除不明內容'
    Check (Test-GameFile '.mdc-patches/journal.json') 'journal 保留'

    Start-Case '42. 完整發布後被外部改動：保留現況與備份'
    Reset-GameDir
    Set-PendingTransaction
    Write-TextFile (GameFile $AGENT_REL) 'unknown-external-change'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '未知影像拒絕'
    Check (Test-GameFileIs $AGENT_REL 'unknown-external-change') '未知現況不被覆蓋'
    Check (Test-GameFileIs ".mdc-patches/backup/$TX_ID/$AGENT_REL" $C_AGENT_V1) '前影像備份保留'
    Write-TextFile (GameFile $AGENT_REL) $C_AGENT_V1
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '人工還原可辨認影像後可繼續'

    Start-Case '43. 復原終態無法發布：不能先刪唯一備份'
    Reset-GameDir
    Set-PendingTransaction
    $journalLock = [System.IO.File]::Open((GameFile '.mdc-patches/journal.json'),
        [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::Read)
    try { $r = Invoke-Install @('profiler') $PkgV1 }
    finally { $journalLock.Dispose() }
    Check ($r.Code -eq 10) '終態寫入受阻，明確回報復原未完成'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) 'agent jar 已正確復原'
    Check (Test-GameFileIs ".mdc-patches/backup/$TX_ID/$AGENT_REL" $C_AGENT_V1) '未發布終態前備份仍在'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '釋放 journal 後安全重入'
    Check (-not (Test-GameFile '.mdc-patches/journal.json')) '完成後清除交易'

    Start-Case '44. agent jar 是 hardlink：修復時不能寫穿外部檔案'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    $sentinel = Join-Path $TempRoot 'hardlink-agent-sentinel.txt'
    Write-TextFile $sentinel 'keep-external-bytes'
    Remove-Item -LiteralPath (GameFile $AGENT_REL)
    New-Item -ItemType HardLink -Path (GameFile $AGENT_REL) -Target $sentinel | Out-Null
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '只替換遊戲目錄內的檔名'
    Check ($r.Out -match '將重新寫入修復') '提示是修復'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) 'agent jar 修復成功'
    Check ([System.IO.File]::ReadAllText($sentinel) -eq 'keep-external-bytes') '外部同 inode 內容保持不變'

    Start-Case '45. 備份損毀：整批復原之前拒絕'
    Reset-GameDir
    Set-PendingTransaction
    Write-TextFile (GameFile ".mdc-patches/backup/$TX_ID/$AGENT_REL") 'corrupt-backup'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 10) '備份指紋不符'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V2) '沒有用損毀備份蓋掉現況'
    Check (Test-GameFile '.mdc-patches/journal.json') '保留交易供修復備份後重跑'

    Start-Case '46. 復原目標變成目錄：不得複製進目錄後冒稱成功'
    Reset-GameDir
    Set-PendingTransaction
    Remove-Item -LiteralPath (GameFile $AGENT_REL)
    New-Item -ItemType Directory -Path (GameFile $AGENT_REL) | Out-Null
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '目標類型不同，拒絕'
    Check (@(Get-ChildItem -LiteralPath (GameFile $AGENT_REL)).Count -eq 0) '沒有把 backup 複製到錯誤子路徑'
    Check (Test-GameFileIs ".mdc-patches/backup/$TX_ID/$AGENT_REL" $C_AGENT_V1) '唯一備份保留'

    Start-Case '47. 全新安裝中斷且原包已不在：由交易影像復原（含啟動設定）'
    Reset-GameDir
    $jsonWithArg = $ORIG_JSON.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"$($ARG_PREFIX)core`"`n")
    Write-TextFile (GameFile $AGENT_REL) $C_AGENT_V1
    Write-TextFile (GameFile ".mdc-patches/backup/$TX_ID/$LAUNCHER_REL") $ORIG_JSON
    Write-TextFile (GameFile $LAUNCHER_REL) $jsonWithArg
    $journal = [ordered]@{
        schemaVersion = 1; txId = $TX_ID; committed = $false
        entries = @(
            [ordered]@{ path = $AGENT_REL; backup = $null; backupSha256 = $null; sha256 = (Get-TextSha $C_AGENT_V1) }
            [ordered]@{ path = $LAUNCHER_REL; backup = $LAUNCHER_REL; backupSha256 = (Get-TextSha $ORIG_JSON); sha256 = (Get-TextSha $jsonWithArg) }
        )
        createdDirs = @()
    }
    Write-TextFile (GameFile '.mdc-patches/journal.json') (ConvertTo-Json -InputObject $journal -Depth 12)
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0) '不依賴 manifest 或尚未提交的 state'
    Check (-not (Test-GameFile $AGENT_REL)) '本交易寫入的 agent jar 被移除'
    Check (Test-JsonIsOriginal) '啟動設定回到交易前'
    Check (-not (Test-GameFile '.mdc-patches/journal.json')) '交易已安全清除'

    # ------------------------------------------------------------ 48-51：英文介面
    # 遊戲目錄名本身含中文，檢查 CJK 前先把路徑拿掉
    $cjk = '[\p{IsCJKUnifiedIdeographs}\u3000-\u303f\uff00-\uffef]'

    Start-Case '48. -Lang en：乾淨目錄查狀態輸出英文'
    Reset-GameDir
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0) '結束代碼 0'
    Check ($r.Out -match 'no modules installed') '報告未安裝（英文）'
    Check ($r.Out -match 'Available') '列出可安裝模組（英文）'
    Check ($r.Out.Replace($GameDir, '') -notmatch $cjk) 'status 輸出沒有中日韓字元'

    Start-Case '49. -Lang en：安裝結果與中文路徑相同'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '中文對照安裝成功'
    $zhState = [System.IO.File]::ReadAllText((GameFile '.mdc-patches/state.json'))
    $zhJson = Get-GameText $LAUNCHER_REL
    Reset-GameDir
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-Modules', 'profiler') 'en'
    Check ($r.Code -eq 0) '結束代碼 0'
    Check (Test-ModuleSet @('core', 'profiler')) '安裝 core + profiler'
    Check ([System.IO.File]::ReadAllText((GameFile '.mdc-patches/state.json')) -eq $zhState) 'state.json 與中文安裝完全相同'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $zhJson) '啟動設定與中文安裝完全相同'
    Check ($r.Out -match 'Done: 2 module\(s\) installed') '英文成功訊息'
    Check ($r.Out.Replace($GameDir, '') -notmatch $cjk) 'install 輸出沒有中日韓字元'

    Start-Case '50. -Lang en：參數錯誤給英文訊息與代碼 2'
    Reset-GameDir
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'en'
    Check ($r.Code -eq 2) 'install 未指定模組 => 2'
    Check ($r.Out -match 'No modules to install were given') '英文錯誤訊息'
    Check ($r.Out -match 'Exit code: 2') '英文結束代碼行'

    Start-Case '51. -Lang 只接受 auto、12 語代碼與 zh/en'
    Reset-GameDir
    $r = Invoke-Status $PkgV1 'xx'
    Check ($r.Code -ne 0) '非法語言代碼 => 非 0'
    Check ($r.Out -match 'ParameterArgumentValidationError') '由參數驗證擋下'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有寫入任何東西'
    $r = Invoke-Status $PkgV1 'ptbr'
    Check ($r.Code -eq 0 -and -not $r.Out.Contains('ParameterArgumentValidationError') -and -not $r.Out.Contains('安裝狀態')) '-Lang ptbr（不分大小寫）可用'

    # ------------------------------------------------------------ 52-57：和替換遊戲 class 的其他 MOD 共存
    Start-Case '52. 別的 MOD 蓋掉完整版要修補的 class：拒裝並指向相容版，相容版裝得上'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_TIDAM) 'pzopt-tidam'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7) '完整版結束代碼 7'
    Check ($r.Out -match 'client-fixes-compat') '訊息指向 client-fixes-compat'
    Check ($r.Out -match '不要只刪除上面列出的檔案') '提醒不要只刪列出的檔案'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-Modules', 'client-fixes-standard') 'en'
    Check ($r.Code -eq 7 -and $r.Out -match 'install the compatible version instead') '英文訊息同樣指向相容版'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 0) '相容版結束代碼 0'
    Check ($r.Out -match 'SecurityException') '警告外來 class 在 42.22 本身就會出事'
    Check (Test-ModuleSet @('core', 'client-fixes-compat')) 'state.json 記錄 core + compat'
    Check (Test-ArgModules 'core,client-fixes-compat') '啟動參數是相容版'
    Check (Test-GameFileIs $P_FIX_TIDAM 'pzopt-tidam') '別的 MOD 的檔案沒被動'
    Reset-GameDir
    Write-TextFile (GameFile $P_VEH) 'pzopt-vehicle'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7) '相容版也會撞到的 class：結束代碼 7'
    Check ($r.Out -notmatch 'client-fixes-compat') '不建議裝不上的相容版'
    Check ($r.Out -match '自己的卸載器把它完整移除後再安裝') '給一般的移除指引'
    Check (Test-GameFileIs $P_VEH 'pzopt-vehicle') '外來檔案原封不動'

    Start-Case '53. 互動安裝的計畫卡：完整版裝不上時預選相容版'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_TIDAM) 'pzopt-tidam'
    $r = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('Y')
    Check ($r.Code -eq 0) '直接按 Y 安裝成功'
    Check ($r.Out.Contains('版本：相容版') -and $r.Out.Contains("$P_FIX_TIDAM 換掉同一批遊戲程式")) '計畫卡預選相容版並說明原因'
    Check (Test-ModuleSet @('core', 'client-fixes-compat')) '預設選到相容版'
    Check ($r.Out.Contains('[OK] 已安裝：客戶端修復（相容版）') -and $r.Out.Contains('[3/3] [OK] 寫入安裝紀錄') -and -not $r.Out.Contains('要安裝什麼')) '和主選單同一套進度與完成畫面，沒有逐題流程'
    Reset-GameDir
    $r = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('V', '1', 'Y')
    Check ($r.Code -eq 0) '乾淨目錄的計畫卡照常運作'
    Check ($r.Out.Contains('版本：省記憶體版') -and -not $r.Out.Contains('換掉同一批遊戲程式') -and $r.Out.Contains('[1] 客戶端修復・標準版')) '乾淨目錄不推相容版；[V] 列出版本'
    Check (Test-ModuleSet @('core', 'client-fixes-standard')) '照 [V] 的選擇安裝標準版'

    Start-Case '54. 同一個 class 的外來內部類別也算蓋掉；名字相近的別的 class 只警告'
    Reset-GameDir
    $foreignInner = 'zombie/vehicles/BaseVehicle$Foreign.class'
    Write-TextFile (GameFile $foreignInner) 'pzopt-inner'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7'
    Check ($r.Out.Contains($foreignInner)) '訊息指出那個內部類別檔'
    Check (Test-GameFileIs $foreignInner 'pzopt-inner') '外來檔案原封不動'
    Reset-GameDir
    Write-TextFile (GameFile 'zombie/vehicles/basevehicle$lower.class') 'pzopt-inner'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 7) '檔名大小寫不同也算同一個 class'
    Reset-GameDir
    Write-TextFile (GameFile 'zombie/vehicles/BaseVehicleHelper.class') 'other-class'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 0) '名字相近的別的 class 不擋安裝'
    Check ($r.Out -match 'SecurityException') '但警告它在 42.22 本身就會出事'
    Check (Test-GameFileIs 'zombie/vehicles/BaseVehicleHelper.class' 'other-class') '別的 class 原封不動'

    Start-Case '55. PZ_Optimization AOT 快取：拒絕安裝；卸載照樣能清掉自己那一條'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_AOT
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) 'AOT 快取開著：安裝結束代碼 7'
    Check ($r.Out -match 'aotCache') '告訴使用者怎麼關 AOT 快取'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有寫入任何檔案'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $JSON_AOT) '啟動設定沒被改'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match 'aotCache') 'status 只警告不失敗'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    # 模擬 pzopt 之後把啟動設定改成 AOT 形態（它只改自己的參數，別人的照留）
    $aotWithOurs = $JSON_AOT.Replace('"-XX:AOTCacheOutput=pzopt/aot/pzopt.aot"]', "`"-XX:AOTCacheOutput=pzopt/aot/pzopt.aot`",`"$($ARG_PREFIX)core,profiler`"]")
    Write-TextFile (GameFile $LAUNCHER_REL) $aotWithOurs
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0) 'AOT 形態下全部卸載成功'
    Check ((@(Get-TopVmArgs) -join '|') -ceq '-Xmx4096m|-XX:AOTCacheOutput=pzopt/aot/pzopt.aot') '只拿掉自己那一條，pzopt 的參數保留'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) 'agent jar 與 state 都清掉'

    Start-Case '56. 啟動設定的其他形狀'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) '{"classpath":["projectzomboid.jar","."],"vmArgs":[]}'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '. 排在 jar 後面不影響 agent：可以安裝'
    Check (Test-ArgModules 'core,profiler') '空的 vmArgs 也能加上參數'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) '{"classpath":["other.jar","projectzomboid.jar"],"vmArgs":[]}'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match '驗證遊戲檔案的完整性' -and $r.Out -notmatch 'aotCache') 'jar 前面另有 jar：結束代碼 7，給還原的一般指引'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) '{not json'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match 'ProjectZomboid64.json 無法解析') '無法解析：結束代碼 7'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) '{"classpath":[".","projectzomboid.jar"]}'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match '格式和原版不同') '沒有 vmArgs：結束代碼 7'
    Reset-GameDir
    Remove-Item -LiteralPath (GameFile $LAUNCHER_REL)
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match '沒有 ProjectZomboid64.json') '沒有啟動設定：結束代碼 7'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '以上都沒有寫入任何檔案'

    Start-Case '56b. 遊戲 jar 前面另有 jar：確定沒有遊戲 class 才放行（PZO 的 PZOptimEngine.jar），其他照舊擋'
    $ENGINE = 'PZOptimEngine.jar'
    $ENGINE_ENTRIES = [ordered]@{ 'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`r`nPremain-Class: com.pzoptimizer.PZOAgent`r`n`r`n"; 'com/pzoptimizer/PZOEntrypoint.class' = 'x'; 'com/pzoptimizer/zombie.txt' = 'x' }
    $JSON_PZO = $ORIG_JSON.Replace('zombie/gameStates/MainScreenState', 'com/pzoptimizer/PZOEntrypoint').Replace('"projectzomboid.jar"', "`"PZOptimEngine.jar`",`n`t`t`"projectzomboid.jar`"")
    Reset-GameDir
    New-OtherJar $ENGINE $ENGINE_ENTRIES
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_PZO
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ArgModules 'core,profiler')) '先裝 PZO 再裝本包：裝得進去'
    $now = Get-GameText $LAUNCHER_REL | ConvertFrom-Json
    Check ($now.mainClass -ceq 'com/pzoptimizer/PZOEntrypoint' -and (@($now.classpath) -join '|') -ceq '.|PZOptimEngine.jar|projectzomboid.jar') 'PZO 的啟動類別與 classpath 原封不動'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -notmatch 'aotCache' -and $r.Out -notmatch '驗證遊戲檔案的完整性') 'status 不把它說成 PZ_Optimization，也不叫人還原'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $JSON_PZO -and (Test-GameFile $ENGINE)) '全部移除：啟動設定回到 PZO 裝好的樣子'
    # 不認名字、不只看第一顆：另一個 MOD 的 jar 照樣放行，後面那顆有問題照樣擋
    $JSON_TWO = $JSON_PZO.Replace("`"$ENGINE`",", "`"$ENGINE`",`"mods/Other Mod.jar`",")
    Reset-GameDir
    New-OtherJar $ENGINE $ENGINE_ENTRIES
    New-OtherJar 'mods/Other Mod.jar' ([ordered]@{ 'other/A.class' = 'x' })
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_TWO
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '兩顆都沒有遊戲 class：裝得進去'
    Reset-GameDir
    New-OtherJar $ENGINE $ENGINE_ENTRIES
    New-OtherJar 'mods/Other Mod.jar' ([ordered]@{ 'zombie/core/Core.class' = 'x' })
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_TWO
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '第二顆帶遊戲 class：結束代碼 7'
    foreach ($bad in @(
            @{ Why = '帶遊戲 class'; Entries = [ordered]@{ 'com/pzoptimizer/A.class' = 'x'; 'zombie/iso/IsoChunk.class' = 'x' } },
            @{ Why = '帶 Kahlua class'; Entries = [ordered]@{ 'se/krka/kahlua/vm/KahluaThread.class' = 'x' } },
            @{ Why = '多版本 jar 裡帶遊戲 class'; Entries = [ordered]@{ 'META-INF/versions/25/zombie/core/Core.class' = 'x' } },
            @{ Why = '遊戲 class 名稱結尾多一條斜線'; Entries = [ordered]@{ 'zombie/core/Core.class/' = '' } },
            @{ Why = 'manifest 只用 CR 換行的 Class-Path'; Entries = [ordered]@{ 'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`rClass-Path: lib/other.jar`r`r"; 'a/B.class' = 'x' } },
            @{ Why = 'manifest 用 Class-Path 再帶進別的 jar'; Entries = [ordered]@{ 'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`r`nClass-Path: lib/other.jar`r`n`r`n"; 'a/B.class' = 'x' } })) {
        Reset-GameDir
        New-OtherJar $ENGINE $bad.Entries
        Write-TextFile (GameFile $LAUNCHER_REL) $JSON_PZO
        $r = Invoke-Install @('profiler') $PkgV1
        Check ($r.Code -eq 7 -and $r.Out -match '驗證遊戲檔案的完整性' -and $r.Out -notmatch 'aotCache') "$($bad.Why)：結束代碼 7"
    }
    Reset-GameDir
    Write-TextFile (GameFile $ENGINE) 'not a zip'
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_PZO
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7) '打不開的 jar：結束代碼 7'
    # 除了前兩個，指的都是存在、乾淨的 jar：擋的是寫法本身。最後兩個從安裝器所在的磁碟機、資料夾算起
    Push-Location -LiteralPath $TempRoot
    try {
        $fromRoot = $GameDir.Substring(2).Replace('\', '/') + '/mods/clean.jar'
        $fromFolder = $GameDir.Substring(0, 2) + (Split-Path -Leaf $GameDir) + '/mods/clean.jar'
        foreach ($entry in 'mods', 'mods/*', 'mods/projectzomboid.jar', 'mods\ProjectZomboid.jar', 'mods/a;b.jar', 'mods/clean.jar ', $fromRoot, $fromFolder) {
            Reset-GameDir
            foreach ($rel in 'mods/clean.jar', 'mods/projectzomboid.jar', 'mods/a;b.jar') { New-OtherJar $rel $ENGINE_ENTRIES }
            Write-TextFile (GameFile $LAUNCHER_REL) $JSON_PZO.Replace('PZOptimEngine.jar', $entry.Replace('\', '\\'))
            $r = Invoke-Install @('profiler') $PkgV1
            Check ($r.Code -eq 7 -and $r.Out -match '驗證遊戲檔案的完整性') "不確定是哪一個檔案的寫法（$entry）：結束代碼 7"
        }
    } finally { Pop-Location }
    Reset-GameDir
    New-OtherJar 'mods/clean.jar' $ENGINE_ENTRIES
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_PZO.Replace('PZOptimEngine.jar', (GameFile 'mods/clean.jar').Replace('\', '/'))
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '完整的絕對路徑：裝得進去'
    Reset-GameDir
    New-OtherJar $ENGINE $ENGINE_ENTRIES
    New-OtherJar 'pzopt/aot/pzopt.jar' ([ordered]@{ 'pzopt/Boot.class' = 'x' })
    Write-TextFile (GameFile $LAUNCHER_REL) $JSON_PZO.Replace('"projectzomboid.jar"', '"pzopt/aot/pzopt.jar","projectzomboid.jar"')
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match 'aotCache') 'PZ_Optimization 的 AOT jar 不看內容，照舊擋並教人關快取'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '擋下時沒有寫入任何檔案'

    Start-Case '57. 舊版包登記的原版 class 路徑上是別的 MOD 的檔案：不當成認不出的舊版包'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_TIDAM) 'pzopt-tidam'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 0) '相容版結束代碼 0'
    Check ($r.Out -notmatch '舊版 patch') '沒有誤報成舊版包'
    Check (Test-GameFileIs $P_FIX_TIDAM 'pzopt-tidam') '別的 MOD 的檔案沒被動'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -notmatch '舊版 patch' -and $r.Out -match 'client-fixes-compat') '完整版以一般衝突拒裝並指向相容版，不說是舊版包'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_TIDAM) 'pzopt-tidam'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match '沒有東西需要卸載') '沒裝過本包時卸載回報沒東西可卸，不誤報舊版包'
    Write-TextFile (GameFile $P_LEGACY_GUARD) 'unknown-old-guard'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match '舊版 patch') '舊版包自己的 helper 還在時照樣當成認不出的舊版包擋下'

    # ------------------------------------------------------------ 58-66：agent 機制
    Start-Case '58. 從 0.2.x loose class 安裝升級：同一筆交易刪掉舊檔，模組沿用'
    Reset-GameDir
    Set-V1Install
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match '0\.2\.x 的舊版安裝' -and $r.Out -match 'SecurityException') 'status 說明舊版安裝在 42.22 會出事'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-All')
    Check ($r.Code -eq 0) '結束代碼 0'
    Check ($r.Out -match '移除舊版 0\.2\.11') '安裝計畫列出要移除舊版 loose class'
    Check (-not (Test-Path -LiteralPath (GameFile 'zombie'))) '0.2.x 的 loose class（含 zombie/mdc helper）全部刪掉'
    Check (Test-ModuleSet @('core', 'profiler', 'client-fixes-lowmem')) '沿用舊安裝的 lowmem 變體，-All 補上 profiler'
    Check ((Get-InstalledState).schemaVersion -eq 2) 'state.json 升級成 schemaVersion 2'
    Check (Test-ArgModules 'core,profiler,client-fixes-lowmem') '啟動參數正確'
    Check (Test-GameFileIs $AGENT_REL $C_AGENT_V1) 'agent jar 已放好'

    Start-Case '59. 0.2.x 的檔案被改過：拒絕升級，什麼都不動'
    Reset-GameDir
    Set-V1Install 'zombie/core/Core.class'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 8) '結束代碼 8'
    Check (Test-GameFileIs 'zombie/core/Core.class' 'hand-edited') '被改過的檔案沒被刪'
    Check (Test-GameFileIs 'zombie/mdc/MdcPatchRuntime.class' 'v1-runtime') '其他舊檔也沒動（整筆中止）'
    Check (-not (Test-GameFile $AGENT_REL) -and (Test-JsonIsOriginal)) '沒有寫入 agent 或啟動參數'

    Start-Case '60. 0.2.x 安裝只能整組移除'
    Reset-GameDir
    Set-V1Install
    $r = Invoke-Uninstall @('client-fixes-lowmem')
    Check ($r.Code -eq 2) '非互動只移除一部分：代碼 2'
    Check (Test-GameFile $P_FIX_TIDAM) '被擋下時沒刪檔'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0) '-All 結束代碼 0'
    Check (-not (Test-Path -LiteralPath (GameFile 'zombie')) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) 'loose class 與 state 都清掉'
    Check (Test-JsonIsOriginal) '啟動設定沒動'

    Start-Case '61. 啟動設定被 Steam 換回原版：status 說沒啟用，卸載照樣清檔，重裝補回'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match '已安裝但沒有啟用' -and $r.Out -match '遊戲更新後要重新安裝') 'status：已安裝但沒有啟用，遊戲更新後要重新安裝新版'
    $r = Invoke-Uninstall @('client-fixes-standard')
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal)) '只移除一部分時不把參數補回去'
    Check (Test-ModuleSet @('core')) '紀錄只剩 core'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ArgModules 'core,client-fixes-standard')) '重裝補回啟動參數'
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0) '全部卸載結束代碼 0'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) 'agent jar 與 state 清掉，啟動設定不變'

    Start-Case '62. 保留使用者自己的修改與其他 Java agent，卸載後逐位元組回到使用者的版本'
    Reset-GameDir
    $userJson = $ORIG_JSON.Replace('"-Xmx3072m"', '"-Xmx8g"').Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"-javaagent:ZombieBuddy.jar`",`n`t`t`"-Duser.language=CH`"`n").Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"-agentlib:zbNative`"")
    Write-TextFile (GameFile $LAUNCHER_REL) $userJson
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '結束代碼 0'
    Check ($r.Out -match 'ZombieBuddy\.jar' -and $r.Out -match 'zbNative') '列出其他 Java agent、說明不動它們'
    $args62 = @(Get-TopVmArgs)
    Check (($args62 -join '|') -ceq "$($ARG_PREFIX)core,profiler|-Djava.awt.headless=true|--enable-native-access=ALL-UNNAMED|-Xmx8g|-Djava.library.path=win64/;.|-javaagent:ZombieBuddy.jar|-Duser.language=CH") '使用者的參數原樣、自己那條排在最前面（先於其他 Java agent）'
    $j = [System.IO.File]::ReadAllText((GameFile $LAUNCHER_REL)) | ConvertFrom-Json
    Check ((@($j.windows.'10.0.17134'.vmArgs) -join '|') -ceq '-XX:+UseZGC|-agentlib:zbNative') 'windows 區段原樣'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $userJson) '卸載後逐位元組回到使用者的版本'

    Start-Case '63. 自己的參數重複或寫成絕對路徑：安裝後只剩一條'
    Reset-GameDir
    $dupJson = $ORIG_JSON.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"$($ARG_PREFIX)core`",`n`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"-agentpath:C:\\Games\\PZ\\.mdc-patches\\mdc-agent-loader.dll=C:\\Games\\PZ\\.mdc-patches\\MinidoracatClientPatches.jar=modules=core`",`n`t`t`"-javaagent:$AGENT_REL=modules=core`"`n")
    Write-TextFile (GameFile $LAUNCHER_REL) $dupJson
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ArgModules 'core,profiler')) '只剩一條正確的參數'
    Check (@(Get-TopVmArgs | Where-Object { $_ -like '*MinidoracatClientPatches*' }).Count -eq 1) '舊的三條都拿掉了（含直接以 -javaagent 指向本包 jar 的寫法）'

    Start-Case '64. 帶 BOM、CRLF 的啟動設定：保留 BOM 與換行'
    Reset-GameDir
    $crlf = $ORIG_JSON.Replace("`n", "`r`n")
    [System.IO.File]::WriteAllText((GameFile $LAUNCHER_REL), $crlf, (New-Object System.Text.UTF8Encoding($true)))
    $bomSha = Get-GameBytesSha $LAUNCHER_REL
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ArgModules 'core,profiler')) '安裝成功'
    $raw = [System.IO.File]::ReadAllBytes((GameFile $LAUNCHER_REL))
    Check ($raw[0] -eq 0xEF -and $raw[1] -eq 0xBB -and $raw[2] -eq 0xBF) 'BOM 保留'
    Check (-not ([System.Text.Encoding]::UTF8.GetString($raw) -match "[^`r]`n")) '換行仍是 CRLF'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and (Get-GameBytesSha $LAUNCHER_REL) -eq $bomSha) '卸載後逐位元組回到原檔'

    Start-Case '65. agent jar 被手動刪掉：status 警告遊戲會起不來，卸載拿掉啟動參數'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Remove-Item -LiteralPath (GameFile $AGENT_REL)
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match '遊戲會起不來') 'status 警告'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '卸載後啟動設定回原樣、狀態清掉'

    Start-Case '66. 遊戲更新換了 jar：status 說明修補不會啟用；新版包照常安裝'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Copy-Item -LiteralPath $script:JarOther -Destination (GameFile 'projectzomboid.jar') -Force
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out -match '遊戲和安裝修補時不是同一版' -and $r.Out -notmatch '遊戲已經更新') 'status 說明遊戲版本和安裝時不同、修補不會啟用'
    $PkgNew = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-new-game') -PackageVersion 'v5.0' -JarSha (Get-Sha $script:JarOther) -AgentText 'agent-for-new-game' -ModuleSpecs $ModuleSpecs
    $r = Invoke-Install @('profiler') $PkgNew
    Check ($r.Code -eq 0 -and $r.Out -match '不同遊戲版本') '新版包照常安裝（提示舊安裝是別的遊戲版本）'
    Check ((Get-InstalledState).packageVersion -eq 'v5.0' -and (Test-GameFileIs $AGENT_REL 'agent-for-new-game') -and (Test-ArgModules 'core,profiler')) '換成新版 agent，啟動參數仍只有一條'

    Start-Case '67. 巢狀 class 的修補（LuaManager$Exposer）：資料夾裡的外層或同名內部類別都算蓋掉'
    Reset-GameDir
    Write-TextFile (GameFile 'zombie/Lua/LuaManager.class') 'foreign-outer'
    $r = Invoke-Install @('core') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out -match '蓋掉本包要修補的 class') '外層 LuaManager.class：結束代碼 7'
    Check ((Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '什麼都沒寫'
    Reset-GameDir
    Write-TextFile (GameFile 'zombie/Lua/LuaManager$Exposer.class') 'foreign-inner'
    $r = Invoke-Install @('core') $PkgV1
    Check ($r.Code -eq 7) '同名內部類別 LuaManager$Exposer.class：結束代碼 7'
    Check (Test-GameFileIs 'zombie/Lua/LuaManager$Exposer.class' 'foreign-inner') '外來檔案原封不動'

    Start-Case '68. 安裝紀錄被刪掉但啟動設定還留著本包的參數：卸載拿掉它，不回「沒東西要卸載」'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ArgModules 'core,profiler')) '前置安裝成功'
    Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and $r.Out -notmatch '沒有東西需要卸載') '結束代碼 0，有動作'
    Check (Test-JsonIsOriginal) '啟動設定逐位元組回到原樣（遊戲不會因為找不到 agent jar 起不來）'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒有留下狀態目錄'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and $r.Out -match '沒有東西需要卸載') '再跑一次：沒東西要卸載'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force
    $brokenJson = (Get-GameText $LAUNCHER_REL) + '}{ not json'
    Write-TextFile (GameFile $LAUNCHER_REL) $brokenJson
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 7 -and $r.Out -notmatch '沒有東西需要卸載') '啟動設定解析不了、裡面還有本包的參數：結束代碼 7，不回報沒東西要卸載'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $brokenJson) '啟動設定沒被動'
    Write-TextFile (GameFile $LAUNCHER_REL) '{ not json at all'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and $r.Out -match '沒有東西需要卸載') '啟動設定解析不了但沒提到本包：照舊回報沒東西要卸載'
    Write-TextFile (GameFile $LAUNCHER_REL) '{ "vmArgs": ["-agentpath:.mdc-patches/mdc-agent-loader.dll=other.jar" not json'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 7 -and $r.Out -notmatch '沒有東西需要卸載') '啟動設定解析不了、只提到本包的載入器：結束代碼 7'
    [System.IO.File]::WriteAllBytes((GameFile $LAUNCHER_REL), [byte[]](0x7B, 0xFF, 0xFE, 0x7D))
    $badSha = Get-GameBytesSha $LAUNCHER_REL
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 7 -and $r.Out -notmatch '沒有東西需要卸載' -and (Get-GameBytesSha $LAUNCHER_REL) -eq $badSha) '啟動設定不是合法 UTF-8（讀不出文字）：結束代碼 7，檔案沒被動'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force
    $r = Invoke-Uninstall @('profiler')
    Check ($r.Code -eq 2 -and -not (Test-JsonIsOriginal)) '非互動又沒有 -All：只能整條拿掉，要求 -All（代碼 2），什麼都不動'
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    Write-TextFile (GameFile $P_FIX_TIDAM) $C_LEGACY_TIDAM_STD
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal)) '同時有整組吻合的舊版包：同一筆交易拿掉啟動參數'
    Check (-not (Test-GameFile $P_LEGACY_GUARD) -and -not (Test-GameFile $P_FIX_TIDAM) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '舊版包的檔案也移除，沒有留下狀態目錄'

    Start-Case '69. zombie/mdc 底下沒有紀錄的 class（舊版殘留）：拒裝，不讓它蓋掉 agent jar 的同名 class'
    Reset-GameDir
    Write-TextFile (GameFile 'zombie/mdc/MdcPatchRuntime.class') 'stale-helper'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('zombie/mdc/MdcPatchRuntime.class')) '結束代碼 7，訊息指出那個檔'
    Check (Test-GameFileIs 'zombie/mdc/MdcPatchRuntime.class' 'stale-helper') '殘留檔原封不動'
    Check ((Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '什麼都沒寫'

    Start-Case '70. Windows 智慧型應用程式控制在強制模式：拒裝且不寫任何檔案；已裝的 status 提醒移除，卸載照常'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_SAC = '1'
    try {
        $r = Invoke-Install @('profiler') $PkgV1
        Check ($r.Code -eq 11 -and $r.Out.Contains('mdc-agent-loader.dll') -and $r.Out.Contains('Uninstall-Patches.bat')) '結束代碼 11，訊息說明載入器會被擋、已裝的怎麼移除'
        Check ((Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '什麼都沒寫'
        $env:MDC_PATCHES_TEST_SAC = '0'
        $r = Invoke-Install @('profiler') $PkgV1
        Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'profiler'))) '關閉時照常安裝'
        $env:MDC_PATCHES_TEST_SAC = '1'
        $r = Invoke-Status $PkgV1
        Check ($r.Code -eq 0 -and $r.Out.Contains('Uninstall-Patches.bat')) '裝好之後才變成強制模式：status 提醒全部移除'
        $r = Invoke-UninstallAll $PkgV1
        Check ($r.Code -eq 0 -and (Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '強制模式下照樣卸載得掉'
        $env:MDC_PATCHES_TEST_SAC = '2'
        $r = Invoke-Install @('profiler') $PkgV1
        Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'profiler')) -and $r.Out.Contains('Uninstall-Patches.bat')) '評估模式：照常安裝並警告之後可能被擋'
    } finally { Remove-Item Env:MDC_PATCHES_TEST_SAC -ErrorAction SilentlyContinue }

    # ------------------------------------------------------------ 遊戲記憶體上限（-Xmx）
    $Interact = { param([string[]]$extra, [string[]]$lines, [string]$lang = 'zh') Invoke-Installer (@('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) + $extra) $lang $lines }
    $JsonWith = { param([string]$xmx) $ORIG_JSON.Replace('"-Xmx3072m"', "`"$xmx`"") }
    $MemInstall = { param([string]$mb) Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-Modules', 'profiler', '-MemoryMb', $mb) }
    $Mem8192 = $ORIG_JSON.Replace('-Xmx3072m', '-Xmx8192m')
    # stdin 轉向時 Read-Host 的提示文字不會出現在輸出裡，用說明行判斷有沒有問
    $AskZh = '建議調到'

    Start-Case '71. 32 GB 互動安裝：建議 8192 MB，按 Enter 就調高；status 顯示、全部移除時保留並說明'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Interact @() @('V', '2', 'Y')
        Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-lowmem'))) '安裝成功'
        Check ($r.Out.Contains('記憶體上限：3072 -> 8192 MB') -and $r.Out.Contains('[OK] 記憶體上限：8192 MB')) '計畫卡預選調高到建議值，完成畫面列出'
        $top = @(Get-TopVmArgs)
        Check ($top[0] -like "$ARG_PREFIX*" -and $top -ccontains '-Xmx8192m' -and -not ($top -ccontains '-Xmx3072m')) '頂層改成 -Xmx8192m，自己那條仍在最前面'
        $r = Invoke-Status $PkgV1
        Check ($r.Out.Contains('遊戲記憶體上限：8192 MB')) 'status 顯示 8192 MB'
        $r = Invoke-UninstallAll
        Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $Mem8192) '全部移除後只差 -Xmx（不改回）'
        Check ($r.Out.Contains('維持 8192 MB')) '移除時說明記憶體上限維持不變'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '72. 16 GB 建議 6144、輸入 N 不調；12 GB 建議 4096'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '16'
    try {
        $r = & $Interact @() @('M', 'Y')
        Check ($r.Code -eq 0 -and $r.Out.Contains('記憶體上限：3072 -> 6144 MB') -and $r.Out.Contains('[M] 記憶體維持 3072 MB') -and (Test-ModuleSet @('core', 'client-fixes-lowmem'))) '預選 6144，照常安裝'
        Check ($r.Out.Contains('記憶體上限：3072 MB（不變）') -and @(Get-TopVmArgs) -ccontains '-Xmx3072m') '按 M：維持 3072'
        $env:MDC_PATCHES_TEST_RAM_GB = '12'
        $r = & $Interact @('-Modules', 'client-fixes-lowmem') @('N', 'N')
        Check ($r.Code -eq 0 -and $r.Out.Contains('建議調到 4096 MB') -and $r.Out.Contains('不需要任何變更')) '12 GB 問 4096；不調時不需要任何變更'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '73. 已安裝後再跑一次互動安裝：只改記憶體，修補檔與紀錄不變；調過之後不再問'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    $stateSha = Get-GameBytesSha '.mdc-patches/state.json'
    $agentSha = Get-GameBytesSha $AGENT_REL
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Interact @('-Modules', 'profiler') @('', 'Y')
        Check ($r.Code -eq 0 -and @(Get-TopVmArgs) -ccontains '-Xmx8192m' -and (Test-ArgModules 'core,profiler')) '只改記憶體也會寫入'
        Check ((Get-GameBytesSha '.mdc-patches/state.json') -eq $stateSha -and (Get-GameBytesSha $AGENT_REL) -eq $agentSha) 'state.json 與 agent jar 不變'
        $r = & $Interact @('-Modules', 'profiler') @('N', 'N')
        Check ($r.Code -eq 0 -and -not $r.Out.Contains($AskZh) -and $r.Out.Contains('不需要任何變更')) '已是建議值：不問、不需要任何變更'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '74. 不該問的情況：已經夠大、非互動、裝不上；-Xmx3g 會問並寫成 MB'
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        Reset-GameDir
        Write-TextFile (GameFile $LAUNCHER_REL) (& $JsonWith '-Xmx12288m')
        $r = & $Interact @('-Modules', 'profiler') @('Y', 'N')
        Check ($r.Code -eq 0 -and -not $r.Out.Contains($AskZh) -and (Test-ModuleSet @('core', 'profiler')) -and @(Get-TopVmArgs) -ccontains '-Xmx12288m') '已經比建議值大：不問、照常安裝、值不動'
        Reset-GameDir
        $r = Invoke-Install @('profiler') $PkgV1
        Check ($r.Code -eq 0 -and -not $r.Out.Contains($AskZh) -and @(Get-TopVmArgs) -ccontains '-Xmx3072m') '-NonInteractive：不問、不動'
        Reset-GameDir
        Write-TextFile (GameFile 'zombie/mdc/MdcPatchRuntime.class') 'stale-helper'
        $r = & $Interact @('-Modules', 'profiler') @('N', 'N')
        Check ($r.Code -eq 7 -and -not $r.Out.Contains($AskZh) -and (Test-JsonIsOriginal)) '有衝突裝不上：代碼 7，不問、啟動設定原樣'
        Reset-GameDir
        Write-TextFile (GameFile $LAUNCHER_REL) (& $JsonWith '-Xmx3g')
        $r = & $Interact @('-Modules', 'profiler') @('', 'Y')
        Check ($r.Code -eq 0 -and $r.Out.Contains($AskZh) -and (Get-GameText $LAUNCHER_REL).Contains('"-Xmx8192m"') -and -not (Get-GameText $LAUNCHER_REL).Contains('-Xmx3g')) '-Xmx3g 當成 3072 MB，調高後寫成 -Xmx8192m'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '75. 認不得的記憶體設定：互動時不問、照常安裝；-MemoryMb 拒絕；status 說無法判斷'
    $weird = [ordered]@{
        '沒有 -Xmx'             = $ORIG_JSON.Replace("`t`t`"-Xmx3072m`",`n", '')
        '兩條 -Xmx'             = $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xmx3072m`",`n`t`t`"-Xmx4096m`",")
        'k 單位'                = & $JsonWith '-Xmx3145728k'
        '數字太長'              = & $JsonWith '-Xmx3000000g'
        '另有 -XX:MaxHeapSize'  = $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xmx3072m`",`n`t`t`"-XX:MaxHeapSize=4g`",")
        'windows 區段另有 -Xmx' = $ORIG_JSON.Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"-Xmx4g`"")
    }
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        foreach ($k in $weird.Keys) {
            Reset-GameDir
            Write-TextFile (GameFile $LAUNCHER_REL) $weird[$k]
            $r = & $MemInstall '8192'
            Check ($r.Code -eq 7 -and (Get-GameText $LAUNCHER_REL) -ceq $weird[$k] -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) "$k：-MemoryMb 代碼 7，什麼都沒寫"
            $r = & $Interact @('-Modules', 'profiler') @('Y')
            Check ($r.Code -eq 0 -and -not $r.Out.Contains($AskZh) -and (Test-ModuleSet @('core', 'profiler'))) "$k：互動時不問、照常安裝"
            $r = Invoke-Status $PkgV1
            Check ($r.Out.Contains('遊戲記憶體上限：無法判斷')) "$k：status 說無法判斷"
            $r = Invoke-UninstallAll
            Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $weird[$k]) "$k：移除後逐字回到原樣"
        }
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '76. -MemoryMb：非互動照做、可調低、不合法的值代碼 2、會讓遊戲起不來時代碼 7'
    Reset-GameDir
    $r = & $MemInstall '6144'
    Check ($r.Code -eq 0 -and @(Get-TopVmArgs) -ccontains '-Xmx6144m' -and (Test-ArgModules 'core,profiler')) '6144：套用並加上自己那條'
    $r = & $MemInstall '6144'
    Check ($r.Code -eq 0 -and $r.Out.Contains('不需要任何變更')) '等於目前值：不需要任何變更'
    $r = & $MemInstall '4096'
    Check ($r.Code -eq 0 -and @(Get-TopVmArgs) -ccontains '-Xmx4096m') '可以調低'
    $r = & $MemInstall '100'
    Check ($r.Code -eq 2) '小於 3072：代碼 2'
    $r = & $MemInstall 'abc'
    Check ($r.Code -eq 2) '不是數字：代碼 2'
    Reset-GameDir
    $xms = $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xms4096m`",`n`t`t`"-Xmx3072m`",")
    Write-TextFile (GameFile $LAUNCHER_REL) $xms
    $r = & $MemInstall '3072'
    Check ($r.Code -eq 7 -and (Get-GameText $LAUNCHER_REL) -ceq $xms) '-Xms4096m 時目標 3072：代碼 7、不寫'
    $r = & $MemInstall '4096'
    Check ($r.Code -eq 0 -and @(Get-TopVmArgs) -ccontains '-Xmx4096m') '-Xms4096m 時目標 4096：可以'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-Xmx3072m",', "`"-XX:InitialHeapSize=1g`",`n`t`t`"-Xmx3072m`",")
    $r = & $MemInstall '8192'
    Check ($r.Code -eq 7) '-XX:InitialHeapSize 認不得：代碼 7'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"-Xms6g`"")
    $r = & $MemInstall '4096'
    Check ($r.Code -eq 7) 'windows 區段 -Xms6g 大於目標：代碼 7'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Interact @('-Modules', 'profiler', '-MemoryMb', '8192') @('Y', 'N')
        Check ($r.Code -eq 0 -and -not $r.Out.Contains($AskZh) -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') '互動時帶 -MemoryMb：不問，照指定值'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '77. 英文介面'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Interact @('-Modules', 'profiler') @('', 'Y') 'en'
        Check ($r.Code -eq 0 -and $r.Out.Contains('8192 MB is recommended') -and $r.Out.Contains('3072 -> 8192 MB') -and -not $r.Out.Contains($AskZh)) '英文詢問'
        $mem = @($r.Raw -split "`n" | Where-Object { $_ -match 'memory|recommended' })
        Check ($mem.Count -ge 3 -and -not (($mem -join '') -match '[\u3000-\u9fff\uff00-\uffef]')) '記憶體段沒有中文字'
        $r = Invoke-Installer @('-NonInteractive', '-Action', 'uninstall', '-GameDir', $GameDir, '-All') 'en'
        Check ($r.Code -eq 0 -and $r.Out.Contains('stays at 8192 MB')) '英文移除說明'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '78. BOM、CRLF、使用者參數與其他 agent：調記憶體後全部移除，只差 -Xmx'
    Reset-GameDir
    $user78 = $ORIG_JSON.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"-javaagent:ZombieBuddy.jar`",`n`t`t`"-Duser.language=CH`"`n").Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"-agentlib:zbNative`"").Replace("`n", "`r`n")
    $utf8Bom = New-Object System.Text.UTF8Encoding($true)
    [System.IO.File]::WriteAllText((GameFile $LAUNCHER_REL), $user78, $utf8Bom)
    $r = & $MemInstall '8192'
    Check ($r.Code -eq 0 -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') '安裝並調高'
    $r = Invoke-UninstallAll
    $want = $utf8Bom.GetPreamble() + $utf8Bom.GetBytes($user78.Replace('-Xmx3072m', '-Xmx8192m'))
    $got = [System.IO.File]::ReadAllBytes((GameFile $LAUNCHER_REL))
    Check ($r.Code -eq 0 -and [Convert]::ToBase64String($got) -ceq [Convert]::ToBase64String([byte[]]$want)) '位元組等於原檔只把 3072 換成 8192'

    Start-Case '79. 選單安裝走計畫卡：預選調高記憶體，[V] 改選省記憶體版'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = Invoke-Installer @('-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('1', 'V', '2', 'Y', '', '0')
        Check ($r.Code -eq 0 -and $r.Out.Contains('記憶體上限：3072 -> 8192 MB') -and @(Get-TopVmArgs) -ccontains '-Xmx8192m' -and (Test-ModuleSet @('core', 'client-fixes-lowmem'))) '選單：計畫卡預選 8192，換成省記憶體版後安裝'
        Check ($r.Out.Contains('版本：標準版') -and $r.Out.Contains('這台電腦有 32 GB 記憶體') -and $r.Out.Contains('版本：省記憶體版') -and -not $r.Out.Contains($AskZh)) '先建議標準版並說明原因；換版後重畫；不另外問記憶體'
        Check ($r.Out.Contains('[OK] 已安裝：客戶端修復（省記憶體版）') -and $r.Out.Contains('[OK] 記憶體上限：8192 MB') -and $r.Out.Contains('[3/3] [OK] 寫入安裝紀錄')) '完成畫面列出結果'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '80. 安裝紀錄被刪掉後的移除：也說明記憶體上限維持不變'
    Reset-GameDir
    $r = & $MemInstall '8192'
    Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and $r.Out.Contains('維持 8192 MB') -and (Get-GameText $LAUNCHER_REL) -ceq $Mem8192) '拿掉啟動參數、保留 8192，並說明'

    $Quick = { param([string[]]$lines, [string]$pkg = $PkgV1, [string]$lang = 'zh') Invoke-Installer @('-Action', 'quick', '-GameDir', $GameDir, '-PackageDir', $pkg) $lang $lines }

    Start-Case '81. quick 乾淨目錄：8 GB 裝省記憶體版；32 GB 裝標準版並問記憶體；再跑一次不需要變更'
    Reset-GameDir
    $r = & $Quick @('Y')
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-lowmem')) -and (Test-ArgModules 'core,client-fixes-lowmem')) '8 GB：core + lowmem'
    Check ($r.Out.Contains('安裝計畫') -and -not $r.Out.Contains('要安裝什麼') -and -not $r.Out.Contains('要用哪個版本')) '直接顯示安裝計畫，不問要裝什麼、哪個版本'
    Reset-GameDir
    $r = & $Quick @('N')
    Check ($r.Code -eq 0 -and $r.Out.Contains('已取消') -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '確認時輸入 N：取消，沒有寫入'
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Quick @('', 'Y')
        Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-standard')) -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') '32 GB：core + standard，Enter 調到 8192'
        $r = & $Quick @('N', 'N')
        Check ($r.Code -eq 0 -and $r.Out.Contains('不需要任何變更')) '再跑一次：不需要任何變更'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '82. quick 沿用已裝的變體與其他模組，更新到新包（32 GB 也不換成標準版）'
    Reset-GameDir
    $r = Invoke-Install @('profiler', 'client-fixes-lowmem') $PkgV1
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Quick @('N', 'Y') $PkgV2
        Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'profiler', 'client-fixes-lowmem')) -and (Test-ArgModules 'core,profiler,client-fixes-lowmem')) '模組照舊'
        Check ((Test-GameFileIs $AGENT_REL $C_AGENT_V2) -and (Get-InstalledState).packageVersion -eq 'v4.1') 'agent jar 與紀錄更新到新包'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '83. quick 遇到別的 MOD 蓋掉完整版的 class：改裝相容版；相容版也裝不上時代碼 7'
    Reset-GameDir
    Write-TextFile (GameFile $P_FIX_TIDAM) 'pzopt-tidam'
    $r = & $Quick @('Y')
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-compat')) -and $r.Out.Contains('改裝相容版')) '改裝相容版並說明'
    Check (Test-GameFileIs $P_FIX_TIDAM 'pzopt-tidam') '別的 MOD 的檔案沒被動'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Write-TextFile (GameFile $P_FIX_TIDAM) 'pzopt-tidam'
    $r = & $Quick @('Y') $PkgV2
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-compat')) -and $r.Out.Contains('取代變體')) '已裝標準版後才出現衝突：換成相容版'
    Reset-GameDir
    Write-TextFile (GameFile $P_VEH) 'pzopt-vehicle'
    $r = & $Quick @('Y')
    Check ($r.Code -eq 7 -and -not $r.Out.Contains('改裝相容版') -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '相容版也裝不上：代碼 7，不寫入'

    Start-Case '84. quick 從 0.2.x 升級、接管舊 v3.0 包：沿用原來的變體'
    Reset-GameDir
    Set-V1Install
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Quick @('N', 'Y')
        Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-lowmem')) -and (Get-InstalledState).schemaVersion -eq 2 -and -not (Test-Path -LiteralPath (GameFile 'zombie'))) '0.2.x lowmem：32 GB 仍是 lowmem，舊 loose class 刪掉'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }
    Reset-GameDir
    Write-TextFile (GameFile $P_LEGACY_GUARD) $C_LEGACY_GUARD
    Write-TextFile (GameFile $P_FIX_TIDAM) $C_LEGACY_TIDAM_STD
    $r = & $Quick @('Y')
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-standard')) -and $r.Out.Contains('接管舊版包') -and -not (Test-Path -LiteralPath (GameFile 'zombie'))) '舊 v3.0 標準版：8 GB 仍是 standard，舊檔接管後刪掉'

    Start-Case '85. quick 非互動、未完成交易、英文、沒有變體、沒有安裝包、位置參數'
    Reset-GameDir
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'quick', '-GameDir', $GameDir, '-PackageDir', $PkgV1)
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-lowmem'))) '-NonInteractive：不問直接裝'
    Reset-GameDir
    Set-PendingTransaction
    $r = & $Quick @('Y')
    Check ($r.Code -eq 0 -and $r.Out -match '復原' -and (Test-GameFileIs $AGENT_REL $C_AGENT_V1) -and -not (Test-GameFile '.mdc-patches/journal.json') -and (Test-ModuleSet @('core', 'client-fixes-lowmem'))) '未完成交易：先復原再照常'
    $r = Invoke-Installer @('quick', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'en' @('N', 'N')
    Check ($r.Code -eq 0 -and $r.Out.Contains('Already up to date')) '英文：已是目標狀態'
    Reset-GameDir
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'quick', '-GameDir', $GameDir, '-PackageDir', $PkgSolo)
    Check ($r.Code -eq 2) '包裡沒有客戶端修復變體：代碼 2'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'quick', '-GameDir', $GameDir)
    Check ($r.Code -eq 6) '沒有 manifest.json：代碼 6'
    $r = Invoke-Installer @('quick', '-NonInteractive', '-GameDir', $GameDir, '-PackageDir', $PkgV1)
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-lowmem'))) '位置參數 quick（一行指令後面加 quick 就是這樣傳）'

    Start-Case '86. -Lang auto：依序看 Windows 顯示語言清單（登錄）、顯示語言、地區格式，第一個對得到的語言勝出'
    Reset-GameDir
    $ErrorActionPreference = 'Continue'
    # 第 1 欄是 MDC_PATCHES_TEST_LANGS（取代登錄的顯示語言清單，- ＝空）；義大利文不在 12 語內，退回英文
    foreach ($row in @(@('-', 'en-US', 'zh-TW', $false), @('-', 'zh-TW', 'en-US', $true), @('-', 'en-US', 'en-US', $false), @('-', 'it-IT', 'it-IT', $false),
            @('zh-Hant-TW,en-US', 'en-US', 'en-US', $true), @('en-US,zh-Hant-TW', 'zh-TW', 'zh-TW', $false))) {
        $env:MDC_PATCHES_TEST_LANGS = $row[0]
        $cmd = "[Threading.Thread]::CurrentThread.CurrentUICulture = '$($row[1])'; [Threading.Thread]::CurrentThread.CurrentCulture = '$($row[2])'; & '$Installer' -NonInteractive -Action status -GameDir '$GameDir' -PackageDir '$PkgV1'; exit `$LASTEXITCODE"
        $out = (& powershell.exe -NoProfile -ExecutionPolicy Bypass -Command $cmd 2>&1 | Out-String)
        Write-OutLog "auto $($row[0]) $($row[1]) $($row[2])" $LASTEXITCODE $out
        Check ($LASTEXITCODE -eq 0 -and $out.Contains('安裝狀態') -eq $row[3] -and $out.Contains('Install status') -ne $row[3]) "顯示語言清單 $($row[0])、顯示語言 $($row[1])、地區格式 $($row[2])：$(if ($row[3]) { '中文' } else { '英文' })"
    }
    Remove-Item Env:MDC_PATCHES_TEST_LANGS
    $ErrorActionPreference = 'Stop'

    # ------------------------------------------------------------ 87–93 主選單 [5] 調整記憶體上限
    # 選單吞掉動作的錯誤、行程仍 exit 0：錯誤看輸出裡的「（代碼 N）」。每個動作後多餵一個 '' 回主選單，再 '0' 離開。
    $Menu = { param([string[]]$lines, [string]$lang = 'zh', [string]$pkg = $PkgV1)
        $a = @('-GameDir', $GameDir); if ($pkg) { $a += @('-PackageDir', $pkg) }
        Invoke-Installer $a $lang $lines }
    $NoTmp = { @(Get-ChildItem -LiteralPath $GameDir -Filter '*.tmp' -Force).Count -eq 0 }

    Start-Case '87. 主選單顯示目前值與建議值（唯讀）；認不得時選 [5] 代碼 7'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Menu @('0')
        Check ($r.Code -eq 0 -and $r.Out.Contains('[5] 記憶體上限：3072 MB（建議 8192）')) '32 GB：目前 3072、建議 8192'
        $env:MDC_PATCHES_TEST_RAM_GB = '8'
        $r = & $Menu @('0')
        Check ($r.Raw -match '\[5\] 記憶體上限：3072 MB\r?\n') '8 GB：只有目前值'
        $two = $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xmx3072m`",`n`t`t`"-Xmx4096m`",")
        Write-TextFile (GameFile $LAUNCHER_REL) $two
        $r = & $Menu @('5', '', '0')
        Check ($r.Out.Contains('[5] 記憶體上限：無法判斷') -and $r.Out.Contains('（代碼 7）') -and (Get-GameText $LAUNCHER_REL) -ceq $two) '兩條 -Xmx：無法判斷，選 [5] 代碼 7、不寫'
        Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '全程沒有建立 .mdc-patches'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '88. 沒裝修補選 [1] 建議值：只改 -Xmx；相同時不需要變更；N 取消；沒有建議值時不能選 1'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Menu @('5', '1', 'Y', '', '0') 'zh' ''
        Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $Mem8192 -and $r.Out.Contains('3072 → 8192 MB') -and $r.Out.Contains('下次啟動遊戲生效')) '不帶安裝包也能改成 8192，其餘逐字不變'
        Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (& $NoTmp)) '沒有建立 .mdc-patches、沒有暫存檔'
        $r = & $Menu @('5', '1', '', '0')
        Check ($r.Out.Contains('目前已經是 8192 MB，不需要變更') -and $r.Out.Contains('[5] 記憶體上限：8192 MB（建議 8192）')) '已是建議值：不需要變更'
        $r = & $Menu @('5', '3', 'N', '', '0')
        Check ($r.Out.Contains('已取消') -and (Get-GameText $LAUNCHER_REL) -ceq $Mem8192) '確認輸入 N：已取消、不寫'
        $env:MDC_PATCHES_TEST_RAM_GB = '8'
        $r = & $Menu @('5', '1', '0', '', '0')
        Check ($r.Out.Contains('請輸入：0 / 2 / 3') -and -not $r.Out.Contains('[1] 改成建議值')) '8 GB：沒有 [1]，輸入 1 被拒'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '89. 已裝修補：自己的參數原樣原位，state 與 agent jar 不變；BOM、CRLF、重複與別的 agent 也只差 -Xmx'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    $stateSha = Get-GameBytesSha '.mdc-patches/state.json'
    $agentSha = Get-GameBytesSha $AGENT_REL
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Menu @('5', '1', 'Y', '', '0')
        Check ($r.Code -eq 0 -and (Test-ArgModules 'core,profiler') -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') '改成 8192，自己那條仍在最前面'
        Check ((Get-GameBytesSha '.mdc-patches/state.json') -eq $stateSha -and (Get-GameBytesSha $AGENT_REL) -eq $agentSha) 'state.json 與 agent jar 不變'
        $r = Invoke-Status $PkgV1
        Check ($r.Out.Contains('遊戲記憶體上限：8192 MB') -and $r.Out.Contains('已啟用')) 'status：已啟用、8192 MB'
        $r = Invoke-UninstallAll
        Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $Mem8192) '全部移除後只差 -Xmx'
        # 負對照：安裝會把自己那條收成一條放最前；[5] 只改記憶體，不該順手動它們
        Reset-GameDir
        $mixed = $ORIG_JSON.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-javaagent:ZombieBuddy.jar`",`n`t`t`"$($ARG_PREFIX)core`",`n`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"$($ARG_PREFIX)core,profiler`"`n").Replace("`n", "`r`n")
        $utf8Bom = New-Object System.Text.UTF8Encoding($true)
        [System.IO.File]::WriteAllText((GameFile $LAUNCHER_REL), $mixed, $utf8Bom)
        $r = & $Menu @('5', '1', 'Y', '', '0')
        $want = $utf8Bom.GetPreamble() + $utf8Bom.GetBytes($mixed.Replace('-Xmx3072m', '-Xmx8192m'))
        $got = [System.IO.File]::ReadAllBytes((GameFile $LAUNCHER_REL))
        Check ($r.Code -eq 0 -and [Convert]::ToBase64String($got) -ceq [Convert]::ToBase64String([byte[]]$want)) '位元組等於原檔只把 3072 換成 8192（BOM、CRLF、兩條自己的、別的 agent 都原位）'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '90. [3] 恢復預設 3072：移除後逐字回原版；已是 3072 不需要變更；-Xms 大於 3072 時代碼 7'
    Reset-GameDir
    $r = & $MemInstall '8192'
    $r = & $Menu @('5', '3', 'Y', '', '0')
    Check ($r.Code -eq 0 -and $r.Out.Contains('8192 → 3072 MB') -and (Test-ArgModules 'core,profiler')) '恢復 3072，自己那條還在'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal)) '全部移除後逐字回到原版'
    $r = & $Menu @('5', '3', '', '0')
    Check ($r.Out.Contains('目前已經是 3072 MB，不需要變更')) '已是 3072：不需要變更'
    Write-TextFile (GameFile $LAUNCHER_REL) (& $JsonWith '-Xmx3g')
    $r = & $Menu @('5', '3', '', '0')
    Check ($r.Out.Contains('不需要變更') -and (Get-GameText $LAUNCHER_REL) -ceq (& $JsonWith '-Xmx3g')) '-Xmx3g 選恢復預設：字面不變'
    $xms = $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xms4096m`",`n`t`t`"-Xmx8192m`",")
    Write-TextFile (GameFile $LAUNCHER_REL) $xms
    $r = & $Menu @('5', '3', '', '0')
    Check ($r.Out.Contains('（代碼 7）') -and $r.Out.Contains('-Xms4096m') -and (Get-GameText $LAUNCHER_REL) -ceq $xms) '-Xms4096m 時恢復 3072：代碼 7、指出 -Xms、不寫'

    Start-Case '91. [2] 自訂：格式、下限、RAM 上限、過半警告、-Xms、Enter 取消、可調低'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Menu @('5', '2', 'abc', '100', '3071', '40000', '8g', '10240', 'Y', '', '0')
        Check ($r.Code -eq 0 -and @(Get-TopVmArgs) -ccontains '-Xmx10240m') '前五個重問，10240 套用'
        Check (@([regex]::Matches($r.Out, '請輸入 3072 以上的整數')).Count -eq 4 -and $r.Out.Contains('上限不能比它大') -and -not $r.Out.Contains('超過這台電腦記憶體')) '格式與下限錯四次、超過 RAM 一次；10240 不到一半不警告'
        $r = & $Menu @('5', '2', '4096', 'Y', '', '0')
        Check (@(Get-TopVmArgs) -ccontains '-Xmx4096m') '可以調低'
        $r = & $Menu @('5', '2', '', '', '0')
        Check ($r.Out.Contains('已取消') -and @(Get-TopVmArgs) -ccontains '-Xmx4096m') '直接 Enter：取消、不寫'
        $env:MDC_PATCHES_TEST_RAM_GB = '16'
        $r = & $Menu @('5', '2', '12288', 'Y', '', '0')
        Check ($r.Out.Contains('超過這台電腦記憶體（約 16 GB）的一半') -and @(Get-TopVmArgs) -ccontains '-Xmx12288m') '16 GB 設 12288：警告但套用'
        $env:MDC_PATCHES_TEST_RAM_GB = '0'
        $r = & $Menu @('5', '2', '65536', 'Y', '', '0')
        Check (@(Get-TopVmArgs) -ccontains '-Xmx65536m' -and -not $r.Out.Contains('[1] 改成建議值')) '偵測不到 RAM：不設上限、沒有建議值'
        $env:MDC_PATCHES_TEST_RAM_GB = '32'
        Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xms4096m`",`n`t`t`"-Xmx4096m`",")
        $r = & $Menu @('5', '2', '3500', '4096', '', '0')
        Check ($r.Out.Contains('-Xms4096m 大於 3500 MB') -and $r.Out.Contains('目前已經是 4096 MB')) '-Xms4096m：3500 重問，4096 等於目前值'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '92. 鎖、未完成交易、寫入失敗、PZ_Optimization'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $exeLock = [System.IO.File]::Open((GameFile 'ProjectZomboid64.exe'), [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::None)
        try { $r = & $Menu @('5', '', '0') } finally { $exeLock.Dispose() }
        Check ($r.Out.Contains('（代碼 4）') -and (Test-JsonIsOriginal)) '另一個管理器持鎖：代碼 4、不寫'
        # 未完成交易的佈景要在沒安裝過的目錄上做（state.json 交易前不存在）
        Set-PendingTransaction
        $r = & $Menu @('5', '1', 'Y', '', '0')
        Check ($r.Out.Contains('已復原到上一次動作前的狀態') -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches/journal.json'))) '先復原未完成交易、journal 清掉'
        Check ((Test-GameFileIs $AGENT_REL $C_AGENT_V1) -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') 'agent 回 v1，再改成 8192'
        $before = Get-GameText $LAUNCHER_REL
        $held = [System.IO.File]::Open((GameFile $LAUNCHER_REL), [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::Read)
        try { $r = & $Menu @('5', '3', 'Y', '', '0') } finally { $held.Dispose() }
        Check ($r.Out.Contains('寫不進 ProjectZomboid64.json') -and $r.Out.Contains('（代碼 1）') -and (Get-GameText $LAUNCHER_REL) -ceq $before -and (& $NoTmp)) '寫入被擋：代碼 1、原檔不變、沒有暫存檔'
        Reset-GameDir
        Write-TextFile (GameFile $LAUNCHER_REL) $JSON_AOT
        $r = & $Menu @('5', '1', 'Y', '', '0')
        $aot = Get-GameText $LAUNCHER_REL | ConvertFrom-Json
        Check ($r.Out.Contains('偵測到 PZ_Optimization') -and (@($aot.vmArgs) -join '|') -ceq '-Xmx8192m|-XX:AOTCacheOutput=pzopt/aot/pzopt.aot' -and (@($aot.classpath) -join '|') -ceq 'pzopt/aot/pzopt.jar|projectzomboid.jar') 'AOT 快取開著也能改，多一行警告、classpath 不動'
        Reset-GameDir
        Write-TextFile (GameFile $LAUNCHER_REL) '{"mainClass":"zombie/gameStates/MainScreenState","classpath":["projectzomboid.jar"],"vmArgs":["-Xmx3072m","-Dpzopt.heap=3072m,none,0"]}'
        $r = & $Menu @('5', '1', 'Y', '', '0')
        Check ($r.Out.Contains('偵測到 PZ_Optimization') -and @(Get-TopVmArgs) -ccontains '-Xmx8192m' -and @(Get-TopVmArgs) -ccontains '-Dpzopt.heap=3072m,none,0') 'AOT 關掉只剩 -Dpzopt.* 也警告'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    Start-Case '93. 英文介面'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Menu @('5', '1', 'Y', '', '0') 'en'
        Check ($r.Out.Contains('[5] Memory limit: 3072 MB (suggested 8192)') -and $r.Out.Contains('3072 -> 8192 MB') -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') '英文選單與變更'
        $mem = @($r.Raw -split "`n" | Where-Object { $_ -cmatch 'memory| MB' })
        Check ($mem.Count -ge 4 -and -not (($mem -join '') -match '[\u3000-\u9fff\uff00-\uffef]')) '記憶體相關行沒有中文字'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }

    # ------------------------------------------------------------ 94-99：PZ_Optimization 的 agent 形態（pzopt/agent/pzopt-agent.jar＋pzopt/overrides/、pzopt/branches/）
    $PzoptArg = '-javaagent:pzopt/agent/pzopt-agent.jar'
    $SetPzopt = { param([string]$cls, [string]$sub = 'overrides') Write-TextFile (GameFile 'pzopt/agent/pzopt-agent.jar') 'pzopt-agent'; Write-TextFile (GameFile "pzopt/$sub/$cls.class") 'pzopt-override' }

    Start-Case '94. pzopt/overrides 換了完整版要修補的 class：完整版拒裝、指向相容版、什麼都不寫'
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoChunk'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7) '結束代碼 7'
    Check ($r.Out.Contains('pzopt/overrides/zombie/iso/IsoChunk.class') -and $r.Out -match 'client-fixes-compat') '列出 pzopt 的檔案並指向相容版'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'

    Start-Case '95. 同一個目錄裝相容版：可以裝，自己排第一、pzopt 的參數原樣保留'
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoChunk'
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"$PzoptArg`"`n")
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-compat'))) '結束代碼 0，裝的是相容版'
    $args95 = @(Get-TopVmArgs)
    Check ($args95[0].StartsWith($ARG_PREFIX) -and @($args95 | Where-Object { $_ -ceq $PzoptArg }).Count -eq 1) '自己那條排第一，pzopt 那條原樣保留'
    Check ($r.Out.Contains('相容版也一樣') -and -not $r.Out.Contains('可以和它一起用')) '說明 PZ_Optimization 逐版核對，不說相容版一定能一起用'
    Check (Test-GameFileIs 'pzopt/overrides/zombie/iso/IsoChunk.class' 'pzopt-override') 'pzopt 的檔案沒被動'

    Start-Case '96. quick 與互動選單遇到 pzopt：直接改裝相容版'
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoChunk'
    $r = & $Quick @('Y')
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-compat'))) 'quick 裝到相容版'
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoChunk'
    $r = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('Y')
    Check ($r.Code -eq 0 -and $r.Out.Contains('版本：相容版') -and $r.Out.Contains('PZ_Optimization 換掉同一批遊戲程式') -and (Test-ModuleSet @('core', 'client-fixes-compat'))) '計畫卡預選相容版並說是 PZ_Optimization，按 Y 裝到相容版'

    Start-Case '97. 只有 pzopt/overrides、沒有 pzopt agent jar（卸載殘留）：不算衝突'
    Reset-GameDir
    Write-TextFile (GameFile 'pzopt/overrides/zombie/iso/IsoChunk.class') 'pzopt-override'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-standard'))) '完整版照裝'

    Start-Case '98. 先裝完整版、之後才裝 pzopt：status 警告並請玩家改裝相容版'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    & $SetPzopt 'zombie/iso/IsoChunk'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('PZ_Optimization 也換已安裝的修補要換的 class') -and $r.Out.Contains('改裝相容版')) 'status 警告、結束代碼 0'
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0 -and $r.Out.Contains('install the compatible version instead')) '英文警告'

    Start-Case '99. pzopt/overrides 換了 profiler 的 LuaCaller：profiler 拒裝'
    Reset-GameDir
    & $SetPzopt 'se/krka/kahlua/integration/LuaCaller'
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('pzopt/overrides/se/krka/kahlua/integration/LuaCaller.class')) '結束代碼 7，列出 pzopt 的檔案'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'

    Start-Case '99a. 只在 pzopt/branches、內部類、大小寫不同：完整版拒裝、指向相容版；兩個資料夾都有的只列一次'
    foreach ($cls in @('zombie/iso/IsoChunk', 'zombie/iso/IsoChunk$Inner', 'zombie/iso/isochunk')) {
        Reset-GameDir
        & $SetPzopt $cls 'branches'
        $r = Invoke-Install @('client-fixes-standard') $PkgV1
        Check ($r.Code -eq 7 -and $r.Out.Contains("pzopt/branches/$cls.class") -and $r.Out -match 'client-fixes-compat') "branches 的 ${cls}：代碼 7、指向相容版"
        Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'
    }
    & $SetPzopt 'zombie/iso/IsoChunk'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('pzopt/overrides/zombie/iso/IsoChunk.class') -and -not $r.Out.Contains('pzopt/branches/zombie/iso/')) '兩個資料夾都有：只列 overrides 那份'
    $r = & $Quick @('Y')
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-compat'))) 'quick 裝到相容版'

    Start-Case '99b. PZ_Optimization 也換相容版要的 class：完整版、相容版都拒裝，安裝、quick、status 都不建議相容版'
    foreach ($sub in @('overrides', 'branches')) {
        Reset-GameDir
        & $SetPzopt 'zombie/vehicles/BaseVehicle' $sub
        foreach ($variant in @('client-fixes-standard', 'client-fixes-compat')) {
            $r = Invoke-Install @($variant) $PkgV1
            Check ($r.Code -eq 7 -and $r.Out.Contains("pzopt/$sub/zombie/vehicles/BaseVehicle.class") -and -not $r.Out.Contains('請改裝相容版')) "$sub／${variant}：代碼 7、不建議相容版"
        }
        $r = & $Quick @('Y')
        Check ($r.Code -eq 7 -and -not $r.Out.Contains('請改裝相容版')) "$sub／quick：代碼 7、不建議相容版"
        Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'
        Reset-GameDir
        $r = Invoke-Install @('client-fixes-compat') $PkgV1
        & $SetPzopt 'zombie/vehicles/BaseVehicle' $sub
        $r = Invoke-Status $PkgV1
        Check ($r.Code -eq 0 -and $r.Out.Contains("pzopt/$sub/zombie/vehicles/BaseVehicle.class") -and $r.Out.Contains('請先移除 PZ_Optimization') -and -not $r.Out.Contains('改裝相容版')) "$sub／status：請玩家移除，不建議相容版"
    }

    Start-Case '99b2. 另有別的 MOD 的 loose class 蓋到相容版要的 class：status 不建議相容版'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    & $SetPzopt 'zombie/iso/IsoChunk'
    Write-TextFile (GameFile 'zombie/vehicles/BaseVehicle.class') 'foreign'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('請先移除 PZ_Optimization') -and -not $r.Out.Contains('改裝相容版')) 'status 請玩家移除，不建議裝不上的相容版'

    Start-Case '99b3. 資料夾讀不到：安裝以代碼 7 停止、不改檔案、說出是哪個資料夾；status 照樣印完'
    $denyList = New-Object System.Security.AccessControl.FileSystemAccessRule ([System.Security.Principal.WindowsIdentity]::GetCurrent().User), 'ListDirectory', 'Deny'
    $WithClosed = {
        param([string]$rel, [scriptblock]$body)
        $acl = Get-Acl -LiteralPath (GameFile $rel)
        $acl.AddAccessRule($denyList); Set-Acl -LiteralPath (GameFile $rel) -AclObject $acl
        try { & $body } finally { [void]$acl.RemoveAccessRule($denyList); Set-Acl -LiteralPath (GameFile $rel) -AclObject $acl }
    }
    foreach ($rel in @('pzopt/overrides/zombie', 'pzopt/branches/zombie', 'zombie/iso')) {
        Reset-GameDir
        & $SetPzopt 'zombie/iso/IsoCell'
        & $SetPzopt 'zombie/iso/IsoCell' 'branches'
        New-Item -ItemType Directory -Force -Path (GameFile 'zombie/iso') | Out-Null
        & $WithClosed $rel {
            $r = Invoke-Install @('client-fixes-standard') $PkgV1
            Check ($r.Code -eq 7 -and $r.Out.Contains('讀不到下面的檔案或資料夾') -and $r.Out.Contains($rel.Replace('/', '\'))) "${rel}：代碼 7，說出讀不到哪裡"
            Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'
        }
    }
    foreach ($rel in @('pzopt/overrides', 'zombie/iso')) {
        Reset-GameDir
        $r = Invoke-Install @('client-fixes-standard') $PkgV1
        & $SetPzopt 'zombie/iso/IsoChunk' $(if ($rel -like 'pzopt/*') { 'overrides' } else { 'branches' })
        New-Item -ItemType Directory -Force -Path (GameFile 'zombie/iso') | Out-Null
        & $WithClosed $rel {
            $r = Invoke-Status $PkgV1
            Check ($r.Code -eq 0 -and $r.Out.Contains('讀不到下面的檔案或資料夾') -and $r.Out.Contains('安裝包可提供') -and -not $r.Out.Contains('改裝相容版')) "已安裝、${rel} 讀不到：status 警告、內容完整、不建議相容版"
        }
    }

    # agent jar 的屬性都讀不到：不能當成沒有 agent
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoChunk'
    $denyList = New-Object System.Security.AccessControl.FileSystemAccessRule ([System.Security.Principal.WindowsIdentity]::GetCurrent().User), 'ReadAndExecute', 'ContainerInherit,ObjectInherit', 'None', 'Deny'
    & $WithClosed 'pzopt/agent' {
        $r = Invoke-Install @('client-fixes-standard') $PkgV1
        Check ($r.Code -eq 7 -and $r.Out.Contains('讀不到下面的檔案或資料夾') -and $r.Out.Contains('pzopt-agent.jar')) 'pzopt/agent 讀不到：代碼 7，說出讀不到哪裡'
        Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '沒有寫入任何東西'
    }

    Start-Case '99c. branches 沒撞到、agent jar 不在、branches 是連結：不擋'
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoCell' 'branches'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) '沒撞到照裝'
    Reset-GameDir
    Write-TextFile (GameFile 'pzopt/branches/zombie/iso/IsoChunk.class') 'pzopt-override'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) 'agent jar 不在照裝'
    Reset-GameDir
    & $SetPzopt 'zombie/iso/IsoCell'
    Write-TextFile (GameFile 'elsewhere/zombie/iso/IsoChunk.class') 'pzopt-override'
    New-Item -ItemType Junction -Path (GameFile 'pzopt/branches') -Target (GameFile 'elsewhere') | Out-Null
    try {
        $r = Invoke-Install @('client-fixes-standard') $PkgV1
        Check ($r.Code -eq 0) '不跟著連結走'
    } finally { [System.IO.Directory]::Delete((GameFile 'pzopt/branches')) }

    Start-Case '100. 沒有安裝紀錄但啟動設定還留著本包參數：status 警告遊戲可能開不起來'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('未安裝任何模組') -and $r.Out.Contains('沒有安裝紀錄') -and $r.Out.Contains('遊戲可能開不起來') -and $r.Out.Contains('全部移除')) '中文 status 警告啟動參數殘留且遊戲可能開不起來'
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0 -and $r.Out.Contains('no modules installed') -and $r.Out.Contains('no install record') -and $r.Out.Contains('may not start') -and $r.Out.Contains('Remove everything')) '英文 status 警告啟動參數殘留且遊戲可能開不起來'

    Start-Case '101. 本包參數放在 windows 區段的 vmArgs：安裝／移除拒絕，status 警告'
    Reset-GameDir
    $nestedJson = $ORIG_JSON.Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"$($ARG_PREFIX)core,profiler`"")
    Write-TextFile (GameFile $LAUNCHER_REL) $nestedJson
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('其他區段也有本包的啟動參數')) '安裝：代碼 7，說明其他區段也有本包參數'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $nestedJson -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '安裝被擋下時啟動設定與目錄都沒有動'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 7 -and $r.Out.Contains('其他區段也有本包的啟動參數') -and (Get-GameText $LAUNCHER_REL) -ceq $nestedJson) '無安裝紀錄下全部移除：代碼 7、不改啟動設定'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('其他區段也有本包的啟動參數') -and $r.Out.Contains('手動刪掉')) '中文 status 警告其他區段參數並請手動刪掉'
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0 -and $r.Out.Contains('in another section') -and $r.Out.Contains('delete it by hand')) '英文 status 警告其他區段參數並請手動刪掉'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '正常安裝成功'
    $installedNested = (Get-GameText $LAUNCHER_REL).Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"-javaagent:$AGENT_REL=modules=core`"")
    Write-TextFile (GameFile $LAUNCHER_REL) $installedNested
    $r = Invoke-Uninstall @('profiler')
    Check ($r.Code -eq 7 -and (Get-GameText $LAUNCHER_REL) -ceq $installedNested -and (Test-ModuleSet @('core', 'profiler'))) '部分移除：代碼 7、不動啟動設定與狀態'
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 7 -and (Get-GameText $LAUNCHER_REL) -ceq $installedNested -and (Test-GameFile $AGENT_REL)) '全部移除：代碼 7、不刪 agent 與啟動設定'

    Start-Case '102. 沒有安裝紀錄但 .mdc-patches 檔案還在：帶包可清、變造或無包拒刪、保留未知檔案'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Remove-Item -LiteralPath (GameFile '.mdc-patches/state.json') -Force
    $r = Invoke-UninstallAll
    Check ($r.Code -eq 8 -and (Test-GameFile $AGENT_REL) -and (Test-GameFile $LOADER_REL) -and -not (Test-JsonIsOriginal)) '沒帶安裝包無法驗 SHA：代碼 8，不刪檔也不改啟動設定'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal) -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '帶安裝包 SHA 吻合：拿掉參數並清掉 .mdc-patches'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Remove-Item -LiteralPath (GameFile '.mdc-patches/state.json') -Force
    Write-TextFile (GameFile $AGENT_REL) 'tampered'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 8 -and (Test-GameFileIs $AGENT_REL 'tampered') -and (Test-GameFile $LOADER_REL) -and -not (Test-JsonIsOriginal)) 'agent 被變造：代碼 8，全部不動'
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    Remove-Item -LiteralPath (GameFile '.mdc-patches/state.json') -Force
    Write-TextFile (GameFile '.mdc-patches/user-note.txt') 'keep-me'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0 -and (Test-JsonIsOriginal) -and -not (Test-GameFile $AGENT_REL) -and -not (Test-GameFile $LOADER_REL) -and (Test-GameFileIs '.mdc-patches/user-note.txt' 'keep-me') -and $r.Out.Contains('不是本包的檔案')) '清掉本包檔案與參數，保留 .mdc-patches 內非本包檔案並警告'

    Start-Case '103. 主選單 [5] 偵測新版 agent 形式 pzopt；只裝 profiler 與 pzopt 撞檔時不誤推相容版'
    Reset-GameDir
    Write-TextFile (GameFile 'pzopt/agent/pzopt-agent.jar') 'pzopt-agent'
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        $r = & $Menu @('5', '1', 'Y', '', '0')
        Check ($r.Code -eq 0 -and $r.Out.Contains('偵測到 PZ_Optimization') -and @(Get-TopVmArgs) -ccontains '-Xmx8192m') '只放 pzopt-agent.jar：選單 [5] 仍警告 PZ_Optimization，記憶體照改'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }
    Reset-GameDir
    $r = Invoke-Install @('profiler') $PkgV1
    & $SetPzopt 'se/krka/kahlua/integration/LuaCaller'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('PZ_Optimization 也換已安裝的修補要換的 class') -and -not $r.Out.Contains('改裝相容版')) '中文 status：只裝 profiler 撞到 pzopt 時不誤建議改裝相容版'
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0 -and $r.Out.Contains('PZ_Optimization also replaces') -and -not $r.Out.Contains('install the compatible version instead')) '英文 status：只裝 profiler 撞到 pzopt 時不誤建議改裝相容版'

    # ------------------------------------------------------------ 104-107：Chad Optimizer（-javaagent:chadboot/ChadBoot.jar）
    $ChadArg = '-javaagent:chadboot/ChadBoot.jar'
    $AddChad = { param([string]$text) $text.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"$ChadArg`"`n") }
    $ChadJson = & $AddChad $ORIG_JSON

    Start-Case '104. 啟動設定有 Chad Optimizer：安裝、quick、互動安裝、選單都擋，什麼都不寫'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $ChadJson
    Write-TextFile (GameFile 'chadboot/ChadBoot.jar') 'chad-boot'
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('Chad Optimizer') -and $r.Out.Contains('不能一起用') -and $r.Out.Contains('不要手動刪 chadboot') -and $r.Out.Contains('沒有變更任何檔案')) '相容版也擋：代碼 7，說明不能一起用、不要手動刪'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $ChadJson -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-GameFileIs 'chadboot/ChadBoot.jar' 'chad-boot')) '啟動設定、chadboot 都沒動，沒有建立 .mdc-patches'
    $r = & $Quick @('Y')
    Check ($r.Code -eq 7 -and $r.Out.Contains('不能一起用') -and -not $r.Out.Contains('安裝計畫') -and -not $r.Out.Contains('改裝相容版')) 'quick：代碼 7，不印安裝計畫、不建議相容版'
    $r = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('Y')
    Check ($r.Code -eq 7 -and -not $r.Out.Contains('安裝計畫')) '互動安裝：先擋，不出計畫卡'
    $r = & $Menu @('1', '', '0')
    Check ($r.Code -eq 0 -and $r.Out.Contains('（代碼 7）') -and $r.Out.Contains('不能一起用') -and -not $r.Out.Contains('安裝計畫')) '選單 [1]：代碼 7，不問要裝什麼'
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-Modules', 'client-fixes-standard') 'en'
    Check ($r.Code -eq 7 -and $r.Out.Contains('cannot be used together') -and $r.Out.Contains('Do not delete the chadboot folder')) '英文訊息'
    Check ((Get-GameText $LAUNCHER_REL) -ceq $ChadJson -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '全程沒有寫入'
    Reset-GameDir
    $nestedChad = $ORIG_JSON.Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"$ChadArg`"")
    Write-TextFile (GameFile $LAUNCHER_REL) $nestedChad
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('不能一起用') -and (Get-GameText $LAUNCHER_REL) -ceq $nestedChad) '參數只在 windows 區段也擋'
    Reset-GameDir
    $absChad = & $AddChad $ORIG_JSON
    $absChad = $absChad.Replace("`"$ChadArg`"", '"-javaagent:C:\\Games\\PZ\\CHADBOOT\\chadboot.JAR"')
    Write-TextFile (GameFile $LAUNCHER_REL) $absChad
    $r = Invoke-Install @('client-fixes-compat') $PkgV1
    Check ($r.Code -eq 7 -and $r.Out.Contains('不能一起用') -and (Get-GameText $LAUNCHER_REL) -ceq $absChad) '絕對路徑、反斜線、大小寫不同也擋'

    Start-Case '105. 只剩 chadboot/ChadBoot.jar、啟動設定沒有它的參數：警告後照裝'
    Reset-GameDir
    Write-TextFile (GameFile 'chadboot/ChadBoot.jar') 'chad-boot'
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0 -and (Test-ModuleSet @('core', 'client-fixes-standard')) -and $r.Out.Contains('還有 Chad Optimizer 的檔案') -and $r.Out.Contains('不能一起用')) '代碼 0、裝上標準版，並警告'
    Check (Test-GameFileIs 'chadboot/ChadBoot.jar' 'chad-boot') 'chadboot 沒被動'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('還有 Chad Optimizer 的檔案')) 'status 也警告'
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0 -and $r.Out.Contains("still has Chad Optimizer's files")) '英文 status 警告'

    Start-Case '106. 先裝本包、之後才裝 Chad Optimizer：status 警告，全部移除只拿掉自己那條'
    Reset-GameDir
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0) '前置安裝成功'
    Write-TextFile (GameFile $LAUNCHER_REL) (& $AddChad (Get-GameText $LAUNCHER_REL))
    Write-TextFile (GameFile 'chadboot/ChadBoot.jar') 'chad-boot'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('偵測到 Chad Optimizer') -and $r.Out.Contains('不能一起用') -and $r.Out.Contains('狀態框') -and -not $r.Out.Contains('沒有變更任何檔案')) '中文 status 警告'
    $r = Invoke-Status $PkgV1 'en'
    Check ($r.Code -eq 0 -and $r.Out.Contains('cannot be used together')) '英文 status 警告'
    $r = Invoke-UninstallAll $PkgV1
    Check ($r.Code -eq 0 -and (Get-GameText $LAUNCHER_REL) -ceq $ChadJson -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '全部移除：啟動設定只剩 Chad 那條'
    $r = Invoke-Status $PkgV1
    Check ($r.Code -eq 0 -and $r.Out.Contains('未安裝任何模組') -and $r.Out.Contains('偵測到 Chad Optimizer')) '移除後 status 仍警告'

    Start-Case '107. 名字像但不是 Chad Optimizer 的參數：不誤判'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace("`t`t`"-Djava.library.path=win64/;.`"`n", "`t`t`"-Djava.library.path=win64/;.`",`n`t`t`"-javaagent:x/NotChadBoot.jar`",`n`t`t`"-javaagent:x/ChadBoot2.jar`",`n`t`t`"-agentpath:chadboot/ChadBoot.jar`"`n")
    $r = Invoke-Install @('client-fixes-standard') $PkgV1
    Check ($r.Code -eq 0 -and -not $r.Out.Contains('Chad Optimizer')) '照裝、不提 Chad Optimizer'

    # ------------------------------------------------------------ 108-111：主選單改版（狀態摘要、語言、代碼 4 的 [R]、全部移除清單）
    Start-Case '108. 主選單一打開就說狀態與下一步（唯讀）'
    $PkgOther = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-other') -PackageVersion 'v5.0' -JarSha (Get-Sha $script:JarOther) -AgentText 'agent-other' -ModuleSpecs $ModuleSpecs
    Reset-GameDir
    $r = & $Menu @('0')
    Check ($r.Code -eq 0 -and $r.Out.Contains('狀態：[i] 還沒安裝') -and $r.Out.Contains('建議：按 1 安裝修補') -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '沒裝：還沒安裝、按 1；不建立 .mdc-patches'
    Check ($r.Out.Contains('Minidoracat 客戶端修補 v4.0') -and $r.Out.Contains('[L] 語言 / Language：繁體中文')) '標題帶安裝包版本；[L] 顯示目前語言'
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[OK] 已啟用（標準版 v4.0）') -and $r.Out.Contains('建議：直接從 Steam 啟動遊戲') -and -not $r.Out.Contains('說明：')) '已啟用：版本與下一步，沒有說明行'
    $r = & $Menu @('0') 'en'
    Check ($r.Out.Contains('Status: [OK] Active (Standard v4.0)') -and $r.Out.Contains('Next: ')) '英文：標籤後空一格'
    $r = & $Menu @('0') 'zh' $PkgV2
    Check ($r.Out.Contains('狀態：[!] 有新版 v4.1（目前 v4.0）') -and $r.Out.Contains('建議：按 1 更新')) '安裝包較新：建議更新'
    $null = Invoke-Install @('client-fixes-standard') $PkgV2
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[i] 已裝的 v4.1 比這個安裝器（v4.0）新')) '已裝的比安裝器新'
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[!] 已安裝，但沒有啟用') -and $r.Out.Contains('說明：遊戲更新或驗證檔案換回了原本的啟動設定') -and $r.Out.Contains('建議：按 1 重新套用')) '啟動設定被換回原版：沒有啟用'
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    Write-TextFile (GameFile $AGENT_REL) 'hand-edited'
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[X] 修補檔缺少或被改過') -and $r.Out.Contains('說明：遊戲可能開不起來') -and (Test-GameFileIs $AGENT_REL 'hand-edited')) '修補檔被改：壞掉，且不動檔案'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    Copy-Item -LiteralPath $script:JarOther -Destination (GameFile 'projectzomboid.jar') -Force
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[!] 遊戲版本和安裝時不同，修補暫停中') -and $r.Out.Contains('說明：遊戲照原版執行，可以照常玩') -and $r.Out.Contains('建議：這個安裝包是給遊戲 42.22.2-test 的：遊戲比它舊就先更新遊戲，比它新就等新版修補') -and -not $r.Out.Contains('{game}')) '遊戲版本變了、安裝包對不上：中性說法，帶出安裝包的遊戲版本'
    $r = & $Menu @('0') 'zh' $PkgOther
    Check ($r.Out.Contains('狀態：[!] 遊戲版本和安裝時不同，修補暫停中') -and $r.Out.Contains('建議：按 1 安裝對應這一版遊戲的修補')) '遊戲更新、安裝包對得上：按 1'
    Reset-GameDir $script:JarOther
    $null = Invoke-Install @('client-fixes-standard') $PkgOther
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[OK] 已啟用（標準版 v5.0）') -and $r.Out.Contains('說明：這個安裝器（v4.0）比已裝的舊；要更新請用一行指令取得最新的安裝器') -and -not $r.Out.Contains('是給遊戲') -and $r.Out.Contains('建議：直接從 Steam 啟動遊戲')) '安裝包是給別的遊戲版本、而且比已裝的舊：提醒取得最新安裝器，不說「換到那一版」'
    $PkgNewer = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-v6') -PackageVersion 'v6.0' -JarSha $JarSha -AgentText 'agent-v6' -ModuleSpecs $ModuleSpecs
    $r = & $Menu @('0') 'zh' $PkgNewer
    Check ($r.Out.Contains('狀態：[OK] 已啟用（標準版 v5.0）') -and $r.Out.Contains('說明：修補 v6.0 是給遊戲 42.22.2-test 用的；遊戲換到那一版後再貼一次指令') -and -not $r.Out.Contains('比已裝的舊') -and $r.Out.Contains('建議：直接從 Steam 啟動遊戲')) '安裝包是給別的遊戲版本、不比已裝的舊：修補照樣有效、不建議按 1'
    Reset-GameDir
    Set-V1Install
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[!] 遊戲資料夾裡有 0.2.x 的舊版安裝') -and $r.Out.Contains('建議：按 1 更新')) '0.2.x：建議更新'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    Set-PendingTransaction
    $alias = Join-Path $TempRoot 'game-alias'
    New-Item -ItemType Junction -Path $alias -Target $GameDir | Out-Null
    $held = [System.IO.File]::Open((Join-Path $alias 'ProjectZomboid64.exe'), [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::None)
    try { $r = & $Menu @('0') } finally { $held.Dispose(); [System.IO.Directory]::Delete($alias) }
    Check ($r.Code -eq 0 -and $r.Out.Contains('狀態：[!] 上次的安裝或移除沒有完成') -and $r.Out.Contains('建議：按 4 看細節')) '未完成交易：摘要照樣出來（另一個行程拿著鎖也一樣）'
    Check ((Test-GameFile '.mdc-patches/journal.json') -and (Test-GameFileIs $AGENT_REL $C_AGENT_V2)) '光開選單不復原交易'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[X] 修補檔缺少或被改過') -and $r.Out.Contains('說明：遊戲可能開不起來') -and $r.Out.Contains('建議：按 1 重新安裝，或按 3 全部移除')) '沒有安裝紀錄卻留著本包的啟動參數：壞掉'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) '{ "vmArgs": [ '
    $r = & $Menu @('0')
    Check ($r.Code -eq 0 -and $r.Out.Contains('狀態：[!] 讀不到安裝狀態') -and $r.Out.Contains('建議：按 4 看細節')) '啟動設定讀不懂：讀不到安裝狀態，不說「還沒安裝」'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    $env:MDC_PATCHES_TEST_SAC = '1'
    try { $r = & $Menu @('0') } finally { Remove-Item Env:MDC_PATCHES_TEST_SAC -ErrorAction SilentlyContinue }
    Check ($r.Out.Contains('狀態：[X] 「智慧型應用程式控制」會讓修補後的遊戲開不起來') -and $r.Out.Contains('建議：按 4 看細節')) '智慧型應用程式控制在強制模式：不報 [OK]'
    Copy-Item -LiteralPath $script:JarOther -Destination (GameFile 'projectzomboid.jar') -Force
    $env:MDC_PATCHES_TEST_SAC = '1'
    try { $r = & $Menu @('0') } finally { Remove-Item Env:MDC_PATCHES_TEST_SAC -ErrorAction SilentlyContinue }
    Check ($r.Out.Contains('狀態：[X] 「智慧型應用程式控制」會讓修補後的遊戲開不起來') -and -not $r.Out.Contains('可以照常玩')) '遊戲更新、參數還在、智慧型應用程式控制強制：開不起來，不說照常玩'
    # 按 1 重裝會以代碼 11 被擋：參數還在時，檔案缺損或沒有紀錄也不可建議按 1
    foreach ($damage in 'agent jar 被改', 'agent jar 遺失', '沒有安裝紀錄') {
        Reset-GameDir
        $null = Invoke-Install @('client-fixes-standard') $PkgV1
        switch ($damage) {
            'agent jar 被改' { [System.IO.File]::AppendAllText((GameFile $AGENT_REL), 'x') }
            'agent jar 遺失' { Remove-Item -LiteralPath (GameFile $AGENT_REL) -Force }
            '沒有安裝紀錄' { Remove-Item -LiteralPath (GameFile '.mdc-patches') -Recurse -Force }
        }
        $env:MDC_PATCHES_TEST_SAC = '1'
        try { $r = & $Menu @('0') } finally { Remove-Item Env:MDC_PATCHES_TEST_SAC -ErrorAction SilentlyContinue }
        Check ($r.Out.Contains('狀態：[X] 「智慧型應用程式控制」會讓修補後的遊戲開不起來') -and $r.Out.Contains('建議：按 4 看細節') -and -not $r.Out.Contains('建議：按 1')) "參數還在、$damage、智慧型應用程式控制強制：不建議按 1"
    }
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-XX:+UseZGC"', "`"-XX:+UseZGC`",`n`t`t`t`t`"$($ARG_PREFIX)core,profiler`"")
    $r = & $Menu @('0')
    Check ($r.Out.Contains('狀態：[X] 啟動設定裡本包的參數放錯了位置') -and $r.Out.Contains('建議：按 4 看細節') -and -not $r.Out.Contains('建議：按 1')) '沒有紀錄、別的區段有本包參數：放錯位置，不建議按 1'

    Start-Case '109. 語言：偵測對照表、[L] 記住、[A] 清除、-Lang 蓋過'
    $src = [System.IO.File]::ReadAllText($Installer)
    $region = [regex]::Match($src, '(?s)#region mdc-lang-detect.*?#endregion mdc-lang-detect').Value
    Check ($region -and -not ($region -match '[^\x00-\x7F]')) 'mdc-lang-detect 只用 ASCII（一行指令會原樣塞進去）'
    . ([scriptblock]::Create($region))
    $ini = Join-Path $TempRoot 'options-test.ini'
    $bad = @()
    $rows = 0
    foreach ($line in [System.IO.File]::ReadAllLines((Join-Path $RepoRoot 'i18n\installer\detect-cases.tsv'))) {
        if (-not $line -or $line.StartsWith('#')) { continue }
        $f = $line.Split("`t")
        if ($f[0] -eq 'env') { continue }
        $rows++
        if ($f[0] -eq 'tag') {
            $got = ConvertTo-MdcLangCode $f[1]
            if (-not $got) { $got = '-' }
        } else {
            if ($f[2] -eq '-') { $p = Join-Path $TempRoot 'no-such-options.ini' } else { Write-TextFile $ini "language=$($f[2])`n"; $p = $ini }
            $got = Select-MdcLang ($f[1] -split ',') $p
        }
        if ($got -cne $f[3]) { $bad += "$line => $got" }
    }
    Check ($rows -gt 40 -and $bad.Count -eq 0) "detect-cases.tsv 的 tag／list 列全部相符（$rows 列）$(if ($bad) { '：' + ($bad -join ' | ') })"
    Reset-GameDir
    if (Test-Path -LiteralPath $LangFile) { Remove-Item -LiteralPath $LangFile -Force }
    $env:MDC_PATCHES_TEST_LANGS = 'zh-Hant-TW'
    try {
        $r = & $Menu @('L', '0', '0') 'auto'
        Check ($r.Out.Contains('目前：繁體中文（跟隨系統）') -and $r.Out.Contains(' [1] CH    繁體中文') -and $r.Out.Contains('[12] DE    Deutsch') -and $r.Out.Contains(' [A] ')) '語言清單：12 語、跟隨系統'
        Check (-not (Test-Path -LiteralPath $LangFile)) '[0] 返回不記住'
        $r = & $Menu @('L', '13', '2', '0') 'auto'
        Check ($r.Out.Contains('[X] 清單裡沒有這個選項：13') -and $r.Out -match '\[L\] [^\r\n]*简体中文' -and ([System.IO.File]::ReadAllText($LangFile)).Trim() -ceq 'CN') '13 被拒；選 2 記住 CN、立刻用簡中重畫'
        $r = & $Menu @('0') 'auto'
        Check ($r.Out -match '\[L\] [^\r\n]*简体中文') '下次打開沿用記住的語言（勝過系統語言）'
        $r = & $Menu @('0') 'zh'
        Check ($r.Out.Contains('[L] 語言 / Language：繁體中文') -and ([System.IO.File]::ReadAllText($LangFile)).Trim() -ceq 'CN') '-Lang 蓋過記住的語言，但不改記住檔'
        $r = & $Menu @('L', 'en', '0') 'auto'
        Check ($r.Out.Contains('[L] Language: English') -and ([System.IO.File]::ReadAllText($LangFile)).Trim() -ceq 'EN') '輸入代碼（不分大小寫）也可以'
        $r = & $Menu @('L', 'A', '0') 'auto'
        Check ($r.Out.Contains('[L] 語言 / Language：繁體中文') -and -not (Test-Path -LiteralPath $LangFile)) '[A] 刪掉記住的語言，回到跟隨系統'
        Write-TextFile $LangFile "XX`n"
        $r = & $Menu @('0') 'auto'
        Check ($r.Out.Contains('[L] 語言 / Language：繁體中文')) '記住檔內容認不得：當成沒有'
        $r = & $Menu @('L', 'zh', '0') 'auto'
        Check (([System.IO.File]::ReadAllText($LangFile)).Trim() -ceq 'CH') '舊代碼 zh 當成 CH'
        # 記住檔刪不掉、寫不進去（別的程式開著，只允許讀）
        Write-TextFile $LangFile "EN`n"
        $held = [System.IO.File]::Open($LangFile, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::Read)
        try {
            $r = & $Menu @('L', 'A', 'L', '0', '0') 'auto'
            $r2 = & $Menu @('L', '2', 'L', '0', '0') 'auto'
        } finally { $held.Dispose() }
        Check ($r.Out.Contains('[L] Language: English') -and $r.Out.Contains('[L] 語言 / Language：繁體中文') -and $r.Out.Contains('目前：繁體中文（跟隨系統）')) '[A] 刪不掉記住檔：這次照樣跟隨系統，再進 [L] 也不說已記住'
        Check ($r2.Out.Contains('当前：简体中文') -and -not $r2.Out.Contains('（跟随系统）') -and ([System.IO.File]::ReadAllText($LangFile)).Trim() -ceq 'EN') '選語言但記不住：這次照樣算手動選的'
    } finally {
        Remove-Item Env:MDC_PATCHES_TEST_LANGS -ErrorAction SilentlyContinue
        if (Test-Path -LiteralPath $LangFile) { Remove-Item -LiteralPath $LangFile -Force }
    }

    Start-Case '110. 計畫卡遇到代碼 4：說原因，[R] 重新檢查通過後回到計畫卡、選擇照舊'
    Reset-GameDir
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    $fakeProc = Start-Process -FilePath $fakeJava -ArgumentList @('/k', "rem `"$GameDir`"") -PassThru -WindowStyle Hidden
    $psi = New-Object System.Diagnostics.ProcessStartInfo 'powershell.exe'
    $psi.Arguments = ((@('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $Installer, '-GameDir', $GameDir, '-PackageDir', $PkgV1, '-Lang', 'zh') | ForEach-Object { '"' + $_ + '"' }) -join ' ')
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.StandardOutputEncoding = [Console]::OutputEncoding
    $out = New-Object System.Text.StringBuilder
    $seen = $false
    try {
        Start-Sleep -Milliseconds 800
        $proc = [System.Diagnostics.Process]::Start($psi)
        foreach ($l in @('1', 'M', 'Y')) { $proc.StandardInput.WriteLine($l) }
        # 逐行讀到代碼 4 的畫面，才把假 java 關掉、按 R
        while ($true) {
            $t = $proc.StandardOutput.ReadLineAsync()
            if (-not $t.Wait(60000) -or $null -eq $t.Result) { break }
            [void]$out.AppendLine($t.Result)
            if ($t.Result.Contains('代碼 4')) { $seen = $true; break }
        }
        Stop-Process -Id $fakeProc.Id -Force -ErrorAction SilentlyContinue
        Start-Sleep -Milliseconds 300
        foreach ($l in @('R', 'N', '0')) { $proc.StandardInput.WriteLine($l) }
        $proc.StandardInput.Close()
        [void]$out.Append($proc.StandardOutput.ReadToEnd())
        if (-not $proc.WaitForExit(60000)) { $proc.Kill() }
    } finally {
        Stop-Process -Id $fakeProc.Id -Force -ErrorAction SilentlyContinue
        $env:MDC_PATCHES_TEST_RAM_GB = '8'
    }
    $script:LastOut = $out.ToString()
    Write-OutLog 'menu 1 M Y (java) R N' $proc.ExitCode $script:LastOut
    $o = ConvertTo-FlatText $script:LastOut
    Check ($seen -and $o.Contains('[X] 沒有安裝：遊戲正在執行') -and $o.Contains('還沒有改任何檔案。') -and $o.Contains('請先存檔並關閉 Project Zomboid') -and $o.Contains('[R] 重新檢查  [0] 回主選單')) '遊戲在跑：說原因、沒改檔、下一步與按鍵'
    Check (([regex]::Matches($o, [regex]::Escape('記憶體上限：3072 MB（不變）'))).Count -eq 2 -and $o.Contains('已取消') -and -not $o.Contains('[X] 請輸入')) '[R] 通過後回到計畫卡，[M] 的選擇照舊；N 取消直接回主選單'
    Check ($proc.ExitCode -eq 0 -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '全程沒有寫入'
    $alias = Join-Path $TempRoot 'game-alias'
    New-Item -ItemType Junction -Path $alias -Target $GameDir | Out-Null
    $held = [System.IO.File]::Open((Join-Path $alias 'ProjectZomboid64.exe'), [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::None)
    try {
        $r2 = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('Y')
        $r = & $Menu @('1', 'Y', 'R', '0', '0')
    } finally { $held.Dispose(); [System.IO.Directory]::Delete($alias) }
    Check ($r2.Code -eq 4 -and $r2.Out.Contains('安裝計畫') -and -not $r2.Out.Contains('[R] 重新檢查')) '-Action install 互動：同一張計畫卡，代碼 4 照舊結束、不出重新檢查畫面'
    Check ($r.Code -eq 0 -and $r.Out.Contains('[X] 沒有安裝：另一個安裝器正在使用遊戲資料夾') -and $r.Out.Contains('等它完成後再按 R。') -and ([regex]::Matches($r.Out, '代碼 4')).Count -eq 2 -and -not $r.Out.Contains('[X] 請輸入')) '鎖被拿走：另一個安裝器；[R] 還是鎖著就再說一次；[0] 直接回主選單'
    Check (-not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '鎖住時沒有寫入'

    Start-Case '111. 選單 [3] 全部移除：先列會移除與不會動的東西'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    $r = & $Menu @('3', 'N', '', '0')
    Check ($r.Raw.Contains('會移除：') -and $r.Raw.Contains('  .mdc-patches（修補檔與安裝紀錄）') -and $r.Raw.Contains('  ProjectZomboid64.json 裡本包那一條') -and $r.Raw.Contains('  記憶體上限（維持 3072 MB）') -and $r.Raw.Contains('[Y] 全部移除    [N] 取消')) '清單：會移除、不會動、按鍵'
    Check ($r.Out.Contains('已取消') -and (Test-ModuleSet @('core', 'client-fixes-standard'))) 'N：已取消、沒動'
    $r = & $Menu @('3', 'Y', '', '0')
    Check ($r.Code -eq 0 -and (Test-ModuleSet @()) -and (Test-JsonIsOriginal) -and -not $r.Out.Contains('（代碼')) 'Y：全部移除，啟動設定逐字回原版'

    Start-Case '112. 計畫卡的防呆：沒出卡片不靜默安裝、-MemoryMb、初始堆積、只含 DevProfiler 的包、提示冒號'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV2
    $r = & $Interact @() @('N')
    Check ($r.Out.Contains('安裝計畫') -and $r.Out.Contains('[!] 這會把已裝的 v4.1 換回較舊的 v4.0')) '已裝的比安裝包新：計畫卡提醒會降版'
    Reset-GameDir
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    $r = & $Interact @() @('N')
    Check ($r.Out.Contains('安裝計畫') -and -not $r.Out.Contains('換回較舊')) '同版：計畫卡不提降版'
    Reset-GameDir $script:JarOther
    $r = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('Y')
    Check ($r.Code -eq 5 -and -not $r.Out.Contains('[OK] 已安裝') -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches')) -and (Test-JsonIsOriginal)) '遊戲版本不符：不出卡片、不靜默安裝，代碼 5'
    Reset-GameDir
    $r = & $Interact @('-MemoryMb', '6144') @('Y')
    Check ($r.Code -eq 0 -and $r.Out.Contains('記憶體上限：3072 -> 6144 MB') -and $r.Out.Contains('移除修補時不會改回') -and -not $r.Out.Contains('[M] ') -and @(Get-TopVmArgs) -ccontains '-Xmx6144m') '-MemoryMb：卡片顯示目標值與不會改回、沒有 [M]，寫入的就是目標值'
    $r = & $Interact @('-MemoryMb', '4096') @('Y')
    Check ($r.Code -eq 0 -and $r.Out.Contains('記憶體上限：6144 -> 4096 MB') -and @(Get-TopVmArgs) -ccontains '-Xmx4096m') '-MemoryMb 比目前低：卡片照實說要調低'
    Reset-GameDir
    Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-Xmx3072m"', '"-Xmx0m"')
    $r = & $Interact @('-MemoryMb', '6144') @('Y')
    Check ($r.Code -eq 0 -and $r.Out.Contains('記憶體上限：0 -> 6144 MB') -and @(Get-TopVmArgs) -ccontains '-Xmx6144m') '-Xmx0m 也算有現值：卡片照實顯示要寫的值'
    # 舊流程（帶 -Modules，不經計畫卡）：初始堆積擋著時不問、不改
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        foreach ($floor in '-XX:InitialHeapSize=10g', '-Xms10g') {
            Reset-GameDir
            Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-Xmx3072m",', "`"$floor`",`n`t`t`"-Xmx3072m`",")
            $r = & $Interact @('-Modules', 'client-fixes-lowmem') @('Y')
            Check ($r.Code -eq 0 -and -not $r.Out.Contains($AskZh) -and (Test-ModuleSet @('core', 'client-fixes-lowmem')) -and @(Get-TopVmArgs) -ccontains '-Xmx3072m') "舊流程 $floor：不問記憶體、-Xmx 不變"
        }
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }
    Reset-GameDir
    $xms = $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xms4096m`",`n`t`t`"-Xmx3072m`",")
    Write-TextFile (GameFile $LAUNCHER_REL) $xms
    $r = & $Interact @('-MemoryMb', '3500') @('Y')
    Check ($r.Code -eq 7 -and $r.Out.Contains('-Xms4096m') -and -not $r.Out.Contains('安裝計畫') -and (Get-GameText $LAUNCHER_REL) -ceq $xms -and -not (Test-Path -LiteralPath (GameFile '.mdc-patches'))) '-MemoryMb 會開不起來：代碼 7、不出卡片、不寫'
    $env:MDC_PATCHES_TEST_RAM_GB = '32'
    try {
        Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-Xmx3072m",', "`"-Xms10g`",`n`t`t`"-Xmx3072m`",")
        $r = & $Interact @() @('N')
        Check ($r.Out.Contains('安裝計畫') -and -not $r.Out.Contains('記憶體上限：3072 ->') -and -not $r.Out.Contains('[M] ')) '-Xms 大於建議值：卡片不提議調高'
        Write-TextFile (GameFile $LAUNCHER_REL) $ORIG_JSON.Replace('"-Xmx3072m",', "`"-XX:InitialHeapSize=1g`",`n`t`t`"-Xmx3072m`",")
        $r = & $Interact @() @('N')
        Check ($r.Out.Contains('安裝計畫') -and -not $r.Out.Contains('記憶體上限：3072 ->') -and -not $r.Out.Contains('[M] ')) '-XX:InitialHeapSize：卡片不提議調高'
    } finally { $env:MDC_PATCHES_TEST_RAM_GB = '8' }
    Reset-GameDir
    $PkgProf = New-TestPackage -Dir (Join-Path $TempRoot 'pkg-prof') -PackageVersion 'v4.0' -JarSha $JarSha -AgentText $C_AGENT_V1 -ModuleSpecs @($ModuleSpecs[0], $ModuleSpecs[1])
    $null = Invoke-Install @('profiler') $PkgProf
    $r = Invoke-Installer @('-Action', 'install', '-GameDir', $GameDir, '-PackageDir', $PkgProf) 'zh' @('Y')
    Check ($r.Code -eq 0 -and $r.Out.Contains('安裝計畫') -and (Test-ModuleSet @('core', 'profiler'))) '包裡只有 DevProfiler 而且已裝：按 Y 不是代碼 2'
    # Read-Host 自己會加「: 」：交給它的提示不可再以冒號結尾
    $src = [System.IO.File]::ReadAllText($Installer)
    $fn = [regex]::Match($src, '(?ms)^function Read-Answer\(.*?^}').Value
    $keys = @([regex]::Matches($src, "Read-(?:Answer|Choice) \(T '([^']+)'") | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    $bad = @()
    foreach ($code in 'EN', 'CH') {
        $cat = @{}
        foreach ($part in 'common', 'win') {
            $obj = [System.IO.File]::ReadAllText((Join-Path $RepoRoot "i18n\installer\$part\$code.json")) | ConvertFrom-Json
            foreach ($p in $obj.PSObject.Properties) { $cat[$p.Name] = [string]$p.Value }
        }
        $bad += & {
            function Read-Host([string]$p) { return "${p}: " }
            . ([scriptblock]::Create($fn))
            foreach ($k in $keys) {
                $shown = Read-Answer $cat[$k]
                if ($shown -match '[:：]\s*:') { "$code $k => $shown" }
            }
        }
    }
    Check ($fn -and $keys.Count -ge 8 -and $bad.Count -eq 0) "提示交給 Read-Host 後沒有雙冒號（$($keys.Count) 把鍵）$(if ($bad) { '：' + ($bad -join ' | ') })"
    $r = & $Menu @('L', '0', '4', '', '0')
    Check (-not $r.Raw.Contains('::') -and -not $r.Raw.Contains('：:')) '選單輸出沒有雙冒號'
    Check (-not $r.Raw.Contains('{key}')) '選單提示的 {key} 換成了 Enter'

    Start-Case '113. 顏色：按鍵青色、建議的按鍵綠色、警告只上標記、狀態頁結果上色與代號變灰'
    $Untag = { param([string]$s) ($s -replace '<[A-Za-z]+>|</>', '') -replace '\r', '' }
    $Bright = '<(Cyan|Green|Yellow|Red)>'
    Reset-GameDir
    $plain = Invoke-Installer @('-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('1', 'N', '0') -Color -NoColor
    Check ($plain.Code -eq 0 -and $plain.Raw -notmatch '<[A-Za-z]+>') '設了 NO_COLOR：完全不指定顏色'
    $r = Invoke-Installer @('-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('1', 'N', '0') -Color
    Check ($r.Raw.Contains('<DarkGreen>[1]</> 安裝或更新修補') -and $r.Raw.Contains('<DarkCyan>[2]</>') -and $r.Raw.Contains('<DarkCyan>[i]</>')) '沒安裝：主選單建議的 [1] 綠色、其他按鍵青色'
    Check ($r.Raw.Contains('<DarkGreen>[Y]</>') -and $r.Raw.Contains('<DarkCyan>[N]</>') -and $r.Raw -notmatch $Bright) '計畫卡的 [Y] 綠色；不用亮色'
    Check ($r.Code -eq $plain.Code -and (& $Untag $r.Raw) -ceq (& $Untag $plain.Raw)) '拿掉顏色後和無色輸出逐字相同'
    Write-TextFile (GameFile $LAUNCHER_REL) '{ "vmArgs": [ '
    $r = Invoke-Installer @('-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('0') -Color
    Check ($r.Raw.Contains('<DarkGreen>[4]</> 查看安裝狀態') -and $r.Raw.Contains('<DarkCyan>[1]</>')) '建議按 4 看細節：[4] 綠色、[1] 青色'
    Reset-GameDir
    # 名稱裡剛好有代號與結果字：從行尾往前找，上色的是後面真正的代號與結果
    $src = [System.IO.File]::ReadAllText($Installer)
    $fns = ('Format-Wrapped', 'Write-Styled' | ForEach-Object { [regex]::Match($src, "(?ms)^function $_\(.*?^}").Value }) -join "`n"
    $savedNoColor = $env:NO_COLOR
    $env:NO_COLOR = $null
    $styled = (& {
        . ([scriptblock]::Create($fns))
        Write-Styled '  [已安裝] 測試 (solo) 正常版 (solo) 0.1.0 — 正常' @('[已安裝]', 'DarkGreen', '(solo)', 'DarkGray', '正常', 'DarkGreen')
    } 6>&1 | ForEach-Object { $d = $_.MessageData; if ($d.ForegroundColor -and $d.ForegroundColor -ne $Host.UI.RawUI.ForegroundColor) { "<$($d.ForegroundColor)>$($d.Message)</>" } else { $d.Message } }) -join ''
    $env:NO_COLOR = $savedNoColor
    Check ($styled -ceq '  <DarkGreen>[已安裝]</> 測試 (solo) 正常版 <DarkGray>(solo)</> 0.1.0 — <DarkGreen>正常</>') "狀態列的名稱裡有同樣的字也不會被標到（$styled）"
    $null = Invoke-Install @('client-fixes-standard') $PkgV1
    Copy-Item -LiteralPath $script:JarOther -Destination (GameFile 'projectzomboid.jar') -Force
    $r = Invoke-Installer @('-NonInteractive', '-Action', 'status', '-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' -Color
    Check ($r.Raw.Contains('<DarkGreen>[已安裝]</>') -and $r.Raw.Contains('<DarkGray>(core)</>') -and $r.Raw.Contains('<DarkYellow>沒有啟用</>') -and $r.Raw.Contains("<DarkGray>$(Get-Sha $script:JarOther)</>")) 'status：已安裝綠色、沒有啟用黃色、代號與 SHA256 灰色'
    Check ($r.Raw.Contains('<DarkYellow>[!]</> 遊戲和安裝修補時不是同一版') -and $r.Raw -notmatch $Bright) 'status：警告只上 [!]，文字用一般顏色'
    $r = Invoke-Installer @('-GameDir', $GameDir, '-PackageDir', $PkgV1) 'zh' @('0') -Color
    Check ($r.Raw.Contains('<DarkCyan>[1]</> 安裝或更新修補') -and $r.Raw -notmatch '<DarkGreen>\[') '安裝包不是給現在的遊戲（建議等新版）：沒有按鍵標綠色'
}
finally {
    Write-Host ''
    Remove-Item Env:MDC_PATCHES_TEST_RAM_GB -ErrorAction SilentlyContinue
    Remove-Item Env:MDC_PATCHES_TEST_LANGS -ErrorAction SilentlyContinue
    $env:LOCALAPPDATA = $OrigLocalAppData
    if ($KeepTemp) {
        Write-Host "保留測試沙箱：$TempRoot" -ForegroundColor Yellow
    } else {
        Remove-Item -LiteralPath $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

Write-Host ''
Write-Host "通過 $script:Passed，失敗 $script:Failed" -ForegroundColor $(if ($script:Failed -eq 0) { 'Green' } else { 'Red' })
foreach ($f in $script:FailedNames) { Write-Host "  失敗：$f" -ForegroundColor Red }
if ($script:Failed -ne 0) { exit 1 }
exit 0
