# Week 4 backend acceptance checks.
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\accept-week4.ps1
# The backend must be running with legacy tokens enabled for local acceptance.
# The script requires the V24 migrations, the demo report, and KTH_FAKE log rows.
# It temporarily turns prediction off, checks /health, and restores the flag.

param(
    [string]$BaseUrl = 'http://localhost:8080/api/v1',
    [string]$MysqlContainer = 'seatwise-mysql-1'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$envMap = @{}
Get-Content (Join-Path $root '.env') | Where-Object { $_ -match '^[A-Z_]+=' } | ForEach-Object {
    $k, $v = $_ -split '=', 2
    $envMap[$k] = $v
}

$docker = 'C:\Program Files\Docker\Docker\resources\bin\docker.exe'
$base = $BaseUrl.TrimEnd('/')
$tmp = Join-Path $env:TEMP 'seatwise-accept-week4'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$results = New-Object System.Collections.Generic.List[object]
$admin = 'ADMIN:admin-1'
$operator = 'OPERATOR:ops-1'

function Check([string]$name, [scriptblock]$probe, $expected) {
    try {
        $actual = & $probe
        $ok = if ($expected -is [string] -and $expected.Contains('*')) {
            $actual -like $expected
        } else {
            $actual -eq $expected
        }
        $script:results.Add([pscustomobject]@{
            Name = $name
            Ok = $ok
            Expected = $expected
            Actual = $actual
        })
    } catch {
        $script:results.Add([pscustomobject]@{
            Name = $name
            Ok = $false
            Expected = $expected
            Actual = $_.Exception.Message
        })
    }
}

function MySql([string]$sql) {
    & $docker exec -e "MYSQL_PWD=$($envMap['SEATWISE_MIGRATOR_PASSWORD'])" $MysqlContainer mysql `
        -useatwise_migrator --default-character-set=utf8mb4 -N -B -e $sql seatwise 2>$null
}

function Http(
        [string]$method,
        [string]$path,
        [string]$token,
        [string]$body) {
    $out = Join-Path $tmp 'body.json'
    $bodyFile = Join-Path $tmp 'request.json'
    $curlArgs = @('-s', '-o', $out, '-w', '%{http_code}', '-X', $method, "$base$path")
    if ($token) {
        $curlArgs += @('-H', "Authorization: Bearer $token")
    }
    if ($body) {
        [System.IO.File]::WriteAllText($bodyFile, $body, [System.Text.Encoding]::ASCII)
        $curlArgs += @('-H', 'Content-Type: application/json', '--data-binary', "@$bodyFile")
    }
    $code = & curl.exe @curlArgs
    $text = if (Test-Path $out) { Get-Content $out -Raw -Encoding UTF8 } else { '' }
    return [pscustomobject]@{ Code = [int]$code; Body = $text }
}

$originalPrediction = $null
$originalHealthStatus = $null

Check 'mysql healthy' { (& $docker inspect --format '{{.State.Health.Status}}' $MysqlContainer) } 'healthy'
Check 'flyway max version' {
    (MySql "SELECT version FROM flyway_schema_history WHERE success=1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1")
} '24'
Check 'no failed flyway migration' {
    (MySql "SELECT COUNT(*) FROM flyway_schema_history WHERE success=0")
} '0'
Check 'base table count' {
    (MySql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='seatwise' AND table_type='BASE TABLE'")
} '23'
Check 'current policy is version 2 at 30 minutes' {
    (MySql "SELECT CONCAT(version, ':', JSON_UNQUOTE(JSON_EXTRACT(params, '$.grace_period_minutes'))) FROM policy_version WHERE status='ACTIVE'")
} '2:30'
Check 'demo report exists and is DONE' {
    (MySql "SELECT status FROM simulation_report WHERE simulation_id='sim_demo_30_60'")
} 'DONE'
Check 'feature_flag singleton exists' {
    (MySql "SELECT COUNT(*) FROM feature_flag WHERE id=1")
} '1'
Check 'KTH fake log rows are seeded' {
    if ([int](MySql "SELECT COUNT(*) FROM simulation_history_log WHERE source='KTH_FAKE'") -gt 0) { 'ok' } else { 'missing' }
} 'ok'

$initialHealth = Http GET '/health' $null $null
if ($initialHealth.Code -eq 200) {
    try {
        $originalHealthStatus = ($initialHealth.Body | ConvertFrom-Json).status
    } catch {
        $originalHealthStatus = $null
    }
}
Check 'health is public and readable' {
    $r = Http GET '/health' $null $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.flags.policy_version -eq 2 -and
        (@('UP', 'DEGRADED') -contains $doc.status)) { 'ok' } else { "HTTP $($r.Code) status=$($doc.status)" }
} 'ok'

Check 'flags return the four feature keys' {
    $r = Http GET '/admin/flags' $operator $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and
        ($doc.feature_flag.prediction -is [bool]) -and
        ($doc.feature_flag.waitlist -is [bool]) -and
        $doc.feature_flag.oversell -eq $false -and
        $doc.feature_flag.llm -eq $false) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'

$flags = Http GET '/admin/flags' $operator $null
if ($flags.Code -eq 200) {
    try {
        $originalPrediction = [bool](($flags.Body | ConvertFrom-Json).feature_flag.prediction)
    } catch {
        $originalPrediction = $null
    }
}

Check 'patch prediction flag off' {
    $body = '{"feature_flag":{"prediction":false},"reason":"week4 acceptance"}'
    $r = Http PATCH '/admin/flags' $operator $body
    if ($r.Code -eq 200) {
        $doc = $r.Body | ConvertFrom-Json
        if ($doc.feature_flag.prediction -eq $false) { 'ok' } else { 'wrong value' }
    } else {
        "HTTP $($r.Code)"
    }
} 'ok'

Check 'health reports prediction degradation' {
    $r = Http GET '/health' $null $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.status -eq 'DEGRADED' -and
        (@($doc.degraded) -contains 'PREDICTION_DISABLED')) { 'ok' } else { "HTTP $($r.Code) status=$($doc.status)" }
} 'ok'

Check 'policy current returns 30 minutes' {
    $r = Http GET '/policies/current' $admin $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.policy_version -eq 2 -and
        $doc.public_params.grace_period_minutes -eq 30) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'

Check 'C1 advice is advisory-only and uses D3 expected waste' {
    $r = Http GET '/admin/quota-advice' $admin $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.advisory_only -eq $true -and
        $doc.applied -eq $false -and $doc.g4_passed -eq $false -and
        $doc.feature_flag_oversell -eq $false -and
        $doc.waste_model_version) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'

Check 'demo simulation returns stored 30->60 report' {
    $r = Http GET '/admin/simulations/sim_demo_30_60' $admin $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.status -eq 'DONE' -and
        $doc.baseline.policy_version -eq 2 -and
        $doc.baseline.params.grace_period_minutes -eq 30 -and
        $doc.candidate.params.grace_period_minutes -eq 60 -and
        @($doc.results).Count -eq 4) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'

Check 'unsupported simulation candidate returns 400' {
    $body = '{"baseline":"current","candidate_params":{"grace_period_minutes":45},"window":{"from":"2025-05-05","to":"2025-06-02"}}'
    (Http POST '/admin/simulations' $admin $body).Code
} 400

Check 'online replay uses seeded KTH fake logs' {
    $body = '{"baseline":"current","candidate_params":{"grace_period_minutes":60},"window":{"from":"2025-05-05","to":"2025-06-01"}}'
    $r = Http POST '/admin/simulations' $admin $body
    if ($r.Code -ne 202) { return "HTTP $($r.Code)" }
    $task = $r.Body | ConvertFrom-Json
    if ($task.status -ne 'DONE') { return "status=$($task.status)" }
    $report = Http GET "/admin/simulations/$($task.simulation_id)" $admin $null
    $doc = $report.Body | ConvertFrom-Json
    if ($report.Code -eq 200 -and @($doc.results).Count -eq 4 -and
        $doc.results[1].delta -lt 0 -and
        ((@($doc.data_notes) -join ' ') -match 'KTH')) { 'ok' } else { "HTTP $($report.Code)" }
} 'ok'

Check 'attribution is before_after and not causal' {
    $r = Http GET '/admin/attribution?policy_version=2&from=2025-05-05&to=2025-06-02' $admin $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.method -eq 'before_after' -and
        $doc.causal_claim -eq $false -and $doc.source -eq 'simulation_report' -and
        @($doc.rows).Count -ge 4) { 'ok' } else { "HTTP $($r.Code)" }
} 'ok'

if ($null -ne $originalPrediction) {
    Check 'restore prediction flag' {
        $restoreValue = if ($originalPrediction) { 'true' } else { 'false' }
        $body = '{"feature_flag":{"prediction":' + $restoreValue + '},"reason":"week4 acceptance restore"}'
        $r = Http PATCH '/admin/flags' $operator $body
        $r.Code
    } 200
}

Check 'health is restored' {
    $r = Http GET '/health' $null $null
    $doc = $r.Body | ConvertFrom-Json
    if ($r.Code -eq 200 -and $doc.status -eq $originalHealthStatus) { 'ok' } else { "HTTP $($r.Code) status=$($doc.status) expected=$originalHealthStatus" }
} 'ok'

$results | Format-Table -AutoSize Name, Ok, Expected, Actual
$failed = @($results | Where-Object { -not $_.Ok })
Write-Output ''
if ($failed.Count -eq 0) {
    Write-Output "PASS: $($results.Count)/$($results.Count) checks"
    exit 0
}
Write-Output "FAIL: $($failed.Count)/$($results.Count) checks failed"
exit 1
