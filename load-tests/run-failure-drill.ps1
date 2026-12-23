<#
.SYNOPSIS
    Failure drills under load: interrupts and restores services of the isolated load-test stack ("apigw-load") while
    k6 sends a constant request rate through Nginx, and records what clients, Nginx, the gateways and PostgreSQL saw.

.DESCRIPTION
    Runs ONLY against the Compose project "apigw-load" started by run-load-test.ps1 -Action Up; the normal deployment
    ("apigw") and the e2e project are never addressed. Every injected failure is undone by the drill itself (start,
    unpause), and the script checks at the end that every service is running and healthy again.

    Drills (each one k6 run of drill.js, started through run-load-test.ps1 -Action Run -Scenario drill -TimeSeries):
      control       nothing injected: the same load and samplers, to show what the measurement itself costs.
      redis         Redis stopped (connections refused), started; later paused (unresponsive), unpaused. Fail-open.
      redis-closed  Redis stopped and started with the test service set to fail-closed.
      postgres      PostgreSQL stopped and started; later paused for longer than the request-log buffer lasts,
                    unpaused. An unknown (never issued) API key is probed before, during and after each outage.
      gateway       gateway-1 stopped gracefully (SIGTERM) and started; then gateway-2 killed (SIGKILL) and started.
      backend       demo-backend stopped and started; later paused (unresponsive), unpaused.

    Secrets: no secret value is read. Gateway metrics are read inside the gateway containers with the management token
    mounted there (as run-load-test.ps1 does); request_logs are counted with psql inside the PostgreSQL container over
    its local socket. The probe key is a made-up value that was never issued.

    Output, added to the run's result folder (load-tests/results/<id>-drill/, git-ignored):
      drill-report.md       phases, per-phase client results, error windows, Nginx distribution and retries,
                            container health transitions, gateway metrics at phase ends, request-log reconciliation
      events.jsonl          every injection and restore with its UTC time and offset from the load start
      timeline.csv          per second: client outcomes, latency percentiles, dropped iterations, Nginx upstreams
      health.jsonl          container state and health every 2 s
      server-metrics.csv    selected gateway metrics every 5 s (both instances)
      nginx-access.log      Nginx access log of the run (paths and status only; keys are never logged)
      gateway-warnings.log  WARN and ERROR lines of both gateways during the run
      request-logs.txt      request_logs rows of the run's route, by gateway, outcome and status

.EXAMPLE
    .\load-tests\run-load-test.ps1 -Action Up
    .\load-tests\run-failure-drill.ps1 -Drill redis
    .\load-tests\run-failure-drill.ps1 -Drill gateway
    .\load-tests\run-load-test.ps1 -Action Down
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('control', 'redis', 'redis-closed', 'postgres', 'gateway', 'backend')]
    [string] $Drill,

    [ValidateRange(10, 1000)]
    [int] $Rate = 200,

    # Rebuild drill-report.md (and timeline.csv, server-metrics.csv) of an earlier run from its saved files; the
    # request_logs query runs again, so the stack must still be up. Nothing is injected.
    [string] $Analyze
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Project = 'apigw-load'
$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$Deploy = Join-Path $Root 'deploy'
$EnvFile = Join-Path $PSScriptRoot '.work\loadtest.env'
$ResultsRoot = Join-Path $PSScriptRoot 'results'
$Runner = Join-Path $PSScriptRoot 'run-load-test.ps1'
$Services = @('nginx', 'gateway-1', 'gateway-2', 'admin-service', 'demo-backend', 'postgres', 'redis')
$GatewayByAddress = @{ '172.30.210.11:8080' = 'gateway-1'; '172.30.210.12:8080' = 'gateway-2' }
$NginxHostUrl = 'http://127.0.0.1:28080'
# A key in the valid format that was never issued: the gateway must look it up in PostgreSQL.
$UnknownKey = 'agw_' + 'drill-probe-never-issued-key'.PadRight(43, '0')

function Write-Step([string] $Message) { Write-Host "[drill $(Get-Date -Format HH:mm:ss)] $Message" }

function Invoke-Native {
    param([string] $File, [string[]] $Arguments, [switch] $AllowFailure)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $output = & $File @Arguments 2>&1; $code = $LASTEXITCODE } finally { $ErrorActionPreference = $previous }
    $lines = @($output | ForEach-Object { "$_" })
    if ($code -ne 0 -and -not $AllowFailure) {
        throw "$File $($Arguments -join ' ') failed (exit $code):`n$(($lines | Select-Object -Last 20) -join "`n")"
    }
    return ,$lines
}

function Get-ComposeArguments {
    return @('compose', '--project-name', $Project, '--project-directory', $Deploy,
        '-f', (Join-Path $Deploy 'compose.yml'), '-f', (Join-Path $Deploy 'compose.loadtest.yml'), '--env-file', $EnvFile)
}

function Invoke-Compose([string[]] $Arguments, [switch] $AllowFailure) {
    return Invoke-Native -File 'docker' -Arguments ((Get-ComposeArguments) + $Arguments) -AllowFailure:$AllowFailure
}

function Get-ServiceStates {
    $states = [ordered]@{}
    foreach ($service in $Services) {
        $line = (Invoke-Native -File 'docker' -Arguments @('inspect', '-f',
            '{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{end}}', "$Project-$service-1") -AllowFailure) -join ''
        $states[$service] = $line.Trim()
    }
    return $states
}

function Assert-AllHealthy([int] $TimeoutSeconds = 0) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        $states = Get-ServiceStates
        $bad = @($states.Keys | Where-Object { $states[$_] -ne 'running|healthy' })
        if ($bad.Count -eq 0) { return $states }
        Start-Sleep -Seconds 2
    } while ((Get-Date) -lt $deadline)
    throw "Not running and healthy: $(($bad | ForEach-Object { "$_ ($($states[$_]))" }) -join ', ')"
}

function Get-UtcMs { return [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }

# '7m30s' -> 450 (the drill durations use minutes and seconds only).
function ConvertTo-Seconds([string] $Duration) {
    $seconds = 0
    foreach ($m in [regex]::Matches($Duration, '(\d+)(m|s)')) {
        $seconds += [int] $m.Groups[1].Value * $(if ($m.Groups[2].Value -eq 'm') { 60 } else { 1 })
    }
    return $seconds
}

# Unknown-key probe from the host through Nginx; returns "HTTP <status> <problem code>".
function Invoke-UnknownKeyProbe([string] $Prefix) {
    $body = Invoke-Native -File 'curl.exe' -Arguments @('-s', '-m', '10', '-w', '\n%{http_code}', '-H', "X-API-Key: $UnknownKey",
        "$NginxHostUrl$Prefix/echo/probe") -AllowFailure
    $status = ($body | Select-Object -Last 1)
    $code = ''
    if (($body -join "`n") -match '"code"\s*:\s*"([A-Z_]+)"') { $code = $Matches[1] }
    return "HTTP $status $code".Trim()
}

