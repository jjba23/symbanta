/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.feature.events.adapter.outbound.persistence

import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

/**
 * Spring Data repository of the event log.
 *
 * Writes go through [org.springframework.data.repository.CrudRepository.saveAll]; the dashboard
 * reads are JPQL aggregations declared here because they all describe the same table and JPQL is
 * portable across the two stores. The reads JPQL cannot express — the session active-duration
 * window function (`LAG` over each session's events), the locale-aligned time-series buckets and
 * the route a URL maps to — live in
 * [org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.EventAnalyticsQueries],
 * which picks the statement for the store.
 */
interface EventJpaRepository : JpaRepository<EventEntity, UUID> {
    @Query(
        """
        select e from EventEntity e
        where e.name = :name
          and e.propertyId in (select p.id from PropertyEntity p where p.domain = :domain)
        order by e.createdAt desc
        """,
    )
    fun findConsoleEvents(
        @Param("domain") domain: String,
        @Param("name") name: String,
        pageable: Pageable,
    ): List<EventEntity>

    @Query(
        """
        select e.screenWidth as width,
               e.screenHeight as height,
               sum(case when e.name = :pageView then 1 else 0 end) as pageViews,
               count(distinct e.sessionId) as visitors
        from EventEntity e
        where e.propertyId = :propertyId
          and e.createdAt >= :from and e.createdAt <= :to
          and e.screenWidth is not null
          and e.screenHeight is not null
        group by e.screenWidth, e.screenHeight
        order by sum(case when e.name = :pageView then 1 else 0 end) desc, e.screenWidth asc, e.screenHeight asc
        """,
    )
    fun screenSizes(
        @Param("propertyId") propertyId: UUID,
        @Param("from") from: Instant,
        @Param("to") to: Instant,
        @Param("pageView") pageView: String,
    ): List<ScreenSizeRow>

    @Query(
        """
        select e.userAgent as userAgent,
               sum(case when e.name = :pageView then 1 else 0 end) as pageViews,
               count(distinct e.sessionId) as visitors
        from EventEntity e
        where e.propertyId = :propertyId
          and e.createdAt >= :from and e.createdAt <= :to
        group by e.userAgent
        order by sum(case when e.name = :pageView then 1 else 0 end) desc, e.userAgent asc
        """,
    )
    fun userAgents(
        @Param("propertyId") propertyId: UUID,
        @Param("from") from: Instant,
        @Param("to") to: Instant,
        @Param("pageView") pageView: String,
    ): List<UserAgentRow>

    @Query(
        """
        select e.name as eventName,
               count(e) as occurrences,
               count(distinct e.sessionId) as visitors
        from EventEntity e
        where e.propertyId = :propertyId
          and e.createdAt >= :from and e.createdAt <= :to
        group by e.name
        order by count(e) desc, e.name asc
        """,
    )
    fun events(
        @Param("propertyId") propertyId: UUID,
        @Param("from") from: Instant,
        @Param("to") to: Instant,
    ): List<EventCountRow>

    @Query(
        """
        select coalesce(e.country, 'ZZ') as country,
               sum(case when e.name = :pageView then 1 else 0 end) as pageViews,
               count(distinct e.sessionId) as visitors
        from EventEntity e
        where e.propertyId = :propertyId
          and e.createdAt >= :from and e.createdAt <= :to
        group by coalesce(e.country, 'ZZ')
        order by sum(case when e.name = :pageView then 1 else 0 end) desc, coalesce(e.country, 'ZZ') asc
        """,
    )
    fun countries(
        @Param("propertyId") propertyId: UUID,
        @Param("from") from: Instant,
        @Param("to") to: Instant,
        @Param("pageView") pageView: String,
    ): List<CountryRow>
}

interface ScreenSizeRow {
    val width: Int
    val height: Int
    val pageViews: Long?
    val visitors: Long
}

interface UserAgentRow {
    val userAgent: String?
    val pageViews: Long?
    val visitors: Long
}

interface EventCountRow {
    val eventName: String
    val occurrences: Long
    val visitors: Long
}

interface CountryRow {
    val country: String
    val pageViews: Long?
    val visitors: Long
}
