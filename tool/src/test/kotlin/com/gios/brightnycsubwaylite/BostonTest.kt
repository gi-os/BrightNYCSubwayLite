package com.gios.brightnycsubwaylite

import com.gios.brightnycsubwaylite.BostonData.ALERTS_BUILT
import com.gios.brightnycsubwaylite.BostonData.catalog
import com.gios.brightnycsubwaylite.BostonData.feed
import com.gios.brightnycsubwaylite.BostonData.station
import com.gios.brightnycsubwaylite.data.Alerts
import com.gios.brightnycsubwaylite.data.AlertsRepository
import com.gios.brightnycsubwaylite.data.ArrivalsRepository
import com.gios.brightnycsubwaylite.data.Board
import com.gios.brightnycsubwaylite.data.Boston
import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.Direction
import com.gios.brightnycsubwaylite.data.Directions
import com.gios.brightnycsubwaylite.data.GtfsRealtime
import com.gios.brightnycsubwaylite.data.LookupRewrite
import com.gios.brightnycsubwaylite.data.NewYork
import com.gios.brightnycsubwaylite.data.Planner
import com.gios.brightnycsubwaylite.data.Platform
import com.gios.brightnycsubwaylite.data.Routes
import com.gios.brightnycsubwaylite.data.Sighting
import com.gios.brightnycsubwaylite.data.Station
import com.gios.brightnycsubwaylite.data.Train
import com.gios.brightnycsubwaylite.ui.RideWords
import com.thelightphone.sdk.shared.LightServiceMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is the same for every city, and what makes one a city. */
class CitiesTest {
    @Test
    fun everyCityHasItsOwnIdAndItsOwnFeedNames() {
        assertEquals(Cities.all.size, Cities.all.map { it.id }.toSet().size)
        val slugs = Cities.all.flatMap { it.slugs }
        assertEquals(slugs.size, slugs.toSet().size)
        Cities.all.forEach { city -> city.slugs.forEach { assertEquals(city, Cities.owning(it)) } }
        assertNull(Cities.owning("gtfs-nowhere"))
    }

    @Test
    fun newYorkIsTheDefaultAndComesFirst() {
        assertEquals(NewYork, Cities.current)
        assertEquals(NewYork, Cities.all.first())
        assertEquals("nyc", NewYork.id)
        assertEquals("boston", Boston.id)
        assertEquals(Boston, Cities.byId("boston"))
        assertNull(Cities.byId("atlantis"))
    }

    @Test
    fun everyCitysStationFileParsesAndIsItsOwn() {
        Cities.all.forEach { city ->
            val parsed = Catalog.parse(File("src/main/assets/${city.asset}").readText())
            assertTrue(parsed.stations.isNotEmpty(), city.id)
            assertTrue(parsed.stations.all { it.platforms.isNotEmpty() && it.routes.isNotEmpty() }, city.id)
            // Every feed a station needs is one the city fetches.
            inCity(city) { assertTrue(parsed.stations.all { st -> city.slugsFor(st).all { it in city.slugs } }, city.id) }
        }
    }

    @Test
    fun newYorkKeepsTheFeedNamesSavedRidesAreMadeOf() {
        assertEquals(listOf("gtfs", "gtfs-ace", "gtfs-bdfm", "gtfs-g", "gtfs-jz", "gtfs-l", "gtfs-nqrw", "gtfs-si"), NewYork.slugs)
        assertEquals("https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/nyct%2Fgtfs-l", NewYork.url("gtfs-l"))
        assertEquals(com.gios.brightnycsubwaylite.data.Feeds.ALERTS, NewYork.alertsUrl)
        assertTrue(Fixtures.catalog.stations.all { st -> NewYork.slugsFor(st).all { it in NewYork.slugs } })
    }

    @Test
    fun bostonIsOneFeedAndOneAlertsFeed() {
        assertEquals(listOf("boston"), Boston.slugs)
        assertEquals("https://cdn.mbta.com/realtime/TripUpdates.pb", Boston.url("boston"))
        assertEquals("https://cdn.mbta.com/realtime/Alerts.pb", Boston.alertsUrl)
        assertTrue(catalog.stations.all { Boston.slugsFor(it) == listOf("boston") })
    }

