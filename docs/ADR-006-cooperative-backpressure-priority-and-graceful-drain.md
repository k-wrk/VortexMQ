# ADR-006: Backpressure Cooperativo (`Retry-After`), Escalonamento por Prioridade e Graceful In-Flight Draining

- **Status:** Aceito e Implementado
- **Contexto:** Refinamentos de produção para cooperação com APIs downstream, priorização sob contenção e desligamento sem perda de estado.

---

## 1. Contexto e Problemas

1. **Backpressure Cooperativo (`HTTP 429` / `503` com `Retry-After`):**
   Quando um worker ou gateway externo responde `429 Too Many Requests` acompanhado do header oficial `Retry-After: 10`, ele está informando explicitamente quando sua janela de rate-limit será liberada. Se o nosso `minBackoffMs` for `1000ms` (1s), ignorar o `Retry-After` faria o VortexMQ desperdiçar tentativas batendo na parede nos segundos 1, 3 e 7 antes mesmo de a janela de 10s abrir.
2. **Erros Não-Retentáveis (*Fail-Fast* via `nonRetryableStatusCodes`):**
   Embora o padrão estrito do GCP Cloud Tasks tente novamente qualquer código fora de `2xx`, em cenários onde um erro `400 Bad Request` ou `422 Unprocessable Entity` representa erro definitivo de validação de schema, tentar mais 10 vezes apenas polui logs e atrasa a notificação na DLQ.
3. **Inversão de Prioridade sob Contenção (Head-of-Line Blocking):**
   Se uma fila com limite de `5 req/s` recebe um lote de 500 tarefas pesadas de relatório (`priority = LOW`), e 2 segundos depois chega uma tarefa crítica de envio de código 2FA/OTP (`priority = CRITICAL`) na mesma fila, uma fila estritamente FIFO faria o código 2FA esperar 100 segundos atrás dos relatórios.
4. **Interrupção Abrupta no Desligamento (*In-Flight Aborts*):**
   Durante um deploy ou restart gracioso (`SIGTERM`), se o servidor encerrar imediatamente a JVM enquanto 5 chamadas HTTP estão em andamento (`DISPATCHING`), essas 5 chamadas serão abortadas no meio e precisarão esperar o *Lease Reaper* expirar o `dispatchDeadlineMs` no próximo boot.

---

## 2. Decisões Arquiteturais

### 2.1. Honrar `Retry-After` + `nonRetryableStatusCodes` Opcional
No [`KtorHttpTaskExecutor`](../src/main/kotlin/com/vortexmq/engine/HttpTaskExecutor.kt) e [`RetryPolicyEvaluator`](../src/main/kotlin/com/vortexmq/domain/policy/RetryPolicyEvaluator.kt):
- Extraímos o header HTTP `Retry-After` da resposta do worker e convertemos para milissegundos (`retryAfterMs`).
- Se `retryConfig.respectRetryAfterHeader == true`, o atraso efetivo até a próxima tentativa passa a ser:
  $$\text{effectiveDelayMs} = \min\left(\text{maxBackoffMs},\; \max(\text{calculatedBackoffMs}, \text{retryAfterMs})\right)$$
- Se `statusCode in retryConfig.nonRetryableStatusCodes`, o avaliador retorna imediatamente `MoveToDeadLetter("Fail-Fast: ...")` já na primeira falha.

### 2.2. Escalonamento por Prioridade entre Tasks Vencidas (`priority DESC, schedule_time_ms ASC`)
No [`SqliteTaskRepository.claimNextDueTask`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/SqliteTaskRepository.kt):
- A cláusula `WHERE` continua exigindo `state = 'SCHEDULED' AND schedule_time_ms <= :nowMs` (uma task agendada para o futuro **nunca** executa antes da hora só por ter prioridade alta).
- Porém, dentre todas as tasks que **já venceram** (`schedule_time_ms <= nowMs`) e estão aguardando tokens do `TokenBucket` ou vagas do semáforo `inFlightCount`, a cláusula `ORDER BY` seleciona:
  ```sql
  ORDER BY priority DESC, schedule_time_ms ASC, created_at_ms ASC LIMIT 1
  ```
- Isso permite que tasks `CRITICAL (20)` e `HIGH (10)` furem o backlog de tasks `NORMAL (0)` e `LOW (-10)` sob contenção de taxa.

### 2.3. Graceful Shutdown com Drenagem de Voo (*In-Flight Draining*)
No [`TaskSchedulerEngine.stop(drainTimeoutMs)`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt):
1. A flag volátil `acceptingClaims` passa para `false`, impedindo novos `claimNextDueTask`.
2. O conjunto concorrente `activeWorkerJobs` mantém referência a todas as coroutines que estão executando chamadas HTTP no momento.
3. O método `stop()` executa `withTimeoutOrNull(drainTimeoutMs) { activeWorkerJobs.toList().joinAll() }`, aguardando que os workers em voo recebam a resposta HTTP e gravem `SUCCEEDED`, `SCHEDULED` ou `DEAD_LETTER` no SQLite antes de fechar o `HikariDataSource`.
