<#
.SYNOPSIS
    Load-test harness (Phase 12): starts an isolated copy of the Docker Compose deployment, runs k6 scenarios
    against it through Nginx, records resource usage and gateway metrics, and removes everything afterwards.

.DESCRIPTION
    Isolation: everything runs as the separate Compose project "apigw-load" (deploy/compose.yml, unchanged, plus
    deploy/compose.loadtest.yml), with its own subnets (172.30.210-230.0/24), host ports (127.0.0.1:28080 and
    :28081), image tag "load" and volumes. The normal deployment ("apigw") and the e2e tests ("apigw-e2e") are never
    addressed. Each k6 run creates its own uniquely named service, client, API key, grant and policy, and deletes them
    at the end; "Down" removes the whole project, including its database and Redis volumes.

    Secrets: no secret value is read by this script. The secret files are mounted into the containers by Compose as in
    the normal deployment; k6 reads the bootstrap administrator's credentials inside its container; management tokens
    are read inside the gateway containers for the metric snapshots. The only value taken from deploy/.env is
    APIGW_SECRETS_DIR, a folder path.

    Results: load-tests/results/<yyyyMMdd-HHmmss>-<scenario>/ (git-ignored):
      summary.json, summary.md      k6 results: RPS, p50/p90/p95/p99, error rates, status counts (written by k6)
      k6-console.log                k6 output
      docker-stats.jsonl            raw "docker stats" samples (every -StatsIntervalSeconds)
      docker-stats-summary.csv      average and maximum CPU and memory per container
      metrics-<service>-before/after.prom   Prometheus scrapes of each gateway before and after the run
      run.json                      parameters, image ids, host resources, timings
      timeseries.csv.gz             with -TimeSeries: every k6 sample (k6 --out csv, millisecond timestamps); used by
                                    the failure drills (run-failure-drill.ps1) for the per-second analysis

.EXAMPLE
    .\load-tests\run-load-test.ps1 -Action Up
    .\load-tests\run-load-test.ps1 -Action Run -Scenario baseline -K6Env @{ RATE = '50'; DURATION = '2m' }
    .\load-tests\run-load-test.ps1 -Action Run -Scenario sustained -K6Env @{ RATE = '200'; DURATION = '10m' }
    .\load-tests\run-load-test.ps1 -Action Down

    Failure drills (drill.js, verify.js) are normally started through load-tests\run-failure-drill.ps1.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Up', 'Run', 'Status', 'Down')]
    [string] $Action,

    [ValidateSet('baseline', 'sustained', 'spike', 'stress', 'drill', 'verify')]
    [string] $Scenario,

    # Extra k6 environment variables for the scenario (see the header of each script and lib/harness.js).
    [hashtable] $K6Env = @{},

    [ValidateRange(1, 60)]
    [int] $StatsIntervalSeconds = 5,

    # Down: keep the apigw/*:load images (faster next Up).
    [switch] $KeepImages,

    # Run: also write every k6 sample to timeseries.csv.gz in the result folder (failure drills).
    [switch] $TimeSeries
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Project = 'apigw-load'
$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$Deploy = Join-Path $Root 'deploy'
$WorkDir = Join-Path $PSScriptRoot '.work'
$EnvFile = Join-Path $WorkDir 'loadtest.env'
$ResultsRoot = Join-Path $PSScriptRoot 'results'
$ImageTag = 'load'
$Images = @('apigw/gateway-service', 'apigw/admin-service', 'apigw/demo-backend') | ForEach-Object { "${_}:$ImageTag" }
$Overrides = [ordered]@{
    APIGW_IMAGE_TAG         = $ImageTag
    APIGW_HOST_PORT         = '28080'
    ADMIN_HOST_PORT         = '28081'
    APIGW_EDGE_SUBNET       = '172.30.210.0/24'
    APIGW_BACKEND_SUBNET    = '172.30.220.0/24'
    APIGW_DATA_SUBNET       = '172.30.230.0/24'
    APIGW_DEMO_BACKEND_IP   = '172.30.220.10'
    APIGW_GATEWAY_1_EDGE_IP = '172.30.210.11'
    APIGW_GATEWAY_2_EDGE_IP = '172.30.210.12'
    APIGW_ADMIN_EDGE_IP     = '172.30.210.20'
    APIGW_NGINX_EDGE_IP     = '172.30.210.10'
}
$Gateways = @('gateway-1', 'gateway-2')

