# build.ps1 — 建置 PZ 伺服器 loose-class patch
# 需求：JDK 25（42.19 unstable jar 已是 class file v69）、lib/asm-*.jar 9.8、
#       work/projectzomboid.jar（從目標伺服器拉取的權威 jar）
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$R = $PSScriptRoot

# 鎖定 JDK 25（JAVA_HOME 或 scoop temurin25-jdk，見 scripts\find-jdk25.ps1），不依賴 PATH 順序
$JDK = & "$R\scripts\find-jdk25.ps1"
Set-Alias -Name javac -Value "$JDK\bin\javac.exe"
Set-Alias -Name java -Value "$JDK\bin\java.exe"
Set-Alias -Name jar -Value "$JDK\bin\jar.exe"

# $ErrorActionPreference 攔不住原生程式的非零退出碼——每步都要顯式驗 $LASTEXITCODE
function Assert-Ok([string]$step) {
    if ($LASTEXITCODE -ne 0) { throw "$step 失敗（exit=$LASTEXITCODE）——建置中止" }
}

if (-not (Test-Path "$R\work\projectzomboid.jar")) {
    throw "缺 work\projectzomboid.jar —— 先從伺服器拉取（scp <your-server>:/home/pzserver/serverfiles/java/projectzomboid.jar work\）"
}

Remove-Item -Recurse -Force "$R\work\out", "$R\work\gen", "$R\work\smoke-dumps", "$R\work\agent-classes", "$R\work\agentcheck", "$R\dist\java" -ErrorAction SilentlyContinue
Remove-Item -Force "$R\dist\mdc-javapatch-agent.jar", "$R\dist\agent-manifest.txt" -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$R\work\out", "$R\work\gen", "$R\work\agent-classes", "$R\work\agentcheck", "$R\dist\java" | Out-Null

# 版本指紋（生成而非手寫——手寫會忘記更新，說謊的版本號比沒有更糟）
$gitSha = (& git rev-parse --short HEAD 2>$null)
if (-not $gitSha) { $gitSha = 'nogit' }
# dirty 判定只看「會進到產物的東西」：追蹤檔的任何修改，或 patcher\ 下的未追蹤新檔。
# （docs\ 之類的未追蹤草稿不影響建置產物，不該汙染版本指紋）
if ((& git status --porcelain --untracked-files=no 2>$null) -or
    (& git status --porcelain -- patcher 2>$null)) { $gitSha = "$gitSha+dirty" }
$builtAt = (Get-Date -Format 'yyyy-MM-ddTHH:mm')
$jarSha = (Get-FileHash -Algorithm SHA256 "$R\work\projectzomboid.jar").Hash.ToLower()
$jarSha8 = $jarSha.Substring(0, 8)
$ASM_CP = "$R\lib\asm-9.8.jar;$R\lib\asm-tree-9.8.jar;$R\lib\asm-analysis-9.8.jar;$R\lib\asm-util-9.8.jar"

Write-Host "[1/10] 編譯 patcher..."
javac -encoding UTF-8 -cp $ASM_CP -d "$R\work\out" (Get-ChildItem "$R\patcher\src\*.java").FullName
Assert-Ok "javac patcher"

# 42.22 起 jar 簽章：loose class 與 jar 內同 package 的 class 簽章者不同會丟 SecurityException。
# LoadCheck／SmokeCheck／行為測試改用拿掉簽章檔的副本（class bytes 相同）；Patcher 與 PatchInfo 指紋仍讀原 jar。
$TJ = "$R\work\projectzomboid-unsigned.jar"
$tjStamp = "$TJ.src-sha256"
if (-not ((Test-Path $TJ) -and (Test-Path $tjStamp) -and ((Get-Content -Raw $tjStamp).Trim() -eq $jarSha))) {
    java -cp "$R\work\out" UnsignedTestJar "$R\work\projectzomboid.jar" $TJ
    Assert-Ok "UnsignedTestJar"
    [System.IO.File]::WriteAllText($tjStamp, $jarSha)
}

Write-Host "[2/10] 生成 PatchInfo（版本指紋）＋編譯 runtime helpers（對遊戲 jar）..."
java -cp "$R\work\out" PatchInfoGen "$R\work\gen" 'server' $gitSha $builtAt $jarSha8
Assert-Ok "PatchInfoGen"
javac -encoding UTF-8 -cp "$R\work\projectzomboid.jar" -d "$R\dist\java" `
    ((Get-ChildItem "$R\patcher\game" -Recurse -Filter *.java).FullName + (Get-ChildItem "$R\work\gen" -Recurse -Filter *.java).FullName)
Assert-Ok "javac runtime helpers"
# 正式服載入器（Java agent）：只用 JDK，不對遊戲 jar 編譯；打包時才和 dist\java 合成 agent jar
javac -encoding UTF-8 -d "$R\work\agent-classes" (Get-ChildItem "$R\patcher\agent" -Recurse -Filter *.java).FullName
Assert-Ok "javac agent"
# agent 的還原不變式（多執行緒載入中途切到還原模式）；測試 class 另放，不進 agent jar
New-Item -ItemType Directory -Force "$R\work\agent-tests" | Out-Null
javac -encoding UTF-8 -cp "$R\work\agent-classes" -d "$R\work\agent-tests" (Get-ChildItem "$R\patcher\tests-agent" -Recurse -Filter *.java).FullName
Assert-Ok "javac agent tests"
java -cp "$R\work\agent-classes;$R\work\agent-tests" zombie.mdc.MdcAgentSwapTest
Assert-Ok "MdcAgentSwapTest"

Write-Host "[3/10] 編譯全部行為測試與 benchmark..."
javac -encoding UTF-8 -cp "$R\work\out;$ASM_CP;$R\dist\java;$R\work\projectzomboid.jar" -d "$R\work\out" `
    (Get-ChildItem "$R\patcher\tests" -Recurse -Filter *.java).FullName
Assert-Ok "javac tests"

Write-Host "[4/10] 執行 bytecode 手術..."
java -cp "$R\work\out;$ASM_CP" Patcher "$R\work\projectzomboid.jar" "$R\dist\java" "$R\dist\manifest.txt"
Assert-Ok "Patcher"

# Runtime helpers 置於 manifest 最前（origSha=- 表無 jar 原版）；部署時先 helper、再 patched caller。
$helperEntries = @(
    'zombie/mdc/LogFilter.class',
    'zombie/mdc/FastIdentityArrayRemoval.class',
    'zombie/mdc/FastIdentityArrayRemoval$State.class',
    'zombie/mdc/VehicleIntersectPrefilter.class',
    'zombie/mdc/ZombieAuthThrottle.class',
    'zombie/characters/animals/behavior/AnimalSpottedPrefilter.class',
    'zombie/mdc/VehicleCouldSeeGate.class',
    'zombie/mdc/ChunkRequestPacker.class',
    'zombie/mdc/ChunkLoadGuard.class',
    'zombie/mdc/ChunkWriteGuard.class',
    'zombie/mdc/ChunkSaveIsolation.class',
    'zombie/mdc/NetTimedActionGuard.class',
    'zombie/mdc/AnimalSortGuard.class',
    'zombie/mdc/AnimalRelevancyGate.class',
    'zombie/mdc/AnimalRequestGate.class',
    'zombie/mdc/AnimalRequestGate$Bucket.class',
    'zombie/mdc/MainLoopWatchdog.class',
    'zombie/mdc/ListingQuery.class',
    'zombie/mdc/ListingQuery$Fields.class',
    'zombie/mdc/ListingQuery$Pending.class',
    'zombie/mdc/ListingQuery$Fetch.class',
    'zombie/mdc/ListingQuery$Proof.class',
    'zombie/mdc/AnimalLosGate.class',
    'zombie/mdc/AnimalLosScan.class',
    'zombie/mdc/VehicleRemoveGuard.class',
    'zombie/mdc/ClothingSyncGuard.class',
    'zombie/mdc/EmitterParamGate.class',
    'zombie/entity/MdcUsingPlayerIndex.class',
    'zombie/core/MdcTimedActionProbe.class',
    'zombie/network/MdcAccountGate.class',
    'zombie/network/MdcAccountGate$Row.class',
    'zombie/mdc/IoPoolIsolation.class',
    'zombie/mdc/IoPoolIsolation$Local.class',
    'zombie/mdc/HutchSyncGate.class',
    'zombie/mdc/RecipientWindow.class',
    'zombie/mdc/GameEntityBroadcastGate.class',
    'zombie/entity/components/crafting/MdcCraftSyncGate.class',
    'zombie/mdc/AnimalUpdateGuard.class',
    'zombie/mdc/FishingDataBroadcast.class',
    'zombie/mdc/AnimalAwayProbe.class',
    'zombie/mdc/AnimalAwayProbe$Deferred.class',
    'zombie/mdc/BabyBreedGuard.class',
    'zombie/mdc/AnimalSpawnGuard.class',
    'zombie/characters/animals/MdcAnimalCellSave.class',
    'zombie/characters/animals/MdcAnimalSave.class',
    'zombie/mdc/AnimalDeathLedger.class',
    'zombie/mdc/ProcessItemsGuard.class',
    'zombie/mdc/ProcessItemsIndex.class',
    'zombie/network/packets/sound/MdcWorldSoundProbe.class',
    'zombie/mdc/WorldItemExpirySync.class',
    'zombie/core/MdcTransactionReject.class',
    'zombie/mdc/AnimalLosIndex.class',
    'zombie/mdc/AnimalLosIndex$ObjectSet.class',
    'zombie/mdc/AnimalSoundProbe.class',
    'zombie/mdc/AnimalSoundIndex.class',
    'zombie/mdc/AnimalSoundIndex$CellTable.class',
    'zombie/mdc/AnimalSoundIndex$SoundList.class',
    'zombie/network/packets/vehicle/MdcVehicleCollideResync.class',
    'zombie/mdc/VehicleSinkRestore.class',
    'zombie/network/packets/connection/MdcCoopNameGuard.class',
    'zombie/mdc/VehicleRelevancyGate.class',
    'zombie/mdc/VehicleRelevancyGate$StillState.class',
    'zombie/mdc/SyncIsoObjectProbe.class',
    'zombie/mdc/SyncIsoObjectProbe$Conn.class',
    'zombie/mdc/DoorSyncGuard.class',
    'zombie/mdc/DoorSyncGuard$Track.class',
    'zombie/mdc/DoorSyncGuard$Handles.class',
    'zombie/mdc/WorldMapChangeCount.class',
    'zombie/mdc/AnimalLossProbe.class',
    'zombie/mdc/ZoneSyncGuard.class',
    'zombie/mdc/ZoneDeleteGuard.class',
    'zombie/network/packets/MdcSyncZoneLog.class',
    'zombie/entity/MdcEntityIdGuard.class',
    'zombie/entity/MdcEntityEngineGuard.class',
    'zombie/entity/MdcEntityEngineGuard$Entry.class',
    'zombie/mdc/BanditRaidLoopGuard.class',
    'zombie/mdc/HutchEggRegion.class',
    'zombie/mdc/IsoObjectUpdateGate.class',
    'zombie/pathfind/nativeCode/MdcPathfindProbe.class',
    'zombie/pathfind/nativeCode/MdcPathfindProbe$Hist.class',
    'zombie/pathfind/nativeCode/MdcPathfindGate.class',
    'zombie/pathfind/nativeCode/MdcPathfindVehicleScope.class',
    'zombie/pathfind/nativeCode/MdcPathfindVehicleScope$Op.class',
    'zombie/mdc/IsoObjectRemoveDefer.class',
    'zombie/mdc/IsoObjectRemoveDefer$Entry.class',
    'zombie/mdc/IsoObjectRemoveDefer$Stats.class',
    'zombie/mdc/TrailerAnimalDefer.class',
    'zombie/mdc/TrailerAnimalDefer$Entry.class',
    'zombie/core/MdcBuildActionGuard.class',
    'zombie/mdc/SpriteUpdateGuard.class',
    'zombie/mdc/SpriteUpdateGuard$Ctx.class',
    'zombie/mdc/ZombieReuseOwner.class',
    'zombie/network/packets/MdcItemModDataGuard.class',
    'zombie/network/packets/MdcItemStatsGuard.class',
    'zombie/network/packets/MdcItemRangeGuard.class',
    'zombie/network/packets/MdcReadPagesGuard.class',
    'zombie/network/packets/MdcClothingStateGuard.class',
    'zombie/network/packets/MdcObjectModDataGuard.class',
    'zombie/network/packets/MdcObjectModDataGuard$Rules.class',
    'zombie/core/MdcTransactionExtraGuard.class',
    'zombie/mdc/PlayerLosFilter.class',
    'zombie/mdc/PlayerLosFilter$Filter.class',
    'zombie/mdc/PlayerLosFilter$Plain.class',
    'zombie/mdc/PlayerLosFilter$Grid.class',
    'zombie/mdc/WorldMapVisibilityIndex.class',
    'zombie/mdc/MapFolderGuard.class',
    'zombie/mdc/PveDeathLog.class',
    'zombie/mdc/FallDirtSync.class',
    'zombie/mdc/BleedBloodSync.class',
    'zombie/mdc/IdleVehicleThrottle.class',
    'zombie/mdc/NearVehicleSneakGate.class',
    'zombie/mdc/AnimalLoopSoundGate.class',
    'zombie/mdc/AnimalLoopSoundGate$Timed.class',
    'zombie/mdc/BodyLastStateGate.class',
    'zombie/characters/animals/MdcAnimalProbes.class',
    'zombie/characters/animals/MdcAnimalProbes$Fluids.class',
    'zombie/entity/MdcFluidDrySkip.class',
    'zombie/entity/MdcFluidDrySkip$Fields.class',
    'zombie/entity/MdcFluidDrySkip$Listener.class',
    'zombie/entity/MdcFluidDrySkip$View.class',
    'zombie/mdc/TeleportWatch.class',
    'zombie/mdc/TeleportWatch$State.class',
    'zombie/network/MdcSteamIpBan.class',
    'zombie/network/packets/vehicle/MdcUnseatedVehicleWatch.class',
    'zombie/network/packets/vehicle/MdcUnseatedVehicleWatch$Episode.class',
    'zombie/network/packets/vehicle/MdcUnseatedVehicleWatch$Origin.class',
    'zombie/network/packets/vehicle/MdcUnseatedVehicleWatch$Request.class',
    'zombie/mdc/SurfaceOffsetGuard.class',
    'zombie/mdc/AnimalSyncLock.class',
    'zombie/mdc/ZoneNetMemo.class',
    'zombie/mdc/CorpseItemBuffer.class',
    'zombie/mdc/CommandLogGuard.class',
    'zombie/mdc/CommandLogGuard$Bucket.class',
    'zombie/mdc/LogRotate.class',
    'zombie/mdc/LogLineGuard.class',
    'zombie/mdc/NameGuard.class',
    'zombie/mdc/HutchUnloadGuard.class',
    'zombie/mdc/DiceCardReply.class',
    'zombie/mdc/AnimalUpdateCuts.class',
    'zombie/mdc/FarAnimalThrottle.class',
    'zombie/mdc/AnimalCorpseNotify.class',
    'zombie/mdc/AwayCorpseResend.class',
    'zombie/mdc/RefreshedChunkVehicles.class',
    'zombie/mdc/PoolTableRebuild.class',
    'gnu/trove/impl/hash/MdcTHash.class',
    'zombie/mdc/PatchInfo.class'
)
$manifestLines = foreach ($entry in $helperEntries) {
    $helperSha = (Get-FileHash -Algorithm SHA256 "$R\dist\java\$entry").Hash.ToLower()
    "$entry`t-`t$helperSha`t0hits"
}
$manifestLines += Get-Content "$R\dist\manifest.txt"
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
[System.IO.File]::WriteAllText(
    "$R\dist\manifest.txt",
    [string]::Join("`n", $manifestLines) + "`n",
    $utf8NoBom)
Write-Host "final manifest -> $R\dist\manifest.txt（$($manifestLines.Count) classes）"