# ---------------------------------------------------------------------------------------------------------------
# Drill definitions: Phase = the label of the period that starts with the step; Do = the injection or restore.
# ---------------------------------------------------------------------------------------------------------------
$probe = { param($ctx) "unknown-key probe: $(Invoke-UnknownKeyProbe $ctx.Prefix)" }
$Definitions = @{
    'control'      = @{ Duration = '3m'; FailMode = 'OPEN'; Steps = @() }
    'redis'        = @{ Duration = '6m'; FailMode = 'OPEN'; Steps = @(
            @{ At = 60;  Phase = 'redis stopped';               Do = { Invoke-Compose @('stop', 'redis') | Out-Null; 'docker compose stop redis' } },
            @{ At = 120; Phase = 'redis started (recovery)';    Do = { Invoke-Compose @('start', 'redis') | Out-Null; 'docker compose start redis' } },
            @{ At = 210; Phase = 'redis paused';                Do = { Invoke-Compose @('pause', 'redis') | Out-Null; 'docker compose pause redis' } },
            @{ At = 270; Phase = 'redis unpaused (recovery)';   Do = { Invoke-Compose @('unpause', 'redis') | Out-Null; 'docker compose unpause redis' } }) }
    'redis-closed' = @{ Duration = '3m'; FailMode = 'CLOSED'; Steps = @(
            @{ At = 45;  Phase = 'redis stopped (fail-closed)'; Do = { Invoke-Compose @('stop', 'redis') | Out-Null; 'docker compose stop redis' } },
            @{ At = 105; Phase = 'redis started (recovery)';    Do = { Invoke-Compose @('start', 'redis') | Out-Null; 'docker compose start redis' } }) }
    'postgres'     = @{ Duration = '7m30s'; FailMode = 'OPEN'; Steps = @(
            @{ At = 30;  Phase = $null;                          Do = $probe },
            @{ At = 60;  Phase = 'postgres stopped';             Do = { Invoke-Compose @('stop', 'postgres') | Out-Null; 'docker compose stop postgres' } },
            @{ At = 90;  Phase = $null;                          Do = $probe },
            @{ At = 120; Phase = 'postgres started (recovery)';  Do = { Invoke-Compose @('start', 'postgres') | Out-Null; 'docker compose start postgres' } },
            @{ At = 180; Phase = $null;                          Do = $probe },
            @{ At = 210; Phase = 'postgres paused';              Do = { Invoke-Compose @('pause', 'postgres') | Out-Null; 'docker compose pause postgres' } },
            @{ At = 240; Phase = $null;                          Do = $probe },
            @{ At = 330; Phase = 'postgres unpaused (recovery)'; Do = { Invoke-Compose @('unpause', 'postgres') | Out-Null; 'docker compose unpause postgres' } },
            @{ At = 420; Phase = $null;                          Do = $probe }) }
    'gateway'      = @{ Duration = '7m30s'; FailMode = 'OPEN'; Steps = @(
            @{ At = 60;  Phase = 'gateway-1 stopped (SIGTERM)'; Do = { Invoke-Compose @('stop', 'gateway-1') | Out-Null; 'docker compose stop gateway-1 (graceful, 30 s grace period)' } },
            @{ At = 120; Phase = 'gateway-1 starting';          Do = { Invoke-Compose @('start', 'gateway-1') | Out-Null; 'docker compose start gateway-1' } },
            @{ At = 240; Phase = 'gateway-2 killed (SIGKILL)';  Do = { Invoke-Compose @('kill', '-s', 'SIGKILL', 'gateway-2') | Out-Null; 'docker compose kill -s SIGKILL gateway-2' } },
            @{ At = 300; Phase = 'gateway-2 starting';          Do = { Invoke-Compose @('start', 'gateway-2') | Out-Null; 'docker compose start gateway-2' } }) }
    'backend'      = @{ Duration = '6m30s'; FailMode = 'OPEN'; Steps = @(
            @{ At = 60;  Phase = 'backend stopped';             Do = { Invoke-Compose @('stop', 'demo-backend') | Out-Null; 'docker compose stop demo-backend' } },
            @{ At = 120; Phase = 'backend starting (recovery)'; Do = { Invoke-Compose @('start', 'demo-backend') | Out-Null; 'docker compose start demo-backend' } },
            @{ At = 210; Phase = 'backend paused';              Do = { Invoke-Compose @('pause', 'demo-backend') | Out-Null; 'docker compose pause demo-backend' } },
            @{ At = 270; Phase = 'backend unpaused (recovery)'; Do = { Invoke-Compose @('unpause', 'demo-backend') | Out-Null; 'docker compose unpause demo-backend' } }) }
}

# ---------------------------------------------------------------------------------------------------------------
# Analysis helpers (C#: the time series has one row per k6 sample, hundreds of thousands of rows).
# ---------------------------------------------------------------------------------------------------------------
Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;

public class DrillSample { public long Ms; public double Latency; public string Outcome; public string Code; public bool RateLimitHeaders; }
public class NginxLine { public long Second; public int Status; public string Upstreams; public string UpstreamStatus; }

public static class DrillAnalysis {
    static List<string> SplitCsv(string line) {
        var fields = new List<string>(); var sb = new StringBuilder(); bool quoted = false;
        for (int i = 0; i < line.Length; i++) {
            char c = line[i];
            if (quoted) {
                if (c == '"') { if (i + 1 < line.Length && line[i + 1] == '"') { sb.Append('"'); i++; } else quoted = false; }
                else sb.Append(c);
            } else if (c == '"') quoted = true;
            else if (c == ',') { fields.Add(sb.ToString()); sb.Clear(); }
            else sb.Append(c);
        }
        fields.Add(sb.ToString());
        return fields;
    }

    public static List<DrillSample> Samples;
    public static List<long> Dropped;

