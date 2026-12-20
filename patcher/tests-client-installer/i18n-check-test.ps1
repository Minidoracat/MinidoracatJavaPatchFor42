# i18n-check-test.ps1 — scripts/i18n.ps1 的檢查與匯出：真目錄要過；每種壞法各弄壞一次要紅；三種匯出逐字驗。
# 用法：pwsh -NoProfile -File patcher/tests-client-installer/i18n-check-test.ps1 [-Work <上層資料夾>]
param([string]$Work = [IO.Path]::GetTempPath())
$ErrorActionPreference = 'Stop'
# 只動自己建的子資料夾：-Work 可能是呼叫者既有、裝著別的東西的資料夾。名稱每次都不同，
# 已經有同名的就停（New-Item 會丟錯），絕不先刪再建
$Work = Join-Path $Work ('mdc-i18n-test-' + [guid]::NewGuid().ToString('N'))
$R = Resolve-Path (Join-Path $PSScriptRoot '..\..')
$I18N = Join-Path $R 'scripts\i18n.ps1'
$BASH = 'C:\Program Files\Git\bin\bash.exe'
$UTF8 = [Text.UTF8Encoding]::new($false)
$script:Failed = 0

function Invoke-I18n([string[]]$argv) {
    $out = & pwsh -NoProfile -File $I18N @argv 2>&1 | Out-String
    return [pscustomobject]@{ Code = $LASTEXITCODE; Text = $out }
}
function Assert([bool]$ok, [string]$what, [string]$detail = '') {
    if ($ok) { Write-Host "  OK   $what" } else { Write-Host "  FAIL $what`n$detail" -ForegroundColor Red; $script:Failed++ }
}
function Copy-Real([string]$name) {
    $d = Join-Path $Work $name
    Copy-Item -LiteralPath (Join-Path $R 'i18n\installer') -Destination $d -Recurse
    return $d
}
function Edit-File([string]$path, [scriptblock]$change) {
    $t = [IO.File]::ReadAllText($path)
    [IO.File]::WriteAllText($path, (& $change $t), $UTF8)
}
function Write-Catalog([string]$path, [System.Collections.IDictionary]$map) {
    [string[]]$keys = @($map.Keys)
    [Array]::Sort($keys, [StringComparer]::Ordinal)
    $lines = for ($i = 0; $i -lt $keys.Count; $i++) {
        $v = ($map[$keys[$i]] | ConvertTo-Json -Compress)
        '  "{0}": {1}{2}' -f $keys[$i], $v, $(if ($i -lt $keys.Count - 1) { ',' } else { '' })
    }
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path)) | Out-Null
    [IO.File]::WriteAllText($path, "{`n" + ($lines -join "`n") + "`n}`n", $UTF8)
}

