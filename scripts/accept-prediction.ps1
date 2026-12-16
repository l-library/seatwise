# Prediction API acceptance checks.
# Usage (from repo root, backend on 8080, MySQL healthy, batch ran):
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\accept-prediction.ps1
# The script is read-only against the database and API; it never writes rows.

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
$tmp = Join-Path $env:TEMP 'seatwise-accept-prediction'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$results = New-Object System.Collections.Generic.List[object]

function Check([string]$name, [scriptblock]$probe, $expected) {
    try {
        $actual = & $probe
        $ok = if ($expected -is [string] -and $expected.Contains('*')) { $actual -like $expected } else { $actual -eq $expected }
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

$slot = (MySql "SELECT DATE_FORMAT(MIN(slot_start), '%Y-%m-%dT%H:%i:%sZ') FROM occupancy_prediction WHERE slot_start >= UTC_TIMESTAMP() AND model_version LIKE 'd2-%'").Trim()
$zone = (MySql "SELECT zone_id FROM occupancy_prediction WHERE model_version LIKE 'd2-%' ORDER BY slot_start DESC LIMIT 1").Trim()
if (-not $slot -or -not $zone) { Write-Output 'no prediction rows; start backend and wait for the batch'; exit 1 }

Check 'mysql healthy' { (& $docker inspect --format '{{.State.Health.Status}}' seatwise-mysql-1) } 'healthy'
$artifactDir = 'ml\artifacts'
if (Test-Path 'ml\artifacts\CURRENT_RELEASE') {
    $relative = (Get-Content 'ml\artifacts\CURRENT_RELEASE' -Raw -Encoding UTF8).Trim()
    if ($relative) { $artifactDir = Join-Path 'ml\artifacts' $relative }
}
Check 'model artifacts present' {
    if ((Test-Path (Join-Path $artifactDir 'b1-stay-2026w51-mock.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'b2-noshow-2026w51-mock.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'b3-demand-2026w51.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'b3-demand-persistence.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'b3-demand-2026w51-mock.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd1-occupancy-2026w51.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd1-occupancy-persistence.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd1-occupancy-2026w51-mock.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd2-find-seat-2026w51.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd2-find-seat-persistence.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd2-find-seat-2026w51-mock.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'd3-waste-2026w51-mock.onnx')) -and
        (Test-Path (Join-Path $artifactDir 'feature_contract.json'))) { 'ok' } else { 'missing' }
} 'ok'
Check 'find-seat 30m returns six fields' {
    $r = Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=30" 'STUDENT:u2023011'
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.zone.id -and $doc.slot.start -and $doc.feature_as_of -and
        $doc.model_version -and $doc.band -and $null -ne $doc.coverage -and $doc.context.data_sources -and
        $doc.available -eq $true -and $null -ne $doc.probability) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'
Check 'find-seat 60m uses arrival-time probability' {
    $r30 = Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=30" 'STUDENT:u2023011'
    $r60 = Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=60" 'STUDENT:u2023011'
    $doc30 = $r30.Body | ConvertFrom-Json
    $doc60 = $r60.Body | ConvertFrom-Json
    if ($r30.Code -eq 200 -and $r60.Code -eq 200 -and $doc60.available -eq $true -and
        $null -ne $doc60.probability -and $doc30.probability -eq $doc60.probability) { 'ok' } else { "HTTP $($r60.Code) available=$($doc60.available)" }
} 'ok'
Check 'unknown zone -> 404' {
    (Http "/zones/zn_missing/find-seat-probability?slot_start=$slot&duration_minutes=30" 'STUDENT:u2023011').Code
} '404'
Check 'duration 45 -> 400' {
    (Http "/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=45" 'STUDENT:u2023011').Code
} '400'
Check 'timeline returns D1 quantile points' {
    $from = $slot
    $to = ([datetimeoffset]::Parse($slot).AddHours(2)).UtcDateTime.ToString('yyyy-MM-ddTHH:mm:ssZ')
    $r = Http "/zones/$zone/occupancy-timeline?from=$from&to=$to" 'STUDENT:u2023011'
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.available -eq $true -and $doc.series.Count -ge 4 -and
        $null -ne $doc.series[0].p50 -and $null -ne $doc.series[0].p90) { 'ok' } else { "HTTP $($r.Code) series=$($doc.series.Count)" }
} 'ok'
Check 'operator model list has families' {
    $r = Http '/admin/models' 'OPERATOR:ops-user'
    $doc = $r.Body | ConvertFrom-Json
    $families = @($doc.items | ForEach-Object { $_.family } | Sort-Object -Unique)
    if ($r.Code -eq 200 -and $families.Count -eq 6) { 'ok' } else { "HTTP $($r.Code) families=$($families.Count)" }
} 'ok'
Check 'active model versions exist' {
    (MySql "SELECT COUNT(*) FROM model_version WHERE status='ACTIVE'")
} '6'
Check 'persistence versions exist for switching' {
    (MySql "SELECT COUNT(*) FROM model_version WHERE model_version LIKE '%-persistence'")
} '3'
Check 'mock versions exist for all six families' {
    (MySql "SELECT COUNT(*) FROM model_version WHERE model_version LIKE '%-mock'")
} '6'
Check 'batch rows exist' { [int](MySql "SELECT COUNT(*) FROM occupancy_prediction") -gt 0 } 'True'
Check 'expected waste rows exist' { [int](MySql "SELECT COUNT(*) FROM waste_estimate") -gt 0 } 'True'

Check 'latency p95 under 150ms' {
    $times = 1..30 | ForEach-Object {
        (Measure-Command {
            & curl.exe -s -o NUL "$base/zones/$zone/find-seat-probability?slot_start=$slot&duration_minutes=30" `
                -H 'Authorization: Bearer STUDENT:u2023011'
        }).TotalMilliseconds
    }
    $sorted = $times | Sort-Object
    $p95 = [math]::Round($sorted[28])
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
