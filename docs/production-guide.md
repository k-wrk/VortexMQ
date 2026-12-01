# Production Deployment Guide (v0.1.0)

This guide covers everything needed to configure, harden, deploy, back up, and operate **VortexMQ v0.1.0** in production.

---

## 1. Environment Variable Reference

VortexMQ validates all configuration at startup (`VortexConfig.fromEnvironment()`) and fails fast if required production settings are missing or out of bounds.

| Variable | Default (`production` / `dev`) | Range / Values | Description |
|---|---|---|---|
| `VORTEXMQ_MODE` | `production` | `production` (`prod`), `dev` (`development`) | Runtime mode. In `production`, `VORTEXMQ_API_KEYS` is mandatory and demo/private-target defaults are locked down. |
| `VORTEXMQ_API_KEYS` | *(empty — required in `production`)* | Comma-separated keys | Valid API keys accepted via `Authorization: Bearer <key>` or `X-API-Key: <key>` (compared in constant time). Supports multiple keys simultaneously for zero-downtime key rotation. |
| `VORTEXMQ_DB_URL` | `jdbc:sqlite:./vortexmq.db` | SQLite JDBC URL | Path to the SQLite database file (e.g., `jdbc:sqlite:/data/vortexmq.db`). Flyway migrations run automatically on startup. |
| `VORTEXMQ_HOST` | `0.0.0.0` | IP / hostname | Network interface address Ktor Netty binds to. |
| `PORT` | `8080` | `1` – `65535` | HTTP listen port for REST API, Prometheus `/metrics`, SSE, and embedded Dashboard (`VORTEXMQ_PORT` is also supported as a fallback). |
| `VORTEXMQ_METRICS_PUBLIC` | `false` / `true` | `true` / `false` | When `false`, `GET /metrics` requires an API key. Set `true` only if Prometheus scrapes over an isolated internal network. |
| `VORTEXMQ_CORS_ALLOWED_ORIGINS` | *(empty — same-origin only)* / `*` | Comma-separated origins (or `*`) | Allowed CORS origins (e.g., `https://ops.example.com,https://admin.example.com`). Production defaults to same-origin only. |
| `VORTEXMQ_ALLOW_PRIVATE_TARGETS` | `false` / `true` | `true` / `false` | SSRF protection toggle. When `false`, blocks outbound dispatches and DLQ webhooks resolving to loopback, RFC1918, link-local (`169.254.169.254`), CGNAT, or IPv6 ULA addresses. |
| `VORTEXMQ_REQUIRE_HTTPS_TARGETS` | `false` | `true` / `false` | When `true`, rejects any task target URL or DLQ webhook that does not use the `https://` scheme. |
| `VORTEXMQ_ALLOWED_TARGET_HOSTS` | *(empty — any public host)* | Comma-separated hostnames / wildcards | Optional outbound host allowlist (supports exact hosts and `*.example.com` wildcards). |
| `VORTEXMQ_DEMO_MODE` | `false` / `true` | `true` / `false` | Enables sample queue seeding and mounts `/api/v1/mock-worker` & `/api/v1/mock-dlq-webhook`. Keep `false` in production. |
| `VORTEXMQ_MAX_PAYLOAD_BYTES` | `262144` (256 KiB) | `1024` – `10485760` | Maximum allowed HTTP request body size per task in bytes. |
| `VORTEXMQ_MAX_BATCH_SIZE` | `500` | `1` – `2000` | Maximum number of tasks accepted in a single `POST /api/v1/queues/{q}/tasks/batch` call. |
| `VORTEXMQ_DRAIN_TIMEOUT_MS` | `15000` (15s) | `1000` – `300000` | Maximum time to wait for in-flight HTTP dispatches to finish during graceful shutdown (`SIGTERM`). |
| `VORTEXMQ_RETENTION_COMPLETED_HOURS` | `168` (7 days) | `>= 0` (`0` = disable) | Retention window for `SUCCEEDED` and `CANCELED` tasks before background pruning. |
| `VORTEXMQ_RETENTION_DLQ_HOURS` | `720` (30 days) | `>= 0` (`0` = disable) | Retention window for `DEAD_LETTER` tasks before background pruning. |
| `VORTEXMQ_LOG_LEVEL` | `INFO` | `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` | Logback root and `com.vortexmq` log verbosity. |

