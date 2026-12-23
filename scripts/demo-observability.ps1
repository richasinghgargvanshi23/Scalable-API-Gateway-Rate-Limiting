<#
.SYNOPSIS
    Local end-to-end demonstration of Phase 10 observability: management ports, health probes, Prometheus metrics.

.DESCRIPTION
    1. Starts PostgreSQL 18.7 and Redis 8.10.5 in Docker (loopback ports only).
    2. Starts admin-service, demo-backend and gateway-service from the jars built by
       ".\mvnw.cmd -B -ntp verify" (or "package"), each service with its management server on its own port.
    3. Checks the management servers: public probes show the status only; metrics and detailed health need the
       management token; wrong tokens, admin JWTs and API keys are refused; API routes are not served there and
       actuator endpoints are not served on the API ports.
    4. Sends API traffic (success, missing and unknown key, rate-limited) and compares the gateway's Prometheus
       metrics with what the script itself counted; checks every label name and that no API key, client id,
       service id, backend URL or token appears in either scrape; checks that scrapes and probes create neither
       request metrics nor request-log rows.
    5. Pauses Redis, then PostgreSQL, and checks liveness and readiness of both services during each outage.

    All secrets (database password, API-key pepper, JWT secret, management tokens, administrator password) are
    generated randomly for this run, passed only as environment variables and never printed. Everything the script
    started is stopped at the end, also when a check fails (unless -KeepRunning is given).

    Requirements: Docker, Java 21 on PATH, the three jars built. Windows PowerShell 5.1 or later.

.EXAMPLE
    .\mvnw.cmd -B -ntp verify
    powershell -ExecutionPolicy Bypass -File .\scripts\demo-observability.ps1
