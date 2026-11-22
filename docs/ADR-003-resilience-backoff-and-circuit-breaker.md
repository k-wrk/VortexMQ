# ADR-003: Resiliência em Duas Camadas — Exponential Backoff (`maxDoublings`), Circuit Breaker e DLQ

- **Status:** Aceito e Implementado
- **Contexto:** Tratamento de falhas transitórias vs. indisponibilidades prolongadas dos serviços de destino.

---

## 1. Contexto e Problema

Quando um worker HTTP retorna erro (`500`, `503`, `429`, `4xx`) ou sofre timeout, tentar reenviar imediatamente agrava a falha (**Retry Storm**). Além disso, existem dois tipos distintos de falha em sistemas distribuídos:
1. **Falha Transitória / Isolada em uma Task:** Um deadlock pontual no banco ou pacote perdido que afeta uma task específica.
2. **Indisponibilidade Sistêmica do Serviço de Destino (Outage):** O serviço de destino inteiro caiu ou está inacessível por vários minutos.

Se usarmos apenas retentativas por task durante um *Outage* sistêmico, todas as milhares de tasks agendadas na fila tentarão executar, falharão consecutivamente e esgotarão seu orçamento de `maxAttempts`, indo parar na Dead Letter Queue (DLQ) desnecessariamente.

---

## 2. Decisão Arquitetural

Implementamos uma defesa de resiliência em **três níveis**:

### Nível 1: Exponential Backoff de Duas Fases (`maxDoublings`) + *Jitter* por Task

Seguindo a especificação exata do **GCP Cloud Tasks** em [`BackoffCalculator.kt`](../src/main/kotlin/com/vortexmq/domain/policy/BackoffCalculator.kt):
- Para o índice de retentativa $n \ge 0$ ($n = 0$ após a 1ª falha):
  - **Fase 1 — Exponencial ($n \le \text{maxDoublings}$):**
    $$\text{delay}(n) = \min\left(\text{maxBackoffMs},\; \text{minBackoffMs} \times 2^n\right)$$
  - **Fase 2 — Linear ($n > \text{maxDoublings}$):**
    Quando $n$ ultrapassa `maxDoublings`, o intervalo para de dobrar (evitando saltos astronômicos) e passa a crescer linearmente a passos de $\text{step} = \text{minBackoffMs} \times 2^{\text{maxDoublings}}$:
    $$\text{delay}(n) = \min\left(\text{maxBackoffMs},\; (n - \text{maxDoublings} + 1) \times \text{step}\right)$$
- **Jitter ($\pm 5\%$):** Desalinha ondas de tasks que falharam no mesmo instante, prevenindo o efeito *Thundering Herd*.

### Nível 2: Circuit Breaker Automático por Fila (`CLOSED` → `OPEN` → `HALF_OPEN`)

Implementado em [`QueueCircuitBreaker.kt`](../src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt):

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN : consecutiveFailures >= failureThreshold
    OPEN --> HALF_OPEN : Após openDurationMs\n(Bloqueia fila durante OPEN sem gastar retries das tasks!)
    HALF_OPEN --> CLOSED : Task de Sonda (Probe) retorna HTTP 2xx
    HALF_OPEN --> OPEN : Task de Sonda (Probe) falha
```

- Quando o circuito está **`OPEN`**, o `TaskSchedulerEngine` **não retira novas tasks da fila**. As tasks permanecem em `SCHEDULED` com seu `attemptCount` intacto!
- Quando `openDurationMs` expira, o circuito entra em **`HALF_OPEN`** e libera **exatamente 1 task de sonda (`isProbe = true`)**. As demais tasks aguardam o resultado dessa sonda:
  - Se a sonda retornar `200..299`, o serviço de destino se recuperou: o circuito fecha (`CLOSED`) e a fila inteira retoma o fluxo normal.
  - Se a sonda falhar, o serviço continua fora do ar: o circuito reabre (`OPEN`) por mais `openDurationMs`, protegendo o restante da fila.

### Nível 3: Dead Letter Queue (DLQ) com Webhook e Replay

Quando uma task individual esgota `maxAttempts` ou `maxRetryDurationMs`:
1. Seu estado muda para `DEAD_LETTER` (mantendo o payload original e todas as entradas de `task_attempts` para diagnóstico).
2. Se a fila tiver `deadLetterConfig.webhookUrl` configurado, o VortexMQ envia um `POST` assíncrono com o relatório completo da falha (`TASK_DEAD_LETTER`).
3. Após corrigir o bug no worker, o engenheiro pode acionar o **Redrive / Replay** individual (`POST /api/v1/queues/{q}/tasks/{t}:replay`) ou em lote (`POST /api/v1/queues/{q}:replay-dlq`), zerando `attemptCount` para um novo ciclo completo e mantendo `totalExecutionCount` para rastreabilidade histórica.

---

## 3. Consequências

- **Positivas:**
  - Falhas curtas são absorvidas pelo Backoff da própria task; quedas severas do worker abrem o Circuit Breaker e preservam a fila inteira sem inundar a DLQ.
  - Nenhuma mensagem é descartada silenciosamente.
