<#
.SYNOPSIS
    Local end-to-end demonstration of gateway API-key authentication and service-level access control.

.DESCRIPTION
    1. Starts PostgreSQL 18.7 and Redis 8.10.5 in Docker (loopback ports only).
    2. Starts admin-service, demo-backend and gateway-service from the jars built by
       ".\mvnw.cmd -B -ntp verify" (or "package").
    3. Configures everything through the admin REST API, as an administrator would: two backend services, one
       client, one API key, one access grant.
    4. Sends real HTTP requests through the gateway and checks each answer (401, 200, 403, 404), then suspends the
       client, re-activates it and revokes the key through the admin API, and measures how fast the gateway applies
       each change.

    All secrets (database password, API-key pepper, JWT secret, administrator password) are generated randomly for
    this run, passed only as environment variables and never printed; the API key is shown by its prefix only.
    Everything the script started is stopped at the end, also when a check fails (unless -KeepRunning is given).

    Requirements: Docker, Java 21 on PATH, the three jars built. Windows PowerShell 5.1 or later.

.EXAMPLE
    .\mvnw.cmd -B -ntp verify
    powershell -ExecutionPolicy Bypass -File .\scripts\demo-gateway-auth.ps1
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
$logDir = Join-Path $env:TEMP "apigw-demo-$runId"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$postgresName = "apigw-demo-postgres-$runId"
$redisName = "apigw-demo-redis-$runId"
$processes = @()
$failures = 0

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

function Wait-Healthy([string]$Name, [int]$Port, $Process, [string]$HealthUrl) {
    $deadline = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $deadline) {
        if ($Process.HasExited) {
            throw "$Name exited during startup (code $($Process.ExitCode)); see $logDir"
        }
        try {
            $health = Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 $HealthUrl
            if ($health.StatusCode -eq 200) {
                Write-Host "  $Name is up on port $Port"
                return
            }
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    throw "$Name was not healthy within 120 s; see $logDir"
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
    Wait-Healthy $Name $Port $process $healthUrl
}

Add-Type -AssemblyName System.Net.Http
$http = New-Object System.Net.Http.HttpClient
$http.Timeout = [TimeSpan]::FromSeconds(15)

function Invoke-Gateway([string]$Path, [string]$ApiKey, [hashtable]$Headers) {
    $request = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get,
        "http://127.0.0.1:$GatewayPort$Path")
    if ($ApiKey) {
        [void]$request.Headers.TryAddWithoutValidation('X-API-Key', $ApiKey)
    }
    if ($Headers) {
        foreach ($name in $Headers.Keys) {
            [void]$request.Headers.TryAddWithoutValidation($name, $Headers[$name])
        }
    }
    $response = $http.SendAsync($request).GetAwaiter().GetResult()
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    return [pscustomobject]@{ Status = [int]$response.StatusCode; Body = $body }
}

function Wait-GatewayStatus([string]$Path, [string]$ApiKey, [int]$Expected, [int]$TimeoutSeconds) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $result = Invoke-Gateway $Path $ApiKey
        if ($result.Status -eq $Expected) {
            return [pscustomobject]@{ Result = $result; Millis = $watch.ElapsedMilliseconds }
        }
        Start-Sleep -Milliseconds 50
    } while ($watch.Elapsed.TotalSeconds -lt $TimeoutSeconds)
    return [pscustomobject]@{ Result = $result; Millis = -1 }
}

