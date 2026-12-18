---
hide:
  - navigation
  - toc
---

<div class="vmq-hero">
  <div class="vmq-hero-copy">
    <div class="vmq-eyebrow">v1.0.1 &bull; HTTP Push Task Queue &amp; Cron</div>
    <h1>Cloud Tasks &amp; Cron,<br>self-hosted in one binary.</h1>
    <p class="vmq-hero-lead">
      <strong>VortexMQ</strong> is a standalone HTTP Push Task Queue and Cron Scheduler with an embedded Control Plane.
      Dispatch webhooks, delayed jobs, and recurring schedules with Token Bucket rate limiting, Circuit Breakers,
      HMAC-SHA256 signing, and SQLite WAL persistence.
    </p>
    <div class="vmq-hero-actions">
      <a class="vmq-btn vmq-btn-primary" href="quickstart/">Get Started &rarr;</a>
      <a class="vmq-btn vmq-btn-secondary" href="api-reference/">API Reference</a>
    </div>
    <div class="vmq-meta-strip">
      <span>Single Docker container</span>
      <span>SQLite WAL + Litestream R2</span>
      <span>Apache-2.0 open source</span>
    </div>
  </div>

  <div class="vmq-code-shell">
    <div class="vmq-code-header">
      <span>POST /api/v1/queues/payments/tasks</span>
      <span>VortexMQ v1.0.1</span>
    </div>
    <pre><code># 1. Enqueue an idempotent HTTP push task
curl -X POST https://vortex.example.com/api/v1/queues/payments/tasks \
  -H "Authorization: Bearer vmq_live_..." \
  -H "Content-Type: application/json" \
  -d '{
    "name": "charge-order-9021",
    "delaySeconds": 30,
    "httpRequest": {
      "method": "POST",
      "url": "https://api.example.com/workers/charge",
      "body": "{\"orderId\":\"ORD-9021\"}"
    }
  }'

# 2. Or schedule a recurring Cron job on the same queue
POST /api/v1/schedules
{ "name": "nightly-sync", "cronExpression": "0 3 * * *", "timezone": "UTC" }</code></pre>
  </div>
</div>

## Quick Start

=== "Docker Compose"

    ```bash
    export VORTEXMQ_SUPERADMIN_EMAIL=admin@vortexmq.local
    export VORTEXMQ_SUPERADMIN_PASSWORD=change-me-strong-password
    docker compose up -d
    ```

    Open the Control Plane at `http://localhost:8080/` and Swagger UI at `http://localhost:8080/docs`.

=== "Docker (Local Dev)"

    ```bash
    docker run --rm -p 8080:8080 \
      -e VORTEXMQ_MODE=dev \
      ghcr.io/k-wrk/vortexmq:1.0.1
    ```

=== "From Source"

    ```bash
    git clone https://github.com/k-wrk/VortexMQ.git
    cd VortexMQ
    npm --prefix ui ci && npm --prefix ui run build
    VORTEXMQ_MODE=dev ./gradlew run
    ```

---

## Core Capabilities

<div class="vmq-grid">
  <div class="vmq-card">
    <h3>HTTP Push &amp; Cron Schedules</h3>
    <p>Enqueue delayed one-off tasks or 5-field Cron / <code>@every</code> schedules. Workers are plain HTTP endpoints — no broker SDK required.</p>
  </div>
  <div class="vmq-card">
    <h3>Token Bucket &amp; Concurrency</h3>
    <p>Enforce exact per-queue dispatch rates (<code>&lambda;</code>), burst capacity, and max in-flight concurrency (<code>L = &lambda; &times; W</code>).</p>
  </div>
  <div class="vmq-card">
    <h3>Circuit Breaker &amp; Retry-After</h3>
    <p>Automatically trips <code>CLOSED &rarr; OPEN &rarr; HALF_OPEN</code> on downstream outages and honors HTTP <code>429</code>/<code>503</code> <code>Retry-After</code> headers.</p>
  </div>
  <div class="vmq-card">
    <h3>Superadmin &amp; Scoped API Keys</h3>
    <p>Sign in to the Control Plane with email &amp; password (HttpOnly session) and issue/revoke <code>vmq_live_*</code> service API keys.</p>
  </div>
  <div class="vmq-card">
    <h3>Zero-Trust HMAC &amp; W3C Tracing</h3>
    <p>Every push request is signed with <code>X-VortexMQ-Signature</code> (HMAC-SHA256) and carries a W3C <code>traceparent</code> child span.</p>
  </div>
  <div class="vmq-card">
    <h3>SQLite WAL + Litestream R2</h3>
    <p>Zero external database dependencies. Stream continuous SQLite WAL backups to Cloudflare R2 for point-in-time recovery.</p>
  </div>
</div>

---

## Architecture at a Glance

![VortexMQ System Architecture](assets/diagrams/system-overview.svg)

Read the full breakdown in [Architecture](ARCHITECTURE.md) or jump straight into [Production & Litestream R2](production-guide.md).
