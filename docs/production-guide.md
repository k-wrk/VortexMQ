# Production Deployment & Litestream R2 Backup

VortexMQ v1.0.0 is designed for **single-node, high-throughput simplicity**: one container, embedded SQLite in WAL mode, fail-fast security defaults, and continuous off-site backup to **Cloudflare R2** using **Litestream**.

---

## Security Defaults in Production

When `VORTEXMQ_MODE=production` (the default):

- **Authentication is mandatory** — VortexMQ refuses to start unless Superadmin credentials (`VORTEXMQ_SUPERADMIN_EMAIL` + `VORTEXMQ_SUPERADMIN_PASSWORD` or `VORTEXMQ_DEPLOY_CONFIG`) or `VORTEXMQ_API_KEYS` are configured.
- **SSRF protection is active** — `VORTEXMQ_ALLOW_PRIVATE_TARGETS=false` blocks loopback, RFC1918, CGNAT, IPv6 ULA, and cloud metadata IPs (`169.254.169.254`).
- **Demo endpoints are disabled** — `VORTEXMQ_DEMO_MODE=false` removes mock workers and sample queue seeding.
- **Prometheus `/metrics` is authenticated** — `VORTEXMQ_METRICS_PUBLIC=false`.
- **Graceful In-Flight Draining** — On `SIGTERM`, VortexMQ stops claiming new tasks and waits up to `VORTEXMQ_DRAIN_TIMEOUT_MS` (default `15000ms`) for active HTTP dispatches to finish.

---

## Environment Variables Reference

| Variable | Default (`production`) | Description |
| :--- | :--- | :--- |
| `VORTEXMQ_MODE` | `production` | `production` (strict) or `dev` (relaxed local defaults). |
| `VORTEXMQ_DEPLOY_CONFIG` | *(empty)* | Path to `vortexmq-deploy.json` with `superadmin` and `dashboard` settings. |
| `VORTEXMQ_SUPERADMIN_EMAIL` | *(empty)* | Superadmin login email for the Control Plane UI. |
| `VORTEXMQ_SUPERADMIN_PASSWORD` | *(empty)* | Superadmin login password. |
| `VORTEXMQ_DASHBOARD_ENABLED` | `true` | Serve the embedded Control Plane UI at `/`. |
| `VORTEXMQ_DASHBOARD_SESSION_TTL_MINUTES` | `480` | Session cookie lifetime in minutes (5–43200). |
| `VORTEXMQ_COOKIE_SECURE` | *(auto on HTTPS)* | Force `Secure` attribute on `vortexmq_session` cookie (`true` recommended behind TLS). |
| `VORTEXMQ_ENCRYPTION_KEY` | *(empty)* | AES-256-GCM passphrase to encrypt queue `hmac_secret` and `bearer_token` at rest in SQLite & R2 backups. |
| `VORTEXMQ_API_KEYS` | *(empty)* | Optional comma-separated static admin API keys (in addition to scoped DB keys). |
| `VORTEXMQ_MAX_REQUEST_BYTES` | `16777216` | Maximum HTTP request size in bytes (16 MB default; rejects larger with `413`). |
| `PORT` / `VORTEXMQ_PORT` | `8080` | HTTP listening port. |
| `VORTEXMQ_HOST` | `0.0.0.0` | Bind address. |
| `VORTEXMQ_DB_URL` | `jdbc:sqlite:./vortexmq.db` | SQLite JDBC URL. Use `/data/vortexmq.db` in containers. |
| `VORTEXMQ_ALLOW_PRIVATE_TARGETS` | `false` | Allow private/loopback target URLs (enable only on trusted internal networks). |
| `VORTEXMQ_REQUIRE_HTTPS_TARGETS` | `false` | Require `https://` for all task, schedule, and DLQ webhook URLs. |
| `VORTEXMQ_ALLOWED_TARGET_HOSTS` | *(empty)* | Optional comma-separated host allowlist (supports `*.internal.example.com`). |
| `VORTEXMQ_CORS_ALLOWED_ORIGINS` | *(empty)* | Allowed CORS origins (same-origin only when empty in production). |
| `VORTEXMQ_METRICS_PUBLIC` | `false` | Expose `/metrics` without authentication. |
| `VORTEXMQ_DEMO_MODE` | `false` | Seed sample queues and expose mock worker routes. |
| `VORTEXMQ_MAX_PAYLOAD_BYTES` | `262144` | Max task body size in bytes (default 256 KB, max 10 MB). |
| `VORTEXMQ_MAX_BATCH_SIZE` | `500` | Max tasks per `/tasks/batch` request (max 2000). |
| `VORTEXMQ_DRAIN_TIMEOUT_MS` | `15000` | Graceful shutdown drain window for in-flight HTTP dispatches. |
| `VORTEXMQ_RETENTION_COMPLETED_HOURS` | `168` | Auto-prune `SUCCEEDED` / `CANCELED` tasks after N hours (`0` disables). |
| `VORTEXMQ_RETENTION_DLQ_HOURS` | `720` | Auto-prune `DEAD_LETTER` tasks after N hours (`0` disables). |
| `VORTEXMQ_LOG_FORMAT` | `plain` | `plain` or `json` (structured JSON logs for Loki/Datadog). |

