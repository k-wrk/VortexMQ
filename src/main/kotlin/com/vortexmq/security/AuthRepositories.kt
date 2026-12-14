// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.security

import com.vortexmq.infrastructure.persistence.AdminSessionsTable
import com.vortexmq.infrastructure.persistence.ApiKeysTable
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

internal object CryptoTokens {
    private val random = SecureRandom()

    fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
}

@Serializable
data class AdminSession(
    val email: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
)

interface AdminSessionRepository {
    fun createSession(email: String, ttlMinutes: Long, nowMs: Long = System.currentTimeMillis()): Pair<String, AdminSession>
    fun findValidSession(rawToken: String, nowMs: Long = System.currentTimeMillis()): AdminSession?
    fun deleteSession(rawToken: String)
    fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int
}

class SqliteAdminSessionRepository(private val database: Database) : AdminSessionRepository {
    override fun createSession(email: String, ttlMinutes: Long, nowMs: Long): Pair<String, AdminSession> {
        val rawToken = CryptoTokens.randomHex(32)
        val tokenHash = CryptoTokens.sha256Hex(rawToken)
        val expiresAtMs = nowMs + ttlMinutes * 60_000L

        transaction(database) {
            AdminSessionsTable.deleteWhere { AdminSessionsTable.expiresAtMs lessEq nowMs }
            AdminSessionsTable.insert {
                it[AdminSessionsTable.tokenHash] = tokenHash
                it[AdminSessionsTable.email] = email
                it[AdminSessionsTable.createdAtMs] = nowMs
                it[AdminSessionsTable.expiresAtMs] = expiresAtMs
            }
        }
        return rawToken to AdminSession(email = email, createdAtMs = nowMs, expiresAtMs = expiresAtMs)
    }

    override fun findValidSession(rawToken: String, nowMs: Long): AdminSession? {
        if (rawToken.isBlank()) return null
        val tokenHash = CryptoTokens.sha256Hex(rawToken)
        return transaction(database) {
            val row = AdminSessionsTable.selectAll()
                .where { AdminSessionsTable.tokenHash eq tokenHash }
                .singleOrNull()
                ?: return@transaction null

            val expiresAt = row[AdminSessionsTable.expiresAtMs]
            if (expiresAt <= nowMs) {
                AdminSessionsTable.deleteWhere { AdminSessionsTable.tokenHash eq tokenHash }
                return@transaction null
            }

            AdminSession(
                email = row[AdminSessionsTable.email],
                createdAtMs = row[AdminSessionsTable.createdAtMs],
                expiresAtMs = expiresAt
            )
        }
    }

    override fun deleteSession(rawToken: String) {
        if (rawToken.isBlank()) return
        val tokenHash = CryptoTokens.sha256Hex(rawToken)
        transaction(database) {
            AdminSessionsTable.deleteWhere { AdminSessionsTable.tokenHash eq tokenHash }
        }
    }

    override fun purgeExpired(nowMs: Long): Int = transaction(database) {
        AdminSessionsTable.deleteWhere { AdminSessionsTable.expiresAtMs lessEq nowMs }
    }
}

@Serializable
data class ManagedApiKey(
    val id: String,
    val name: String,
    val keyPrefix: String,
    val scopes: List<String> = DEFAULT_SCOPES,
    val createdAtMs: Long,
    val revokedAtMs: Long? = null,
    val lastUsedAtMs: Long? = null
) {
    companion object {
        val DEFAULT_SCOPES = listOf("tasks:write", "queues:read", "schedules:write")
        val ALLOWED_SCOPES = setOf("tasks:write", "queues:read", "queues:write", "schedules:write", "admin")
    }
}

@Serializable
data class CreatedApiKey(
    val apiKey: ManagedApiKey,
    val secretKey: String
)

interface ApiKeyRepository {
    fun listAll(): List<ManagedApiKey>
    fun create(
        name: String,
        scopes: List<String> = ManagedApiKey.DEFAULT_SCOPES,
        nowMs: Long = System.currentTimeMillis()
    ): CreatedApiKey
    fun revoke(id: String, nowMs: Long = System.currentTimeMillis()): Boolean
    fun verifyAndTouch(rawKey: String, nowMs: Long = System.currentTimeMillis()): ManagedApiKey?
}

