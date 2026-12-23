# Observability (Phase 10)

This document covers how the gateway and admin-service expose health and metrics: the management ports, the
health probes, the metric catalogue, the label rules that keep metrics bounded and free of sensitive values, and
how to point Prometheus at them. Dashboards and alerting rules are not part of Phase 10.

**Status:** Phase 10 is complete and closed (2026-12-22); the full build passes with 776 unit and 265
integration tests. Phase 11 (deployment) is complete and closed (2026-12-22); how the management ports are
reached in the Docker Compose deployment is described in §1. Phase 12 (2026-12-23) added no metrics or health
checks; it used the metrics described here to measure the gateways under load ([performance.md](performance.md)).

## 1. Management ports

Spring Boot Actuator runs **only** on a separate management server in each service. The API ports serve no
actuator endpoint at all.

| Service | API port | Management port | Token |
|---|---|---|---|
| gateway-service | `GATEWAY_PORT` (8080) | `GATEWAY_MANAGEMENT_PORT` (9080) | `GATEWAY_MANAGEMENT_TOKEN` (**required**) |
| admin-service | `ADMIN_PORT` (8081) | `ADMIN_MANAGEMENT_PORT` (9081) | `ADMIN_MANAGEMENT_TOKEN` (**required**) |

The bind address can be set with `MANAGEMENT_SERVER_ADDRESS` (Spring Boot's `management.server.address`; the
demonstration scripts use `127.0.0.1`). In a deployment the management port should be reachable only from the
monitoring network and the orchestrator's probes, never from the internet.

