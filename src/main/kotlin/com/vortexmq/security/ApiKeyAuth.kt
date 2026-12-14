// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.security

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.config.VortexConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

const val SESSION_COOKIE_NAME = "vortexmq_session"

data class VortexPrincipal(
    val authType: String,
    val subject: String,
    val scopes: Set<String>
) {
    fun hasScope(required: String): Boolean = "admin" in scopes || required in scopes
}

val VortexPrincipalKey = AttributeKey<VortexPrincipal>("VortexPrincipal")

class VortexApiKeyAuthConfig {
    var vortexConfig: VortexConfig = VortexConfig.forDevelopment()
    var apiKeyRepository: ApiKeyRepository? = null
    var adminSessionRepository: AdminSessionRepository? = null
}

/**
 * Unified authentication & scope enforcement plugin supporting:
 * 1. Superadmin Dashboard HttpOnly session cookie (`vortexmq_session`) -> full `admin` scope
 * 2. Static environment API keys (`VORTEXMQ_API_KEYS`) -> full `admin` scope
 * 3. Managed database API keys (`api_keys` table, `vmq_live_*`) -> scoped (`tasks:write`, `queues:read`, `queues:write`, `schedules:write`, `admin`)
 */
val VortexApiKeyAuth = createApplicationPlugin(
    name = "VortexApiKeyAuth",
    createConfiguration = ::VortexApiKeyAuthConfig
) {
    val config = pluginConfig.vortexConfig
    val apiKeyRepo = pluginConfig.apiKeyRepository
    val sessionRepo = pluginConfig.adminSessionRepository

    if (!config.authEnabled) return@createApplicationPlugin

    val staticKeyBytes = config.apiKeys.map { it.toByteArray(StandardCharsets.UTF_8) }

    onCall { call ->
        if (call.request.httpMethod == HttpMethod.Options) return@onCall

        val path = call.request.path()
        if (isPublicPath(path, config)) return@onCall

        val principal = authenticateCall(call, path, staticKeyBytes, apiKeyRepo, sessionRepo)
        if (principal == null) {
            call.respond(
                HttpStatusCode.Unauthorized,
                ApiErrorResponse(
                    error = "UNAUTHORIZED",
                    code = 401,
                    message = "Authentication required. Sign in via the Control Plane or provide 'Authorization: Bearer <api_key>' / 'X-API-Key: <api_key>'."
                )
            )
            return@onCall
        }

        call.attributes.put(VortexPrincipalKey, principal)

        val requiredScope = requiredScopeFor(call.request.httpMethod, path)
        if (requiredScope != null && !principal.hasScope(requiredScope)) {
            call.respond(
                HttpStatusCode.Forbidden,
                ApiErrorResponse(
                    error = "FORBIDDEN_SCOPE",
                    code = 403,
                    message = "API key lacks required scope '$requiredScope' for ${call.request.httpMethod.value} $path."
                )
            )
            return@onCall
        }
    }
}

private fun authenticateCall(
    call: ApplicationCall,
    path: String,
    staticKeyBytes: List<ByteArray>,
    apiKeyRepo: ApiKeyRepository?,
    sessionRepo: AdminSessionRepository?
): VortexPrincipal? {
    // 1. Superadmin session cookie
    val sessionToken = call.request.cookies[SESSION_COOKIE_NAME]?.trim()
    if (!sessionToken.isNullOrEmpty()) {
        val session = sessionRepo?.findValidSession(sessionToken)
        if (session != null) {
            return VortexPrincipal(authType = "SESSION", subject = session.email, scopes = setOf("admin"))
        }
    }

    // 2. API Key (static env or managed DB)
    val providedKey = extractApiKey(call, path) ?: return null
    if (matchesAnyKey(providedKey, staticKeyBytes)) {
        return VortexPrincipal(authType = "STATIC_API_KEY", subject = "static-env-key", scopes = setOf("admin"))
    }
    val managed = apiKeyRepo?.verifyAndTouch(providedKey)
    if (managed != null) {
        return VortexPrincipal(
            authType = "MANAGED_API_KEY",
            subject = managed.name,
            scopes = managed.scopes.toSet()
        )
    }
    return null
}

internal fun requiredScopeFor(method: HttpMethod, path: String): String? {
    // API key management is strictly admin-only (Superadmin session or admin-scoped key)
    if (path.startsWith("/api/v1/api-keys")) {
        return "admin"
    }
    // Schedules endpoints
    if (path.startsWith("/api/v1/schedules")) {
        return if (method == HttpMethod.Get) "queues:read" else "schedules:write"
    }
    // Tasks under a queue: /api/v1/queues/{queueName}/tasks...
    if (path.startsWith("/api/v1/queues/") && path.contains("/tasks")) {
        return if (method == HttpMethod.Get) "queues:read" else "tasks:write"
    }
    // Queue administration (create, update, delete, pause, resume, purge, reset-circuit)
    if (path.startsWith("/api/v1/queues")) {
        return if (method == HttpMethod.Get) "queues:read" else "queues:write"
    }
    return null
}

private fun isPublicPath(path: String, config: VortexConfig): Boolean {
    if (path == "/api/v1/health" ||
        path == "/api/v1/health/live" ||
        path == "/api/v1/health/ready" ||
        path == "/api/v1/auth/status" ||
        path == "/api/v1/auth/login" ||
        path == "/api/v1/auth/logout" ||
        path == "/api/v1/auth/me"
    ) {
        return true
    }
    if (path == "/metrics") {
        return config.metricsPublic
    }
    if (!path.startsWith("/api/")) {
        return true
    }
    return false
}

internal fun extractApiKey(call: ApplicationCall, path: String): String? {
    val authHeader = call.request.headers[HttpHeaders.Authorization]?.trim()
    if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
        return authHeader.substring(7).trim().takeIf { it.isNotEmpty() }
    }

    val headerKey = call.request.headers["X-API-Key"]?.trim()
    if (!headerKey.isNullOrEmpty()) {
        return headerKey
    }

    if (path == "/api/v1/events/stream") {
        return call.request.queryParameters["api_key"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    return null
}

private fun matchesAnyKey(provided: String, validKeys: List<ByteArray>): Boolean {
    if (validKeys.isEmpty()) return false
    val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
    var matched = false
    for (candidate in validKeys) {
        if (MessageDigest.isEqual(providedBytes, candidate)) {
            matched = true
        }
    }
    return matched
}
