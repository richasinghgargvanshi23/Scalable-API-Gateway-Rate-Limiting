# Scalable API Gateway & Rate Limiting System — Architecture

**Project owner:** Richa Singh
**Status:** Approved (Phase 1, Revision 2 + technology decision Option A), 2026-12-21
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
| Backend connection refused / circuit open | `503` | `UPSTREAM_UNAVAILABLE` |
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
| Nginx load balancer | Distributes traffic across gateway instances; TLS termination point in production. |
| Gateway instances (×N) | Request context & logging, authentication, authorization, rate limiting, routing, resilience. Stateless. |
| Admin service | CRUD for clients/keys/services/limits/grants, admin login, log queries, config-change events. |
| Redis | Token bucket state, auth-failure counters, login lockout counters, config events + version counter. |
| PostgreSQL | Source of truth for configuration and admin users; request log storage. |
| Demo backends | Sample services with normal, slow and failing endpoints. |
| Prometheus (+ optional Grafana) | Metrics scraping and dashboards. |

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

### 4.3 Outcomes
`SUCCESS`, `UPSTREAM_CLIENT_ERROR`, `UPSTREAM_ERROR`, `AUTH_MISSING`, `AUTH_INVALID`, `CLIENT_SUSPENDED`,
`AUTH_THROTTLED`, `FORBIDDEN_SERVICE`, `ROUTE_NOT_FOUND`, `RATE_LIMITED`, `RATE_LIMIT_UNAVAILABLE`,
`UPSTREAM_TIMEOUT`, `UPSTREAM_UNAVAILABLE`, `SSRF_BLOCKED`, `CLIENT_ABORTED`, `GATEWAY_ERROR`.

### 4.4 Log sinks
1. **Structured application log (always written):** one JSON line per request (Spring Boot structured logging,
   ECS format). JSON escaping prevents CR/LF log injection.
2. **PostgreSQL (best effort, analytics):** bounded in-memory buffer → batched R2DBC insert (500 rows or 1 s).
   On overflow the oldest records are dropped and `gateway.request_logs.dropped` is incremented; the gateway
   never blocks or runs out of memory because of logging.

### 4.5 Sensitive data policy
The log record is an allowlisted record type with only: `requestId`, `timestamp`, `method`, `path`, `routeId`,
`serviceId`, `clientId`, `apiKeyId`, `status`, `outcome`, `latencyMs`, `clientIp`, `gatewayInstance`,
`rateLimitDegraded`.

| Never logged | Enforcement |
|---|---|
| `X-API-Key` (valid or invalid, not even a prefix) | No header fields in the record; only `apiKeyId` after successful auth |
| `Authorization` / JWT, cookies | Same; admin-service request-detail logging disabled |
| Query strings | `path` = raw path only, truncated to 2048 chars |
| Bodies | Never read for logging |
| Client-supplied `X-Request-Id` | Accepted only if a valid UUID, otherwise replaced |

Test: a table-driven integration test covers every row of §1.5 and asserts exactly one record with the
expected status/outcome, and that no record or captured application log line contains the raw API key, JWT
or query-string secret.

---

## 5. Rate limiting architecture

### 5.1 Token Bucket
A bucket holds at most **C** tokens and refills at **R tokens per period P**. Each request consumes one token;
no token → reject. Refill is computed lazily from elapsed time (no background timer): O(1) time and memory.
Over any window T at most **C + ⌊T·R/P⌋** requests are admitted.

Example: C = 20, R = 100 per 60 s → bursts of 20, sustained ≈ 100/min.

### 5.2 Policy resolution (first match wins)
1. (client, service) 2. (client, any service) 3. (any client, service) 4. global default from configuration.
All policies are cached in memory on every gateway instance and refreshed by events.

### 5.3 Why Redis + Lua
Shared Redis state makes limits global across instances. A GET-then-SET implementation races
(two instances read 1 token, both allow). Alternatives: `WATCH/MULTI/EXEC` (aborts under contention),
distributed locks (several round trips). A **Lua script executes atomically** in Redis's single command
thread — one round trip, no lock. Scripts are loaded once and invoked with `EVALSHA`.

