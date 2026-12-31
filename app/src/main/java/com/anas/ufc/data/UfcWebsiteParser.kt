package com.anas.ufc.data

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

object UfcWebsiteParser {
    fun events(
        html: String,
        status: String?,
        order: String?,
        limit: Int,
        now: Instant = Instant.now(),
    ): EventsResponseDto {
        val document = Jsoup.parse(html)
        val rows = document.select("article.c-card-event--result").mapNotNull { article ->
            val link = article.selectFirst(".c-card-event--result__headline a")
                ?: article.selectFirst(".c-card-event--result__date a")
                ?: return@mapNotNull null
            val slug = link.attr("href").substringAfterLast('/').substringBefore('?')
            val title = article.selectFirst(".c-card-event--result__headline")?.text().orEmpty()
            val timestamp = article.selectFirst(".c-card-event--result__date")
                ?.attr("data-main-card-timestamp")
                ?.toLongOrNull()
                ?: return@mapNotNull null
            val startsAt = Instant.ofEpochSecond(timestamp)
            val sectionId = article.parents().firstOrNull {
                it.id() == "events-list-upcoming" || it.id() == "events-list-past"
            }?.id()
            val eventStatus = when (sectionId) {
                "events-list-past" -> "completed"
                "events-list-upcoming" -> "scheduled"
                else -> if (startsAt.isAfter(now)) "scheduled" else "completed"
            }
            EventDto(
                id = slug.hashCode(),
                slug = slug,
                title = title,
                startsAt = startsAt.toString(),
                status = eventStatus,
            )
        }.distinctBy(EventDto::slug)

        if (rows.isEmpty()) throw UfcWebsiteParseException("No UFC event cards found on the events page")
        val filtered = when (status?.lowercase(Locale.ROOT)) {
            "upcoming" -> rows.filter { it.status != "completed" }
            "completed", "past" -> rows.filter { it.status == "completed" }
            else -> rows
        }
        val sorted = when (order?.lowercase(Locale.ROOT)) {
            "asc" -> filtered.sortedBy(EventDto::startsAt)
            "desc" -> filtered.sortedByDescending(EventDto::startsAt)
            else -> filtered
        }
        return EventsResponseDto(data = sorted.take(limit.coerceAtLeast(0)))
    }

    fun event(html: String, slug: String, now: Instant = Instant.now()): EventResponseDto {
        val document = Jsoup.parse(html)
        val startsAt = document.selectFirst(".field--name-fight-card-time-main time")
            ?.attr("datetime")
            ?.let(::parseInstant)
            ?: document.selectFirst(".c-event-fight-card-broadcaster__time[data-timestamp]")
                ?.attr("data-timestamp")
                ?.toLongOrNull()
                ?.let(Instant::ofEpochSecond)
            ?: throw UfcWebsiteParseException("No event start time found on the event page")

        val sections = listOf(
            "div.fight-card" to "main",
            "div#prelims-card" to "prelims",
            "div#early-prelims" to "early_prelims",
        )
        val card = sections.flatMap { (selector, sectionName) ->
            val section = document.selectFirst(selector) ?: return@flatMap emptyList()
            section.select(".c-listing-fight").mapIndexed { index, fight ->
                fight.toDto(sectionName, index, startsAt)
            }
        }
        if (sections.none { (selector, _) -> document.selectFirst(selector) != null }) {
            throw UfcWebsiteParseException("No UFC fight-card sections found on the event page")
        }
        val title = document.title().substringBefore(" | UFC").ifBlank {
            document.selectFirst("h1")?.text().orEmpty()
        }
        val sourceEventId = Regex("""event_fmid"\s*:\s*"?(\d+)"?""")
            .find(html)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
        val eventStatus = when {
            card.any { it.status.equals("live", ignoreCase = true) } -> "live"
            startsAt.isAfter(now) -> "scheduled"
            else -> "completed"
        }
        return EventResponseDto(
            data = EventDetailDto(
                id = sourceEventId ?: 0,
                slug = slug,
                title = title,
                startsAt = startsAt.toString(),
                status = eventStatus,
                card = card,
            ),
        )
    }

