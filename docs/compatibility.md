# Dependency Compatibility Report

**Project owner:** Richa Singh
**Verified:** 2026-12-21 against official sources, then confirmed by resolving the real Maven dependency tree.

## 1. Version policy
- **Spring Boot 4.2.1** is the parent POM: it manages plugin versions and most library versions.
- **Spring Cloud 2026.0.1** is imported as a BOM: it manages Spring Cloud Gateway, Spring Cloud CircuitBreaker
  and Resilience4j.
- **springdoc-openapi** is the only library pinned in our POM, because neither BOM manages it.
- No other version numbers appear in the module POMs.

## 2. Platform

| Item | Version | Evidence |
|---|---|---|
| Java | 21 LTS (Eclipse Temurin 21.0.13.1 installed) | Spring Boot 4.2 supports Java 17–27 |
| Spring Boot | 4.2.1 | Latest release on Maven Central; OSS support until 2027-12-31 (spring.io) |
| Spring Cloud | 2026.0.1 | Its BOM declares `spring-boot.version = 4.2.1`; OSS support until 2027-12-31 |
| Spring Cloud Gateway | 5.1.1 (`spring-cloud-starter-gateway-server-webflux`) | Part of 2026.0.1 |
| Maven | 3.9.16 via Maven Wrapper 3.3.4 (`only-script`, SHA-256 verified) | Spring Boot 4.2 requires Maven 3.6.3+ (enforced) |

## 3. Resolved dependency versions (from `mvnw dependency:tree`)

| Dependency | Resolved version | Managed by |
|---|---|---|
| Spring Framework (`spring-core`, `spring-webflux`, `spring-webmvc`, `spring-r2dbc`) | 7.1.1 | Boot |
| Spring Security (`spring-security-core`, `-oauth2-resource-server`) | 7.2.1 | Boot |
| Spring Data JPA / Redis | 4.2.1 / 4.2.1 | Boot (Spring Data 2026.1.1) |
| Hibernate ORM | 7.4.18.Final | Boot |
| Spring Cloud Gateway server WebFlux | 5.1.1 | Spring Cloud |
| Spring Cloud CircuitBreaker Reactor Resilience4j | 5.1.0 | Spring Cloud |
| Resilience4j (`circuitbreaker`, `timelimiter`, `reactor`) | 2.4.0 | Spring Cloud (imports `resilience4j-bom`) |
| Reactor Core / Reactor Netty HTTP | 3.9.1 / 1.4.1 | Boot |
| Netty | 4.2.22.Final | Boot |
| Apache Tomcat (admin, demo) | 11.0.30 | Boot |
| Lettuce | 7.8.0.RELEASE | Boot |
| PostgreSQL JDBC | 42.7.15 | Boot |
| R2DBC PostgreSQL / R2DBC Pool / R2DBC SPI | 1.1.3.RELEASE / 1.0.2.RELEASE / 1.0.0.RELEASE | Boot |
| HikariCP | 7.1.0 | Boot |
| Flyway core / PostgreSQL module | 12.11.0 / 12.11.0 | Boot |
| Jackson databind (`tools.jackson`) | 3.1.9 | Boot |
| Nimbus JOSE + JWT | 10.9.1 | transitive (Spring Security) |
| Caffeine | 3.3.1 | Boot |
| Micrometer core / Prometheus registry | 1.18.1 / 1.18.1 | Boot |
| springdoc-openapi-starter-webmvc-ui | 3.3.0 (Swagger UI 5.36.0) | **pinned** (Boot 4.2.x → springdoc 3.2.1–3.3.x) |
| JUnit Jupiter (API, engine) | 6.1.3 | Boot |
| Mockito core / Mockito JUnit Jupiter | 5.24.0 / 5.24.0 | Boot |
| Byte Buddy | 1.18.17 | Boot |
| AssertJ | 3.27.7 | Boot |
| Reactor Test | 3.9.1 | Boot |
| Testcontainers (core, junit-jupiter, postgresql, r2dbc) | 2.0.5 | Boot (imports `testcontainers-bom`) |

`mvnw enforcer:enforce -Drules=dependencyConvergence` passes: no conflicting transitive versions.

## 4. Container images

Images used by the Docker Compose deployment (Phase 11), pinned by digest in `deploy/compose.yml` and in the
`JAVA_IMAGE` argument of the three Dockerfiles. Each digest is an OCI image **index** (multi-platform); the
platforms below were read from the registry with `docker buildx imagetools inspect` on 2026-12-22. **Only
linux/amd64 has been run** (Docker Desktop for Windows, WSL 2).

| Image | Tag and digest | Platforms in the index | Reason |
|---|---|---|---|
| Java runtime (all three services) | `eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7` | linux/amd64, arm64/v8, ppc64le, riscv64, s390x | Java 21 JRE only (no JDK or Maven at run time), same Temurin build as the development JDK; includes bash and curl for the healthcheck and diagnostics |
| PostgreSQL (`postgres`, `db-grants`) | `postgres:18.7@sha256:5bf055c7e002b432aea71501b03b09c53097f68e4456a87529efb48637fae579` | linux/386, amd64, arm/v5, arm/v7, arm64/v8, ppc64le, riscv64, s390x | Supported until 2030-11-14; pgjdbc supports PostgreSQL 8.4+; r2dbc-postgresql supports SCRAM; same version as the Testcontainers tests |
| Redis | `redis:8.10.5@sha256:94196287a8473df14770b5445be82d24b6ae204cdf0212d09c4339b18b8bf847` | linux/386, amd64, arm/v5, arm/v7, arm64/v8, ppc64le, riscv64, s390x | Lettuce release notes explicitly test Redis 8.10 (8.12 only in the Lettuce 8.0 beta test list); same version as the tests |
| Nginx | `nginxinc/nginx-unprivileged:1.30.6-alpine@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03` | linux/386, amd64, arm/v6, arm/v7, arm64, ppc64le, riscv64, s390x | Nginx stable line (even minor version), runs as UID 101 and listens on an unprivileged port, so no capability is needed; includes `envsubst` and `wget` |

