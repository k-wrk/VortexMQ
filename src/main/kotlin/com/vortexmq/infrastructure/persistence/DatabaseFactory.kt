// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.infrastructure.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.slf4j.LoggerFactory
import java.sql.Connection

/**
 * Initializes the SQLite connection pool via HikariCP in WAL mode and executes
 * versioned Flyway schema migrations.
 */
object DatabaseFactory {
    private val logger = LoggerFactory.getLogger(DatabaseFactory::class.java)

    fun init(jdbcUrl: String = "jdbc:sqlite:./vortexmq.db"): Pair<Database, HikariDataSource> {
        val isMemoryDb = jdbcUrl.contains(":memory:") || jdbcUrl.contains("mode=memory")

        val config = HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            this.driverClassName = "org.sqlite.JDBC"
            // Keep pool compact for SQLite WAL to prevent SQLITE_BUSY contention
            this.maximumPoolSize = if (isMemoryDb) 1 else 4
            this.connectionInitSql = """
                PRAGMA foreign_keys = ON;
                PRAGMA journal_mode = WAL;
                PRAGMA synchronous = NORMAL;
                PRAGMA busy_timeout = 5000;
            """.trimIndent()
            this.transactionIsolation = "TRANSACTION_SERIALIZABLE"
            this.isAutoCommit = false
            this.validate()
        }

        val dataSource = HikariDataSource(config)

        val flywayResult = Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            .load()
            .migrate()

        logger.info(
            "SQLite database initialized via Flyway (migrationsExecuted={}, schemaVersion={})",
            flywayResult.migrationsExecuted,
            flywayResult.targetSchemaVersion ?: "baseline"
        )

        val database = Database.connect(dataSource)
        TransactionManager.manager.defaultIsolationLevel = Connection.TRANSACTION_SERIALIZABLE

        return database to dataSource
    }

    fun isHealthy(dataSource: HikariDataSource): Boolean = runCatching {
        dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT 1").use { rs -> rs.next() }
            }
        }
    }.getOrDefault(false)
}
