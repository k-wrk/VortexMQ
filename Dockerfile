# syntax=docker/dockerfile:1

# Stage 0: Build the Vue Control Plane UI
FROM node:22-alpine AS ui-builder
WORKDIR /ui

COPY ui/package.json ui/package-lock.json ./
RUN npm ci

COPY ui ./
RUN mkdir -p /src/main/resources/static && npm run build

# Stage 1: Build Fat JAR
FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /build

COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
RUN chmod +x gradlew && ./gradlew dependencies --no-daemon

COPY src ./src
COPY --from=ui-builder /src/main/resources/static ./src/main/resources/static
RUN ./gradlew buildFatJar --no-daemon

# Stage 2: Minimal Non-Root Runtime
FROM eclipse-temurin:21-jre-alpine AS runtime

LABEL org.opencontainers.image.title="VortexMQ" \
      org.opencontainers.image.description="Self-hosted HTTP Push Task Queue Orchestrator (GCP Cloud Tasks inspired)" \
      org.opencontainers.image.source="https://github.com/k-wrk/VortexMQ" \
      org.opencontainers.image.licenses="Apache-2.0"

RUN apk add --no-cache curl \
    && addgroup -S vortexmq \
    && adduser -S -G vortexmq vortexmq \
    && mkdir -p /app /data \
    && chown -R vortexmq:vortexmq /app /data

WORKDIR /app
COPY --from=builder --chown=vortexmq:vortexmq /build/build/libs/vortexmq-*-all.jar /app/vortexmq.jar

USER vortexmq

ENV PORT=8080 \
    VORTEXMQ_HOST=0.0.0.0 \
    VORTEXMQ_MODE=production \
    VORTEXMQ_DB_URL=jdbc:sqlite:/data/vortexmq.db \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC"

VOLUME ["/data"]
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=3 \
  CMD curl -fsS http://127.0.0.1:${PORT}/api/v1/health/live || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /app/vortexmq.jar"]
