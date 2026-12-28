/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql

import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql.Companion.bucketValues
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql.Dimension
import org.jointhefreeworld.symbanta.feature.statistics.domain.BucketRange
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The PostgreSQL statements: `timestamptz` columns, `date_trunc`, `FILTER`, `LATERAL` and
 * `jsonb`, which is what the `db/migration/postgresql` schema is built for.
 */
object PostgresAnalyticsSql : AnalyticsSql {
    override fun instant(instant: Instant): Any = instant.atOffset(ZoneOffset.UTC)

    override fun readInstant(
        rs: ResultSet,
        column: Int,
    ): Instant = rs.getObject(column, OffsetDateTime::class.java).toInstant()

    override fun readInstantOrNull(
        rs: ResultSet,
        column: Int,
    ): Instant? = rs.getObject(column, OffsetDateTime::class.java)?.toInstant()

    // ----- reads straight from the event log -----

    /**
     * Page views, visitors, bounce rate and average active duration in one pass.
     *
     * The sessions CTE pairs each event with the previous one in its session (`LAG`), and
     * everything else is an aggregate over its rows. Page views and visitors keep the half-open
     * `[from, to)` bound; the gap that measures active time also admits an event exactly at `to`,
     * so a session's last interval is not lost.
     */
    override fun eventSummary(): String =
        """
        WITH session_events AS (
            SELECT e.session_id,
                   e.event_name,
                   e.created_at,
                   EXTRACT(EPOCH FROM (e.created_at - LAG(e.created_at) OVER (PARTITION BY e.session_id ORDER BY e.created_at))) AS gap_sec
            FROM events e
            WHERE e.property_id = :propertyId
              AND e.created_at >= :from AND e.created_at <= :to
              AND e.session_id IS NOT NULL
        ),
        sessions AS (
            SELECT session_id,
                   COUNT(*) FILTER (WHERE event_name = :pageView AND created_at < :to) AS pv_count,
                   SUM(CASE WHEN gap_sec <= 30 THEN gap_sec * 1000 ELSE 0 END) FILTER (WHERE gap_sec IS NOT NULL) AS active_ms
            FROM session_events
            GROUP BY session_id
            HAVING COUNT(*) FILTER (WHERE created_at < :to) > 0
        )
        SELECT
            COALESCE(SUM(s.pv_count), 0) AS "pageViews",
            COUNT(s.session_id) AS "visitors",
            COALESCE(
                (COUNT(*) FILTER (WHERE s.pv_count = 1 AND COALESCE(s.active_ms, 0) < 10000)::numeric /
                 NULLIF(COUNT(s.session_id), 0)) * 100,
                0.00
            )::numeric AS "bounceRate",
            COALESCE(AVG(s.active_ms), 0.0)::double precision AS "avgDurationMs"
        FROM sessions s
        """

    /**
     * The buckets come from the caller (see [bucketValues]), so the truncation happens in the
     * reporting time zone rather than in the database session's: a `timestamptz` truncated directly
     * uses the server's `TimeZone` and produced bucket keys the adapter never generated.
     */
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

    override fun eventRoutes(): String =
        """
        SELECT regexp_replace(e.url, '^https?://' || :domain, '') AS "route",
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
                   SUM(CASE WHEN gap_us IS NULL OR gap_us > 30000000 THEN 0 ELSE gap_us END),
                   0
               ) AS active_us,
               MIN(created_at) AS first_at,
               MAX(created_at) AS last_at
        FROM (
            SELECT ordered.property_id, ordered.session_id, ordered.bucket, ordered.event_name,
                   ordered.created_at,
                   CASE WHEN ordered.previous_at IS NULL THEN NULL
                        ELSE round(EXTRACT(EPOCH FROM (ordered.created_at - ordered.previous_at)) * 1000000)::bigint
                   END AS gap_us
            FROM (
                SELECT e.property_id,
                       coalesce(e.session_id, '') AS session_id,
                       date_trunc('hour', e.created_at AT TIME ZONE 'UTC') AT TIME ZONE 'UTC' AS bucket,
                       e.event_name,
                       e.created_at,
                       LAG(e.created_at) OVER (
                           PARTITION BY e.property_id, coalesce(e.session_id, ''),
                                        date_trunc('hour', e.created_at AT TIME ZONE 'UTC')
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
                   date_trunc('hour', e.created_at AT TIME ZONE 'UTC') AT TIME ZONE 'UTC' AS bucket,
                   coalesce(e.session_id, '') AS session_id,
                   e.event_name,
                   d.dimension,
                   d.value,
                   d.value_is_null
            FROM events e
            JOIN properties p ON p.id = e.property_id
            CROSS JOIN LATERAL (VALUES
                ('${Dimension.ROUTE}', coalesce(regexp_replace(e.url, '^https?://' || p.domain, ''), ''), e.url IS NULL),
                ('${Dimension.COUNTRY}', coalesce(e.country, 'ZZ'), false),
                ('${Dimension.SCREEN}',
                 CASE WHEN e.screen_width IS NULL OR e.screen_height IS NULL THEN NULL
                      ELSE e.screen_width::text || 'x' || e.screen_height::text END,
                 false),
                ('${Dimension.USER_AGENT}', coalesce(e.user_agent, ''), e.user_agent IS NULL),
                ('${Dimension.EVENT}', e.event_name, false)
            ) AS d(dimension, value, value_is_null)
            WHERE e.created_at >= $fromParameter
              AND e.created_at < $toParameter
              $propertyFilter
              AND d.value IS NOT NULL
        ) exploded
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
                             AND first_at - previous_last <= INTERVAL '30 seconds'
                            THEN round(EXTRACT(EPOCH FROM (first_at - previous_last)) * 1000000)::bigint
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

    override val coverageForUpdate: String =
        "SELECT covered_through FROM stats_rollup_state WHERE name = 'analytics' FOR UPDATE"

    override val storeCoverage: String =
        """
        INSERT INTO stats_rollup_state (name, covered_through) VALUES ('analytics', :coveredThrough)
        ON CONFLICT (name) DO UPDATE SET covered_through = EXCLUDED.covered_through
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
        ${dimensionRowsFromEvents(":rawBeforeFrom", ":rawBeforeTo", RAW_DIMENSION_FILTER)}
        UNION ALL
        ${dimensionRowsFromEvents(":rawAfterFrom", ":rawAfterTo", RAW_DIMENSION_FILTER)}
        """

    /** The rollup branches filter by dimension too, so the raw slices of a breakdown must as well. */
    private const val RAW_DIMENSION_FILTER = "AND e.property_id = :propertyId AND d.dimension = :dimension"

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
                                      AND first_at - previous_last <= INTERVAL '30 seconds'
                                     THEN round(EXTRACT(EPOCH FROM (first_at - previous_last)) * 1000000)::bigint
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
                   (COUNT(*) FILTER (WHERE pv_count = 1 AND COALESCE(active_us, 0) < 10000000))::numeric
                   / NULLIF(COUNT(*), 0) * 100,
                   0.00
               ) AS "bounceRate",
               COALESCE(AVG(active_us / 1000.0), 0.0)::double precision AS "avgDurationMs"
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
