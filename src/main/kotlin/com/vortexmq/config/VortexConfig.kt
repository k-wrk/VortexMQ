// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

enum class VortexMode {
    PRODUCTION,
    DEV
}

@Serializable
private data class DeploySuperadminConfig(
    val email: String? = null,
    val password: String? = null
)

@Serializable
private data class DeployDashboardConfig(
    val enabled: Boolean? = null,
    val sessionTtlMinutes: Long? = null
)

@Serializable
private data class DeployConfigFile(
    val superadmin: DeploySuperadminConfig? = null,
    val dashboard: DeployDashboardConfig? = null
)

/**
 * Centralized, fail-fast runtime configuration for VortexMQ loaded from environment variables
 * and optional `VORTEXMQ_DEPLOY_CONFIG` JSON file.
 */
data class VortexConfig(
    val mode: VortexMode = VortexMode.PRODUCTION,
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val dbUrl: String = "jdbc:sqlite:./vortexmq.db",
    val apiKeys: Set<String> = emptySet(),
    val superadminEmail: String? = null,
    val superadminPassword: String? = null,
    val dashboardEnabled: Boolean = true,
    val dashboardSessionTtlMinutes: Long = 480L,
    val cookieSecure: Boolean? = null,
    val encryptionKey: String? = null,
    val metricsPublic: Boolean = false,
    val corsAllowedOrigins: List<String> = emptyList(),
    val allowPrivateTargets: Boolean = false,
    val requireHttpsTargets: Boolean = false,
    val allowedTargetHosts: Set<String> = emptySet(),
    val demoMode: Boolean = false,
    val maxPayloadBytes: Int = 262_144,
    val maxRequestBytes: Long = 16L * 1024L * 1024L,
    val maxBatchSize: Int = 500,
    val drainTimeoutMs: Long = 15_000L,
    val retentionCompletedHours: Long = 168L,
    val retentionDlqHours: Long = 720L,
    val logFormat: String = "plain"
) {
    val dashboardLoginEnabled: Boolean
        get() = dashboardEnabled && !superadminEmail.isNullOrBlank() && !superadminPassword.isNullOrBlank()

    val authEnabled: Boolean
        get() = apiKeys.isNotEmpty() || dashboardLoginEnabled

    fun validate() {
        require(port in 1..65535) { "PORT must be between 1 and 65535 (got $port)" }
        require(maxPayloadBytes in 1024..10_485_760) {
            "VORTEXMQ_MAX_PAYLOAD_BYTES must be between 1024 and 10485760 (got $maxPayloadBytes)"
        }
        require(maxBatchSize in 1..2000) {
            "VORTEXMQ_MAX_BATCH_SIZE must be between 1 and 2000 (got $maxBatchSize)"
        }
        require(drainTimeoutMs in 1_000L..300_000L) {
            "VORTEXMQ_DRAIN_TIMEOUT_MS must be between 1000 and 300000 (got $drainTimeoutMs)"
        }
        require(retentionCompletedHours >= 0L) {
            "VORTEXMQ_RETENTION_COMPLETED_HOURS must be >= 0"
        }
        require(retentionDlqHours >= 0L) {
            "VORTEXMQ_RETENTION_DLQ_HOURS must be >= 0"
        }
        require(dashboardSessionTtlMinutes in 5L..43_200L) {
            "VORTEXMQ_DASHBOARD_SESSION_TTL_MINUTES must be between 5 and 43200 (got $dashboardSessionTtlMinutes)"
        }
        require(maxRequestBytes in 4_096L..104_857_600L) {
            "VORTEXMQ_MAX_REQUEST_BYTES must be between 4096 and 104857600 (got $maxRequestBytes)"
        }
        if (mode == VortexMode.PRODUCTION && !authEnabled) {
            throw IllegalStateException(
                "Authentication must be configured when running in PRODUCTION mode. " +
                    "Set VORTEXMQ_SUPERADMIN_EMAIL & VORTEXMQ_SUPERADMIN_PASSWORD (or VORTEXMQ_DEPLOY_CONFIG), " +
                    "or VORTEXMQ_API_KEYS, or explicitly set VORTEXMQ_MODE=dev for local development."
            )
        }
        if (mode == VortexMode.PRODUCTION && dashboardLoginEnabled) {
            val pwd = superadminPassword!!.trim()
            val weakPasswords = setOf(
                "change-me-strong-password",
                "changeme",
                "password",
                "password123",
                "admin",
                "admin123",
                "123456789012"
            )
            if (pwd.length < 12 || pwd.lowercase() in weakPasswords) {
                throw IllegalStateException(
                    "VORTEXMQ_SUPERADMIN_PASSWORD is too weak for PRODUCTION mode. " +
                        "Use a unique password of at least 12 characters."
                )
            }
        }
    }

    fun sanitizedSummary(): String = buildString {
        append("mode=$mode, ")
        append("bind=$host:$port, ")
        append("authEnabled=$authEnabled (staticKeys=${apiKeys.size}, superadmin=$dashboardLoginEnabled), ")
        append("dashboardEnabled=$dashboardEnabled, ")
        append("secretsEncrypted=${!encryptionKey.isNullOrBlank()}, ")
        append("metricsPublic=$metricsPublic, ")
        append("demoMode=$demoMode, ")
        append("allowPrivateTargets=$allowPrivateTargets, ")
        append("requireHttpsTargets=$requireHttpsTargets, ")
        append("allowedTargetHosts=${if (allowedTargetHosts.isEmpty()) "*" else allowedTargetHosts.joinToString(",")}, ")
        append("maxPayloadBytes=$maxPayloadBytes, ")
        append("maxBatchSize=$maxBatchSize, ")
        append("drainTimeoutMs=$drainTimeoutMs, ")
        append("retentionCompletedHours=$retentionCompletedHours, ")
        append("retentionDlqHours=$retentionDlqHours, ")
        append("logFormat=$logFormat")
    }

    companion object {
        const val VERSION = "1.0.0"

        private val deployJson = Json { ignoreUnknownKeys = true; isLenient = true }

        fun fromEnvironment(env: Map<String, String> = System.getenv()): VortexConfig {
            val rawMode = env["VORTEXMQ_MODE"]?.trim()?.lowercase()
            val mode = when (rawMode) {
                null, "", "prod", "production" -> VortexMode.PRODUCTION
                "dev", "development" -> VortexMode.DEV
                else -> throw IllegalArgumentException(
                    "Invalid VORTEXMQ_MODE '$rawMode'. Expected 'production' or 'dev'."
                )
            }
            val isDev = mode == VortexMode.DEV

            val deployConfig = loadDeployConfig(env["VORTEXMQ_DEPLOY_CONFIG"]?.trim())

            val host = env["VORTEXMQ_HOST"]?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0.0"
            val port = (env["PORT"] ?: env["VORTEXMQ_PORT"])?.trim()?.toIntOrNull() ?: 8080
            val dbUrl = env["VORTEXMQ_DB_URL"]?.trim()?.takeIf { it.isNotEmpty() } ?: "jdbc:sqlite:./vortexmq.db"

            val apiKeys = env["VORTEXMQ_API_KEYS"]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()

            val superadminEmail = env["VORTEXMQ_SUPERADMIN_EMAIL"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: deployConfig?.superadmin?.email?.trim()?.takeIf { it.isNotEmpty() }
            val superadminPassword = env["VORTEXMQ_SUPERADMIN_PASSWORD"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: deployConfig?.superadmin?.password?.trim()?.takeIf { it.isNotEmpty() }

            val dashboardEnabled = env["VORTEXMQ_DASHBOARD_ENABLED"]?.toBooleanStrictOrNull()
                ?: deployConfig?.dashboard?.enabled
                ?: true
            val dashboardSessionTtlMinutes = env["VORTEXMQ_DASHBOARD_SESSION_TTL_MINUTES"]?.trim()?.toLongOrNull()
                ?: deployConfig?.dashboard?.sessionTtlMinutes
                ?: 480L
            val cookieSecure = env["VORTEXMQ_COOKIE_SECURE"]?.toBooleanStrictOrNull()
            val encryptionKey = env["VORTEXMQ_ENCRYPTION_KEY"]?.trim()?.takeIf { it.isNotEmpty() }

            val metricsPublic = env["VORTEXMQ_METRICS_PUBLIC"]?.toBooleanStrictOrNull() ?: isDev
            val corsAllowedOrigins = env["VORTEXMQ_CORS_ALLOWED_ORIGINS"]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()

            val allowPrivateTargets = env["VORTEXMQ_ALLOW_PRIVATE_TARGETS"]?.toBooleanStrictOrNull() ?: isDev
            val requireHttpsTargets = env["VORTEXMQ_REQUIRE_HTTPS_TARGETS"]?.toBooleanStrictOrNull() ?: false
            val allowedTargetHosts = env["VORTEXMQ_ALLOWED_TARGET_HOSTS"]
                ?.split(",")
                ?.map { it.trim().lowercase() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()

            val demoMode = env["VORTEXMQ_DEMO_MODE"]?.toBooleanStrictOrNull() ?: isDev
            val maxPayloadBytes = env["VORTEXMQ_MAX_PAYLOAD_BYTES"]?.trim()?.toIntOrNull() ?: 262_144
            val maxRequestBytes = env["VORTEXMQ_MAX_REQUEST_BYTES"]?.trim()?.toLongOrNull() ?: (16L * 1024L * 1024L)
            val maxBatchSize = env["VORTEXMQ_MAX_BATCH_SIZE"]?.trim()?.toIntOrNull() ?: 500
            val drainTimeoutMs = env["VORTEXMQ_DRAIN_TIMEOUT_MS"]?.trim()?.toLongOrNull() ?: 15_000L
            val retentionCompletedHours = env["VORTEXMQ_RETENTION_COMPLETED_HOURS"]?.trim()?.toLongOrNull() ?: 168L
            val retentionDlqHours = env["VORTEXMQ_RETENTION_DLQ_HOURS"]?.trim()?.toLongOrNull() ?: 720L
            val logFormat = env["VORTEXMQ_LOG_FORMAT"]?.trim()?.lowercase()?.takeIf { it in setOf("plain", "json") } ?: "plain"

            return VortexConfig(
                mode = mode,
                host = host,
                port = port,
                dbUrl = dbUrl,
                apiKeys = apiKeys,
                superadminEmail = superadminEmail,
                superadminPassword = superadminPassword,
                dashboardEnabled = dashboardEnabled,
                dashboardSessionTtlMinutes = dashboardSessionTtlMinutes,
                cookieSecure = cookieSecure,
                encryptionKey = encryptionKey,
                metricsPublic = metricsPublic,
                corsAllowedOrigins = corsAllowedOrigins,
                allowPrivateTargets = allowPrivateTargets,
                requireHttpsTargets = requireHttpsTargets,
                allowedTargetHosts = allowedTargetHosts,
                demoMode = demoMode,
                maxPayloadBytes = maxPayloadBytes,
                maxRequestBytes = maxRequestBytes,
                maxBatchSize = maxBatchSize,
                drainTimeoutMs = drainTimeoutMs,
                retentionCompletedHours = retentionCompletedHours,
                retentionDlqHours = retentionDlqHours,
                logFormat = logFormat
            ).also { it.validate() }
        }

        private fun loadDeployConfig(path: String?): DeployConfigFile? {
            if (path.isNullOrBlank()) return null
            val file = File(path)
            require(file.exists() && file.isFile) {
                "VORTEXMQ_DEPLOY_CONFIG file not found: $path"
            }
            return deployJson.decodeFromString<DeployConfigFile>(file.readText())
        }

        fun forDevelopment(
            apiKeys: Set<String> = emptySet(),
            allowPrivateTargets: Boolean = true,
            demoMode: Boolean = true,
            superadminEmail: String? = null,
            superadminPassword: String? = null
        ): VortexConfig = VortexConfig(
            mode = VortexMode.DEV,
            apiKeys = apiKeys,
            superadminEmail = superadminEmail,
            superadminPassword = superadminPassword,
            metricsPublic = true,
            allowPrivateTargets = allowPrivateTargets,
            demoMode = demoMode
        )
    }
}