### 5.4 Fixed-point script
Redis converts Lua numbers to strings with 14 significant digits, so fractional token counts would drift.
State is stored as **integer milli-tokens**; Lua doubles represent integers exactly up to 2⁵³. Database
constraints keep every intermediate value below that bound: `burst_capacity ≤ 100000`,
`replenish_tokens ≤ 100000`, `replenish_period_seconds ≤ 3600` (worst case ≈ 3.6×10¹⁴).

```lua
-- KEYS[1] bucket; ARGV: capacity, replenish_tokens, period_ms, requested, now_override_ms ('' in production)
local S = 1000
local cap, repl = tonumber(ARGV[1]) * S, tonumber(ARGV[2]) * S
local period, req = tonumber(ARGV[3]), tonumber(ARGV[4]) * S
local now
if ARGV[5] ~= '' then now = tonumber(ARGV[5])
else local t = redis.call('TIME'); now = t[1] * 1000 + math.floor(t[2] / 1000) end

local st = redis.call('HMGET', KEYS[1], 't', 'ts')
local tokens = tonumber(st[1]) or cap
local ts = tonumber(st[2]) or now
local full_ms = math.ceil(cap * period / repl)              -- ms to refill from empty
local elapsed = math.min(math.max(0, now - ts), full_ms)    -- clamp: clock going backwards / long idle
tokens = math.min(cap, tokens + math.floor(elapsed * repl / period))

local allowed, retry_ms = 0, 0
if tokens >= req then tokens = tokens - req; allowed = 1
else retry_ms = math.ceil((req - tokens) * period / repl) end

redis.call('HSET', KEYS[1], 't', tokens, 'ts', now)
redis.call('PEXPIRE', KEYS[1], full_ms * 2 + 1000)
return { allowed, math.floor(tokens / S), retry_ms }
```

- Uses **Redis server time** (`TIME`) in production: one clock for all instances, no clock skew.
- Flooring loses at most 1 milli-token per call: the limiter can under-admit marginally, never over-admit.
- `now_override_ms` is always `''` in production (asserted by a unit test); tests pass a frozen time, so the
  **same script** that runs in production is tested deterministically.
- Single key per call → Redis Cluster compatible.

### 5.5 Concurrency
Within an instance, Netty event loops multiplex requests and Lettuce pipelines commands without blocking.
Across instances, all scripts for a key execute serially in Redis (linearizable per key) in microseconds.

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

### 5.7 Deterministic test suite (C = capacity, R/P = refill rate, N = concurrent requests)

| Test | Setup | Assertion |
|---|---|---|
| T1 frozen time, 2 instances | 2 separate Redis connection factories, N = 3C virtual threads released by a latch at `now = T` | allowed = **C exactly**, rejected = 2C |
| T2 frozen refill | After T1 (state = 0), N₂ requests at `T + Δ` | allowed = **min(N₂, ⌊Δ·R/P⌋)** exactly |
| T3 real time bound | Fresh key, Redis `TIME` before (t₀) and after (t₁) | **min(N, C) ≤ allowed ≤ C + ⌊(t₁−t₀)·R/P⌋** |
| T4 real time exact | R/P = 1 token/hour, test < 60 s | allowed = **C exactly** |
| T5 reference model | Seeded random event sequences vs pure-Java integer model | identical results at every step |
| T6 edge cases | clock backwards, long idle, capacity lowered, requested > C | clamps hold |
| T7 why atomicity | Naive GET/SET limiter with a scripted interleaving | deterministically over-admits |
| T8 two app contexts | 2 gateway contexts, shared Testcontainers Redis/PostgreSQL, 3C alternating requests | 200s = **C exactly**, 429s = 2C, both instances served allowed requests |

---

## 6. Redis failure handling
- Per-service `rate_limit_fail_mode` (`OPEN` | `CLOSED`); default from `apigw.ratelimit.default-fail-mode=OPEN`;
  sensitive services use `CLOSED`.
- Failures: connection refused/reset, Lettuce command timeout (~100 ms) with an outer Reactor `timeout()`,
  script errors (also counted as errors).
- A Resilience4j circuit breaker around Redis avoids paying the timeout on every request during an outage.
- **Fail-open:** allow, log `rateLimitDegraded=true`, omit `X-RateLimit-Remaining`, metric
  `gateway.ratelimit.decisions{outcome="fail_open"}`.