**In the Docker Compose deployment (Phase 11)** `MANAGEMENT_SERVER_ADDRESS=127.0.0.1`, so ports 9080 and 9081
listen on each container's own loopback. They are not published, and no other container, Nginx included, can
reach them; the E2E tests check this. The Docker healthchecks run inside the container. To query them, use
`docker compose exec`:
- **Public probe:** `docker compose exec gateway-1 curl -s http://127.0.0.1:9080/actuator/health/readiness`.
- **Token-protected endpoints:** the token is read from the mounted secret file inside the container and passed on
  standard input, so it is never printed or put on a command line. See
  [deployment.md §8](deployment.md#8-commands-build-start-stop-health).

A Prometheus server would need its own access path, for example a sidecar or a non-loopback management address on
a dedicated monitoring network. No Prometheus server is part of the deployment.

### Access rules (identical in both services)

| Request on the management port | Without a token | With the management token | With any other `Authorization` |
|---|---|---|---|
| `GET /actuator/health/liveness`, `GET /actuator/health/readiness` | `200`/`503`, body `{"status":"UP"}` (status only) | the same, with the components | `401` |
| `GET /actuator/health`, `/actuator/health/{component}`, `/actuator/prometheus`, `/actuator/info`, `/actuator` | `401`, `WWW-Authenticate: Bearer realm="management"`, empty body | `200` (details and components shown) | `401` |
| Any other actuator endpoint (`env`, `beans`, `heapdump`, `loggers`, `metrics`, ...) | `401` | `404`: not exposed | `401` |
| Any other method (`POST`, `PUT`, `DELETE`, ...) or any non-actuator path (API routes, `/api/v1/...`) | `404` | `404` | `401` |

- **Token.** Standard or URL-safe Base64 of **at least 32 random bytes** (for example `openssl rand -base64 32`).
  The service refuses to start without a valid token; the error names the setting but never echoes the value.
  Only a SHA-256 digest of the token is kept in memory, the comparison is constant-time
  (`MessageDigest.isEqual`) and the token is never logged. Prometheus sends it as `Authorization: Bearer <token>`.
- Admin JWTs and API keys are **not** accepted on the management port, and the management token is not accepted
  on the API ports.
- The overall `/actuator/health` needs the token because, besides the status, it lists the health group names.
- Management requests (scrapes and probes) are not API traffic: they produce no request-log line, no
  `request_logs` row and no `gateway.requests` sample.

### API ports

- gateway-service: every `/actuator` path is a reserved prefix that is never routed; it answers
  `404 ROUTE_NOT_FOUND` (Problem Details) before API-key authentication, with or without a key or token. These
  are ordinary API requests: logged, counted in `gateway.requests` and stored in `request_logs`, except
  `GET /actuator/health[/...]`, which is still not stored (old load-balancer configurations).
- admin-service: `/actuator/**` needs an admin JWT (`401` without one) and then answers `404`.

## 2. Health and probes

| Group | gateway-service | admin-service |
|---|---|---|
| `liveness` | `livenessState` | `livenessState` |
| `readiness` | `readinessState`, `gatewayConfig` | `readinessState`, `db` |
| overall `health` (token) | every indicator, including `r2dbc` and `redis` | every indicator, including `db` and `redis` |

- **`gatewayConfig`** is `UP` once the startup configuration-version baseline step has finished (the baseline
  was read before the initial loads, or Redis could not be read at startup and the first successful read will
  reload everything), the routes have been loaded successfully at least once and, when rate limiting is enabled,
  the rate-limit policies too; until then `OUT_OF_SERVICE`, so readiness answers `503`. Its details include
  `configVersionBaseline`. It reads in-memory flags only and never calls PostgreSQL or Redis; Redis availability
  never decides readiness (see `docs/architecture.md` §7.3, "Startup baseline").
- **Liveness never depends on PostgreSQL or Redis** in either service.

Behaviour during outages (verified by `GatewayManagementIT`, `AdminManagementIT` and
`scripts/demo-observability.ps1`):

| Outage | gateway liveness | gateway readiness | admin liveness | admin readiness | detailed health |
|---|---|---|---|---|---|
| Redis down | `200` | `200` | `200` | `200` | `redis` DOWN, overall DOWN |
| PostgreSQL down (after the gateway's initial load) | `200` | `200` | `200` | `503` | `r2dbc` / `db` DOWN |
| Gateway: routes or policies never loaded | `200` | `503` | | | `gatewayConfig` OUT_OF_SERVICE |

Why readiness ignores Redis (gateway and admin) and PostgreSQL (gateway): the gateway keeps serving from its
cached configuration, and each service's rate-limit fail mode decides what happens without Redis. Admin logins
fail closed without Redis, but every other admin API works. Taking every instance out of the load balancer
during such an outage would turn a partial degradation into a full outage. Overall health and the metrics still
show the outage.

The Redis client has a 2 s command and connect timeout in both services (`REDIS_TIMEOUT`,
`REDIS_CONNECT_TIMEOUT`), so a health check against an unreachable Redis ends within seconds.

## 3. Metric catalogue

Every series carries the static label `application` (`gateway-service` or `admin-service`). Names are given in
Micrometer form and in the form Prometheus stores (`.` becomes `_`; counters get `_total`; timers in seconds).

### gateway-service: request metrics

| Metric (Prometheus) | Type | Labels | Purpose |
|---|---|---|---|
| `gateway.requests` (`gateway_requests_seconds_count/_sum/_max`) | timer | `route`, `method`, `outcome`, `status_class` | Every API request: rates per outcome, error ratio, average latency |
| `gateway.request.duration` (`gateway_request_duration_seconds_bucket/_count/_sum/_max`) | timer with fixed buckets | `route` | Latency percentiles per route: buckets 5, 10, 25, 50, 100, 250, 500 ms, 1, 2.5, 5, 10 s and `+Inf` |
| `gateway.requests.rate_limit_degraded` (`gateway_requests_rate_limit_degraded_total`) | counter | `route` | Requests let through without a rate-limit check because Redis was unavailable (fail-open) |
| `gateway.ratelimit.decisions` (`gateway_ratelimit_decisions_total`) | counter | `outcome`, `scope` | Every rate-limit decision |

### gateway-service: state and dependency metrics (read at scrape time)

| Metric (Prometheus) | Type | Labels | Purpose |
|---|---|---|---|
| `gateway_routes_active` | gauge | | Routes currently served |
| `gateway_routes_reloads_total` | counter | `result=success\|failure` | Route loads from PostgreSQL |
| `gateway_routes_last_success_seconds` | gauge | | Epoch seconds of the last successful route load (`0` = never) |
| `gateway_ratelimit_policies_active` | gauge | | Rate-limit policy rows in memory |
| `gateway_ratelimit_policies_loads_total` | counter | `result=success\|failure` | Policy loads |
| `gateway_ratelimit_policies_last_success_seconds` | gauge | | Epoch seconds of the last successful policy load |
| `gateway_ratelimit_redis_calls_total` | counter | `result=success\|timeout\|error\|circuit_open` | Calls of the rate-limit script |
| `resilience4j_circuitbreaker_*` | Resilience4j | `name`, `state`, `kind`, `group` | Per-route circuit breakers (`name` = route id) and the rate-limit Redis breaker (`name="rate-limit-redis"`) |
| `gateway_auth_credential_lookups_total` | counter | | API-key lookups (cache hits included) |
| `gateway_auth_credential_loads_total` | counter | `result=found\|not_found\|error` | Cache misses loaded from PostgreSQL |
| `gateway_auth_throttle_unavailable_total` | counter | | Failed-attempt throttle skipped because Redis was unavailable |
| `gateway_config_events_total` | counter | `type`, `result=applied\|malformed\|failed` | Configuration events from admin-service (`type` = event type, `UNKNOWN` for unreadable ones) |
| `gateway_config_resyncs_total` | counter | | Full cache resets after a missed event |
| `gateway_config_subscription_active` | gauge | | `1` while subscribed to the Redis channel |
| `gateway_config_version_poll_failing` | gauge | | `1` while the version poll is failing |
| `gateway_request_logs_*` | counters, gauge | | Request-log pipeline (Phase 9): `accepted`, `dropped`, `written`, `duplicates_skipped`, `rejected`, `write_failures`, `unwritten_at_shutdown`, `capture_failures`, `buffered` |

### admin-service

| Metric (Prometheus) | Type | Labels | Purpose |
|---|---|---|---|
| `admin_login_attempts_total` | counter | `result=success\|invalid_credentials\|locked\|throttled\|capacity\|unavailable\|rejected` | Login attempts that reached the login service (malformed, oversized or invalid bodies are not counted) |
| `admin_config_events_total` | counter | `result=published\|failed` | Configuration changes announced to the gateways through Redis |
| `http_server_requests_seconds_*` | timer | `method`, `uri` (template), `status`, `outcome`, `exception`, `error` | Latency of every admin endpoint, including each analytics report |

Both services also expose Spring Boot's standard meters: JVM memory, GC, threads, class loading and
compilation, process and system CPU, uptime, logback events, the JDBC connection pool (`hikaricp_*`, admin-service),
the Redis client (`lettuce_*`, address labels removed), Spring Security's
filter-chain observations and, in admin-service, Spring Data repository invocations. The full list of label
names each scrape may contain is the allowlist in `PrometheusScrape` (gateway) and `AdminManagementIT` (admin). Disk-space meters are
switched off because they are labelled with a file-system path.

### Fixed label values

| Label | Values |
|---|---|
| `route` | a configured route id (`[a-z0-9][a-z0-9-]{0,63}`), `none` (rejected before routing: no or invalid key, unknown path, malformed request) or `invalid` (a route id of another format; not expected) |
| `method` | `GET`, `HEAD`, `POST`, `PUT`, `PATCH`, `DELETE`, `OPTIONS`, `TRACE`, `OTHER` |
| `outcome` (`gateway.requests`) | the 18 request outcomes: `SUCCESS`, `UPSTREAM_CLIENT_ERROR`, `UPSTREAM_ERROR`, `AUTH_MISSING`, `AUTH_INVALID`, `CLIENT_SUSPENDED`, `AUTH_THROTTLED`, `FORBIDDEN_SERVICE`, `ROUTE_NOT_FOUND`, `RATE_LIMITED`, `RATE_LIMIT_UNAVAILABLE`, `UPSTREAM_TIMEOUT`, `UPSTREAM_UNAVAILABLE`, `CONCURRENCY_LIMITED`, `SSRF_BLOCKED`, `CLIENT_ABORTED`, `REQUEST_REJECTED`, `GATEWAY_ERROR` |
| `outcome` (`gateway.ratelimit.decisions`) | `ALLOWED`, `REJECTED`, `NO_POLICY`, `FAIL_OPEN`, `FAIL_CLOSED` |
| `scope` | `CLIENT_SERVICE`, `CLIENT`, `SERVICE`, `DEFAULT`, `none` (no policy, or policies not loaded yet) |
| `status_class` | `1xx` to `5xx`, `other` |
| `result` | the values listed with each metric above |

## 4. Label rules

- **Never a label:** API keys or key hashes, client ids, API-key ids, service ids, request paths or query
  strings, header values, IP addresses or host names, backend URLs, usernames, tokens. These stay in the request
  log and the `request_logs` table (Phase 9), never in metrics.
- Only fixed, documented values for `outcome`, `result`, `scope`, `status_class` and `method`; anything
  unexpected is normalised (`OTHER`, `other`, `invalid`).
- The `route` label holds configured route ids only, which are bounded by the configured backend services. As a
  safety net, at most 1000 distinct `route` values are accepted on `gateway.*` meters; further ones are dropped.
- Spring Cloud Gateway's own request metrics and observations are **switched off**
  (`spring.cloud.gateway.server.webflux.metrics.enabled=false`, `observability.enabled=false`) because they
  label series with the backend URI. The gateway's metrics above replace them.
- Address and port labels are removed from every meter (the Redis client labels its command meters with the
  Redis address).
- The HTTP-server meters use URI **templates** (`/api/v1/clients/{id}`), never actual paths.

Enforced by tests: `GatewayManagementIT` and `AdminManagementIT` parse the **complete** scrape after traffic
carrying secret-looking paths, queries, headers and keys, check every label name against an allowlist and the
values of the bounded labels, and check that no API key, key hash, client id, service id, backend URL, database
URL, Redis address or token appears anywhere in the scrape. `scripts/demo-observability.ps1` repeats the check
against the running jars.

## 5. Prometheus

A scrape configuration for both services (the token is read from a file, so it is not in the configuration):

```yaml
scrape_configs:
  - job_name: gateway-service
    metrics_path: /actuator/prometheus
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/secrets/gateway-management-token
    static_configs:
      - targets: ['gateway-1:9080', 'gateway-2:9080']
  - job_name: admin-service
    metrics_path: /actuator/prometheus
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/secrets/admin-management-token
    static_configs:
      - targets: ['admin-service:9081']
```

`PrometheusScrapeIT` runs this setup against a real Prometheus server (`prom/prometheus:v3.17.0` in a
container): the job with the token is `up` and the gateway series are stored with their labels; jobs with a
wrong token or none are `down` with `401`; and the scrapes add no gateway request.

Useful queries:

```promql
# Requests per second per route and outcome
sum by (route, outcome) (rate(gateway_requests_seconds_count[5m]))
# 95th-percentile latency per route
histogram_quantile(0.95, sum by (route, le) (rate(gateway_request_duration_seconds_bucket[5m])))
# Share of requests answered 5xx by the gateway or a backend
sum(rate(gateway_requests_seconds_count{status_class="5xx"}[5m])) / sum(rate(gateway_requests_seconds_count[5m]))
# Rate limiting: rejections, and requests let through unchecked
sum by (scope) (rate(gateway_ratelimit_decisions_total{outcome="REJECTED"}[5m]))
sum(rate(gateway_requests_rate_limit_degraded_total[5m]))
```

Metrics are per instance; cluster totals are computed in Prometheus with `sum`.

## 6. Performance

- Per request: two timer recordings and, when it applies, one counter, through pre-built meter lookups; no I/O
  and no blocking. The state metrics cost nothing per request: they are read when Prometheus scrapes.
- Number of series: about 12 bucket series plus `_count`, `_sum` and `_max` per route for the latency
  histogram (about 300 for 20 routes); the `gateway.requests` combinations are large in theory but sparse in
  practice, because most outcomes occur with only one status class and few methods.
- Scrape cost is paid only by token holders, on the management port, outside the API request path.

## 7. Limitations

- Series of a route that was removed remain until the instance restarts (Micrometer keeps meters it has
  created); they stop changing.
- Metrics are per instance and start at zero after a restart (normal for Prometheus counters).
- The management token is one shared secret per service; there is no per-scraper identity and no rotation
  without a restart.
- The management server uses plain HTTP; TLS (`management.server.ssl.*`) is not configured in this project.
- There is no separate analytics-query timer: per-report latency comes from `http.server.requests` with
  templated URIs.
- Dashboards (Grafana), alerting rules and the Prometheus deployment itself are not part of Phase 10.
