# syntax=docker/dockerfile:1
#
# demo-backend runtime image (Phase 11).
#
# Build the jar with Maven first (".\mvnw.cmd -B -ntp package" or verify), then, from the repository root:
#   docker build -t apigw/demo-backend:0.1.0-SNAPSHOT demo-backend
# The build context is this module directory; .dockerignore sends only target/*.jar. Maven, the JDK, sources and
# secrets never enter the image. Configuration and secrets are supplied at run time (environment variables and
# Docker secret files read through Spring Boot's configtree); none is set here.
#
# Base image: Eclipse Temurin 21 JRE on Ubuntu 24.04, pinned by digest. The digest is a multi-platform image index
# (linux/amd64, linux/arm64/v8, linux/ppc64le, linux/riscv64, linux/s390x); this project is tested on linux/amd64 only.
ARG JAVA_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7

# ---- Stage 1: split the Spring Boot jar into layers (dependencies change less often than the application). ----
FROM ${JAVA_IMAGE} AS layers
WORKDIR /build
COPY target/demo-backend-*.jar application.jar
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

ENV TZ=UTC
USER 10001:10001

# HTTP port (DEMO_BACKEND_PORT). demo-backend has no separate management port.
EXPOSE 8090

# Health: /actuator/health on the HTTP port (status only; demo-backend has no database or Redis).
# The check uses only bash and its /dev/tcp redirection (present in the pinned image, verified); it sends one HTTP
# request to 127.0.0.1 and is healthy only on status 200. The port follows DEMO_BACKEND_PORT.
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --retries=3 \
    CMD ["/bin/bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${DEMO_BACKEND_PORT:-8090} && printf 'GET /actuator/health HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3 && read -r -t 4 status <&3 && [[ $status == 'HTTP/1.'[01]' 200'* ]]"]

# Container-aware heap (75 % of the memory limit), exit (and let the orchestrator restart) on OutOfMemoryError, UTC.
# Extra JVM flags can be added at run time with JAVA_TOOL_OPTIONS. java runs as PID 1 and receives SIGTERM directly,
# so Spring Boot's graceful shutdown applies.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-Duser.timezone=UTC", "-jar", "application.jar"]