    public static void Load(string path) {
        Samples = new List<DrillSample>(); Dropped = new List<long>();
        using (var file = File.OpenRead(path))
        using (var gz = new GZipStream(file, CompressionMode.Decompress))
        using (var reader = new StreamReader(gz)) {
            var header = SplitCsv(reader.ReadLine());
            int iName = header.IndexOf("metric_name"), iTs = header.IndexOf("timestamp"), iVal = header.IndexOf("metric_value"), iTags = header.IndexOf("extra_tags");
            string line;
            while ((line = reader.ReadLine()) != null) {
                bool drill = line.StartsWith("drill_response,"), dropped = line.StartsWith("dropped_iterations,");
                if (!drill && !dropped) continue;
                var f = SplitCsv(line);
                long ms = long.Parse(f[iTs], CultureInfo.InvariantCulture);
                if (dropped) { Dropped.Add(ms); continue; }
                var s = new DrillSample { Ms = ms, Latency = double.Parse(f[iVal], CultureInfo.InvariantCulture), Outcome = "?", Code = "-" };
                foreach (var kv in f[iTags].Split('&')) {
                    int eq = kv.IndexOf('='); if (eq < 0) continue;
                    string k = kv.Substring(0, eq), v = kv.Substring(eq + 1);
                    if (k == "outcome") s.Outcome = v; else if (k == "code") s.Code = v; else if (k == "rl") s.RateLimitHeaders = v == "y";
                }
                Samples.Add(s);
            }
        }
    }

    public static List<NginxLine> Nginx = new List<NginxLine>();
    static readonly Regex NginxPattern = new Regex("\\[(?<t>[^\\]]+)\\] \"\\S+ (?<p>\\S+) [^\"]*\" (?<s>\\d+) \\d+ upstream=(?<u>.*?) upstream_status=(?<us>.*?) rt=");

    public static void LoadNginx(string path, string prefix) {
        Nginx = new List<NginxLine>();
        foreach (var line in File.ReadLines(path)) {
            var m = NginxPattern.Match(line);
            if (!m.Success || !m.Groups["p"].Value.StartsWith(prefix)) continue;
            var t = DateTimeOffset.Parse(m.Groups["t"].Value, CultureInfo.InvariantCulture);
            Nginx.Add(new NginxLine { Second = t.ToUnixTimeSeconds(), Status = int.Parse(m.Groups["s"].Value), Upstreams = m.Groups["u"].Value, UpstreamStatus = m.Groups["us"].Value });
        }
    }

    static double Pct(List<double> sorted, double p) {
        if (sorted.Count == 0) return double.NaN;
        int i = (int)Math.Ceiling(p / 100.0 * sorted.Count) - 1;
        return sorted[Math.Max(0, Math.Min(sorted.Count - 1, i))];
    }
    static string F(double v) { return double.IsNaN(v) ? "-" : v.ToString("0.0", CultureInfo.InvariantCulture); }

    public static readonly string[] Classes = { "2xx", "429", "503_concurrency_limit", "503_other", "5xx_other", "4xx_other", "none" };

    // Phases: [start ms, end ms) with names. Markdown table of client results per phase.
    public static string PhaseTable(long[] starts, long[] ends, string[] names) {
        var sb = new StringBuilder();
        sb.AppendLine("| Phase | Seconds | Requests | 2xx | 2xx without rate-limit headers | 429 | 503 concurrency limit | other 503 | other 5xx | 4xx | no response | Dropped iterations | p50 | p95 | p99 | max (ms) | Problem codes |");
        sb.AppendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|");
        for (int p = 0; p < names.Length; p++) {
            long a = starts[p], b = ends[p];
            var inPhase = Samples.Where(s => s.Ms >= a && s.Ms < b).ToList();
            var lat = inPhase.Where(s => s.Outcome != "none").Select(s => s.Latency).OrderBy(x => x).ToList();
            var counts = Classes.ToDictionary(c => c, c => inPhase.Count(s => s.Outcome == c));
            int noRl = inPhase.Count(s => s.Outcome == "2xx" && !s.RateLimitHeaders);
            int dropped = Dropped.Count(ms => ms >= a && ms < b);
            var codes = string.Join(", ", inPhase.Where(s => s.Code != "-").GroupBy(s => s.Code).OrderByDescending(g => g.Count()).Select(g => g.Key + " " + g.Count()));
            sb.AppendLine(string.Format(CultureInfo.InvariantCulture, "| {0} | {1:0} | {2} | {3} | {4} | {5} | {6} | {7} | {8} | {9} | {10} | {11} | {12} | {13} | {14} | {15} | {16} |",
                names[p], (b - a) / 1000.0, inPhase.Count, counts["2xx"], noRl, counts["429"], counts["503_concurrency_limit"], counts["503_other"], counts["5xx_other"], counts["4xx_other"], counts["none"], dropped,
                F(Pct(lat, 50)), F(Pct(lat, 95)), F(Pct(lat, 99)), F(lat.Count == 0 ? double.NaN : lat[lat.Count - 1]), codes.Length == 0 ? "-" : codes));
        }
        return sb.ToString();
    }

    // Contiguous seconds (relative to loadStartMs) with any non-2xx response or no response.
    public static string ErrorWindows(long loadStartMs) {
        var bad = Samples.Where(s => s.Outcome != "2xx").GroupBy(s => (s.Ms - loadStartMs) / 1000).OrderBy(g => g.Key).ToList();
        var sb = new StringBuilder();
        if (bad.Count == 0) return "No non-2xx response and no failed request in the whole run.\n";
        sb.AppendLine("| From s | To s | Non-2xx responses | By outcome |");
        sb.AppendLine("|---|---|---|---|");
        int i = 0;
        while (i < bad.Count) {
            int j = i;
            while (j + 1 < bad.Count && bad[j + 1].Key <= bad[j].Key + 2) j++;
            var group = bad.Skip(i).Take(j - i + 1).SelectMany(g => g).ToList();
            var by = string.Join(", ", group.GroupBy(s => s.Outcome + (s.Code == "-" ? "" : " " + s.Code)).OrderByDescending(g => g.Count()).Select(g => g.Key + " " + g.Count()));
            sb.AppendLine(string.Format("| {0} | {1} | {2} | {3} |", bad[i].Key, bad[j].Key, group.Count, by));
            i = j + 1;
        }
        return sb.ToString();
    }

