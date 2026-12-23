# Database Design (Phase 3, used by Phases 4–9 and the bulkhead fix)

> **Phase 6:** no schema change. The gateway now reads the enabled rows of `backend_services` to build its
> routes (on startup, on a `ROUTES_CHANGED` event and every 30 s). Its other repositories are not yet used by
> live traffic, and it does not write `request_logs` yet (Phase 9). The gateway's log-only outcome
> `REQUEST_REJECTED` is not among the values allowed by `ck_request_logs_outcome`; Phase 9 must add it with a
> new migration before persisting request records (done by V8 in Phase 9).
>
> **Phase 7:** no schema change. The gateway now reads `api_keys` joined with `clients` (by the unique
> `key_hash`) to authenticate every request, and `client_service_access` joined with the enabled rows of
> `backend_services` to check service access. Both results are cached per instance. It still writes nothing:
> `api_keys.last_used_at` and `request_logs` are not written.
>
> **Phase 8:** no schema change. The gateway now reads all enabled rows of `rate_limit_configs` into memory (at
> startup, on `RATE_LIMITS_CHANGED`, after a detected lost event, and every 60 s) and resolves the policy per
> request (client + service, then client, then service, then the configured default). It reads
> `backend_services.rate_limit_fail_mode` with the routes. The outcomes `RATE_LIMITED` and
> `RATE_LIMIT_UNAVAILABLE` it logs are already allowed by `ck_request_logs_outcome`. Token-bucket state lives
> only in Redis. It still writes nothing to PostgreSQL.
>
> **Phase 9:** migration **V8** (below). The gateway now **writes `request_logs`** for every request except
> `GET /actuator/health`, in batches through a bounded in-memory buffer (best effort, at most once; see
> [architecture.md §4.4](architecture.md)). admin-service **reads** it for the analytics API (§10).
> `api_keys.last_used_at` is still not written (per-request key use is in `request_logs.api_key_id`).
>
> **Bulkhead fix (after Phase 9):** migration **V9** (below) allows the outcome `CONCURRENCY_LIMITED`, stored
> when a route's concurrency limit refuses a request (`503 UPSTREAM_CONCURRENCY_LIMIT`). No other change.

PostgreSQL 18 database `apigateway`, shared by both services:

| Service | Access | Role in the schema |
|---|---|---|
| **admin-service** (control plane) | JDBC + JPA/Hibernate, HikariCP pool | **Owns the schema**: runs the Flyway migrations, reads and writes configuration, reads request logs |
| **gateway-service** (data plane) | R2DBC (non-blocking), r2dbc-pool | Reads configuration (keys, routes, grants, policies); writes request logs in batches. **Never migrates.** |

## 1. Tables

| Table | Purpose | Primary key |
|---|---|---|
| `admin_users` | Administrators of the admin API (BCrypt password hash, role ADMIN/VIEWER, lockout fields) | `id UUID` |
| `clients` | Consumers of the gateway; ACTIVE or SUSPENDED | `id UUID` |
| `api_keys` | Keys issued to clients. Only the HMAC-SHA256 hash and a short display prefix are stored. | `id UUID` |
| `backend_services` | Upstream services and their route settings (path prefix, target URI, timeouts, retry, rate-limit fail mode) | `id UUID` |
| `client_service_access` | Which client may call which service (many-to-many) | `(client_id, service_id)` |
| `rate_limit_configs` | Token-bucket policies per client, per service, or per client+service | `id UUID` |
| `request_logs` | One row per gateway request (all outcomes, including 401/403/404/429/5xx; not health checks) | `id BIGINT IDENTITY`; unique `log_id UUID` (V8) |

**`admin_users` and Phase 4 (admin authentication).** Phase 4 added no migration and changed no table. The
login flow now uses columns that already existed:
- `last_login_at` is set on every successful login.
- `failed_login_attempts` and `locked_until` are written when a failed attempt reaches the lockout threshold,
  and cleared by the next successful login.
- These two columns are a lasting record only. Whether a login is locked *now* is decided by the Redis counter
  `apigw:adminlogin:{username}`, so all instances share one decision.
- The lockout is written under a row lock (`SELECT … FOR UPDATE`, repository method `findLockedByUsername`),
  so it cannot interleave with a concurrent successful login.

