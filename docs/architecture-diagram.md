# Architecture Diagram: Scalable API Gateway & Rate Limiting System

> ⚠️ **This document describes the architecture and marks the implementation status of each part. Everything drawn is implemented; a few properties and the items listed under "Not implemented" below are not.**
>
> **Implemented and tested so far (Phases 1–11; Phase 11 complete and closed on 2026-12-22).** Phase 12
> (performance testing, 2026-12-23) added no component or connection, so the diagrams are unchanged; its k6 load
> generator runs only in a separate test project ([performance.md](performance.md)).
> Implemented:
>
> - the PostgreSQL schema and Flyway migrations,
> - the PostgreSQL persistence layers of **both** services (admin-service with JPA, gateway-service with R2DBC),
> - Redis connectivity from both services,
> - **admin authentication in admin-service:** login with BCrypt, 15-minute JWT access tokens, roles in tokens,
>   Redis attempt reservation and lockout, per-IP login throttle, BCrypt concurrency limit, login body limit
>   and the bootstrap administrator (see §4.1),
> - **the admin management API (Phase 5):** clients, API keys, backend services, access grants and rate-limit
>   policies with `ADMIN`/`VIEWER` authorization, write-time SSRF validation, OpenAPI documentation, and
>   publishing of config-change events to Redis after commit (see §4.2),
> - **gateway routing and resilience (Phase 6):** routes loaded from `backend_services`, proxying to backends
>   with per-service timeouts, retries for `GET`/`HEAD`, a circuit breaker per route, Problem Details errors,
>   one log line per request, connection-time SSRF validation, no redirects, route reload on `ROUTES_CHANGED`,
>   and the demo-backend endpoints.
>
> - **gateway API-key authentication and access control (Phase 7):** `X-API-Key` checked by HMAC lookup with
>   caching, trusted `X-Client-Id`, a grant required per backend service, changes propagated to every gateway
>   instance through events, a version poll and cache expiry, and a shared failed-attempt throttle.
>
> - **distributed rate limiting (Phase 8):** a token-bucket Lua script in Redis shared by all gateway instances,
>   policies from `rate_limit_configs` with precedence and live updates, `429` with `Retry-After` and
>   `X-RateLimit-*` headers, and per-service fail-open / fail-closed when Redis is unavailable (see §5).
>
> - **request-log persistence and analytics (Phase 9):** every gateway request (except `GET /actuator/health`)
>   stored in `request_logs` through a bounded in-memory buffer and an asynchronous, batched, idempotent
>   R2DBC writer (best effort, at most once), and read-only analytics endpoints in admin-service.
>
> - **observability (Phase 10):** a separate management port per service (gateway 9080, admin-service 9081)
>   with public status-only liveness/readiness probes and token-protected Prometheus metrics and detailed
>   health; metrics with bounded labels only ([observability.md](observability.md)).
>
>
> - **deployment (Phase 11):** Docker images, a Docker Compose deployment with Nginx in front of `gateway-1` and
>   `gateway-2` on three isolated networks, least-privilege PostgreSQL roles, a locked-down persistent Redis,
>   file-based secrets, the gateway's trusted-proxy client address, and 34 end-to-end tests against the
>   deployment, all verified on Docker Desktop for Windows (see diagram C and [deployment.md](deployment.md)).
>
> **Not implemented:** a deployed Prometheus server, dashboards and alerts, TLS, high availability of Nginx,
> Redis and PostgreSQL, and validation in a real production environment. For the current status, see the
> [README](../README.md).

Sources: [architecture.md](architecture.md) §2–§11 and the project README.

## 1. Component diagrams

The architecture is shown in three complementary diagrams:

- **A** shows the API request path.
- **B** shows the shared infrastructure and the control plane.
- **C** shows the Docker Compose deployment: containers, networks and published ports (Phase 11).

Arrow numbers 1–6 follow the order of one API request. Diagram A shows arrows 1, 2 and 5, and diagram B shows
arrows 3, 4 and 6.

How the arrows map to the steps in §3:

