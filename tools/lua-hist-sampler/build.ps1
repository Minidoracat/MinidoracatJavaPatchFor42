# Lua 呼叫框架取樣器（JVM 內唯讀附著用的 agent）：建出 work\lua-hist-sampler\lua-hist-sampler.jar 並印出 SHA-256
# 用法：pwsh -NoProfile -File tools/lua-hist-sampler/build.ps1
# --release 21：和 2026-09-28 起用的那份 jar 的 class 逐位元組相同；jar 本身的 SHA 會因壓縮檔中繼資料而不同
$ErrorActionPreference = 'Stop'
$JDK = "$env:USERPROFILE\scoop\apps\temurin25-jdk\current"
if (-not (Test-Path "$JDK\bin\javac.exe")) { throw "找不到 JDK 25（$JDK）——scoop install java/temurin25-jdk" }
$out = Join-Path (Resolve-Path "$PSScriptRoot\..\..") 'work\lua-hist-sampler'
Remove-Item -Recurse -Force "$out\classes", "$out\lua-hist-sampler.jar" -ErrorAction SilentlyContinue

& "$JDK\bin\javac.exe" -encoding UTF-8 --release 21 -d "$out\classes" (Get-ChildItem "$PSScriptRoot\src" -Recurse -Filter *.java).FullName
if ($LASTEXITCODE -ne 0) { throw "javac 失敗（exit=$LASTEXITCODE）" }
& "$JDK\bin\jar.exe" --create --file "$out\lua-hist-sampler.jar" --manifest "$PSScriptRoot\MANIFEST.MF" -C "$out\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar 失敗（exit=$LASTEXITCODE）" }
"$out\lua-hist-sampler.jar"
(Get-FileHash -Algorithm SHA256 "$out\lua-hist-sampler.jar").Hash.ToLower()
