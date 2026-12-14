package com.vortexmq.port

import com.vortexmq.domain.model.CircuitBreakerConfig
import com.vortexmq.domain.model.DeadLetterConfig
import com.vortexmq.domain.model.PushAuthConfig
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.RateLimits
import com.vortexmq.domain.model.RetryConfig

/**
 * Porta de Saída (Outbound Port) para persistência de Filas (Queues).
 * Isola o motor de execução e a camada de domínio de detalhes do SQLite/Exposed.
 */
interface QueueRepository {
    fun create(queue: Queue): Queue
    fun findByName(name: String): Queue?
    fun findAll(): List<Queue>
    fun updateConfig(
        name: String,
        rateLimits: RateLimits? = null,
        retryConfig: RetryConfig? = null,
        circuitBreakerConfig: CircuitBreakerConfig? = null,
        pushAuthConfig: PushAuthConfig? = null,
        deadLetterConfig: DeadLetterConfig? = null,
        tombstoneTtlMs: Long? = null,
        nowMs: Long
    ): Queue?
    fun updateState(name: String, state: QueueState, nowMs: Long): Queue?
    fun delete(name: String): Boolean
}