!!! tip "Structured Logging"
    You can also set `VORTEXMQ_LOG_FORMAT=json` (default `plain`) if your log aggregator prefers JSON formatting.

---

## 2. Production Security Checklist

Before exposing VortexMQ to production workloads, verify each item below:

- [ ] **Strong API Keys & Zero-Downtime Rotation:** Generate high-entropy keys (at least 32 random bytes, e.g., `openssl rand -hex 32`). To rotate keys without downtime:
  1. Deploy with both keys: `VORTEXMQ_API_KEYS="old-key,new-key"`.
  2. Roll out `new-key` to all producers, CI scripts, and Prometheus scrapers.
  3. Redeploy with only `VORTEXMQ_API_KEYS="new-key"`.
- [ ] **SSRF Protection Enabled:** Keep `VORTEXMQ_ALLOW_PRIVATE_TARGETS=false` unless VortexMQ exclusively dispatches to trusted internal VPC services. Even on private networks, pair `VORTEXMQ_ALLOW_PRIVATE_TARGETS=true` with a strict `VORTEXMQ_ALLOWED_TARGET_HOSTS` allowlist (e.g., `*.internal.svc.cluster.local`) so tasks cannot reach cloud instance metadata (`169.254.169.254`).
- [ ] **Enforce HTTPS Targets:** Set `VORTEXMQ_REQUIRE_HTTPS_TARGETS=true` when dispatching over the public internet or zero-trust networks.
- [ ] **HMAC-SHA256 Push Signing:** Configure `pushAuthConfig.hmacSecret` on every production queue and verify `X-VortexMQ-Signature` on receiving workers using constant-time comparison and a 5-minute anti-replay window.
- [ ] **Verify Secret Masking:** Queue read endpoints (`GET /api/v1/queues`, `GET /api/v1/queues/{name}`) always mask `hmacSecret` and `bearerToken` as `"***"`. Never store plaintext secrets in task URLs or query parameters.
- [ ] **Disable Demo Mode:** Ensure `VORTEXMQ_DEMO_MODE=false` (the default in `production`) so `/api/v1/mock-worker` is not mounted.
- [ ] **Terminate TLS at Ingress / Reverse Proxy:** Place VortexMQ behind a TLS-terminating reverse proxy (Nginx, Envoy, Caddy, or Kubernetes Ingress) and restrict `VORTEXMQ_CORS_ALLOWED_ORIGINS` to your exact operator UI domain if hosted separately.

---

## 3. Docker & Kubernetes Deployment

### Docker Compose (Single-Node Production)

```yaml
services:
  vortexmq:
    image: ghcr.io/k-wrk/vortexmq:0.1.0
    restart: unless-stopped
    ports:
      - "127.0.0.1:8080:8080"
    volumes:
      - vortexmq-data:/data
    environment:
      VORTEXMQ_MODE: "production"
      VORTEXMQ_API_KEYS: "${VORTEXMQ_API_KEYS:?must be set}"
      VORTEXMQ_DB_URL: "jdbc:sqlite:/data/vortexmq.db"
      VORTEXMQ_REQUIRE_HTTPS_TARGETS: "true"
      VORTEXMQ_DRAIN_TIMEOUT_MS: "20000"
      VORTEXMQ_LOG_LEVEL: "INFO"
    stop_grace_period: 30s
    healthcheck:
      test: ["CMD-SHELL", "curl -fsS http://localhost:8080/api/v1/health/ready || exit 1"]
      interval: 10s
      timeout: 3s
      retries: 3
      start_period: 10s

volumes:
  vortexmq-data:
```

### Kubernetes StatefulSet (Single Replica + PersistentVolumeClaim)

Because v0.1.0 uses SQLite WAL on local block storage, deploy VortexMQ as a **`StatefulSet` with `replicas: 1`** and a `ReadWriteOnce` PVC. Ensure `terminationGracePeriodSeconds` is strictly greater than `VORTEXMQ_DRAIN_TIMEOUT_MS` so in-flight HTTP dispatches finish cleanly before `SIGKILL`.

