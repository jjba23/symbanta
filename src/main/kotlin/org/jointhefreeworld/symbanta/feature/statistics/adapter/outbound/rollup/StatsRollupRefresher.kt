/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.rollup

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jointhefreeworld.symbanta.feature.events.domain.EventNames
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql
import org.jointhefreeworld.symbanta.feature.statistics.domain.TimeBuckets
import org.jointhefreeworld.symbanta.shared.domain.ReportingPeriodResolver
import org.jointhefreeworld.symbanta.shared.port.outbound.ClockPort
import org.springframework.dao.EmptyResultDataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Maintains the pre-aggregated analytics tables.
 *
 * Each run rebuilds the buckets whose contents can still change and advances the coverage
 * watermark, so a dashboard read never has to look at the event log except for the slices the
 * rollups do not cover yet (see [RollupWindow]).
 *
 * A run is one transaction: readers keep seeing the previous rows until the new ones are committed,
 * so a bucket is never observed half-built.
 *
 * Buckets are rebuilt rather than updated in place, which also repairs late arrivals: an event is
 * timestamped when it is ingested and committed a few milliseconds later, so a batch can land after
 * the bucket it belongs to was built. The tick that closes an hour rebuilds that whole hour again.
 */
class StatsRollupRefresher(
    private val jdbc: NamedParameterJdbcTemplate,
    private val clock: ClockPort,
    transactionManager: PlatformTransactionManager,
    private val sql: AnalyticsSql,
    private val zone: ZoneId = ReportingPeriodResolver.ZONE_ID,
) {
    private val logger = KotlinLogging.logger {}

    // An explicit template rather than @Transactional: the refresh calls its own helpers, and a
    // proxy would leave them outside the transaction (or, worse, run on a proxy instance with no
    // injected state).
    private val transactions = TransactionTemplate(transactionManager)

    /**
     * Brings the rollups up to "now" and returns the instant they are valid through.
     *
     * Everything before the returned instant is represented in the rollup tables; the current
     * hour is represented as of this run, which is why the watermark is a plain instant and not an
     * hour boundary.
     */
    fun refresh(): Instant = transactions.execute { refreshInTransaction() }

    private fun refreshInTransaction(): Instant {
        val startedAt = clock.now()
        val covered = lockCoverage()
        val currentHour = TimeBuckets.floorToHour(startedAt)

        // Catch up on every whole hour since the last run (or since the first event ever, which is
        // the backfill a deployment runs once after the migration).
        val start = covered?.let { TimeBuckets.floorToHour(it) } ?: earliestEventHour() ?: currentHour
        val caughtUpFrom = start.coerceAtMost(currentHour)
        if (caughtUpFrom.isBefore(currentHour)) {
            rebuildHours(caughtUpFrom, currentHour)
            logger.info {
                "Rolled up analytics from $caughtUpFrom to $currentHour (" +
                    "${ChronoUnit.HOURS.between(caughtUpFrom, currentHour)} hour buckets)"
            }
        }

        // The hour in progress is rebuilt on every run so "today" stays close to real time.
        rebuildHours(currentHour, currentHour.plus(1, ChronoUnit.HOURS))

        rebuildDays(
            TimeBuckets.floorToLocalMidnight(caughtUpFrom, zone),
            TimeBuckets.nextLocalMidnight(startedAt, zone),
        )

        // The watermark is taken after the builds: rows may contain an event that was committed
        // while they were being read, and a reader that trusted `startedAt` would then also pick
        // that event up from the raw tail. Ending the coverage later can only miss an event (fixed
        // by the next rebuild of its bucket), never count one twice.
        // Truncated to the precision the column stores, so a read sees the same instant this
        // call returns instead of one that was rounded on the way into the store.
        val coveredThrough = clock.now().truncatedTo(ChronoUnit.MICROS)
        storeCoverage(coveredThrough)
        logger.debug { "Analytics rollups cover everything before $coveredThrough" }
        return coveredThrough
    }

    /** Instant the rollups are complete through, or null when nothing has been rolled up yet. */
    fun coveredThrough(): Instant? =
        try {
            jdbc.queryForObject(sql.coverage, NO_PARAMETERS) { rs, _ -> sql.readInstantOrNull(rs, 1) }
        } catch (_: EmptyResultDataAccessException) {
            null
        }

    // ----- buckets -----

    private fun rebuildHours(
        from: Instant,
        to: Instant,
    ) {
        if (!from.isBefore(to)) return

        val parameters = bounds(from, to) + PAGE_VIEW + ALL_DIMENSIONS
        jdbc.update(sql.deleteSessionHours, parameters)
        jdbc.update(sql.insertSessionHours(), parameters)
        jdbc.update(sql.deleteDimensionHours, parameters)
        jdbc.update(sql.insertDimensionHours(), parameters)
    }

    /**
     * One local day per statement: a day is a reporting-time-zone midnight to midnight, which no
     * store can derive from a UTC instant — SQLite has no time zone support, and truncating a
     * PostgreSQL `timestamptz` uses the server's zone. The days are walked here instead, and each
     * one's hour rows are folded into that day's rows.
     */
    private fun rebuildDays(
        from: Instant,
        to: Instant,
    ) {
        var day = from
        while (day.isBefore(to)) {
            val dayEnd = TimeBuckets.nextLocalMidnight(day, zone)
            val parameters = bounds(day, dayEnd) + PAGE_VIEW + ALL_DIMENSIONS + mapOf("day" to sql.instant(day))

            jdbc.update(sql.deleteSessionDays, parameters)
            jdbc.update(sql.insertSessionDays(), parameters)
            jdbc.update(sql.deleteDimensionDays, parameters)
            jdbc.update(sql.insertDimensionDays(), parameters)

            day = dayEnd
        }
    }

    // ----- state -----

    private fun lockCoverage(): Instant? =
        try {
            jdbc.queryForObject(sql.coverageForUpdate, NO_PARAMETERS) { rs, _ -> sql.readInstantOrNull(rs, 1) }
        } catch (_: EmptyResultDataAccessException) {
            null
        }

    private fun storeCoverage(instant: Instant) {
        jdbc.update(sql.storeCoverage, mapOf("coveredThrough" to sql.instant(instant)))
    }

    private fun earliestEventHour(): Instant? =
        jdbc
            .queryForObject(sql.earliestEvent, NO_PARAMETERS) { rs, _ -> sql.readInstantOrNull(rs, 1) }
            ?.let(TimeBuckets::floorToHour)

    private fun bounds(
        from: Instant,
        to: Instant,
    ): Map<String, Any> =
        mapOf(
            "from" to sql.instant(from),
            "to" to sql.instant(to),
        )

    private companion object {
        val NO_PARAMETERS: Map<String, Any> = emptyMap()

        val PAGE_VIEW = mapOf("pageView" to EventNames.PAGE_VIEW)

        /** The dimension rows are read for every dimension at once; the SQLite form asks for it. */
        val ALL_DIMENSIONS = mapOf("dimension" to null)
    }
}
