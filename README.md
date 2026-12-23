# Scalable API Gateway & Rate Limiting System

A horizontally scalable API gateway built with Java 21, Spring Boot 4 and Spring Cloud Gateway, featuring
Redis-backed distributed rate limiting, API-key authentication, centralized routing and resilient request
processing.

**Author:** Richa Singh · [MIT License](LICENSE)

> **Status:** all 12 development phases are complete, and five failure drills under load have passed
> ([docs/failure-drills.md](docs/failure-drills.md)). The full build passes with **1,142 automated tests**.
> The system has been verified on **Docker Desktop for Windows** only. It has not been validated on real
> production infrastructure and is **not production-ready**
> ([status and limitations](#13-implementation-status-and-limitations)).

## Table of contents

1. [Project overview and problem statement](#1-project-overview-and-problem-statement)
2. [Key features](#2-key-features)
3. [System architecture](#3-system-architecture)
4. [Technology stack](#4-technology-stack)
5. [Project directory structure](#5-project-directory-structure)
6. [Prerequisites](#6-prerequisites)
7. [Setup and installation](#7-setup-and-installation)
8. [Running the application](#8-running-the-application)
9. [API documentation](#9-api-documentation)
10. [Testing and quality assurance](#10-testing-and-quality-assurance)
11. [Performance highlights](#11-performance-highlights)
12. [Security architecture](#12-security-architecture)
13. [Implementation status and limitations](#13-implementation-status-and-limitations)
14. [Documentation](#14-documentation)
15. [License](#15-license)

## 1. Project overview and problem statement

In a microservices system, an API gateway is the single entry point in front of the backend services. Without
one, every service implements its own authentication, rate limiting, logging, timeouts and routing: duplicated,
inconsistent logic with no central visibility.

Rate limiting is the hardest part to scale. When limits live in each instance's memory, the effective limit is
multiplied by the number of instances: three instances each allowing "100 requests/minute" admit 300. This
project keeps every token bucket in Redis and updates it with one atomic Lua script per request, so all gateway
instances share one exact quota.

The gateway:

- **authenticates** clients with API keys and **authorizes** each call against per-service grants;
- **routes** requests to backend services by path prefix, with configuration changes applied without restarts;
- **rate-limits** per client and per service, consistently across all gateway instances;
- **protects backends** with timeouts, circuit breakers, concurrency limits and safe retries;
- **records** every request, including rejected and failed ones, and offers an analytics API;
- is managed through a secured **administration API** for clients, keys, services, grants and limits.

The system is split into a reactive **data plane** (`gateway-service`) and a blocking-I/O **control plane**
(`admin-service`). Requirements and objectives: [docs/architecture.md §1](docs/architecture.md#1-requirements).

## 2. Key features

| Area | Implementation |
|---|---|
| **API-key authentication** | Keys `agw_` + 43 Base64URL characters (256 random bits), stored only as `HMAC-SHA256(pepper, key)`. Per-instance Caffeine cache (30 s); identical `401` for unknown, revoked and expired keys; `403` for suspended clients; Redis-backed failed-attempt throttle per client address. |
| **Service access control** | A client needs a grant for the route's backend service (`403` otherwise). The gateway sets a trusted `X-Client-Id` header and never forwards the API key. |
| **Distributed rate limiting** | Token bucket in one atomic Redis Lua script (`EVALSHA`, one round trip) with fixed-point arithmetic and Redis `TIME`. Policy precedence: client + service > client > service > default. `429` with `Retry-After` and `X-RateLimit-*` headers. Per-service **fail-open / fail-closed** with a 200 ms timeout and a circuit breaker. |
| **Routing and resilience** | Routes loaded from PostgreSQL (longest path prefix wins), per-service timeouts, `GET`/`HEAD` retry, a circuit breaker and a concurrency limit (bulkhead) per route, RFC 9457 Problem Details errors, connection-time SSRF check against DNS rebinding, redirects never followed. |
| **Live configuration** | admin-service publishes change events on Redis after commit. Gateways evict caches and reload routes and policies within milliseconds, within about 6 s if an event is lost (version poll), and within at most 30 s while Redis is unreachable. |
| **Request logs and analytics** | One `request_logs` row per request for all 18 outcomes, through a bounded, non-blocking buffer and batched, idempotent inserts (best effort, at most once). Read-only analytics API: overview, requests, per client, per service, errors. |
| **Admin control plane** | JWT login (HS256, 15 minutes), roles `ADMIN` / `VIEWER`, BCrypt, Redis-backed lockout and per-IP login throttle, management REST API with OpenAPI / Swagger UI. |
| **Observability** | Separate token-protected management ports, liveness and readiness probes, Prometheus metrics with bounded labels. |
| **Deployment** | Docker Compose: Nginx load balancer in front of **two gateway instances**, three isolated networks, least-privilege PostgreSQL roles, Redis ACL and AOF persistence, secrets outside the repository. |

Per-phase implementation details: [docs/architecture.md, Appendix A](docs/architecture.md#appendix-a-implementation-reference-by-phase).

## 3. System architecture

### 3.1 Component overview

```mermaid
flowchart LR
    C["API clients<br/>X-API-Key header"] -->|"HTTP 127.0.0.1:8080"| N["Nginx<br/>round-robin load balancer"]

    subgraph GW["Gateway tier: Spring Cloud Gateway (WebFlux)"]
        G1["gateway-1"]
        G2["gateway-2"]
    end

    N --> G1
    N --> G2

    GW -->|"API-key and grant lookup (cached)<br/>batched request-log inserts (R2DBC)"| PG[("PostgreSQL")]
    GW <-->|"token-bucket Lua script<br/>config events and version poll"| R[("Redis")]
    GW -->|"proxied request<br/>API key removed, X-Client-Id set"| B["Backend services<br/>(demo-backend)"]

    A["Administrator<br/>JWT"] -->|"HTTP 127.0.0.1:8081"| ADM["admin-service<br/>Spring MVC + JPA"]
    ADM -->|"JDBC / JPA, Flyway migrations"| PG
    ADM -->|"after commit: INCR version<br/>PUBLISH config event"| R
```

All components shown are implemented. In the Compose deployment clients reach Nginx over **plain HTTP on
127.0.0.1** (TLS is not configured), and PostgreSQL, Redis and Nginx are single instances. Networks, addresses
and ports: [docs/deployment.md §1](docs/deployment.md#1-overview). Detailed component and sequence diagrams
(request path, admin login, management writes, shared rate-limit state, configuration propagation):
[docs/architecture-diagram.md](docs/architecture-diagram.md).

### 3.2 Request flow through a gateway instance

1. Nginx forwards the request to one of the two gateways and sets `X-Forwarded-For` to the real peer address.
2. The gateway assigns a request id and resolves the client address (trusting only the configured proxy).
3. **Authentication:** the API key's HMAC is looked up in the cache, or in PostgreSQL on a miss.
4. **Routing and access:** the route is matched by path prefix and the client's grant for the service is checked.
5. **Rate limiting:** one `EVALSHA` of the token-bucket script in Redis decides; an empty bucket gives `429`.
6. **Proxying:** the request goes to the backend under the route's timeouts, circuit breaker and concurrency limit.
7. **Logging:** one log line, and one record buffered and inserted into `request_logs` in a background batch.

### 3.3 Database schema

PostgreSQL, owned and migrated by admin-service with Flyway V1–V9. Columns, constraints and indexes:
[docs/database.md](docs/database.md).

```mermaid
erDiagram
    ADMIN_USERS |o--o{ CLIENTS : "created_by (SET NULL)"
    ADMIN_USERS |o--o{ CLIENT_SERVICE_ACCESS : "granted_by (SET NULL)"
    CLIENTS ||--o{ API_KEYS : "owns (CASCADE)"
    CLIENTS ||--o{ CLIENT_SERVICE_ACCESS : "is granted (CASCADE)"
    BACKEND_SERVICES ||--o{ CLIENT_SERVICE_ACCESS : "grants (CASCADE)"
    CLIENTS |o--o{ RATE_LIMIT_CONFIGS : "limited by (CASCADE)"
    BACKEND_SERVICES |o--o{ RATE_LIMIT_CONFIGS : "limited by (CASCADE)"
    CLIENTS ||..o{ REQUEST_LOGS : "logical reference only"
    BACKEND_SERVICES ||..o{ REQUEST_LOGS : "logical reference only"
```

`request_logs` is append-only and has no foreign keys by design. An ER diagram with the main columns is in
[docs/architecture.md §9.2](docs/architecture.md#92-er-diagram).

### 3.4 Key design decisions

| Decision | Reason |
|---|---|
| Data plane / control plane split | Blocking JDBC would stall the gateway's event loop, so the gateway uses R2DBC and reactive Redis, while admin-service uses Spring MVC + JPA on virtual threads and owns the schema. |
| Token bucket in Redis via Lua | One atomic script per request keeps limits exact across any number of gateway instances. |
| Per-service fail-open / fail-closed | Each backend chooses whether requests pass or are refused while Redis is unavailable. |
| API keys stored only as HMAC-SHA256 hashes | The database never contains usable keys. |
| Package-by-feature | Code is grouped by feature (`client`, `apikey`, `ratelimit`, …), not by layer. |

Full design rationale: [docs/architecture.md](docs/architecture.md).

## 4. Technology stack

Versions as resolved by Maven; sources and image digests in [docs/compatibility.md](docs/compatibility.md).

| Area | Technology | Version |
|---|---|---|
| Language and build | Java (Eclipse Temurin), Apache Maven via the Maven Wrapper | 21 LTS, Maven 3.9.16 (wrapper 3.3.4) |
| Framework | Spring Boot, Spring Framework | 4.2.1, 7.1.1 |
| Gateway and resilience | Spring Cloud Gateway (release train 2026.0.1), Spring Cloud CircuitBreaker + Resilience4j | 5.1.1, 5.1.0 / 2.4.0 |
| Security | Spring Security, OAuth2 resource server for admin JWTs (HS256) | 7.2.1 |
| Database | PostgreSQL, Flyway, Hibernate ORM / Spring Data JPA, HikariCP, R2DBC PostgreSQL / Pool | 18.7, 12.11.0, 7.4.18 / 4.2.1, 7.1.0, 1.1.3 / 1.0.2 |
| Cache and rate-limit store | Redis with the Lettuce client; Caffeine (in-memory caches) | 8.10.5, Lettuce 7.8.0; Caffeine 3.3.1 |
| API documentation | springdoc-openapi (Swagger UI) | 3.3.0 |
| Observability | Spring Boot Actuator, Micrometer, Prometheus registry | Micrometer 1.18.1, Prometheus client 1.10.0 |
| Testing | JUnit Jupiter, Mockito, AssertJ, Reactor Test, Testcontainers, k6 | 6.1.3, 5.24.0, 3.27.7, 3.9.1, 2.0.5, k6 2.4.0 |
| Deployment | Docker Compose, Nginx (`nginxinc/nginx-unprivileged`), Eclipse Temurin JRE base image | Compose v5.8.1 (tested), 1.30.6, 21.0.13.1 |

## 5. Project directory structure

```text
Scalable-API-Gateway-Rate-Limiting/
├── pom.xml              Parent POM: modules, versions, Enforcer, Surefire/Failsafe, e2e profile
├── mvnw, mvnw.cmd       Maven Wrapper (downloads Maven 3.9.16 and checks its SHA-256)
├── gateway-common/      Shared plain Java: enums, API-key generator and hasher, SSRF policy, events
├── gateway-service/     Data plane: Spring Cloud Gateway (WebFlux), R2DBC, reactive Redis, Lua script
├── admin-service/       Control plane: Spring MVC, JPA, Flyway migrations V1–V9, login Lua scripts
├── demo-backend/        Sample backend: echo, status, delay, failure, redirect and orders endpoints
├── e2e-tests/           End-to-end tests against the Docker Compose deployment (profile -Pe2e)
├── deploy/              Compose files, .env.example, secret generator, nginx/, postgres/, redis/
├── load-tests/          k6 scenarios, load-test and failure-drill runners (results are git-ignored)
├── scripts/             Local demonstrations: authentication, rate limiting, request logs, observability
├── docs/                Architecture, diagrams, database, deployment, observability, performance, drills
└── LICENSE              MIT License
```

Each service module has its own `Dockerfile` and `.dockerignore`. Package-level layout:
[docs/architecture.md, Appendix D](docs/architecture.md#appendix-d-detailed-project-directory-structure).

## 6. Prerequisites

| Requirement | Needed for |
|---|---|
| **JDK 21** (developed with Eclipse Temurin 21.0.13.1); the build fails on older JDKs | Building and all tests |
| **Docker** (Docker Desktop with WSL 2 on Windows) with the `docker compose` CLI | Integration tests (Testcontainers), the Compose deployment, end-to-end and load tests |
| Internet access on the first run | The wrapper downloads Maven; dependencies and container images |

No separate Maven installation is needed. The project has been developed and verified on **Windows 11** with
PowerShell; the commands below are for PowerShell. The `mvnw` script for Linux/macOS is included, but the
build has not been verified there.

## 7. Setup and installation

```powershell
java -version                                  # must report 21
.\mvnw.cmd -B -ntp clean verify -DskipITs      # build and unit tests (no Docker needed)
.\mvnw.cmd -B -ntp verify                      # plus integration tests (Docker must be running)
```

On Windows with the India Standard Time zone, services started outside Maven need `-Duser.timezone=Asia/Kolkata`
(or `UTC`) because `postgres:18.7` rejects the legacy zone name `Asia/Calcutta`; the build already sets it for
tests ([docs/compatibility.md §5](docs/compatibility.md#5-notes-and-decisions)).

## 8. Running the application

### 8.1 Docker Compose deployment

Nginx, two gateway instances, admin-service, demo-backend, PostgreSQL and Redis:

```powershell
.\mvnw.cmd -B -ntp package -DskipTests      # build the three jars the images contain
.\deploy\generate-secrets.ps1              # first time only: generates secrets outside the repository
cd deploy
docker compose up -d --build --wait         # returns when every service is healthy
docker compose ps -a                        # db-grants Exited (0), everything else healthy
docker compose down                         # stop and remove containers; data volumes are kept
```

| Endpoint | Address |
|---|---|
| API traffic (Nginx, load-balanced over both gateways) | `http://127.0.0.1:8080` |
| Admin API | `http://127.0.0.1:8081` |

The secret generator also creates the first administrator account. Secret handling, health checks, management
tokens, secret rotation and troubleshooting: [docs/deployment.md](docs/deployment.md) (secrets in
[§5](docs/deployment.md#5-secrets)).

### 8.2 Local demonstrations without Compose

Four scripts in [scripts/](scripts/) start PostgreSQL and Redis in Docker and the services as local Java
processes, then check the behaviour over real HTTP: `demo-gateway-auth.ps1`, `demo-rate-limiting.ps1` (two
gateway instances), `demo-request-logs.ps1` and `demo-observability.ps1`. Usage and every configuration
variable: [docs/deployment.md §12](docs/deployment.md#12-running-the-services-without-compose-local-demonstrations-and-configuration).

## 9. API documentation

### 9.1 Gateway API (data plane)

Clients call `http://127.0.0.1:8080/<pathPrefix>/…` with the header `X-API-Key`. The path prefix selects the
backend service. Errors are RFC 9457 Problem Details with a stable code, for example `401`, `403`,
`429` (with `Retry-After` and `X-RateLimit-*` headers), `503 RATE_LIMIT_UNAVAILABLE`, `503 AUTH_UNAVAILABLE`
and `503 UPSTREAM_UNAVAILABLE`.

### 9.2 Admin API (control plane)

All endpoints are under `/api/v1` on admin-service and need a bearer JWT, except login. Reads need `ADMIN` or
`VIEWER`; every write needs `ADMIN`.

| Resource | Operations |
|---|---|
| `/auth/login`, `/auth/me` | Log in (public, returns a 15-minute access token); show the current identity |
| `/clients` | Create, list (filter, paginated), get, replace (`PUT` with `version`), suspend, activate, delete |
| `/clients/{clientId}/api-keys` | Issue (key shown once), list, get, revoke |
| `/backend-services` | Create, list, get, replace, delete; target URLs are SSRF-checked on save |
| `/clients/{clientId}/access` | Grant, list, get and revoke a client's access to a service |
| `/rate-limits` | Create, list, get, replace and delete policies scoped by client and/or service |
| `/analytics/…` | Read-only: `overview`, `requests`, `clients/{clientId}`, `services/{serviceId}`, `errors` |

Example login in PowerShell:

```powershell
$body  = @{ username = '<admin-username>'; password = '<admin-password>' } | ConvertTo-Json
$token = (Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8081/api/v1/auth/login `
          -ContentType 'application/json' -Body $body).accessToken
Invoke-RestMethod -Uri http://127.0.0.1:8081/api/v1/clients -Headers @{ Authorization = "Bearer $token" }
```

**OpenAPI:** springdoc serves the OpenAPI document at `/v3/api-docs` and Swagger UI at `/swagger-ui.html` on
admin-service. Both require a bearer token unless `ADMIN_API_DOCS_PUBLIC=true` is set for local development.
Full endpoint, validation and error reference:
[docs/architecture.md §7.6](docs/architecture.md#76-admin-management-api-implemented-in-phase-5) and
[§4.6](docs/architecture.md#46-analytics-api-admin-service-implemented-in-phase-9).

## 10. Testing and quality assurance

### 10.1 Automated tests

| Suffix | Kind | Runs with |
|---|---|---|
| `*Test` | Unit tests | Maven Surefire; no Docker |
| `*IT` | Integration tests with real PostgreSQL 18.7 and Redis 8.10.5 (Testcontainers) | Maven Failsafe; Docker |
| `*E2E` | End-to-end tests through Nginx against the whole Compose deployment (separate project `apigw-e2e`) | Maven Failsafe with `-Pe2e`; Docker and generated secrets |

| Command | Runs |
|---|---|
| `.\mvnw.cmd -B -ntp verify` | Build, unit and integration tests |
| `.\mvnw.cmd -B -ntp -Pe2e verify` | Build, unit, integration and end-to-end tests |
| `.\mvnw.cmd -B -ntp -Pe2e verify -pl e2e-tests` | End-to-end tests only (after a build); `-De2e.keep=true` leaves the stack running |

**Latest full verification (2026-12-23):** `.\mvnw.cmd -B -ntp -Pe2e verify`, **BUILD SUCCESS** in 8 min 01 s
on Windows 11 with JDK 21 and Docker Desktop (WSL 2, linux/amd64).

| Module | Unit tests | Integration tests | End-to-end tests |
|---|---|---|---|
| gateway-common | 181 | — | — |
| demo-backend | 11 | — | — |
| gateway-service | 307 | 135 | — |
| admin-service | 341 | 133 | — |
| e2e-tests | — | — | 34 |
| **Total** | **840** | **268** | **34** (1,142 tests, 0 failures, 0 errors, 0 skipped) |

The integration tests include two gateway instances sharing one rate-limit quota, the Lua script against real
Redis, Redis and PostgreSQL outages, and a real Prometheus server scraping the gateway. Every test suite:
[docs/architecture.md, Appendix C](docs/architecture.md#appendix-c-test-suites-and-verification-history);
end-to-end coverage: [docs/deployment.md §9](docs/deployment.md#9-end-to-end-tests).

### 10.2 Failure drills under load

Run at 200 requests/s against the Compose deployment on Docker Desktop; all five passed. Full report:
[docs/failure-drills.md](docs/failure-drills.md).

| Drill | Result |
|---|---|
| 1. Redis failure | Fail-open services served every request (0 unexpected errors); fail-closed services refused with `503 RATE_LIMIT_UNAVAILABLE`. Rate limiting resumed up to ~35 s after Redis returned (reconnect delay). |
| 2. PostgreSQL failure | Cached API keys worked until the 30 s cache TTL, then `503 AUTH_UNAVAILABLE`, as designed; no request log lost. |
| 3. Gateway instance failure | One gateway stopped, the other killed, in turn: **0 client errors in 90,001 requests**. |
| 4. Backend failure | Fast `503 UPSTREAM_UNAVAILABLE` from the circuit breaker; traffic resumed within its 30 s open duration. |
| 5. Recovery and stability | All services healthy; 5-minute load test with 0 errors (p99 10.42 ms); 15 of 15 functional checks passed. |

## 11. Performance highlights

Measured with k6 (in Docker) through Nginx against an isolated copy of the Compose deployment, on one Docker
Desktop machine (12 CPUs, shared by all components and the load generator). **These are measurements on
Docker Desktop, not production capacity.** Full report: [docs/performance.md](docs/performance.md); harness:
[load-tests/README.md](load-tests/README.md).

| Scenario | Result |
|---|---|
| Sustained 200 requests/s, 10 minutes, 3 runs | p99 7.7–8.1 ms, 0 errors, traffic split evenly over both gateways |
| Stress to 800 requests/s, before → after optimization | p99 27.4 → 10.6 ms, max 1,574 → 151 ms, 0 errors |
| Extended stress 800 → 1,400 requests/s, before → after | p99 over the run 66.2 → 18.5 ms; request logs dropped 104,619 → 0; p99 39.3 ms at the 1,400 requests/s step alone |
| Gateway CPU per request | 3.14 → 2.59 ms (about 18 % lower) |

Three optimizations, each found by profiling and covered by unit tests:

- the G1 garbage collector instead of the Serial collector for the gateway;
- one transaction per request-log batch instead of one commit per row;
- a 2 s retry of a failed first rate-limit policy load.

## 12. Security architecture

| Area | Controls |
|---|---|
| **API keys** | Shown once at creation, stored only as an HMAC-SHA256 hash with a secret pepper, never logged; malformed keys refused without any database or Redis access. |
| **Admin authentication** | JWT validation restricted to HS256 (`alg: none` refused), BCrypt with a 72-byte limit, 5-attempt lockout and per-IP throttle in Redis, 2 KB login body limit, fail-closed when Redis or PostgreSQL is down. |
| **Authorization** | Roles `ADMIN` / `VIEWER` enforced by URL rules and `@PreAuthorize`; gateway clients need a grant per service. |
| **SSRF protection** | Backend URLs checked when saved, and every resolved address checked again when the gateway connects (DNS rebinding); redirects never followed. |
| **Management ports** | Separate from the API ports; metrics and detailed health only with a token compared in constant time; metric labels never contain keys, ids, paths, addresses or tokens. |
| **Network isolation** | Internal `backend` and `data` Docker networks; only `127.0.0.1` ports published; Nginx overwrites forwarding headers. |
| **Data stores** | Least-privilege PostgreSQL roles (the gateway role only reads configuration and inserts request logs); Redis ACL. |
| **Secrets and containers** | Secrets as Docker Compose secret files outside the repository (read with Spring Boot's config tree); non-root containers with read-only file systems and all capabilities dropped. |

Details: [docs/architecture.md §7](docs/architecture.md#7-authentication-and-security),
[§8](docs/architecture.md#8-ssrf-protection) and
[docs/deployment.md §5–7](docs/deployment.md#5-secrets).

## 13. Implementation status and limitations

| Phase | Scope | Status |
|---|---|---|
| 1–3 | Requirements and architecture; Maven multi-module scaffold; database schema, Flyway migrations, JPA and R2DBC persistence | ✅ Complete |
| 4–5 | Admin authentication; management REST API, API keys, SSRF validation, after-commit events, OpenAPI | ✅ Complete |
| 6–9 | Gateway routing and resilience; API-key authentication and access control; Redis Lua rate limiting; request-log persistence and analytics | ✅ Complete |
| 10 | Observability: management ports, health probes, Prometheus metrics | ✅ Complete |
| 11 | Docker images, Compose with Nginx and two gateways on three networks, least-privilege roles, secrets, end-to-end tests | ✅ Complete |
| 12 | k6 performance testing, profiling, three optimizations; five failure drills under load | ✅ Complete |

**Not production-ready.** The application has been verified on Docker Desktop for Windows. It has not been
validated on real production infrastructure. Still outstanding:

- TLS;
- high availability for Nginx, Redis and PostgreSQL;
- a secret manager;
- backups and request-log retention;
- a deployed Prometheus server with dashboards and alerts;
- validation and performance testing on production infrastructure and hardware.

Main limitations by design:

- **Fail-open means no limit** while Redis is unavailable for that service; requests are marked
  `rateLimitDegraded`.
- **Request logs are best effort, at most once:** records in memory are lost on a crash or buffer overflow.
- **A PostgreSQL outage becomes an authentication outage** once cached keys expire (30 s); no stale credentials
  are served.
- **Rate limiting resumes up to ~35 s after Redis returns** (client reconnect delay, measured in the drills).
- Revocation and configuration changes are bounded by the cache TTL (30 s) while Redis is unreachable.

All limitations: [docs/architecture.md §16](docs/architecture.md#16-known-limitations),
[Appendix B](docs/architecture.md#appendix-b-known-limitations-by-area),
[docs/deployment.md §10](docs/deployment.md#10-limitations-and-platform-requirements) and the drill findings in
[docs/failure-drills.md §9](docs/failure-drills.md#9-findings-defects-and-recommendations).

## 14. Documentation

| Document | Contents |
|---|---|
| [docs/architecture.md](docs/architecture.md) | Requirements, system design, rate limiting, security, SSRF, Redis and deployment design, known limitations; appendices with the per-phase implementation reference, limitations by area, test suites and package layout |
| [docs/architecture-diagram.md](docs/architecture-diagram.md) | Component diagrams; request, admin-login, management-write, rate-limit and configuration-change flows; component status |
| [docs/database.md](docs/database.md) | Tables, ER diagram, constraints, indexes, migrations V1–V9, error handling, pooling |
| [docs/deployment.md](docs/deployment.md) | Docker Compose deployment, networks, Nginx, secrets, PostgreSQL roles, Redis, commands, end-to-end tests, troubleshooting, local runs and configuration variables |
| [docs/observability.md](docs/observability.md) | Management ports, health probes, metric catalogue, label rules, Prometheus |
| [docs/performance.md](docs/performance.md) | Load-test method, baseline, sustained, spike and stress benchmarks, bottlenecks, optimizations, recommendations |
| [docs/failure-drills.md](docs/failure-drills.md) | Redis, PostgreSQL, gateway instance and backend failures under load; recovery and stability; findings |
| [docs/compatibility.md](docs/compatibility.md) | Verified dependency versions, container images, compatibility notes and sources |
| [load-tests/README.md](load-tests/README.md) | Running the k6 load tests and failure drills on the isolated `apigw-load` project |

## 15. License

This project is licensed under the [MIT License](LICENSE). Copyright (c) 2026 Richa Singh.
