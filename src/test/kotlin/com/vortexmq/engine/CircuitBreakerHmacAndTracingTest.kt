package com.vortexmq.engine

import com.vortexmq.domain.model.CircuitBreakerConfig
import com.vortexmq.domain.model.CircuitBreakerState
import com.vortexmq.domain.policy.HmacSigner
import com.vortexmq.domain.policy.TraceContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CircuitBreakerHmacAndTracingTest {

    @Test
    fun `deve transitar Circuit Breaker entre CLOSED, OPEN e HALF_OPEN com task unica de sonda`() {
        val cb = QueueCircuitBreaker(
            CircuitBreakerConfig(
                enabled = true,
                failureThreshold = 3,
                openDurationMs = 10_000L
            )
        )
        val t0 = 50_000L

        // Inicialmente CLOSED
        assertEquals(CircuitBreakerState.CLOSED, cb.snapshot(t0).state)
        val perm1 = cb.tryAcquirePermission(t0)
        assertIs<CircuitPermission.Allowed>(perm1)
        assertFalse(perm1.isProbe)

        // 3 falhas consecutivas devem abrir o circuito (OPEN)
        assertFalse(cb.recordFailure(t0))
        assertFalse(cb.recordFailure(t0 + 100))
        assertTrue(cb.recordFailure(t0 + 200)) // 3ª falha -> Tripped to OPEN!
        assertEquals(CircuitBreakerState.OPEN, cb.snapshot(t0 + 200).state)

        // Durante os 10.000ms de openDurationMs, qualquer tentativa é bloqueada
        val blocked = cb.tryAcquirePermission(t0 + 5_000L)
        assertIs<CircuitPermission.Blocked>(blocked)
        assertEquals(CircuitBreakerState.OPEN, blocked.state)
        assertEquals(5_200L, blocked.waitMs)

        // Após expirar openDurationMs (t0 + 200 + 10_000 = t0 + 10_200), entra em HALF_OPEN e libera 1 sonda
        val probePerm = cb.tryAcquirePermission(t0 + 10_200L)
        assertIs<CircuitPermission.Allowed>(probePerm)
        assertTrue(probePerm.isProbe)
        assertEquals(CircuitBreakerState.HALF_OPEN, cb.snapshot(t0 + 10_200L).state)

        // Enquanto a sonda está em voo, uma 2ª task concorrente é bloqueada
        val secondWhileProbing = cb.tryAcquirePermission(t0 + 10_250L)
        assertIs<CircuitPermission.Blocked>(secondWhileProbing)
        assertEquals(CircuitBreakerState.HALF_OPEN, secondWhileProbing.state)

        // Se a sonda falhar em HALF_OPEN -> volta imediatamente para OPEN!
        assertTrue(cb.recordFailure(t0 + 10_300L))
        assertEquals(CircuitBreakerState.OPEN, cb.snapshot(t0 + 10_300L).state)

        // Avança mais 10.000ms -> nova sonda em HALF_OPEN -> agora a sonda sucede (200 OK) -> volta para CLOSED!
        val probePerm2 = cb.tryAcquirePermission(t0 + 20_300L)
        assertIs<CircuitPermission.Allowed>(probePerm2)
        assertTrue(probePerm2.isProbe)

        assertTrue(cb.recordSuccess())
        assertEquals(CircuitBreakerState.CLOSED, cb.snapshot(t0 + 20_350L).state)
        assertEquals(0, cb.snapshot(t0 + 20_350L).consecutiveFailures)
    }

    @Test
    fun `deve assinar e validar payload com HMAC-SHA256 e rejeitar adulteracao ou replay antigo`() {
        val secret = "vortex-super-secret-key"
        val t0 = 1_700_000_000_000L
        val taskId = "payments:order-55"
        val body = """{"orderId":55,"amount":99.90}"""

        val header = HmacSigner.buildSignatureHeader(secret, t0, taskId, body)
        assertTrue(header.startsWith("t=$t0,v1="))

        // 1. Assinatura íntegra e dentro da janela de tempo -> VÁLIDA
        assertTrue(
            HmacSigner.verifySignatureHeader(
                secret = secret,
                signatureHeader = header,
                taskId = taskId,
                body = body,
                nowMs = t0 + 5_000L
            )
        )

        // 2. Payload adulterado em trânsito (ex: valor alterado para 9999.90) -> INVÁLIDA
        assertFalse(
            HmacSigner.verifySignatureHeader(
                secret = secret,
                signatureHeader = header,
                taskId = taskId,
                body = """{"orderId":55,"amount":9999.90}""",
                nowMs = t0 + 5_000L
            )
        )

        // 3. Ataque de Replay (mesma assinatura reenviada 10 minutos depois, fora do maxSkewMs de 5 min) -> INVÁLIDA
        assertFalse(
            HmacSigner.verifySignatureHeader(
                secret = secret,
                signatureHeader = header,
                taskId = taskId,
                body = body,
                nowMs = t0 + 600_000L,
                maxSkewMs = 300_000L
            )
        )
    }

    @Test
    fun `deve propagar W3C traceparent preservando traceId e gerando novo spanId filho por tentativa`() {
        val parent = TraceContext.normalizeOrCreate("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", parent)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", TraceContext.extractTraceId(parent))

        val childAttempt1 = TraceContext.createChildAttemptSpan(parent)
        val childAttempt2 = TraceContext.createChildAttemptSpan(parent)

        // Mesmo traceId de 32 chars da ingestão original
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", TraceContext.extractTraceId(childAttempt1))
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", TraceContext.extractTraceId(childAttempt2))

        // Mas spanIds distintos para cada tentativa HTTP
        assertNotEquals(parent, childAttempt1)
        assertNotEquals(childAttempt1, childAttempt2)
    }
}
