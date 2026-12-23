# Load-test harness (Phase 12)

k6 scenarios and a PowerShell runner that measure the gateway through Nginx on an **isolated copy** of the Docker
Compose deployment. Results are measurements on this machine (Docker Desktop, shared CPUs), not production capacity.

## Isolation

| | Normal deployment | E2E tests | Load tests |
|---|---|---|---|
| Compose project | `apigw` | `apigw-e2e` | `apigw-load` |
| Compose files | `compose.yml` | `compose.yml` | `compose.yml` (unchanged) + `compose.loadtest.yml` (adds only `k6`) |
| Subnets (edge / backend / data) | 172.30.10/20/30.0/24 | 172.30.110/120/130.0/24 | 172.30.210/220/230.0/24 |
| Host ports (Nginx / admin API) | 127.0.0.1:8080 / 8081 | 18080 / 18081 | 28080 / 28081 |
| Image tag | `0.1.0-SNAPSHOT` | `e2e` | `load` |
| Volumes | `apigw_*` | `apigw-e2e_*` | `apigw-load_*` (deleted by `Down`) |

- **Project guard:** the runner only ever addresses the project `apigw-load`. It refuses to start if one of its
  subnets is already used by another Docker network.
- **Test data:** each k6 run creates its own uniquely named backend service, a load client and a probe client
  (each with an API key and an access grant), and the rate-limit policies in `setup()`. `teardown()` deletes them,
  and also runs after an abort.
- **Request logs** written during the runs stay in the `apigw-load` database until `Down` deletes its volume.

## Secrets

The runner reads no secret value; the only value it takes from `deploy/.env` is `APIGW_SECRETS_DIR`, a folder path,
which it writes into the git-ignored `load-tests/.work/loadtest.env` together with the overrides above.
- **k6:** it gets the bootstrap administrator's user name and password as the existing Compose secret files,
  `/run/secrets/...` inside its container, and uses them only to log in to the admin API. The test API key and the
  admin token exist only in k6's memory and in the throwaway database. `handleSummary` never writes setup data.
- **Metric snapshots:** these read each gateway's management token inside the gateway container and pass it to
  `curl` on standard input.
- **Requirement:** the bootstrap files `BOOTSTRAP_ADMIN_USERNAME` and `BOOTSTRAP_ADMIN_PASSWORD` must exist in the
  secrets folder.

## Usage

Prerequisites: Docker Desktop, the jars (`.\mvnw.cmd -B -ntp package -DskipTests`) and the secrets folder
(`deploy\generate-secrets.ps1`). Run from the repository root:

```powershell
.\load-tests\run-load-test.ps1 -Action Up                       # build the :load images, start apigw-load, wait until healthy
.\load-tests\run-load-test.ps1 -Action Run -Scenario baseline -K6Env @{ RATE = '50'; DURATION = '2m' }
.\load-tests\run-load-test.ps1 -Action Run -Scenario sustained -K6Env @{ RATE = '200'; DURATION = '10m' }
.\load-tests\run-load-test.ps1 -Action Run -Scenario spike
.\load-tests\run-load-test.ps1 -Action Run -Scenario stress
.\load-tests\run-load-test.ps1 -Action Status
.\load-tests\run-load-test.ps1 -Action Down                     # remove containers, networks, volumes and :load images
```

`-StatsIntervalSeconds` (default 5) sets the `docker stats` sampling interval; `-KeepImages` on `Down` keeps the
images.

## Setup order and a fresh token bucket

1. Create the service, the load client (key and grant) and a separate probe client (key and grant).
2. Wait until both gateways route the service: 3 consecutive 200s each, sent directly with the **probe** client's key.
3. Only then create the load client's policy, then a *sentinel* policy for the probe client with a different
   capacity (997, 998 or 999). Wait until each gateway answers the probe client with `X-RateLimit-Limit` equal to the
   sentinel.

Why the load starts with a full bucket:
- **No setup traffic on the load client:** its key is never used during setup, so none of its buckets lose tokens
  before the load starts, including the default-policy bucket when `RL_POLICY=none`.
- **A new bucket per policy:** a policy's bucket key contains the policy's id (`apigw:rl:p:<policyId>:<clientId>`),
  so a new policy starts with a full bucket.