function Write-Step([string] $Message) { Write-Host "[load] $Message" }

# Runs a native command; returns its output lines; fails on a non-zero exit code unless -AllowFailure.
function Invoke-Native {
    param([string] $File, [string[]] $Arguments, [string] $InputText, [switch] $AllowFailure)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        if ($PSBoundParameters.ContainsKey('InputText')) {
            $output = $InputText | & $File @Arguments 2>&1
        } else {
            $output = & $File @Arguments 2>&1
        }
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    $lines = @($output | ForEach-Object { "$_" })
    if ($code -ne 0 -and -not $AllowFailure) {
        throw "$File $($Arguments -join ' ') failed (exit $code):`n$(($lines | Select-Object -Last 20) -join "`n")"
    }
    return ,$lines
}

function Get-ComposeArguments {
    return @('compose', '--project-name', $Project, '--project-directory', $Deploy,
        '-f', (Join-Path $Deploy 'compose.yml'), '-f', (Join-Path $Deploy 'compose.loadtest.yml'),
        '--env-file', $EnvFile)
}

function Invoke-Compose([string[]] $Arguments, [switch] $AllowFailure) {
    return Invoke-Native -File 'docker' -Arguments ((Get-ComposeArguments) + $Arguments) -AllowFailure:$AllowFailure
}

function Get-SecretsDirectory {
    if ($env:APIGW_SECRETS_DIR) { return $env:APIGW_SECRETS_DIR }
    $dotEnv = Join-Path $Deploy '.env'
    if (Test-Path -LiteralPath $dotEnv) {
        # Only this one line is read: it holds a folder path, not a secret.
        $line = Get-Content -LiteralPath $dotEnv | Where-Object { $_ -match '^\s*APIGW_SECRETS_DIR\s*=' } | Select-Object -First 1
        if ($line) { return ($line -split '=', 2)[1].Trim() }
    }
    throw 'APIGW_SECRETS_DIR is not set: run deploy\generate-secrets.ps1 first (it writes deploy\.env).'
}

function Write-EnvFile {
    New-Item -ItemType Directory -Force -Path $WorkDir | Out-Null
    New-Item -ItemType Directory -Force -Path $ResultsRoot | Out-Null
    $lines = @('# Generated by load-tests/run-load-test.ps1 for the apigw-load project. Holds no secret.',
        "APIGW_SECRETS_DIR=$(Get-SecretsDirectory)")
    foreach ($key in $Overrides.Keys) { $lines += "$key=$($Overrides[$key])" }
    [System.IO.File]::WriteAllLines($EnvFile, $lines)
}

function Assert-SubnetsFree {
    $ours = @('edge', 'backend', 'data') | ForEach-Object { "${Project}_$_" }
    $wanted = @($Overrides.APIGW_EDGE_SUBNET, $Overrides.APIGW_BACKEND_SUBNET, $Overrides.APIGW_DATA_SUBNET)
    foreach ($network in (Invoke-Native -File 'docker' -Arguments @('network', 'ls', '--format', '{{.Name}}'))) {
        if (-not $network -or $ours -contains $network) { continue }
        $subnets = Invoke-Native -File 'docker' -Arguments @('network', 'inspect', '-f',
            '{{range .IPAM.Config}}{{.Subnet}} {{end}}', $network) -AllowFailure
        foreach ($subnet in (($subnets -join ' ') -split '\s+' | Where-Object { $_ })) {
            if ($wanted -contains $subnet) { throw "Docker network '$network' already uses $subnet; remove it first." }
        }
    }
}

function Assert-Jars {
    foreach ($module in @('gateway-service', 'admin-service', 'demo-backend')) {
        $jar = Join-Path $Root "$module\target\$module-0.1.0-SNAPSHOT.jar"
        if (-not (Test-Path -LiteralPath $jar)) {
            throw "$jar does not exist: build it first (.\mvnw.cmd -B -ntp package -DskipTests)."
        }
    }
}

function Get-ProjectContainers {
    $names = Invoke-Native -File 'docker' -Arguments @('ps', '-a', '--filter', "label=com.docker.compose.project=$Project",
        '--format', '{{.Names}}|{{.Status}}')
    return @($names | Where-Object { $_ })
}

function Assert-StackRunning {
    $containers = @(Get-ProjectContainers)
    $required = @('nginx', 'gateway-1', 'gateway-2', 'admin-service', 'demo-backend', 'postgres', 'redis')
    foreach ($service in $required) {
        $entry = $containers | Where-Object { $_ -like "$Project-$service-1|*" }
        if (-not $entry -or $entry -notmatch '\(healthy\)') {
            throw "Service $service of $Project is not running and healthy: run -Action Up first."
        }
    }
}

function Save-GatewayMetrics([string] $Directory, [string] $Suffix) {
    foreach ($gateway in $Gateways) {
        # The management token is read inside the container and sent on standard input; it never leaves it.
        $script = 'read -r t < /run/secrets/GATEWAY_MANAGEMENT_TOKEN; printf ''Authorization: Bearer %s'' $t | curl -s -H @- http://127.0.0.1:9080/actuator/prometheus'
        $lines = Invoke-Compose -Arguments @('exec', '-T', $gateway, 'bash', '-c', $script) -AllowFailure
        [System.IO.File]::WriteAllLines((Join-Path $Directory "metrics-$gateway-$Suffix.prom"), [string[]] $lines)
    }
}

function Get-MetricSum([string] $File, [string] $Name) {
    $sum = 0.0
    foreach ($line in [System.IO.File]::ReadAllLines($File)) {
        if ($line -match "^$Name(\{[^}]*\})? ([0-9.eE+-]+)$") { $sum += [double] $Matches[2] }
    }
    return $sum
}

function Start-StatsSampler([string] $Directory) {
    $stopFile = Join-Path $Directory '.stats-running'
    New-Item -ItemType File -Path $stopFile -Force | Out-Null
    $job = Start-Job -ArgumentList $stopFile, (Join-Path $Directory 'docker-stats.jsonl'), $Project, $StatsIntervalSeconds -ScriptBlock {
        param($StopFile, $OutFile, $ProjectName, $Interval)
        while (Test-Path -LiteralPath $StopFile) {
            $stamp = (Get-Date).ToUniversalTime().ToString('o')
            $rows = & docker stats --no-stream --format '{{json .}}' 2>$null
            foreach ($row in $rows) {
                if ($row -like "*`"Name`":`"$ProjectName-*") {
                    Add-Content -LiteralPath $OutFile -Value ($row.TrimEnd('}') + ",`"Timestamp`":`"$stamp`"}")
                }
            }
            Start-Sleep -Seconds $Interval
        }
    }
    return @{ Job = $job; StopFile = $stopFile }
}