| Arrow | Request flow in §3 |
|---|---|
| 1 | step 1 |
| 2 | step 2 |
| 3. Key lookup | step 3 |
| 4. Rate-limit check | step 5 |
| 5. Proxy | step 6 |
| 6. Batched request-log insert | step 7 |

Step 4 in §3, route matching and the access check, happens inside the gateway and has no arrow.

### Status legend (applies to all diagrams)

```mermaid
flowchart TB
    L1["Implemented and tested"]
    L2["Partly implemented"]
    L3["Planned"]

    classDef done fill:#d8f3dc,stroke:#2d6a4f,color:#081c15,stroke-width:2px
    classDef partial fill:#fff3bf,stroke:#b08900,color:#3d2c00,stroke-width:2px
    classDef planned fill:#f1f3f5,stroke:#868e96,color:#212529,stroke-width:2px,stroke-dasharray:6 4

    class L1 done
    class L2 partial
    class L3 planned
```

The same colours apply to arrows:

- **solid green:** implemented and tested,
- **solid amber:** partly implemented (the arrow label says what is tested and what is planned),
- **dashed grey:** planned.

Section 2 gives the exact status of each component.

### A. API request path (implemented)

> **IMPLEMENTED.** Since Phase 11 clients reach the gateways through Nginx (arrows 1 and 2) in the Docker Compose
> deployment. A gateway instance checks the API key and the client's grant (Phase 7) and the client's rate limit
> (Phase 8), then routes and proxies the request to the backend (arrow 5, Phase 6).

```mermaid
%%{init: {"flowchart": {"nodeSpacing": 70, "rankSpacing": 80}}}%%
flowchart TB
    C["API clients<br/>X-API-Key header"]

    subgraph EDGE["edge network"]
        LB["Nginx<br/>load balancer"]
    end

    subgraph GW["Gateway tier (N instances)"]
        G1["gateway-1<br/>Spring Cloud Gateway"]
        G2["gateway-2<br/>Spring Cloud Gateway"]
    end

    subgraph BACK["backend network"]
        B1["Backend service A"]
        B2["Backend service B"]
    end

    C -->|"1. request + API key"| LB
    LB -->|"2. round-robin"| G1
    LB -->|"2. round-robin"| G2
    GW -->|"5. proxied request<br/>API key removed"| BACK

    classDef done fill:#d8f3dc,stroke:#2d6a4f,color:#081c15,stroke-width:2px
    classDef partial fill:#fff3bf,stroke:#b08900,color:#3d2c00,stroke-width:2px
    classDef planned fill:#f1f3f5,stroke:#868e96,color:#212529,stroke-width:2px,stroke-dasharray:6 4

    class B1,B2 done
    class G1,G2 done
    class C done
    class LB done

    linkStyle 0,1,2,3 stroke:#2d6a4f,stroke-width:2px
```

- Arrow 5 is green: proxying is implemented and tested end to end against the real demo-backend (Phase 6).
  `X-API-Key` and client-supplied `X-Client-Id` are removed, `X-Request-Id` is added and `X-Client-Id` is set
  to the authenticated client (Phase 7).
- The client node is green: API clients are authenticated by `X-API-Key` (Phase 7).
- Arrows 1 and 2 are green (Phase 11):
  - Nginx accepts the request on `127.0.0.1:8080` and spreads requests round-robin over both gateways;
  - it replaces `X-Forwarded-For` with the real client address, which the gateways trust only from Nginx;
  - it retries on the other gateway only after a connection failure or timeout.

  Spreading, failover and recovery are E2E-tested.
- The gateway nodes are green: routing, resilience, error handling, connection-time SSRF checks,
  authentication, access checks, rate limiting, request-log persistence (Phase 9) and observability (Phase 10)
  work, and both instances run behind Nginx in the Compose deployment (Phase 11).
- The edge and backend boxes are the Compose networks of the same names. The backend network is internal, and
  only the demo-backend's address is an allowed target.
- The backend nodes are green as far as the demo-backend goes: it provides the endpoints used by the tests.
- The proxy arrow goes from the gateway tier to the backend network as a whole: any gateway instance can reach
  any backend service.