- **Fail-closed:** `503` Problem Details, `Retry-After: 5`, outcome `RATE_LIMIT_UNAVAILABLE`.
- The per-IP auth throttle always fails open. Gateway readiness does not depend on Redis.
- Tests: unit tests with mocked Redis (errors, virtual-time timeouts, circuit states); Testcontainers tests that
  `pause` Redis (hang) and `stop` it (refused), asserting both modes, metrics, log outcomes and **recovery**
  after unpause/restart.

---

## 7. Authentication and security

### 7.1 API keys
- Format `agw_` + Base64URL(32 bytes from `SecureRandom`) — 256 bits of entropy; the prefix helps secret scanners.
- `key_prefix` (8 chars) stored for display only; full key shown **once**.
- Stored value: `HMAC-SHA256(pepper, key)` (64 hex chars, unique index). The pepper is an environment secret,
  never stored in the database.
- Not BCrypt: keys are high-entropy (brute force already infeasible), BCrypt would add ~50–100 ms per request
  and cannot be used for indexed lookups. Admin passwords are low-entropy and **do** use BCrypt.

### 7.2 Validation flow
1. Missing/malformed → 401 without any I/O.
2. HMAC → in-memory cache (Caffeine) → on miss one indexed R2DBC query (`api_keys` ⋈ `clients`).
3. Checks: key `ACTIVE`, not expired, client `ACTIVE`; service access checked after route match (§4.2).
4. `ClientPrincipal` in the reactive `SecurityContext`.
5. Negative cache (~30 s) for unknown hashes; per-IP failed-auth counter in Redis.

### 7.3 Revocation and cache invalidation

| Layer | Mechanism | Latency |
|---|---|---|
| 1 Pub/sub | Admin publishes `API_KEY_REVOKED{keyId, hash, version}` **after commit** (`@TransactionalEventListener(AFTER_COMMIT)`) | ms |
| 2 Version poll | Admin `INCR apigw:config:version`; gateways poll every **P = 5 s**; a change clears key/client caches and reloads config | ≤ P |
| 3 Re-subscription | Lettuce pub/sub reconnect → full cache clear | on reconnect |
| 4 Cache TTL | Caffeine `expireAfterWrite` = **30 s**; reload from PostgreSQL; `max-stale-on-db-failure = 0` by default (auth fails with 503 rather than serving stale entries) | ≤ TTL |
| Race guard | Generation stamp: a load finishing under an older generation is discarded | — |
| Startup order | Subscribe first, then load configuration | — |

**Maximum stale-key window** (from revocation commit t_r):

| Situation | Revoked key may still be accepted until |
|---|---|
| Event delivered | t_r + propagation (ms) |
| Event missed, Redis reachable | t_r + P (5 s) |
| Redis unreachable, PostgreSQL reachable | t_r + TTL (30 s) |
| Admin crashes between commit and publish | t_r + TTL (30 s) |
| Redis and PostgreSQL unreachable | fails closed after TTL; with `max-stale-on-db-failure = X`: t_r + TTL + X |

**Guaranteed bound with defaults: 30 s; typical missed-event bound: 5 s.**

Tests (two gateway contexts, real Redis/PostgreSQL): normal propagation < 1 s on both; instance B's pub/sub
killed (`CLIENT KILL TYPE pubsub`) → B rejects within P; Redis stopped (test TTL 2 s) → both reject within
TTL; in-flight load race discarded; same for client suspension.

### 7.4 Administrative authentication
- `POST /api/v1/auth/login` → BCrypt check → 15-minute JWT (HS256, secret from environment) validated with
  Spring Security's resource-server support (Nimbus). Stateless.
- CSRF disabled deliberately: bearer tokens are not sent automatically by browsers.
- Lockout: 5 failures → 15 minutes (Redis counter + `admin_users` row).
- Bootstrap admin created from `BOOTSTRAP_ADMIN_USERNAME` / `BOOTSTRAP_ADMIN_PASSWORD` environment variables.

### 7.5 Security controls

