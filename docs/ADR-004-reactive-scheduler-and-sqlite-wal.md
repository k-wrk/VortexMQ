# ADR-004: Motor Reativo Híbrido (Event-Driven + Next-Wakeup Timer) e Persistência SQLite WAL

- **Status:** Aceito e Implementado
- **Contexto:** Design do loop de agendamento concorrente em Kotlin Coroutines e armazenamento local transacional.

---

## 1. Contexto e Problema

Um agendador de tarefas persistidas em banco de dados enfrenta um dilema clássico:
- **Se fizer polling rápido (ex: `SELECT` a cada `10ms`):** Consome CPU e I/O constantemente mesmo quando o sistema está 100% ocioso.
- **Se fizer polling lento (ex: `SELECT` a cada `2000ms`):** Uma task criada para execução imediata (`scheduleTime = now`) sofrerá uma latência artificial de até 2 segundos antes de ser disparada.

---

## 2. Decisão Arquitetural

### 2.1. Despertar Reativo Híbrido (`Channel.CONFLATED` + Cálculo Exato do Próximo Evento)

No [`TaskSchedulerEngine`](../src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt), eliminamos o polling cego combinando **notificação orientada a eventos** com **hibernação calculada**:

```kotlin
val sleepMs = runSingleCycle()
withTimeoutOrNull(sleepMs) {
    wakeUpChannel.receive()
}
```

Ao final de cada ciclo (`runSingleCycle()`), o motor calcula o menor instante futuro (`earliestWakeUpAtMs`) entre três fontes:
1. **`nextTaskScheduleMs`**: O menor `schedule_time_ms` futuro dentre todas as tasks `SCHEDULED` em filas `RUNNING` (consultado via índice B-Tree no SQLite).
2. **`now + waitForTokenMs`**: Se há tasks prontas para agora, mas o [`TokenBucket`](../src/main/kotlin/com/vortexmq/engine/TokenBucket.kt) está vazio, o próprio Token Bucket informa em quantos milissegundos exatos $1{,}0$ token será completado.
3. **`now + cbPermission.waitMs`**: Se o [`QueueCircuitBreaker`](../src/main/kotlin/com/vortexmq/engine/QueueCircuitBreaker.kt) está `OPEN`, informa em quantos milissegundos exatos o cooldown terminará para testar a sonda `HALF_OPEN`.

Enquanto a coroutine do coordenador dorme por `sleepMs`:
- Se nenhuma requisição chegar, ela acorda **no milissegundo exato** em que a próxima task vence ou o próximo token fica pronto.
- Se qualquer mutação ocorrer na API (nova task criada, `:run`, `:replay`, `:resume` de fila, ou término de uma task em voo que libera vaga no `inFlightCount`), o método `notifyWakeUp()` emite um sinal no `Channel<Unit>(Channel.CONFLATED)`, interrompendo o `withTimeoutOrNull` **instantaneamente (latência < 1ms)**!

### 2.2. SQLite em Modo WAL (Write-Ahead Logging) + Lock Transacional

Para manter o projeto autocontido (single-node sem exigir containers externos), escolhemos **SQLite** com **JetBrains Exposed** e **HikariCP** ([`DatabaseFactory.kt`](../src/main/kotlin/com/vortexmq/infrastructure/persistence/DatabaseFactory.kt)):
- Ativamos `PRAGMA journal_mode = WAL;` e `PRAGMA synchronous = NORMAL;`, onde leituras não bloqueiam escritas.
- Criamos índices compostos específicos para o padrão de acesso do Scheduler:
  - `idx_tasks_queue_state_schedule (queue_name, state, schedule_time_ms)`: Torna o `claimNextDueTask` e o `MIN(schedule_time_ms)` operações $O(\log N)$ instantâneas.
  - `idx_tasks_state_lease (state, lease_expires_at_ms)`: Permite ao *Lease Reaper* verificar leases expirados sem table scan.

---

## 3. Consequências

- **Positivas:**
  - Disparos imediatos ocorrem em menos de `1ms` após o `POST /tasks`.
  - Consumo de CPU quando não há tasks prontas é virtualmente zero.
- **Como evoluir para Cluster Multi-Nó no futuro:**
  - Para rodar múltiplas instâncias do VortexMQ compartilhando o mesmo banco, basta implementar a interface [`TaskRepository`](../src/main/kotlin/com/vortexmq/port/TaskRepository.kt) usando PostgreSQL com `SELECT ... FROM tasks WHERE ... FOR UPDATE SKIP LOCKED LIMIT 1` dentro de `claimNextDueTask`.