    public static string TimelineCsv(long loadStartMs, Dictionary<string, string> gatewayByAddress) {
        var sb = new StringBuilder();
        sb.AppendLine("second,requests,2xx,2xx_no_ratelimit_headers,429,503_concurrency_limit,503_other,5xx_other,4xx_other,none,dropped_iterations,p50_ms,p99_ms,max_ms,nginx_gateway1,nginx_gateway2,nginx_retried");
        var bySecond = Samples.GroupBy(s => (s.Ms - loadStartMs) / 1000).ToDictionary(g => g.Key, g => g.ToList());
        var droppedBy = Dropped.GroupBy(ms => (ms - loadStartMs) / 1000).ToDictionary(g => g.Key, g => g.Count());
        long startSecond = loadStartMs / 1000;
        var ngBy = Nginx.GroupBy(n => n.Second - startSecond).ToDictionary(g => g.Key, g => g.ToList());
        long last = bySecond.Count == 0 ? 0 : bySecond.Keys.Max();
        for (long sec = 0; sec <= last; sec++) {
            List<DrillSample> list; bySecond.TryGetValue(sec, out list); list = list ?? new List<DrillSample>();
            var lat = list.Where(s => s.Outcome != "none").Select(s => s.Latency).OrderBy(x => x).ToList();
            int d; droppedBy.TryGetValue(sec, out d);
            List<NginxLine> ng; ngBy.TryGetValue(sec, out ng); ng = ng ?? new List<NginxLine>();
            int g1 = ng.Count(n => FinalUpstream(n, gatewayByAddress) == "gateway-1"), g2 = ng.Count(n => FinalUpstream(n, gatewayByAddress) == "gateway-2"), retried = ng.Count(n => n.Upstreams.Contains(","));
            sb.Append(sec); sb.Append(',').Append(list.Count);
            foreach (var c in new[] { "2xx" }) sb.Append(',').Append(list.Count(s => s.Outcome == c));
            sb.Append(',').Append(list.Count(s => s.Outcome == "2xx" && !s.RateLimitHeaders));
            foreach (var c in Classes.Skip(1)) sb.Append(',').Append(list.Count(s => s.Outcome == c));
            sb.Append(',').Append(d).Append(',').Append(F(Pct(lat, 50))).Append(',').Append(F(Pct(lat, 99))).Append(',').Append(F(lat.Count == 0 ? double.NaN : lat[lat.Count - 1]));
            sb.Append(',').Append(g1).Append(',').Append(g2).Append(',').Append(retried).AppendLine();
        }
        return sb.ToString();
    }

    public static string FinalUpstream(NginxLine n, Dictionary<string, string> gatewayByAddress) {
        var parts = n.Upstreams.Split(',');
        var lastPart = parts[parts.Length - 1].Trim();
        string name; return gatewayByAddress.TryGetValue(lastPart, out name) ? name : lastPart;
    }

    public static string NginxPhaseTable(long[] starts, long[] ends, string[] names, Dictionary<string, string> gatewayByAddress) {
        var sb = new StringBuilder();
        sb.AppendLine("| Phase | Requests at Nginx | Answered by gateway-1 | Answered by gateway-2 | Other or none | Retried on the other gateway | Statuses (first attempt → final) |");
        sb.AppendLine("|---|---|---|---|---|---|---|");
        for (int p = 0; p < names.Length; p++) {
            long a = starts[p] / 1000, b = ends[p] / 1000;
            var list = Nginx.Where(n => n.Second >= a && n.Second < b).ToList();
            int g1 = list.Count(n => FinalUpstream(n, gatewayByAddress) == "gateway-1"), g2 = list.Count(n => FinalUpstream(n, gatewayByAddress) == "gateway-2");
            var retried = list.Where(n => n.Upstreams.Contains(",")).ToList();
            var statuses = string.Join(", ", retried.GroupBy(n => n.UpstreamStatus + " → " + n.Status).OrderByDescending(g => g.Count()).Select(g => g.Key + ": " + g.Count()));
            sb.AppendLine(string.Format("| {0} | {1} | {2} | {3} | {4} | {5} | {6} |", names[p], list.Count, g1, g2, list.Count - g1 - g2, retried.Count, statuses.Length == 0 ? "-" : statuses));
        }
        return sb.ToString();
    }

    // When the first request was sent: completion time minus its duration (the harness's own start is about a second
    // earlier than the "[setup]" line the driver waits for).
    public static long FirstSendMs() {
        return Samples.Count == 0 ? 0 : Samples.Min(x => x.Ms - (long)Math.Round(x.Latency));
    }

    public static string ClientTotals() {
        var counts = Classes.Select(c => c + " " + Samples.Count(s => s.Outcome == c));
        return "Total responses " + Samples.Count + ": " + string.Join(", ", counts) + "; dropped iterations " + Dropped.Count;
    }
}
'@

# ---------------------------------------------------------------------------------------------------------------
# Samplers (background jobs, stopped through a marker file).
# ---------------------------------------------------------------------------------------------------------------
$MetricPattern = '^(gateway_requests_seconds_count|gateway_requests_rate_limit_degraded_total|gateway_ratelimit_redis_calls_total|gateway_ratelimit_decisions_total|gateway_request_logs_|gateway_routes_reloads_total|gateway_routes_active|gateway_ratelimit_policies_loads_total|gateway_auth_credential_loads_total|gateway_auth_throttle_unavailable_total|gateway_config_subscription_active|gateway_config_version_poll_failing|gateway_config_resyncs_total|resilience4j_circuitbreaker_state|r2dbc_pool_acquired_connections|r2dbc_pool_pending_connections|jvm_threads_live_threads|process_files_open_files)'

