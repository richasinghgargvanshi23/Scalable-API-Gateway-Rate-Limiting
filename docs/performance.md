# Performance benchmarks and optimizations (Phase 12)

This document records how the gateway was measured in Phase 12, what the measurements showed, which bottlenecks
were found, what was changed because of them and what was deliberately left alone. Every number below comes from a
real run of the load-test harness ([load-tests/README.md](../load-tests/README.md)) against the Docker Compose
deployment. Every run's raw result folder is named.

> **Scope of the numbers.** All measurements were taken on one developer machine (Docker Desktop on Windows 11,
> WSL 2, 12 CPUs and 8 GB given to Docker). The load generator, Nginx, both gateways, admin-service, PostgreSQL,
> Redis and the demo backend all share those CPUs, and there are no CPU limits. The numbers show the **relative**
> behaviour of this implementation and the effect of each change. They are **not** a statement of production
> capacity.

## Contents

1. [Environment and method](#1-environment-and-method)
2. [Baseline: the system before any change](#2-baseline-the-system-before-any-change)
3. [Findings](#3-findings)
4. [Optimizations implemented](#4-optimizations-implemented)
5. [Results after the optimizations](#5-results-after-the-optimizations)
6. [Capacity on this machine](#6-capacity-on-this-machine)
7. [Not changed: recommendations](#7-not-changed-recommendations)
8. [Limitations](#8-limitations)
9. [Result folders](#9-result-folders)
10. [Regression verification](#10-regression-verification)

## 1. Environment and method

| Item | Value |
|---|---|
| Host | Windows 11, Docker Desktop (engine 29.10.2, Compose v5.8.1), WSL 2 VM with 12 CPUs and 7.6 GiB |
| Deployment | Isolated Compose project `apigw-load`: `deploy/compose.yml` unchanged plus the `k6` overlay, its own subnets, volumes and ports |
| Containers | 2 gateways (768 MiB each), admin-service (768 MiB), PostgreSQL 18.7 (512 MiB), Redis 8.10.5 (384 MiB), demo-backend (384 MiB), Nginx (128 MiB); no CPU limits |
| Load generator | k6 2.4.0 (pinned by digest) in a container on the edge network, sending to Nginx, which spreads requests round-robin over the two gateways |
| Request | `GET /api/load-<id>/echo/load` with a valid API key, through authentication, the access check, the Redis token bucket (policy 100,000 / s, so never limiting), the route's bulkhead and circuit breaker, and the request-log pipeline to the demo backend's echo endpoint |
| Metrics | k6 (client side, load phase only), Prometheus scrapes of both gateways before and after every run, `docker stats` every 5 s, container health and `pg_isready` every 10 s, and Java Flight Recorder for one profiling run |

Scenarios (defaults of the harness):

| Scenario | Shape |
|---|---|
| baseline | 50 requests/s for 2 min |
| sustained | 200 requests/s for 10 min, run 3 times |
| spike | 50/s for 1 min, a jump to 500/s held for 30 s, then 50/s for 1 min |
| stress | 100 to 800 requests/s in steps of 100, each step a 5 s ramp plus a 1 min hold |
| extended stress | 800 to 1,400 requests/s in steps of 200, run after the optimizations to find the limit |

A **1-minute warm-up at 100 requests/s** preceded the measurements after every restart of the stack. The first
warm-up showed why it is needed (section 3, F2). Warm-up runs are listed in section 9 but are not part of the
results.

## 2. Baseline: the system before any change

All runs are clean unless stated otherwise: 0 unexpected errors, and Redis, PostgreSQL and all services healthy
throughout (703 health samples over the session; the only non-healthy samples belong to stack restarts and to the
deliberate PostgreSQL pause in section 4.3).

| Run | Requests | Achieved rps | p50 | p90 | p95 | p99 | max (ms) | Dropped iterations | Non-2xx |
|---|---|---|---|---|---|---|---|---|---|
| baseline 50/s | 6,000 | 50 | 6.63 | 7.81 | 8.27 | 10.10 | 14.69 | 0 | 0 |
| sustained 200/s, run 1 | 120,001 | 200 | 3.75 | 5.01 | 5.82 | 7.74 | 182.82 | 0 | 0 |
| sustained 200/s, run 2 | 120,001 | 200 | 3.75 | 5.38 | 6.14 | 8.08 | 57.26 | 0 | 0 |
| sustained 200/s, run 3 | 120,001 | 200 | 3.78 | 5.28 | 6.03 | 7.79 | 48.54 | 0 | 0 |
| spike 50 → 500/s | 23,704 | 148.2 (avg) | 3.99 | 6.27 | 7.54 | 18.69 | 260.87 | 45 | 0 |
| stress 100 → 800/s | 230,705 | 443.7 (avg) | 3.82 | 6.63 | 9.27 | 27.44 | **1,573.90** | **1,545** | **140 × 503** |

Further observations:
- **Consistency.** The three sustained runs agree to within 0.4 ms at p99 and 0.03 ms at p50. Over 10 minutes there
  was no degradation and no growth in gateway memory (about 370 MiB of 768 MiB).
- **Load balancing.** Nginx split traffic exactly: for example 60,005 / 60,004 requests in sustained run 1.
- **Server side** (sustained runs): the gateway's own mean request time was 3.1 ms. Redis commands averaged 0.44 ms
  (max 14 ms, far below the 200 ms rate-limit timeout). Every request log was written, none dropped, and no request
  was rate-limit degraded.
- **Resources** at 200 requests/s: each gateway used about 0.31 CPU cores, PostgreSQL 0.12 and Redis 0.06.
  PostgreSQL memory rose from 108 MiB to 196 MiB across the three runs as `request_logs` grew (page cache, within its
  512 MiB limit).
- **Stress.** The stress test passed (no abort, 0 unexpected errors), but it degraded in the last step. 140
  intentional `503 UPSTREAM_CONCURRENCY_LIMIT` responses came in two bursts, with a 1.57 s maximum latency, and k6
  reached its 190-VU cap.

## 3. Findings

**F1. Serial garbage collector (cause of the stalls).** Below 1,792 MiB of memory the JVM picks the single-threaded
Serial collector. The gateways (768 MiB limit) therefore ran Serial GC, confirmed with `-Xlog:gc` and
`PrintFlagsFinal` in the container.
- **Pause lengths.** Full collections stopped a gateway completely: 1.29 s and 1.45 s during warm-up, plus 0.67 to
  0.90 s for metadata-triggered full GCs. A JFR profile of a 400 to 800 requests/s run recorded one full GC per
  gateway of 249 ms and 224 ms.
- **Effect.** At 400 requests/s per gateway, any pause longer than about 62 ms fills the route's 25-call bulkhead.
  That explains the concurrency-limit bursts and the long maximum latencies.

**F2. Cold-start behaviour.** The first minute after a start is much slower than steady state. The first warm-up at
100 requests/s reached only 73 requests/s, with p99 5.1 s and 1,607 dropped iterations.
- **Cause.** JIT compilation used about 2.5 cores per gateway, and the Redis client's first calls took up to 572 ms.
- **Effect.** By the gateways' count, 2,234 of 4,401 requests exceeded the 200 ms rate-limit timeout and were served
  fail-open (rate limit degraded). On the k6 side (4,394 requests), 766 responses were the intentional
  `503 UPSTREAM_CONCURRENCY_LIMIT`, 7 were other `5xx` and 1 got no response: an unexpected-error rate of 0.18 %,
  the only unexpected errors of all the runs (`20261223-013856-baseline`, a warm-up, not a result).
- **Mitigation.** This is inherent to a JVM. The benchmarks therefore always warm up first (section 7 has a
  recommendation).

**F3. One commit per request-log row (throughput limit of request logging).** `pg_stat_database.xact_commit` rose
by 4,091 for 4,008 written rows. The batched statement (`Statement.add()`) committed every row separately, each with
a synchronous WAL flush (`synchronous_commit=on`). On this disk, psql measured 500 single-row commits at 695 ms
against 127 ms for the same rows in one transaction.
- **Writer limit.** One batch in flight per gateway therefore capped request-log throughput at roughly 600 to 700
  rows/s in total.
- **Effect at high load.** In an 800 to 1,400 requests/s run, the bounded buffer overflowed and **104,619 of 284,318
  request logs were dropped**. These are best-effort records by design, but this was far below what the gateway can
  serve.

**F4. A failed first policy load waits for the periodic refresh.** In one start on a busy host, the first
rate-limit policy load hit its 5 s timeout. It was retried only by the 60 s periodic refresh, so the gateway
reported not-ready for 55 s and `docker compose up --wait` failed.

**F5. Synchronous console logging on Netty event-loop threads.** JFR recorded `FileWrite` events of 11 to 26 ms on
`reactor-http-nio` threads in Logback's console appender (the per-request application log line). Logging accounted
for about 4 % of CPU samples. The stalls are short and rare (3 events of 10 ms or more in 345 s per gateway) but
block every connection on that event loop while they last.

**F6. Load-generator artefact.** `spike.js` and `stress.js` pre-allocated only 20 VUs. k6 dropped iterations while
it created more during the jump (the 45 dropped iterations of the first spike run), although the gateways showed
p99 18 ms and no errors.

Other observations:
- **CPU cost.** About 3.2 to 3.4 ms of gateway CPU per request (two gateways, measured as process CPU time). JFR
  shows no single hotspot. In the deeply nested reactive stacks, the largest shares involve Spring Security (about
  19 %), Spring Cloud Gateway (about 17 %) and Micrometer (about 12 %). Rate limiting (about 2 %) and request-log
  capture (about 2 %) are small.
- **Lock contention after bulkhead rejections.** Under a burst of bulkhead rejections, Resilience4j's circuit
  breaker publishes an "ignored error" event per rejected call through a synchronized publisher. JFR showed waits of
  up to 83 ms. This is a consequence of the bursts, not their cause.
- **Correction to an earlier assumption.** The Step 1 audit assumed bulkhead and Redis-client metrics were not
  exported. They are: `resilience4j_bulkhead_*`, `lettuce_seconds_*`, `r2dbc_pool_*` and `jvm_gc_pause_seconds_*`
  are all in the scrape.

## 4. Optimizations implemented

Each change is small, addresses one finding with measured evidence, and has automated tests.

### 4.1 G1 garbage collector for the gateway (F1)

`gateway-service/Dockerfile`: `-XX:+UseG1GC` added to the `java` command line. G1 collects the old generation
incrementally and in parallel, so the gateway no longer stops for a full Serial collection. Heap sizing
(`MaxRAMPercentage=75`) and memory limits are unchanged; gateway memory stayed at about 370 to 430 MiB of 768 MiB.
Result: the longest GC pause in the later runs was 5 to 25 ms (G1 young collections), against 224 to 1,449 ms
before.

### 4.2 One transaction per request-log batch (F3)

`RequestLogRepository.executeInTransaction`: each batch runs between `BEGIN` and `COMMIT` on its connection.
- **Rollback.** An error or a cancellation (for example the writer's insert timeout) rolls the batch back. This
  includes a cancellation that arrives while `BEGIN` is still in flight, so a connection is never returned to the
  pool with a transaction open.
- **Unchanged.** The statement, the bindings, `ON CONFLICT (log_id) DO NOTHING`, the retry with the same ids and the
  row-by-row fallback for rejected data.
- **Measured.** 111 commits for 4,009 rows (about 36 rows per commit), against 4,091 commits for 4,008 rows before.
- **Tests.** Four new unit tests check commit, rollback on failure, rollback on cancel, and rollback on cancel
  during `BEGIN`. The real-PostgreSQL integration tests `RequestLogWriterIT`, `GatewayPersistenceIT` and
  `GatewayRequestLogIT` pass unchanged.

### 4.3 Fast retry of a failed first policy load (F4)

`RateLimitPolicyStore`: until policies have loaded once, a failed load is retried after 2 s (capped at the refresh
interval) instead of waiting up to 60 s. At most one retry is pending, and stopping the store cancels it. Once
policies have loaded, behaviour is unchanged: a failed reload keeps the last policies. `start()` now arms the timer
before the first load, so a load that fails at once already sees the store as running.
- **Tests.** Six new unit tests, run on a virtual-time scheduler, so there are no sleeps.
- **Real stack.** With PostgreSQL paused while gateway-1 started, the gateway retried every 2 s. It loaded its
  policies about 2 s after the database was unpaused, where it previously waited for the next 60 s refresh.

### 4.4 Harness improvements (F6 and reporting)

- **VU pre-allocation.** `spike.js` and `stress.js` pre-allocate 100 VUs instead of 20.
- **Per-stage report.** Both scripts now report every stage (spike phases, stress steps) with target and achieved
  rate, percentiles and error rates. This shows *where* in a stress run latency starts to rise.

## 5. Results after the optimizations

Same machine and scenarios, each after a warm-up:

| Run | Before: p99 / max (ms) | After: p99 / max (ms) | Before: dropped iterations, 503 | After: dropped iterations, 503 |
|---|---|---|---|---|
| sustained 200/s (10 min) | 7.74–8.08 / 48–183 | 8.23 / 25.38 | 0, 0 | 0, 0 |
| spike 50 → 500/s | 18.69 / 260.87 | 9.02 / 32.20 | 45, 0 | 0, 0 |
| stress 100 → 800/s | 27.44 / 1,573.90 | 10.08 / 59.83 (G1 only); 10.60 / 151.19 (all changes) | 1,545, 140 | 0, 0 |
| stress, 800/s step | 32.04 / 237.5 (profiled run) | 6.29 / 33.51 | – | 0, 0 |
| extended stress 800 → 1,400/s, whole run (all four steps) | – (not run before) | 66.17 / 346.52 (G1 only); **18.46 / 287.87** (all changes) | – | 180, 808 → **133, 164** |

The extended stress run also shows the effect of the batch transaction:

| Extended stress 800 → 1,400/s | G1 only | G1 + batch transaction |
|---|---|---|
| Request logs written / dropped | 165,505 / **104,619** | 284,373 / **0** |
| Gateway CPU per request | 3.14 ms | 2.59 ms |
| PostgreSQL CPU (average of one core) | 45.5 % | 35.0 % |
| p99 / non-2xx, whole run | 66.17 ms / 0.284 % | 18.46 ms / 0.058 % |

The sustained result is unchanged within run-to-run variation, so there is no regression. The stress and spike tails
are 2.5 to 5 times shorter. Request logging no longer drops records at up to 1,400 requests/s.

One extended run directly after a 1-minute warm-up (`20261223-032501-stress`) was markedly worse: p99 192 ms, with
the first 800/s step at p99 275 ms. The same run after the default stress (`20261223-033856-stress`) gave the
numbers above. This repeats F2: the gateways need more than one minute of load to reach steady state.

## 6. Capacity on this machine

Per-stage results of the final extended stress run (`20261223-033856-stress`, all changes, warm). The p99 of
18.46 ms in §5 is over the whole run, all four steps together; the 1,400 requests/s step on its own has p99
39.34 ms:

| Target rps | Achieved rps | p50 | p95 | p99 | max (ms) | Non-2xx |
|---|---|---|---|---|---|---|
| 800 | 800 | 2.91 | 4.47 | 6.48 | 20.05 | 0.00 % |
| 1,000 | 992.3 | 3.04 | 4.84 | 7.11 | 26.02 | 0.00 % |
| 1,200 | 1,192.3 | 3.31 | 6.86 | 14.52 | 103.09 | 0.00 % |
| 1,400 | 1,390.3 | 3.78 | 12.05 | 39.34 | 287.87 | 0.18 % |

- **Clean throughput.** Up to about 1,000 requests/s (two gateways) with p99 under 10 ms.
- **Limit.** Tail latency rises from 1,200 requests/s. At 1,400 requests/s a small share (0.18 %) of requests meets
  the bulkhead's intentional `503 UPSTREAM_CONCURRENCY_LIMIT`, still with 0 unexpected errors.
- **Resources at the limit.** The gateways were using about 1.35 cores each on average (peaks of 2.6), PostgreSQL
  0.35 and Redis 0.22.
- **Shared CPUs.** k6 itself needed about 0.9 cores. The host had spare CPUs, but all components share them, so
  per-component limits cannot be read off directly.

## 7. Not changed: recommendations

These were found with evidence but not changed, because they are not low-risk or need a design decision:

1. **Asynchronous console logging (F5).** A Logback `AsyncAppender` would take the stdout write off the event loops.
   Not done: six gateway integration tests assert on captured console output, including that no secret is ever
   logged, and they would become timing-dependent. A future change should add the appender with
   `neverBlock=false` and `discardingThreshold=0` (no lost lines), and adapt those tests to wait for output.
2. **Route first load (related to F4).** With PostgreSQL paused during a start, the first route query neither
   completed nor failed. Routes loaded only on the next 30 s refresh, so readiness still came 15 s after the
   database returned. A load timeout plus a fast retry, like 4.3, would fix it. It needs care because route reloads
   can overlap.
3. **Warm-up (F2).** Use a readiness delay or a short synthetic warm-up after start, or Class Data Sharing / AOT
   caches. Load balancers should send traffic gradually to a newly started instance.
4. **G1 for admin-service and demo-backend.** These have the same Serial-GC default. admin-service is not on the
   request path and demo-backend is only a test backend, so neither was changed. Applying the same flag would be
   consistent.
5. **CPU per request** (about 2.6 to 2.9 ms after the changes). The largest shares are Spring Security's reactive
   filter chain and Micrometer's per-request tag handling. Profiling-guided reductions (fewer tags, a leaner
   security chain for the API-key path) could raise the limit, at the cost of larger code changes.
6. **Bulkhead size.** 25 concurrent calls per route and instance is a protection, not a bottleneck, in steady state:
   the in-flight count stays at about 2 at 400 requests/s per gateway. It only fills during stalls. Raising it would
   hide stalls rather than remove them.

## 8. Limitations

- **One machine.** One developer machine, with all components and the load generator sharing CPUs. Absolute
  numbers will differ elsewhere, and there was no network latency between components.
- **One client and one route.** Nginx sees one client address, its `limit_conn` of 200 caps concurrency, and the
  load used one route, one API key and an echo backend that answers in about 1 ms.
- **Short tests.** The longest test was 10 minutes. No soak test measured hours, so slow leaks would not be
  visible. Gateway memory was flat over every 10-minute run.
- **Single runs.** Stress, spike and extended runs were single runs. Run-to-run variation (sustained p99 7.7 to
  8.2 ms) is small compared with the effects reported, but one-off outliers occur, for example one 151 ms maximum in
  an otherwise clean 600 requests/s step.
- **No failure testing under load in Phase 12.** Failure behaviour under load (Redis, PostgreSQL or gateway outages)
  was tested functionally in the integration and E2E tests and in the Step 2 harness checks. It was not benchmarked
  in Phase 12. Failure drills under load were run afterwards: see [failure-drills.md](failure-drills.md).

## 9. Result folders

All folders are under `load-tests/results/` (git-ignored, kept locally). Each contains `summary.md`, `summary.json`,
`run.json`, `k6-console.log`, the Prometheus snapshots and the `docker stats` samples.

| Folder | Run |
|---|---|
| `20261223-013856-baseline` | warm-up (cold start, F2); not a result |
| `20261223-014048-baseline` | baseline 50/s, before changes |
| `20261223-014308-sustained`, `-015404-sustained`, `-020423-sustained` | sustained runs 1 to 3, before changes |
| `20261223-021446-spike` | spike, before changes |
| `20261223-021801-stress` | stress 100 → 800/s, before changes |
| `20261223-022918-baseline`, `20261223-023049-stress` | warm-up, and the JFR-profiled stress 400 → 800/s (Serial GC) |
| `20261223-024607-baseline` | warm-up after the G1 change |
| `20261223-024718-sustained`, `-025725-spike`, `-030016-stress`, `-030906-stress` | after G1: sustained, spike, stress, extended stress |
| `20261223-031458-baseline` | commit-count check before the transaction change |
| `20261223-032313-baseline`, `-032425-baseline` | warm-up and commit-count check after it |
| `20261223-032501-stress` | extended stress straight after warm-up (F2 effect) |
| `20261223-032959-stress`, `-033856-stress` | final: stress and extended stress with all changes |

## 10. Regression verification

After the three changes, the full build `.\mvnw.cmd -B -ntp -Pe2e verify` passed on 2026-12-23: **BUILD SUCCESS**
in 8 min 01 s, **1,142 tests** (840 unit + 268 integration + 34 E2E), 0 failures, 0 errors, 0 skipped. That is the
1,132 tests of Phase 11 plus the 10 new unit tests of §4.2 and §4.3; no existing test was changed or removed. The E2E
suite ran against images built from the changed gateway Dockerfile.

The load-test stack (`apigw-load`) and the E2E stack (`apigw-e2e`) were removed afterwards: no container or network of
either project remained, and the volumes of the normal deployment were not touched.
