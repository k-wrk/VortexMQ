// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.security

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.config.VortexConfig
import com.vortexmq.domain.model.DomainValidationException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VortexSecurityHeadersConfig {
    var vortexConfig: VortexConfig = VortexConfig.forDevelopment()
}

/**
 * Adds standard defense-in-depth HTTP security headers (CSP, X-Frame-Options, nosniff, Referrer-Policy, HSTS).
 */
val VortexSecurityHeaders = createApplicationPlugin(
    name = "VortexSecurityHeaders",
    createConfiguration = ::VortexSecurityHeadersConfig
) {
    val config = pluginConfig.vortexConfig

    onCall { call ->
        val path = call.request.path()
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("X-Frame-Options", "DENY")
        call.response.header("Referrer-Policy", "no-referrer")
        call.response.header("Permissions-Policy", "camera=(), microphone=(), geolocation=()")

        val csp = if (path == "/docs") {
            // Swagger UI loads bundle/CSS from unpkg.com and uses inline bootstrap script
            "default-src 'self'; script-src 'self' 'unsafe-inline' https://unpkg.com; " +
                "style-src 'self' 'unsafe-inline' https://unpkg.com; img-src 'self' data:; " +
                "connect-src 'self'; frame-ancestors 'none'; base-uri 'self'"
        } else {
            "default-src 'self'; script-src 'self'; " +
                "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; " +
                "font-src 'self' https://fonts.gstatic.com; img-src 'self' data:; " +
                "connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'"
        }
        call.response.header("Content-Security-Policy", csp)

        val isHttps = call.request.headers["X-Forwarded-Proto"]?.equals("https", ignoreCase = true) == true
        if (config.cookieSecure == true || isHttps) {
            call.response.header("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
        }
    }
}

class VortexRequestSizeLimitConfig {
    var maxRequestBytes: Long = 16L * 1024L * 1024L
}

/**
 * Rejects oversized HTTP requests early (HTTP 413) before full JSON deserialization into heap memory.
 */
val VortexRequestSizeLimit = createApplicationPlugin(
    name = "VortexRequestSizeLimit",
    createConfiguration = ::VortexRequestSizeLimitConfig
) {
    val maxBytes = pluginConfig.maxRequestBytes

    onCall { call ->
        val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes) {
            call.respond(
                HttpStatusCode.PayloadTooLarge,
                ApiErrorResponse(
                    error = "PAYLOAD_TOO_LARGE",
                    code = 413,
                    message = "Request body ($contentLength bytes) exceeds VORTEXMQ_MAX_REQUEST_BYTES ($maxBytes bytes)."
                )
            )
            return@onCall
        }
    }
}

/**
 * In-memory sliding-window rate limiter for Superadmin login attempts (per IP and per email).
 */
class LoginRateLimiter(
    private val maxFailures: Int = 5,
    private val windowMs: Long = 5 * 60_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val attempts = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun checkRetryAfterSeconds(ip: String, email: String): Long? {
        val now = clock()
        val ipWait = checkKey("ip:$ip", now)
        val emailWait = checkKey("email:${email.trim().lowercase()}", now)
        val maxWait = listOfNotNull(ipWait, emailWait).maxOrNull() ?: return null
        return ((maxWait + 999L) / 1000L).coerceAtLeast(1L)
    }

    fun recordFailure(ip: String, email: String) {
        val now = clock()
        recordKey("ip:$ip", now)
        recordKey("email:${email.trim().lowercase()}", now)
    }

    fun recordSuccess(ip: String, email: String) {
        attempts.remove("ip:$ip")
        attempts.remove("email:${email.trim().lowercase()}")
    }

    private fun checkKey(key: String, now: Long): Long? {
        val q = attempts[key] ?: return null
        synchronized(q) {
            prune(q, now)
            if (q.size >= maxFailures) {
                val oldest = q.first()
                return (oldest + windowMs - now).coerceAtLeast(1_000L)
            }
            return null
        }
    }

    private fun recordKey(key: String, now: Long) {
        val q = attempts.computeIfAbsent(key) { ArrayDeque() }
        synchronized(q) {
            prune(q, now)
            q.addLast(now)
        }
    }

    private fun prune(q: ArrayDeque<Long>, now: Long) {
        val cutoff = now - windowMs
        while (q.isNotEmpty() && q.first() <= cutoff) {
            q.removeFirst()
        }
    }
}

/**
 * Blocks hop-by-hop, host-spoofing, proxy-spoofing, and reserved VortexMQ headers on outbound tasks/schedules.
 */
object HeaderSanitizer {
    private val FORBIDDEN_EXACT = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "keep-alive",
        "upgrade",
        "te",
        "trailer",
        "traceparent",
        "tracestate"
    )

    private val FORBIDDEN_PREFIXES = listOf(
        "x-vortexmq-",
        "proxy-",
        "x-forwarded-",
        "sec-"
    )

    fun validate(headers: Map<String, String>) {
        if (headers.size > 64) {
            throw DomainValidationException("Too many custom HTTP headers (${headers.size}); maximum is 64.")
        }
        for ((rawName, rawValue) in headers) {
            val name = rawName.trim()
            if (name.isEmpty() || name.length > 128) {
                throw DomainValidationException("Invalid HTTP header name '$rawName'.")
            }
            if (name.any { it == '\r' || it == '\n' } || rawValue.any { it == '\r' || it == '\n' }) {
                throw DomainValidationException("HTTP header '$name' contains illegal CR/LF characters.")
            }
            val lower = name.lowercase()
            if (lower in FORBIDDEN_EXACT || FORBIDDEN_PREFIXES.any { lower.startsWith(it) }) {
                throw DomainValidationException("HTTP header '$name' is reserved and cannot be set on task requests.")
            }
        }
    }
}

/**
 * Optional AES-256-GCM envelope cipher for encrypting sensitive queue secrets (`hmac_secret`, `bearer_token`)
 * at rest in SQLite (and in Litestream R2 replicas).
 */
class SecretCipher(rawKeyMaterial: String?) {
    private val keySpec: SecretKeySpec? = rawKeyMaterial?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
        // Derive a deterministic 256-bit AES key from the configured secret material via SHA-256
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        SecretKeySpec(keyBytes, "AES")
    }
    private val random = SecureRandom()

    val enabled: Boolean
        get() = keySpec != null

    fun encrypt(plaintext: String?): String? {
        if (plaintext == null) return null
        val key = keySpec ?: return plaintext
        if (plaintext.startsWith(PREFIX)) return plaintext

        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))

        val ivB64 = Base64.getEncoder().encodeToString(iv)
        val ctB64 = Base64.getEncoder().encodeToString(ciphertext)
        return "$PREFIX$ivB64:$ctB64"
    }

    fun decrypt(stored: String?): String? {
        if (stored == null) return null
        if (!stored.startsWith(PREFIX)) return stored
        val key = keySpec
            ?: throw IllegalStateException(
                "Encrypted secret found in SQLite but VORTEXMQ_ENCRYPTION_KEY is not configured."
            )

        val parts = stored.removePrefix(PREFIX).split(":", limit = 2)
        require(parts.size == 2) { "Malformed encrypted secret in database." }
        val iv = Base64.getDecoder().decode(parts[0])
        val ciphertext = Base64.getDecoder().decode(parts[1])

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    }

    companion object {
        const val PREFIX = "enc:v1:"
        val NOOP = SecretCipher(null)
    }
}
