/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.support

import org.flywaydb.core.Flyway
import org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SqlDialect
import org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SqliteInstant
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * The store every persistence spec runs against.
 *
 * A SQLite file by default — no container and no daemon, and the store a default deployment gets,
 * so the suite exercises the path users run on. `SYMBANTA_TEST_DATABASE=postgres` runs the very same
 * specs against PostgreSQL through Testcontainers instead; one container is shared by every spec
 * because starting one per spec used to dominate test wall time.
 */
object TestDatabase {
    private val migrated = AtomicBoolean(false)

    val dialect: SqlDialect =
        when (System.getenv("SYMBANTA_TEST_DATABASE")?.lowercase()) {
            null, "", "sqlite" -> SqlDialect.SQLITE
            "postgres", "postgresql" -> SqlDialect.POSTGRES
            else ->
                error(
                    "SYMBANTA_TEST_DATABASE=${System.getenv("SYMBANTA_TEST_DATABASE")} is not a store: " +
                        "use `sqlite` (the default) or `postgres`",
                )
        }

    val isPostgres: Boolean get() = dialect == SqlDialect.POSTGRES

    private val container: PostgreSQLContainer<*> by lazy {
        PostgreSQLContainer("postgres:16-alpine").apply {
            withDatabaseName("symbanta_test")
            withUsername("test_user")
            withPassword("test_password")
            start()
        }
    }

    private val sqliteFile: Path by lazy {
        Files.createTempFile("symbanta-test-", ".db").also { it.toFile().deleteOnExit() }
    }

    val url: String
        get() =
            if (isPostgres) {
                container.jdbcUrl
            } else {
                // The same pragmas the application's default datasource sets.
                "jdbc:sqlite:$sqliteFile?journal_mode=WAL&busy_timeout=5000&foreign_keys=true"
            }

    val username: String get() = if (isPostgres) container.username else ""

    val password: String get() = if (isPostgres) container.password else ""

    val dataSource: DataSource by lazy {
        val jdbcUrl = url
        val user = username
        val secret = password

        DriverManagerDataSource().apply {
            setDriverClassName(if (isPostgres) "org.postgresql.Driver" else "org.sqlite.JDBC")
            url = jdbcUrl
            username = user
            password = secret
        }
    }

    val jdbcTemplate: NamedParameterJdbcTemplate by lazy { NamedParameterJdbcTemplate(dataSource) }

    /** Runs the Flyway migrations of the configured store once. */
    fun migrate() {
        if (migrated.compareAndSet(false, true)) {
            Flyway
                .configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration/${dialect.migrationFolder}")
                .load()
                .migrate()
        }
    }

    fun truncate() {
        if (isPostgres) {
            jdbcTemplate.jdbcTemplate.execute(
                "TRUNCATE TABLE events, event_types, properties, app_users, " +
                    "stats_session_bucket, stats_dimension_bucket, stats_rollup_state RESTART IDENTITY CASCADE;",
            )
        } else {
            // SQLite has no TRUNCATE; children first, so no cascade has to fire.
            listOf(
                "events",
                "event_types",
                "properties",
                "app_users",
                "stats_session_bucket",
                "stats_dimension_bucket",
                "stats_rollup_state",
            ).forEach { table -> jdbcTemplate.jdbcTemplate.execute("DELETE FROM $table") }
        }
    }

    /** Reads an instant column the way the configured store writes it. */
    fun instantAt(
        rs: ResultSet,
        column: Int,
    ): Instant =
        if (isPostgres) {
            rs.getObject(column, OffsetDateTime::class.java).toInstant()
        } else {
            SqliteInstant.ofMicros(rs.getLong(column))
        }
}