# manifest 完整性守門：dist\java 的每個 .class 都必須在 manifest 內（漏登記＝install.sh
# 不會複製、上線 NoClassDefFoundError——$helperEntries 是手寫清單，此檢查堵住人為遺漏）
$distClasses = Get-ChildItem "$R\dist\java" -Recurse -Filter *.class |
    ForEach-Object { $_.FullName.Substring("$R\dist\java\".Length).Replace('\', '/') }
$manifestEntries = $manifestLines | ForEach-Object { ($_ -split "`t")[0] }
$unlisted = $distClasses | Where-Object { $manifestEntries -notcontains $_ }
$missing = $manifestEntries | Where-Object { $distClasses -notcontains $_ }
if ($unlisted -or $missing) {
    if ($unlisted) { Write-Host "[中止] dist\java 有 class 未登記於 manifest（helperEntries 漏加？）：$($unlisted -join ', ')" }
    if ($missing) { Write-Host "[中止] manifest 登記的 class 不存在於 dist\java：$($missing -join ', ')" }
    throw "manifest 完整性守門失敗"
}

Write-Host "[4b/10] 打包正式服 agent jar（dist\mdc-javapatch-agent.jar＋agent-manifest.txt）..."
java -cp "$R\work\out;$ASM_CP" AgentJarBuilder "$R\work\projectzomboid.jar" "$R\dist\java" "$R\dist\manifest.txt" `
    "$R\work\agent-classes" $gitSha $builtAt "$R\dist\mdc-javapatch-agent.jar" "$R\dist\agent-manifest.txt"
Assert-Ok "AgentJarBuilder"

Write-Host "[5/10] 連結驗證（-Xverify:all）..."
java -Xverify:all -cp "$R\work\out" LoadCheck "$R\dist\java" "$TJ" "$R\dist\manifest.txt"
Assert-Ok "LoadCheck"

Write-Host "[5b/10] 正式服載入路徑驗證（官方簽章 jar＋-javaagent，-Xverify:all）：armed／off／遊戲 jar 不同、別的 agent 先載入、helper 定義失敗都回原版..."
# 工具單獨放一個目錄：classpath 上不要有 work\out 的測試 class 混進遊戲 package
Copy-Item "$R\work\out\AgentLoadCheck.class" "$R\work\agentcheck\" -Force
$agentJar = "-javaagent:$R\dist\mdc-javapatch-agent.jar"
java -Xverify:all $agentJar -cp "$R\work\agentcheck;$R\work\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" armed
Assert-Ok "AgentLoadCheck（armed：換上全部手術 class、簽章者不變、IntegrityReport 判原版）"
java -Xverify:all $agentJar "-Dmdc.agent=off" -cp "$R\work\agentcheck;$R\work\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" off
Assert-Ok "AgentLoadCheck（-Dmdc.agent=off kill switch：一個都不換）"
# 遊戲更新的情境：classpath 上的 projectzomboid.jar 不是建置基準（拿 bytes 不同的測試 jar 改名頂替）
$mismatchDir = "$R\work\agent-mismatch"
New-Item -ItemType Directory -Force $mismatchDir | Out-Null
Copy-Item $TJ "$mismatchDir\projectzomboid.jar" -Force
java -Xverify:all $agentJar -cp "$R\work\agentcheck;$mismatchDir\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" disarmed
Assert-Ok "AgentLoadCheck（遊戲 jar 不是建置基準：不啟用、原版）"
# helper 定義失敗（故障注入）：已換上的 class 全部還原成原版，不帶著半套修補開服
java -Xverify:all $agentJar "-Dmdc.agent.testFailDefine=1" -cp "$R\work\agentcheck;$R\work\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" restored
Assert-Ok "AgentLoadCheck（helper 定義失敗：已換上的 class 還原、原版）"
# 排在前面的另一個 agent 先載入了要換的 class：少換一個就不是整套，不啟用
$preloadDir = "$R\work\agentcheck\preload"
New-Item -ItemType Directory -Force $preloadDir | Out-Null
Copy-Item "$R\work\out\PreloadAgent.class" $preloadDir -Force
[System.IO.File]::WriteAllText("$preloadDir\manifest.mf", "Premain-Class: PreloadAgent`nCan-Retransform-Classes: true`n", $utf8NoBom)
jar --create --file "$preloadDir\preload-agent.jar" --manifest "$preloadDir\manifest.mf" -C $preloadDir PreloadAgent.class
Assert-Ok "jar（PreloadAgent）"
$firstPatched = ((Get-Content "$R\dist\manifest.txt" | Where-Object { ($_ -split "`t")[1] -ne '-' } | Select-Object -First 1) -split "`t")[0]
$preloadClass = $firstPatched.Substring(0, $firstPatched.Length - '.class'.Length).Replace('/', '.')
java -Xverify:all "-javaagent:$preloadDir\preload-agent.jar=$preloadClass" $agentJar -cp "$R\work\agentcheck;$R\work\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" disarmed
Assert-Ok "AgentLoadCheck（別的 agent 先載入 $preloadClass：不啟用、原版）"
# 排在後面的另一個 agent 對全部已換上的 class 做一次真的 retransform：每一個都要再拿到同一份修補
java -Xverify:all $agentJar "-javaagent:$preloadDir\preload-agent.jar" "-Dmdc.check.retransform=1" -cp "$R\work\agentcheck;$R\work\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" armed
Assert-Ok "AgentLoadCheck（別的 agent retransform 全部已換上的 class：修補仍在）"
# 同一個 agent 給兩次（client 的 json 一條、Steam 啟動選項又一條）：照第一條 armed，第二條只印 IGNORED
$twice = (java -Xverify:all $agentJar $agentJar "-Dmdc.check.twice=1" -cp "$R\work\agentcheck;$R\work\projectzomboid.jar" AgentLoadCheck "$R\dist\manifest.txt" armed | Out-String)
Assert-Ok "AgentLoadCheck（同一個 agent 給兩次：照第一條 armed）"
Write-Host $twice
if ($twice -notmatch '\[mdc-agent\] IGNORED:') { throw "同一個 agent 給兩次：應印 [mdc-agent] IGNORED" }
# classpath 的資料夾裡有會蓋掉修補的 loose class（舊版 loose-class 安裝的殘留）：不啟用。
# 資料夾排在 jar 後面：檢查只看檔案在不在，簽章 package 的 loose 檔真的被載入會 SecurityException
$looseOwn = "$R\work\agentcheck\loose-own"
$loosePatched = "$R\work\agentcheck\loose-patched"
Remove-Item -Recurse -Force $looseOwn, $loosePatched -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$looseOwn\zombie\mdc" | Out-Null
[System.IO.File]::WriteAllBytes("$looseOwn\zombie\mdc\RetiredHelper.class", [byte[]](1, 2, 3))
java -Xverify:all $agentJar -cp "$R\work\agentcheck;$R\work\projectzomboid.jar;$looseOwn" AgentLoadCheck "$R\dist\manifest.txt" disarmed
Assert-Ok "AgentLoadCheck（classpath 資料夾有 zombie/mdc 的 loose class：不啟用、原版）"
New-Item -ItemType Directory -Force (Split-Path "$loosePatched\$firstPatched") | Out-Null
[System.IO.File]::WriteAllBytes("$loosePatched\$firstPatched", [byte[]](1, 2, 3))
java -Xverify:all $agentJar -cp "$R\work\agentcheck;$R\work\projectzomboid.jar;$loosePatched" AgentLoadCheck "$R\dist\manifest.txt" disarmed
Assert-Ok "AgentLoadCheck（classpath 資料夾有與手術 class 同名的 loose 檔：不啟用、原版）"

Write-Host "[6/10] JVMS 資料流驗證（CheckClassAdapter）..."
java -cp "$R\work\out;$ASM_CP" BytecodeVerify "$R\dist\java" "$TJ" "$R\dist\manifest.txt"
Assert-Ok "BytecodeVerify"

Write-Host "[7/10] 守衛語意驗證（smoke＋負對照＋結構斷言）..."
# dumpDir 導離真實 Zomboid 存檔目錄（W8 blocked-path 行為測試會觸發傾印；ZomboidFileSystem
# 在測試 JVM 能完整初始化，未導向會把垃圾寫進本機 Saves/）
java "-Dmdc.chunkWriteGuard.dumpDir=$R\work\smoke-dumps" -cp "$R\work\out;$ASM_CP" SmokeCheck "$R\dist\java" "$TJ"
Assert-Ok "SmokeCheck"
# W8 載入側（LoaderThread 的 LoadChunk 改道）三模式：MODE 是 static final，各開一個 JVM；測試自驗模式與 argv 相符。
# 原版負對照用原版自己的 SanityCheck／validateByteBufferHeader（真 LoadChunk 失敗路徑會寫存檔目錄的 blam/，不在測試裡跑）。
foreach ($w8m in @(@('enforce', '1'), @('observe', '2'), @('off', '0'))) {
    java "-Dmdc.chunkWriteGuard=$($w8m[1])" "-Dmdc.chunkWriteGuard.dumpDir=$R\work\smoke-dumps" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkWriteGuardLoadTest $w8m[0]
    Assert-Ok "ChunkWriteGuardLoadTest（$($w8m[0])）"
}

# 退役（2026-09-02）：[8/10] 登入／join 量測 wrapper 的行為與例外 precedence 驗證隨刀
# 移除（歸因任務已完成，REJOIN_TOTAL 常態 5–13ms）。詳見 docs/patches.md 2i。

Write-Host "[9/10] entity removal 等價性、碰撞與 fallback 驗證..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.FastIdentityArrayRemovalTest
Assert-Ok "FastIdentityArrayRemovalTest"

# 退役（2026-11-10，42.22.2 官方已修）：[9a/10] W5 容器環守衛測試隨刀移除（原版改成 depth<16 的有界迴圈）。
# 復活：git checkout 3f79700 -- build.ps1 patcher/tests/cycle-guard


Write-Host "[9b/10] chunk 供給併包（W4-1 v2）三模式行為驗證（獨立 JVM；模式是 static final）..."
# observe＝預設出貨（佇列一個位元組都不動、只算 would-merge）；enforce＝真併包（守恆／
# 上限 BATCH／重複放棄／順序／largeArea／預算閘／tick 重置）；off＝純 no-op。測試自驗
# argv 與實際 mode 相符，property 名稱打錯會炸在測試裡，不會把 observe 版跑三遍假綠。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkRequestPackerTest observe
Assert-Ok "ChunkRequestPackerTest（observe，預設出貨模式）"
java "-Dmdc.chunkPacker=enforce" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkRequestPackerTest enforce
Assert-Ok "ChunkRequestPackerTest（enforce）"
java "-Dmdc.chunkPacker=enforce" "-Dmdc.chunkPacker.batch=60" "-Dmdc.chunkPacker.windowBudget=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkRequestPackerTest enforce-nobudget
Assert-Ok "ChunkRequestPackerTest（enforce 但 windowBudget=0＝不併包）"
java "-Dmdc.chunkPacker=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkRequestPackerTest off
Assert-Ok "ChunkRequestPackerTest（off kill switch）"

Write-Host "[9b2/10] 地面物品過期清除同步（W43）丟棄條件與原版逐項等價＋旋鈕解析..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.WorldItemExpirySyncTest
Assert-Ok "WorldItemExpirySyncTest"

Write-Host "[9c/10] 地圖格載入捕手（W6）行為驗證（含替身必拋負對照）＋kill switch..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkLoadGuardTest
Assert-Ok "ChunkLoadGuardTest"
# 事故當下的緊急降級路徑，第一次跑它的時機不該是事故現場。
# 傳 disabled 讓測試自己斷言旋鈕真的生效——只看 exit code 的話，property 名稱打錯會變成
# 「把 enabled 版再跑一遍、照樣 exit 0」，降級路徑其實從未被測到。
java "-Dmdc.chunkLoadGuard.enabled=false" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkLoadGuardTest disabled
Assert-Ok "ChunkLoadGuardTest（enabled=false kill switch）"

Write-Host "[9d/10] 存檔管線隔離（W9）kill switch off 路徑行為驗證（獨立 JVM）..."
# enabled 路徑由 SmokeCheck 覆蓋；off 路徑必須真的執行過（緊急降級不該首跑於事故現場）。
# 測試自驗 property 到位——名稱打錯會炸在測試裡，不會默默跑 enabled 版假綠
java "-Dmdc.chunkSaveIsolation=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ChunkSaveIsolationTest
Assert-Ok "ChunkSaveIsolationTest（chunkSaveIsolation=0 kill switch）"

# 退役（2026-09-02）：[9e/10] 食材重量記憶化三模式測試隨刀移除（observe 實測收益
# 0.06–0.18%，永不啟用 on 已定案）。詳見 docs/patches.md 2w。

Write-Host "[9f/10] LogFilter 抑噪名單行為鎖（equals 紀律／門檻不收名／反作弊放行）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.LogFilterNoiseTest
Assert-Ok "LogFilterNoiseTest"
# 抑噪 #11：真的 ConnectionPlayer.parse，手術後那份對照 jar 內原版（不印改計數／原版印原文）。隔離 loader 借 ZombieReuseOwnerTest 的，所以要 ASM
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.PlayerIndexNoiseTest "$TJ"
Assert-Ok "PlayerIndexNoiseTest"

Write-Host "[9g/10] W10／W10-D 真封包與解析拒絕回歸＋W51 動物 ID 紀錄（四組態，獨立 JVM）..."
# 出貨、Lua 保險絲關閉、參數守衛關閉、動物 ID 紀錄關閉；每組皆自驗旗標。缺 component 的封包走原版 processServer 驗 Reject bytes。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.NetTimedActionGuardTest
Assert-Ok "NetTimedActionGuardTest（both，出貨組態）"
java "-Dmdc.netTimedActionGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.NetTimedActionGuardTest guard-off
Assert-Ok "NetTimedActionGuardTest（netTimedActionGuard=0 kill switch）"
java "-Dmdc.netTimedActionArgs=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.NetTimedActionGuardTest args-off
Assert-Ok "NetTimedActionGuardTest（netTimedActionArgs=0 kill switch，W10-D 直通）"
java "-Dmdc.animalIdMiss=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.NetTimedActionGuardTest animal-off
Assert-Ok "NetTimedActionGuardTest（animalIdMiss=0 kill switch，W51 不記）"

Write-Host "[9h/10] 動物排序活鎖捕手（W11）行為驗證＋kill switch（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSortGuardTest
Assert-Ok "AnimalSortGuardTest（on，出貨組態）"
java "-Dmdc.animalSortGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSortGuardTest off
Assert-Ok "AnimalSortGuardTest（animalSortGuard=0 kill switch）"

# 退役（2026-11-10，42.22.2 官方已修）：[9i/10] W12 車輛 DB chunk 索引守衛測試隨刀移除（原版 set 改由座標推導 wx/wy）。
# 復活：git checkout 3f79700 -- build.ps1 patcher/tests/vehicle-chunk-index

Write-Host "[9j/10] 動物同步範圍對齊（W13）三模式行為驗證（獨立 JVM；MODE 是 static final）..."
# 三個模式都必須真的跑過：enforce 是出貨組態、observe 只量測 `suppressed` 判定差集而
# 不改行為、off 是緊急降級。測試自驗 argv 與實際 MODE 相符，property 名稱打錯
# 會炸在測試裡，不會默默把 enforce 版跑三遍假綠。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRelevancyGateTest enforce
Assert-Ok "AnimalRelevancyGateTest（enforce，出貨組態）"
java "-Dmdc.animalRelevancy=2" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRelevancyGateTest observe
Assert-Ok "AnimalRelevancyGateTest（observe，只量測不改行為）"
java "-Dmdc.animalRelevancy=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRelevancyGateTest off
Assert-Ok "AnimalRelevancyGateTest（animalRelevancy=0 kill switch）"

Write-Host "[9k/10] 動物 requested 冷卻＋範圍閘（W14）行為驗證（獨立 JVM；模式是 static final）..."
# 兩把獨立 kill switch 的組合都必須真的跑過：both-enforce 是出貨組態；observe 只計數
# 不過濾；off 純委派；cooldown-only / range-only 驗證兩刀可獨立降級。測試自驗 argv 與
# 實際模式相符，property 名稱打錯會炸在測試裡，不會默默把 enforce 版跑五遍假綠。
java "-Dmdc.animalRequestCooldownMs=6000" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRequestGateTest enforce
Assert-Ok "AnimalRequestGateTest（both enforce，出貨組態）"
java "-Dmdc.animalRequestCooldown=2" "-Dmdc.animalRequestRange=2" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRequestGateTest observe
Assert-Ok "AnimalRequestGateTest（both observe，只計數不過濾）"
java "-Dmdc.animalRequestCooldown=0" "-Dmdc.animalRequestRange=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRequestGateTest off
Assert-Ok "AnimalRequestGateTest（both off kill switch，純委派）"
java "-Dmdc.animalRequestRange=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRequestGateTest cooldown-only
Assert-Ok "AnimalRequestGateTest（cooldown-only，range 獨立降級）"
java "-Dmdc.animalRequestCooldown=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalRequestGateTest range-only
Assert-Ok "AnimalRequestGateTest（range-only，cooldown 獨立降級）"

Write-Host "[9l/10] 主迴圈凍結看門狗（W15）行為驗證（獨立 JVM；時序依 POLL_MS=1000）..."
# on＝clamp 下限＋凍結偵測＋快照＋恢復不重入＋再凍結重入；off＝kill switch 純早退
# （零記錄零偵測零快照）；clamp＝門檻上限咬住。測試自驗 argv 與實際模式相符。
java "-Dmdc.mainLoopWatchdogThresholdMs=500" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.MainLoopWatchdogTest on
Assert-Ok "MainLoopWatchdogTest（on：clamp 下限＋凍結偵測＋恢復重入）"
java "-Dmdc.mainLoopWatchdog=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.MainLoopWatchdogTest off
Assert-Ok "MainLoopWatchdogTest（off kill switch：零記錄零偵測）"
java "-Dmdc.mainLoopWatchdogThresholdMs=999999" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.MainLoopWatchdogTest clamp
Assert-Ok "MainLoopWatchdogTest（threshold 上限 clamp）"

Write-Host "[9-W125/10] 週期清單離線差分：簽章 jar、候選 agent 關／開、非除錯登記回執、W15 與關機重啟..."
& "$R\patcher\tests-listing\run.ps1"

# 退役（2026-09-02）：[9m/10] W16 動物卸載接手守衛測試隨刀移除（8 天全零遺失，
# 觀測結論已達）。詳見 docs/patches.md 2ad。

# 退役（2026-11-10）：[9n/10] W17 hutch 載入回傳守衛測試隨刀移除（42.22.2 原版 IsoHutch.load
# 對 addAnimalInside 失敗改走 addAnimalInsideFirstFreePosition）。詳見 docs/patches.md 2ae。

Write-Host "[9n2/10] 雞舍自發同步收件人過濾（W26）三模式行為驗證（獨立 JVM；MODE 是 static final）..."
# enforce＝預設出貨（真的過濾掉範圍外連線）；observe＝只量測 wouldSkip／wouldSkipBytes、
# 照樣全量廣播；off＝純委派原版 sync。三個模式都必須真跑過：測試自驗 argv 與實際 MODE
# 相符，property 名稱打錯會炸在測試裡，不會默默把 enforce 版跑三遍假綠。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.HutchSyncGateTest enforce
Assert-Ok "HutchSyncGateTest（enforce，預設出貨模式）"
java "-Dmdc.hutchSyncGate=2" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.HutchSyncGateTest observe
Assert-Ok "HutchSyncGateTest（observe，只量測不過濾）"
# off 同時關掉 W36 廣播過濾＝共用 teleport 簿記也停用，驗證兩把都關時 TeleportPacket.write 純委派。
java "-Dmdc.hutchSyncGate=0" "-Dmdc.gameEntityRelevancy=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.HutchSyncGateTest off
Assert-Ok "HutchSyncGateTest（hutchSyncGate=0＋gameEntityRelevancy=0，純委派）"

Write-Host "[9n3/10] GameEntity 廣播收件範圍＋CraftLogic 同步變化閘（W36）三模式行為驗證（獨立 JVM）..."
# enforce＝預設出貨（遠方連線略過、位置不可信型別全服、wire 與原版逐位元相同；進度整數百分比／
# in-progress 清單／濕度不變就不送）；observe＝只計數照送；off＝兩把都純委派。測試自驗模式。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.components.crafting.GameEntityTrafficTest enforce
Assert-Ok "GameEntityTrafficTest（enforce，預設出貨模式）"
java "-Dmdc.gameEntityRelevancy=2" "-Dmdc.craftLogicSyncGate=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.components.crafting.GameEntityTrafficTest observe
Assert-Ok "GameEntityTrafficTest（observe，只計數照送）"
java "-Dmdc.gameEntityRelevancy=0" "-Dmdc.craftLogicSyncGate=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.components.crafting.GameEntityTrafficTest off
Assert-Ok "GameEntityTrafficTest（兩把 kill switch 全關，純委派）"

Write-Host "[9o/10] 動物 LOS 節流閘（W18）七組態行為驗證（獨立 JVM）..."
# observe＝預設出貨（自驗預設 N=2、size 採樣兩分支、錯誤契約：簿記 fail-open 恰一次委派＋
# vanilla RuntimeException/Error 原樣外逃）；enforce 反射驅動 frameCounter——逐幀公式 oracle
# ＋同幀一致＋輪轉硬保證（無失明）＋相位分散＋W138 每 4 幀更新一次的動物照涵蓋的幀數補；
# N=4 主測、出貨組態 N=2、clamp 兩端（0→1 等效全跑、999→16）；off＝純直通計數凍結。
# MODE 與 N 都自驗防 property 假綠；文字別名（off/enforce/observe）由 parseMode 支援。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest observe
Assert-Ok "AnimalLosGateTest（observe，預設出貨模式＋錯誤契約）"
java "-Dmdc.animalLosGate=1" "-Dmdc.animalLosN=4" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest enforce 4
Assert-Ok "AnimalLosGateTest（enforce N=4，幀輪轉主測）"
java "-Dmdc.animalLosGate=enforce" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest enforce 2
Assert-Ok "AnimalLosGateTest（enforce N=2，出貨組態＋文字別名）"
java "-Dmdc.animalLosGate=1" "-Dmdc.animalLosN=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest enforce 1
Assert-Ok "AnimalLosGateTest（enforce clamp 下限 0→1，等效全跑）"
java "-Dmdc.animalLosGate=1" "-Dmdc.animalLosN=999" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest enforce 16
Assert-Ok "AnimalLosGateTest（enforce clamp 上限 999→16）"
java "-Dmdc.animalLosGate=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest off
Assert-Ok "AnimalLosGateTest（off 文字別名，純直通 kill switch）"
java "-Dmdc.animalLosGate=bogus" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosGateTest observe
Assert-Ok "AnimalLosGateTest（未知值 bogus 落回 observe——parseMode 安全預設方向）"

Write-Host "[9o2/10] 動物 LOS 迴圈殼 Scan 三模式行為驗證（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosScanTest observe
Assert-Ok "AnimalLosScanTest（observe 預設 timing wrapper）"
# W18-2 完整掃描迴圈本身的單元測試：關掉 W47（W47 與原版的等價由下方 AnimalLosIndexTest 差分負責）。
java "-Dmdc.animalLosScan=on" "-Dmdc.animalLosIndex=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosScanTest on
Assert-Ok "AnimalLosScanTest（on fast/delegate/fallback/邊界，W47 關閉）"
java "-Dmdc.animalLosScan=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosScanTest off
Assert-Ok "AnimalLosScanTest（off 直通）"

Write-Host "[9p/10] 車輛永久移除授權守衛（W19 observe）三組態行為驗證（獨立 JVM）..."
# observe＝預設出貨；1 是尚未實作 enforce 的 observe-alias（授權條件待 observe 數據定案）；
# off＝純早退。三個 static-final 組態都真跑並自驗 MODE，property 拼錯不得假綠。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRemoveGuardTest observe
Assert-Ok "VehicleRemoveGuardTest（observe，預設出貨模式）"
java "-Dmdc.vehicleRemoveGuard=1" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRemoveGuardTest enforce
Assert-Ok "VehicleRemoveGuardTest（mode=1，本版 observe-alias）"
java "-Dmdc.vehicleRemoveGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRemoveGuardTest off
Assert-Ok "VehicleRemoveGuardTest（off 文字別名，純早退 kill switch）"

Write-Host "[9q/10] 衣物同步觀測（W20 (c)）兩組態行為驗證（獨立 JVM）..."
# observe＝預設出貨（(c) 資訊超集行）；off＝kill switch 純直通。兩組態都真跑並自驗模式，
# property 拼錯不得假綠。(b) tint 修復於 42.22.2 原版修好退役，enforce 組態隨之移除。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ClothingSyncGuardTest observe
Assert-Ok "ClothingSyncGuardTest（observe，預設出貨模式）"
java "-Dmdc.visualsMismatchProbe=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ClothingSyncGuardTest off
Assert-Ok "ClothingSyncGuardTest（kill switch 關，純直通）"

Write-Host "[9q2/10] 伺服器角色聲音參數跳過（W34）三態行為驗證（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.EmitterParamGateTest observe
Assert-Ok "EmitterParamGateTest（observe，預設出貨）"
java "-Dmdc.emitterParamGate=enforce" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.EmitterParamGateTest enforce
Assert-Ok "EmitterParamGateTest（enforce）"
java "-Dmdc.emitterParamGate=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.EmitterParamGateTest off
Assert-Ok "EmitterParamGateTest（off kill switch）"

Write-Host "[9q3/10] 使用中玩家索引（W35）三態行為驗證（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcUsingPlayerIndexTest observe
Assert-Ok "MdcUsingPlayerIndexTest（observe，預設出貨）"
java "-Dmdc.usingPlayerIndex=enforce" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcUsingPlayerIndexTest enforce
Assert-Ok "MdcUsingPlayerIndexTest（enforce）"
java "-Dmdc.usingPlayerIndex=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcUsingPlayerIndexTest off
Assert-Ok "MdcUsingPlayerIndexTest（off kill switch）"

Write-Host "[9r2/10] 動物離線補算觀測（W32）＋補算時數上限（W42）＋離線補算根治（W49）＋補算等畜牧區就緒（W56）行為驗證＋kill switch（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalAwayProbeTest
Assert-Ok "AnimalAwayProbeTest（出貨組態：觀測＋W42 上限＋W49 自身時鐘與屠體守衛）"
java "-Dmdc.animalAwayProbe=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalAwayProbeTest off
Assert-Ok "AnimalAwayProbeTest（animalAwayProbe=0 kill switch）"
java "-Dmdc.animalCatchUpCap=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalAwayProbeTest nocap
Assert-Ok "AnimalAwayProbeTest（animalCatchUpCap=0，W42 回 vanilla 時數、W49 自身時鐘一併停用）"
java "-Dmdc.animalOwnClock=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalAwayProbeTest noown
Assert-Ok "AnimalAwayProbeTest（animalOwnClock=0，只關 W49 自身時鐘）"
java "-Dmdc.animalCarcassGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalAwayProbeTest nocarcass
Assert-Ok "AnimalAwayProbeTest（animalCarcassGuard=0，屠體照原版補算）"
# W49 累積小時語意：走 dist 內手術後的 IsoAnimal.updateStatsAway（四個改道）。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpAccrualTest on
Assert-Ok "AnimalCatchUpAccrualTest（on，出貨組態）"
java "-Dmdc.animalCatchUpAccrual=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpAccrualTest off
Assert-Ok "AnimalCatchUpAccrualTest（animalCatchUpAccrual=0，原版一次性 age＋午夜 growUp）"
# W56 補算等畜牧區就緒：nodefer 是負對照（chunk 路徑當場補算時看不到槽，zone 路徑被 W42 截成 0h）；noown 是 42.22.2 原版（chunk 路徑不補、留給 doMeta）。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest on
Assert-Ok "AnimalCatchUpDeferTest（on，出貨組態）"
java "-Dmdc.animalCatchUpDefer=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest nodefer
Assert-Ok "AnimalCatchUpDeferTest（animalCatchUpDefer=0，原版負對照）"
java "-Dmdc.animalOwnClock=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest noown
Assert-Ok "AnimalCatchUpDeferTest（animalOwnClock=0，延後隨 W49 停用）"
java "-Dmdc.troughZoneRegister=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest notrough
Assert-Ok "AnimalCatchUpDeferTest（troughZoneRegister=0，槽進世界照原版不登記）"
java "-Dmdc.animalCatchUpDeferMs=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest deferms0
Assert-Ok "AnimalCatchUpDeferTest（animalCatchUpDeferMs=0，正式入口 zoneUpdate 排空）"
java "-Dmdc.animalCatchUpDeferMs=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest budget
Assert-Ok "AnimalCatchUpDeferTest（W118 每幀預算 20 ms，假時鐘）"
java "-Dmdc.animalCatchUpDeferMs=0" "-Dmdc.animalCatchUpBudgetMs=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalCatchUpDeferTest nobudget
Assert-Ok "AnimalCatchUpDeferTest（W118 animalCatchUpBudgetMs=0，不設上限負對照）"
# W32／W49／W56 chunk 路徑整合：反射呼叫真 AnimalManagerMain.fromWorker（手術版在 dist\java；vanilla 的 classpath 不放 dist\java，跑測試 jar 的原版）。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalFromWorkerTest on
Assert-Ok "AnimalFromWorkerTest（on，出貨組態：整批登記、自身時鐘恰補一次、畜牧區內延後到排空）"
java -Xverify:all "-Dmdc.animalCatchUpDefer=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalFromWorkerTest nodefer
Assert-Ok "AnimalFromWorkerTest（animalCatchUpDefer=0，畜牧區內當場補）"
java -Xverify:all "-Dmdc.animalOwnClock=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalFromWorkerTest noown
Assert-Ok "AnimalFromWorkerTest（animalOwnClock=0 kill switch，手術版走回 42.22.2 原版行為）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.AnimalFromWorkerTest vanilla
Assert-Ok "AnimalFromWorkerTest（vanilla，42.22.2 原版負對照：不補算、只設 fromMeta）"

Write-Host "[9r3/10] 分娩品種守衛（W33）行為驗證＋kill switch（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.BabyBreedGuardTest
Assert-Ok "BabyBreedGuardTest（on，出貨組態）"
java "-Dmdc.babyBreedGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.BabyBreedGuardTest off
Assert-Ok "BabyBreedGuardTest（babyBreedGuard=0 kill switch）"

Write-Host "[9r4/10] 動物半建構物件守衛＋apop 先序列化再開檔（W37）行為驗證＋kill switch（獨立 JVM）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSpawnGuardTest
Assert-Ok "AnimalSpawnGuardTest（on，出貨組態）"
java "-Dmdc.animalSpawnGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSpawnGuardTest off
Assert-Ok "AnimalSpawnGuardTest（animalSpawnGuard=0 kill switch）"
# W129：品種不存在時不再抽到越界（同種子沒越界的結果與原版相同）；建構子中途丟例外先收尾再照拋。
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.AnimalCtorThrowTest "$TJ" "$R\dist\java" on
Assert-Ok "AnimalCtorThrowTest（on，出貨組態）"
java -Xverify:all "-Dmdc.animalSpawnGuard=0" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.AnimalCtorThrowTest "$TJ" "$R\dist\java" off
Assert-Ok "AnimalCtorThrowTest（animalSpawnGuard=0 kill switch）"
java -Xverify:all -cp "$R\work\out;$ASM_CP;$TJ" zombie.mdc.AnimalCtorThrowTest "$TJ" "$R\dist\java" vanilla
Assert-Ok "AnimalCtorThrowTest（vanilla，原版越界負對照）"
# off 組態重現原版事故（例外外拋＋apop 截成 0 bytes），on 保留舊檔。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.characters.animals.MdcAnimalCellSaveTest on
Assert-Ok "MdcAnimalCellSaveTest（on，出貨組態）"
java "-Dmdc.animalCellSave=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.characters.animals.MdcAnimalCellSaveTest off
Assert-Ok "MdcAnimalCellSaveTest（animalCellSave=0，原版截斷重現）"
# W49-A3 自身時鐘寫出＋W50 掛鉤屠體存檔（W50 依賴 W37，animalCellSave=0 時一併停用）。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.characters.animals.MdcAnimalSaveTest on
Assert-Ok "MdcAnimalSaveTest（on，出貨組態）"
java "-Dmdc.animalHookSave=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.characters.animals.MdcAnimalSaveTest nohook
Assert-Ok "MdcAnimalSaveTest（animalHookSave=0 kill switch）"
java "-Dmdc.animalOwnClock=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.characters.animals.MdcAnimalSaveTest noown
Assert-Ok "MdcAnimalSaveTest（animalOwnClock=0，時鐘照原版寫存檔當下）"
java "-Dmdc.animalCellSave=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.characters.animals.MdcAnimalSaveTest nocellsave
Assert-Ok "MdcAnimalSaveTest（animalCellSave=0，W50 隨 W37 停用）"

Write-Host "[9r5/10] 動物死亡帳本（W39）行為驗證＋kill switch（獨立 JVM；W38 已於 42.23.0-RC2 退役）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalDeathLedgerTest on
Assert-Ok "AnimalDeathLedgerTest（on，出貨組態）"
java "-Dmdc.animalDeathLedger=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalDeathLedgerTest off
Assert-Ok "AnimalDeathLedgerTest（animalDeathLedger=0）"

Write-Host "[9r6/10] 物品處理清單 null 容錯＋跨執行緒寫入觀測（W40）＋非主執行緒登記改道（W41）行為驗證＋kill switch（獨立 JVM；走 dist 內手術後的真 IsoCell）..."
# off 組態重現原版：null 處 NPE、之後物品不處理、null 留在清單；on 同幀移除並記錄其他執行緒寫入，
# 其他執行緒的 AddItem 登記排入佇列、下一次 ProcessItems 補登記；nodefer 回原版直接寫。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsGuardTest on
Assert-Ok "ProcessItemsGuardTest（on，出貨組態）"
java "-Dmdc.processItemsGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsGuardTest off
Assert-Ok "ProcessItemsGuardTest（processItemsGuard=0，原版重現）"
java "-Dmdc.processItemsDefer=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsGuardTest nodefer
Assert-Ok "ProcessItemsGuardTest（processItemsDefer=0，W41 回原版直接寫）"

Write-Host "[9s/10] W10-C 打斷觀測＋派送 bridge 回歸，並釘 owner 檢查／W78 退役依據（42.22.2 原版，獨立 JVM）..."
# 三種觀測模式；涵蓋打斷計數、同 id 重送、enforce 無連線跳過、上下文收尾；四種動作封包以真 write→parse 驗原版只從送出連線解析玩家
# （index -1／他人 onlineID／空 slot 都不一致、不派送），合法取消交回原版（含 Fishing 後續事件）；character 不是送出者時原版自己回 Reject。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.MdcTimedActionProbeTest observe
Assert-Ok "MdcTimedActionProbeTest（observe，預設出貨模式）"
java "-Dmdc.timedActionProbe=1" -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.MdcTimedActionProbeTest enforce
Assert-Ok "MdcTimedActionProbeTest（enforce，補送 Reject 路徑）"
java "-Dmdc.timedActionProbe=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.MdcTimedActionProbeTest off
Assert-Ok "MdcTimedActionProbeTest（觀測 off）"

Write-Host "[9t/10] 序列化物件池執行緒隔離（W25）行為驗證＋kill switch（獨立 JVM；走 dist 內手術後的真 BitHeader/ByteBlock）..."
# on＝預設出貨（round trip 逐位元、同執行緒 LIFO 回收同實例、4 執行緒零跨執行緒共用、全域池零寫入、
# cap／分槽溢位／null 契約）；off＝三處全部回到 vanilla 共用池。測試自驗旗標，property 拼錯不得假綠。
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IoPoolIsolationTest
Assert-Ok "IoPoolIsolationTest（on，出貨組態）"
java "-Dmdc.ioPoolIsolation=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IoPoolIsolationTest off
Assert-Ok "IoPoolIsolationTest（ioPoolIsolation=0 kill switch）"

Write-Host "[9w/10] 動物同步接收驗證（W29）與原版回退對照..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalUpdateGuardTest enforce
Assert-Ok "AnimalUpdateGuardTest（預設 enforce，真接收入口、狀態保護、限頻與紀錄故障）"
java "-Dmdc.animalUpdateGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalUpdateGuardTest off
Assert-Ok "AnimalUpdateGuardTest（off，原版危險行為對照）"
java "-Dmdc.animalUpdateGuard=bogus" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalUpdateGuardTest unknown
Assert-Ok "AnimalUpdateGuardTest（未知值仍 enforce）"

Write-Host "[9x/10] processItems 身分索引（W45）：真建構子掛點、真 IsoCell 差分、隨機操作差分、自癒、跨執行緒與原版回退..."
# on＝出貨組態；observe 一律回原版線性結果並逐次比對；off 由 wrap 原樣回傳原版 ArrayList；
# collisions 以 -XX:hashCode=2 讓所有 identity hash 相同，驗證全碰撞下索引仍與原版一致。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsIndexTest on
Assert-Ok "ProcessItemsIndexTest（on，出貨組態）"
java -Xverify:all "-Dmdc.processItemsIndex=2" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsIndexTest observe
Assert-Ok "ProcessItemsIndexTest（observe，只比對不改）"
java -Xverify:all "-Dmdc.processItemsIndex=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsIndexTest off
Assert-Ok "ProcessItemsIndexTest（off，原版 ArrayList）"
java -Xverify:all -XX:+UnlockExperimentalVMOptions -XX:hashCode=2 -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.ProcessItemsIndexTest on collisions
Assert-Ok "ProcessItemsIndexTest（on，identity hash 全碰撞）"

Write-Host "[9y/10] 魚群廣播（W31）真 writer/send/decoder、錯誤續送與原版回退..."
java -Xverify:all -cp "$R\work\out;$ASM_CP" FishingDataBroadcastTest "$R\dist\java" "$TJ" on
Assert-Ok "FishingDataBroadcastTest（on，多收件人與錯誤路徑）"
java -Xverify:all "-Dmdc.fishingDataBroadcast=0" -cp "$R\work\out;$ASM_CP" FishingDataBroadcastTest "$R\dist\java" "$TJ" off
Assert-Ok "FishingDataBroadcastTest（0，原版回退）"
java -Xverify:all "-Dmdc.fishingDataBroadcast=off" -cp "$R\work\out;$ASM_CP" FishingDataBroadcastTest "$R\dist\java" "$TJ" off
Assert-Ok "FishingDataBroadcastTest（off，文字別名）"

Write-Host "[9z/10] 聲音封包純觀測：慢呼叫、同批累積與例外隔離..."
java -Xverify:all "-Dmdc.mainLoopWatchdog=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.sound.MdcWorldSoundProbeTest observe
Assert-Ok "MdcWorldSoundProbeTest（observe，看門狗停用仍保留批次界線）"
java -Xverify:all "-Dmdc.worldSoundProbe=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.sound.MdcWorldSoundProbeTest off
Assert-Ok "MdcWorldSoundProbeTest（off，原版委派）"
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.sound.MdcWorldSoundProbeTest unarmed
Assert-Ok "MdcWorldSoundProbeTest（主迴圈武裝前維持原版）"
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.sound.MdcWorldSoundProbeTest logthrow
Assert-Ok "MdcWorldSoundProbeTest（真 logger 故障與原例外隔離）"

Write-Host "[9za/10] VehicleCollide 歸還後重送授權（W46）：真 processServer＋真 shouldSend 與原版回退..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.vehicle.MdcVehicleCollideResyncTest on
Assert-Ok "MdcVehicleCollideResyncTest（on，出貨組態）"
java -Xverify:all "-Dmdc.vehicleCollideResync=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.vehicle.MdcVehicleCollideResyncTest off
Assert-Ok "MdcVehicleCollideResyncTest（0，原版回退）"

Write-Host "[9zb/10] 動物視線空間預篩（W47）：與原版逐次差分、observe、off、位移違反停用..."
$losScanOn = "-Dmdc.animalLosScan=on"
java -Xverify:all $losScanOn -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosIndexTest on
Assert-Ok "AnimalLosIndexTest（on，出貨組態，4000 個隨機世界與原版差分）"
java -Xverify:all $losScanOn "-Dmdc.animalLosIndex=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosIndexTest observe
Assert-Ok "AnimalLosIndexTest（observe，每次比對不改行為）"
java -Xverify:all $losScanOn "-Dmdc.animalLosIndex=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosIndexTest off
Assert-Ok "AnimalLosIndexTest（0，完全不經 W47）"
java -Xverify:all $losScanOn -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosIndexTest violation-final
Assert-Ok "AnimalLosIndexTest（快速路徑最後掃描發現位移並停用）"
java -Xverify:all $losScanOn "-Dmdc.animalLosIndex=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLosIndexTest violation-audit
Assert-Ok "AnimalLosIndexTest（比對發現候選缺漏並停用）"

Write-Host "[9zc/10] 動物聽覺掃描量測（W48）：回傳值與原版同一物件、計數與抽樣對帳、例外原樣上拋、off 不計數..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundProbeTest on
Assert-Ok "AnimalSoundProbeTest（on，出貨組態）"
java -Xverify:all "-Dmdc.animalSoundProbe=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundProbeTest off
Assert-Ok "AnimalSoundProbeTest（0，直接委派不計數）"
Write-Host "[9zd/10] 動物聽覺空間索引（W48-2）：與原版逐次差分（幀內追加、到期移除、任意結構變動、格線邊界、負座標、null）、observe、off、停用..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundIndexTest on
Assert-Ok "AnimalSoundIndexTest（on，出貨組態）"
java -Xverify:all "-Dmdc.animalSoundIndex=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundIndexTest observe
Assert-Ok "AnimalSoundIndexTest（observe，每次比對回傳原版）"
java -Xverify:all "-Dmdc.animalSoundIndex=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundIndexTest off
Assert-Ok "AnimalSoundIndexTest（0，不包清單全走原版）"
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundIndexTest violation
Assert-Ok "AnimalSoundIndexTest（聲音原地改寫由抽樣比對發現並停用）"
java -Xverify:all "-Dmdc.animalSoundIndex=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalSoundProbeTest on
Assert-Ok "AnimalSoundProbeTest（索引 off 時每 64 次抽樣）"

Write-Host "[9ze/10] 分割畫面／重生名稱守衛（W52）：真 ConnectCoopPacket.parse、真 whitelist 查詢與原版回退..."
# enforce＝出貨組態（0 號改用登入名、1–3 號帳號名在任何副作用前被拒）；observe 只計數照原版；
# off＝原版冒名重現（負對照）。測試自驗 argv 與實際 MODE 相符，property 拼錯不得假綠。
# 其餘幾輪關掉 W132：多驗一段帶換行的名字（W131）
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.connection.MdcCoopNameGuardTest enforce no-logline
Assert-Ok "MdcCoopNameGuardTest（enforce，出貨組態）"
java -Xverify:all "-Dmdc.nameGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.connection.MdcCoopNameGuardTest enforce
Assert-Ok "MdcCoopNameGuardTest（enforce、W132 關）"
java -Xverify:all "-Dmdc.nameGuard=off" "-Dmdc.coopNameGuard=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.connection.MdcCoopNameGuardTest observe
Assert-Ok "MdcCoopNameGuardTest（observe，只計數照原版）"
java -Xverify:all "-Dmdc.nameGuard=off" "-Dmdc.coopNameGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.connection.MdcCoopNameGuardTest off
Assert-Ok "MdcCoopNameGuardTest（off，原版冒名負對照）"

Write-Host "[9zf/10] 步行時縮小車輛相關範圍（W53）：真 isRelevantTo 負對照、圓形 R 邊界、車內與 connectArea 照原版、停車只計數、真 processServer..."
# observe＝出貨組態（只計數照原版）；on＝縮小（預設 R=64、使用者可選 48、下限 clamp 32）；off＝原版。
# stillSec=0 那輪驗「停住立即算停著」的轉換，其餘用預設 10 秒驗「未滿不計」。
# 測試自驗 argv 與實際 MODE／RADIUS／STILL_NS 相符，property 拼錯不得假綠。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRelevancyGateTest observe 64
Assert-Ok "VehicleRelevancyGateTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.vehicleRelevancy=on" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRelevancyGateTest on 64
Assert-Ok "VehicleRelevancyGateTest（on，R=64）"
java -Xverify:all "-Dmdc.vehicleRelevancy=on" "-Dmdc.vehicleRelevancyStillSec=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRelevancyGateTest on 64 0
Assert-Ok "VehicleRelevancyGateTest（on，R=64，stillSec=0 停住立即算停著）"
java -Xverify:all "-Dmdc.vehicleRelevancy=on" "-Dmdc.vehicleRelevancyRadius=48" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRelevancyGateTest on 48
Assert-Ok "VehicleRelevancyGateTest（on，R=48）"
java -Xverify:all "-Dmdc.vehicleRelevancy=on" "-Dmdc.vehicleRelevancyRadius=5" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRelevancyGateTest on 32
Assert-Ok "VehicleRelevancyGateTest（on，R=5 夾到下限 32）"
java -Xverify:all "-Dmdc.vehicleRelevancy=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleRelevancyGateTest off 64
Assert-Ok "VehicleRelevancyGateTest（off，原版）"

Write-Host "[9zg/10] SyncIsoObject 洪流觀測（W58）：原方法恰一次、原版負對照、門檻與 10 秒限頻、beat 清閒置連線、簿記例外隔離、off 不記帳..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.SyncIsoObjectProbeTest on
Assert-Ok "SyncIsoObjectProbeTest（on，出貨組態）"
java -Xverify:all "-Dmdc.syncIsoObjectProbe=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.SyncIsoObjectProbeTest off
Assert-Ok "SyncIsoObjectProbeTest（off，只呼叫原方法）"

Write-Host "[9zg2/10] 門同步回送閘（W110）：原版負對照（相同內容照樣轉發、舊值回送把伺服器翻回、車庫門 locked≠lockedByKey 處理後不變）、真原版 IsoDoor.syncIsoObject 差分、經 W58 入口、same／flip／試開／只差血量／片取不到／sprite 不符分類、key＝門×連線（兩條連線分開計、別扇門與 IsoThumpable 照原樣）、翻轉超過 8／秒隔離 3 秒並對收包的 IsoDoor 主動同步一次、期滿補同步恰一次（observe 不補）、表滿 overflow 與就地淘汰、10 秒一行、短包 malformed 還原 position、sameSkipped／other 計數；off／observe／enforce 三個 JVM..."
foreach ($m in 'off', 'observe', 'enforce') {
    java -Xverify:all "-Dmdc.doorSyncGuard=$m" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.DoorSyncGuardTest $m
    Assert-Ok "DoorSyncGuardTest（$m）"
}

Write-Host "[9zh/10] 世界地圖隊友點錯位（W59）：真 GameServer／GameClient 往返，掉一次回覆或索取後 on 持續索取、off 與原版計數負對照卡住，沒掉包時索取次數與原版相同..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.WorldMapChangeCountTest on
Assert-Ok "WorldMapChangeCountTest（on，出貨組態）"
java -Xverify:all "-Dmdc.worldMapChangeCount=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.WorldMapChangeCountTest off
Assert-Ok "WorldMapChangeCountTest（off，原版計數）"

Write-Host "[9zi/10] 動物遺失／複製觀測（W60）＋長大撞同號只刪同物種（W109）：放下動物移走別隻、來源仍在世界、長大撞同 ID，原方法恰一次、原版負對照、off 不記帳；異種同號放行、同物種與資料不全照原版刪、真原版直呼負對照、200 組隨機差分..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLossProbeTest on
Assert-Ok "AnimalLossProbeTest（on，出貨組態）"
java -Xverify:all "-Dmdc.animalLossProbe=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLossProbeTest off
Assert-Ok "AnimalLossProbeTest（off，觀測只呼叫原方法、異種同號仍放行）"
java -Xverify:all "-Dmdc.animalGrowIdClash=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.AnimalLossProbeTest spare-off
Assert-Ok "AnimalLossProbeTest（animalGrowIdClash=off，照原版刪）"

Write-Host "[9zj/10] 卡進地下的車交回伺服器時抬回（W64）：真 setNetPlayerAuthorization＋真 shouldSend，下車／碰撞歸還／掉很深都抬回並送完整更新，翻覆掉很深先扶正（保留車頭方向），正常停放、門檻內、交給駕駛、沒有地板、翻覆不到一層照原版..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleSinkRestoreTest on
Assert-Ok "VehicleSinkRestoreTest（on，出貨組態）"
java -Xverify:all "-Dmdc.vehicleSinkRestore=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.VehicleSinkRestoreTest off
Assert-Ok "VehicleSinkRestoreTest（off，原版負對照）"

Write-Host "[9zk/10] 畜牧區同步修補（W66）與安全屋刪除權限（W67）：真 parse／processServer 記錄新增、改名、刪除與實際連帶組，草地通知改送 RegisterZone（原版送出殘留畜牧區新增、客戶端重播刪除負對照），載入撞號補回（原版漏存負對照），外人刪安全屋內的整組被拒、伺服器不刪不轉發並補送回刪除者，成員、屋主、管理員照原版；off 逐位元同原版..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ZoneSyncTest on
Assert-Ok "ZoneSyncTest（on，出貨組態）"
java -Xverify:all "-Dmdc.zoneDeleteGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ZoneSyncTest guardoff
Assert-Ok "ZoneSyncTest（guardoff，只關 W67：任何人都刪得掉）"
java -Xverify:all "-Dmdc.zoneSyncLog=off" "-Dmdc.zoneGrassSync=0" "-Dmdc.zoneLoadRepair=OFF" "-Dmdc.zoneDeleteGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ZoneSyncTest off
Assert-Ok "ZoneSyncTest（off，原版負對照）"

Write-Host "[9zl/10] 實體 ID 撞號時照常移除（W69）：真 removeFromWorld(Z)＋真 UnregisterEntity＋真 Engine，殘件排第 0 個、後蓋地板同 ID 時不丟例外、殘件離開 engine、地板仍在 ID 表（原版丟 Stored entity mismatch、殘件留在 engine 負對照），ID 未登記也離開 engine，正常移除兩邊相同..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcEntityIdGuardTest on
Assert-Ok "MdcEntityIdGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.entityIdGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcEntityIdGuardTest off
Assert-Ok "MdcEntityIdGuardTest（off，原版負對照）"

Write-Host "[9zm/10] Bandit Raid 劇情無限迴圈（W70）：原版與手術後的真 randomizeDeadSurvivor 迴圈（世界與亂數換替身），1–49 間房逐筆相同；50–100 間房原版停不下來（負對照）、on 照 45 間房跑完、off 跟原版一樣..."
java -Xverify:all -cp "$R\work\out;$ASM_CP" BanditRaidLoopGuardTest "$R\dist\java" "$TJ" on
Assert-Ok "BanditRaidLoopGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.banditRaidLoopGuard=off" -cp "$R\work\out;$ASM_CP" BanditRaidLoopGuardTest "$R\dist\java" "$TJ" off
Assert-Ok "BanditRaidLoopGuardTest（off，kill switch 回原版）"

Write-Host "[9zn/10] 雞舍內動物產蛋不搜尋畜牧區雞舍（W72）：dist 內手術後的 AnimalData.checkEggs 與 jar 原版 23040 種情境逐筆比對（真畜牧區相連搜尋、雞舍型別比對，只把交配季 SandboxOptions 換成替身），on 只差在雞舍內、原版搜尋自己丟例外那類，雞舍內搜尋只剩每 256 次一次抽樣；observe／off 逐筆相同、搜尋次數相同；改到雞舍外那半邊的 mutant 全抓到，只改雞舍內那半邊的 mutant 與原版相同..."
# 三個模式各跑一次：測試自驗 argv 與實際 MODE 相符，property 名稱打錯會炸在測試裡。
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.HutchEggRegionTest "$TJ" "$R\dist\java" on
Assert-Ok "HutchEggRegionTest（on，出貨組態）"
java -Xverify:all "-Dmdc.hutchEggRegion=2" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.HutchEggRegionTest "$TJ" "$R\dist\java" observe
Assert-Ok "HutchEggRegionTest（observe，只計數照原版）"
java -Xverify:all "-Dmdc.hutchEggRegion=0" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.HutchEggRegionTest "$TJ" "$R\dist\java" off
Assert-Ok "HutchEggRegionTest（off，kill switch 回原版）"

Write-Host "[9zo/10] IsoObject 每幀更新閘（W73）：真 IsoThumpable.update 與閘門逐欄位差分（伺服器／客戶端 × lifeLeft 含 NaN、±Inf、-0、-1 × 格子狀態 × 子類別）、燈的原版負對照、mutant、真 ProcessIsoObject（removeAll、心跳欄位、非主執行緒寫入）、on 抽樣比對與停用、off 不計數；第二刀活躍子清單 off／observe／on 與原版迴圈逐輪比對 update 序列與清單、兩項已知差別、漏一件／多一件偵測與停用..."
# observe＝出貨組態（照原版逐件 update、只量）；on＝跳過伺服器上 lifeLeft 不是 > -1 的 IsoThumpable；off＝純委派；
# 未知值落回 observe。測試自驗 argv 與實際 MODE 相符，property 拼錯不得假綠。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest observe
Assert-Ok "IsoObjectUpdateGateTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.isoObjectGate=on" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest on
Assert-Ok "IsoObjectUpdateGateTest（on，跳過伺服器空操作 IsoThumpable）"
java -Xverify:all "-Dmdc.isoObjectGate=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest off
Assert-Ok "IsoObjectUpdateGateTest（0，純委派）"
java -Xverify:all "-Dmdc.isoObjectGate=bogus" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest unknown
Assert-Ok "IsoObjectUpdateGateTest（未知值落回 observe）"
# 第二刀活躍子清單（-Dmdc.isoObjectActiveList，只在 isoObjectGate=on 時動作）：observe＝出貨預設（每輪完整輪、只比對）；
# on＝平常只走子清單；0＝不動作。三種都跑真 IsoCell 對原版迴圈模擬的 1300 輪腳本。
java -Xverify:all "-Dmdc.isoObjectGate=on" "-Dmdc.isoObjectActiveList=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest al-off
Assert-Ok "IsoObjectUpdateGateTest（第二刀 0，不動作）"
java -Xverify:all "-Dmdc.isoObjectGate=on" "-Dmdc.isoObjectActiveList=2" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest al-observe
Assert-Ok "IsoObjectUpdateGateTest（第二刀 observe，出貨預設只比對）"
java -Xverify:all "-Dmdc.isoObjectGate=on" "-Dmdc.isoObjectActiveList=1" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectUpdateGateTest al-on
Assert-Ok "IsoObjectUpdateGateTest（第二刀 on，只走子清單）"

Write-Host "[9zp/10] 尋路執行緒觀測（W74）：真 updateThread／findPath／PathRequestTask.execute（native 換成原樣上拋的 UnsatisfiedLinkError），任務照原順序執行、請求進同一佇列、回傳值與參數同一物件、例外原樣上拋、off 零計數、慢搜尋取樣前 N 名，並量每次 findPath 的探針成本..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindProbeTest on
Assert-Ok "MdcPathfindProbeTest（on，出貨組態）"
java -Xverify:all "-Dmdc.pathfindProbe=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindProbeTest off
Assert-Ok "MdcPathfindProbeTest（off，只委派零計數）"
java -Xverify:all "-Dmdc.pathfindSlowTop=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindProbeTest on
Assert-Ok "MdcPathfindProbeTest（on，慢搜尋取樣 off 零筆）"

Write-Host "[9zq/10] 非主執行緒的每幀更新清單移除排回主執行緒（W75）：真 ProcessIsoObject／addToProcessIsoObject／addToProcessIsoObjectRemove（集合換成記錄執行緒的 HashSet），背景呼叫排隊、下一輪頭部生效、背景移除→加回被取消、主執行緒與 mainThread=null 照原版、原版負對照（背景執行緒直接讀寫 Set）、三個 mutant..."
# on＝出貨組態；off＝純委派（原版負對照）；on＋W73 off 驗證與 isoObjectGate 無關。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectRemoveDeferTest on
Assert-Ok "IsoObjectRemoveDeferTest（on，出貨組態）"
java -Xverify:all "-Dmdc.isoObjectRemoveDefer=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectRemoveDeferTest off
Assert-Ok "IsoObjectRemoveDeferTest（off，原版負對照）"
java -Xverify:all "-Dmdc.isoObjectGate=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectRemoveDeferTest on
Assert-Ok "IsoObjectRemoveDeferTest（on，W73 off 時照樣運作）"

Write-Host "[9zr/10] 非主執行緒的每幀更新清單加入排回主執行緒（W75-2）：真 IsoButcherHook(IsoCell) 建構子＋真 IsoCell，背景加入下一輪生效並被更新、背景先加後移不在清單、背景移除後主執行緒加入、背景加入後主執行緒移除（取消待加入）、主執行緒與 mainThread=null 照原版、原版負對照、三個 mutant..."
# on＝出貨組態；off＝isoObjectAddDefer 純委派（原版負對照）；on-removeoff＝W75 off 時這刀照常。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectAddDeferTest on
Assert-Ok "IsoObjectAddDeferTest（on，出貨組態）"
java -Xverify:all "-Dmdc.isoObjectAddDefer=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectAddDeferTest off
Assert-Ok "IsoObjectAddDeferTest（off，原版負對照）"
java -Xverify:all "-Dmdc.isoObjectRemoveDefer=0" "-Dmdc.isoObjectGate=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.IsoObjectAddDeferTest on-removeoff
Assert-Ok "IsoObjectAddDeferTest（on，W75 與 W73 off 時照常）"

Write-Host "[9zs/10] 建造請求類別白名單（W76）與距離（W77）：真 BuildAction.parse＋真 wire，原版建造類別（含二層 derive）、雙門原點、8 格邊界、樓層差 1（含玩家 z 帶小數）、管理員遠距照常建造；ISBuildIsoEntity 多格物件原點超過 8 格但最近占用格在 8 格內（11／14 格、四面、照 getFace 轉向、擋路空格、邊界）照常建造；非建造全域、ISBuildingObject 本身、metatable 循環、不存在的 Type、9 格、樓層差 2、封包 z 帶負小數（取整或向零截斷那層超過 1.5）、NaN、最近占用格 8.5 格（含小數原點取整）、占用格在另一軸、不擋路空格、nSprite 不是 1–4 的 Double、子類或舊式建造帶同參數、取 face 或逐格例外（記 anomalies、不 fail-open、footprint=error）不呼叫建構子並記 log（footprint=），原版 processServer 回 Reject；拒絕行帶建造物（wire 還原的 ObjectInfo）與 sprite（清洗、64 字截斷）；兩個開關各自 off 為原版負對照..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.MdcBuildActionGuardTest both
Assert-Ok "MdcBuildActionGuardTest（兩個開關都開，出貨組態）"
java -Xverify:all "-Dmdc.buildTypeCheck=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.MdcBuildActionGuardTest type-off
Assert-Ok "MdcBuildActionGuardTest（buildTypeCheck=off，W76 原版負對照）"
java -Xverify:all "-Dmdc.buildRangeCheck=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.MdcBuildActionGuardTest range-off
Assert-Ok "MdcBuildActionGuardTest（buildRangeCheck=off，W77 原版負對照）"

Write-Host "[9zt/10] UpdateItemSprite 伺服器端驗證（W79）：真 receiveUpdateItemSprite＋真 wire。距離：玩家身旁、20 格邊界、樓層差 1、同機多人任一位在範圍內照原版取格子；21 格、遠處、樓層差 2、都不在範圍內、連線沒有玩家不取格子並記 log。內容（原版 addBrokenTiles／addFenceTiles 餵小表）：圍籬表內轉換（含轉角拆分後的下一包、smashFence 設回第 0 階）放行並轉發一次、轉發內容是伺服器的結果，任意換圖、跨圍籬、沒有主圖、id 查不到、空名、數量不符、判斷出錯拒絕且不轉發，多出的附加圖剔除；封包不在緩衝區開頭、標頭讀不完時不留讀取器；observe 只記、checkoff 只剩距離、off 原版負對照；logthrow：日誌拋例外時判定照做、Error 照常外拋..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.SpriteUpdateGuardTest on
Assert-Ok "SpriteUpdateGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.spriteUpdateCheck=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.SpriteUpdateGuardTest observe
Assert-Ok "SpriteUpdateGuardTest（spriteUpdateCheck=observe）"
java -Xverify:all "-Dmdc.spriteUpdateCheck=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.SpriteUpdateGuardTest checkoff
Assert-Ok "SpriteUpdateGuardTest（spriteUpdateCheck=off，只剩距離）"
java -Xverify:all "-Dmdc.spriteUpdateRange=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.SpriteUpdateGuardTest off
Assert-Ok "SpriteUpdateGuardTest（spriteUpdateRange=off，原版負對照）"
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.SpriteUpdateGuardTest logthrow
Assert-Ok "SpriteUpdateGuardTest（logthrow on，日誌拋例外時判定照做、Error 照常外拋）"

Write-Host "[9zu/10] 回收的殭屍物件清掉上一輪的網路擁有者（W80）：真 reuseZombie＋helper 對照 jar 內原版（resetForReuse 換同形替身），帶擁有者進池 on 清成 null、原版與 off 照舊，原方法在清之前呼叫、例外原樣上拋、已在池裡照原版早退，心跳帶抑噪 #5 計數..."
# on＝出貨組態；off＝不清擁有者（原版負對照，計數照常）。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.ZombieReuseOwnerTest "$TJ" "$R\dist\java" on
Assert-Ok "ZombieReuseOwnerTest（on，出貨組態）"
java -Xverify:all "-Dmdc.zombieReuseOwner=off" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.ZombieReuseOwnerTest "$TJ" "$R\dist\java" off
Assert-Ok "ZombieReuseOwnerTest（off，原版負對照）"

Write-Host "[9zv/10] 尋路世界變動批次化閘門（W81）：真 updateThread（native update 照 W74 換成原樣上拋的 UnsatisfiedLinkError），開服第一輪開、關閉時世界任務留在佇列而請求照常、開閘一輪套完超過 10 個 chunk 且 FIFO、開閉邊界、execute 例外同原版、T=0 與原版逐輪相同（含 10 個上限）、W74 計數與 rb／nr、心跳欄位與 refail、staleMsMax 不含閒置且穩定狀態約 T、chunk 移除後又載入的 reload10／reload60、自適應計時（開閘輪結束才起算、hold=max(T, min(上限, 2×開閘輪耗時))、不連續開閘、預設上限 10T 封頂、上限低於 T 等於 T、hold-off 不封頂）與 fixed 負對照、holdMsMax、三個 mutant..."
# gate-on＝出貨組態（T=1000、探針 on、adaptive、上限 10000 ms）；gate-off＝T=0 原版負對照；probe-off＝探針 off 時閘門照常；adaptive-off＝v1 計時負對照；hold-off＝不封頂（＝v2）。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindGateTest gate-on
Assert-Ok "MdcPathfindGateTest（T=1000＋探針 on，出貨組態）"
java -Xverify:all "-Dmdc.pathfindGateMs=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindGateTest gate-off
Assert-Ok "MdcPathfindGateTest（T=0＋探針 on，原版負對照）"
java -Xverify:all "-Dmdc.pathfindProbe=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindGateTest probe-off
Assert-Ok "MdcPathfindGateTest（T=1000＋探針 off）"
java -Xverify:all "-Dmdc.pathfindGateAdaptive=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindGateTest adaptive-off
Assert-Ok "MdcPathfindGateTest（T=1000＋adaptive off，v1 計時負對照）"
java -Xverify:all "-Dmdc.pathfindGateHoldMaxMs=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.pathfind.nativeCode.MdcPathfindGateTest hold-off
Assert-Ok "MdcPathfindGateTest（T=1000＋關閘上限 off，v2 不封頂）"

# W82（LightSettingsGuardTest）已於 42.23.0-RC2 退役（官方已修）

Write-Host "[9zx/10] 伺服器端玩家 LOS 過濾迭代器（W83）：同一批世界先跑 jar 原版 updateLOS 寫 trace，再跑 dist 手術後的 observe／on／off 逐行比對（例外、TestZombieSpotPlayer／spotted 序列、spottedList／lastSpotted、viewer／stats／每個物件的全部基本型別欄位）；視窗邊界 ±1 格與 z 邊界、自己、physics、車輛、沒有格子、grapple-only、玩家、動物、survivor、睡著、PlayerData 重複（互斥視窗、第一筆不是 BusyInMain）／缺少、status 不是 BusyInMain、迴圈中改清單（含最後一個元素）、null 與非 IsoMovingObject 元素、非主執行緒；私有亂數各 1/64 抽比對與原版計時（固定種子下的精確次數、原版計時不呼叫 isCouldSee、observe 其餘呼叫回原版迭代器本身）；violation：迴圈中位置漂移由比對抓到後本次啟動停用；phase50／phase64：固定順序輪流時非 0 位置的玩家漂移也會被抓到；刀 3 網格 grid-off／grid-observe／grid-on（on 本身就是預設 grid observe）：同一批 trace 比對之外，交出的序列逐件等於刀 1、移動 ≤ MARGIN、清單增減與換幀重建、沒格子後拿到格子、自己在網格外，移動超過 MARGIN 時 on 由比對抓到後停用、observe 只計數..."
# 全部帶 -XX:hashCode=2（identity hash 固定，兩個 JVM 的 HashSet 迭代順序相同才能逐行比對）與 -XX:-OmitStackTraceInFastThrow（熱路徑 NPE 保留訊息）。
# vanilla＝classpath 不含 dist（jar 原版負對照）。手術後的 JVM 都帶 -Dmdc.playerLosFilter.seed（只給測試重現抽樣，正式服不設）。
$plfTrace = "$R\work\player-los-vanilla.txt"
$plfHash = @("-XX:+UnlockExperimentalVMOptions", "-XX:hashCode=2", "-XX:-OmitStackTraceInFastThrow")
$plfSeed = "-Dmdc.playerLosFilter.seed=83"
java -Xverify:all @plfHash -cp "$R\work\out;$TJ" zombie.mdc.PlayerLosFilterTest vanilla $plfTrace
Assert-Ok "PlayerLosFilterTest（vanilla，jar 原版寫 trace）"
java -Xverify:all @plfHash $plfSeed -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest observe $plfTrace
Assert-Ok "PlayerLosFilterTest（observe，出貨組態）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=on" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest on $plfTrace
Assert-Ok "PlayerLosFilterTest（on，過濾）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest off $plfTrace
Assert-Ok "PlayerLosFilterTest（off，kill switch）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=1" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest violation $plfTrace
Assert-Ok "PlayerLosFilterTest（violation，比對發現不一致即停用）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=on" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest phase50 $plfTrace
Assert-Ok "PlayerLosFilterTest（phase50，50 人輪流不鎖相）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=on" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest phase64 $plfTrace
Assert-Ok "PlayerLosFilterTest（phase64，64 人輪流不鎖相）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=on" "-Dmdc.playerLosGrid=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest grid-off $plfTrace
Assert-Ok "PlayerLosFilterTest（grid-off，刀 3 網格 kill switch）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=on" "-Dmdc.playerLosGrid=observe" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest grid-observe $plfTrace
Assert-Ok "PlayerLosFilterTest（grid-observe，刀 3 網格只比對計數）"
java -Xverify:all @plfHash $plfSeed "-Dmdc.playerLosFilter=on" "-Dmdc.playerLosGrid=on" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.PlayerLosFilterTest grid-on $plfTrace
Assert-Ok "PlayerLosFilterTest（grid-on，刀 3 網格過濾）"

Write-Host "[9zy/10] 只把動物附近的載具送進 native 尋路（W85）：替身 native（只記 addVehicle／removeVehicle／findPath、沒有 JNI）跑同一串呼叫——啟動迴圈、第一次更新補送、遲滯（進入 8／離開 12 chunk、1 秒限頻）、沒送過與送過的重新加入、移除沒送過的車、CheckSwap 的 remove→add→add、經真探針 findPath 的非動物請求（findPath 前就記下）、背景 add 與背景移除送過的車；observe／off 與原版 18 筆逐筆相同（探針 off 順序相同、背景呼叫改在主執行緒送），observe 的 vehNative 鏡像（含背景）與 M2 beat 欄位等於暴力列舉，off 零計數零 log；on 只送範圍內、回原版補送延後的車各一次；on 的背景呼叫一律排隊由主執行緒決定（背景重新加入延後的車之後回原版不重複 add、背景移除送過的車由主執行緒送、回原版補送途中背景 remove＋add 不重複 add）；排空途中例外不重入、照順序送；helper 例外回原版；參數解析..."
$pvsCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all "-Dmdc.pathfindVehicleScopeR=abc" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest observe
Assert-Ok "MdcPathfindVehicleScopeTest（observe，出貨組態；半徑亂碼落回 64）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=off" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest off
Assert-Ok "MdcPathfindVehicleScopeTest（off，kill switch 與原版逐筆相同）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=on" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest on
Assert-Ok "MdcPathfindVehicleScopeTest（on，範圍＋遲滯＋探針回原版）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=1" "-Dmdc.pathfindProbe=off" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest on-probeoff
Assert-Ok "MdcPathfindVehicleScopeTest（on＋探針 off，從頭回原版）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=on" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest on-throw
Assert-Ok "MdcPathfindVehicleScopeTest（on，helper 例外回原版）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=on" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest on-thread
Assert-Ok "MdcPathfindVehicleScopeTest（on-thread，背景呼叫排隊由主執行緒決定）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=on" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest on-race
Assert-Ok "MdcPathfindVehicleScopeTest（on-race，回原版補送途中背景 remove＋add 不重複 add）"
java -Xverify:all "-Dmdc.pathfindVehicleScope=on" -cp $pvsCp zombie.pathfind.nativeCode.MdcPathfindVehicleScopeTest on-reenter
Assert-Ok "MdcPathfindVehicleScopeTest（on-reenter，排空途中例外不重入、照順序送）"

Write-Host "[9zz/10] 世界地圖可見性索引（W86）：真 SafeHouse／Faction 邊界資料逐對等於原版（含 null、大小寫、重複、空名單、第二個 word、同名兩派系第一個贏、成員先於後面派系的 owner），經手術後 GameServer 私有方法進 helper；owner／成員 null、非字串成員、factions 被換掉、輪外、其他執行緒回原版（例外類別相同）；round() 包住原版、例外照丟；跨輪 71→63→1→65→71 塊（換塊、words 變動、順序打亂）每輪逐對等於原版；原版負對照：輪內改名單，on 抽樣 256 次內抓到並永久停用、observe 第一次抓到，停用後心跳照常帶 disabled=true；off 純委派零計數零 log..."
$wmviCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $wmviCp zombie.mdc.WorldMapVisibilityIndexTest observe
Assert-Ok "WorldMapVisibilityIndexTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.worldMapVisibilityIndex=on" -cp $wmviCp zombie.mdc.WorldMapVisibilityIndexTest on
Assert-Ok "WorldMapVisibilityIndexTest（on，查表＋抽樣比對）"
java -Xverify:all "-Dmdc.worldMapVisibilityIndex=off" -cp $wmviCp zombie.mdc.WorldMapVisibilityIndexTest off
Assert-Ok "WorldMapVisibilityIndexTest（off，kill switch 純委派）"

Write-Host "[9zza/10] Map= 列了不存在的地圖資料夾（W87）：工作目錄建 Alpha／Bravo／Zulu 三張地圖、跑真 ZomboidFileSystem.init 與真 IsoMetaGrid.CreateStep1（Zulu 沒有 map.info，載入時停在建世界之前），事故清單 Alpha;缺;Bravo;Zulu：on 伺服器與客戶端 priority 都是 0,1,2、Bravo 自己的 cell 不被真 higherPriority300x300CellExists 略過、重疊 cell 照原版讓 Alpha 優先、真 writeGameMap 送出的清單沒有缺的那項、一行警告；off 與 jar 原版兩邊 0,2,3、Bravo 被略過（負對照）；都在不動；只剩一項送出帶分號的清單；全部不存在照原版..."
# on＝出貨組態；off＝kill switch；vanilla＝classpath 不含 dist（jar 原版）。測試自驗 argv、開關與 IsoMetaGrid 來源。
# 工作目錄必須是空的 map-folder-test：ZomboidFileSystem.init 從工作目錄的 media/ 建檔案表，測試在那裡建地圖。
$mfgCp = "$R\work\out;$R\dist\java;$TJ"
foreach ($mfg in @(@('on', @(), $mfgCp), @('off', @('-Dmdc.mapFolderGuard=off'), $mfgCp),
        @('vanilla', @(), "$R\work\out;$TJ"))) {
    $mfgDir = "$R\work\map-folder-test"
    Remove-Item -Recurse -Force $mfgDir -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $mfgDir | Out-Null
    Push-Location $mfgDir
    try {
        java -Xverify:all -XX:-OmitStackTraceInFastThrow @($mfg[1]) -cp $mfg[2] zombie.mdc.MapFolderGuardTest $mfg[0]
        Assert-Ok "MapFolderGuardTest（$($mfg[0])）"
    } finally {
        Pop-Location
    }
}

Write-Host "[9zzb/10] PVP=false 時玩家死亡不歸給玩家（W88）：手術後與 jar 原版的真 DoDeath 各自搬成 static 方法、外部效果換替身，死者（玩家／動物／殭屍）×攻擊者（玩家／動物／殭屍／null）×PVP 逐格比，on 只在 PVP=false、死者是玩家、攻擊者是 IsoPlayer 時改走 non pvp（user.txt died、聊天 is dead.、不 logKill），其餘與原版逐筆相同；off 全部同原版..."
# on＝出貨組態；off＝kill switch（原版負對照）。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.PveDeathLogTest "$TJ" "$R\dist\java" on
Assert-Ok "PveDeathLogTest（on，出貨組態）"
java -Xverify:all "-Dmdc.pveDeathLog=off" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.PveDeathLogTest "$TJ" "$R\dist\java" off
Assert-Ok "PveDeathLogTest（off，原版負對照）"

Write-Host "[9zzc/10] 閒置車降頻（W89）：真 MovingObjectUpdateScheduler.startFrame（dist 手術後與 jar 原版），閒置條件 20 項（含收音機開著）逐項翻轉的真值表；observe 每台車每幀都 add、會跳次數＝每 N 幀 N−1 次、16 個輪次只記 1 個輪次、只改位置算 posDiff、位置與狀態都改算 stateDiff、心跳（vehicles／orphanTow／posTop）；on N=8 與 N=4 每 N 幀閒置車恰好 1 次、活動車每幀，第一次稽核狀態也變了不停用、第二次只改位置就停用、停用後照原版且心跳照印 disabled=true；on-wake N=8 與 N=4：收音機打開最多 N−1 幀內改成每幀、關掉重新暖機，同 id 換車重新暖機，暖機看放行幀累加的物理秒（牆鐘 60 秒、卡頓、不在 scheduler 都不提早降頻，4.99 仍每幀、不閒置一幀歸 0、滿 5 只在輪次），真 VehiclePedestrianContactTracking 差分：只在放行幀推進與每幀推進同一幀清掉接觸、第一次被跳過在那之後；helper 例外照原版 add 並停用；off 原樣轉呼叫；原版負對照每台車每幀都 add..."
# observe＝出貨組態；on／on N=4／on-wake（收音機與暖機）／on-throw；off＝kill switch；vanilla＝classpath 不含 dist（jar 原版）。測試自驗 argv、模式、N 與 scheduler 來源。
$ivtCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest observe 8
Assert-Ok "IdleVehicleThrottleTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.idleVehicleThrottle=on" -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest on 8
Assert-Ok "IdleVehicleThrottleTest（on，N=8）"
java -Xverify:all "-Dmdc.idleVehicleThrottle=1" "-Dmdc.idleVehicleThrottleN=4" -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest on 4
Assert-Ok "IdleVehicleThrottleTest（on，N=4）"
java -Xverify:all "-Dmdc.idleVehicleThrottle=on" -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest on-wake 8
Assert-Ok "IdleVehicleThrottleTest（on，收音機與暖機，N=8）"
java -Xverify:all "-Dmdc.idleVehicleThrottle=on" "-Dmdc.idleVehicleThrottleN=4" -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest on-wake 4
Assert-Ok "IdleVehicleThrottleTest（on，收音機與暖機，N=4）"
java -Xverify:all "-Dmdc.idleVehicleThrottle=on" -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest on-throw 8
Assert-Ok "IdleVehicleThrottleTest（on，helper 例外回原版）"
java -Xverify:all "-Dmdc.idleVehicleThrottle=off" -cp $ivtCp zombie.mdc.IdleVehicleThrottleTest off 8
Assert-Ok "IdleVehicleThrottleTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.IdleVehicleThrottleTest vanilla 8
Assert-Ok "IdleVehicleThrottleTest（vanilla，jar 原版負對照）"

# W90（MdcVehicleSoundPrefilterTest）已於 42.23.0-RC2 退役（官方已修）

Write-Host "[9zze/10] checkIsNearVehicle 只在潛行時跑（W91）：真 checkIsNearVehicle 八種組合（潛行 × 3.5 格內有車 × 呼叫前 nearWallCrouching）呼叫後的玩家狀態等於原版；潛行照原版、不潛行 on 跳過；原版加了副作用的替身 observe 第一次、on 抽查時抓到並停用，停用後照原版、心跳照印；off 每次呼叫原版；原版負對照（jar：潛行而且車在 3.5 格內才寫）..."
$nvsCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $nvsCp zombie.mdc.NearVehicleSneakGateTest observe
Assert-Ok "NearVehicleSneakGateTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.nearVehicleSneakGate=on" -cp $nvsCp zombie.mdc.NearVehicleSneakGateTest on
Assert-Ok "NearVehicleSneakGateTest（on，不潛行時跳過）"
java -Xverify:all "-Dmdc.nearVehicleSneakGate=off" -cp $nvsCp zombie.mdc.NearVehicleSneakGateTest off
Assert-Ok "NearVehicleSneakGateTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.NearVehicleSneakGateTest vanilla
Assert-Ok "NearVehicleSneakGateTest（vanilla，jar 原版負對照）"

Write-Host "[9zzf/10] 動物循環音迴圈在伺服器整段跳過（W92）：真 IsoCell.ProcessObjects（dist 手術後與 jar 原版），5 隻動物（1 隻在鉤子上）＋1 台車 × 512 幀：observe／off 每幀對 4 隻各一次、on 0 次並照原版跑 updateZombieVocals，observe 每 64 幀量一次迴圈；第 256、512 幀稽核 anomalies 0；emitter 不是 Dummy、runloop eventInstance 非 0、SoundManager.instance 不是 SoundManager 三種違反前提：observe 記 anomalies、on 第一次就停用並回到原版迴圈，心跳照印；日誌鏈拋例外（首次生效、心跳、停用）時 ProcessObjects 照常跑完、停用那幀就回原版 iterator（on 前提不成立、observe helper 自己拋例外），日誌改拋 OutOfMemoryError 時照常外拋；原版負對照（jar：每幀都跑整段迴圈）..."
$alsCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $alsCp zombie.mdc.AnimalLoopSoundGateTest observe
Assert-Ok "AnimalLoopSoundGateTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.animalLoopSoundGate=on" -cp $alsCp zombie.mdc.AnimalLoopSoundGateTest on
Assert-Ok "AnimalLoopSoundGateTest（on，跳過迴圈）"
java -Xverify:all "-Dmdc.animalLoopSoundGate=off" -cp $alsCp zombie.mdc.AnimalLoopSoundGateTest off
Assert-Ok "AnimalLoopSoundGateTest（off，kill switch）"
java -Xverify:all "-Dmdc.animalLoopSoundGate=on" -cp $alsCp zombie.mdc.AnimalLoopSoundGateTest logthrow
Assert-Ok "AnimalLoopSoundGateTest（logthrow on，日誌拋例外＋前提不成立停用）"
java -Xverify:all -cp $alsCp zombie.mdc.AnimalLoopSoundGateTest logthrow
Assert-Ok "AnimalLoopSoundGateTest（logthrow observe，日誌拋例外＋helper 例外停用）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.AnimalLoopSoundGateTest vanilla
Assert-Ok "AnimalLoopSoundGateTest（vanilla，jar 原版負對照）"

Write-Host "[9zzg/10] W13 每條連線的常數提到迴圈外（W93）：60 種情境（grid 0／12–20 × 步行／載具／沒有玩家 × coop）各 400 個隨機動物，beginConnection 過的連線與每對重算的判定逐筆相同、rejected／passthrough／suppressed 增量相同；on 每輪都用快取、observe 每 17 次 begin 抽一輪比對（60 輪抽 3 輪、沒抽到的輪不比對，同一條連線抽到的輪後接沒抽到的輪內上車也不比對）、off 不動；換連線時快取跟著 begin；begin 後同一輪內上車：observe 抽到的輪第一對記 mismatch、on 抽查抓到並停用、下一輪 begin 後快取更新..."
$arhCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $arhCp zombie.mdc.AnimalRelevancyHoistTest observe
Assert-Ok "AnimalRelevancyHoistTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.animalRelevancyHoist=on" -cp $arhCp zombie.mdc.AnimalRelevancyHoistTest on
Assert-Ok "AnimalRelevancyHoistTest（on，用快取）"
java -Xverify:all "-Dmdc.animalRelevancyHoist=off" -cp $arhCp zombie.mdc.AnimalRelevancyHoistTest off
Assert-Ok "AnimalRelevancyHoistTest（off，kill switch：每對重算）"

Write-Host "[9zzh/10] 伺服器跳過動物的 setBodyPartsLastState（W94，42.23 縮成只跳動物）：真 BodyDamage.setBodyPartsLastState（3 個部位），observe／off 照原版抄、on 在伺服器只有動物不抄、玩家與客戶端照抄，玩家／動物分開計數、observe 每 64 次量一次，心跳；日誌鏈拋例外（首次生效、心跳）那次照原版抄寫、拋 OutOfMemoryError 時照常外拋；原版負對照（jar：原版會抄）..."
$blsCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $blsCp zombie.mdc.BodyLastStateGateTest observe
Assert-Ok "BodyLastStateGateTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.bodyLastStateSkip=on" -cp $blsCp zombie.mdc.BodyLastStateGateTest on
Assert-Ok "BodyLastStateGateTest（on，伺服器只跳過動物）"
java -Xverify:all "-Dmdc.bodyLastStateSkip=off" -cp $blsCp zombie.mdc.BodyLastStateGateTest off
Assert-Ok "BodyLastStateGateTest（off，kill switch）"
java -Xverify:all -cp $blsCp zombie.mdc.BodyLastStateGateTest logthrow
Assert-Ok "BodyLastStateGateTest（logthrow observe，日誌拋例外照原版抄寫）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.BodyLastStateGateTest vanilla
Assert-Ok "BodyLastStateGateTest（vanilla，jar 原版負對照）"

Write-Host "[9zzi/10] 動物與液體容器純觀測（W95）：a0 照原版呼叫 updateVirtualAnimals、loadedCells 掃描（cell／chunk／idle／moving／足跡）；F1 回原版同一個陣列、抽樣數 rainCatcher > 0 與其中汽油容器、降水幀數；sim 只在主執行緒每 16 幀數一幀（沒人收得到而且閒置的比例、懷孕壓力 > 80），sim 例外不計入 animals 並記例外類別訊息；日誌鏈拋例外（首次生效、心跳、anomaly）時 a0／F1 照原版完成、拋 OutOfMemoryError 時照常外拋；off 原樣轉呼叫不計數..."
$apCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $apCp zombie.characters.animals.MdcAnimalProbesTest observe
Assert-Ok "MdcAnimalProbesTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.animalProbes=off" -cp $apCp zombie.characters.animals.MdcAnimalProbesTest off
Assert-Ok "MdcAnimalProbesTest（off，kill switch）"
java -Xverify:all -cp $apCp zombie.characters.animals.MdcAnimalProbesTest logthrow
Assert-Ok "MdcAnimalProbesTest（logthrow observe，日誌拋例外照原版完成）"

Write-Host "[9zzj/10] 步行瞬移觀測與踢人（W96）：真 PlayerPacket.resetMovable 與 AntiCheatSpeed.validate（dist 手術後與 jar 原版）＋配置的玩家、連線與真 SpeedChecker，每一包與直接呼叫原版 set 的雙胞胎比位置、是否在車上與速度；登入後基準點、寬限期只豁免第一次達門檻的跳動（含看連線的登入時間）、下車那一次（車輛上限內才豁免）、伺服器傳送後、進出 (0,0) 不重開寬限期也照判、送出的連線有權限只計數、20 格／秒以下不記、別條連線送的封包記 foreign 而且不當被冒用者的起點、沒經過 begin 不判；正式服 7 個帳號的回歸（Player-O 6174.87／591.90 would-kick、149.71 below，Player-P、Player-Q、Player-R 74 s exempt(grace)，Player-R 199／613 s、10-04 來回、Player-S would-kick，Player-U 上線那一秒不記）；判斷順序表（Player-T 被車撞 exempt(hitVehicle)）、寬限期與踢人處置函式；kick 對沒完全連上的連線記 would-kick(notConnected) 不踢；off 不記不建帳..."
$twCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $twCp zombie.mdc.TeleportWatchTest observe
Assert-Ok "TeleportWatchTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.teleportWatch=kick" -cp $twCp zombie.mdc.TeleportWatchTest kick
Assert-Ok "TeleportWatchTest（kick）"
java -Xverify:all "-Dmdc.teleportWatch=off" -cp $twCp zombie.mdc.TeleportWatchTest off
Assert-Ok "TeleportWatchTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.TeleportWatchTest vanilla
Assert-Ok "TeleportWatchTest（vanilla，jar 原版負對照）"

Write-Host "[9zzk/10] Steam 模式也擋 bannedip（W97）：真 SQLite（原版 DDL）判斷表（Steam 模式 × 位址 × 連線型別）、有理由／理由 NULL／沒有這一列、查詢失敗放行；封鎖結果與原版非 Steam 模式 authClient 逐欄相同、原版 Steam 模式不查（負對照）；找連線要 SteamID 與位址都相同..."
$sibCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $sibCp zombie.network.MdcSteamIpBanTest on
Assert-Ok "MdcSteamIpBanTest（on，出貨組態）"
java -Xverify:all "-Dmdc.steamIpBan=off" -cp $sibCp zombie.network.MdcSteamIpBanTest off
Assert-Ok "MdcSteamIpBanTest（off，kill switch）"

Write-Host "[9zzl/10] 沒人開的車被客戶端搬動的觀測與擋兩種授權申請（W99）：改道點原樣呼叫原版 setClientForce、沒經過 begin 或對不上車只計 anomalies；搬 20 格記 moving 與 moved kind=unseated；經真 VehicleCollidePacket.processServer（W46 helper 轉來、authorizationServerCollide 改道）的申請明細記一行（每個帳號 5 秒一行）、搬動的 grant= 記授權來源；enforce：申請指名的玩家不屬於送出的連線（含查不到、不指名）不交授權、送出連線的既有快取失效，歸還指名非駕駛（含查不到）當成不指名的歸還（車與夥伴收回伺服器），兩項檢查以外的申請與歸還（含別條連線歸還、指名真正的駕駛）照原版，判定拋例外照原版；observe 與 off 照原版處理（負對照）；pushed 只算開的車在旁邊；拖車只計數；分段搬累計起點（vid 換車、拖走不延續）；拖車夥伴；歸還讓舊申請作廢；帳號清洗；每帳號每類額度；日誌拋例外照擋、Error 照常外拋"
$uvwCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $uvwCp zombie.network.packets.vehicle.MdcUnseatedVehicleWatchTest enforce
Assert-Ok "MdcUnseatedVehicleWatchTest（enforce，出貨組態）"
java -Xverify:all "-Dmdc.unseatedVehicleWatch=observe" -cp $uvwCp zombie.network.packets.vehicle.MdcUnseatedVehicleWatchTest observe
Assert-Ok "MdcUnseatedVehicleWatchTest（observe，只記不擋）"
java -Xverify:all "-Dmdc.unseatedVehicleWatch=off" -cp $uvwCp zombie.network.packets.vehicle.MdcUnseatedVehicleWatchTest off
Assert-Ok "MdcUnseatedVehicleWatchTest（off，kill switch）"
java -Xverify:all -cp $uvwCp zombie.network.packets.vehicle.MdcUnseatedVehicleWatchTest logthrow
Assert-Ok "MdcUnseatedVehicleWatchTest（logthrow enforce，日誌拋例外照擋、Error 照常外拋）"

Write-Host "[9zzm/10] 物品資料同步驗證（W102）：真 processServer 套用封包的 modData；保留鍵被改、被拿掉、憑空加上、伺服器沒有 modData、保留鍵在 metatable 時，伺服器那份與轉發用的封包表都是伺服器的值並各記一行 log；內容相同不記、封包沒帶 modData 不動也不記；其他鍵照原版整份取代；自訂保留鍵清單；判不出物品時整份不套用、記 anomalies 與一行 dropped；off 與 jar 原版照收（負對照）；logthrow：日誌拋例外時保護照做、Error 照常外拋..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ItemModDataGuardTest on
Assert-Ok "ItemModDataGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.itemModDataKeys=Alpha, Beta" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ItemModDataGuardTest keys
Assert-Ok "ItemModDataGuardTest（keys，自訂保留鍵）"
java -Xverify:all "-Dmdc.itemModDataGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ItemModDataGuardTest off
Assert-Ok "ItemModDataGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.network.packets.ItemModDataGuardTest vanilla
Assert-Ok "ItemModDataGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.network.packets.ItemModDataGuardTest logthrow
Assert-Ok "ItemModDataGuardTest（logthrow on，日誌拋例外時保護照做、Error 照常外拋）"

# W103（WornItemGuardTest）已於 42.23.0-RC2 退役（官方已修：SyncClothingPacket.process 僅客戶端建立缺項）

Write-Host "[9zzo/10] 衣物換型種類驗證（W104）：原物腳本列的換型種類（短名、加 module、原物自己的種類）照原版；物品交易帶不在清單的種類時 on 回傳原物、不建，observe 只記、照原版建；換型動作帶不在清單的種類（含衍生類別、物品解析不到、種類不是字串、缺參數）時 on 不建構、回失敗；off 與 jar 原版照建不記（負對照）；判斷出例外時 on 擋下；種類字串進 log 前清過；logthrow：日誌拋例外時照做、Error 照常外拋..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.TransactionExtraGuardTest on
Assert-Ok "TransactionExtraGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.transactionExtraGuard=observe" "-Dmdc.transactionExtraAllow=Base.Hat:Mod.Hat_Hidden, bad,:x,Mod.Hat_Hidden:Base.Hat2" -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.TransactionExtraGuardTest observe
Assert-Ok "TransactionExtraGuardTest（observe，帶放行清單）"
java -Xverify:all "-Dmdc.transactionExtraGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.TransactionExtraGuardTest off
Assert-Ok "TransactionExtraGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.core.TransactionExtraGuardTest vanilla
Assert-Ok "TransactionExtraGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.core.TransactionExtraGuardTest logthrow
Assert-Ok "TransactionExtraGuardTest（logthrow on，日誌拋例外時照做、Error 照常外拋）"

Write-Host "[9zzp/10] 非主執行緒的 engine 登記／移除排回主執行緒（W105）＋待處理佇列單筆壞資料不卡主迴圈（W106）：真 UnregisterEntity＋真 Engine＋真 processPendingOperations；事故重現（free 做到一半時背景 obtain、主執行緒 reset）原版每次都拋 key cannot be null 且那筆留在佇列（負對照），W106 略過那筆、W105 背景碰不到池與佇列；null Add、already registered、listener 拋 RuntimeException 時後一筆照做且旗標收好，Error 照常外拋；背景呼叫排隊、主執行緒排空依 FIFO、先加後移取消、背景移除後主執行緒加回不撞、排空例外不外拋、Save 頭部只在主執行緒排空、mainThread 為 null 照原版..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcEntityEngineGuardTest on
Assert-Ok "MdcEntityEngineGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.entityEngineDefer=off" "-Dmdc.entityOpGuard=0" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcEntityEngineGuardTest off
Assert-Ok "MdcEntityEngineGuardTest（off，兩個 kill switch，原版負對照）"
java -Xverify:all "-Dmdc.entityEngineDefer=OFF" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcEntityEngineGuardTest defer-off
Assert-Ok "MdcEntityEngineGuardTest（defer-off，只有 W106）"
java -Xverify:all "-Dmdc.entityOpGuard=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.entity.MdcEntityEngineGuardTest guard-off
Assert-Ok "MdcEntityEngineGuardTest（guard-off，只有 W105）"

Write-Host "[9zzq/10] 背景載車時把拖車動物放進車廂排回主執行緒（W107）：背景呼叫只排隊、QueueLoadChunk.processMain 頭部在主執行緒依 FIFO 呼叫原版、背景呼叫排空點不排空、某筆拋例外時下一筆照做；主執行緒與 mainThread 為 null 照原版；off 背景當下執行（負對照）..."
java -Xverify:all -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.TrailerAnimalDeferTest on
Assert-Ok "TrailerAnimalDeferTest（on，出貨組態）"
java -Xverify:all "-Dmdc.trailerAnimalDefer=off" -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.TrailerAnimalDeferTest off
Assert-Ok "TrailerAnimalDeferTest（off，kill switch，原版負對照）"

Write-Host "[9zzr/10] 沒下雨時跳過集雨容器（W111）：vanilla 自驗原版前提（真 FluidContainer、乾燥幀只有髒容器重算與汽油蒸發）；jar 原版與手術後 updateSimulation 的雙胞胎（高常駐與低常駐隨機操作各 300 個容器 × 4000 幀、同幀回呼連鎖、五組定點連鎖、真 Engine 回呼換容器與加 entity）每幀每個容器逐位相同（on、observe；on＋auditEvery=1 再跑高低常駐、退避不跟著縮短、BIG 行）；S 的進出、bucket 序與位置失效重找、過半與重找過多退避、雨幀與背景退回原陣列、稽核抓繞過掛點的髒容器與 Petrol 後停用（先停用再記、同時停用只印一次、停用與重建互搶不重開記錄）、停用後第一個入口清一次並照常心跳、迴圈拋例外後的殘留；off 不掛 listener、不記錄；日誌鏈拋例外不外拋、OutOfMemoryError 照常外拋..."
$dsCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.entity.MdcFluidDrySkipTest vanilla
Assert-Ok "MdcFluidDrySkipTest（vanilla，jar 原版前提）"
java -Xverify:all -cp $dsCp zombie.entity.MdcFluidDrySkipTest observe
Assert-Ok "MdcFluidDrySkipTest（observe，出貨組態，雙胞胎）"
java -Xverify:all "-Dmdc.fluidDrySkip=on" -cp $dsCp zombie.entity.MdcFluidDrySkipTest on
Assert-Ok "MdcFluidDrySkipTest（on，雙胞胎）"
java -Xverify:all "-Dmdc.fluidDrySkip=on" "-Dmdc.fluidDrySkip.auditEvery=1" -cp $dsCp zombie.entity.MdcFluidDrySkipTest onaudit1
Assert-Ok "MdcFluidDrySkipTest（onaudit1，on＋每輪稽核，E2E 驗收組態）"
java -Xverify:all "-Dmdc.fluidDrySkip=on" "-Dmdc.fluidDrySkip.auditEvery=4" -cp $dsCp zombie.entity.MdcFluidDrySkipTest onpoint
Assert-Ok "MdcFluidDrySkipTest（onpoint，S 進出與稽核停用）"
java -Xverify:all "-Dmdc.fluidDrySkip=off" -cp $dsCp zombie.entity.MdcFluidDrySkipTest off
Assert-Ok "MdcFluidDrySkipTest（off，kill switch）"
java -Xverify:all "-Dmdc.fluidDrySkip=on" -cp $dsCp zombie.entity.MdcFluidDrySkipTest logthrow
Assert-Ok "MdcFluidDrySkipTest（logthrow，日誌拋例外不外拋、Error 外拋）"

Write-Host "[9zzs/10] 物品數值同步驗證（W112）：真 processServer／parse 改道；自己身上的物品耐久、電量、液體只收變差（電池回寫的 usedDelta 經原版換算恰好是要留的值、液體變少只調量不換成分）、修理次數一律留伺服器的，別的容器一律留伺服器的值，食物欄位、溫度、潮濕留伺服器的、轉發不帶食物段，食物名稱只收帶自訂旗標的，伺服器送出的不開心、無聊、壓力、口渴是底值，SyncItemFields 轉發的 uses 是伺服器的，EditItem 除了食物欄位與名稱照原版；差 1 只計數；W102 同包照擋；observe 只記、off 與 jar 原版照收（負對照）、W102 關掉時這刀照擋；logthrow：日誌拋例外時保護照做、Error 照常外拋..."
$isgCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $isgCp zombie.network.packets.ItemStatsGuardTest on
Assert-Ok "ItemStatsGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.itemStatsGuard=observe" -cp $isgCp zombie.network.packets.ItemStatsGuardTest observe
Assert-Ok "ItemStatsGuardTest（observe，只記不改）"
java -Xverify:all "-Dmdc.itemStatsGuard=off" -cp $isgCp zombie.network.packets.ItemStatsGuardTest off
Assert-Ok "ItemStatsGuardTest（off，kill switch；W102 照擋）"
java -Xverify:all "-Dmdc.itemModDataGuard=off" -cp $isgCp zombie.network.packets.ItemStatsGuardTest w102off
Assert-Ok "ItemStatsGuardTest（w102off，W102 關掉時這刀照擋）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.network.packets.ItemStatsGuardTest vanilla
Assert-Ok "ItemStatsGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all -cp $isgCp zombie.network.packets.ItemStatsGuardTest logthrow
Assert-Ok "ItemStatsGuardTest（logthrow on，日誌拋例外時保護照做、Error 照常外拋）"

Write-Host "[9zzt/10] 物件資料同步驗證（W113）：三個封包真的 parse 與 processServer；enforce 下保留鍵被改、少帶、多帶、巢狀一層、父鍵不見或不是表、清空路徑、資料不完整時伺服器那張表的保留鍵都是原值、其他鍵照封包，內容相同不記且放回原表物件，metatable 共用的父表不動；別人的玩家整包不套用、自己的玩家與動物只守保留鍵；判斷失敗與比對失敗整包不套用；沒套用的包不轉發；有管理選單權限的連線照原版、其他身分照守；三種 log 額度；observe（含不帶旗標的預設）只記不改；off 與 jar 原版整份照收（負對照）；追加保留鍵、寫錯的條目略過；logthrow：日誌拋例外時保護照做..."
$omCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all "-Dmdc.objectModDataGuard=enforce" -cp $omCp zombie.network.packets.ObjectModDataGuardTest enforce
Assert-Ok "ObjectModDataGuardTest（enforce）"
java -Xverify:all "-Dmdc.objectModDataGuard=observe" -cp $omCp zombie.network.packets.ObjectModDataGuardTest observe
Assert-Ok "ObjectModDataGuardTest（observe）"
java -Xverify:all -cp $omCp zombie.network.packets.ObjectModDataGuardTest observe
Assert-Ok "ObjectModDataGuardTest（不帶旗標＝observe，出貨組態）"
java -Xverify:all "-Dmdc.objectModDataGuard=off" -cp $omCp zombie.network.packets.ObjectModDataGuardTest off
Assert-Ok "ObjectModDataGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.network.packets.ObjectModDataGuardTest vanilla
Assert-Ok "ObjectModDataGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all "-Dmdc.objectModDataGuard=enforce" "-Dmdc.objectModDataExtraKeys=Alpha, nest.Beta*, whole.*, *, nest., .foo, a.b.c" -cp $omCp zombie.network.packets.ObjectModDataGuardTest extra
Assert-Ok "ObjectModDataGuardTest（extra，追加保留鍵與寫錯的條目）"
java -Xverify:all "-Dmdc.objectModDataGuard=enforce" -cp $omCp zombie.network.packets.ObjectModDataGuardTest logthrow
Assert-Ok "ObjectModDataGuardTest（logthrow enforce，日誌拋例外時保護照做）"

Write-Host "[9zzu/10] 書本已讀頁數同步驗證（W114）：真 processServer 與 setAlreadyReadPagesForCharacter 改道；送出者身上的書物品頁數只收不高於伺服器的值、別的容器一律留伺服器的；角色紀錄只收送出者自己的玩家且不高於伺服器紀錄的值（封包原值判）、別的角色不寫、沒有紀錄的不新增高值；負數留伺服器的；差 1 與只有角色被拒只計數；EditItem 的書本頁數照原版、角色紀錄同樣不收，被拒一包後不殘留；W102、W112 同包照生效；helper 例外時角色不寫、物品留伺服器的；observe 只記、off 與 jar 原版照收（負對照）、W112 或 W102 關掉時這刀照擋；logthrow：日誌拋例外時保護照做、Error 照常外拋..."
$rpCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $rpCp zombie.network.packets.ReadPagesGuardTest on
Assert-Ok "ReadPagesGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.readPagesGuard=observe" -cp $rpCp zombie.network.packets.ReadPagesGuardTest observe
Assert-Ok "ReadPagesGuardTest（observe，只記不改）"
java -Xverify:all "-Dmdc.readPagesGuard=off" -cp $rpCp zombie.network.packets.ReadPagesGuardTest off
Assert-Ok "ReadPagesGuardTest（off，kill switch）"
java -Xverify:all "-Dmdc.itemStatsGuard=off" -cp $rpCp zombie.network.packets.ReadPagesGuardTest w112off
Assert-Ok "ReadPagesGuardTest（w112off，W112 關掉時這刀照擋）"
java -Xverify:all "-Dmdc.itemModDataGuard=off" -cp $rpCp zombie.network.packets.ReadPagesGuardTest w102off
Assert-Ok "ReadPagesGuardTest（w102off，W102 關掉時這刀照擋）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.network.packets.ReadPagesGuardTest vanilla
Assert-Ok "ReadPagesGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all -cp $rpCp zombie.network.packets.ReadPagesGuardTest logthrow
Assert-Ok "ReadPagesGuardTest（logthrow on，日誌拋例外時保護照做、Error 照常外拋）"

Write-Host "[9zzv/10] 衣物狀態同步驗證（W115）：SyncClothing／SyncVisuals 走真實 ByteBufferWriter／Reader、parse 與 processServer，SyncItemFields 直接設欄位後跑 processServer 再以 write 與 readItemVisual／readPatches 解回驗轉發內容並從序列化位元組驗轉發總量；封包一致不變不記且補丁物件是同一個；補丁與補丁外觀一律留伺服器值（超出範圍的補丁參數不拋例外、少帶、p.patches==null 與沒帶外觀段仍留）；送出者身上破洞只收無補丁部位的新增（少 1 只計 quiet、少 2 印行）、血髒只收增加（SyncVisuals 連續 +1/255 單步重算總量、SyncItemFields 不動總量、降 ≤ 0.05 只計 quiet、差 1/255 不記）、SyncVisuals 尾端耐久一律留伺服器值、背包等非 Clothing 穿戴物照原版；地上轉發容器（含轉發計數）帶伺服器補丁／外觀拷貝／總血髒、伺服器衣物沒外觀時照轉發但不附外觀、同一個封包物件重用時不殘留不轉發標記、不轉發容器（玩家身上與木箱）維持容器與伺服器值且 p.patches==null；SyncVisuals 數量不符（isConsistent==false 不進 processServer）與讀第二件截斷時 Clothing 零寫入（配原版對照）、不殘留；EditItem 照原版、同連線第二個玩家與查不到連線當作不豁免、跨連線記 anomaly；helper 例外留伺服器值、清 p.patches／p.itemVisual 且例外那一包不轉發；W102、W112、W114 與鞋子耐久降低同包生效；observe（含 cond= 與交回原版前先寫 logged 行）、長備註截斷「…」、off 與 jar 原版照收（負對照）；限流與 suppressed／quiet 計數；logthrow：日誌拋例外時保護照做、Error 照常外拋..."
$csgCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $csgCp zombie.network.packets.ClothingStateGuardTest on
Assert-Ok "ClothingStateGuardTest（on，出貨組態）"
java -Xverify:all "-Dmdc.clothingStateGuard=observe" -cp $csgCp zombie.network.packets.ClothingStateGuardTest observe
Assert-Ok "ClothingStateGuardTest（observe，只記不改）"
java -Xverify:all "-Dmdc.clothingStateGuard=off" -cp $csgCp zombie.network.packets.ClothingStateGuardTest off
Assert-Ok "ClothingStateGuardTest（off，kill switch）"
java -Xverify:all "-Dmdc.itemStatsGuard=off" -cp $csgCp zombie.network.packets.ClothingStateGuardTest w112off
Assert-Ok "ClothingStateGuardTest（w112off，W112 關掉時這刀照擋）"
java -Xverify:all "-Dmdc.itemModDataGuard=off" -cp $csgCp zombie.network.packets.ClothingStateGuardTest w102off
Assert-Ok "ClothingStateGuardTest（w102off，W102 關掉時這刀照擋）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.network.packets.ClothingStateGuardTest vanilla
Assert-Ok "ClothingStateGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all -cp $csgCp zombie.network.packets.ClothingStateGuardTest logthrow
Assert-Ok "ClothingStateGuardTest（logthrow on，日誌拋例外時保護照做、Error 照常外拋）"

Write-Host "[9zzw/10] 同一格超過 8 種檯面高度驗證（W116）：真 fixPlacedItemRenderOffsets；1 種、8 種、0 物件、只有地上物品、extendedPlacement、高度不是由低到高與參考實作逐位相同；9 種與 13 種 on 不丟例外且結果等於陣列無上限的參考實作、越界次數照實計，緩衝長大後再跑 8 種不誤報；console 的 W116 行內容正確，前 20 次逐筆、之後每 100 次一行；連續 25 次走限頻分支；隨機 2000 格逐位比對；兩條執行緒交錯 on 各用各的緩衝；off（kill switch）與 jar 原版丟 Index 8 越界、物品高度不動、共用陣列被另一格蓋掉、不記 W116 行（負對照）；日誌串流丟 RuntimeException 時照常跑完、丟 OutOfMemoryError 時照常外拋（logthrow）；三種模式 8 種以內的 surface-digest 相同..."
$sogDigests = @{}
foreach ($run in @(@('on', @(), "$R\work\out;$R\dist\java;$TJ"), @('off', @('-Dmdc.surfaceOffsetGuard=off'), "$R\work\out;$R\dist\java;$TJ"), @('vanilla', @(), "$R\work\out;$TJ"), @('logthrow', @(), "$R\work\out;$R\dist\java;$TJ"))) {
    $jvmArgs = @($run[1])
    # 原版負對照比對越界訊息；不關 fast throw 的話 C2 編譯後丟沒有訊息的預配例外
    $runOutput = java -Xverify:all -XX:-OmitStackTraceInFastThrow @jvmArgs -cp $run[2] zombie.mdc.SurfaceOffsetGuardTest $run[0]
    $code = $LASTEXITCODE
    $runOutput | ForEach-Object { Write-Host $_ }
    if ($code -ne 0) { throw "SurfaceOffsetGuardTest $($run[0]) 失敗 (exit=$code)" }
    $sogDigests[$run[0]] = @($runOutput | Where-Object { $_ -like 'surface-digest=*' })
}
if ($sogDigests['on'].Count -ne 1 -or $sogDigests['on'][0] -ne $sogDigests['off'][0] -or $sogDigests['on'][0] -ne $sogDigests['vanilla'][0]) {
    throw "W116 surface-digest on／off／vanilla 不一致：$($sogDigests['on']) / $($sogDigests['off']) / $($sogDigests['vanilla'])"
}
Write-Host "  W116 on／off／vanilla surface-digest 相同"

Write-Host "[9zzx/10] 動物同步 sendToClients 寫入加鎖（W119）：兩個 setSendToClients 多載在 on 下對 sendToClients 加鎖、背景執行緒進入 BLOCKED 直到放鎖後才加入並記 offThread 與 threads；off 與 vanilla 持鎖時即寫入（負對照）；addAll(null) 原樣拋 NPE；印無競爭鎖微基準..."
$aslCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $aslCp zombie.mdc.AnimalSyncLockTest on
Assert-Ok "AnimalSyncLockTest（on，出貨組態）"
java -Xverify:all "-Dmdc.animalSyncLock=off" -cp $aslCp zombie.mdc.AnimalSyncLockTest off
Assert-Ok "AnimalSyncLockTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.AnimalSyncLockTest vanilla
Assert-Ok "AnimalSyncLockTest（vanilla，jar 原版負對照）"

Write-Host "[9zzy/10] 離線補算範圍內的相連畜牧區記憶化（W118-2）：隨機佈局（相鄰／重疊／不同層）與 jar 原版逐元素相同；範圍間新增／移除／改 w/h／改 x/y／調換順序後仍相同且 invalidations 遞增、拿掉指紋比對的 mutant 被差分抓到；範圍內改清單離開時停用並回原版；測試鉤子弄壞記憶抽樣抓到並停用；非主執行緒／mainThread==null／範圍外走原版；巢狀與例外後 depth 歸零；連續 1000 次 on 只算 5 次原版（observe／off＝1000 次）；印 666 塊指紋微基準..."
$znmCp = "$R\work\out;$ASM_CP;$R\dist\java;$TJ"
java -Xverify:all -cp $znmCp zombie.mdc.ZoneNetMemoTest "$TJ" "$R\dist\java" on
Assert-Ok "ZoneNetMemoTest（on，出貨組態）"
java -Xverify:all "-Dmdc.zoneNetMemo=observe" -cp $znmCp zombie.mdc.ZoneNetMemoTest "$TJ" "$R\dist\java" observe
Assert-Ok "ZoneNetMemoTest（observe，只比對照原版）"
java -Xverify:all "-Dmdc.zoneNetMemo=0" -cp $znmCp zombie.mdc.ZoneNetMemoTest "$TJ" "$R\dist\java" off
Assert-Ok "ZoneNetMemoTest（off，kill switch 回原版）"

Write-Host "[9zzz/10] 屍體物品暫存緩衝擴大至 64 KB（W120）：真 InventoryItem.storeInByteData 與覆寫 save 的 IsoObject 子類，vanilla 與 off 下 20,000 通過、20,001 拋 BufferOverflowException（確定性負對照）；on 下 tempBuffer=65536、20,000 過且 over20k=0、20,001 過且 byteData 逐位元等於 WVER+251+內容且 over20k=1、65,536 過且 over20k=2、65,537 仍拋 BufferOverflowException..."
$cibCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $cibCp zombie.mdc.CorpseItemBufferTest on
Assert-Ok "CorpseItemBufferTest（on，出貨組態）"
java -Xverify:all "-Dmdc.corpseItemBuffer=off" -cp $cibCp zombie.mdc.CorpseItemBufferTest off
Assert-Ok "CorpseItemBufferTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.CorpseItemBufferTest vanilla
Assert-Ok "CorpseItemBufferTest（vanilla，jar 原版負對照）"

Write-Host "[9zzza/10] 跌倒後把髒污送給本人與附近玩家（W122）：手術後與 jar 原版的真 fallenOnKnees 各自搬成 static 方法、外部效果與亂數換替身，原版 getPerkLevel／手術後 FallDirtSync.getPerkLevel、nextBool 後半段是真的；原版沒中破洞零 syncVisuals、中了恰 1 次（負對照）；on 沒中在破洞判定 NextBool(7) 之後多一次 syncVisuals、中了只有原版那 1 次，其餘逐筆同原版；god mode、客戶端、殭屍、動物、單機、onlineId=-1 同原版；getPerkLevel 丟例外原樣外拋且不同步；syncVisuals 丟 RuntimeException 不外拋並記 anomaly、丟 Error 照常外拋；同一秒連跌 12 次 requested 10、throttled 2；連跌 25 次 requested 行 20、suppressed 5；off 全部同原版；logthrow 首次生效與 requested 行都爆掉時照送、OOM 照常外拋..."
# on＝出貨組態；off＝kill switch（原版負對照）；logthrow＝獨立 JVM，第一次跌倒前就讓日誌一寫就丟例外。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.FallDirtSyncTest "$TJ" "$R\dist\java" on
Assert-Ok "FallDirtSyncTest（on，出貨組態）"
java -Xverify:all "-Dmdc.fallDirtSync=off" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.FallDirtSyncTest "$TJ" "$R\dist\java" off
Assert-Ok "FallDirtSyncTest（off，kill switch 原版負對照）"
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.FallDirtSyncTest "$TJ" "$R\dist\java" logthrow
Assert-Ok "FallDirtSyncTest（logthrow，日誌丟例外與 OOM）"

Write-Host "[9zzzb/10] 流血沾到衣物的血送回本人與附近玩家（W123）：手術後與 jar 原版的真 BodyPart.DamageUpdate 各自搬成 nestmate static 方法、139 個外部呼叫換替身，addBlood 不換經虛擬分派走 RecordingPlayer；BodyDamage 填 17 個空 BodyPart 跑真 calculateOverallHealth 與 getNumPartsBleeding；原版中了加血在健康計算後零 syncVisuals（負對照）；on 加血點不送、補送點算完血量後恰 1 次 syncVisuals、再補送不送；沒中零同步；同一次兩部位都中在健康計算後比對完整事件清單；殭屍、真 IsoAnimal、onlineId=-1、單機同原版；記號是 A 補送 B 的 bd、前部位命中後部位 addBlood 拋例外後同一幀沒命中 Update 由入口清記號、入口對流血計數與原版拋例外清記號、calculateOverallHealth 拋例外都不送且清記號；日誌閘滿後首次 IllegalStateException 必印、第二次 NoClassDefFoundError 受閘不外拋、OOM 照常外拋；同一秒 12 次 requested 10、throttled 2 且用滿後 FallDirtSync.allowRate 拒；記錄閘純函式前 3 行放、之後 5 分鐘一次；off 全部同原版；logthrow 首次生效與 requested 行都爆掉時照送、OOM 照常外拋..."
# on＝出貨組態；off＝kill switch（原版負對照）；logthrow＝獨立 JVM，第一次流血前就讓日誌一寫就丟例外。測試自驗 argv 與實際開關相符。
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.BleedBloodSyncTest "$TJ" "$R\dist\java" on
Assert-Ok "BleedBloodSyncTest（on，出貨組態）"
java -Xverify:all "-Dmdc.bleedBloodSync=off" -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.BleedBloodSyncTest "$TJ" "$R\dist\java" off
Assert-Ok "BleedBloodSyncTest（off，kill switch 原版負對照）"
java -Xverify:all -cp "$R\work\out;$ASM_CP;$R\dist\java;$TJ" zombie.mdc.BleedBloodSyncTest "$TJ" "$R\dist\java" logthrow
Assert-Ok "BleedBloodSyncTest（logthrow，日誌丟例外與 OOM）"

Write-Host "[9zzzc/10] 物品同步封包的伺服器端驗證（W127）：真 write 的位元組走真 PacketType.onServerPacket（授權、parse、一致性檢查、processServer、轉發），封包物件重複使用；櫃子、屍體、地上、地上的袋子、地板、車廂、車上的袋子各跑 2 格內與 25 格外；門檻 8 格與 1.5 層的兩側、封包座標與實物不同、同車、分割畫面、EditItem、自己身上、量不出位置、量測時拋例外、parse 當下寫入的地圖註記與液體；observe（出貨組態）照原版收且計數與累計行正確、on 不收也不轉發、off 與 jar 原版照收（負對照）、W112 關掉時這刀照擋；log 不含封包帶的文字；logthrow：日誌拋例外時照樣不收、Error 照常外拋..."
$irCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $irCp zombie.network.packets.ItemRangeGuardTest observe
Assert-Ok "ItemRangeGuardTest（observe，不帶旗標＝出貨組態）"
java -Xverify:all "-Dmdc.itemFieldRange=on" -cp $irCp zombie.network.packets.ItemRangeGuardTest on
Assert-Ok "ItemRangeGuardTest（on）"
java -Xverify:all "-Dmdc.itemFieldRange=off" -cp $irCp zombie.network.packets.ItemRangeGuardTest off
Assert-Ok "ItemRangeGuardTest（off，kill switch）"
java -Xverify:all "-Dmdc.itemFieldRange=on" "-Dmdc.itemStatsGuard=off" -cp $irCp zombie.network.packets.ItemRangeGuardTest w112off
Assert-Ok "ItemRangeGuardTest（w112off，W112 關掉時這刀照擋）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.network.packets.ItemRangeGuardTest vanilla
Assert-Ok "ItemRangeGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all "-Dmdc.itemFieldRange=on" -cp $irCp zombie.network.packets.ItemRangeGuardTest logthrow
Assert-Ok "ItemRangeGuardTest（logthrow on，日誌拋例外）"

Write-Host "[9zzzd/10] 指令紀錄檔的格式守門（W128）：真 GameServer.receiveClientCommand 收位元組流、真 ZLogger 寫暫存目錄的 _cmd.txt；正常內容四種組態都逐字元等於原版；on／nolimit 下控制字元與斷行一對一換字、一筆恰一行，超過 128 字的欄位留前 80 後 24 並標明，off 與 jar 原版跑同一份輸入必須不成立（負對照）；module、command、玩家、參數照原值派送一次；額度用自訂時鐘逐筆對帳，沒人下指令時由主迴圈補寫略過行，記帳出錯或 console 寫不進去都照常寫檔；寫檔時間只報告..."
$clgCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all "-Dmdc.mainLoopWatchdog=0" -cp $clgCp zombie.mdc.CommandLogGuardTest on
Assert-Ok "CommandLogGuardTest（on，出貨組態；看門狗關掉也要補寫）"
java -Xverify:all -cp $clgCp zombie.mdc.CommandLogGuardTest logthrow
Assert-Ok "CommandLogGuardTest（logthrow，console 一寫就丟例外）"
java -Xverify:all "-Dmdc.commandLogGuard=nolimit" -cp $clgCp zombie.mdc.CommandLogGuardTest nolimit
Assert-Ok "CommandLogGuardTest（nolimit，只有格式處理）"
java -Xverify:all "-Dmdc.commandLogGuard=off" -cp $clgCp zombie.mdc.CommandLogGuardTest off
Assert-Ok "CommandLogGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.CommandLogGuardTest vanilla
Assert-Ok "CommandLogGuardTest（vanilla，jar 原版負對照）"

Write-Host "[9zzze/10] 紀錄檔寫滿時留舊檔（W130）：真 ZLogger／LoggerManager／DebugLog 寫暫存目錄；門檻和原版同一個 byte；寫滿後舊檔留成 .1、逐行不缺不重，off 與 jar 原版清空（負對照）；連續寫滿 8 次留最早 5 段；8 個執行緒同寫一檔、4 個各寫一檔；檔案被占用、唯讀、截不短、磁碟不足時一行不丟並重試，一直不行長到兩倍才清空；其他名稱共用 10 段、cmd 與 DebugLog-server 各自 5 段；DebugLog 自己寫滿不遞迴；開服搬舊檔連段檔一起搬；寫檔時間只報告..."
$lrCp = "$R\work\out;$R\dist\java;$TJ"
# 這支測試用 user 檔驗原版的換行寫法，一筆一行（W131）先關掉；兩刀同時開在 [9zzzf]
java -Xverify:all "-Dmdc.mainLoopWatchdog=0" "-Dmdc.logLineGuard=off" -cp $lrCp zombie.mdc.LogRotateTest on
Assert-Ok "LogRotateTest（on，出貨組態；看門狗關掉也要印訊息）"
java -Xverify:all "-Dmdc.logRotate=off" "-Dmdc.logLineGuard=off" -cp $lrCp zombie.mdc.LogRotateTest off
Assert-Ok "LogRotateTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.LogRotateTest vanilla
Assert-Ok "LogRotateTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzf/10] 引擎紀錄檔一筆一行（W131）：真封包、真 ChatServer／PVPLogTool／ConnectionManager 寫進真 ZLogger；正常內容三種組態都逐字元等於原版；on 下聊天、使用者、管理員、connections、item、map、pvp 一筆恰一行、超過 4,096 字留頭尾並標明，off 與 jar 原版跑同一份輸入必須不成立（負對照）；正常多行公告換回換行就是原文；玩家收到的字、資料庫存的字都是原字串；其他檔的 Tab 與多行不動；和 W130 同開時寫滿照樣留舊檔；寫檔時間只報告..."
$llgCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all "-Dmdc.nameGuard=off" "-Dmdc.mainLoopWatchdog=0" -cp $llgCp zombie.mdc.LogLineGuardTest on
Assert-Ok "LogLineGuardTest（on，W131 預設值、W132 關；看門狗關掉也要印訊息）"
java -Xverify:all "-Dmdc.nameGuard=off" "-Dmdc.commandLogGuard=off" -cp $llgCp zombie.mdc.LogLineGuardTest on
Assert-Ok "LogLineGuardTest（on，W128 關掉不影響）"
java -Xverify:all "-Dmdc.nameGuard=off" "-Dmdc.logLineGuard=off" -cp $llgCp zombie.mdc.LogLineGuardTest off
Assert-Ok "LogLineGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.LogLineGuardTest vanilla
Assert-Ok "LogLineGuardTest（vanilla，jar 原版負對照）"
java -Xverify:all "-Dmdc.logLineGuard=off" "-Dmdc.nameGuard=off" -cp $llgCp zombie.network.packets.connection.MdcCoopNameGuardTest enforce logline-off
Assert-Ok "MdcCoopNameGuardTest（enforce、W131 關：分割畫面名字的主紀錄照原版，負對照）"

Write-Host "[9zzzg/10] 登入與分割畫面名稱驗證（W132）：真 LoginPacket／GoogleAuthKeyPacket／GoogleAuthPacket／ConnectCoopPacket、原版自己建的 SQLite 使用者資料庫；65,536 個字逐一對 Unicode 類別；四條流程的名稱檢查、資料庫不變與 jar 原版差分對照；正常名稱的樣本與原版結果相同；提示只給本人、行數上限、檢查出錯時放行；W52、W23、W97、W131 關掉不影響..."
$ngCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $ngCp zombie.mdc.NameGuardTest enforce
Assert-Ok "NameGuardTest（enforce，出貨組態）"
java -Xverify:all "-Dmdc.coopNameGuard=off" "-Dmdc.accountGate=0" "-Dmdc.steamIpBan=off" "-Dmdc.logLineGuard=off" -cp $ngCp zombie.mdc.NameGuardTest enforce
Assert-Ok "NameGuardTest（enforce，共用掛點的三刀與 W131 都關掉，結果相同）"
java -Xverify:all "-Dmdc.coopNameGuard=observe" -cp $ngCp zombie.mdc.NameGuardTest enforce
Assert-Ok "NameGuardTest（enforce，W52 只記錄時由這一刀判斷）"
java -Xverify:all "-Dmdc.nameGuard=observe" -cp $ngCp zombie.mdc.NameGuardTest observe
Assert-Ok "NameGuardTest（observe，只記錄照原版）"
java -Xverify:all "-Dmdc.nameGuard=off" -cp $ngCp zombie.mdc.NameGuardTest off
Assert-Ok "NameGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.NameGuardTest vanilla
Assert-Ok "NameGuardTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzh/10] 區塊卸載時正要進雞舍的動物不再存兩份（W133）：真 removeChunkFromWorld、真動物資料儲存、真三個狀態 exit、真 doBehaviorAction 與 IsoHutch.addAnimalInside；4 隻同格 1 隻在門口、18 隻分兩格 9 隻在門口：on 每隻恰一份，off 與 jar 原版多出幾份並弄丟同格下一隻（負對照）；雞舍關著、滿了、太遠、沒在走路時三種組態結果相同；其他十種待辦原封不動；取消後重新排入照樣進得去；沒有 behavior 的動物、計數出錯、日誌丟例外都不影響，日誌丟 OutOfMemoryError 照常往外丟..."
$hugCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $hugCp zombie.characters.animals.HutchUnloadGuardTest on
Assert-Ok "HutchUnloadGuardTest（on，出貨組態）"
java -Xverify:all -cp $hugCp zombie.characters.animals.HutchUnloadGuardTest logthrow
Assert-Ok "HutchUnloadGuardTest（logthrow，日誌丟例外）"
java -Xverify:all "-Dmdc.hutchUnloadGuard=off" -cp $hugCp zombie.characters.animals.HutchUnloadGuardTest off
Assert-Ok "HutchUnloadGuardTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.characters.animals.HutchUnloadGuardTest vanilla
Assert-Ok "HutchUnloadGuardTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzi/10] 骰子與抽牌指令的回覆範圍（W134）與骰子的點數（W139）：封包表的真回呼收位元組流、真 ChatServer 寫封包，兩條連線各自收；平常的骰子、抽牌與其他指令各組態都送給一樣的人；1、2、6、20、100 面逐面核對：on、off 是 1～N，rangeoff、bothoff 與 jar 原版是 0～N-1（負對照），面數 0、負數與最大整數；隨機 20,000 個指令逐個核對回覆的字與收到的人，不是結果的回覆只給打指令的人，off、bothoff 與 jar 原版必須不成立（負對照）；沒有角色、還沒加入聊天的連線；記 log 拋例外..."
$dcrCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $dcrCp zombie.mdc.DiceCardReplyTest on
Assert-Ok "DiceCardReplyTest（on，出貨組態）"
java -Xverify:all "-Dmdc.diceCardReply=off" -cp $dcrCp zombie.mdc.DiceCardReplyTest off
Assert-Ok "DiceCardReplyTest（off，只關 W134）"
java -Xverify:all "-Dmdc.diceRange=off" -cp $dcrCp zombie.mdc.DiceCardReplyTest rangeoff
Assert-Ok "DiceCardReplyTest（rangeoff，只關 W139）"
java -Xverify:all "-Dmdc.diceCardReply=off" "-Dmdc.diceRange=off" -cp $dcrCp zombie.mdc.DiceCardReplyTest bothoff
Assert-Ok "DiceCardReplyTest（bothoff，兩個都關）"
java -Xverify:all -cp $dcrCp zombie.mdc.DiceCardReplyTest logthrow
Assert-Ok "DiceCardReplyTest（logthrow，日誌一寫就拋例外）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.DiceCardReplyTest vanilla
Assert-Ok "DiceCardReplyTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzj/10] 動物不查鍵盤（W136）、推不動的小動物不找鄰居（W137）：真 frameStep、真 separate；on 時按鍵查詢 0 次而 62 種按鍵查詢答案與原版相同，玩家的按鍵照常更新；小動物 100 次掃描位置不變，大型動物照推；有模組監聽 OnCharacterCollide、世界裡有可推動物件、不是伺服器時照原版；記 log 拋例外..."
$aucCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $aucCp zombie.mdc.AnimalUpdateCutsTest on
Assert-Ok "AnimalUpdateCutsTest（on，出貨組態）"
java -Xverify:all -cp $aucCp zombie.mdc.AnimalUpdateCutsTest logthrow
Assert-Ok "AnimalUpdateCutsTest（logthrow，日誌一寫就拋例外）"
java -Xverify:all "-Dmdc.animalInputSkip=off" "-Dmdc.smallAnimalSeparateSkip=0" -cp $aucCp zombie.mdc.AnimalUpdateCutsTest off
Assert-Ok "AnimalUpdateCutsTest（off，兩個 kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.AnimalUpdateCutsTest vanilla
Assert-Ok "AnimalUpdateCutsTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzk/10] 遠處沒在動的動物每 4 幀更新一次（W138）：真排程器與真的桶；on 每隻約四分之一次、倍率加總恰等於經過的幀數，計時器到期與換小時那一次都照原版的倍率；20 格邊界、野生警戒距離、71 個玩家；45 種照原版的狀態各記在對的原因、拿掉就降頻；一組中途走近或被攻擊同一幀就更新；離開世界再回來；4 fps 與快轉；observe、off 與 jar 原版每幀一次（負對照）；判斷拋例外就停用；記 log 拋例外..."
$fatCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $fatCp zombie.mdc.FarAnimalThrottleTest observe
Assert-Ok "FarAnimalThrottleTest（observe，出貨組態）"
java -Xverify:all "-Dmdc.farAnimalThrottle=on" -cp $fatCp zombie.mdc.FarAnimalThrottleTest on
Assert-Ok "FarAnimalThrottleTest（on）"
java -Xverify:all "-Dmdc.farAnimalThrottle=1" -cp $fatCp zombie.mdc.FarAnimalThrottleTest logthrow
Assert-Ok "FarAnimalThrottleTest（on，日誌一寫就拋例外）"
java -Xverify:all "-Dmdc.farAnimalThrottle=on" -cp $fatCp zombie.mdc.FarAnimalThrottleTest throw
Assert-Ok "FarAnimalThrottleTest（on，判斷拋例外就照原版）"
java -Xverify:all "-Dmdc.farAnimalThrottle=off" -cp $fatCp zombie.mdc.FarAnimalThrottleTest off
Assert-Ok "FarAnimalThrottleTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.FarAnimalThrottleTest vanilla
Assert-Ok "FarAnimalThrottleTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzl/10] 動物屍體到期被清掉時通知玩家端（W142）：真 updateBodies、真封包寫出的位元組、真 processClient；到期那一刻附近每條進了遊戲的連線恰收到一次、遠處的不送、編號正確、先送再移除，1.24 小時與之後 100 幀都不送；同一幀兩具、屠宰過的提早到期；區塊卸載與不清屍體的設定不送；人類屍體在 on、off、jar 原版都恰一次；玩家端只清同編號那具，之後死在同一格的接得上序號；off 與 jar 原版沒有通知、玩家端留著那具、序號接不上（負對照）；一條連線或整個送出拋例外照樣移除，OutOfMemoryError 照常外拋；console 前 20 筆逐筆印、之後滿 5 分鐘才印一行；記 log 拋例外..."
$acnCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $acnCp zombie.mdc.AnimalCorpseNotifyTest on
Assert-Ok "AnimalCorpseNotifyTest（on，出貨組態）"
java -Xverify:all -cp $acnCp zombie.mdc.AnimalCorpseNotifyTest logthrow
Assert-Ok "AnimalCorpseNotifyTest（logthrow，日誌一寫就拋例外）"
java -Xverify:all "-Dmdc.animalCorpseNotify=off" -cp $acnCp zombie.mdc.AnimalCorpseNotifyTest off
Assert-Ok "AnimalCorpseNotifyTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.AnimalCorpseNotifyTest vanilla
Assert-Ok "AnimalCorpseNotifyTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzm/10] 離線補算死掉的動物，屍體補送給沒拿到的玩家（W143）：真 IsoPlayer.onDied、真 ChunkObjectStateRequest.parse、真封包寫出的位元組；拿到存檔舊資料的人在動物死亡當下、載入途中、載入完之後都恰好一具、之後死在同一格的接得上序號；伺服器現場序列化的一包都不多送、序列化後才死的只補那一隻；本來就看得到那隻動物的人、重連、離開再回來都不多一具；撿走的、編號重號的不送也不刪錯；不是補算死的封包照原版；還在登入的等載入完才補、確認比連線完成先到的也補得到；再要一次的等再載入完才補；路過沒載入的一包都不多收；同號舊屍體不多一具；屍體編號 -1 照原版；三包各拋例外時別人照收、緩衝區解鎖、再確認補得到；記的區塊有上限；off 與 jar 原版少屍體、序號接不上（負對照）；console 限量..."
$acrCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $acrCp zombie.mdc.AwayCorpseResendTest on
Assert-Ok "AwayCorpseResendTest（on，出貨組態）"
java -Xverify:all -cp $acrCp zombie.mdc.AwayCorpseResendTest logthrow
Assert-Ok "AwayCorpseResendTest（logthrow，日誌一寫就拋例外）"
java -Xverify:all "-Dmdc.awayCorpseResend=off" -cp $acrCp zombie.mdc.AwayCorpseResendTest off
Assert-Ok "AwayCorpseResendTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.AwayCorpseResendTest vanilla
Assert-Ok "AwayCorpseResendTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzn/10] 地圖檔被刷新掉的區塊，第一次載入時也讀回停在那裡的車（W144）：真 ServerCell.loadVehicles、真 VehiclesDB2.init 讀暫存目錄的 vehicles.db；登記過車的區塊沒有地圖檔時恰排一次查詢、相鄰兩個載入格各排到自己的，沒登記過、第一次走到的不排（含開服後第一格），X 是負數、開服時有車的那一欄每格排 8 個，有存檔的照原版；同一次開服地圖檔又不見也排；off、讀不到原版紀錄與 jar 原版都不排（負對照）..."
$rcvCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all "-Dmdc.mainLoopWatchdog=0" -cp $rcvCp zombie.mdc.RefreshedChunkVehiclesTest on
Assert-Ok "RefreshedChunkVehiclesTest（on，出貨組態；看門狗關掉也要抄紀錄）"
java -Xverify:all -cp $rcvCp zombie.mdc.RefreshedChunkVehiclesTest logthrow
Assert-Ok "RefreshedChunkVehiclesTest（logthrow，日誌一寫就拋例外）"
java -Xverify:all -cp $rcvCp zombie.mdc.RefreshedChunkVehiclesTest broken
Assert-Ok "RefreshedChunkVehiclesTest（broken，讀不到原版紀錄就照原版）"
java -Xverify:all "-Dmdc.refreshedChunkVehicles=off" -cp $rcvCp zombie.mdc.RefreshedChunkVehiclesTest off
Assert-Ok "RefreshedChunkVehiclesTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.RefreshedChunkVehiclesTest vanilla
Assert-Ok "RefreshedChunkVehiclesTest（vanilla，jar 原版負對照）"

Write-Host "[9zzzs/10] 物件池的登記表快沒有空白格時先重建（W149）：真 Pool、真 THashSet；每次借用後都有一成空白格，重建後計數等於實際數出來的格數，重建次數有上限；借到的是哪一個、表裡有哪些、歸還兩次的例外都和原版一樣；別的執行緒歸還時照樣重建、每個執行緒與每個 Pool 各自的表都保護到；小表不動；重建後不重設計數就每次都重建（負對照）；重建後每一格和原版 rehash 相同、讀到一半出錯舊表不動、幫手全部卡住也做得完；off 與 jar 原版的空白格會掉到一成以下（負對照）..."
$ptrCp = "$R\work\out;$R\dist\java;$TJ"
java -Xverify:all -cp $ptrCp zombie.mdc.PoolTableRebuildTest on
Assert-Ok "PoolTableRebuildTest（on，出貨組態）"
java -Xverify:all -cp $ptrCp zombie.mdc.PoolTableRebuildTest logthrow
Assert-Ok "PoolTableRebuildTest（logthrow，日誌一寫就拋例外）"
java -Xverify:all "-Dmdc.poolTableRebuild=off" -cp $ptrCp zombie.mdc.PoolTableRebuildTest off
Assert-Ok "PoolTableRebuildTest（off，kill switch）"
java -Xverify:all -cp "$R\work\out;$TJ" zombie.mdc.PoolTableRebuildTest vanilla
Assert-Ok "PoolTableRebuildTest（vanilla，jar 原版負對照）"

Write-Host "[10/10] entity removal 尺度 benchmark（時間只報告，不設機器相依閾值）..."
java -cp "$R\work\out;$R\dist\java;$TJ" zombie.mdc.FastIdentityArrayRemovalBenchmark
Assert-Ok "FastIdentityArrayRemovalBenchmark"

Copy-Item "$R\deploy\install.sh", "$R\deploy\uninstall.sh", "$R\deploy\manage-server.sh" "$R\dist\" -Force
# 伺服器選單的字串表：server.* 加上它沿用的 lang.*、common.*（check 有錯就拒絕匯出）
& "$R\scripts\i18n.ps1" export-tsv -Strict -Prefix 'server.', 'lang.', 'common.' -Out "$R\dist\mdc-i18n-server.tsv"
Assert-Ok 'i18n export-tsv（mdc-i18n-server.tsv）'
$bash = 'C:\Program Files\Git\bin\bash.exe'
if (-not (Test-Path -LiteralPath $bash)) { throw "找不到 Git Bash（$bash）：manage-server-test.sh 要用 bash 跑" }
& $bash "$R\deploy\manage-server-test.sh"
Assert-Ok 'manage-server-test.sh'
Write-Host "完成：dist\mdc-javapatch-agent.jar ＋ agent-manifest.txt ＋ manifest.txt（逐 class）＋ install/uninstall.sh ＋ manage-server.sh ＋ mdc-i18n-server.tsv（dist\java 是測試用的中間產物）"
