# VortexMQ — Orquestrador de Filas HTTP Push

O **VortexMQ** é um motor de filas distribuídas orientado a **HTTP Push**, inspirado na arquitetura do **Google Cloud Tasks**, construído com **Kotlin 1.9**, **Ktor 2.3**, **Coroutines** e **SQLite (JetBrains Exposed + HikariCP em modo WAL)**.

Além de funcionar como um emulador local e serviço autocontido de agendamento e disparo de tarefas HTTP, o VortexMQ foi desenhado como um **estudo de referência prática de Arquitetura de Software e Sistemas Distribuídos**.

---

## Principais Recursos

| Pilar Arquitetural | Implementação no VortexMQ | Referência |
|---|---|---|
| **Controle de Fluxo (Lei de Little)** | Token Bucket contínuo ($\lambda$) + Semáforo de concorrência em voo ($L$) | [ADR-001](ADR-001-hexagonal-and-push-orchestration.md) |
| **Deduplicação & Crash Recovery** | Barreira de *Tombstones* (`HTTP 409`) + *Lease Reaper* automático | [ADR-002](ADR-002-at-least-once-tombstones-and-leases.md) |
| **Resiliência em 3 Camadas** | Exponential Backoff de 2 Fases (`maxDoublings`) + Circuit Breaker (`CLOSED/OPEN/HALF_OPEN`) + DLQ | [ADR-003](ADR-003-resilience-backoff-and-circuit-breaker.md) |
| **Motor Reativo Híbrido** | `Channel.CONFLATED` + `withTimeoutOrNull(nextWakeUpMs)` sobre SQLite `WAL` | [ADR-004](ADR-004-reactive-scheduler-and-sqlite-wal.md) |
| **Segurança & Observabilidade** | Assinatura `HMAC-SHA256` Zero-Trust + `W3C traceparent` + Prometheus `/metrics` + SSE | [ADR-005](ADR-005-zero-trust-hmac-and-distributed-tracing.md) |
| **Refinamentos de Produção** | Backpressure cooperativo (`Retry-After`), Priorização sob contenção e *Graceful In-Flight Draining* | [ADR-006](ADR-006-cooperative-backpressure-priority-and-graceful-drain.md) |

---

## Quickstart em 30 Segundos

### Pré-requisitos
- **Java 17+** (OpenJDK ou equivalente)
- **Git**

### 1. Clonar e Iniciar o Servidor Ktor + Dashboard

=== "Linux / macOS"

    ```bash
    git clone https://github.com/k-wrk/vortexmq.git
    cd vortexmq
    ./gradlew run
    ```

=== "Windows (PowerShell)"

    ```powershell
    git clone https://github.com/k-wrk/vortexmq.git
    cd vortexmq
    .\gradlew.bat run
    ```

Ao iniciar, o VortexMQ cria automaticamente o banco local `vortexmq.db` em modo `WAL` e pré-configura duas filas prontas para experimentação (`payments-push` e `webhooks-high-throughput`).

### 2. Acessar o Control Plane Multi-Telas

Abra no navegador:

- **Control Plane (6 Telas):** `http://localhost:8080/`
- **Health Check:** `http://localhost:8080/api/v1/health`
- **Métricas Prometheus:** `http://localhost:8080/metrics`
- **Stream SSE em Tempo Real:** `http://localhost:8080/api/v1/events/stream`

### 3. Executar a Documentação Zensical Localmente

Você pode visualizar ou editar esta documentação com hot-reload usando `uvx`:

```bash
uvx zensical serve
```

---

## Mapa de Navegação da Documentação

- [**Arquitetura & ADRs**](ARCHITECTURE.md): Aprofunde-se nos 6 *Architectural Decision Records* com fórmulas matemáticas, diagramas Mermaid e trade-offs.
- [**Referência da API REST & SSE**](api-reference.md): Todos os endpoints, payloads JSON, códigos HTTP e headers injetados (`X-VortexMQ-*`, `traceparent`, `X-VortexMQ-Signature`).
- [**Dashboard & Chaos Lab**](dashboard-guide.md): Tour visual pelas 6 telas do Control Plane e pelos 8 cenários do Laboratório de Caos.
- [**Operação & Testes**](operations-and-testing.md): Variáveis de ambiente, Graceful Shutdown, scraping no Prometheus e cobertura de testes JUnit 5.
