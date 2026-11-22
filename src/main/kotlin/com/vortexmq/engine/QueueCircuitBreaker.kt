package com.vortexmq.engine

import com.vortexmq.domain.model.CircuitBreakerConfig
import com.vortexmq.domain.model.CircuitBreakerSnapshot
import com.vortexmq.domain.model.CircuitBreakerState

/**
 * Resultado da tentativa de adquirir permissão de disparo junto ao Circuit Breaker da fila.
 */
sealed class CircuitPermission {
    /** Fluxo liberado (`CLOSED` ou tarefa de sonda única em `HALF_OPEN`). */
    data class Allowed(val isProbe: Boolean) : CircuitPermission()

    /** Disparo bloqueado pelo Circuit Breaker (`OPEN` ou aguardando retorno da sonda em `HALF_OPEN`). */
    data class Blocked(val waitMs: Long, val state: CircuitBreakerState) : CircuitPermission()
}

/**
 * Implementação thread-safe da máquina de estados do **Circuit Breaker por Fila** (`CLOSED` -> `OPEN` -> `HALF_OPEN`).
 *
 * ### Por que combinar Circuit Breaker com Exponential Backoff?
 * - **Exponential Backoff** atua no escopo de **uma Task individual** (espaçando as retentativas daquela task).
 * - **Circuit Breaker** atua no escopo da **Fila inteira / Serviço de Destino**:
 *   Se você tem 500 tasks prontas para agora e o worker de destino sofreu uma queda total de banco de dados,
 *   sem Circuit Breaker o Dispatcher enviaria as 500 tasks, todas falhariam e gastariam tentativa #1, #2, etc.
 *   Com o Circuit Breaker (`failureThreshold = 5`), após as 5 primeiras falhas consecutivas o circuito **abre (`OPEN`)**
 *   por `openDurationMs`, protegendo as outras 495 tasks na fila (elas permanecem `SCHEDULED` sem gastar tentativas!).
 *   Ao expirar `openDurationMs`, o circuito entra em **`HALF_OPEN`** e libera **apenas 1 task de sonda (`isProbe = true`)**:
 *   - Se a sonda retornar HTTP `200..299`, o circuito fecha (`CLOSED`) e libera o fluxo normal.
 *   - Se a sonda falhar, o circuito volta imediatamente para `OPEN` por mais `openDurationMs`.
 */
class QueueCircuitBreaker(
    initialConfig: CircuitBreakerConfig
) {
    private val lock = Any()

    private var config: CircuitBreakerConfig = initialConfig
    private var state: CircuitBreakerState = CircuitBreakerState.CLOSED
    private var consecutiveFailures: Int = 0
    private var openUntilMs: Long? = null
    private var probeInFlight: Boolean = false

    /**
     * Verifica se o Dispatcher pode retirar uma nova task da fila para disparo.
     */
    fun tryAcquirePermission(nowMs: Long = System.currentTimeMillis()): CircuitPermission = synchronized(lock) {
        if (!config.enabled) {
            return CircuitPermission.Allowed(isProbe = false)
        }

        when (state) {
            CircuitBreakerState.CLOSED -> {
                CircuitPermission.Allowed(isProbe = false)
            }

            CircuitBreakerState.OPEN -> {
                val until = openUntilMs ?: nowMs
                if (nowMs >= until) {
                    // Cooldown do OPEN terminou -> transita para HALF_OPEN e permite exatamente 1 sonda
                    state = CircuitBreakerState.HALF_OPEN
                    openUntilMs = null
                    probeInFlight = true
                    CircuitPermission.Allowed(isProbe = true)
                } else {
                    val remainingMs = (until - nowMs).coerceAtLeast(50L)
                    CircuitPermission.Blocked(waitMs = remainingMs, state = CircuitBreakerState.OPEN)
                }
            }

            CircuitBreakerState.HALF_OPEN -> {
                if (!probeInFlight) {
                    probeInFlight = true
                    CircuitPermission.Allowed(isProbe = true)
                } else {
                    // Já existe uma task de sonda em voo; demais tasks aguardam o veredito da sonda
                    CircuitPermission.Blocked(waitMs = 500L, state = CircuitBreakerState.HALF_OPEN)
                }
            }
        }
    }

    /**
     * Registra o sucesso (HTTP 2xx) de um disparo.
     * @return `true` se o circuito transitou de `HALF_OPEN`/`OPEN` para `CLOSED`.
     */
    fun recordSuccess(): Boolean = synchronized(lock) {
        val transitionedToClosed = (state != CircuitBreakerState.CLOSED)
        state = CircuitBreakerState.CLOSED
        consecutiveFailures = 0
        openUntilMs = null
        probeInFlight = false
        transitionedToClosed
    }

    /**
     * Registra a falha de um disparo.
     * @return `true` se essa falha acabou de abrir (`OPEN`) o circuito.
     */
    fun recordFailure(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        if (!config.enabled) {
            return false
        }

        consecutiveFailures++
        probeInFlight = false

        if (state == CircuitBreakerState.HALF_OPEN || consecutiveFailures >= config.failureThreshold) {
            val wasAlreadyOpen = (state == CircuitBreakerState.OPEN)
            state = CircuitBreakerState.OPEN
            openUntilMs = nowMs + config.openDurationMs
            return !wasAlreadyOpen
        }

        return false
    }

    /**
     * Reseta manualmente o Circuit Breaker para `CLOSED`.
     */
    fun reset() = synchronized(lock) {
        state = CircuitBreakerState.CLOSED
        consecutiveFailures = 0
        openUntilMs = null
        probeInFlight = false
    }

    fun updateConfig(newConfig: CircuitBreakerConfig) = synchronized(lock) {
        config = newConfig
        if (!newConfig.enabled) {
            reset()
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): CircuitBreakerSnapshot = synchronized(lock) {
        // Se estava OPEN e o tempo já passou, reflete visualmente que está pronto para HALF_OPEN
        val effectiveState = if (state == CircuitBreakerState.OPEN && openUntilMs != null && nowMs >= openUntilMs!!) {
            CircuitBreakerState.HALF_OPEN
        } else {
            state
        }
        CircuitBreakerSnapshot(
            state = effectiveState,
            consecutiveFailures = consecutiveFailures,
            failureThreshold = config.failureThreshold,
            openUntilMs = openUntilMs,
            probeInFlight = probeInFlight
        )
    }
}
