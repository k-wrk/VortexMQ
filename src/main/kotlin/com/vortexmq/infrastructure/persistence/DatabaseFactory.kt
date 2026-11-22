package com.vortexmq.infrastructure.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.Connection

/**
 * Inicializa o pool de conexões SQLite via HikariCP e configura o modo WAL (Write-Ahead Logging)
 * para permitir leituras concorrentes enquanto o Dispatcher grava atualizações de estado.
 */
object DatabaseFactory {

    fun init(jdbcUrl: String = "jdbc:sqlite:./vortexmq.db"): Pair<Database, HikariDataSource> {
        val isMemoryDb = jdbcUrl.contains(":memory:") || jdbcUrl.contains("mode=memory")

        val config = HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            this.driverClassName = "org.sqlite.JDBC"
            // Em SQLite, serializar escritas ou manter pool enxuto com WAL evita SQLITE_BUSY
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
        val database = Database.connect(dataSource)
        TransactionManager.manager.defaultIsolationLevel = Connection.TRANSACTION_SERIALIZABLE

        transaction(database) {
            SchemaUtils.createMissingTablesAndColumns(
                QueuesTable,
                TasksTable,
                TaskAttemptsTable,
                TaskTombstonesTable
            )
        }

        return database to dataSource
    }
}
