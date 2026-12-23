# Failure drills under load

This document records five failure drills run against the Docker Compose deployment while it was serving a constant
request rate:
1. Redis failure.
2. PostgreSQL failure.
3. Gateway instance failure.
4. Backend failure.
5. Recovery and stability afterwards.

Every number comes from a real run. Each run's raw result folder is named in §10. The drills were run on
2026-12-23, after Phase 12.

> **Scope of the numbers.** One developer machine: Docker Desktop on Windows 11 (WSL 2, 12 CPUs, 7.6 GiB for Docker),
> with all components and the load generator sharing those CPUs. The drills show **how the system behaves and
> recovers** when a dependency fails. Their latencies are not production figures. A control run (§3) measures how much
> disturbance this environment adds on its own.

## Contents

1. [Summary](#1-summary)
2. [Environment and method](#2-environment-and-method)
3. [Control run: the environment on its own](#3-control-run-the-environment-on-its-own)
4. [Scenario 1: Redis failure](#4-scenario-1-redis-failure)
5. [Scenario 2: PostgreSQL failure](#5-scenario-2-postgresql-failure)
6. [Scenario 3: gateway instance failure](#6-scenario-3-gateway-instance-failure)
7. [Scenario 4: backend failure](#7-scenario-4-backend-failure)
8. [Scenario 5: recovery and stability](#8-scenario-5-recovery-and-stability)
9. [Findings, defects and recommendations](#9-findings-defects-and-recommendations)
10. [Result folders](#10-result-folders)
11. [Limitations](#11-limitations)
12. [Overall reliability assessment](#12-overall-reliability-assessment)

## 1. Summary

| # | Scenario | Injected | Behaviour as designed? | Recovered without manual action? | Status |
|---|---|---|---|---|---|
| 1 | Redis failure | Redis stopped 60 s and paused 60 s (fail-open service); stopped 60 s (fail-closed service) | Yes: fail-open served every request (0 errors); fail-closed refused with `503 RATE_LIMIT_UNAVAILABLE` | Yes; rate limiting resumed up to **~35 s after Redis was back** (finding D1) | **PASS** |
| 2 | PostgreSQL failure | PostgreSQL stopped 60 s and paused 120 s | Yes, as documented: cached keys worked until the 30 s cache TTL, then requests failed with `503 AUTH_UNAVAILABLE` (finding D2); no request log lost | Yes; errors stopped within 4 s of PostgreSQL returning; delayed logs written within ≤ 30 s | **PASS** (significant availability finding) |
| 3 | Gateway instance failure | gateway-1 stopped (SIGTERM) 60 s; gateway-2 killed (SIGKILL) 60 s | Yes: Nginx moved all traffic to the other gateway, **0 client errors in 90,001 requests** | Yes; restarted gateways took traffic again 13–23 s after `start` | **PASS** |
| 4 | Backend failure | demo-backend stopped 60 s and paused 60 s | Yes: fast `503 UPSTREAM_UNAVAILABLE` (circuit breaker), `504` and concurrency-limit `503` while paused | Yes; traffic flowed again ≤ 26 s after the backend was healthy (breaker open duration, finding D4) | **PASS** |
| 5 | Recovery and stability | — (after drills 1–4, same stack) | All services healthy; load test at the pre-drill level; 15 of 15 functional checks | — | **PASS** |

No application code was changed for these drills. The drills found:
- no defect that breaks the documented design;
- **one unexplained anomaly** (D6: two requests in 1.4 million hung for ~30 s inside a gateway during host stalls);
- several operational findings worth acting on (§9).

## 2. Environment and method

**Isolation.** Every drill ran against the isolated load-test project `apigw-load`:
- the unchanged `deploy/compose.yml` plus `deploy/compose.loadtest.yml`;
- its own subnets 172.30.210–230.0/24, ports 127.0.0.1:28080/28081, `:load` images and volumes;
- [load-tests/README.md](../load-tests/README.md) describes it.

The normal deployment `apigw` was not running and was never addressed. Its 22 volumes were untouched, and no secret
was read or changed.

**Load.** `load-tests/k6/drill.js` sent **200 requests/s** (constant arrival rate, up to 190 VUs) through Nginx:
- `GET /api/<test service>/echo/load`, with a valid API key;
- an effectively unlimited per-client policy (100,000 per second), so a `429` never appears;
- the service's rate-limit fail mode set to fail-open, except in the fail-closed run.

Each run created its own service, client, key, grant and policy, and deleted them afterwards.

**Injection.** `load-tests/run-failure-drill.ps1` waits until k6 setup has finished, then runs fixed steps at fixed
offsets:
- `docker compose stop`, `start`, `pause`, `unpause` or `kill -s SIGKILL` against one service of `apigw-load`;
- a **stop** gives refused connections (a crash or restart);
- a **pause** freezes the process with its connections open (a hung dependency, the harder case).

**Measurements**, per run:
- **k6:** one sample per response, with outcome class, Problem Details code and whether `X-RateLimit-*` headers were
  present. Per second in `timeline.csv`, per phase in the tables below.
- **Nginx access log:** which gateway answered and which requests Nginx retried on the other gateway.
- **Gateway metrics:** the Prometheus endpoint of each gateway, read inside the container every ~5 s (request,
  rate-limit, Redis call, circuit breaker, request-log, reload, auth and pool metrics). No Prometheus server was run;
  the same endpoint is what a Prometheus server would scrape.
- **Container state and health:** every 2 s.
- **Gateway WARN/ERROR log lines.**
- **`request_logs` rows** of the test service's path, counted with `psql` inside the PostgreSQL container.

**Warm-up.** The gateways' JIT needed about 6 minutes of load to reach steady state on the day, longer than in
Phase 12, because the host was busier. Four warm-up runs, about 1 minute at 100 requests/s and then 90 s, 2 min and
2 min at 200 requests/s, preceded the drills. The last one ended at steady state: p50 4.9 ms, p99 10.9 ms, 0 errors.

Times below are **seconds from the first load request** (t+).

## 3. Control run: the environment on its own

Before the remaining drills, `-Drill control` ran the same 3-minute load with every sampler active and **nothing
injected**.

| Requests | 2xx | 503 concurrency limit | Rate limit degraded (fail-open) | No response | p50 / p95 / p99 (ms) | Max (ms) |
|---|---|---|---|---|---|---|
| 35,858 | 35,792 | 65 | 999 | 1 | 9.5 / 113.8 / 437.7 | 10,040.7 |

The disturbances came from **host stalls**, mainly at t+72–81 s and briefly at t+154 s:
- latency rose on both gateways at once (p50 up to 747 ms);
- Redis calls exceeded their 200 ms timeout, so requests were served fail-open;
- the per-route bulkhead briefly filled.

The stalls are outside the application:
- G1 pauses stayed ≤ 43 ms;
- the Docker CLI calls of the sampler themselves took up to 12.7 s;
- one response took 10.04 s at the client.

Similar stalls also appear in the baselines of drill 1. So in the drill tables, isolated bursts of concurrency-limit
`503`s or fail-open responses **in a baseline phase** are environmental, not caused by the injected failure. The one
request without a response is anomaly D6.

## 4. Scenario 1: Redis failure

**Expected (design).** Liveness and readiness of both services ignore Redis.
- **Fail-open service:** requests are served without a rate-limit check (`rateLimitDegraded`, no `X-RateLimit-*`
  headers).
- **Fail-closed service:** requests get `503 RATE_LIMIT_UNAVAILABLE` with `Retry-After`.
- **Redis circuit breaker** (`rate-limit-redis`): opens after repeated failures, so an outage costs no 200 ms timeout
  per request.
- **Recovery:** normal limiting resumes automatically.

### 4.1 Fail-open: Redis stopped (t+60.6 to 120.6 s), then paused (t+210.6 to 270.7 s)

Run `20261223-141021-drill`, 6 minutes.

| Phase | Requests | 2xx | 2xx without rate-limit headers (fail-open) | 503 concurrency limit | Other errors | p50 / p95 / p99 / max (ms) |
|---|---|---|---|---|---|---|
| baseline (61 s) | 11,941 | 11,886 | 499 | 55 | 0 | 6.9 / 294.5 / 782.3 / 1,374.7 |
| Redis stopped (60 s) | 11,955 | 11,955 | 11,704 | 0 | 0 | 4.6 / 15.5 / 208.1 / 261.3 |
| Redis started, recovery (90 s) | 18,013 | 17,992 | 3,995 | 21 | 0 | 6.6 / 32.7 / 373.2 / 1,281.1 |
| Redis paused (60 s) | 11,993 | 11,992 | 11,852 | 1 | 0 | 8.3 / 193.7 / 322.2 / 774.2 |
| Redis unpaused, recovery (94 s) | 17,881 | 17,881 | 1,806 | 0 | 0 | 8.2 / 29.9 / 118.7 / 472.3 |

- **Availability.** No unexpected error in 71,783 requests. Nginx split them exactly in half. Both gateways stayed
  healthy; only the Redis container changed state.
- **Degraded mode.** Three independent counts of fail-open requests agree exactly, at **29,880**:
  - the gateways' `gateway_requests_rate_limit_degraded_total` (phase deltas);
  - k6's responses without rate-limit headers (29,856), plus the 24 degraded concurrency-limit `503`s;
  - the `request_logs` rows with `rate_limit_degraded = true`.

  Breaker and Redis-call metrics showed what happened on each gateway:
  - `resilience4j_circuitbreaker_state{name="rate-limit-redis",state="open"}` was 1 throughout each outage, and
    `gateway_ratelimit_redis_calls_total{result="circuit_open"}` rose to about 5,400 per gateway per outage minute;
  - the version poll (`gateway_config_version_poll_failing`) reported 1;
  - the configuration subscription stayed active.
- **Latency.** p99 stayed at about 200–370 ms during the outages: trial calls of the half-open breaker wait up to the
  200 ms timeout. The baseline's high p99 and 55 concurrency-limit `503`s came from a host stall at t+3–21 s (§3),
  before anything was injected.
- **Recovery after the stop: up to ~35 s (finding D1).** Redis was started at t+120.6 and healthy at t+125.7.
  - gateway-2 resumed real rate limiting by t+124–128.
  - gateway-1 only from t+156 (its ~100 fail-open responses per second stopped then), about 35 s after Redis was
    started, still serving fail-open meanwhile.
  - The gateways' Redis client (Lettuce) had a reconnect attempt refused at t+122, while Redis was still starting.
    Later attempts followed its growing reconnect delay (the gateway logs show "Cannot reconnect" attempts 6–10 s
    apart, in step on both gateways), so the slower gateway waited for its next scheduled attempt.
- **Recovery after the pause: ~9 s.** The TCP connections stayed open, so no reconnect was needed: fail-open
  responses ended at t+279, 8.3 s after the unpause.
- **Request logs:** 71,783 rows for 71,783 requests; none lost or duplicated.

### 4.2 Fail-closed: Redis stopped (t+46.2 to 106.2 s)

Run `20261223-142902-drill`, 3 minutes, the test service set to `FAIL_MODE=CLOSED`.

| Phase | Requests | 2xx | `503 RATE_LIMIT_UNAVAILABLE` | p50 / p95 / p99 / max (ms) |
|---|---|---|---|---|
| baseline (46 s) | 9,231 | 9,231 | 0 | 5.3 / 10.0 / 16.3 / 65.3 |
| Redis stopped (60 s) | 11,999 | 122 | 11,877 | 2.6 / 8.4 / 224.6 / 464.1 |
| Redis started, recovery (79 s) | 14,771 | 7,802 | 6,969 | 3.6 / 12.0 / 45.7 / 256.8 |

- **During the outage**, every request after the first ~0.6 s was refused quickly (p50 2.6 ms) with
  `503 RATE_LIMIT_UNAVAILABLE`. That is the intended fail-closed behaviour. No other status occurred.
- **Recovery took ~26 s after Redis was healthy (D1).** Redis was started at t+106.2 and healthy at t+115.1. Both
  gateways refused their last request at t+141.0 (09:01:31.7 UTC on both). For a fail-closed service the reconnect
  delay is therefore **~35 s of continued outage after Redis has returned**.
- **Request logs:** 36,001 rows (18,846 `RATE_LIMIT_UNAVAILABLE`) for 36,001 requests.
- **Log volume:** 18,920 WARN lines in 3 minutes, one per refused request (finding D8).

**Scenario 1 status: PASS.** Both fail modes behaved as designed, with no unexpected error, and recovered without
intervention. The recovery delay is finding D1.

## 5. Scenario 2: PostgreSQL failure

**Expected (design).**
- **Gateway:** readiness ignores PostgreSQL, and routes and policies stay at their last loaded version.
- **API keys:** cached keys keep working until their cache entry expires (`GATEWAY_AUTH_CACHE_TTL`, 30 s). After
  that, and for uncached keys, the lookup fails with `503 AUTH_UNAVAILABLE`. There is deliberately no "serve stale on
  database failure" ([architecture.md §7.3](architecture.md)).
- **Request logs:** buffered (10,000 per gateway), with failed batches retried with backoff (1 s → 30 s), at most once.
- **admin-service:** its readiness depends on PostgreSQL.

Run `20261223-143253-drill`, 7.5 minutes: PostgreSQL stopped from t+60.2 to 120.3 s, then paused from t+210.2 to
330.3 s. An unknown, never issued API key was probed through Nginx before, during and after each outage.

| Phase | Requests | 2xx | `503 AUTH_UNAVAILABLE` | 503 concurrency limit | Dropped iterations | p50 / p95 / p99 / max (ms) |
|---|---|---|---|---|---|---|
| baseline (60 s) | 12,049 | 12,049 | 0 | 0 | 0 | 3.7 / 5.7 / 7.2 / 21.4 |
| PostgreSQL stopped (60 s) | 8,805 | 5,957 | 2,848 | 0 | 3,011 | 4.2 / 1,883.0 / 2,012.7 / 2,079.7 |
| PostgreSQL started, recovery (90 s) | 17,899 | 17,369 | 514 | 16 | 280 | 3.9 / 7.9 / 1,683.4 / 2,060.4 |
| PostgreSQL paused (120 s) | 12,829 | 699 | 12,130 | 0 | 10,993 | 1,454.8 / 1,982.0 / 2,029.0 / 2,068.5 |
| PostgreSQL unpaused, recovery (125 s) | 24,030 | 23,991 | 0 | 39 | 105 | 3.8 / 6.4 / 16.0 / 2,012.6 |

Unknown-key probe:

| Time | Result |
|---|---|
| t+30 | `401` (157 ms) |
| t+90, PostgreSQL stopped | `503 AUTH_UNAVAILABLE` after 2.08 s |
| t+180 | `401` (88 ms) |
| t+240, PostgreSQL paused | `503 AUTH_UNAVAILABLE` after 2.08 s |
| t+420 | `401` (63 ms) |

- **The valid, cached key stopped working after the cache TTL (finding D2).**
  - **Stop:** requests kept succeeding for ~32 s. From t+92, when the cache entry expired, they failed with
    `503 AUTH_UNAVAILABLE`, after the 2 s lookup timeout. That is why p95 reached 1.9 s.
  - **Pause:** the entry loaded at about t+184 expired at about t+214, 4 s after the pause, and from then on nearly
    every request failed (12,130).
  - **Effect on k6:** 2 s failures tie up VUs, so k6 could not hold 200 requests/s (14,389 dropped iterations in all).
  - **Errors stopped** within 4 s of PostgreSQL being started (last error t+124) and immediately on unpause (t+330).
  - **For all clients**, this is a full outage of the API that begins at most one cache TTL after PostgreSQL fails.
    It is the documented design (no serving of possibly revoked keys), and its cost under load is now measured.
- **Gateway availability.** Both gateways stayed `running|healthy` (readiness `200`) throughout.
  - The route and policy reload failures were counted (per gateway, `gateway_routes_reloads_total{result="failure"}`
    rose by 2 during the stop and 3 during the pause, `gateway_ratelimit_policies_loads_total{result="failure"}` by 1
    and 2), and the last loaded routes and policies stayed in force.
  - **admin-service** turned `unhealthy` 44 s after the stop and 40 s after the pause (its readiness checks the
    database; Docker needs several failed checks), and healthy again within 3–9 s of PostgreSQL returning. As
    designed, this had no effect on gateway traffic.
- **Request logging: nothing lost, writes delayed by up to ~30 s.**
  - `gateway_request_logs_dropped_total` stayed 0, and every accepted record was written.
  - The buffers (`gateway_request_logs_buffered`, sampled every ~5 s) peaked at 4,691 (gateway-1) and 6,177
    (gateway-2) around the stop, and at 6,224 and 7,053 of 10,000 around the 120 s pause.
  - They drained 10–30 s after the restart and 7–17 s after the unpause, in line with the writer's retry backoff
    (up to 30 s).
  - The buffers did not overflow: failing requests (2 s each) lowered the request rate. At a full 100 requests/s per
    gateway, a pause of more than about 100 s would overflow them, and the oldest records would be dropped and
    counted.
- **Reconciliation.** 75,617 `request_logs` rows: 75,612 load requests plus the 5 probes. Requests refused with
  `AUTH_UNAVAILABLE` are stored with outcome `GATEWAY_ERROR` and without `route_id`, because authentication runs
  before routing (finding D3).
- **Log volume:** 15,570 WARN lines.

**Scenario 2 status: PASS.** The behaviour matches the documented design, nothing was lost and recovery was
automatic. D2 is a significant availability trade-off that the design accepts.

## 6. Scenario 3: gateway instance failure

**Expected (design).**
- **Nginx:** round-robin over both gateways, with passive health checks (`max_fails=2 fail_timeout=10s`), and a retry
  on the other gateway only for connection errors and timeouts (`proxy_next_upstream error timeout`, at most 2
  tries).
- **A stopped gateway:** finishes in-flight requests within its 30 s grace period and flushes its request logs.
- **A killed gateway:** loses its buffered request logs (at most once).

Run `20261223-144128-drill`, 7.5 minutes:
- gateway-1 stopped gracefully (`docker compose stop`, SIGTERM) at t+60.4 and started at t+120.3;
- gateway-2 killed (`docker compose kill -s SIGKILL`) at t+240.3 and started at t+300.3.

| Phase | Requests | Errors | Answered by gateway-1 / gateway-2 (Nginx) | Retried by Nginx | p50 / p95 / p99 / max (ms) |
|---|---|---|---|---|---|
| baseline (60 s) | 12,073 | 0 | 5,969 / 5,969 | 0 | 3.6 / 5.4 / 7.1 / 26.9 |
| gateway-1 stopped (60 s) | 11,986 | 0 | 110 / 11,890 | 12 | 3.4 / 5.0 / 6.4 / 1,004.5 |
| gateway-1 starting (120 s) | 24,002 | 0 | 9,681 / 14,319 | 4 | 3.8 / 7.0 / 11.7 / 1,004.3 |
| gateway-2 killed (60 s) | 11,999 | 0 | 11,905 / 93 | 16 | 3.6 / 5.4 / 8.2 / 1,005.9 |
| gateway-2 starting (155 s) | 29,941 | 0 | 16,758 / 13,307 | 3 | 4.3 / 7.9 / 12.6 / 1,004.3 |

- **Availability: 0 errors in 90,001 requests.** The remaining gateway handled 200 requests/s alone without latency
  change (p99 6–8 ms).
- **Retries.**
  - 35 requests reached the failed gateway first and were retried by Nginx on the other one: `502` for refused
    connections, `504` when Nginx's 1 s connect timeout expired.
  - That retry is the 1,004–1,006 ms maximum. After two failures Nginx skipped the gateway for 10 s, then tried it
    again, which explains the few retries every 10 s.
- **Graceful stop.** gateway-1 answered 110 more requests while shutting down (`stop` took 3.3 s). It wrote **every**
  request log before exiting: 44,423 rows, equal to the number of requests Nginx says gateway-1 answered.
- **Crash.** gateway-2 lost **13** request logs (45,565 stored of 45,578 answered), the records still in memory at the
  SIGKILL. This is the documented at-most-once behaviour (finding D5).
- **Rejoining.**
  - Restarted gateways took traffic again 23 s (gateway-1, t+143) and 13 s (gateway-2, t+313) after `start`.
  - Nginx uses a gateway again as soon as it accepts connections, independent of Docker's healthcheck: gateway-1
    received traffic 4 s after Docker reported it healthy (t+139.4), gateway-2 6 s before (t+319.0).
  - gateway-2 first received about a quarter of the traffic, since Nginx still counted its failures, and an even
    share from t+322.
  - With a cold JVM, p99 rose to 17–33 ms for about 5–10 s, without errors.
- **Side effect:** `docker compose start gateway-N` also re-ran the one-shot `db-grants` job, because the gateways
  depend on it with `service_completed_successfully`. The job is idempotent, so this is harmless (finding D9).

**Scenario 3 status: PASS.**

## 7. Scenario 4: backend failure

**Expected (design).**
- **Failed connection:** a refused, reset or closed connection gives `503 UPSTREAM_UNAVAILABLE`; no response within
  `response_timeout_ms` (5 s) gives `504 UPSTREAM_TIMEOUT`.
- **Bulkhead:** 25 concurrent calls per route and gateway, beyond that `503 UPSTREAM_CONCURRENCY_LIMIT`.
- **Circuit breaker:** per route, opens at 50 % failures over 20 calls (at least 10), and stays open for 30 s before a
  half-open trial.

Run `20261223-145014-drill`, 6.5 minutes: demo-backend stopped from t+60.5 to 120.6 s, then paused from t+210.5 to
270.5 s.

| Phase | Requests | 2xx | `503 UPSTREAM_UNAVAILABLE` | `503 CONCURRENCY_LIMIT` | `504 UPSTREAM_TIMEOUT` | p50 / p95 / p99 / max (ms) |
|---|---|---|---|---|---|---|
| baseline (61 s) | 12,107 | 12,107 | 0 | 0 | 0 | 4.1 / 6.4 / 8.8 / 26.3 |
| backend stopped (60 s) | 12,009 | 145 | 11,864 | 0 | 0 | 3.2 / 5.2 / 8.0 / 2,014.5 |
| backend starting, recovery (90 s) | 17,988 | 11,390 | 6,598 | 0 | 0 | 3.9 / 7.2 / 10.0 / 43.5 |
| backend paused (60 s) | 12,004 | 61 | 10,918 | 953 | 72 | 3.1 / 4.7 / 7.6 / 5,010.7 |
| backend unpaused, recovery (124 s) | 23,893 | 21,811 | 2,082 | 0 | 0 | 3.8 / 6.2 / 8.6 / 38.9 |

- **Stopped backend.**
  - From t+62 every request failed; the slowest early failure took 2.0 s (connect timeout). The route's circuit
    breaker opened on both gateways (`resilience4j_circuitbreaker_state{name="<route>",state="open"}` = 1), and from then on the gateway
    answered `503` without calling the backend (p99 8 ms).
  - The breaker went half-open at about t+92 and t+122. Both trials failed: the backend was still down, then still
    starting.
- **Recovery after the stop: ~26 s after the backend was healthy (finding D4).** The backend was healthy at t+127.4,
  but the breaker stayed open until its next half-open trial and closed at about t+153. The 30 s open duration bounds
  this delay.
- **Paused backend.**
  - 72 requests waited the full 5 s and got `504 UPSTREAM_TIMEOUT`.
  - While 25 calls per gateway hung, 953 were refused by the bulkhead.
  - Then the timeouts opened the breaker, and the rest failed fast.
  - Errors ended at t+280, 9.5 s after the unpause, when the half-open trial succeeded.
- **No other status and no unexpected failure.** The gateways stayed healthy, and the circuit breaker kept failure
  latency low: p95 4.7–5.2 ms during both outages.
- **Request logs:** 78,001 rows for 78,001 requests: 31,462 `UPSTREAM_UNAVAILABLE`, 953 `CONCURRENCY_LIMITED`, 72
  `UPSTREAM_TIMEOUT` (`504`), 45,514 `SUCCESS`.
- **Log volume:** 31,842 WARN lines (D8).

**Scenario 4 status: PASS.**

## 8. Scenario 5: recovery and stability

After drills 1–4, on the same stack without any restart:

| Check | Result |
|---|---|
| All services running and healthy | Yes: nginx, gateway-1, gateway-2, admin-service, demo-backend, postgres, redis all `healthy` |
| Normal load test: sustained 200 requests/s for 5 minutes (`20261223-150211-sustained`) | 60,001 requests, **0 errors**, p50 4.09 ms, p99 10.42 ms, max 147.7 ms. Before the drills, the last warm-up gave p99 10.85 ms and max 42.5 ms. |
| Nginx load balancing | 30,005 / 30,004 requests per gateway |
| Request logging | Written 60,009 = accepted 60,009 (8 of them setup probes), dropped 0, rate-limit degraded 0 |
| Functional checks (`load-tests/k6/verify.js`, `20261223-150833-verify`) | **15 of 15 passed**: listed below |
| Resource leaks | Gateways: 52 threads and about 237 open files, the same as just after their restart. In drill 1 threads rose once from 52 to 75 during the Redis outage, then stayed flat. Memory about 373 MiB of 768 MiB at idle. PostgreSQL: 9 idle gateway connections and 2 idle admin connections. |
| Orphaned containers | None: only the project's 7 services and the exited one-shot `db-grants` job |

The 15 functional checks:
- **Authentication:** a valid key `200`; a missing key `401`; an unknown key `401`.
- **Routing:** the prefix is stripped; the key is not forwarded to the backend; an unknown route gives
  `404 ROUTE_NOT_FOUND`.
- **Distributed rate limiting:** a burst of 20, then 6 × `429` with `Retry-After`. `X-RateLimit-Remaining` fell
  18 → 0 by exactly 1 across both gateways, so one shared bucket.
- **Revocation:** the revoked key was refused on both gateways after 331 ms.
- **Request logs and analytics:** 27 rows stored for 27 requests; service analytics showed 6 rate-limited and 0
  degraded requests.

The first verification run reported 14 of 15. Its request-count check expected 26 rows, but the script had not
counted its own unknown-route request, which was also sent with the load key. The 27 stored rows were correct:
20 `SUCCESS`, 6 `RATE_LIMITED`, 1 `ROUTE_NOT_FOUND`. The script was corrected and the rerun passed 15 of 15.

**Scenario 5 status: PASS.**

**Cleanup.** `run-load-test.ps1 -Action Down` then removed the whole project. Afterwards there were:
- 0 containers;
- the same 22 volumes as before (those of the normal deployment);
- only the default networks;
- no `:load` image.

## 9. Findings, defects and recommendations

None of these was changed in the application; each is a recommendation.

| # | Finding | Evidence | Impact | Recommendation |
|---|---|---|---|---|
| D1 | **Slow rate-limit recovery after a Redis outage.** After Redis returns, a gateway resumes rate limiting only at its Redis client's next reconnect attempt. | 4.1: one gateway ~35 s after Redis was back, the other within ~5 s. 4.2: both ~26 s after Redis was healthy. | Fail-open services stay **unlimited**, and fail-closed services stay **unavailable**, for up to ~35 s after Redis is back. | Cap the Lettuce reconnect delay (client resources `reconnectDelay`, for example at most 2–5 s), and test it with this drill. |
| D2 | **A PostgreSQL outage becomes a full API outage after the credential-cache TTL.** | 5: cached keys failed with `503 AUTH_UNAVAILABLE` 4–32 s into the outages, after each entry's 30 s TTL. Each failure takes the 2 s lookup timeout. | Documented design (security over availability). Under load, every client fails within 30 s, and the 2 s failures tie up client connections. | If availability matters more, consider an optional, bounded "serve stale on database failure" window, documented as extending the revocation delay. Or short-circuit lookups while the database is known to be down, so failures are fast. |
| D3 | `AUTH_UNAVAILABLE` refusals are stored as `GATEWAY_ERROR` without `route_id` or service. | 5: 15,494 rows with no route. | Per-service analytics do not show these failures. Overall analytics count them as gateway errors. | Accept as documented, or resolve the route before authentication for logging purposes. |
| D4 | Backend recovery is delayed by the circuit breaker's open duration (30 s). | 7: traffic resumed ~26 s after the backend was healthy. | A recovered backend receives traffic up to 30 s late. | Expected; tune `GATEWAY_CIRCUIT_BREAKER_OPEN_DURATION` per environment. |
| D5 | A crashed gateway loses its unwritten request logs; a stopped one loses none. | 6: SIGKILL lost 13 records; SIGTERM lost 0. | Documented at-most-once delivery. This is the first measurement of the final flush on container stop. | Accepted. A durable queue would be needed for an audit trail. |
| D6 | **Unexplained: a request hung ~30 s inside a gateway** during a host stall, then ended as `499 CLIENT_ABORTED` when k6 gave up. | Control run: request `453a081e…`, 29,719 ms in gateway-1, no 504 from the 5 s response timeout. Phase 12's cold-start run had one similar no-response. That is 2 of about 1.4 million requests in all runs, both during severe host stalls. | Rare. No dependency timeout covers the whole request: auth lookup, Redis, pool acquire, connect and response each have one. | Investigate, for example with a thread or Reactor dump when it recurs. Consider an end-to-end request deadline in the gateway. |
| D7 | Host stalls of Docker Desktop cause short bursts of concurrency-limit `503`s and fail-open degradation with no failure injected. | 3: control run. | Environment, not application. It limits how precise the latency numbers are. | Run drills on a quieter or dedicated host for latency figures. |
| D8 | **Log flooding during outages:** one WARN line per refused request. | 18,920 lines in 3 minutes (fail-closed Redis); 31,842 (backend drill). | Log volume grows with the failure rate. Console logging is synchronous (Phase 12 F5), which adds load exactly during an outage. | Rate-limit or sample these WARN lines, and/or use asynchronous logging. |
| D9 | `docker compose start gateway-N` re-runs the one-shot `db-grants` job. | Container listing after drill 3. | Harmless: the grants are idempotent. | None; documented. |

**Harness defects found and fixed during this work** (in the new drill scripts only; no application code):
- **Labelled metrics read as 0.** A PowerShell `$Matches` overwrite made every labelled gateway metric read 0.
- **Load start 1 s late.** The load start was taken from the setup log line, about 1 s late. It now comes from the
  first request's send time.
- **Health sampler too costly and imprecisely timed.** It now uses one `docker ps` per sample, stamped when it
  returns.
- **Reconciliation missed unrouted requests.** It selected request logs by `route_id`, which missed requests refused
  before routing. It now selects by path.
- **Wrong expected count in `verify.js`.** It had not counted its own unknown-route request.

All reports were rebuilt from the saved raw files with `-Analyze` after the fixes.

## 10. Result folders

All folders are under `load-tests/results/` (git-ignored, kept locally). Each drill folder contains:
- `drill-report.md` and `timeline.csv` (per second);
- `events.jsonl`, `health.jsonl`, `server-metrics.csv`, `nginx-access.log`, `gateway-warnings.log`,
  `request-logs.txt`;
- the k6 `summary.*` and `timeseries.csv.gz`.

| Folder | Run |
|---|---|
| `20261223-140149-baseline`, `-140325-sustained`, `-140533-sustained`, `-140754-sustained` | warm-ups (not results) |
| `20261223-141021-drill` | Scenario 1, Redis, fail-open (stop and pause) |
| `20261223-142232-drill` | control run, nothing injected |
| `20261223-142902-drill` | Scenario 1, Redis, fail-closed (stop) |
| `20261223-143253-drill` | Scenario 2, PostgreSQL (stop and pause) |
| `20261223-144128-drill` | Scenario 3, gateways (SIGTERM and SIGKILL) |
| `20261223-145014-drill` | Scenario 4, backend (stop and pause) |
| `20261223-150211-sustained` | Scenario 5, post-recovery load test |
| `20261223-150737-verify` | Scenario 5, first verification (14/15, harness counting defect) |
| `20261223-150833-verify` | Scenario 5, verification after the fix (15/15) |

**Reproduce:** see "Failure drills" in [load-tests/README.md](../load-tests/README.md).

## 11. Limitations

- **One machine, shared CPUs, host stalls (D7).** Latency percentiles during and around failures include
  environmental noise. Behaviour, error classes, counts and recovery times are the reliable results.
- **One run per drill.** Recovery times such as D1, which depends on where a reconnect attempt falls, vary from run to
  run. The values given are what was measured.
- **Durations.** Outages lasted 60 s (120 s for the PostgreSQL pause). Longer outages are not covered:
  - request-log buffer overflow under a full-rate database outage;
  - Redis memory limits;
  - circuit-breaker behaviour over hours.
- **Failure modes not covered.**
  - Network partitions only partly: `pause` approximates a hung peer, but packet loss and latency injection were not
    used.
  - No failure of Nginx itself (one instance, no HA, by design).
  - No admin-service failure during load. It is not in the request path, and the drills' teardown needs it.
  - No simultaneous failures of several components.
- **One route, one client and a fast echo backend.** No multi-tenant interference was measured.
- **No Prometheus server.** The metrics were read from the gateways' Prometheus endpoint directly. No alerting was
  exercised.
- **Docker Desktop only.** This is not a validation on a production platform.

## 12. Overall reliability assessment

On this environment the system **degrades in the documented ways and recovers by itself** from every injected
failure, without manual action and without losing data beyond the documented at-most-once crash case. The strongest
results:
- a gateway instance can be stopped or killed under load with **zero client errors**;
- Redis failure is invisible to fail-open clients;
- backend failures are contained by fast circuit-breaker refusals;
- request-log accounting reconciles exactly across k6, Nginx, gateway metrics and PostgreSQL in every drill.

The weakest points are availability trade-offs and recovery delays, not defects:
- **PostgreSQL:** after 30 s the database is a hard dependency of every request (D2).
- **Redis:** rate limiting can remain off (fail-open) or the service unavailable (fail-closed) for up to ~35 s after
  Redis recovers (D1).
- **Backend:** recovery waits up to the breaker's 30 s open duration (D4).

One rare hang (D6) is unexplained. It needs investigation before the system could be relied on in production.
