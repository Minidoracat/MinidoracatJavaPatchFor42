# i18n.ps1 — 安裝器字串目錄（i18n/installer/<part>/<CODE>.json）的檢查與匯出。build-client.ps1／build.ps1 會呼叫。
#   check [-Strict] [-ShowWide]            格式、鍵集、佔位符、按鍵字母、母語自稱、行寬、程式引用（-ShowWide 逐行列出超寬的行）
#   export-ps  -Prefix boot. -Out <檔>     PowerShell 表（非英數空白一律 \uXXXX，執行時 [regex]::Unescape）
#   export-sh  -Prefix boot.,nix.sh. -Out  bash 3.2 相容的 mdc_t 函式
#   export-tsv -Prefix server. -Out <檔>   CODE<TAB>key<TAB>value（值的 \ 與換行寫成 \\、\n）
# 匯出時每個語言都先填 EN 再疊該語言，執行端不必再退回 EN。
#Requires -Version 7
param(
    [Parameter(Mandatory, Position = 0)][ValidateSet('check', 'export-ps', 'export-sh', 'export-tsv')][string]$Command,
    [switch]$Strict,
    [switch]$ShowWide,
    [string[]]$Prefix,
    [string]$Out,
    [string]$Dir = (Join-Path $PSScriptRoot '..\i18n\installer'),
    # 掃描程式引用的根目錄（測試時指到暫存資料夾）
    [string[]]$SourceRoot = @('deploy-client', 'patcher\installer-java', 'deploy' | ForEach-Object { Join-Path $PSScriptRoot "..\$_" })
)
$ErrorActionPreference = 'Stop'
$CODES = @('CH', 'CN', 'EN', 'JP', 'KO', 'RU', 'ES', 'PTBR', 'TR', 'FR', 'PL', 'DE')
$PARTS = [ordered]@{
    common = '^(lang|menu|status|plan|variant|progress|done|err|removeall|memory|module|common)\.'
    win    = '^win\.'
    nix    = '^nix\.'
    server = '^server\.'
    boot   = '^boot\.'
}
$KEY = '^[a-z0-9-]+(\.[a-z0-9-]+)+$'
$PLACEHOLDER = '\{([a-z][a-z0-9]*)\}'
$ZERO_WIDTH = @('path', 'detail', 'command', 'file', 'got', 'want', 'url')
# 不計寬的佔位符後面只能接行尾，或最多 3 個標點（例如「）」「).」「):」）
$ZERO_WIDTH_TAIL = '\{(?:' + ($ZERO_WIDTH -join '|') + ')\}(?!(?:\s*\p{P}){0,3}\s*$)'
$MAX_WIDTH = 72
$DYNAMIC = '^module\.name\.'

$script:Errors = [System.Collections.Generic.List[string]]::new()
$script:Warnings = 0
function Add-Error([string]$m) { $script:Errors.Add($m) }

function Read-Catalog([string]$file) {
    $rel = [IO.Path]::GetRelativePath($Dir, $file)
    $bytes = [IO.File]::ReadAllBytes($file)
    if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) { Add-Error "$rel：不可有 BOM" }
    if ($bytes -contains 13) { Add-Error "$rel：不可有 CR（要 LF）" }
    $text = [Text.UTF8Encoding]::new($false, $true).GetString($bytes).TrimStart([char]0xFEFF).Replace("`r", '')
    $lines = $text -split "`n"
    $map = [ordered]@{}
    if ($lines.Count -lt 3 -or $lines[0] -ne '{' -or $lines[-1] -ne '' -or $lines[-2] -ne '}') {
        Add-Error "$rel：第一行要是 {、最後一行要是 }，結尾要有換行"
        return $map
    }
    $prev = $null
    for ($i = 1; $i -le $lines.Count - 3; $i++) {
        $line = $lines[$i]
        $last = $i -eq $lines.Count - 3
        $m = [regex]::Match($line, '^  "([^"]+)": ("(?:[^"\\]|\\["\\n])*")(,?)$')
        if (-not $m.Success) { Add-Error "$rel：第 $($i + 1) 行不是「  ""鍵"": ""值"",」格式（值只能用 \n \"" \\ 跳脫）"; continue }
        $k = $m.Groups[1].Value
        if ($last -and $m.Groups[3].Value) { Add-Error "$rel：最後一個鍵後面不可有逗號" }
        if (-not $last -and -not $m.Groups[3].Value) { Add-Error "$rel：第 $($i + 1) 行少了逗號" }
        if ($k -cnotmatch $KEY) { Add-Error "$rel：鍵 $k 只能用小寫英數、- 與 .（至少兩段）" }
        if ($null -ne $prev -and [string]::CompareOrdinal($prev, $k) -ge 0) { Add-Error "$rel：鍵沒有依序排序或重複：$prev → $k" }
        $prev = $k
        $map[$k] = [string]($m.Groups[2].Value | ConvertFrom-Json)
    }
    return $map
}

