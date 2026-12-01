package com.vortexmq.domain.policy

import kotlin.random.Random

/**
 * Implementa geração e propagação de **W3C Trace Context (`traceparent`)** para Distributed Tracing assíncrono.
 *
 * ### O Problema Arquitetural do Tracing Assíncrono
 * Em chamadas síncronas REST, o `trace-id` passa direto do serviço A para o serviço B.
 * Mas em uma fila de tasks agendadas (como o Cloud Tasks / VortexMQ), o Serviço Produtor cria a task em `t = 0`,
 * e o disparo HTTP para o Worker só acontece em `t = +15 minutos` (ou após 3 retentativas).
 *
 * Para manter a correlação ponta a ponta (observabilidade distribuída):
 * 1. Na **Ingestão**, o VortexMQ captura o header `traceparent` do produtor (ou gera um novo `00-{traceId}-{spanId}-01`)
 *    e persiste no banco junto com a `Task`.
 * 2. Em **Cada Tentativa de Disparo HTTP**, o VortexMQ preserva o `traceId` original (32 hex chars) e gera um novo
 *    `spanId` filho (16 hex chars) exclusivo para aquela tentativa, injetando `traceparent` e `X-VortexMQ-Trace-Id`.
 */
object TraceContext {

    private val TRACEPARENT_REGEX = Regex("^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$")

    /**
     * Valida um header `traceparent` recebido ou gera um novo W3C Trace Context válido.
     */
    fun normalizeOrCreate(incomingTraceparent: String?): String {
        val candidate = incomingTraceparent?.trim()?.lowercase()
        if (candidate != null && TRACEPARENT_REGEX.matches(candidate)) {
            return candidate
        }
        val traceId = randomHex(32)
        val spanId = randomHex(16)
        return "00-$traceId-$spanId-01"
    }

    /**
     * Extrai o `traceId` (32 caracteres hexadecimais) de um `traceparent`.
     */
    fun extractTraceId(traceparent: String): String {
        val match = TRACEPARENT_REGEX.matchEntire(traceparent.trim().lowercase())
        return match?.groupValues?.get(1) ?: randomHex(32)
    }

    /**
     * Cria um novo `traceparent` filho para uma tentativa específica de disparo HTTP,
     * mantendo o mesmo `traceId` da ingestão e gerando um novo `spanId`.
     */
    fun createChildAttemptSpan(parentTraceparent: String): String {
        val traceId = extractTraceId(parentTraceparent)
        val childSpanId = randomHex(16)
        return "00-$traceId-$childSpanId-01"
    }

    private fun randomHex(length: Int): String {
        val bytes = Random.Default.nextBytes(length / 2)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        // Garante que nunca seja tudo zero (inválido pela spec W3C)
        return if (hex.all { it == '0' }) "a" + hex.drop(1) else hex
    }
}
