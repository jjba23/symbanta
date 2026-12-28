/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql

import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql.Companion.bucketValues
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql.Dimension
import org.jointhefreeworld.symbanta.feature.statistics.domain.BucketRange
import org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SqliteInstant
import java.sql.ResultSet
import java.time.Instant

/**
 * The SQLite statements, answering what [PostgresAnalyticsSql] answers from the
 * `db/migration/sqlite` schema.
 *
 * SQLite has no `timestamptz`, no `date_trunc`, no `AT TIME ZONE` and no `LATERAL`, so the two
 * things PostgreSQL's SQL delegates to the server happen here instead: instants are microseconds
 * since the epoch, so an hour bucket is integer division and an instant is a number to compare,
 * and the "one row per dimension" fan-out is a `UNION ALL` of the five dimensions. Bucketing a
 * window into local hours or days is not attempted at all — the caller passes the buckets in.
 */
object SqliteAnalyticsSql : AnalyticsSql {
    private const val MICROS_PER_HOUR = 3_600_000_000L
    private const val MICROS_PER_30_SECONDS = 30_000_000L
    private const val MICROS_PER_10_SECONDS = 10_000_000L

    override fun instant(instant: Instant): Any = SqliteInstant.toMicros(instant)

    override fun readInstant(
        rs: ResultSet,
        column: Int,
    ): Instant = SqliteInstant.ofMicros(rs.getLong(column))

    override fun readInstantOrNull(
        rs: ResultSet,
        column: Int,
    ): Instant? {
        val micros = rs.getLong(column)
        return if (rs.wasNull()) null else SqliteInstant.ofMicros(micros)
    }

    // ----- reads straight from the event log -----

    /** The same one-pass session summary as the PostgreSQL statement, in microseconds. */
    override fun eventSummary(): String =
        """
        WITH session_events AS (
            SELECT e.session_id,
                   e.event_name,
                   e.created_at,
                   e.created_at - LAG(e.created_at) OVER (PARTITION BY e.session_id ORDER BY e.created_at) AS gap_us
            FROM events e
            WHERE e.property_id = :propertyId
              AND e.created_at >= :from AND e.created_at <= :to
              AND e.session_id IS NOT NULL
        ),
        sessions AS (
            SELECT session_id,
                   COUNT(*) FILTER (WHERE event_name = :pageView AND created_at < :to) AS pv_count,
                   SUM(CASE WHEN gap_us <= $MICROS_PER_30_SECONDS THEN gap_us ELSE 0 END) FILTER (WHERE gap_us IS NOT NULL) AS active_us
            FROM session_events
            GROUP BY session_id
            HAVING COUNT(*) FILTER (WHERE created_at < :to) > 0
        )
        SELECT
            COALESCE(SUM(s.pv_count), 0) AS "pageViews",
            COUNT(s.session_id) AS "visitors",
            COALESCE(
                COUNT(*) FILTER (WHERE s.pv_count = 1 AND COALESCE(s.active_us, 0) < $MICROS_PER_10_SECONDS) * 100.0 /
                NULLIF(COUNT(s.session_id), 0),
                0.0
            ) AS "bounceRate",
            COALESCE(AVG(s.active_us / 1000.0), 0.0) AS "avgDurationMs"
        FROM sessions s
        """

    override fun eventTimeSeries(buckets: List<BucketRange>): String =
        """
        WITH buckets(bucket_start, bucket_end) AS (
            VALUES ${bucketValues(buckets)}
        )
        SELECT b.bucket_start AS "bucket",
               COUNT(*) FILTER (WHERE e.event_name = :pageView) AS "pageViews",
               COUNT(DISTINCT e.session_id) AS "visitors"
        FROM buckets b
        JOIN events e
          ON e.property_id = :propertyId
         AND e.created_at >= :from AND e.created_at < :to
         AND e.created_at >= b.bucket_start AND e.created_at < b.bucket_end
        GROUP BY b.bucket_start
        """

    /**
     * `regexp_replace` has no SQLite equivalent, so the scheme and domain are peeled off with
     * `substr`: an exact prefix match, as the pattern was anchored.
     */
    override fun eventRoutes(): String =
        """
        SELECT CASE
                   WHEN e.url IS NULL THEN NULL
                   WHEN substr(e.url, 1, 8 + length(:domain)) = 'https://' || :domain THEN substr(e.url, 9 + length(:domain))
                   WHEN substr(e.url, 1, 7 + length(:domain)) = 'http://' || :domain THEN substr(e.url, 8 + length(:domain))
                   ELSE e.url
               END AS "route",
               SUM(CASE WHEN e.event_name = :pageView THEN 1 ELSE 0 END) AS "pageViews",
               COUNT(DISTINCT e.session_id) AS "visitors"
        FROM events e
        WHERE e.property_id = :propertyId
          AND e.created_at >= :from AND e.created_at <= :to
        GROUP BY 1
        ORDER BY 2 DESC, 1
        """

