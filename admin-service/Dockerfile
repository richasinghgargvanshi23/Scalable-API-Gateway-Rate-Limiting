# syntax=docker/dockerfile:1
#
# admin-service runtime image (Phase 11).
#
# Build the jar with Maven first (".\mvnw.cmd -B -ntp package" or verify), then, from the repository root:
#   docker build -t apigw/admin-service:0.1.0-SNAPSHOT admin-service
# The build context is this module directory; .dockerignore sends only target/*.jar and src/main/docker/entrypoint.sh.
# Maven, the JDK, other sources and secrets never enter the image. Configuration and secrets are supplied at run time
# (environment variables and Docker secret files read through Spring Boot's configtree); none is set here.
#
# Base image: Eclipse Temurin 21 JRE on Ubuntu 24.04, pinned by digest. The digest is a multi-platform image index
# (linux/amd64, linux/arm64/v8, linux/ppc64le, linux/riscv64, linux/s390x); this project is tested on linux/amd64 only.
ARG JAVA_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7

# ---- Stage 1: split the Spring Boot jar into layers (dependencies change less often than the application). ----
FROM ${JAVA_IMAGE} AS layers
WORKDIR /build
COPY target/admin-service-*.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

# ---- Stage 2: runtime. ----
FROM ${JAVA_IMAGE}

# Fixed non-root account (UID/GID 10001) without a home directory or login shell. The application files stay owned
# by root and are read-only for it.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent \
        --shell /usr/sbin/nologin app

WORKDIR /opt/app
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./
# Exports the bootstrap administrator credentials from their secret files (if present), then execs java.
COPY --chmod=0755 src/main/docker/entrypoint.sh /opt/app/entrypoint.sh

ENV TZ=UTC
USER 10001:10001

# API port (ADMIN_PORT). The management port (ADMIN_MANAGEMENT_PORT, 9081) is deliberately not exposed.
EXPOSE 8081

# Health: the public, status-only readiness probe on the management port (ready when PostgreSQL is).
# No token is needed or sent.
# The check uses only bash and its /dev/tcp redirection (present in the pinned image, verified); it sends one HTTP
# request to 127.0.0.1 and is healthy only on status 200. The port follows ADMIN_MANAGEMENT_PORT.
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --retries=3 \
    CMD ["/bin/bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${ADMIN_MANAGEMENT_PORT:-9081} && printf 'GET /actuator/health/readiness HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3 && read -r -t 4 status <&3 && [[ $status == 'HTTP/1.'[01]' 200'* ]]"]

# entrypoint.sh reads the optional bootstrap secret files (/run/secrets/BOOTSTRAP_ADMIN_USERNAME and
# /run/secrets/BOOTSTRAP_ADMIN_PASSWORD), then execs java with the same options as the other images: container-aware
# heap (75 % of the memory limit), exit (and let the orchestrator restart) on OutOfMemoryError, UTC. Extra JVM flags
# can be added at run time with JAVA_TOOL_OPTIONS. Because of exec, java runs as PID 1 and receives SIGTERM directly,
# so Spring Boot's graceful shutdown applies.
ENTRYPOINT ["/opt/app/entrypoint.sh"]
