package com.anas.ufc.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.anas.ufc.data.CacheSnapshot
import com.anas.ufc.data.CardSection
import com.anas.ufc.R
import com.anas.ufc.data.Fight
import com.anas.ufc.data.Fighter
import com.anas.ufc.data.FighterBout
import com.anas.ufc.data.RefreshStatus
import com.anas.ufc.data.UfcRepository
import com.anas.ufc.data.UfcRepositoryProvider
import com.anas.ufc.data.UfcEvent
import com.anas.ufc.data.UfcWebsiteParseException
import com.anas.ufc.widget.UfcRefreshWorker
import com.anas.ufc.widget.UfcWidget
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

data class FightSelection(
    val eventSlug: String,
    val eventId: Int?,
    val eventName: String,
    val fight: Fight,
) {
    val cacheKey: String get() = "$eventSlug#${fight.id}"
}

data class UfcUiState(
    val snapshot: CacheSnapshot = CacheSnapshot(),
    val selectedSection: CardSection = CardSection.MAIN,
    val selectedEventSlug: String? = null,
    val isLoading: Boolean = true,
    val showCredits: Boolean = false,
    val selectedFight: FightSelection? = null,
    val isLoadingFightStats: Boolean = false,
    val fightStatsErrorRes: Int? = null,
    val selectedFighterSlug: String? = null,
    val selectedFighterYear: Int? = null,
    val isLoadingFighterHistory: Boolean = false,
    val isLoadingMoreFighterHistory: Boolean = false,
    val fighterHistoryErrorRes: Int? = null,
)

