# syntax=docker/dockerfile:1
#
# Validexia backend — deployment PREPARATION only (M2 PR A).
# This file is not wired to any hosting, pipeline, or registry push, and
# nothing in the repository builds or publishes it automatically. It exists
# so the production packaging is reviewed and ready before a hosting and
# authentication decision is taken. Building it locally is safe and free:
#
#   docker build -t validexia-backend:local backend/
#
# Runtime contract (see backend/README.md, "Deployment preparation"):
#   - Port 8080, no TLS termination in the app (the platform terminates).
#   - All configuration arrives by environment variable; the image carries
#     no secrets, no API keys, and no database credentials.
#   - The AI model layer stays disabled unless VALIDEXIA_AI_* is set.

# ---- Build stage ------------------------------------------------------------
# Gradle 9.1.0 matches CI (.github/workflows/backend-ci.yml). The gradlew
# scripts are not committed to this repository, so the build uses the
# Gradle distribution from the base image, exactly like CI does.
FROM gradle:9.1.0-jdk21 AS build
WORKDIR /workspace

# Resolve dependencies first so source-only changes reuse the layer cache.
COPY build.gradle.kts settings.gradle.kts ./
COPY gradle ./gradle
RUN gradle --no-daemon dependencies -q

COPY src ./src
# Tests need a PostgreSQL container (Testcontainers) and are already the
# CI gate; the packaging build compiles and assembles only.
RUN gradle --no-daemon bootJar -x test

# ---- Runtime stage ----------------------------------------------------------
FROM eclipse-temurin:21-jre
WORKDIR /app

# Run as a non-root user; the app needs no filesystem writes except the
# documents storage path, which the platform provides as a volume/env.
RUN groupadd --system validexia && useradd --system --gid validexia validexia
COPY --from=build /workspace/build/libs/validexia-backend-*.jar /app/app.jar
USER validexia

EXPOSE 8080
ENV SERVER_PORT=8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