function Start-Samplers([string] $Directory) {
    $marker = Join-Path $Directory '.drill-sampling'
    New-Item -ItemType File -Path $marker -Force | Out-Null
    $compose = Get-ComposeArguments
    $health = Start-Job -ArgumentList $marker, (Join-Path $Directory 'health.jsonl'), $Project, $Services -ScriptBlock {
        param($Marker, $Out, $ProjectName, $ServiceNames)
        # One "docker ps" per sample (cheap), stamped when it returns. The state is "<state>|<health>" as in
        # docker inspect: running|healthy, exited|, paused|unhealthy, running|starting, ...
        while (Test-Path -LiteralPath $Marker) {
            $rows = & docker ps -a --filter "label=com.docker.compose.project=$ProjectName" --format '{{.Names}}|{{.State}}|{{.Status}}' 2>$null
            $ms = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            $states = @{}
            foreach ($s in $ServiceNames) { $states[$s] = 'missing|' }
            foreach ($row in $rows) {
                $name, $state, $status = "$row" -split '\|', 3
                $service = $name -replace "^$ProjectName-", '' -replace '-1$', ''
                if ($ServiceNames -notcontains $service) { continue }
                $healthState = if ($status -match '\(healthy\)') { 'healthy' } elseif ($status -match '\(unhealthy\)') { 'unhealthy' } elseif ($status -match 'health: starting') { 'starting' } else { '' }
                $states[$service] = "$state|$healthState"
            }
            Add-Content -LiteralPath $Out -Value (@{ ms = $ms; states = $states } | ConvertTo-Json -Compress)
            Start-Sleep -Seconds 2
        }
    }
    $metrics = Start-Job -ArgumentList $marker, (Join-Path $Directory 'server-metrics.raw'), $compose, $MetricPattern -ScriptBlock {
        param($Marker, $Out, $Compose, $Pattern)
        # The management token is read inside the container; it never leaves it.
        $script = "read -r t < /run/secrets/GATEWAY_MANAGEMENT_TOKEN; printf 'Authorization: Bearer %s' `$t | curl -s -m 4 -H @- http://127.0.0.1:9080/actuator/prometheus | grep -E '$Pattern'"
        while (Test-Path -LiteralPath $Marker) {
            foreach ($g in @('gateway-1', 'gateway-2')) {
                $ms = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
                $lines = & docker @Compose exec -T $g bash -c $script 2>$null
                Add-Content -LiteralPath $Out -Value "# $ms $g"
                if ($lines) { Add-Content -LiteralPath $Out -Value $lines }
            }
            Start-Sleep -Seconds 4
        }
    }
    return @{ Marker = $marker; Jobs = @($health, $metrics) }
}

function Stop-Samplers($Samplers) {
    Remove-Item -LiteralPath $Samplers.Marker -Force -ErrorAction SilentlyContinue
    Wait-Job $Samplers.Jobs -Timeout 60 | Out-Null
    Remove-Job $Samplers.Jobs -Force
}

# Selected series from the raw metric samples: sum over all label sets of a metric name, or one label match.
$SeriesDefinitions = [ordered]@{
    'requests'                 = @('gateway_requests_seconds_count', $null)
    'rate_limit_degraded'      = @('gateway_requests_rate_limit_degraded_total', $null)
    'redis_calls_success'      = @('gateway_ratelimit_redis_calls_total', 'result="success"')
    'redis_calls_timeout'      = @('gateway_ratelimit_redis_calls_total', 'result="timeout"')
    'redis_calls_error'        = @('gateway_ratelimit_redis_calls_total', 'result="error"')
    'redis_calls_circuit_open' = @('gateway_ratelimit_redis_calls_total', 'result="circuit_open"')
    'redis_breaker_open'       = @('resilience4j_circuitbreaker_state', 'name="rate-limit-redis",state="open"')
    'redis_breaker_half_open'  = @('resilience4j_circuitbreaker_state', 'name="rate-limit-redis",state="half_open"')
    'route_breaker_open'       = @('resilience4j_circuitbreaker_state', 'name="load-drill-[^"]*",state="open"')
    'route_breaker_half_open'  = @('resilience4j_circuitbreaker_state', 'name="load-drill-[^"]*",state="half_open"')
    'logs_accepted'            = @('gateway_request_logs_accepted_total', $null)
    'logs_written'             = @('gateway_request_logs_written_total', $null)
    'logs_dropped'             = @('gateway_request_logs_dropped_total', $null)
    'logs_write_failures'      = @('gateway_request_logs_write_failures_total', $null)
    'logs_buffered'            = @('gateway_request_logs_buffered', $null)
    'route_reload_failures'    = @('gateway_routes_reloads_total', 'result="failure"')
    'policy_load_failures'     = @('gateway_ratelimit_policies_loads_total', 'result="failure"')
    'auth_load_errors'         = @('gateway_auth_credential_loads_total', 'result="error"')
    'config_subscription'      = @('gateway_config_subscription_active', $null)
    'version_poll_failing'     = @('gateway_config_version_poll_failing', $null)
    'config_resyncs'           = @('gateway_config_resyncs_total', $null)
    'r2dbc_acquired'           = @('r2dbc_pool_acquired_connections', $null)
    'r2dbc_pending'            = @('r2dbc_pool_pending_connections', $null)
    'jvm_threads'              = @('jvm_threads_live_threads', $null)
    'open_files'               = @('process_files_open_files', $null)
}

function Convert-ServerMetrics([string] $Directory, [long] $LoadStartMs) {
    $raw = Join-Path $Directory 'server-metrics.raw'
    $samples = New-Object System.Collections.Generic.List[object]
    if (-not (Test-Path -LiteralPath $raw)) { return $samples }
    $current = $null
    foreach ($line in [System.IO.File]::ReadAllLines($raw)) {
        if ($line -match '^# (\d+) (gateway-\d)$') {
            $current = [ordered]@{ ms = [long] $Matches[1]; gateway = $Matches[2]; lines = New-Object System.Collections.Generic.List[string] }
            $samples.Add($current)
        } elseif ($current) { $current.lines.Add($line) }
    }
    $rows = New-Object System.Collections.Generic.List[string]
    $rows.Add('offset_s,gateway,' + (($SeriesDefinitions.Keys) -join ','))
    foreach ($sample in $samples) {
        $values = foreach ($key in $SeriesDefinitions.Keys) {
            $name, $label = $SeriesDefinitions[$key]
            if ($sample.lines.Count -eq 0) { ''; continue }
            $sum = 0.0; $found = $false
            foreach ($l in $sample.lines) {
                if ($l -match "^$name(\{([^}]*)\})? ([0-9.eE+-]+|NaN)$") {
                    # Copy the groups first: the label test below replaces $Matches.
                    $labels = $Matches[2]; $value = $Matches[3]
                    if ($label -and -not ($labels -and $labels -match $label)) { continue }
                    if ($value -ne 'NaN') { $sum += [double] $value }
                    $found = $true
                }
            }
            if ($found) { $sum } else { '' }
        }
        $sample.series = $values
        $rows.Add(('{0:0.0},{1},{2}' -f (($sample.ms - $LoadStartMs) / 1000.0), $sample.gateway, ($values -join ',')))
    }
    [System.IO.File]::WriteAllLines((Join-Path $Directory 'server-metrics.csv'), $rows)
    return $samples
}