function Get-Width([string]$line) {
    $w = 0
    for ($i = 0; $i -lt $line.Length; $i++) {
        $c = [int]$line[$i]
        if ($c -ge 0xD800 -and $c -le 0xDBFF) { $w += 2; $i++; continue }
        $wide = ($c -ge 0x1100 -and $c -le 0x115F) -or ($c -ge 0x2E80 -and $c -le 0x303E) -or ($c -ge 0x3041 -and $c -le 0x33FF) -or
            ($c -ge 0x3400 -and $c -le 0x4DBF) -or ($c -ge 0x4E00 -and $c -le 0x9FFF) -or ($c -ge 0xA000 -and $c -le 0xA4CF) -or
            ($c -ge 0xAC00 -and $c -le 0xD7A3) -or ($c -ge 0xF900 -and $c -le 0xFAFF) -or ($c -ge 0xFE30 -and $c -le 0xFE4F) -or
            ($c -ge 0xFF00 -and $c -le 0xFF60) -or ($c -ge 0xFFE0 -and $c -le 0xFFE6)
        $w += if ($wide) { 2 } else { 1 }
    }
    return $w
}

function Get-Placeholders([string]$v) { @([regex]::Matches($v, $PLACEHOLDER) | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique) -join ',' }
function Get-BracketKeys([string]$v) { @([regex]::Matches($v, '\[[A-Z0-9]\]') | ForEach-Object { $_.Value }) -join '' }

# 讀進所有 part 與語言：$catalog[part][code] = ordered map
function Read-All {
    $catalog = [ordered]@{}
    foreach ($part in $PARTS.Keys) {
        $pd = Join-Path $Dir $part
        if (-not (Test-Path -LiteralPath $pd -PathType Container)) {
            if ($Strict) { Add-Error "$part：嚴格模式要有這個 part" }
            continue
        }
        $catalog[$part] = [ordered]@{}
        foreach ($f in Get-ChildItem -LiteralPath $pd -Filter '*.json' -File) {
            $code = $f.BaseName
            if ($code -cnotin $CODES) { Add-Error "$part/$($f.Name)：不是 12 語代碼之一"; continue }
            $catalog[$part][$code] = Read-Catalog $f.FullName
        }
    }
    return $catalog
}