function Invoke-Admin([string]$Method, [string]$Path, $Body) {
    $parameters = @{
        Method      = $Method
        Uri         = "http://127.0.0.1:$AdminPort$Path"
        Headers     = @{ Authorization = "Bearer $script:token" }
        ContentType = 'application/json'
    }
    if ($null -ne $Body) {
        $parameters.Body = ($Body | ConvertTo-Json -Compress)
    }
    return Invoke-RestMethod @parameters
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
    Write-Host '  PostgreSQL and Redis are up'

    $env:ADMIN_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/apigateway"
    $env:ADMIN_DB_USERNAME = 'apigw'
    $env:ADMIN_DB_PASSWORD = $dbPassword
    $env:GATEWAY_R2DBC_URL = "r2dbc:postgresql://127.0.0.1:$PostgresPort/apigateway"
    $env:GATEWAY_DB_USERNAME = 'apigw'
    $env:GATEWAY_DB_PASSWORD = $dbPassword
    $env:REDIS_HOST = '127.0.0.1'
    $env:REDIS_PORT = "$RedisPort"
    # Development settings: the demo backend listens on plain HTTP on loopback.
    $env:APIGW_SSRF_ALLOW_HTTP = 'true'
    $env:APIGW_SSRF_ALLOW_LOOPBACK = 'true'
    $env:APIGW_SSRF_ALLOWED_PORTS = "80,443,$BackendPort"

    Write-Step 'Services (admin-service runs the Flyway migrations first)'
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
    $reports = Invoke-Admin Post '/api/v1/backend-services' @{
        name = 'Demo reports'; routeId = 'demo-reports'; pathPrefix = '/api/reports'
        targetUri = "http://127.0.0.1:$BackendPort"; stripPrefix = 2 }
    $client = Invoke-Admin Post '/api/v1/clients' @{ name = 'Demo client'; description = 'Phase 7 demonstration' }
    $created = Invoke-Admin Post "/api/v1/clients/$($client.id)/api-keys" @{ name = 'demo key' }
    $apiKey = $created.apiKey
    Invoke-Admin Post "/api/v1/clients/$($client.id)/access" @{ serviceId = $orders.id } | Out-Null
    Write-Host "  services: demo-orders (granted), demo-reports (not granted)"
    Write-Host "  client $($client.id), key $($created.keyPrefix)... (full key never printed)"

    Write-Step 'Requests through the gateway'
    $first = Wait-GatewayStatus '/api/orders/echo/hello' $apiKey 200 15
    Test-Result 'Valid key, granted service' ($first.Millis -ge 0) "status $($first.Result.Status)"
    $echo = $first.Result.Body | ConvertFrom-Json
    Test-Result 'Backend receives the trusted X-Client-Id' ($echo.headers.'x-client-id' -eq $client.id) `
        "x-client-id=$($echo.headers.'x-client-id')"
    Test-Result 'Backend never receives the API key' ($null -eq $echo.headers.'x-api-key') ''

    $spoofed = Invoke-Gateway '/api/orders/echo/hello' $apiKey @{ 'X-Client-Id' = 'someone-else' }
    Test-Result 'Spoofed X-Client-Id is replaced' `
        ((($spoofed.Body | ConvertFrom-Json).headers.'x-client-id') -eq $client.id) ''

    $anonymous = Invoke-Gateway '/api/orders/echo/hello' $null
    Test-Result 'No key' ($anonymous.Status -eq 401) "status $($anonymous.Status) $($anonymous.Body)"
    $wrong = Invoke-Gateway '/api/orders/echo/hello' ('agw_' + ('A' * 43))
    Test-Result 'Unknown key' ($wrong.Status -eq 401) "status $($wrong.Status)"
    $unknownAnonymous = Invoke-Gateway '/api/no-such-route' $null
    Test-Result 'No key on an unknown path (route existence not revealed)' ($unknownAnonymous.Status -eq 401) `
        "status $($unknownAnonymous.Status)"
    $forbidden = Invoke-Gateway '/api/reports/echo' $apiKey
    Test-Result 'Service not granted' ($forbidden.Status -eq 403) "status $($forbidden.Status) $($forbidden.Body)"
    $notFound = Invoke-Gateway '/api/no-such-route' $apiKey
    Test-Result 'Authenticated, unknown path' ($notFound.Status -eq 404) "status $($notFound.Status)"

    Write-Step 'Changes made through the admin API reach the gateway'
    Invoke-Admin Post "/api/v1/clients/$($client.id)/suspend" $null | Out-Null
    $suspended = Wait-GatewayStatus '/api/orders/echo' $apiKey 403 10
    Test-Result 'Client suspended' ($suspended.Millis -ge 0) "403 after $($suspended.Millis) ms"
    Invoke-Admin Post "/api/v1/clients/$($client.id)/activate" $null | Out-Null
    $activated = Wait-GatewayStatus '/api/orders/echo' $apiKey 200 10
    Test-Result 'Client re-activated' ($activated.Millis -ge 0) "200 after $($activated.Millis) ms"

    Invoke-Admin Post "/api/v1/clients/$($client.id)/access" @{ serviceId = $reports.id } | Out-Null
    $granted = Wait-GatewayStatus '/api/reports/echo' $apiKey 200 10
    Test-Result 'Access granted to the second service' ($granted.Millis -ge 0) "200 after $($granted.Millis) ms"
    Invoke-Admin Delete "/api/v1/clients/$($client.id)/access/$($reports.id)" $null | Out-Null
    $ungranted = Wait-GatewayStatus '/api/reports/echo' $apiKey 403 10
    Test-Result 'Access grant removed' ($ungranted.Millis -ge 0) "403 after $($ungranted.Millis) ms"

    Invoke-Admin Post "/api/v1/clients/$($client.id)/api-keys/$($created.id)/revoke" $null | Out-Null
    $revoked = Wait-GatewayStatus '/api/orders/echo' $apiKey 401 10
    Test-Result 'API key revoked' ($revoked.Millis -ge 0) "401 after $($revoked.Millis) ms"

    Write-Step 'Gateway request log (last lines)'
    Get-Content (Join-Path $logDir 'gateway-service.log') | Select-String 'gateway.requests' |
        Select-Object -Last 6 | ForEach-Object { Write-Host "  $($_.Line.Substring([Math]::Max(0, $_.Line.IndexOf('method='))))" }
    $leaked = Select-String -Path (Join-Path $logDir '*.log') -SimpleMatch -Pattern $apiKey, $env:API_KEY_PEPPER,
        $dbPassword, $env:BOOTSTRAP_ADMIN_PASSWORD -Quiet
    Test-Result 'No key, pepper or password in any service log' (-not $leaked) ''
} finally {
    $http.Dispose()
    if ($KeepRunning) {
        Write-Host ''
        Write-Host "Left running (-KeepRunning). Gateway: http://127.0.0.1:$GatewayPort  Logs: $logDir"
    } else {
        Write-Step 'Stopping everything this script started'
        foreach ($process in $processes) {
            if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
        }
        docker rm -f $postgresName $redisName 2>$null | Out-Null
        foreach ($name in 'API_KEY_PEPPER', 'ADMIN_JWT_SECRET', 'GATEWAY_MANAGEMENT_TOKEN', 'ADMIN_MANAGEMENT_TOKEN',
                'BOOTSTRAP_ADMIN_USERNAME', 'BOOTSTRAP_ADMIN_PASSWORD',
                'ADMIN_DB_URL', 'ADMIN_DB_USERNAME', 'ADMIN_DB_PASSWORD', 'GATEWAY_R2DBC_URL', 'GATEWAY_DB_USERNAME',
                'GATEWAY_DB_PASSWORD', 'REDIS_HOST', 'REDIS_PORT', 'APIGW_SSRF_ALLOW_HTTP', 'APIGW_SSRF_ALLOW_LOOPBACK',
                'APIGW_SSRF_ALLOWED_PORTS') {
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
