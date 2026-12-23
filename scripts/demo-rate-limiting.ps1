<#
.SYNOPSIS
    Local end-to-end demonstration of distributed token-bucket rate limiting with two gateway instances.

.DESCRIPTION
    1. Starts PostgreSQL 18.7 and Redis 8.10.5 in Docker (loopback ports only).
    2. Starts admin-service, demo-backend and TWO gateway-service instances (ports 18080 and 18083) from the jars
       built by ".\mvnw.cmd -B -ntp verify". Both gateways share the same Redis and database.
    3. Configures everything through the admin REST API: a fail-open service ("orders"), a fail-closed service
       ("payments"), two clients with keys and grants, and rate-limit policies.
    4. Shows over real HTTP:
       - a client gets exactly its burst, then 429 with Retry-After, X-RateLimit-* and Problem Details;
       - 60 concurrent requests spread over both gateway instances share ONE quota (exactly the burst passes);
       - updating and deleting a policy through the admin API takes effect (deletion falls back to the default);
       - Redis paused: the fail-open service still answers 200 (without rate-limit headers), the fail-closed
         service answers 503 RATE_LIMIT_UNAVAILABLE; after Redis resumes, both are rate limited again.

    All secrets are generated for this run and never printed. Everything the script started is stopped at the end,
    also when a check fails (unless -KeepRunning is given).

.EXAMPLE
    .\mvnw.cmd -B -ntp verify
    powershell -ExecutionPolicy Bypass -File .\scripts\demo-rate-limiting.ps1
#>
param(
    [int]$GatewayPort = 18080,
    [int]$SecondGatewayPort = 18083,
    [int]$AdminPort = 18081,
    [int]$GatewayManagementPort = 19080,
    [int]$AdminManagementPort = 19081,
    [int]$SecondGatewayManagementPort = 19083,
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
$logDir = Join-Path $env:TEMP "apigw-ratelimit-demo-$runId"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$postgresName = "apigw-rl-demo-postgres-$runId"
$redisName = "apigw-rl-demo-redis-$runId"
$processes = @()
$failures = 0
$gatewayA = "http://127.0.0.1:$GatewayPort"
$gatewayB = "http://127.0.0.1:$SecondGatewayPort"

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

function New-GatewayRequest([string]$BaseUrl, [string]$Path, [string]$ApiKey) {
    $request = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, "$BaseUrl$Path")
    [void]$request.Headers.TryAddWithoutValidation('X-API-Key', $ApiKey)
    return $request
}

function ConvertTo-Result($Response) {
    $headers = @{}
    foreach ($name in 'X-RateLimit-Limit', 'X-RateLimit-Remaining', 'X-RateLimit-Reset', 'Retry-After', 'X-Request-Id') {
        $values = $null
        if ($Response.Headers.TryGetValues($name, [ref]$values)) { $headers[$name] = @($values)[0] }
    }
    $body = $Response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    return [pscustomobject]@{ Status = [int]$Response.StatusCode; Headers = $headers; Body = $body }
}

function Invoke-Gateway([string]$BaseUrl, [string]$Path, [string]$ApiKey) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $result = ConvertTo-Result ($http.SendAsync((New-GatewayRequest $BaseUrl $Path $ApiKey)).GetAwaiter().GetResult())
    $result | Add-Member -NotePropertyName Millis -NotePropertyValue $watch.ElapsedMilliseconds
    return $result
}

function Invoke-Concurrently([string]$Path, [string]$ApiKey, [int]$Count) {
    $tasks = @()
    for ($i = 0; $i -lt $Count; $i++) {
        $target = if ($i % 2 -eq 0) { $gatewayA } else { $gatewayB }
        $tasks += $http.SendAsync((New-GatewayRequest $target $Path $ApiKey))
    }
    [System.Threading.Tasks.Task]::WaitAll([System.Threading.Tasks.Task[]]$tasks)
    return @($tasks | ForEach-Object { ConvertTo-Result $_.Result })
}

