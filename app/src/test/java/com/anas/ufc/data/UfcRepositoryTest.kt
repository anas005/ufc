package com.anas.ufc.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant

class UfcRepositoryTest {
    private val now = Instant.parse("2026-11-15T12:00:00Z")

    @Test
    fun refreshLoadsSelectedEventCardFromWebsiteApi() = runBlocking {
        val cache = FakeCache(CacheSnapshot())
        var eventCalls = 0
        val api = fakeApi(
            onEvents = {
                EventsResponseDto(
                    listOf(EventDto(1, "next-event", "Next event", "2026-11-16T12:00:00Z", "scheduled")),
                )
            },
            onEvent = {
                eventCalls++
                EventResponseDto(
                    EventDetailDto(
                        id = 1,
                        slug = "next-event",
                        title = "Next event",
                        startsAt = "2026-11-16T12:00:00Z",
                        status = "scheduled",
                        card = listOf(
                            FightDto(
                                id = 10,
                                ordering = 1,
                                cardSection = "main",
                                fighterA = FighterRefDto(11, "fighter-one", "Fighter One", "https://ufc.com/one.jpg"),
                                fighterB = FighterRefDto(12, "fighter-two", "Fighter Two", "https://ufc.com/two.jpg"),
                            ),
                        ),
                    ),
                )
            },
        )

        repository(api, cache).refresh(manual = false)

        assertEquals(1, eventCalls)
        assertEquals("next-event", cache.current.selectedEventSlug)
        assertEquals("Fighter One", cache.current.events.single().card.getValue(CardSection.MAIN).single().left?.name)
        assertEquals(
            "https://ufc.com/one.jpg",
            cache.current.events.single().card.getValue(CardSection.MAIN).single().left?.imageUrl,
        )
        assertEquals(RefreshStatus.IDLE, cache.current.refreshStatus)
    }

    @Test
    fun failedNetworkFetchLeavesCachedEventsAndSuccessTimeUntouched() = runBlocking {
        val cachedEvent = cachedEvent()
        val cache = FakeCache(
            CacheSnapshot(
                events = listOf(cachedEvent),
                selectedEventSlug = cachedEvent.slug,
                lastSuccessfulFetchMillis = 1234L,
            ),
        )
        val api = fakeApi(onEvents = { throw IOException() })

        try {
            repository(api, cache).refresh(manual = false)
            throw AssertionError()
        } catch (_: IOException) {
            assertEquals(listOf(cachedEvent), cache.current.events)
            assertEquals(cachedEvent.slug, cache.current.selectedEventSlug)
            assertEquals(1234L, cache.current.lastSuccessfulFetchMillis)
        }
    }

    @Test
    fun cooldownSkipsManualRequest() = runBlocking {
        val cachedEvent = cachedEvent()
        val cache = FakeCache(
            CacheSnapshot(
                events = listOf(cachedEvent),
                selectedEventSlug = cachedEvent.slug,
                lastSuccessfulFetchMillis = now.toEpochMilli() - 10_000L,
            ),
        )
        var apiCalls = 0
        val api = fakeApi(onEvents = {
            apiCalls++
            EventsResponseDto(listOf(EventDto(1, "x", "X", "2026-11-16T12:00:00Z", "scheduled")))
        })

        val result = repository(api, cache).refresh(manual = true)

        assertTrue(result.skippedForCooldown)
        assertEquals(0, apiCalls)
        assertEquals(RefreshStatus.ALREADY_UP_TO_DATE, cache.current.refreshStatus)
    }

    @Test
    fun fightStatsAreFetchedOnceAndCached() = runBlocking {
        val cache = FakeCache(CacheSnapshot())
        var statsCalls = 0
        val expected = FightStatistics(listOf(FightStatMetric("knockdowns", "Knockdowns", "1", "0")))
        val api = fakeApi(onStats = { _, _, _ ->
            statsCalls++
            expected
        })
        val repository = repository(api, cache)

        assertEquals(expected, repository.fightStats("event", 500, 700, isFinal = true))
        assertEquals(expected, repository.fightStats("event", 500, 700, isFinal = true))

        assertEquals(1, statsCalls)
        assertEquals(expected, cache.current.fightStats["event#700"])
    }