**Phase 5 (admin management API).** Phase 5 also added no migration and changed no table. The management API
writes the existing tables through the existing entities:
- `clients.created_by` and `client_service_access.granted_by` are set from the authenticated administrator's
  token (`sub` claim); they stay `NULL` if that administrator no longer exists.
- `api_keys.key_hash` receives `HMAC-SHA256(pepper, key)` and `key_prefix` the first 12 characters of the key
  (`agw_` + 8 characters), which fits `VARCHAR(12)` and `ck_api_keys_key_prefix_format`. The full key is never
  stored. Revocation sets `status = REVOKED` and `revoked_at` together, satisfying
  `ck_api_keys_revocation_consistent`.
- `backend_services.target_uri` is checked against the full SSRF policy before it is written (the CHECK
  constraint only ensures an http(s) URL with a host).
- `api_keys.last_used_at` is still never written: not by admin-service, and the gateway (Phase 7) does not
  record key use either.
- Added repository queries (no schema change): `ClientRepository.findAllByStatus(status, pageable)`,
  `ApiKeyRepository.findByIdAndClient_Id`, and paged `RateLimitConfigRepository.findAllByClient_Id`,
  `findAllByService_Id`, `findAllByClient_IdAndService_Id`. They are served by the existing indexes
  (`uk_rate_limit_configs_scope` leads with `client_id`; `ix_rate_limit_configs_service_id`).

UUID keys are generated by Hibernate (`GenerationType.UUID`) for JPA inserts; the columns also default to
`gen_random_uuid()` for SQL inserts. `request_logs` uses a `BIGINT` identity because it is append-only and
high-volume: a sequential 8-byte key keeps the index small and inserts fast.

## 2. Relationships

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

| Relationship | Cardinality | ON DELETE | Reason |
|---|---|---|---|
| clients → admin_users (`created_by`) | many-to-one, optional | SET NULL | Deleting an administrator must not delete their clients |
| api_keys → clients | many-to-one | CASCADE | A key has no meaning without its client |
| client_service_access → clients / backend_services | many-to-many junction | CASCADE | A grant disappears with either side |
| client_service_access → admin_users (`granted_by`) | many-to-one, optional | SET NULL | Audit field; keep the grant |
| rate_limit_configs → clients / backend_services | many-to-one, each optional | CASCADE | A policy for a deleted client/service is meaningless |
| request_logs → anything | none (no FK) | — | See §6 |

**Rate-limit scope.** `client_id NULL` means "any client" and `service_id NULL` means "any service". At least one
must be set (`ck_rate_limit_configs_scope_present`); the global default lives in configuration.
`UNIQUE NULLS NOT DISTINCT (client_id, service_id)` (PostgreSQL 15+) treats NULLs as equal, so there can be
only one "client X, any service" policy. A plain `UNIQUE` would allow unlimited duplicates, because NULLs
normally never compare equal.

## 3. Constraints and indexes

Naming convention: `pk_<table>`, `uk_<table>_<cols>`, `fk_<table>_<target>`, `ck_<table>_<rule>`,
`ix_<table>_<cols>`. Stable names matter because the error translator (§5) maps them to user messages, and a
unit test (`DatabaseConstraintTest`) fails if a mapped name no longer exists in any migration.

| Rule | Constraint |
|---|---|
| Username is lower-case `[a-z0-9._-]{3,50}`, unique | `ck_admin_users_username_format`, `uk_admin_users_username` |
| Client names unique ignoring case | unique index `uk_clients_name_lower ON clients (lower(name))` |
| Key hash is 64 lower-case hex chars, unique | `ck_api_keys_key_hash_format`, `uk_api_keys_key_hash` |
| REVOKED ⇔ `revoked_at` set | `ck_api_keys_revocation_consistent` |
| Expiry after creation | `ck_api_keys_expiry_after_creation` |
| Route id / path prefix format, unique | `ck_backend_services_route_id_format`, `ck_backend_services_path_prefix_format`, `uk_backend_services_route_id`, `uk_backend_services_path_prefix` |
| Target URI is http(s) with a host | `ck_backend_services_target_uri_scheme` (the full SSRF policy is applied by admin-service before every write since Phase 5) |
| Timeouts / strip prefix ranges | `ck_backend_services_connect_timeout` (100–30000), `..._response_timeout` (100–120000), `..._strip_prefix` (0–10) |
| Token-bucket bounds | `ck_rate_limit_configs_burst_capacity` / `..._replenish_tokens` (1–100000), `..._replenish_period` (1–3600 s) |
| Request log values | `ck_request_logs_status_code` (100–599), `..._latency` (≥ 0), `..._outcome` (the 18 `RequestOutcome` values; `REQUEST_REJECTED` added by V8, `CONCURRENCY_LIMITED` by V9), `uk_request_logs_log_id` (V8) |

