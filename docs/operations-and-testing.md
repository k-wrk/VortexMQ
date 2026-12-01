# Operação, Configuração & Suíte de Testes

---

## 1. Variáveis de Ambiente

| Variável | Padrão | Descrição |
|---|---|---|
| `PORT` | `8080` | Porta HTTP onde o servidor Ktor Netty e o Dashboard escutam |
| `VORTEXMQ_DB_URL` | `jdbc:sqlite:./vortexmq.db` | URL JDBC do SQLite (suporta caminho em disco ou `jdbc:sqlite::memory:`) |

Exemplo rodando em outra porta com banco separado:

```bash
PORT=9090 VORTEXMQ_DB_URL=jdbc:sqlite:./data/prod-vortex.db ./gradlew run
```

---

## 2. Graceful Shutdown & Drenagem de Voo (*In-Flight Draining*)

Ao receber `SIGTERM` / `SIGINT`, o Ktor aciona o hook `ApplicationStopped`, que executa [`TaskSchedulerEngine.stop(drainTimeoutMs = 10_000L)`](https://github.com/k-wrk/vortexmq/blob/main/src/main/kotlin/com/vortexmq/engine/TaskSchedulerEngine.kt):

1. Trava a aquisição de novas tasks (`acceptingClaims = false`).
2. Encerra o loop coordenador do Scheduler.
3. Aguarda até `10s` para que todas as coroutines de disparo HTTP em voo (`activeWorkerJobs`) concluam e persistam seu desfecho final no SQLite.
4. Fecha de forma ordenada o `HttpClient` e o pool `HikariDataSource`.

---

## 3. Monitoramento com Prometheus

Adicione o job abaixo ao seu `prometheus.yml` para coletar métricas de todas as filas:

```yaml
scrape_configs:
  - job_name: "vortexmq"
    scrape_interval: 10s
    metrics_path: "/metrics"
    static_configs:
      - targets: ["localhost:8080"]
```

Principais métricas expostas:
- `vortexmq_tasks_ingested_total` (counter)
- `vortexmq_tasks_tombstone_rejected_total` (counter)
- `vortexmq_circuit_breaker_trips_total` (counter)
- `vortexmq_dispatches_total{outcome="SUCCESS|RETRY_SCHEDULED|MOVED_TO_DLQ|LEASE_EXPIRED"}` (counter)
- `vortexmq_dispatch_duration_ms_sum` e `vortexmq_dispatch_duration_ms_count`
- `vortexmq_queue_tasks{queue, state}` (gauge)
- `vortexmq_queue_inflight{queue}` (gauge)
- `vortexmq_queue_available_tokens{queue}` (gauge)
- `vortexmq_queue_circuit_state{queue}` (`0=CLOSED`, `1=HALF_OPEN`, `2=OPEN`)

---

## 4. Suíte de Testes Automatizados (JUnit 5)

Execute todos os testes unitários e de integração com:

```bash
./gradlew test
```

### Cobertura dos Módulos de Teste

| Arquivo de Teste | Escopo Validado |
|---|---|
| `BackoffAndRetryPolicyTest.kt` | Fórmula exata de Exponential Backoff de 2 fases (`maxDoublings`) + regra estrita do Cloud Tasks |
| `TokenBucketTest.kt` | Consumo de burst inicial e cálculo matemático exato de `waitMs` por *Lazy Evaluation* |
| `CircuitBreakerHmacAndTracingTest.kt` | Transições `CLOSED → OPEN → HALF_OPEN` com sonda única, assinatura/adulteração/anti-replay `HMAC-SHA256` e propagação W3C `traceparent` |
| `AdvancedBackendRefinementsTest.kt` | Backpressure cooperativo `Retry-After`, *Fail-Fast* `nonRetryableStatusCodes`, ordenação por `priority DESC` sob contenção e *Graceful Shutdown In-Flight Drain* |
| `TaskSchedulerAndPersistenceTest.kt` | Deduplicação por *Tombstone* + expiração de TTL, auto-recuperação com backoff e ciclo completo de `DEAD_LETTER` + Webhook + `:replay` |
| `VortexMqApiIntegrationTest.kt` | Testes end-to-end dos endpoints Ktor (`testApplication`), `HTTP 409 Conflict` e ações `:pause` |