# ---------------------------------------------------------------------------------------------------------------
# Report: built only from the files of the result folder (and one request_logs query), so -Analyze can rebuild it.
# ---------------------------------------------------------------------------------------------------------------
function Write-DrillReport([string] $Directory) {
    $definition = $Definitions[$Drill]
    $events = @(Get-Content -LiteralPath (Join-Path $Directory 'events.jsonl') | ForEach-Object { $_ | ConvertFrom-Json })
    $console = (Get-Content -LiteralPath (Join-Path $Directory 'drill-console.log') -Raw)
    if ($console -notmatch '\[setup\] route (\S+) ready') { throw "No route id in $Directory\drill-console.log" }
    $routeId = $Matches[1]
    $prefix = '/api/' + $routeId

    $series = Join-Path $Directory 'timeseries.csv.gz'
    if (-not (Test-Path -LiteralPath $series)) { throw "No time series at $series (see drill-console.log)." }
    [DrillAnalysis]::Load($series)
    $loadStartMs = [DrillAnalysis]::FirstSendMs()
    $loadEndMs = $loadStartMs + 1000 * (ConvertTo-Seconds $definition.Duration)
    [DrillAnalysis]::LoadNginx((Join-Path $Directory 'nginx-access.log'), $prefix)
    $gatewayMap = New-Object 'System.Collections.Generic.Dictionary[string,string]'
    foreach ($k in $GatewayByAddress.Keys) { $gatewayMap[$k] = $GatewayByAddress[$k] }
    [System.IO.File]::WriteAllText((Join-Path $Directory 'timeline.csv'), [DrillAnalysis]::TimelineCsv($loadStartMs, $gatewayMap))

    # Phases: from the first request to the first step, then from each step with a phase name to the next.
    $phaseEvents = @($events | Where-Object { $_.phase } | Select-Object -Skip 1)
    $starts = [long[]] (@($loadStartMs) + @($phaseEvents | ForEach-Object { [long] $_.ms }))
    $ends = [long[]] (@($phaseEvents | ForEach-Object { [long] $_.ms }) + @($loadEndMs + 5000))
    $names = [string[]] (@('baseline') + @($phaseEvents | ForEach-Object { $_.phase }))

    # Request-log reconciliation: rows of this route's path stored by the gateways from the first load request on,
    # read with psql in the PostgreSQL container over its local socket. Selected by path, not route_id: a request
    # refused before routing (for example 503 AUTH_UNAVAILABLE, stored as GATEWAY_ERROR) has no route_id. Setup's
    # probe requests all precede the load; the drill's own unknown-key probes are included (outcome AUTH_INVALID,
    # or GATEWAY_ERROR while PostgreSQL is down).
    # Same clock: k6 and the gateways run in the same Docker VM; created_at is never before the request was sent.
    $fromIso = [DateTimeOffset]::FromUnixTimeMilliseconds($loadStartMs).ToString('o')
    $where = "path LIKE '$prefix/%' AND created_at >= '$fromIso'"
    $sql = "SELECT gateway_instance, coalesce(route_id, '<no route>'), outcome, status_code, rate_limit_degraded, count(*) FROM request_logs WHERE $where GROUP BY 1,2,3,4,5 ORDER BY 1,2,3,4,5; SELECT 'total', count(*), min(created_at), max(created_at) FROM request_logs WHERE $where;"
    $dbRows = Invoke-Compose -Arguments @('exec', '-T', 'postgres', 'psql', '-X', '-At', '-F', ' | ', '-U', 'postgres', '-d', 'apigateway', '-c', $sql) -AllowFailure
    [System.IO.File]::WriteAllLines((Join-Path $Directory 'request-logs.txt'), [string[]] $dbRows)
    $dbPerSecondSql = "SELECT floor(extract(epoch FROM created_at) * 1000 - $loadStartMs)::bigint / 1000 AS s, count(*) FROM request_logs WHERE $where GROUP BY 1 ORDER BY 1;"
    $dbPerSecond = Invoke-Compose -Arguments @('exec', '-T', 'postgres', 'psql', '-X', '-At', '-F', ',', '-U', 'postgres', '-d', 'apigateway', '-c', $dbPerSecondSql) -AllowFailure
    [System.IO.File]::WriteAllLines((Join-Path $Directory 'request-logs-per-second.csv'), [string[]] (@('second,rows') + $dbPerSecond))

    $serverSamples = Convert-ServerMetrics $Directory $loadStartMs
    $health = @()
    $healthFile = Join-Path $Directory 'health.jsonl'
    if (Test-Path -LiteralPath $healthFile) { $health = @(Get-Content -LiteralPath $healthFile | ForEach-Object { $_ | ConvertFrom-Json }) }
    $transitions = New-Object System.Collections.Generic.List[string]
    $previous = @{}
    foreach ($h in $health) {
        foreach ($s in $Services) {
            $state = $h.states.$s
            if ($previous.ContainsKey($s) -and $previous[$s] -ne $state) {
                $transitions.Add(('| {0:0.0} | {1} | {2} | {3} |' -f (($h.ms - $loadStartMs) / 1000.0), $s, $previous[$s], $state))
            }
            $previous[$s] = $state
        }
    }
    $final = if ($health.Count) { $health[-1].states } else { $null }
    $healthyAgain = $final -and @($Services | Where-Object { $final.$_ -ne 'running|healthy' }).Count -eq 0
    $warningCount = @(Get-Content -LiteralPath (Join-Path $Directory 'gateway-warnings.log') -ErrorAction SilentlyContinue).Count

    $k6Summary = $null
    $summaryFile = Join-Path $Directory 'summary.json'
    if (Test-Path -LiteralPath $summaryFile) { $k6Summary = Get-Content -LiteralPath $summaryFile -Raw | ConvertFrom-Json }

    $md = New-Object System.Collections.Generic.List[string]
    $md.Add("# Failure drill: $Drill")
    $md.Add('')
    $md.Add("Route ``$routeId``, $Rate requests/s through Nginx for $($definition.Duration), rate-limit fail mode $($definition.FailMode). First load request sent $([DateTimeOffset]::FromUnixTimeMilliseconds($loadStartMs).ToString('yyyy-MM-dd HH:mm:ss.fff')) UTC; all offsets are seconds from then.")
    $md.Add('')
    $md.Add('## Steps')
    $md.Add('')
    $md.Add('| Offset s | Phase starting | Action and result | Took ms |')
    $md.Add('|---|---|---|---|')
    foreach ($e in $events) {
        $took = if ($e.PSObject.Properties['tookMs']) { $e.tookMs } else { '' }
        $md.Add(('| {0:0.0} | {1} | {2} | {3} |' -f (([long] $e.ms - $loadStartMs) / 1000.0), $(if ($e.phase) { $e.phase } else { '' }), $e.action, $took))
    }
    $md.Add('')
    $md.Add('## Client results per phase (k6)')
    $md.Add('')
    $md.Add([DrillAnalysis]::PhaseTable($starts, $ends, $names))
    $md.Add([DrillAnalysis]::ClientTotals())
    if ($k6Summary) {
        $md.Add('')
        $md.Add("k6 summary: $($k6Summary.requests) requests, p50/p95/p99/max $($k6Summary.latencyMs.p50)/$($k6Summary.latencyMs.p95)/$($k6Summary.latencyMs.p99)/$($k6Summary.latencyMs.max) ms, unexpected error rate $([math]::Round($k6Summary.unexpectedErrorRate * 100, 3)) %, dropped iterations $($k6Summary.droppedIterations).")
    }
    $md.Add('')
    $md.Add('## Seconds with non-2xx responses')
    $md.Add('')
    $md.Add([DrillAnalysis]::ErrorWindows($loadStartMs))
    $md.Add('## Nginx (load requests of this route)')
    $md.Add('')
    $md.Add([DrillAnalysis]::NginxPhaseTable($starts, $ends, $names, $gatewayMap))
    $md.Add("Nginx logged $([DrillAnalysis]::Nginx.Count) requests of this route in all.")
    $md.Add('')
    $md.Add('## Container state transitions (sampled every 2 s)')
    $md.Add('')
    if ($transitions.Count -eq 0) { $md.Add('No state or health change.') } else {
        $md.Add('| Offset s | Service | From | To |'); $md.Add('|---|---|---|---|'); foreach ($t in $transitions) { $md.Add($t) }
    }
    $md.Add('')
    $finalText = if ($final) { ($Services | ForEach-Object { "$_ $($final.$_)" }) -join ', ' } else { 'unknown' }
    $md.Add("Last sample: $finalText; all running and healthy: $healthyAgain.")
    $md.Add('')
    $md.Add('## Gateway metrics at the end of each phase')
    $md.Add('')
    $md.Add('Counters are cumulative since the gateway (re)started; an empty cell means the gateway did not answer. Breaker columns are 1 while the breaker is in that state.')
    $md.Add('')
    $keys = @($SeriesDefinitions.Keys)
    $md.Add('| Phase end | Gateway | ' + ($keys -join ' | ') + ' |')
    $md.Add('|---|---|' + (($keys | ForEach-Object { '---' }) -join '|') + '|')
    for ($p = 0; $p -lt $names.Length; $p++) {
        foreach ($g in @('gateway-1', 'gateway-2')) {
            $last = $serverSamples | Where-Object { $_.gateway -eq $g -and $_.ms -lt $ends[$p] -and $_.ms -ge $starts[$p] } | Select-Object -Last 1
            if ($last) { $md.Add("| $($names[$p]) (t+$([math]::Round(($last.ms - $loadStartMs) / 1000.0))) | $g | " + (($last.series | ForEach-Object { "$_" }) -join ' | ') + ' |') }
        }
    }
    $md.Add('')
    $md.Add('### Change during each phase')
    $md.Add('')
    $md.Add('Counters: increase from the last sample before the phase to the last sample in it (a restart resets them: "reset" then shows the value since the restart). Gauges (breaker states, buffered logs, connections, threads, files): the maximum seen in the phase.')
    $md.Add('')
    $md.Add('| Phase | Gateway | ' + ($keys -join ' | ') + ' |')
    $md.Add('|---|---|' + (($keys | ForEach-Object { '---' }) -join '|') + '|')
    $gauges = @('redis_breaker_open', 'redis_breaker_half_open', 'route_breaker_open', 'route_breaker_half_open', 'logs_buffered', 'config_subscription', 'version_poll_failing', 'r2dbc_acquired', 'r2dbc_pending', 'jvm_threads', 'open_files')
    for ($p = 0; $p -lt $names.Length; $p++) {
        foreach ($g in @('gateway-1', 'gateway-2')) {
            $mine = @($serverSamples | Where-Object { $_.gateway -eq $g -and $_.series -and "$($_.series[0])" -ne '' })
            $before = $mine | Where-Object { $_.ms -lt $starts[$p] } | Select-Object -Last 1
            $inPhase = @($mine | Where-Object { $_.ms -ge $starts[$p] -and $_.ms -lt $ends[$p] })
            if ($inPhase.Count -eq 0) { $md.Add("| $($names[$p]) | $g | no sample (gateway not answering) |"); continue }
            $last = $inPhase[-1]
            $cells = for ($i = 0; $i -lt $keys.Count; $i++) {
                $values = @($inPhase | ForEach-Object { $_.series[$i] } | Where-Object { "$_" -ne '' } | ForEach-Object { [double] $_ })
                if ($values.Count -eq 0) { ''; continue }
                if ($gauges -contains $keys[$i]) { ($values | Measure-Object -Maximum).Maximum; continue }
                $end = [double] $last.series[$i]
                $start = if ($before -and "$($before.series[$i])" -ne '') { [double] $before.series[$i] } else { $null }
                if ($null -eq $start) { "$end (no earlier sample)" } elseif ($end -lt $start) { "reset, $end" } else { $end - $start }
            }
            $md.Add("| $($names[$p]) | $g | " + (($cells | ForEach-Object { "$_" }) -join ' | ') + ' |')
        }
    }
    $md.Add('')
    $md.Add('## Request logs in PostgreSQL (this route''s path, from the first load request)')
    $md.Add('')
    $md.Add('gateway | route_id | outcome | status | rate_limit_degraded | rows; then the total with the first and last created_at:')
    $md.Add('')
    $md.Add('```')
    foreach ($r in $dbRows) { $md.Add($r) }
    $md.Add('```')
    $md.Add('')
    $md.Add("Gateway WARN/ERROR lines during the run: $warningCount (gateway-warnings.log).")
    [System.IO.File]::WriteAllLines((Join-Path $Directory 'drill-report.md'), [string[]] $md)
    Write-Step "report: $(Join-Path $Directory 'drill-report.md')"
    return $healthyAgain
}