The token-bucket bounds are shared with Java through `gateway-common`'s `RateLimitBounds`, whose unit test
proves the Lua script's milli-token arithmetic stays below 2^53 at the maximum values.

**Indexes** (each serves a known query):

| Index | Query |
|---|---|
| `uk_api_keys_key_hash` | gateway authentication: look up a key by hash (hot path, cached) |
| `ix_api_keys_client_id` | admin: list a client's keys; also speeds up the FK cascade |
| `ix_client_service_access_service_id` | grants by service; FK cascade from `backend_services` (the PK already covers `client_id`) |
| `ix_rate_limit_configs_service_id` | FK cascade from `backend_services` (the unique scope index covers `client_id`) |
| `ix_clients_created_by`, `ix_client_service_access_granted_by` | FK `SET NULL` when an admin is deleted |
| `ix_request_logs_client_created (client_id, created_at DESC)` | analytics per client and time range |
| `ix_request_logs_service_created`, `ix_request_logs_outcome_created` | analytics per service / per outcome |
| `ix_request_logs_created_brin` (BRIN) | time-range scans: tiny index that works because rows arrive in time order |
| `uk_request_logs_log_id` (V8, unique B-tree) | idempotent batch retries: `INSERT … ON CONFLICT (log_id) DO NOTHING` |
| `ix_request_logs_created_id (created_at DESC, id DESC)` (V8) | analytics request list: newest first with a stable order, stops after one page |

## 4. Migration strategy

- **Tool**: Flyway 12.11 (`flyway-core` + `flyway-database-postgresql`), run automatically by admin-service at
  startup. Scripts live in `admin-service/src/main/resources/db/migration`.
- **One owner**: only admin-service migrates. The gateway has no Flyway dependency at runtime. Its integration
  tests reuse the same scripts as test resources (`gateway-service/pom.xml` → `<testResources>`), so there is
  a single source of truth for the schema.
- **Versioned and immutable**: `V<n>__<description>.sql`, in dependency order (V1–V7 create one table each;
  V8 and V9 change `request_logs`).
  An applied script is **never edited**; every change is a new script (`V8__...`, `V9__...`).
  `validate-on-migrate: true` makes startup fail if an applied script was altered (checksum mismatch).
- **Safety**: `clean-disabled: true` means no code path can drop the schema. Hibernate uses
  `ddl-auto: validate`: it never changes the schema and only fails startup if an entity does not match it.
- **Expand / contract for zero-downtime changes** (two gateway instances run at once): first add new
  nullable columns or tables, deploy code that handles both shapes, then remove the old shape in a later
  migration.
- **Future scaling**: `request_logs` has no FKs and a time-ordered BRIN index, so it can later be converted to
  monthly range partitions with a retention job, without changing other tables.

| Script | Creates |
|---|---|
| `V1__create_admin_users.sql` | `admin_users` |
| `V2__create_clients.sql` | `clients`, unique index on `lower(name)` |
| `V3__create_api_keys.sql` | `api_keys` |
| `V4__create_backend_services.sql` | `backend_services` |
| `V5__create_client_service_access.sql` | `client_service_access` |
| `V6__create_rate_limit_configs.sql` | `rate_limit_configs` |
| `V7__create_request_logs.sql` | `request_logs` + analytics/BRIN indexes |
| `V8__request_log_outcome_and_time_index.sql` (Phase 9) | Changes `request_logs`: outcome constraint re-created with `REQUEST_REJECTED`; column `log_id UUID NOT NULL DEFAULT gen_random_uuid()` with unique constraint `uk_request_logs_log_id`; index `ix_request_logs_created_id (created_at DESC, id DESC)` |
| `V9__request_log_concurrency_limited_outcome.sql` (bulkhead fix) | Changes `request_logs`: drops `ck_request_logs_outcome` and re-creates it with the 17 previous values plus `CONCURRENCY_LIMITED`; no rows, columns or indexes changed |