class UfcViewModel(
    application: Application,
    private val repository: UfcRepository = UfcRepositoryProvider.get(application),
) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(UfcUiState())
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.cache.collect { cache ->
                mutableState.update { current ->
                    val selected = current.selectedEventSlug
                        ?.takeIf { slug -> cache.events.any { it.slug == slug } }
                        ?: cache.selectedEventSlug?.takeIf { slug -> cache.events.any { it.slug == slug } }
                        ?: cache.events.firstOrNull()?.slug
                    current.copy(snapshot = cache, selectedEventSlug = selected, isLoading = false)
                }
            }
        }
    }

    fun selectEvent(slug: String) {
        mutableState.update { it.copy(selectedEventSlug = slug) }
        viewModelScope.launch {
            repository.selectEvent(slug)
            UfcWidget().updateAll(getApplication())
            val selected = repository.snapshot().events.firstOrNull { it.slug == slug }
            if (selected == null || selected.card.values.all { it.isEmpty() }) {
                repository.setRefreshStatus(RefreshStatus.REFRESHING)
                UfcWidget().updateAll(getApplication())
                UfcRefreshWorker.enqueueEvent(getApplication(), slug)
            }
        }
    }

    fun selectSection(section: CardSection) {
        mutableState.update { it.copy(selectedSection = section) }
    }

    fun openFight(event: UfcEvent, fight: Fight) {
        openFight(FightSelection(event.slug, event.sourceEventId, event.name, fight))
    }

    fun openFighter(fighter: Fighter) {
        val slug = fighter.slug?.takeIf(String::isNotBlank)
            ?: fighter.name.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
        mutableState.update {
            it.copy(
                selectedFight = null,
                selectedFighterSlug = slug,
                selectedFighterYear = null,
                isLoadingFighterHistory = true,
                isLoadingMoreFighterHistory = false,
                fighterHistoryErrorRes = null,
            )
        }
        viewModelScope.launch {
            loadFighterHistory(slug, page = null)
        }
    }

    fun openFighterBout(fighter: Fighter, bout: FighterBout) {
        val current = fighter.copy(isWinner = bout.isWinner == true)
        val opponent = bout.opponent?.copy(isWinner = bout.isWinner == false)
        val fight = Fight(
            id = bout.id,
            startsAt = bout.startsAt,
            weightClass = null,
            isMainEvent = false,
            isCoMain = false,
            left = current,
            right = opponent,
            isFinal = bout.isFinal,
            result = bout.result,
        )
        openFight(FightSelection(bout.eventSlug, null, bout.eventName, fight))
    }

    fun retryFightStats() {
        mutableState.value.selectedFight?.let(::openFight)
    }

    fun retryFighterHistory() {
        val current = mutableState.value
        val slug = current.selectedFighterSlug ?: return
        val page = current.snapshot.fighterHistories[slug]?.nextPage
        mutableState.update {
            it.copy(
                isLoadingFighterHistory = page == null,
                isLoadingMoreFighterHistory = page != null,
                fighterHistoryErrorRes = null,
            )
        }
        viewModelScope.launch { loadFighterHistory(slug, page) }
    }

    fun selectFighterYear(year: Int) {
        mutableState.update { it.copy(selectedFighterYear = year) }
    }

    fun loadMoreFighterHistory() {
        val slug = mutableState.value.selectedFighterSlug ?: return
        val page = mutableState.value.snapshot.fighterHistories[slug]?.nextPage ?: return
        mutableState.update { it.copy(isLoadingMoreFighterHistory = true, fighterHistoryErrorRes = null) }
        viewModelScope.launch {
            loadFighterHistory(slug, page)
        }
    }

    fun closeDetails() {
        mutableState.update {
            it.copy(
                showCredits = false,
                selectedFight = null,
                isLoadingFightStats = false,
                fightStatsErrorRes = null,
                selectedFighterSlug = null,
                selectedFighterYear = null,
                isLoadingFighterHistory = false,
                isLoadingMoreFighterHistory = false,
                fighterHistoryErrorRes = null,
            )
        }
    }

    fun refresh() {
        viewModelScope.launch {
            repository.setRefreshStatus(RefreshStatus.REFRESHING)
            UfcRefreshWorker.enqueueManual(getApplication())
        }
    }

    fun openCredits() {
        mutableState.update { it.copy(showCredits = true, selectedFighterSlug = null) }
    }

    fun closeCredits() {
        mutableState.update { it.copy(showCredits = false) }
    }

    private fun openFight(selection: FightSelection) {
        mutableState.update {
            it.copy(
                selectedFight = selection,
                selectedFighterSlug = null,
                isLoadingFightStats = true,
                fightStatsErrorRes = null,
            )
        }
        viewModelScope.launch {
            try {
                repository.fightStats(
                    selection.eventSlug,
                    selection.eventId,
                    selection.fight.id,
                    selection.fight.isFinal,
                )
                mutableState.update { it.copy(isLoadingFightStats = false) }
            } catch (_: IOException) {
                mutableState.update { it.copy(isLoadingFightStats = false, fightStatsErrorRes = R.string.error_generic) }
            } catch (_: UfcWebsiteParseException) {
                mutableState.update { it.copy(isLoadingFightStats = false, fightStatsErrorRes = R.string.fight_stats_unavailable) }
            }
        }
    }

    private suspend fun loadFighterHistory(slug: String, page: Int?) {
        try {
            repository.fighterHistory(slug, page)
            mutableState.update {
                it.copy(
                    isLoadingFighterHistory = false,
                    isLoadingMoreFighterHistory = false,
                    fighterHistoryErrorRes = null,
                )
            }
        } catch (_: IOException) {
            mutableState.update {
                it.copy(
                    isLoadingFighterHistory = false,
                    isLoadingMoreFighterHistory = false,
                    fighterHistoryErrorRes = R.string.fighter_history_error,
                )
            }
        } catch (_: UfcWebsiteParseException) {
            mutableState.update {
                it.copy(
                    isLoadingFighterHistory = false,
                    isLoadingMoreFighterHistory = false,
                    fighterHistoryErrorRes = R.string.fighter_history_error,
                )
            }
        }
    }
}

class UfcViewModelFactory(private val application: Application) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(UfcViewModel::class.java))
        return modelClass.cast(UfcViewModel(application))
    }
}
