// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.config

enum class VortexMode {
    PRODUCTION,
    DEV
}

/**
 * Centralized, fail-fast runtime configuration for VortexMQ loaded from environment variables.
 */
data class VortexConfig(
    val mode: VortexMode = VortexMode.PRODUCTION,
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val dbUrl: String = "jdbc:sqlite:./vortexmq.db",
    val apiKeys: Set<String> = emptySet(),
    val metricsPublic: Boolean = false,
    val corsAllowedOrigins: List<String> = emptyList(),
    val allowPrivateTargets: Boolean = false,
    val requireHttpsTargets: Boolean = false,
    val allowedTargetHosts: Set<String> = emptySet(),
    val demoMode: Boolean = false,
    val maxPayloadBytes: Int = 262_144,
    val maxBatchSize: Int = 500,
    val drainTimeoutMs: Long = 15_000L,
    val retentionCompletedHours: Long = 168L,
    val retentionDlqHours: Long = 720L,
    val logFormat: String = "plain"
) {
    val authEnabled: Boolean
        get() = apiKeys.isNotEmpty()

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
        if (mode == VortexMode.PRODUCTION && apiKeys.isEmpty()) {
            throw IllegalStateException(
                "VORTEXMQ_API_KEYS must be configured when running in PRODUCTION mode. " +
                    "Set VORTEXMQ_API_KEYS=your-secret-key or explicitly set VORTEXMQ_MODE=dev for local development."
            )
        }
    }

    fun sanitizedSummary(): String = buildString {
        append("mode=$mode, ")
        append("bind=$host:$port, ")
        append("authEnabled=$authEnabled (keys=${apiKeys.size}), ")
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
        const val VERSION = "0.1.0"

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

            val host = env["VORTEXMQ_HOST"]?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0.0"
            val port = (env["PORT"] ?: env["VORTEXMQ_PORT"])?.trim()?.toIntOrNull() ?: 8080
            val dbUrl = env["VORTEXMQ_DB_URL"]?.trim()?.takeIf { it.isNotEmpty() } ?: "jdbc:sqlite:./vortexmq.db"

            val apiKeys = env["VORTEXMQ_API_KEYS"]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()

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
                metricsPublic = metricsPublic,
                corsAllowedOrigins = corsAllowedOrigins,
                allowPrivateTargets = allowPrivateTargets,
                requireHttpsTargets = requireHttpsTargets,
                allowedTargetHosts = allowedTargetHosts,
                demoMode = demoMode,
                maxPayloadBytes = maxPayloadBytes,
                maxBatchSize = maxBatchSize,
                drainTimeoutMs = drainTimeoutMs,
                retentionCompletedHours = retentionCompletedHours,
                retentionDlqHours = retentionDlqHours,
                logFormat = logFormat
            ).also { it.validate() }
        }

        fun forDevelopment(
            apiKeys: Set<String> = emptySet(),
            allowPrivateTargets: Boolean = true,
            demoMode: Boolean = true
        ): VortexConfig = VortexConfig(
            mode = VortexMode.DEV,
            apiKeys = apiKeys,
            metricsPublic = true,
            allowPrivateTargets = allowPrivateTargets,
            demoMode = demoMode
        )
    }
}
