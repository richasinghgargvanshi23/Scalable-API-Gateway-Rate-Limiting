# Scalable API Gateway & Rate Limiting System — Architecture

**Project owner:** Richa Singh
**Status:** Approved (Phase 1, Revision 2 + technology decision Option A), 2026-12-21
**Implementation status:** all 12 phases implemented, tested and closed (Phase 12 on 2026-12-23); the five
failure drills under load passed ([failure-drills.md](failure-drills.md)). Verified on Docker Desktop for Windows
only, not in a production environment. See §15, the
[README](../README.md#12-implementation-status-and-limitations) and the per-phase implementation reference in
[Appendix A](#appendix-a-implementation-reference-by-phase).
**Technology versions:** see [compatibility.md](compatibility.md)

This document is the single source of truth for the system design. It merges the Phase 1 architecture
with the Revision 2 corrections (request logging, SSRF protection, deterministic concurrency testing,
Redis failure handling, API key revocation and multi-instance deployment).

---

## 1. Requirements

### 1.1 Problem statement
In a microservices system every backend service would otherwise need its own authentication, rate limiting,
logging, timeout handling and routing. That leads to duplicated and inconsistent logic, no single entry point,
no protection against abusive clients, no central visibility, and — when limits are kept in memory —
limits that are multiplied by the number of instances (3 gateway instances × "100 req/min" = 300 req/min).

This project builds a horizontally scalable API gateway that authenticates clients with API keys, routes
requests to backend services, enforces **per-client, per-service rate limits shared across all gateway
instances** through Redis, handles backend failures predictably, records every request, and exposes a secure
administration API.

### 1.2 Objectives
1. One authenticated entry point for all backend services.
2. Rate limits that stay correct under heavy concurrency and with many gateway instances.
3. Configuration changes (routes, keys, limits) without restarting the gateway.
4. Protection of backends through timeouts, circuit breakers and safe retries.
5. Observability: request logs, metrics, health checks.
6. Reproducible environment (Docker Compose) and automated tests against real Redis and PostgreSQL.

### 1.3 Functional requirements

| ID | Requirement |
|---|---|
| FR-1 | Route requests to backend services by path prefix. |
| FR-2 | Authenticate every proxied request with an API key in the `X-API-Key` header. |
| FR-3 | Reject missing, unknown, revoked or expired keys and keys of suspended clients. |
| FR-4 | Authorize: a client may call only services it has been granted. |
| FR-5 | Enforce Token Bucket rate limits per (client, service) with a default fallback chain. |
| FR-6 | Return `429` with `Retry-After` and `X-RateLimit-*` headers when a limit is exceeded. |
| FR-7 | Per-service connect/response timeouts, circuit breaker, retries for idempotent methods only. |
| FR-8 | Log **every** request that reaches the application, including rejected and failed ones. |
| FR-9 | Admin API: manage clients, API keys (create/revoke/rotate), backend services, access grants, rate limits. |
| FR-10 | Admin authentication: username/password → short-lived JWT; roles `ADMIN` and `VIEWER`. |
| FR-11 | Admin API to query request logs and analytics (per client, error rate, p95 latency). |
| FR-12 | Configuration changes reach all gateway instances within seconds without a restart. |
| FR-13 | Health, metrics and Prometheus endpoints (Actuator + Micrometer). |
| FR-14 | OpenAPI / Swagger UI documentation for the admin API. |
| FR-15 | Validate administrator-configured backend URLs against SSRF. |

### 1.4 Non-functional requirements (targets to be measured, not claims)

| Category | Target |
|---|---|
| Performance | Gateway overhead p95 ≲ 10–15 ms on a local Docker setup (measured in the performance phase). |
| Scalability | Stateless gateway instances; all shared state in Redis/PostgreSQL. |
| Correctness | Allowed requests never exceed the mathematical Token Bucket bound across instances. |
| Availability | Gateway keeps serving when admin-service is down; Redis failure behaviour configurable per service. |
| Security | No plaintext keys/passwords stored; no hardcoded credentials; least-privilege DB users; SSRF protection. |
| Maintainability | SOLID, package-by-feature, ~80 % line coverage on core logic. |
| Observability | Correlation ID (`X-Request-Id`) end to end; one log record per request. |
| Portability | Entire stack starts with `docker compose up`. |

### 1.5 Expected behaviour

| Scenario | Gateway response | Logged outcome |
|---|---|---|
| Valid key, permitted service, under limit | Backend response + `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-Request-Id` | `SUCCESS` / `UPSTREAM_CLIENT_ERROR` / `UPSTREAM_ERROR` |
| Missing / malformed key | `401` | `AUTH_MISSING` |
| Unknown, revoked or expired key | `401` (identical message) | `AUTH_INVALID` |
| Too many failed auth attempts from one IP | `429` | `AUTH_THROTTLED` |
| Client suspended | `403` | `CLIENT_SUSPENDED` |
| Client not granted the service | `403` | `FORBIDDEN_SERVICE` |
| No route matches (authenticated caller) | `404` | `ROUTE_NOT_FOUND` |
| Rate limit exceeded | `429` + `Retry-After` | `RATE_LIMITED` |
| Redis down, service in fail-open mode | Request allowed | original outcome + `rateLimitDegraded=true` |
| Redis down, service in fail-closed mode | `503` + `Retry-After` | `RATE_LIMIT_UNAVAILABLE` |
| Backend connection refused, or reset/closed before its response / circuit open | `503` | `UPSTREAM_UNAVAILABLE` |
| Route's concurrency limit reached on this instance (bulkhead) | `503` (`UPSTREAM_CONCURRENCY_LIMIT`) | `CONCURRENCY_LIMITED` |
| Backend response timeout | `504` | `UPSTREAM_TIMEOUT` |
| Upstream address blocked by SSRF policy | `502` | `SSRF_BLOCKED` |
| Client disconnects before completion | — | status `499`, `CLIENT_ABORTED` |

All gateway-generated errors use **RFC 9457 Problem Details** (`type`, `title`, `status`, `detail`,
`instance`, `requestId`). An unauthenticated request to an unknown path returns **401**, not 404, so route
existence is not revealed to anonymous callers.

**Out of scope:** end-user OAuth/OIDC, billing, WebSocket/gRPC rate limiting, multi-region, admin web UI.

---

## 2. System architecture

### 2.1 Data plane / control plane separation
Spring Cloud Gateway runs on reactive WebFlux/Netty: a few event-loop threads serve thousands of connections,
so any blocking call (JDBC/JPA) on those threads stalls every request on them. The system is therefore split:

- **gateway-service (data plane)** — reactive; Redis through reactive Lettuce, PostgreSQL through R2DBC with
  aggressive in-memory caching so the database is almost never on the hot path.
- **admin-service (control plane)** — Spring MVC + JPA + Flyway + Spring Security (JWT); request handling on
  Java 21 virtual threads; owns the database schema. An admin-service outage never takes the gateway down.

### 2.2 Components

| Component | Responsibility |
|---|---|
| Nginx load balancer | Distributes traffic across gateway instances; the only entry point for gateway API traffic (the admin API is published separately). In the Compose deployment (Phase 11) one instance, plain HTTP on 127.0.0.1; TLS termination would be added here in production. |
| Gateway instances (×N) | Request context & logging, authentication, authorization, rate limiting, routing, resilience. Stateless. |
| Admin service | CRUD for clients/keys/services/limits/grants, admin login, log queries, config-change events. |
| Redis | Token bucket state, auth-failure counters, login lockout counters, config events + version counter. |
| PostgreSQL | Source of truth for configuration and admin users; request log storage. |
| Demo backends | Sample services with normal, slow and failing endpoints. |
| Prometheus (+ optional Grafana) | Metrics scraping and dashboards. The services expose Prometheus metrics (Phase 10); a Prometheus server is not part of the Compose deployment. |

### 2.3 Communication

| From → To | Protocol | Purpose |
|---|---|---|
| Client → Nginx → Gateway | HTTP(S) | API traffic with `X-API-Key` |
| Gateway → Backend | HTTP, pooled Reactor Netty client | Proxied requests |
| Gateway → Redis | RESP / Lettuce (non-blocking) | `EVALSHA`, `SUBSCRIBE`, version poll |
| Gateway → PostgreSQL | R2DBC (pooled) | Config loads, cache misses, batched log inserts |
| Admin → PostgreSQL | JDBC / HikariCP / JPA | CRUD, Flyway migrations |
| Admin → Redis | Lettuce | `PUBLISH` events, `INCR` config version, login counters |
| Administrator → Admin | HTTP(S) + `Authorization: Bearer <JWT>` | Management |

### 2.4 Architecture diagram

```mermaid
flowchart LR
    C["API Clients<br/>(X-API-Key)"] -->|HTTPS| LB["Nginx<br/>load balancer"]
    LB --> G1["gateway-1<br/>(Spring Cloud Gateway)"]
    LB --> G2["gateway-2<br/>(Spring Cloud Gateway)"]

    G1 & G2 -->|"EVALSHA token_bucket.lua<br/>SUBSCRIBE / GET config version"| R[("Redis")]
    G1 & G2 -->|"R2DBC: config (cached)<br/>batched request_logs"| PG[("PostgreSQL")]
    G1 & G2 -->|"proxied HTTP<br/>(SSRF-checked addresses)"| B1["Order Service"]
    G1 & G2 --> B2["User Service"]

    A["Administrator<br/>(JWT)"] -->|HTTPS| ADM["admin-service<br/>(Spring MVC + JPA)"]
    ADM -->|"JDBC / JPA / Flyway"| PG
    ADM -->|"PUBLISH events, INCR version"| R

    P["Prometheus"] -.->|"scrape"| G1 & G2 & ADM
```

### 2.5 Request lifecycle

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as Gateway
    participant L1 as In-memory cache
    participant R as Redis
    participant B as Backend
    participant DB as PostgreSQL

    C->>G: GET /api/orders/42 (X-API-Key)
    G->>G: Request context: X-Request-Id, start time, trusted client IP
    G->>L1: Look up HMAC(key)
    alt cache miss
        L1->>DB: SELECT key + client (R2DBC)
    end
    G->>G: Route match, then service access check
    G->>R: EVALSHA token_bucket (rl:{client}:{service})
    R-->>G: {allowed, remaining, retryAfterMs}
    alt rejected
        G-->>C: 429 + Retry-After
    else allowed
        G->>B: Forward (X-Client-Id, X-Request-Id; API key removed)
        B-->>G: 200 OK
        G-->>C: 200 OK + X-RateLimit-* headers
    end
    G-)DB: Exactly one log record (structured log + async batched insert)
```

---

## 3. API gateway design

### 3.1 Routing
- Each `backend_services` row becomes a route definition (`Path=/api/orders/**`, `StripPrefix`,
  `CircuitBreaker`, `Retry`, target URI) produced by a custom `DatabaseRouteDefinitionRepository` (R2DBC).
- Route changes are applied live via a `RefreshRoutesEvent` triggered by config-change events, with a
  periodic refresh as a safety net.

### 3.2 Backend communication
- Pooled keep-alive connections (Reactor Netty), streamed bodies (no buffering).
- Added headers: `X-Request-Id`, `X-Client-Id`, `X-Forwarded-*`.
- Removed headers: **`X-API-Key`** (the secret never reaches backends) and any client-supplied
  `X-Client-Id` (prevents identity spoofing).
- Redirects are **never followed** by the gateway (3xx passed back to the client).

### 3.3 Timeout and failure handling

| Mechanism | Design | Reason |
|---|---|---|
| Connect timeout | Global (e.g. 2 s) | Fail fast on unreachable hosts |
| Response timeout | Per service (`response_timeout_ms`), default 5 s | Slow backends must not hold resources |
| Circuit breaker | Resilience4j per route (e.g. 50 % failures over 20 calls → open 30 s → half-open) | Stop hammering failing backends |
| Retry | `GET`/`HEAD` only; connect errors, 502, 503; max 2 attempts, exponential backoff | Never duplicate non-idempotent requests |
| Fallback | Open circuit → 503 Problem Details | Predictable failure contract |

Circuit-breaker state is per instance (not shared); each instance observes the backend independently.

### 3.4 Implementation (Phase 6)

Implemented in `gateway-service` and verified by unit tests, `GatewayRoutingIT` (stub backends) and
`GatewayEndToEndIT` (the packaged demo-backend jar run as a separate process). Where the implementation differs
from §3.1–§3.3, this section is authoritative.

- **Route source:** `BackendRouteLocator` (a `RouteLocator`, not a `RouteDefinitionRepository`) reads enabled rows
  with R2DBC; `BackendRouteFactory` builds one `Route` per row. Predicate: `Path=<prefix>, <prefix>/**`
  (whole segments). Order: `-length(prefix)`, so the longest prefix wins. Metadata: `connect-timeout` and
  `response-timeout` from the row, and `service-id` (used by the access check, Phase 7). Filters in order: circuit breaker, retry (if `retry_enabled`), `StripPrefix`
  (if `strip_prefix > 0`). Spring Cloud Gateway caches the routes; the database is read only on refresh.
- **Rows that are not routed** are skipped with a warning: a target failing `UrlSafetyPolicy.checkSyntax`
  (scheme, port, path, IP-literal and host-name checks, no DNS), or a prefix under `/actuator`. If the database
  cannot be read, the routes of the last successful load are kept.
- **Overlapping loads (fix in Phase 11 step 3):** each route load takes a sequence number when it starts, before
  its database query, and is applied only if no later-started load has been applied already. A load that
  finishes after a newer one returns the newer routes, so neither the locator nor the framework's route cache can
  go back to rows read before a change. Previously the last load to finish won, so the initial load could
  overwrite the routes of a change-event reload that finished 1 ms earlier (seen once in `StartupConfigChangeEventIT`).
  The rate-limit policy store applies the same check, in addition to its serialized, coalesced reloads.
- **Refresh:** `RouteRefreshScheduler` publishes `RefreshRoutesEvent` every `gateway.routing.refresh-interval`
  (default 30 s) and when asked by the configuration listener (Phase 7, §7.3) on `ROUTES_CHANGED` or a detected
  lost event.
- **Headers** (`ForwardedRequestHeadersFilter`, an `HttpHeadersFilter`): removes `X-API-Key` and client-supplied
  `X-Client-Id`, sets `X-Request-Id` and (Phase 7) the trusted `X-Client-Id` of the authenticated client. `X-Forwarded-*` are **not** added:
  with `trusted-proxies` unset, Spring Cloud Gateway removes client-supplied forwarding headers and adds none.
- **Query string** (`RawQueryPreservingFilter`): Spring Cloud Gateway rebuilds the backend URL from a parsed
  parameter map, which groups repeated parameters. The raw query of the incoming request is restored, so
  parameter order and encoding are forwarded unchanged.
- **Timeouts:** connect timeout per route (row value; global default 2000 ms), response timeout per route.
  The Resilience4j time limiter is disabled (`disable-time-limiter: true`, plus a 130 s ceiling as a guard).
- **Retry:** `GET`/`HEAD`, 1 retry by default (at most 2 attempts), on `ConnectException` (refused or connect
  timeout) and backend `502`/`503`, exponential backoff 50–500 ms. Response timeouts are not retried.
- **Circuit breaker:** per route id, count-based window 20, minimum 10 calls, 50 % failure rate, open 30 s,
  3 half-open calls. It records exceptions (connection failures, timeouts), not backend status codes. SSRF
  refusals and bulkhead rejections are ignored (`ignoreException`: counted neither as failures nor as
  successes). An open circuit gives `503 UPSTREAM_UNAVAILABLE`.
- **Concurrency limit (bulkhead):** Spring Cloud CircuitBreaker decorates each route call with a Resilience4j
  semaphore bulkhead per route id, inside the circuit breaker (the call order is circuit breaker → bulkhead →
  retry → backend). Its settings come from `resilience4j.bulkhead.configs.default` in `application.yml`:
  `max-concurrent-calls: ${GATEWAY_ROUTE_MAX_CONCURRENT_CALLS:25}`, `max-wait-duration: 0ms`. A request over
  the limit fails at once with `BulkheadFullException`, without calling the backend. `ErrorClassifier`
  recognises it by the exact class name `io.github.resilience4j.bulkhead.BulkheadFullException` (checked on the
  class and its superclasses, through the cause chain and suppressed exceptions, cycle-safe; the class is only
  on the runtime classpath, so it is not referenced as a type) and answers `503 UPSTREAM_CONCURRENCY_LIMIT`
  with a fixed, generic detail; the stored outcome is `CONCURRENCY_LIMITED` (V9). Permits are released when a
  call completes, fails or is cancelled. Before this fix (Phase 6 to Phase 9), a rejection was answered as
  `500 GATEWAY_ERROR` and counted as a circuit-breaker failure. The limit is per gateway instance and the
  same for all routes; with `GATEWAY_CIRCUIT_BREAKER_ENABLED=false` there is no bulkhead either.
- **Connection pool:** per backend address, at most 500 connections, acquire timeout 2 s (then `503`), idle
  connections closed after 15 s.
- **Settings:** `gateway.routing.*`, `gateway.resilience.*`, `spring.cloud.gateway.server.webflux.httpclient.*`,
  each bound to an environment variable in `application.yml`. Invalid values stop startup.

---

## 4. Request processing and logging architecture

### 4.1 Why naive logging misses requests
WebFlux processing order:

```
HttpWebHandlerAdapter
 └─ ExceptionHandlingWebHandler        ← WebExceptionHandlers run AFTER the filter chain errors
     └─ WebFilter chain                ← Spring Security WebFilterChainProxy (order -100)
         └─ DispatcherHandler
             └─ RoutePredicateHandlerMapping   ← no route → 404 error raised here
                 └─ GlobalFilter chain → NettyRoutingFilter → backend
```

A logging `GlobalFilter` would miss Security rejections (401/403) and unmatched routes (404), and a filter
observing errors before the exception handler runs would see a non-final status.

### 4.2 Filter design

| Order | Component | Type | Terminates? | Responsibility |
|---|---|---|---|---|
| `HIGHEST_PRECEDENCE` | **RequestContextWebFilter** (logging boundary) | WebFilter | No | Validated/new `X-Request-Id`, start time, trusted client IP. In `doFinally` emits **exactly one** `RequestLogRecord`. |
| `HIGHEST_PRECEDENCE + 1` | **ErrorBoundaryWebFilter** | WebFilter | Yes | `onErrorResume`: shared `ErrorClassifier` → status + outcome; writes Problem Details via shared `ProblemDetailWriter`. |
| `-100` | Spring Security `WebFilterChainProxy` | WebFilter | Yes (401/429) | Per-IP auth throttle, then API key **authentication only**; failure handlers record outcome and write via `ProblemDetailWriter`. |
| — | `RoutePredicateHandlerMapping` | Gateway | Yes (404) | No match → `ResponseStatusException(404)` → ErrorBoundary → `ROUTE_NOT_FOUND`. |
| early GlobalFilter | **ServiceAccessGlobalFilter** | GlobalFilter | Yes (403) | Runs after route matching (knows the service); records route/service; denial → `FORBIDDEN_SERVICE`. |
| next GlobalFilter | **RateLimitGlobalFilter** | GlobalFilter | Yes (429/503) | `RateLimitExceededException` / `RateLimitUnavailableException`; records `rateLimitDegraded`. |
| route filters | Header sanitization, StripPrefix, CircuitBreaker (+timeout), Retry | GatewayFilter | Yes (503/504) | Errors propagate to ErrorBoundary. |
| last | `NettyRoutingFilter` / `NettyWriteResponseFilter` | Gateway | No | Backend status passed through. |
| fallback | `GatewayErrorWebExceptionHandler` | WebExceptionHandler | Yes | Safety net; increments `gateway.request_logs.unlogged` (tests expect 0). |

- Errors become complete responses **inside** the logging boundary's chain, so `doFinally` always sees the
  final status and body.
- The response-writing filter completes the chain only after the body is written, so latency covers the full
  response.
- `doFinally(CANCEL)` records status `499` / `CLIENT_ABORTED`.
- Exact numeric orders of built-in global filters are read from `/actuator/gateway/globalfilters` during
  implementation rather than assumed.

**Implemented in Phase 6** (`gateway-service/.../gateway/web`):
- `RequestContextWebFilter` (`HIGHEST_PRECEDENCE`) assigns the request id (the client's `X-Request-Id` if it is
  a canonical UUID, otherwise a new one), sets it on the response just before commit, and logs exactly one line
  per request on logger `gateway.requests`: method, path (no query, control characters replaced, at most 512
  characters), route, status, outcome, duration, request id and (Phase 7) the authenticated client id. The line
  contains no client address; the address resolved through configured trusted proxies (Phase 11, §7.5) is stored in
  `request_logs.client_ip`. The line is plain `key=value` text, not JSON.
  Since Phase 9 the same filter also hands an allowlisted record to the request-log pipeline (§4.4).
- `ErrorBoundaryWebFilter` (`HIGHEST_PRECEDENCE + 1`) with `ErrorClassifier` and `ProblemResponseWriter`
  (`application/problem+json`: `type`, `title`, `status`, `detail`, `code`, `requestId`; `Cache-Control:
  no-store`). Classification searches the cause chain: SSRF refusal → 502; pool-acquire timeout → 503; timeouts
  → 504; connection refused or timed out, unknown host, open circuit → 503; an established connection lost
  before the response (reset, broken pipe, closed early: `SocketException`, Reactor Netty's
  `PrematureCloseException`, Netty's native `NativeIoException`, `ClosedChannelException`; matched by type, not
  message) → 503 as well, because a stopped backend produces either a refused or a reset connection depending
  on timing (for example a pooled keep-alive connection); `404` → `ROUTE_NOT_FOUND`; other 4xx →
  `REQUEST_REJECTED`; anything else → 500 `GATEWAY_ERROR`, with the exception logged server-side only. A
  committed response is not rewritten; the error propagates and the connection closes (the client sees a
  truncated response). Retries are unchanged: only `ConnectException` is retried, so a request that may already
  have reached the backend is not sent twice.
- Spring Security sits inside both filters. Since Phase 7 routed traffic requires an API key (§7.2).
  On the API port every actuator path is denied (since Phase 10 the actuator runs only on the management port,
  §4.7), and the denial is rendered by the error boundary as `404 ROUTE_NOT_FOUND`. Firewall rejections (`400`) are written by Spring Security itself, without a Problem
  Details body. The `GatewayErrorWebExceptionHandler` fallback and its `unlogged` metric are not implemented.
- `REQUEST_REJECTED` is an additional outcome for requests the gateway refuses as malformed. Migration V8
  (Phase 9) added it to the `request_logs.outcome` check constraint and to the shared `RequestOutcome` enum.
- `CONCURRENCY_LIMITED` is the outcome of a bulkhead rejection (§3); migration V9 added it to the constraint.

**Implemented in Phase 7, extended in Phase 10:** three `SecurityWebFilterChain`s. The management-server chain
(highest precedence, Phase 10) handles every request that arrives on the management port (§4.7). The API-port
actuator chain (`/actuator/**`) denies everything and renders denials as `404`. The API chain (lowest precedence) runs an
`AuthenticationWebFilter` with `ApiKeyAuthenticationConverter` and `ApiKeyAuthenticationManager` (§7.2); its
failures become `GatewayRejectionException`s, which the error boundary renders (`401` with `WWW-Authenticate`,
`403`, `429` with `Retry-After`, `503`), so they are logged by the logging boundary like any other outcome.
Nothing is stored in a session. `ServiceAccessGlobalFilter` runs at order `HIGHEST_PRECEDENCE + 2000`, after
route matching and before every route filter, so a refusal is never retried or counted by the circuit breaker.
Outcomes added: `AUTH_MISSING`, `AUTH_INVALID`, `CLIENT_SUSPENDED`, `AUTH_THROTTLED`, `FORBIDDEN_SERVICE`; a
credential or grant store failure is logged as `GATEWAY_ERROR` (`503`).

### 4.3 Outcomes
`SUCCESS`, `UPSTREAM_CLIENT_ERROR`, `UPSTREAM_ERROR`, `AUTH_MISSING`, `AUTH_INVALID`, `CLIENT_SUSPENDED`,
`AUTH_THROTTLED`, `FORBIDDEN_SERVICE`, `ROUTE_NOT_FOUND`, `RATE_LIMITED`, `RATE_LIMIT_UNAVAILABLE`,
`UPSTREAM_TIMEOUT`, `UPSTREAM_UNAVAILABLE`, `SSRF_BLOCKED`, `CLIENT_ABORTED`, `GATEWAY_ERROR`, (since V8)
`REQUEST_REJECTED` and (since V9) `CONCURRENCY_LIMITED`: 18 in total, shared by the gateway and the database
constraint.

### 4.4 Log sinks
1. **Application log (always written):** one plain-text `key=value` line per request on logger
   `gateway.requests` (Phase 6). Control characters in the path are replaced, so a line cannot be split.
2. **PostgreSQL `request_logs` (best effort, for analytics; implemented in Phase 9):** described below.

**Implemented in Phase 9** (`gateway-service/.../gateway/logging`):

```
RequestContextWebFilter.doFinally (one call per request, every outcome)
  └─ RequestLogRecorder.record        builds an allowlisted RequestLogEntry; never throws; skips health checks
       └─ RequestLogBuffer.offer      lock-free bounded queue; when full, the OLDEST record is dropped and counted
            └─ RequestLogWriter       one background loop: every flush-interval, or as soon as batch-size records wait,
                                      drain up to batch-size → one multi-row INSERT … ON CONFLICT (log_id) DO NOTHING
```

| Setting (`gateway.request-log.*`) | Environment variable | Default | Meaning |
|---|---|---|---|
| `enabled` | `GATEWAY_REQUEST_LOG_ENABLED` | `true` | `false` = application log line only |
| `instance-id` | `GATEWAY_INSTANCE_ID` | host name | stored in `gateway_instance` (cut to 64 characters) |
| `buffer-capacity` | `GATEWAY_REQUEST_LOG_BUFFER_CAPACITY` | `10000` | records waiting in memory (1–1 000 000) |
| `batch-size` | `GATEWAY_REQUEST_LOG_BATCH_SIZE` | `500` | rows per `INSERT` (1–5000, ≤ capacity) |
| `flush-interval` | `GATEWAY_REQUEST_LOG_FLUSH_INTERVAL` | `1s` | longest wait before a partial batch is written |
| `insert-timeout` | `GATEWAY_REQUEST_LOG_INSERT_TIMEOUT` | `10s` | an `INSERT` taking longer counts as failed |
| `retry-initial-backoff` / `retry-max-backoff` | `GATEWAY_REQUEST_LOG_RETRY_INITIAL_BACKOFF` / `_MAX_BACKOFF` | `1s` / `30s` | exponential backoff with jitter while the database fails |
| `shutdown-timeout` | `GATEWAY_REQUEST_LOG_SHUTDOWN_TIMEOUT` | `10s` | longest final flush when the gateway stops |

- **Never blocks a request.** `record` only builds a small immutable record and appends it to a
  `ConcurrentLinkedQueue`; no I/O, lock or wait happens on the Netty event loop. A failure while building the
  record is counted (`capture_failures`) and never affects the response.
- **Bounded memory.** At most `buffer-capacity` records wait (plus, briefly, one per thread that is adding at
  that moment), and the writer holds at most one batch of `batch-size`. The overflow policy is **drop oldest**:
  the newest records are the most useful during an incident. Every dropped record is counted, and a `WARN`
  summarises drops at most once a minute.
- **One batch in flight.** The writer is a single Reactor loop (`concatMap`), so batches never overlap and
  the database sees at most one request-log `INSERT` per gateway instance at a time.
- **Database failures.** A failed or timed-out `INSERT` is retried with exponential backoff (1 s → 30 s) using
  **the same batch**, so a retry storm cannot build up. Meanwhile new records keep accumulating in the buffer
  (and the oldest are dropped once it is full). The first failure is logged once at `WARN` (exception type
  only), the recovery once at `INFO`.
- **Rows the database rejects** (SQLSTATE class 22 or 23, for example an invalid value): the batch is
  re-sent row by row, the rejected rows are dropped and counted (`rejected`), the others are stored. Retrying
  such a row could never succeed.
- **Idempotent retries.** Each record gets a `log_id` (UUIDv7: 48-bit millisecond time + 74 random bits) when it
  is created, **before** buffering, and keeps it on every retry. The `INSERT` uses
  `ON CONFLICT (log_id) DO NOTHING`, so a batch whose commit succeeded but whose reply was lost (a timeout
  after commit, a cancelled insert at shutdown) is not stored twice; such rows are counted as
  `duplicates_skipped`. `request_id` stays non-unique: a client may legitimately reuse `X-Request-Id`, and
  each request is still stored.
- **Graceful shutdown.** The writer is a `SmartLifecycle` bean that stops after the web server has stopped
  accepting requests; it then flushes everything still waiting within `shutdown-timeout`. Records it cannot
  write in that time are counted (`unwritten_at_shutdown`) and reported in a `WARN`.
- **Not stored:** `GET /actuator/health` and `GET /actuator/health/**` (load balancers poll it many times a
  second; the application log line is still written). Every other request is, including denied actuator paths
  (`404`), malformed requests (`REQUEST_REJECTED`) and client aborts (`499 CLIENT_ABORTED`).
- **Delivery guarantee: at most once, best effort.** A record is lost if the buffer overflows, if the database
  is unavailable for longer than the shutdown timeout when the gateway stops, if the process crashes or is
  killed (records in memory are never written to disk), or if the database rejects the row. Nothing is resent
  after a restart. A record is never stored twice by a retry (the unique `log_id`); a UUIDv7 collision between
  two different records is possible in theory but negligible (74 random bits per millisecond). This is **not**
  exactly-once delivery, and analytics figures are therefore lower bounds when records were dropped. The
  application log line is the more complete trail.
- **Counters** (Micrometer, exposed through Prometheus on the management port since Phase 10, §4.7):
  `gateway.request_logs.accepted`, `.dropped`, `.written`, `.duplicates_skipped`, `.rejected`,
  `.write_failures`, `.unwritten_at_shutdown`, `.capture_failures`, and the gauge `.buffered`.

**Why not a durable queue?** Redis Streams or Kafka would survive a gateway crash, but they add another
dependency on the request path and would still need the same bounded, non-blocking hand-off. For an analytics
log, losing records in rare failures is acceptable; for an audit trail it would not be (§16).

### 4.5 Sensitive data policy
The stored record (`RequestLogEntry`, Phase 9) is an allowlisted record type with only: `logId`, `requestId`,
`createdAt` (request start), `method`, `path`, `routeId`, `serviceId`, `clientId`, `apiKeyId`, `statusCode`,
`outcome`, `latencyMs`, `clientIp`, `gatewayInstance`, `rateLimitDegraded`. It is built from the exchange's
attributes (route, authenticated principal), never from request headers other than the validated request id.
A non-standard method is stored as `OTHER`; control characters in the path are replaced; an IPv6 zone id is
removed.

| Never logged | Enforcement |
|---|---|
| `X-API-Key` (valid or invalid, not even a prefix) | No header fields in the record; only `apiKeyId` after successful auth |
| `Authorization` / JWT, cookies | Same; admin-service request-detail logging disabled |
| Query strings | `path` = raw path only, truncated to 2048 chars |
| Bodies | Never read for logging |
| Client-supplied `X-Request-Id` | Accepted only if a valid UUID, otherwise replaced |

Tests (Phase 9, `GatewayRequestLogIT`): every outcome over real HTTP produces exactly one stored row with the
expected status, outcome, client, key id, service and route, and no stored column (checked as `row_to_json`
text) contains the API key, a wrong key, an `Authorization` value, a cookie or a query-string secret.

### 4.6 Analytics API (admin-service, implemented in Phase 9)

`GET /api/v1/analytics/…`, read-only, `ADMIN` or `VIEWER` (JWT). Package `admin-service/.../admin/analytics`.

| Endpoint | Returns |
|---|---|
| `/overview` | totals, successful and failed requests, success rate, rate-limited, rate-limit-unavailable and degraded counts, latency avg/min/max, status-code and outcome distributions, volume over time, top 10 clients and services |
| `/requests` | stored requests, newest first, paged (`page`, `size` ≤ 100); filters `clientId`, `serviceId`, `outcome`, `statusCode`, `method` |
| `/clients/{clientId}` | the same figures for one client, with a per-service breakdown; `404` for an unknown client |
| `/services/{serviceId}` | the same for one backend service, with a per-client breakdown; `404` for an unknown service |
| `/errors` | failed requests only (every outcome except `SUCCESS`): error rate, outcomes, status codes, volume over time, top services and clients; optional `clientId`, `serviceId` |

- **Time range.** `from` and `to` are ISO-8601 instants, half-open `[from, to)`; the default is the last 24 h.
  `from` must be before `to`, the range at most 31 days, and `to` at most 5 minutes in the future. `interval`
  (`MINUTE`, `HOUR`, `DAY`) chooses the bucket size of the time series (aligned to UTC, empty buckets filled with
  zeros); without it, the finest one giving at most 1500 buckets is used. Paging is limited to the first
  10 000 rows of a range (`(page + 1) × size ≤ 10000`).
- **"Failed"** means every outcome other than `SUCCESS`, so backend `4xx` responses, rate-limited requests
  and client aborts count as failed.
- **SQL.** `NamedParameterJdbcTemplate` with fixed statements; every request value is a bound parameter
  (enums and UUIDs are parsed before the query, the method must match `[A-Z]{1,10}`, the status 100–599).
  Every statement is restricted to `created_at` in the range and has a 10 s query timeout. Aggregates use
  `count(*) FILTER (…)`, `date_bin` for the buckets, and join `clients` / `backend_services` only after
  grouping, so names of deleted clients and services are `null` (logs have no foreign keys, §9). Each request
  runs in one read-only `REPEATABLE READ` transaction, so all figures of a response come from one snapshot.
- **Indexes used:** `(client_id, created_at DESC)`, `(service_id, created_at DESC)`,
  `(outcome, created_at)`, the BRIN index on `created_at`, and (V8) `(created_at DESC, id DESC)` for the
  newest-first listing.
- **Errors.** Invalid parameters → `400` Problem Details naming the parameter, without echoing its value; a
  database outage or query timeout → `503` with a generic message; internal errors never reveal SQL or
  database details.
- **What is exposed:** only the stored columns (no headers, query strings, bodies or keys exist in the table).
  `clientIp` is shown to administrators and viewers.

---

### 4.7 Observability (implemented in Phase 10)

Full reference, including the metric catalogue and a Prometheus configuration: [observability.md](observability.md).

- **Management port.** Actuator runs only on a separate management server: gateway `9080`
  (`GATEWAY_MANAGEMENT_PORT`), admin-service `9081` (`ADMIN_MANAGEMENT_PORT`). Requests on it are recognised by
  the server namespace of Spring Boot's management child context (`WebServerApplicationContext
  .hasServerNamespace(..., "management")`), so the API ports and the management ports can never serve each
  other's endpoints, whatever the path. Exposed: `health`, `info`, `prometheus` only.
- **Access.** `GET /actuator/health/liveness` and `/readiness` are public and show the status only. Every
  other actuator request needs the management token (`GATEWAY_MANAGEMENT_TOKEN`, `ADMIN_MANAGEMENT_TOKEN`:
  Base64 of at least 32 random bytes, validated at startup, kept only as a SHA-256 digest, compared with
  `MessageDigest.isEqual`, never logged; `ManagementToken` in `gateway-common`). A request with any other
  `Authorization` header is refused with `401` before authorization, including on the probes; other
  endpoints, methods and paths answer `404`. Details and components are shown only to the token
  (`show-details: when-authorized`, role `ACTUATOR`).
- **Not API traffic.** The gateway's logging and error boundaries pass management requests straight through:
  no request-log line, no `request_logs` row, no `gateway.requests` sample.
- **Health groups.** Liveness: `livenessState` (never PostgreSQL or Redis). Gateway readiness:
  `readinessState` + `gatewayConfig` (`GatewayConfigHealthIndicator`: the startup configuration-version
  baseline step finished (§7.3, "Startup baseline"), routes loaded at least once, and the rate-limit policies
  when rate limiting is enabled; in-memory flags only). After the initial load, PostgreSQL
  and Redis outages do not make the gateway unready (§6). Admin readiness: `readinessState` + `db` (PostgreSQL
  only).
- **Request metrics** (`GatewayMetrics`, recorded by the logging boundary once per finished request, so every
  outcome is counted exactly once): `gateway.requests` (timer; `route`, `method`, `outcome`, `status_class`),
  `gateway.request.duration` (timer with 11 fixed buckets; `route`), `gateway.requests.rate_limit_degraded`
  (`route`), and `gateway.ratelimit.decisions` (`outcome`, `scope`; recorded by `RateLimitGlobalFilter`).
- **State metrics** are read at scrape time from counters kept by the components themselves (route locator,
  policy store, limiter, credential cache, auth throttle, configuration listener), and Resilience4j's tagged
  circuit-breaker metrics cover the per-route breakers and the rate-limit Redis breaker.
- **Label rules.** Only fixed values and configured route ids (capped at 1000 distinct values); never keys,
  ids, paths, addresses, URLs or tokens. Spring Cloud Gateway's own metrics and observations are disabled because
  they label series with the backend URI, and address labels are removed from every meter. Tests parse the
  complete scrape and check every label name and the absence of sensitive values.
- **admin-service:** `admin.login.attempts{result}`, `admin.config_events{result}` and `http.server.requests`
  (URI templates).

## 5. Rate limiting architecture

### 5.1 Token Bucket
A bucket holds at most **C** tokens and refills at **R tokens per period P**. Each request consumes one token;
no token → reject. Refill is computed lazily from elapsed time (no background timer): O(1) time and memory.
Over any window T at most **C + ⌊T·R/P⌋** requests are admitted.

Example: C = 20, R = 100 per 60 s → bursts of 20, sustained ≈ 100/min.

### 5.2 Policy resolution (first match wins) — implemented in Phase 8
1. (client, service) 2. (client, any service) 3. (any client, service) 4. default policy from configuration
(`gateway.rate-limit.default-policy`, 100 burst / 100 per 60 s, can be disabled) 5. otherwise no limit.
Disabled rows are skipped, so the next level applies. Rows outside `RateLimitBounds` are skipped with a
warning (they cannot be written through the admin API, which validates the same bounds).

All enabled policies are held in memory on every gateway instance as one immutable snapshot
(`RateLimitPolicyStore`), loaded at startup, on `RATE_LIMITS_CHANGED`, after a detected lost event (the
version poll of §7.3 triggers a full reset that includes the policies) and every 60 s. Reloads are coalesced
and serialised; a failed reload keeps the previous snapshot.

**Bucket keys** always contain the authenticated client id, so one client can never use another's quota:

| Policy | Key | Meaning |
|---|---|---|
| stored row (any scope) | `apigw:rl:p:<policyId>:<clientId>` | a client-only policy shares one bucket over all services of that client; a service-only policy gives each client its own bucket |
| default | `apigw:rl:d:<serviceId>:<clientId>` | per client and service |

Keying by policy id means an updated policy keeps the bucket's tokens (a lower capacity clamps them on the
next call), and a deleted policy's bucket is no longer used and expires.

### 5.3 Why Redis + Lua
Shared Redis state makes limits global across instances. A GET-then-SET implementation races
(two instances read 1 token, both allow). Alternatives: `WATCH/MULTI/EXEC` (aborts under contention),
distributed locks (several round trips). A **Lua script executes atomically** in Redis's single command
thread — one round trip, no lock. Spring Data Redis invokes it with `EVALSHA` and loads it once with `EVAL`
when the server does not know the hash yet (for example after a Redis restart).

### 5.4 Fixed-point script (`gateway-service/src/main/resources/ratelimit/token_bucket.lua`)
Redis converts Lua numbers to strings with limited precision, so fractional token counts would drift. State
is stored as **integer milli-tokens**; Lua doubles represent integers exactly up to 2⁵³. The script itself
refuses arguments outside `capacity ≤ 100000`, `replenish_tokens ≤ 100000`, `period ≤ 3600 s` (the same
bounds as the database constraints), which keeps every intermediate value below 3.6×10¹⁴.

Arguments: capacity C, replenish tokens R, period P (ms), tokens requested, and a time override that is `''`
in production (Redis `TIME` is used) and a frozen time only in tests. State: a hash with `t` (milli-tokens)
and `ts` (ms). Returns `{allowed, whole tokens remaining, retry_ms, reset_ms}`.

```lua
local full_ms = math.ceil(cap * period / rate)        -- time to refill an empty bucket (rate = R*1000)
-- missing or unreadable state = full bucket; a lowered capacity clamps tokens to cap
if now >= ts then
    local elapsed = now - ts
    if elapsed >= full_ms then tokens = cap; ts = now
    else
        local added = math.floor(elapsed * rate / period)
        if tokens + added >= cap then tokens = cap; ts = now
        elseif added > 0 then
            tokens = tokens + added
            ts = ts + math.ceil(added * period / rate)   -- carry the unused fraction of time forward
        end
    end
elseif ts - now > full_ms then ts = now                -- clock jumped back a lot: restart timing
end                                                    -- small jump back: no refill until it catches up
if tokens >= need then tokens = tokens - need; allowed = 1
else retry_ms = ts + math.ceil((need - tokens) * period / rate) - now end
reset_ms = math.max(0, ts + math.ceil((cap - tokens) * period / rate) - now)
redis.call('HSET', KEYS[1], 't', tokens, 'ts', ts)
redis.call('PEXPIRE', KEYS[1], full_ms + 1000)         -- after full_ms the bucket is full = missing key
```

- **Carry-over.** An earlier design set `ts = now` on every call and floored the refill. The script
  integration test showed that this starves frequent callers (each call discards the fraction of a
  milli-token earned since the last one) and gives a wrong `Retry-After`. The implemented script advances
  `ts` only by the time that produced the added milli-tokens (rounded up), so `ts ≤ now` always holds and
  the remaining time counts at the next call. Refill is charged at least its exact time, so the limiter can
  under-admit by less than one milli-token per call but **never over-admits**.
- `retry_ms` is exact: at `now + retry_ms` the refill covers the missing tokens (tested at the millisecond
  boundary); it is always > 0 for a rejected request.
- **Clock going backwards** (Redis `TIME` stepping after a failover): time between the new `now` and `ts`
  is never counted twice. A jump of more than `full_ms` restarts timing, losing at most one full refill
  (under-admission only).
- Uses **Redis server time** in production: one clock for all instances, no clock skew between gateways.
- `SERVER_TIME = ""` is the only value production code passes (the package-private overload with a time is
  used only by tests), so the **same script** that runs in production is tested deterministically.
- Single key per call → Redis Cluster compatible. Invalid arguments are refused with an error reply, never
  silently clamped.

### 5.5 Concurrency
Within an instance, Netty event loops multiplex requests and Lettuce pipelines commands without blocking.
Across instances, all scripts for a key execute serially in Redis (linearizable per key) in microseconds.

Lettuce delivers every reply of a connection on one I/O thread. The limiter hands each decision to Reactor's
parallel workers immediately (`publishOn`), so the rest of the request never runs on that thread. Found during
Phase 8: without this hop, the demo's 60 concurrent requests to two fresh gateways had their Redis replies
queued behind other requests' processing on that single thread, and 16–21 of them exceeded the 200 ms timeout
(fail-closed `503`) although Redis itself answered quickly. A unit test checks the hop.

### 5.6 Algorithm comparison

| Algorithm | Memory/client | Bursts | Accuracy | Redis implementation |
|---|---|---|---|---|
| Fixed window | O(1) | up to 2× limit at window edges | Low | `INCR` + `EXPIRE` |
| Sliding window log | O(limit) | exact | Exact | ZSET + Lua |
| Sliding window counter | O(1) | smooth | Approximate | 2 counters + Lua |
| Leaky bucket | O(queue) | smooths output, adds queueing latency | Exact | Traffic shaping |
| **Token bucket** ✅ | O(1) | controlled bursts up to C | Exact (math) | One Lua script |

Spring Cloud Gateway ships a built-in `RedisRateLimiter`; this project implements its own to support
database-driven per-client/per-service policies, per-service fail-open/fail-closed, fixed-point exactness,
custom metrics and line-by-line explainability.

### 5.7 Test suite (C = capacity, R/P = refill rate, N = concurrent requests)

| Test | Setup | Assertion | Status |
|---|---|---|---|
| T1 frozen time, 2 instances | 2 separate Redis connection factories, N = 3C concurrent calls at `now = T` | allowed = **C exactly**, rejected = 2C | ✅ `TokenBucketScriptIT` |
| T2 frozen refill | exact refill at the millisecond boundary (11 999 vs 12 000 ms), capped at C, fractional `Retry-After` | exact values | ✅ `TokenBucketScriptIT` |
| T3/T4 real time | Redis `TIME`, R/P = 1 token/hour, N = 3C concurrent | allowed = **C exactly**; refill within its bound | ✅ `TokenBucketScriptIT` |
| T5 reference model | 25 seeded random sequences × 120 steps vs the pure-Java integer model `TokenBucketModel` | identical results at every step | ✅ `TokenBucketScriptIT` |
| T6 edge cases | clock backwards (small and beyond a full refill), capacity lowered, invalid arguments, corrupted state, TTL, one `EVALSHA` per decision | as specified | ✅ `TokenBucketScriptIT` |
| T7 why atomicity | naive GET/SET limiter with a scripted interleaving | over-admits | ❌ not implemented (argument in §5.3 only) |
| T8 two gateway instances | the test context plus the packaged gateway jar in its own process, shared Testcontainers Redis/PostgreSQL | alternating requests share remaining counts; 30 concurrent requests over both → **C = 6 exactly** `200`, 24 × `429` | ✅ `GatewayMultiInstanceIT` |
| T9 full pipeline over HTTP | `GatewayRateLimitIT`, `GatewayDefaultRateLimitIT` | headers, `429` Problem Details, precedence, policy events, no quota use by unauthenticated/forbidden/spoofed requests, 40 concurrent → 10 × `200`, fail-open/fail-closed/recovery with Redis paused | ✅ |

---

## 6. Redis failure handling (implemented in Phase 8)
- Per-service `rate_limit_fail_mode` (`OPEN` | `CLOSED`, admin API default `OPEN`), carried into the route
  metadata (`rate-limit-fail-mode`). A route without a valid value is treated as `CLOSED`.
- Failures: connection refused/reset, the Reactor `timeout()` of `gateway.rate-limit.redis-timeout`
  (200 ms) around the single script call, script errors and malformed replies. There is **no retry**.
- A Resilience4j circuit breaker (per instance; 50 % failures over the last 20 calls, at least 5; open for
  5 s; 3 trial calls) around the Redis call avoids paying the timeout on every request during an outage and
  avoids a retry storm when Redis comes back. The transition to half-open happens on the next request after
  the wait, not on a timer.
- **Fail-open:** forward, no `X-RateLimit-*` headers, request log line `rateLimitDegraded=true`.
- **Fail-closed:** `503 RATE_LIMIT_UNAVAILABLE` Problem Details, `Retry-After: 5`, outcome
  `RATE_LIMIT_UNAVAILABLE`.
- Before the first policy load has succeeded, the fail mode applies as well.
- The outage is logged once at `WARN` and the recovery once at `INFO` (no credentials, no key values).
- The per-IP auth throttle always fails open.
- Since Phase 10: the metric `gateway.ratelimit.decisions{outcome, scope}` (outcomes `FAIL_OPEN` and
  `FAIL_CLOSED` during an outage), `gateway.ratelimit.redis.calls{result}`, and gateway readiness that ignores
  Redis (§4.7).
- Tests: unit tests with a mocked Redis template (errors, timeouts, circuit states, malformed replies);
  `GatewayRateLimitIT` pauses the Redis container (hanging connection) and asserts both modes, the open
  circuit answering without waiting for the timeout, and **recovery** after unpause. Stopping Redis
  (connection refused) is not tested separately.

---

## 7. Authentication and security

### 7.1 API keys
- Format `agw_` + Base64URL(32 bytes from `SecureRandom`) — 256 bits of entropy; the prefix helps secret scanners.
- `key_prefix` (the first 12 characters: `agw_` + 8 random characters) stored for display only; full key shown
  **once**.
- Stored value: `HMAC-SHA256(pepper, key)` (64 hex chars, unique index). The pepper is an environment secret
  (`API_KEY_PEPPER`, standard Base64, at least 32 bytes), never stored in the database.
- **Implemented in Phase 5** (generation, hashing, storage, revocation): `ApiKeyGenerator` and `ApiKeyHasher`
  live in `gateway-common`, so the gateway (Phase 7) hashes presented keys with exactly the same code.
- Not BCrypt: keys are high-entropy (brute force already infeasible), BCrypt would add ~50–100 ms per request
  and cannot be used for indexed lookups. Admin passwords are low-entropy and **do** use BCrypt.

### 7.2 Validation flow
1. Missing/malformed → 401 without any I/O.
2. HMAC → in-memory cache (Caffeine) → on miss one indexed R2DBC query (`api_keys` ⋈ `clients`).
3. Checks: key `ACTIVE`, not expired, client `ACTIVE`; service access checked after route match (§4.2).
4. `ClientPrincipal` in the reactive `SecurityContext`.
5. Negative cache (~30 s) for unknown hashes; per-IP failed-auth counter in Redis.

**Implemented in Phase 7** (`gateway-service/.../gateway/auth`). Differences from the design above:
- Missing header, repeated header and malformed value → `401` (`AUTH_MISSING`) without I/O. Unknown, revoked
  and expired → `401` (`AUTH_INVALID`) with an **identical** body; only the log line differs. Every `401`
  carries `WWW-Authenticate: ApiKey realm="api-gateway", header="X-API-Key"`. Suspended client → `403
  CLIENT_SUSPENDED`.
- A key already cached as usable (active key, active client, not expired) skips the throttle. Otherwise the
  address is checked against the Redis failure counter (`apigw:auth-fail:<ip>`, fixed window, Lua; default 20
  failures per minute → `429` with `Retry-After`). Each `AUTH_INVALID` increments it. Redis errors or a
  250 ms timeout skip the throttle (fail open). The address is the TCP peer; forwarded headers are ignored, unless
  the peer is a configured trusted proxy (§7.5, Phase 11).
- The principal is stored in an exchange attribute (`RequestContext`), not in a security-context repository.
- Lookup failure or timeout (`gateway.auth.lookup-timeout`, 2 s) → `503`; failed lookups are not cached.
  There is no `max-stale-on-db-failure`: an entry is served until its TTL and never after.
- Caches (`InvalidatableAsyncCache` on Caffeine `AsyncCache`): one in-flight load per key shared by
  concurrent requests (cancellation of one request does not cancel the shared load), TTL per entry
  (positive/negative), size bound. `CredentialCache`: key hash → credential. `AccessGrantCache`: client id →
  ids of granted **enabled** services (`client_service_access` ⋈ `backend_services WHERE enabled`).

### 7.3 Revocation and cache invalidation

| Layer | Mechanism | Latency |
|---|---|---|
| 1 Pub/sub | Admin publishes `API_KEY_REVOKED{keyId, hash, version}` **after commit** (`@TransactionalEventListener(AFTER_COMMIT)`) | ms |
| 2 Version poll | Admin `INCR apigw:config:version`; gateways poll every **P = 5 s**; a change clears key/client caches and reloads config | ≤ P |
| 3 Re-subscription | Lettuce pub/sub reconnect → full cache clear | on reconnect |
| 4 Cache TTL | Caffeine `expireAfterWrite` = **30 s**; reload from PostgreSQL; `max-stale-on-db-failure = 0` by default (auth fails with 503 rather than serving stale entries) | ≤ TTL |
| Race guard | Generation stamp: a load finishing under an older generation is discarded | — |
| Startup order | Subscribe first, then read the version baseline, then load configuration; ready only after all three | — |

**Maximum stale-key window** (from revocation commit t_r):

| Situation | Revoked key may still be accepted until |
|---|---|
| Event delivered | t_r + propagation (ms) |
| Event missed, Redis reachable | t_r + P (5 s) |
| Redis unreachable, PostgreSQL reachable | t_r + TTL (30 s) |
| Admin crashes between commit and publish | t_r + TTL (30 s) |
| Redis and PostgreSQL unreachable | fails closed after TTL; with `max-stale-on-db-failure = X`: t_r + TTL + X |

**Guaranteed bound with defaults: 30 s; typical missed-event bound: 5 s.**

**Status:** all layers are implemented. Admin side (Phase 5, `ConfigChangePublisher`): after commit,
`INCR apigw:config:version`, then `PUBLISH apigw:config-events` with a `ConfigChangeEvent` JSON message
(`type`, `version`, `clientId`, `serviceId`, `apiKeyId`, `apiKeyHash`, `occurredAt`). The types are
`ROUTES_CHANGED`, `API_KEY_REVOKED`, `CLIENT_CHANGED`, `RATE_LIMITS_CHANGED` and `ACCESS_CHANGED`. A Redis
failure after commit is logged and does not fail the request.

Gateway side (Phase 7, `ConfigChangeListener`, the only Redis subscriber):
- Events: `API_KEY_REVOKED` evicts the key by hash and id; `CLIENT_CHANGED` evicts the client's keys and
  grants; `ACCESS_CHANGED` evicts the client's grants (all grants if no client is named); `ROUTES_CHANGED`
  reloads routes and drops all grants; `RATE_LIMITS_CHANGED` is ignored until Phase 8.
- Version: an event whose version skips a number, a polled counter that moved without its event arriving
  within `missed-event-grace` (1 s), a counter that went backwards (Redis data loss), and a re-established
  subscription all clear every cache and reload routes. Polling starts once the subscription is active (or its
  first attempt failed), so no change can fall between subscribing and reading the baseline.
- Startup baseline (fix after Phase 10): the listener reads the version baseline synchronously in its
  `start()`, after the subscription's first attempt and **before** the initial rate-limit policy and route
  loads. It runs in lifecycle phase `DEFAULT_PHASE - 4096` (after the Redis connection factory, before the web
  server and the policy store; the route load follows the context refresh), and it receives the route scheduler
  and the policy store `@Lazy`, because Spring otherwise starts a lifecycle bean's dependencies, and so the
  policy store's initial load, before the bean itself. Since admin-service commits before it increments the
  counter, the initial loads contain every change up to the baseline, and every later change has a higher
  version, which the event or the poll applies. Readiness (`gatewayConfig`) also waits for this step. If Redis
  cannot be read at startup, startup continues after at most two `redis-timeout`s (readiness does not depend on
  Redis) and the first successful version read reloads all configuration once. Previously the first poll read
  the baseline asynchronously, after the initial loads, so a change committed in between counted as applied
  and was only picked up by the next periodic reload.
- Race guard: each cache has a generation counter; a load that overlaps an invalidation is removed when it
  completes, so an eviction cannot be undone by a value read before the change.
- An unexpected exception while applying an event is contained (logged, all caches cleared) so the
  subscription survives.
- Lettuce re-establishes a dropped pub/sub connection transparently; such a gap is covered by layer 2, not
  layer 3.

Tests: `ConfigChangeListenerTest` (every event and version case), `GatewayAuthenticationIT` (revocation,
suspension and grant changes through events; a lost event found by the poll; Redis paused: authentication
continues and a revocation applies within the TTL; stampede and concurrent revocation) and
`GatewayMultiInstanceIT` (a second gateway started from the packaged jar, without a subscription, applies
revocation, suspension and grant revocation through the version poll; the failed-attempt throttle is shared).

### 7.4 Administrative authentication (implemented in Phase 4)

Implemented and tested in admin-service (packages `auth`, `security`, `adminuser`).

**Endpoints and access rules**
- `POST /api/v1/auth/login` is public. It returns `{accessToken, tokenType: "Bearer", expiresIn}` with
  `Cache-Control: no-store`.
- `GET /api/v1/auth/me` needs any valid token and returns the identity taken from the token.
- Actuator is served only on the management port since Phase 10 (§4.7). On the API port `/actuator/**` needs a
  JWT like any other path and then answers `404`.
- Spring Security 7.2's resource-server support also serves the RFC 9728 document at
  `/.well-known/oauth-protected-resource`. It is public and non-sensitive, and kept as the framework default.
- The OpenAPI document and Swagger UI need a token unless `admin.api-docs.public-access`
  (`ADMIN_API_DOCS_PUBLIC`) is set to `true` for local development.
- Stateless (no HTTP session).
- CSRF is disabled deliberately: browsers never attach bearer tokens automatically.
- HTTP Basic, form login and logout are disabled.

**Tokens**
- HS256 JWTs lasting 15 minutes, encoded and validated with Spring Security's Nimbus support.
- Claims: `iss`, `aud`, `sub` (admin id), `username`, `roles`, `iat`, `nbf`, `exp`, `jti`; header `typ: JWT`.
- The decoder accepts HS256 only. It checks expiry and not-before with a 30 s skew, `typ`, issuer, audience,
  and that `sub`, `username` and `roles` are present.
- The key is the Base64-decoded `ADMIN_JWT_SECRET`, at least 32 bytes. Startup fails on a missing, non-Base64
  or short secret, and the secret is never logged.

**Roles**
- The `roles` claim becomes `ROLE_ADMIN` / `ROLE_VIEWER`, and `@EnableMethodSecurity` is active.
- The management API enforces them (Phase 5, §7.6).

**Passwords**
- BCrypt, strength 12 by default.
- The UTF-8 byte length is checked (at most 72) before BCrypt, so a password is never silently truncated.
- Disabled accounts are checked *after* the password, so their responses look the same as other failures.

**Login pipeline**

| Step | Mechanism | Rejection |
|---|---|---|
| 1 | Body limit: 2 KB. A declared `Content-Length` is refused before reading; chunked bodies are counted while being read. First filter of the security chain. | `413` |
| 2 | Bean Validation of the JSON body | `400` |
| 3 | Per-IP throttle: Redis fixed window, 20 requests per minute, key `apigw:adminlogin-ip:{bucket}` | `429` + `Retry-After` |
| 4 | BCrypt concurrency limit: fair semaphore with one slot per CPU core (configurable) and a 200 ms wait. Released in every outcome. | `503` + `Retry-After` |
| 5 | Attempt reservation: Lua script on `apigw:adminlogin:{username}`, run *before* the password check | `429` + `Retry-After` when locked |
| 6 | Password check (Spring Security `DaoAuthenticationProvider`) | `401` below the threshold |
| 7 | Success: delete the counter, record the login, issue the token. Failed last attempt: write the lockout record to `admin_users`. | — / `429` |

**Why the attempt is reserved before BCrypt**
- A check-then-count design lets concurrent requests all pass the "is it locked?" check before any of them is
  counted, so the number of password guesses is unbounded.
- The reservation script runs atomically in Redis:
  - it reads the count and grants nothing once 5 is reached;
  - otherwise it increments the count, sets the 15-minute window on the first attempt, and switches to the
    15-minute lockout when the 5th attempt is reserved.
- Refused requests change nothing and do not extend the lock.
- So at most 5 password checks run per username per counter lifetime. The integration test with 20
  coordinated concurrent requests shows exactly 5 BCrypt checks, 4 × `401` and 16 × `429`.
- A correct password on the 5th reserved attempt still succeeds. The counter is deleted, and no lockout record
  is written.
- The lockout record is written under a row lock (`SELECT … FOR UPDATE`). It is skipped if a successful login
  was recorded after the failed attempt started.

**Request-body limit and path matching**
- The filter uses the same `PathPatternRequestMatcher` as the public login rule. It therefore matches the
  *decoded* path, so percent-encoded spellings (`/api/v1/auth/%6Cogin`, `/api/v1/%61uth/login`, …) are limited
  as well.
- A first version compared the raw request URI and could be bypassed that way.
- The fix is verified through real embedded-Tomcat HTTP requests:
  - 8 spellings of the path, each with a declared and a chunked body;
  - an oversized non-JSON body gets `413`, which shows it was refused before Jackson parsed it;
  - look-alike paths never reach the login service.

**Client IP for throttling**
- Only `HttpServletRequest.getRemoteAddr()` is used. Forwarded headers are never trusted.
- The address is parsed as an IP literal without any DNS lookup, and IPv4-mapped IPv6 is folded to IPv4.
- IPv6 addresses are grouped by /64.
- The key only ever contains `[0-9a-f.:/v]` or `invalid`.
- The IP prefix (`apigw:adminlogin-ip:`) differs from the username prefix (`apigw:adminlogin:`), so no username
  can address an IP counter.

**Failure behaviour**
- Redis or database errors give `503`: login fails closed. Redis commands time out after 2 s.
- Unknown usernames, wrong passwords and disabled accounts get one identical `401`.
- Unknown usernames are counted and locked too.
- All errors are RFC 9457 Problem Details.

**Logging**
- Passwords, tokens and secrets are never logged.
- Usernames are logged as `user#<12 hex>`: HMAC-SHA256 with a key derived from the JWT secret. Rotating the
  secret changes the identifiers.

**Bootstrap administrator**
- When `admin_users` is empty, an `ADMIN` is created from `BOOTSTRAP_ADMIN_USERNAME` /
  `BOOTSTRAP_ADMIN_PASSWORD`, read only from the operating-system environment.
- Missing or invalid values stop startup with a message that never contains them.
- A unique-constraint race between instances results in exactly one administrator.
- While administrators exist, the variables are ignored, with a warning if they are still set.

### 7.5 Security controls

| Control | Where | Status |
|---|---|---|
| Admin login, JWT validation, lockout, login throttling (§7.4) | admin-service | Implemented (Phase 4) |
| RBAC (`ADMIN` write, `VIEWER` read, `@PreAuthorize`) | admin-service | Implemented (Phase 5): URL rules and `@PreAuthorize` on every management endpoint (§7.6) |
| Client → service access grants | gateway | Implemented (Phase 7): grant and enabled service required, `403` otherwise |
| Strip `X-API-Key` and spoofed `X-Client-Id` before forwarding | gateway | Implemented (Phase 6); trusted `X-Client-Id` set from the authenticated client (Phase 7) |
| Gateway client authentication | gateway | Implemented (Phase 7): API key, HMAC lookup, cache, revocation propagation |
| Generic 401 messages | gateway / admin-service | Implemented: admin login (Phase 4), gateway identical body for missing, unknown, revoked and expired keys (Phase 7) |
| Failed-attempt throttling | gateway / admin-service | Implemented: admin login per IP (Phase 4), gateway per TCP peer address, shared in Redis (Phase 7) |
| Bean Validation on admin DTOs; parameterised queries only | both | Implemented (login request in Phase 4, management DTOs in Phase 5); parameterised queries throughout |
| SSRF policy (§8) | both | admin-service write-time check: implemented (Phase 5); gateway route-load and connect-time checks, no redirects: implemented (Phase 6) |
| API key generation, HMAC storage, one-time display, revocation (§7.1) | admin-service | Implemented (Phase 5) |
| Trusted-proxy client IP resolution (`ClientAddressResolver`, `GATEWAY_TRUSTED_PROXIES`) | gateway | Implemented (Phase 11). Default: no trusted proxy, the TCP peer is the client and `X-Forwarded-For` is ignored. Only a peer inside an explicitly configured CIDR block is believed; its `X-Forwarded-For` is walked right to left (at most 32 entries, strict IP literals, no DNS), skipping trusted proxies, and the first other address is the client; a non-literal entry or a missing header stops at the last trusted hop. `0.0.0.0/0`/`::/0` and invalid blocks fail startup. Used for the failed-attempt throttle and `request_logs.client_ip`; `Forwarded` is never read; `server.forward-headers-strategy=none`. admin-service deliberately trusts no forwarded headers |
| Only the liveness/readiness probes public on the actuator, status only | both | Implemented (Phase 10; before: `/health` public, Phase 4 and 6) |
| Actuator on a separate management port, token for metrics and details | both | Implemented (Phase 10, §4.7) |
| Least-privilege DB users (gateway: `SELECT` config, `INSERT` request_logs) | PostgreSQL | Implemented in the Compose deployment (Phase 11): `apigw_admin` owns the schema and runs Flyway; `apigw_gateway` has `SELECT` on the five configuration tables, `INSERT` and `SELECT (log_id)` on `request_logs`, nothing else ([deployment.md §6](deployment.md#6-postgresql)) |
| Secrets never in the repository or images; non-root containers | deployment | Implemented (Phase 11): Compose secret files outside the repository and OneDrive, read through Spring Boot's config tree; every container non-root with a read-only root file system and no capabilities ([deployment.md §5](deployment.md#5-secrets)) |
| Never log keys, passwords, JWTs | both | admin-service: implemented and tested; gateway: request lines contain no headers, query strings or bodies (Phase 6); API keys, hashes and the pepper never logged, checked by `GatewayAuthenticationIT` (Phase 7) |

### 7.6 Admin management API (implemented in Phase 5)

Implemented and tested in admin-service. Package-by-feature: each of `client`, `apikey`, `backendservice`,
`access` and `ratelimit` holds its controller, service, request/response DTOs, entity and repository.

**Endpoints** (prefix `/api/v1`)

| Resource | Operations |
|---|---|
| `/clients` | create, list (filter `status`, paginated), get, replace (`PUT` with `version`), `POST …/suspend`, `POST …/activate`, delete |
| `/clients/{clientId}/api-keys` | issue (`201`, key in body once, `Cache-Control: no-store`), list, get, `POST …/{keyId}/revoke` |
| `/backend-services` | create, list (paginated), get, replace (`PUT` with `version`; `routeId` is fixed), delete |
| `/clients/{clientId}/access` | grant `{serviceId}`, list, get, revoke (`DELETE …/{serviceId}`); `GET /backend-services/{serviceId}/access` lists a service's clients |
| `/rate-limits` | create (scope `clientId` and/or `serviceId`), list (filters `clientId`, `serviceId`, paginated), get, replace (`PUT` with `version`; scope is fixed), delete |

**Authorization (defence in depth)**
1. Security filter chain: `GET` on `/api/v1/clients/**`, `/api/v1/backend-services/**`,
   `/api/v1/rate-limits/**` needs `ADMIN` or `VIEWER`; every other method there needs `ADMIN`.
2. Every controller has `@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")`, and every write handler
   `@PreAuthorize("hasRole('ADMIN')")`. A unit test fails if a write handler lacks it.
3. Ownership: API keys are always looked up by `(keyId, clientId)`, so another client's key is `404`.
4. A token with an empty or unknown `roles` value is `403`; a token without the claim is `401` (§7.4).

**Transactions and consistency**
- Each service method is one `@Transactional` unit. Writes are flushed inside it, so constraint violations are
  translated (§9) before commit.
- Uniqueness is decided by database constraints, not by check-then-insert, so concurrent duplicates cannot
  both succeed. Existence checks are used only for clearer messages.
- `PUT` requires the `version` last read (409 if stale), and `@Version` catches concurrent writers between read
  and flush (409).
- Events are raised inside the transaction and published only `AFTER_COMMIT` (§7.3); a rolled-back change is
  never announced.

**Errors** (RFC 9457, `@RestControllerAdvice` limited to `@ManagementApi` controllers so the login error
behaviour from Phase 4 is unchanged)

| Situation | Status |
|---|---|
| Bean Validation, malformed JSON, bad path/query value, unsafe target URL, missing rate-limit scope | 400, with `errors: [{field, message}]` |
| Unknown resource in the URL | 404 |
| Duplicate, stale `version`, concurrent update, key already revoked | 409 |
| Body references a missing client or service | 422 |
| Database unavailable | 503 |

Messages are fixed text; submitted values (including rejected URLs and malformed ids) and database error text
are never echoed.

**Other details**
- Pagination: `page` ≥ 0, `size` 1–100 (default 20), fixed sort orders (clients by name, services by path
  prefix, policies newest first; id as tie-breaker). Response: `{content, page, size, totalElements, totalPages}`.
- `Location` headers are relative paths, so they never depend on the request's `Host` header.
- OpenAPI: springdoc serves `/v3/api-docs` and Swagger UI for `/api/v1/**`, with a `bearer-jwt` HTTP security
  scheme.

---

## 8. SSRF protection

### 8.1 Policy (`UrlSafetyPolicy`, in `gateway-common`)
Deny by default, allow explicitly, with an absolute blocklist that always wins (Compose backends live on
private addresses, so "block all private IPs" alone would block the project's own backends).

1. **Syntax:** scheme `https` (or `http` only if `apigw.ssrf.allow-http=true`); no userinfo, query or
   fragment; port in an allowed set; host lowercased, trailing dot removed; numeric hosts must be strict
   dotted-quad IPv4 or bracketed IPv6 (rejects `2130706433`, `0177.0.0.1`, `0x7f.1`, `127.1`).
2. **Resolve all A/AAAA records** via an injectable `HostResolver`; reject if **any** address is blocked.
3. **Absolute blocklist:** loopback `127.0.0.0/8`, `::1`; unspecified `0.0.0.0/8`, `::`; link-local
   `169.254.0.0/16`, `fe80::/10`; metadata `169.254.169.254`, `fd00:ec2::254`, `100.100.100.200`,
   `metadata.google.internal`; multicast/broadcast `224.0.0.0/4`, `ff00::/8`, `255.255.255.255`;
   reserved `240.0.0.0/4`.
4. **Default-deny (allowed only via `apigw.ssrf.allowed-cidrs`):** `10/8`, `172.16/12`, `192.168/16`,
   `100.64/10`, `198.18/15`, IPv6 ULA `fc00::/7` (Java's `isSiteLocalAddress()` does not cover ULA — a custom
   `CidrBlock` matcher is used).
5. **Embedded IPv4** (`::ffff:a.b.c.d`, `64:ff9b::/96`, `2002::/16`) is unwrapped and re-checked.

The Compose deployment (Phase 11) allows only demo-backend's fixed address and port
(`APIGW_SSRF_ALLOWED_CIDRS=172.30.20.10/32`, `APIGW_SSRF_ALLOWED_PORTS=8090`, plain HTTP inside the internal
`backend` network); Redis and PostgreSQL are on the `data` network and are refused as targets (E2E-tested).

**Implemented in Phase 5** (`gateway-common/.../common/ssrf`): `UrlSafetyPolicy`, `CidrBlock`, `IpLiterals`,
`HostResolver`, `SsrfSettings` and `UnsafeUrlException` with a fixed reason per rejection. Implementation notes:
- The target URL must have no path (empty or `/`): the gateway appends the request path, so a base path would
  be ambiguous with `strip-prefix`.
- Host names `localhost`, `*.localhost` and `metadata.google.internal` are refused before resolution.
- IPv6 literals with a zone id (`%eth0`) are refused; IP literals are parsed without DNS.
- IPv4-compatible IPv6 (`::a.b.c.d`) is unwrapped as well as mapped, 6to4 and NAT64 forms.
- An allowlisted CIDR cannot cover an absolute-blocklist address, and IPv4-mapped IPv6 CIDRs are refused at
  startup (write the IPv4 form instead).
- In admin-service the check (including DNS resolution) runs before the database transaction is opened, so a
  slow DNS answer never holds a pooled connection. Resolution uses the operating-system resolver and its
  timeouts; there is no separate application-level DNS timeout.
- Settings: `apigw.ssrf.allow-http` (`APIGW_SSRF_ALLOW_HTTP`, default `false`), `apigw.ssrf.allowed-ports`
  (default 80, 443, 8080, 8443), `apigw.ssrf.allowed-cidrs` (default empty). Invalid values stop startup.

**Added in Phase 6:**
- Public checks for the gateway: `checkSyntax(url)` (everything decidable without DNS, including IP-literal
  addresses and blocked names), `checkHostName(host)` and `checkAddress(address)`. `check(url)` is now
  `checkSyntax` followed by resolution and `checkAddress`; its behaviour is unchanged.
- `apigw.ssrf.allow-loopback` (`APIGW_SSRF_ALLOW_LOOPBACK`, default `false`, both services): a
  **development and test only** opt-in that allows `127.0.0.0/8`, `::1`, `localhost` and `*.localhost`. Every
  other blocklist entry (unspecified, link-local, metadata, multicast, reserved) stays blocked. A warning is
  logged at startup when it is on. The gateway integration tests use it, because their stub backends listen on
  loopback.
- Both services read the same `apigw.ssrf.*` keys and environment variables, so they apply the same policy.

### 8.2 Enforcement points

| Point | Protects against | Status |
|---|---|---|
| Admin create/update of a backend service | Mistakes and obvious attacks (immediate 400 on `targetUri`; the URL is re-checked on every update, even if unchanged) | Implemented (Phase 5) |
| Gateway route load/refresh | Rows inserted directly into the database; policy changes | Implemented (Phase 6): `checkSyntax`, no DNS; a refused row is not routed (404) |
| **Gateway connection time** (custom resolver wrapper on the Reactor Netty `HttpClient`) | **DNS rebinding** — the validated address is the one connected to (no second lookup); blocked → 502 `SSRF_BLOCKED` | Implemented (Phase 6) |

Implementation of the connection-time check (`gateway-service/.../gateway/ssrf`):
- `ValidatingAddressResolverGroup` wraps Reactor Netty's non-blocking DNS resolver group
  (`NameResolverProvider`), so no event-loop thread blocks. It is installed with an `HttpClientCustomizer` that
  also sets `followRedirect(false)`.
- `isResolved` always answers `false`, so IP literals and pre-resolved addresses are validated too. The host
  name is checked first (`checkHostName`), then every resolved address (`checkAddress`). If any address is
  refused, the connection fails with `BlockedDestinationException` (message: the reason only), which the error
  boundary maps to `502 SSRF_BLOCKED`. The host and reason are logged server-side. Only the validated
  addresses are handed to the connector.
- The check runs for every new connection; pooled keep-alive connections reuse their validated address.
  Refusals are not counted by the circuit breaker and not retried.

Redirects are never followed: a backend `3xx` is returned to the client unchanged (tested with redirects to
another backend and to the metadata address). Path traversal (`%2e%2e`, encoded slashes) is rejected with `400`
by Spring Security's request firewall before routing (tested).

### 8.3 Tests
Parameterised table of ~50 URLs (including obfuscated and IPv6-embedded forms); fake resolver returning a
public then a loopback address; end-to-end rebinding test expecting 502 `SSRF_BLOCKED`.

**Status:** implemented for the policy and the admin write path: `UrlSafetyPolicyTest` (70 cases, fake DNS
including a host that resolves to both a public and a loopback address), `CidrBlockTest` (25),
`BackendServiceManagementServiceTest` and `ManagementApiIT` (real HTTP refusals on create and update).

Phase 6 adds:
- `UrlSafetyPolicyTest`: 38 more cases for the syntax-only, host-name and address checks and the loopback opt-in.
- `ValidatingAddressResolverGroupTest` (14): scripted DNS with metadata, mixed, rebinding and IPv6-embedded
  answers, IP literals, pre-resolved addresses and DNS failures.
- `GatewayRoutingIT`: real HTTP through the gateway. Refused targets are not loaded; a name resolving to the
  metadata address gives `502`; a mixed answer gives `502` without contacting the backend; **DNS rebinding** (the
  first connection succeeds, the backend closes it, the next resolution returns `169.254.169.254`) gives `502`;
  SSRF refusals do not open the circuit; redirects are not followed.

---

## 9. Database design (PostgreSQL 18)

Conventions: UUID primary keys (`gen_random_uuid()`), except `request_logs` (`BIGINT GENERATED ALWAYS AS
IDENTITY`); `TIMESTAMPTZ` (UTC); status columns as `VARCHAR` + `CHECK`; `version` column for optimistic
locking; soft disable (`SUSPENDED`, `REVOKED`) instead of hard deletes. Schema is in 3NF and owned by Flyway.

### 9.1 Tables

**admin_users** — `id UUID PK`; `username VARCHAR(50) UNIQUE`, stored lower-case (enforced by `CHECK ~ '^[a-z0-9._-]{3,50}$'`); `password_hash VARCHAR(100)`
(BCrypt); `role VARCHAR(20) CHECK IN ('ADMIN','VIEWER')`; `enabled BOOLEAN`; `failed_login_attempts INT ≥ 0`;
`locked_until`, `last_login_at`, `created_at`, `updated_at TIMESTAMPTZ`.

**clients** — `id UUID PK`; `name VARCHAR(100)` unique on `lower(name)`; `description VARCHAR(500)`; `contact_email VARCHAR(254)`;
`status CHECK IN ('ACTIVE','SUSPENDED')`; `created_by UUID FK → admin_users ON DELETE SET NULL`; `version`;
timestamps.

**api_keys** — `id UUID PK`; `client_id UUID FK → clients ON DELETE CASCADE` (indexed); `name VARCHAR(100)`;
`key_prefix VARCHAR(12)`; `key_hash VARCHAR(64) UNIQUE CHECK ~ '^[0-9a-f]{64}$'`; `status CHECK IN ('ACTIVE','REVOKED')`; `expires_at`;
`last_used_at` (throttled updates); `revoked_at` with `CHECK ((status='REVOKED') = (revoked_at IS NOT NULL))`;
`created_at`.

**backend_services** — `id UUID PK`; `name UNIQUE`; `route_id VARCHAR(64) UNIQUE CHECK ~ '^[a-z0-9-]+$'`;
`path_prefix VARCHAR(200) UNIQUE`; `target_uri VARCHAR(500)` (SSRF-validated); `strip_prefix SMALLINT 0–10`;
`connect_timeout_ms 100–30000`; `response_timeout_ms 100–120000`; `retry_enabled`;
`rate_limit_fail_mode CHECK IN ('OPEN','CLOSED')`; `enabled`; `version`; timestamps.

**client_service_access** — PK `(client_id, service_id)`; FKs to `clients` and `backend_services`
(`ON DELETE CASCADE`); `granted_at`; `granted_by FK → admin_users ON DELETE SET NULL`; index on `service_id`.

**rate_limit_configs** — `id UUID PK`; `client_id` (NULL = all clients) and `service_id` (NULL = all services)
FKs `ON DELETE CASCADE`; `burst_capacity INT CHECK 1–100000`; `replenish_tokens INT CHECK 1–100000`;
`replenish_period_seconds INT CHECK 1–3600`; `enabled`; `version`; timestamps;
**`UNIQUE NULLS NOT DISTINCT (client_id, service_id)`**;
`CHECK (client_id IS NOT NULL OR service_id IS NOT NULL)` (the global default lives in configuration).

**request_logs** — `id BIGINT IDENTITY PK`; `request_id UUID`; `client_id`, `api_key_id`, `service_id UUID NULL`;
`route_id VARCHAR(64) NULL`; `method VARCHAR(10)`; `path VARCHAR(2048)`; `status_code SMALLINT`;
`outcome VARCHAR(32) CHECK IN (…outcomes…)`; `latency_ms INT`; `rate_limit_degraded BOOLEAN`;
`client_ip INET`; `gateway_instance VARCHAR(64)`; `created_at TIMESTAMPTZ`; (V8) `log_id UUID NOT NULL UNIQUE`
(UUIDv7 set by the gateway; the idempotency key of retried batches, §4.4).
Indexes: `(client_id, created_at DESC)`, `(service_id, created_at DESC)`, `(outcome, created_at)`,
**BRIN `(created_at)`**, and (V8) the unique index on `log_id` and `(created_at DESC, id DESC)`. **No foreign keys by design** — logs are historical facts that must survive deletion
of clients/services, FK checks slow the highest-volume insert path, and FKs complicate partitioning.

**admin_audit_logs** (optional) — `id`, `admin_user_id`, `action`, `entity_type`, `entity_id`,
`details JSONB`, `created_at`.

### 9.2 ER diagram

```mermaid
erDiagram
    ADMIN_USERS ||--o{ CLIENTS : "creates"
    CLIENTS ||--o{ API_KEYS : "owns"
    CLIENTS ||--o{ CLIENT_SERVICE_ACCESS : "is granted"
    BACKEND_SERVICES ||--o{ CLIENT_SERVICE_ACCESS : "grants"
    CLIENTS |o--o{ RATE_LIMIT_CONFIGS : "limited by"
    BACKEND_SERVICES |o--o{ RATE_LIMIT_CONFIGS : "limited by"
    CLIENTS ||..o{ REQUEST_LOGS : "logical ref"
    BACKEND_SERVICES ||..o{ REQUEST_LOGS : "logical ref"

    ADMIN_USERS {
        uuid id PK
        varchar username UK
        varchar password_hash
        varchar role
        boolean enabled
        int failed_login_attempts
        timestamptz locked_until
    }
    CLIENTS {
        uuid id PK
        varchar name UK
        varchar status
        uuid created_by FK
        bigint version
    }
    API_KEYS {
        uuid id PK
        uuid client_id FK
        varchar key_prefix
        varchar key_hash UK
        varchar status
        timestamptz expires_at
        timestamptz revoked_at
    }
    BACKEND_SERVICES {
        uuid id PK
        varchar route_id UK
        varchar path_prefix UK
        varchar target_uri
        int response_timeout_ms
        varchar rate_limit_fail_mode
        boolean enabled
    }
    CLIENT_SERVICE_ACCESS {
        uuid client_id PK
        uuid service_id PK
        timestamptz granted_at
    }
    RATE_LIMIT_CONFIGS {
        uuid id PK
        uuid client_id FK
        uuid service_id FK
        int burst_capacity
        int replenish_tokens
        int replenish_period_seconds
    }
    REQUEST_LOGS {
        bigint id PK
        uuid request_id
        uuid client_id
        uuid service_id
        varchar route_id
        smallint status_code
        varchar outcome
        int latency_ms
        boolean rate_limit_degraded
        timestamptz created_at
    }
```

---

## 10. Redis design (Redis 8.10)

| Key / channel | Type | Purpose | TTL |
|---|---|---|---|
| `apigw:rl:p:{policyId}:{clientId}`, `apigw:rl:d:{serviceId}:{clientId}` | Hash `{t, ts}` (milli-tokens, ms) | Token bucket for a stored policy / the default policy (implemented, Phase 8; §5.2) | full refill time + 1 s, renewed on every call |
| `apigw:authfail:{ip}` | Counter | Per-IP failed API key attempts | 60 s |
| `apigw:adminlogin:{username}` | Counter | Admin login attempt reservation and lockout (implemented, Phase 4) | 15 min failure window from the first attempt; 15 min lockout from the 5th |
| `apigw:adminlogin-ip:{bucket}` | Counter | Per-client-IP admin login throttle, fixed window (implemented, Phase 4) | 60 s |
| `apigw:keyused:{keyId}` | String (`SET NX EX`) | Throttles `last_used_at` updates | 300 s |
| `apigw:config:version` | Counter | Config version for missed-event detection (incremented by admin-service after each committed change: implemented, Phase 5) | none |
| `apigw:config-events` | Pub/sub channel | `ROUTES_CHANGED`, `API_KEY_REVOKED`, `CLIENT_CHANGED`, `RATE_LIMITS_CHANGED`, `ACCESS_CHANGED` (published by admin-service: implemented, Phase 5; consumed by gateways: implemented, Phases 6–8) | — |

- Counters with expiry use a small Lua script so `INCR` and `EXPIRE` are atomic.
- Scripts are O(1), touch only `KEYS[]`, and are invoked via `EVALSHA` (with `NOSCRIPT` fallback).
- Every bucket key has a TTL; an expired bucket behaves exactly like a full one, so expiry is the only cleanup
  needed. A bucket is a small hash (≈100 bytes); memory grows with the number of active (client, policy)
  pairs. For extreme policies the full refill time, and so the TTL, can be very long (100 000 tokens at 1 per
  hour ≈ 11 years); buckets of deleted policies are then kept until they expire. The Compose deployment
  (Phase 11) runs Redis with `maxmemory 256mb` and `maxmemory-policy noeviction` (not `volatile-ttl`, which was
  the earlier plan): no bucket, throttle counter or configuration version is ever evicted silently; when memory
  is full, writes fail and the per-service fail mode applies. Persistence: AOF with `appendfsync everysec`.
  Access: a hashed-password ACL allowing only the applications' commands on `apigw:*` keys
  ([deployment.md §7](deployment.md#7-redis)).
- Production HA: Sentinel or managed Redis; asynchronous replication means a failover may reset buckets.

---

## 11. Multi-instance deployment

Implemented in Phase 11 ([`deploy/compose.yml`](../deploy/compose.yml)); the operating guide is
[deployment.md](deployment.md).

- **Two named gateway services**, `gateway-1` and `gateway-2`, from one YAML anchor with their own
  `GATEWAY_INSTANCE_ID`. Each has a **fixed edge address** (172.30.10.11 and .12). Open-source Nginx resolves
  upstream names only at startup, so fixed addresses keep it working while a gateway is down.
- **Nginx** (172.30.10.10, edge network only) is the only entry point for gateway API traffic, published on
  `127.0.0.1:8080`. The admin API is published separately on `127.0.0.1:8081`, and Nginx does not proxy it.
  Nginx:
  - round-robin over both gateways, with passive health checks (`max_fails=2 fail_timeout=10s`) and keep-alive;
  - `proxy_next_upstream error timeout` with a 1 s connect timeout: only connection failures or timeouts are
    retried on the other gateway, never a gateway's own answer, and never a sent non-idempotent request;
  - `X-Forwarded-For` is **replaced** by the peer address, and `Forwarded` and the other `X-Forwarded-*` headers
    are cleared. The gateways trust `X-Forwarded-For` only from 172.30.10.10/32 (`GATEWAY_TRUSTED_PROXIES`, §7.5).
  - The access log records `$upstream_addr`; instance ids are not exposed to clients.
- **Networks:**
  - `edge` (bridge): Nginx, gateways, admin-service;
  - `backend` (internal): gateways and demo-backend, the only SSRF-allowlisted target;
  - `data` (internal): gateways, admin-service, PostgreSQL, Redis.

  admin-service is not on `backend`. The API servers listen only on their edge address (`SERVER_ADDRESS`) and the
  management servers only on loopback, so attachment to a network does not by itself expose a port on it.
  **Network reachability is not authorisation.** Nginx and admin-service share `edge`, so Nginx, and any other
  container on `edge`, can open a connection to the admin API port 8081. What protects that API is admin-service's
  own authentication: an admin JWT, with roles. Nginx's configuration has no route to it; requests for admin
  paths sent through Nginx reach a gateway, which answers `404 ROUTE_NOT_FOUND`.
- **Start order:** healthchecks with `depends_on` conditions. PostgreSQL and Redis come first, then admin-service
  (Flyway), then the one-shot `db-grants` job, then the gateways, and Nginx last. A gateway is healthy only when
  its readiness group is `UP` (initial routes and policies loaded, §4.7).
- **Shared state:** both gateways use the same Redis (token buckets, throttle counters, configuration events and
  version) and the same PostgreSQL. A limit is therefore exact across instances.
- **E2E proof (`-Pe2e`, module `e2e-tests`):** the tests start the real `compose.yml` through the `docker compose`
  CLI as a separate project (`apigw-e2e`) and test it over real HTTP through Nginx.
  - **Rate limit:** a 5-token policy lets exactly 5 of 15 requests through; both instances served allowed and
    limited requests.
  - **Failover:** with `gateway-1` stopped, every request (GET and POST) succeeds through `gateway-2`; after a
    restart, traffic is spread over both again.
  - The other areas covered are listed in [deployment.md §9](deployment.md#9-end-to-end-tests).
- **Not built:** a deployed Prometheus server is not part of the stack. Load tests followed in Phase 12 ([performance.md](performance.md)).

---

## 12. Scalability and single points of failure
- Stateless gateways scale horizontally; admin-service is stateless (JWT) as well.
- Hot path: memory lookups + one `EVALSHA` + backend call + asynchronous log write.
- Redis limits: single-node throughput ceiling (shard with Redis Cluster; single-key scripts), network round
  trip, hot keys; mitigated by HA and fail-open.
- Database: off the hot path; batched log writes; future monthly partitioning and read replicas.

| Component | SPOF? | Mitigation |
|---|---|---|
| Nginx | Yes in the Compose deployment | Multiple instances / managed LB |
| Gateway | No | N instances |
| Redis | Yes in the Compose deployment (AOF persistence, no HA) | Sentinel/Cluster; fail-open |
| PostgreSQL | Only for admin writes and cache misses | Replica + failover; cached config keeps serving |
| Admin service | No (not on hot path) | — |

---

## 13. Modules and package structure

| Module | Purpose | Depends on |
|---|---|---|
| `gateway-common` | Plain Java: API key generation/hashing, `UrlSafetyPolicy`, event contracts | — |
| `gateway-service` | Data plane | gateway-common, Redis, PostgreSQL (read-mostly) |
| `admin-service` | Control plane | gateway-common, PostgreSQL, Redis |
| `demo-backend` | Sample backend (`/orders`, `/slow`, `/fail`) | — |

Base package `com.richasingh.apigateway`, organised **by feature**:

- `gateway`: `config`, `filter`, `security`, `clientcontext`, `routing`, `ratelimit`, `logging`, `event`,
  `error`, `ssrf` (connection-time resolver); Lua scripts in `src/main/resources/scripts/`.
- `admin`: `config`, `security`, `auth`, `adminuser`, `client`, `apikey`, `backendservice`, `access`,
  `ratelimit`, `requestlog`, `event`, `shared`; Flyway migrations in `src/main/resources/db/migration/`; admin
  login Lua scripts in `src/main/resources/scripts/` (implemented in Phase 4, together with `auth`, `security`
  and `adminuser`). Phase 5 added the management controllers, services and DTOs to `client`, `apikey`,
  `backendservice`, `access` and `ratelimit`, plus `event`, `config` (OpenAPI) and `shared/web` (error
  handler, pagination).
- `gateway-common` (Phase 5): `apikey` (generator, HMAC hasher), `ssrf` (`UrlSafetyPolicy`), `event`
  (`ConfigChangeEvent` contract), alongside the existing `model`.
- Deployment files in `deploy/` (Phase 11: `compose.yml`, `.env.example`, `generate-secrets.ps1`, `nginx/`,
  `postgres/`, `redis/`); one `Dockerfile` per service module; end-to-end tests in `e2e-tests/` (profile `e2e`).
  No Prometheus configuration is deployed. Load tests in `load-tests/` (Phase 12): k6 scenarios, the runner
  `run-load-test.ps1` and the overlay `deploy/compose.loadtest.yml`.

---

## 14. Testing strategy

| Level | Tools | Focus |
|---|---|---|
| Unit | JUnit Jupiter 6, Mockito, `StepVerifier` | Policy resolution, key handling, error mapping, SSRF parsing |
| Integration | `@SpringBootTest`, Testcontainers (PostgreSQL 18, Redis 8.10) | Constraints, Lua, migrations, event propagation |
| API | `WebTestClient`, `MockMvc` | Status codes, headers, roles, logging contract |
| Concurrency | Latches, virtual threads, 2 Redis clients, 2 app contexts | §5.7 |
| Failure | Container pause/stop, stub backend, fake resolver | §6, §7.3, §8.3 |
| End-to-end | `e2e-tests` (`*E2E`, `-Pe2e`): JUnit against the real Docker Compose deployment, HTTP through Nginx, `docker exec`, SQL, `redis-cli` | Deployment health and hardening, routing, authentication, distributed rate limiting, throttling, request logs, network and privilege isolation, failures, failover (Phase 11) |
| Performance | k6 against an isolated Compose project (`load-tests/`, Phase 12) | Throughput, latency percentiles, errors, resource use; baseline, sustained, spike and stress scenarios ([performance.md](performance.md)) |

Unit tests run with Surefire (`*Test`); container-based tests are `*IT` and run with Failsafe (`mvnw verify`);
end-to-end tests are `*E2E` and run with Failsafe only in the `e2e` profile (`mvnw -Pe2e verify`).
Results are reported only as actually measured.

---

## 15. Development roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Architecture (this document) | ✅ Complete |
| 2 | Maven multi-module scaffold, wrapper, BOMs, entry points, smoke tests, docs | ✅ Complete |
| 3 | Flyway schema, JPA entities, repository tests (constraints proven) | ✅ Complete |
| 4 | Admin authentication (BCrypt, JWT, roles, lockout, bootstrap admin), plus login throttling, BCrypt concurrency limit and body limit added during the Phase 4 security review | ✅ Complete |
| 5 | Admin management APIs, key generation/revocation, SSRF validation at write time, after-commit events, OpenAPI | ✅ Complete |
| 6 | Gateway routing & resilience, demo backend endpoints, **logging boundary + error boundary**, connection-time SSRF resolver, no redirects | ✅ Complete (request-log persistence remains Phase 9) |
| 7 | Gateway authentication, service access filter, caches, four-layer revocation + multi-instance tests | ✅ Complete |
| 8 | Fixed-point Lua token bucket, policy resolution, headers, fail-open/closed, tests T1–T6, T8, T9 (§5.7) | ✅ Complete |
| 9 | Request log persistence (bounded buffer, batched idempotent writer, drop counters) and analytics API | ✅ Complete (plus the bulkhead fix with migration V9, §3) |
| 10 | Observability (metrics, health groups, management port, Prometheus) | ✅ Complete and closed 2026-12-22 (§4.7; plus the JWT tampering test correction, the transport-failure classification fix §3.4 and the startup-baseline fix §7.3; final build: 776 unit + 265 integration tests, all passing) |
| 11 | Trusted-proxy client address, Docker images, Compose with 2 gateways + Nginx + 3 networks, least-privilege roles, Redis ACL/persistence, secrets, `-Pe2e` tests | ✅ Complete and closed 2026-12-22 (§11; final build: 830 unit + 268 integration + 34 E2E = 1,132 tests, 0 failures, errors or skips, BUILD SUCCESS in 8 min 02 s, on Docker Desktop for Windows) |
| 12 | Monitoring, performance testing & optimization: k6 harness on an isolated Compose project, benchmarks, profiling, low-risk optimizations | ✅ Complete, closed 2026-12-23 ([performance.md](performance.md); G1 for the gateway, one transaction per request-log batch, first-load policy retry; final build: 840 unit + 268 integration + 34 E2E = 1,142 tests, 0 failures, errors or skips, BUILD SUCCESS in 8 min 01 s). Failure drills under load completed afterwards ([failure-drills.md](failure-drills.md)); ADRs not done |

Each phase begins with purpose, architecture, workings and risks, and waits for the owner's approval.

---

## 16. Known limitations
1. Log persistence to PostgreSQL is best effort and at most once (overflow, crash, shutdown timeout, rejected
   rows; §4.4); the application log is the more complete trail. Improvement: Redis Streams / durable queue.
2. Requests rejected before the application (malformed HTTP, oversized headers, Nginx failures) appear only in
   Nginx logs.
3. Revocation is bounded (30 s worst case with defaults), not instantaneous; admin crash between commit and
   publish relies on TTL. Improvement: transactional outbox.
4. Fail-open means no rate limiting during a Redis outage. Improvement: local fallback limiter (limit ÷ N).
5. Redis failover can reset buckets; a forward clock jump on a new primary grants extra refill (at most one
   full bucket). Backward jumps never count time twice; a jump beyond a full refill time restarts timing
   (under-admission only, §5.4).
6. Milli-token rounding under-admits by less than 0.001 tokens per call (safe direction).
7. SSRF protection depends on a correctly narrow allowlist; it does not protect against an allowlisted backend
   that is itself an open proxy; special-purpose IP ranges need maintenance.
8. Circuit-breaker state (backend routes and the rate-limit Redis call) is per instance.
9. Nginx, Redis and PostgreSQL are single instances in Compose; HA is documented, not demonstrated. The
   deployment has no TLS and has been verified on Docker Desktop for Windows (amd64) only; further deployment
   limitations are listed in [deployment.md §10](deployment.md#10-limitations-and-platform-requirements).
10. Performance numbers from Docker Desktop on a laptop are indicative only.
11. Logged paths may contain personal data; optional mitigation: log the route template.

**Admin authentication (Phase 4, implemented):**

12. *(Resolved in Phase 5.)* Management endpoints are restricted by role (§7.6). Other authenticated paths
    (`/api/v1/auth/me`, API docs) accept any valid token; actuator is not served on the API port since Phase 10.
13. Tokens are not bound to account state: a token stays valid for up to 15 minutes after its account is
    disabled. There is no revocation list and no refresh token.
14. The RFC 9728 metadata endpoint is public, and its `resource` URL is built from the request's `Host`
    header. `WWW-Authenticate` contains Spring Security's standard `error_description`.
15. Lockout and throttle state live only in Redis; a Redis data loss resets them. The Compose deployment
    (Phase 11) uses AOF persistence (`everysec`: up to about one second of writes can be lost) and `noeviction`;
    Redis is a single instance.
16. The bootstrap password remains in the environment until an operator removes the variables.
17. Password spraying from many IP addresses is not limited. Behind a reverse proxy, all clients share the
    proxy's IP and throttle counter (no trusted-proxy handling in admin-service).
18. The per-IP fixed window allows up to twice the limit around a window boundary. The BCrypt concurrency
    limit is per instance.
19. Only the format and length of the JWT secret can be checked, not its randomness. Rotating it invalidates
    all tokens and changes log identifiers.
20. A chunked login body is stopped after more than 2 KB has been read (bounded), not before reading starts.
    Only the login endpoint has the 2 KB limit.
21. An attempt that fails because Redis or the database is down still counts towards the lockout (fail
    closed).
22. (F2) The attempt-reservation script does not repair a counter without an expiry. Such a key can only be
    created outside the application, and would lock that username until deleted.
23. (F3) If a successful login's database write fails after Redis was cleared, a lockout written at the same
    moment by a failed final attempt can remain in `admin_users`. Redis stays authoritative.

**Admin management API (Phase 5, implemented):**

24. *(Resolved in Phase 6.)* The gateway re-checks every resolved address at connection time (§8.2). Loopback
    backends are allowed only with the development opt-in `apigw.ssrf.allow-loopback`.
25. An event lost because Redis is down at commit time is only logged. The gateway detects it through the
    version counter once Redis is back, and its caches expire after the TTL regardless (§7.3). Improvement:
    transactional outbox (limitation 3).
26. Management request bodies have no size limit of their own (Tomcat defaults); fields are bounded by
    validation after parsing, and only `ADMIN` users can send a body that is read.
27. No key-rotation endpoint (issue a new key, then revoke the old one); `last_used_at` stays empty because
    the gateway does not record key use.
28. API-key and access-grant lists per client/service are not paginated (naturally bounded); there is no audit
    trail of management changes beyond application logs.

**Gateway routing and resilience (Phase 6, implemented):**

29. *(Resolved in Phase 7.)* Routed traffic requires a valid API key and a grant; an anonymous request to an
    unknown path gives `401` as in §1.5.
30. Backend responses pass through unchanged (error bodies, `Server`, `Location`); `Location` is not rewritten,
    and a redirect target reaches the client even though the gateway never follows it.
31. No `X-Forwarded-*` headers are sent to backends and client-supplied ones are dropped. *(The gateway's own
    trusted-proxy client-address handling was added in Phase 11, §7.5; backends still receive no forwarding
    headers.)*
32. *(Persistence resolved in Phase 9, §4.4.)* The fallback `WebExceptionHandler` and its `unlogged` metric are
    not implemented.
33. No gateway request-body size limit; Spring Security firewall rejections (`400`) carry no Problem Details
    body.
34. Retry and circuit-breaker settings are global; the circuit breaker ignores backend `5xx` responses.
35. Route changes apply on the Redis event or within one refresh interval (default 30 s). During a database
    outage the last loaded routes stay active.
36. Not covered by automated tests: the periodic reload timer, retry after a connection failure, and
    connection-pool exhaustion end to end.

**Gateway authentication and access control (Phase 7, implemented):**

37. The failed-attempt throttle keys on the client address resolved through configured trusted proxies (Phase 11,
    §7.5; behind Nginx in Compose each client keeps its own counter, E2E-tested). Clients behind one NAT share a
    counter (uncached keys can get `429` because of another client's failures), and on Docker Desktop every host
    client reaches Nginx from one address; rotating IPv6 addresses evade it. Fail-open while Redis is down.
38. `403 CLIENT_SUSPENDED` reveals that the presented key is valid.
39. Caches are per instance; staleness bounds as in §7.3 (ms with the event, ≈ poll + grace ≤ 6 s without,
    TTL 30 s with Redis down). During a database outage cached entries are served until their TTL, uncached
    keys get `503`.
40. The negative cache shares the size bound with valid entries; floods of random well-formed keys can evict
    valid ones (reloaded on next use), bounded by the throttle.
41. CORS preflight requests need a key; `last_used_at` is not updated; an authentication store failure is
    logged as `GATEWAY_ERROR`; gateway health is `DOWN` when Redis is down even though authentication keeps
    working.

**Distributed rate limiting (Phase 8, implemented):**

42. Buckets are always per client: a service-only policy limits each client separately; there is no shared
    total per service (no backend-protection limit).
43. `X-RateLimit-Limit` reports the burst capacity and `X-RateLimit-Reset` the seconds until the bucket is full
    again; the refill rate is not exposed.
44. Policy changes apply with the event (ms), the version poll (≈ 6 s) or the periodic reload (60 s); before
    the first successful load every request gets its service's fail mode; a failed reload keeps the previous
    policies. Since Phase 12 a failed *first* load is retried after 2 s instead of at the next periodic reload.
45. *(Resolved in Phases 9 and 10.)* `rate_limit_degraded` is stored and counted by the analytics API, and
    counted by the metric `gateway.requests.rate_limit_degraded` per route.
46. Not covered by automated tests: the periodic policy reload timer, Redis stopped (refused connections, only
    a paused Redis is tested), Redis failover, and the naive-limiter demonstration T7.
47. A timed-out Redis call may still have executed the script and used a token (under-admission). The 200 ms
    timeout is configurable. In the Phase 12 benchmarks, Redis commands averaged 0.4–1.1 ms (max 120 ms at
    1,400 requests/s) once warm; only in the first minute after a start (cold JVM) did calls exceed 200 ms
    (performance.md, F2).

**Request-log persistence and analytics (Phase 9, implemented):**

48. At-most-once, best-effort delivery (§4.4): records in memory are lost on a crash, kill or overflow, or when the
    database is still unavailable at the end of the shutdown timeout; analytics figures are then lower bounds.
    Drops are counted and, since Phase 10, exposed to Prometheus.
49. `GET /actuator/health` is never stored, so health-check traffic is absent from analytics.
50. The unique index on `log_id` adds an index update per inserted row (random UUID tail within a
    time-ordered prefix). In Phase 12 the writer stored up to about 1,100 rows/s (both gateways) without drops,
    once each batch was one transaction; the index's share was not measured separately. Partitioning `request_logs`
    later would need the unique key to include the partition key, for example `(log_id, created_at)`.
51. There is no retention: `request_logs` grows without limit. A scheduled delete or time partitioning is a
    later enhancement; analytics queries stay bounded by the 31-day range.
52. Analytics over a full 31-day range aggregates every row in it; on very large tables this can approach the
    10 s query timeout (then `503`). Pre-aggregated tables are a later enhancement.
53. Request paths may contain personal data and are visible to `VIEWER`s; client IP addresses are stored and
    visible too.
54. ~~Pre-existing (Phase 6), found while testing Phase 9: bulkhead rejections were classified as
    `500 GATEWAY_ERROR` and counted by the route's circuit breaker.~~ **Resolved** by the bulkhead fix (§3):
    `503 UPSTREAM_CONCURRENCY_LIMIT`, outcome `CONCURRENCY_LIMITED` (V9), ignored by the circuit breaker, limit
    `GATEWAY_ROUTE_MAX_CONCURRENT_CALLS` (25), no waiting. Still true: the limit is per gateway instance (N
    instances admit up to N × the limit per route), one value applies to every route (no per-route setting),
    and it exists only while route circuit breakers are enabled.

**Observability (Phase 10, complete and closed 2026-12-22):**

55. Series of a removed route stay until the instance restarts (they stop changing); metrics are per instance
    and restart at zero.
56. One shared management token per service: no per-scraper identity, and rotation needs a restart. The
    management server uses plain HTTP; it must be reachable only from the monitoring network.
57. There is no separate analytics-query timer; per-report latency comes from `http.server.requests` (URI
    templates).
58. The overall `/actuator/health` (with the token) still reports `DOWN` during a Redis outage by design;
    orchestrators must use the readiness and liveness probes, not the overall health.
59. Dashboards, alerting rules and the Prometheus deployment are not part of Phase 10.

**Transport-failure classification (fix after Phase 10):**

60. A lost connection is classified by exception type only, without knowing which side failed. Before the
    response is committed the only connection that can fail with these types in practice is the backend's
    (client disconnects are reported as cancellation, `CLIENT_ABORTED`), but a client-side socket error at that
    moment would also be logged as `UPSTREAM_UNAVAILABLE`; the 503 written to a dead client is never read.
61. The Linux native-transport case (`NativeIoException`) is unit-tested with a mock, because its constructor
    needs the native library, which Windows does not have; the reset, early-close and refused cases are tested
    end to end with real sockets (`GatewayTransportFailureIT`), on Windows only (NIO transport).
62. ~~**Pre-existing, found while verifying the fix above:** a change announced between an instance's initial
    route/policy loads and its first version read (the baseline, read about 0.7 s after the instance reported
    ready) was counted in the baseline and never applied by the poll, only by the next periodic reload.~~
    **Resolved:** the baseline is read before the initial loads and readiness waits for it (§7.3, "Startup
    baseline"); tested deterministically by `StartupConfigChangeEventIT` and `StartupConfigChangePollIT`.

---

## Appendix A. Implementation reference by phase

This appendix is the detailed, per-phase description of what is implemented, previously in the README. It is
kept unchanged apart from link targets; the sections above remain the design reference.


Only features that exist in the code and are covered by tests are listed here.

### Build and project structure (Phase 2)

- Maven multi-module project (`gateway-common`, `gateway-service`, `admin-service`, `demo-backend`).
- Maven Wrapper scripts (`mvnw`, `mvnw.cmd`, wrapper version 3.3.4, script-only mode). The wrapper downloads
  Apache Maven 3.9.16 and refuses to use the download if its SHA-256 checksum does not match the value in
  `.mvn/wrapper/maven-wrapper.properties`.
- Dependency versions managed by the Spring Boot 4.2.1 parent and the Spring Cloud 2026.0.1 BOM. The only
  pinned version is springdoc-openapi.
- Maven Enforcer rules: JDK 21 or newer, Maven 3.6.3 or newer, no duplicate dependency declarations.
- Mockito attached as a Java agent for Java 21 test JVMs.
- Externalised configuration: database and Redis connection details and credentials are read from
  environment variables, and no credentials are stored in the repository.

### Shared domain model (`gateway-common`)

- Framework-independent enums shared by both services: `ClientStatus`, `ApiKeyStatus`, `RateLimitFailMode`
  and `RequestOutcome` (18 request outcomes; `REQUEST_REJECTED` added in Phase 9, `CONCURRENCY_LIMITED` by the
  bulkhead fix after Phase 9).
- `RateLimitBounds`: the allowed ranges for token-bucket settings, with a unit test proving the planned
  fixed-point arithmetic stays below 2^53 at the maximum values.

### Database layer (Phase 3)

- **PostgreSQL schema** with 7 tables, created by **Flyway migrations V1–V7** (V8, Phase 9, and V9, the bulkhead fix,
  change `request_logs`). Primary keys, unique
  constraints, foreign keys, CHECK constraints and indexes all have explicit names.
- **admin-service persistence (JPA/Hibernate):**
  - entities and Spring Data repositories for all 7 tables,
  - Bean Validation rules that mirror the database CHECK constraints,
  - domain rules in the entities (for example, an API key cannot be revoked twice, and a rate-limit policy
    must target a client, a service or both),
  - optimistic locking (`@Version`) on `clients`, `backend_services` and `rate_limit_configs`,
  - read-only mapping for request logs.
- **Database error translation:** a translator component (`DataIntegrityViolationTranslator`) turns unique,
  foreign-key, check and not-null violations into a typed exception with a fixed, user-safe message. Raw
  database error text, which can contain submitted values, is never put in that message. Since Phase 5 the
  management API uses it to answer duplicates with `409` and broken references with `422`.
- **gateway-service persistence (R2DBC, non-blocking):** repositories that read API-key credentials, backend
  route definitions, access grants and rate-limit policies, and a repository that inserts request logs in
  batches.
  > These repositories are data-access components only. They are **not yet used by any request-processing
  > code**: that comes in Phases 6–9.
- **Connection pooling:** HikariCP for admin-service and r2dbc-pool for gateway-service, with fail-fast
  acquire timeouts. Pool sizes are configurable through environment variables.

### Admin authentication and security (Phase 4)

Implemented and tested in **admin-service only**. API-key authentication of gateway clients is a separate
feature (Phase 7, see [Gateway API-key authentication](#gateway-api-key-authentication-and-access-control-phase-7)).

**Endpoints**

| Endpoint | Access | Result |
|---|---|---|
| `POST /api/v1/auth/login` | Public | `200` with `{"accessToken", "tokenType": "Bearer", "expiresIn": 900}` and `Cache-Control: no-store` |
| `GET /api/v1/auth/me` | Any valid token (`ADMIN` or `VIEWER`) | The administrator id, username, roles and token expiry taken from the token |

Every other path needs a valid bearer token. That includes the OpenAPI/Swagger paths (unless `ADMIN_API_DOCS_PUBLIC=true` is set for local development).
Spring Security 7.2 also serves the standard, non-sensitive
RFC 9728 metadata document at `/.well-known/oauth-protected-resource` by itself. Since Phase 10 actuator
endpoints are served only on the management port ([Observability](#observability-phase-10)); on the API port
`/actuator/**` needs a token and then answers `404`.

**Passwords**
- Hashed with **BCrypt**, strength 12 by default (configurable from 4 to 31).
- A password longer than **72 bytes in UTF-8** (BCrypt's limit) is rejected with `400` before hashing, so it is
  never silently truncated.
- The bootstrap password must be at least 12 characters.

**Access tokens (JWT)**
- Signed with **HS256**. They last **15 minutes** and are stateless; there are no refresh tokens.
- Claims: `iss`, `aud`, `sub` (administrator id), `username`, `roles`, `iat`, `nbf`, `exp` and `jti`. The
  header carries `typ: JWT`.
- Validation accepts HS256 only, so `alg: none` and algorithm-switching tokens are rejected. It also checks
  expiry and not-before (30 s clock skew), the `typ` header, the issuer, the audience and the required claims.
- The signing secret `ADMIN_JWT_SECRET` must be **standard Base64 that decodes to at least 32 bytes**. Startup
  fails if it is missing, not Base64 or too short. The secret is never logged.

**Roles**
- `ADMIN` and `VIEWER` are written to the token's `roles` claim and become the Spring authorities `ROLE_ADMIN`
  and `ROLE_VIEWER`.
- Since Phase 5 the management API enforces them: `GET` needs `ADMIN` or `VIEWER`, every other method needs
  `ADMIN` (see [Admin management API](#admin-management-api-phase-5)).

**Login protection**, in the order the checks run:

1. **Request body limit:** at most **2 KB** (`admin.security.login.max-request-size`), otherwise `413`.
   - A body that declares a larger `Content-Length` is refused before anything reads it.
   - A chunked body is stopped as soon as more than 2 KB have been read.
   - The limit uses the same path matcher as the public login rule, so every percent-encoded spelling of the
     login path (for example `/api/v1/auth/%6Cogin` or `/api/v1/%61uth/login`) is limited too. An earlier
     version compared the raw URL and could be bypassed this way. The fix is verified with real embedded-Tomcat
     HTTP requests.
2. **Request validation:** blank fields, a username over 50 characters or malformed JSON give `400`.
3. **Per-IP throttle:** at most **20 login requests per minute per client IP**, otherwise `429` with
   `Retry-After`.
   - The count is a Redis fixed window, shared by all admin-service instances.
   - The IP is the TCP peer address only. `X-Forwarded-For`, `X-Real-IP` and `Forwarded` headers are ignored,
     so a client cannot choose its own counter.
   - Equivalent spellings of one address share a counter: an IPv4-mapped IPv6 address counts as IPv4, and IPv6
     addresses are grouped by their /64 prefix.
4. **BCrypt concurrency limit:** each instance runs at most **one password check per CPU core** at a time
   (configurable).
   - A request waits up to 200 ms for a free slot, otherwise it gets `503` with `Retry-After: 1`.
   - Slots are released in every outcome, including errors. Virtual threads cannot get around the limit.
5. **Attempt reservation (lockout):** before any password check, a Redis Lua script atomically reserves one of
   **5 attempts per username** within a 15-minute window.
   - Reserving the 5th attempt locks the username for **15 minutes**.
   - While it is locked, requests get `429` with `Retry-After` **without any password check**, and they do
     not extend the lock.
   - So at most 5 BCrypt checks run per username per lock period, however many requests arrive at once. A
     test with 20 coordinated concurrent requests shows exactly 5 password checks.
6. **Password check.** Unknown usernames, wrong passwords and disabled accounts all get the same `401`
   ("Invalid username or password"). Unknown usernames are counted and locked in the same way, so lockout
   does not reveal which accounts exist.
7. **Outcome:**
   - A correct password, **including on the 5th attempt**, clears the Redis counter, records the login time
     and returns a token.
   - A failed 5th attempt returns `429` and writes the lockout to `admin_users`. That record is informational:
     Redis decides whether a login is locked.

**Failure handling and responses**
- **Fails closed:** if Redis or PostgreSQL is unavailable, login returns `503`. No login is allowed without
  the throttle and lockout checks.
- Errors use **RFC 9457 Problem Details** (`application/problem+json`) for `400`, `401`, `403`, `413`, `429`
  and `503`.

**Logging**
- Passwords, tokens and the signing secret are never logged.
- Usernames appear only as `user#<12 hex characters>`, an HMAC-SHA256 identifier keyed from the JWT secret.
  Rotating `ADMIN_JWT_SECRET` therefore changes these identifiers.
- Client IP addresses are not written to login log lines.

**Bootstrap administrator**
- If `admin_users` is empty at startup, an `ADMIN` account is created from the `BOOTSTRAP_ADMIN_USERNAME` and
  `BOOTSTRAP_ADMIN_PASSWORD` environment variables. They are read from the operating-system environment only.
- If they are missing or invalid, startup fails with a clear message that never contains the values.
- Once an administrator exists, the variables are ignored, with a warning if they are still set. Several
  instances starting at the same time create only one administrator.
- The credentials are never logged.

### Admin management API (Phase 5)

Implemented and tested in **admin-service**. Since Phase 6 the gateway routes traffic according to the
backend services managed here; clients, API keys, access grants and rate-limit policies are not used by the
gateway yet (Phases 7–8).

**Endpoints** (all under `/api/v1`, all need a bearer token)

| Resource | Endpoints | Notes |
|---|---|---|
| Clients | `POST /clients`, `GET /clients?status=&page=&size=`, `GET /clients/{id}`, `PUT /clients/{id}`, `POST /clients/{id}/suspend`, `POST /clients/{id}/activate`, `DELETE /clients/{id}` | Name unique (case-insensitive). Delete cascades to keys, grants and policies. |
| API keys | `POST /clients/{id}/api-keys`, `GET /clients/{id}/api-keys`, `GET /clients/{id}/api-keys/{keyId}`, `POST /clients/{id}/api-keys/{keyId}/revoke` | The full key is returned **once**, in the `201` response. Revocation is permanent. |
| Backend services | `POST /backend-services`, `GET /backend-services?page=&size=`, `GET /backend-services/{id}`, `PUT /backend-services/{id}`, `DELETE /backend-services/{id}` | Target URL checked against the SSRF policy on every create and update. Route id cannot be changed. |
| Access grants | `POST /clients/{id}/access` `{serviceId}`, `GET /clients/{id}/access`, `GET /clients/{id}/access/{serviceId}`, `DELETE /clients/{id}/access/{serviceId}`, `GET /backend-services/{id}/access` | Which client may call which service. |
| Rate limits | `POST /rate-limits`, `GET /rate-limits?clientId=&serviceId=&page=&size=`, `GET /rate-limits/{id}`, `PUT /rate-limits/{id}`, `DELETE /rate-limits/{id}` | Scope: a client, a service, or a client on a service (never neither). One policy per scope. |

**Authorization**
- `GET`: `ADMIN` or `VIEWER`. `POST`, `PUT`, `DELETE`: `ADMIN` only, otherwise `403`. No token or an invalid
  token: `401`.
- Enforced twice: by URL rules in the security filter chain and by `@PreAuthorize` on every controller method.
  A test checks that every write handler carries `hasRole('ADMIN')`.

**API keys**
- Format `agw_` + 43 Base64URL characters (32 random bytes from `SecureRandom`, 256 bits).
- Only `HMAC-SHA256(pepper, key)` (64 hex characters) and a 12-character display prefix are stored. The pepper
  comes from `API_KEY_PEPPER` (standard Base64, at least 32 bytes); startup fails without it.
- The creation response carries `Cache-Control: no-store`. No other response, and no log line, contains the key
  or its hash.
- A key is always addressed through its client: another client's key id gives `404`.

**SSRF protection at write time** (`UrlSafetyPolicy` in `gateway-common`)
- `https` only by default (`APIGW_SSRF_ALLOW_HTTP`), allowed ports 80/443/8080/8443 (`APIGW_SSRF_ALLOWED_PORTS`),
  no user info, query, fragment or path.
- The host is resolved and **every** address is checked. Loopback, link-local, cloud metadata, multicast,
  reserved and unspecified addresses are always blocked. Private ranges (10/8, 172.16/12, 192.168/16, CGNAT,
  fc00::/7, ...) are blocked unless listed in `APIGW_SSRF_ALLOWED_CIDRS`. IPv4 addresses embedded in IPv6
  (mapped, 6to4, NAT64) are unwrapped first. Numeric host tricks such as `0x7f000001` or `2130706433` are
  refused.
- A refused URL gives `400` on field `targetUri`; the message never repeats the URL.

**Consistency**
- Updates need the current `version` (optimistic locking); a stale version gives `409`.
- Duplicates are decided by the database constraints, so concurrent requests cannot both succeed (`409`).
- A body that refers to a missing client or service gives `422`; a missing resource in the URL gives `404`.
- Lists are paginated (`page` ≥ 0, `size` 1–100, default 20) with a fixed sort order.

**Configuration change events**
- After a change **commits**, admin-service runs `INCR apigw:config:version` and publishes a JSON event
  (`ROUTES_CHANGED`, `API_KEY_REVOKED`, `CLIENT_CHANGED`, `RATE_LIMITS_CHANGED` or `ACCESS_CHANGED`) on the
  Redis channel `apigw:config-events`. A rolled-back change is never announced (tested).
- If Redis is down at that moment, the change stays committed and a warning is logged; the request still
  succeeds. The gateway consumes every event type (Phase 7) and also polls `apigw:config:version`, so a lost
  event is detected within about 6 seconds (see Phase 7 below); routes are additionally reloaded every
  30 seconds.

**Errors**: RFC 9457 Problem Details with an `errors` list of `{field, message}` for `400` and `422`.
Messages are fixed text and never echo submitted values or database error text.

**OpenAPI**: `/v3/api-docs` and Swagger UI (`/swagger-ui.html`) describe the `/api/v1` endpoints with a
bearer-JWT security scheme. They need a valid token unless `ADMIN_API_DOCS_PUBLIC=true`.

### Gateway routing and resilience (Phase 6)

Implemented and tested in **gateway-service** (Spring Cloud Gateway on WebFlux/Netty; nothing blocks an
event-loop thread). Since Phase 7 every request must first pass API-key authentication and the service
access check described in the next section.

**Routing**
- Each enabled row of `backend_services` becomes a route, read with R2DBC. A route matches its path prefix
  and everything below it, segment by segment: `/api/orders` matches `/api/orders` and `/api/orders/42`, but
  not `/api/ordersx`. When prefixes overlap, the longest one wins. `strip_prefix` removes leading segments
  before forwarding.
- Method, path (including percent-encoding), raw query string (parameter order kept), headers and body are
  forwarded unchanged and streamed. Backend responses (status, headers, body), including `4xx`, `5xx` and
  `3xx`, are returned unchanged.
- Headers: `X-API-Key` and any client-supplied `X-Client-Id` are removed, and `X-Client-Id` is set to the
  authenticated client's id (Phase 7). `X-Request-Id` is set to the
  gateway's request id (the client's value if it is a well-formed UUID, otherwise a new one) and returned in
  the response. Client-supplied `Forwarded` / `X-Forwarded-*` headers are not passed on.
- Route changes apply when admin-service publishes `ROUTES_CHANGED` on Redis (or when a lost event is
  detected, Phase 7), and through a periodic reload (`GATEWAY_ROUTES_REFRESH_INTERVAL`, default 30 s). If the database cannot be read, the last loaded routes
  stay in use.
- Not routed (skipped with a warning): disabled services, targets that fail the SSRF syntax check (for
  example rows inserted directly into the database), and prefixes under `/actuator`.

**Failure handling** (all gateway errors are RFC 9457 Problem Details with fixed texts, a `code`, the
`requestId` and `Cache-Control: no-store`; never a stack trace, exception message or backend address)

| Situation | Response |
|---|---|
| Authenticated client, but no route matches or the path is not exposed | `404 ROUTE_NOT_FOUND` |
| Connection refused, connect timeout, DNS failure, connection pool exhausted, circuit open; an open backend connection reset or closed before the backend's response (for example a pooled connection to a backend that has just stopped) | `503 UPSTREAM_UNAVAILABLE` |
| Backend connection lost after the response has started | Not rewritten: the client connection is closed, so the client sees a truncated response |
| The route already has its maximum number of concurrent requests in flight on this gateway instance (bulkhead) | `503 UPSTREAM_CONCURRENCY_LIMIT` |
| No response within the service's `response_timeout_ms` | `504 UPSTREAM_TIMEOUT` |
| Destination refused by the SSRF policy at connection time | `502 SSRF_BLOCKED` |
| Path traversal and similar (Spring Security firewall) | `400` |

- Timeouts: connect timeout per service (`connect_timeout_ms`, global default `GATEWAY_CONNECT_TIMEOUT_MS`
  = 2000), response timeout per service (`response_timeout_ms`).
- Retry (services with `retry_enabled`): `GET` and `HEAD` only, one retry (`GATEWAY_RETRY_RETRIES`, 0–3),
  after a connection failure or a backend `502`/`503`, with backoff. Response timeouts are never retried.
- Circuit breaker per route (Resilience4j): opens at a 50 % failure rate over the last 20 calls (at least
  10), stays open 30 s, then allows trial calls. It counts connection failures and timeouts, not backend
  responses. SSRF refusals and concurrency-limit rejections are not counted (neither as failures nor as
  successes).
- Concurrency limit per route (Resilience4j bulkhead, per gateway instance): at most
  `GATEWAY_ROUTE_MAX_CONCURRENT_CALLS` (25) requests to one route are in flight at a time; there is no
  waiting, so the next request is refused at once with `503 UPSTREAM_CONCURRENCY_LIMIT` ("Too many concurrent
  requests to this service. Try again shortly.") without calling the backend, and stored with the outcome
  `CONCURRENCY_LIMITED`. A permit is released when the request completes, fails or is cancelled by the client.
  The rejection is recognised by the exact class name `io.github.resilience4j.bulkhead.BulkheadFullException`
  (also when wrapped). The limit applies only while circuit breakers are enabled.
- Isolation: a slow or failing backend does not delay requests to other routes (tested with concurrent slow
  calls).

**Connection-time SSRF protection**
- The HTTP client resolves every backend host through a validating resolver around Reactor Netty's
  non-blocking DNS client. Every resolved address, including IP literals, is checked against the same
  `UrlSafetyPolicy` as the admin API. If any address is blocked, the connection is refused, and the checked
  address is the one connected to. This catches **DNS rebinding** (a name that resolved safely when it was
  saved and later points to an internal address).
- Redirects are **never followed** by the gateway; a `3xx` is returned to the client as it is.
- `APIGW_SSRF_ALLOW_LOOPBACK=true` (both services, default `false`) allows loopback backends such as
  `http://localhost:8090` for **local development only**. Link-local, metadata and the rest of the blocklist
  stay blocked. A warning is logged at startup when it is on.

**Gateway security and logging**
- No actuator endpoint on the API port: every `/actuator` path answers `404` (since Phase 10 the actuator runs
  only on the management port). Every other path requires an API key (Phase 7). No session, CSRF token, login form, HTTP Basic or generated password.
- Exactly one log line per request (logger `gateway.requests`): method, path (never the query string), route,
  status, outcome, duration, request id and (Phase 7) the authenticated client id, including client aborts
  (`499`, `CLIENT_ABORTED`). Headers, bodies, API keys and key hashes are never logged. Since Phase 9 the
  same record is also stored in `request_logs` (see below).

### Gateway API-key authentication and access control (Phase 7)

Implemented and tested in **gateway-service** (Spring Security WebFlux, reactive R2DBC and Redis; nothing
blocks an event-loop thread).

**Authentication** (runs before routing, so an anonymous caller learns nothing about which routes exist)
- The key is read from the `X-API-Key` header. A missing header, a repeated header, or a value that cannot be
  a generated key (`agw_` + 43 Base64URL characters) is rejected **without any database or Redis access**.
- The key is hashed with `HMAC-SHA256(API_KEY_PEPPER, key)`, the same `ApiKeyHasher` admin-service uses; only
  the hash is looked up (`api_keys.key_hash`, unique index) and only the hash is cached. Raw keys and hashes
  are never logged or returned.
- Unknown, revoked and expired keys all get the **same** `401` body; only the server log tells them apart.
  Expiry is compared with the current time on every request, so a cached key stops working the moment it
  expires.
- A valid key of a suspended client gets `403 CLIENT_SUSPENDED`.

**Trusted client identity**
- After authentication the gateway removes `X-API-Key` and any client-supplied `X-Client-Id` and sets
  `X-Client-Id` to the authenticated client's id. A spoofed header cannot select another client, and a
  spoofed `X-Client-Id` without a key is still `401`. Backends can trust the header **only if they are
  reachable exclusively through the gateway**.

**Service-level access control**
- After the route is matched, the client must hold a grant (`client_service_access`) for the route's backend
  service, and the service must still be enabled (the grant query joins `backend_services.enabled`, so a
  disabled service is refused even before the route table reloads). Otherwise `403 FORBIDDEN_SERVICE`,
  before anything is sent to the backend. The check fails closed: if grants cannot be loaded, `503`.

| Situation | Response |
|---|---|
| No key, malformed key, repeated header | `401 UNAUTHORIZED` + `WWW-Authenticate: ApiKey realm="api-gateway", header="X-API-Key"` |
| Unknown, revoked or expired key | `401 UNAUTHORIZED` (identical body) |
| Valid key, client suspended | `403 CLIENT_SUSPENDED` |
| Valid key, no grant for the service, or service disabled | `403 FORBIDDEN` |
| Too many failed attempts from one address | `429 TOO_MANY_FAILED_ATTEMPTS` + `Retry-After` |
| Credential or grant store unreachable (key not cached) | `503 GATEWAY_ERROR` |

**Caching** (per instance, Caffeine)
- Credentials (key hash → key status, expiry, client id and status) and grants (client → callable service
  ids) are cached for `GATEWAY_AUTH_CACHE_TTL` (30 s); unknown keys for `GATEWAY_AUTH_NEGATIVE_CACHE_TTL`
  (30 s); at most `GATEWAY_AUTH_CACHE_MAX_SIZE` entries each.
- Concurrent requests for the same key share **one** database lookup (tested: 40 concurrent requests, one
  credential query and one grant query). A lookup that overlaps an invalidation is discarded when it finishes,
  so an eviction can never be undone by a stale result. Failed lookups are not cached.

**Revocation and change propagation** (admin-service publishes after commit, Phase 5)
- Every instance subscribes to `apigw:config-events`: `API_KEY_REVOKED` evicts the key, `CLIENT_CHANGED`
  (suspend, activate, delete) evicts the client's keys and grants, `ACCESS_CHANGED` evicts grants,
  `ROUTES_CHANGED` reloads routes and drops all grants.
- Lost events are detected: each instance polls `apigw:config:version` every
  `GATEWAY_CONFIG_VERSION_POLL_INTERVAL` (5 s). If the counter moved and the event did not arrive within
  `GATEWAY_CONFIG_MISSED_EVENT_GRACE` (1 s), or an event skips a version, or the counter goes backwards
  (Redis lost its data), or the subscription had to be re-established, all caches are cleared and routes
  reloaded.
- Bounds on how long a change can take to apply: milliseconds when the event arrives; about poll interval +
  grace (≤ 6 s by default) when it is lost; at most the cache TTL (30 s) while Redis is unreachable.

**Failed-attempt throttling**
- Failed attempts (unknown, revoked, expired keys) are counted per client address in Redis
  (`apigw:auth-fail:<ip>`, shared by all instances). After `GATEWAY_AUTH_THROTTLE_MAX_FAILURES` (20) in
  `GATEWAY_AUTH_THROTTLE_WINDOW` (1 m) the address gets `429` with `Retry-After` for uncached keys. A key
  already cached as valid is never throttled. The address is the TCP peer; `X-Forwarded-For` is ignored,
  unless the peer is a configured trusted proxy (`GATEWAY_TRUSTED_PROXIES`, Phase 11, see below).
- **Trusted proxies (Phase 11).** `GATEWAY_TRUSTED_PROXIES` lists the CIDR blocks of reverse proxies (Nginx in the
  Compose deployment) whose `X-Forwarded-For` header is believed. Empty by default: the header is always ignored.
  - Only a request whose TCP peer lies in a listed block is affected. Every other caller's forwarding headers are
    ignored, so it cannot choose its own address.
  - From a trusted peer, `X-Forwarded-For` is read from right to left (at most 32 entries). Trusted proxies in it
    are skipped and the first other address is the client. An entry a client wrote itself never wins over one a
    trusted proxy added.
  - An entry that is not an exact IP literal (a host name, a port, `unknown`), or a missing header, stops the walk
    at the last trusted hop. Parsing never performs a DNS lookup. The `Forwarded` header is never used.
  - The result is used for the failed-attempt throttle and the stored `client_ip`. An invalid block, `0.0.0.0/0`
    and `::/0` stop the gateway at startup. `server.forward-headers-strategy` is `none`.
  - admin-service is unchanged: it trusts no forwarding header.
- If Redis is down or slower than `GATEWAY_AUTH_THROTTLE_REDIS_TIMEOUT` (250 ms) the throttle is skipped
  (fail open) and authentication continues.

**Demonstration**: [scripts/demo-gateway-auth.ps1](../scripts/demo-gateway-auth.ps1) runs the whole system
locally and shows each of these behaviours over real HTTP (see
[Running the services](deployment.md#12-running-the-services-without-compose-local-demonstrations-and-configuration)).

### Distributed rate limiting (Phase 8)

Implemented and tested in **gateway-service** (`ratelimit/` package and
`src/main/resources/ratelimit/token_bucket.lua`).

**Where it runs.** A global filter placed directly **after** API-key authentication and the service access
check, and **before** the route's retry and circuit-breaker filters. So:
- only an authenticated client with a grant for the service consumes tokens: an anonymous, unauthorised or
  forbidden request is rejected first and touches no bucket, and a spoofed `X-Client-Id` is ignored (the
  bucket key uses the authenticated client id only);
- a request costs exactly one token, even when the gateway retries it towards the backend, and a `429` is
  never retried.

**Algorithm.** Token bucket, one Redis `EVALSHA` per request (a single round trip). The script reads the
bucket, refills it, takes a token and writes it back atomically, so any number of gateway instances share one
exact quota.
- Fixed-point integers (milli-tokens), never floating-point fractions; all values stay below 2^53.
- Time comes from Redis `TIME`, so gateway clocks do not matter.
- Refill carries the unused fraction of elapsed time forward, so frequent callers never lose refill.
- If Redis time goes backwards, nothing is refilled until it catches up (time is never counted twice); after
  a jump back of more than a full refill time the timing restarts, keeping the tokens.
- A lowered capacity clamps the stored tokens immediately.
- A missing bucket means a full one, so keys get a TTL of the full-refill time + 1 s and inactive clients cost
  no memory.

**Policies** come from `rate_limit_configs` (managed through the admin API, Phase 5). Most specific wins:

| Precedence | Policy row | Bucket |
|---|---|---|
| 1 | client + service | one per client on that service |
| 2 | client only (any service) | one per client, shared by all its services |
| 3 | service only (any client) | **one per client** on that service (not a shared total for the service) |
| 4 | none: configured default (`GATEWAY_RATE_LIMIT_DEFAULT_*`, 100 burst, 100/min) | one per client and service |
| 5 | none and the default disabled | not limited |

Disabled rows are ignored (the next level applies); rows outside the bounds of `RateLimitBounds` are skipped
with a warning. Every instance loads all enabled policies into memory at start, on each `RATE_LIMITS_CHANGED`
event (published by admin-service on create, update and delete, and on client or service deletion), when a
lost event is detected (version poll), and every `GATEWAY_RATE_LIMIT_POLICY_REFRESH_INTERVAL` (60 s). If a
load fails, the previous policies stay active. An updated policy keeps the bucket's tokens; a deleted one
falls back to the next level and its bucket expires.

**Responses**

| Situation | Response |
|---|---|
| Allowed | backend response + `X-RateLimit-Limit` (burst capacity), `X-RateLimit-Remaining`, `X-RateLimit-Reset` (seconds until the bucket is full again). The gateway's values replace any a backend sets. |
| Bucket empty | `429 RATE_LIMITED` Problem Details with the request id, `Retry-After` (whole seconds, rounded up, at least 1) and the `X-RateLimit-*` headers; the backend is not called |
| Redis unreachable or slower than `GATEWAY_RATE_LIMIT_REDIS_TIMEOUT` (200 ms), service **fail-open** | forwarded without `X-RateLimit-*` headers; the request log line has `rateLimitDegraded=true` |
| same, service **fail-closed** | `503 RATE_LIMIT_UNAVAILABLE` with `Retry-After` (`GATEWAY_RATE_LIMIT_FAIL_CLOSED_RETRY_AFTER`, 5 s) |

The fail mode is the service's `rate_limit_fail_mode` (admin API; `OPEN` when not given). If the route
carries no valid value the gateway uses fail-closed. The fail mode also applies before the first policy load
has succeeded.

**Failure handling.** Each check has a 200 ms timeout and no retry. A per-instance circuit breaker
(Resilience4j) opens when at least half of the last 20 checks failed (after 5 calls); while it is open no
Redis call is made at all, so an outage does not add 200 ms to every request or send a retry storm to a
recovering Redis. After 5 s a few trial calls decide whether it closes. The outage and the recovery are each
logged once (`WARN`/`INFO`); no API key, hash or Redis password is ever logged.

**Demonstration**: [scripts/demo-rate-limiting.ps1](../scripts/demo-rate-limiting.ps1) runs admin-service,
demo-backend and **two gateway instances** against real PostgreSQL and Redis and shows the burst and `429`,
60 concurrent requests over both instances sharing one quota, a policy update and deletion through the admin
API, and fail-open vs fail-closed while Redis is paused.

**Demo backend** (`demo-backend`, Spring MVC on virtual threads, port `DEMO_BACKEND_PORT`)

| Endpoint | Behaviour |
|---|---|
| `/echo/**` (any method) | Returns the method, path, raw query, headers and body it received. `Authorization`, `Cookie` and `X-API-Key` values are reported only as `<present>`. Body limit 64 KiB. |
| `/status/{code}` | Answers with that status (200–599) |
| `/delay/{millis}` | Answers after the delay (0–30000 ms) |
| `/fail` | Always `500` |
| `/redirect` | Fixed `302` to `http://169.254.169.254/latest/meta-data/` (shows the gateway does not follow it) |
| `/orders` | In-memory CRUD sample: `GET /orders`, `GET /orders/{id}`, `POST /orders`, `DELETE /orders/{id}` (at most 1000 orders, lost on restart) |

### Request-log persistence and analytics API (Phase 9)

Implemented and tested in **gateway-service** (`logging/` package) and **admin-service** (`analytics/` package),
with migration **V8** (and **V9**, see below).

**What is stored.** One row in `request_logs` per gateway request, for **every outcome**: success, backend
errors, missing or invalid keys, suspended clients, forbidden services, unknown routes, malformed requests
(`REQUEST_REJECTED`), rate limiting, timeouts, unavailable backends, SSRF refusals, gateway errors and client
aborts (`499`). Only `GET /actuator/health[/...]` on the API port is excluded (old load-balancer polling; it
answers `404` since Phase 10); its application log line is still written. Management-port requests (probes,
Prometheus scrapes) are never logged or stored. Stored columns: `log_id`, `request_id`, time of request start, method, path (no query string), status,
outcome, latency, client id, API-key **id**, service id, route id, `rate_limit_degraded`, client IP and gateway
instance. **Never stored:** API keys (valid or invalid), key hashes, `Authorization` values or JWTs, cookies,
any other header, query strings and bodies.

**How it is written** (the request is never slowed down by it):

```
request finishes ─▶ RequestLogRecorder ─▶ bounded in-memory buffer ─▶ RequestLogWriter (one background loop)
                    (allowlisted record,    (lock-free; when full,       every 1 s or every 500 records:
                     UUIDv7 log_id)          the OLDEST is dropped        one multi-row INSERT …
                                             and counted)                 ON CONFLICT (log_id) DO NOTHING
```

- **Non-blocking:** recording only appends an immutable record to an in-memory queue; there is no I/O, lock
  or wait on the Netty event loop, and a logging failure never changes the response.
- **Bounded memory:** at most `GATEWAY_REQUEST_LOG_BUFFER_CAPACITY` (10 000) records wait, plus one batch
  of at most 500 being written. **Overflow policy: drop the oldest** record and count it.
- **Database outage:** the failed batch is retried with exponential backoff (1 s → 30 s), one batch at a
  time, so there is no retry storm; new records keep buffering up to the capacity. The outage and the recovery
  are each logged once. A row the database rejects (invalid value) is dropped and counted on its own; the rest
  of its batch is stored.
- **No duplicate rows from retries:** every record gets a `log_id` (UUIDv7) **before** buffering and keeps it
  on every retry; the insert skips a `log_id` that is already stored. This matters because a batch is not
  atomic: an insert that timed out may already have stored some of its rows (observed in the demonstration:
  after a PostgreSQL pause, the retry wrote 2 of 3 rows and skipped the one already stored). `request_id` is
  **not** unique: a client may reuse `X-Request-Id` and every request is still stored.
- **Shutdown:** after the web server stops accepting requests, the writer flushes what is waiting, for at
  most `GATEWAY_REQUEST_LOG_SHUTDOWN_TIMEOUT` (10 s); anything left is counted and reported in a `WARN`.
- **Delivery guarantee: best effort, at most once.** Records still in memory are **lost** if the gateway
  crashes or is killed, if the buffer overflows, or if the database is still unreachable when the shutdown
  timeout ends; nothing is resent after a restart. The rows are therefore **not** a complete audit trail and
  analytics figures are lower bounds whenever records were dropped. This is **not** exactly-once delivery.
- **Counters** (`gateway.request_logs.accepted`, `dropped`, `written`, `duplicates_skipped`, `rejected`,
  `write_failures`, `unwritten_at_shutdown`, `capture_failures`, gauge `buffered`) are registered with
  Micrometer and, since Phase 10, exposed to Prometheus on the management port.

**Analytics API** (admin-service, read-only, `ADMIN` or `VIEWER` JWT; every other method is refused):

| Endpoint | Returns |
|---|---|
| `GET /api/v1/analytics/overview` | Totals, successful/failed requests, success rate, rate-limited, rate-limit-unavailable and degraded counts, latency avg/min/max, status-code and outcome distributions, volume over time, top 10 clients and services |
| `GET /api/v1/analytics/requests` | Stored requests, newest first, paged; filters `clientId`, `serviceId`, `outcome`, `statusCode`, `method` |
| `GET /api/v1/analytics/clients/{clientId}` | One client's figures with a per-service breakdown (`404` if the client does not exist) |
| `GET /api/v1/analytics/services/{serviceId}` | One service's figures with a per-client breakdown (`404` if the service does not exist) |
| `GET /api/v1/analytics/errors` | Failed requests only: error rate, outcomes, status codes, volume over time, top services and clients; optional `clientId`, `serviceId` |

Query parameters, all optional:

| Parameter | Rule |
|---|---|
| `from`, `to` | ISO-8601 instants (for example `2026-12-22T00:00:00Z`), range `[from, to)`. Default: the last 24 hours. `from < to`, at most **31 days**, `to` at most 5 minutes in the future, nothing before 2000-01-01 |
| `interval` | `MINUTE`, `HOUR` or `DAY` (time-series bucket, aligned to UTC, empty buckets included as zeros). Default: the finest one giving at most 1500 buckets |
| `page`, `size` | `/requests` only: `page` ≥ 0, `size` 1–100 (default 20), and `(page + 1) × size` ≤ 10 000 |
| `outcome`, `statusCode`, `method` | `/requests` only: a `RequestOutcome` name, 100–599, upper-case letters (`GET`) |

"Failed" means every outcome except `SUCCESS` (so backend `4xx`, `429` and client aborts count as failed).
Invalid parameters give `400` Problem Details naming the parameter (the value is not echoed); a database
outage or a query over the 10 s timeout gives `503` with a generic message. All values are bound SQL
parameters, and every query is limited to the requested time range, so no request can scan the whole table.

Example: `GET /api/v1/analytics/overview?from=2026-12-22T09:00:00Z&to=2026-12-22T12:00:00Z&interval=HOUR`

```json
{
  "window": { "from": "2026-12-22T09:00:00Z", "to": "2026-12-22T12:00:00Z", "interval": "HOUR" },
  "summary": {
    "totalRequests": 14, "successfulRequests": 9, "failedRequests": 5, "successRate": 0.6429,
    "rateLimitedRequests": 1, "rateLimitUnavailableRequests": 0, "rateLimitDegradedRequests": 1,
    "latency": { "averageMs": 41.21, "minMs": 1, "maxMs": 300 }
  },
  "statusCodes": [ { "statusCode": 200, "count": 8 }, { "statusCode": 201, "count": 1 },
                   { "statusCode": 401, "count": 2 }, { "statusCode": 429, "count": 1 }, { "statusCode": 502, "count": 2 } ],
  "outcomes": [ { "outcome": "SUCCESS", "count": 9 }, { "outcome": "AUTH_MISSING", "count": 2 },
                { "outcome": "UPSTREAM_ERROR", "count": 2 }, { "outcome": "RATE_LIMITED", "count": 1 } ],
  "timeSeries": [
    { "start": "2026-12-22T09:00:00Z", "totalRequests": 6, "failedRequests": 1, "averageLatencyMs": 18.0 },
    { "start": "2026-12-22T10:00:00Z", "totalRequests": 3, "failedRequests": 2, "averageLatencyMs": 150.0 },
    { "start": "2026-12-22T11:00:00Z", "totalRequests": 5, "failedRequests": 2, "averageLatencyMs": 3.8 }
  ],
  "topClients": [ { "clientId": "5f0c…", "clientName": "Client A", "totalRequests": 8, "failedRequests": 3, "rateLimitedRequests": 1 } ],
  "topServices": [ { "serviceId": "9b1e…", "serviceName": "Orders", "routeId": "orders", "totalRequests": 9, "failedRequests": 3, "rateLimitedRequests": 1 } ]
}
```

(These are the figures `AnalyticsApiIT` asserts for its seeded data, which uses its own time window; ids and
names are shortened and the top lists abbreviated.) `GET /api/v1/analytics/requests?size=1` returns a page like the management API's lists:

```json
{
  "content": [ {
    "id": 1234, "logId": "019b45a2-…", "requestId": "3c1d…", "timestamp": "2026-12-22T11:05:00Z",
    "method": "GET", "path": "/api/orders", "statusCode": 401, "outcome": "AUTH_MISSING", "latencyMs": 2,
    "clientId": null, "apiKeyId": null, "serviceId": null, "routeId": null, "rateLimitDegraded": false,
    "clientIp": "192.0.2.10", "gatewayInstance": "gateway-1"
  } ],
  "page": 0, "size": 1, "totalElements": 14, "totalPages": 14
}
```

**Migration V8** (`V8__request_log_outcome_and_time_index.sql`; V1–V7 unchanged): allows `REQUEST_REJECTED` in
the outcome constraint, adds `log_id UUID NOT NULL UNIQUE` (default `gen_random_uuid()` for rows not written by
the gateway) and the index `(created_at DESC, id DESC)` for the newest-first list. See
[docs/database.md](database.md).

**Migration V9** (`V9__request_log_concurrency_limited_outcome.sql`, the bulkhead fix after Phase 9; V1–V8
unchanged): replaces the outcome constraint so that it also allows `CONCURRENCY_LIMITED` (18 values). It
changes no rows and adds no column or index.

**Demonstration**: [scripts/demo-request-logs.ps1](../scripts/demo-request-logs.ps1) (see
[Running the services](deployment.md#12-running-the-services-without-compose-local-demonstrations-and-configuration)).

### Observability (Phase 10)

Full reference: [docs/observability.md](observability.md).

- **Separate management ports.** Actuator runs only on `GATEWAY_MANAGEMENT_PORT` (9080) and
  `ADMIN_MANAGEMENT_PORT` (9081); the API ports serve no actuator endpoint, and the management ports serve no API.
- **Access.** `GET /actuator/health/liveness` and `/readiness` are public and return the status only
  (`{"status":"UP"}`). Everything else (`/actuator/prometheus`, the overall and detailed health, `info`) needs the
  management token as `Authorization: Bearer`: `GATEWAY_MANAGEMENT_TOKEN` and `ADMIN_MANAGEMENT_TOKEN`,
  **required**, Base64 of at least 32 random bytes, compared in constant time, never logged. Wrong tokens, admin
  JWTs and API keys get `401`; other actuator endpoints (`env`, `beans`, `heapdump`, ...), other methods and
  non-actuator paths get `404`.
- **Health groups.** Liveness depends on neither PostgreSQL nor Redis. Gateway readiness = the routes and (when
  rate limiting is on) the rate-limit policies have been loaded at least once, after the configuration-version
  baseline has been read (`gatewayConfig`; see the startup-race fix below); after that, PostgreSQL and Redis
  outages do not make it unready, and an unreadable Redis at startup only delays readiness by at most two
  `GATEWAY_CONFIG_REDIS_TIMEOUT`s. Admin readiness = PostgreSQL only (`db`).
- **Gateway metrics.** `gateway.requests` (timer: `route`, `method`, `outcome`, `status_class`),
  `gateway.request.duration` (fixed latency buckets per `route`), `gateway.ratelimit.decisions` (`outcome`,
  `scope`), `gateway.requests.rate_limit_degraded`, plus state metrics for routes, policies, the rate-limit Redis
  calls and circuit breakers, credential lookups, the auth throttle and configuration events.
- **Admin metrics.** `admin.login.attempts` (`result`), `admin.config_events` (`result`), and
  `http.server.requests` with URI templates (includes every analytics report).
- **Label safety.** Labels have fixed values or are configured route ids; never an API key, client id, service
  id, path, IP address, backend URL or token. Spring Cloud Gateway's own metrics are switched off because they
  label series with the backend URI; address labels are removed from the Redis client's meters.
- **Demonstration**: [scripts/demo-observability.ps1](../scripts/demo-observability.ps1).

### Production deployment (Phase 11)

Full reference: [docs/deployment.md](deployment.md).

- **Trusted-proxy client address (step 1).** `GATEWAY_TRUSTED_PROXIES` lists the reverse proxies whose
  `X-Forwarded-For` the gateway accepts; from any other peer the header is ignored. The resolved client address is
  used for the failed-attempt throttle and stored as `client_ip`.
- **Container images (step 2).** One Dockerfile per service: two-stage build on a digest-pinned Temurin 21 JRE,
  non-root UID 10001, `java` as PID 1, container-aware heap, UTC, healthcheck over bash `/dev/tcp` (readiness probe of the gateway and admin-service, `/actuator/health` of demo-backend); no secret in any
  layer.
- **Docker Compose (step 3, [deploy/compose.yml](../deploy/compose.yml)).**
  - Services: PostgreSQL, Redis, admin-service, a one-shot grants job, demo-backend, `gateway-1`, `gateway-2` and
    Nginx.
  - Networks: three, `edge`, `backend` (internal) and `data` (internal), with fixed addresses. API ports listen
    only on the edge address, and management ports only on loopback.
  - Hardening: read-only root file systems, all capabilities dropped, `no-new-privileges`.
  - Published ports: only `127.0.0.1:8080` (Nginx) and `127.0.0.1:8081` (admin API).
- **Secrets.** [deploy/generate-secrets.ps1](../deploy/generate-secrets.ps1) writes random values to
  `%USERPROFILE%\.apigw-secrets`, outside the repository and OneDrive, readable only by the current user. Compose
  mounts each file only into the services that need it, and the Java services read them with Spring Boot's config
  tree.
- **PostgreSQL.**
  - `apigw_admin` owns the schema and runs Flyway.
  - `apigw_gateway` may only `SELECT` the five configuration tables and `INSERT` into `request_logs`, plus
    `SELECT (log_id)` for `ON CONFLICT`.
- **Redis.**
  - A hashed-password ACL allowing only the applications' commands, on `apigw:*` keys.
  - AOF persistence (`everysec`) and `noeviction`.
- **Nginx (step 4).**
  - Round-robin over both gateways, with passive health checks and retry only on connection errors or timeouts.
  - `X-Forwarded-For` is overwritten with the real peer address, and the other forwarding headers are cleared.
  - Body, time and connection limits; `/actuator` gives `404`.
- **End-to-end tests (step 5).** The `e2e-tests` module (`-Pe2e`) starts the same Compose file as a separate
  project, and runs 34 tests through real HTTP:
  - health and hardening;
  - admin authentication and roles;
  - routing, API keys and revocation;
  - distributed rate limiting, the failed-attempt throttle, request logs and analytics;
  - network and privilege isolation;
  - backend failures;
  - Nginx failover and recovery.

### Performance testing and optimization (Phase 12)

Full report: [docs/performance.md](performance.md). Harness: [load-tests/README.md](../load-tests/README.md).

- **Load-test harness.** k6 2.4.0, pinned by digest, runs in a container against an **isolated** copy of the Compose
  deployment (project `apigw-load`, own subnets, ports and volumes, overlay
  [deploy/compose.loadtest.yml](../deploy/compose.loadtest.yml)). The runner is
  [load-tests/run-load-test.ps1](../load-tests/run-load-test.ps1) with `-Action Up|Run|Status|Down`.
- **Scenarios.** Baseline, sustained, spike and stress, with per-stage reporting.
- **Test data.** Each run creates its own client, key, service and policy and deletes them afterwards; the rate-limit
  policy is created only after routing is ready, so the load starts with a fresh token bucket.
- **Results per run.** RPS, p50/p90/p95/p99, errors (the intentional `503 UPSTREAM_CONCURRENCY_LIMIT` counted apart
  from real failures), the gateways' own counters, `docker stats` and Prometheus snapshots.
- **Baseline on Docker Desktop.**
  - 200 requests/s for 10 minutes (3 runs): p99 7.7–8.1 ms, 0 errors, traffic split evenly.
  - Stress to 800 requests/s: passed, but with stalls (max 1.57 s, 140 concurrency-limit `503`s).
- **Bottlenecks found (JFR profiling, metrics and database statistics).**
  - The JVM chose the **Serial collector** in the 768 MiB containers; full collections stopped a gateway for
    0.2–1.4 s.
  - **Request logs were committed one row at a time** (one WAL flush per row), so at more than about 1,000
    requests/s more than a third of the records were dropped.
  - A failed first rate-limit policy load waited for the 60 s periodic refresh before readiness.
- **Optimizations.**
  - G1 for the gateway (`-XX:+UseG1GC`).
  - One transaction per request-log batch.
  - A 2 s retry of a failed first policy load.
  - Each change has unit tests.
- **After the optimizations.**
  - Stress to 800 requests/s: p99 27.4 → 10.6 ms, max 1,574 → 151 ms, 0 errors and 0 concurrency-limit `503`s.
  - Extended stress 800 → 1,400 requests/s (four 1-minute steps): p99 over the whole run 66.2 → 18.5 ms, and no
    request log dropped (before: 104,619 dropped). The 1,400 requests/s step on its own had p99 39.3 ms, with
    0.18 % intentional concurrency-limit `503`s and 0 unexpected errors (per step:
    [docs/performance.md §6](performance.md#6-capacity-on-this-machine)).
  - Gateway CPU per request in that run: 3.14 → 2.59 ms (about 18 % lower).
- **Not changed (documented recommendations).** Asynchronous console logging, a timeout for the first route load,
  JVM warm-up and per-request CPU cost.
- **Failure drills under load (completed after Phase 12; all five passed).** Run at 200 requests/s through Nginx on
  the isolated `apigw-load` project with [load-tests/run-failure-drill.ps1](../load-tests/run-failure-drill.ps1); full
  results in [docs/failure-drills.md](failure-drills.md).
  1. **Redis failure:** fail-open services served every request (0 unexpected errors); fail-closed services refused
     with `503 RATE_LIMIT_UNAVAILABLE`. Rate limiting resumed up to ~35 s after Redis returned (reconnect delay).
  2. **PostgreSQL failure:** cached API keys kept working until the 30 s cache TTL, then `503 AUTH_UNAVAILABLE`, as
     designed; no request log was lost.
  3. **Gateway instance failure:** one gateway stopped and the other killed, in turn: 0 client errors in 90,001
     requests; Nginx moved the traffic to the remaining gateway.
  4. **Backend failure:** fast `503 UPSTREAM_UNAVAILABLE` from the circuit breaker; traffic resumed within the
     breaker's 30 s open duration.
  5. **Recovery and stability:** all services healthy afterwards; a 5-minute load test with 0 errors (p99 10.42 ms)
     and 15 of 15 functional checks passed (authentication, routing, distributed rate limiting, revocation, request
     logs, analytics).


---

## Appendix B. Known limitations by area

The per-area limitation tables, previously in the README. The numbered list in §16 is the design-level list.

### Known security limitations (admin authentication)

These are known and accepted for now. Each is either planned for a later phase or documented as a design
limit.

| # | Limitation | Plan |
|---|---|---|
| 1 | ~~No production endpoint is restricted by role.~~ Resolved in Phase 5: management writes need `ADMIN`, reads need `ADMIN` or `VIEWER`. Other authenticated paths (`/api/v1/auth/me`, API docs) accept any valid token; actuator is not served on the API port since Phase 10. | Done (Phase 5) |
| 2 | A token stays valid until it expires (up to 15 minutes), even if the account is disabled meanwhile. There is no token revocation or refresh. | Accepted: short token lifetime |
| 3 | The RFC 9728 metadata endpoint `/.well-known/oauth-protected-resource` is public (Spring Security default). It reveals only the resource URL, built from the request's `Host` header. | Accepted, documented |
| 4 | `401` responses carry Spring Security's standard `WWW-Authenticate` header, including an `error_description` such as "token expired". | Accepted: framework default |
| 5 | Lockout state lives only in Redis. If Redis loses data, counters reset. In the Compose deployment (Phase 11) Redis uses AOF persistence (`appendfsync everysec`, so up to about one second of writes can be lost on a crash) and `noeviction`; Redis is a single instance. | Mitigated (Phase 11); HA not built |
| 6 | The bootstrap password stays in the process environment until an operator removes the variables. | Operational: remove them after the first start |
| 7 | Password spraying (one password tried against many usernames) is slowed only by the per-IP throttle; spraying from many IP addresses is not limited. | Accepted for this project |
| 8 | Behind a reverse proxy, every client shares the proxy's IP address and therefore one throttle counter. admin-service has no trusted-proxy handling (the Phase 11 handling is in gateway-service only). In the Compose deployment admin-service is not behind Nginx; on Docker Desktop every host client appears as one address anyway. | Needed if admin-service is deployed behind a proxy |
| 9 | The per-IP throttle uses fixed one-minute windows, so up to twice the limit can pass around a window boundary. | Accepted |
| 10 | The BCrypt concurrency limit applies per instance, not across the cluster. | Accepted |
| 11 | Only the format and decoded length of `ADMIN_JWT_SECRET` are checked, not its randomness. Rotating it signs everyone out and changes log identifiers. | Operational: generate it with a secure random source |
| 12 | A chunked login body is stopped after more than 2 KB has been read (bounded, at most about one read buffer more), not before reading starts. Only the login endpoint has the 2 KB limit; other endpoints use Tomcat's defaults. Management request bodies are bounded only by field-size validation after parsing; only authenticated `ADMIN` users can send them (a `VIEWER` write is refused before the body is read). | Accepted; a general body limit is possible later hardening |
| 13 | If Redis or the database fails while a password is being checked, that attempt still counts towards the lockout (fail closed). | Accepted |
| 14 | **F2:** the attempt-reservation script does not repair a counter that has no expiry. Such a key could only be created outside the application (manual edit, restored dump); it would lock that username until deleted. | Low; possible later hardening |
| 15 | **F3:** if a successful login's database write fails after Redis was cleared, a lockout written at the same moment by a failed final attempt can remain in `admin_users` while Redis shows no lock. Redis is authoritative, so only the stored record is affected. | Low; possible later hardening |

### Known limitations (management API, Phase 5)

| # | Limitation | Plan |
|---|---|---|
| 1 | ~~The SSRF check runs only when a target URL is saved (DNS rebinding).~~ Resolved in Phase 6: the gateway checks every resolved address when it connects. | Done (Phase 6) |
| 2 | If Redis is unavailable at commit time, the event is lost (logged as a warning). Since Phase 7 the gateway detects a lost event through the version counter when Redis is reachable again, and its caches expire after 30 s regardless; while Redis is down, a change can therefore take up to the cache TTL to apply. | Bounded (Phase 7) |
| 3 | There is no single "rotate key" endpoint: rotation is issuing a new key and revoking the old one. | Accepted |
| 4 | `lastUsedAt` of an API key stays empty: the gateway does not record key use (writing on every request was left out of Phase 7). Since Phase 9 each request's `api_key_id` is stored in `request_logs`. | Possible later enhancement |
| 5 | Access-grant and API-key lists of one client or service are not paginated (they are bounded by the number of services or keys of that client). Client, service and rate-limit lists are paginated. | Accepted |
| 6 | Keys can be issued to a suspended client; suspension blocks all of the client's keys at the gateway regardless. | Accepted: by design |
| 7 | There is no audit log of management changes beyond application log lines (which contain ids, never secrets). | Possible later enhancement |

### Known limitations (gateway routing, Phase 6)

| # | Limitation | Plan |
|---|---|---|
| 1 | ~~No client authentication or access control.~~ Resolved in Phase 7: every path except health needs a valid key, and an anonymous request to an unknown path gets `401`. | Done (Phase 7) |
| 2 | Backend responses are passed through unchanged, including error bodies and headers such as `Server` or `Location`. A `Location` is not rewritten to the gateway prefix, and a redirect target (even an internal one) reaches the client; the gateway itself never follows it. | Accepted for now |
| 3 | The gateway does not send `X-Forwarded-For`/`-Proto`/`-Host` (and drops client-supplied ones), so backends do not see the client's address. *(The gateway's own view of the client address behind configured trusted proxies was added in Phase 11, `GATEWAY_TRUSTED_PROXIES`; backends still receive no forwarding headers.)* | Open (by design) |
| 4 | ~~Request records are not stored.~~ Resolved in Phase 9 (persistence; `REQUEST_REJECTED` allowed by V8). The application log line is still plain `key=value` text (not JSON). Logged and stored paths may contain personal data. | Done (Phase 9) |
| 5 | The `400` for a path rejected by Spring Security's firewall is written by Spring Security, not in the gateway's Problem Details format. | Possible later hardening |
| 6 | The gateway sets no request body size limit; bodies are streamed to the backend. | Later hardening |
| 7 | Retry and circuit-breaker settings are global; per service there are only `retry_enabled` and the timeouts. The circuit breaker counts connection failures and timeouts only, not backend `5xx` responses, and its state is per gateway instance. | Accepted |
| 8 | Route changes apply on the Redis event or at the next periodic reload (default 30 s). Before the first successful database read there are no routes; during a database outage the last loaded routes stay active, including a service disabled meanwhile. | Accepted, bounded |
| 9 | Destinations are validated each time a new connection is opened. A pooled keep-alive connection (idle at most 15 s) keeps using its already validated address. | Accepted |
| 10 | `APIGW_SSRF_ALLOW_LOOPBACK=true` makes loopback backends reachable. It is for local development and tests only and is logged as a warning at startup. | Operational |
| 11 | Not covered by an automated test: the periodic reload timer, retry after a connection failure (retry after a `503` is tested), and connection-pool exhaustion (its classification as `503` is unit-tested only). The connect-timeout test relies on `192.0.2.1` being unroutable; on a network that rejects it immediately, the test still passes (`503`) without exercising the timeout. | Accepted |
| 12 | ~~Prometheus and other actuator endpoints are not reachable on the gateway's port.~~ Resolved in Phase 10: they are served on the management port (9080) with token access; the API port still answers `404`. | Done (Phase 10) |

### Known limitations (gateway authentication, Phase 7)

| # | Limitation | Plan |
|---|---|---|
| 1 | ~~Behind a reverse proxy every client would share the proxy's address and one counter.~~ Resolved in Phase 11: the throttle counts per client address resolved through `GATEWAY_TRUSTED_PROXIES` (Nginx only, in Compose); a forged `X-Forwarded-For` does not escape it (E2E-tested). Still open: clients behind one NAT, and on Docker Desktop every host client, share a counter (cached valid keys are never throttled); rotating IPv6 addresses evade the per-address count. | Done (Phase 11); NAT sharing accepted |
| 2 | `403 CLIENT_SUSPENDED` tells the caller that the key itself is valid. | Accepted: the key holder is the client |
| 3 | Caches are per instance. A change applies within milliseconds when its event arrives, within about 6 s when the event is lost, and within the cache TTL (30 s) while Redis is unreachable. During a PostgreSQL outage cached keys keep working until they expire; uncached keys get `503`. | Accepted, bounded |
| 4 | Lettuce reconnects a dropped pub/sub connection by itself without telling the application, so events sent during the gap are found only by the version poll (≤ poll interval + grace). | Accepted, bounded |
| 5 | Unknown keys are cached (negative cache) within the same size bound as valid ones; a flood of random well-formed keys can push valid entries out (they are then reloaded from the database), bounded by the throttle. | Accepted |
| 6 | CORS preflight (`OPTIONS`) requests also need a key; browser clients are not supported. | Possible later enhancement |
| 7 | An authentication store failure is logged and stored with outcome `GATEWAY_ERROR` (status `503`), and `last_used_at` is never updated. | Accepted |
| 8 | Each attempt with a revoked or expired key is logged at `INFO` (key id and client id only). Volume is bounded by the throttle. | Accepted |
| 9 | ~~Gateway health reports `DOWN` when Redis is down although authentication keeps working from cache.~~ Resolved in Phase 10: readiness (`readinessState` + `gatewayConfig`) and liveness ignore Redis; only the token-protected overall health still reports Redis `DOWN`. | Done (Phase 10) |

### Known limitations (request logs and analytics, Phase 9)

| # | Limitation | Plan |
|---|---|---|
| 1 | **Best effort, at most once.** Records waiting in memory are lost on a crash or kill, when the buffer overflows (oldest dropped), or when PostgreSQL is still unreachable at the end of the shutdown timeout; nothing is resent after a restart. Analytics figures are then lower bounds. The drop counters are exposed to Prometheus since Phase 10 (`gateway_request_logs_dropped_total` and the others). | Accepted for analytics; a durable queue (Redis Streams, Kafka) would be needed for an audit trail |
| 2 | `GET /actuator/health` is never stored, so health checks do not appear in analytics. | Accepted (by decision) |
| 3 | No retention: `request_logs` grows without limit. | Later enhancement (scheduled delete or time partitions) |
| 4 | The unique index on `log_id` costs one index update per inserted row. Phase 12 measured the writer at up to about 1,100 rows/s (both gateways) without drops once each batch was one transaction; the index's share was not measured separately. If `request_logs` is partitioned later, the unique key must include the partition column, for example `(log_id, created_at)`. | Measured in Phase 12 ([docs/performance.md](performance.md)) |
| 5 | Analytics queries aggregate the raw rows; a 31-day range on a very large table can reach the 10 s query timeout (`503`). | Pre-aggregation is a later enhancement |
| 6 | Request paths and client IP addresses (possibly personal data) are visible to `VIEWER`s through `/requests`. | Accepted; restrict or mask if needed |
| 7 | A UUIDv7 collision between two different records would make the second one be skipped as a duplicate; with 74 random bits per millisecond this is negligible, but not impossible. | Accepted |
| 8 | Graceful shutdown (final flush) is tested at the writer level against PostgreSQL; the demonstration scripts stop processes forcibly on Windows. In the Compose deployment `java` is PID 1 and receives `SIGTERM` with a 30 s grace period, but a final flush on container stop is not checked by an automated test. | Partly addressed (Phase 11) |
| 9 | ~~**Pre-existing (Phase 6), found during Phase 9 testing:** the per-route bulkhead's rejections were answered as `500 GATEWAY_ERROR` and counted by the circuit breaker.~~ Resolved by the bulkhead fix: `503 UPSTREAM_CONCURRENCY_LIMIT`, stored as `CONCURRENCY_LIMITED` (V9), not counted by the circuit breaker, limit configurable with `GATEWAY_ROUTE_MAX_CONCURRENT_CALLS` (25). The limit is per gateway instance (N instances admit up to N × the limit per route), the same for every route, and applies only while circuit breakers are enabled. | Done (bulkhead fix) |

### Known limitations (rate limiting, Phase 8)

| # | Limitation | Plan |
|---|---|---|
| 1 | **Fail-open means no limit**: while Redis is unreachable (or the circuit is open), requests to a fail-open service are not counted at all. Such requests are marked `rateLimitDegraded=true` in the log line and (since Phase 9) in `request_logs`, where the analytics API counts them. | Accepted (design choice per service) |
| 2 | Buckets are always per client. A service-only policy gives **each client** its own bucket of that size; there is no shared total for a service across all clients (no backend-protection limit). | Accepted, documented |
| 3 | `X-RateLimit-Limit` is the burst capacity; the refill rate is not reported in a header. `X-RateLimit-Reset` is the time until the bucket is full again, not a fixed window. | Accepted |
| 4 | Policy changes apply within milliseconds when the Redis event arrives, within about 6 s when it is lost (version poll), and at the latest at the periodic reload (60 s). While a reload fails, the previous policies stay in force. Until the first successful load at startup, every request gets its service's fail mode; since Phase 12 a failed first load is retried after 2 s. | Accepted, bounded |
| 5 | Integer rounding: each refill rounds down to whole milli-tokens and charges the time rounded up, so a client can receive marginally **fewer** tokens than configured (less than one milli-token per request), never more. | Accepted |
| 6 | If Redis time jumps backwards by more than a full refill time (for example after a failover to a replica with a wrong clock), timing restarts from the new time: refill for at most one full refill time can be lost (under-admission only). Smaller jumps only pause refilling until the clock catches up. | Accepted |
| 7 | The circuit breaker is per instance: after an outage each instance probes Redis independently (3 trial calls each after 5 s). | Accepted |
| 8 | Memory: one small Redis hash (≈100 bytes) per active (client, policy) or (client, service) pair. Keys expire after the full-refill time + 1 s; for an extreme policy (100 000 burst, 1 token per hour) that is years, and buckets of deleted policies or clients stay until they expire. There is no active cleanup. In Compose, Redis has `maxmemory 256mb` with `noeviction`: when full, writes fail and the service's fail mode applies. | Accepted; limit set in Phase 11, sizing not measured |
| 9 | Redis is a single instance in tests, demos and the Compose deployment; the script uses one key per call, so it is compatible with Redis Cluster, but replication and failover have not been tested. AOF persistence is configured in Compose (Phase 11); a restart with persisted buckets is not covered by an automated test. | Accepted; HA not built |
| 10 | Requests that never reach the filter (rejected by authentication, access control, unknown routes) are not rate limited by this mechanism; failed authentication is limited separately by the per-address throttle of Phase 7. | Accepted |
| 11 | Not covered by an automated test: the periodic policy reload timer (the event path and the reload logic are tested), and a Redis failover. | Accepted |
| 12 | A Redis call that exceeds the timeout is treated as a failure (fail mode applies), but the script may still have run in Redis and used a token: the client is then refused (fail-closed) or let through unlimited (fail-open) while the quota still shrinks (under-admission, never over-admission). In the Phase 12 benchmarks Redis calls averaged 0.4–1.1 ms once warm; only in the first minute after a start (cold JVM) did they exceed 200 ms. | Accepted; tune `GATEWAY_RATE_LIMIT_REDIS_TIMEOUT` per environment; measured in Phase 12 ([docs/performance.md](performance.md)) |


---

## Appendix C. Test suites and verification history

The test inventory and the verification results of each phase, previously in the README (latest first). The test
strategy is in §14.

### Automated tests

- Unit tests for entity mapping, validation, domain rules, error translation, row mapping and batch
  parameter binding.
- Unit and web-layer tests for Phase 4: login decisions, JWT issue and validation, configuration validation,
  IP address normalisation, the BCrypt slot limit, the body limit and Problem Details responses.
- Unit and web-layer tests for Phase 5: API key generation and HMAC hashing (including an RFC 4231 test
  vector), the SSRF policy (70 cases) and CIDR parsing, every management service, the role matrix for every
  endpoint (no token, invalid token, token with no or unknown roles, `VIEWER`, `ADMIN`), validation and error
  mapping.
- Integration tests that start real **PostgreSQL 18.7** and **Redis 8.10.5** containers with Testcontainers.
  - **Database:** the migrations apply, Hibernate validates the entities against the migrated schema,
    constraints and cascades work, the R2DBC repositories work, and the connection pools are configured.
  - **Phase 4:** login runs end to end over real HTTP, with lockout, concurrency, throttling, the body limit,
    Redis outage and bootstrap behaviour.
  - **Phase 5:** the management API end to end over real HTTP: key stored only as HMAC, `VIEWER` writes
    refused with no database change, duplicates, stale versions, cascades, SSRF refusals, pagination, the
    OpenAPI document, and Redis events published after commit but not after a rollback.
  - **Phase 6:** the gateway against real HTTP backends (a JDK `HttpServer` stub and the packaged
    demo-backend jar run as a separate process): forwarding of methods, paths, queries, headers and bodies,
    prefix matching, unknown routes, timeouts, unavailable backends, retries, circuit breaker, isolation of
    slow backends, Redis-triggered route reload, client-abort logging, route-load and connection-time SSRF
    checks with a scripted DNS (metadata address, mixed answers, DNS rebinding), and redirects not followed.
- Unit tests for Phase 6: route building and prefix matching, route loading with database failures, the
  validating DNS resolver (rebinding, mixed and IPv6-embedded answers, IP literals), error classification,
  request ids, header sanitising, raw-query preservation, settings validation and the demo-backend endpoints.
- Phase 7: unit tests for the authentication decisions, header extraction, the access filter, the cache
  (load coalescing, invalidation during a load, failures not cached), every config event and version-poll
  case, and the settings; integration tests over real HTTP for every rejection case, header spoofing,
  revocation, suspension and grant changes through Redis events and through the version poll, Redis and
  PostgreSQL outages, 40 concurrent requests with one lookup, concurrent revocation, and **two gateway
  instances** (the second one started from the packaged jar as a separate process) sharing revocations and
  the failed-attempt throttle.
- Phase 8: unit tests for policy resolution and precedence, invalid policy rows, settings validation, the
  script reply parsing, the circuit breaker and timeout, and every branch of the rate-limit filter; the Lua
  script against real Redis (exact boundaries, refill, clock going backwards, concurrency from two
  connections, invalid arguments, and 3000 random steps compared with a Java reference model); and the whole
  pipeline over real HTTP (headers, `429`, precedence, policy changes and deletion through events, no quota
  use by anonymous or forbidden requests, exact results under concurrency, fail-open, fail-closed and
  recovery with Redis paused, and **two gateway instances sharing one quota**).
- Phase 9: unit tests for UUIDv7 generation, the bounded buffer (including 8 threads × 20 000 records against
  a capacity of 1000), the writer (batch sizes, retries with the same ids, a lost commit skipped as duplicate,
  bounded memory and no retry storm during an outage, row-by-row handling of rejected rows, shutdown flush and
  timeout), the recorder (allowlisted fields, health exclusion, sanitising), the analytics time-range rules and
  error mapping; integration tests of the writer against PostgreSQL, **every outcome over real HTTP** stored
  exactly once with no secrets, client aborts, concurrency, PostgreSQL and Redis outages, and the analytics API
  (exact aggregates on seeded data, range boundaries, paging, filters, roles, invalid and injection-like
  parameters, query timeout).
- Bulkhead fix (after Phase 9): unit tests for the classification of a full bulkhead (exact class name, wrapped
  and suppressed, a look-alike class with the same simple name, unrelated exceptions, cyclic cause chains), the
  circuit breaker's ignore rule, and a real per-route circuit breaker with a bulkhead (rejections leave the
  statistics unchanged, cancelled calls release permits, genuine failures still open the circuit); an
  integration test over real HTTP (`GatewayBulkheadIT`).

  See [Testing](#appendix-c-test-suites-and-verification-history).



Tests follow a naming convention:

- `*Test`: unit tests, run by Maven Surefire. No Docker needed.
- `*IT`: integration tests, run by Maven Failsafe. They use Testcontainers with real PostgreSQL 18.7 and
  Redis 8.10.5, so Docker is required.
- `*E2E`: end-to-end tests in the `e2e-tests` module, run by Maven Failsafe only with the `e2e` profile. They
  build the images and start the whole Docker Compose deployment as a separate project (`apigw-e2e`, host ports
  18080/18081), test it through Nginx and remove it afterwards. Docker and the secrets folder from
  `deploy/generate-secrets.ps1` are required. Details: [docs/deployment.md §9](deployment.md#9-end-to-end-tests).

| Command | Runs |
|---|---|
| `.\mvnw.cmd -B -ntp verify` | Build + unit tests + integration tests |
| `.\mvnw.cmd -B -ntp clean verify -DskipITs` | Build + unit tests only |
| `.\mvnw.cmd -B -ntp -Pe2e verify` | Build + unit + integration + end-to-end tests |
| `.\mvnw.cmd -B -ntp -Pe2e verify -pl e2e-tests` | End-to-end tests only (after a build has packaged the jars); add `-De2e.keep=true` to leave the stack running |

The test JVM time zone defaults to `Asia/Kolkata` (see the Windows time-zone note in [deployment.md §12](deployment.md#12-running-the-services-without-compose-local-demonstrations-and-configuration)) and can be overridden, for
example with `-Dtest.timezone=UTC`.

The gateway's end-to-end test (`GatewayEndToEndIT`) starts the demo-backend jar packaged earlier in the same
build, so run the integration tests from the project root (the module order in the root `pom.xml` builds
`demo-backend` before `gateway-service`). The test fails with a clear message, and is never skipped, if the
jar is missing, older than the demo-backend sources, or does not become healthy.


### Latest verification result

**Phase 12 (after the optimizations, 2026-12-23).** The full command **`.\mvnw.cmd -B -ntp -Pe2e verify`** passed:
**BUILD SUCCESS** in 8 min 01 s on Windows 11 with JDK 21 and Docker Desktop (WSL 2, linux/amd64), with
**1,142 tests: 840 unit + 268 integration + 34 end-to-end, 0 failures, 0 errors, 0 skipped**.

| Module | Unit tests | Integration tests | End-to-end tests |
|---|---|---|---|
| gateway-common | 181 | — | — |
| demo-backend | 11 | — | — |
| gateway-service | 307 | 135 | — |
| admin-service | 341 | 133 | — |
| e2e-tests | — | — | 34 |
| **Total** | **840** | **268** | **34** (1,142 tests in all) |

The 10 new unit tests cover the Phase 12 changes: `RateLimitPolicyStoreTest` +6 (first-load retry, on a virtual-time
scheduler) and `RequestLogRepositoryTest` +4 (commit, rollback on failure, rollback on cancellation, including a
cancellation while `BEGIN` is in flight). The E2E images are built from the changed gateway Dockerfile (G1). After the
run no `apigw-e2e` container, volume or network was left. The load tests themselves are not part of the Maven build;
their results are in [docs/performance.md](performance.md).

**Phase 11 is complete and closed (final verification, 2026-12-22).** The full command
**`.\mvnw.cmd -B -ntp -Pe2e verify`** passed: **BUILD SUCCESS** in 8 min 02 s on Windows 11 with JDK 21 and Docker
Desktop (WSL 2, linux/amd64), with **1,132 tests: 830 unit + 268 integration + 34 end-to-end, 0 failures, 0 errors,
0 skipped**.

| Module | Unit tests | Integration tests | End-to-end tests |
|---|---|---|---|
| gateway-common | 181 | — | — |
| demo-backend | 11 | — | — |
| gateway-service | 297 | 135 | — |
| admin-service | 341 | 133 | — |
| e2e-tests | — | — | 34 (9 classes; coverage in [docs/deployment.md §9](deployment.md#9-end-to-end-tests)) |
| **Total** | **830** | **268** | **34** (1,132 tests in all) |

The E2E suite also passed 34/34 in a second, separate `-pl e2e-tests` run, which kept the stack running so it
could be inspected:
- every service was healthy and `nginx -t` passed;
- the Nginx access log showed traffic on both gateways, including requests that failed over;
- no secret value appeared in any container log, `docker inspect` output, process command line or image history.
  The bootstrap password is in admin-service's own process environment, by design.

After the runs, no `apigw-e2e` container, volume, network, client container or `:e2e` image was left. This verifies the deployment **on Docker
Desktop for Windows**; it is not a validation in a production environment
([docs/deployment.md §10](deployment.md#10-limitations-and-platform-requirements)).

The earlier results below are kept as history.

**Phase 10 is complete and closed (2026-12-22).** Final result: **1,041 tests** (776 unit + 265 integration),
**0 failures, 0 errors, 0 skipped**, full multi-module Maven **BUILD SUCCESS**. Three fixes were completed
after the Phase 10 implementation and before closing it: the JWT signature-tampering test correction, the
backend transport-failure classification fix and the configuration-version startup race fix (all described
below).

**Phase 11, after steps 1–3 (before the Nginx and E2E steps).** After the step 3 corrections, the full
verification command **`.\mvnw.cmd -B -ntp verify` has passed** (BUILD SUCCESS, no failures, errors or skipped
tests, 7 min 23 s) on Windows 11 with JDK 21 and Docker Desktop (2026-12-22): **1,098 tests** (830 unit + 268
integration). Step 1 added 22 gateway-common unit tests (`IpAddressLiteralTest`), 23 gateway unit tests
(`ClientAddressResolverTest` 20, `ApiKeyAuthenticationConverterTest` 1, `RequestLogRecorderTest` 2) and 3 gateway
integration tests (`GatewayTrustedProxyIT`). The step 3 fix for overlapping configuration loads added 9 gateway
unit tests (`BackendRouteLocatorTest` 5, `RateLimitPolicyStoreTest` 4). The Phase 10 closing result above (1,041 tests, 5 min 02 s) was
the state before Phase 11:

| Module | Unit tests | Integration tests |
|---|---|---|
| gateway-common | 181 | — |
| demo-backend | 11 | — |
| gateway-service | 297 | 135 (including 9 end-to-end tests with the real demo-backend, 4 with two gateway instances, 27 for rate limiting, 18 for request-log persistence, 4 for the per-route concurrency limit, 11 for the management server and metrics, 1 with a real Prometheus server, 5 for backend transport failures, 2 for the configuration-version startup race and 3 for trusted proxies) |
| admin-service | 341 | 133 (including 9 for the analytics API and 8 for the management server and metrics) |
| **Total** | **830** | **268** (1,098 tests in all) |

Phase 10 added 5 gateway-common unit tests (`ManagementTokenTest`), 15 gateway unit tests (`GatewayMetricsTest`
6, `GatewayConfigHealthIndicatorTest` 4, `GatewayManagementPropertiesTest` 3, `ObservabilityConfigurationTest`
2; `RateLimitGlobalFilterTest` and `TokenBucketRateLimiterTest` gained metric assertions), 12 gateway integration
tests (`GatewayManagementIT` 11, `PrometheusScrapeIT` 1), 4 admin unit tests (`AdminObservabilityUnitTest` 3,
`AuthControllerWebMvcTest` +1; `ConfigChangePublisherTest` gained counter assertions) and 8 admin integration
tests (`AdminManagementIT`). Existing tests that checked health on the API ports now check that the API ports
serve no actuator endpoint and that health is served on the management port.

Two pre-existing tests were seen failing intermittently during the Phase 10 runs. Both have since been fixed
(2026-12-22):

- `JwtTokenServiceTest.tamperedSignatureIsRejected` (about 1 run in 16): the test replaced the signature's last
  Base64url character `A` with `B`, which changes only unused padding bits, so the signature was unchanged and the
  token still valid. The test now decodes the signature, flips one bit in each of its 32 bytes in turn and checks
  that every altered token is rejected. JWT verification itself was not changed.
- `GatewayEndToEndIT.aStoppedBackendGives503`: a pooled keep-alive connection to the stopped backend was
  sometimes reset rather than refused, and the reset was classified as `500 GATEWAY_ERROR`. A backend connection
  lost before the response (reset, broken pipe, closed early) is now `503 UPSTREAM_UNAVAILABLE`, like a refused
  one; a failure after the response was committed is still not rewritten. New tests: `ErrorClassifierTest` +4,
  `ErrorBoundaryWebFilterTest` (2) and `GatewayTransportFailureIT` (5, raw-socket backend); without the
  classification change the three lost-connection cases of `GatewayTransportFailureIT` fail with `500`.

Verifying these fixes exposed a third, pre-existing problem, now also fixed: `GatewayMultiInstanceIT` failed in
three full runs in a row (and, with both fixes above reverted, in one of two runs). The second gateway read its
configuration-version baseline about 0.7 s after it reported ready, so a change announced between its initial
loads and that read counted as applied. The baseline is now read before the initial route and policy loads, and
readiness waits for it (`docs/architecture.md` §7.3, "Startup baseline"). New tests: `ConfigChangeListenerTest`
+6, `GatewayConfigHealthIndicatorTest` +2, `StartupConfigChangeEventIT` and `StartupConfigChangePollIT` (1
each). After the fix, `GatewayMultiInstanceIT` passed 4 of 4 repeated runs in the order of the full build, the
gateway-service build passed (265 unit, 132 integration tests), and so did the full build above.

The fixes added 14 gateway unit tests and 7 gateway integration tests in total (762 unit / 258 integration tests
after Phase 10 itself).

After Phase 10, all four demonstrations passed against the jars of that build (real PostgreSQL, Redis,
admin-service, demo-backend and gateway processes, management ports 19080/19081):
`scripts/demo-observability.ps1` 37 of 37 checks, `scripts/demo-gateway-auth.ps1` 15 of 15,
`scripts/demo-rate-limiting.ps1` 13 of 13 and `scripts/demo-request-logs.ps1` 20 of 20 (the 20 checks that run;
earlier reports counted its 22 `Test-Result` call sites). The observability demonstration counted exactly the
6 successes and 3 `429`s it sent in `gateway_requests` and `gateway_ratelimit_decisions`, found 12 latency
buckets, 39 (gateway) and 37 (admin) label names all in the allowlist, no key, id, address, URL or token in
either scrape, no metric, log line or row from 40 management requests, readiness and liveness `200` on both
services with Redis paused, and with PostgreSQL paused the gateway still ready while admin readiness was `503`
(`{"status":"DOWN"}`) and liveness `200`.

Phase 9 added 37 gateway unit tests, 13 gateway integration tests, 10 admin unit tests and 9 admin integration
tests (728 unit / 234 integration tests in total after Phase 9). The bulkhead fix added 10 gateway unit tests
(`ErrorClassifierTest` +4, `RoutingSettingsTest` +1, the new `RouteBulkheadIsolationTest` 5) and the
4-test `GatewayBulkheadIT`; the existing `AdminServiceApplicationIT` now expects migrations 1–9, and
`RepositoryIT` stores and reads back all 18 outcomes against the V9 constraint (same test counts). All earlier
tests still pass.

After Phase 9, the request-log demonstration `scripts/demo-request-logs.ps1` passed all its checks against the jars of that
build (real PostgreSQL, Redis, admin-service, demo-backend and gateway processes): 17 requests with the
expected statuses; the client's 11 requests stored within the 1 s flush interval; the analytics API reported
exactly 14 stored requests (6 successful, 8 failed, 3 rate-limited; `200`×6, `401`×3, `404`, `429`×3, `500`),
the matching outcomes, client, service and error reports (error rate 0.5714) and newest-first paging; no
health-check rows, no key or pepper in any row; with PostgreSQL paused for 13 s the gateway kept answering
`200`, and the 3 requests from the pause were stored once it resumed (outage and recovery each logged once).

After Phase 8, the rate-limiting demonstration `scripts/demo-rate-limiting.ps1` passed all 13 checks against the jars of that
build (two gateway processes, admin-service, demo-backend, real PostgreSQL and Redis): burst `4,3,2,1,0` then
`429` with `Retry-After: 60` on both instances; 60 concurrent requests over the two instances → exactly
20 × `200` and 40 × `429` (no `503`); policy update and deletion applied on both; with Redis paused the
fail-open service answered `200` (≈240 ms, the timeout) and the fail-closed one `503` with `Retry-After: 5`,
then the open circuit answered in 4 ms; after Redis resumed both services were limited again.

After Phase 7, the local demonstration `scripts/demo-gateway-auth.ps1` passed all 15 checks against the jars
of that build (real PostgreSQL, Redis, admin-service, demo-backend and gateway processes). Suspension,
re-activation, granting, removing a grant and revoking the key through the admin API each took effect at
the gateway within 7–22 ms.

Integration tests (each starts real containers):

| Test | Tests | Verifies |
|---|---|---|
| `GatewayApplicationIT` | 4 | Full gateway context, pooled R2DBC connections, reactive Redis connectivity; anonymous requests get `401` on every path; health only on the management port (`404` on the API port) |
| `GatewayManagementIT` | 11 | Phase 10 over real HTTP: public probes show the status only; everything else `401` (empty body, `Bearer` challenge) without the token; wrong tokens, other schemes and API keys refused, also on the probes; the token unlocks metrics and detailed health (readiness = `readinessState` + `gatewayConfig`, liveness = `livenessState`) but no other endpoint or method; API routes not reachable on the management port; probes and scrapes create no log line, `request_logs` row or request metric; exact `gateway.requests` counts per route and outcome and the 12 latency buckets; rate-limit decisions by outcome and scope; route, policy, Redis, circuit-breaker, auth and config-event metrics; **the complete scrape** checked for label names, bounded values and absence of keys, hashes, ids, paths, addresses, URLs and tokens; Redis paused and PostgreSQL paused: readiness and liveness stay `200` |
| `PrometheusScrapeIT` | 1 | A real Prometheus v3.17.0 server (container) scrapes the gateway's management port: with the token (credentials file) the target is `up` and `gateway_requests_seconds_count` is stored with its labels; wrong token and no token → target `down` with `401`; scrapes add no gateway request |
| `GatewayAuthenticationIT` | 18 | Phase 7 over real HTTP: valid key → `200` with the trusted `X-Client-Id`; anonymous `401` on every path with an identical body; malformed keys rejected without a lookup; unknown, revoked and expired keys give identical `401`s; a cached key stops at its expiry; suspended client `403`; missing grant `403`; disabled service refused before the route reload; revocation, suspension/re-activation and grant revoke/re-grant through Redis events; a lost event caught by the version poll; 40 concurrent requests → one credential and one grant lookup; concurrent revocation; Redis paused (authentication continues, revocation applies within the TTL, events resume); PostgreSQL paused (uncached key `503`, cached key works, failure not cached); no key, hash or pepper in logs or responses |
| `GatewayMultiInstanceIT` | 4 | Two gateways (the second is the packaged jar in its own process, without a subscription): revocation, suspension and grant revocation reach both (events and version poll); the failed-attempt throttle is shared, `X-Forwarded-For` does not bypass it, a key cached as valid is not throttled; **one rate-limit quota shared by both** (alternating requests count down together; 30 concurrent requests over both instances against a burst of 6 → exactly 6 × `200`, 24 × `429`) |
| `GatewayTrustedProxyIT` | 3 | Phase 11 with 127.0.0.1 as the configured trusted proxy: the reported client is stored as `client_ip` (a client-written entry in front of it is ignored; no header or a non-literal entry gives the proxy's address); the failed-attempt throttle counts per reported client, and prepending an entry does not escape it |
| `StartupConfigChangeEventIT` | 1 | The configuration-version startup race with Redis events: a route (new service id and grant) and a rate-limit policy committed and announced exactly between the instance's initial policy/route loads and readiness (fixed by recording repository subclasses, not by timing) are applied through their events, without the periodic reloads (set to 1 h); the version baseline was read before both initial loads |
| `StartupConfigChangePollIT` | 1 | The same race with events disabled, as on the second gateway of `GatewayMultiInstanceIT`: the change only moves the version counter and is applied by the version poll (full reload), without the periodic reloads |
| `TokenBucketScriptIT` | 15 | The production Lua script on Redis 8.10.5 (frozen time and real Redis `TIME`): burst then rejection with exact `Retry-After`/reset; refill exact at the millisecond boundary and capped at capacity; fractional refill rates; 300 concurrent calls from two connection factories (two "instances") → exactly the capacity; real time with 1 token/hour → exactly the capacity; clock going back a little (no double counting) and beyond a full refill (restart); lowered capacity clamps; state fields and TTL; exactly one `EVALSHA` per decision; invalid arguments refused; corrupted state treated as full; 25 random sequences × 120 steps identical to the Java reference model |
| `GatewayRateLimitIT` | 10 | Rate limiting over real HTTP: burst then `429` Problem Details with `Retry-After`, `X-RateLimit-*` and the request id, backend not called; backend's own `X-RateLimit-*` replaced; refill; precedence (client + service > client > service > none), disabling and deleting a policy through events; per-client service buckets and a client bucket shared across services; an updated policy clamps the bucket; unauthenticated, forbidden and spoofed `X-Client-Id` requests consume no quota; 40 concurrent requests → exactly 10 × `200` (remaining 9…0 once each) and 30 × `429`; Redis paused: fail-open `200` without headers and `rateLimitDegraded=true`, fail-closed `503` with `Retry-After: 5`, the open circuit answers without waiting for the timeout, recovery after unpause; no key in the logs |
| `GatewayDefaultRateLimitIT` | 2 | The configured default policy applies when no row matches, per client and service; a stored policy overrides it |
| `GatewayPersistenceIT` | 7 | Gateway R2DBC repositories against the Flyway-migrated schema, including batched inserts and `INET` addresses; (Phase 9) a retried batch is stored once while reused request ids are all kept; `log_id` unique; `REQUEST_REJECTED` allowed |
| `RequestLogWriterIT` | 4 | The Phase 9 writer against PostgreSQL 18.7: 1234 records in batches of 500, 500 and the rest, each stored once; a partial batch written after the flush interval; a row PostgreSQL rejects (`22P02`) dropped alone while the others of its batch are stored; shutdown with the database unreachable ends within the timeout and counts the unwritten records |
| `GatewayRequestLogIT` | 7 | Phase 9 over real HTTP: every outcome (success, backend 4xx/5xx, missing/invalid key, forbidden, unknown route, rejected request, timeout, unavailable, SSRF, suspended client, rate limited, auth throttled, rate limit unavailable) stored exactly once with the right status, client, key id, service, route and instance; client abort stored as `499`; fail-open stored with `rate_limit_degraded`; no key, `Authorization` value, cookie or query string in any stored column; health checks not stored; 59 concurrent requests stored exactly once each; PostgreSQL paused: requests still answered, records stored once after it resumes |
| `GatewayRoutingIT` | 29 | Gateway against stub backends: forwarding of methods, bodies (200 KiB), encoded paths, raw query order and headers; `X-API-Key` removed and the trusted `X-Client-Id` set; spoofed forwarding headers dropped; whole-segment prefix matching and longest-prefix wins; disabled services, reserved `/actuator` prefix, unknown paths (`404` Problem Details with request id); path traversal `400`; no actuator endpoint (health included) on the API port; route reload on refresh and on Redis `ROUTES_CHANGED` / `CLIENT_CHANGED` events; backend statuses passed through; `503` for refused connections and connect timeouts, `504` at the route timeout; a slow backend does not delay another route; retry of `GET` only; circuit opens per route; one log line per request including a client abort (`499`); targets refused at route load; connection-time SSRF with a scripted DNS (metadata address, mixed answer, DNS rebinding) giving `502`, not counted by the circuit breaker; redirects not followed |
| `GatewayBulkheadIT` | 4 | The per-route concurrency limit over real HTTP, in its own context with the limit set to 3 through the production property: sequential requests below the limit pass; with 3 requests held by the backend, 10 more get `503` Problem Details `UPSTREAM_CONCURRENCY_LIMIT` with their request id and without route or library names, and never reach the backend; the circuit stays closed with no failed or refused calls; two full routes refuse while a third route is unaffected; permits released after completion and after client cancellation; connection failures still open the circuit (`503 UPSTREAM_UNAVAILABLE`); each rejection stored once in PostgreSQL as `CONCURRENCY_LIMITED` with client, service and route |
| `GatewayEndToEndIT` | 9 | Gateway → the real demo-backend jar in its own process: echo of path, query and headers (spoofed `X-Client-Id` replaced, key not forwarded); methods and bodies; orders create/read/delete; backend `418`/`500` passed through; `504` on a slow endpoint; redirect returned, not followed; requests without a valid key never reach the backend; a client without a grant gets `403` until granted; `503` after the backend is stopped |
| `GatewayTransportFailureIT` | 5 | Deterministic backend transport failures with a raw-socket backend: connection refused, reset (TCP RST) before the response on a new and on a pooled keep-alive connection, and closed (FIN) before the response all give the same `503 UPSTREAM_UNAVAILABLE` Problem Details without backend details, logged as `UPSTREAM_UNAVAILABLE` and never as an unexpected error; a reset after the status and first bytes were sent is not rewritten (the client receives the backend's `200` and a truncated body, no Problem Details) |
| `AdminServiceApplicationIT` | 5 | Full admin context: all 9 migrations applied, Hibernate schema validation, Hikari pool, Redis connectivity, admin users as the only user store |
| `RepositoryIT` | 13 | Repositories, constraint enforcement, cascades, `NULLS NOT DISTINCT`, all 18 request outcomes, error translation |
| `AdminAuthenticationIT` | 13 | Login and `/me` over real HTTP; case-insensitive usernames; identical errors for unknown, disabled and wrong-password logins; lockout after 5 failures without extension; correct password on the 5th attempt; 20 concurrent failures giving exactly 5 BCrypt checks (4 × `401`, 16 × `429`); only login public, no actuator on the API port; no secrets or raw usernames in logs |
| `LoginBodySizeLimitIT` | 51 | 2 KB body limit through embedded Tomcat on 8 spellings of the login path (plain and percent-encoded), with declared `Content-Length` and chunked bodies; `413` before the body is parsed; normal logins still work; look-alike paths never reach login |
| `LoginAttemptServiceIT` | 5 | The attempt-reservation Lua script on Redis 8: stops at the threshold, does not extend the lock, reset, expiry, 50 parallel reservations |
| `LoginRateLimiterIT` | 5 | The per-IP throttle script: limit and `Retry-After`, shared counter for equivalent addresses, window expiry, atomic counting, Redis down |
| `LoginIpThrottleIT` | 2 | Per-IP throttle end to end; a spoofed `X-Forwarded-For` header gets no new allowance |
| `AdminLockoutExpiryIT` | 2 | Lockout and the failure window expire (short test durations) |
| `RedisUnavailableLoginIT` | 1 | Login returns `503` within seconds when Redis stops |
| `BootstrapAdminIT` | 3 | Bootstrap administrator creation, idempotence and no credentials in logs |
| `BootstrapStartupFailureIT` | 2 | Startup fails with a clear error when bootstrap credentials are missing or the password is invalid, without revealing the values |
| `AnalyticsApiIT` | 9 | Phase 9 analytics over real HTTP and PostgreSQL: exact totals, success/failure, rate-limited and degraded counts, latency avg/min/max, status and outcome distributions, hourly and minute time series (with empty buckets), top clients and services including a deleted client; rows just outside the range excluded; client and service reports and `404`s; error report; paging without gaps or overlaps and every filter; `401` without a token, `VIEWER` and `ADMIN` allowed, other methods refused; 23 invalid or injection-like parameters → `400` without internals; 32 concurrent readers; statement timeout cancelled as a transient failure |
| `AdminManagementIT` | 8 | Phase 10 for admin-service over real HTTP: public probes status only; `401` without the token, with a wrong token, another scheme or an admin JWT; detailed health with the token (readiness = `readinessState` + `db`); other endpoints and methods `404`; admin API not reachable on the management port, actuator not on the API port; login attempts and configuration announcements counted; the complete scrape checked for label names and sensitive values; Redis paused → still ready; PostgreSQL paused → readiness `503` (status only), liveness `200`, ready again afterwards |
| `ManagementApiIT` | 14 | Management API over real HTTP: full client/service/grant/policy/key workflow; API key returned once and stored only as `HMAC-SHA256(pepper, key)`; another client's key gives `404`; `VIEWER` writes give `403` and change no row; duplicates (case-insensitive names, path prefixes, grants, `NULLS NOT DISTINCT` scopes) give `409`; stale version gives `409`; client deletion cascades; SSRF refusals on create and update; missing references give `422`; pagination; Redis events after commit with increasing versions and none after a rollback; OpenAPI document requires a token |

Known harmless output: test JVMs print
`Sharing is only supported for boot loader classes because bootstrap classpath has been appended`.
This comes from attaching the Mockito agent.


---

## Appendix D. Detailed project directory structure

The module and package layout with the purpose of each package, previously in the README; §13 describes the
modules.


```text
Scalable-API-Gateway-Rate-Limiting/
├── pom.xml                      Parent POM: versions, Enforcer, Surefire/Failsafe settings
├── mvnw, mvnw.cmd, .mvn/        Maven Wrapper 3.3.4 (downloads Maven 3.9.16 and checks its SHA-256)
├── docs/
│   ├── architecture.md          Approved system architecture (requirements, design, roadmap, limitations)
│   ├── architecture-diagram.md  Component and flow diagrams with implementation status
│   ├── database.md              Schema, relationships, migrations, error handling, pooling
│   ├── observability.md         Management ports, probes, metric catalogue, Prometheus (Phase 10)
│   ├── deployment.md            Docker Compose deployment, secrets, Nginx, E2E tests, troubleshooting (Phase 11)
│   ├── performance.md           Benchmarks, bottlenecks, optimizations and recommendations (Phase 12)
│   ├── failure-drills.md        Redis, PostgreSQL, gateway and backend failures under load, and recovery
│   └── compatibility.md         Verified dependency versions and container images
├── deploy/                      Docker Compose deployment (Phase 11)
│   ├── compose.yml              Services, three networks, secrets, healthchecks, hardening
│   ├── compose.loadtest.yml     Overlay adding the k6 load generator (Phase 12)
│   ├── .env.example             Non-secret settings (addresses, subnets, ports, secrets folder path)
│   ├── generate-secrets.ps1     Writes random secrets outside the repository and OneDrive
│   ├── nginx/                   nginx.conf.template: reverse proxy and load balancer
│   ├── postgres/                01-roles.sh (roles) and grants.sql (gateway table privileges)
│   └── redis/                   redis.conf: ACL file, AOF persistence, noeviction
├── e2e-tests/                   End-to-end tests against the Compose deployment (profile -Pe2e)
├── load-tests/                  k6 scenarios, shared harness and run-load-test.ps1 (Phase 12; results git-ignored)
├── gateway-common/              Plain Java shared by both services (no Spring)
│   └── src/main/java/.../common/
│       ├── model/               Shared enums and RateLimitBounds
│       ├── apikey/              API key generator and HMAC-SHA256 hasher
│       ├── ssrf/                UrlSafetyPolicy, CIDR blocks, IP literal parsing
│       └── event/               Config-change event contract (Redis channel and version key)
├── gateway-service/             Data plane: Spring Cloud Gateway (WebFlux) + R2DBC
│   ├── src/main/resources/ratelimit/token_bucket.lua   The token-bucket script (Phase 8)
│   └── src/main/java/.../gateway/
│       ├── auth/                API-key authentication, credential/grant caches, failed-attempt
│       │                        throttle, service access filter (Phase 7)
│       ├── events/              Config-change subscriber and version poll (Phase 7)
│       ├── clientcontext/       API-key credential and access-grant read models + repositories
│       ├── routing/             Routes from backend_services, refresh, retry/circuit-breaker settings,
│       │                        forwarded-header and raw-query filters (Phase 6)
│       ├── ssrf/                Connection-time SSRF check: validating DNS resolver, no redirects (Phase 6)
│       ├── web/                 Request id + per-request log line, error boundary, Problem Details (Phase 6)
│       ├── config/              Gateway security filter chains (Phase 6, API key chain Phase 7)
│       ├── ratelimit/           Token-bucket limiter, policy store and resolution, rate-limit filter (Phase 8)
│       ├── logging/             Request-log recorder, bounded buffer, batched writer, UUIDv7 (Phase 9)
│       └── shared/persistence/  R2DBC row-reading helpers
├── admin-service/               Control plane: Spring MVC + JPA + Flyway
│   ├── src/main/java/.../admin/
│   │   ├── adminuser/ client/ apikey/ backendservice/ access/ ratelimit/ requestlog/
│   │   │                        One package per feature: JPA entity, repository and (Phase 5) the
│   │   │                        management controller, service and request/response DTOs
│   │   │                        (adminuser/ also creates the bootstrap administrator)
│   │   ├── auth/                Login endpoint and service, attempt reservation, IP throttle, BCrypt slots
│   │   ├── security/            Spring Security, JWT, settings, body limit, log identifiers
│   │   ├── event/               After-commit publishing of config-change events to Redis
│   │   ├── analytics/           Read-only analytics API over request_logs (Phase 9)
│   │   ├── config/              OpenAPI description
│   │   └── shared/              persistence/ (base entity, error translation), web/ (management error
│   │                            handler, pagination, exceptions), config/, security/, time/, validation/
│   └── src/main/resources/
│       ├── application.yml
│       ├── db/migration/        Flyway migrations V1–V9
│       └── scripts/             Redis Lua scripts: login attempt reservation and per-IP login throttle
├── demo-backend/                Sample backend: echo, status, delay, failure, redirect and orders endpoints
│                                (each service module also has a Dockerfile and .dockerignore, Phase 11)
└── scripts/
    ├── demo-gateway-auth.ps1    Local end-to-end demonstration of authentication and access control
    ├── demo-rate-limiting.ps1   Local demonstration of rate limiting with two gateway instances
    ├── demo-request-logs.ps1    Local demonstration of request-log persistence and the analytics API
    └── demo-observability.ps1   Local demonstration of management ports, health probes and metrics
```

`.../` stands for `com/richasingh/apigateway`. Every module has tests under `src/test/java` that mirror the
main packages.
