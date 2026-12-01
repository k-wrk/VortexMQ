# ADR-005: Zero-Trust Security (`HMAC-SHA256`) & Distributed Observability (`W3C traceparent`, Prometheus & SSE)

- **Status:** Accepted and Implemented
- **Context:** Cryptographic authentication of outbound HTTP Push dispatches and end-to-end traceability across asynchronous executions.

---

## 1. Context and Problem

1. **Receiver-Side Worker Security:** In a Push architecture, workers expose HTTP endpoints (e.g., `POST /webhooks/process-payment`). If any client on the network can send a `POST` directly to that URL impersonating VortexMQ, system integrity is compromised. Even with a static shared token, an intercepted payload would remain vulnerable to *replay attacks*.
2. **Broken Distributed Tracing Context:** In synchronous calls, tools like OpenTelemetry and Jaeger propagate the `traceparent` header directly. When a task is persisted in a database to run 30 minutes later (or retries 3 times over an hour), the original trace context is usually lost, making it difficult to correlate the originating client request with worker error logs half an hour later.

---

## 2. Architectural Decision

### 2.1. Cryptographic HMAC-SHA256 Signing with Anti-Replay Timestamp

In [`HmacSigner.kt`](../src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt), we implemented the industry-standard webhook signing scheme (similar to Stripe and GitHub):
- Each queue can configure an `hmacSecret` under `pushAuthConfig`.
- At the exact dispatch timestamp (`startedAtMs`), [`KtorHttpTaskExecutor`](../src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt) constructs the canonical string:
  $$\text{canonicalPayload} = \text{timestampMs} \mathbin{\Vert} \text{"."} \mathbin{\Vert} \text{taskId} \mathbin{\Vert} \text{"."} \mathbin{\Vert} \text{body}$$
- It computes the hex-encoded `HMAC-SHA256` digest and injects:
  ```http
  X-VortexMQ-Signature: t=1795362120389,v1=8f4e2a9c...
  ```
- On the receiving worker (demonstrated in [`MockWorkerRoutes.kt`](../src/main/kotlin/com/vortexmq/api/routes/MockWorkerRoutes.kt)), `HmacSigner.verifySignatureHeader`:
  1. Verifies `|nowMs - t| <= maxSkewMs` (5 minutes), blocking *Replay Attacks*.
  2. Recomputes the expected HMAC and compares it to `v1` via `MessageDigest.isEqual` (**constant-time comparison**, immune to *Timing Attacks*).

### 2.2. Asynchronous W3C Trace Context Propagation (`traceparent`)

In [`TraceContext.kt`](../src/main/kotlin/com/vortexmq/domain/policy/TraceContext.kt), we implemented full support for the **W3C Trace Context** specification (`00-{32-hex-trace-id}-{16-hex-span-id}-{2-hex-flags}`):

```mermaid
sequenceDiagram
    participant P as Producer Service
    participant V as VortexMQ (Ingestion & DB)
    participant E as TaskSchedulerEngine
    participant W as HTTP Worker

    P->>V: POST /queues/payments/tasks<br/>traceparent: 00-4bf92f...4736-00f067aa0ba902b7-01
    Note over V: Persists traceparent in `tasks` table
    V-->>P: 201 Created (traceparent: 00-4bf92f...4736-00f067aa0ba902b7-01)

    Note over E: 15 seconds later (Attempt #1)
    E->>W: POST /worker<br/>traceparent: 00-4bf92f...4736-a1b2c3d4e5f60001-01<br/>X-VortexMQ-Trace-Id: 4bf92f...4736
    W-->>E: 503 Service Unavailable

    Note over E: After Backoff (Attempt #2)
    E->>W: POST /worker<br/>traceparent: 00-4bf92f...4736-9988776655443322-01<br/>X-VortexMQ-Trace-Id: 4bf92f...4736
    W-->>E: 200 OK
```

- Every attempt of a task shares the **same 32-character `trace-id`** from original ingestion, while each attempt receives its own **16-character child `span-id`**, also recorded in `task_attempts`.

### 2.3. Prometheus Metrics (`/metrics`) & Server-Sent Events (`/api/v1/events/stream`)

- [`VortexMetricsRegistry`](../src/main/kotlin/com/vortexmq/engine/VortexMetricsAndEvents.kt): Maintains atomic counters (`AtomicLong`) for ingestion, *Tombstone* collisions, *Circuit Breaker* trips, dispatch outcomes, and latency sum/count, exposed in standard Prometheus format at `GET /metrics`.
- [`VortexEventHub`](../src/main/kotlin/com/vortexmq/engine/VortexMetricsAndEvents.kt): Uses a `MutableSharedFlow` to stream real-time events over **Server-Sent Events (SSE)** to the Web Control Plane without the complexity of bidirectional WebSockets.