function Stop-StatsSampler($Sampler) {
    Remove-Item -LiteralPath $Sampler.StopFile -Force -ErrorAction SilentlyContinue
    Wait-Job $Sampler.Job -Timeout 120 | Out-Null
    Remove-Job $Sampler.Job -Force
}

function ConvertTo-MiB([string] $Text) {
    if ($Text -match '^([0-9.]+)\s*([KMGT]?i?B)$') {
        $factor = @{ 'B' = 1 / 1MB; 'KiB' = 1 / 1024; 'kB' = 1 / 1024; 'MiB' = 1; 'MB' = 1; 'GiB' = 1024; 'GB' = 1024; 'TiB' = 1048576 }
        if ($factor.ContainsKey($Matches[2])) { return [double] $Matches[1] * $factor[$Matches[2]] }
    }
    return 0
}

function Write-StatsSummary([string] $Directory) {
    $raw = Join-Path $Directory 'docker-stats.jsonl'
    if (-not (Test-Path -LiteralPath $raw)) { return @() }
    $samples = Get-Content -LiteralPath $raw | ForEach-Object { $_ | ConvertFrom-Json }
    $rows = foreach ($group in ($samples | Group-Object Name | Sort-Object Name)) {
        $cpu = @($group.Group | ForEach-Object { [double] ($_.CPUPerc.TrimEnd('%')) })
        $mem = @($group.Group | ForEach-Object { ConvertTo-MiB (($_.MemUsage -split '/')[0].Trim()) })
        [pscustomobject]@{
            Container = $group.Name -replace "^$Project-", ''
            Samples   = $group.Count
            CpuAvgPct = [math]::Round(($cpu | Measure-Object -Average).Average, 1)
            CpuMaxPct = [math]::Round(($cpu | Measure-Object -Maximum).Maximum, 1)
            MemAvgMiB = [math]::Round(($mem | Measure-Object -Average).Average, 1)
            MemMaxMiB = [math]::Round(($mem | Measure-Object -Maximum).Maximum, 1)
        }
    }
    $rows | Export-Csv -LiteralPath (Join-Path $Directory 'docker-stats-summary.csv') -NoTypeInformation
    return @($rows)
}