### B. Shared infrastructure and control plane

```mermaid
%%{init: {"flowchart": {"nodeSpacing": 90, "rankSpacing": 100}}}%%
flowchart TB
    subgraph GW["Gateway tier (N instances)"]
        G1["gateway-1<br/>Spring Cloud Gateway"]
        G2["gateway-2<br/>Spring Cloud Gateway"]
    end

    subgraph DATA["data network"]
        R[("Redis")]
        PG[("PostgreSQL")]
    end

    ADM["admin-service<br/>Spring MVC + JPA"]
    ADMIN_USER["Administrator<br/>Bearer JWT"]

    GW <-->|"4. Rate-limit check (Lua token bucket)<br/>config events + version poll + auth throttle<br/>implemented and tested"| R
    GW <-->|"3. Key + grant lookup<br/>cached, implemented and tested"| PG
    GW -->|"6. Batched request-log insert<br/>bounded buffer, async, idempotent<br/>implemented and tested"| PG
    R <-->|"Login lockout + IP throttle<br/>config events published after commit<br/>implemented and tested"| ADM
    PG <-->|"JDBC / JPA / Flyway"| ADM
    ADM <-->|"Login + JWT<br/>management API<br/>implemented and tested"| ADMIN_USER

    classDef done fill:#d8f3dc,stroke:#2d6a4f,color:#081c15,stroke-width:2px
    classDef partial fill:#fff3bf,stroke:#b08900,color:#3d2c00,stroke-width:2px
    classDef planned fill:#f1f3f5,stroke:#868e96,color:#212529,stroke-width:2px,stroke-dasharray:6 4

    class PG,ADMIN_USER,R done
    class G1,G2,ADM done

    linkStyle 0,1,2,3,4,5 stroke:#2d6a4f,stroke-width:2px
```

| Arrow | Colour | Implemented and tested | Not implemented |
|---|---|---|---|
| Gateways ↔ PostgreSQL, `3. Key + grant lookup` | green | Live API-key lookups (by HMAC hash) and access-grant lookups for every request, cached per instance (Phase 7); route definitions read from `backend_services` (Phase 6). Integration-tested against PostgreSQL 18.7, including an outage. | — |
| Gateways → PostgreSQL, `6. Batched request-log insert` | green | Every request (except `GET /actuator/health`) buffered in memory (bounded, oldest dropped and counted) and written by one background writer in batches (500 rows or 1 s) with `ON CONFLICT (log_id) DO NOTHING`; retries with backoff during an outage; final flush at shutdown (Phase 9). Best effort, at most once. Integration-tested with PostgreSQL 18.7, including an outage and every outcome. | Durable queue (records in memory are lost on a crash) |
| Gateways ↔ Redis, `4. Rate-limit check` | green | One `EVALSHA` of the token-bucket script per request (Phase 8); subscription to `apigw:config-events` for every event type, version-counter poll, shared failed-attempt throttle (Phase 7); integration-tested including a Redis outage and two instances sharing one quota | — |
| admin-service ↔ Redis, `Login lockout + IP throttle + config events` | green | Admin login attempt reservation and lockout, per-IP login throttle (Lua scripts); after-commit `INCR apigw:config:version` and `PUBLISH apigw:config-events` (Phase 5). Integration-tested against Redis 8.10.5. | — |
| admin-service ↔ PostgreSQL, `JDBC / JPA / Flyway` | green | Persistence layer, Flyway migrations, Hibernate schema validation, HikariCP pool; the login flow and the management API read and write all configuration tables | — |
| Administrator ↔ admin-service, `Login + JWT + management API` | green | `POST /api/v1/auth/login`, `GET /api/v1/auth/me`, JWT bearer-token validation, management REST API with role checks, analytics API over `request_logs` (Phase 9), OpenAPI document | — |

**How to read diagram B**

- **Two-way arrows** stand for client–server connections: requests go one way and results come back. The
  batched request-log insert is a one-way write. Who starts each exchange is described in §3–§5.
