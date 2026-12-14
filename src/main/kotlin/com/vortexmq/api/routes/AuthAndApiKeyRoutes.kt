// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.api.routes

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.config.VortexConfig
import com.vortexmq.config.VortexMode
import com.vortexmq.security.AdminSessionRepository
import com.vortexmq.security.ApiKeyRepository
import com.vortexmq.security.CryptoTokens
import com.vortexmq.security.LoginRateLimiter
import com.vortexmq.security.ManagedApiKey
import com.vortexmq.security.SESSION_COOKIE_NAME
import com.vortexmq.security.extractApiKey
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class LoginRequest(
    val email: String,
    val password: String
)

@Serializable
data class AuthMeResponse(
    val authenticated: Boolean,
    val authType: String,
    val email: String? = null,
    val scopes: List<String> = emptyList(),
    val authEnabled: Boolean,
    val dashboardLoginEnabled: Boolean,
    val version: String = VortexConfig.VERSION
)

@Serializable
data class CreateApiKeyRequest(
    val name: String,
    val scopes: List<String> = ManagedApiKey.DEFAULT_SCOPES
)

@Serializable
data class ApiKeyListResponse(
    val keys: List<ManagedApiKey>,
    val staticKeysCount: Int
)

fun Route.authAndApiKeyRoutes(
    config: VortexConfig,
    adminSessionRepository: AdminSessionRepository?,
    apiKeyRepository: ApiKeyRepository?,
    loginRateLimiter: LoginRateLimiter = LoginRateLimiter()
) {
    route("/api/v1/auth") {
        post("/login") {
            if (!config.dashboardLoginEnabled || adminSessionRepository == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiErrorResponse(
                        error = "LOGIN_DISABLED",
                        code = 400,
                        message = "Superadmin login is not configured. Set VORTEXMQ_SUPERADMIN_EMAIL and VORTEXMQ_SUPERADMIN_PASSWORD."
                    )
                )
                return@post
            }

            val req = call.receive<LoginRequest>()
            val clientIp = call.request.headers["X-Forwarded-For"]?.substringBefore(",")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: call.request.origin.remoteAddress

            val retryAfter = loginRateLimiter.checkRetryAfterSeconds(clientIp, req.email)
            if (retryAfter != null) {
                call.response.header(HttpHeaders.RetryAfter, retryAfter.toString())
                call.respond(
                    HttpStatusCode.TooManyRequests,
                    ApiErrorResponse(
                        error = "TOO_MANY_LOGIN_ATTEMPTS",
                        code = 429,
                        message = "Too many failed login attempts. Retry in ${retryAfter}s."
                    )
                )
                return@post
            }

            val expectedEmail = config.superadminEmail ?: ""
            val expectedPassword = config.superadminPassword ?: ""

            val emailMatches = CryptoTokens.constantTimeEquals(req.email.trim().lowercase(), expectedEmail.trim().lowercase())
            val passwordMatches = CryptoTokens.constantTimeEquals(req.password, expectedPassword)

            if (!emailMatches || !passwordMatches) {
                loginRateLimiter.recordFailure(clientIp, req.email)
                call.respond(
                    HttpStatusCode.Unauthorized,
                    ApiErrorResponse(
                        error = "INVALID_CREDENTIALS",
                        code = 401,
                        message = "Invalid email or password."
                    )
                )
                return@post
            }

            loginRateLimiter.recordSuccess(clientIp, req.email)
            val (rawToken, session) = adminSessionRepository.createSession(
                email = expectedEmail,
                ttlMinutes = config.dashboardSessionTtlMinutes
            )

            val isHttps = call.request.headers["X-Forwarded-Proto"]?.equals("https", ignoreCase = true) == true
            val secureFlag = config.cookieSecure ?: (config.mode == VortexMode.PRODUCTION && isHttps)

            call.response.cookies.append(
                Cookie(
                    name = SESSION_COOKIE_NAME,
                    value = rawToken,
                    maxAge = (config.dashboardSessionTtlMinutes * 60L).toInt(),
                    path = "/",
                    secure = secureFlag,
                    httpOnly = true,
                    extensions = mapOf("SameSite" to "Lax")
                )
            )

            call.respond(
                HttpStatusCode.OK,
                AuthMeResponse(
                    authenticated = true,
                    authType = "SESSION",
                    email = session.email,
                    scopes = listOf("admin"),
                    authEnabled = config.authEnabled,
                    dashboardLoginEnabled = config.dashboardLoginEnabled
                )
            )
        }

        post("/logout") {
            val token = call.request.cookies[SESSION_COOKIE_NAME]?.trim()
            if (!token.isNullOrEmpty()) {
                adminSessionRepository?.deleteSession(token)
            }
            val isHttps = call.request.headers["X-Forwarded-Proto"]?.equals("https", ignoreCase = true) == true
            val secureFlag = config.cookieSecure ?: (config.mode == VortexMode.PRODUCTION && isHttps)
            call.response.cookies.append(
                Cookie(
                    name = SESSION_COOKIE_NAME,
                    value = "",
                    maxAge = 0,
                    path = "/",
                    secure = secureFlag,
                    httpOnly = true,
                    extensions = mapOf("SameSite" to "Lax")
                )
            )
            call.respond(HttpStatusCode.OK, mapOf("status" to "LOGGED_OUT"))
        }

        get("/me") {
            if (!config.authEnabled) {
                call.respond(
                    HttpStatusCode.OK,
                    AuthMeResponse(
                        authenticated = true,
                        authType = "OPEN_DEV",
                        email = config.superadminEmail ?: "dev@vortexmq.local",
                        scopes = listOf("admin"),
                        authEnabled = false,
                        dashboardLoginEnabled = config.dashboardLoginEnabled
                    )
                )
                return@get
            }

            val cookieToken = call.request.cookies[SESSION_COOKIE_NAME]?.trim()
            if (!cookieToken.isNullOrEmpty()) {
                val session = adminSessionRepository?.findValidSession(cookieToken)
                if (session != null) {
                    call.respond(
                        HttpStatusCode.OK,
                        AuthMeResponse(
                            authenticated = true,
                            authType = "SESSION",
                            email = session.email,
                            scopes = listOf("admin"),
                            authEnabled = true,
                            dashboardLoginEnabled = config.dashboardLoginEnabled
                        )
                    )
                    return@get
                }
            }

            val providedKey = extractApiKey(call, "/api/v1/auth/me")
            if (providedKey != null) {
                val isStatic = config.apiKeys.any { CryptoTokens.constantTimeEquals(providedKey, it) }
                val managed = if (!isStatic) apiKeyRepository?.verifyAndTouch(providedKey) else null
                if (isStatic || managed != null) {
                    call.respond(
                        HttpStatusCode.OK,
                        AuthMeResponse(
                            authenticated = true,
                            authType = if (isStatic) "STATIC_API_KEY" else "MANAGED_API_KEY",
                            email = managed?.name ?: "api-key",
                            scopes = if (isStatic) listOf("admin") else managed!!.scopes,
                            authEnabled = true,
                            dashboardLoginEnabled = config.dashboardLoginEnabled
                        )
                    )
                    return@get
                }
            }

            call.respond(
                HttpStatusCode.OK,
                AuthMeResponse(
                    authenticated = false,
                    authType = "NONE",
                    email = null,
                    scopes = emptyList(),
                    authEnabled = true,
                    dashboardLoginEnabled = config.dashboardLoginEnabled
                )
            )
        }
    }

    route("/api/v1/api-keys") {
        get {
            val keys = apiKeyRepository?.listAll() ?: emptyList()
            call.respond(
                HttpStatusCode.OK,
                ApiKeyListResponse(
                    keys = keys,
                    staticKeysCount = config.apiKeys.size
                )
            )
        }

        post {
            val repo = apiKeyRepository ?: run {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ApiErrorResponse("API_KEYS_UNAVAILABLE", 503, "API key storage is not enabled.")
                )
                return@post
            }
            val req = call.receive<CreateApiKeyRequest>()
            val created = repo.create(req.name, req.scopes)
            call.respond(HttpStatusCode.Created, created)
        }

        delete("/{id}") {
            val repo = apiKeyRepository ?: run {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ApiErrorResponse("API_KEYS_UNAVAILABLE", 503, "API key storage is not enabled.")
                )
                return@delete
            }
            val id = call.parameters["id"] ?: throw IllegalArgumentException("Missing API key id.")
            val revoked = repo.revoke(id)
            if (!revoked) {
                call.respond(
                    HttpStatusCode.NotFound,
                    ApiErrorResponse("API_KEY_NOT_FOUND", 404, "Active API key '$id' not found.")
                )
                return@delete
            }
            call.respond(HttpStatusCode.OK, mapOf("id" to id, "status" to "REVOKED"))
        }
    }
}