| Control | Where |
|---|---|
| RBAC (`ADMIN` write, `VIEWER` read, `@PreAuthorize`) | admin-service |
| Client → service access grants | gateway |
| Strip `X-API-Key` and spoofed `X-Client-Id` before forwarding | gateway |
| Generic 401 messages | gateway |
| Bean Validation on admin DTOs; parameterised queries only | both |
| SSRF policy (§8) | both |
| Trusted-proxy client IP resolution (`XForwardedRemoteAddressResolver.maxTrustedIndex(1)`) | gateway |
| Actuator on a separate management port; only `/health` public | both |
| Least-privilege DB users (gateway: `SELECT` config, `INSERT` request_logs) | PostgreSQL |
| Secrets only via environment variables; non-root containers | deployment |
| Never log keys, passwords, JWTs | both |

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

The Compose profile allows only the dedicated backend network subnet; gateway, Redis and PostgreSQL live on
other networks.

### 8.2 Enforcement points

| Point | Protects against |
|---|---|
| Admin create/update of a backend service | Mistakes and obvious attacks (immediate 400) |
| Gateway route load/refresh | Rows inserted directly into the database; policy changes |
| **Gateway connection time** (custom resolver wrapper on the Reactor Netty `HttpClient`) | **DNS rebinding** — the validated address is the one connected to (no second lookup); blocked → 502 `SSRF_BLOCKED` |

Redirects are never followed. Path traversal is rejected by Spring Security's request firewall (WebFlux
defaults verified during implementation).

### 8.3 Tests
Parameterised table of ~50 URLs (including obfuscated and IPv6-embedded forms); fake resolver returning a
public then a loopback address; end-to-end rebinding test expecting 502 `SSRF_BLOCKED`.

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
`client_ip INET`; `gateway_instance VARCHAR(64)`; `created_at TIMESTAMPTZ`.
Indexes: `(client_id, created_at DESC)`, `(service_id, created_at DESC)`, `(outcome, created_at)`,
**BRIN `(created_at)`**. **No foreign keys by design** — logs are historical facts that must survive deletion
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
| `apigw:rl:{clientId}:{serviceId}` | Hash `{t, ts}` (milli-tokens, ms) | Token bucket | 2 × full refill time + 1 s |
| `apigw:authfail:{ip}` | Counter | Per-IP failed API key attempts | 60 s |
| `apigw:adminlogin:{username}` | Counter | Admin login lockout | 15 min |
| `apigw:keyused:{keyId}` | String (`SET NX EX`) | Throttles `last_used_at` updates | 300 s |
| `apigw:config:version` | Counter | Config version for missed-event detection | none |
| `apigw:config-events` | Pub/sub channel | `ROUTES_CHANGED`, `API_KEY_REVOKED`, `CLIENT_CHANGED`, `RATE_LIMITS_CHANGED`, `ACCESS_CHANGED` | — |

- Counters with expiry use a small Lua script so `INCR` and `EXPIRE` are atomic.
- Scripts are O(1), touch only `KEYS[]`, and are invoked via `EVALSHA` (with `NOSCRIPT` fallback).
- Every bucket key has a TTL; an expired bucket behaves exactly like a full one. Redis runs with `maxmemory`
  and `volatile-ttl` eviction.
- Production HA: Sentinel or managed Redis; asynchronous replication means a failover may reset buckets.

---

## 11. Multi-instance deployment
- Two explicitly named services `gateway-1` and `gateway-2` (one YAML anchor, separate `GATEWAY_INSTANCE_ID`)
  — open-source Nginx resolves upstream hostnames only at startup, so explicit services are reproducible.
- Nginx upstream round-robin with `max_fails=3 fail_timeout=10s` and keep-alive; gateways have no published
  host ports.
- Networks: `edge` (Nginx ↔ gateways), `backend` (gateways ↔ demo backends; the only SSRF-allowlisted subnet),
  `data` (services ↔ Redis/PostgreSQL).
- Healthchecks with `depends_on: condition: service_healthy`; Nginx access log records `$upstream_addr`;
  instance IDs are not exposed to clients.
- **E2E proof (`-Pe2e`):** Testcontainers `ComposeContainer` starts the real compose file; with capacity C and a
  negligible refill, 3C requests through Nginx give exactly C × 200 and 2C × 429, and the per-instance log
  summary shows both instances served traffic. Failover: stop `gateway-1` mid-run; limits remain exact.
- Manual demo: `load-tests/k6/shared-limit.js`.

---