```yaml
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: vortexmq
spec:
  serviceName: vortexmq
  replicas: 1
  selector:
    matchLabels:
      app: vortexmq
  template:
    metadata:
      labels:
        app: vortexmq
    spec:
      terminationGracePeriodSeconds: 30
      containers:
        - name: vortexmq
          image: ghcr.io/k-wrk/vortexmq:0.1.0
          ports:
            - name: http
              containerPort: 8080
          env:
            - name: VORTEXMQ_MODE
              value: "production"
            - name: VORTEXMQ_DB_URL
              value: "jdbc:sqlite:/data/vortexmq.db"
            - name: VORTEXMQ_DRAIN_TIMEOUT_MS
              value: "20000"
            - name: VORTEXMQ_API_KEYS
              valueFrom:
                secretKeyRef:
                  name: vortexmq-secrets
                  key: api-keys
          volumeMounts:
            - name: data
              mountPath: /data
          livenessProbe:
            httpGet:
              path: /api/v1/health/live
              port: http
            initialDelaySeconds: 10
            periodSeconds: 15
          readinessProbe:
            httpGet:
              path: /api/v1/health/ready
              port: http
            initialDelaySeconds: 5
            periodSeconds: 5
            failureThreshold: 3
  volumeClaimTemplates:
    - metadata:
        name: data
      spec:
        accessModes: ["ReadWriteOnce"]
        resources:
          requests:
            storage: 10Gi
```

!!! warning "Do Not Scale to `replicas > 1` on SQLite"
    SQLite WAL requires local POSIX file locking and does not support multi-writer access over NFS/EFS. Keep `replicas: 1` for v0.1.x.

---

## 4. SQLite WAL Backup Strategy

Never copy a live SQLite WAL database using plain `cp` or `rsync` — doing so while writes are in flight can produce a corrupted snapshot if the `-wal` and `-shm` files are out of sync. Use one of these two safe strategies:

### Option A: Continuous Streaming Replication with Litestream (Recommended)

Run [Litestream](https://litestream.io/) as a sidecar container (sharing the `/data` volume) to continuously replicate WAL frames to S3, GCS, or SFTP with sub-second RPO:

```yaml
# litestream.yml
dbs:
  - path: /data/vortexmq.db
    replicas:
      - type: s3
        bucket: my-vortexmq-backups
        path: prod/vortexmq.db
        sync-interval: 1s
```

### Option B: Scheduled SQLite Online Backup (`VACUUM INTO` / `.backup`)

For periodic point-in-time snapshots without stopping VortexMQ, use SQLite's online backup API or `VACUUM INTO`:

```bash
sqlite3 /data/vortexmq.db "VACUUM INTO '/backups/vortexmq-$(date -u +%Y%m%dT%H%M%SZ).db';"
```

`VACUUM INTO` acquires a consistent read snapshot under WAL mode without blocking concurrent writers, producing a self-contained, compacted backup file.

---

## 5. v0.1 Single-Node Scope vs. v0.2+ PostgreSQL Roadmap

VortexMQ is architected with strict Hexagonal outbound ports (`QueueRepository` and `TaskRepository`), allowing the persistence adapter to evolve without changing the scheduling engine or REST API:

| Capability | v0.1.x (SQLite WAL — Current) | v0.2+ (PostgreSQL Adapter — Planned) |
|---|---|---|
| **Deployment Topology** | Single-node (`StatefulSet` / single container with PVC) | Active-Active multi-node cluster (`replicas: N`) |
| **Task Claim Mechanism** | Single-node `SERIALIZABLE` transaction + SQLite WAL | `SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1` |
| **Schema Migrations** | Flyway (`V1__...`) | Flyway (PostgreSQL dialect) |
| **Rate Limit & Circuit Breaker** | In-memory per-node (`TokenBucket`, `QueueCircuitBreaker`) | Shared/distributed coordination or partitioned queues |
| **Operational Footprint** | Zero external dependencies — single binary/container | External managed PostgreSQL (RDS, Cloud SQL, Neon, etc.) |

For most workloads up to thousands of tasks per minute, a single VortexMQ v0.1.0 node on SSD-backed storage delivers sub-millisecond scheduling latency with minimal operational overhead.