    @Test
    fun theSentencesThatNameWhoRunsItNameTheCitys() {
        assertTrue(RideWords.GONE.startsWith("The MTA is no longer tracking this train."))
        inCity(Boston) {
            assertTrue(RideWords.GONE.startsWith("The MBTA is no longer tracking this train."))
            assertTrue(RideWords.FINISHED_UNSEEN.startsWith("The MBTA is no longer tracking this train."))
        }
    }

    @Test
    fun anotherCitysLinesAreLabelsAsTheyAre() {
        inCity(Boston) {
            assertEquals("RL", Routes.display("RL"))
            assertEquals("B", Routes.display("B"))
            assertFalse(Routes.isExpress("RL"))
            assertEquals("RL", Routes.glyph("RL"))
            assertEquals("RL", Routes.feedId("RL", "alfcl.RL"))
        }
        // New York's rules are untouched.
        assertEquals("S", Routes.display("GS"))
        assertTrue(Routes.isExpress("6X"))
    }

    @Test
    fun changingCityPutsNewCachesInPlaceOfTheOldAndChangingBackDoesNotBringThemBack() {
        val before = com.gios.brightnycsubwaylite.Subway.arrivals
        val alertsBefore = com.gios.brightnycsubwaylite.Subway.alerts
        try {
            com.gios.brightnycsubwaylite.Subway.use(Boston)
            assertEquals(Boston, Cities.current)
            val boston = com.gios.brightnycsubwaylite.Subway.arrivals
            assertNotSame(before, boston)
            assertNotSame(alertsBefore, com.gios.brightnycsubwaylite.Subway.alerts)
            // The same city again is no change.
            com.gios.brightnycsubwaylite.Subway.use(Boston)
            assertEquals(boston, com.gios.brightnycsubwaylite.Subway.arrivals)
            com.gios.brightnycsubwaylite.Subway.use(NewYork)
            assertNotSame(before, com.gios.brightnycsubwaylite.Subway.arrivals)
            assertNotSame(boston, com.gios.brightnycsubwaylite.Subway.arrivals)
        } finally {
            com.gios.brightnycsubwaylite.Subway.use(NewYork)
        }
        assertEquals(NewYork, Cities.current)
    }
}

/** Boston's feed, rewritten into the trains the engine reads. */
class BostonFeedTest {
    private val routes = catalog.feedRoutes

    private fun rawTrips(): List<GtfsRealtime.RawTrip> {
        val seen = ArrayList<GtfsRealtime.RawTrip>()
        GtfsRealtime.parse(BostonData.tripBytes) { seen += it; null }
        return seen
    }

    @Test
    fun theCaptureHoldsBusesAndCommuterRailAsWellAsTheRail() {
        val raw = rawTrips()
        assertEquals(177, raw.size)
        assertEquals(137, raw.count { it.route in routes })
        assertEquals(3, raw.count { it.canceled && it.route in routes })
    }

    @Test
    fun everyRailTripComesThroughExceptTheCanceledAndNoBusDoes() {
        val raw = rawTrips()
        val railIds = raw.filter { it.route in routes && !it.canceled }.map { it.id }.toSet()
        assertEquals(134, feed.trips.size)
        assertEquals(railIds, feed.trips.map { it.id }.toSet())
        val others = raw.filter { it.route !in routes }.map { it.id }.toSet()
        assertTrue(others.isNotEmpty())
        assertTrue(feed.trips.none { it.id in others })
    }

    @Test
    fun everyStopIsAPlatformAndOneLetterAndEveryRouteALabel() {
        val labels = routes.values.toSet()
        assertEquals(setOf("RL", "OL", "BL", "B", "C", "D", "E", "M"), labels)
        feed.trips.forEach { trip ->
            assertTrue(trip.route in labels, trip.route)
            assertTrue(trip.assigned)
            assertTrue(trip.stops.isNotEmpty())
            trip.stops.forEach { stop ->
                assertTrue(stop.stopId.last() in "NS", stop.stopId)
                assertNotNull(catalog.stop(stop.stopId.dropLast(1)), stop.stopId)
            }
        }
    }

