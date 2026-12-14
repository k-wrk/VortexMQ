package com.vortexmq.domain.policy

import com.vortexmq.domain.model.RetryConfig
import kotlinx.serialization.Serializable
import kotlin.math.min
import kotlin.random.Random

/**
 * Representa um ponto da curva de retentativa (usado para simulação e visualização arquitetural no Dashboard).
 */
@Serializable
data class BackoffStepPreview(
    val retryIndex: Int,
    val attemptNumber: Int,
    val phase: String,
    val baseDelayMs: Long
)

/**
 * Implementa o algoritmo exato de Exponential Backoff de Duas Fases do Google Cloud Tasks:
 *
 * 1. **Fase Exponencial** (enquanto `retryIndex <= maxDoublings`):
 *    O atraso dobra a cada tentativa falha:
 *    `delay = min(maxBackoffMs, minBackoffMs * 2^retryIndex)`
 *
 * 2. **Fase Linear** (quando `retryIndex > maxDoublings`):
 *    Após atingir `maxDoublings`, o passo estabiliza em `step = minBackoffMs * 2^maxDoublings`
 *    e cresce linearmente:
 *    `delay = min(maxBackoffMs, (retryIndex - maxDoublings + 1) * step)`
 *
 * 3. **Jitter (Opcional)**:
 *    Adiciona variação controlada para evitar o efeito *Thundering Herd* (sincronização de falhas em massa).
 */
object BackoffCalculator {

    /**
     * Calcula o atraso (em milissegundos) antes da próxima tentativa.
     *
     * @param retryConfig Configuração de retry da fila.
     * @param retryIndex Índice da retentativa (0 = logo após a 1ª execução falhar, 1 = após a 2ª falhar, etc.).
     * @param jitterRatio Fração máxima de jitter simétrico (ex: 0.0 = determinístico, 0.1 = ±10%).
     */
    fun calculateDelayMs(
        retryConfig: RetryConfig,
        retryIndex: Int,
        jitterRatio: Double = 0.0,
        random: Random = Random.Default
    ): Long {
        require(retryIndex >= 0) { "retryIndex deve ser >= 0" }

        val minBackoff = retryConfig.minBackoffMs
        val maxBackoff = retryConfig.maxBackoffMs
        val maxDoublings = retryConfig.maxDoublings.coerceAtMost(30) // Evita overflow em bit-shift

        val baseDelay = if (retryIndex <= maxDoublings) {
            val multiplier = 1L shl retryIndex
            saturatingMultiply(minBackoff, multiplier)
        } else {
            val maxExponentialStep = saturatingMultiply(minBackoff, 1L shl maxDoublings)
            val linearFactor = (retryIndex - maxDoublings + 1).toLong()
            saturatingMultiply(maxExponentialStep, linearFactor)
        }.coerceIn(minBackoff, maxBackoff)

        if (jitterRatio <= 0.0) {
            return baseDelay
        }

        val clampedJitter = jitterRatio.coerceIn(0.0, 0.5)
        val delta = (baseDelay * clampedJitter).toLong()
        if (delta == 0L) return baseDelay

        val offset = random.nextLong(-delta, delta + 1)
        return (baseDelay + offset).coerceIn(minBackoff, maxBackoff)
    }

    /**
     * Gera a projeção passo a passo da curva de Backoff para exibição no Dashboard e inspeção arquitetural.
     */
    fun previewSchedule(retryConfig: RetryConfig, maxPreviewSteps: Int = 12): List<BackoffStepPreview> {
        val totalAttempts = if (retryConfig.maxAttempts > 0) {
            retryConfig.maxAttempts - 1 // Número de retries após a 1ª tentativa
        } else {
            maxPreviewSteps
        }.coerceIn(0, maxPreviewSteps)

        return (0 until totalAttempts).map { retryIndex ->
            val phase = if (retryIndex <= retryConfig.maxDoublings) "EXPONENTIAL" else "LINEAR"
            BackoffStepPreview(
                retryIndex = retryIndex,
                attemptNumber = retryIndex + 2, // A tentativa 1 é a inicial; retryIndex 0 agenda a tentativa 2
                phase = phase,
                baseDelayMs = calculateDelayMs(retryConfig, retryIndex, jitterRatio = 0.0)
            )
        }
    }

    private fun saturatingMultiply(a: Long, b: Long): Long {
        if (a == 0L || b == 0L) return 0L
        val result = a * b
        return if (result / a != b || result < 0L) Long.MAX_VALUE else result
    }
}