function Test-Catalog($catalog) {
    $allEn = @{}
    foreach ($part in $catalog.Keys) {
        $langs = $catalog[$part]
        $need = if ($Strict) { $CODES } else { @('EN', 'CH') }
        foreach ($code in $need) { if (-not $langs.Contains($code)) { Add-Error "$part：缺 $code.json" } }
        if (-not $langs.Contains('EN')) { continue }
        $en = $langs['EN']
        foreach ($k in $en.Keys) {
            if ($k -notmatch $PARTS[$part]) { Add-Error "$part/EN.json：鍵 $k 的前綴不屬於 $part" }
            $allEn[$k] = $en[$k]
        }
        foreach ($code in $langs.Keys) {
            $map = $langs[$code]
            $where = "$part/$code.json"
            $mustMatch = $Strict -or $code -eq 'CH'
            foreach ($k in $en.Keys) { if ($mustMatch -and -not $map.Contains($k)) { Add-Error "$where：缺鍵 $k" } }
            foreach ($k in $map.Keys) {
                if (-not $en.Contains($k)) { Add-Error "$where：EN 沒有的鍵 $k"; continue }
                $v = $map[$k]
                if ($v -match '[\x00-\x09\x0B-\x1F\x7F]') { Add-Error "$where：$k 有 tab 或控制字元" }
                if (($v -creplace $PLACEHOLDER, '') -match '[{}]') { Add-Error "$where：$k 有佔位符以外的大括號" }
                if ((Get-Placeholders $v) -cne (Get-Placeholders $en[$k])) { Add-Error "$where：$k 的佔位符和 EN 不同（$(Get-Placeholders $v) ≠ $(Get-Placeholders $en[$k])）" }
                if ((Get-BracketKeys $v) -cne (Get-BracketKeys $en[$k])) { Add-Error "$where：$k 的按鍵 [X] 和 EN 不同（按鍵字母不翻）" }
                if ($k -like 'lang.name.*' -and $v -cne $en[$k]) { Add-Error "$where：$k 是母語自稱，要和 EN 相同" }
                foreach ($line in $v -split "`n") {
                    if ([regex]::IsMatch($line, $ZERO_WIDTH_TAIL)) { Add-Error "$where：$k 的不計寬佔位符（$($ZERO_WIDTH -join '、')）後面還有文字，要放在行尾" }
                    $plain = [regex]::Replace($line, $PLACEHOLDER, { param($m) if ($m.Groups[1].Value -in $ZERO_WIDTH) { '' } else { $m.Value } })
                    $w = Get-Width $plain
                    if ($w -gt $MAX_WIDTH) {
                        if ($Strict) { Add-Error "$where：$k 有一行 $w 欄，超過 $MAX_WIDTH（用 \n 斷行）" }
                        else {
                            $script:Warnings++
                            if ($ShowWide) { Write-Host "[i18n] 警告 $where：$k 有一行 $w 欄，超過 $MAX_WIDTH（用 \n 斷行）" }
                        }
                    }
                }
            }
        }
    }
    # 程式引用：完整的字面鍵（單或雙引號）；module.name.<id> 是唯一動態拼接。測試檔（*-test.*）不算引用，
    # 否則只剩測試在用的死鍵也能過嚴格模式
    $prefixes = '(?:lang|menu|status|plan|variant|progress|done|err|removeall|memory|module|common|win|nix|server|boot)'
    $used = @{}
    foreach ($root in $SourceRoot) {
        if (-not (Test-Path -LiteralPath $root)) { continue }
        foreach ($f in Get-ChildItem -LiteralPath $root -Recurse -File -Include '*.ps1', '*.java', '*.sh', '*.command') {
            if ($f.Name -like '*-test.*') { continue }
            $text = [IO.File]::ReadAllText($f.FullName)
            # 先用寬鬆的字元集抓（前綴也不分大小寫），鍵名打錯大小寫或底線才不會被靜默略過；
            # CultureInvariant：土耳其語文化下 I 和 i 不算同一個字母，前綴會漏抓
            foreach ($m in [regex]::Matches($text, "['""]((?i:$prefixes)\.[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*)['""]", [Text.RegularExpressions.RegexOptions]::CultureInvariant)) {
                $k = $m.Groups[1].Value
                if ($k -cnotmatch $KEY) { Add-Error "$($f.Name)：引用的鍵 $k 只能用小寫英數、- 與 ."; continue }
                $used[$k] = $true
                $partOfKey = @($PARTS.Keys | Where-Object { $k -match $PARTS[$_] })[0]
                if ($catalog.Contains($partOfKey) -and -not $allEn.ContainsKey($k)) { Add-Error "$($f.Name)：引用了 EN 沒有的鍵 $k" }
            }
        }
    }
    if ($Strict) {
        foreach ($k in $allEn.Keys) { if ($k -notmatch $DYNAMIC -and -not $used.ContainsKey($k)) { Add-Error "EN：鍵 $k 沒有程式引用" } }
    }
}

function Get-Merged($catalog, [string[]]$prefixes) {
    $merged = [ordered]@{}
    foreach ($code in $CODES) {
        $t = [ordered]@{}
        foreach ($part in $catalog.Keys) {
            $en = $catalog[$part]['EN']
            if (-not $en) { continue }
            $own = $catalog[$part][$code]
            foreach ($k in $en.Keys) {
                if (-not @($prefixes | Where-Object { $k.StartsWith($_, [StringComparison]::Ordinal) }).Count) { continue }
                $t[$k] = if ($own -and $own.Contains($k)) { $own[$k] } else { $en[$k] }
            }
        }
        $merged[$code] = $t
    }
    return $merged
}