    @Test
    fun theFeedIsReadWithTheClockItWasBuiltBy() {
        assertEquals(1_796_356_060L, feed.timestamp)
        assertTrue(feed.positions.isEmpty())
    }

    @Test
    fun aTripIsDroppedForWhatTheStationFileCannotUse() {
        val rewrite = LookupRewrite(mapOf("Red" to "RL"), mapOf("1" to "a.RL", "2" to "b.RL"))
        fun stop(id: String, skipped: Boolean = false) = GtfsRealtime.RawStop(id, 100, departsOnly = false, skipped = skipped)
        fun trip(stops: List<GtfsRealtime.RawStop>, route: String = "Red", direction: Int? = 1, canceled: Boolean = false) =
            GtfsRealtime.RawTrip("t", route, direction, canceled, true, stops)

        val ok = rewrite.rewrite(trip(listOf(stop("1"), stop("2"))))
        assertEquals(listOf("a.RLN", "b.RLN"), ok?.stops?.map { it.stopId })
        assertEquals("RL", ok?.route)
        assertEquals(listOf("a.RLS"), rewrite.rewrite(trip(listOf(stop("1")), direction = 0))?.stops?.map { it.stopId })
        assertNull(rewrite.rewrite(trip(listOf(stop("1")), route = "741")))
        assertNull(rewrite.rewrite(trip(listOf(stop("1")), direction = null)))
        assertNull(rewrite.rewrite(trip(listOf(stop("1")), canceled = true)))
        assertEquals(listOf("b.RLN"), rewrite.rewrite(trip(listOf(stop("1", skipped = true), stop("2"))))?.stops?.map { it.stopId })
        assertEquals(listOf("b.RLN"), rewrite.rewrite(trip(listOf(stop("9"), stop("2"))))?.stops?.map { it.stopId })
        assertNull(rewrite.rewrite(trip(listOf(stop("1", skipped = true)))))
    }

    @Test
    fun newYorksFeedIsReadAsItWasAndTheMarksAreLeftAlone() {
        val plain = GtfsRealtime.parse(Fixtures.lFeedBytes)
        assertEquals(Fixtures.lFeed, plain)
        // A rewrite that keeps everything sees the same trips, with the marks the reader passes over.
        val kept = GtfsRealtime.parse(Fixtures.lFeedBytes) { raw ->
            GtfsRealtime.Trip(raw.route, raw.stops.map { GtfsRealtime.StopTime(it.stopId, it.time, it.departsOnly) }, raw.assigned, raw.id)
        }
        assertEquals(plain.trips.filter { it.route.isNotEmpty() }, kept.trips)
    }

    @Test
    fun aFeedIsNotReadBeforeTheStationsItIsReadWith() {
        val repo = ArrivalsRepository(download = { BostonData.tripBytes }, clock = { feed.timestamp + 5 }, dispatcher = Dispatchers.Unconfined, city = Boston)
        runBlocking {
            assertNull(repo.feed("boston"))
            assertNotNull(repo.feed("boston", force = true, catalog = catalog))
        }
    }
}

/** Boston's boards at the moment of the capture, worked out independently of the tool. */
class BostonBoardTest {
    private val now = feed.timestamp

    private fun groups(name: String): Map<String, List<Pair<String, Int>>> = inCity(Boston) {
        val station = station(name)
        val arrivals = Directions.arrivals(station, catalog, mapOf("boston" to feed), now)
        Board.of(station, arrivals, listOf(Board.Source("boston", feed.timestamp)), now)
            .groups(now)
            .associate { group -> group.heading to group.arrivals.map { it.route to it.minutesFrom(now) } }
    }

    private fun Map<String, List<Pair<String, Int>>>.next(heading: String, count: Int) = getValue(heading).take(count)

    @Test
    fun parkStreetRedIsToAlewifeAndToAshmontAndBraintree() {
        val park = groups("Park Street")
        assertEquals(listOf("RL" to 6, "RL" to 14, "RL" to 15), park.next("Alewife", 3))
        assertEquals(listOf("RL" to 5, "RL" to 11, "RL" to 15), park.next("Ashmont/Braintree", 3))
    }