Not part of the Compose deployment:

| Image | Tag | Use |
|---|---|---|
| Prometheus | `prom/prometheus:v3.17.0` | Started only by the Phase 10 integration test `PrometheusScrapeIT`; no Prometheus server is deployed |
| Grafana (optional) | `grafana/grafana:13.3.3` | Not used yet |
| k6 | `grafana/k6:2.4.0@sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276` | Load-test tool only (Phase 12, `deploy/compose.loadtest.yml`), not part of the build; OCI index for linux/amd64 and linux/arm64; runs as UID 12345 |

The earlier plan listed `nginx:1.30.9` and the unpinned `eclipse-temurin:21-jre-noble`; the images actually used
are the digest-pinned ones above, approved in Phase 11.

## 5. Notes and decisions
- **Mockito on Java 21+:** Mockito is attached as a `-javaagent` through Surefire/Failsafe `argLine`, using the
  `maven-dependency-plugin` `properties` goal, as documented in the Mockito 5 Javadoc ("Explicitly setting up
  instrumentation for inline mocking (Java 21+)"). With the agent attached the JVM prints the benign warning
  `Sharing is only supported for boot loader classes because bootstrap classpath has been appended`
  (class-data sharing is reduced for the forked test JVM only).
- **Spring Boot 4 specifics used:** modular starters (`spring-boot-starter-webmvc`, `spring-boot-starter-flyway`,
  `spring-boot-starter-security-oauth2-resource-server`, `*-test` starters), Jackson 3, Testcontainers 2 artifact
  names (`testcontainers-postgresql`, class `org.testcontainers.postgresql.PostgreSQLContainer`).
- **R2DBC pooling:** `spring-boot-starter-r2dbc` does not include `r2dbc-pool`, so it is declared explicitly
  (version managed by Boot).
- **Redis licence:** Redis Open Source ≥ 8.0 is available under RSALv2, SSPLv1 or AGPLv3 (redis.io); running the
  unmodified official image for this self-hosted project is unaffected. Lettuce is MIT-licensed.
- **Time zone names and PostgreSQL 18.7:** pgjdbc and r2dbc-postgresql send the JVM default zone ID as the
  `TimeZone` startup parameter. On Windows with "India Standard Time" the JDK reports the legacy alias
  `Asia/Calcutta`; `postgres:18.7` (Debian 13, `--with-system-tzdata`) does not ship legacy aliases (Debian moved
  them to `tzdata-legacy`), so it rejects the connection with `FATAL: invalid value for parameter "TimeZone"`.
  The parent POM therefore runs Surefire/Failsafe JVMs with `-Duser.timezone=${test.timezone}` (default
  `Asia/Kolkata`, the canonical IANA name). Any JVM that connects to this database outside Maven tests (for example
  a locally started service on Windows) needs the same `-Duser.timezone=Asia/Kolkata` (or `UTC`).
- **pgjdbc 42.7.15** rejects unusual `ssl=` URL values; connection URLs use `sslmode` explicitly when TLS is used.

## 6. Sources
- https://repo1.maven.org/maven2/org/springframework/boot/spring-boot-dependencies/4.2.1/spring-boot-dependencies-4.2.1.pom
- https://repo1.maven.org/maven2/org/springframework/boot/spring-boot-starter-parent/4.2.1/spring-boot-starter-parent-4.2.1.pom
- https://repo1.maven.org/maven2/org/springframework/cloud/spring-cloud-dependencies/2026.0.1/spring-cloud-dependencies-2026.0.1.pom
- https://repo1.maven.org/maven2/org/springframework/cloud/spring-cloud-circuitbreaker-dependencies/5.1.0/spring-cloud-circuitbreaker-dependencies-5.1.0.pom
- https://api.spring.io/projects/spring-boot/generations and https://api.spring.io/projects/spring-cloud/generations
- https://docs.spring.io/spring-boot/system-requirements.html
- https://springdoc.org/ (compatibility matrix) and https://repo1.maven.org/maven2/org/springdoc/springdoc-openapi/3.3.0/springdoc-openapi-3.3.0.pom
- https://javadoc.io/static/org.mockito/mockito-core/5.24.0/org.mockito/org/mockito/Mockito.html
- https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.0
- https://www.postgresql.org/support/versioning/ and https://github.com/pgjdbc/pgjdbc/blob/master/README.md
- https://github.com/redis/lettuce/releases and https://redis.io/legal/licenses/
- Docker Hub tag listings for postgres, redis, eclipse-temurin, nginx, nginxinc/nginx-unprivileged, prom/prometheus, grafana/grafana, grafana/k6
