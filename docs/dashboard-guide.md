# Dashboard Multi-Telas & Chaos Studio

O **VortexMQ Control Plane** é servido diretamente pelo Ktor em `http://localhost:8080/` sem necessidade de build separado em Node/npm. A interface segue um design **Soft-Light / Frosted Mint** com alternância de tema **Claro / Escuro** no canto inferior esquerdo e navegação por barra vertical flutuante (`#/overview` a `#/observability`).

---

## Tela 1 — Overview & Saúde Global (`#/overview`)

Reúne os indicadores executivos da instância em uma visão limpa:
- **3 KPIs Hero:** Total de tasks ingeridas, taxa do Token Bucket ($\lambda$) e latência média dos workers ($W$) com concorrência em voo ($L$).
- **Insight Deck:** Cartão contextual com efeito *frosted glass* que destaca automaticamente alertas de Circuit Breaker aberto ou tasks aguardando Replay na DLQ.
- **Bento Grid Visual:** Barras cápsula empilhadas (*2xx OK*, *Scheduled*, *DLQ*), arco segmentado de *Delivery Success Rate*, **Radar Hexagonal de 6 Dimensões**, barras horizontais de risco (*Circuit Breaker* e *Tombstones 409*) e equalizador de latência dos últimos disparos.

![VortexMQ Overview](assets/screenshots/vortexmq_screen_overview.png)

---

## Tela 2 — Queues Catalog & Simulador de Backoff (`#/queues`)

Exibe todas as filas em cards individuais com medidores ao vivo de **Token Bucket** e **Semáforo de Concorrência**, botões rápidos de *Pausar/Retomar*, *Configurar* e *Reset Circuit Breaker*, além de uma **Calculadora Interativa de Backoff de 2 Fases (`maxDoublings`)** para simular visualmente a transição entre Fase Exponencial e Fase Linear e aplicar diretamente na fila ativa.

![VortexMQ Queues & Backoff Simulator](assets/screenshots/vortexmq_screen_queues.png)

---

## Tela 3 — Tasks Explorer & Waterfall W3C (`#/tasks`)

Tabela operacional com busca instantânea por nome, URL ou `traceparent`, filtros por estado (`SCHEDULED`, `DISPATCHING`, `SUCCEEDED`, `CANCELED`), selos de prioridade (`CRITICAL`, `HIGH`, `NORMAL`, `LOW`), ação imediata `:run` para furar agendamento futuro e modal **Waterfall W3C** para inspecionar cada tentativa e seu *Child Span*.

![VortexMQ Tasks Explorer](assets/screenshots/vortexmq_screen_tasks.png)

---

## Tela 4 — DLQ Recovery Center & Tombstones (`#/dlq`)

Tela dedicada para tratamento de incidentes e auditoria de deduplicação:
- **Esquerda (Dead Letter Queue Center):** Lista todas as tasks em `DEAD_LETTER` com motivo da falha final e botões de **Replay Individual (`:replay`)** ou **Replay em Lote (`:replay-dlq`)**.
- **Direita (Tombstones Ativas):** Exibe todas as chaves reservadas bloqueando recriação duplicada (`HTTP 409 Conflict`) com horário de criação e expiração do TTL.

![VortexMQ DLQ & Tombstones](assets/screenshots/vortexmq_screen_dlq.png)

---

## Tela 5 — Chaos & Load Lab + Console SSE (`#/chaos`)

Laboratório prático com **8 cenários arquiteturais em 1 clique** lado a lado com o **Console de Server-Sent Events (SSE)** em tempo real:

1. **Push Zero-Trust (200 OK):** Dispara task assinada com `HMAC-SHA256` e propaga `traceparent` W3C.
2. **Backoff Auto-Heal (`2x 503`):** Falha 2 vezes com HTTP 503 acionando Exponential Backoff e sucede na 3ª tentativa.
3. **Retry-After: 4s (`HTTP 429`):** Worker responde `429 Too Many Requests` com header `Retry-After: 4` (backpressure cooperativo).
4. **Prioridade Batch (6 Tasks):** Envia lote com 4 tasks `LOW (-10)` lentas e 2 `CRITICAL (20)` que furam a fila.
5. **Trip Circuit Breaker (`CB → OPEN`):** Envia rajada de 6 falhas HTTP 503 para abrir o disjuntor e proteger o backlog.
6. **Colisão Tombstone (`409 Conflict`):** Envia o mesmo ID determinístico duas vezes seguidas.
7. **Esgotar → DLQ:** Falha todas as tentativas com HTTP 500 até mover para `DEAD_LETTER` e disparar o Webhook DLQ.
8. **Delayed (+20s):** Agenda task 20 segundos no futuro para testar o disparo antecipado com `:run`.

![VortexMQ Chaos Lab & SSE Console](assets/screenshots/vortexmq_screen_chaos.png)

---

## Tela 6 — W3C Tracing & Prometheus (`#/observability`)

Reúne o log de entregas recebidas pelo **Mock Worker** (com validação criptográfica `HMAC VERIFIED ✓`, prioridade e headers `X-VortexMQ-*` / `traceparent`) ao lado do visualizador em tempo real do endpoint **`GET /metrics`** no formato oficial do Prometheus.

![VortexMQ W3C Tracing & Prometheus](assets/screenshots/vortexmq_screen_observability.png)
