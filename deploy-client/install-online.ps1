# Minidoracat client patches for Windows, one-line installer: downloads this release's package, checks its SHA-256 and opens
# the installer's menu (install, remove, status, memory limit; [L] switches the language):
#   irm https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-windows.ps1 | iex
# To run one action instead, anything after the last parenthesis goes to Manage-Patches.ps1 (status, uninstall -All, -Lang en):
#   & ([scriptblock]::Create((irm https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases/latest/download/install-windows.ps1))) status
# build-client.ps1 fills in the @...@ values and replaces the I18N_PS marker line with the boot.* messages of
# i18n/installer/boot in all 12 languages, every non-ASCII character written as \uXXXX: Windows PowerShell 5.1 reads the
# download as Latin-1, so players must get pure ASCII and this template stays ASCII too. The zip and this script come from
# the same build.
# Everything is one script block that only the last line closes and calls: half a download does not parse, so nothing runs.
# No exit, no functions or variables left behind: irm | iex runs inside the player's own PowerShell window.
& {
    $ErrorActionPreference = 'Stop'
    $ProgressPreference = 'SilentlyContinue' # the Windows PowerShell 5.1 progress bar makes the download many times slower
    $PSNativeCommandUseErrorActionPreference = $false # PowerShell 7.4+: keep the installer's own exit code instead of a thrown error
    $version = '@PACKAGE_VERSION@'
    $zipName = '@ZIP_NAME@'
    $sha = '@ZIP_SHA256@'
    $releases = 'https://github.com/Minidoracat/MinidoracatJavaPatchFor42/releases'
# @I18N_PS@
# @LANG_DETECT@
    function T([string]$key, [hashtable]$vars) {
        $s = [regex]::Unescape($mdcMsg[$lang][$key])
        if ($vars) { foreach ($n in $vars.Keys) { $s = $s.Replace("{$n}", [string]$vars[$n]) } }
        $s
    }
    $a = @($args)
    if ($a.Count -eq 0) { $a = @('menu') }
    # same languages as the installer: -Lang passed on to it > the language picked in its menu > Windows > English
    $req = ''
    for ($i = 0; $i -lt $a.Count - 1; $i++) { if ($a[$i] -eq '-Lang') { $req = $a[$i + 1] } }
    $lang = Resolve-MdcLang $req
    Write-Host "Minidoracat Client Patches $version (Project Zomboid @GAME_VERSION@)"
    if ($Host.Name -eq 'Windows PowerShell ISE Host') {
        # the installer is a console program that asks questions; the ISE cannot run those
        Write-Host (T 'boot.ise')
        return
    }
    $dir = Join-Path ([IO.Path]::GetTempPath()) ('mdc-client-patches-' + [Guid]::NewGuid().ToString('N'))
    $oldModulePath = $env:PSModulePath
    $code = 6
    try {
        New-Item -ItemType Directory -Path $dir | Out-Null
        $zip = Join-Path $dir $zipName
        Write-Host (T 'boot.downloading' @{ file = $zipName })
        try { [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12 } catch { }
        try { Invoke-WebRequest -UseBasicParsing -Uri "$releases/download/client-v$version/$zipName" -OutFile $zip }
        catch { throw (T 'boot.download-failed-detail' @{ detail = $_.Exception.Message }) }
        # .NET instead of Get-FileHash and Expand-Archive: both fail in a Windows PowerShell 5.1 that inherited PowerShell 7's module path
        $got = [BitConverter]::ToString([Security.Cryptography.SHA256]::Create().ComputeHash([IO.File]::ReadAllBytes($zip))).Replace('-', '').ToLowerInvariant()
        if ($got -ne $sha) {
            throw (T 'boot.sha-mismatch' @{ got = $got; want = $sha })
        }
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        [IO.Compression.ZipFile]::ExtractToDirectory($zip, (Join-Path $dir 'pkg'))
        # like Install-Patches.bat: the installer itself needs Get-FileHash. The console code page is left alone on purpose:
        # Windows PowerShell 5.1 started on a UTF-8 console reports en-US as the UI language.
        $env:PSModulePath = $null
        # some PCs lack Windows PowerShell's folder in PATH (issue #5): then use the full path in the system folder. The name
        # stays first so bootstrap-test.ps1 can still replace powershell.exe with a same-named function.
        $ps = 'powershell.exe'
        if (-not (Get-Command $ps -CommandType Application -ErrorAction SilentlyContinue)) { $ps = Join-Path ([Environment]::SystemDirectory) 'WindowsPowerShell\v1.0\powershell.exe' }
        & $ps -NoProfile -ExecutionPolicy Bypass -File (Join-Path $dir 'pkg\Manage-Patches.ps1') @a
        $code = $LASTEXITCODE
    } catch {
        Write-Host ''
        # like the installer: color only the mark (boot.error is "[X] {detail}" in all 12 languages), none with NO_COLOR
        $m = T 'boot.error' @{ detail = $_.Exception.Message }
        if ($env:NO_COLOR) { Write-Host $m }
        else { Write-Host '[X]' -ForegroundColor DarkRed -NoNewline; Write-Host $m.Substring(3) }
    } finally {
        $env:PSModulePath = $oldModulePath
        Remove-Item -LiteralPath $dir -Recurse -Force -ErrorAction SilentlyContinue
    }
    $global:LASTEXITCODE = $code
} @args
