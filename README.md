# VortexMQ — Orquestrador de Filas HTTP Push (Clone do GCP Cloud Tasks em Kotlin/Ktor)

O **VortexMQ** é um motor de filas distribuídas orientado a **HTTP Push**, inspirado no **Google Cloud Tasks**, construído em **Kotlin 1.9**, **Ktor 2.3**, **Coroutines** e **SQLite (JetBrains Exposed + HikariCP em modo WAL)**.

Além de funcionar como um serviço real e emulador local do Cloud Tasks, o projeto foi desenhado como um **estudo de referência de Arquitetura de Software e Sistemas Distribuídos**.

---

## Pilares Arquiteturais Implementados

1. **Arquitetura Hexagonal (Ports & Adapters):**
   - **Domínio Puro (`com.vortexmq.domain`)**: Modelos de estado (`Queue`, `Task`, `TaskAttempt`) e políticas matemáticas (`BackoffCalculator`, `RetryPolicyEvaluator`) 100% livres de dependências de framework, banco ou rede.
   - **Portas de Saída (`com.vortexmq.port`)**: Contratos transacionais [`QueueRepository`](src/main/kotlin/com/vortexmq/port/QueueRepository.kt) e [`TaskRepository`](src/main/kotlin/com/vortexmq/port/TaskRepository.kt).
   - **Motor de Execução Concorrente (`com.vortexmq.engine`)**: [`TokenBucket`](src/main/kotlin/com/vortexmq/engine/TokenBucket.kt), [`TaskSchedulerEngine`](src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt) e [`KtorHttpTaskExecutor`](src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt).
   - **Infraestrutura & Transporte (`com.vortexmq.infrastructure`, `com.vortexmq.api`)**: Tabelas JetBrains Exposed em SQLite WAL, endpoints REST Ktor e **Control Plane / Laboratório Arquitetural Web UI**.

2. **Controle de Fluxo Pela Lei de Little ($L = \lambda \times W$):**
   - **Taxa de Disparo ($\lambda$ — `maxDispatchesPerSecond`)**: Implementada via **Token Bucket Contínuo (Lazy Evaluation)** em [`TokenBucket.kt`](src/main/kotlin/com/vortexmq/engine/TokenBucket.kt). Não usa *threads* de recarga; calcula os tokens acumulados sob demanda e informa o `waitMs` exato quando esgotado.
   - **Concorrência em Voo ($L$ — `maxConcurrentDispatches`)**: Semáforo reativo por fila (`inFlightCount`). Se o worker de destino ficar lento ($W$ subir), o limite de concorrência aplica **Backpressure automático** sem derrubar o worker.

3. **Garantia *At-Least-Once*, Deduplicação por *Tombstones* e Idempotência:**
   - Na ingestão (`POST /api/v1/queues/{name}/tasks`), se um `name` determinístico for informado (ex: `"payment-order-123"`), o VortexMQ grava atomicamente uma **Tombstone** na tabela `task_tombstones` com TTL configurável (`tombstoneTtlMs`).
   - Qualquer tentativa de recriar o mesmo `name` dentro da janela — mesmo que a task já tenha terminado ou sido cancelada — retorna **`409 Conflict` (`TASK_ALREADY_EXISTS_TOMBSTONE`)**.
   - Nos disparos HTTP, o executor injeta automaticamente:
     - `X-VortexMQ-QueueName`
     - `X-VortexMQ-TaskName`
     - `X-VortexMQ-TaskId`
     - `X-VortexMQ-TaskRetryCount` (`0` na 1ª tentativa, `1` no 1º retry, etc.)
     - `X-VortexMQ-TaskExecutionCount` (total acumulado, incluindo replays de DLQ)
     - `X-VortexMQ-TaskETA`

