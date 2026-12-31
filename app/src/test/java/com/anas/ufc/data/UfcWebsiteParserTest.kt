package com.anas.ufc.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class UfcWebsiteParserTest {
    @Test
    fun parsesUpcomingAndPastEventsAndSortsUpcoming() {
        val html = """
            <details id="events-list-upcoming">
              <article class="c-card-event--result">
                <h3 class="c-card-event--result__headline"><a href="/event/later">Later Event</a></h3>
                <div class="c-card-event--result__date" data-main-card-timestamp="1790000000"></div>
              </article>
              <article class="c-card-event--result">
                <h3 class="c-card-event--result__headline"><a href="/event/next">Next Event</a></h3>
                <div class="c-card-event--result__date" data-main-card-timestamp="1780000000"></div>
              </article>
            </details>
            <details id="events-list-past">
              <article class="c-card-event--result">
                <h3 class="c-card-event--result__headline"><a href="/event/past">Past Event</a></h3>
                <div class="c-card-event--result__date" data-main-card-timestamp="1770000000"></div>
              </article>
            </details>
        """.trimIndent()

        val upcoming = UfcWebsiteParser.events(
            html = html,
            status = "upcoming",
            order = "asc",
            limit = 10,
            now = Instant.parse("2026-01-01T00:00:00Z"),
        ).data
        val past = UfcWebsiteParser.events(
            html = html,
            status = "completed",
            order = "desc",
            limit = 10,
            now = Instant.parse("2026-01-01T00:00:00Z"),
        ).data

        assertEquals(listOf("next", "later"), upcoming.map(EventDto::slug))
        assertTrue(upcoming.all { it.status == "scheduled" })
        assertEquals(listOf("past"), past.map(EventDto::slug))
        assertEquals("completed", past.single().status)
    }

    @Test
    fun parsesFightSectionsFightersImagesAndResult() {
        val html = """
            <html>
              <head>
                <title>UFC Fight Night: Sample vs Example | UFC City</title>
                <link rel="canonical" href="https://www.ufc.com/event/sample-event">
                <script>window.drupalSettings={"eventLiveStats":{"event_fmid":"505"}};</script>
              </head>
              <body>
                <div class="field--name-fight-card-time-main">
                  <time datetime="2027-01-16T20:00:00Z">Sat, Jan 16</time>
                </div>
                <div class="fight-card">
                  <div class="c-listing-fight" data-fmid="91" data-status="completed">
                    <div class="c-listing-fight__corner--red">
                      <div class="c-listing-fight__corner-image--red">
                        <img src="https://ufc.com/red.jpg">
                        <div class="c-listing-fight__outcome">W</div>
                      </div>
                    </div>
                    <div class="c-listing-fight__corner-name c-listing-fight__corner-name--red">
                      <a href="https://www.ufc.com/athlete/red-fighter">Red Fighter</a>
                    </div>
                    <div class="c-listing-fight__class-text">Lightweight Bout</div>
                    <div class="c-listing-fight__corner-name c-listing-fight__corner-name--blue">
                      <a href="https://www.ufc.com/athlete/blue-fighter">Blue Fighter</a>
                    </div>
                    <div class="c-listing-fight__corner--blue">
                      <div class="c-listing-fight__corner-image--blue">
                        <img src="https://ufc.com/blue.jpg">
                        <div class="c-listing-fight__outcome"></div>
                      </div>
                    </div>
                    <div class="c-listing-fight__result-text round">3</div>
                    <div class="c-listing-fight__result-text time">2:14</div>
                    <div class="c-listing-fight__result-text method">Submission</div>
                  </div>
                </div>
                <div id="prelims-card" class="fight-card-prelims"></div>
                <div id="early-prelims" class="fight-card-prelims-early"></div>
              </body>
            </html>
        """.trimIndent()

        val event = UfcWebsiteParser.event(
            html,
            "sample-event",
            now = Instant.parse("2026-12-01T00:00:00Z"),
        ).data
        val fight = event.card.single()

        assertEquals("sample-event", event.slug)
        assertEquals(505, event.id)
        assertEquals("UFC Fight Night: Sample vs Example", event.title)
        assertEquals("main", fight.cardSection)
        assertEquals("Lightweight", fight.weightClass)
        assertEquals("Red Fighter", fight.fighterA?.name)
        assertEquals("https://ufc.com/red.jpg", fight.fighterA?.imageUrl)
        assertEquals(fight.fighterA?.id, fight.result?.winnerFighterId)
        assertEquals("submission", fight.result?.methodNormalized)
        assertEquals("2:14", fight.result?.time)
    }

    @Test
    fun parsesFightStatisticsFromMatchupPage() {
        val html = """
            <div class="c-stat-metric-compare-group">
              <div class="c-stat-metric-compare total_strikes">
                <span class="red">
                  <span class="c-stat-metric-compare__value">111</span>
                  <span class="c-stat-metric-compare__percent">(62.7%)</span>
                </span>
                <span class="c-stat-metric-compare__label">Total Strikes</span>
                <span class="blue">
                  <span class="c-stat-metric-compare__value_2">119</span>
                  <span class="c-stat-metric-compare__percent_2">(52.2%)</span>
                </span>
              </div>
            </div>
        """.trimIndent()

        val stats = UfcWebsiteParser.fightStats(html)

        assertEquals(1, stats.metrics.size)
        assertEquals("Total Strikes", stats.metrics.single().label)
        assertEquals("111", stats.metrics.single().leftValue)
        assertEquals("119", stats.metrics.single().rightValue)
        assertEquals("62.7%", stats.metrics.single().leftPercent)
    }

    @Test
    fun parsesYearlyFighterHistoryAndPagination() {
        val html = """
            <html>
              <body>
                <div class="hero-profile__name">Alex Pereira</div>
                <div class="hero-profile__nickname">Poatan</div>
                <div data-drupal-views-infinite-scroll-pager>
                  <a rel="next" href="?page=2">Load more</a>
                </div>
                <article class="c-card-event--athlete-results">
                  <div class="c-card-event--athlete-results__image c-card-event--athlete-results__red-image win">
                    <img alt="Alex Pereira" src="https://ufc.com/alex.jpg">
                  </div>
                  <div class="c-card-event--athlete-results__image c-card-event--athlete-results__blue-image loss">
                    <img alt="Magomed Ankalaev" src="https://ufc.com/ankalaev.jpg">
                  </div>
                  <div class="c-card-event--athlete-results__headline">
                    <a href="/athlete/alex-pereira">Pereira</a>
                    <a href="/athlete/magomed-ankalaev">Ankalaev</a>
                  </div>
                  <div class="c-card-event--athlete-results__date">Mar. 8, 2025</div>
                  <div class="c-card-event--athlete-results__result">
                    <div class="c-card-event--athlete-results__result-label">Round</div>
                    <div class="c-card-event--athlete-results__result-text">5</div>
                  </div>
                  <div class="c-card-event--athlete-results__result">
                    <div class="c-card-event--athlete-results__result-label">Time</div>
                    <div class="c-card-event--athlete-results__result-text">5:00</div>
                  </div>
                  <div class="c-card-event--athlete-results__result">
                    <div class="c-card-event--athlete-results__result-label">Method</div>
                    <div class="c-card-event--athlete-results__result-text">Decision - Unanimous</div>
                  </div>
                  <div class="c-card-event--athlete-results__actions">
                    <a href="https://www.ufc.com/event/ufc-313#11896">Fight Card</a>
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        val history = UfcWebsiteParser.fighterHistory(html, "alex-pereira")

        assertEquals("Alex Pereira", history.fighter.name)
        assertEquals("Poatan", history.nickname)
        assertEquals(2, history.nextPage)
        assertEquals("UFC 313", history.bouts.single().eventName)
        assertEquals("2025-03-08", history.bouts.single().startsAt)
        assertTrue(history.bouts.single().isWinner == true)
        assertEquals("Magomed Ankalaev", history.bouts.single().opponent?.name)
        assertEquals("decision", history.bouts.single().result?.methodNormalized)
    }

    @Test
    fun parsesUpcomingFighterBoutForItsYearTab() {
        val html = """
            <html>
              <body>
                <div class="athlete-title">Alex Pereira</div>
                <article class="c-card-event--athlete-fight">
                  <div class="c-card-event--athlete-fight__headline">
                    <a href="/athlete/alex-pereira">Alex Pereira</a>
                    <a href="/athlete/sergei-pavlovich">Sergei Pavlovich</a>
                  </div>
                  <div class="c-card-event--athlete-fight__date">Jan. 16, 2027</div>
                  <div class="c-card-event--athlete-fight__blue-image">
                    <img alt="Sergei Pavlovich" src="https://ufc.com/pavlovich.jpg">
                  </div>
                  <a href="https://www.ufc.com/event/ufc-340#14001">Fight Card</a>
                </article>
              </body>
            </html>
        """.trimIndent()

        val history = UfcWebsiteParser.fighterHistory(html, "alex-pereira")
        val bout = history.bouts.single()

        assertEquals("2027-01-16", bout.startsAt)
        assertEquals("UFC 340", bout.eventName)
        assertEquals(14001, bout.id)
        assertFalse(bout.isFinal)
        assertEquals("Sergei Pavlovich", bout.opponent?.name)
    }
}