- **All arrows are green** since Phase 9: each connection is used by implemented and tested flows. The
  request-log insert is best effort (at most once, §4.4 of architecture.md).
- The gateway and admin-service nodes are green: both run in the Compose deployment (Phase 11), connecting to
  PostgreSQL and Redis on the internal `data` network with their own least-privilege credentials. Metrics and
  probes are served on each service's management port, on container loopback, since Phase 10. A Prometheus
  server that scrapes them is not deployed and is not drawn in this diagram.

### C. Docker Compose deployment (Phase 11)

```mermaid
flowchart LR
    H(["Host 127.0.0.1"])
    subgraph EDGE["edge 172.30.10.0/24"]
        N["nginx .10"]
        G1["gateway-1 .11"]
        G2["gateway-2 .12"]
        A["admin-service .20"]
    end
    subgraph BACKEND["backend 172.30.20.0/24 (internal)"]
        D["demo-backend .10"]
    end
    subgraph DATANET["data 172.30.30.0/24 (internal)"]
        PG[("postgres")]
        R[("redis")]
    end
    H -->|":8080"| N
    H -->|":8081"| A
    N --> G1 & G2
    G1 & G2 --> D
    G1 & G2 --> PG & R
    A --> PG & R

    classDef done fill:#d8f3dc,stroke:#2d6a4f,color:#081c15,stroke-width:2px
    class N,G1,G2,A,D,PG,R done
```

- **Published ports:** only `127.0.0.1:8080` (Nginx) and `127.0.0.1:8081` (admin API). Management ports 9080
  and 9081 listen on each container's loopback.
- **Reachability:** admin-service is not on the backend network. demo-backend, PostgreSQL and Redis cannot reach
  anything outside their internal networks. The E2E tests check each of these boundaries.
- **The one-shot `db-grants` job** (on `data`) is not drawn. Details are in [deployment.md](deployment.md).
- The gateways and admin-service never connect directly. They only meet through Redis and PostgreSQL.

## 2. Components: purpose and status

