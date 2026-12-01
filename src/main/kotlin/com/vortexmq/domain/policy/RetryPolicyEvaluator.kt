package com.vortexmq.domain.policy

import com.vortexmq.domain.model.RetryConfig
import kotlin.math.max

/**
 * Decisão tomada pelo avaliador de políticas após a conclusão de uma tentativa HTTP.
 */
sealed class RetryDecision {
    /** A tentativa teve sucesso (HTTP 200..299). */
    data object Succeeded : RetryDecision()

    /** A tentativa falhou, mas ainda há orçamento de retry disponível. */
    data class ScheduleRetry(
        val nextScheduleTimeMs: Long,
        val delayMs: Long,
        val retryIndex: Int,
        val honoredRetryAfterHeader: Boolean = false
    ) : RetryDecision()

    /**
     * A tentativa falhou e esgotou `maxAttempts`, `maxRetryDurationMs` ou retornou um código
     * listado em `nonRetryableStatusCodes` (Fail-Fast) -> vai para Dead Letter Queue (DLQ).
     */
    data class MoveToDeadLetter(
        val reason: String
    ) : RetryDecision()
}

/**
 * Avalia o resultado de uma tentativa de execução combinando:
 * 1. **Regra de Sucesso HTTP**: Qualquer código `200..299` é sucesso.
 * 2. **Fail-Fast Opcional (`nonRetryableStatusCodes`)**: Se o código HTTP estiver na lista de códigos não-retentáveis
 *    da fila (ex: `400, 404, 422`), move imediatamente para `DEAD_LETTER` sem desperdiçar tentativas.
 * 3. **Limites de Orçamento (`maxAttempts` e `maxRetryDurationMs`)**: Se esgotados, move para `DEAD_LETTER`.
 * 4. **Backpressure Cooperativo (`Retry-After` Header)**: Se o worker retornou o header HTTP `Retry-After`
 *    (comum em `HTTP 429 Too Many Requests` ou `HTTP 503 Service Unavailable`) e `respectRetryAfterHeader == true`,
 *    o atraso respeita `max(calculatedBackoffMs, retryAfterMs)`.
 */
object RetryPolicyEvaluator {

    fun isHttpSuccess(statusCode: Int?): Boolean {
        return statusCode != null && statusCode in 200..299
    }

    fun evaluate(
        retryConfig: RetryConfig,
        statusCode: Int?,
        currentAttemptCount: Int,
        firstAttemptAtMs: Long,
        nowMs: Long,
        jitterRatio: Double = 0.0,
        retryAfterMs: Long? = null
    ): RetryDecision {
        if (isHttpSuccess(statusCode)) {
            return RetryDecision.Succeeded
        }

        // 1. Verifica Fail-Fast (nonRetryableStatusCodes)
        if (statusCode != null && retryConfig.nonRetryableStatusCodes.contains(statusCode)) {
            return RetryDecision.MoveToDeadLetter(
                reason = "Fail-Fast: código HTTP $statusCode está configurado em nonRetryableStatusCodes (${retryConfig.nonRetryableStatusCodes})"
            )
        }

        // 2. Verifica limite de tentativas (maxAttempts != -1)
        if (retryConfig.maxAttempts != -1 && currentAttemptCount >= retryConfig.maxAttempts) {
            return RetryDecision.MoveToDeadLetter(
                reason = "Limite máximo de tentativas atingido ($currentAttemptCount/${retryConfig.maxAttempts})"
            )
        }

        // 3. Verifica limite de duração total de retries (maxRetryDurationMs)
        val maxDuration = retryConfig.maxRetryDurationMs
        val elapsedSinceFirstAttempt = (nowMs - firstAttemptAtMs).coerceAtLeast(0L)
        if (maxDuration != null && elapsedSinceFirstAttempt >= maxDuration) {
            return RetryDecision.MoveToDeadLetter(
                reason = "Tempo máximo de retentativas excedido (${elapsedSinceFirstAttempt}ms >= ${maxDuration}ms)"
            )
        }

        // 4. Calcula o próximo agendamento usando Exponential Backoff de Duas Fases + Retry-After cooperativo
        val retryIndex = (currentAttemptCount - 1).coerceAtLeast(0)
        val calculatedBackoffMs = BackoffCalculator.calculateDelayMs(
            retryConfig = retryConfig,
            retryIndex = retryIndex,
            jitterRatio = jitterRatio
        )

        val honoredRetryAfter = retryConfig.respectRetryAfterHeader &&
            retryAfterMs != null &&
            retryAfterMs > calculatedBackoffMs

        val effectiveDelayMs = if (honoredRetryAfter) {
            max(calculatedBackoffMs, retryAfterMs!!).coerceAtMost(retryConfig.maxBackoffMs)
        } else {
            calculatedBackoffMs
        }

        return RetryDecision.ScheduleRetry(
            nextScheduleTimeMs = nowMs + effectiveDelayMs,
            delayMs = effectiveDelayMs,
            retryIndex = retryIndex,
            honoredRetryAfterHeader = honoredRetryAfter
        )
    }
}
