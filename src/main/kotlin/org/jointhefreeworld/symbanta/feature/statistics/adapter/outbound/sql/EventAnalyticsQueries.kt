/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql

import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql.Companion.addBuckets
import org.jointhefreeworld.symbanta.feature.statistics.domain.BucketRange
import org.jointhefreeworld.symbanta.shared.domain.DateRange
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * The reads that answer straight from the event log and cannot be expressed in JPQL: the session
 * summary (a `LAG` window over each session's events), the time series (grouped into the chart's
 * buckets) and the route a URL maps to.
 *
 * The statements come from [AnalyticsSql], so the same call answers on either store; the adapter
 * above only sees the rows.
 */
open class EventAnalyticsQueries(
    private val jdbc: NamedParameterJdbcTemplate,
    private val sql: AnalyticsSql,
) {
    /** Page views, visitors, bounce rate and average active duration in one pass. */
    fun sessionSummary(
        propertyId: UUID,
        from: Instant,
        to: Instant,
        pageView: String,
    ): SessionSummaryRow =
        jdbc
            .query(
                sql.eventSummary(),
                MapSqlParameterSource()
                    .addWindow(propertyId, from, to)
                    .addValue("pageView", pageView),
            ) { rs, _ ->
                SessionSummaryRow(
                    pageViews = rs.getLong("pageViews"),
                    visitors = rs.getLong("visitors"),
                    bounceRate = rs.getBigDecimal("bounceRate"),
                    avgDurationMs = rs.getDouble("avgDurationMs"),
                )
            }.first()

    /**
     * Counts per bucket of [window], keyed by the bucket's start. Buckets without traffic are
     * absent: the adapter zero-fills them from the chart's own bucket list.
     */
    fun timeSeries(
        propertyId: UUID,
        window: DateRange,
        buckets: List<BucketRange>,
        pageView: String,
    ): List<TimeSeriesRow> {
        if (buckets.isEmpty()) return emptyList()

        return jdbc.query(
            sql.eventTimeSeries(buckets),
            MapSqlParameterSource()
                .addWindow(propertyId, window.from, window.to)
                .addValue("pageView", pageView)
                .addBuckets(buckets, sql),
        ) { rs, _ ->
            TimeSeriesRow(
                bucket = sql.readInstant(rs, 1),
                pageViews = rs.getLong("pageViews"),
                visitors = rs.getLong("visitors"),
            )
        }
    }

    /** Page views and visitors per route, the scheme and domain stripped from the URL. */
    fun routes(
        propertyId: UUID,
        domain: String,
        from: Instant,
        to: Instant,
        pageView: String,
    ): List<RouteRow> =
        jdbc.query(
            sql.eventRoutes(),
            MapSqlParameterSource()
                .addWindow(propertyId, from, to)
                .addValue("domain", domain)
                .addValue("pageView", pageView),
        ) { rs, _ ->
            RouteRow(
                route = rs.getString("route"),
                pageViews = rs.getLong("pageViews"),
                visitors = rs.getLong("visitors"),
            )
        }

    private fun MapSqlParameterSource.addWindow(
        propertyId: UUID,
        from: Instant,
        to: Instant,
    ): MapSqlParameterSource =
        addValue("propertyId", propertyId)
            .addValue("from", sql.instant(from))
            .addValue("to", sql.instant(to))
}

data class SessionSummaryRow(
    val pageViews: Long,
    val visitors: Long,
    val bounceRate: BigDecimal,
    val avgDurationMs: Double,
)

data class TimeSeriesRow(
    val bucket: Instant,
    val pageViews: Long,
    val visitors: Long,
)

data class RouteRow(
    val route: String?,
    val pageViews: Long,
    val visitors: Long,
)
