# VortexMQ — Orquestrador de Filas HTTP Push (Clone do GCP Cloud Tasks em Kotlin/Ktor)

O **VortexMQ** é um motor de filas distribuídas orientado a **HTTP Push**, inspirado no **Google Cloud Tasks**, construído em **Kotlin 1.9**, **Ktor 2.3**, **Coroutines** e **SQLite (JetBrains Exposed + HikariCP em modo WAL)**.

Além de funcionar como um serviço real e emulador local do Cloud Tasks, o projeto foi desenhado como um **estudo de referência de Arquitetura de Software e Sistemas Distribuídos**.

---

## Documentação Arquitetural e ADRs (`docs/`)

Toda a fundamentação teórica, diagramas e decisões arquiteturais estão documentados na pasta [`docs/`](docs/ARCHITECTURE.md):

- [**Guia Mestre de Arquitetura (`docs/ARCHITECTURE.md`)**](docs/ARCHITECTURE.md)
- [**ADR-001: Arquitetura Hexagonal, Orquestração Push vs. Pull e Lei de Little ($L = \lambda \times W$)**](docs/ADR-001-hexagonal-and-push-orchestration.md)
- [**ADR-002: Garantias de Entrega (*At-Least-Once*), Padrão *Tombstone* e *Lease Reaper***](docs/ADR-002-at-least-once-tombstones-and-leases.md)
- [**ADR-003: Resiliência em Duas Camadas — Exponential Backoff (`maxDoublings`), Circuit Breaker e DLQ**](docs/ADR-003-resilience-backoff-and-circuit-breaker.md)
- [**ADR-004: Motor Reativo Híbrido (*Event-Driven* + *Next-Wakeup Timer*) e Persistência SQLite WAL**](docs/ADR-004-reactive-scheduler-and-sqlite-wal.md)
- [**ADR-005: Segurança Zero-Trust (`HMAC-SHA256`) e Observabilidade Distribuída (`W3C traceparent`, Prometheus e SSE)**](docs/ADR-005-zero-trust-hmac-and-distributed-tracing.md)
- [**ADR-006: Backpressure Cooperativo (`Retry-After`), Escalonamento por Prioridade e Graceful In-Flight Draining**](docs/ADR-006-cooperative-backpressure-priority-and-graceful-drain.md)

---

## Pilares Arquiteturais Implementados

1. **Arquitetura Hexagonal (Ports & Adapters):**
   - **Domínio Puro (`com.vortexmq.domain`)**: Modelos de estado (`Queue`, `Task`, `TaskAttempt`) e políticas matemáticas ([`BackoffCalculator`](src/main/kotlin/com/vortexmq/domain/policy/BackoffCalculator.kt), [`RetryPolicyEvaluator`](src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt), [`HmacSigner`](src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt), [`TraceContext`](src/main/kotlin/com/vortexmq/domain/policy/TraceContext.kt)) 100% livres de dependências de framework, banco ou rede.
   - **Portas de Saída (`com.vortexmq.port`)**: Contratos transacionais [`QueueRepository`](src/main/kotlin/com/vortexmq/port/QueueRepository.kt) e [`TaskRepository`](src/main/kotlin/com/vortexmq/port/TaskRepository.kt).
   - **Motor de Execução Concorrente (`com.vortexmq.engine`)**: [`TokenBucket`](src/main/kotlin/com/vortexmq/engine/TokenBucket.kt), [`QueueCircuitBreaker`](src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt), [`TaskSchedulerEngine`](src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt), [`VortexMetricsRegistry`](src/main/kotlin/com/vortexmq/engine/VortexMetricsAndEvents.kt) e [`KtorHttpTaskExecutor`](src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt).
   - **Infraestrutura & Transporte (`com.vortexmq.infrastructure`, `com.vortexmq.api`)**: Tabelas JetBrains Exposed em SQLite WAL, endpoints REST Ktor, streaming SSE e **Control Plane / Laboratório Arquitetural Web UI**.

2. **Controle de Fluxo Pela Lei de Little ($L = \lambda \times W$):**
   - **Taxa de Disparo ($\lambda$ — `maxDispatchesPerSecond`)**: Implementada via **Token Bucket Contínuo (Lazy Evaluation)** em [`TokenBucket.kt`](src/main/kotlin/com/vortexmq/engine/TokenBucket.kt).
   - **Concorrência em Voo ($L$ — `maxConcurrentDispatches`)**: Semáforo reativo por fila (`inFlightCount`).

3. **Circuit Breaker Automático por Fila (`CLOSED` → `OPEN` → `HALF_OPEN`):**
   - Implementado em [`QueueCircuitBreaker.kt`](src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt). Quando uma fila atinge `failureThreshold` falhas consecutivas, o circuito abre (`OPEN`) por `openDurationMs`, protegendo as demais tasks na fila de queimarem suas tentativas durante uma queda do serviço de destino. Ao expirar o tempo, entra em `HALF_OPEN` e envia uma única task de sonda (*probe*) para validar a recuperação.

4. **Segurança Zero-Trust em Disparos Push (`HMAC-SHA256` + Anti-Replay):**
   - Implementado em [`HmacSigner.kt`](src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt). Assina cada tentativa HTTP com `X-VortexMQ-Signature: t={timestamp},v1={hmacSha256}` sobre `{timestamp}.{taskId}.{body}` e valida em tempo constante no worker receptor.

5. **Observabilidade Assíncrona (`W3C traceparent`, Prometheus `/metrics` e Server-Sent Events):**
   - Propaga o `traceId` W3C desde a ingestão da task até cada tentativa futura de disparo HTTP (gerando *Child Spans* por tentativa).
   - Expõe métricas no formato oficial do **Prometheus** em `GET /metrics` (e JSON em `GET /api/v1/metrics`).
   - Transmite eventos em tempo real via **Server-Sent Events (SSE)** em `GET /api/v1/events/stream`.

---

## Como Executar

### 1. Rodar os Testes Automatizados (Unitários + Integração)
```bash
./gradlew test
```

### 2. Iniciar o Servidor Ktor + Dashboard Web (6 Telas)
```bash
./gradlew run
```
O servidor iniciará por padrão em `http://localhost:8080`:
- **Dashboard & Chaos Studio (6 Telas):** `http://localhost:8080/`
- **Métricas Prometheus:** `http://localhost:8080/metrics`
- **Métricas JSON:** `http://localhost:8080/api/v1/metrics`
- **Stream SSE em Tempo Real:** `http://localhost:8080/api/v1/events/stream`
- **Health Check:** `http://localhost:8080/api/v1/health`

### 3. Visualizar a Documentação Interativa (Zensical)
```bash
uvx zensical serve
```
*(Ou `uvx zensical build` para gerar o site estático em `site/` — também publicado automaticamente via GitHub Actions em `.github/workflows/docs.yml`.)*