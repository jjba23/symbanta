/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.withLoggingContext
import org.jointhefreeworld.symbanta.feature.events.adapter.outbound.persistence.EventJpaRepository
import org.jointhefreeworld.symbanta.feature.events.domain.EventNames
import org.jointhefreeworld.symbanta.feature.properties.port.outbound.PropertyRepositoryPort
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.EventAnalyticsQueries
import org.jointhefreeworld.symbanta.feature.statistics.domain.CountryStat
import org.jointhefreeworld.symbanta.feature.statistics.domain.EventStat
import org.jointhefreeworld.symbanta.feature.statistics.domain.RouteStat
import org.jointhefreeworld.symbanta.feature.statistics.domain.ScreenSizeStat
import org.jointhefreeworld.symbanta.feature.statistics.domain.StatsSummary
import org.jointhefreeworld.symbanta.feature.statistics.domain.TimeBuckets
import org.jointhefreeworld.symbanta.feature.statistics.domain.TimeGranularity
import org.jointhefreeworld.symbanta.feature.statistics.domain.TimeSeriesPoint
import org.jointhefreeworld.symbanta.feature.statistics.domain.UserAgentStat
import org.jointhefreeworld.symbanta.feature.statistics.port.outbound.AnalyticsQueryPort
import org.jointhefreeworld.symbanta.shared.domain.DateRange
import org.jointhefreeworld.symbanta.shared.domain.ReportingPeriodResolver
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

/**
 * Analytics read port implemented on top of the event log.
 *
 * Property lookup goes through the properties port (the published contract of that feature), the
 * plain aggregates are JPQL queries on [EventJpaRepository], and the three that JPQL cannot spell
 * (session summary, time series, routes) go through [EventAnalyticsQueries], which picks the
 * statement for the store. The domain's event window is resolved once per call and an unknown
 * domain yields zeroes/empty lists.
 *
 * Time-series buckets are generated in the reporting time zone, handed to the query as ranges, and
 * merged with the grouped rows so the result is zero-filled even for windows without traffic.
 */
open class JpaAnalyticsQueryAdapter(
    private val properties: PropertyRepositoryPort,
    private val events: EventJpaRepository,
    private val queries: EventAnalyticsQueries,
) : AnalyticsQueryPort {
    private val logger = KotlinLogging.logger {}

    @Transactional(readOnly = true)
    override fun summary(
        domain: String,
        range: DateRange,
    ): StatsSummary =
        withLoggingContext(
            "domain" to domain,
            "from" to range.from.toString(),
            "to" to range.to.toString(),
        ) {
            logger.debug { "Fetching analytics stats summary from database" }

            val property = properties.byDomain(domain) ?: return@withLoggingContext EMPTY_SUMMARY
            // Counts and session behaviour come from one pass; see the query's own comment.
            val counts = queries.sessionSummary(property.id.value, range.from, range.to, EventNames.PAGE_VIEW)

            StatsSummary(
                pageViews = counts.pageViews,
                visitors = counts.visitors,
                bounceRate = counts.bounceRate,
                averageDurationMillis = BigDecimal.valueOf(counts.avgDurationMs),
            )
        }

    @Transactional(readOnly = true)
    override fun timeSeries(
        domain: String,
        range: DateRange,
        granularity: TimeGranularity,
    ): List<TimeSeriesPoint> {
        logger.debug { "Fetching time-series analytics stats from database" }

        val window = TimeBuckets.bounded(range, ReportingPeriodResolver.ZONE_ID, granularity)
        val buckets = TimeBuckets.of(window, ReportingPeriodResolver.ZONE_ID, granularity)
        val property = properties.byDomain(domain)

        val counts =
            if (property == null) {
                emptyMap()
            } else {
                queries
                    .timeSeries(
                        property.id.value,
                        window,
                        TimeBuckets.ranges(window, ReportingPeriodResolver.ZONE_ID, granularity),
                        EventNames.PAGE_VIEW,
                    ).associate { it.bucket to it }
            }

        return buckets.map { bucket ->
            val row = counts[bucket]
            TimeSeriesPoint(
                timestamp = bucket,
                pageViews = row?.pageViews ?: 0,
                visitors = row?.visitors ?: 0,
            )
        }
    }

    @Transactional(readOnly = true)
    override fun screenSizes(
        domain: String,
        range: DateRange,
    ): List<ScreenSizeStat> {
        logger.debug { "Fetching screen sizes breakdown from database" }

        val property = properties.byDomain(domain) ?: return emptyList()

        return events
            .screenSizes(property.id.value, range.from, range.to, EventNames.PAGE_VIEW)
            .map { ScreenSizeStat(width = it.width, height = it.height, pageViews = it.pageViews ?: 0, visitors = it.visitors) }
    }

    @Transactional(readOnly = true)
    override fun userAgents(
        domain: String,
        range: DateRange,
    ): List<UserAgentStat> {
        logger.debug { "Fetching user agents breakdown from database" }

        val property = properties.byDomain(domain) ?: return emptyList()

        return events
            .userAgents(property.id.value, range.from, range.to, EventNames.PAGE_VIEW)
            .map { UserAgentStat(userAgent = it.userAgent ?: "???", pageViews = it.pageViews ?: 0, visitors = it.visitors) }
    }

    @Transactional(readOnly = true)
    override fun routes(
        domain: String,
        range: DateRange,
    ): List<RouteStat> {
        logger.debug { "Fetching routes breakdown from database" }

        val property = properties.byDomain(domain) ?: return emptyList()

        return queries
            .routes(property.id.value, domain, range.from, range.to, EventNames.PAGE_VIEW)
            .map { RouteStat(route = it.route ?: "???", pageViews = it.pageViews, visitors = it.visitors) }
    }

    @Transactional(readOnly = true)
    override fun events(
        domain: String,
        range: DateRange,
    ): List<EventStat> {
        logger.debug { "Fetching event type breakdown from database" }

        val property = properties.byDomain(domain) ?: return emptyList()

        return events
            .events(property.id.value, range.from, range.to)
            .map { EventStat(eventName = it.eventName, occurrences = it.occurrences, visitors = it.visitors) }
    }

    @Transactional(readOnly = true)
    override fun countries(
        domain: String,
        range: DateRange,
    ): List<CountryStat> {
        logger.debug { "Fetching country breakdown from database" }

        val property = properties.byDomain(domain) ?: return emptyList()

        return events
            .countries(property.id.value, range.from, range.to, EventNames.PAGE_VIEW)
            .map { CountryStat(country = it.country, pageViews = it.pageViews ?: 0, visitors = it.visitors) }
    }

    private companion object {
        val EMPTY_SUMMARY = StatsSummary(pageViews = 0, visitors = 0, bounceRate = BigDecimal.ZERO, averageDurationMillis = BigDecimal.ZERO)
    }
}