# ---------------------------------------------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------------------------------------------
if (-not (Test-Path -LiteralPath $EnvFile)) { throw 'No env file: run run-load-test.ps1 -Action Up first.' }
if ($Analyze) {
    $ok = Write-DrillReport (Resolve-Path -LiteralPath $Analyze).Path
    return
}
$definition = $Definitions[$Drill]
Write-Step "drill '$Drill': checking that every service of $Project is running and healthy"
Assert-AllHealthy -TimeoutSeconds 120 | Out-Null

$existing = @(Get-ChildItem -LiteralPath $ResultsRoot -Directory -Filter '*-drill' -ErrorAction SilentlyContinue | ForEach-Object Name)
$k6Env = @{ RATE = "$Rate"; DURATION = $definition.Duration; FAIL_MODE = $definition.FailMode }
$runJob = Start-Job -ArgumentList $Runner, $k6Env -ScriptBlock {
    param($RunnerPath, $Env6)
    & $RunnerPath -Action Run -Scenario drill -K6Env $Env6 -TimeSeries *>&1 | ForEach-Object { "$_" }
}

# The run's result folder, then the end of k6 setup ("[setup] route ... ready" in the k6 container's output).
$directory = $null
$deadline = (Get-Date).AddSeconds(120)
while (-not $directory) {
    $new = @(Get-ChildItem -LiteralPath $ResultsRoot -Directory -Filter '*-drill' -ErrorAction SilentlyContinue | Where-Object { $existing -notcontains $_.Name })
    if ($new.Count -gt 0) { $directory = $new[0].FullName; break }
    if ((Get-Date) -gt $deadline -or $runJob.State -ne 'Running') { Receive-Job $runJob | Write-Host; throw 'The drill run did not start.' }
    Start-Sleep -Milliseconds 500
}
$samplers = Start-Samplers $directory
$runStartIso = [DateTime]::UtcNow.AddSeconds(-5).ToString('yyyy-MM-ddTHH:mm:ssZ')
Write-Step "results: $directory; waiting for k6 setup"
$routeId = $null
$deadline = (Get-Date).AddSeconds(240)
while (-not $routeId) {
    $k6 = (Invoke-Native -File 'docker' -Arguments @('ps', '-q', '--filter', "label=com.docker.compose.project=$Project",
        '--filter', 'label=com.docker.compose.service=k6') -AllowFailure) | Where-Object { $_ } | Select-Object -First 1
    if ($k6) {
        $log = (Invoke-Native -File 'docker' -Arguments @('logs', $k6) -AllowFailure) -join "`n"
        if ($log -match '\[setup\] route (\S+) ready') { $routeId = $Matches[1] }
    }
    if (-not $routeId) {
        if ((Get-Date) -gt $deadline -or $runJob.State -ne 'Running') {
            Stop-Samplers $samplers; Receive-Job $runJob | Write-Host; throw 'k6 setup did not finish.'
        }
        Start-Sleep -Milliseconds 500
    }
}
# Step times count from here (about a second after k6's real load start; the report uses the first request's time).
$stepClockMs = Get-UtcMs
$context = @{ Prefix = '/api/' + $routeId }
Write-Step "load started (route $routeId, $Rate requests/s for $($definition.Duration), fail mode $($definition.FailMode))"

