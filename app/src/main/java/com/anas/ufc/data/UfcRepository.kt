package com.anas.ufc.data

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import java.time.Instant

interface UfcCacheStore {
    val snapshots: Flow<CacheSnapshot>
    suspend fun snapshot(): CacheSnapshot
    suspend fun reserveApiRequestSlot(nowMillis: Long, spacingMillis: Long): Long
    suspend fun storeSuccess(
        events: List<UfcEvent>,
        profiles: Map<String, CachedFighterProfile>,
        selectedEventSlug: String?,
        nowMillis: Long,
        status: RefreshStatus,
    )
    suspend fun storeFightStats(key: String, stats: FightStatistics)
    suspend fun storeFighterHistory(slug: String, history: FighterHistory)
    suspend fun selectEvent(slug: String)
    suspend fun setStatus(status: RefreshStatus)
}

interface UfcRepository {
    val cache: Flow<CacheSnapshot>
    suspend fun snapshot(): CacheSnapshot
    suspend fun refresh(manual: Boolean, requestedEventSlug: String? = null): RefreshOutcome
    suspend fun fightStats(
        eventSlug: String,
        eventId: Int?,
        fightId: Int,
        isFinal: Boolean,
    ): FightStatistics
    suspend fun fighterHistory(slug: String, page: Int? = null): FighterHistory
    suspend fun selectEvent(slug: String)
    suspend fun setRefreshStatus(status: RefreshStatus)
}

class UfcRepositoryImpl(
    private val api: UfcApi,
    private val cacheStore: UfcCacheStore,
    private val now: () -> Instant = Instant::now,
) : UfcRepository {
    override val cache: Flow<CacheSnapshot> = cacheStore.snapshots

    override suspend fun snapshot(): CacheSnapshot = cacheStore.snapshot()

    override suspend fun setRefreshStatus(status: RefreshStatus) {
        cacheStore.setStatus(status)
    }

    override suspend fun selectEvent(slug: String) {
        cacheStore.selectEvent(slug)
    }

    override suspend fun refresh(manual: Boolean, requestedEventSlug: String?): RefreshOutcome {
        val startedAt = now()
        val initial = cacheStore.snapshot()
        if (manual && isWithinManualCooldown(initial.lastSuccessfulFetchMillis, startedAt.toEpochMilli())) {
            cacheStore.setStatus(RefreshStatus.ALREADY_UP_TO_DATE)
            return RefreshOutcome(skippedForCooldown = true)
        }
        val eventRows: List<EventDto>
        val current = cacheStore.snapshot()
        val detail = if (requestedEventSlug != null) {
            eventRows = current.events.map { it.toEventDto() }
            callWithRateLimit { api.event(requestedEventSlug).data }
        } else {
            val upcomingEvents = callWithRateLimit { api.events(status = "upcoming", order = "asc").data }
            eventRows = if (upcomingEvents.isNotEmpty()) upcomingEvents
            else callWithRateLimit { api.events(status = "completed", order = "desc", limit = 1).data }
            val selected = selectDefaultEvent(eventRows, startedAt.toEpochMilli())
            if (selected == null) {
                cacheStore.storeSuccess(
                    events = emptyList(),
                    profiles = emptyMap(),
                    selectedEventSlug = null,
                    nowMillis = now().toEpochMilli(),
                    status = RefreshStatus.IDLE,
                )
                return RefreshOutcome()
            }
            callWithRateLimit { api.event(selected.slug).data }
        }

        val domainEvent = detail.toDomain(current.fighterProfiles)
        val summaries = eventRows.map(EventDto::toSummary).toMutableList()
        val detailedIndex = summaries.indexOfFirst { it.slug == domainEvent.slug }
        if (detailedIndex >= 0) summaries[detailedIndex] = domainEvent
        else summaries.add(0, domainEvent)
        cacheStore.storeSuccess(
            events = summaries,
            profiles = current.fighterProfiles,
            selectedEventSlug = domainEvent.slug,
            nowMillis = now().toEpochMilli(),
            status = RefreshStatus.IDLE,
        )
        return RefreshOutcome()
    }

    override suspend fun fightStats(
        eventSlug: String,
        eventId: Int?,
        fightId: Int,
        isFinal: Boolean,
    ): FightStatistics {
        val key = "$eventSlug#$fightId"
        cacheStore.snapshot().fightStats[key]?.let { return it }
        val resolvedEventId = eventId?.takeIf { it > 0 }
            ?: callWithRateLimit { api.event(eventSlug).data.id }
        if (resolvedEventId <= 0) throw UfcWebsiteParseException("Could not identify the UFC event for fight stats")
        val stats = callWithRateLimit {
            api.fightStats(resolvedEventId, fightId, if (isFinal) "post" else "pre")
        }
        if (stats.metrics.isNotEmpty()) cacheStore.storeFightStats(key, stats)
        return stats
    }

    override suspend fun fighterHistory(slug: String, page: Int?): FighterHistory {
        val current = cacheStore.snapshot().fighterHistories[slug]
        if (page == null && current != null) return current
        val fetched = callWithRateLimit { api.fighterHistory(slug, page ?: 0) }
        val merged = fetched.copy(
            bouts = (current?.bouts.orEmpty() + fetched.bouts).distinctBy(FighterBout::id),
        )
        cacheStore.storeFighterHistory(slug, merged)
        return merged
    }

    private suspend fun <T> callWithRateLimit(call: suspend () -> T): T {
        val instant = now()
        val waitMillis = cacheStore.reserveApiRequestSlot(
            instant.toEpochMilli(),
            RefreshConfig.apiRequestSpacing.toMillis(),
        )
        if (waitMillis > 0) delay(waitMillis)
        return call()
    }

    private fun UfcEvent.toEventDto() = EventDto(id, slug, name, startsAt, status)
}

object UfcRepositoryProvider {
    @Volatile
    private var instance: UfcRepository? = null

    fun get(context: Context): UfcRepository = instance ?: synchronized(this) {
        instance ?: run {
            val applicationContext = context.applicationContext
            UfcRepositoryImpl(
                api = UfcApiFactory.create(),
                cacheStore = CacheStore(applicationContext),
            ).also { instance = it }
        }
    }
}