function Wait-Until([scriptblock]$Condition, [int]$TimeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        if (& $Condition) { return $true }
        Start-Sleep -Milliseconds 100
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
    $env:REDIS_HOST = '127.0.0.1'
    $env:REDIS_PORT = "$RedisPort"
    $env:APIGW_SSRF_ALLOW_HTTP = 'true'
    $env:APIGW_SSRF_ALLOW_LOOPBACK = 'true'
    $env:APIGW_SSRF_ALLOWED_PORTS = "80,443,$BackendPort"

    Write-Step 'Services: admin-service, demo-backend and two gateway instances'
    Start-Jar 'admin-service' $jars.admin $AdminPort $AdminManagementPort
    Start-Jar 'demo-backend' $jars.backend $BackendPort
    Start-Jar 'gateway-a' $jars.gateway $GatewayPort $GatewayManagementPort
    Start-Jar 'gateway-b' $jars.gateway $SecondGatewayPort $SecondGatewayManagementPort

    Write-Step 'Configuration through the admin REST API'
    $login = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$AdminPort/api/v1/auth/login" `
        -ContentType 'application/json' `
        -Body (@{ username = $env:BOOTSTRAP_ADMIN_USERNAME; password = $env:BOOTSTRAP_ADMIN_PASSWORD } | ConvertTo-Json)
    $script:token = $login.accessToken
    $orders = Invoke-Admin Post '/api/v1/backend-services' @{
        name = 'Demo orders'; routeId = 'demo-orders'; pathPrefix = '/api/orders'
        targetUri = "http://127.0.0.1:$BackendPort"; stripPrefix = 2; rateLimitFailMode = 'OPEN' }
    $payments = Invoke-Admin Post '/api/v1/backend-services' @{
        name = 'Demo payments'; routeId = 'demo-payments'; pathPrefix = '/api/payments'
        targetUri = "http://127.0.0.1:$BackendPort"; stripPrefix = 2; rateLimitFailMode = 'CLOSED' }
    $client = Invoke-Admin Post '/api/v1/clients' @{ name = 'Demo client' }
    $probe = Invoke-Admin Post '/api/v1/clients' @{ name = 'Probe client' }
    $key = (Invoke-Admin Post "/api/v1/clients/$($client.id)/api-keys" @{ name = 'demo key' }).apiKey
    $probeKey = (Invoke-Admin Post "/api/v1/clients/$($probe.id)/api-keys" @{ name = 'probe key' }).apiKey
    foreach ($c in $client, $probe) {
        foreach ($s in $orders, $payments) {
            Invoke-Admin Post "/api/v1/clients/$($c.id)/access" @{ serviceId = $s.id } | Out-Null
        }
    }
    # Service-level policies: every client gets its own bucket of this size. The probe client is used only to see
    # when both gateways have loaded a policy change, without touching the demo client's buckets.
    $ordersPolicy = Invoke-Admin Post '/api/v1/rate-limits' @{
        serviceId = $orders.id; burstCapacity = 5; replenishTokens = 1; replenishPeriodSeconds = 60 }
    Invoke-Admin Post '/api/v1/rate-limits' @{
        serviceId = $payments.id; burstCapacity = 20; replenishTokens = 1; replenishPeriodSeconds = 3600 } | Out-Null
    Write-Host '  orders (fail-open): 5 burst, 1 token/min per client; payments (fail-closed): 20 burst, 1 token/hour'

    $ready = Wait-Until {
        foreach ($g in $gatewayA, $gatewayB) {
            if ((Invoke-Gateway $g '/api/orders/echo' $probeKey).Headers['X-RateLimit-Limit'] -ne '5') { return $false }
            if ((Invoke-Gateway $g '/api/payments/echo' $probeKey).Headers['X-RateLimit-Limit'] -ne '20') { return $false }
        }
        return $true
    } 20
    Test-Result 'Both gateways loaded the policies' $ready ''

    Write-Step 'Burst, then 429 (gateway A)'
    $sequence = @()
    for ($i = 0; $i -lt 6; $i++) { $sequence += Invoke-Gateway $gatewayA '/api/orders/echo' $key }
    $first5 = $sequence[0..4]
    Test-Result 'Exactly the burst of 5 is allowed' (@($first5 | Where-Object Status -eq 200).Count -eq 5) `
        ("remaining: " + (($first5 | ForEach-Object { $_.Headers['X-RateLimit-Remaining'] }) -join ','))
    $limited = $sequence[5]
    $problem = $limited.Body | ConvertFrom-Json
    Test-Result 'The 6th request gets 429 with Retry-After' `
        ($limited.Status -eq 429 -and $limited.Headers['Retry-After'] -eq '60' -and $problem.code -eq 'RATE_LIMITED' `
            -and $problem.requestId -eq $limited.Headers['X-Request-Id']) `
        "status $($limited.Status), Retry-After $($limited.Headers['Retry-After']), body $($limited.Body)"
    $onB = Invoke-Gateway $gatewayB '/api/orders/echo' $key
    Test-Result 'Gateway B sees the same empty bucket' ($onB.Status -eq 429) "status $($onB.Status)"

    Write-Step '60 concurrent requests over both gateways, one shared quota of 20'
    $results = Invoke-Concurrently '/api/payments/echo' $key 60
    $ok = @($results | Where-Object Status -eq 200).Count
    $rejected = @($results | Where-Object Status -eq 429).Count
    $unavailable = @($results | Where-Object Status -eq 503).Count
    Test-Result 'Exactly 20 allowed, 40 rejected' ($ok -eq 20 -and $rejected -eq 40) `
        "200: $ok, 429: $rejected, 503 (Redis check slower than the timeout): $unavailable"

    Write-Step 'Policy update and deletion through the admin API'
    $updated = Invoke-Admin Put "/api/v1/rate-limits/$($ordersPolicy.id)" @{
        burstCapacity = 8; replenishTokens = 1; replenishPeriodSeconds = 60; enabled = $true
        version = $ordersPolicy.version }
    $seen = Wait-Until { (Invoke-Gateway $gatewayB '/api/orders/echo' $probeKey).Headers['X-RateLimit-Limit'] -eq '8' } 10
    $afterUpdate = Invoke-Gateway $gatewayA '/api/orders/echo' $key
    Test-Result 'Updated limit applies on both gateways' ($seen -and $afterUpdate.Headers['X-RateLimit-Limit'] -eq '8') `
        "X-RateLimit-Limit $($afterUpdate.Headers['X-RateLimit-Limit']) (status $($afterUpdate.Status): the bucket keeps its tokens)"
    Invoke-Admin Delete "/api/v1/rate-limits/$($updated.id)" $null | Out-Null
    $seen = Wait-Until { (Invoke-Gateway $gatewayB '/api/orders/echo' $probeKey).Headers['X-RateLimit-Limit'] -eq '100' } 10
    $afterDelete = Invoke-Gateway $gatewayA '/api/orders/echo' $key
    Test-Result 'Deleted policy falls back to the default (100/min)' `
        ($seen -and $afterDelete.Status -eq 200 -and $afterDelete.Headers['X-RateLimit-Limit'] -eq '100') `
        "status $($afterDelete.Status), X-RateLimit-Limit $($afterDelete.Headers['X-RateLimit-Limit'])"

    Write-Step 'Redis paused: fail-open vs fail-closed'
    docker pause $redisName | Out-Null
    try {
        $open = Invoke-Gateway $gatewayA '/api/orders/echo' $key
        Test-Result 'Fail-open service still answers' ($open.Status -eq 200 -and -not $open.Headers['X-RateLimit-Limit']) `
            "status $($open.Status), no X-RateLimit headers, $($open.Millis) ms"
        $closed = Invoke-Gateway $gatewayA '/api/payments/echo' $key
        Test-Result 'Fail-closed service refuses' ($closed.Status -eq 503 -and $closed.Headers['Retry-After'] -eq '5' `
                -and ($closed.Body | ConvertFrom-Json).code -eq 'RATE_LIMIT_UNAVAILABLE') `
            "status $($closed.Status), Retry-After $($closed.Headers['Retry-After']), $($closed.Millis) ms"
        for ($i = 0; $i -lt 12; $i++) { Invoke-Gateway $gatewayA '/api/payments/echo' $key | Out-Null }
        $fast = Invoke-Gateway $gatewayA '/api/payments/echo' $key
        Test-Result 'Circuit open: no Redis timeout per request' ($fast.Status -eq 503 -and $fast.Millis -lt 150) `
            "$($fast.Millis) ms"
    } finally {
        docker unpause $redisName | Out-Null
    }
    $recovered = Wait-Until {
        $r = Invoke-Gateway $gatewayA '/api/orders/echo' $key
        return $r.Headers['X-RateLimit-Limit'] -eq '100'
    } 20
    $payAfter = Invoke-Gateway $gatewayA '/api/payments/echo' $key
    Test-Result 'Redis resumed: both services are rate limited again' `
        ($recovered -and $payAfter.Status -ne 503 -and $payAfter.Headers['X-RateLimit-Limit'] -eq '20') `
        "payments status $($payAfter.Status) (bucket used up earlier), X-RateLimit-Limit $($payAfter.Headers['X-RateLimit-Limit'])"

    Write-Step 'Redis keys and logs'
    $keys = docker exec $redisName redis-cli --scan --pattern 'apigw:rl:*'
    $ttl = docker exec $redisName redis-cli PTTL (@($keys)[0])
    Write-Host "  bucket keys: $(@($keys).Count), e.g. TTL $ttl ms"
    $leaked = Select-String -Path (Join-Path $logDir '*.log') -SimpleMatch -Pattern $key, $probeKey, $env:API_KEY_PEPPER,
        $dbPassword, $env:BOOTSTRAP_ADMIN_PASSWORD -Quiet
    Test-Result 'No key, pepper or password in any service log' (-not $leaked) ''
    $degraded = Select-String -Path (Join-Path $logDir 'gateway-a.log') -Pattern 'rateLimitDegraded=true' -Quiet
    Test-Result 'Fail-open request logged with rateLimitDegraded=true' ([bool]$degraded) ''
} finally {
    # Cleanup must not stop at the first docker error (PowerShell 5.1 turns native stderr into errors).
    $ErrorActionPreference = 'Continue'
    $http.Dispose()
    if ($KeepRunning) {
        Write-Host ''
        Write-Host "Left running (-KeepRunning). Gateways: $gatewayA $gatewayB  Logs: $logDir"
    } else {
        Write-Step 'Stopping everything this script started'
        foreach ($process in $processes) {
            if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
        }
        docker rm -f $postgresName $redisName *>$null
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