$events = New-Object System.Collections.Generic.List[object]
$events.Add([ordered]@{ ms = $stepClockMs; phase = 'baseline'; action = 'k6 setup finished (driver clock starts)' })
foreach ($step in $definition.Steps) {
    $due = $stepClockMs + 1000 * $step.At
    while ((Get-UtcMs) -lt $due) { Start-Sleep -Milliseconds 100 }
    $ms = Get-UtcMs
    try { $result = (& $step.Do $context) -join ' ' } catch { $result = "FAILED: $($_.Exception.Message)" }
    $doneMs = Get-UtcMs
    $events.Add([ordered]@{ ms = $ms; phase = $step.Phase; action = $result; tookMs = $doneMs - $ms })
    Write-Step ("t+{0,5:0.0}s  {1}  ({2} ms)" -f (($ms - $stepClockMs) / 1000.0), $result, ($doneMs - $ms))
}
[System.IO.File]::WriteAllLines((Join-Path $directory 'events.jsonl'), [string[]] ($events | ForEach-Object { $_ | ConvertTo-Json -Compress }))

Write-Step 'all steps done; waiting for k6 to finish'
Wait-Job $runJob -Timeout 900 | Out-Null
$runnerOutput = @(Receive-Job $runJob)
Remove-Job $runJob -Force
[System.IO.File]::WriteAllLines((Join-Path $directory 'drill-console.log'), [string[]] $runnerOutput)

# Every injected failure must be undone: wait until every service is healthy again (gateways need up to ~2 min).
Write-Step 'waiting until every service is running and healthy again'
try { Assert-AllHealthy -TimeoutSeconds 240 | Out-Null } catch { Write-Warning $_.Exception.Message }
Start-Sleep -Seconds 3
Stop-Samplers $samplers

# Nginx access log (paths and status only) and the gateways' WARN/ERROR lines of the run.
Start-Process -FilePath 'docker' -ArgumentList @('logs', '--since', $runStartIso, "$Project-nginx-1") -NoNewWindow -Wait `
    -RedirectStandardOutput (Join-Path $directory 'nginx-access.log') -RedirectStandardError (Join-Path $directory 'nginx-error.log')
$warnings = New-Object System.Collections.Generic.List[string]
foreach ($g in @('gateway-1', 'gateway-2')) {
    $lines = Invoke-Native -File 'docker' -Arguments @('logs', '--since', $runStartIso, "$Project-$g-1") -AllowFailure
    foreach ($l in $lines) { if ($l -match '\s(WARN|ERROR)\s') { $warnings.Add("$g $l") } }
}
[System.IO.File]::WriteAllLines((Join-Path $directory 'gateway-warnings.log'), [string[]] $warnings)

Start-Sleep -Seconds 5   # the request-log writers flush every second
Write-Step 'analysing'
$healthyAgain = Write-DrillReport $directory
if (-not $healthyAgain) { throw 'Not every service is running and healthy again after the drill.' }