function Invoke-Up {
    Assert-Jars
    Write-EnvFile
    Assert-SubnetsFree
    Write-Step "starting $Project (images tagged '$ImageTag'; nginx on 127.0.0.1:28080, admin API on 127.0.0.1:28081)"
    Invoke-Compose -Arguments @('up', '-d', '--build', '--wait', '--wait-timeout', '600') | Out-Null
    Invoke-Status
}

function Invoke-Status {
    $containers = @(Get-ProjectContainers)
    if ($containers.Count -eq 0) { Write-Step "$Project is not running"; return }
    $containers | ForEach-Object { Write-Host ('  ' + ($_ -replace '\|', '  ')) }
}

function Invoke-Run {
    if (-not $Scenario) { throw '-Scenario is required for -Action Run.' }
    if (-not (Test-Path -LiteralPath $EnvFile)) { throw 'No env file: run -Action Up first.' }
    Assert-StackRunning
    $runId = "$((Get-Date).ToString('yyyyMMdd-HHmmss'))-$Scenario"
    $directory = Join-Path $ResultsRoot $runId
    New-Item -ItemType Directory -Force -Path $directory | Out-Null
    Write-Step "run $runId"

    $info = (Invoke-Native -File 'docker' -Arguments @('info', '--format', '{{.NCPU}}|{{.MemTotal}}|{{.OperatingSystem}}|{{.ServerVersion}}')) -join ''
    $parts = $info -split '\|'
    $imageIds = [ordered]@{}
    foreach ($image in $Images) {
        $imageIds[$image] = ((Invoke-Native -File 'docker' -Arguments @('image', 'inspect', '-f', '{{.Id}}', $image)) -join '').Trim()
    }
    $run = [ordered]@{
        runId       = $runId
        scenario    = $Scenario
        project     = $Project
        k6Image     = 'grafana/k6:2.4.0@sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276'
        k6Env       = $K6Env
        images      = $imageIds
        dockerHost  = [ordered]@{ cpus = $parts[0]; memoryBytes = $parts[1]; os = $parts[2]; engine = $parts[3] }
        startedAt   = (Get-Date).ToUniversalTime().ToString('o')
    }

    Save-GatewayMetrics $directory 'before'
    $sampler = Start-StatsSampler $directory
    $env:LOADTEST_RUN_ID = $runId
    $k6Arguments = @('run', '--rm', '--no-deps')
    foreach ($key in $K6Env.Keys) {
        if ($key -notmatch '^[A-Z][A-Z0-9_]*$') { throw "Invalid k6 variable name: $key" }
        $k6Arguments += @('-e', "$key=$($K6Env[$key])")
    }
    if ($TimeSeries) { $k6Arguments += @('-e', 'K6_CSV_TIME_FORMAT=unix_milli') }
    $k6Arguments += @('k6', 'run', '--quiet')
    if ($TimeSeries) { $k6Arguments += @('--out', "csv=/results/$runId/timeseries.csv.gz") }
    $k6Arguments += "/scripts/$Scenario.js"
    $exitCode = 0
    try {
        $output = Invoke-Compose -Arguments $k6Arguments -AllowFailure
        $exitCode = $LASTEXITCODE
        [System.IO.File]::WriteAllLines((Join-Path $directory 'k6-console.log'), [string[]] $output)
        $output | ForEach-Object { Write-Host $_ }
    } finally {
        Remove-Item Env:\LOADTEST_RUN_ID -ErrorAction SilentlyContinue
        Stop-StatsSampler $sampler
    }
    Save-GatewayMetrics $directory 'after'
    $run.finishedAt = (Get-Date).ToUniversalTime().ToString('o')
    $run.k6ExitCode = $exitCode

    # Server-side view from the gateways' own metrics (sum over both instances, after minus before).
    $server = [ordered]@{}
    foreach ($name in @('gateway_requests_seconds_count', 'gateway_request_logs_accepted_total',
            'gateway_request_logs_written_total', 'gateway_request_logs_dropped_total',
            'gateway_ratelimit_decisions_total', 'gateway_requests_rate_limit_degraded_total')) {
        $delta = 0.0
        foreach ($gateway in $Gateways) {
            $delta += (Get-MetricSum (Join-Path $directory "metrics-$gateway-after.prom") $name) -
                      (Get-MetricSum (Join-Path $directory "metrics-$gateway-before.prom") $name)
        }
        $server[$name] = $delta
    }
    $perGateway = [ordered]@{}
    foreach ($gateway in $Gateways) {
        $perGateway[$gateway] = (Get-MetricSum (Join-Path $directory "metrics-$gateway-after.prom") 'gateway_requests_seconds_count') -
                                (Get-MetricSum (Join-Path $directory "metrics-$gateway-before.prom") 'gateway_requests_seconds_count')
    }
    $run.serverSide = $server
    $run.requestsPerGateway = $perGateway
    $stats = Write-StatsSummary $directory
    $run | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $directory 'run.json') -Encoding UTF8

    $setupRequests = 'an unknown number of'
    $summaryJson = Join-Path $directory 'summary.json'
    if (Test-Path -LiteralPath $summaryJson) {
        $setupRequests = (Get-Content -LiteralPath $summaryJson -Raw | ConvertFrom-Json).setupGatewayRequests
    }
    $md = @('', '## Server side (gateway metrics, both instances, after minus before)', '',
        ('Includes the ' + $setupRequests + ' requests of k6 setup (routing and policy checks with the probe client, sent directly to each gateway, not through Nginx).'), '',
        '| Metric | Value |', '|---|---|')
    foreach ($key in $server.Keys) { $md += "| ``$key`` | $($server[$key]) |" }
    foreach ($key in $perGateway.Keys) { $md += "| requests served by $key | $($perGateway[$key]) |" }
    $md += @('', "## Container resources (docker stats every $StatsIntervalSeconds s)", '',
        '| Container | Samples | CPU avg % | CPU max % | Memory avg MiB | Memory max MiB |', '|---|---|---|---|---|---|')
    foreach ($row in $stats) { $md += "| $($row.Container) | $($row.Samples) | $($row.CpuAvgPct) | $($row.CpuMaxPct) | $($row.MemAvgMiB) | $($row.MemMaxMiB) |" }
    $md += @('', ('CPU percentages are of one CPU (100 % = one full core); the Docker host has ' + $parts[0] + ' CPUs.'))
    $summaryFile = Join-Path $directory 'summary.md'
    if (Test-Path -LiteralPath $summaryFile) { Add-Content -LiteralPath $summaryFile -Value $md -Encoding UTF8 }
    Write-Step "results: $directory (k6 exit code $exitCode)"
    if ($exitCode -ne 0) { Write-Warning "k6 exited with $exitCode (99 = a threshold failed, for example the stress abort)." }
}

