# Referência da API REST, Headers & SSE

Todas as rotas operacionais do VortexMQ ficam sob o prefixo `/api/v1`, enquanto a exposição de métricas no formato oficial do Prometheus fica em `/metrics`.

---

## 1. Filas (`Queues`)

| Método | Endpoint | Descrição |
|---|---|---|
| `GET` | `/api/v1/queues` | Lista todas as filas com estatísticas em tempo real (`inFlightCount`, `availableTokens`, `circuitBreaker`) e curva de backoff |
| `POST` | `/api/v1/queues` | Cria uma nova fila com políticas de Rate Limit, Retry, Circuit Breaker, HMAC e DLQ |
| `GET` | `/api/v1/queues/{name}` | Detalhes completos e métricas de uma fila |
| `PATCH` | `/api/v1/queues/{name}` | Atualiza limites, backoff, Circuit Breaker ou `hmacSecret` em tempo real sem reiniciar |
| `POST` | `/api/v1/queues/{name}:pause` *(ou `/pause`)* | Pausa novos disparos (continua aceitando novas tasks na ingestão) |
| `POST` | `/api/v1/queues/{name}:resume` *(ou `/resume`)* | Retoma os disparos imediatamente e acorda o Scheduler |
| `POST` | `/api/v1/queues/{name}:purge` *(ou `/purge`)* | Cancela todas as tasks em estado `SCHEDULED` da fila |
| `POST` | `/api/v1/queues/{name}:replay-dlq` *(ou `/replay-dlq`)* | Reenfileira em lote todas as tasks em `DEAD_LETTER` da fila |
| `POST` | `/api/v1/queues/{name}:reset-circuit` *(ou `/reset-circuit`)* | Reseta manualmente o Circuit Breaker da fila para `CLOSED` |
| `GET` | `/api/v1/queues/{name}/tombstones` | Lista as *Tombstones* ativas bloqueando recriação duplicada (`HTTP 409`) |
| `DELETE` | `/api/v1/queues/{name}` | Remove a fila e seus registros associados |

### Exemplo: Criar uma Fila Completa

=== "cURL"

    ```bash
    curl -X POST http://localhost:8080/api/v1/queues \
      -H "Content-Type: application/json" \
      -d '{
        "name": "orders-dispatch",
        "rateLimits": {
          "maxDispatchesPerSecond": 10.0,
          "maxBurstSize": 5,
          "maxConcurrentDispatches": 3
        },
        "retryConfig": {
          "maxAttempts": 4,
          "minBackoffMs": 1000,
          "maxBackoffMs": 16000,
          "maxDoublings": 2,
          "nonRetryableStatusCodes": [400, 422],
          "respectRetryAfterHeader": true
        },
        "circuitBreakerConfig": {
          "enabled": true,
          "failureThreshold": 5,
          "openDurationMs": 15000
        },
        "pushAuthConfig": {
          "hmacSecret": "vortex-hmac-secret-orders-2026"
        },
        "deadLetterConfig": {
          "webhookUrl": "http://localhost:8080/api/v1/mock-dlq-webhook"
        },
        "tombstoneTtlMs": 3600000
      }'
    ```

=== "Resposta (201 Created)"

    ```json
    {
      "queue": {
        "name": "orders-dispatch",
        "state": "RUNNING",
        "rateLimits": {
          "maxDispatchesPerSecond": 10.0,
          "maxBurstSize": 5,
          "maxConcurrentDispatches": 3
        }
      },
      "stats": {
        "scheduledCount": 0,
        "inFlightCount": 0,
        "availableTokens": 5.0,
        "circuitBreaker": {
          "state": "CLOSED",
          "consecutiveFailures": 0,
          "failureThreshold": 5
        }
      }
    }
    ```

---

## 2. Tasks, Prioridades & Batch Ingestion

| Método | Endpoint | Descrição |
|---|---|---|
| `POST` | `/api/v1/queues/{q}/tasks` | Agenda uma nova task (verifica *Tombstone* e captura/gera `traceparent` W3C) |
| `POST` | `/api/v1/queues/{q}/tasks/batch` | Ingestão em lote de até 200 tasks em uma única chamada |
| `GET` | `/api/v1/queues/{q}/tasks?state=...` | Lista tasks ordenadas por `priority DESC, scheduleTimeMs ASC` |
| `GET` | `/api/v1/queues/{q}/tasks/{taskName}` | Retorna metadados da task + histórico completo de `attempts` (Waterfall) |
| `POST` | `/api/v1/queues/{q}/tasks/{taskName}:run` *(ou `/run`)* | Força o disparo imediato de uma task agendada para o futuro |
| `POST` | `/api/v1/queues/{q}/tasks/{taskName}:replay` *(ou `/replay`)* | Reprocessa uma task em `DEAD_LETTER` ou `CANCELED` |
| `DELETE` | `/api/v1/queues/{q}/tasks/{taskName}` | Cancela a task preservando a *Tombstone* de deduplicação |

