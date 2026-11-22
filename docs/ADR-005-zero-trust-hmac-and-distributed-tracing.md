# ADR-005: Segurança Zero-Trust (`HMAC-SHA256`) e Observabilidade Distribuída (`W3C traceparent`, Prometheus e SSE)

- **Status:** Aceito e Implementado
- **Contexto:** Autenticação criptográfica dos disparos HTTP Push e rastreabilidade ponta a ponta em execuções assíncronas.

---

## 1. Contexto e Problema

1. **Segurança no Worker Receptor:** Em uma arquitetura Push, os workers expõem rotas HTTP (ex: `POST /webhooks/process-payment`). Se qualquer cliente na rede puder enviar um `POST` diretamente para essa URL fingindo ser o VortexMQ, a segurança do sistema é comprometida. Além disso, mesmo com um token fixo, se um payload for interceptado, ele poderia sofrer *replay attack*.
2. **Quebra de Contexto no Distributed Tracing:** Em chamadas síncronas, ferramentas como OpenTelemetry/Jaeger propagam o header `traceparent`. Porém, quando uma task é gravada em banco para rodar daqui a 30 minutos (ou sofre 3 retentativas ao longo de uma hora), o trace original normalmente se perde, tornando difícil correlacionar a requisição do cliente que gerou a task com os logs de erro do worker 30 minutos depois.

---

## 2. Decisão Arquitetural

### 2.1. Assinatura Criptográfica HMAC-SHA256 com Timestamp Anti-Replay

Implementamos em [`HmacSigner.kt`](../src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt) o padrão de assinatura criptográfica de webhooks (similar ao utilizado por Stripe e GitHub):
- Cada fila pode configurar um `hmacSecret` em `pushAuthConfig`.
- No momento exato de cada tentativa de disparo (`startedAtMs`), o [`KtorHttpTaskExecutor`](../src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt) constrói a string canônica:
  $$\text{canonicalPayload} = \text{timestampMs} \mathbin{\Vert} \text{"."} \mathbin{\Vert} \text{taskId} \mathbin{\Vert} \text{"."} \mathbin{\Vert} \text{body}$$
- Calcula o `HMAC-SHA256` em hexadecimal e injeta o header:
  ```http
  X-VortexMQ-Signature: t=1795362120389,v1=8f4e2a9c...
  ```
- No receptor (exemplificado pelo [`MockWorkerRoutes.kt`](../src/main/kotlin/com/vortexmq/api/routes/MockWorkerRoutes.kt)), o método `HmacSigner.verifySignatureHeader`:
  1. Verifica se `|nowMs - t| <= maxSkewMs` (5 minutos), bloqueando ataques de *Replay*.
  2. Recalcula o HMAC esperado e compara com `v1` usando `MessageDigest.isEqual` (**comparação em tempo constante**, imune a *Timing Attacks*).

### 2.2. Propagação Assíncrona de W3C Trace Context (`traceparent`)

Implementamos em [`TraceContext.kt`](../src/main/kotlin/com/vortexmq/domain/policy/TraceContext.kt) o suporte completo à especificação **W3C Trace Context** (`00-{32-hex-trace-id}-{16-hex-span-id}-{2-hex-flags}`):

```mermaid
sequenceDiagram
    participant P as Serviço Produtor
    participant V as VortexMQ (Ingestão & DB)
    participant E as TaskSchedulerEngine
    participant W as Worker HTTP

    P->>V: POST /queues/payments/tasks<br/>traceparent: 00-4bf92f...4736-00f067aa0ba902b7-01
    Note over V: Persiste traceparent na tabela `tasks`
    V-->>P: 201 Created (traceparent: 00-4bf92f...4736-00f067aa0ba902b7-01)

    Note over E: 15 segundos depois (Tentativa #1)
    E->>W: POST /worker<br/>traceparent: 00-4bf92f...4736-a1b2c3d4e5f60001-01<br/>X-VortexMQ-Trace-Id: 4bf92f...4736
    W-->>E: 503 Service Unavailable

    Note over E: Após Backoff (Tentativa #2)
    E->>W: POST /worker<br/>traceparent: 00-4bf92f...4736-9988776655443322-01<br/>X-VortexMQ-Trace-Id: 4bf92f...4736
    W-->>E: 200 OK
```

- Todas as tentativas de uma mesma task compartilham o **mesmo `trace-id` de 32 caracteres** da ingestão original, mas cada tentativa recebe seu próprio **`span-id` filho de 16 caracteres**, gravado também na tabela `task_attempts`.

### 2.3. Métricas Prometheus (`/metrics`) e Server-Sent Events (`/api/v1/events/stream`)

- [`VortexMetricsRegistry`](../src/main/kotlin/com/vortexmq/engine/VortexMetricsAndEvents.kt): Mantém contadores atômicos (`AtomicLong`) de ingestão, colisões de *Tombstone*, aberturas de *Circuit Breaker*, desfechos de disparo e soma/contagem de latência, expondo o formato oficial do Prometheus em `GET /metrics`.
- [`VortexEventHub`](../src/main/kotlin/com/vortexmq/engine/VortexMetricsAndEvents.kt): Usa um `MutableSharedFlow` para transmitir eventos em tempo real via **Server-Sent Events (SSE)** para o Dashboard Web sem necessidade de WebSockets bidirecionais complexos.