- **The sentinel proves propagation:** gateways reload all policies as one snapshot and never replace it with an
  older one. A gateway that applies the sentinel, created after the load policy, therefore has the load policy too.

Evidence in every run: `summary.md` reports the highest `X-RateLimit-Remaining` and `X-RateLimit-Limit` seen during
the load. With a fresh bucket, Remaining = Limit - 1.

## Scenarios

All scenarios use arrival-rate executors (requests per second, independent of response time) and stop at
`MAX_VUS` concurrent requests (default 190, below Nginx's `limit_conn` of 200 connections per client address).
`spike.js` and `stress.js` pre-allocate 100 VUs (at most `MAX_VUS`): creating VUs while the rate jumps made k6 drop
iterations in the first spike run, a limit of the load generator, not of the gateway.

`spike.js` and `stress.js` also report every stage separately ("Per stage" in `summary.md`, `stages` in
`summary.json`): the spike's `before`, `ramp-up`, `spike`, `ramp-down` and `after`, and each stress step (its 5 s ramp
plus its hold) with its target and achieved rate, p50 / p95 / p99 / max and error rates. Each request is assigned to
a stage by the time since setup finished.

| Script | Shape | Variables (defaults) |
|---|---|---|
| `baseline.js` | constant low rate | `RATE` 50, `DURATION` 2m, `MAX_VUS` 50 |
| `sustained.js` | constant rate for a long time | `RATE` 200, `DURATION` 10m, `MAX_VUS` 190 |
| `spike.js` | base, jump to spike, back to base | `BASE_RATE` 50, `SPIKE_RATE` 500, `BASE_DURATION` 1m, `SPIKE_DURATION` 30s, `RAMP` 5s |
| `stress.js` | rising steps until failure | `START_RATE` 100, `STEP_RATE` 100, `STEPS` 8, `STEP_DURATION` 1m; aborts when more than `ABORT_ERROR_RATE` (0.10) of requests fail unexpectedly (see below) |

Common variables (`lib/harness.js`):
- **Target:** `TARGET_PATH` (`/echo/load`; for example `/delay/20`), `METHOD` (`GET`, or `POST` with a 256-byte body).
- **The test client's policy:** `RL_BURST`, `RL_TOKENS`, `RL_PERIOD` (100000 / 100000 per 1 s, effectively unlimited;
  within `RateLimitBounds`). `RL_POLICY=none` creates no policy, so the gateway default of 100 per minute applies.
- **The test service:** `FAIL_MODE` (`OPEN` or `CLOSED`) and `RESPONSE_TIMEOUT_MS` (5000).

### Error classification

