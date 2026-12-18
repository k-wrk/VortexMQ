package com.vortexmq.api.routes

import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.engine.VortexEventHub
import com.vortexmq.engine.VortexMetricsRegistry
import com.vortexmq.port.QueueRepository
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.cacheControl
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

fun Route.observabilityRoutes(
    queueRepository: QueueRepository,
    schedulerEngine: TaskSchedulerEngine
) {
    val json = Json { encodeDefaults = true }

    // 1. Endpoint padrão Prometheus Text Exposition Format (/metrics)
    get("/metrics") {
        val queuesWithStats = queueRepository.findAll().map { q ->
            q to schedulerEngine.getEnrichedQueueStats(q)
        }
        val prometheusBody = VortexMetricsRegistry.toPrometheusText(queuesWithStats)
        call.respondText(
            text = prometheusBody,
            contentType = ContentType.parse("text/plain; version=0.0.4; charset=utf-8"),
            status = HttpStatusCode.OK
        )
    }

    // 2. Endpoint JSON de métricas agregadas (/api/v1/metrics)
    get("/api/v1/metrics") {
        call.respond(HttpStatusCode.OK, VortexMetricsRegistry.snapshot())
    }

    // 2b. Windowed metric series for sparklines and failure-rate trends
    get("/api/v1/metrics/timeseries") {
        val minutes = call.request.queryParameters["minutes"]?.toIntOrNull() ?: 60
        call.respond(HttpStatusCode.OK, VortexMetricsRegistry.timeseries(minutes))
    }

    // 3. Streaming em tempo real via Server-Sent Events (SSE) (/api/v1/events/stream)
    get("/api/v1/events/stream") {
        call.response.cacheControl(CacheControl.NoCache(null))
        call.respondTextWriter(contentType = ContentType.Text.EventStream) {
            write("event: connected\ndata: {\"status\":\"SSE_STREAM_ACTIVE\"}\n\n")
            flush()

            VortexEventHub.events.collect { event ->
                val payload = json.encodeToString(event)
                write("id: ${event.id}\nevent: vortex\ndata: $payload\n\n")
                flush()
            }
        }
    }
}