    // ----- events -> rollup rows -----

    override fun sessionRowsFromEvents(
        fromParameter: String,
        toParameter: String,
        propertyFilter: String,
    ): String =
        """
        SELECT property_id, session_id, bucket,
               COUNT(*) AS events,
               COUNT(*) FILTER (WHERE event_name = :pageView) AS page_views,
               COALESCE(
                   SUM(CASE WHEN gap_us IS NULL OR gap_us > $MICROS_PER_30_SECONDS THEN 0 ELSE gap_us END),
                   0
               ) AS active_us,
               MIN(created_at) AS first_at,
               MAX(created_at) AS last_at
        FROM (
            SELECT ordered.property_id, ordered.session_id, ordered.bucket, ordered.event_name,
                   ordered.created_at,
                   ordered.created_at - ordered.previous_at AS gap_us
            FROM (
                SELECT e.property_id,
                       coalesce(e.session_id, '') AS session_id,
                       (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR AS bucket,
                       e.event_name,
                       e.created_at,
                       LAG(e.created_at) OVER (
                           PARTITION BY e.property_id, coalesce(e.session_id, ''),
                                        (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR
                           ORDER BY e.created_at
                       ) AS previous_at
                FROM events e
                WHERE e.created_at >= $fromParameter
                  AND e.created_at < $toParameter
                  $propertyFilter
            ) ordered
        ) gapped
        GROUP BY property_id, session_id, bucket
        """

    /**
     * The five dimensions of one event, as a `UNION ALL` rather than PostgreSQL's `LATERAL` values
     * list: a URL whose value is missing still produces a route row with an empty value and
     * `value_is_null`, while a screen without both sides produces none at all.
     *
     * `:dimension` narrows the statement to one dimension when set and leaves it open when null,
     * which is how the refresher reads all five in one pass and a breakdown reads just one.
     */
    override fun dimensionRowsFromEvents(
        fromParameter: String,
        toParameter: String,
        propertyFilter: String,
    ): String =
        """
        SELECT property_id, dimension, bucket, value, value_is_null, session_id,
               COUNT(*) AS events,
               COUNT(*) FILTER (WHERE event_name = :pageView) AS page_views
        FROM (
            SELECT e.property_id,
                   (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR AS bucket,
                   coalesce(e.session_id, '') AS session_id,
                   e.event_name,
                   '${Dimension.ROUTE}' AS dimension,
                   CASE
                       WHEN e.url IS NULL THEN ''
                       WHEN substr(e.url, 1, 8 + length(p.domain)) = 'https://' || p.domain THEN substr(e.url, 9 + length(p.domain))
                       WHEN substr(e.url, 1, 7 + length(p.domain)) = 'http://' || p.domain THEN substr(e.url, 8 + length(p.domain))
                       ELSE e.url
                   END AS value,
                   CASE WHEN e.url IS NULL THEN 1 ELSE 0 END AS value_is_null
            FROM events e
            JOIN properties p ON p.id = e.property_id
            WHERE e.created_at >= $fromParameter
              AND e.created_at < $toParameter
              $propertyFilter
            UNION ALL
            SELECT e.property_id,
                   (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR,
                   coalesce(e.session_id, ''),
                   e.event_name,
                   '${Dimension.COUNTRY}',
                   coalesce(e.country, 'ZZ'),
                   0
            FROM events e
            WHERE e.created_at >= $fromParameter
              AND e.created_at < $toParameter
              $propertyFilter
            UNION ALL
            SELECT e.property_id,
                   (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR,
                   coalesce(e.session_id, ''),
                   e.event_name,
                   '${Dimension.SCREEN}',
                   CASE WHEN e.screen_width IS NULL OR e.screen_height IS NULL THEN NULL
                        ELSE e.screen_width || 'x' || e.screen_height END,
                   0
            FROM events e
            WHERE e.created_at >= $fromParameter
              AND e.created_at < $toParameter
              $propertyFilter
            UNION ALL
            SELECT e.property_id,
                   (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR,
                   coalesce(e.session_id, ''),
                   e.event_name,
                   '${Dimension.USER_AGENT}',
                   coalesce(e.user_agent, ''),
                   CASE WHEN e.user_agent IS NULL THEN 1 ELSE 0 END
            FROM events e
            WHERE e.created_at >= $fromParameter
              AND e.created_at < $toParameter
              $propertyFilter
            UNION ALL
            SELECT e.property_id,
                   (e.created_at / $MICROS_PER_HOUR) * $MICROS_PER_HOUR,
                   coalesce(e.session_id, ''),
                   e.event_name,
                   '${Dimension.EVENT}',
                   e.event_name,
                   0
            FROM events e
            WHERE e.created_at >= $fromParameter
              AND e.created_at < $toParameter
              $propertyFilter
        ) exploded
        WHERE value IS NOT NULL
          AND (:dimension IS NULL OR dimension = :dimension)
        GROUP BY property_id, dimension, bucket, value, value_is_null, session_id
        """