class SqliteApiKeyRepository(private val database: Database) : ApiKeyRepository {
    override fun listAll(): List<ManagedApiKey> = transaction(database) {
        ApiKeysTable.selectAll()
            .orderBy(ApiKeysTable.createdAtMs to SortOrder.DESC)
            .map { row ->
                ManagedApiKey(
                    id = row[ApiKeysTable.id],
                    name = row[ApiKeysTable.name],
                    keyPrefix = row[ApiKeysTable.keyPrefix],
                    scopes = parseScopes(row[ApiKeysTable.scopes]),
                    createdAtMs = row[ApiKeysTable.createdAtMs],
                    revokedAtMs = row[ApiKeysTable.revokedAtMs],
                    lastUsedAtMs = row[ApiKeysTable.lastUsedAtMs]
                )
            }
    }

    override fun create(name: String, scopes: List<String>, nowMs: Long): CreatedApiKey {
        val cleanName = name.trim()
        require(cleanName.length in 1..128) { "API key name must be between 1 and 128 characters." }

        val normalizedScopes = scopes.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { ManagedApiKey.DEFAULT_SCOPES }
        val invalid = normalizedScopes.filter { it !in ManagedApiKey.ALLOWED_SCOPES }
        require(invalid.isEmpty()) {
            "Unsupported API key scope(s): ${invalid.joinToString(", ")}. Allowed: ${ManagedApiKey.ALLOWED_SCOPES.joinToString(", ")}."
        }

        val id = "key_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val secretKey = "vmq_live_${CryptoTokens.randomHex(24)}"
        val keyPrefix = secretKey.take(16)
        val keyHash = CryptoTokens.sha256Hex(secretKey)

        transaction(database) {
            ApiKeysTable.insert {
                it[ApiKeysTable.id] = id
                it[ApiKeysTable.name] = cleanName
                it[ApiKeysTable.keyPrefix] = keyPrefix
                it[ApiKeysTable.keyHash] = keyHash
                it[ApiKeysTable.scopes] = normalizedScopes.joinToString(",")
                it[ApiKeysTable.createdAtMs] = nowMs
                it[ApiKeysTable.revokedAtMs] = null
                it[ApiKeysTable.lastUsedAtMs] = null
            }
        }

        return CreatedApiKey(
            apiKey = ManagedApiKey(
                id = id,
                name = cleanName,
                keyPrefix = keyPrefix,
                scopes = normalizedScopes,
                createdAtMs = nowMs
            ),
            secretKey = secretKey
        )
    }

    override fun revoke(id: String, nowMs: Long): Boolean = transaction(database) {
        val updated = ApiKeysTable.update(
            where = { (ApiKeysTable.id eq id) and ApiKeysTable.revokedAtMs.isNull() }
        ) {
            it[ApiKeysTable.revokedAtMs] = nowMs
        }
        updated > 0
    }

    override fun verifyAndTouch(rawKey: String, nowMs: Long): ManagedApiKey? {
        if (rawKey.isBlank()) return null
        val keyHash = CryptoTokens.sha256Hex(rawKey)
        return transaction(database) {
            val row = ApiKeysTable.selectAll()
                .where { (ApiKeysTable.keyHash eq keyHash) and ApiKeysTable.revokedAtMs.isNull() }
                .singleOrNull()
                ?: return@transaction null

            val id = row[ApiKeysTable.id]
            ApiKeysTable.update({ ApiKeysTable.id eq id }) {
                it[ApiKeysTable.lastUsedAtMs] = nowMs
            }

            ManagedApiKey(
                id = id,
                name = row[ApiKeysTable.name],
                keyPrefix = row[ApiKeysTable.keyPrefix],
                scopes = parseScopes(row[ApiKeysTable.scopes]),
                createdAtMs = row[ApiKeysTable.createdAtMs],
                revokedAtMs = row[ApiKeysTable.revokedAtMs],
                lastUsedAtMs = nowMs
            )
        }
    }

    private fun parseScopes(raw: String): List<String> =
        raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { ManagedApiKey.DEFAULT_SCOPES }
}
