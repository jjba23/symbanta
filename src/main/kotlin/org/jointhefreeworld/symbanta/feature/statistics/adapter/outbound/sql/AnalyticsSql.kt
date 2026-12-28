/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql

import org.jointhefreeworld.symbanta.feature.statistics.domain.BucketRange
import org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SqlDialect
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import java.sql.ResultSet
import java.time.Instant

/**
 * Every statement the analytics pipeline sends to the store, written for one store.
 *
 * The pipeline answers the same questions on either store, but the SQL cannot always be the same:
 * PostgreSQL has `timestamptz`, `date_trunc`, window frames over intervals and `jsonb`; SQLite has
 * none of them and stores instants as microseconds since the epoch. What cannot be shared is here,
 * one implementation per [SqlDialect]; everything above it — the ports, the services, the two
 * analytics adapters — is written once and never asks which store is behind them.
 *
 * The two `...FromEvents` fragments are the single definition of what a rollup row means: the
 * refresher inserts their output, and a read uses the very same fragments for the slices of a
 * window the rollups do not cover yet. The dashboard therefore cannot drift from the rollups, and
 * a fresh deployment (no rollups yet) answers from the identical aggregation.
 */
interface AnalyticsSql {
    /** Rollup dimensions, matching the breakdown endpoints. */
    object Dimension {
        const val ROUTE = "route"
        const val COUNTRY = "country"
        const val SCREEN = "screen"
        const val USER_AGENT = "user_agent"
        const val EVENT = "event"
    }

    /** The value to bind where a statement compares or stores an instant. */
    fun instant(instant: Instant): Any

    /** Reads the instant a statement of this dialect returned in [column]. */
    fun readInstant(
        rs: ResultSet,
        column: Int,
    ): Instant

    /** Reads a nullable instant column. */
    fun readInstantOrNull(
        rs: ResultSet,
        column: Int,
    ): Instant?

    // ----- reads straight from the event log (no rollups) -----

    fun eventSummary(): String

    /** @param buckets the chart buckets to group into; see [bucketValues]. */
    fun eventTimeSeries(buckets: List<BucketRange>): String

    fun eventRoutes(): String

    // ----- events -> rollup rows -----

    fun sessionRowsFromEvents(
        fromParameter: String,
        toParameter: String,
        propertyFilter: String = "",
    ): String

    fun dimensionRowsFromEvents(
        fromParameter: String,
        toParameter: String,
        propertyFilter: String = "",
    ): String

    // ----- hour rows -> one local day of day rows -----

    /**
     * The session day rows of the local day between `:from` and `:to`, keyed by `:day`.
     *
     * One day per statement, because a local day is only 24 hours when no clock changes: the
     * caller walks the reporting time zone's midnights and hands each day over, so the store never
     * has to convert an instant into a wall-clock day.
     */
    fun sessionDayRows(): String

    fun dimensionDayRows(): String

    // ----- maintenance -----

    val deleteSessionHours: String

    fun insertSessionHours(): String

    val deleteDimensionHours: String

    fun insertDimensionHours(): String

    val deleteSessionDays: String

    fun insertSessionDays(): String

    val deleteDimensionDays: String

    fun insertDimensionDays(): String

    val coverage: String

    val coverageForUpdate: String

    val storeCoverage: String

    val earliestEvent: String

    // ----- reads over the rollups -----

    fun rollupSummary(): String

    /** @param buckets the chart buckets to group into; see [bucketValues]. */
    fun rollupTimeSeries(buckets: List<BucketRange>): String

    fun rollupBreakdown(): String

    fun rollupEventBreakdown(): String

    companion object {
        fun of(dialect: SqlDialect): AnalyticsSql =
            when (dialect) {
                SqlDialect.POSTGRES -> PostgresAnalyticsSql
                SqlDialect.SQLITE -> SqliteAnalyticsSql
            }

        /**
         * The `VALUES` list of a bucket list: `(:b0Start, :b0End), (:b1Start, :b1End), ...`.
         *
         * Handing the buckets in as a range list is what keeps both dialects free of calendar
         * arithmetic: the buckets were derived from the reporting time zone once, in Kotlin.
         */
        fun bucketValues(buckets: List<BucketRange>): String =
            buckets.indices.joinToString(", ") { index -> "(:b${index}Start, :b${index}End)" }

        /** Binds the `:bNStart`/`:bNEnd` placeholders [bucketValues] produced. */
        fun MapSqlParameterSource.addBuckets(
            buckets: List<BucketRange>,
            sql: AnalyticsSql,
        ): MapSqlParameterSource {
            buckets.forEachIndexed { index, bucket ->
                addValue("b${index}Start", sql.instant(bucket.from))
                addValue("b${index}End", sql.instant(bucket.to))
            }
            return this
        }
    }
}
