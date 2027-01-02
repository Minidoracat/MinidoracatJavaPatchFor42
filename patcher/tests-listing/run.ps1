# W125：遊戲 class 只從簽章 jar 載入。原版僅帶 W15 觀測器，不放任何手術後的 class。
$ErrorActionPreference = 'Stop'
$r = (Resolve-Path "$PSScriptRoot\..\..").Path
$bin = "$(& "$r\scripts\find-jdk25.ps1")\bin"
$jar = "$r\work\projectzomboid.jar"
$agent = "$r\dist\mdc-javapatch-agent.jar"
$tmp = New-Item -ItemType Directory "$r\work\listing-$([guid]::NewGuid())"
try {
    $tests = New-Item -ItemType Directory "$tmp\tests"
    $spi = New-Item -ItemType Directory -Force "$tests\META-INF\services"
    Set-Content -Encoding ascii "$spi\java.net.spi.InetAddressResolverProvider" 'zombie.mdc.Offline'
    & "$bin\javac.exe" -encoding UTF-8 -d $tests -cp "$r\dist\java;$agent;$jar" (Get-ChildItem -Recurse $PSScriptRoot -Filter '*.java').FullName
    if ($LASTEXITCODE) { throw 'W125 javac' }
    # 正式 agent 會拒絕 classpath 目錄裡的 zombie/mdc/*.class。測試獨立打包，不豁免啟動閘。
    & "$bin\jar.exe" --create --file "$tmp\tests.jar" -C $tests .
    if ($LASTEXITCODE) { throw 'W125 test jar' }
    $tests = "$tmp\tests.jar"
    $watch = New-Item -ItemType Directory "$tmp\watch"
    foreach ($file in 'mdc/MainLoopWatchdog','mdc/PatchInfo','mdc/CommandLogGuard','mdc/LogRotate','mdc/LogLineGuard','mdc/RefreshedChunkVehicles','mdc/PoolTableRebuild','network/packets/sound/MdcWorldSoundProbe') {
        New-Item -ItemType Directory -Force (Split-Path "$watch/zombie/$file") | Out-Null
        Copy-Item "$r/dist/java/zombie/$file.class" "$watch/zombie/$file.class"
    }
    foreach ($mode in 'vanilla','off','on') {
        $flags = switch ($mode) {
            vanilla { '-Dmdc.poolTableRebuild=off', '-cp', "$tests;$watch;$jar" }
            off { "-javaagent:$agent", '-Dmdc.listingQuery=off', '-cp', "$tests;$jar" }
            on { "-javaagent:$agent", '-cp', "$tests;$jar" }
        }
        foreach ($case in 'proof','fast','slow','readSlow','suite','timers') {
            $dir = New-Item -ItemType Directory "$tmp\$mode-$case"
            Push-Location $dir
            try {
                & "$bin\java.exe" -ea -Xverify:all '-Djava.net.useSystemProxies=false' "-Duser.home=$dir" "-Djava.io.tmpdir=$dir" '-Dmdc.mainLoopWatchdogThresholdMs=2000' @flags zombie.mdc.ListingCase $mode $case
                if ($LASTEXITCODE) { throw "W125 $mode $case" }
            } finally { Pop-Location }
        }
    }
} finally { Remove-Item -Recurse -Force $tmp }
