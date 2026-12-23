<#
.SYNOPSIS
    Local end-to-end demonstration of request-log persistence (gateway) and the analytics API (admin-service).

.DESCRIPTION
    1. Starts PostgreSQL 18.7 and Redis 8.10.5 in Docker (loopback ports only).
    2. Starts admin-service, demo-backend and one gateway-service instance from the jars built by
       ".\mvnw.cmd -B -ntp verify".
    3. Configures a service, a client with an API key and grant, and a rate-limit policy of 8 requests (burst)
       through the admin REST API.
    4. Sends a known mix of traffic through the gateway: successes, a backend 404 and 500, rate-limited requests,
       requests without or with a wrong key, and health checks.
    5. Shows over real HTTP that the analytics API reports exactly that traffic (overview, client, service, errors,
       paged request list), that health checks and secrets are not stored, and that records written while
       PostgreSQL is paused are stored once it resumes.

    All secrets are generated for this run and never printed. Everything the script started is stopped at the end,
    also when a check fails (unless -KeepRunning is given).

.EXAMPLE
    .\mvnw.cmd -B -ntp verify
    powershell -ExecutionPolicy Bypass -File .\scripts\demo-request-logs.ps1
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
$logDir = Join-Path $env:TEMP "apigw-requestlog-demo-$runId"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$postgresName = "apigw-log-demo-postgres-$runId"
$redisName = "apigw-log-demo-redis-$runId"
$processes = @()
$failures = 0
$gateway = "http://127.0.0.1:$GatewayPort"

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
                Write-Host "  $Name is up on port $Port"
                return
            }
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    throw "$Name was not healthy within 120 s; see $logDir"
}

Add-Type -AssemblyName System.Net.Http
$http = New-Object System.Net.Http.HttpClient
$http.Timeout = [TimeSpan]::FromSeconds(15)

function Invoke-Gateway([string]$Path, [string]$ApiKey) {
    $request = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, "$gateway$Path")
    if ($ApiKey) { [void]$request.Headers.TryAddWithoutValidation('X-API-Key', $ApiKey) }
    $response = $http.SendAsync($request).GetAwaiter().GetResult()
    $status = [int]$response.StatusCode
    $response.Dispose()
    return $status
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

function Get-Counts($Items, [string]$Key) {
    return (($Items | Sort-Object { "$($_.$Key)" } | ForEach-Object { "$($_.$Key)=$($_.count)" }) -join ' ')
}

