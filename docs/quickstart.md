# Quickstart

Get **VortexMQ** running locally in under 5 minutes, sign in as Superadmin, issue a scoped service API key, enqueue your first HTTP Push task, and schedule a recurring Cron job.

---

## Prerequisites

- **Docker** (recommended) — *or* **Java 21** + **Node.js 22 / npm** if running from source (Node is required to build the Control Plane UI)
- `curl` and `jq`

---

## 1. Start VortexMQ

=== "Docker (Production-like with Superadmin)"

    Create a local `vortexmq-deploy.json` (use a password of at least 12 characters):

    ```json
    {
      "superadmin": {
        "email": "admin@vortexmq.local",
        "password": "my-local-super-secret-pass"
      },
      "dashboard": {
        "enabled": true,
        "sessionTtlMinutes": 480
      }
    }
    ```

    Start the container:

    ```bash
    docker run -d --name vortexmq \
      -p 8080:8080 \
      -v $(pwd)/vortexmq-deploy.json:/etc/vortexmq/vortexmq-deploy.json:ro \
      -e VORTEXMQ_MODE=production \
      -e VORTEXMQ_DEPLOY_CONFIG=/etc/vortexmq/vortexmq-deploy.json \
      -e VORTEXMQ_ALLOW_PRIVATE_TARGETS=true \
      -e VORTEXMQ_DEMO_MODE=true \
      ghcr.io/k-wrk/vortexmq:1.0.1
    ```

=== "Docker (Zero-Config Dev Mode)"

    ```bash
    docker run --rm -p 8080:8080 \
      -e VORTEXMQ_MODE=dev \
      ghcr.io/k-wrk/vortexmq:1.0.1
    ```

=== "From Source (Gradle)"

    ```bash
    git clone https://github.com/k-wrk/VortexMQ.git
    cd VortexMQ
    npm --prefix ui ci
    npm --prefix ui run build
    VORTEXMQ_MODE=dev ./gradlew run
    ```

    With [`just`](https://github.com/casey/just) installed, `just dev` builds the UI and starts the server in one step, and `just ui-dev` runs the Vite dev server with live reload proxied to `:8080`.

Verify the instance is ready:

```bash
curl -s http://localhost:8080/api/v1/health/ready | jq
```

```json
{
  "status": "READY",
  "version": "1.0.1"
}
```

---

## 2. Sign In as Superadmin

!!! tip "Prefer the visual UI?"
    Open **`http://localhost:8080/`** in your browser to sign in to the embedded Control Plane, or open **`http://localhost:8080/docs`** for interactive Swagger UI.

Sign in via REST and save the `HttpOnly` session cookie to `cookies.txt`:

```bash
curl -s -c cookies.txt -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{
    "email": "admin@vortexmq.local",
    "password": "my-local-super-secret-pass"
  }' | jq
```

---

## 3. Create a Queue & Issue a Scoped API Key

### Create a queue (`orders-push`)

```bash
curl -s -b cookies.txt -X POST http://localhost:8080/api/v1/queues \
  -H "Content-Type: application/json" \
  -d '{
    "name": "orders-push",
    "rateLimits": {
      "maxDispatchesPerSecond": 10.0,
      "maxBurstSize": 10,
      "maxConcurrentDispatches": 5
    },
    "retryConfig": {
      "maxAttempts": 5,
      "minBackoffMs": 1000,
      "maxBackoffMs": 30000,
      "maxDoublings": 3
    },
    "pushAuthConfig": {
      "hmacSecret": "whsec_orders_local_demo"
    }
  }' | jq
```

### Issue a scoped service API key (`vmq_live_*`)

This key can enqueue tasks and manage schedules, but **cannot** create/revoke API keys or modify queues (`403 Forbidden`):

```bash
export VMQ_API_KEY=$(curl -s -b cookies.txt -X POST http://localhost:8080/api/v1/api-keys \
  -H "Content-Type: application/json" \
  -d '{
    "name": "orders-service",
    "scopes": ["tasks:write", "queues:read", "schedules:write"]
  }' | jq -r .secretKey)

echo "Service API Key: $VMQ_API_KEY"
```

---

## 4. Enqueue Your First HTTP Push Task

Use the scoped API key to enqueue an idempotent task with a 5-second delay:

```bash
curl -s -X POST http://localhost:8080/api/v1/queues/orders-push/tasks \
  -H "Authorization: Bearer $VMQ_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "order-9021-receipt",
    "delaySeconds": 5,
    "priority": 10,
    "httpRequest": {
      "method": "POST",
      "url": "http://localhost:8080/api/v1/mock-worker?status=200&delayMs=80",
      "body": "{\"orderId\":\"ORD-9021\",\"total\":149.90}"
    }
  }' | jq
```

Sending the same `name` (`order-9021-receipt`) a second time within the Tombstone TTL window returns **`409 Conflict`**, preventing duplicate processing.

---

## 5. Create a Recurring Cron Schedule

Schedule a recurring HTTP push job on the same `orders-push` queue:

```bash
curl -s -X POST http://localhost:8080/api/v1/schedules \
  -H "Authorization: Bearer $VMQ_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "every-5m-health-ping",
    "queueName": "orders-push",
    "cronExpression": "*/5 * * * *",
    "timezone": "UTC",
    "httpRequest": {
      "method": "POST",
      "url": "http://localhost:8080/api/v1/mock-worker?status=200",
      "body": "{\"job\":\"health-ping\"}"
    }
  }' | jq
```

Trigger it immediately without waiting for the next 5-minute mark:

```bash
curl -s -X POST http://localhost:8080/api/v1/schedules/every-5m-health-ping:trigger \
  -H "Authorization: Bearer $VMQ_API_KEY" | jq
```

---

## Next Steps

- Explore the embedded UI in the [Control Plane Guide](dashboard-guide.md)
- Learn about Superadmin sessions and scoped API keys in [Authentication & API Keys](authentication.md)
- Prepare for production with [Production & Litestream R2](production-guide.md) or [Deploy with Konvey](konvey-deployment.md)
