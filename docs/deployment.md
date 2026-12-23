# Deployment and End-to-End Testing (Phase 11)

This document describes the Docker Compose deployment in [`deploy/`](../deploy) and the end-to-end (E2E) tests in
[`e2e-tests/`](../e2e-tests) that run against it.

> **Scope of the verification.** Everything here was built and tested on **one Windows 11 machine with Docker
> Desktop (linux/amd64)**, with locally generated secrets and the demo backend. It shows that the containers, networks,
> privileges and request flows behave as designed **on that machine**. It is **not** a validation in a real production
> environment: there is no TLS, no high availability, no external secret manager, no monitoring stack, no load test and
> no test on Linux hosts, other CPU architectures or orchestrators (Kubernetes, Swarm). The project is **not
> production-ready**; see [§10](#10-limitations-and-platform-requirements).

Contents:
1. [Overview](#1-overview)
2. [Services](#2-services)
3. [Networks and isolation](#3-networks-and-isolation)
4. [Nginx reverse proxy and load balancer](#4-nginx-reverse-proxy-and-load-balancer)
5. [Secrets](#5-secrets)
6. [PostgreSQL](#6-postgresql)
7. [Redis](#7-redis)
8. [Commands: build, start, stop, health](#8-commands-build-start-stop-health)
9. [End-to-end tests](#9-end-to-end-tests)
10. [Limitations and platform requirements](#10-limitations-and-platform-requirements)
11. [Troubleshooting](#11-troubleshooting)

---

## 1. Overview

```mermaid
flowchart LR
    host(["Host (127.0.0.1 only)"])
    subgraph edge["edge 172.30.10.0/24 (bridge)"]
        nginx["nginx<br/>.10 :8080"]
        gw1["gateway-1<br/>.11 :8080"]
        gw2["gateway-2<br/>.12 :8080"]
        admin["admin-service<br/>.20 :8081"]
    end
    subgraph backend["backend 172.30.20.0/24 (internal)"]
        demo["demo-backend<br/>.10 :8090"]
    end
    subgraph data["data 172.30.30.0/24 (internal)"]
        pg[("postgres :5432")]
        redis[("redis :6379")]
        grants["db-grants (one-shot)"]
    end
    host -- "127.0.0.1:8080" --> nginx
    host -- "127.0.0.1:8081" --> admin
    nginx --> gw1 & gw2
    gw1 & gw2 --> demo
    gw1 & gw2 --> pg & redis
    admin --> pg & redis
    grants --> pg
```

- **Compose project name:** `apigw` ([`deploy/compose.yml`](../deploy/compose.yml)). Settings that are not secrets
  live in `deploy/.env` (git-ignored; documented in [`deploy/.env.example`](../deploy/.env.example)).
- **Only two host ports are published, both on loopback:** `127.0.0.1:8080` (Nginx, all API traffic) and
  `127.0.0.1:8081` (admin-service API). PostgreSQL, Redis, demo-backend, the gateways' API ports and every
  management port are not published.
- The gateway and admin-service management ports (9080 and 9081) listen on each container's **own loopback**
  (`MANAGEMENT_SERVER_ADDRESS=127.0.0.1`), so no other container can reach them, on any network.
- Each address, subnet, host port and the image tag can be changed in `deploy/.env`; the values shown here are the
  defaults.

## 2. Services

| Service | Image | User | Listens on | Networks (fixed address) | Secrets mounted | Healthcheck |
|---|---|---|---|---|---|---|
| `postgres` | `postgres:18.7` (digest-pinned) | 999:999 | 5432, all interfaces | data | `POSTGRES_PASSWORD`, `ADMIN_DB_PASSWORD`, `GATEWAY_DB_PASSWORD` | `pg_isready` over TCP |
| `redis` | `redis:8.10.5` (digest-pinned) | 999:999 | 6379, all interfaces | data | `redis_users.acl` (password hash only) | unauthenticated `PING` answered `PONG` or `NOAUTH` |
| `admin-service` | `apigw/admin-service` (local build) | 10001:10001 | API 8081 on 172.30.10.20 only; management 9081 on 127.0.0.1 | edge (.20), data | `ADMIN_DB_PASSWORD`, `REDIS_PASSWORD`, `API_KEY_PEPPER`, `ADMIN_JWT_SECRET`, `ADMIN_MANAGEMENT_TOKEN`, `BOOTSTRAP_ADMIN_USERNAME`, `BOOTSTRAP_ADMIN_PASSWORD` | readiness probe on 9081 |
| `db-grants` | `postgres:18.7` (digest-pinned) | 999:999 | — (one-shot, exits 0) | data | `ADMIN_DB_PASSWORD` | — |
| `demo-backend` | `apigw/demo-backend` (local build) | 10001:10001 | 8090 | backend (172.30.20.10) | none | `GET /actuator/health` on 8090 |
| `gateway-1`, `gateway-2` | `apigw/gateway-service` (local build) | 10001:10001 | API 8080 on .11 / .12 only; management 9080 on 127.0.0.1 | edge (.11 / .12), backend, data | `GATEWAY_DB_PASSWORD`, `REDIS_PASSWORD`, `API_KEY_PEPPER`, `GATEWAY_MANAGEMENT_TOKEN` | readiness probe on 9080 |
| `nginx` | `nginxinc/nginx-unprivileged:1.30.6-alpine` (digest-pinned) | 101:101 | 8080; health 8079 on 127.0.0.1 | edge (172.30.10.10) | none | `wget` of `127.0.0.1:8079/healthz` |

The exact digests are in [compatibility.md §4](compatibility.md#4-container-images) and in `compose.yml`.

**Hardening applied to every long-running service:** read-only root file system, `tmpfs` for `/tmp` (`noexec`,
`nosuid`), `cap_drop: [ALL]`, `no-new-privileges`, a memory limit, `restart: unless-stopped`, a 30 s stop grace
period and size-limited `json-file` logs (3 × 10 MB). The three Java images:
- are built in two stages from the Temurin 21 JRE image (no JDK or Maven in the runtime image);
- run `java` as PID 1 (admin-service through a small `exec` entrypoint), so `SIGTERM` reaches the JVM and Spring's
  graceful shutdown runs;
- use `-XX:MaxRAMPercentage=75`, `-XX:+ExitOnOutOfMemoryError` and UTC; gateway-service also selects the G1
  collector explicitly (`-XX:+UseG1GC`, Phase 12), because below 1,792 MiB the JVM picks the Serial collector, whose
  full collections stopped the gateway for up to 1.4 s ([performance.md](performance.md));
- check health with bash's `/dev/tcp`, which needs no extra tool in the image.

**Start order** (`depends_on` with conditions):
1. postgres and redis become healthy;
2. admin-service starts and runs the Flyway migrations, then becomes healthy;
3. db-grants grants the gateway role its table privileges and exits 0;
4. with demo-backend also healthy, gateway-1 and gateway-2 start;
5. Nginx starts once both gateways are healthy.

The gateways report ready only after their routes and rate-limit policies have loaded
([observability.md §2](observability.md#2-health-and-probes)).

**Bootstrap administrator.** admin-service reads `BOOTSTRAP_ADMIN_USERNAME` and `BOOTSTRAP_ADMIN_PASSWORD` only from
environment variables (Phase 4 design). Its entrypoint (`admin-service/src/main/docker/entrypoint.sh`) exports them
from `/run/secrets` and then `exec`s Java. It never prints them.
- If both files are present, both must be readable and non-empty.
- Exactly one file present is refused.
- Neither file present starts without them; admin-service then refuses to start if no administrator exists yet.

## 3. Networks and isolation

| Network | Type | Members | Purpose |
|---|---|---|---|
| `edge` 172.30.10.0/24 | bridge, **not** internal | nginx, gateway-1, gateway-2, admin-service | Client traffic; the only network with published ports |
| `backend` 172.30.20.0/24 | bridge, **internal** (no route outside) | gateway-1, gateway-2, demo-backend | Gateway → backend calls; the only SSRF-allowlisted target is `172.30.20.10:8090` |
| `data` 172.30.30.0/24 | bridge, **internal** | gateway-1, gateway-2, admin-service, postgres, redis, db-grants | Database and Redis traffic |

admin-service is deliberately **not** on `backend`, and Nginx is on `edge` only.

Network membership alone is not enough: a server listening on all interfaces answers on every network its container
is attached to. The API servers therefore listen only on their fixed edge address (`SERVER_ADDRESS`), and the
management servers listen only on loopback.

**Expected reachability.** It was checked with an explicit source × destination matrix during Phase 11: 142 checks,
0 unexpected. It is now checked automatically by `SecurityBoundaryE2E` (§9).

| From | Can reach | Cannot reach |
|---|---|---|
| Host | Nginx 127.0.0.1:8080, admin API 127.0.0.1:8081 | everything else |
| A client container on `edge` | Nginx 8080, the gateways' and admin-service's API ports | management ports 9080/9081, Nginx 8079, backend and data networks |
| nginx | gateway-1/2 :8080; admin-service API :8081 (shared `edge` network; Nginx does not proxy to it) | demo-backend, postgres, redis, management ports |
| demo-backend | — | postgres, redis, admin-service, the gateways (any port), the internet |
| postgres, redis | — | the internet, demo-backend, the API ports |
| admin-service | postgres, redis, the internet (via edge) | demo-backend |
| gateway-1/2 | demo-backend :8090, postgres, redis, the internet (via edge) | each other's management port |

The gateways and admin-service can reach the internet because `edge` is not internal. The gateway's outgoing
calls are limited by the SSRF policy (`APIGW_SSRF_ALLOWED_CIDRS=172.30.20.10/32`, `APIGW_SSRF_ALLOWED_PORTS=8090`).

**Reachability is not authorisation.** Nginx and admin-service share the `edge` network, so Nginx, and any other
container on `edge`, can open a TCP connection to the admin API on 172.30.10.20:8081.
- **What protects the admin API** is its own authentication: every endpoint except login and the public RFC 9728
  metadata endpoint needs an admin JWT, and writes need the `ADMIN` role.
- **Nginx has no route to it.** An admin path sent through Nginx goes to a gateway, which answers
  `404 ROUTE_NOT_FOUND` (checked by `AdminAuthE2E`).

The same holds for the gateways' API ports, which edge containers can reach directly; the gateways then require an
API key.

## 4. Nginx reverse proxy and load balancer

Configuration: [`deploy/nginx/nginx.conf.template`](../deploy/nginx/nginx.conf.template).
- At start, `envsubst` renders it into `/tmp/nginx.conf`, replacing only `${APIGW_GATEWAY_1_EDGE_IP}` and
  `${APIGW_GATEWAY_2_EDGE_IP}`.
- Then `nginx` runs as PID 1. The image's own entrypoint scripts are bypassed, so the root file system stays
  read-only.

| Area | Setting |
|---|---|
| Load balancing | `upstream gateways`: round-robin over both gateways by fixed address, `keepalive 32` (HTTP/1.1 to the gateways) |
| Passive health checks | `max_fails=2 fail_timeout=10s`. Open-source Nginx has no active health checks: a failed gateway is noticed on real traffic. |
| Retries | `proxy_next_upstream error timeout`, `proxy_next_upstream_tries 2`. Only a connection error or a timeout before any response is retried on the other gateway. A gateway's own 4xx/5xx answer is passed through unchanged. Nginx never resends a non-idempotent request (POST, PATCH) once sent. |
| Timeouts | `proxy_connect_timeout 1s`, `proxy_send_timeout 30s`, `proxy_read_timeout 125s` (longer than the longest per-service backend timeout, 120 s, so the gateway's own `504` arrives first); `client_header_timeout 10s`, `client_body_timeout 30s`, `send_timeout 30s`, `keepalive_timeout 30s` |
| Limits | `client_max_body_size 10m` (`413` above), `large_client_header_buffers 4 16k`, `limit_conn` 200 concurrent connections per client address (`429` above) |
| Client address | `X-Forwarded-For` is **replaced** with `$remote_addr`, so a client-supplied value is discarded. `Forwarded`, `X-Forwarded-Host`, `X-Forwarded-Port`, `X-Forwarded-Prefix` and `X-Real-IP` are cleared; `X-Forwarded-Proto` is set. `Host` is passed unchanged. |
| Actuator | `/actuator` and `/actuator/...` answer `404` at Nginx (the gateways do not serve Actuator on the API port either) |
| Logging | Access log on stdout without request headers (API keys are headers), with `$upstream_addr` and `$upstream_status`; `server_tokens off` |
| Health | `127.0.0.1:8079/healthz`, which checks Nginx itself, so one gateway being down does not make Nginx unhealthy |

**Fit with the gateway's trusted-proxy handling.** The gateways set `GATEWAY_TRUSTED_PROXIES=172.30.10.10/32`, which
is Nginx's address only.
- They take the client address from `X-Forwarded-For` only on a connection from Nginx. Since Nginx writes exactly one
  entry, the TCP peer it accepted, the address the gateways log (`client_ip`) and throttle is the one Nginx saw.
- A request sent to a gateway directly, by any other container on `edge`, is attributed to its TCP peer, and its
  `X-Forwarded-For` is ignored.
- The gateways send no forwarding headers to backends (Phase 6 design).

## 5. Secrets

**Generate them** (PowerShell, from the repository root):
```powershell
.\deploy\generate-secrets.ps1
# optional: -SecretsDirectory D:\elsewhere\apigw-secrets  -BootstrapUsername <name>
```
The script [`deploy/generate-secrets.ps1`](../deploy/generate-secrets.ps1):
- Writes one file per secret into `%USERPROFILE%\.apigw-secrets` by default.
  - It **refuses** a folder inside the repository, inside any OneDrive folder (from the environment and the OneDrive
    registry entries), or a folder that is a reparse point or cloud placeholder.
- Sets the folder and every file to an ACL that grants **only the current Windows user** (inheritance removed).
- Generates the values:
  - 32 random bytes for each password, key, pepper and token;
  - 24 random bytes for the bootstrap admin password.
  - It uses .NET's cryptographic `RandomNumberGenerator`.
- Keeps existing files: it only creates missing ones, so re-running it never changes a value.
- Writes `redis_users.acl`, which contains the **SHA-256 hash** of `REDIS_PASSWORD` and the command allowlist (§7). It
  is rewritten when `REDIS_PASSWORD` is new.
- Writes `APIGW_SECRETS_DIR=<folder>` into `deploy/.env`. That is a path, not a secret; `compose.yml` refuses to start
  without it.
- Prints only file names (`created` or `kept`), never a value.

Files:
- **Credentials:** `POSTGRES_PASSWORD`, `ADMIN_DB_PASSWORD`, `GATEWAY_DB_PASSWORD`, `REDIS_PASSWORD`, `API_KEY_PEPPER`,
  `ADMIN_JWT_SECRET`, `ADMIN_MANAGEMENT_TOKEN`, `GATEWAY_MANAGEMENT_TOKEN`.
- **Bootstrap administrator:** `BOOTSTRAP_ADMIN_USERNAME`, `BOOTSTRAP_ADMIN_PASSWORD`.
- **Redis:** `redis_users.acl`.

**How they reach the services.**
- **Mounting:** Compose mounts each file read-only at `/run/secrets/<NAME>`, and only into the services listed in
  §2.
- **Java services:** they read the files with Spring Boot's config tree (`SPRING_CONFIG_IMPORT=configtree:/run/secrets/`).
  The file names equal the existing environment-variable names, so no application setting changed.
- **PostgreSQL and the scripts:** they read the files themselves, for example `POSTGRES_PASSWORD_FILE` and psql's
  backquote expansion in `01-roles.sh`.
- **Where values never appear:** no secret value is in `compose.yml`, `deploy/.env`, a container environment
  variable (except the two bootstrap values inside admin-service's own Java process, by design), a command line, an
  image layer or a log.
- **Docker Desktop permissions:** Docker Desktop mounts secret files as read-only mode `0777`; their UID, GID and mode
  settings apply only in Swarm. Access is controlled by the host-side ACL and by mounting each secret only where
  needed.

**Reading a value yourself** (for example the bootstrap password, to log in): open the file in an editor, or copy it
to the clipboard without echoing it:
```powershell
Get-Content "$env:USERPROFILE\.apigw-secrets\BOOTSTRAP_ADMIN_PASSWORD" -Raw | Set-Clipboard
```

**Rotation.**
1. Delete the file, run the script again, then `docker compose up -d --force-recreate`. Containers are not
   recreated when only a secret's source file changes.
2. Database passwords are set when the PostgreSQL volume is first initialised. After that, also run
   `ALTER ROLE ... PASSWORD`, or recreate the volume, which deletes all data.
3. A new `API_KEY_PEPPER` invalidates every existing API key, and a new `ADMIN_JWT_SECRET` invalidates every admin
   token.

**Retiring the old copies inside the repository folder (instructions only).** An earlier version of the
deployment wrote the secrets to `deploy/secrets/`, inside the OneDrive-synced repository. Compose no longer uses
that folder: every secret source resolves to `APIGW_SECRETS_DIR`. The values in it differ from the current ones, but
treat them as exposed. To remove them, the owner can:
1. Check that `docker compose config` shows no `deploy/secrets` path.
2. Delete the folder `deploy\secrets` locally.
3. Remove it from the OneDrive **online** recycle bin as well, and from version history if it is kept.
4. Never reuse those values.

These steps have **not** been carried out by the project tooling; the folder is still present.

## 6. PostgreSQL

**Roles** ([`deploy/postgres/01-roles.sh`](../deploy/postgres/01-roles.sh)): the script runs once, when the data
volume is first initialised.

| Role | Used by | Privileges |
|---|---|---|
| `postgres` | the image's superuser; used only for initialisation and for maintenance | superuser |
| `apigw_admin` | admin-service | `CONNECT`; owner of schema `public`, so Flyway creates and owns every table; not superuser, no `CREATEDB`, `CREATEROLE`, `REPLICATION` or `BYPASSRLS` |
| `apigw_gateway` | gateway-service | `CONNECT`, `USAGE` on `public`; table privileges below; same attribute restrictions |

`PUBLIC` loses all database and schema privileges. The passwords are read by psql from the secret files, so they
never appear in a command line or a log.

**Gateway table privileges** ([`deploy/postgres/grants.sql`](../deploy/postgres/grants.sql)):
- The one-shot `db-grants` service applies them as `apigw_admin` after admin-service is healthy, that is, after
  Flyway has migrated the schema.
- They are reapplied on every `docker compose up`, in one transaction: revoke all, then grant exactly:

```sql
GRANT SELECT ON TABLE backend_services, clients, api_keys, client_service_access, rate_limit_configs TO apigw_gateway;
GRANT INSERT ON TABLE request_logs TO apigw_gateway;
GRANT SELECT (log_id) ON TABLE request_logs TO apigw_gateway;
```
- **`SELECT (log_id)`:** the gateway's insert uses `ON CONFLICT (log_id) DO NOTHING`, which needs `SELECT` on the
  conflict column. No other `request_logs` column is readable.
- **Not granted:** `UPDATE`, `DELETE`, `TRUNCATE`, schema creation or ownership, and any access to `admin_users` or
  `flyway_schema_history`. `SecurityBoundaryE2E` checks these refusals.
- **Future migrations:** a table the gateway must read needs a line in `grants.sql`.

**Data:** named volume `postgres-data` (`/var/lib/postgresql`). Migrations V1–V9 are unchanged.

## 7. Redis

Configuration: [`deploy/redis/redis.conf`](../deploy/redis/redis.conf).
- **Authentication:** an ACL file mounted as a secret (`aclfile /run/secrets/redis_users.acl`) with one user,
  `default`, identified by the password's SHA-256 hash. The container never holds the plain password.
- **Authorisation:**
  - only the commands the applications send are allowed: `auth`, `hello`, `ping`, `client|setinfo`,
    `client|setname`, `info`, `get`, `incr`, `del`, `pexpire`, `pttl`, `hmget`, `hset`, `time`, `eval`, `evalsha`,
    `publish`, `subscribe`, `unsubscribe`;
  - keys are limited to `apigw:*` and Pub/Sub channels to `apigw:*`.

  Everything else is refused with `NOPERM`: for example `FLUSHALL`, `CONFIG`, `KEYS`, `ACL`, `SHUTDOWN` and
  `EXISTS`.
- **Locked-down server:** `enable-protected-configs no`, `enable-debug-command no`, `enable-module-command no`,
  `protected-mode yes`.
- **Persistence:**
  - `appendonly yes`, `appendfsync everysec` (at most about one second of writes is lost on a crash);
  - `aof-use-rdb-preamble yes`; RDB snapshots off (`save ""`).
  - Data: named volume `redis-data` (`/data`).
- **Memory:** `maxmemory 256mb`, `maxmemory-policy noeviction`. Buckets, throttle counters and the configuration
  version are never evicted silently. When memory is full, writes fail, and the gateway's per-service fail-open or
  fail-closed handling applies.

## 8. Commands: build, start, stop, health

Run from the repository root unless stated otherwise. Requirements are in §10.

```powershell
# 1. Build the three jars the images contain (tests can be skipped here; run them separately)
.\mvnw.cmd -B -ntp package -DskipTests

# 2. Secrets (first time only; existing files are kept)
.\deploy\generate-secrets.ps1

# 3. Build the images and start everything; returns when every healthcheck passes
cd deploy
docker compose up -d --build --wait
```

| Task | Command (in `deploy/`) |
|---|---|
| Status and health of every service | `docker compose ps -a` (`db-grants` shows `Exited (0)`, the others `healthy`) |
| Logs | `docker compose logs -f nginx gateway-1 gateway-2` |
| Stop without removing anything | `docker compose stop` |
| Start again | `docker compose up -d --wait` |
| Remove containers and networks, **keep data** | `docker compose down` |
| Remove everything **including the PostgreSQL and Redis data** | `docker compose down -v` (irreversible) |
| Rebuild after a code change | `..\mvnw.cmd -B -ntp package -DskipTests` (in the root), then `docker compose up -d --build --wait` |
| Pick up a changed secret file | `docker compose up -d --force-recreate` |

**Health checks.** The public probes report only `UP` or `DOWN`. Because the management ports listen on each
container's loopback, query them **inside** the container:
```powershell
docker compose exec gateway-1 curl -s http://127.0.0.1:9080/actuator/health/readiness   # {"status":"UP"}
docker compose exec gateway-1 curl -s http://127.0.0.1:9080/actuator/health/liveness
docker compose exec admin-service curl -s http://127.0.0.1:9081/actuator/health/readiness
docker compose exec nginx wget -qO- http://127.0.0.1:8079/healthz                        # ok
```

Detailed health and Prometheus metrics need the management token. To use it without printing it, read it from the
secret file inside the container and pass it to curl on standard input:
```powershell
docker compose exec gateway-1 bash -c 'printf "Authorization: Bearer %s" "$(cat /run/secrets/GATEWAY_MANAGEMENT_TOKEN)" | curl -s -H @- http://127.0.0.1:9080/actuator/prometheus'
```
For admin-service, use `ADMIN_MANAGEMENT_TOKEN` and port 9081. Endpoints and rules are in
[observability.md](observability.md).

**First request through the stack** (PowerShell example, not run by the automated tests; the admin password is read
from its file, not typed or printed):
```powershell
$password = Get-Content "$env:USERPROFILE\.apigw-secrets\BOOTSTRAP_ADMIN_PASSWORD" -Raw
$username = Get-Content "$env:USERPROFILE\.apigw-secrets\BOOTSTRAP_ADMIN_USERNAME" -Raw
$login = Invoke-RestMethod -Method Post http://127.0.0.1:8081/api/v1/auth/login -ContentType 'application/json' `
    -Body (@{ username = $username.Trim(); password = $password.Trim() } | ConvertTo-Json)
$headers = @{ Authorization = "Bearer $($login.accessToken)" }
# Then: POST /api/v1/backend-services (targetUri http://172.30.20.10:8090), /api/v1/clients, /clients/{id}/api-keys,
# /clients/{id}/access, and call http://127.0.0.1:8080/<pathPrefix>/echo with header X-API-Key.
```
The management API is described in the [README](../README.md#admin-management-api-phase-5).

## 9. End-to-end tests

The `e2e-tests` module (Maven profile `e2e`, not part of the default build) starts the real Compose deployment and
tests it through real HTTP requests, `docker exec`, SQL and `redis-cli`. Nothing is mocked.

**Prerequisites:**
- Docker Desktop running, with the `docker compose` CLI (tested with Docker Compose v5.8.1);
- JDK 21;
- the secrets folder from `deploy/generate-secrets.ps1`, which also writes `APIGW_SECRETS_DIR` into `deploy/.env`;
- free host ports 18080 and 18081, and free subnets 172.30.110.0/24, 172.30.120.0/24 and 172.30.130.0/24.

**Commands** (repository root):
```powershell
# Everything: unit tests, integration tests, then the E2E tests (builds the jars first)
.\mvnw.cmd -B -ntp -Pe2e verify

# Only the E2E tests, after a normal build has packaged the jars
.\mvnw.cmd -B -ntp -Pe2e verify -pl e2e-tests
```
Options (`-D...`):
- `-De2e.keep=true` leaves the stack running for inspection. Remove it afterwards with
  `docker compose -p apigw-e2e down -v`.
- `-De2e.secrets.dir=<folder>` uses another secrets folder.

**How it works.**
- **The stack:** `ComposeStack` runs `docker compose` with the **same** `deploy/compose.yml` as a separate project,
  `apigw-e2e`:
  - its own networks (172.30.110/120/130.0/24) and fixed addresses (Nginx 172.30.110.10, …);
  - host ports 18080 and 18081, and image tag `e2e`.

  It never touches the `apigw` project, its volumes or its images. The overrides go into
  `e2e-tests/target/e2e.env`, which holds the secrets folder path but no secret value.
- **Jar check:** before starting, it checks that each jar exists and is newer than its module's `src/main/java` and
  `src/main/resources`. A stale jar fails the run, never skips it.
- **One stack for all test classes:** the stack is started once and shared through the JUnit root store. It is
  started with `up -d --build --wait --wait-timeout 600`, after a pre-clean `down -v`.
- **Client containers:** requests come from containers on the e2e `edge` network ("probes", using the demo-backend
  image), so the client address seen through Nginx is a real, distinct address. Tests that need a fresh address, for
  example the throttle test, start their own probe.
- **Readiness:** each scenario creates its own uniquely named service, client and key, then **waits** until both
  gateways route it. There are no fixed sleeps for readiness; waiting uses Awaitility conditions.
- **Clean-up:** each scenario deletes what it created. At the end, `ComposeStack` removes the probes, runs
  `down -v --remove-orphans`, removes the three `:e2e` images and reports anything left.
- **Secrets in tests:**
  - they are read from the secrets folder;
  - they reach containers only through `/run/secrets` or standard input;
  - they are redacted from every assertion message and log line the tests print.

**Coverage (9 classes, 34 tests, run in this order):**

| # | Area | Class (tests) | What is checked |
|---|---|---|---|
| 12 | Deployment health and readiness | `DeploymentHealthE2E` (5) | all services healthy, `db-grants` exited 0; expected non-root users, read-only root, no capabilities, `no-new-privileges`; only 127.0.0.1:18080 and 127.0.0.1:18081 published; probes `{"status":"UP"}` without details; detailed health and Prometheus only with the token |
| 1 | Admin authentication and authorisation | `AdminAuthE2E` (5) | bootstrap admin login and `ADMIN` role; wrong password and unknown user `401`; missing, malformed and tampered JWT `401`; an API key is not an admin credential and a JWT is not a gateway credential; the admin API is not reachable through Nginx; `VIEWER` may read (`200`) but not write (`403`) |
| 2, 3, 4 | Backend registration, routing, API keys, both gateways | `RoutingAndApiKeyE2E` (6) | routing through Nginx with prefix stripping; requests spread over both gateways; no, malformed or unknown key `401`; no grant `403`; unknown route `404`; revoked key refused by both gateways and a new key works; deleted service no longer routed; SSRF registrations (database address, metadata address, other address or port) `400` |
| 5 | Distributed rate limiting | `DistributedRateLimitE2E` (1) | a 5-token policy: exactly 5 of 15 requests through Nginx succeed, the rest `429` with `Retry-After` and `X-RateLimit-*`; both gateways served allowed **and** limited requests; another client unaffected |
| 6 | Failed-authentication throttling | `AuthThrottleE2E` (1) | 20 unknown keys `401`, the 21st `429 TOO_MANY_FAILED_ATTEMPTS`; counted under the client's real address only (forged `X-Forwarded-For` values and Nginx's address have no counter); another client unaffected |
| 7 | Request-log persistence and analytics | `RequestLogAnalyticsE2E` (2) | each request stored with outcome, status, gateway instance and the real client address, query string not stored; analytics API returns them; no API key, token or password in any service log |
| 11 | Security boundaries | `SecurityBoundaryE2E` (8) | `/actuator` `404` through Nginx; management ports unreachable from other containers; Nginx reaches the gateways' API ports but not demo-backend, postgres or redis; demo-backend, postgres, redis and admin-service isolation; `X-Forwarded-For` trusted only from Nginx; gateway database role refused on other tables, columns and statements; Redis `NOAUTH` and `NOPERM` |
| 8 | Backend failures | `BackendFailureE2E` (4) | backend `500`/`404` passed through; slow backend `504 UPSTREAM_TIMEOUT`; stopped backend `503 UPSTREAM_UNAVAILABLE` while gateways and Nginx stay healthy, `200` again after restart; outcomes stored |
| 9, 10 | Nginx failover and recovery | `FailoverE2E` (2) | gateway-1 stopped: GETs and a POST all succeed via gateway-2, Nginx stays healthy; gateway-1 started again: it receives traffic again and requests are spread over both |

The numbers in the first column refer to the twelve Phase 11 step 5 test areas.

**Result (Phase 11 final verification, 2026-12-22).** The full run `.\mvnw.cmd -B -ntp -Pe2e verify` passed:
BUILD SUCCESS in 8 min 02 s, **34 E2E tests, 0 failures, 0 errors, 0 skipped**, as part of 1,132 tests in all
(830 unit + 268 integration + 34 E2E; see the README). The E2E part takes about 3 minutes, including image builds.
After the Phase 12 changes (G1 for the gateway image, one transaction per request-log batch, first-load retry) the
same command passed again on 2026-12-23: 34/34 E2E tests within 1,142 tests (840 unit + 268 integration + 34 E2E),
BUILD SUCCESS in 8 min 01 s.

A second, separate run (`-pl e2e-tests -De2e.keep=true`) also passed 34/34 and kept the stack up for inspection:
- all services were healthy and `nginx -t` passed;
- both gateways appeared in the Nginx access log;
- no secret value was found in container logs, `docker inspect` output, process command lines or image history.

All `apigw-e2e` containers, volumes, networks, probe containers and `:e2e` images were removed afterwards.

## 10. Limitations and platform requirements

**Platform.**
- **Tested on:** Windows 11, Docker Desktop with the WSL 2 engine (linux/amd64), Docker Compose v5.8.1, JDK 21,
  PowerShell 5.1. The images are multi-platform, but only amd64 was run.
- **Scripts:** `generate-secrets.ps1` and the demo scripts are PowerShell. On Linux or macOS the secret files would
  have to be created another way, with equivalent permissions.

**Deployment limitations (Docker Desktop verification, not production):**
1. **No TLS.** Nginx listens on plain HTTP on 127.0.0.1; a production deployment needs TLS termination and a
   certificate.
2. **Single instances.**
   - Nginx, PostgreSQL, Redis and admin-service run as one instance each. High availability (Redis Sentinel or
     Cluster, PostgreSQL replicas, several load balancers) is documented, not built.
   - The gateways are explicitly named services with fixed addresses, so `docker compose up --scale` and
     `docker compose run` of the fixed-address services are not possible while the running copy holds the address.
3. **Passive health checks only.**
   - A stopped gateway is detected on real traffic. Each attempt to it costs up to the 1 s connect timeout before the
     retry, about two requests per 10 s window.
   - A gateway that accepts connections but never answers delays requests until the 125 s read timeout. This was not
     tested.
4. **Nginx error pages are HTML.** Nginx's own `413`, `429` (connection limit), `502` and `504` are not Problem Details
   JSON; the gateways' errors are.
5. **One host address on Docker Desktop.** Every host client reaches Nginx as the edge gateway address
   (172.30.10.1). Host clients therefore share one failed-attempt throttle counter, one connection limit and one
   logged `client_ip`. The E2E tests use client containers to have distinct addresses.
6. **Internet access.** The gateways and admin-service can reach the internet through `edge`. Outgoing gateway calls
   are restricted by the SSRF allowlist, not by the network.
7. **Secrets.**
   - Local files protected by a Windows ACL, not a secret manager. Docker Desktop mounts them mode `0777` inside the
     containers (accepted).
   - Redis has one password shared by both applications.
   - Database passwords are fixed when the volume is created.
   - The old `deploy/secrets/` copy still exists (§5).
8. **Harmless Redis replies.** Lettuce sends `CLIENT MAINT_NOTIFICATIONS` on connect, which OSS Redis answers with
   `ERR`; ignored. Redis 8's bundled modules are present, but their commands are not allowed by the ACL.
9. **No monitoring stack.** Prometheus is not part of `compose.yml`: metrics are scraped by the Phase 10 integration
   test and the demo script, not by a deployed Prometheus. There are no dashboards or alerts.
10. **Not done yet.** No backup and restore procedure and no log retention for `request_logs`. Load and performance
    tests exist since Phase 12 (`load-tests/`, results in [performance.md](performance.md)); they ran on Docker
    Desktop only.

## 11. Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `docker compose up` fails with `set APIGW_SECRETS_DIR in deploy/.env` | `deploy/.env` missing or without `APIGW_SECRETS_DIR` | run `.\deploy\generate-secrets.ps1` |
| `generate-secrets.ps1` stops with `... exists but is not a file` | a secret file was missing at `docker compose up`, so Docker created an empty directory in its place in the secrets folder | delete that empty directory, run the script again, then `docker compose up -d --force-recreate` |
| admin-service exits: exactly one bootstrap file present | one of the two `BOOTSTRAP_ADMIN_*` files was deleted | delete both (if an administrator already exists) or restore both |
| `generate-secrets.ps1` refuses the folder | the folder is inside the repository or OneDrive, or is cloud-synced | use the default `%USERPROFILE%\.apigw-secrets` or another local folder |
| `Bind for 127.0.0.1:8080 failed: port is already allocated` | another program or the e2e/demo stack uses the port | stop it, or set `APIGW_HOST_PORT` / `ADMIN_HOST_PORT` in `deploy/.env` |
| `Pool overlaps with other one on this host` or `Address already in use` | a subnet or fixed address collides with another Docker network, or an old container still holds it | `docker network ls`, remove the stale network, or change the subnets and addresses in `deploy/.env` (consistently) |
| A gateway stays `starting` / unhealthy | `db-grants` failed, PostgreSQL or Redis unreachable, or initial routes or policies not loaded | `docker compose ps -a`, `docker compose logs db-grants gateway-1`; detailed health with the token (§8) |
| A changed secret is not used | containers are not recreated when only a secret's source changes | `docker compose up -d --force-recreate`; database passwords also need `ALTER ROLE` (§5) |
| Database login fails after regenerating a password | the role's password is fixed in the existing volume | `ALTER ROLE ... PASSWORD` as `postgres`, or `docker compose down -v` (deletes data) |
| `NOAUTH` or `NOPERM` from `redis-cli` | the ACL requires the password and allows only the applications' commands | authenticate with `REDISCLI_AUTH` read from the secret file; use allowed commands (`GET` instead of `EXISTS`) |
| `504` from Nginx (HTML) for a short time | a gateway was stopped or restarted; the connect timeout moves the request to the other gateway, or both are down | wait up to 10 s, check `docker compose ps`; if both gateways are down, start them |
| `503 UPSTREAM_UNAVAILABLE` (Problem Details) from the gateway | the backend is down or refuses connections | check `demo-backend` health and the registered `targetUri` (`http://172.30.20.10:8090`) |
| `502 SSRF_BLOCKED` from the gateway | the backend's address no longer passes the gateway's SSRF policy at connection time | register the backend with the allowed address and port |
| A registered backend is rejected with `400` | the SSRF policy allows only `172.30.20.10/32` and port 8090 | register the demo backend address; another backend needs the SSRF settings in `compose.yml` changed |
| E2E: `... is older than ...` or `... does not exist: build it first` | the jars are missing or older than their sources | run `.\mvnw.cmd -B -ntp -Pe2e verify` (builds everything), or `package` before `-pl e2e-tests` |
| E2E: `APIGW_SECRETS_DIR is not set` | no `deploy/.env` and no `-De2e.secrets.dir` | run `generate-secrets.ps1` or pass `-De2e.secrets.dir=<folder>` |
| E2E stack left after an interrupted run | the JVM was killed before clean-up | `docker compose -p apigw-e2e down -v --remove-orphans`, `docker rm -f` remaining `apigw-e2e-probe-*` containers, `docker image rm apigw/gateway-service:e2e apigw/admin-service:e2e apigw/demo-backend:e2e` (the next run also pre-cleans) |
| `template parsing error` or lost quotes when running `docker` from Java or scripts on Windows | Windows command-line quoting drops quotes inside arguments | avoid quotes inside `--format` templates (the E2E harness escapes them in `Docker.windowsSafe`) |