    // ----- hour rows -> one local day of day rows -----

    override fun sessionDayRows(): String =
        """
        WITH hours AS (
            SELECT property_id, session_id, events, page_views, active_us, first_at, last_at, bucket
            FROM stats_session_bucket
            WHERE bucket_width = 'hour'
              AND bucket >= :from
              AND bucket < :to
        ),
        ordered AS (
            SELECT hours.*, LAG(last_at) OVER (PARTITION BY property_id, session_id ORDER BY bucket) AS previous_last
            FROM hours
        )
        SELECT property_id, :day AS day, session_id,
               SUM(events) AS events,
               SUM(page_views) AS page_views,
               SUM(active_us) + COALESCE(
                   SUM(CASE WHEN previous_last IS NOT NULL
                             AND first_at - previous_last <= $MICROS_PER_30_SECONDS
                            THEN first_at - previous_last
                            ELSE 0 END),
                   0
               ) AS active_us,
               MIN(first_at) AS first_at,
               MAX(last_at) AS last_at
        FROM ordered
        GROUP BY property_id, session_id
        """

    override fun dimensionDayRows(): String =
        """
        SELECT property_id, dimension, :day AS day, value, value_is_null, session_id,
               SUM(events) AS events,
               SUM(page_views) AS page_views
        FROM stats_dimension_bucket
        WHERE bucket_width = 'hour'
          AND bucket >= :from
          AND bucket < :to
        GROUP BY property_id, dimension, value, value_is_null, session_id
        """

    // ----- maintenance -----

    override val deleteSessionHours: String =
        "DELETE FROM stats_session_bucket WHERE bucket_width = 'hour' AND bucket >= :from AND bucket < :to"

    override fun insertSessionHours(): String =
        """
        INSERT INTO stats_session_bucket
            (property_id, bucket_width, bucket, session_id, events, page_views, active_us, first_at, last_at)
        SELECT property_id, 'hour', bucket, session_id, events, page_views, active_us, first_at, last_at
        FROM (${sessionRowsFromEvents(":from", ":to")}) rows
        """

    override val deleteDimensionHours: String =
        "DELETE FROM stats_dimension_bucket WHERE bucket_width = 'hour' AND bucket >= :from AND bucket < :to"

    override fun insertDimensionHours(): String =
        """
        INSERT INTO stats_dimension_bucket
            (property_id, dimension, bucket_width, bucket, value, value_is_null, session_id, events, page_views)
        SELECT property_id, dimension, 'hour', bucket, value, value_is_null, session_id, events, page_views
        FROM (${dimensionRowsFromEvents(":from", ":to")}) rows
        """

    override val deleteSessionDays: String =
        "DELETE FROM stats_session_bucket WHERE bucket_width = 'day' AND bucket >= :from AND bucket < :to"

    override fun insertSessionDays(): String =
        """
        INSERT INTO stats_session_bucket
            (property_id, bucket_width, bucket, session_id, events, page_views, active_us, first_at, last_at)
        SELECT property_id, 'day', day, session_id, events, page_views, active_us, first_at, last_at
        FROM (${sessionDayRows()}) rows
        """

    override val deleteDimensionDays: String =
        "DELETE FROM stats_dimension_bucket WHERE bucket_width = 'day' AND bucket >= :from AND bucket < :to"

    override fun insertDimensionDays(): String =
        """
        INSERT INTO stats_dimension_bucket
            (property_id, dimension, bucket_width, bucket, value, value_is_null, session_id, events, page_views)
        SELECT property_id, dimension, 'day', day, value, value_is_null, session_id, events, page_views
        FROM (${dimensionDayRows()}) rows
        """

    override val coverage: String =
        "SELECT covered_through FROM stats_rollup_state WHERE name = 'analytics'"

    /** SQLite has no row locks: one writer at a time already serialises the refresh. */
    override val coverageForUpdate: String = coverage

    override val storeCoverage: String =
        """
        INSERT INTO stats_rollup_state (name, covered_through) VALUES ('analytics', :coveredThrough)
        ON CONFLICT (name) DO UPDATE SET covered_through = excluded.covered_through
        """

    override val earliestEvent: String = "SELECT MIN(created_at) FROM events"

    // ----- reads over the rollups -----