New-Item -ItemType Directory -Path $Work | Out-Null
$noSrc = Join-Path $Work 'no-src'
New-Item -ItemType Directory -Path $noSrc | Out-Null
try {
    Write-Host '[i18n] 真目錄'
    $res = Invoke-I18n @('check')
    Assert ($res.Code -eq 0) '真目錄一般模式通過（含程式引用）' $res.Text

    Write-Host '[i18n] 每種壞法各一次（一般模式）'
    $cases = [ordered]@{
        'CH 缺鍵'           = { param($d) Edit-File "$d\common\CH.json" { param($t) $t -replace '(?m)^  "menu\.item-0": .*\n', '' } }
        'CH 佔位符不同'     = { param($d) Edit-File "$d\common\CH.json" { param($t) $t.Replace('客戶端修補 {version}', '客戶端修補 {ver}') } }
        'CH 按鍵字母翻掉'   = { param($d) Edit-File "$d\common\CH.json" { param($t) $t.Replace('"[Y] 開始安裝"', '"[S] 開始安裝"') } }
        '沒有排序'          = { param($d) Edit-File "$d\common\EN.json" { param($t) $t -replace '(?m)^(  "menu\.item-0": .*,)\n(  "menu\.item-1": .*,)$', "`$2`n`$1" } }
        '大寫鍵'            = { param($d) foreach ($c in 'EN', 'CH') { Edit-File "$d\common\$c.json" { param($t) $t.Replace('"menu.title"', '"menu.Title"') } } }
        'BOM'               = { param($d) Edit-File "$d\common\CH.json" { param($t) [char]0xFEFF + $t } }
        'CR'                = { param($d) Edit-File "$d\common\CH.json" { param($t) $t.Replace("`n", "`r`n") } }
        '母語自稱不同'      = { param($d) Edit-File "$d\common\CH.json" { param($t) $t.Replace('"lang.name.jp": "日本語"', '"lang.name.jp": "日文"') } }
        '多出的大括號'      = { param($d) Edit-File "$d\common\CH.json" { param($t) $t.Replace('"還沒安裝"', '"還沒安裝 {"') } }
        '鍵前綴放錯 part'   = { param($d) foreach ($c in 'EN', 'CH') { Edit-File "$d\boot\$c.json" { param($t) $t.Replace('"boot.downloading"', '"menu.downloading"') } } }
        '不計寬佔位符不在行尾' = { param($d) Edit-File "$d\boot\CH.json" { param($t) $t.Replace('{detail}', '{detail} 後面還有字') } }
        # 12 語一起改：只剩「大寫佔位符不算佔位符、也不算多出的大括號」這個漏洞會讓它過
        '佔位符大小寫不對'  = { param($d) foreach ($f in Get-ChildItem "$d\common\*.json") { Edit-File $f.FullName { param($t) $t.Replace('{version}', '{Version}') } } }
        '缺 CH.json'        = { param($d) Remove-Item -LiteralPath "$d\boot\CH.json" }
        '不是 12 語的檔名'  = { param($d) Copy-Item -LiteralPath "$d\boot\EN.json" -Destination "$d\boot\XX.json" }
    }
    foreach ($name in $cases.Keys) {
        $d = Copy-Real ("bad-" + [Math]::Abs($name.GetHashCode()))
        & $cases[$name] $d
        $res = Invoke-I18n @('check', '-Dir', $d, '-SourceRoot', $noSrc)
        Assert ($res.Code -eq 1) "$name → 失敗" $res.Text
    }

    Write-Host '[i18n] 程式引用了不存在的鍵'
    $src = Join-Path $Work 'src-bad'
    New-Item -ItemType Directory -Path $src | Out-Null
    [IO.File]::WriteAllText("$src\x.ps1", "T 'menu.no-such-key'`n", $UTF8)
    $res = Invoke-I18n @('check', '-Dir', (Join-Path $R 'i18n\installer'), '-SourceRoot', $src)
    Assert ($res.Code -eq 1 -and $res.Text -match 'menu\.no-such-key') '引用不存在的鍵 → 失敗' $res.Text
    $srcCase = Join-Path $Work 'src-case'
    New-Item -ItemType Directory -Path $srcCase | Out-Null
    [IO.File]::WriteAllText("$srcCase\x.ps1", "T 'menu.Title'`n", $UTF8)
    $res = Invoke-I18n @('check', '-Dir', (Join-Path $R 'i18n\installer'), '-SourceRoot', $srcCase)
    Assert ($res.Code -eq 1 -and $res.Text -match 'menu\.Title') '引用的鍵大小寫打錯 → 失敗' $res.Text
    # 前綴打錯大小寫、另一處又有正確引用：嚴格模式的「沒人引用」也抓不到，只能靠這條
    [IO.File]::WriteAllText("$srcCase\x.ps1", "T 'menu.title'`nT(""Menu.title"")`n", $UTF8)
    $res = Invoke-I18n @('check', '-Dir', (Join-Path $R 'i18n\installer'), '-SourceRoot', $srcCase)
    Assert ($res.Code -eq 1 -and $res.Text -match 'Menu\.title') '引用的鍵前綴大小寫打錯 → 失敗' $res.Text
    # 土耳其語文化下 I 和 i 不是同一個字母：前綴比對要和文化無關
    [IO.File]::WriteAllText("$srcCase\x.ps1", "T 'nix.back'`nT(""NIX.back"")`n", $UTF8)
    $cmd = "[cultureinfo]::CurrentCulture = 'tr-TR'; & '$I18N' check -Dir '$(Join-Path $R 'i18n\installer')' -SourceRoot '$srcCase'; exit `$LASTEXITCODE"
    $out = & pwsh -NoProfile -Command $cmd 2>&1 | Out-String
    Assert ($LASTEXITCODE -eq 1 -and $out -match 'NIX\.back') '土耳其語文化下前綴大寫打錯 → 仍失敗' $out

    Write-Host '[i18n] 嚴格模式（最小 12 語 × 5 part 目錄）'
    $strict = Join-Path $Work 'strict'
    $codes = 'CH', 'CN', 'EN', 'JP', 'KO', 'RU', 'ES', 'PTBR', 'TR', 'FR', 'PL', 'DE'
    $parts = [ordered]@{ common = 'menu.title'; win = 'win.x'; nix = 'nix.sh.y'; server = 'server.z'; boot = 'boot.w' }
    foreach ($p in $parts.Keys) {
        foreach ($c in $codes) {
            $v = if ($p -eq 'common') { "T $c {version}" } else { "v-$c" }
            Write-Catalog "$strict\$p\$c.json" ([ordered]@{ $parts[$p] = $v })
        }
    }
    $strictSrc = Join-Path $Work 'src-strict'
    New-Item -ItemType Directory -Path $strictSrc | Out-Null
    [IO.File]::WriteAllText("$strictSrc\a.ps1", (($parts.Values | ForEach-Object { "T '$_'" }) -join "`n") + "`n", $UTF8)
    $res = Invoke-I18n @('check', '-Strict', '-Dir', $strict, '-SourceRoot', $strictSrc)
    Assert ($res.Code -eq 0) '最小完整目錄嚴格模式通過' $res.Text
    $wide = Join-Path $Work 'strict-wide'
    Copy-Item -LiteralPath $strict -Destination $wide -Recurse
    Write-Catalog "$wide\common\JP.json" ([ordered]@{ 'menu.title' = ('長' * 37) + ' {version}' })
    $res = Invoke-I18n @('check', '-Dir', $wide, '-SourceRoot', $strictSrc)
    Assert ($res.Code -eq 0 -and $res.Text -match '1 行超過') '超寬一般模式只警告' $res.Text
    $res = Invoke-I18n @('check', '-Strict', '-Dir', $wide, '-SourceRoot', $strictSrc)
    Assert ($res.Code -eq 1 -and $res.Text -match '84 欄') '超寬（中日韓字算 2 欄）嚴格模式失敗' $res.Text
    $unused = Join-Path $Work 'src-unused'
    New-Item -ItemType Directory -Path $unused | Out-Null
    [IO.File]::WriteAllText("$unused\a.ps1", "T 'menu.title'`n", $UTF8)
    $res = Invoke-I18n @('check', '-Strict', '-Dir', $strict, '-SourceRoot', $unused)
    Assert ($res.Code -eq 1 -and $res.Text -match 'win\.x 沒有程式引用') '嚴格模式擋沒人引用的鍵' $res.Text
    [IO.File]::WriteAllText("$unused\a-test.ps1", (($parts.Values | ForEach-Object { "T '$_'" }) -join "`n") + "`n", $UTF8)
    $res = Invoke-I18n @('check', '-Strict', '-Dir', $strict, '-SourceRoot', $unused)
    Assert ($res.Code -eq 1 -and $res.Text -match 'win\.x 沒有程式引用') '只有測試檔（*-test.*）引用的鍵不算有人用' $res.Text
    $missingLang = Join-Path $Work 'strict-missing'
    Copy-Item -LiteralPath $strict -Destination $missingLang -Recurse
    Remove-Item -LiteralPath "$missingLang\server\PL.json"
    $res = Invoke-I18n @('check', '-Strict', '-Dir', $missingLang, '-SourceRoot', $strictSrc)
    Assert ($res.Code -eq 1 -and $res.Text -match 'server：缺 PL\.json') '嚴格模式擋缺語言檔' $res.Text

    Write-Host '[i18n] 匯出'
    $ex = Join-Path $Work 'export'
    $tricky = "a & b 'q' {x} and {x}\n2nd `$HOME \\ end"
    foreach ($p in $parts.Keys) {
        foreach ($c in 'EN', 'CH') {
            $map = [ordered]@{ $parts[$p] = $(if ($p -eq 'common') { "T $c {version}" } else { "v-$c" }) }
            if ($p -eq 'boot') { $map['boot.trick'] = $(if ($c -eq 'CH') { "中文 & {x}／{x}`n第二行 'x'" } else { $tricky.Replace('\n', "`n").Replace('\\', '\') }) }
            if ($p -eq 'boot' -and $c -eq 'EN') { $map['boot.only-en'] = 'english only' }
            if ($p -eq 'boot' -and $c -eq 'CH') { $map['boot.only-en'] = '只有中文' }
            Write-Catalog "$ex\$p\$c.json" $map
        }
    }
    Write-Catalog "$ex\boot\JP.json" ([ordered]@{ 'boot.w' = '日本語' })
    $sh = Join-Path $Work 'mdc-i18n.sh'
    $res = Invoke-I18n @('export-sh', '-Dir', $ex, '-SourceRoot', $noSrc, '-Prefix', 'boot.', '-Out', $sh)
    Assert ($res.Code -eq 0) 'export-sh 成功' $res.Text
    $probe = @'
. "$1"
MDC_LANG=CH mdc_t boot.trick x 'R&D'
printf '|\n'
MDC_LANG=EN mdc_t boot.trick x '\1'
printf '|\n'
MDC_LANG=JP mdc_t boot.only-en
MDC_LANG=JP mdc_t boot.w
MDC_LANG=XX mdc_t boot.w
MDC_LANG=CH mdc_t boot.nope
'@
    $got = (& $BASH -c $probe _ ($sh.Replace('\', '/')) 2>&1 | Out-String).Replace("`r", '')
    $want = "中文 & R&D／R&D`n第二行 'x'`n|`na & b 'q' \1 and \1`n2nd `$HOME \ end`n|`nenglish only`n日本語`nv-EN`n[boot.nope]`n"
    Assert ($got -ceq $want) 'mdc_t：& 與反斜線照字面、重複佔位符都換、JP 缺鍵退 EN、未知語言退 EN、未知鍵顯示 [鍵]' "got:`n$got`nwant:`n$want"
    $bashSyntax = [IO.File]::ReadAllText($sh)
    Assert ($bashSyntax -notmatch '\$\{[A-Za-z_]+(,,|\^\^)|declare -A|mapfile|readarray') 'mdc-i18n.sh 沒有 bash 4 才有的語法'

    $ps = Join-Path $Work 'boot.ps1'
    $res = Invoke-I18n @('export-ps', '-Dir', $ex, '-SourceRoot', $noSrc, '-Prefix', 'boot.', '-Out', $ps)
    Assert ($res.Code -eq 0) 'export-ps 成功' $res.Text
    Assert (-not @([IO.File]::ReadAllBytes($ps) | Where-Object { $_ -ge 0x80 -or $_ -eq 13 }).Count) 'export-ps 輸出是純 ASCII、LF'
    $mdcMsg = $null
    . ([scriptblock]::Create([IO.File]::ReadAllText($ps)))
    $ch = [regex]::Unescape($mdcMsg['CH']['boot.trick'])
    Assert ($ch -ceq "中文 & {x}／{x}`n第二行 'x'") 'export-ps：還原後和原文逐字相同（含換行、單引號）' $ch
    Assert ([regex]::Unescape($mdcMsg['JP']['boot.only-en']) -ceq 'english only') 'export-ps：JP 缺鍵已填 EN'
    Assert (-not $mdcMsg['CH'].ContainsKey('win.x')) 'export-ps：只匯出指定前綴'

    $tsv = Join-Path $Work 'server.tsv'
    $res = Invoke-I18n @('export-tsv', '-Dir', $ex, '-SourceRoot', $noSrc, '-Prefix', 'boot.trick', '-Out', $tsv)
    Assert ($res.Code -eq 0) 'export-tsv 成功' $res.Text
    $rows = @([IO.File]::ReadAllText($tsv) -split "`n" | Where-Object { $_ })
    Assert ($rows.Count -eq 12) 'export-tsv：12 語各一列' ($rows -join "`n")
    $enRow = @($rows | Where-Object { $_.StartsWith("EN`t") })[0]
    Assert ($enRow -ceq "EN`tboot.trick`ta & b 'q' {x} and {x}\n2nd `$HOME \\ end") 'export-tsv：換行寫成 \n、反斜線寫成 \\' $enRow
    $decoded = (& $BASH -c 'printf "%b|" "$(cut -f3 <<< "$1")"' _ $enRow 2>&1 | Out-String).Replace("`r", '').TrimEnd("`n").TrimEnd('|')
    Assert ($decoded -ceq "a & b 'q' {x} and {x}`n2nd `$HOME \ end") 'export-tsv：printf %b 還原後和原文相同' $decoded
} finally {
    Remove-Item -LiteralPath $Work -Recurse -Force -ErrorAction SilentlyContinue
}
if ($script:Failed) { Write-Host "[i18n] $($script:Failed) 項失敗" -ForegroundColor Red; exit 1 }
Write-Host '[i18n] 全部通過'
exit 0