function Invoke-Down {
    if (-not (Test-Path -LiteralPath $EnvFile)) { Write-EnvFile }
    Write-Step "removing $Project (containers, networks, volumes)"
    Invoke-Compose -Arguments @('--profile', 'loadtest', 'down', '-v', '--remove-orphans') | Out-Null
    if (-not $KeepImages) {
        foreach ($image in $Images) {
            Invoke-Native -File 'docker' -Arguments @('image', 'rm', $image) -AllowFailure | Out-Null
        }
    }
    $left = @()
    $left += Get-ProjectContainers
    $left += @(Invoke-Native -File 'docker' -Arguments @('network', 'ls', '-q', '--filter', "name=${Project}_") | Where-Object { $_ })
    $left += @(Invoke-Native -File 'docker' -Arguments @('volume', 'ls', '-q', '--filter', "name=${Project}_") | Where-Object { $_ })
    if (-not $KeepImages) {
        $left += @(Invoke-Native -File 'docker' -Arguments @('images', '-q', '--filter', "reference=apigw/*:$ImageTag") | Where-Object { $_ })
    }
    if ($left.Count -gt 0) { throw "Left over after Down: $($left -join ', ')" }
    Write-Step "$Project removed; no container, network, volume$(if (-not $KeepImages) { ' or :load image' }) left"
}

switch ($Action) {
    'Up' { Invoke-Up }
    'Run' { Invoke-Run }
    'Status' { Invoke-Status }
    'Down' { Invoke-Down }
}