4. **Exponential Backoff de Duas Fases (`maxDoublings`) + Comportamento Estrito do Cloud Tasks:**
   - Qualquer status HTTP fora de `200..299` (incluindo `4xx` e `5xx`) ou timeout/erro de rede entra no fluxo de retry até atingir `maxAttempts` ou `maxRetryDurationMs`.
   - **Fase 1 (Exponencial — `retryIndex <= maxDoublings`)**: $\text{delay} = \min(\text{maxBackoff}, \text{minBackoff} \times 2^{\text{retryIndex}})$.
   - **Fase 2 (Linear — `retryIndex > maxDoublings`)**: $\text{step} = \text{minBackoff} \times 2^{\text{maxDoublings}}$, crescendo linearmente a cada nova tentativa até `maxBackoff`.

5. **Tolerância a Falhas no Disparo (*Lease / Visibility Timeout* & *Lease Reaper*):**
   - Ao assumir uma task (`SCHEDULED` → `DISPATCHING`), o banco grava `lease_expires_at_ms = now + dispatchDeadlineMs + 5000ms`.
   - Caso o processo caia no meio de uma chamada HTTP, o **Lease Reaper** do [`TaskSchedulerEngine`](src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt) detecta o lease expirado, registra a tentativa como `LEASE_EXPIRED` e devolve a task para a política de retry/DLQ.

6. **Dead Letter Queue (DLQ) com Webhook + Replay Individual ou em Lote:**
   - Quando uma task esgota `maxAttempts` ou `maxRetryDurationMs`, seu estado muda para `DEAD_LETTER` e o VortexMQ notifica opcionalmente o `deadLetterConfig.webhookUrl`.
   - As tasks na DLQ podem ser inspecionadas e reprocessadas individualmente (`POST /api/v1/queues/{q}/tasks/{t}:replay`) ou em lote (`POST /api/v1/queues/{q}:replay-dlq`).

---

## Como Executar

### 1. Rodar os Testes Automatizados (Unitários + Integração)
```bash
./gradlew test
```

### 2. Iniciar o Servidor Ktor + Dashboard Web
```bash
./gradlew run
```
O servidor iniciará por padrão em `http://localhost:8080`:
- **Dashboard & Laboratório Arquitetural:** `http://localhost:8080/`
- **Health Check:** `http://localhost:8080/api/v1/health`

---

## Exemplos de Uso da API REST

### Criar uma Fila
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
      "maxDoublings": 2
    },
    "deadLetterConfig": {
      "webhookUrl": "http://localhost:8080/api/v1/mock-dlq-webhook"
    },
    "tombstoneTtlMs": 3600000
  }'
```

### Agendar uma Task (Com Simulação de 2 Falhas + Auto-Recuperação na 3ª Tentativa)
```bash
curl -X POST http://localhost:8080/api/v1/queues/orders-dispatch/tasks \
  -H "Content-Type: application/json" \
  -d '{
    "name": "order-9001",
    "httpRequest": {
      "method": "POST",
      "url": "http://localhost:8080/api/v1/mock-worker?failTimes=2&delayMs=150",
      "body": "{\"orderId\": 9001, \"total\": 199.90}"
    }
  }'
```

### Inspecionar uma Task e Seu Histórico de Tentativas (`TaskAttempt`)
```bash
curl http://localhost:8080/api/v1/queues/orders-dispatch/tasks/order-9001
```

### Operações de Controle da Fila e DLQ
```bash
# Pausar disparos da fila (continua aceitando novas tasks)
curl -X POST http://localhost:8080/api/v1/queues/orders-dispatch:pause

# Retomar disparos da fila
curl -X POST http://localhost:8080/api/v1/queues/orders-dispatch:resume

# Forçar execução imediata de uma task agendada para o futuro
curl -X POST http://localhost:8080/api/v1/queues/orders-dispatch/tasks/order-9001:run

# Reprocessar uma task da Dead Letter Queue (DLQ)
curl -X POST http://localhost:8080/api/v1/queues/orders-dispatch/tasks/order-9001:replay

# Reprocessar em lote todas as tasks da DLQ da fila
curl -X POST http://localhost:8080/api/v1/queues/orders-dispatch:replay-dlq
```