    @Test
    fun fighterHistoryPagesMergeAndReuseCache() = runBlocking {
        val cache = FakeCache(CacheSnapshot())
        var pagesFetched = 0
        val api = fakeApi(onHistory = { slug, page ->
            pagesFetched++
            FighterHistory(
                fighter = Fighter(1, "Fighter", null, null, slug = slug),
                nickname = "Test",
                bouts = listOf(
                    FighterBout(page + 1, "UFC $page", "ufc-$page", "202$page-01-01T00:00:00Z", null, null, true, null),
                ),
                nextPage = if (page == 0) 1 else null,
            )
        })
        val repository = repository(api, cache)

        repository.fighterHistory("fighter")
        val secondPage = repository.fighterHistory("fighter", page = 1)
        val cached = repository.fighterHistory("fighter")

        assertEquals(2, secondPage.bouts.size)
        assertEquals(secondPage, cached)
        assertEquals(2, pagesFetched)
        assertEquals(null, cached.nextPage)
    }

    private fun repository(api: UfcApi, cache: FakeCache) =
        UfcRepositoryImpl(api, cache, now = { now })

    private fun cachedEvent() = UfcEvent(
        id = 1,
        slug = "cached-event",
        name = "Cached event",
        startsAt = "2026-11-15T10:00:00Z",
        status = "live",
        card = emptyMap(),
    )

    private fun fakeApi(
        onEvents: suspend () -> EventsResponseDto = { EventsResponseDto() },
        onEvent: suspend (String) -> EventResponseDto = { throw AssertionError() },
        onStats: suspend (Int, Int, String) -> FightStatistics = { _, _, _ -> throw AssertionError() },
        onHistory: suspend (String, Int) -> FighterHistory = { _, _ -> throw AssertionError() },
    ): UfcApi =
        object : UfcApi {
            override suspend fun events(
                organization: String,
                status: String?,
                order: String?,
                limit: Int,
            ): EventsResponseDto = onEvents()

            override suspend fun event(idOrSlug: String, include: String): EventResponseDto = onEvent(idOrSlug)

            override suspend fun fighterHistory(slug: String, page: Int): FighterHistory =
                onHistory(slug, page)

            override suspend fun fightStats(eventId: Int, fightId: Int, state: String): FightStatistics =
                onStats(eventId, fightId, state)
        }

    private class FakeCache(initial: CacheSnapshot) : UfcCacheStore {
        var current = initial
            private set
        override val snapshots: Flow<CacheSnapshot> get() = flowOf(current)

        override suspend fun snapshot(): CacheSnapshot = current

        override suspend fun reserveApiRequestSlot(nowMillis: Long, spacingMillis: Long): Long = 0

        override suspend fun storeSuccess(
            events: List<UfcEvent>,
            profiles: Map<String, CachedFighterProfile>,
            selectedEventSlug: String?,
            nowMillis: Long,
            status: RefreshStatus,
        ) {
            current = current.copy(
                events = events,
                fighterProfiles = current.fighterProfiles + profiles,
                selectedEventSlug = selectedEventSlug,
                lastSuccessfulFetchMillis = nowMillis,
                refreshStatus = status,
            )
        }

        override suspend fun storeFightStats(key: String, stats: FightStatistics) {
            current = current.copy(fightStats = current.fightStats + (key to stats))
        }

        override suspend fun storeFighterHistory(slug: String, history: FighterHistory) {
            current = current.copy(fighterHistories = current.fighterHistories + (slug to history))
        }

        override suspend fun selectEvent(slug: String) {
            current = current.copy(selectedEventSlug = slug)
        }

        override suspend fun setStatus(status: RefreshStatus) {
            current = current.withFailureStatus(status)
        }
    }
}