| Component | Purpose (target design) | Implemented and tested | Planned, not implemented |
|---|---|---|---|
| **API clients** | External callers; each request carries `X-API-Key`. | Every request is authenticated and checked against the client's grants (Phase 7); in the Compose deployment clients call Nginx (Phase 11). | — |
| **Nginx load balancer** | Single public entry point; spreads traffic round-robin over the gateway instances. | **Phase 11:** `nginx-unprivileged` 1.30.6, `127.0.0.1:8080` only, round-robin over `gateway-1` and `gateway-2` with passive health checks, retry only on connection failure or timeout, `X-Forwarded-For` replaced and other forwarding headers cleared, body/time/connection limits, `/actuator` `404`. E2E-tested: spreading, failover, recovery, spoofed headers. | TLS, active health checks, more than one instance. |
| **gateway-1 … gateway-N** | Data plane: authenticate, check service access, rate-limit, route, proxy and log every request. Stateless, so instances can be added freely. | **Routing and resilience (Phase 6):** routes from `backend_services` (reloaded on `ROUTES_CHANGED` and every 30 s), proxying with header sanitising, per-service timeouts, retries for `GET`/`HEAD`, a circuit breaker per route, Problem Details errors, one log line per request, connection-time SSRF validation, no redirects. **Authentication and access control (Phase 7):** API-key check by HMAC lookup with caching, identical `401` for every invalid key, `403` for suspended clients and missing grants, trusted `X-Client-Id`, change propagation (events, version poll, TTL), shared failed-attempt throttle; tested with two instances. **Rate limiting (Phase 8):** token bucket in Redis per authenticated client, policy precedence, live policy updates, `429` + `Retry-After` + `X-RateLimit-*`, per-service fail-open / fail-closed with a circuit breaker; two instances share one quota (tested). **Persistence layer:** R2DBC repositories for API-key lookup, route definitions, access grants and rate-limit policies, plus a batched request-log insert. **Request-log persistence (Phase 9):** one record per request (health checks excluded) through a bounded buffer and an asynchronous batched writer with idempotent retries and a shutdown flush. Unit- and integration-tested, including end to end with the demo-backend. **Observability (Phase 10):** management port 9080 with status-only probes (readiness: configuration loaded; ignores PostgreSQL and Redis afterwards) and token-protected Prometheus metrics (requests per route and outcome, latency buckets, rate-limit decisions, route/policy/Redis/auth/config state). | A durable log queue. |
| **Redis** | Shared fast state: token buckets, failed-auth counters, admin login lockout counters, config version counter, config-events channel. | **Admin login state:** the attempt-reservation and lockout counter (`apigw:adminlogin:{username}`) and the per-IP login throttle (`apigw:adminlogin-ip:{bucket}`), both atomic Lua scripts. **Config change publishing (Phase 5):** the `apigw:config:version` counter and the `apigw:config-events` channel, written by admin-service after commit. **Connectivity** from both services is tested. | — for the application: token buckets (Phase 8), gateway auth-failure counters, version polling and cache invalidation (Phase 7) are implemented. In Compose (Phase 11): hashed-password ACL with a command allowlist, AOF persistence and `noeviction` with a 256 MB limit are configured; HA (Sentinel/Cluster) is not. |
| **PostgreSQL** | Source of truth for configuration and admin users; storage for request logs. | **Schema V1–V9, Flyway migrations, and the persistence layers of both services**, with constraints, cascades and indexes checked against `postgres:18.7`. Request logs are written by the gateways during live traffic (Phase 9). | Request-log retention; HA. The least-privilege roles `apigw_admin` and `apigw_gateway` exist in the Compose deployment (Phase 11). |
| **admin-service** | Control plane: management APIs for clients, API keys, backend services, access grants and rate limits; admin login; request-log queries. Owns the schema. | **Persistence layer:** JPA entities, repositories, Flyway migrations, validation, database error translation, HikariCP pool. **Admin authentication:** login with BCrypt, JWT issue and validation, roles in tokens, Redis lockout and login throttle, BCrypt concurrency limit, login body limit, bootstrap administrator. **Management API (Phase 5):** REST endpoints for clients, API keys, backend services, access grants and rate limits with `ADMIN`-only writes, API key generation (HMAC storage) and revocation, write-time SSRF validation, after-commit Redis events, OpenAPI docs. **Analytics API (Phase 9):** overview, paged request list, per-client and per-service reports and an error report over `request_logs`, read by `ADMIN` and `VIEWER`. **Observability (Phase 10):** management port 9081 with status-only probes (readiness: PostgreSQL only) and token-protected metrics (login attempts, configuration announcements, endpoint latency). | — |
| **Backend services** | Upstream services that receive proxied requests. | `demo-backend` (Phase 6): `/echo/**`, `/status/{code}`, `/delay/{millis}`, `/fail`, `/redirect` and an in-memory `/orders` resource, tested with MockMvc and end to end through the gateway. | — |

## 3. Request flow (implemented)

> **Implemented:** the request id, API-key authentication (step 3, Phase 7), route matching and the access check
> (step 4, Phases 6–7), rate limiting (step 5, Phase 8), the proxy with timeouts, circuit breaker and retries
> (step 6, Phase 6), `X-RateLimit-*` headers, one log line per request and the batched `request_logs` insert
> (step 7, Phase 9).
> **Implemented in Phase 11:** Nginx (steps 1–2) in the Docker Compose deployment.

1. **Client → Nginx:** the client sends `GET /api/orders/42` with `X-API-Key`.
2. **Nginx → gateway instance:** Nginx picks an instance round-robin. Any instance can serve any request,
   because none of them keeps request state.
3. **Request context and authentication:**
   - The gateway assigns or validates `X-Request-Id` and records the start time and the trusted client IP.
   - It computes `HMAC-SHA256(pepper, key)` and checks its in-memory cache. Only on a miss does it run one
     indexed R2DBC query (`api_keys` joined with `clients`).
   - A missing, unknown, revoked or expired key, or a suspended client, gets `401` or `403`.
