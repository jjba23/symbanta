/* symbanta
*
* SPDX-License-Identifier: MIT
* Copyright © Josep Bigorra <jjbigorra@gmail.com>
*/

package org.jointhefreeworld.symbanta.config

import io.micrometer.core.instrument.MeterRegistry
import org.jointhefreeworld.symbanta.feature.auth.adapter.inbound.security.DatabaseUserDetailsService
import org.jointhefreeworld.symbanta.feature.auth.adapter.outbound.persistence.JpaUserAccountRepository
import org.jointhefreeworld.symbanta.feature.auth.adapter.outbound.persistence.UserAccountJpaRepository
import org.jointhefreeworld.symbanta.feature.auth.adapter.outbound.security.BCryptPasswordHasher
import org.jointhefreeworld.symbanta.feature.auth.port.outbound.PasswordHasherPort
import org.jointhefreeworld.symbanta.feature.auth.port.outbound.UserAccountRepositoryPort
import org.jointhefreeworld.symbanta.feature.console.adapter.outbound.persistence.JpaConsoleLogAdapter
import org.jointhefreeworld.symbanta.feature.console.port.outbound.ConsoleLogQueryPort
import org.jointhefreeworld.symbanta.feature.console.service.ConsoleLogService
import org.jointhefreeworld.symbanta.feature.events.adapter.outbound.geo.HttpHeaderGeoLocationAdapter
import org.jointhefreeworld.symbanta.feature.events.adapter.outbound.persistence.EventJpaRepository
import org.jointhefreeworld.symbanta.feature.events.adapter.outbound.persistence.JpaEventStore
import org.jointhefreeworld.symbanta.feature.events.adapter.outbound.queue.BatchingEventDispatcher
import org.jointhefreeworld.symbanta.feature.events.port.inbound.EventPersistenceUseCase
import org.jointhefreeworld.symbanta.feature.events.port.outbound.EventQueuePort
import org.jointhefreeworld.symbanta.feature.events.port.outbound.EventStorePort
import org.jointhefreeworld.symbanta.feature.events.port.outbound.GeoLocationPort
import org.jointhefreeworld.symbanta.feature.events.service.EventIngestionService
import org.jointhefreeworld.symbanta.feature.events.service.EventPersistenceService
import org.jointhefreeworld.symbanta.feature.eventtypes.adapter.outbound.persistence.EventTypeJpaRepository
import org.jointhefreeworld.symbanta.feature.eventtypes.adapter.outbound.persistence.JpaEventTypeRepository
import org.jointhefreeworld.symbanta.feature.eventtypes.port.outbound.EventTypeRepositoryPort
import org.jointhefreeworld.symbanta.feature.eventtypes.service.EventTypeService
import org.jointhefreeworld.symbanta.feature.properties.adapter.outbound.persistence.JpaPropertyRepository
import org.jointhefreeworld.symbanta.feature.properties.adapter.outbound.persistence.PropertyJpaRepository
import org.jointhefreeworld.symbanta.feature.properties.port.outbound.PropertyRepositoryPort
import org.jointhefreeworld.symbanta.feature.properties.service.PropertyService
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.persistence.JpaAnalyticsQueryAdapter
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.rollup.RollupAnalyticsQueryAdapter
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.rollup.StatsRollupRefresher
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.AnalyticsSql
import org.jointhefreeworld.symbanta.feature.statistics.adapter.outbound.sql.EventAnalyticsQueries
import org.jointhefreeworld.symbanta.feature.statistics.port.outbound.AnalyticsQueryPort
import org.jointhefreeworld.symbanta.feature.statistics.service.CachingStatisticsQueryService
import org.jointhefreeworld.symbanta.feature.statistics.service.StatisticsQueryService
import org.jointhefreeworld.symbanta.shared.adapter.outbound.persistence.SqlDialect
import org.jointhefreeworld.symbanta.shared.adapter.outbound.time.SystemClockAdapter
import org.jointhefreeworld.symbanta.shared.port.outbound.ClockPort
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.PlatformTransactionManager
import javax.sql.DataSource

/**
 * The composition root.
 *
 * Adapters and use cases carry no framework annotations: this class decides which
 * implementation satisfies which port. Choosing SQLite or PostgreSQL is a datasource URL, and the
 * statements that differ follow from it here; swapping the in-process queue for a broker is a
 * change in this file and nowhere else.
 */
@Configuration
class WiringConfig {
    // ----- Driven (outbound) adapters -----

    @Bean
    fun clockPort(): ClockPort = SystemClockAdapter()

    @Bean
    fun geoLocationPort(): GeoLocationPort = HttpHeaderGeoLocationAdapter()

    @Bean
    fun passwordHasherPort(passwordEncoder: PasswordEncoder): PasswordHasherPort = BCryptPasswordHasher(passwordEncoder)

    @Bean
    fun eventStorePort(repository: EventJpaRepository): EventStorePort = JpaEventStore(repository)

