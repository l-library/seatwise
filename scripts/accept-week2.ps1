# Week 2 acceptance checks for backend / AI-and-data work.
# Usage (from repo root, backend already listening on 8080):
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\accept-week2.ps1
# Read-only: no business data is written (one invalid policy draft is posted, which is rejected).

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
$tmp = Join-Path $env:TEMP 'seatwise-accept'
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

function Http([string]$method, [string]$path, [string]$token, [string]$bodyFile) {
    $out = Join-Path $tmp 'body.json'
    $curlArgs = @('-s', '-o', $out, '-w', '%{http_code}', '-X', $method, "$base$path")
    if ($token) { $curlArgs += @('-H', "Authorization: Bearer $token") }
    if ($bodyFile) { $curlArgs += @('-H', 'Content-Type: application/json', '--data-binary', "@$bodyFile") }
    $code = & curl.exe @curlArgs
    $text = if (Test-Path $out) { Get-Content $out -Raw -Encoding UTF8 } else { '' }
    return [pscustomobject]@{ Code = [int]$code; Body = $text }
}

Check 'mysql healthy' { (& $docker inspect --format '{{.State.Health.Status}}' seatwise-mysql-1) } 'healthy'
Check 'flyway max version' { (MySql "SELECT version FROM flyway_schema_history WHERE success=1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1") } '14'
Check 'no failed flyway migration' { (MySql "SELECT COUNT(*) FROM flyway_schema_history WHERE success=0") } '0'
Check 'base table count' { (MySql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='seatwise' AND table_type='BASE TABLE'") } '18'
Check 'view count' { (MySql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='seatwise' AND table_type='VIEW'") } '2'

Check 'prediction account cannot write booking' {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    & $docker exec -e "MYSQL_PWD=$($envMap['SEATWISE_RO_PASSWORD'])" seatwise-mysql-1 mysql `
        -useatwise_ro -e "INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state) VALUES ('ro_probe',1,'2030-01-01 00:00:00','2030-01-01 01:00:00','FINISHED')" seatwise 2>$null | Out-Null
    $exit = $LASTEXITCODE
    $ErrorActionPreference = $previous
    $rows = MySql "SELECT COUNT(*) FROM booking WHERE user_id='ro_probe'"
    if ($exit -ne 0 -and $rows -eq '0') { 'denied' } else { "exit=$exit rows=$rows" }
} 'denied'

Check 'app account cannot write prediction table' {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    & $docker exec -e "MYSQL_PWD=$($envMap['SEATWISE_WRITE_PASSWORD'])" seatwise-mysql-1 mysql `
        -useatwise_app -e "INSERT INTO occupancy_prediction (zone_id, slot_start, duration_minutes, model_version, feature_as_of, band, coverage) VALUES ('zprobe','2030-01-01 00:00:00',30,'m','2030-01-01 00:00:00','HIGH',0.9)" seatwise 2>$null | Out-Null
    $exit = $LASTEXITCODE
    $ErrorActionPreference = $previous
    $rows = MySql "SELECT COUNT(*) FROM occupancy_prediction WHERE zone_id='zprobe'"
    if ($exit -ne 0 -and $rows -eq '0') { 'denied' } else { "exit=$exit rows=$rows" }
} 'denied'

Check 'no token -> 401' { (Http GET '/credit/account' $null $null).Code } 401
Check 'student on admin -> 403' { (Http GET '/admin/overview' 'STUDENT:u2023011' $null).Code } 403

Check 'credit account readable' {
    $r = Http GET '/credit/account' 'STUDENT:u2023011' $null
    if ($r.Code -ne 200) { "HTTP $($r.Code)" } elseif ($null -ne ($r.Body | ConvertFrom-Json).score) { 'ok' } else { 'no score' }
} 'ok'

Check 'five credit rules' {
    $r = Http GET '/credit/rules' 'STUDENT:u2023011' $null
    (@(($r.Body | ConvertFrom-Json).items) | Measure-Object).Count
} 5

Check 'ledger entries carry score_after' {
    $r = Http GET '/credit/ledger' 'STUDENT:u2023011' $null
    $first = @(($r.Body | ConvertFrom-Json).items)[0]
    if ($first -and $null -ne $first.score_after -and $null -ne $first.rule_code) { 'ok' } else { 'missing fields' }
} 'ok'

Check 'ledger ids use cle_ prefix' {
    $r = Http GET '/credit/ledger' 'STUDENT:u2023011' $null
    $first = @(($r.Body | ConvertFrom-Json).items)[0]
    if ($first -and $first.id -like 'cle_*') { 'ok' } else { "id=$($first.id)" }
} 'ok'

Check 'policy current hides params from student' {
    $r = Http GET '/policies/current' 'STUDENT:u2023011' $null
    $doc = $r.Body | ConvertFrom-Json
    if ($doc.public_params -and -not $doc.params) { 'ok' } else { 'leaked params' }
} 'ok'

Check 'policy current shows params to admin' {
    $r = Http GET '/policies/current' 'ADMIN:admin' $null
    if (($r.Body | ConvertFrom-Json).params) { 'ok' } else { 'missing params' }
} 'ok'

$badPolicy = Join-Path $tmp 'bad-policy.json'
'{"params": {"grace_period_minutes": 45}, "reason": "acceptance out of range"}' | Set-Content -Encoding ascii $badPolicy
Check 'out-of-range policy -> 400 POLICY_PARAM_OUT_OF_RANGE' {
    $r = Http POST '/policies' 'ADMIN:admin' $badPolicy
    $code = ($r.Body | ConvertFrom-Json).code
    "HTTP $($r.Code) $code"
} 'HTTP 400 POLICY_PARAM_OUT_OF_RANGE'

Check 'policy status uses contract enum' {
    $r = Http GET '/policies' 'ADMIN:admin' $null
    $allowed = @('DRAFT', 'ACTIVE', 'RETIRED')
    $bad = @()
    foreach ($item in @(($r.Body | ConvertFrom-Json).items)) {
        if ($allowed -notcontains $item.status) { $bad += $item.status }
    }
    if ($bad.Count -eq 0) { 'ok' } else { ($bad -join ',') }
} 'ok'

$activateBody = Join-Path $tmp 'activate.json'
'{"reason": "acceptance", "confirm": true}' | Set-Content -Encoding ascii $activateBody
Check 'activate without Idempotency-Key -> 400' {
    $r = Http POST '/policies/1/activate' 'ADMIN:admin' $activateBody
    if ($r.Code -eq 400 -and ($r.Body | ConvertFrom-Json).code -eq 'VALIDATION_FAILED') { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'

Check 'overview returns metrics' {
    $r = Http GET '/admin/overview?from=2026-12-06&to=2026-12-08' 'ADMIN:admin' $null
    $count = (@(($r.Body | ConvertFrom-Json).metrics) | Measure-Object).Count
    if ($count -ge 1) { 'ok' } else { "metrics=$count" }
} 'ok'

Check 'utilization csv headers' {
    $hdr = Join-Path $tmp 'headers.txt'
    & curl.exe -s -o NUL -D $hdr "$base/admin/reports/utilization?from=2026-12-06&to=2026-12-08&format=csv" `
        -H 'Authorization: Bearer ADMIN:admin'
    $text = Get-Content $hdr -Raw
    if ($text -match 'X-Row-Count' -and $text -match 'Content-Disposition') { 'ok' } else { 'headers missing' }
} 'ok'

Check 'waste report returns rows' {
    $r = Http GET '/admin/reports/waste?from=2026-12-06&to=2026-12-08' 'ADMIN:admin' $null
    $doc = $r.Body | ConvertFrom-Json
    if ($doc.rows -and $doc.report_key -eq 'waste') { 'ok' } else { 'missing rows' }
} 'ok'

Check 'violation report grouped by zone' {
    $r = Http GET '/admin/reports/violation?from=2026-12-06&to=2026-12-08&group_by=zone' 'ADMIN:admin' $null
    $doc = $r.Body | ConvertFrom-Json
    if ($doc.rows[0].zone_id -and $null -ne $doc.rows[0].violation_count) { 'ok' } else { 'missing columns' }
} 'ok'

Check 'latency p95 under 300ms' {
    $times = 1..30 | ForEach-Object {
        (Measure-Command { & curl.exe -s -o NUL "$base/credit/account" -H 'Authorization: Bearer STUDENT:u2023011' }).TotalMilliseconds
    }
    $sorted = $times | Sort-Object
    $p95 = [math]::Round($sorted[28])
    if ($p95 -lt 300) { "ok p95=${p95}ms" } else { "slow p95=${p95}ms" }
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
