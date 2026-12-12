# Week 3 acceptance checks for backend / AI-and-data work.
# Usage (from repo root, backend listening on 8080, MySQL healthy):
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\accept-week3.ps1
# Read-only: no prediction or business rows are written.

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$envMap = @{}
Get-Content (Join-Path $root '.env') | Where-Object { $_ -match '^[A-Z_]+=' } | ForEach-Object {
    $k, $v = $_ -split '=', 2
    $envMap[$k] = $v
}

$docker = 'C:\Program Files\Docker\Docker\resources\bin\docker.exe'
$base = 'http://localhost:8080/api/v1'
$tmp = Join-Path $env:TEMP 'seatwise-accept3'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$results = New-Object System.Collections.Generic.List[object]

function Check([string]$name, [scriptblock]$probe, $expected) {
    try {
        $actual = & $probe
        $ok = if ($expected -is [string] -and $expected.Contains('*')) {
            $actual -like $expected
        } else {
            $actual -eq $expected
        }
        $script:results.Add([pscustomobject]@{ Name = $name; Ok = $ok; Expected = $expected; Actual = $actual })
    } catch {
        $script:results.Add([pscustomobject]@{ Name = $name; Ok = $false; Expected = $expected; Actual = $_.Exception.Message })
    }
}

function MySql([string]$sql) {
    & $docker exec -e "MYSQL_PWD=$($envMap['SEATWISE_MIGRATOR_PASSWORD'])" seatwise-mysql-1 mysql `
        -useatwise_migrator --default-character-set=utf8mb4 -N -B -e $sql seatwise 2>$null
}

function Http([string]$path, [string]$token) {
    $out = Join-Path $tmp 'body.json'
    $code = & curl.exe -s -o $out -w '%{http_code}' "$base$path" -H "Authorization: Bearer $token"
    $text = if (Test-Path $out) { Get-Content $out -Raw -Encoding UTF8 } else { '' }
    return [pscustomobject]@{ Code = [int]$code; Body = $text }
}

$slot = (MySql "SELECT DATE_FORMAT(MIN(slot_start), '%Y-%m-%dT%H:%i:%sZ') FROM occupancy_prediction WHERE slot_start >= UTC_TIMESTAMP()").Trim()
$zone = (MySql "SELECT zone_id FROM occupancy_prediction ORDER BY slot_start DESC LIMIT 1").Trim()
if (-not $slot -or -not $zone) { Write-Output 'no prediction rows; start backend and wait for the batch'; exit 1 }

Check 'mysql healthy' { (& $docker inspect --format '{{.State.Health.Status}}' seatwise-mysql-1) } 'healthy'
Check 'prediction table exists' { (MySql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='seatwise' AND table_name='occupancy_prediction'") } '1'
Check 'onnx artifacts present' {
    if ((Test-Path 'ml\models\d2_find_seat.onnx') -and (Test-Path 'ml\models\b3_demand.onnx') -and (Test-Path 'ml\models\parity.json')) { 'ok' } else { 'missing' }
} 'ok'
Check 'quality report has 12 records' { ((Get-Content 'ml\reports\quality.json' -Raw -Encoding UTF8 | ConvertFrom-Json).records).Count } '12'
Check 'backtest gates pass' {
    $report = Get-Content 'ml\reports\backtest.json' -Raw -Encoding UTF8 | ConvertFrom-Json
    $failed = @($report.gates.PSObject.Properties | Where-Object { -not $_.Value })
    if ($failed.Count -eq 0) { 'ok' } else { $failed.Name -join ',' }
} 'ok'
Check 'find-seat 30m returns six fields' {
    $r = Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=30" 'STUDENT:u2023011'
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.zone.id -and $doc.slot.start -and $doc.feature_as_of -and
        $doc.model_version -and $doc.band -and $null -ne $doc.coverage -and $doc.context.data_sources) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'
Check 'find-seat 60m composes window' {
    $r = Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=60" 'STUDENT:u2023011'
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.available -eq $true -and $null -ne $doc.probability) { 'ok' } else { "HTTP $($r.Code) available=$($doc.available)" }
} 'ok'
Check 'unknown zone -> 404' {
    (Http "/zones/zn_missing/find-seat-probability?slot_start=$slot&duration_minutes=30" 'STUDENT:u2023011').Code
} '404'
Check 'duration 45 -> 400' {
    (Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=45" 'STUDENT:u2023011').Code
} '400'
Check 'batch rows exist' { [int](MySql "SELECT COUNT(*) FROM occupancy_prediction") -gt 0 } 'True'

Check 'latency p95 under 150ms' {
    $times = 1..20 | ForEach-Object {
        (Measure-Command {
            & curl.exe -s -o NUL "$base/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=30" `
                -H 'Authorization: Bearer STUDENT:u2023011'
        }).TotalMilliseconds
    }
    $sorted = $times | Sort-Object
    $p95 = [math]::Round($sorted[18])
    if ($p95 -lt 150) { "ok p95=${p95}ms" } else { "slow p95=${p95}ms" }
} 'ok p95*'

$results | Format-Table -AutoSize Name, Ok, Expected, Actual
$failed = @($results | Where-Object { -not $_.Ok })
Write-Output ''
if ($failed.Count -eq 0) {
    Write-Output "PASS: $($results.Count)/$($results.Count) checks"
    exit 0
}
Write-Output "FAIL: $($failed.Count)/$($results.Count) checks failed"
exit 1