    /**
     * The SQL that differs between the two stores, chosen from the connection the datasource hands
     * out, so a deployment only ever writes `spring.datasource.url` and its credentials.
     */
    @Bean
    fun sqlDialect(dataSource: DataSource): SqlDialect = SqlDialect.of(dataSource)

    /**
     * Hibernate's dialect follows the same connection as the SQL, so `spring.datasource.url` is the
     * one thing a deployment chooses and no profile has to repeat the choice.
     */
    @Bean
    fun hibernateDialectCustomizer(dialect: SqlDialect): HibernatePropertiesCustomizer =
        HibernatePropertiesCustomizer { properties -> properties["hibernate.dialect"] = dialect.hibernateDialect }

    @Bean
    fun analyticsSql(dialect: SqlDialect): AnalyticsSql = AnalyticsSql.of(dialect)

    @Bean
    fun eventAnalyticsQueries(
        jdbc: NamedParameterJdbcTemplate,
        sql: AnalyticsSql,
    ): EventAnalyticsQueries = EventAnalyticsQueries(jdbc, sql)

    /**
     * Dashboard reads are answered from the pre-aggregated tables; disabling
     * `application.stats.rollup` switches back to aggregating the event log per request.
     */
    @Bean
    fun analyticsQueryPort(
        properties: PropertyRepositoryPort,
        repository: EventJpaRepository,
        queries: EventAnalyticsQueries,
        jdbc: NamedParameterJdbcTemplate,
        refresher: StatsRollupRefresher,
        config: StatisticsRollupConfig,
        sql: AnalyticsSql,
    ): AnalyticsQueryPort =
        if (config.enabled) {
            RollupAnalyticsQueryAdapter(jdbc, properties, refresher, sql)
        } else {
            JpaAnalyticsQueryAdapter(properties, repository, queries)
        }

    @Bean
    fun statsRollupRefresher(
        jdbc: NamedParameterJdbcTemplate,
        clock: ClockPort,
        transactions: PlatformTransactionManager,
        sql: AnalyticsSql,
    ): StatsRollupRefresher = StatsRollupRefresher(jdbc, clock, transactions, sql)

    @Bean
    fun consoleLogQueryPort(repository: EventJpaRepository): ConsoleLogQueryPort = JpaConsoleLogAdapter(repository)

    @Bean
    fun propertyRepositoryPort(repository: PropertyJpaRepository): PropertyRepositoryPort = JpaPropertyRepository(repository)

    @Bean
    fun eventTypeRepositoryPort(repository: EventTypeJpaRepository): EventTypeRepositoryPort = JpaEventTypeRepository(repository)

    @Bean
    fun userAccountRepositoryPort(repository: UserAccountJpaRepository): UserAccountRepositoryPort = JpaUserAccountRepository(repository)

    // ----- Ingestion pipeline -----

    @Bean
    fun eventPersistenceUseCase(
        properties: PropertyRepositoryPort,
        eventTypes: EventTypeRepositoryPort,
        eventStore: EventStorePort,
    ): EventPersistenceUseCase = EventPersistenceService(properties, eventTypes, eventStore)

    @Bean(destroyMethod = "shutdown")
    fun eventQueuePort(
        persistence: EventPersistenceUseCase,
        meterRegistry: MeterRegistry,
        ingestion: IngestionConfig,
    ): BatchingEventDispatcher =
        BatchingEventDispatcher(
            persistence = persistence,
            meterRegistry = meterRegistry,
            queueCapacity = ingestion.queueCapacity,
            workerCount = ingestion.workerCount,
            maxBatchSize = ingestion.maxBatchSize,
            lingerMillis = ingestion.lingerMillis,
        )

    @Bean
    fun eventIngestionService(
        queue: EventQueuePort,
        clock: ClockPort,
    ): EventIngestionService = EventIngestionService(queue, clock)

    // ----- Application services (other inbound port implementations) -----

    @Bean
    fun statisticsQueryService(
        queries: AnalyticsQueryPort,
        clock: ClockPort,
        cache: StatisticsCacheConfig,
        meterRegistry: MeterRegistry,
    ): CachingStatisticsQueryService =
        CachingStatisticsQueryService(
            delegate = StatisticsQueryService(queries, clock),
            config = cache,
            clock = clock,
            meterRegistry = meterRegistry,
        )

    @Bean
    fun propertyService(properties: PropertyRepositoryPort): PropertyService = PropertyService(properties)

    @Bean
    fun eventTypeService(
        properties: PropertyRepositoryPort,
        eventTypes: EventTypeRepositoryPort,
        clock: ClockPort,
    ): EventTypeService = EventTypeService(properties, eventTypes, clock)

    @Bean
    fun consoleLogService(logs: ConsoleLogQueryPort): ConsoleLogService = ConsoleLogService(logs)

    // ----- Framework SPI adapters -----

    @Bean
    fun userDetailsService(users: UserAccountRepositoryPort): UserDetailsService = DatabaseUserDetailsService(users)
}
