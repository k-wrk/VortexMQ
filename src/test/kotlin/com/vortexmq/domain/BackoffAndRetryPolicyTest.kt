package com.vortexmq.domain

import com.vortexmq.domain.model.RetryConfig
import com.vortexmq.domain.policy.BackoffCalculator
import com.vortexmq.domain.policy.RetryDecision
import com.vortexmq.domain.policy.RetryPolicyEvaluator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BackoffAndRetryPolicyTest {

    @Test
    fun `deve calcular Exponential Backoff na Fase 1 (ate maxDoublings) e Linear na Fase 2`() {
        // minBackoff = 1000ms (1s), maxDoublings = 3, maxBackoff = 50000ms (50s)
        // Fase Exponencial (retryIndex 0..3):
        //   retryIndex 0 -> 1000 * 2^0 = 1000ms
        //   retryIndex 1 -> 1000 * 2^1 = 2000ms
        //   retryIndex 2 -> 1000 * 2^2 = 4000ms
        //   retryIndex 3 -> 1000 * 2^3 = 8000ms (atingiu maxDoublings = 3, passo = 8000ms)
        // Fase Linear (retryIndex > 3):
        //   retryIndex 4 -> (4 - 3 + 1) * 8000 = 16000ms
        //   retryIndex 5 -> (5 - 3 + 1) * 8000 = 24000ms
        //   retryIndex 6 -> (6 - 3 + 1) * 8000 = 32000ms
        val config = RetryConfig(
            maxAttempts = 10,
            minBackoffMs = 1_000L,
            maxBackoffMs = 50_000L,
            maxDoublings = 3
        )

        assertEquals(1_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 0))
        assertEquals(2_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 1))
        assertEquals(4_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 2))
        assertEquals(8_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 3))

        // Transição para crescimento linear (+8000ms por tentativa em vez de dobrar para 16s -> 32s -> 64s)
        assertEquals(16_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 4))
        assertEquals(24_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 5))
        assertEquals(32_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 6))

        // Respeita o teto maxBackoffMs = 50000ms
        assertEquals(50_000L, BackoffCalculator.calculateDelayMs(config, retryIndex = 10))
    }

    @Test
    fun `comportamento estrito GCP Cloud Tasks - qualquer status fora de 2xx faz retry ate maxAttempts`() {
        val config = RetryConfig(
            maxAttempts = 3,
            minBackoffMs = 500L,
            maxBackoffMs = 10_000L,
            maxDoublings = 2
        )
        val t0 = 1_000_000L

        // HTTP 200 -> Sucesso
        val okDecision = RetryPolicyEvaluator.evaluate(
            retryConfig = config,
            statusCode = 200,
            currentAttemptCount = 1,
            firstAttemptAtMs = t0,
            nowMs = t0 + 100
        )
        assertIs<RetryDecision.Succeeded>(okDecision)

        // HTTP 400 (4xx também faz retry no modo estrito do Cloud Tasks!) na 1ª tentativa -> ScheduleRetry (+500ms)
        val firstFail = RetryPolicyEvaluator.evaluate(
            retryConfig = config,
            statusCode = 400,
            currentAttemptCount = 1,
            firstAttemptAtMs = t0,
            nowMs = t0 + 100,
            jitterRatio = 0.0
        )
        assertIs<RetryDecision.ScheduleRetry>(firstFail)
        assertEquals(500L, firstFail.delayMs)

        // HTTP 503 na 2ª tentativa -> ScheduleRetry (+1000ms)
        val secondFail = RetryPolicyEvaluator.evaluate(
            retryConfig = config,
            statusCode = 503,
            currentAttemptCount = 2,
            firstAttemptAtMs = t0,
            nowMs = t0 + 700,
            jitterRatio = 0.0
        )
        assertIs<RetryDecision.ScheduleRetry>(secondFail)
        assertEquals(1_000L, secondFail.delayMs)

        // Falha na 3ª tentativa (atingiu maxAttempts = 3) -> MoveToDeadLetter
        val thirdFail = RetryPolicyEvaluator.evaluate(
            retryConfig = config,
            statusCode = 503,
            currentAttemptCount = 3,
            firstAttemptAtMs = t0,
            nowMs = t0 + 1_800,
            jitterRatio = 0.0
        )
        assertIs<RetryDecision.MoveToDeadLetter>(thirdFail)
        assertTrue(thirdFail.reason.contains("3/3"))
    }
}
