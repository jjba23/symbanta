/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence

import org.hibernate.boot.model.TypeContributions
import org.hibernate.community.dialect.SQLiteDialect
import org.hibernate.service.ServiceRegistry
import org.hibernate.type.SqlTypes
import org.hibernate.type.descriptor.ValueBinder
import org.hibernate.type.descriptor.ValueExtractor
import org.hibernate.type.descriptor.WrapperOptions
import org.hibernate.type.descriptor.java.JavaType
import org.hibernate.type.descriptor.jdbc.BasicBinder
import org.hibernate.type.descriptor.jdbc.BasicExtractor
import org.hibernate.type.descriptor.jdbc.JdbcType
import java.sql.CallableStatement
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * Hibernate's SQLite dialect plus the two mappings this application's entities rely on.
 *
 * sqlite-jdbc implements neither `getObject(.., UUID.class)` nor `getObject(.., Instant.class)`, and
 * its timestamp binding goes through millisecond `java.util.Date` values, which would round every
 * instant an entity holds. The descriptors registered here store a UUID as its text form and an
 * instant as microseconds since the epoch, so a row written by SQLite reads back the value that was
 * written, at the precision PostgreSQL's `timestamptz` keeps.
 *
 * The matching schema lives in `src/main/resources/db/migration/sqlite`.
 */
class SymbantaSqliteDialect : SQLiteDialect() {
    override fun contributeTypes(
        typeContributions: TypeContributions,
        serviceRegistry: ServiceRegistry,
    ) {
        super.contributeTypes(typeContributions, serviceRegistry)

        val jdbcTypes = typeContributions.typeConfiguration.jdbcTypeRegistry
        jdbcTypes.addDescriptor(SqlTypes.UUID, SqliteUuidJdbcType)
        jdbcTypes.addDescriptor(SqlTypes.TIMESTAMP_UTC, SqliteInstantJdbcType)
    }
}

/** Binds a UUID as text, the form sqlite-jdbc's `setObject` would coerce it to anyway. */
object SqliteUuidJdbcType : JdbcType {
    override fun getJdbcTypeCode(): Int = Types.VARCHAR

    override fun getDefaultSqlTypeCode(): Int = SqlTypes.UUID

    override fun <X> getBinder(javaType: JavaType<X>): ValueBinder<X> =
        object : BasicBinder<X>(javaType, this) {
            override fun doBind(
                st: PreparedStatement,
                value: X,
                index: Int,
                options: WrapperOptions,
            ) {
                st.setString(index, javaType.unwrap(value, UUID::class.java, options).toString())
            }

            override fun doBind(
                st: CallableStatement,
                value: X,
                name: String,
                options: WrapperOptions,
            ) {
                st.setString(name, javaType.unwrap(value, UUID::class.java, options).toString())
            }
        }

    override fun <X> getExtractor(javaType: JavaType<X>): ValueExtractor<X> =
        object : BasicExtractor<X>(javaType, this) {
            override fun doExtract(
                rs: ResultSet,
                index: Int,
                options: WrapperOptions,
            ): X? = rs.getString(index)?.let { javaType.wrap(UUID.fromString(it), options) }

            override fun doExtract(
                st: CallableStatement,
                index: Int,
                options: WrapperOptions,
            ): X? = st.getString(index)?.let { javaType.wrap(UUID.fromString(it), options) }

            override fun doExtract(
                st: CallableStatement,
                name: String,
                options: WrapperOptions,
            ): X? = st.getString(name)?.let { javaType.wrap(UUID.fromString(it), options) }
        }
}

/**
 * Binds an instant as microseconds since the epoch, the unit every SQLite statement in
 * `SqliteAnalyticsSql` does its arithmetic in.
 */
object SqliteInstantJdbcType : JdbcType {
    override fun getJdbcTypeCode(): Int = Types.BIGINT

    override fun getDefaultSqlTypeCode(): Int = SqlTypes.TIMESTAMP_UTC

    override fun <X> getBinder(javaType: JavaType<X>): ValueBinder<X> =
        object : BasicBinder<X>(javaType, this) {
            override fun doBind(
                st: PreparedStatement,
                value: X,
                index: Int,
                options: WrapperOptions,
            ) {
                st.setLong(index, SqliteInstant.toMicros(javaType.unwrap(value, Instant::class.java, options)))
            }

            override fun doBind(
                st: CallableStatement,
                value: X,
                name: String,
                options: WrapperOptions,
            ) {
                st.setLong(name, SqliteInstant.toMicros(javaType.unwrap(value, Instant::class.java, options)))
            }
        }

    override fun <X> getExtractor(javaType: JavaType<X>): ValueExtractor<X> =
        object : BasicExtractor<X>(javaType, this) {
            override fun doExtract(
                rs: ResultSet,
                index: Int,
                options: WrapperOptions,
            ): X? {
                val micros = rs.getLong(index)
                return if (rs.wasNull()) null else javaType.wrap(SqliteInstant.ofMicros(micros), options)
            }

            override fun doExtract(
                st: CallableStatement,
                index: Int,
                options: WrapperOptions,
            ): X? {
                val micros = st.getLong(index)
                return if (st.wasNull()) null else javaType.wrap(SqliteInstant.ofMicros(micros), options)
            }

            override fun doExtract(
                st: CallableStatement,
                name: String,
                options: WrapperOptions,
            ): X? {
                val micros = st.getLong(name)
                return if (st.wasNull()) null else javaType.wrap(SqliteInstant.ofMicros(micros), options)
            }
        }
}

/** The instant-to-integer conversion SQLite columns use, shared with the hand-written statements. */
object SqliteInstant {
    fun toMicros(instant: Instant): Long = instant.epochSecond * MICROS_PER_SECOND + instant.nano / NANOS_PER_MICRO

    fun ofMicros(micros: Long): Instant =
        Instant.ofEpochSecond(
            Math.floorDiv(micros, MICROS_PER_SECOND),
            Math.floorMod(micros, MICROS_PER_SECOND) * NANOS_PER_MICRO,
        )

    private const val MICROS_PER_SECOND = 1_000_000L
    private const val NANOS_PER_MICRO = 1_000
}