try {
    Write-Step 'Secrets for this run (generated, never printed)'
    $dbPassword = New-Secret 24
    $env:API_KEY_PEPPER = New-Secret 48
    $env:ADMIN_JWT_SECRET = New-Secret 48
    # Management (Prometheus scrape) tokens: Base64 of 32 random bytes each, new for every run.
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

    $env:ADMIN_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/apigateway"
    $env:ADMIN_DB_USERNAME = 'apigw'
    $env:ADMIN_DB_PASSWORD = $dbPassword
    $env:GATEWAY_R2DBC_URL = "r2dbc:postgresql://127.0.0.1:$PostgresPort/apigateway"
    $env:GATEWAY_DB_USERNAME = 'apigw'
    $env:GATEWAY_DB_PASSWORD = $dbPassword
    $env:GATEWAY_INSTANCE_ID = 'demo-gateway'
    $env:REDIS_HOST = '127.0.0.1'
    $env:REDIS_PORT = "$RedisPort"
    $env:APIGW_SSRF_ALLOW_HTTP = 'true'
    $env:APIGW_SSRF_ALLOW_LOOPBACK = 'true'
    $env:APIGW_SSRF_ALLOWED_PORTS = "80,443,$BackendPort"

    Write-Step 'Services: admin-service, demo-backend and the gateway'
    Start-Jar 'admin-service' $jars.admin $AdminPort $AdminManagementPort
    Start-Jar 'demo-backend' $jars.backend $BackendPort
    Start-Jar 'gateway' $jars.gateway $GatewayPort $GatewayManagementPort

    Write-Step 'Configuration through the admin REST API'
    $login = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$AdminPort/api/v1/auth/login" `
        -ContentType 'application/json' `
        -Body (@{ username = $env:BOOTSTRAP_ADMIN_USERNAME; password = $env:BOOTSTRAP_ADMIN_PASSWORD } | ConvertTo-Json)
    $script:token = $login.accessToken
    $orders = Invoke-Admin Post '/api/v1/backend-services' @{
        name = 'Demo orders'; routeId = 'demo-orders'; pathPrefix = '/api/orders'
        targetUri = "http://127.0.0.1:$BackendPort"; stripPrefix = 2 }
    $client = Invoke-Admin Post '/api/v1/clients' @{ name = 'Demo client' }
    $second = Invoke-Admin Post '/api/v1/clients' @{ name = 'Second client' }
    $key = (Invoke-Admin Post "/api/v1/clients/$($client.id)/api-keys" @{ name = 'demo key' }).apiKey
    $secondKey = (Invoke-Admin Post "/api/v1/clients/$($second.id)/api-keys" @{ name = 'second key' }).apiKey
    foreach ($c in $client, $second) {
        Invoke-Admin Post "/api/v1/clients/$($c.id)/access" @{ serviceId = $orders.id } | Out-Null
    }
    Invoke-Admin Post '/api/v1/rate-limits' @{
        clientId = $client.id; serviceId = $orders.id; burstCapacity = 8; replenishTokens = 1
        replenishPeriodSeconds = 3600 } | Out-Null
    $ready = Wait-Until { (Invoke-Gateway '/api/orders/echo' $secondKey) -eq 200 } 20
    Test-Result 'Gateway loaded the route' $ready '(the second client made 1 request)'
    # Policy changes reach the gateway through a Redis event; give it a moment before using the demo client's bucket.
    Start-Sleep -Seconds 2
    # The range starts here, after the second client's first request.
    $from = (Get-Date).ToUniversalTime().AddMilliseconds(-200).ToString('yyyy-MM-ddTHH:mm:ss.fffZ')

    Write-Step 'Known traffic through the gateway'
    $statuses = @()
    for ($i = 0; $i -lt 5; $i++) { $statuses += Invoke-Gateway '/api/orders/echo' $key }
    $statuses += Invoke-Gateway '/api/orders/status/404' $key
    $statuses += Invoke-Gateway '/api/orders/fail' $key
    $statuses += Invoke-Gateway '/api/orders/echo' $key
    for ($i = 0; $i -lt 3; $i++) { $statuses += Invoke-Gateway '/api/orders/echo' $key }
    $statuses += Invoke-Gateway '/api/orders/echo' $null
    $statuses += Invoke-Gateway '/api/orders/echo' $null
    # Well-formed but unknown: AUTH_INVALID (a malformed key is treated like a missing one: AUTH_MISSING).
    $unknownKey = 'agw_' + (New-Secret 32).TrimEnd('=').Replace('+', '-').Replace('/', '_')
    $statuses += Invoke-Gateway '/api/orders/echo' $unknownKey
    # The API port serves no actuator endpoint since Phase 10 (404); health-check paths are still never stored.
    for ($i = 0; $i -lt 3; $i++) { $statuses += Invoke-Gateway '/actuator/health' $null }
    $expected = '200 200 200 200 200 404 500 200 429 429 429 401 401 401 404 404 404'
    Test-Result 'Gateway statuses as expected' (($statuses -join ' ') -eq $expected) ($statuses -join ' ')

    Write-Step 'Analytics API (admin-service) over the stored request logs'
    $clientRequests = "/api/v1/analytics/requests?from=$from&clientId=$($client.id)"
    $stored = Wait-Until { (Invoke-Admin Get $clientRequests $null).totalElements -eq 11 } 15
    Test-Result 'All 11 requests of the client are stored (batched, within ~1 s)' $stored ''

    $overview = Invoke-Admin Get "/api/v1/analytics/overview?from=$from&interval=MINUTE" $null
    $s = $overview.summary
    Write-Host "  overview: total=$($s.totalRequests) successful=$($s.successfulRequests) failed=$($s.failedRequests) rateLimited=$($s.rateLimitedRequests) latency avg/min/max=$($s.latency.averageMs)/$($s.latency.minMs)/$($s.latency.maxMs) ms"
    Write-Host "  status codes: $(Get-Counts $overview.statusCodes 'statusCode')"
    Write-Host "  outcomes:     $(Get-Counts $overview.outcomes 'outcome')"
    # 14 requests in the range: 11 of the demo client and 3 without a valid key (health checks are not stored).
    Test-Result 'Overview totals' ($s.totalRequests -eq 14 -and $s.successfulRequests -eq 6 -and
        $s.failedRequests -eq 8 -and $s.rateLimitedRequests -eq 3) ''
    Test-Result 'Status-code distribution' `
        ((Get-Counts $overview.statusCodes 'statusCode') -eq '200=6 401=3 404=1 429=3 500=1') ''
    Test-Result 'Outcome distribution' ((Get-Counts $overview.outcomes 'outcome') -eq
        'AUTH_INVALID=1 AUTH_MISSING=2 RATE_LIMITED=3 SUCCESS=6 UPSTREAM_CLIENT_ERROR=1 UPSTREAM_ERROR=1') ''
    $bucketSum = ($overview.timeSeries | Measure-Object -Property totalRequests -Sum).Sum
    Test-Result 'Volume over time adds up' ($bucketSum -eq 14) "$(@($overview.timeSeries).Count) minute buckets"

    $clientReport = Invoke-Admin Get "/api/v1/analytics/clients/$($client.id)?from=$from" $null
    Test-Result 'Client report' ($clientReport.summary.totalRequests -eq 11 -and $clientReport.summary.failedRequests -eq 5 `
            -and @($clientReport.services).Count -eq 1 -and $clientReport.services[0].routeId -eq 'demo-orders') `
        "total $($clientReport.summary.totalRequests), failed $($clientReport.summary.failedRequests), rate-limited $($clientReport.summary.rateLimitedRequests)"
    $serviceReport = Invoke-Admin Get "/api/v1/analytics/services/$($orders.id)?from=$from" $null
    Test-Result 'Service report' ($serviceReport.summary.totalRequests -eq 11) `
        "total $($serviceReport.summary.totalRequests) (anonymous requests have no service)"
    $errors = Invoke-Admin Get "/api/v1/analytics/errors?from=$from" $null
    Test-Result 'Error report' ($errors.failedRequests -eq 8 -and $errors.errorRate -eq 0.5714) `
        "failed $($errors.failedRequests) of $($errors.totalRequests), rate $($errors.errorRate)"
    $page = Invoke-Admin Get "/api/v1/analytics/requests?from=$from&size=5&page=0" $null
    Test-Result 'Paged request list, newest first' ($page.totalElements -eq 14 -and $page.totalPages -eq 3 -and
        $page.content[0].outcome -eq 'AUTH_INVALID' -and $page.content[0].gatewayInstance -eq 'demo-gateway') `
        "first: $($page.content[0].method) $($page.content[0].path) $($page.content[0].statusCode) $($page.content[0].outcome)"
    try {
        Invoke-RestMethod "http://127.0.0.1:$AdminPort/api/v1/analytics/overview" | Out-Null
        Test-Result 'Analytics needs a token' $false 'answered without a token'
    } catch {
        Test-Result 'Analytics needs a token' ($_.Exception.Response.StatusCode.value__ -eq 401) ''
    }
    try {
        Invoke-Admin Get '/api/v1/analytics/overview?from=2026-01-01T00:00:00Z&to=2026-03-01T00:00:00Z' $null | Out-Null
        Test-Result 'Range over 31 days refused' $false 'accepted'
    } catch {
        Test-Result 'Range over 31 days refused' ($_.Exception.Response.StatusCode.value__ -eq 400) ''
    }

    Write-Step 'What is stored'
    $dump = Join-Path $logDir 'request_logs.json'
    docker exec $postgresName psql -U apigw -d apigateway -At -c 'SELECT row_to_json(r) FROM request_logs r' |
        Set-Content -Encoding utf8 $dump
    $healthRows = docker exec $postgresName psql -U apigw -d apigateway -At -c `
        "SELECT count(*) FROM request_logs WHERE path LIKE '/actuator/health%'"
    Test-Result 'Health checks are not stored' ([int]$healthRows -eq 0) "(including the 3 API-port probes above)"
    $secretInRows = Select-String -Path $dump -SimpleMatch -Pattern $key, $secondKey, $unknownKey,
        $env:API_KEY_PEPPER -Quiet
    Test-Result 'No API key (valid or invalid) or pepper in any stored row' (-not $secretInRows) ''
    $distinct = docker exec $postgresName psql -U apigw -d apigateway -At -c `
        'SELECT count(*) = count(DISTINCT log_id) FROM request_logs'
    Test-Result 'Every stored row has its own log_id (UUIDv7)' ($distinct -eq 't') ''

    Write-Step 'PostgreSQL paused: requests continue, records wait in memory'
    docker pause $postgresName | Out-Null
    try {
        $during = @()
        for ($i = 0; $i -lt 3; $i++) { $during += Invoke-Gateway '/api/orders/echo' $secondKey }
        Test-Result 'Gateway still answers (cached key and grant)' (($during -join ' ') -eq '200 200 200') ($during -join ' ')
        # Longer than the insert timeout (10 s), so the writer sees the failure and starts retrying with backoff.
        Start-Sleep -Seconds 13
    } finally {
        docker unpause $postgresName | Out-Null
    }
    $secondRequests = "/api/v1/analytics/requests?from=$from&clientId=$($second.id)"
    $caughtUp = Wait-Until { (Invoke-Admin Get $secondRequests $null).totalElements -eq 3 } 60
    Test-Result 'Records from the outage are stored after PostgreSQL resumes' $caughtUp `
        '(the 3 requests made during the pause)'
    $gatewayLog = Join-Path $logDir 'gateway.log'
    Test-Result 'Outage and recovery logged once each' `
        ((Select-String -Path $gatewayLog -SimpleMatch 'Request-log persistence failing').Count -eq 1 -and
            (Select-String -Path $gatewayLog -SimpleMatch 'Request-log persistence recovered').Count -eq 1) ''

    $leaked = Select-String -Path (Join-Path $logDir '*.log') -SimpleMatch -Pattern $key, $secondKey, $unknownKey,
        $env:API_KEY_PEPPER, $dbPassword, $env:BOOTSTRAP_ADMIN_PASSWORD, $script:token -Quiet
    Test-Result 'No key, pepper, password or JWT in any service log' (-not $leaked) ''
} finally {
    # Cleanup must not stop at the first docker error (PowerShell 5.1 turns native stderr into errors).
    $ErrorActionPreference = 'Continue'
    $http.Dispose()
    if ($KeepRunning) {
        Write-Host ''
        Write-Host "Left running (-KeepRunning). Gateway: $gateway  Admin: http://127.0.0.1:$AdminPort  Logs: $logDir"
    } else {
        Write-Step 'Stopping everything this script started'
        foreach ($process in $processes) {
            if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
        }
        docker rm -f $postgresName $redisName *>$null
        foreach ($name in 'API_KEY_PEPPER', 'ADMIN_JWT_SECRET', 'GATEWAY_MANAGEMENT_TOKEN', 'ADMIN_MANAGEMENT_TOKEN',
                'BOOTSTRAP_ADMIN_USERNAME', 'BOOTSTRAP_ADMIN_PASSWORD',
                'ADMIN_DB_URL', 'ADMIN_DB_USERNAME', 'ADMIN_DB_PASSWORD', 'GATEWAY_R2DBC_URL', 'GATEWAY_DB_USERNAME',
                'GATEWAY_DB_PASSWORD', 'GATEWAY_INSTANCE_ID', 'REDIS_HOST', 'REDIS_PORT', 'APIGW_SSRF_ALLOW_HTTP',
                'APIGW_SSRF_ALLOW_LOOPBACK', 'APIGW_SSRF_ALLOWED_PORTS') {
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
