# build-server-profiler.ps1 — 伺服器分析器測試變體（不是正式包）：mdcprofile 主控台／RCON 指令（GameServer.handleServerCommand
# 一處改道）加 DevProfiler 的 Lua 入口採樣（LuaCaller 15 站）。檔名與正式包相同，install.sh 照用；不改 dist\、PatchConfig.all() 與 build.ps1。
#   預設：正式 server 的全部手術再加分析器，產出 dist-server-profiler\，只給隔離測試服。先跑 build.ps1：用它的 dist\manifest.txt
#     斷言這個變體除了 GameServer、LuaCaller 與新 helper 以外和正式包逐 class 相同。
#   -ProfilerOnly：只有分析器那兩個 class，沒有任何 W 刀，產出 dist-server-profiler-only\；不必先跑 build.ps1。
param([switch]$ProfilerOnly)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$R = $PSScriptRoot
$JDK = & "$R\scripts\find-jdk25.ps1"
Set-Alias -Name javac -Value "$JDK\bin\javac.exe"
Set-Alias -Name java -Value "$JDK\bin\java.exe"
function Assert-Ok([string]$step) {
    if ($LASTEXITCODE -ne 0) { throw "$step 失敗（exit=$LASTEXITCODE）——建置中止" }
}

$JAR = "$R\work\projectzomboid.jar"
if (-not (Test-Path $JAR)) { throw '缺 work\projectzomboid.jar' }
$jarSha = (Get-FileHash -Algorithm SHA256 $JAR).Hash.ToLower()
# dist\（正式包）不能拿來比對與互換的原因；可以用就什麼都不回
function Get-DistProblem {
    foreach ($name in @('manifest.txt', 'agent-manifest.txt', 'mdc-javapatch-agent.jar', 'install.sh', 'uninstall.sh', 'manage-server.sh', 'mdc-i18n-server.tsv')) {
        if (-not (Test-Path "$R\dist\$name")) { return "缺 dist\${name}：先跑 build.ps1" }
    }
    $prod = @{}
    foreach ($line in Get-Content "$R\dist\agent-manifest.txt") { $key, $value = $line -split "`t"; $prod[$key] = $value }
    if ($prod['jar'] -ne $jarSha) { return "dist\ 不是用目前的 work\projectzomboid.jar 建的：先重跑 build.ps1" }
    if ($prod['agent'] -ne (Get-FileHash -Algorithm SHA256 "$R\dist\mdc-javapatch-agent.jar").Hash) { return "dist\ 的 agent jar 和 agent-manifest.txt 對不上：先重跑 build.ps1" }
}
$distProblem = Get-DistProblem
if (-not $ProfilerOnly -and $distProblem) { throw "$distProblem（差分斷言要用正式包）" }

# Patcher／SmokeCheck 的 mode 名稱，也是各輸出資料夾的尾碼：兩種變體互不覆蓋
$MODE = if ($ProfilerOnly) { 'server-profiler-only' } else { 'server-profiler' }
$DIST = "$R\dist-$MODE"
$OUT = "$R\work\out-$MODE"
$GEN = "$R\work\gen-$MODE"
$AGENT_CLASSES = "$R\work\agent-classes-$MODE"
$CHECK = "$R\work\agentcheck-$MODE"
foreach ($path in @($DIST, $OUT, $GEN, $AGENT_CLASSES, $CHECK)) {
    Remove-Item -Recurse -Force $path -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $path | Out-Null
}
New-Item -ItemType Directory -Force "$DIST\java" | Out-Null
$ASM_CP = "$R\lib\asm-9.8.jar;$R\lib\asm-tree-9.8.jar;$R\lib\asm-analysis-9.8.jar;$R\lib\asm-util-9.8.jar"
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)

# 版本指紋：和 build.ps1 同一規則，再加 +profiler 或 +profiler-only（agent 的 ARMED 那行與 metadata.json 一看就知道不是正式包）
$gitSha = (& git -C $R rev-parse --short HEAD 2>$null)
if (-not $gitSha) { $gitSha = 'nogit' }
if ((& git -C $R status --porcelain --untracked-files=no 2>$null) -or (& git -C $R status --porcelain -- patcher 2>$null)) { $gitSha = "$gitSha+dirty" }
$version = $gitSha + ($MODE -replace '^server-', '+')
$builtAt = (Get-Date -Format 'yyyy-MM-ddTHH:mm')

