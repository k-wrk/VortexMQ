# Authentication & API Keys

VortexMQ v1.0.1 uses a Keshier-style two-tier authentication model:

1. **Superadmin Session (Control Plane UI)** — Email & password login (`POST /api/v1/auth/login`) that issues a secure `HttpOnly; SameSite=Lax` cookie (`vortexmq_session`) stored as a SHA-256 hash in SQLite.
2. **Scoped API Keys (Services & Workers)** — Managed keys (`vmq_live_*`) created via the Control Plane or REST API, stored as SHA-256 hashes in SQLite, with instant revocation and `lastUsedAt` tracking. Static environment keys (`VORTEXMQ_API_KEYS`) are also supported for bootstrap or CI automation.

---

## Configuring Superadmin Credentials

In `production` mode (`VORTEXMQ_MODE=production`, the default), VortexMQ **refuses to start** unless either Superadmin credentials or `VORTEXMQ_API_KEYS` are configured.

### Option A — Deploy JSON File (Recommended)

Create a `vortexmq-deploy.json` file (see [vortexmq-deploy.example.json](https://github.com/k-wrk/VortexMQ/blob/main/vortexmq-deploy.example.json)) and point `VORTEXMQ_DEPLOY_CONFIG` to it:

```json
{
  "superadmin": {
    "email": "admin@vortexmq.local",
    "password": "replace-with-a-strong-password"
  },
  "dashboard": {
    "enabled": true,
    "sessionTtlMinutes": 480
  }
}
```

```bash
export VORTEXMQ_DEPLOY_CONFIG=/etc/vortexmq/vortexmq-deploy.json
```

### Option B — Environment Variables

```bash
export VORTEXMQ_MODE=production
export VORTEXMQ_SUPERADMIN_EMAIL=admin@vortexmq.local
export VORTEXMQ_SUPERADMIN_PASSWORD=replace-with-a-strong-password
export VORTEXMQ_DASHBOARD_ENABLED=true
export VORTEXMQ_DASHBOARD_SESSION_TTL_MINUTES=480
```

Environment variables take precedence over `VORTEXMQ_DEPLOY_CONFIG` if both are set.

---

## Managing API Keys

Once signed in to the Control Plane (`/`), open the **Access** screen in the left sidebar to issue and revoke service credentials.

You can also manage keys via REST:

### Create an API Key

```bash
curl -X POST http://localhost:8080/api/v1/api-keys \
  -b cookies.txt \
  -H "Content-Type: application/json" \
  -d '{"name": "billing-service-prod"}'
```

Response (`201 Created`):

```json
{
  "apiKey": {
    "id": "key_a1b2c3d4e5f60708",
    "name": "billing-service-prod",
    "keyPrefix": "vmq_live_9f8e7d6",
    "createdAtMs": 1750000000000
  },
  "secretKey": "vmq_live_9f8e7d6c5b4a3210fedcba9876543210abcdef123456"
}
```

!!! warning "Copy once"
    VortexMQ only stores the SHA-256 hash of `secretKey`. Store it in your service's secret manager immediately — it cannot be retrieved again.

### Authenticate Service Requests

Pass the key using either `Authorization: Bearer` or `X-API-Key`:

```bash
curl http://localhost:8080/api/v1/queues \
  -H "Authorization: Bearer vmq_live_..."
```

```bash
curl http://localhost:8080/api/v1/queues \
  -H "X-API-Key: vmq_live_..."
```

### Revoke an API Key

```bash
curl -X DELETE http://localhost:8080/api/v1/api-keys/key_a1b2c3d4e5f60708 \
  -b cookies.txt
```

Revocation takes effect immediately on the next request.

---

## Auth Endpoints Reference

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `GET` | `/api/v1/auth/status` | Public metadata (`authEnabled`, `dashboardLoginEnabled`, `mode`, `version`). |
| `POST` | `/api/v1/auth/login` | Authenticates Superadmin and sets `vortexmq_session` HttpOnly cookie. |
| `POST` | `/api/v1/auth/logout` | Invalidates the current session and clears the cookie. |
| `GET` | `/api/v1/auth/me` | Returns current authenticated identity (`SESSION`, `MANAGED_API_KEY`, `STATIC_API_KEY`, or `OPEN_DEV`). |
| `GET` | `/api/v1/api-keys` | Lists all managed API keys (prefixes & timestamps only). |
| `POST` | `/api/v1/api-keys` | Creates a new `vmq_live_*` key and returns the raw secret once. |
| `DELETE` | `/api/v1/api-keys/{id}` | Revokes an active managed API key immediately. |