4. **Route match and access check:** the path prefix selects the backend service (no match gives `404`).
   The client must have been granted that service (otherwise `403`).
5. **Rate limit:** the gateway resolves the policy from its in-memory snapshot and runs the token-bucket Lua
   script in Redis (`EVALSHA`) on `apigw:rl:p:{policyId}:{clientId}` (or `apigw:rl:d:{serviceId}:{clientId}`
   for the default policy). A rejected request gets `429` with `Retry-After`; if Redis is unavailable the
   service's fail mode decides (`200` without headers, or `503`).
6. **Proxy:**
   - The gateway forwards the request to the backend. It removes `X-API-Key` and adds `X-Client-Id` and
     `X-Request-Id`.
   - Timeouts, a circuit breaker, and retries (for `GET`/`HEAD` only) protect the backend.
7. **Response and logging:**
   - The response goes back with `X-RateLimit-*` headers.
   - Exactly one log record per request is written: an application log line, plus a batched, asynchronous
     insert into `request_logs` (best effort; health checks are not stored).

## 4. How admin-service talks to PostgreSQL and Redis

| Target | How | Status |
|---|---|---|
| PostgreSQL | JDBC through HikariCP, JPA/Hibernate, on virtual threads | **Implemented and tested** (persistence layer, used by login and the management API) |
| PostgreSQL | Flyway migrations at startup; Hibernate only validates the schema | **Implemented and tested** |
| Redis | Connection from admin-service | **Tested** |
| Redis | `PUBLISH` config events to `apigw:config-events`, sent only after the database transaction commits | **Implemented and tested** (Phase 5); consumed by every gateway since Phases 6–8 |
| Redis | `INCR apigw:config:version` so gateways can detect missed events | **Implemented and tested** (Phase 5) |
| PostgreSQL | Read-only analytics queries on `request_logs` (JDBC, bound parameters, time-range bounded, 10 s timeout) | **Implemented and tested** (Phase 9) |
| Redis | Login attempt reservation and lockout (at most 5 attempts per username, then a 15-minute lock) | **Implemented and tested** (Phase 4) |
| Redis | Per-IP login throttle (20 requests per minute per client IP) | **Implemented and tested** (Phase 4) |

In the target design, admin-service and the gateways never call each other directly; Redis and PostgreSQL sit
between them. **A property of this design that is not yet demonstrated** is that the gateways keep serving
API traffic while admin-service is unavailable, using cached configuration. The request flow exists, but no test
(integration or end-to-end) stops admin-service while API traffic is running.

### 4.1 Admin login flow (implemented, Phase 4)

This flow is implemented and covered by integration tests against real PostgreSQL 18.7 and Redis 8.10.5
containers, with HTTP requests to an embedded Tomcat server.

```mermaid
%%{init: {"sequence": {"actorMargin": 50, "messageMargin": 40, "noteMargin": 12, "wrap": true}}}%%
sequenceDiagram
    autonumber
    participant A as Administrator
    participant S as admin-service
    participant R as Redis
    participant PG as PostgreSQL

    Note over A,PG: IMPLEMENTED AND TESTED (Phase 4)
    A->>S: POST /api/v1/auth/login (username, password)
    Note over S: Body limit 2 KB, matched on the decoded path<br/>over the limit: 413
    Note over S: JSON validation, password at most 72 UTF-8 bytes<br/>invalid: 400
    S->>R: Per-IP throttle (Lua, fixed 60 s window)
    R-->>S: request count
    Note over S: over 20 per minute: 429 + Retry-After
    Note over S: Take a BCrypt slot (wait up to 200 ms)<br/>none free: 503 + Retry-After
    S->>R: Reserve one login attempt (Lua)
    R-->>S: RESERVED, RESERVED_LAST or LOCKED
    Note over S: LOCKED: 429 + Retry-After, no password check
    S->>PG: Load administrator
    PG-->>S: BCrypt hash, role, enabled
    Note over S: BCrypt check, then release the slot
    alt correct password (also on the 5th attempt)
        S->>R: Delete the attempt counter
        S->>PG: Record last login, clear lockout fields
        S-->>A: 200 + JWT (HS256, 15 minutes)
    else wrong password, attempts 1 to 4
        S-->>A: 401 Invalid username or password
    else wrong password, 5th attempt
        S->>PG: Record lockout (row lock)
        S-->>A: 429 + Retry-After (15-minute lock)
    end
    Note over S,PG: Redis or PostgreSQL unavailable at any step: 503
```

