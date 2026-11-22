package com.vortexmq.domain.policy

import com.vortexmq.domain.model.RetryConfig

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
        val retryIndex: Int
    ) : RetryDecision()

    /** A tentativa falhou e esgotou `maxAttempts` ou `maxRetryDurationMs` -> vai para Dead Letter Queue (DLQ). */
    data class MoveToDeadLetter(
        val reason: String
    ) : RetryDecision()
}

/**
 * Avalia o resultado de uma tentativa de execução segundo o comportamento estrito do GCP Cloud Tasks:
 * - Qualquer código HTTP `200..299` é considerado sucesso.
 * - Qualquer código fora de `200..299` (incluindo `4xx` e `5xx`) ou falha de transporte/timeout sofre retry
 *   até atingir `maxAttempts` ou `maxRetryDurationMs`.
 */
object RetryPolicyEvaluator {

    fun isHttpSuccess(statusCode: Int?): Boolean {
        return statusCode != null && statusCode in 200..299
    }

    /**
     * Determina o destino da task após o término de uma tentativa.
     *
     * @param retryConfig Configuração da fila.
     * @param statusCode Código HTTP retornado (null se timeout ou erro de conexão).
     * @param currentAttemptCount Número de tentativas já realizadas no ciclo atual (após incrementar a tentativa atual).
     * @param firstAttemptAtMs Timestamp da 1ª tentativa da task.
     * @param nowMs Timestamp atual.
     * @param jitterRatio Jitter opcional para cálculo do próximo scheduleTime.
     */
    fun evaluate(
        retryConfig: RetryConfig,
        statusCode: Int?,
        currentAttemptCount: Int,
        firstAttemptAtMs: Long,
        nowMs: Long,
        jitterRatio: Double = 0.0
    ): RetryDecision {
        if (isHttpSuccess(statusCode)) {
            return RetryDecision.Succeeded
        }

        // 1. Verifica limite de tentativas (maxAttempts != -1)
        if (retryConfig.maxAttempts != -1 && currentAttemptCount >= retryConfig.maxAttempts) {
            return RetryDecision.MoveToDeadLetter(
                reason = "Limite máximo de tentativas atingido ($currentAttemptCount/${retryConfig.maxAttempts})"
            )
        }

        // 2. Verifica limite de duração total de retries (maxRetryDurationMs)
        val maxDuration = retryConfig.maxRetryDurationMs
        val elapsedSinceFirstAttempt = (nowMs - firstAttemptAtMs).coerceAtLeast(0L)
        if (maxDuration != null && elapsedSinceFirstAttempt >= maxDuration) {
            return RetryDecision.MoveToDeadLetter(
                reason = "Tempo máximo de retentativas excedido (${elapsedSinceFirstAttempt}ms >= ${maxDuration}ms)"
            )
        }

        // 3. Calcula o próximo agendamento usando Exponential Backoff de Duas Fases
        val retryIndex = (currentAttemptCount - 1).coerceAtLeast(0)
        val delayMs = BackoffCalculator.calculateDelayMs(
            retryConfig = retryConfig,
            retryIndex = retryIndex,
            jitterRatio = jitterRatio
        )

        return RetryDecision.ScheduleRetry(
            nextScheduleTimeMs = nowMs + delayMs,
            delayMs = delayMs,
            retryIndex = retryIndex
        )
    }
}