function Write-Out([string]$content) {
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($Out))) | Out-Null
    [IO.File]::WriteAllText($Out, $content.Replace("`r`n", "`n"), [Text.UTF8Encoding]::new($false))
}

$catalog = Read-All
Test-Catalog $catalog
if ($script:Errors.Count) {
    $script:Errors | ForEach-Object { Write-Host "[i18n] $_" -ForegroundColor Red }
    Write-Host "[i18n] $($script:Errors.Count) 個錯誤" -ForegroundColor Red
    exit 1
}
if ($Command -eq 'check') {
    $mode = if ($Strict) { '嚴格' } else { '一般' }
    $note = if ($script:Warnings) { "；$($script:Warnings) 行超過 $MAX_WIDTH 欄（嚴格模式才擋）" } else { '' }
    Write-Host "[i18n] 檢查通過（$mode 模式，$(@($catalog.Keys) -join '、')$note）"
    exit 0
}
# pwsh -File 把 a.,b. 當成一個字串傳進來：逗號在這裡拆
$Prefix = @($Prefix | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
if (-not $Prefix -or -not $Out) { Write-Host '[i18n] 匯出要 -Prefix 與 -Out' -ForegroundColor Red; exit 2 }
$merged = Get-Merged $catalog $Prefix
$sb = [Text.StringBuilder]::new()
switch ($Command) {
    'export-ps' {
        [void]$sb.AppendLine('# @I18N_PS begin (generated by scripts/i18n.ps1 from i18n/installer; do not edit)')
        [void]$sb.AppendLine('$mdcMsg = @{')
        foreach ($code in $merged.Keys) {
            [void]$sb.AppendLine("    '$code' = @{")
            foreach ($k in $merged[$code].Keys) {
                $v = [regex]::Replace($merged[$code][$k], '[^A-Za-z0-9 ]', { param($m) '\u{0:x4}' -f [int][char]$m.Value })
                [void]$sb.AppendLine("        '$k' = '$v'")
            }
            [void]$sb.AppendLine('    }')
        }
        [void]$sb.AppendLine('}')
        [void]$sb.Append('# @I18N_PS end')
    }
    'export-sh' {
        [void]$sb.AppendLine('# @I18N_SH begin (generated by scripts/i18n.ps1 from i18n/installer; do not edit)')
        [void]$sb.AppendLine('mdc_t_raw() {')
        [void]$sb.AppendLine('    case "$1:$2" in')
        foreach ($code in $merged.Keys) {
            foreach ($k in $merged[$code].Keys) {
                $v = $merged[$code][$k].Replace("'", "'\''")
                [void]$sb.AppendLine("        '${code}:$k') printf '%s' '$v' ;;")
            }
        }
        [void]$sb.AppendLine('    esac')
        [void]$sb.AppendLine('}')
        # 佔位符用前後綴切開代換：不用 ${s//x/y}，bash 5.2 會把替換字串裡的 & 展開成比對到的文字
        [void]$sb.AppendLine(@'
mdc_t() {
    _mdc_k="$1"
    shift
    _mdc_s="$(mdc_t_raw "${MDC_LANG:-EN}" "$_mdc_k")"
    [ -n "$_mdc_s" ] || _mdc_s="$(mdc_t_raw EN "$_mdc_k")"
    [ -n "$_mdc_s" ] || _mdc_s="[$_mdc_k]"
    while [ $# -ge 2 ]; do
        _mdc_r=""
        while :; do
            case "$_mdc_s" in
                *"{$1}"*)
                    _mdc_r="$_mdc_r${_mdc_s%%"{$1}"*}$2"
                    _mdc_s="${_mdc_s#*"{$1}"}"
                    ;;
                *) break ;;
            esac
        done
        _mdc_s="$_mdc_r$_mdc_s"
        shift 2
    done
    printf '%s\n' "$_mdc_s"
}
'@.TrimEnd())
        [void]$sb.Append("`n# @I18N_SH end")
    }
    'export-tsv' {
        foreach ($code in $merged.Keys) {
            foreach ($k in $merged[$code].Keys) {
                $v = $merged[$code][$k].Replace('\', '\\').Replace("`n", '\n')
                [void]$sb.Append("$code`t$k`t$v`n")
            }
        }
    }
}
Write-Out ($sb.ToString() + $(if ($Command -eq 'export-tsv') { '' } else { "`n" }))
exit 0