---

## Continuous SQLite Backup to Cloudflare R2 (Litestream)

VortexMQ runs SQLite in **WAL (Write-Ahead Logging)** mode, which pairs natively with [Litestream](https://litestream.io/) to stream database changes every second to **Cloudflare R2** (zero egress fees, S3-compatible).

### 1. Create `litestream.yml`

```yaml
dbs:
  - path: /data/vortexmq.db
    replicas:
      - type: s3
        bucket: ${R2_BUCKET}
        path: vortexmq/vortexmq.db
        endpoint: https://${CF_ACCOUNT_ID}.r2.cloudflarestorage.com
        region: auto
        force-path-style: true
        sync-interval: 1s
        retention: 168h
        snapshot-interval: 6h
```

### 2. Run VortexMQ + Litestream Sidecar with Docker Compose

```yaml
services:
  vortexmq:
    image: ghcr.io/k-wrk/vortexmq:1.0.0
    container_name: vortexmq
    restart: unless-stopped
    ports:
      - "127.0.0.1:8080:8080"
    environment:
      VORTEXMQ_MODE: production
      VORTEXMQ_DEPLOY_CONFIG: /etc/vortexmq/vortexmq-deploy.json
      VORTEXMQ_DB_URL: jdbc:sqlite:/data/vortexmq.db
      VORTEXMQ_REQUIRE_HTTPS_TARGETS: "true"
      VORTEXMQ_LOG_FORMAT: json
    volumes:
      - vortexmq_data:/data
      - ./vortexmq-deploy.json:/etc/vortexmq/vortexmq-deploy.json:ro
    healthcheck:
      test: ["CMD", "curl", "-fsS", "http://127.0.0.1:8080/api/v1/health/ready"]
      interval: 15s
      timeout: 5s
      retries: 3

  litestream:
    image: litestream/litestream:0.3.13
    container_name: vortexmq-litestream
    restart: unless-stopped
    command: ["replicate", "-config", "/etc/litestream.yml"]
    environment:
      LITESTREAM_ACCESS_KEY_ID: "${R2_ACCESS_KEY_ID:?Set R2_ACCESS_KEY_ID}"
      LITESTREAM_SECRET_ACCESS_KEY: "${R2_SECRET_ACCESS_KEY:?Set R2_SECRET_ACCESS_KEY}"
      CF_ACCOUNT_ID: "${CF_ACCOUNT_ID:?Set CF_ACCOUNT_ID}"
      R2_BUCKET: "${R2_BUCKET:?Set R2_BUCKET}"
    volumes:
      - vortexmq_data:/data
      - ./litestream.yml:/etc/litestream.yml:ro
    depends_on:
      vortexmq:
        condition: service_healthy

volumes:
  vortexmq_data:
```

### 3. Restore from Cloudflare R2 (Disaster Recovery)

To recover `/data/vortexmq.db` onto a fresh host or volume before starting VortexMQ:

```bash
docker run --rm \
  -v vortexmq_data:/data \
  -v $(pwd)/litestream.yml:/etc/litestream.yml:ro \
  -e LITESTREAM_ACCESS_KEY_ID="$R2_ACCESS_KEY_ID" \
  -e LITESTREAM_SECRET_ACCESS_KEY="$R2_SECRET_ACCESS_KEY" \
  -e CF_ACCOUNT_ID="$CF_ACCOUNT_ID" \
  -e R2_BUCKET="$R2_BUCKET" \
  litestream/litestream:0.3.13 \
  restore -config /etc/litestream.yml -if-replica-exists /data/vortexmq.db
```

You can also restore to a specific point in time by passing `-timestamp 2026-06-15T14:30:00Z`.

---

## Reverse Proxy (TLS Termination)

Always terminate TLS in front of VortexMQ so Superadmin cookies and Bearer API keys travel over HTTPS.

### Caddy

```caddyfile
vortex.example.com {
    reverse_proxy 127.0.0.1:8080 {
        flush_interval -1
    }
}
```

`flush_interval -1` ensures the real-time SSE stream (`/api/v1/events/stream`) flushes events immediately without buffering.

### Nginx

```nginx
location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_buffering off;
    proxy_read_timeout 3600s;
}
```

---

## Prefer Automated VPS Deploys?

Check out [Deploy with Konvey](konvey-deployment.md) for single-command zero-downtime deployment to any Ubuntu/Debian VPS or DigitalOcean Droplet.
