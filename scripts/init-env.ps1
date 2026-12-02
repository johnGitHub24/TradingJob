# TradingJob — 產生／檢查 .env（EOS 機密與 .env SOP）
#
# 【職責】 由 env.example 產生本機 `.env`；補齊新增變數；-Check 時只驗證不寫檔。
# 【技巧】 隨機值用 System.Security.Cryptography.RandomNumberGenerator（非 Get-Random）；
#          絕不把機密值印到 Console／log，只印 key 名稱。
# 【概念】 `.env` 是隱藏檔，被 .gitignore 的 `.*` 擋掉；env.example 非隱藏、進 git、只放佔位。
#
# 用法：
#   .\scripts\init-env.ps1            # 無 .env → 產生；已有 → 只補缺的 key（不覆寫）
#   .\scripts\init-env.ps1 -Force     # 重新產生（會覆寫！舊金鑰加密的資料將無法解密）
#   .\scripts\init-env.ps1 -Check     # 只檢查：缺 key／仍是 __REQUIRED__ → exit 1
#   . .\scripts\init-env.ps1; Import-DotEnv   # 其他腳本載入 .env 到本程序環境變數

[CmdletBinding()]
param(
    [switch]$Force,
    [switch]$Check
)

$ErrorActionPreference = 'Stop'

function Get-ProjectRoot {
    # scripts/ 的上一層就是專案根（.env 與 env.example 所在）
    Split-Path $PSScriptRoot -Parent
}

function New-RandomValue {
    param([string]$Marker)
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        switch ($Marker) {
            '__GENERATE_B64_32__' {
                $b = New-Object byte[] 32; $rng.GetBytes($b); return [Convert]::ToBase64String($b)
            }
            '__GENERATE_HEX_32__' {
                $b = New-Object byte[] 32; $rng.GetBytes($b)
                return (($b | ForEach-Object { $_.ToString('x2') }) -join '')
            }
            '__GENERATE_PASSWORD__' {
                $chars = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789'
                $b = New-Object byte[] 32; $rng.GetBytes($b)
                return -join ($b | ForEach-Object { $chars[$_ % $chars.Length] })
            }
            default { return $Marker }
        }
    } finally { $rng.Dispose() }
}

function Read-EnvLines {
    param([string]$Path)
    Get-Content -LiteralPath $Path -Encoding UTF8 | Where-Object { $_ -match '^\s*[A-Za-z_][A-Za-z0-9_]*\s*=' }
}

function Import-DotEnv {
    <#
      把 .env 的 KEY=VALUE 載入目前程序的環境變數（已存在的環境變數不覆蓋，維持「OS 環境變數優先」）。
    #>
    param([string]$Path = (Join-Path (Get-ProjectRoot) '.env'))
    if (-not (Test-Path -LiteralPath $Path)) { return }
    foreach ($line in (Read-EnvLines $Path)) {
        $k, $v = $line -split '=', 2
        $k = $k.Trim(); $v = $v.Trim().Trim('"').Trim("'")
        if (-not [Environment]::GetEnvironmentVariable($k, 'Process')) {
            [Environment]::SetEnvironmentVariable($k, $v, 'Process')
        }
    }
}

function Invoke-InitEnv {
    $root = Get-ProjectRoot
    $example = Join-Path $root 'env.example'
    $target = Join-Path $root '.env'
    if (-not (Test-Path -LiteralPath $example)) { throw "找不到 env.example：$example" }

    $exampleLines = Get-Content -LiteralPath $example -Encoding UTF8
    $exists = Test-Path -LiteralPath $target

    if ($Check) {
        if (-not $exists) { Write-Host "[init-env] 缺少 .env → 先跑 .\scripts\init-env.ps1" -ForegroundColor Red; exit 1 }
        $have = @{}
        foreach ($l in (Read-EnvLines $target)) { $k, $v = $l -split '=', 2; $have[$k.Trim()] = $v.Trim() }
        $bad = @()
        foreach ($l in (Read-EnvLines $example)) {
            $k = ($l -split '=', 2)[0].Trim()
            if (-not $have.ContainsKey($k) -or [string]::IsNullOrWhiteSpace($have[$k]) -or $have[$k] -eq '__REQUIRED__' -or $have[$k] -like '__GENERATE_*') { $bad += $k }
        }
        if ($bad.Count -gt 0) { Write-Host "[init-env] 缺漏／未填：$($bad -join ', ')" -ForegroundColor Red; exit 1 }
        Write-Host '[init-env] OK（.env 齊全）' -ForegroundColor Green
        return
    }

    if (-not $exists -or $Force) {
        $out = foreach ($l in $exampleLines) {
            if ($l -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
                "$($Matches[1])=$(New-RandomValue $Matches[2].Trim())"
            } else { $l }
        }
        [System.IO.File]::WriteAllLines($target, [string[]]$out, (New-Object System.Text.UTF8Encoding($false)))
        Write-Host "[init-env] 已產生 .env（不進 git）。需手填：" -ForegroundColor Green
    } else {
        # 已有 .env：只補 example 新增而 .env 缺少的 key，既有值一律不動
        $have = @{}
        foreach ($l in (Read-EnvLines $target)) { $have[($l -split '=', 2)[0].Trim()] = $true }
        $add = @()
        foreach ($l in (Read-EnvLines $example)) {
            if ($l -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$' -and -not $have.ContainsKey($Matches[1])) {
                $add += "$($Matches[1])=$(New-RandomValue $Matches[2].Trim())"
                Write-Host "[init-env] 補上新 key：$($Matches[1])"
            }
        }
        if ($add.Count -gt 0) { Add-Content -LiteralPath $target -Value $add -Encoding UTF8 }
        else { Write-Host '[init-env] .env 已存在且齊全，未變更。' }
    }

    foreach ($l in (Read-EnvLines $target)) {
        $k, $v = $l -split '=', 2
        if ($v.Trim() -eq '__REQUIRED__') { Write-Host "  - $($k.Trim())  ← 請填入真實值" -ForegroundColor Yellow }
    }
}

# 被 dot-source（. .\init-env.ps1）時只定義函式；直接執行才跑主流程
if ($MyInvocation.InvocationName -ne '.') { Invoke-InitEnv }
