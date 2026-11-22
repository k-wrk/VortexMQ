# ADR-001: Arquitetura Hexagonal (Ports & Adapters), Orquestração Push vs. Pull e Lei de Little

- **Status:** Aceito e Implementado
- **Contexto:** Desenho estrutural do VortexMQ e modelo de controle de tráfego entre filas e workers HTTP.

---

## 1. Contexto e Problema

Sistemas de mensageria assíncrona dividem-se em duas famílias arquiteturais:
1. **Modelo Pull (ex: Apache Kafka, AWS SQS, RabbitMQ básico):** O broker armazena as mensagens passivamente e os *consumidores* fazem polling na velocidade que desejam. O controle de concorrência e retentativas fica espalhado no código de cada consumidor.
2. **Modelo Push Orquestrado (ex: GCP Cloud Tasks):** Os microsserviços apenas expõem endpoints HTTP comuns (webhooks/workers), e o **orquestrador central** assume a responsabilidade de agendar, controlar a taxa de disparo, limitar conexões simultâneas, gerenciar timeouts e executar retentativas com *exponential backoff*.

### O Risco do Modelo Push
Se o orquestrador Push disparar requisições HTTP na mesma velocidade em que os produtores enfileiram tasks (por exemplo, um pico de 2.000 tasks em 1 segundo), ele causará uma **negação de serviço (DDoS interna)** contra o worker de destino, esgotando threads, conexões de banco de dados ou limites de APIs de terceiros.

---

## 2. Decisão Arquitetural

### 2.1. Controle de Fluxo Duplo Baseado na Lei de Little ($L = \lambda \times W$)

Na Teoria das Filas, a **Lei de Little** estabelece que o número médio de requisições simultâneas em um sistema ($L$) é igual à taxa de chegada ($\lambda$) multiplicada pelo tempo médio que cada requisição leva para ser processada ($W$):

$$L = \lambda \times W$$

Se controlarmos apenas a taxa $\lambda$ (`maxDispatchesPerSecond`), ainda estamos vulneráveis a degradações de latência ($W$):
- **Cenário Normal:** $\lambda = 10\text{ req/s}$ e o worker responde em $W = 0{,}1\text{s}$ → temos apenas $L = 10 \times 0{,}1 = 1$ requisição em voo por vez.
- **Cenário de Degradação:** O banco do worker fica lento e $W$ sobe para $8\text{s}$. Mantendo $\lambda = 10\text{ req/s}$, o número de requisições abertas simultaneamente salta para $L = 10 \times 8 = 80$, derrubando o worker!

Por isso, decidimos implementar **dois controles ortogonais por fila** no [`TaskSchedulerEngine`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt):
1. **Controle de Vazão ($\lambda$) via [`TokenBucket`](../src/main/kotlin/com/vortexmq/engine/TokenBucket.kt) Contínuo (Lazy Refill):**
   - Limita quantos disparos por segundo podem iniciar (`maxDispatchesPerSecond`), permitindo absorver pequenos picos até a capacidade do balde (`maxBurstSize`).
   - Implementado sem threads de background: o saldo de tokens é calculado matematicamente no instante da consulta a partir de `(nowMs - lastRefillTimeMs) * ratePerSecond`.
2. **Controle de Concorrência ($L$) via Semáforo Atômico (`inFlightCount` vs. `maxConcurrentDispatches`):**
   - Limita quantas requisições HTTP podem estar abertas simultaneamente aguardando resposta do worker.
   - Se `inFlightCount >= maxConcurrentDispatches`, o Dispatcher **para de retirar novas tasks daquela fila** até que uma requisição em andamento termine — gerando **Backpressure automático** sempre que $W$ aumenta.

### 2.2. Separação em Arquitetura Hexagonal (Ports & Adapters)

Para que o motor concorrente e as fórmulas matemáticas pudessem ser testados de forma 100% determinística (com relógio virtual e sem subir servidor HTTP ou banco real quando necessário), dividimos o sistema em 4 anéis estritos:

```mermaid
flowchart LR
    subgraph Inbound["Inbound Adapters (Ktor)"]
        REST["QueueRoutes / TaskRoutes"]
        UI["Control Plane Web UI"]
    end

    subgraph Core["Núcleo da Aplicação"]
        Engine["Engine (Coroutines)\nTaskSchedulerEngine\nTokenBucket\nQueueCircuitBreaker"]
        Domain["Domain & Policies\nQueue / Task / TaskAttempt\nBackoffCalculator\nRetryPolicyEvaluator\nHmacSigner / TraceContext"]
        Ports["Outbound Ports\nQueueRepository\nTaskRepository\nTaskHttpTransport"]
    end

    subgraph Outbound["Outbound Adapters (Infra)"]
        SQLite["SqliteQueueRepository\nSqliteTaskRepository\n(Exposed + HikariCP WAL)"]
        Http["KtorHttpTaskExecutor\n(Ktor CIO Client)"]
    end

    REST --> Engine
    UI --> REST
    Engine --> Domain
    Engine --> Ports
    SQLite -.->|Implementa| Ports
    Http -.->|Implementa| Ports
```

---

## 3. Consequências

- **Positivas:**
  - As políticas de domínio ([`BackoffCalculator`](../src/main/kotlin/com/vortexmq/domain/policy/BackoffCalculator.kt), [`RetryPolicyEvaluator`](../src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt), [`HmacSigner`](../src/main/kotlin/com/vortexmq/domain/policy/HmacSigner.kt)) são funções puras sem efeitos colaterais, testáveis em milissegundos.
  - Trocar o SQLite por PostgreSQL no futuro exige apenas criar uma classe `PostgresTaskRepository` implementando [`TaskRepository`](../src/main/kotlin/com/vortexmq/port/TaskRepository.kt), sem alterar uma única linha do motor de execução ou das rotas Ktor.
- **Trade-offs:**
  - Exige mapeamento explícito entre modelos de domínio, tabelas do Exposed e DTOs da API REST.
