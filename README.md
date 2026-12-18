<p align="center">
  <img src="docs/assets/logo.svg" alt="VortexMQ Logo" width="76" />
</p>

<h1 align="center">VortexMQ</h1>

<p align="center">
  <strong>Self-hosted, single-binary HTTP Push Task Queue &amp; Cron Scheduler.</strong><br/>
  Built with Kotlin, Ktor, and SQLite WAL — with an embedded Control Plane, Superadmin Auth, Scoped API Keys, and Swagger UI.
</p>

<p align="center">
  <a href="https://k-wrk.github.io/VortexMQ/">Documentation</a> &middot;
  <a href="https://k-wrk.github.io/VortexMQ/api-reference/">API Reference</a> &middot;
  <a href="https://k-wrk.github.io/VortexMQ/production-guide/">Production &amp; Litestream R2</a> &middot;
  <a href="https://k-wrk.github.io/VortexMQ/konvey-deployment/">Deploy with Konvey</a>
</p>

---

## Highlights (v1.0.1)

- **HTTP Push Queues + Cron Schedules** — Enqueue delayed one-off tasks or 5-field Cron / `@every` schedules. Workers are plain HTTP endpoints — no message broker SDKs required.
- **Token Bucket & Concurrency Control** — Enforce exact per-queue dispatch rates ($\lambda$), burst capacity, and max in-flight concurrency ($L = \lambda \times W$).
- **Circuit Breaker & `Retry-After` Backpressure** — Per-queue `CLOSED → OPEN → HALF_OPEN` state machine with automatic HTTP `429`/`503` `Retry-After` handling.
- **Superadmin Auth & Managed API Keys** — Keshier-style `vortexmq-deploy.json` or env credentials with `HttpOnly` session cookies and SHA-256 hashed `vmq_live_*` service API keys.
- **Zero-Trust HMAC-SHA256 & W3C Tracing** — Signed webhooks (`X-VortexMQ-Signature`) and asynchronous W3C `traceparent` child span propagation.
- **SQLite WAL + Litestream R2** — Zero external database dependencies, Flyway migrations, and continuous off-site WAL backup to Cloudflare R2.
- **Redesigned Control Plane & Swagger UI** — Vue 3 + Vite Ruby/Bordeaux console at `/` with a health-first Overview, grouped Failures triage, queue detail pages, live activity slide-over, and light/dark theme, plus OpenAPI 3.1 at `/openapi.json` and Swagger UI at `/docs`.

---

## Quick Start

### Local Development

```bash
docker run --rm -p 8080:8080 \
  -e VORTEXMQ_MODE=dev \
  ghcr.io/k-wrk/vortexmq:1.0.1
```

Open `http://localhost:8080/` for the Control Plane and `http://localhost:8080/docs` for Swagger UI.

### Production (Docker Compose)

```bash
export VORTEXMQ_SUPERADMIN_EMAIL=admin@vortexmq.local
export VORTEXMQ_SUPERADMIN_PASSWORD=change-me-strong-password
docker compose up -d
```

For continuous SQLite backups to **Cloudflare R2** via Litestream or single-command VPS deploys with **Konvey**, see the [Production Guide](https://k-wrk.github.io/VortexMQ/production-guide/) and [Konvey Deployment Guide](https://k-wrk.github.io/VortexMQ/konvey-deployment/).

---

## Build & Test

Requires **Java 21** and **Node.js 22 / npm**.

```bash
npm --prefix ui ci && npm --prefix ui run build   # build Control Plane UI into src/main/resources/static
./gradlew test --no-daemon                        # backend test suite
./gradlew buildFatJar --no-daemon                 # fat JAR with UI bundled
```

With [`just`](https://github.com/casey/just): `just ui-build`, `just dev`, `just test`, `just build`, `just ui-dev`. See the [Control Plane Guide](https://k-wrk.github.io/VortexMQ/dashboard-guide/) for every screen and terminal workflow.

## License

Apache-2.0 — see [LICENSE](LICENSE).
