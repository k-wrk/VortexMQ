package com.vortexmq.domain.model

import kotlinx.serialization.Serializable

/**
 * Representa o estado operacional de uma fila (Queue) no VortexMQ.
 *
 * - [RUNNING]: A fila aceita novas tasks e o Dispatcher executa os disparos HTTP normalmente.
 * - [PAUSED]: A fila continua aceitando novas tasks (ingestão desacoplada), mas o Dispatcher
 *   suspende qualquer novo disparo até que a fila volte para [RUNNING].
 */
@Serializable
enum class QueueState {
    RUNNING,
    PAUSED
}

/**
 * Estados da máquina de Circuit Breaker por fila:
 * - [CLOSED]: Fluxo normal; falhas consecutivas são contabilizadas até `failureThreshold`.
 * - [OPEN]: Disjuntor aberto! Suspende disparos da fila por `openDurationMs` para proteger o serviço de destino
 *   e impedir que as tasks na fila queimem todas as suas tentativas rumo à DLQ durante um outage total.
 * - [HALF_OPEN]: Período de teste após `openDurationMs`. Permite o disparo de **apenas 1 task de sonda (probe)**:
 *   se suceder (`2xx`), volta para [CLOSED]; se falhar, reabre para [OPEN].
 */
@Serializable
enum class CircuitBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN
}

/**
 * Políticas de controle de tráfego (Flow Control & Backpressure) baseadas na Lei de Little (L = λ * W).
 *
 * @property maxDispatchesPerSecond Taxa máxima de disparos por segundo (λ), controlada via Token Bucket.
 * @property maxBurstSize Capacidade máxima do balde de tokens (permite absorver pequenos picos iniciais).
 * @property maxConcurrentDispatches Número máximo de requisições HTTP em voo simultaneamente (L), controlada via Semáforo.
 */
@Serializable
data class RateLimits(
    val maxDispatchesPerSecond: Double = 10.0,
    val maxBurstSize: Int = 10,
    val maxConcurrentDispatches: Int = 10
) {
    init {
        require(maxDispatchesPerSecond > 0.0) { "maxDispatchesPerSecond deve ser maior que 0" }
        require(maxBurstSize >= 1) { "maxBurstSize deve ser pelo menos 1" }
        require(maxConcurrentDispatches >= 1) { "maxConcurrentDispatches deve ser pelo menos 1" }
    }
}

/**
 * Configuração de resiliência e retentativas (Exponential Backoff de duas fases estilo GCP Cloud Tasks
 * + Fail-Fast opcional via `nonRetryableStatusCodes`).
 *
 * @property maxAttempts Número máximo de tentativas (incluindo a primeira execução). Use -1 para tentativas ilimitadas.
 * @property maxRetryDurationMs Tempo máximo (em ms) permitido desde a 1ª tentativa. Null = sem limite de tempo total.
 * @property minBackoffMs Tempo mínimo de espera após a 1ª falha (em ms).
 * @property maxBackoffMs Teto máximo do tempo de espera entre tentativas (em ms).
 * @property maxDoublings Número máximo de vezes que o backoff dobra exponencialmente antes de crescer linearmente.
 * @property nonRetryableStatusCodes Lista opcional de códigos HTTP (ex: [400, 404, 422]) que vão direto para a DLQ
 *   sem gastar retentativas (Fail-Fast). Padrão vazio `[]` preserva o comportamento estrito do GCP Cloud Tasks.
 * @property respectRetryAfterHeader Se true, quando o worker retorna `Retry-After` (ex: em HTTP 429 ou 503),
 *   usa `max(calculatedBackoff, retryAfterHeader)` como atraso até o próximo agendamento.
 */
