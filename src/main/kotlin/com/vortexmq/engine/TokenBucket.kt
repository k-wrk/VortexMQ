package com.vortexmq.engine

import com.vortexmq.domain.model.RateLimits
import kotlin.math.ceil
import kotlin.math.min

/**
 * Implementação matemática de um **Token Bucket Contínuo (Lazy Evaluation)** por fila.
 *
 * ### Conceito Arquitetural
 * Em vez de criar uma thread/coroutine separada para depositar tokens a cada X milissegundos,
 * calculamos a quantidade de tokens acumulados sob demanda sempre que uma operação consulta o balde:
 *
 * ```
 * tokens = min(maxBurstSize, storedTokens + ((nowMs - lastRefillMs) / 1000.0) * maxDispatchesPerSecond)
 * ```
 *
 * - Se `tokens >= 1.0`, consumimos `1.0` token imediatamente e retornamos `waitMs = 0`.
 * - Se `tokens < 1.0`, calculamos em quantos milissegundos exatos o balde acumulará `1.0` token:
 *   `waitMs = ceil(((1.0 - tokens) / maxDispatchesPerSecond) * 1000.0)`
 *   Isso permite que o Scheduler durma exatamente o tempo necessário sem *busy-wait*.
 */
class TokenBucket(
    rateLimits: RateLimits,
    initialTimeMs: Long = System.currentTimeMillis()
) {
    private val lock = Any()

    private var ratePerSecond: Double = rateLimits.maxDispatchesPerSecond
    private var maxBurst: Double = rateLimits.maxBurstSize.toDouble()
    private var availableTokens: Double = rateLimits.maxBurstSize.toDouble()
    private var lastRefillTimeMs: Long = initialTimeMs

    /**
     * Tenta consumir 1 token imediatamente.
     * @return `0L` se o token foi consumido com sucesso, ou o tempo em milissegundos (`> 0L`)
     *         que o chamador precisa aguardar até que 1 token esteja disponível.
     */
    fun tryAcquireOrWaitMs(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        refillLocked(nowMs)
        if (availableTokens >= 1.0) {
            availableTokens -= 1.0
            return 0L
        }
        val missingTokens = 1.0 - availableTokens
        val waitSeconds = missingTokens / ratePerSecond
        return ceil(waitSeconds * 1000.0).toLong().coerceAtLeast(1L)
    }

    /**
     * Consulta quantos tokens estão disponíveis neste instante (sem consumir).
     */
    fun peekAvailableTokens(nowMs: Long = System.currentTimeMillis()): Double = synchronized(lock) {
        refillLocked(nowMs)
        availableTokens
    }

    /**
     * Atualiza dinamicamente a taxa e a capacidade de burst da fila em tempo real.
     */
    fun updateRateLimits(newLimits: RateLimits, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        refillLocked(nowMs)
        ratePerSecond = newLimits.maxDispatchesPerSecond
        maxBurst = newLimits.maxBurstSize.toDouble()
        availableTokens = min(availableTokens, maxBurst)
    }

    private fun refillLocked(nowMs: Long) {
        val elapsedMs = (nowMs - lastRefillTimeMs).coerceAtLeast(0L)
        if (elapsedMs > 0L) {
            val generatedTokens = (elapsedMs / 1000.0) * ratePerSecond
            availableTokens = min(maxBurst, availableTokens + generatedTokens)
            lastRefillTimeMs = nowMs
        }
    }
}