    private fun sessionRowSources(): String =
        """
        SELECT property_id, session_id, bucket, events, page_views, active_us, first_at, last_at
        FROM stats_session_bucket
        WHERE property_id = :propertyId
          AND bucket_width = 'day'
          AND bucket >= :dayFrom AND bucket < :dayTo
        UNION ALL
        SELECT property_id, session_id, bucket, events, page_views, active_us, first_at, last_at
        FROM stats_session_bucket
        WHERE property_id = :propertyId
          AND bucket_width = 'hour'
          AND bucket >= :hourFrom AND bucket < :hourTo
          AND NOT (bucket >= :dayFrom AND bucket < :dayTo)
        UNION ALL
        ${sessionRowsFromEvents(":rawBeforeFrom", ":rawBeforeTo", "AND e.property_id = :propertyId")}
        UNION ALL
        ${sessionRowsFromEvents(":rawAfterFrom", ":rawAfterTo", "AND e.property_id = :propertyId")}
        """

    private fun dimensionRowSources(): String =
        """
        SELECT property_id, dimension, bucket, value, value_is_null, session_id, events, page_views
        FROM stats_dimension_bucket
        WHERE property_id = :propertyId
          AND dimension = :dimension
          AND bucket_width = 'day'
          AND bucket >= :dayFrom AND bucket < :dayTo
        UNION ALL
        SELECT property_id, dimension, bucket, value, value_is_null, session_id, events, page_views
        FROM stats_dimension_bucket
        WHERE property_id = :propertyId
          AND dimension = :dimension
          AND bucket_width = 'hour'
          AND bucket >= :hourFrom AND bucket < :hourTo
          AND NOT (bucket >= :dayFrom AND bucket < :dayTo)
        UNION ALL
        ${dimensionRowsFromEvents(":rawBeforeFrom", ":rawBeforeTo", "AND e.property_id = :propertyId")}
        UNION ALL
        ${dimensionRowsFromEvents(":rawAfterFrom", ":rawAfterTo", "AND e.property_id = :propertyId")}
        """

    override fun rollupSummary(): String =
        """
        WITH rows AS (
            ${sessionRowSources()}
        ),
        stitched AS (
            SELECT session_id, events, page_views, active_us, first_at,
                   LAG(last_at) OVER (PARTITION BY session_id ORDER BY first_at, bucket) AS previous_last
            FROM rows
            WHERE session_id <> ''
        ),
        sessions AS (
            SELECT SUM(page_views) AS pv_count,
                   CASE WHEN SUM(events) > 1
                        THEN SUM(active_us) + COALESCE(
                            SUM(CASE WHEN previous_last IS NOT NULL
                                      AND first_at - previous_last <= $MICROS_PER_30_SECONDS
                                     THEN first_at - previous_last
                                     ELSE 0 END),
                            0
                        )
                   END AS active_us
            FROM stitched
            GROUP BY session_id
        )
        SELECT COALESCE(SUM(pv_count), 0) AS "pageViews",
               COUNT(*) AS "visitors",
               COALESCE(
                   COUNT(*) FILTER (WHERE pv_count = 1 AND COALESCE(active_us, 0) < $MICROS_PER_10_SECONDS) * 100.0 /
                   NULLIF(COUNT(*), 0),
                   0.0
               ) AS "bounceRate",
               COALESCE(AVG(active_us / 1000.0), 0.0) AS "avgDurationMs"
        FROM sessions
        """

    override fun rollupTimeSeries(buckets: List<BucketRange>): String =
        """
        WITH buckets(bucket_start, bucket_end) AS (
            VALUES ${bucketValues(buckets)}
        ),
        rows AS (
            ${sessionRowSources()}
        )
        SELECT b.bucket_start AS "bucket",
               SUM(r.page_views) AS "pageViews",
               COUNT(DISTINCT NULLIF(r.session_id, '')) AS "visitors"
        FROM rows r
        JOIN buckets b ON r.bucket >= b.bucket_start AND r.bucket < b.bucket_end
        GROUP BY b.bucket_start
        """

    override fun rollupBreakdown(): String =
        """
        WITH rows AS (
            ${dimensionRowSources()}
        )
        SELECT CASE WHEN value_is_null THEN NULL ELSE value END AS "value",
               SUM(page_views) AS "pageViews",
               COUNT(DISTINCT NULLIF(session_id, '')) AS "visitors"
        FROM rows
        GROUP BY 1
        ORDER BY 2 DESC, 1
        """

    override fun rollupEventBreakdown(): String =
        """
        WITH rows AS (
            ${dimensionRowSources()}
        )
        SELECT value AS "eventName",
               SUM(events) AS "occurrences",
               COUNT(DISTINCT NULLIF(session_id, '')) AS "visitors"
        FROM rows
        GROUP BY 1
        ORDER BY 2 DESC, 1
        """
}