    @Test
    fun parkStreetGreenIsEastboundAndWestbound() {
        val park = groups("Park Street")
        assertEquals(listOf("C" to 2, "E" to 4, "B" to 5), park.next("Eastbound", 3))
        assertEquals(listOf("E" to 2, "B" to 5, "D" to 7), park.next("Westbound", 3))
    }

    @Test
    fun harvardAndKenmore() {
        assertEquals(listOf("RL" to 2, "RL" to 8), groups("Harvard").next("Alewife", 2))
        assertEquals(listOf("B" to 4, "C" to 7, "D" to 9), groups("Kenmore").next("Eastbound", 3))
    }

    @Test
    fun theBoardIsWholeAndNothingIsOutOfOrder() {
        inCity(Boston) {
            val park = station("Park Street")
            val board = Board.of(park, Directions.arrivals(park, catalog, mapOf("boston" to feed), now), listOf(Board.Source("boston", now)), now)
            assertFalse(board.failed)
            assertTrue(board.missing.isEmpty())
            val view = board.view(now) as Board.View.Trains
            assertEquals(listOf("Alewife", "Ashmont/Braintree", "Eastbound", "Westbound"), view.groups.map { it.heading }.sorted())
        }
    }

    @Test
    fun aTrainEndingAtAStationIsNotWaitedFor() {
        // The MBTA lists a prediction at a train's last stop, so some trains name Alewife last.
        assertTrue(feed.trips.any { it.stops.last().stopId == "alfcl.RLN" })
        inCity(Boston) {
            val arrivals = Directions.arrivals(station("Alewife"), catalog, mapOf("boston" to feed), now)
            assertTrue(arrivals.isNotEmpty())
            assertTrue(arrivals.all { it.direction == Direction.SOUTH })
        }
    }

    @Test
    fun aPlatformWithASignUsesItAndOneWithoutNamesTheLastStopWhole() {
        inCity(Boston) {
            val signed = Platform("x.RL", name = "X", routes = listOf("RL"), n = "Alewife", s = "")
            val end = Station("e", "Cedar-Riverside Terminal") to Platform("e.RL", name = "")
            val here = Station("x", "X", platforms = listOf(signed))
            assertEquals("Alewife", Directions.heading(here, signed, Direction.NORTH, end, viaManhattan = false))
            assertEquals("Cedar-Riverside Terminal", Directions.heading(here, signed, Direction.SOUTH, end, viaManhattan = false))
            // No borough comes into it, whatever the station says it is in.
            val inQueens = here.copy(boro = "Q")
            assertEquals("Cedar-Riverside Terminal", Directions.heading(inQueens, signed, Direction.SOUTH, end, viaManhattan = true))
        }
        // New York still shortens the same name.
        val queens = Station("x", "X", boro = "Q")
        val end = Station("e", "Canarsie-Rockaway Pkwy", boro = "Bk") to Platform("e.L", name = "")
        assertEquals("Brooklyn", Directions.heading(queens, Platform("x.L", name = "X"), Direction.SOUTH, end, viaManhattan = false))
    }

    @Test
    fun withNoSignAtAllEveryHeadingIsTheLastStopsFullName() {
        inCity(Boston) {
            val harvard = station("Harvard")
            val bare = harvard.copy(platforms = harvard.platforms.map { it.copy(n = "", s = "") })
            val arrivals = Directions.arrivals(bare, catalog, mapOf("boston" to feed), now)
            assertTrue(arrivals.isNotEmpty())
            arrivals.forEach { arrival ->
                assertEquals(arrival.destination, arrival.heading)
                assertTrue(catalog.stations.any { st -> st.platforms.any { it.name.ifEmpty { st.name } == arrival.destination } })
            }
        }
    }
}

/** A Boston train followed, and the ways between two Boston stations. */
class BostonTrainTest {
    private val now = feed.timestamp

