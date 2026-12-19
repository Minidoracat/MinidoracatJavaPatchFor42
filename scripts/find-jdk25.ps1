# find-jdk25.ps1 — 找建置用的 JDK 25，輸出它的根目錄（build.ps1、build-client.ps1、W125 測試、lua-hist-sampler 共用）。
# 用法：$JDK = & "<repo>\scripts\find-jdk25.ps1"
# 順序：JAVA_HOME → Scoop 的 temurin25-jdk（$env:SCOOP，沒設用 ~\scoop）。不找 PATH：建置不隨 PATH 順序換 JDK。
# 只收主版本 25：helper 編譯沒帶 --release，JDK 26 會編出遊戲 JVM 25 載不了的 class。JAVA_HOME 版本不對只略過，不中止（它是整機設定）。
$ErrorActionPreference = 'Stop'
# 路徑一律字串插值：Join-Path 遇到不存在的磁碟機會丟例外，那樣就不是「略過」了
$scoop = if ($env:SCOOP) { $env:SCOOP.TrimEnd('\', '/') } else { "$env:USERPROFILE\scoop" }
$candidates = [ordered]@{
    'JAVA_HOME' = $env:JAVA_HOME
    'Scoop temurin25-jdk' = "$scoop\apps\temurin25-jdk\current"
}
$tried = @()
foreach ($from in $candidates.Keys) {
    $jdk = "$($candidates[$from])".Trim().Trim('"').TrimEnd('\', '/')
    if (-not $jdk) { $tried += "${from}: (not set)"; continue }
    $missing = @('java.exe', 'javac.exe', 'jar.exe') | Where-Object { -not (Test-Path -LiteralPath "$jdk\bin\$_") }
    $release = "$jdk\release"
    $m = if (Test-Path -LiteralPath $release) { Select-String -LiteralPath $release -Pattern '^JAVA_VERSION="([^"]*)"' | Select-Object -First 1 }
    $version = if ($m) { $m.Matches[0].Groups[1].Value }
    $why = if ($missing) { "missing bin\$($missing -join ', bin\')" }
           elseif (-not $version) { 'no JAVA_VERSION in release file' }
           elseif ($version -notmatch '^25(\D|$)') { "version $version, need 25" }
    if (-not $why) {
        Write-Host "JDK: $jdk ($version, from $from)"
        return $jdk
    }
    $tried += "${from}: $jdk ($why)"
    Write-Host "Skipping ${from}: $jdk ($why)" -ForegroundColor Yellow
}
# 清單用 Write-Host 印：pwsh 7 的錯誤框會把訊息裡的換行壓成空格，清單擠成一段
Write-Host "JDK 25 not found. Tried:`n  $($tried -join "`n  ")" -ForegroundColor Red
throw "JDK 25 not found (tried list above). Set JAVA_HOME to a JDK 25 root (e.g. `$env:JAVA_HOME = 'C:\Program Files\Zulu\zulu-25'), or: scoop install java/temurin25-jdk"
