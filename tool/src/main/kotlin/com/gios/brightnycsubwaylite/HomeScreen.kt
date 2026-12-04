package com.gios.brightnycsubwaylite

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.gios.brightnycsubwaylite.data.SavedStore
import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.City
import com.gios.brightnycsubwaylite.data.Ride
import com.gios.brightnycsubwaylite.hw.WheelBus
import com.gios.brightnycsubwaylite.hw.dispatch
import com.gios.brightnycsubwaylite.ui.Page
import com.gios.brightnycsubwaylite.ui.StationBoard
import com.gios.brightnycsubwaylite.ui.SubwayScreen
import com.gios.brightnycsubwaylite.ui.BoardTrouble
import com.gios.brightnycsubwaylite.ui.Trouble
import com.gios.brightnycsubwaylite.ui.refreshButton
import com.gios.brightnycsubwaylite.ui.searchButton
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(
    private val saved: SavedStore,
    private val catalog: suspend () -> Catalog,
) : LightViewModel<Unit>() {

    /**
     * The boards of the city Home is showing. A change of city starts Home over: the old
     * boards are let go of and new ones are made for the new city, and nothing is carried
     * across. Until the city is known these are for New York and follow nothing.
     */
    private val _live = MutableStateFlow(LiveBoards(viewModelScope, catalog))
    val liveBoards: StateFlow<LiveBoards> = _live
    val live: LiveBoards get() = _live.value

    /** False until the saved list has been read once, so the blank state never flashes first. */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    val favorites: StateFlow<Set<String>> =
        saved.favoriteRoutes.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /**
     * What Home is to do first. It draws nothing until this is known: whether the tool was
     * closed in the middle of a ride, and which city it is for.
     */
    sealed interface Opening {
        data object Checking : Opening

        data object Home : Opening

        /** A ride was left in progress. Its screen goes on top of Home, and asks after its train before it shows a ride that looks over. */
        data class Resume(val ride: Ride) : Opening

        /** Nothing is saved, so no city is known. Home asks for one, and is nothing until it has one. */
        data object ChooseCity : Opening
    }

    private val _opening = MutableStateFlow<Opening>(Opening.Checking)
    val opening: StateFlow<Opening> = _opening

    /** True once the list of cities has been put up for a rider who has to pick one. Coming back from it with none picked leaves the tool. */
    var askedForCity = false

    /** Whether Home is the screen showing, so a new city's boards start at once when it is. */
    @Volatile
    private var showing = false

    private var following: Job? = null

    /** Called once the ride's screen has been opened, so coming back to Home does not open it again. */
    fun resumed() {
        _opening.value = Opening.Home
    }

    init {
        viewModelScope.launch(Dispatchers.Default) {
            val city = saved.startingCity()
            if (city == null) {
                _opening.value = Opening.ChooseCity
            } else {
                begin(city, resumeRide = true)
            }
        }
    }

    /**
     * Home for [city], from nothing: the city's own stations, boards, alerts and feed
     * cache, and none of the last one's. Called with a rider's pick, from the first start or
     * from Settings. What was saved for the city before is there again.
     */
    fun choose(city: City) {
        // Home draws nothing while it changes over, so no board of the old city is seen
        // under the new one's title.
        _opening.value = Opening.Checking
        following?.cancel()
        live.pause()
        Subway.use(city)
        viewModelScope.launch(Dispatchers.Default) {
            saved.setCity(city)
            begin(city, resumeRide = false)
        }
    }

    private suspend fun begin(city: City, resumeRide: Boolean) {
        following?.cancel()
        live.pause()
        _ready.value = false
        Subway.use(city)
        val boards = LiveBoards(viewModelScope, catalog)
        _live.value = boards
        if (showing) boards.resume()
        following = viewModelScope.launch(Dispatchers.Default) {
            runCatching { saved.bringUpToDate(catalog()) }
            saved.stationIds.collect { ids ->
                val cat = catalog()
                boards.follow(ids.mapNotNull { cat.station(it) })
                _ready.value = true
            }
        }
        // A ride is a train followed, and a city of station boards only has none to follow.
        _opening.value = if (resumeRide && city.followsTrains) {
            saved.rideToResume(System.currentTimeMillis() / 1000)?.let(Opening::Resume) ?: Opening.Home
        } else {
            Opening.Home
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        showing = true
        live.resume()
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        showing = false
        live.pause()
    }

    override fun onAppPause() {
        super.onAppPause()
        showing = false
        live.pause()
    }
}

/** The tool opens here: the stations you saved, with the next trains at each. */
@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, HomeViewModel>(sealedActivity) {

    override val viewModelClass: Class<HomeViewModel> get() = HomeViewModel::class.java

    override fun createViewModel(): HomeViewModel {
        CrashReporter.install(lightContext.filesDir)
        val readAsset = lightContext::readAsset
        return HomeViewModel(Subway.saved(lightContext.dataStore)) { Subway.catalog(readAsset) }
    }

    private val wheel = WheelBus()
    private val page = Page()

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyUp(keyCode, event)

    @Composable
    override fun Content() {
        val tool = toolManifest()
        val lastCrash = remember { CrashReporter.lastCrash() }
        var showCrash by remember { mutableStateOf(tool.debuggable && lastCrash != null) }
        if (showCrash && lastCrash != null) {
            CrashReport(lastCrash) { CrashReporter.clear(); showCrash = false }
            return
        }

        // The one time the tool opens anywhere but here: on a ride that was in progress
        // when it was closed. Home is underneath, and back from the ride lands on it.
        val opening by viewModel.opening.collectAsState()
        LaunchedEffect(opening) {
            (opening as? HomeViewModel.Opening.Resume)?.let { resume ->
                viewModel.resumed()
                navigateTo({ RideScreen(it, resume.ride, resumed = true) })
            }
            // A city has to be picked, and the list of them can be left only by picking: back
            // out of it is back out of the tool, as it would be from here.
            if (opening == HomeViewModel.Opening.ChooseCity) {
                if (viewModel.askedForCity) {
                    goBack()
                } else {
                    viewModel.askedForCity = true
                    navigateTo<City>({ CityScreen(it, first = true) }) { viewModel.choose(it) }
                }
            }
        }
        if (opening != HomeViewModel.Opening.Home) {
            Box(Modifier.fillMaxSize().background(LightThemeController.colors.collectAsState().value.background))
            return
        }

        val ready by viewModel.ready.collectAsState()
        val live by viewModel.liveBoards.collectAsState()
        val boards by live.boards.collectAsState()
        val favorites by viewModel.favorites.collectAsState()
        val refreshing by live.refreshing.collectAsState()
        val snapshot by live.alerts.collectAsState()
        val now by live.now.collectAsState()

        SubwayScreen(
            // The city's own name for its system. The tool's name in LightOS is the same for every city.
            title = Subway.city.title,
            wheel = wheel,
            page = page,
            bottom = listOf(
                LightBarButton.LightIcon(
                    icon = LightIcons.DIRECTIONS_ARRIVAL,
                    onClick = { navigateTo(::NearbyScreen) },
                    contentDescription = "Nearby stations",
                ),
                searchButton { navigateTo(::SearchScreen) },
                refreshButton { live.refreshNow() },
                LightBarButton.LightIcon(
                    icon = LightIcons.SETTINGS,
                    // A new city comes back through Settings as its result.
                    onClick = { navigateTo<City>({ SettingsScreen(it) }) { viewModel.choose(it) } },
                    contentDescription = "Settings",
                ),
            ),
            refreshing = refreshing,
            message = if (ready && boards.isEmpty()) {
                "No saved stations yet.\n\nSearch for a station and save it."
            } else {
                null
            },
        ) {
            // One readable line over the boards when any of them could not get its times.
            val trouble = remember(boards, now) { BoardTrouble.over(boards.map { it.view(now) }) }
            if (trouble != null) Trouble(trouble, onRetry = { live.refreshNow() })
            boards.forEach { board ->
                key(board.station.id) {
                    val station = board.station
                    // Station notices are left for the station page. A closed entrance can
                    // stay posted for months, and would sit on this screen the whole time.
                    val alerts = remember(snapshot, station.id, now) {
                        snapshot.at(station, now).filterNot { it.notice }
                    }
                    StationBoard(
                        board = board,
                        nowSeconds = now,
                        favorites = favorites,
                        onOpen = { navigateTo({ StationScreen(it, station.id) }) },
                        alerts = alerts,
                    )
                }
            }
        }
    }

    /** The last crash, readable on the phone itself. Only a build made for development shows it. */
    @Composable
    private fun CrashReport(trace: String, onDismiss: () -> Unit) {
        SubwayScreen(
            title = "Last error",
            wheel = wheel,
            page = remember { Page() },
            bottom = listOf(LightBarButton.Text(text = "DISMISS", onClick = onDismiss)),
        ) {
            LightText(text = trace, variant = LightTextVariant.Detail)
        }
    }
}