- Unknown usernames follow the same path and get the same `401`. A dummy BCrypt check runs for them, and
  they are counted and locked in the same way.
- While a username is locked, further requests are refused at the reservation step. They run no BCrypt check
  and do not extend the lock.
- The client IP is the TCP peer address only; forwarded headers are ignored.
- The 2 KB body limit uses the same path matcher as the public login rule, so percent-encoded spellings of the
  login path are limited too. This is verified with real Tomcat requests.
- Later requests send the token as `Authorization: Bearer <JWT>`. It is validated on every request: HS256
  signature, expiry, issuer, audience, `typ` and required claims.

### 4.2 Management write flow (implemented, Phase 5)

Example: revoking an API key. The other management writes follow the same pattern (role check, validation,
one transaction with flush, after-commit event). Covered by `ManagementApiIT` against real PostgreSQL 18.7 and
Redis 8.10.5, including a test that a rolled-back change publishes nothing.

```mermaid
%%{init: {"sequence": {"actorMargin": 50, "messageMargin": 40, "noteMargin": 12, "wrap": true}}}%%
sequenceDiagram
    autonumber
    participant A as Administrator
    participant S as admin-service
    participant PG as PostgreSQL
    participant R as Redis

    Note over A,R: IMPLEMENTED AND TESTED (Phase 5)
    A->>S: POST /api/v1/clients/{clientId}/api-keys/{keyId}/revoke + Bearer JWT
    Note over S: JWT validation: invalid or missing: 401
    Note over S: URL rule + @PreAuthorize: not ADMIN: 403
    S->>PG: BEGIN; SELECT key WHERE id = keyId AND client_id = clientId
    Note over S: not found (or another client's key): 404<br/>already revoked: 409
    S->>PG: UPDATE status = REVOKED, revoked_at (flush)
    S->>PG: COMMIT
    S->>R: After commit: INCR apigw:config:version
    S->>R: PUBLISH apigw:config-events {API_KEY_REVOKED, version, keyId, keyHash}
    Note over S,R: Redis down here: warning logged, change stays committed
    S-->>A: 200 key summary (never the key or its hash)
```

- Creating a key returns the full key once (`201`, `Cache-Control: no-store`); only `HMAC-SHA256(pepper, key)`
  and a 12-character prefix are stored.
- Creating or updating a backend service first runs the SSRF policy on `targetUri`: any resolved address that
  is blocked gives `400`, before any SQL.
- Database constraint violations are translated to `409` (duplicate) or `422` (missing reference) with fixed
  messages.

## 5. How gateway instances share rate-limit state (IMPLEMENTED, Phase 8)

> ✅ **IMPLEMENTED.** `RateLimitGlobalFilter` runs right after the service access check;
> `TokenBucketRateLimiter` calls `ratelimit/token_bucket.lua`. Tested over real HTTP with one gateway and with
> two gateway instances (the second in its own process) sharing one Redis, and by `scripts/demo-rate-limiting.ps1`.

```mermaid
%%{init: {"sequence": {"actorMargin": 60, "messageMargin": 40, "noteMargin": 12, "wrap": true}}}%%
sequenceDiagram
    autonumber
    participant C as Client
    participant G as gateway-1 or gateway-2
    participant R as Redis

    C->>G: GET /api/orders/42 (X-API-Key)
    Note over G: authenticated, grant checked, policy resolved in memory
    G->>R: EVALSHA token_bucket.lua (bucket key, C, R, P, 1)
    Note over R: refill + take one token atomically (Redis TIME)
    R-->>G: allowed, remaining, retry ms, reset ms
    alt allowed
        G-->>C: backend response + X-RateLimit-Limit / -Remaining / -Reset
    else bucket empty
        G-->>C: 429 RATE_LIMITED + Retry-After (backend not called)
    else Redis down or > 200 ms (or circuit open)
        G-->>C: fail-open: forwarded, no headers / fail-closed: 503 + Retry-After 5
    end
```

