# ADR-002: Garantias de Entrega (At-Least-Once), Padrão Tombstone e Lease Reaper

- **Status:** Aceito e Implementado
- **Contexto:** Prevenção de perda de mensagens e prevenção de duplicidade em falhas de rede ou quedas do processo orquestrador.

---

## 1. Contexto e O Problema dos Dois Generais

Em qualquer sistema distribuído que se comunica por rede não-confiável (como HTTP sobre TCP/IP), é matematicamente impossível garantir entrega **Exactly-Once (Exatamente Uma Vez)** pura sem um protocolo transacional de duas fases (2PC) compartilhado entre o orquestrador e o worker.

Considere o seguinte cenário real:
1. O VortexMQ envia `POST /pagamentos` para o worker.
2. O worker debita o cartão do cliente, faz `COMMIT` no banco dele e envia `HTTP 200 OK`.
3. A conexão TCP cai 1 milissegundo antes de o pacote `200 OK` chegar ao VortexMQ (ou o próprio processo do VortexMQ sofre uma queda de energia).

Do ponto de vista do VortexMQ, a chamada falhou por timeout. Ele tem duas escolhas:
- **Não tentar novamente (*At-Most-Once*):** Corremos o risco de perder a tarefa caso o erro tenha ocorrido *antes* de o worker processar.
- **Tentar novamente (*At-Least-Once*):** Garantimos que nenhuma tarefa é perdida, mas o worker pode receber a mesma tarefa mais de uma vez.

---

## 2. Decisão Arquitetural

Seguindo a arquitetura do **GCP Cloud Tasks**, adotamos a garantia **At-Least-Once Delivery** blindada por três mecanismos complementares:

### 2.1. Deduplicação na Ingestão via Padrão *Tombstone* (Lápide)

Quando o serviço produtor sofre uma instabilidade de rede ao chamar `POST /api/v1/queues/{queue}/tasks`, ele frequentemente reenvia a requisição de criação da task.
Se a primeira requisição já tiver criado a task — e pior, se a task já tiver sido executada em `20ms` e concluída ou cancelada — como impedir que a segunda requisição crie uma task duplicada?

**Solução ([`TaskTombstonesTable`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/Tables.kt#L94-L105)):**
- Quando o produtor informa um `name` determinístico (ex: `"order-9021-capture"`), o método [`SqliteTaskRepository.createWithTombstone`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/SqliteTaskRepository.kt#L38-L120) verifica, dentro da mesma transação `SERIALIZABLE`, a tabela `task_tombstones`.
- Se existir uma *tombstone* para `(queue_name, task_name)` com `expires_at_ms > now`, a API rejeita imediatamente a criação com **`HTTP 409 Conflict` (`TASK_ALREADY_EXISTS_TOMBSTONE`)**.
- Mesmo que a task seja concluída (`SUCCEEDED`) ou cancelada (`CANCELED` / `Purge`), a *tombstone* permanece ativa no banco até expirar o `tombstoneTtlMs` da fila (padrão: 1 hora).

### 2.2. Tolerância a Falhas no Disparo: *Lease (Visibility Timeout)* + *Lease Reaper*

Se o VortexMQ simplesmente buscasse tasks `SCHEDULED` e mantivesse o estado apenas na memória RAM enquanto faz a chamada HTTP, uma queda do servidor perderia a informação de que a task estava sendo executada.
Por outro lado, se ele mudasse o estado no banco para `DISPATCHING` e o servidor sofresse um `kill -9` no meio da requisição HTTP, a task ficaria presa com `state = 'DISPATCHING'` no SQLite para sempre (*zombie task*).

**Solução ([`claimNextDueTask`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/SqliteTaskRepository.kt#L152-L202) & [`recoverExpiredLeases`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt#L384-L466)):**
1. Ao adquirir uma task (`SCHEDULED` → `DISPATCHING`), o Dispatcher grava no banco um **prazo de concessão (`lease_expires_at_ms`)**:
   $$\text{leaseExpiresAt} = \text{now} + \text{dispatchDeadlineMs} + 5000\text{ms}$$
2. A cada ciclo do motor, o **Lease Reaper** busca tasks onde:
   ```sql
   SELECT * FROM tasks WHERE state = 'DISPATCHING' AND lease_expires_at_ms <= :nowMs
   ```
3. Qualquer task encontrada nessa condição teve sua execução interrompida por falha catastrófica. O Reaper grava um [`TaskAttempt`](../src/main/kotlin/com/vortexmq/domain/model/TaskModels.kt#L81-L97) com `outcome = LEASE_EXPIRED` e submete a task ao [`RetryPolicyEvaluator`](../src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt), reagendando-a com *Exponential Backoff* ou movendo-a para a *DLQ*.

### 2.3. Headers de Idempotência no Disparo Push

Para permitir que o worker de destino implemente idempotência no lado receptor, toda tentativa de disparo HTTP injeta:
- `X-VortexMQ-TaskId`: Chave global única (`{queueName}:{taskName}`).
- `X-VortexMQ-TaskName`: Identificador de negócio da task.
- `X-VortexMQ-TaskRetryCount`: `0` na primeira entrega, `1` na primeira retentativa, etc.
- `X-VortexMQ-TaskExecutionCount`: Total acumulado de execuções (incluindo *replays* vindos da DLQ).

---

## 3. Consequências

- **Positivas:**
  - Zero tasks órfãs mesmo diante de quedas abruptas da JVM/container.
  - Produtores podem fazer retry seguro na criação de tasks usando nomes determinísticos sem risco de duplicar efeitos colaterais.
- **Trade-offs:**
  - Exige armazenamento adicional temporário na tabela `task_tombstones` (limpa periodicamente por `cleanupExpiredTombstones`).
