package com.anas.ufc.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

interface UfcApi {
    suspend fun events(
        organization: String = "ufc",
        status: String? = null,
        order: String? = null,
        limit: Int = 100,
    ): EventsResponseDto

    suspend fun event(
        idOrSlug: String,
        include: String = "eta",
    ): EventResponseDto

    suspend fun fightStats(eventId: Int, fightId: Int, state: String): FightStatistics
    suspend fun fighterHistory(slug: String, page: Int): FighterHistory
}

class UfcWebsiteParseException(message: String) : IllegalStateException(message)
class UfcWebsiteHttpException(val statusCode: Int) :
    java.io.IOException("UFC website returned HTTP $statusCode")

object UfcApiFactory {
    fun create(): UfcApi {
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        return UfcWebsiteApi(client)
    }
}

private class UfcWebsiteApi(private val client: OkHttpClient) : UfcApi {
    override suspend fun events(
        organization: String,
        status: String?,
        order: String?,
        limit: Int,
    ): EventsResponseDto = withContext(Dispatchers.IO) {
        val html = fetch("https://www.ufc.com/events")
        UfcWebsiteParser.events(html, status, order, limit)
    }

    override suspend fun event(idOrSlug: String, include: String): EventResponseDto =
        withContext(Dispatchers.IO) {
            require(idOrSlug.matches(Regex("[a-z0-9-]+"))) { "Invalid UFC event slug" }
            val html = fetch("https://www.ufc.com/event/$idOrSlug")
            UfcWebsiteParser.event(html, idOrSlug)
        }

    override suspend fun fightStats(eventId: Int, fightId: Int, state: String): FightStatistics =
        withContext(Dispatchers.IO) {
            require(eventId > 0 && fightId > 0) { "Invalid UFC fight identifiers" }
            require(state in setOf("pre", "live", "post")) { "Invalid UFC fight state" }
            val html = fetch("https://www.ufc.com/matchup/$eventId/$fightId/$state")
            UfcWebsiteParser.fightStats(html)
        }

    override suspend fun fighterHistory(slug: String, page: Int): FighterHistory =
        withContext(Dispatchers.IO) {
            require(slug.matches(Regex("[a-z0-9-]+"))) { "Invalid UFC fighter slug" }
            require(page >= 0) { "Invalid UFC fighter history page" }
            val url = buildString {
                append("https://www.ufc.com/athlete/")
                append(slug)
                if (page > 0) append("?page=").append(page)
            }
            UfcWebsiteParser.fighterHistory(fetch(url), slug)
        }

    private fun fetch(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "UfcCardAndroid/1.0 (official public event-page reader)")
            .header("Accept", "text/html")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw UfcWebsiteHttpException(response.code)
            }
            response.body?.string() ?: throw java.io.IOException("UFC website returned an empty page")
        }
    }
}
