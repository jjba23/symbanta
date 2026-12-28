/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence

import javax.sql.DataSource

/**
 * The stores this service can run on.
 *
 * Both are supported from the same jar: the datasource URL decides which one a deployment talks
 * to, Flyway picks the matching migrations from the connection, and the statements that cannot be
 * written once live in one implementation of
 * [org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.persistence.AnalyticsSql] per
 * store.
 */
enum class SqlDialect(
    /** The directory under `db/migration` whose migrations this store runs. */
    val migrationFolder: String,
    /** Hibernate's dialect for the store; SQLite's is this project's, see [SymbantaSqliteDialect]. */
    val hibernateDialect: String,
) {
    POSTGRES("postgresql", "org.hibernate.dialect.PostgreSQLDialect"),
    SQLITE("sqlite", "org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SymbantaSqliteDialect"),
    ;

    companion object {
        /**
         * Asks the datasource which store it talks to, so a store no SQL was written for fails at
         * startup instead of on the first query.
         */
        fun of(dataSource: DataSource): SqlDialect =
            dataSource.connection.use { connection ->
                when (val product = connection.metaData.databaseProductName) {
                    "SQLite" -> SQLITE
                    "PostgreSQL" -> POSTGRES
                    else -> error("Unsupported database '$product': symbanta runs on SQLite and PostgreSQL")
                }
            }
    }
}
