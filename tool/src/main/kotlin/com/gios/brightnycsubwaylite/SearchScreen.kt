package com.gios.brightnycsubwaylite

import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.SavedStore
import com.gios.brightnycsubwaylite.data.SavedStore.Hint
import com.gios.brightnycsubwaylite.data.Station
import com.gios.brightnycsubwaylite.hw.WheelBus
import com.gios.brightnycsubwaylite.hw.dispatch
import com.gios.brightnycsubwaylite.ui.FadeIn
import com.gios.brightnycsubwaylite.ui.Note
import com.gios.brightnycsubwaylite.ui.Page
import com.gios.brightnycsubwaylite.ui.PlanWords
import com.gios.brightnycsubwaylite.ui.RouteBadgeRow
import com.gios.brightnycsubwaylite.ui.SubwayScreen
import com.gios.brightnycsubwaylite.ui.Action
import com.gios.brightnycsubwaylite.ui.searchButton
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SearchViewModel(
    saved: SavedStore,
    private val catalog: suspend () -> Catalog,
    from: String? = null,
) : LightViewModel<Unit>() {

    /** The station whose page search was opened from, once the stations are parsed. Null when it was opened anywhere else. */
    private val _origin = MutableStateFlow<Station?>(null)
    val origin: StateFlow<Station?> = _origin

    /** Null until something has been searched for. */
    private val _query = MutableStateFlow<String?>(null)
    val query: StateFlow<String?> = _query

    private val _results = MutableStateFlow<List<Station>>(emptyList())
    val results: StateFlow<List<Station>> = _results

    val favorites: StateFlow<Set<String>> =
        saved.favoriteRoutes.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())


    /** The how-to lines that have done their work. Taken as all of them until read, so none flashes up. */
    val learned: StateFlow<Set<Hint>> =
        saved.learned.stateIn(viewModelScope, SharingStarted.Eagerly, Hint.entries.toSet())

    /** The keyboard opens by itself the first time only; coming back from a station must not reopen it. */
    var keyboardOffered = false

    /** True from the moment a search is submitted, before its results are ready. */
    @Volatile
    var hasSearched = false

    init {
        // Have the catalog parsed by the time the first search is typed.
        viewModelScope.launch(Dispatchers.Default) { catalog() }
        // Coming from a station's page the stations are parsed already, so this is in
        // place before the keyboard opens.
        if (from != null) viewModelScope.launch { _origin.value = catalog().station(from) }
    }

    fun search(text: String) {
        val trimmed = text.trim()
        hasSearched = true
        viewModelScope.launch(Dispatchers.Default) {
            _results.value = catalog().search.search(trimmed)
            _query.value = trimmed
        }
    }
}

/**
 * Search goes straight to the keyboard. The results come back on this screen, and the
 * search button at the bottom starts over.
 *
 * [from] is the station whose page search was opened from, if it was one. It is handed to
 * the station that is picked, which then says which trains run to it from there. One
 * quiet line over what they find says so: nothing else in the tool tells them it can do
 * this. Opened from anywhere else, search says nothing extra.
 */
class SearchScreen(
    sealedActivity: SealedLightActivity,
    private val from: String? = null,
) : LightScreen<Unit, SearchViewModel>(sealedActivity) {

    override val viewModelClass: Class<SearchViewModel> get() = SearchViewModel::class.java

    override fun createViewModel(): SearchViewModel {
        val readAsset = lightContext::readAsset
        return SearchViewModel(Subway.saved(lightContext.dataStore), { Subway.catalog(readAsset) }, from)
    }

    private val wheel = WheelBus()

    /** Started afresh by each search, so new results open at their top and not where the last list was left. */
    private var page = Page()

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyUp(keyCode, event)

    /**
     * Opens Light's keyboard through the SDK: the system keyboard where LightOS has one, the
     * built-in one otherwise. Return searches, as the button does.
     */
    private fun openKeyboard() {
        editText(
            title = "Search stations",
            text = viewModel.query.value.orEmpty(),
            // One line, so Return submits instead of starting a second one.
            singleLine = true,
            submitIcon = LightIcons.SEARCH,
        ) { result ->
            val typed = (result as? LightTextEditResult.Submitted)?.text
            // The SDK can hand the result over while its own keyboard screen is still on top,
            // where a goBack would be taken by that screen's closing. So it is acted on one
            // turn of the main loop later, once that screen is gone.
            CoroutineScope(Dispatchers.Main).launch {
                when {
                    !typed.isNullOrBlank() -> {
                        page = Page()
                        viewModel.search(typed)
                    }
                    // Backing out, or submitting an empty box, with nothing ever searched
                    // leaves no results page to land on, so carry on back to where search
                    // was opened.
                    !viewModel.hasSearched -> goBack()
                }
            }
        }
    }

    @Composable
    override fun Content() {
        val query by viewModel.query.collectAsState()
        val results by viewModel.results.collectAsState()
        val favorites by viewModel.favorites.collectAsState()
        val origin by viewModel.origin.collectAsState()
        val learned by viewModel.learned.collectAsState()

        LaunchedEffect(Unit) {
            if (!viewModel.keyboardOffered) {
                viewModel.keyboardOffered = true
                openKeyboard()
            }
        }

        val searched = query
        SubwayScreen(
            title = if (searched == null) "Search" else "“$searched”",
            wheel = wheel,
            page = page,
            onBack = { goBack() },
            bottom = listOf(searchButton { openKeyboard() }),
            message = when {
                searched == null -> ""
                results.isEmpty() -> "No stations found for “$searched”.\n\nTry part of the name, a cross street or a line."
                else -> null
            },
            actions = if (searched != null && results.isEmpty()) listOf(Action("SEARCH AGAIN") { openKeyboard() }) else emptyList(),
        ) {
            origin?.takeIf { Hint.SEARCH_FROM !in learned }?.let { Note(PlanWords.searching(it), Modifier.padding(bottom = 0.75f.gridUnitsAsDp())) }
            results.forEach { station ->
                key(searched, station.id) {
                    FadeIn {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .lightClickable(onClick = { navigateTo({ StationScreen(it, station.id, from) }) })
                                .padding(bottom = 0.75f.gridUnitsAsDp()),
                        ) {
                            LightText(text = station.name, variant = LightTextVariant.Copy)
                            RouteBadgeRow(
                                routes = station.routes,
                                favorites = favorites,
                                modifier = Modifier.padding(vertical = 0.25f.gridUnitsAsDp()),
                            )
                            Note(station.boroLabel)
                        }
                    }
                }
            }
        }
    }
}
