# syntax=docker/dockerfile:1
#
# Validexia backend — deployment PREPARATION only (M2 PR A; hardened M3.37).
# This file is not wired to any hosting or registry push. CI builds the image
# (build + inspect + healthcheck-probe smoke, no push, no deploy) so packaging
# rot is caught on every backend PR. Building it locally is safe and free:
#
#   docker build -t validexia-backend:local backend/
#
# Runtime contract (see backend/README.md, "Deployment preparation" and
# docs/deployment/M3.37-docker-ci-image.md):
#   - Listens on $PORT (platform-injected), else $SERVER_PORT, else 8080.
#     No TLS termination in the app (the platform terminates).
#   - All configuration arrives by environment variable; the image carries
#     no secrets, no API keys, and no database credentials. .dockerignore
#     keeps .env* and logs out of the build context.
#   - The AI model layer stays disabled unless VALIDEXIA_AI_* is set.
#   - Base images are digest-pinned (M3.52, finding F-06): digests resolved
#     from the Docker Hub registry manifest API on 2026-12-29, never
#     invented. Dependabot's docker ecosystem proposes digest updates.

# ---- Build stage ------------------------------------------------------------
# Gradle 9.1.0 matches CI (.github/workflows/backend-ci.yml). The gradlew
# scripts are not committed to this repository, so the build uses the
# Gradle distribution from the base image, exactly like CI does.
FROM gradle:9.9.4-jdk21@sha256:19299915aea1616dbc8d366516f60ca5f7c0d6f150b36146c9ba00bb801e2ed2 AS build
WORKDIR /workspace

# Resolve dependencies first so source-only changes reuse the layer cache.
COPY build.gradle.kts settings.gradle.kts ./
COPY gradle ./gradle
RUN gradle --no-daemon dependencies -q

COPY src ./src
# Tests need a PostgreSQL container (Testcontainers) and are already the
# CI gate; the packaging build compiles and assembles only.
RUN gradle --no-daemon bootJar -x test

# HEALTHCHECK probe: the runtime JRE image has no curl/wget, so compile the
# single-file liveness probe here and run it with the runtime's own java.
COPY healthcheck ./healthcheck
RUN javac -d /healthcheck-classes healthcheck/HealthCheck.java

# ---- Runtime stage ----------------------------------------------------------
FROM eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
WORKDIR /app

# Run as a non-root user. The only writable path the app needs is the
# documents storage root: prepared explicitly and owned by the app user.
# Local-disk storage is NOT durable — mount a volume at /app/data (or move
# to object storage, M3.33) before enabling storage with real documents.
RUN groupadd --system validexia && useradd --system --gid validexia validexia \
    && mkdir -p /app/data/documents \
    && chown -R validexia:validexia /app/data
COPY --from=build /workspace/build/libs/validexia-backend-*.jar /app/app.jar
COPY --from=build /healthcheck-classes/HealthCheck.class /app/HealthCheck.class
USER validexia

EXPOSE 8080
# Explicit storage root (storage itself stays disabled until
# VALIDEXIA_DOCUMENTS_STORAGE_ENABLED=true). PORT is deliberately NOT set
# here: application.yaml resolves ${PORT:8080} and an image-level
# SERVER_PORT would shadow the platform-injected PORT.
ENV VALIDEXIA_DOCUMENTS_STORAGE_BASE_PATH=/app/data/documents

# Liveness only (M3.36): a readiness failure (DB/auth) must not restart-loop
# the container; the platform load balancer probes /api/v1/health/ready.
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD ["java", "-cp", "/app", "HealthCheck"]

# Container-aware heap: 75% of the cgroup memory limit (the JVM default is
# ~25%), leaving headroom for metaspace/threads/direct buffers. No fixed
# -Xmx: the same image must fit a 512MB demo box and a larger beta instance.
# Exit on OOM so the platform restarts a clean process instead of limping.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