**V8 details.** Adding `log_id` with a volatile default rewrites the table once (every existing row gets a
random UUIDv4); on an empty or small table this is instant, on a large one it holds an exclusive lock for the
rewrite. The gateway always supplies a UUIDv7 (time-ordered, generated before buffering), so the default is only
used for rows inserted by other SQL (tests, manual inserts). `request_id` stays **non-unique**: clients may
reuse `X-Request-Id`, and every request must still be stored. If `request_logs` is partitioned later, the
unique key must include the partition column, for example `(log_id, created_at)`.

**V9 details.** One transaction: `ALTER TABLE request_logs DROP CONSTRAINT ck_request_logs_outcome`, then
`ADD CONSTRAINT ck_request_logs_outcome CHECK (outcome IN (…18 values…))`. Adding the constraint validates the
existing rows (every stored value is still allowed), under a short exclusive lock whose length grows with the
table size; no row is rewritten. The constraint keeps its name, so the error translation is unchanged. Older
gateways never write the new value, so V9 can be applied before the new gateway is deployed.

## 5. Validation and database error handling

Data is checked in two layers:

1. **Bean Validation on the entities** (`@NotBlank`, `@Pattern`, `@Min/@Max`, `@Email`) mirrors the CHECK
   constraints. Invalid input is rejected with a field-level message before any SQL runs.
   Intention-revealing methods enforce domain rules, for example `ApiKey.revoke()` refuses to revoke twice and
   `RateLimitConfig` refuses an empty scope.
2. **Database constraints** are the final guarantee. They also cover what application checks cannot: a
   "check whether the name exists, then insert" sequence is a race between concurrent requests, while a
   unique constraint is not.

When a constraint fails, Spring raises `DataIntegrityViolationException`. `DataIntegrityViolationTranslator`
handles it in four steps:

- It finds Hibernate's `ConstraintViolationException` in the cause chain and reads the **constraint name**
  and **SQLSTATE**.
- SQLSTATE → `ConstraintViolationType`: `23505` UNIQUE, `23503` FOREIGN_KEY, `23514` CHECK, `23502` NOT_NULL.
- Constraint name → `DatabaseConstraint`, which gives the API field and a **safe, fixed message**.
- It returns a `DataConstraintViolationException`. The management API's `ManagementExceptionHandler`
  (Phase 5) turns it into an RFC 9457 ProblemDetail: UNIQUE → `409 Conflict`, FOREIGN_KEY → `422`, CHECK and
  NOT_NULL → `400`, each with `errors: [{field, message}]` when the constraint is mapped.

Management services flush inside their transaction (`saveAndFlush` / `flush`), so a violation surfaces in the
service call and is translated, instead of appearing at commit time as an untranslated error. Uniqueness is
left to the constraints (`uk_clients_name_lower`, `uk_backend_services_*`, `pk_client_service_access`,
`uk_rate_limit_configs_scope`); the services only pre-check existence where that gives a clearer message, and
the constraint still decides when two requests race. A unit test checks that every write handler requires
`ADMIN`; an integration test checks that a refused `VIEWER` write changes no row.

Database error text is never returned to callers, because PostgreSQL messages contain the submitted values
("Key (name)=(...) already exists"). Unrecognised constraints get a generic message; the original exception
stays attached as the cause for server-side logs.

## 6. Notable decisions

