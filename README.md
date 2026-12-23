# Scalable API Gateway & Rate Limiting System

A horizontally scalable API gateway with Redis-backed distributed rate limiting, built with Java 21,
Spring Boot 4 and Spring Cloud Gateway.

**Author:** Richa Singh · Final-year BTech project

> **Status: all 12 phases complete and closed. Phases 1–11 are closed (Phase 11, Production Deployment &
> Infrastructure, on 2026-12-22). Phase 12, Monitoring, Performance Testing & Optimization, was completed, verified
> and formally closed on 2026-12-23. The five failure drills under load (Redis, PostgreSQL, gateway instance,
> backend, and recovery and stability) were completed afterwards and passed
> ([docs/failure-drills.md](docs/failure-drills.md)).**
> The architecture, Maven multi-module build, database layer, **admin authentication** (login, JWT access
> tokens, roles, Redis lockout, login throttling), the **admin management REST API** (clients, API keys,
> backend services, access grants, rate-limit policies), **gateway routing and resilience** (routes loaded
> from the database, timeouts, retries, circuit breakers, consistent error responses, connection-time SSRF
> protection), **gateway API-key authentication and service-level access control** (cached credential and
> grant checks, revocation propagated to every instance, throttling of failed attempts) and **distributed
> token-bucket rate limiting** (one atomic Redis Lua script per request, shared by all gateway instances,
> per-service fail-open / fail-closed) and **request-log persistence with an analytics API** (bounded,
> non-blocking, batched and idempotent writes of every gateway request; best effort, at most once) and
> **observability** (separate token-protected management ports, liveness/readiness probes, gateway and admin
> metrics for Prometheus with bounded labels) are implemented and tested, as is a **Docker Compose deployment**
(Nginx in front of two gateway instances, three isolated networks, least-privilege PostgreSQL roles, a locked-down
Redis, secrets outside the repository) with **end-to-end tests** against it. The deployment has been verified on
Docker Desktop for Windows only, not in a real production environment. The project is **not production-ready**. See [Current implementation status](#11-current-implementation-status).

---

## Table of contents

1. [Project overview](#1-project-overview)
2. [Problem statement and objectives](#2-problem-statement-and-objectives)
3. [Implemented features](#3-implemented-features)
4. [Technology stack](#4-technology-stack)
5. [Architecture overview](#5-architecture-overview)
6. [Database design overview](#6-database-design-overview)
7. [Project directory structure](#7-project-directory-structure)
8. [Prerequisites](#8-prerequisites)
9. [Setup and installation](#9-setup-and-installation)
10. [Testing](#10-testing)
11. [Current implementation status](#11-current-implementation-status)
12. [Planned future enhancements](#12-planned-future-enhancements)
13. [Documentation](#13-documentation)

---

## 1. Project overview

In a microservices system, an API gateway is the single entry point that sits in front of the backend
services. This project designs and builds a gateway that will:

- authenticate clients with API keys,
- route requests to backend services by path prefix,
- enforce **per-client, per-service rate limits that are shared across all gateway instances** (Token Bucket
  algorithm, executed atomically in Redis),
- protect backends with timeouts, circuit breakers and safe retries,
- record every request, including rejected and failed ones,
- expose a secured administration API to manage clients, keys, services and limits.

The system is split into a reactive **data plane** (`gateway-service`) and a blocking-I/O **control plane**
(`admin-service`). The full design is in [docs/architecture.md](docs/architecture.md).

## 2. Problem statement and objectives

### Problem

Without a gateway, every backend service has to implement its own authentication, rate limiting, logging,
timeout handling and routing. That leads to duplicated and inconsistent logic, no central visibility and no
protection against abusive clients. When rate limits are kept in each instance's memory, the effective limit
is multiplied by the number of instances: three instances each allowing "100 requests/minute" admit 300.

### Objectives

These come from [docs/architecture.md §1.2](docs/architecture.md):

1. One authenticated entry point for all backend services.
2. Rate limits that stay correct under heavy concurrency and with many gateway instances.
3. Configuration changes (routes, keys, limits) without restarting the gateway.
4. Protection of backends through timeouts, circuit breakers and safe retries.
5. Observability: request logs, metrics, health checks.
6. A reproducible environment (Docker Compose) and automated tests against real Redis and PostgreSQL.

The performance targets in the architecture document (for example, gateway overhead p95 ≲ 10–15 ms) are
**targets to be measured in a later phase, not results**.

## 3. Implemented features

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

**Demonstration**: [scripts/demo-gateway-auth.ps1](scripts/demo-gateway-auth.ps1) runs the whole system
locally and shows each of these behaviours over real HTTP (see
[Running the services](#running-the-services-local-demonstration-without-compose)).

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

**Demonstration**: [scripts/demo-rate-limiting.ps1](scripts/demo-rate-limiting.ps1) runs admin-service,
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
[docs/database.md](docs/database.md).

**Migration V9** (`V9__request_log_concurrency_limited_outcome.sql`, the bulkhead fix after Phase 9; V1–V8
unchanged): replaces the outcome constraint so that it also allows `CONCURRENCY_LIMITED` (18 values). It
changes no rows and adds no column or index.

**Demonstration**: [scripts/demo-request-logs.ps1](scripts/demo-request-logs.ps1) (see
[Running the services](#running-the-services-local-demonstration-without-compose)).

### Observability (Phase 10)

Full reference: [docs/observability.md](docs/observability.md).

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
- **Demonstration**: [scripts/demo-observability.ps1](scripts/demo-observability.ps1).

### Production deployment (Phase 11)

Full reference: [docs/deployment.md](docs/deployment.md).

- **Trusted-proxy client address (step 1).** `GATEWAY_TRUSTED_PROXIES` lists the reverse proxies whose
  `X-Forwarded-For` the gateway accepts; from any other peer the header is ignored. The resolved client address is
  used for the failed-attempt throttle and stored as `client_ip`.
- **Container images (step 2).** One Dockerfile per service: two-stage build on a digest-pinned Temurin 21 JRE,
  non-root UID 10001, `java` as PID 1, container-aware heap, UTC, healthcheck over bash `/dev/tcp` (readiness probe of the gateway and admin-service, `/actuator/health` of demo-backend); no secret in any
  layer.
- **Docker Compose (step 3, [deploy/compose.yml](deploy/compose.yml)).**
  - Services: PostgreSQL, Redis, admin-service, a one-shot grants job, demo-backend, `gateway-1`, `gateway-2` and
    Nginx.
  - Networks: three, `edge`, `backend` (internal) and `data` (internal), with fixed addresses. API ports listen
    only on the edge address, and management ports only on loopback.
  - Hardening: read-only root file systems, all capabilities dropped, `no-new-privileges`.
  - Published ports: only `127.0.0.1:8080` (Nginx) and `127.0.0.1:8081` (admin API).
- **Secrets.** [deploy/generate-secrets.ps1](deploy/generate-secrets.ps1) writes random values to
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

Full report: [docs/performance.md](docs/performance.md). Harness: [load-tests/README.md](load-tests/README.md).

- **Load-test harness.** k6 2.4.0, pinned by digest, runs in a container against an **isolated** copy of the Compose
  deployment (project `apigw-load`, own subnets, ports and volumes, overlay
  [deploy/compose.loadtest.yml](deploy/compose.loadtest.yml)). The runner is
  [load-tests/run-load-test.ps1](load-tests/run-load-test.ps1) with `-Action Up|Run|Status|Down`.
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
    [docs/performance.md §6](docs/performance.md#6-capacity-on-this-machine)).
  - Gateway CPU per request in that run: 3.14 → 2.59 ms (about 18 % lower).
- **Not changed (documented recommendations).** Asynchronous console logging, a timeout for the first route load,
  JVM warm-up and per-request CPU cost.
- **Failure drills under load (completed after Phase 12; all five passed).** Run at 200 requests/s through Nginx on
  the isolated `apigw-load` project with [load-tests/run-failure-drill.ps1](load-tests/run-failure-drill.ps1); full
  results in [docs/failure-drills.md](docs/failure-drills.md).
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

  See [Testing](#10-testing).

## 4. Technology stack

Versions below are the ones actually resolved by Maven; see [docs/compatibility.md](docs/compatibility.md)
for the complete table and sources. "In build" means the library is a declared dependency; it does **not**
mean the feature using it has been implemented.

| Area | Technology | Version | Used now? |
|---|---|---|---|
| Language | Java (developed with Eclipse Temurin 21.0.13.1) | 21 LTS (the build requires 21 or newer) | Yes |
| Build tool | Apache Maven, downloaded by the Maven Wrapper | 3.9.16 (the build requires 3.6.3 or newer) | Yes |
| Build tool | Maven Wrapper scripts (`mvnw`, `mvnw.cmd`) | 3.3.4 | Yes |
| Framework | Spring Boot | 4.2.1 | Yes |
| Framework | Spring Framework | 7.1.1 | Yes |
| Gateway | Spring Cloud (release train) / Spring Cloud Gateway | 2026.0.1 / 5.1.1 | Yes: database-driven routing, timeouts, retry (Phase 6) |
| Resilience | Spring Cloud CircuitBreaker + Resilience4j | 5.1.0 / 2.4.0 | Yes: one circuit breaker per route (Phase 6); a circuit breaker around the rate-limit Redis call (Phase 8) |
| Security | Spring Security (+ OAuth2 resource server in admin-service) | 7.2.1 | admin-service: login, JWT validation, method security. gateway-service: API-key authentication (Phase 7), stateless configuration, actuator lockdown and request firewall |
| Database | PostgreSQL | 18.7 (container image used in tests) | Yes |
| Migrations | Flyway | 12.11.0 | Yes |
| ORM | Hibernate ORM / Spring Data JPA | 7.4.18.Final / 4.2.1 | Yes (admin-service) |
| Reactive DB | R2DBC PostgreSQL / R2DBC Pool | 1.1.3 / 1.0.2 | Yes (gateway-service) |
| JDBC pool | HikariCP | 7.1.0 | Yes (admin-service) |
| Cache / rate-limit store | Redis (Lettuce client) | 8.10.5 image / Lettuce 7.8.0 | admin-service: login lockout, login throttle, config-change events (publish). gateway-service: config-change events and version poll (Phase 7), failed-attempt throttle (Phase 7), token-bucket rate limiting in a Lua script (Phase 8) |
| In-memory cache | Caffeine | 3.3.1 | Yes: gateway credential and grant caches (Phase 7) |
| API docs | springdoc-openapi (Swagger UI) | 3.3.0 | Yes in admin-service: `/v3/api-docs` and Swagger UI with a bearer-JWT scheme (token required by default) |
| Observability | Spring Boot Actuator, Micrometer, Prometheus registry | Micrometer 1.18.1 / Prometheus client 1.10.0 | Yes (Phase 10): separate management ports with token access, liveness/readiness groups, gateway and admin metrics at `/actuator/prometheus`; verified against a real Prometheus v3.17.0 container in tests |
| Testing | JUnit Jupiter, Mockito, AssertJ, Reactor Test | 6.1.3 / 5.24.0 / 3.27.7 / 3.9.1 | Yes |
| Integration testing | Testcontainers | 2.0.5 | Yes |
| Containers | Docker, Docker Compose | Compose tested with v5.8.1 | Integration tests (Testcontainers); the Compose deployment and the end-to-end tests (Phase 11) |
| Reverse proxy / load balancer | Nginx (`nginxinc/nginx-unprivileged`) | 1.30.6 | Yes (Phase 11): in front of the two gateway instances in the Compose deployment |
| Container base image | Eclipse Temurin JRE | 21.0.13.1 | Yes (Phase 11): runtime image of the three services (digests in [docs/compatibility.md §4](docs/compatibility.md#4-container-images)) |

## 5. Architecture overview

```mermaid
flowchart LR
    C["API Clients<br/>(X-API-Key)"] -->|HTTPS| LB["Nginx<br/>load balancer"]
    LB --> G1["gateway-1<br/>(Spring Cloud Gateway)"]
    LB --> G2["gateway-2<br/>(Spring Cloud Gateway)"]

    G1 & G2 -->|"token bucket (Lua)<br/>config events"| R[("Redis")]
    G1 & G2 -->|"R2DBC: config (cached)<br/>batched request logs"| PG[("PostgreSQL")]
    G1 & G2 -->|"proxied HTTP"| B["Backend services"]

    A["Administrator<br/>(JWT)"] -->|HTTPS| ADM["admin-service<br/>(Spring MVC + JPA)"]
    ADM -->|"JDBC / JPA / Flyway"| PG
    ADM -->|"config-change events"| R
```

*All components in this diagram are implemented. In the Docker Compose deployment, clients reach Nginx over
**plain HTTP on 127.0.0.1** (TLS is not configured), the backend is the demo backend, and PostgreSQL, Redis and
Nginx run as single instances. The container and network layout is in
[docs/deployment.md](docs/deployment.md#1-overview).*

Key design decisions (details in [docs/architecture.md](docs/architecture.md)):

| Decision | Reason |
|---|---|
| **Data plane / control plane split** | Spring Cloud Gateway runs on non-blocking WebFlux/Netty, where blocking JDBC calls would stall every request on an event-loop thread. The gateway therefore uses R2DBC and reactive Redis, while admin-service uses Spring MVC + JPA on Java 21 virtual threads and owns the schema. |
| **Token Bucket in Redis via Lua** | One atomic script per request keeps limits exact across any number of gateway instances. |
| **Per-service fail-open / fail-closed** | Each backend chooses whether requests are allowed or rejected while Redis is unavailable (`backend_services.rate_limit_fail_mode`). |
| **API keys stored only as HMAC-SHA256 hashes** | The database never contains usable keys. The schema stores a 64-character hex hash and a short display prefix. |
| **Package-by-feature** | Code is grouped by feature (`client`, `apikey`, `ratelimit`, …), not by technical layer. |

## 6. Database design overview

PostgreSQL database `apigateway`, owned and migrated by admin-service. Full details, constraint lists and the
ER diagram are in [docs/database.md](docs/database.md).

| Table | Purpose |
|---|---|
| `admin_users` | Administrators (BCrypt password hash, role `ADMIN`/`VIEWER`, lockout fields) |
| `clients` | API consumers, `ACTIVE` or `SUSPENDED`; names are unique ignoring case |
| `api_keys` | Keys issued to clients: HMAC hash + display prefix only; revocation tracked consistently |
| `backend_services` | Upstream services: route id, path prefix, target URI, timeouts, retry flag, rate-limit fail mode |
| `client_service_access` | Which client may call which service (many-to-many) |
| `rate_limit_configs` | Token-bucket policies per client, per service, or per client + service |
| `request_logs` | One row per gateway request (append-only; no foreign keys by design) |

```mermaid
erDiagram
    ADMIN_USERS |o--o{ CLIENTS : "created_by"
    CLIENTS ||--o{ API_KEYS : "owns"
    CLIENTS ||--o{ CLIENT_SERVICE_ACCESS : "is granted"
    BACKEND_SERVICES ||--o{ CLIENT_SERVICE_ACCESS : "grants"
    CLIENTS |o--o{ RATE_LIMIT_CONFIGS : "limited by"
    BACKEND_SERVICES |o--o{ RATE_LIMIT_CONFIGS : "limited by"
    CLIENTS ||..o{ REQUEST_LOGS : "logical reference only"
```

Highlights:

- **Migrations:** Flyway, versioned and immutable (`V1__…` to `V8__…` in
  `admin-service/src/main/resources/db/migration/`). `clean` is disabled, checksums are validated on migrate,
  and Hibernate runs with `ddl-auto: validate`, so it never changes the schema.
- **Rate-limit scope uniqueness** uses PostgreSQL's `UNIQUE NULLS NOT DISTINCT`, so there can be only one
  policy per (client, service) scope, even when one side is `NULL` ("any").
- **`request_logs`** has no foreign keys (logs must outlive deleted clients, and FK checks would slow the
  highest-volume insert). Its time-ordered data is indexed with a compact BRIN index. Since V8 (Phase 9) each
  row has a unique `log_id` (UUIDv7), which makes retried batch inserts idempotent.
- The gateway's persistence integration test (`GatewayPersistenceIT`) applies admin-service's migration files
  with Flyway, so the schema has a single source. The gateway itself never runs migrations.

## 7. Project directory structure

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

## 8. Prerequisites

| Requirement | Needed for | Notes |
|---|---|---|
| **JDK 21** (developed with Eclipse Temurin 21.0.13.1) | Building and all tests | The Maven Enforcer rule fails the build on JDK versions below 21. Set `JAVA_HOME` to the JDK 21 installation, or make its `java` the one on your `PATH`. |
| **Docker** (Docker Desktop on Windows) | Integration tests (`*IT`), the Compose deployment, E2E tests (`*E2E`) | Testcontainers starts `postgres:18.7` and `redis:8.10.5`. The deployment and the E2E tests need the `docker compose` CLI (tested with Docker Compose v5.8.1 on Docker Desktop with WSL 2, linux/amd64). The Docker engine must be running. |
| Internet access on first run | Maven download, dependencies, container images | A separate Maven installation is **not** required. On first use the wrapper downloads Apache Maven 3.9.16 into `~/.m2/wrapper/dists` and checks its SHA-256 checksum. |

The project has been developed and verified on **Windows 11** with PowerShell. The `mvnw` script for
Linux/macOS is included, but the build has not been verified on those platforms.

## 9. Setup and installation

1. **Get the source** and open a terminal in the project root (the folder containing `pom.xml`).

2. **Check Java 21:**

   ```powershell
   java -version
   ```

3. **Build and run the unit tests** (Docker is not needed):

   ```powershell
   .\mvnw.cmd -B -ntp clean verify -DskipITs
   ```

4. **Run the complete verification, including integration tests** (Docker must be running):

   ```powershell
   .\mvnw.cmd -B -ntp verify
   ```

### Running with Docker Compose

```powershell
.\mvnw.cmd -B -ntp package -DskipTests      # the three jars the images contain
.\deploy\generate-secrets.ps1              # first time only: secrets in %USERPROFILE%\.apigw-secrets
cd deploy
docker compose up -d --build --wait         # returns when every service is healthy
docker compose ps -a                        # db-grants Exited (0), everything else healthy
docker compose down                         # stop and remove containers; data volumes are kept
```

API traffic goes to `http://127.0.0.1:8080` (Nginx, load-balanced over the two gateways), the admin API to
`http://127.0.0.1:8081`. The first administrator's user name and password are the files `BOOTSTRAP_ADMIN_USERNAME`
and `BOOTSTRAP_ADMIN_PASSWORD` in the secrets folder. Health checks, the management token, rotation and
troubleshooting are in [docs/deployment.md](docs/deployment.md).

### Running the services: local demonstration (without Compose)

`scripts/demo-gateway-auth.ps1` starts the whole system locally from the jars built by `.\mvnw.cmd -B -ntp verify`
(PostgreSQL and Redis in plain Docker containers, the services as local Java processes) and demonstrates
authentication and access control over real HTTP:

```powershell
.\mvnw.cmd -B -ntp verify
powershell -ExecutionPolicy Bypass -File .\scripts\demo-gateway-auth.ps1
```

It starts `postgres:18.7` and `redis:8.10.5` in Docker (bound to `127.0.0.1` on ports 15432 and 16379),
then admin-service (18081, management port 19081, runs the Flyway migrations), demo-backend (18082) and
gateway-service (18080, management port 19080); each service counts as started once its readiness probe on the
management port answers `200` (all scripts). It
configures two backend services, a client, an API key and one grant **through the admin REST API**, then
checks: `200` with the trusted `X-Client-Id`, the key not forwarded, a spoofed `X-Client-Id` replaced, `401`
without a key, with an unknown key and on an unknown path, `403` for a service without a grant, `404` for an
authenticated unknown path, and that suspension, re-activation, granting, removing a grant and revoking the
key through the admin API take effect at the gateway (it prints the measured delay). It also checks that no
key, pepper or password appears in the service logs. All secrets are generated for the run and never
printed. Everything it started is stopped at the end (`-KeepRunning` leaves it running). Requires Docker,
Java 21 and Windows PowerShell 5.1 or later.

`scripts/demo-rate-limiting.ps1` works the same way but starts **two** gateway instances (18080 and 18083)
on the same PostgreSQL and Redis. It configures a fail-open and a fail-closed service with rate-limit
policies through the admin API and checks: the burst passes and the next request gets `429` with
`Retry-After`, `X-RateLimit-*` and Problem Details on both instances; 60 concurrent requests spread over the
two freshly started instances let exactly the burst of 20 through; a policy update and a deletion (fallback to the default
of 100/min) apply on both instances; with Redis paused the fail-open service answers `200` and the
fail-closed one `503 RATE_LIMIT_UNAVAILABLE`, the circuit breaker stops waiting for Redis, and after Redis
resumes both are limited again; no secret appears in the logs.

`scripts/demo-request-logs.ps1` (Phase 9) starts one gateway with admin-service and demo-backend, sends a
known mix of traffic (successes, a backend `404` and `500`, `429`s, requests without a key and with an unknown
key, and health checks) and checks through the **analytics API**: exact totals, status-code and outcome
distributions, the time series, the client, service and error reports, newest-first paging, `401` without a
token and `400` for a range over 31 days. It then checks the stored rows directly: no health-check rows, no API
key (valid or invalid) or pepper in any row, one distinct `log_id` per row. Finally it pauses PostgreSQL, shows
that the gateway keeps answering, and that the records from the pause are stored once it resumes, with the
outage and recovery each logged once.

`scripts/demo-observability.ps1` (Phase 10) starts the same services and checks the management servers: public
probes return the status only, metrics and detailed health need the token, wrong tokens, admin JWTs and API keys
are refused, API routes are not served on the management ports and actuator is not served on the API ports, and
the readiness groups contain exactly the documented components. It sends known traffic and compares the
gateway's Prometheus metrics with its own counts (successes, `429`s, rate-limit decisions, the 12 latency
buckets, route and policy state); checks every label name of both complete scrapes and that no API key, client
id, service id, address or token appears in them; checks that 40 management requests add no request metric, log
line or `request_logs` row; and pauses Redis, then PostgreSQL, checking liveness and readiness of both
services during each outage.

To run the services yourself, use the variables below; the scripts are working examples of a full
configuration.
- **Local backends and SSRF.** Loopback addresses (`127.0.0.1`, `localhost`, `::1`) are refused as backend
  targets unless `APIGW_SSRF_ALLOW_LOOPBACK=true` is set on **both** services, which is meant for local
  development only. A backend on a private network must be in a range listed in `APIGW_SSRF_ALLOWED_CIDRS`,
  and plain `http://` targets need `APIGW_SSRF_ALLOW_HTTP=true`. Both services must use the same SSRF
  settings: a target the admin API accepts but the gateway refuses is not routed.
- **External infrastructure is required.** `gateway-service` and `admin-service` need a running PostgreSQL
  database and Redis server. The Docker Compose deployment above provides them (with the settings below already
  filled in); for services started any other way, provide them yourself.
- **Credentials must be supplied by environment variables.** Their defaults are empty:

  | Service | Variables (defaults from `application.yml`) |
  |---|---|
  | admin-service | `ADMIN_DB_URL` (`jdbc:postgresql://localhost:5432/apigateway`), `ADMIN_DB_USERNAME`, `ADMIN_DB_PASSWORD`, `ADMIN_DB_POOL_MAX_SIZE` (10), `ADMIN_DB_POOL_MIN_IDLE` (2), `ADMIN_PORT` (8081) |
  | management (Phase 10) | `GATEWAY_MANAGEMENT_PORT` (9080), `GATEWAY_MANAGEMENT_TOKEN` (**required**, no default), `ADMIN_MANAGEMENT_PORT` (9081), `ADMIN_MANAGEMENT_TOKEN` (**required**, no default); tokens: standard or URL-safe Base64 of at least 32 random bytes; optional `MANAGEMENT_SERVER_ADDRESS` (bind address of the management port) |
  | gateway-service | `GATEWAY_R2DBC_URL` (`r2dbc:postgresql://localhost:5432/apigateway`), `GATEWAY_DB_USERNAME`, `GATEWAY_DB_PASSWORD`, `GATEWAY_DB_POOL_INITIAL_SIZE` (2), `GATEWAY_DB_POOL_MAX_SIZE` (10), `GATEWAY_PORT` (8080) |
  | admin-service security | `ADMIN_JWT_SECRET` (**required**, no default), `ADMIN_JWT_ISSUER` (`apigateway-admin-service`), `ADMIN_JWT_AUDIENCE` (`apigateway-admin`), `ADMIN_JWT_TTL` (15m), `ADMIN_BCRYPT_STRENGTH` (12) |
  | admin-service login limits | `ADMIN_LOGIN_MAX_ATTEMPTS` (5), `ADMIN_LOGIN_FAILURE_WINDOW` (15m), `ADMIN_LOGIN_LOCKOUT_DURATION` (15m), `ADMIN_LOGIN_IP_MAX_REQUESTS` (20), `ADMIN_LOGIN_IP_WINDOW` (1m), `ADMIN_LOGIN_MAX_CONCURRENT_PASSWORD_CHECKS` (0 = number of CPU cores) |
  | admin-service first start | `BOOTSTRAP_ADMIN_USERNAME`, `BOOTSTRAP_ADMIN_PASSWORD`: required only while `admin_users` is empty; read from the operating-system environment |
  | admin-service management API | `API_KEY_PEPPER` (**required**, no default: standard Base64, at least 32 bytes; the gateway needs the same value), `ADMIN_API_DOCS_PUBLIC` (false) |
  | both: SSRF policy | `APIGW_SSRF_ALLOW_HTTP` (false), `APIGW_SSRF_ALLOWED_PORTS` (80,443,8080,8443), `APIGW_SSRF_ALLOWED_CIDRS` (empty), `APIGW_SSRF_ALLOW_LOOPBACK` (false, development only) |
  | gateway-service routing | `GATEWAY_ROUTES_REFRESH_INTERVAL` (30s, at least 1s) |
  | gateway-service authentication | `API_KEY_PEPPER` (**required**, the same value as admin-service; startup fails without it, and the value is never logged), `GATEWAY_AUTH_CACHE_TTL` (30s), `GATEWAY_AUTH_NEGATIVE_CACHE_TTL` (30s), `GATEWAY_AUTH_CACHE_MAX_SIZE` (100000), `GATEWAY_AUTH_LOOKUP_TIMEOUT` (2s), `GATEWAY_AUTH_THROTTLE_ENABLED` (true), `GATEWAY_AUTH_THROTTLE_MAX_FAILURES` (20), `GATEWAY_AUTH_THROTTLE_WINDOW` (1m), `GATEWAY_AUTH_THROTTLE_REDIS_TIMEOUT` (250ms) |
  | gateway-service rate limiting | `GATEWAY_RATE_LIMIT_ENABLED` (true), `GATEWAY_RATE_LIMIT_REDIS_TIMEOUT` (200ms), `GATEWAY_RATE_LIMIT_POLICY_REFRESH_INTERVAL` (60s, at least 1s), `GATEWAY_RATE_LIMIT_POLICY_LOAD_TIMEOUT` (5s), `GATEWAY_RATE_LIMIT_FAIL_CLOSED_RETRY_AFTER` (5s); default policy when no row applies: `GATEWAY_RATE_LIMIT_DEFAULT_ENABLED` (true), `GATEWAY_RATE_LIMIT_DEFAULT_BURST` (100), `GATEWAY_RATE_LIMIT_DEFAULT_REPLENISH_TOKENS` (100), `GATEWAY_RATE_LIMIT_DEFAULT_REPLENISH_PERIOD_SECONDS` (60); circuit breaker: `GATEWAY_RATE_LIMIT_CB_FAILURE_RATE` (50), `GATEWAY_RATE_LIMIT_CB_WINDOW` (20), `GATEWAY_RATE_LIMIT_CB_MIN_CALLS` (5), `GATEWAY_RATE_LIMIT_CB_OPEN_DURATION` (5s), `GATEWAY_RATE_LIMIT_CB_HALF_OPEN_CALLS` (3) |
  | gateway-service request logs (Phase 9) | `GATEWAY_REQUEST_LOG_ENABLED` (true), `GATEWAY_INSTANCE_ID` (host name; stored per row, at most 64 characters), `GATEWAY_REQUEST_LOG_BUFFER_CAPACITY` (10000), `GATEWAY_REQUEST_LOG_BATCH_SIZE` (500), `GATEWAY_REQUEST_LOG_FLUSH_INTERVAL` (1s), `GATEWAY_REQUEST_LOG_INSERT_TIMEOUT` (10s), `GATEWAY_REQUEST_LOG_RETRY_INITIAL_BACKOFF` (1s), `GATEWAY_REQUEST_LOG_RETRY_MAX_BACKOFF` (30s), `GATEWAY_REQUEST_LOG_SHUTDOWN_TIMEOUT` (10s) |
  | admin-service analytics (Phase 9) | `ADMIN_ANALYTICS_QUERY_TIMEOUT` (10s, at least 1s), `ADMIN_ANALYTICS_DEFAULT_RANGE` (24h), `ADMIN_ANALYTICS_MAX_RANGE` (31d), `ADMIN_ANALYTICS_MAX_BUCKETS` (1500), `ADMIN_ANALYTICS_MAX_RESULT_WINDOW` (10000) |
  | gateway-service config events | `GATEWAY_CONFIG_EVENTS_SUBSCRIBE` (true), `GATEWAY_CONFIG_VERSION_POLL_INTERVAL` (5s, at least 100ms), `GATEWAY_CONFIG_MISSED_EVENT_GRACE` (1s), `GATEWAY_CONFIG_REDIS_TIMEOUT` (2s) |
  | gateway-service client address (Phase 11) | `GATEWAY_TRUSTED_PROXIES` (empty: `X-Forwarded-For` is always ignored; comma-separated CIDR blocks of trusted reverse proxies, `0.0.0.0/0` and `::/0` refused) |
  | gateway-service HTTP client | `GATEWAY_CONNECT_TIMEOUT_MS` (2000; each service's `connect_timeout_ms` overrides it), `GATEWAY_RESPONSE_TIMEOUT` (5s; fallback only, each service has `response_timeout_ms`), `GATEWAY_HTTPCLIENT_MAX_CONNECTIONS` (500 per backend address), `GATEWAY_HTTPCLIENT_ACQUIRE_TIMEOUT_MS` (2000), `GATEWAY_HTTPCLIENT_MAX_IDLE_TIME` (15s) |
  | gateway-service resilience | `GATEWAY_ROUTE_MAX_CONCURRENT_CALLS` (25 concurrent requests per route and instance; no waiting), `GATEWAY_CIRCUIT_BREAKER_ENABLED` (true), `GATEWAY_CIRCUIT_BREAKER_FAILURE_RATE` (50), `GATEWAY_CIRCUIT_BREAKER_WINDOW` (20), `GATEWAY_CIRCUIT_BREAKER_MIN_CALLS` (10), `GATEWAY_CIRCUIT_BREAKER_OPEN_DURATION` (30s), `GATEWAY_RETRY_RETRIES` (1, 0–3), `GATEWAY_RETRY_FIRST_BACKOFF` (50ms), `GATEWAY_RETRY_MAX_BACKOFF` (500ms) |
  | both | `REDIS_HOST` (`localhost`), `REDIS_PORT` (6379), `REDIS_PASSWORD`, `REDIS_TIMEOUT` (2s), `REDIS_CONNECT_TIMEOUT` (2s) |
  | demo-backend | `DEMO_BACKEND_PORT` (8090) |

- **JWT secret.** `ADMIN_JWT_SECRET` must be standard Base64 of at least 32 random bytes, for example the
  output of `openssl rand -base64 48`. The service checks only the format and the decoded length; it cannot
  check that the value is truly random. Rotating the secret invalidates every issued token and changes the
  username identifiers in the logs.
- **Management tokens.** Generate `GATEWAY_MANAGEMENT_TOKEN` and `ADMIN_MANAGEMENT_TOKEN` the same way
  (`openssl rand -base64 32`), one per service, and give each to Prometheus as a credentials file. Keep the
  management ports on the monitoring network only.
- **API key pepper.** Generate `API_KEY_PEPPER` the same way (`openssl rand -base64 48`). Changing it makes
  every issued API key unusable, because stored hashes no longer match.
- **Bootstrap credentials.** After the first start has created the administrator, remove
  `BOOTSTRAP_ADMIN_USERNAME` and `BOOTSTRAP_ADMIN_PASSWORD` from the environment. admin-service logs a
  warning while they are still set.
- **Windows time zone issue.** On Windows with the India Standard Time zone, the JVM reports the legacy zone
  name `Asia/Calcutta`, which the `postgres:18.7` image rejects when a connection is opened. The build
  already passes `-Duser.timezone=Asia/Kolkata` to test JVMs. Any service started outside Maven tests against
  this database needs the same JVM option (or `UTC`). See [docs/compatibility.md §5](docs/compatibility.md).

## 10. Testing

Tests follow a naming convention:

- `*Test`: unit tests, run by Maven Surefire. No Docker needed.
- `*IT`: integration tests, run by Maven Failsafe. They use Testcontainers with real PostgreSQL 18.7 and
  Redis 8.10.5, so Docker is required.
- `*E2E`: end-to-end tests in the `e2e-tests` module, run by Maven Failsafe only with the `e2e` profile. They
  build the images and start the whole Docker Compose deployment as a separate project (`apigw-e2e`, host ports
  18080/18081), test it through Nginx and remove it afterwards. Docker and the secrets folder from
  `deploy/generate-secrets.ps1` are required. Details: [docs/deployment.md §9](docs/deployment.md#9-end-to-end-tests).

| Command | Runs |
|---|---|
| `.\mvnw.cmd -B -ntp verify` | Build + unit tests + integration tests |
| `.\mvnw.cmd -B -ntp clean verify -DskipITs` | Build + unit tests only |
| `.\mvnw.cmd -B -ntp -Pe2e verify` | Build + unit + integration + end-to-end tests |
| `.\mvnw.cmd -B -ntp -Pe2e verify -pl e2e-tests` | End-to-end tests only (after a build has packaged the jars); add `-De2e.keep=true` to leave the stack running |

The test JVM time zone defaults to `Asia/Kolkata` (see the Windows note above) and can be overridden, for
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
their results are in [docs/performance.md](docs/performance.md).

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
| e2e-tests | — | — | 34 (9 classes; coverage in [docs/deployment.md §9](docs/deployment.md#9-end-to-end-tests)) |
| **Total** | **830** | **268** | **34** (1,132 tests in all) |

The E2E suite also passed 34/34 in a second, separate `-pl e2e-tests` run, which kept the stack running so it
could be inspected:
- every service was healthy and `nginx -t` passed;
- the Nginx access log showed traffic on both gateways, including requests that failed over;
- no secret value appeared in any container log, `docker inspect` output, process command line or image history.
  The bootstrap password is in admin-service's own process environment, by design.

After the runs, no `apigw-e2e` container, volume, network, client container or `:e2e` image was left. This verifies the deployment **on Docker
Desktop for Windows**; it is not a validation in a production environment
([docs/deployment.md §10](docs/deployment.md#10-limitations-and-platform-requirements)).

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

## 11. Current implementation status

| Phase | Scope | Status |
|---|---|---|
| 1 | Requirements and architecture | ✅ Complete |
| 2 | Maven multi-module scaffold, wrapper, dependency verification | ✅ Complete |
| 3 | Database schema, Flyway migrations, JPA and R2DBC persistence, tests | ✅ Complete |
| 4 | Admin authentication (BCrypt, JWT, roles, lockout, login throttling, bootstrap admin) | ✅ Complete |
| 5 | Admin management REST APIs, API key generation/revocation, SSRF validation, after-commit events, OpenAPI | ✅ Complete |
| 6 | Gateway routing and resilience, demo backend endpoints, request/error boundaries, connection-time SSRF | ✅ Complete |
| 7 | Gateway API-key authentication, access checks, caching, revocation propagation | ✅ Complete |
| 8 | Redis Lua token-bucket rate limiting, fail-open/fail-closed | ✅ Complete |
| 9 | Request-log persistence (bounded buffer, batched idempotent writer) and analytics API | ✅ Complete |
| 10 | Observability: management ports, health groups and probes, gateway and admin metrics, Prometheus; plus three fixes found while verifying it (JWT tampering test, backend transport-failure classification, configuration-version startup race) | ✅ Complete (closed 2026-12-22) |
| 11 | Trusted-proxy client address, Docker images, Docker Compose with 2 gateways + Nginx on 3 networks, least-privilege PostgreSQL roles, Redis ACL and persistence, secrets outside the repository, end-to-end tests (`-Pe2e`) | ✅ Complete (closed 2026-12-22; verified on Docker Desktop for Windows, not in a production environment) |
| 12 | Monitoring, performance testing and optimization: k6 harness on an isolated Compose project, baseline/sustained/spike/stress benchmarks, profiling, three optimizations (G1 for the gateway, one transaction per request-log batch, first-load policy retry) | ✅ Complete (closed 2026-12-23). Failure drills under load completed afterwards: [docs/failure-drills.md](docs/failure-drills.md) |

What this means in practice:

- **Works and is tested:** the database schema and migrations, persistence code in both services, database
  error translation, connection pooling, and admin authentication (login, JWT access tokens, Redis lockout,
  per-IP login throttle, BCrypt concurrency limit, login body limit, bootstrap administrator), role-based
  authorization, the management REST API, API key generation and revocation, write-time SSRF validation,
  after-commit config-change events, OpenAPI documentation, (Phase 6) gateway routing with timeouts,
  retries, circuit breakers, Problem Details errors, connection-time SSRF checks, one log line per request and
  the demo backend, and (Phase 7) API-key authentication, trusted client identity, service-level access
  control, credential and grant caching, change propagation to every gateway instance and failed-attempt
  throttling, and (Phase 8) distributed token-bucket rate limiting with policy precedence, live policy
  changes, `429`/`X-RateLimit-*` responses and per-service fail-open / fail-closed, and (Phase 9) persistence
  of every gateway request (best effort, at most once) and the read-only analytics API, and (Phase 10) separate
  token-protected management ports, liveness/readiness probes and Prometheus metrics with bounded labels, and
  (Phase 11) the Docker Compose deployment behind Nginx with network isolation, least-privilege database roles,
  a locked-down persistent Redis and file-based secrets, checked by 34 end-to-end tests on Docker Desktop, and
  (Phase 12) k6 load tests against an isolated copy of that deployment, with measured results, and failure drills
  under load (Redis, PostgreSQL, gateway and backend outages; [docs/failure-drills.md](docs/failure-drills.md)).
- **Does not exist yet:** a deployed Prometheus server, Grafana dashboards and alerting rules, request-log
  retention, backups.
- **Not production-ready:** TLS, high availability for Nginx, Redis and PostgreSQL, a secret manager,
  validation on a real production platform and performance testing on production hardware are all still
  outstanding (performance testing and failure drills were done on Docker Desktop only), and the
  limitations below apply (deployment limitations: [docs/deployment.md §10](docs/deployment.md#10-limitations-and-platform-requirements)).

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
| 4 | The unique index on `log_id` costs one index update per inserted row. Phase 12 measured the writer at up to about 1,100 rows/s (both gateways) without drops once each batch was one transaction; the index's share was not measured separately. If `request_logs` is partitioned later, the unique key must include the partition column, for example `(log_id, created_at)`. | Measured in Phase 12 ([docs/performance.md](docs/performance.md)) |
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
| 12 | A Redis call that exceeds the timeout is treated as a failure (fail mode applies), but the script may still have run in Redis and used a token: the client is then refused (fail-closed) or let through unlimited (fail-open) while the quota still shrinks (under-admission, never over-admission). In the Phase 12 benchmarks Redis calls averaged 0.4–1.1 ms once warm; only in the first minute after a start (cold JVM) did they exceed 200 ms. | Accepted; tune `GATEWAY_RATE_LIMIT_REDIS_TIMEOUT` per environment; measured in Phase 12 ([docs/performance.md](docs/performance.md)) |

## 12. Planned future enhancements

These features are designed in [docs/architecture.md](docs/architecture.md) but **not implemented**.

**Gateway (data plane)** (path-prefix routing, timeouts, circuit breakers, retries, Problem Details errors and
the connection-time SSRF check exist since Phase 6; API-key authentication, access control and revocation
propagation since Phase 7; distributed rate limiting since Phase 8; request-log persistence since Phase 9)
- A durable hand-off for request logs (records in memory are lost on a crash).

**Administration (control plane)**
- Request-log retention and pre-aggregated analytics. The management API exists since Phase 5 and the
  analytics API since Phase 9.

**Operations** (metrics and health groups exist since Phase 10; the Compose deployment, least-privilege
database roles and end-to-end tests since Phase 11)
- A deployed Prometheus server, an optional Grafana dashboard and alerting rules.
- Fixes for the failure-drill findings ([docs/failure-drills.md §9](docs/failure-drills.md#9-findings-defects-and-recommendations)):
  a shorter Redis reconnect delay, an end-to-end request deadline, sampled WARN logging.
- Asynchronous console logging and a timeout for the
  first route load ([docs/performance.md §7](docs/performance.md#7-not-changed-recommendations)).
- TLS termination, high availability for Nginx, Redis and PostgreSQL, a secret manager, backups, and validation
  on a real production platform.

Documented limitations of the design, such as best-effort log persistence, the bounded revocation delay and
no rate limiting while Redis is down in fail-open mode, are listed in
[docs/architecture.md §16](docs/architecture.md).

## 13. Documentation

| Document | Contents |
|---|---|
| [docs/architecture.md](docs/architecture.md) | Requirements, system design, rate limiting, security, SSRF, Redis and deployment design, roadmap, known limitations |
| [docs/architecture-diagram.md](docs/architecture-diagram.md) | Component diagrams, request and admin-login flows, implementation status of each component |
| [docs/database.md](docs/database.md) | Tables, relationships, constraints, indexes, migration strategy, validation and error handling, pooling |
| [docs/observability.md](docs/observability.md) | Management ports, health probes, metric catalogue, label rules, Prometheus |
| [docs/deployment.md](docs/deployment.md) | Docker Compose deployment, networks, Nginx, secrets, PostgreSQL roles, Redis, commands, end-to-end tests, limitations, troubleshooting |
| [docs/performance.md](docs/performance.md) | Load-test harness, baseline, sustained, spike and stress benchmarks, bottlenecks, optimizations and recommendations (Phase 12) |
| [docs/failure-drills.md](docs/failure-drills.md) | Redis, PostgreSQL, gateway instance and backend failures under load, recovery and stability, findings and limitations |
| [docs/compatibility.md](docs/compatibility.md) | Verified dependency versions, container images, compatibility notes and sources |