    @Test
    fun aTrainCanBeFollowedAndIsNamedByItsLastStop() {
        inCity(Boston) {
            val train = assertNotNull(Train.find("boston", feed, "77871253", catalog))
            assertEquals("RL", train.route)
            assertTrue(train.assigned)
            assertTrue(train.stops.size > 5)
            assertEquals("Ashmont", catalog.stopName(train.lastStop!!.platform))
            val sighting = train.seenFrom("harsq.RL", now)
            assertTrue(sighting is Sighting.Coming && sighting.stopsAway > 0, sighting.toString())
            // The same feed again changes nothing.
            assertEquals(train, train.after(feed, catalog))
        }
    }

    @Test
    fun aDirectTrainIsFoundBetweenTwoRedLineStations() {
        inCity(Boston) {
            val plan = Planner.plan(station("Harvard"), station("Park Street"), catalog, mapOf("boston" to feed), now)
            assertTrue(plan.trains.isNotEmpty())
            plan.trains.forEach { assertEquals("RL", it.route) }
            val first = plan.trains.first()
            assertEquals("Ashmont/Braintree", first.heading)
            assertTrue(first.arrives > first.leaves)
            assertEquals("pktrm.RL", first.to)
            assertTrue(first.train.stops.any { it.platform == "pktrm.RL" })
        }
    }

    @Test
    fun aChangeIsOfferedAtParkStreetBetweenRedAndGreen() {
        inCity(Boston) {
            val plan = Planner.plan(station("Davis"), station("Boylston"), catalog, mapOf("boston" to feed), now)
            assertTrue(plan.trains.isEmpty())
            val change = plan.changes.first { it.at.name == "Park Street" }
            assertEquals("RL", change.first.route)
            assertTrue(change.second.route in setOf("B", "C", "D", "E"))
            // The time to walk is the one the station file gives for those two platforms.
            assertEquals("pktrm.RL", change.first.to)
            assertEquals("pktrm.GL", change.second.from)
            assertEquals(184L, change.walk)
            assertTrue(change.second.leaves - change.first.arrives >= change.walk + Planner.SPARE)
        }
    }
}

/** Boston's alerts, read the standard way. */
class BostonAlertsTest {
    private val feed: GtfsRealtime.AlertFeed = GtfsRealtime.alerts(BostonData.alertBytes, 0, Long.MAX_VALUE, standard = true)
    private val alerts: Alerts = Alerts.from(feed, ALERTS_BUILT, Boston.alertReading(catalog))

    private fun shownAt(name: String): List<com.gios.brightnycsubwaylite.data.ServiceAlert> = alerts.at(station(name), ALERTS_BUILT)

    @Test
    fun theEffectIsReadOnlyWhereAskedFor() {
        assertEquals(67, feed.alerts.size)
        assertEquals(11, feed.alerts.first { it.id == "1001817" }.effect)
        val plain = GtfsRealtime.alerts(BostonData.alertBytes, 0, Long.MAX_VALUE)
        assertTrue(plain.alerts.all { it.effect == 0 })
    }

    @Test
    fun onlyTheAlertsAboutRailAreKept() {
        assertEquals(38, alerts.all.size)
    }

    @Test
    fun anAlertThatNamesStopsReachesOnlyTheStationsThatHoldThem() {
        // Green Line E: Symphony closed. Green Line C: inbound trains skip Hawes St and Summit Ave.
        val symphony = shownAt("Symphony")
        assertEquals("1026060", symphony.first().id)
        assertFalse(symphony.first().notice)
        val hawes = catalog.stations.first { it.name.startsWith("Hawes") }.name
        val summit = catalog.stations.first { it.name.startsWith("Summit") }.name
        assertTrue(shownAt(hawes).any { it.id == "1044547" })
        assertTrue(shownAt(summit).any { it.id == "1044549" })
        val others = setOf("1026060", "1044547", "1044549")
        // None of them is about Park Street, nor about the rest of the E and the C.
        assertTrue(shownAt("Park Street").none { it.id in others })
        assertTrue(shownAt("Prudential").none { it.id == "1026060" })
        assertTrue(shownAt("Heath Street").none { it.id == "1026060" })
        assertTrue(shownAt(hawes).none { it.id == "1044549" })
        assertTrue(shownAt(summit).none { it.id == "1044547" })
    }