### Exemplo: Criar Task com Prioridade `CRITICAL` e W3C `traceparent`

```bash
curl -X POST http://localhost:8080/api/v1/queues/payments-push/tasks \
  -H "Content-Type: application/json" \
  -H "traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01" \
  -d '{
    "name": "order-9021-capture",
    "priority": 20,
    "delaySeconds": 0,
    "dispatchDeadlineMs": 15000,
    "httpRequest": {
      "method": "POST",
      "url": "http://localhost:8080/api/v1/mock-worker?status=200&delayMs=80",
      "body": "{\"orderId\": 9021, \"amount\": 249.90}"
    }
  }'
```

!!! warning "Deduplicação por Tombstone (`HTTP 409 Conflict`)"
    Se você enviar novamente uma task com o mesmo `name` (`order-9021-capture`) dentro da janela `tombstoneTtlMs` da fila, a API retornará **`409 Conflict`** com código `TASK_ALREADY_EXISTS_TOMBSTONE` — mesmo que a task original já tenha sido concluída ou cancelada.

### Exemplo: Batch Ingestion com Prioridades Mistas

```bash
curl -X POST http://localhost:8080/api/v1/queues/payments-push/tasks/batch \
  -H "Content-Type: application/json" \
  -d '{
    "tasks": [
      {
        "name": "batch-report-low-1",
        "priority": -10,
        "httpRequest": { "method": "POST", "url": "http://localhost:8080/api/v1/mock-worker?delayMs=500" }
      },
      {
        "name": "otp-critical-1",
        "priority": 20,
        "httpRequest": { "method": "POST", "url": "http://localhost:8080/api/v1/mock-worker?delayMs=50" }
      }
    ]
  }'
```

---

## 3. Headers Injetados nos Disparos HTTP Push

Toda requisição enviada pelo `KtorHttpTaskExecutor` ao worker de destino inclui automaticamente:

| Header | Exemplo | Finalidade |
|---|---|---|
| `X-VortexMQ-QueueName` | `payments-push` | Nome da fila de origem |
| `X-VortexMQ-TaskName` | `order-9021-capture` | Nome/ID da task dentro da fila |
| `X-VortexMQ-TaskId` | `payments-push:order-9021-capture` | Chave global única (idempotência no worker) |
| `X-VortexMQ-TaskPriority` | `20` | Peso de prioridade da task |
| `X-VortexMQ-TaskRetryCount` | `0`, `1`, `2`... | Quantidade de retentativas no ciclo atual (`0` = 1ª tentativa) |
| `X-VortexMQ-TaskExecutionCount` | `1`, `2`, `3`... | Total acumulado de execuções (incluindo replays da DLQ) |
| `X-VortexMQ-TaskETA` | `1795365821690` | Epoch millis agendado da tentativa |
| `traceparent` | `00-4bf92f...4736-6fae9eab02c6d624-01` | *Child Span* W3C Trace Context exclusivo da tentativa |
| `X-VortexMQ-Trace-Id` | `4bf92f3577b34da6a3ce929d0e0e4736` | Trace ID de 32 chars compartilhado desde a ingestão |
| `X-VortexMQ-Signature` | `t=1795365834284,v1=28726cf...` | Assinatura `HMAC-SHA256` sobre `{t}.{taskId}.{body}` (quando `hmacSecret` configurado) |

---

## 4. Observabilidade, SSE & Mock Worker

| Método | Endpoint | Descrição |
|---|---|---|
| `GET` | `/api/v1/health` | Status da instância e módulos ativos do motor |
| `GET` | `/metrics` | Métricas nativas no formato **Prometheus Text Exposition (`0.0.4`)** |
| `GET` | `/api/v1/metrics` | Snapshot JSON das métricas globais |
| `GET` | `/api/v1/events/stream` | **Server-Sent Events (SSE)** transmitindo eventos em tempo real (`TASK_INGESTED`, `TASK_SUCCEEDED`, `TASK_RETRY`, `TASK_DLQ`, `CIRCUIT_STATE_CHANGED`, `TOMBSTONE_REJECTED`) |
| `POST` | `/api/v1/mock-worker` | Simulador de worker com suporte a `?status=`, `?delayMs=`, `?failTimes=`, `?retryAfterSeconds=` e validação `HMAC-SHA256` |
| `POST` | `/api/v1/mock-dlq-webhook` | Receptor embutido de notificações de Dead Letter Queue |