Write-Host "[1/7] 編譯 patcher 與 agent..."
javac -encoding UTF-8 -cp $ASM_CP -d $OUT (Get-ChildItem "$R\patcher\src\*.java").FullName
Assert-Ok 'javac patcher'
javac -encoding UTF-8 -d $AGENT_CLASSES (Get-ChildItem "$R\patcher\agent" -Recurse -Filter *.java).FullName
Assert-Ok 'javac agent'
# 拿掉簽章檔的測試 jar：和 build.ps1 同一份
$TJ = "$R\work\projectzomboid-unsigned.jar"
$tjStamp = "$TJ.src-sha256"
if (-not ((Test-Path $TJ) -and (Test-Path $tjStamp) -and ((Get-Content -Raw $tjStamp).Trim() -eq $jarSha))) {
    java -cp $OUT UnsignedTestJar $JAR $TJ
    Assert-Ok 'UnsignedTestJar'
    [System.IO.File]::WriteAllText($tjStamp, $jarSha)
}

Write-Host "[2/7] 生成版本 class（$version）＋編譯 runtime helpers..."
$helperSources = @((Get-ChildItem "$R\patcher\game-profiler" -Recurse -Filter *.java).FullName)
$helperSources += @((Get-ChildItem "$R\patcher\game-server-profiler" -Recurse -Filter *.java).FullName)
if (-not $ProfilerOnly) {
    # PatchInfo 只有正式包的 helper 會印，最小包不帶
    java -cp $OUT PatchInfoGen $GEN 'server' $version $builtAt $jarSha.Substring(0, 8)
    Assert-Ok 'PatchInfoGen'
    $helperSources += @((Get-ChildItem "$R\patcher\game" -Recurse -Filter *.java).FullName)
}
New-Item -ItemType Directory -Force "$GEN\zombie\mdc" | Out-Null
[System.IO.File]::WriteAllText("$GEN\zombie\mdc\MdcPatchBuildInfo.java", @"
package zombie.mdc;
public final class MdcPatchBuildInfo {
    public static final String VERSION = "$version";
    public static final String BUILT = "$builtAt";
    public static final String JAR_SHA256 = "$jarSha";
    private MdcPatchBuildInfo() {}
}
"@, $utf8NoBom)
$helperSources += @((Get-ChildItem $GEN -Recurse -Filter *.java).FullName)
javac -encoding UTF-8 -cp $JAR -d "$DIST\java" $helperSources
Assert-Ok 'javac runtime helpers'

Write-Host "[3/7] bytecode 手術（$MODE）＋manifest 內容斷言..."
$patchedManifest = "$GEN\patched-manifest.txt"
java -cp "$OUT;$ASM_CP" Patcher $JAR "$DIST\java" $patchedManifest $MODE
Assert-Ok "Patcher $MODE"
# 最小包沒有正式包可比：$prod 留空，下面的迴圈自然只剩「手術 class 正好兩個、helper 只有分析器的」
$prod = [ordered]@{}
if (-not $ProfilerOnly) {
    foreach ($line in Get-Content "$R\dist\manifest.txt") { if ($line) { $prod[($line -split "`t")[0]] = $line } }
}
$patched = [ordered]@{}
foreach ($line in Get-Content $patchedManifest) { if ($line) { $patched[($line -split "`t")[0]] = $line } }
$gs = 'zombie/network/GameServer.class'
$luaCaller = 'se/krka/kahlua/integration/LuaCaller.class'
foreach ($path in $prod.Keys) {
    if (($prod[$path] -split "`t")[1] -eq '-') { continue }
    if (-not $patched.Contains($path)) { throw "變體少了正式包的手術 class：$path" }
    if ($path -eq $gs) {
        $p = $prod[$path] -split "`t"; $v = $patched[$path] -split "`t"
        if ($p[1] -ne $v[1] -or [int]($v[3] -replace 'hits$') -ne [int]($p[3] -replace 'hits$') + 1) {
            throw "GameServer 應只比正式包多 1 個命中點：$($prod[$path]) / $($patched[$path])"
        }
    } elseif ($patched[$path] -ne $prod[$path]) {
        throw "變體的 $path 和正式包不同：$($patched[$path]) / $($prod[$path])"
    }
}
$extraPatched = @($patched.Keys | Where-Object { -not $prod.Contains($_) } | Sort-Object)
$expectedExtra = if ($ProfilerOnly) { "$luaCaller $gs" } else { $luaCaller }
if (($extraPatched -join ' ') -ne $expectedExtra) { throw "變體多出的手術 class 只能是 ${expectedExtra}：$($extraPatched -join ', ')" }
if ($ProfilerOnly -and (($patched[$gs] -split "`t")[3] -ne '1hits' -or ($patched[$luaCaller] -split "`t")[3] -ne '15hits')) {
    throw "最小包的命中點應是 GameServer 1、LuaCaller 15：$($patched.Values -join ' / ')"
}
$helperLines = @()
$seen = @{}
foreach ($path in $prod.Keys) {
    if (($prod[$path] -split "`t")[1] -ne '-') { continue }
    $sha = (Get-FileHash -Algorithm SHA256 "$DIST\java\$path").Hash.ToLower()
    if ($path -ne 'zombie/mdc/PatchInfo.class' -and $sha -ne ($prod[$path] -split "`t")[2]) { throw "helper $path 和正式包不同" }
    $helperLines += "$path`t-`t$sha`t0hits"
    $seen[$path] = $true
}
$newHelpers = @(Get-ChildItem "$DIST\java" -Recurse -Filter *.class | ForEach-Object { $_.FullName.Substring("$DIST\java\".Length).Replace('\', '/') } |
    Where-Object { -not $seen.Contains($_) -and -not $patched.Contains($_) } | Sort-Object)
$unexpected = @($newHelpers | Where-Object { $_ -notmatch '^zombie/mdc/(MdcProfile|MdcPatchBuildInfo)' })
if ($unexpected) { throw "變體多出非分析器的 helper：$($unexpected -join ', ')" }
foreach ($path in $newHelpers) {
    $helperLines += "$path`t-`t$((Get-FileHash -Algorithm SHA256 "$DIST\java\$path").Hash.ToLower())`t0hits"
}
$manifestLines = $helperLines + @($patched.Values)
[System.IO.File]::WriteAllText("$DIST\manifest.txt", [string]::Join("`n", $manifestLines) + "`n", $utf8NoBom)
if ($ProfilerOnly) {
    Write-Host "  內容 OK：手術 class 只有 GameServer（1 命中點）與 LuaCaller（15 命中點），helper 只有分析器的 $($newHelpers.Count) 個（$($newHelpers -join ', ')）"
} else {
    Write-Host "  差分 OK：正式包 $($prod.Count) 個 class 只有 PatchInfo 與 GameServer（+1 命中點）不同；新增 LuaCaller 與 $($newHelpers.Count) 個 helper（$($newHelpers -join ', ')）"
}

Write-Host "[4/7] 打包 agent jar..."
java -cp "$OUT;$ASM_CP" AgentJarBuilder $JAR "$DIST\java" "$DIST\manifest.txt" $AGENT_CLASSES $version $builtAt `
    "$DIST\mdc-javapatch-agent.jar" "$DIST\agent-manifest.txt"
Assert-Ok 'AgentJarBuilder'
Copy-Item "$R\deploy\install.sh", "$R\deploy\uninstall.sh", "$R\deploy\manage-server.sh" $DIST -Force
# 服主選單與正式包同一份：在這個資料夾執行 manage-server.sh 就是裝分析器版
& "$R\scripts\i18n.ps1" export-tsv -Strict -Prefix 'server.', 'lang.', 'common.' -Out "$DIST\mdc-i18n-server.tsv"
Assert-Ok "i18n export-tsv（dist-$MODE\mdc-i18n-server.tsv）"

Write-Host "[5/7] 連結（-Xverify:all）、JVMS 資料流、守衛語意（兩處新掛點；預設變體另跑正式 server 全部檢查）..."
if (-not $ProfilerOnly) {
    java -Xverify:all -cp $OUT LoadCheck "$DIST\java" $TJ "$DIST\manifest.txt"
    Assert-Ok 'LoadCheck'
}
# 再以 server-profiler mode 驗 LuaCaller 改道目標 MdcProfilerHooks 的 9 個 overload 簽名
java -Xverify:all -cp $OUT LoadCheck "$DIST\java" $TJ "$DIST\manifest.txt" server-profiler
Assert-Ok 'LoadCheck server-profiler'
java -cp "$OUT;$ASM_CP" BytecodeVerify "$DIST\java" $TJ "$DIST\manifest.txt"
Assert-Ok 'BytecodeVerify'
java "-Dmdc.chunkWriteGuard.dumpDir=$R\work\smoke-dumps" -cp "$OUT;$ASM_CP" SmokeCheck "$DIST\java" $TJ $MODE
Assert-Ok "SmokeCheck $MODE"

Write-Host "[6/7] 官方簽章 jar＋-javaagent 載入：armed／off／遊戲 jar 不同..."
Copy-Item "$OUT\AgentLoadCheck.class" $CHECK -Force
$agentJar = "-javaagent:$DIST\mdc-javapatch-agent.jar"
java -Xverify:all $agentJar -cp "$CHECK;$JAR" AgentLoadCheck "$DIST\manifest.txt" armed
Assert-Ok 'AgentLoadCheck armed'
java -Xverify:all $agentJar '-Dmdc.agent=off' -cp "$CHECK;$JAR" AgentLoadCheck "$DIST\manifest.txt" off
Assert-Ok 'AgentLoadCheck off'
$mismatchDir = "$CHECK\mismatch"
New-Item -ItemType Directory -Force $mismatchDir | Out-Null
Copy-Item $TJ "$mismatchDir\projectzomboid.jar" -Force
java -Xverify:all $agentJar -cp "$CHECK;$mismatchDir\projectzomboid.jar" AgentLoadCheck "$DIST\manifest.txt" disarmed
Assert-Ok 'AgentLoadCheck disarmed'

Write-Host "[7/7] 行為測試：採樣器（真 Kahlua 經手術後的 LuaCaller）、匯出、mdcprofile 指令（來源限制、原版負對照、磁碟不足）..."
# 採樣器的既有測試有一段經 client 的 MdcLuaBridge 轉 token：bridge 只編進測試輸出，不進變體（伺服器不註冊 Lua bridge）
$testSources = @((Get-ChildItem "$R\patcher\game-client-common" -Recurse -Filter *.java).FullName)
$testSources += @((Get-ChildItem "$R\patcher\tests-profiler" -Recurse -Filter *.java).FullName)
$testSources += @((Get-ChildItem "$R\patcher\tests-server-profiler" -Recurse -Filter *.java).FullName)
javac -encoding UTF-8 -cp "$OUT;$DIST\java;$JAR" -d $OUT $testSources
Assert-Ok 'javac tests'
$cp = "$OUT;$DIST\java;$TJ"
foreach ($test in @('zombie.mdc.MdcProfilerBehaviorTest', 'zombie.mdc.MdcProfilerExportTest', 'zombie.mdc.MdcProfilerJfrTest')) {
    java --enable-native-access=ALL-UNNAMED -Xverify:all -cp $cp $test
    Assert-Ok $test
}
java --enable-native-access=ALL-UNNAMED -Xverify:all '-Dmdc.profileCommand.minFreeBytes=1' -cp $cp zombie.mdc.MdcProfileCommandTest variant
Assert-Ok 'MdcProfileCommandTest variant'
java --enable-native-access=ALL-UNNAMED -Xverify:all '-Dmdc.profileCommand.minFreeBytes=9223372036854775807' -cp $cp zombie.mdc.MdcProfileCommandTest lowdisk
Assert-Ok 'MdcProfileCommandTest lowdisk'
java --enable-native-access=ALL-UNNAMED -Xverify:all -cp $cp zombie.mdc.MdcProfileCommandTest logthrow
Assert-Ok 'MdcProfileCommandTest logthrow'
# 原版負對照：classpath 只有測試 class 與 jar 原版
java --enable-native-access=ALL-UNNAMED -Xverify:all -cp "$OUT;$TJ" zombie.mdc.MdcProfileCommandTest vanilla
Assert-Ok 'MdcProfileCommandTest vanilla'
# 變體自己的 install.sh／uninstall.sh：temp serverfiles 上兩輪（腳本拒碰正式路徑）
$bash = 'C:\Program Files\Git\bin\bash.exe'
if (-not (Test-Path -LiteralPath $bash)) { throw "找不到 Git Bash（$bash）：install-roundtrip.sh 要用 bash 跑" }
$env:MDC_DIST_DIR = $DIST -replace '\\', '/'
try { & $bash "$R\patcher\tests\install-roundtrip.sh" } finally { Remove-Item Env:MDC_DIST_DIR }
Assert-Ok "install-roundtrip.sh（dist-$MODE）"
if (-not $distProblem) {
    $env:MDC_DIST_DIR = $DIST -replace '\\', '/'
    try { & $bash "$R\patcher\tests\variant-menu-smoke.sh" } finally { Remove-Item Env:MDC_DIST_DIR }
    Assert-Ok 'variant-menu-smoke.sh'
} else {
    Write-Host "  略過 variant-menu-smoke.sh（和正式包互換的選單測試）：$distProblem"
}
$scope = if ($ProfilerOnly) { '只有分析器，沒有任何修補' } else { '只給隔離測試服' }
Write-Host "完成：dist-$MODE\mdc-javapatch-agent.jar ＋ agent-manifest.txt ＋ manifest.txt ＋ install/uninstall.sh ＋ manage-server.sh ＋ mdc-i18n-server.tsv（$version；$scope）"