| Response | Counted as | In `load_unexpected_errors` (stress abort) |
|---|---|---|
| 2xx | `2xx` | no |
| 429 (rate limit, auth throttle, Nginx `limit_conn`) | `429` | no |
| 503 with Problem Details code `UPSTREAM_CONCURRENCY_LIMIT` (the gateway's intentional per-route bulkhead) | `503 concurrency limit` | no |
| any other 503 (`UPSTREAM_UNAVAILABLE`, `RATE_LIMIT_UNAVAILABLE`, `AUTH_UNAVAILABLE`, a backend's own 503, no JSON body) | `other 503` | **yes** |
| any other 5xx (500, 502, 504, ...) | `other 5xx` | **yes** |
| no response (connection error or the 30 s client timeout) | `none` | **yes** |
| other 4xx | `other 4xx` | no |

The concurrency-limit code is read from the `application/problem+json` body's `code` field. A 503 without that exact
code is never treated as intentional.

## Results

Each run writes `load-tests/results/<yyyyMMdd-HHmmss>-<scenario>/` (git-ignored):

| File | Content |
|---|---|
| `summary.md`, `summary.json` | k6, load phase only:<br>• requests and requests per second;<br>• p50 / p90 / p95 / p99 / avg / min / max latency;<br>• the non-2xx rate, and the unexpected-error rate (see "Error classification");<br>• counts per status class (503 split into concurrency limit and other), the highest `X-RateLimit-Remaining` / `-Limit` seen, the number of setup requests, dropped iterations (the generator could not keep up), max VUs, failed thresholds.<br><br>The runner appends:<br>• the gateways' own counts for the run (requests, request logs accepted / written / dropped, rate-limit decisions, degraded requests, requests per gateway);<br>• a CPU and memory table per container. |
| `k6-console.log` | k6 output |
| `docker-stats.jsonl`, `docker-stats-summary.csv` | `docker stats` samples, and the average and maximum per container |
| `metrics-gateway-N-before.prom`, `-after.prom` | full Prometheus scrapes of each gateway |
| `run.json` | parameters, image ids, the k6 image digest, Docker host CPUs and memory, start and end times, the k6 exit code |

k6 exit code 99 means a threshold failed, for example the stress abort.

## Known limits

- **Shared CPUs:** k6, Nginx, both gateways, PostgreSQL and Redis share the Docker host's CPUs (no CPU limits), so
  the load generator competes with the system under test.
- **One client address:** all k6 traffic comes from one address, so Nginx's `limit_conn` of 200 per address caps the
  concurrency, and `MAX_VUS` stays below it by default.
- **Per-route bulkhead:** 25 concurrent requests per route and gateway instance. With slow targets (for example
  `/delay/...`), more than about 50 requests in flight on the one test route are answered
  `503 UPSTREAM_CONCURRENCY_LIMIT`. These are counted as `503 concurrency limit`, not as unexpected errors.
- **Request-rate basis:** the rate is computed over the planned load phase, or for an aborted stress run the time
  since setup ended.
- **Server-side counts:** they include setup's probe requests: at least 3 routing checks per gateway plus at least
  one policy check per gateway. The exact number is in `summary.json` (`setupGatewayRequests`) and in the
  server-side note.

## Failure drills

`run-failure-drill.ps1` interrupts and restores services of the **same isolated project** (`apigw-load`) while
`drill.js` sends a constant rate through Nginx. The results are in [docs/failure-drills.md](../docs/failure-drills.md).

```powershell
.\load-tests\run-load-test.ps1 -Action Up
# warm up first (the gateways' JIT needs a few minutes of load), for example:
.\load-tests\run-load-test.ps1 -Action Run -Scenario sustained -K6Env @{ RATE = '200'; DURATION = '2m' }
.\load-tests\run-failure-drill.ps1 -Drill redis          # also: redis-closed, postgres, gateway, backend
.\load-tests\run-load-test.ps1 -Action Run -Scenario verify -K6Env @{ RL_BURST = '20'; RL_TOKENS = '1'; RL_PERIOD = '60' }
.\load-tests\run-load-test.ps1 -Action Down
```

| Drill | Injected (offsets from the load start) |
|---|---|
| `redis` | Redis stopped at 60 s, started at 120 s; paused at 210 s, unpaused at 270 s (fail-open service) |
| `redis-closed` | Redis stopped at 45 s, started at 105 s (fail-closed service) |
| `postgres` | PostgreSQL stopped at 60 s, started at 120 s; paused at 210 s, unpaused at 330 s; an unknown API key probed at 30, 90, 180, 240 and 420 s |
| `gateway` | gateway-1 stopped (SIGTERM) at 60 s, started at 120 s; gateway-2 killed (SIGKILL) at 240 s, started at 300 s |
| `backend` | demo-backend stopped at 60 s, started at 120 s; paused at 210 s, unpaused at 270 s |

- **How it runs.** The driver starts the run through `run-load-test.ps1 -Action Run -Scenario drill -TimeSeries`,
  waits for k6 setup to finish, then runs each step on time. Afterwards it waits until every service is running and
  healthy again, and fails if one is not.
- **What it records.** It samples container health every 2 s and the gateways' metrics every few seconds. It saves
  the Nginx access log, the gateways' WARN and ERROR lines and the run's `request_logs` rows, and writes
  `drill-report.md` and `timeline.csv` (per second) in the run's result folder.
- **Per-response outcomes.** `drill.js` adds one `drill_response` sample per response (outcome class, Problem
  Details code, whether rate-limit headers were present), written to `timeseries.csv.gz`. The other scenarios do not
  emit it.
- **`verify.js`.** One VU, one iteration, checking:
  - authentication (valid, missing and unknown key) and routing (prefix strip, key not forwarded, unknown route);
  - distributed rate limiting (one shared bucket across both gateways, `429` with `Retry-After`) and key revocation;
  - request logging and analytics through the admin API.

  It writes `verify.md` and `verify.json`.
