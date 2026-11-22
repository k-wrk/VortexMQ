# VortexMQ — Guia de Arquitetura e Registro de Decisões Arquiteturais (ADRs)

Este diretório documenta em profundidade a arquitetura e as decisões de engenharia tomadas na construção do **VortexMQ** (replicação da arquitetura do **Google Cloud Tasks** em **Kotlin / Ktor / Coroutines / SQLite WAL**).

O objetivo desta documentação é servir como material de estudo e referência prática sobre **Arquitetura de Software**, **Concorrência Assíncrona** e **Sistemas Distribuídos**.

---

## Índice de Architectural Decision Records (ADRs)

1. [**ADR-001: Arquitetura Hexagonal (Ports & Adapters), Orquestração Push vs. Pull e Lei de Little**](./ADR-001-hexagonal-and-push-orchestration.md)
   - Por que filas *Push* invertem a responsabilidade de *flow control*.
   - Aplicação prática da **Lei de Little** ($L = \lambda \times W$) combinando **Token Bucket** ($\lambda$) e **Semáforo de Concorrência** ($L$).
   - Divisão de responsabilidades em camadas Hexagonais puras em Kotlin.
2. [**ADR-002: Garantias de Entrega (At-Least-Once), Padrão Tombstone e Lease Reaper**](./ADR-002-at-least-once-tombstones-and-leases.md)
   - Por que *Exactly-Once* é impossível em chamadas HTTP arbitrárias (Problema dos Dois Generais).
   - Como garantir **Idempotência de Ponta a Ponta**: *Tombstones* na ingestão (`HTTP 409 Conflict`) + Headers determinísticos (`X-VortexMQ-TaskId`, `X-VortexMQ-TaskRetryCount`) na saída.
   - Recuperação de falhas catastróficas (`kill -9`) no meio de uma requisição HTTP usando **Visibility Timeout / Lease Reaper**.
3. [**ADR-003: Resiliência em Duas Camadas — Exponential Backoff (`maxDoublings`), Circuit Breaker e DLQ**](./ADR-003-resilience-backoff-and-circuit-breaker.md)
   - A matemática do **Backoff de Duas Fases** do GCP Cloud Tasks (Fase Exponencial até `maxDoublings`, seguida de Fase Linear até `maxBackoff`) e o papel do *Jitter* contra *Thundering Herd*.
   - Por que o Backoff sozinho não basta durante uma queda total do destino, e como o **Circuit Breaker por Fila** (`CLOSED` → `OPEN` → `HALF_OPEN` com tarefa única de sonda) protege as demais tasks na fila.
   - Estratégia de **Dead Letter Queue (DLQ)** com retenção para inspeção, Webhook de falha e *Replay* (`:replay` / `:replay-dlq`).
4. [**ADR-004: Motor Reativo Híbrido (Event-Driven + Next-Wakeup Timer) e Persistência SQLite WAL**](./ADR-004-reactive-scheduler-and-sqlite-wal.md)
   - Por que o *Polling* fixo tradicional em banco de dados introduz latência e desperdício de recursos.
   - Como combinar `Channel.CONFLATED` + `withTimeoutOrNull(nextWakeUpMs)` em Kotlin Coroutines para obter **latência sub-milissegundo** com **zero CPU ociosa**.
   - Modelagem de concorrência e índices compostos em SQLite `WAL` (*Write-Ahead Logging*).
5. [**ADR-005: Segurança Zero-Trust (`HMAC-SHA256`) e Observabilidade Distribuída (`W3C traceparent`, Prometheus e SSE)**](./ADR-005-zero-trust-hmac-and-distributed-tracing.md)
   - Assinatura criptográfica de payloads Push (`X-VortexMQ-Signature: t=...,v1=...`) com comparação em tempo constante e janela anti-replay.
   - Como propagar contexto de **Distributed Tracing (W3C `traceparent`)** através de fronteiras assíncronas temporais (geração de *Child Spans* por tentativa).
   - Telemetria via Prometheus (`/metrics`) e streaming reativo via **Server-Sent Events (SSE)**.
6. [**ADR-006: Backpressure Cooperativo (`Retry-After`), Escalonamento por Prioridade e Graceful In-Flight Draining**](./ADR-006-cooperative-backpressure-priority-and-graceful-drain.md)
   - Honrar o header oficial HTTP `Retry-After` em respostas `429`/`503` e *Fail-Fast* opcional via `nonRetryableStatusCodes`.
   - Prevenção de *Head-of-Line Blocking* ordenando tasks vencidas por `priority DESC, schedule_time_ms ASC`.
   - Desligamento gracioso (`stop(drainTimeoutMs)`) aguardando requisições HTTP em voo concluírem antes de fechar o banco.

---

## Visão Sistêmica Completa

```mermaid
flowchart TB
    subgraph Producer["1. Ingestão (Produtor)"]
        Client["Cliente HTTP / Microsserviço"]
    end

    subgraph KtorAPI["2. Camada de Transporte (Ktor REST & SSE)"]
        IngestRoute["POST /api/v1/queues/:q/tasks\n(Captura/Gera W3C traceparent)"]
        ControlRoute["Controles de Fila & DLQ\n(:pause, :resume, :purge, :replay)"]
        ObsRoute["Observabilidade\n(GET /metrics & SSE /events/stream)"]
    end

    subgraph Persistence["3. Persistência Transacional (SQLite WAL + Exposed)"]
        Tombstones[("task_tombstones\n(Barreira HTTP 409)")]
        TasksDB[("tasks\n(Estado + Lease + Schedule)")]
        AttemptsDB[("task_attempts\n(Auditoria Imutável)")]
    end

    subgraph Engine["4. Motor Concorrente (TaskSchedulerEngine - Coroutines)"]
        WakeChannel["Wake-Up Signal\n(Channel.CONFLATED)"]
        Reaper["Lease Reaper\n(Recupera DISPATCHING expirados)"]
        CB["QueueCircuitBreaker\n(CLOSED / OPEN / HALF_OPEN)"]
        TB["TokenBucket Contínuo\n(Taxa λ: maxDispatchesPerSecond)"]
        Sem["Semáforo Atômico inFlight\n(Concorrência L: maxConcurrentDispatches)"]
        Backoff["RetryPolicyEvaluator &\nBackoffCalculator (maxDoublings)"]
    end

    subgraph Outbound["5. Disparo HTTP Push (KtorHttpTaskExecutor)"]
        Signer["HmacSigner (HMAC-SHA256) +\nW3C Child Span Propagator"]
        Target["Worker HTTP de Destino"]
        DLQHook["DLQ Webhook"]
    end

    Client -->|POST + traceparent| IngestRoute
    IngestRoute -->|1. Verifica/Reserva ID| Tombstones
    IngestRoute -->|2. Persiste SCHEDULED| TasksDB
    IngestRoute -->|3. Acorda em <1ms| WakeChannel

    WakeChannel --> Reaper
    Reaper --> TasksDB
    WakeChannel --> CB
    CB -->|Permissão OK ou Sonda| TB
    TB -->|Token OK| Sem
    Sem -->|Claim + Lease| TasksDB
    Sem --> Signer
    Signer -->|HTTP Push Assinado| Target
    Target -->|Status 2xx / 4xx / 5xx / Timeout| Backoff
    Backoff -->|Grava Tentativa| AttemptsDB
    Backoff -->|Atualiza Estado / Próximo ETA| TasksDB
    Backoff -->|Registra Sucesso/Falha| CB
    Backoff -->|Se esgotou retries| DLQHook
    Backoff -->|Emite Evento SSE + Métricas| ObsRoute
```