    @Test
    fun anAlertThatNamesNoStopReachesEveryStationOnItsLine() {
        val delay = GtfsRealtime.Alert(
            id = "red-delay",
            periods = emptyList(),
            selectors = listOf(GtfsRealtime.Selector("Red", "", 0), GtfsRealtime.Selector("Blue", "", 0)),
            header = "Delays on the Red and Blue Lines",
            type = "",
            effect = 3,
        )
        val held = Alerts(ALERTS_BUILT, listOfNotNull(Boston.alertReading(catalog).read(delay)))
        assertEquals(setOf("RL", "BL"), held.all.single().lines)
        assertFalse(held.all.single().notice)
        listOf("Park Street", "Harvard", "Airport", "Wonderland").forEach {
            assertEquals(listOf("red-delay"), held.at(station(it), ALERTS_BUILT).map { a -> a.id }, it)
        }
        assertTrue(held.at(station("Kenmore"), ALERTS_BUILT).isEmpty())
        assertTrue(held.at(station("Haymarket"), ALERTS_BUILT).isEmpty())
    }

    @Test
    fun aStopNamedBesideALineMakesTheAlertAboutTheStopAlone() {
        val reading = Boston.alertReading(catalog)
        val mixed = GtfsRealtime.Alert(
            id = "mixed", periods = emptyList(), header = "Something at Harvard", type = "", effect = 3,
            selectors = listOf(GtfsRealtime.Selector("Red", "", 0), GtfsRealtime.Selector("Red", "place-harsq", 0)),
        )
        val read = assertNotNull(reading.read(mixed))
        assertTrue(read.lines.isEmpty())
        assertTrue(read.appliesTo(station("Harvard")))
        assertFalse(read.appliesTo(station("Park Street")))
        // Stops that are no rail platform at all leave nothing to apply to.
        val bus = mixed.copy(selectors = listOf(GtfsRealtime.Selector("Red", "", 0), GtfsRealtime.Selector("Red", "bus-stop-1", 0)))
        assertNull(reading.read(bus))
    }

    @Test
    fun aStationIsNamedByItsOwnIdAsOftenAsByAPlatform() {
        // Oak Grove's escalator for the commuter rail platform names the station and its buses.
        assertTrue(shownAt("Oak Grove").any { it.id == "1001819" })
        assertTrue(shownAt("Malden Center").any { it.id == "1001821" })
        assertTrue(shownAt("Park Street").none { it.id == "1001819" })
    }

    @Test
    fun anAlertAboutNoRailAtAllReachesNoStation() {
        assertTrue(alerts.all.none { it.id == "1000001" })
        assertTrue(catalog.stations.none { st -> alerts.at(st, ALERTS_BUILT).any { it.id == "1000001" } })
    }

    @Test
    fun anElevatorAlertIsANoticeAtItsStationAndNowhereElse() {
        val bowdoin = shownAt("Bowdoin").single()
        assertEquals("1001817", bowdoin.id)
        assertTrue(bowdoin.notice)
        assertTrue(bowdoin.text.startsWith("Bowdoin Escalator 125"))
        assertTrue(catalog.stations.filter { it.name != "Bowdoin" }.none { st -> alerts.at(st, ALERTS_BUILT).any { it.id == "1001817" } })
    }

    @Test
    fun theWorstComeFirstAndTheFeedsOrderStandsAmongEquals() {
        val ranked = alerts.all.sortedByDescending { it.priority }
        // Suspensions on top, then the alerts, then the notices.
        assertEquals(setOf("1026060", "1044547", "1044549"), ranked.take(3).map { it.id }.toSet())
        assertTrue(ranked.dropWhile { !it.notice }.all { it.notice })
        val order = alerts.all.map { it.id }
        var pairs = 0
        catalog.stations.forEach { st ->
            alerts.at(st, ALERTS_BUILT).zipWithNext().forEach { (a, b) ->
                assertTrue(a.priority >= b.priority)
                if (a.priority == b.priority) {
                    pairs++
                    assertTrue(order.indexOf(a.id) < order.indexOf(b.id), "${a.id} before ${b.id}")
                }
            }
        }
        assertTrue(pairs > 0)
    }