    fun fightStats(html: String): FightStatistics {
        val document = Jsoup.parse(html)
        val metrics = document.selectFirst(".c-stat-metric-compare-group")
            ?.select(".c-stat-metric-compare")
            .orEmpty()
            .mapNotNull { metric ->
                val label = metric.selectFirst(".c-stat-metric-compare__label")?.text()
                    ?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                val left = metric.selectFirst("span.red .c-stat-metric-compare__value")?.text()
                    ?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                val right = metric.selectFirst("span.blue .c-stat-metric-compare__value_2")?.text()
                    ?.takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                FightStatMetric(
                    key = metric.classNames().firstOrNull { it !in setOf("c-stat-metric-compare") }.orEmpty(),
                    label = label,
                    leftValue = left,
                    rightValue = right,
                    leftPercent = metric.selectFirst("span.red .c-stat-metric-compare__percent")
                        ?.text()?.trim()?.removeSurrounding("(", ")")?.takeIf(String::isNotBlank),
                    rightPercent = metric.selectFirst("span.blue .c-stat-metric-compare__percent_2")
                        ?.text()?.trim()?.removeSurrounding("(", ")")?.takeIf(String::isNotBlank),
                )
            }
        return FightStatistics(metrics)
    }

    fun fighterHistory(html: String, slug: String): FighterHistory {
        val document = Jsoup.parse(html)
        val fighterName = document.selectFirst(".athlete-title, .hero-profile__name")
            ?.text()
            ?.takeIf(String::isNotBlank)
            ?: throw UfcWebsiteParseException("No fighter profile found on the athlete page")
        val fighterImage = document.selectFirst(".hero-profile__image img")
            ?.absUrl("src")
            ?.takeIf(String::isNotBlank)
        val record = document.selectFirst(".athlete-record")?.text()?.takeIf(String::isNotBlank)
        val fighterId = slug.hashCode()
        val fighter = Fighter(
            id = fighterId,
            name = fighterName,
            record = record,
            imageUrl = fighterImage,
            slug = slug,
        )
        val bouts = document.select("article.c-card-event--athlete-results")
            .mapNotNull { it.toPastBout(slug, fighterName) } +
            document.select("article.c-card-event--athlete-fight")
                .filterNot { card -> card.classNames().any { it.endsWith("--past") } }
                .mapNotNull { it.toUpcomingBout(slug) }
        val nextPage = document.selectFirst(
            "[data-drupal-views-infinite-scroll-pager] a[rel=next], " +
                "[data-drupal-views-infinite-scroll-pager] a[href*='page=']",
        )
            ?.attr("href")
            ?.let { Regex("""[?&]page=(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        return FighterHistory(
            fighter = fighter,
            nickname = document.selectFirst(".hero-profile__nickname")?.text()?.takeIf(String::isNotBlank),
            bouts = bouts.distinctBy(FighterBout::id).sortedByDescending(FighterBout::startsAt),
            nextPage = nextPage,
        )
    }

    private fun Element.toDto(section: String, index: Int, startsAt: Instant): FightDto {
        val red = selectFirst(".c-listing-fight__corner-name--red")
        val blue = selectFirst(".c-listing-fight__corner-name--blue")
        val redOutcome = selectFirst(".c-listing-fight__corner--red .c-listing-fight__outcome")
        val blueOutcome = selectFirst(".c-listing-fight__corner--blue .c-listing-fight__outcome")
        val method = selectFirst(".c-listing-fight__result-text.method")?.text()?.takeIf(String::isNotBlank)
        val round = selectFirst(".c-listing-fight__result-text.round")?.text()?.toIntOrNull()
        val time = selectFirst(".c-listing-fight__result-text.time")?.text()?.takeIf(String::isNotBlank)
        val rawStatus = attr("data-status").trim()
        val normalizedMethod = method?.let(::normalizeMethod)
        val fightStatus = when (rawStatus.lowercase(Locale.ROOT)) {
            "complete", "completed", "final" -> "completed"
            "no contest", "no_contest" -> "no_contest"
            else -> if (method != null) "completed" else rawStatus.ifBlank { "confirmed" }
        }
        val result = method?.let {
            val redWins = isWinner(redOutcome)
            val blueWins = isWinner(blueOutcome)
            FightResultDto(
                winnerFighterId = when {
                    redWins -> red?.fighterId()
                    blueWins -> blue?.fighterId()
                    else -> null
                },
                method = it,
                methodNormalized = normalizedMethod,
                round = round,
                time = time,
            )
        }
        val weightClass = selectFirst(".c-listing-fight__class-text")
            ?.text()
            ?.removeSuffix(" Bout")
            ?.takeIf(String::isNotBlank)
        return FightDto(
            id = attr("data-fmid").toIntOrNull() ?: (section.hashCode() + index),
            ordering = index + 1,
            cardSection = section,
            weightClass = weightClass,
            isMain = section == "main" && index == 0,
            status = fightStatus,
            fighterA = red?.toFighter(
                selectFirst(".c-listing-fight__corner-image--red img")?.absUrl("src"),
            ),
            fighterB = blue?.toFighter(
                selectFirst(".c-listing-fight__corner-image--blue img")?.absUrl("src"),
            ),
            result = result,
            eta = startsAt.toString(),
        )
    }

    private fun Element.toFighter(imageUrl: String?): FighterRefDto {
        val link = selectFirst("a")
        val slug = link?.attr("href")
            ?.substringBefore('?')
            ?.substringAfterLast('/')
            .orEmpty()
        return FighterRefDto(
            id = slug.hashCode(),
            slug = slug,
            name = text().trim(),
            imageUrl = imageUrl?.takeIf(String::isNotBlank),
        )
    }

    private fun Element.toPastBout(fighterSlug: String, fighterName: String): FighterBout? {
        val anchors = select(".c-card-event--athlete-results__headline a[href*='/athlete/']")
        val opponentLink = anchors.firstOrNull { athleteSlug(it.attr("href")) != fighterSlug }
            ?: return null
        val eventLink = selectFirst(".c-card-event--athlete-results__actions a[href*='/event/']")
            ?: return null
        val eventSlug = eventSlug(eventLink.attr("href")) ?: return null
        val date = selectFirst(".c-card-event--athlete-results__date")?.text()?.let(::parseUfcDate)
            ?: return null
        val imageContainers = select(".c-card-event--athlete-results__image")
        val opponentContainer = imageContainers.firstOrNull { image ->
            image.selectFirst("img")?.attr("alt")
                ?.contains(opponentLink.text().trim(), ignoreCase = true) == true
        }
        val opponentName = opponentContainer?.selectFirst("img")?.attr("alt")
            ?.takeIf(String::isNotBlank)
            ?: opponentLink.text().trim()
        val fighterImage = imageContainers.firstOrNull { image ->
            image.selectFirst("img")?.attr("alt")?.contains(fighterName, ignoreCase = true) == true
        }
        val opponentImage = opponentContainer
        val results = select(".c-card-event--athlete-results__result").associate { result ->
            result.selectFirst(".c-card-event--athlete-results__result-label")?.text().orEmpty() to
                result.selectFirst(".c-card-event--athlete-results__result-text")?.text().orEmpty()
        }
        val method = results["Method"]?.takeIf(String::isNotBlank)
        val result = method?.let {
            FightResult(
                method = it,
                methodNormalized = normalizeMethod(it),
                round = results["Round"]?.toIntOrNull(),
                time = results["Time"]?.takeIf(String::isNotBlank),
                isDraw = normalizeMethod(it) == "draw",
            )
        }
        val isWinner = when {
            fighterImage == null -> null
            "win" in fighterImage.classNames() -> true
            "loss" in fighterImage.classNames() -> false
            else -> null
        }
        return FighterBout(
            id = eventFightId(eventLink.attr("href"), eventSlug, opponentName),
            eventName = displayEventName(eventSlug),
            eventSlug = eventSlug,
            startsAt = date.toString(),
            opponent = Fighter(
                id = athleteSlug(opponentLink.attr("href")).hashCode(),
                name = opponentName,
                record = null,
                imageUrl = opponentImage?.selectFirst("img")?.absUrl("src")?.takeIf(String::isNotBlank),
                isWinner = opponentImage?.let { "win" in it.classNames() } ?: false,
                slug = athleteSlug(opponentLink.attr("href")),
            ),
            isWinner = isWinner,
            isFinal = result != null,
            result = result,
        )
    }

    private fun Element.toUpcomingBout(fighterSlug: String): FighterBout? {
        val eventLink = selectFirst("a[href*='/event/']") ?: return null
        val eventSlug = eventSlug(eventLink.attr("href")) ?: return null
        val date = selectFirst(".c-card-event--athlete-fight__date")?.text()?.let(::parseUfcDate)
            ?: return null
        val opponentLink = select("a[href*='/athlete/']")
            .firstOrNull { athleteSlug(it.attr("href")) != fighterSlug }
            ?: return null
        val opponentName = opponentLink.text().trim()
        val opponentImage = select(".c-card-event--athlete-fight__red-image img, .c-card-event--athlete-fight__blue-image img")
            .firstOrNull { it.attr("alt").contains(opponentName, ignoreCase = true) }
            ?.absUrl("src")
            ?.takeIf(String::isNotBlank)
        return FighterBout(
            id = eventFightId(eventLink.attr("href"), eventSlug, opponentName),
            eventName = displayEventName(eventSlug),
            eventSlug = eventSlug,
            startsAt = date.toString(),
            opponent = Fighter(
                id = athleteSlug(opponentLink.attr("href")).hashCode(),
                name = opponentName,
                record = null,
                imageUrl = opponentImage,
                slug = athleteSlug(opponentLink.attr("href")),
            ),
            isWinner = null,
            isFinal = false,
            result = null,
        )
    }

    private fun eventFightId(href: String, eventSlug: String, opponentName: String): Int =
        href.substringAfter('#', "").toIntOrNull()?.takeIf { it > 0 }
            ?: "$eventSlug:$opponentName".hashCode().and(Int.MAX_VALUE).coerceAtLeast(1)

    private fun athleteSlug(href: String): String =
        href.substringBefore('?').substringBefore('#').substringAfterLast('/')

    private fun eventSlug(href: String): String? =
        Regex("""/event/([^/?#]+)""").find(href)?.groupValues?.getOrNull(1)

    private fun displayEventName(slug: String): String = when {
        Regex("""ufc-\d+""").matches(slug) -> slug.replace('-', ' ').uppercase(Locale.ROOT)
        slug.startsWith("ufc-fight-night-") -> "UFC Fight Night"
        else -> slug.replace('-', ' ').replaceFirstChar { it.uppercase(Locale.ROOT) }
    }

    private fun parseUfcDate(value: String): LocalDate? = try {
        LocalDate.parse(value.trim(), DateTimeFormatter.ofPattern("MMM. d, yyyy", Locale.US))
    } catch (_: DateTimeParseException) {
        null
    }

    private fun Element.fighterId(): Int? =
        selectFirst("a")?.attr("href")
            ?.substringBefore('?')
            ?.substringAfterLast('/')
            ?.hashCode()

    private fun isWinner(outcome: Element?): Boolean {
        if (outcome == null) return false
        val value = outcome.text().trim().lowercase(Locale.ROOT)
        return value in setOf("w", "win", "winner") ||
            outcome.classNames().any { it.contains("winner", ignoreCase = true) }
    }

    private fun normalizeMethod(method: String): String {
        val normalized = method.lowercase(Locale.ROOT)
        return when {
            "draw" in normalized -> "draw"
            "no contest" in normalized -> "no_contest"
            "submission" in normalized -> "submission"
            "disqualification" in normalized -> "disqualification"
            "decision" in normalized -> "decision"
            "ko" in normalized || "tko" in normalized -> "ko_tko"
            else -> normalized
        }
    }

    private fun parseInstant(value: String): Instant? = try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        null
    }
}