#>
param(
    [int]$GatewayPort = 18080,
    [int]$AdminPort = 18081,
    [int]$GatewayManagementPort = 19080,
    [int]$AdminManagementPort = 19081,
    [int]$BackendPort = 18082,
    [int]$PostgresPort = 15432,
    [int]$RedisPort = 16379,
    [switch]$KeepRunning
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = '0.1.0-SNAPSHOT'
$jars = @{
    admin   = Join-Path $root "admin-service\target\admin-service-$version.jar"
    gateway = Join-Path $root "gateway-service\target\gateway-service-$version.jar"
    backend = Join-Path $root "demo-backend\target\demo-backend-$version.jar"
}
foreach ($jar in $jars.Values) {
    if (-not (Test-Path $jar)) {
        throw "Missing $jar. Build first from the project root: .\mvnw.cmd -B -ntp verify"
    }
}

$runId = Get-Date -Format 'yyyyMMdd-HHmmss'
$logDir = Join-Path $env:TEMP "apigw-observability-demo-$runId"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$postgresName = "apigw-obs-postgres-$runId"
$redisName = "apigw-obs-redis-$runId"
$processes = @()
$failures = 0
$gatewayManagement = "http://127.0.0.1:$GatewayManagementPort"
$adminManagement = "http://127.0.0.1:$AdminManagementPort"

# Label names the scrapes may contain; each has a fixed or bounded set of values (docs/observability.md).
$allowedLabels = @('application', 'route', 'method', 'outcome', 'status_class', 'scope', 'result', 'type',
    'name', 'state', 'kind', 'group', 'le', 'quantile', 'area', 'id', 'level', 'gc', 'action', 'cause', 'pool',
    'compiler', 'vendor', 'runtime', 'version', 'main_application_class', 'uri', 'status', 'exception', 'error',
    'repository', 'db_system', 'db_operation', 'net_transport', 'authentication_failure_type',
    'authentication_method', 'authentication_request_type', 'authentication_result_type',
    'spring_security_authentication_type', 'spring_security_authorization_decision',
    'spring_security_filterchain_position', 'spring_security_filterchain_size', 'spring_security_object',
    'spring_security_reached_filter_name', 'spring_security_reached_filter_section',
    'spring_security_authentication_method', 'spring_security_principal_type')

function New-Secret([int]$Bytes) {
    $buffer = New-Object byte[] $Bytes
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($buffer)
    $rng.Dispose()
    return [Convert]::ToBase64String($buffer)
}

function Write-Step([string]$Text) {
    Write-Host ''
    Write-Host "== $Text" -ForegroundColor Cyan
}

function Test-Result([string]$Name, [bool]$Passed, [string]$Detail) {
    if ($Passed) {
        Write-Host "  PASS  $Name  $Detail" -ForegroundColor Green
    } else {
        Write-Host "  FAIL  $Name  $Detail" -ForegroundColor Red
        $script:failures++
    }
}

# With a management port (gateway, admin-service) the actuator runs only there, bound to 127.0.0.1, and startup waits
# for its public readiness probe; demo-backend has no management port and keeps /actuator/health on its own port.
function Start-Jar([string]$Name, [string]$Jar, [int]$Port, [int]$ManagementPort = 0) {
    $arguments = @('-Duser.timezone=UTC', '-jar', "`"$Jar`"", "--server.port=$Port", '--server.address=127.0.0.1')
    $healthUrl = "http://127.0.0.1:$Port/actuator/health"
    if ($ManagementPort -gt 0) {
        $arguments += @("--management.server.port=$ManagementPort", '--management.server.address=127.0.0.1')
        $healthUrl = "http://127.0.0.1:$ManagementPort/actuator/health/readiness"
    }
    $process = Start-Process -FilePath 'java' -ArgumentList $arguments -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $logDir "$Name.log") -RedirectStandardError (Join-Path $logDir "$Name.err.log")
    $script:processes += $process
    $deadline = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $deadline) {
        if ($process.HasExited) { throw "$Name exited during startup (code $($process.ExitCode)); see $logDir" }
        try {
            if ((Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 $healthUrl).StatusCode -eq 200) {
                Write-Host "  $Name is ready on port $Port$(if ($ManagementPort -gt 0) { " (management $ManagementPort)" })"
                return
            }
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    throw "$Name was not ready within 120 s; see $logDir"
}

Add-Type -AssemblyName System.Net.Http
$http = New-Object System.Net.Http.HttpClient
$http.Timeout = [TimeSpan]::FromSeconds(20)

# Any HTTP call; returns status and body without throwing on 4xx/5xx.
function Invoke-Http([string]$Method, [string]$Url, [hashtable]$Headers) {
    $request = New-Object System.Net.Http.HttpRequestMessage((New-Object System.Net.Http.HttpMethod($Method)), $Url)
    if ($Headers) {
        foreach ($name in $Headers.Keys) { [void]$request.Headers.TryAddWithoutValidation($name, $Headers[$name]) }
    }
    $response = $http.SendAsync($request).GetAwaiter().GetResult()
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $challenge = ($response.Headers.WwwAuthenticate | ForEach-Object { $_.ToString() }) -join ', '
    return [pscustomobject]@{ Status = [int]$response.StatusCode; Body = $body; Challenge = $challenge }
}

function Bearer([string]$Token) { return @{ Authorization = "Bearer $Token" } }

# Gateway API request; 200 and 429 (only possible on the demo route) are tallied for the metric comparison.
$tally = @{ 200 = 0; 429 = 0 }
function Invoke-Gateway([string]$Path, [string]$ApiKey) {
    $headers = @{}
    if ($ApiKey) { $headers['X-API-Key'] = $ApiKey }
    $result = Invoke-Http 'GET' "http://127.0.0.1:$GatewayPort$Path" $headers
    if ($tally.ContainsKey($result.Status)) { $script:tally[$result.Status]++ }
    return $result
}

function Wait-Until([scriptblock]$Condition, [int]$TimeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        if (& $Condition) { return $true }
        Start-Sleep -Milliseconds 200
    } while ((Get-Date) -lt $deadline)
    return $false
}

function Invoke-Admin([string]$Method, [string]$Path, $Body) {
    $parameters = @{
        Method      = $Method
        Uri         = "http://127.0.0.1:$AdminPort$Path"
        Headers     = @{ Authorization = "Bearer $script:token" }
        ContentType = 'application/json'
    }
    if ($null -ne $Body) { $parameters.Body = ($Body | ConvertTo-Json -Compress) }
    return Invoke-RestMethod @parameters
}

# Prometheus text format: one object per sample (name, labels, value).
function Get-Scrape([string]$ManagementUrl, [string]$Token) {
    $response = Invoke-Http 'GET' "$ManagementUrl/actuator/prometheus" (Bearer $Token)
    if ($response.Status -ne 200) { throw "Scrape of $ManagementUrl answered $($response.Status)" }
    $samples = foreach ($line in ($response.Body -split "`n")) {
        if ($line -match '^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{(.*)\})? (\S+)$') {
            $labels = @{}
            if ($Matches[3]) {
                foreach ($m in [regex]::Matches($Matches[3], '([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"')) {
                    $labels[$m.Groups[1].Value] = $m.Groups[2].Value
                }
            }
            [pscustomobject]@{ Name = $Matches[1]; Labels = $labels; Value = [double]$Matches[4] }
        }
    }
    return [pscustomobject]@{ Text = $response.Body; Samples = @($samples) }
}

function Get-Sample($Scrape, [string]$Name, [hashtable]$Labels) {
    $found = @($Scrape.Samples | Where-Object {
        $sample = $_
        $_.Name -eq $Name -and -not ($Labels.Keys | Where-Object { $sample.Labels[$_] -ne $Labels[$_] })
    })
    if ($found.Count -eq 0) { return 0 }
    return ($found | Measure-Object -Property Value -Sum).Sum
}

function Get-RequestTotal($Scrape) {
    return ($Scrape.Samples | Where-Object { $_.Name -eq 'gateway_requests_seconds_count' } |
        Measure-Object -Property Value -Sum).Sum
}

function Get-Status([string]$Url, [hashtable]$Headers) { return (Invoke-Http 'GET' $Url $Headers).Status }

try {
    Write-Step 'Secrets for this run (generated, never printed)'
    $dbPassword = New-Secret 24
    $env:API_KEY_PEPPER = New-Secret 48
    $env:ADMIN_JWT_SECRET = New-Secret 48
    $env:GATEWAY_MANAGEMENT_TOKEN = New-Secret 32
    $env:ADMIN_MANAGEMENT_TOKEN = New-Secret 32
    $env:BOOTSTRAP_ADMIN_USERNAME = 'demo-admin'
    $env:BOOTSTRAP_ADMIN_PASSWORD = New-Secret 24
    Write-Host "  Logs: $logDir"

    Write-Step 'PostgreSQL 18.7 and Redis 8.10.5 (Docker, loopback only)'
    docker run -d --name $postgresName -e POSTGRES_DB=apigateway -e POSTGRES_USER=apigw `
        -e "POSTGRES_PASSWORD=$dbPassword" -p "127.0.0.1:${PostgresPort}:5432" postgres:18.7 | Out-Null
    docker run -d --name $redisName -p "127.0.0.1:${RedisPort}:6379" redis:8.10.5 | Out-Null
    $deadline = (Get-Date).AddSeconds(60)
    do {
        Start-Sleep -Milliseconds 500
        docker exec $postgresName pg_isready -U apigw -d apigateway 2>$null | Out-Null
    } while ($LASTEXITCODE -ne 0 -and (Get-Date) -lt $deadline)
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL did not become ready' }
    Write-Host '  PostgreSQL and Redis are up'

    $env:ADMIN_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/apigateway"
    $env:ADMIN_DB_USERNAME = 'apigw'
    $env:ADMIN_DB_PASSWORD = $dbPassword
    $env:GATEWAY_R2DBC_URL = "r2dbc:postgresql://127.0.0.1:$PostgresPort/apigateway"
    $env:GATEWAY_DB_USERNAME = 'apigw'
    $env:GATEWAY_DB_PASSWORD = $dbPassword
    $env:REDIS_HOST = '127.0.0.1'
    $env:REDIS_PORT = "$RedisPort"
    $env:APIGW_SSRF_ALLOW_HTTP = 'true'
    $env:APIGW_SSRF_ALLOW_LOOPBACK = 'true'
    $env:APIGW_SSRF_ALLOWED_PORTS = "80,443,$BackendPort"

    Write-Step 'Services, each with a separate management port'
    Start-Jar 'admin-service' $jars.admin $AdminPort $AdminManagementPort
    Start-Jar 'demo-backend' $jars.backend $BackendPort
    Start-Jar 'gateway-service' $jars.gateway $GatewayPort $GatewayManagementPort

    Write-Step 'Configuration through the admin REST API'
    $login = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$AdminPort/api/v1/auth/login" `
        -ContentType 'application/json' `
        -Body (@{ username = $env:BOOTSTRAP_ADMIN_USERNAME; password = $env:BOOTSTRAP_ADMIN_PASSWORD } | ConvertTo-Json)
    $script:token = $login.accessToken
    $orders = Invoke-Admin Post '/api/v1/backend-services' @{
        name = 'Demo orders'; routeId = 'demo-orders'; pathPrefix = '/api/orders'
        targetUri = "http://127.0.0.1:$BackendPort"; stripPrefix = 2 }
    $client = Invoke-Admin Post '/api/v1/clients' @{ name = 'Observability client' }
    $created = Invoke-Admin Post "/api/v1/clients/$($client.id)/api-keys" @{ name = 'demo key' }
    $apiKey = $created.apiKey
    Invoke-Admin Post "/api/v1/clients/$($client.id)/access" @{ serviceId = $orders.id } | Out-Null
    Invoke-Admin Post '/api/v1/rate-limits' @{
        serviceId = $orders.id; burstCapacity = 6; replenishTokens = 1; replenishPeriodSeconds = 3600 } | Out-Null
    Write-Host "  route demo-orders, client with key $($created.keyPrefix)..., 6 requests per client, then 429"

    Write-Step 'Management servers: access rules'
    foreach ($server in @(@{ Name = 'gateway'; Url = $gatewayManagement }, @{ Name = 'admin'; Url = $adminManagement })) {
        foreach ($probe in '/actuator/health/liveness', '/actuator/health/readiness') {
            $result = Invoke-Http 'GET' "$($server.Url)$probe" @{}
            Test-Result "$($server.Name) $probe is public, status only" `
                ($result.Status -eq 200 -and $result.Body -eq '{"status":"UP"}') "$($result.Status) $($result.Body)"
        }
        $denied = foreach ($path in '/actuator/health', '/actuator/prometheus', '/actuator/info', '/actuator') {
            $result = Invoke-Http 'GET' "$($server.Url)$path" @{}
            if ($result.Status -ne 401 -or $result.Body -ne '' -or $result.Challenge -notlike 'Bearer*') { $path }
        }
        Test-Result "$($server.Name): health, metrics and info need the token (401, empty body)" ($null -eq $denied) "$denied"
        $wrong = Invoke-Http 'GET' "$($server.Url)/actuator/prometheus" (Bearer (New-Secret 32))
        $wrongProbe = Invoke-Http 'GET' "$($server.Url)/actuator/health/readiness" (Bearer (New-Secret 32))
        Test-Result "$($server.Name): a wrong token is refused, also on the probes" `
            ($wrong.Status -eq 401 -and $wrongProbe.Status -eq 401) "$($wrong.Status) / $($wrongProbe.Status)"
        $hidden = foreach ($path in '/actuator/env', '/actuator/beans', '/actuator/heapdump', '/actuator/loggers') {
            $status = Get-Status "$($server.Url)$path" (Bearer (Get-Item "Env:$($server.Name.ToUpper())_MANAGEMENT_TOKEN").Value)
            if ($status -ne 404) { "$path=$status" }
        }
        Test-Result "$($server.Name): env, beans, heapdump, loggers are not exposed even with the token" ($null -eq $hidden) "$hidden"
    }
    $adminJwtOnManagement = Get-Status "$adminManagement/actuator/prometheus" (Bearer $script:token)
    $apiKeyOnManagement = Get-Status "$gatewayManagement/actuator/prometheus" @{ 'X-API-Key' = $apiKey }
    Test-Result 'Admin JWT and API key do not open the management servers' `
        ($adminJwtOnManagement -eq 401 -and $apiKeyOnManagement -eq 401) "$adminJwtOnManagement / $apiKeyOnManagement"
    $apiOnManagement = @(
        (Get-Status "$gatewayManagement/api/orders/echo" @{ 'X-API-Key' = $apiKey }),
        (Get-Status "$gatewayManagement/api/orders/echo" (Bearer $env:GATEWAY_MANAGEMENT_TOKEN)),
        (Get-Status "$adminManagement/api/v1/clients" (Bearer $env:ADMIN_MANAGEMENT_TOKEN)))
    Test-Result 'API routes are not served on the management ports' `
        (($apiOnManagement | Where-Object { $_ -ne 404 }).Count -eq 0) ($apiOnManagement -join ' ')
    $actuatorOnApi = @(
        (Get-Status "http://127.0.0.1:$GatewayPort/actuator/prometheus" (Bearer $env:GATEWAY_MANAGEMENT_TOKEN)),
        (Get-Status "http://127.0.0.1:$AdminPort/actuator/prometheus" (Bearer $script:token)))
    # gateway: /actuator is a reserved, never-routed prefix (404); admin-service: no actuator handler (404).
    Test-Result 'Actuator is not served on the API ports' `
        ($actuatorOnApi[0] -eq 404 -and $actuatorOnApi[1] -eq 404) ($actuatorOnApi -join ' ')
    $detail = (Invoke-Http 'GET' "$gatewayManagement/actuator/health/readiness" (Bearer $env:GATEWAY_MANAGEMENT_TOKEN)).Body |
        ConvertFrom-Json
    Test-Result 'Gateway readiness = readinessState + gatewayConfig (no database, no Redis)' `
        ((@($detail.components.PSObject.Properties.Name) | Sort-Object) -join ',' -eq 'gatewayConfig,readinessState') `
        ((@($detail.components.PSObject.Properties.Name) | Sort-Object) -join ',')
    $detail = (Invoke-Http 'GET' "$adminManagement/actuator/health/readiness" (Bearer $env:ADMIN_MANAGEMENT_TOKEN)).Body |
        ConvertFrom-Json
    Test-Result 'Admin readiness = readinessState + db (PostgreSQL only)' `
        ((@($detail.components.PSObject.Properties.Name) | Sort-Object) -join ',' -eq 'db,readinessState') `
        ((@($detail.components.PSObject.Properties.Name) | Sort-Object) -join ',')

    Write-Step 'API traffic, then the gateway metrics'
    $ready = Wait-Until { (Invoke-Gateway '/api/orders/echo' $apiKey).Status -eq 200 } 15
    Test-Result 'Route and key are active on the gateway' $ready ''
    $limited = Wait-Until { (Invoke-Gateway '/api/orders/echo' $apiKey).Status -eq 429 } 15
    Test-Result 'The client reaches its rate limit' $limited "200 x $($tally[200]), then 429"
    for ($i = 0; $i -lt 2; $i++) { Invoke-Gateway '/api/orders/echo' $apiKey | Out-Null }
    $missing = Invoke-Gateway '/api/orders/echo' $null
    $unknown = Invoke-Gateway '/api/orders/echo' ('agw_' + (New-Secret 32).TrimEnd('=').Replace('+', '-').Replace('/', '_'))
    Test-Result 'Missing and unknown key' ($missing.Status -eq 401 -and $unknown.Status -eq 401) ''

    $metricsOk = Wait-Until {
        $scrape = Get-Scrape $gatewayManagement $env:GATEWAY_MANAGEMENT_TOKEN
        (Get-Sample $scrape 'gateway_requests_seconds_count' @{ route = 'demo-orders'; outcome = 'RATE_LIMITED' }) -eq $tally[429]
    } 10
    $gateway = Get-Scrape $gatewayManagement $env:GATEWAY_MANAGEMENT_TOKEN
    $success = Get-Sample $gateway 'gateway_requests_seconds_count' @{ route = 'demo-orders'; outcome = 'SUCCESS'; status_class = '2xx' }
    $rateLimited = Get-Sample $gateway 'gateway_requests_seconds_count' @{ route = 'demo-orders'; outcome = 'RATE_LIMITED'; status_class = '4xx' }
    Test-Result 'gateway_requests: SUCCESS and RATE_LIMITED per route match the script''s own count' `
        ($metricsOk -and $success -eq $tally[200] -and $rateLimited -eq $tally[429]) `
        "SUCCESS $success (sent $($tally[200])), RATE_LIMITED $rateLimited (sent $($tally[429]))"
    $allowed = Get-Sample $gateway 'gateway_ratelimit_decisions_total' @{ outcome = 'ALLOWED'; scope = 'SERVICE' }
    $rejected = Get-Sample $gateway 'gateway_ratelimit_decisions_total' @{ outcome = 'REJECTED'; scope = 'SERVICE' }
    Test-Result 'gateway_ratelimit_decisions: ALLOWED and REJECTED with the policy scope' `
        ($allowed -eq $tally[200] -and $rejected -eq $tally[429]) "ALLOWED $allowed, REJECTED $rejected"
    $anonymous = (Get-Sample $gateway 'gateway_requests_seconds_count' @{ route = 'none'; outcome = 'AUTH_MISSING' }) +
        (Get-Sample $gateway 'gateway_requests_seconds_count' @{ route = 'none'; outcome = 'AUTH_INVALID' })
    Test-Result 'Rejected-before-routing requests use route="none"' ($anonymous -ge 2) "AUTH_MISSING+AUTH_INVALID = $anonymous"
    $buckets = @($gateway.Samples | Where-Object { $_.Name -eq 'gateway_request_duration_seconds_bucket' -and
        $_.Labels.route -eq 'demo-orders' }).Count
    Test-Result 'Latency histogram: 11 fixed buckets + Inf per route' ($buckets -eq 12) "$buckets buckets"
    Test-Result 'Route, policy and Redis state metrics' (
        (Get-Sample $gateway 'gateway_routes_active' @{}) -eq 1 -and
        (Get-Sample $gateway 'gateway_ratelimit_policies_active' @{}) -eq 1 -and
        (Get-Sample $gateway 'gateway_ratelimit_redis_calls_total' @{ result = 'success' }) -ge $tally[200] -and
        (Get-Sample $gateway 'resilience4j_circuitbreaker_state' @{ name = 'rate-limit-redis'; state = 'closed' }) -eq 1) ''
    Write-Host '  sample lines:'
    $gateway.Text -split "`n" | Where-Object { $_ -match '^gateway_requests_seconds_count\{.*route="demo-orders"' } |
        ForEach-Object { Write-Host "    $_" }

    # Announced to the gateways: the backend service, the grant and the policy (creating a client or a key
    # announces nothing); one successful admin login.
    $admin = Get-Scrape $adminManagement $env:ADMIN_MANAGEMENT_TOKEN
    Test-Result 'admin_login_attempts and admin_config_events' (
        (Get-Sample $admin 'admin_login_attempts_total' @{ result = 'success' }) -eq 1 -and
        (Get-Sample $admin 'admin_config_events_total' @{ result = 'published' }) -eq 3 -and
        (Get-Sample $admin 'admin_config_events_total' @{ result = 'failed' }) -eq 0) `
        "logins $((Get-Sample $admin 'admin_login_attempts_total' @{ result = 'success' })), events published $((Get-Sample $admin 'admin_config_events_total' @{ result = 'published' }))"

    Write-Step 'Label safety of both complete scrapes'
    foreach ($scrape in @(@{ Name = 'gateway'; Data = $gateway }, @{ Name = 'admin'; Data = $admin })) {
        $labels = $scrape.Data.Samples | ForEach-Object { $_.Labels.Keys } | Sort-Object -Unique
        $extra = @($labels | Where-Object { $allowedLabels -notcontains $_ })
        Test-Result "$($scrape.Name): only documented label names" ($extra.Count -eq 0) "$(@($labels).Count) names; unexpected: $extra"
        $secrets = @($apiKey, $created.keyPrefix + '', $client.id, $orders.id, "127.0.0.1:$BackendPort",
            "127.0.0.1:$PostgresPort", "127.0.0.1:$RedisPort", $env:GATEWAY_MANAGEMENT_TOKEN, $env:ADMIN_MANAGEMENT_TOKEN,
            $script:token, $env:API_KEY_PEPPER, $env:BOOTSTRAP_ADMIN_PASSWORD, 'jdbc:', 'r2dbc:')
        $leaked = @($secrets | Where-Object { $_ -and $scrape.Data.Text.Contains($_) })
        Test-Result "$($scrape.Name): no key, client id, service id, address, URL or token in the scrape" ($leaked.Count -eq 0) `
            "$($leaked.Count) found"
    }
    $routes = @($gateway.Samples | Where-Object { $_.Labels.ContainsKey('route') } | ForEach-Object { $_.Labels.route } |
        Sort-Object -Unique)
    Test-Result 'route label values are configured route ids or "none"' `
        (($routes | Where-Object { $_ -notin @('demo-orders', 'none') }).Count -eq 0) ($routes -join ', ')

    Write-Step 'Scrapes and probes are not API traffic'
    $before = Get-RequestTotal (Get-Scrape $gatewayManagement $env:GATEWAY_MANAGEMENT_TOKEN)
    Start-Sleep -Seconds 2
    $rowsBefore = [int](docker exec $postgresName psql -U apigw -d apigateway -At -c 'SELECT count(*) FROM request_logs')
    $gatewayLog = Join-Path $logDir 'gateway-service.log'
    $linesBefore = @(Get-Content $gatewayLog).Count
    for ($i = 0; $i -lt 10; $i++) {
        Get-Scrape $gatewayManagement $env:GATEWAY_MANAGEMENT_TOKEN | Out-Null
        Get-Status "$gatewayManagement/actuator/health/readiness" @{} | Out-Null
        Get-Status "$gatewayManagement/actuator/health/liveness" @{} | Out-Null
        Get-Status "$gatewayManagement/actuator/prometheus" @{} | Out-Null
    }
    Start-Sleep -Seconds 2
    $after = Get-RequestTotal (Get-Scrape $gatewayManagement $env:GATEWAY_MANAGEMENT_TOKEN)
    $rowsAfter = [int](docker exec $postgresName psql -U apigw -d apigateway -At -c 'SELECT count(*) FROM request_logs')
    $newLines = @(Get-Content $gatewayLog | Select-Object -Skip $linesBefore)
    Test-Result '40 management requests add no gateway request metric' ($after -eq $before) "total $before -> $after"
    Test-Result '... and no request-log row' ($rowsAfter -eq $rowsBefore) "rows $rowsBefore -> $rowsAfter"
    Test-Result '... and no log line' ($newLines.Count -eq 0) "$($newLines.Count) new lines in the gateway log"

    Write-Step 'Redis paused: both services stay live and ready'
    docker pause $redisName | Out-Null
    try {
        Start-Sleep -Seconds 1
        $statuses = @(
            (Get-Status "$gatewayManagement/actuator/health/liveness" @{}),
            (Get-Status "$gatewayManagement/actuator/health/readiness" @{}),
            (Get-Status "$adminManagement/actuator/health/liveness" @{}),
            (Get-Status "$adminManagement/actuator/health/readiness" @{}))
        Test-Result 'Gateway live/ready, admin live/ready' (($statuses -join ' ') -eq '200 200 200 200') ($statuses -join ' ')
        $health = (Invoke-Http 'GET' "$gatewayManagement/actuator/health" (Bearer $env:GATEWAY_MANAGEMENT_TOKEN)).Body |
            ConvertFrom-Json
        Test-Result 'Detailed gateway health reports Redis DOWN' ($health.components.redis.status -eq 'DOWN') `
            "overall $($health.status), redis $($health.components.redis.status)"
    } finally {
        docker unpause $redisName | Out-Null
    }

    Write-Step 'PostgreSQL paused: gateway stays ready (configuration loaded); admin becomes unready, stays live'
    docker pause $postgresName | Out-Null
    try {
        Start-Sleep -Seconds 1
        $statuses = @(
            (Get-Status "$gatewayManagement/actuator/health/liveness" @{}),
            (Get-Status "$gatewayManagement/actuator/health/readiness" @{}),
            (Get-Status "$adminManagement/actuator/health/liveness" @{}))
        Test-Result 'Gateway live/ready, admin live' (($statuses -join ' ') -eq '200 200 200') ($statuses -join ' ')
        $adminReady = Invoke-Http 'GET' "$adminManagement/actuator/health/readiness" @{}
        Test-Result 'Admin readiness 503, status only' ($adminReady.Status -eq 503 -and $adminReady.Body -eq '{"status":"DOWN"}') `
            "$($adminReady.Status) $($adminReady.Body)"
    } finally {
        docker unpause $postgresName | Out-Null
    }
    $back = Wait-Until { (Get-Status "$adminManagement/actuator/health/readiness" @{}) -eq 200 } 30
    Test-Result 'Admin ready again after PostgreSQL returns' $back ''
} finally {
    if ($KeepRunning) {
        Write-Host ''
        Write-Host "Left running (-KeepRunning). Logs: $logDir"
    } else {
        Write-Step 'Stopping everything this script started'
        foreach ($process in $processes) {
            if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
        }
        docker rm -f $postgresName $redisName *>$null
        foreach ($name in 'API_KEY_PEPPER', 'ADMIN_JWT_SECRET', 'GATEWAY_MANAGEMENT_TOKEN', 'ADMIN_MANAGEMENT_TOKEN',
                'BOOTSTRAP_ADMIN_USERNAME', 'BOOTSTRAP_ADMIN_PASSWORD', 'ADMIN_DB_URL', 'ADMIN_DB_USERNAME',
                'ADMIN_DB_PASSWORD', 'GATEWAY_R2DBC_URL', 'GATEWAY_DB_USERNAME', 'GATEWAY_DB_PASSWORD', 'REDIS_HOST',
                'REDIS_PORT', 'APIGW_SSRF_ALLOW_HTTP', 'APIGW_SSRF_ALLOW_LOOPBACK', 'APIGW_SSRF_ALLOWED_PORTS') {
            Remove-Item "Env:$name" -ErrorAction SilentlyContinue
        }
        Write-Host '  Done'
    }
}

Write-Host ''
if ($failures -gt 0) {
    Write-Host "$failures check(s) FAILED" -ForegroundColor Red
    exit 1
}
Write-Host 'All checks passed' -ForegroundColor Green