| Decision | Why |
|---|---|
| `key_hash VARCHAR(64)` + hex CHECK instead of `CHAR(64)` | `CHAR` pads with spaces and Hibernate maps `String` to `varchar`, so `ddl-auto=validate` would fail; the CHECK keeps the fixed length and format |
| Usernames stored lower-case (CHECK) instead of an index on `lower()` | Keeps the derived query `findByUsername` able to use the plain unique index; the entity normalises the username |
| Client names unique on `lower(name)` | Display names keep their capitalisation but "Acme" and "acme" cannot coexist |
| No FKs on `request_logs` | Logs are historical facts that must survive deletion of clients/services; FK checks would slow the highest-volume insert; FKs block easy partitioning |
| `ApiKey.lastUsedAt` mapped `insertable=false, updatable=false` | The gateway writes this column. Otherwise an admin update would overwrite it with a stale value. |
| `@Version` on `clients`, `backend_services`, `rate_limit_configs` | Optimistic locking: two admins editing the same row cannot silently overwrite each other |
| `RequestLog` is `@Immutable`, and its repository extends `Repository` only | The admin service cannot modify request logs, even by mistake |
| `ClientServiceAccess` implements `Persistable` | Its id is assigned by the application, so without this `save()` would SELECT before INSERT |
| Gateway read models are records over `DatabaseClient` (not Spring Data R2DBC entities) | The gateway needs a handful of projections and joins, not object mapping; explicit SQL is clearer and has no reflection cost |
| Request logs inserted as one batched statement (`Statement.add()`) | One connection and one network exchange per batch, not per row |
| Each request-log batch in one transaction (Phase 12) | Without it every row was committed separately, with one synchronous WAL flush per row: one commit per row was measured, and it limited request-log throughput to roughly 600–700 rows/s, so records were dropped above about 1,000 requests/s. With `BEGIN`/`COMMIT` per batch: about 36 rows per commit at 200 requests/s and no drops at 1,400 requests/s ([performance.md](performance.md)). An error or cancellation rolls the batch back. |
| `ON CONFLICT (log_id) DO NOTHING` on the request-log insert (Phase 9) | A retried batch whose earlier attempt committed (reply lost) is not stored twice. Since Phase 12 a batch is atomic (one transaction), but the key is still what makes a retry safe when a commit succeeded and only its acknowledgement was lost. |
| Analytics through `NamedParameterJdbcTemplate`, not JPA (Phase 9) | Aggregations (`count(*) FILTER`, `date_bin`, grouped joins) are clearer in SQL; every value is a bound parameter, every statement time-bounded and with a 10 s timeout |
| `hibernate.jdbc.time_zone: UTC`, `TIMESTAMPTZ` everywhere | Instants are stored unambiguously regardless of server or JVM time zone |

## 7. Connection pooling

| | admin-service (HikariCP) | gateway-service (r2dbc-pool) |
|---|---|---|
| Max size | `ADMIN_DB_POOL_MAX_SIZE` (default 10) | `GATEWAY_DB_POOL_MAX_SIZE` (default 10) |
| Min idle / initial | `ADMIN_DB_POOL_MIN_IDLE` (default 2) | `GATEWAY_DB_POOL_INITIAL_SIZE` (default 2) |
| Acquire timeout | 5 s (`connection-timeout`) | 3 s (`max-acquire-time`) |
| Lifetime | idle 10 min, max 30 min | idle 30 min, max 1 h |

Short acquire timeouts make requests fail fast when the database is unavailable, instead of queueing.
admin-service runs on virtual threads, so the pool size, not the thread count, limits concurrent database
work. Two gateway instances plus one admin instance use at most 30 connections, far below PostgreSQL's
default `max_connections` of 100.

## 8. Credentials

All connection settings come from environment variables: `ADMIN_DB_URL`, `ADMIN_DB_USERNAME`,
`ADMIN_DB_PASSWORD`, `GATEWAY_R2DBC_URL`, `GATEWAY_DB_USERNAME` and `GATEWAY_DB_PASSWORD`. Usernames and
passwords default to empty, so nothing secret is stored in the repository. Tests get throwaway credentials
from Testcontainers.

