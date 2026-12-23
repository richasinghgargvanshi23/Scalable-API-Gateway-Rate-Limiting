# Scalable API Gateway & Rate Limiting System — Architecture

**Project owner:** Richa Singh
**Status:** Approved (Phase 1, Revision 2 + technology decision Option A), 2026-12-21
**Implementation status:** Phases 1–7 of 12 implemented and tested: architecture, scaffold, database layer,
admin authentication, management API, gateway routing and resilience, and gateway API-key authentication with
service-level access control. Sections describing later phases are **design, not implementation**. See §15 and the
[README](../README.md#11-current-implementation-status).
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
