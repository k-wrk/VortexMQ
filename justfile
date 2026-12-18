# VortexMQ Developer Task Runner
# Run `just` to list all available commands.

set shell := ["bash", "-euo", "pipefail", "-c"]

java21 := `if [ -x /usr/libexec/java_home ]; then /usr/libexec/java_home -v 21 2>/dev/null || echo "${JAVA_HOME:-}"; else echo "${JAVA_HOME:-}"; fi`

# Show available commands
default:
    @just --list

# Install Control Plane UI dependencies
ui-install:
    npm --prefix ui ci

# Build Control Plane UI into src/main/resources/static
ui-build:
    npm --prefix ui run build

# Run Vite dev server with live reload (proxies /api and /metrics to localhost:8080)
ui-dev:
    npm --prefix ui run dev

# Run VortexMQ locally in DEV mode (no auth, demo queues, UI at http://localhost:8080)
dev: ui-build
    JAVA_HOME="{{java21}}" VORTEXMQ_MODE=dev ./gradlew run

# Run VortexMQ locally in PRODUCTION mode with local Superadmin credentials
prod email="admin@vortexmq.local" password="admin-secret-change-me": ui-build
    JAVA_HOME="{{java21}}" \
      VORTEXMQ_MODE=production \
      VORTEXMQ_SUPERADMIN_EMAIL="{{email}}" \
      VORTEXMQ_SUPERADMIN_PASSWORD="{{password}}" \
      ./gradlew run

# Run full JUnit 5 test suite
test:
    JAVA_HOME="{{java21}}" ./gradlew check --no-daemon

# Build self-contained Fat JAR (includes freshly built Control Plane UI)
build: ui-build
    JAVA_HOME="{{java21}}" ./gradlew buildFatJar --no-daemon

# Serve Zensical documentation with live reload
docs:
    uvx zensical serve

# Build Zensical static documentation site
docs-build:
    uvx zensical build --clean

# Start demo container in background (rebuilds image)
docker-demo:
    docker compose -f docker-compose.demo.yml up -d --build

# Stop demo container
docker-down:
    docker compose -f docker-compose.demo.yml down
