# Multi-Screen Dashboard & Chaos Studio

The **VortexMQ Control Plane** is served directly by Ktor at `http://localhost:8080/` with no separate Node/npm build step required. The interface uses a **Soft-Light / Frosted Mint** design with a **Light / Dark** theme switcher in the bottom-left corner and a floating vertical navigation rail (`#/overview` through `#/observability`).

When API key authentication is enabled (`VORTEXMQ_API_KEYS`), the dashboard automatically prompts for an API key and stores it in browser session storage for authenticated REST and SSE calls.

---

## Screen 1 — Overview & Global Health (`#/overview`)

Brings together executive instance telemetry in a clean layout:
- **3 Hero KPIs:** Total ingested tasks, Token Bucket rate ($\lambda$), and average worker latency ($W$) alongside in-flight concurrency ($L$).
- **Insight Deck:** Contextual *frosted glass* card that automatically highlights open Circuit Breaker alerts or tasks awaiting Replay in the DLQ.
- **Visual Bento Grid:** Stacked capsule bars (*2xx OK*, *Scheduled*, *DLQ*), segmented *Delivery Success Rate* arc, **6-Dimension Hexagonal Radar**, horizontal risk bars (*Circuit Breaker* and *Tombstones 409*), and a latency equalizer for recent dispatches.

![VortexMQ Overview](assets/screenshots/vortexmq_screen_overview.png)

---

## Screen 2 — Queues Catalog & Backoff Simulator (`#/queues`)

Displays all queues as individual cards with live **Token Bucket** and **Concurrency Semaphore** gauges, quick actions to *Pause/Resume*, *Configure*, and *Reset Circuit Breaker*, plus an interactive **2-Phase Backoff Calculator (`maxDoublings`)** to visually simulate the transition between Exponential and Linear phases and apply settings directly to the active queue.

![VortexMQ Queues & Backoff Simulator](assets/screenshots/vortexmq_screen_queues.png)

---

## Screen 3 — Tasks Explorer & W3C Waterfall (`#/tasks`)

Operational table with instant search by task name, URL, or `traceparent`, state filters (`SCHEDULED`, `DISPATCHING`, `SUCCEEDED`, `CANCELED`), priority badges (`CRITICAL`, `HIGH`, `NORMAL`, `LOW`), immediate `:run` action to bypass future scheduling, and a **W3C Waterfall** modal to inspect every attempt and its *Child Span*.

![VortexMQ Tasks Explorer](assets/screenshots/vortexmq_screen_tasks.png)

---

## Screen 4 — DLQ Recovery Center & Tombstones (`#/dlq`)

Dedicated workspace for incident recovery and deduplication auditing:
- **Left (Dead Letter Queue Center):** Lists all `DEAD_LETTER` tasks with their final failure reason and controls for **Single Replay (`:replay`)** or **Batch Replay (`:replay-dlq`)**.
- **Right (Active Tombstones):** Displays all reserved keys blocking duplicate creation (`HTTP 409 Conflict`) along with creation timestamp and TTL expiration.

![VortexMQ DLQ & Tombstones](assets/screenshots/vortexmq_screen_dlq.png)

---

## Screen 5 — Chaos & Load Lab + SSE Console (`#/chaos`)

Hands-on laboratory (available in `dev` / `VORTEXMQ_DEMO_MODE=true`) featuring **8 one-click architectural scenarios** side by side with a live **Server-Sent Events (SSE) Console**:

1. **Zero-Trust Push (200 OK):** Dispatches an `HMAC-SHA256`-signed task and propagates W3C `traceparent`.
2. **Backoff Auto-Heal (`2x 503`):** Fails twice with HTTP 503, triggering Exponential Backoff, then succeeds on the 3rd attempt.
3. **Retry-After: 4s (`HTTP 429`):** Worker responds `429 Too Many Requests` with `Retry-After: 4` (cooperative backpressure).
4. **Priority Batch (6 Tasks):** Submits 4 slow `LOW (-10)` tasks and 2 `CRITICAL (20)` tasks that jump ahead of the backlog.
5. **Trip Circuit Breaker (`CB → OPEN`):** Sends a burst of 6 HTTP 503 failures to open the breaker and protect remaining tasks.
6. **Tombstone Collision (`409 Conflict`):** Submits the same deterministic task ID twice in a row.
7. **Exhaust → DLQ:** Fails every attempt with HTTP 500 until the task moves to `DEAD_LETTER` and fires the DLQ webhook.
8. **Delayed (+20s):** Schedules a task 20 seconds into the future to test early dispatch with `:run`.

![VortexMQ Chaos Lab & SSE Console](assets/screenshots/vortexmq_screen_chaos.png)

---

## Screen 6 — W3C Tracing & Prometheus (`#/observability`)

Combines the live delivery log captured by the **Mock Worker** (showing `HMAC VERIFIED ✓` cryptographic validation, priority, and `X-VortexMQ-*` / `traceparent` headers) alongside a real-time viewer of the native **`GET /metrics`** Prometheus endpoint.

![VortexMQ W3C Tracing & Prometheus](assets/screenshots/vortexmq_screen_observability.png)