- **State lives only in Redis.** One small hash per bucket holds the token count (whole milli-tokens) and the
  last refill time. No instance keeps its own counter, so a limit stays exact however many instances run
  (tested: 30 concurrent requests over two instances against a burst of 6 give exactly 6 × `200`).
- **Atomic check-and-update.** The script reads the bucket, refills it, takes a token and writes it back.
  Redis runs it without interleaving other commands, so two instances can never both spend the last token.
- **One clock.** The script uses Redis's `TIME`, so clock differences between gateway hosts don't matter.
- **Bucket keys contain the authenticated client id** (never a client-supplied header), so one client cannot
  use another's quota.
- **Policies cached per instance** and reloaded on `RATE_LIMITS_CHANGED` (see §6), a detected lost event, and
  every 60 s. Only the bucket state is shared.
- **When Redis is down,** each backend service's `rate_limit_fail_mode` decides: `OPEN` forwards the request
  and logs `rateLimitDegraded=true`; `CLOSED` rejects with `503 RATE_LIMIT_UNAVAILABLE` and `Retry-After`. A
  per-instance circuit breaker stops calling Redis during an outage and probes it again after 5 s.

## 6. How configuration changes reach gateway instances (IMPLEMENTED, Phase 7)

> ✅ **IMPLEMENTED.** The admin-service side exists since Phase 5: after commit it increments
> `apigw:config:version` and publishes the event (see §4.2). Since Phase 7 each gateway evicts keys, clients
> and grants on the matching event, polls the version counter to detect lost events, clears its caches when the
> subscription is re-established or the counter goes backwards, and expires cache entries after 30 s.

```mermaid
%%{init: {"sequence": {"actorMargin": 70, "messageMargin": 45, "noteMargin": 12, "wrap": true}}}%%
sequenceDiagram
    autonumber
    participant A as Admin
    participant ADM as admin-service
    participant PG as PostgreSQL
    participant R as Redis
    participant G1 as gateway-1
    participant G2 as gateway-2

    Note over A,R: IMPLEMENTED (Phase 5): admin side
    Note over R,G2: IMPLEMENTED (Phase 7): gateway side
    Note over G1,G2: Startup: subscribe first, then read the version baseline
    A->>ADM: Revoke API key
    ADM->>PG: UPDATE api_keys, commit
    ADM->>R: After commit: INCR version, PUBLISH event
    Note over R,G2: Layer 1: pub/sub delivery (milliseconds)
    R-->>G1: Event
    R-->>G2: Event
    G1->>G1: Evict key (or client, grants, routes, reload rate-limit policies)
    G2->>G2: Evict key (or client, grants, routes, reload rate-limit policies)
    Note over G1,G2: Layer 2: version poll every 5 s, clear all if an event was missed
    Note over G1,G2: Layer 3: clear caches on re-subscription
    Note over G1,G2: Layer 4: 30 s cache expiry
```

There are four safety layers on the gateway side:
1. A pub/sub event arrives within milliseconds.
2. A version poll every 5 s catches missed events (after a 1 s grace for the event to arrive).
3. Reconnecting to Redis clears all caches.
4. A 30 s cache expiry reloads from PostgreSQL as a last resort.

**A revoked key stops working everywhere within 30 s with default settings** (milliseconds when the event
arrives, about 6 s when it is lost). A generation stamp stops a slow, out-of-date cache load from overwriting a
newer invalidation. Tested in Phase 7 by `GatewayAuthenticationIT` and `GatewayMultiInstanceIT` (a second
gateway process without a subscription applies changes through the poll), and shown by
`scripts/demo-gateway-auth.ps1`. Lettuce reconnects a dropped subscription by itself, so in practice such a gap
is covered by layer 2.
