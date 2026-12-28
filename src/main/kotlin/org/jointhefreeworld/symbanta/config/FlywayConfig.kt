package org.jointhefreeworld.symbanta.config

import org.flywaydb.core.Flyway
import org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SqlDialect
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import javax.sql.DataSource

@Configuration
@ConditionalOnProperty(
    name = ["spring.flyway.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class FlywayConfig {
    @Bean(initMethod = "migrate")
    fun flyway(
        dataSource: DataSource,
        dialect: SqlDialect,
    ): Flyway =
        Flyway
            .configure()
            .dataSource(dataSource)
            // Each store has its own schema: PostgreSQL keeps `timestamptz` and `jsonb`, SQLite
            // text identifiers and integer instants. The location follows the connection.
            .locations("classpath:db/migration/${dialect.migrationFolder}")
            // Databases created before V2__add_localhost_property.sql was removed still record it
            // as applied. Without this, validation aborts startup on every such database and the
            // application can never boot again. Only migrations that are absent locally are
            // ignored; checksums of the migrations that do exist are still validated.
            .ignoreMigrationPatterns("*:missing")
            .load()
}
