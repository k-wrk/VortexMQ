# Deploy with Konvey

[Konvey](https://k-wrk.github.io/Konvey/) is the zero-downtime single-VPS deployment CLI from `k-wrk`. You can deploy VortexMQ to any Ubuntu/Debian VPS or DigitalOcean Droplet in a single command.

---

## 1. Prepare `vortexmq-deploy.json` on the Server

Create `/opt/vortexmq/vortexmq-deploy.json` on your VPS with your Superadmin credentials:

```json
{
  "superadmin": {
    "email": "admin@yourdomain.com",
    "password": "replace-with-a-strong-password"
  },
  "dashboard": {
    "enabled": true,
    "sessionTtlMinutes": 480
  }
}
```

Restrict permissions:

```bash
chmod 600 /opt/vortexmq/vortexmq-deploy.json
```

---

## 2. Create `vortexmq.json` for Konvey

```json
{
  "app": "vortexmq",
  "host": "your-vps-ip-or-domain",
  "user": "root",
  "image": "ghcr.io/k-wrk/vortexmq:1.0.0",
  "port": 8080,
  "domain": "vortex.yourdomain.com",
  "healthcheck": "/api/v1/health/ready",
  "volumes": [
    "vortexmq_data:/data",
    "/opt/vortexmq/vortexmq-deploy.json:/etc/vortexmq/vortexmq-deploy.json:ro"
  ],
  "env": {
    "VORTEXMQ_MODE": "production",
    "VORTEXMQ_DEPLOY_CONFIG": "/etc/vortexmq/vortexmq-deploy.json",
    "VORTEXMQ_DB_URL": "jdbc:sqlite:/data/vortexmq.db",
    "VORTEXMQ_ALLOW_PRIVATE_TARGETS": "false",
    "VORTEXMQ_REQUIRE_HTTPS_TARGETS": "true",
    "VORTEXMQ_DEMO_MODE": "false",
    "VORTEXMQ_METRICS_PUBLIC": "false",
    "VORTEXMQ_DRAIN_TIMEOUT_MS": "15000",
    "VORTEXMQ_LOG_FORMAT": "json"
  }
}
```

---

## 3. Deploy

```bash
konvey -c ./vortexmq.json
```

Konvey pulls `ghcr.io/k-wrk/vortexmq:1.0.0`, verifies `/api/v1/health/ready`, configures TLS automatically via Caddy, and drains the previous container cleanly.

---

## 4. Pair with Litestream → Cloudflare R2

Because VortexMQ stores all queues, tasks, schedules, and API keys in `/data/vortexmq.db` (SQLite WAL), attach a **Litestream** sidecar to stream WAL frames continuously to **Cloudflare R2** for point-in-time disaster recovery.

See the complete setup in [Production & Litestream R2](production-guide.md#continuous-sqlite-backup-to-cloudflare-r2-litestream).
