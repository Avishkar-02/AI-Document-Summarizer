# =============================================================================
# STAGE 1: BUILD
# Full Maven + JDK image -- has everything needed to compile and package the
# jar, but none of this (source code, Maven, build cache) should exist in the
# final image that actually runs in production.
# =============================================================================
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# Copy pom.xml FIRST, separately from source code, and run dependency resolution
# before copying src/. Docker caches each layer keyed by its inputs -- as long as
# pom.xml doesn't change, this dependency-download layer is reused on every
# subsequent build even if application code changes constantly, which is the
# single biggest lever for fast repeated CI builds.
COPY pom.xml .
RUN mvn dependency:go-offline

COPY src ./src
# Tests already ran as their own explicit step in the CI pipeline (see
# .github/workflows/ci-cd.yml) before this Docker build even starts -- skipping
# them here avoids running the same suite twice and keeps the image build fast.
RUN mvn clean package -DskipTests

# =============================================================================
# STAGE 2: RUNTIME
# JRE-only (no compiler, no Maven, no build tools) Alpine-based image. Only the
# final jar is copied in from the build stage via --from=build. This is what
# keeps the shipped image small and avoids exposing source code or build
# tooling inside whatever's actually running in production.
# =============================================================================
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# Run as a non-root user -- a container escape or dependency RCE inside a
# process running as root has a much larger blast radius than one confined to
# an unprivileged user. Cheap to add, meaningfully reduces risk.
RUN addgroup -S appgroup && adduser -S appuser -G appgroup
USER appuser

COPY --from=build /app/target/*.jar app.jar

EXPOSE 8080

# Backs container-orchestrator health checks (docker-compose's healthcheck,
# and indirectly the k8s readiness/liveness probes which hit the same
# /actuator/health endpoint over HTTP instead). curl isn't installed on the
# alpine JRE image by default, so this uses a plain TCP/HTTP check via wget,
# which IS present on eclipse-temurin's alpine base.
HEALTHCHECK --interval=30s --timeout=3s --start-period=20s --retries=3 \
    CMD wget -q --spider http://localhost:8080/actuator/health || exit 1

# GROQ_API_KEY, REDIS_HOST etc. are intentionally NOT set here -- they're
# injected at container-run time (docker run -e / docker-compose env / k8s
# Secret+ConfigMap), never baked into the image. An API key present in an
# image layer is visible to anyone who can pull or `docker history` the image.
ENTRYPOINT ["java", "-jar", "app.jar"]