**Least-privilege roles (Docker Compose deployment, Phase 11).** In [`deploy/compose.yml`](../deploy/compose.yml)
the passwords come from secret files (see [deployment.md §5](deployment.md#5-secrets)), and each service has
its own role:
- **`apigw_admin`** (admin-service) owns schema `public`, runs the Flyway migrations and owns every table. It is not
  a superuser and may not create databases or roles.
- **`apigw_gateway`** (gateway-service) has `CONNECT`, `USAGE` on `public`, `SELECT` on `backend_services`,
  `clients`, `api_keys`, `client_service_access` and `rate_limit_configs`, `INSERT` on `request_logs`, and
  `SELECT (log_id)` on `request_logs`, which `ON CONFLICT (log_id) DO NOTHING` needs. It has no `UPDATE`,
  `DELETE` or `TRUNCATE` and no access to `admin_users` or `flyway_schema_history`.
- **`PUBLIC`** loses all database and schema privileges.

The roles are created by [`deploy/postgres/01-roles.sh`](../deploy/postgres/01-roles.sh) when the volume is first
initialised. The gateway's table privileges are applied by [`deploy/postgres/grants.sql`](../deploy/postgres/grants.sql)
(the one-shot `db-grants` service) after Flyway has run; it is reapplied on every start. A future migration with a
table the gateway must read needs a line there. The refusals are checked by the E2E test `SecurityBoundaryE2E`.
Outside Compose (tests, demo scripts) a single role is still used. The migrations are unchanged.

## 9. Tests

| Test | Type | Needs Docker |
|---|---|---|
| `EntityMappingTest` | Builds and validates the Hibernate metamodel offline | No |
| `EntityValidationTest`, `EntityRulesTest` | Bean Validation rules and domain invariants | No |
| `DataIntegrityViolationTranslatorTest`, `DatabaseConstraintTest` | Error translation; mapped constraint names exist in migrations | No |
| Gateway `*RowMappingTest`, `RequestLogEntryTest`, `RequestLogRepositoryTest` | Row mapping, entry validation, batch binding | No |
| `RepositoryIT` | Repositories, constraints, cascades, NULLS NOT DISTINCT, all outcomes, translator, on PostgreSQL 18 | **Yes** |
| `AdminServiceApplicationIT` | Full context: 9 migrations applied, Hibernate `validate`, Hikari pool, Redis | **Yes** |
| `GatewayPersistenceIT` | Gateway R2DBC repositories against the Flyway-migrated schema; (Phase 9) a retried batch stored once, reused request ids kept, `log_id` unique, `REQUEST_REJECTED` allowed | **Yes** |
| `RequestLogWriterIT` (Phase 9) | The batched writer against PostgreSQL: full and partial batches, a row rejected by the database dropped alone, shutdown flush, shutdown with the database unreachable | **Yes** |
| `GatewayRequestLogIT` (Phase 9) | Every outcome over real HTTP stored once with the right columns; no secrets stored; health not stored; concurrency; PostgreSQL and Redis outages | **Yes** |
| `AnalyticsApiIT` (Phase 9) | Analytics aggregation accuracy on seeded rows, range boundaries, paging, filters, roles, invalid parameters | **Yes** |
| `GatewayApplicationIT` | Full gateway context, pooled R2DBC, Redis | **Yes** |
| `ManagementApiIT` (Phase 5) | Management API over HTTP: HMAC-only key storage, case-insensitive name uniqueness, path-prefix uniqueness, duplicate grants, `NULLS NOT DISTINCT` scope, optimistic locking, client-delete cascades, no row change on refused writes | **Yes** |

Run the integration tests with `.\mvnw.cmd verify` once Docker is available.

## 10. How admin-service reads `request_logs` (Phase 9)

The analytics API (`/api/v1/analytics/**`, [architecture.md §4.6](architecture.md)) runs read-only SQL:

- Every statement has `created_at >= :from AND created_at < :to` with a range of at most 31 days, so the
  planner can use the BRIN index or one of the `(…, created_at)` B-tree indexes; there is no unbounded scan of
  the whole table. Filters on client or service use `ix_request_logs_client_created` /
  `ix_request_logs_service_created`.
- The request list orders by `(created_at DESC, id DESC)` (V8 index) with `LIMIT`/`OFFSET`, and paging is
  capped at the first 10 000 rows of a range.
- Client and service names are joined after grouping (`LEFT JOIN`), so a deleted client or service still has
  its rows counted, with a `null` name.
- Each API request runs in one read-only `REPEATABLE READ` transaction (one snapshot for all its figures), and
  each statement has a 10 s timeout (`ADMIN_ANALYTICS_QUERY_TIMEOUT`).