## 12. Scalability and single points of failure
- Stateless gateways scale horizontally; admin-service is stateless (JWT) as well.
- Hot path: memory lookups + one `EVALSHA` + backend call + asynchronous log write.
- Redis limits: single-node throughput ceiling (shard with Redis Cluster; single-key scripts), network round
  trip, hot keys; mitigated by HA and fail-open.
- Database: off the hot path; batched log writes; future monthly partitioning and read replicas.

| Component | SPOF? | Mitigation |
|---|---|---|
| Nginx | Yes in the demo | Multiple instances / managed LB |
| Gateway | No | N instances |
| Redis | Yes in the demo | Sentinel/Cluster; fail-open |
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
  `ratelimit`, `requestlog`, `event`, `shared`; Flyway migrations in `src/main/resources/db/migration/`.
- Deployment files in `deploy/` (Compose, Nginx, PostgreSQL init, Prometheus); load tests in `load-tests/`.

---

## 14. Testing strategy

| Level | Tools | Focus |
|---|---|---|
| Unit | JUnit Jupiter 6, Mockito, `StepVerifier` | Policy resolution, key handling, error mapping, SSRF parsing |
| Integration | `@SpringBootTest`, Testcontainers (PostgreSQL 18, Redis 8.10) | Constraints, Lua, migrations, event propagation |
| API | `WebTestClient`, `MockMvc` | Status codes, headers, roles, logging contract |
| Concurrency | Latches, virtual threads, 2 Redis clients, 2 app contexts | §5.7 |
| Failure | Container pause/stop, stub backend, fake resolver | §6, §7.3, §8.3 |
| Performance | k6 against Compose | Overhead, scaling, limit accuracy under load |

Unit tests run with Surefire (`*Test`); container-based tests are `*IT` and run with Failsafe (`mvnw verify`).
Results are reported only as actually measured.

---

## 15. Development roadmap

| Phase | Scope |
|---|---|
| 1 | Architecture (this document) |
| 2 | Maven multi-module scaffold, wrapper, BOMs, entry points, smoke tests, docs |
| 3 | Flyway schema, JPA entities, repository tests (constraints proven) |
| 4 | Admin authentication (BCrypt, JWT, roles, lockout, bootstrap admin) |
| 5 | Admin management APIs, key generation/revocation, SSRF validation at write time, after-commit events, OpenAPI |
| 6 | Gateway routing & resilience, demo backend endpoints, **logging boundary + error boundary**, connection-time SSRF resolver, no redirects |
| 7 | Gateway authentication, service access filter, caches, four-layer revocation + multi-instance tests |
| 8 | Fixed-point Lua token bucket, policy resolution, headers, fail-open/closed, tests T1–T8 |
| 9 | Request log persistence (batched writer, drop metric) and analytics API |
| 10 | Observability (metrics, health groups, management port, Prometheus) |
| 11 | Docker images, Compose with 2 gateways + Nginx + 3 networks, `-Pe2e` tests |
| 12 | Performance tests, failure drills, README, ADRs |

Each phase begins with purpose, architecture, workings and risks, and waits for the owner's approval.

---

## 16. Known limitations
1. Log persistence to PostgreSQL is best effort (overflow, crash, database outage); the structured application
   log is the reliable trail. Improvement: Redis Streams / durable queue.
2. Requests rejected before the application (malformed HTTP, oversized headers, Nginx failures) appear only in
   Nginx logs.
3. Revocation is bounded (30 s worst case with defaults), not instantaneous; admin crash between commit and
   publish relies on TTL. Improvement: transactional outbox.
4. Fail-open means no rate limiting during a Redis outage. Improvement: local fallback limiter (limit ÷ N).
5. Redis failover can reset buckets; a forward clock jump on a new primary grants extra refill (backward jumps
   are clamped).
6. Milli-token flooring under-admits by at most 0.001 tokens per call (safe direction).
7. SSRF protection depends on a correctly narrow allowlist; it does not protect against an allowlisted backend
   that is itself an open proxy; special-purpose IP ranges need maintenance.
8. Circuit-breaker state is per instance.
9. Nginx, Redis and PostgreSQL are single instances in Compose; HA is documented, not demonstrated.
10. Performance numbers from Docker Desktop on a laptop are indicative only.
11. Logged paths may contain personal data; optional mitigation: log the route template.
