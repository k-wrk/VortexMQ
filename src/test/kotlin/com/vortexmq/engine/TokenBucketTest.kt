package com.vortexmq.engine

import com.vortexmq.domain.model.RateLimits
import kotlin.test.Test
import kotlin.test.assertEquals

class TokenBucketTest {

    @Test
    fun `deve consumir burst inicial imediatamente e calcular waitMs exato quando esgotado`() {
        // Taxa: 2 tokens/segundo (1 token a cada 500ms), Burst máximo = 2 tokens
        val bucket = TokenBucket(
            rateLimits = RateLimits(
                maxDispatchesPerSecond = 2.0,
                maxBurstSize = 2,
                maxConcurrentDispatches = 5
            ),
            initialTimeMs = 10_000L
        )

        // Consome os 2 tokens do burst inicial em t = 10_000ms
        assertEquals(0L, bucket.tryAcquireOrWaitMs(10_000L))
        assertEquals(0L, bucket.tryAcquireOrWaitMs(10_000L))

        // No mesmo milissegundo (0 tokens restantes), faltam 500ms para o próximo token
        assertEquals(500L, bucket.tryAcquireOrWaitMs(10_000L))

        // Avança 200ms (t = 10_200ms -> 0.4 tokens acumulados): faltam 300ms
        assertEquals(300L, bucket.tryAcquireOrWaitMs(10_200L))

        // Avança mais 300ms (t = 10_500ms -> 1.0 token acumulado): consome imediatamente!
        assertEquals(0L, bucket.tryAcquireOrWaitMs(10_500L))
    }
}