@Serializable
data class RetryConfig(
    val maxAttempts: Int = 5,
    val maxRetryDurationMs: Long? = null,
    val minBackoffMs: Long = 1_000L,
    val maxBackoffMs: Long = 300_000L,
    val maxDoublings: Int = 4,
    val nonRetryableStatusCodes: List<Int> = emptyList(),
    val respectRetryAfterHeader: Boolean = true
) {
    init {
        require(maxAttempts == -1 || maxAttempts >= 1) { "maxAttempts deve ser -1 (ilimitado) ou >= 1" }
        require(maxRetryDurationMs == null || maxRetryDurationMs > 0) { "maxRetryDurationMs deve ser > 0 quando definido" }
        require(minBackoffMs >= 50L) { "minBackoffMs deve ser >= 50ms" }
        require(maxBackoffMs >= minBackoffMs) { "maxBackoffMs deve ser >= minBackoffMs" }
        require(maxDoublings >= 0) { "maxDoublings deve ser >= 0" }
    }
}

/**
 * Configuração do Circuit Breaker automático por fila.
 *
 * @property enabled Se true, monitora falhas consecutivas na fila.
 * @property failureThreshold Quantidade de falhas consecutivas que abrem o circuito (`CLOSED` -> `OPEN`).
 * @property openDurationMs Tempo (em ms) que o circuito permanece em `OPEN` antes de testar uma task em `HALF_OPEN`.
 */
@Serializable
data class CircuitBreakerConfig(
    val enabled: Boolean = true,
    val failureThreshold: Int = 5,
    val openDurationMs: Long = 15_000L
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold deve ser >= 1" }
        require(openDurationMs >= 500L) { "openDurationMs deve ser >= 500ms" }
    }
}

/**
 * Estado em tempo real do Circuit Breaker de uma fila.
 */
@Serializable
data class CircuitBreakerSnapshot(
    val state: CircuitBreakerState = CircuitBreakerState.CLOSED,
    val consecutiveFailures: Int = 0,
    val failureThreshold: Int = 5,
    val openUntilMs: Long? = null,
    val probeInFlight: Boolean = false
)

/**
 * Configuração de segurança Zero-Trust para autenticar e assinar requisições HTTP Push da fila.
 *
 * @property hmacSecret Chave secreta usada para assinar o payload com HMAC-SHA256 (`X-VortexMQ-Signature`).
 * @property bearerToken Token Bearer/OIDC opcional injetado automaticamente no header `Authorization`.
 */
@Serializable
data class PushAuthConfig(
    val hmacSecret: String? = null,
    val bearerToken: String? = null
)

/**
 * Configuração de Dead Letter Queue (DLQ) para quando uma task esgota todas as tentativas.
 *
 * @property webhookUrl Endpoint HTTP opcional que receberá um POST com o relatório completo da falha definitiva.
 */
@Serializable
data class DeadLetterConfig(
    val webhookUrl: String? = null
)

/**
 * Entidade principal de Fila (Queue).
 */
@Serializable
data class Queue(
    val name: String,
    val state: QueueState = QueueState.RUNNING,
    val rateLimits: RateLimits = RateLimits(),
    val retryConfig: RetryConfig = RetryConfig(),
    val circuitBreakerConfig: CircuitBreakerConfig = CircuitBreakerConfig(),
    val pushAuthConfig: PushAuthConfig = PushAuthConfig(),
    val deadLetterConfig: DeadLetterConfig = DeadLetterConfig(),
    val tombstoneTtlMs: Long = 3_600_000L, // 1 hora de janela de deduplicação por padrão
    val createdAtMs: Long,
    val updatedAtMs: Long
)

/**
 * Estatísticas consolidadas de uma fila (persistência + estado em memória do motor).
 */
@Serializable
data class QueueStats(
    val queueName: String,
    val scheduledCount: Long = 0,
    val dispatchingCount: Long = 0,
    val succeededCount: Long = 0,
    val deadLetterCount: Long = 0,
    val canceledCount: Long = 0,
    val inFlightCount: Int = 0,
    val availableTokens: Double = 0.0,
    val nextScheduledAtMs: Long? = null,
    val circuitBreaker: CircuitBreakerSnapshot = CircuitBreakerSnapshot()
)
