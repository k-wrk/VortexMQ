// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.security

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.config.VortexConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class VortexApiKeyAuthConfig {
    var vortexConfig: VortexConfig = VortexConfig.forDevelopment()
}

/**
 * Constant-time API key authentication plugin supporting `Authorization: Bearer <key>`
 * and `X-API-Key: <key>` headers (plus `?api_key=` for browser SSE EventSource connections).
 */
val VortexApiKeyAuth = createApplicationPlugin(
    name = "VortexApiKeyAuth",
    createConfiguration = ::VortexApiKeyAuthConfig
) {
    val config = pluginConfig.vortexConfig
    if (!config.authEnabled) return@createApplicationPlugin

    val keyBytes = config.apiKeys.map { it.toByteArray(StandardCharsets.UTF_8) }

    onCall { call ->
        if (call.request.httpMethod == HttpMethod.Options) return@onCall

        val path = call.request.path()
        if (isPublicPath(path, config)) return@onCall

        val providedKey = extractApiKey(call, path)
        if (providedKey == null || !matchesAnyKey(providedKey, keyBytes)) {
            call.respond(
                HttpStatusCode.Unauthorized,
                ApiErrorResponse(
                    error = "UNAUTHORIZED",
                    code = 401,
                    message = "Missing or invalid API key. Provide 'Authorization: Bearer <key>' or 'X-API-Key: <key>'."
                )
            )
            return@onCall
        }
    }
}

private fun isPublicPath(path: String, config: VortexConfig): Boolean {
    if (path == "/api/v1/health" ||
        path == "/api/v1/health/live" ||
        path == "/api/v1/health/ready" ||
        path == "/api/v1/auth/status"
    ) {
        return true
    }
    if (path == "/metrics") {
        return config.metricsPublic
    }
    // Dashboard static assets are served publicly; the UI itself prompts for the API key
    // before making authenticated API calls.
    if (!path.startsWith("/api/")) {
        return true
    }
    return false
}

private fun extractApiKey(call: io.ktor.server.application.ApplicationCall, path: String): String? {
    val authHeader = call.request.headers[HttpHeaders.Authorization]?.trim()
    if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
        return authHeader.substring(7).trim().takeIf { it.isNotEmpty() }
    }

    val headerKey = call.request.headers["X-API-Key"]?.trim()
    if (!headerKey.isNullOrEmpty()) {
        return headerKey
    }

    // EventSource in browsers cannot set custom headers, so allow query param only on the SSE stream.
    if (path == "/api/v1/events/stream") {
        return call.request.queryParameters["api_key"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    return null
}

private fun matchesAnyKey(provided: String, validKeys: List<ByteArray>): Boolean {
    val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
    var matched = false
    for (candidate in validKeys) {
        if (MessageDigest.isEqual(providedBytes, candidate)) {
            matched = true
        }
    }
    return matched
}