    @Test
    fun theRepositoryReadsThemOnlyWithTheStationsInHand() {
        var downloads = 0
        val repo = AlertsRepository(
            download = { downloads++; BostonData.alertBytes },
            clock = { ALERTS_BUILT },
            scope = CoroutineScope(Dispatchers.Unconfined),
            city = Boston,
        )
        assertNull(repo.refresh())
        assertEquals(0, downloads)
        assertNotNull(repo.refresh(catalog = catalog))
        assertEquals(1, downloads)
        // The ones in reach of the hour ahead the download looks at: not the ones that ended before it.
        val inReach = GtfsRealtime.alerts(BostonData.alertBytes, ALERTS_BUILT, ALERTS_BUILT + Alerts.KEEP_FOR, standard = true)
        val expected = Alerts.from(inReach, ALERTS_BUILT, Boston.alertReading(catalog)).all.map { it.id }
        assertTrue(expected.isNotEmpty())
        assertEquals(expected, repo.current.value.all.map { it.id })
    }
}

/** Boston's lines found by the colors riders call them. */
class BostonSearchTest {
    private fun stationsOf(label: String) = catalog.stations.filter { label in it.routes }.map { it.id }.toSet()

    @Test
    fun aLineByNameFindsItsStationsAndNoOthers() {
        assertEquals(stationsOf("RL"), catalog.search.search("red line").map { it.id }.toSet())
        assertEquals(stationsOf("OL"), catalog.search.search("orange line").map { it.id }.toSet())
        assertEquals(stationsOf("BL"), catalog.search.search("blue line").map { it.id }.toSet())
        assertEquals(stationsOf("M"), catalog.search.search("mattapan line").map { it.id }.toSet())
        val green = catalog.stations.filter { st -> st.routes.any { it in setOf("B", "C", "D", "E") } }.map { it.id }.toSet()
        assertEquals(green, catalog.search.search("green line").map { it.id }.toSet())
    }

    @Test
    fun aColorByItselfFindsTheLine() {
        assertTrue(stationsOf("OL").all { id -> catalog.search.search("orange").any { it.id == id } })
        assertTrue(stationsOf("M").all { id -> catalog.search.search("mattapan").any { it.id == id } })
        assertTrue(catalog.search.search("blue").any { "BL" in it.routes })
    }

    @Test
    fun theTownIsFreeTextAndSearchable() {
        assertEquals("Park Street", catalog.search.search("park street").first().name)
        assertEquals("Cambridge", station("Harvard").boroLabel)
        assertTrue(catalog.search.search("cambridge").any { it.name == "Harvard" })
    }

    @Test
    fun theLabelsStillFindTheirLines() {
        assertEquals(stationsOf("RL"), catalog.search.search("rl line").map { it.id }.toSet())
    }

}

/** Nearby, for a rider a long way from the city. */
class FarFromTheCityTest {
    private val now = 1_796_356_060_000L

    private class Phone(val lat: Double, val lon: Double, val now: Long) : com.gios.brightnycsubwaylite.PhoneLocation {
        override suspend fun allowed() = true

        override suspend fun startListening() = Unit

        override suspend fun latest() = LightServiceMethod.GetCurrentLocation.Response(
            latitude = lat, longitude = lon, accuracyMeters = 10.0, timestampMs = now - 1_000,
        )

        override suspend fun stopListening() = Unit

        override suspend fun default(): LightServiceMethod.GetDefaultLocation.Response? = null
    }

    private fun look(lat: Double, lon: Double): Pair<Locating, List<String>> {
        val search = NearbySearch(catalog = { catalog }, phone = Phone(lat, lon, now), clock = { now }, pause = { })
        val found = runBlocking { search.look() }
        return search.state.value.status to listOfNotNull(found?.name)
    }

    @Test
    fun aRiderInNewYorkHasNoBostonStationsNear() {
        val (status, nearest) = look(40.70615, -73.93315)
        assertEquals(Locating.TOO_FAR, status)
        assertTrue(nearest.isEmpty())
    }

    @Test
    fun aRiderInBostonFindsTheNearestStation() {
        val (status, nearest) = look(42.35639, -71.06242)
        assertEquals(Locating.FOUND, status)
        assertEquals(listOf("Park Street"), nearest)
    }
}
