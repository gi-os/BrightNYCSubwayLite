package com.gios.brightnycsubwaylite

import com.gios.brightnycsubwaylite.data.Alerts
import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.City
import com.gios.brightnycsubwaylite.data.Direction
import com.gios.brightnycsubwaylite.data.Directions
import com.gios.brightnycsubwaylite.data.GtfsRealtime
import com.gios.brightnycsubwaylite.data.LongIsland
import com.gios.brightnycsubwaylite.data.MetroNorth
import com.gios.brightnycsubwaylite.data.Minneapolis
import com.gios.brightnycsubwaylite.data.Planner
import com.gios.brightnycsubwaylite.data.Sighting
import com.gios.brightnycsubwaylite.data.Station
import com.gios.brightnycsubwaylite.data.TowardTheHub
import com.gios.brightnycsubwaylite.data.Train
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The captured feeds of a city, read the way the tool reads them. */
class Capture(val city: City) {
    val catalog: Catalog = Catalog.parse(File("src/main/assets/${city.asset}").readText())
    private val tripBytes = File("src/test/resources/cities/${city.id}/tripupdates.pb").readBytes()
    private val alertBytes = File("src/test/resources/cities/${city.id}/alerts.pb").readBytes()
    val feed: GtfsRealtime.Feed = GtfsRealtime.parse(tripBytes, city.tripRewrite(catalog))
    val now: Long get() = feed.timestamp
    val slug: String = city.slugs.single()

    /** Every trip of the capture as the feed sent it. */
    fun raw(): List<GtfsRealtime.RawTrip> {
        val seen = ArrayList<GtfsRealtime.RawTrip>()
        GtfsRealtime.parse(tripBytes) { seen += it; null }
        return seen
    }

    fun alerts(): Pair<Alerts, Long> {
        val built = GtfsRealtime.alerts(alertBytes, 0, 0).timestamp
        val feed = GtfsRealtime.alerts(alertBytes, 0, Long.MAX_VALUE, standard = city.standardAlerts)
        return Alerts.from(feed, built, city.alertReading(catalog)) to built
    }

    fun station(name: String): Station = catalog.stations.first { it.name == name }

    /** The next trains at a station by side, as (line, minutes), soonest first. */
    fun next(name: String, side: Direction, count: Int = 4): List<Pair<String, Int>> = inCity(city) {
        Directions.arrivals(station(name), catalog, mapOf(slug to feed), now)
            .filter { it.direction == side }
            .sortedBy { it.epochSeconds }
            .take(count)
            .map { it.route to it.minutesFrom(now) }
    }
}

/** The Long Island Rail Road, on the capture of 4 December 2026 at 03:56:49 UTC. */
class LongIslandTest {
    private val lirr = Capture(LongIsland)

    @Test
    fun everyTripIsKeptAndNamedByBranch() {
        assertEquals(112, lirr.raw().count { it.route in lirr.catalog.feedRoutes })
        assertEquals(112, lirr.feed.trips.size)
        assertEquals(setOf("BA", "HE", "OB", "RK", "MK", "LB", "FR", "WH", "PW", "PJ", "BP", "CT", "GP"), lirr.catalog.feedRoutes.values.toSet())
        assertTrue(lirr.feed.trips.all { it.route in lirr.catalog.feedRoutes.values && it.stops.all { s -> lirr.catalog.stop(s.stopId.dropLast(1)) != null } })
    }

    @Test
    fun aBoardAtTheCaptureMatchesWhatTheFeedSays() {
        assertEquals(listOf("RK" to 5, "CT" to 12, "BA" to 17, "RK" to 28), lirr.next("Jamaica", Direction.NORTH))
        assertEquals(listOf("RK" to 2, "PJ" to 5, "OB" to 11, "LB" to 16), lirr.next("Jamaica", Direction.SOUTH))
        assertEquals(listOf("PJ" to 11, "PJ" to 55, "PJ" to 83), lirr.next("Huntington", Direction.NORTH))
        assertEquals(listOf("PJ" to 45), lirr.next("Huntington", Direction.SOUTH))
        assertEquals(listOf("RK" to 1, "RK" to 20, "PW" to 23, "PJ" to 26), lirr.next("Penn Station", Direction.SOUTH))
    }

    @Test
    fun nothingBoardsTheNewYorkSideAtTheTerminals() {
        // Every train that reaches these ends its run there, and the engine does not wait for it.
        listOf("nyk", "gcm", "atl", "lic").forEach { platform ->
            val station = lirr.catalog.stop(platform)
            if (station == null) return@forEach
            val ending = lirr.feed.trips.count { it.stops.last().stopId == platform + "N" }
            assertTrue(ending > 0 || platform != "nyk", platform)
            assertEquals(emptyList(), lirr.next(station.first.name, Direction.NORTH), platform)
        }
        assertTrue(lirr.feed.trips.any { it.stops.last().stopId == "nykN" })
    }

    @Test
    fun theSignsAreNewYorkAndOutbound() {
        val jamaica = lirr.station("Jamaica").platforms.single()
        assertEquals("New York", jamaica.n)
        assertEquals("Outbound", jamaica.s)
    }

    @Test
    fun aTrainCanBeFollowedAndADirectTrainFound() {
        inCity(LongIsland) {
            val trip = lirr.feed.trips.first { it.stops.size >= 5 }
            val train = assertNotNull(Train.find(lirr.slug, lirr.feed, trip.id, lirr.catalog))
            assertEquals(trip.route, train.route)
            assertTrue(train.assigned)
            assertTrue(train.stops.size >= 5)
            val sighting = train.seenFrom(train.stops.last().platform, lirr.now)
            assertTrue(sighting is Sighting.Coming || sighting is Sighting.Starting, sighting.toString())

            val plan = Planner.plan(lirr.station("Jamaica"), lirr.station("Huntington"), lirr.catalog, mapOf(lirr.slug to lirr.feed), lirr.now)
            assertTrue(plan.trains.isNotEmpty())
            assertTrue(plan.trains.all { it.route == "PJ" })
            assertTrue(plan.trains.all { it.to == "hun" && it.arrives > it.leaves })
        }
    }

    @Test
    fun alertsReachTheirStationsInTheMtasOwnWords() {
        val (alerts, built) = lirr.alerts()
        assertTrue(alerts.all.isNotEmpty())
        // Delays on the Ronkonkoma Branch name the line and no stop: every station on it has them.
        val delays = alerts.all.first { it.id.endsWith("279137:26") }
        assertFalse(delays.notice)
        assertEquals(setOf("RK"), delays.lines)
        assertTrue(alerts.at(lirr.station("Ronkonkoma"), built).any { it.id == delays.id })
        assertTrue(alerts.at(lirr.station("Huntington"), built).none { it.id == delays.id })
        // Skipped stops are named by stop: the ids of the schedule come out as platforms.
        val skips = alerts.all.first { it.id.endsWith("36837") }
        assertTrue("hol" in skips.stops)
        assertTrue(skips.appliesTo(lirr.station("Hollis")))
        assertFalse(skips.appliesTo(lirr.station("Huntington")))
    }

    @Test
    fun theBranchesCanBeSearchedByName() {
        val babylon = lirr.catalog.stations.filter { "BA" in it.routes }.map { it.id }.toSet()
        assertEquals(babylon, lirr.catalog.search.search("babylon line").map { it.id }.toSet())
        assertTrue(lirr.catalog.search.search("ronkonkoma").any { "RK" in it.routes })
    }
}

/** Metro-North, on the capture of 4 December 2026 at 03:56:52 UTC. */
class MetroNorthTest {
    private val mnr = Capture(MetroNorth)

    @Test
    fun theHubIsGrandCentral() {
        val hub = mnr.catalog.stop(mnr.catalog.feedStops.getValue("1"))!!.first
        assertEquals("Grand Central", hub.name)
    }

    @Test
    fun everyTripIsKeptWithASideWorkedOutFromItsStops() {
        assertEquals(85, mnr.raw().size)
        assertEquals(85, mnr.feed.trips.size)
        // The side is a letter on every stop, the same for the whole trip, and N where the train ends nearer Grand Central.
        val hub = mnr.catalog.stop(mnr.catalog.feedStops.getValue("1"))!!.first
        mnr.feed.trips.forEach { trip ->
            assertEquals(1, trip.stops.map { it.stopId.last() }.toSet().size)
            fun away(i: Int) = mnr.catalog.stop(trip.stops[i].stopId.dropLast(1))!!.first.metersTo(hub.lat, hub.lon)
            val toward = away(trip.stops.lastIndex) < away(0)
            assertEquals(if (toward) 'N' else 'S', trip.stops.first().stopId.last())
        }
    }

    @Test
    fun aBoardAtTheCaptureIsWhatTheTripsSay() {
        // Trains that end at Grand Central are not waited for there.
        assertEquals(emptyList(), mnr.next("Grand Central", Direction.NORTH))
        assertEquals(listOf("HU" to 1, "HU" to 29, "NH" to 31, "HA" to 33), mnr.next("Grand Central", Direction.SOUTH))
        assertEquals(listOf("NH" to 0, "NH" to 61, "NH" to 68, "NH" to 98), mnr.next("Stamford", Direction.NORTH))
        assertEquals(listOf("NC" to 1, "NH" to 33, "NH" to 79, "NC" to 83), mnr.next("Stamford", Direction.SOUTH))
        assertEquals(listOf("HA" to 14, "HA" to 18, "HA" to 73, "HA" to 77), mnr.next("White Plains", Direction.NORTH))
        assertEquals(listOf("HA" to 28, "HA" to 31, "HA" to 49, "HA" to 85), mnr.next("White Plains", Direction.SOUTH))
    }

    @Test
    fun aTripWithOneStopLeftIsDroppedAndOneWithNoRouteToo() {
        val catalog = Catalog(
            listOf(
                Station("c", "Hub", lat = 40.0, lon = -73.0, platforms = listOf(com.gios.brightnycsubwaylite.data.Platform("c.h"))),
                Station("n", "Near", lat = 40.1, lon = -73.0, platforms = listOf(com.gios.brightnycsubwaylite.data.Platform("n.h"))),
                Station("f", "Far", lat = 41.0, lon = -73.0, platforms = listOf(com.gios.brightnycsubwaylite.data.Platform("f.h"))),
            ),
        )
        val rewrite = TowardTheHub(mapOf("1" to "HU"), mapOf("0" to "c.h", "1" to "n.h", "2" to "f.h"), catalog, "0")
        fun stop(id: String, at: Long = 100) = GtfsRealtime.RawStop(id, at, departsOnly = false, skipped = false)
        fun trip(vararg stops: GtfsRealtime.RawStop, route: String = "1") = GtfsRealtime.RawTrip("t", route, null, false, true, stops.toList())
        assertEquals(listOf("n.hN", "c.hN"), rewrite.rewrite(trip(stop("1"), stop("0")))?.stops?.map { it.stopId })
        assertEquals(listOf("c.hS", "f.hS"), rewrite.rewrite(trip(stop("0"), stop("2")))?.stops?.map { it.stopId })
        assertNull(rewrite.rewrite(trip(stop("2"))))
        assertNull(rewrite.rewrite(trip(stop("2"), stop("9"))))
        assertNull(rewrite.rewrite(trip(stop("0"), stop("2"), route = "7")))
    }

    @Test
    fun aTrainCanBeFollowedAndADirectTrainFound() {
        inCity(MetroNorth) {
            val trip = mnr.feed.trips.first { it.stops.size >= 5 }
            val train = assertNotNull(Train.find(mnr.slug, mnr.feed, trip.id, mnr.catalog))
            assertTrue(train.stops.size >= 5)
            val plan = Planner.plan(mnr.station("White Plains"), mnr.station("Grand Central"), mnr.catalog, mapOf(mnr.slug to mnr.feed), mnr.now)
            assertTrue(plan.trains.isNotEmpty())
            assertTrue(plan.trains.all { it.route == "HA" && it.to == "0ny" && it.arrives > it.leaves })
        }
    }

    @Test
    fun alertsReachTheirStations() {
        val (alerts, built) = mnr.alerts()
        assertTrue(alerts.all.isNotEmpty())
        val closed = alerts.all.first { it.id.endsWith("33265") }
        assertTrue(alerts.at(mnr.station("Botanical Garden"), built).any { it.id == closed.id })
        assertTrue(alerts.at(mnr.station("Stamford"), built).none { it.id == closed.id })
        // A whole-line notice reaches every station on the lines it names.
        val weekend = alerts.all.first { it.id.endsWith("36477") }
        assertTrue(weekend.lines.containsAll(listOf("HU", "HA", "NH")))
        assertTrue(weekend.appliesTo(mnr.station("White Plains")))
        // Ansonia is on the Waterbury Branch, which that notice does not name.
        assertFalse(weekend.appliesTo(mnr.station("Ansonia")))
    }

    @Test
    fun theLinesCanBeSearchedByName() {
        val hudson = mnr.catalog.stations.filter { "HU" in it.routes }.map { it.id }.toSet()
        assertEquals(hudson, mnr.catalog.search.search("hudson line").map { it.id }.toSet())
    }
}

/** Metro Transit's light rail, on the capture of 4 December 2026 at 03:56:38 UTC. */
class MinneapolisTest {
    private val msp = Capture(Minneapolis)

    @Test
    fun onlyTheRailIsKept() {
        val raw = msp.raw()
        assertEquals(54, raw.size)
        assertEquals(14, raw.count { it.route in msp.catalog.feedRoutes })
        assertEquals(14, msp.feed.trips.size)
        assertEquals(setOf("B", "G"), msp.feed.trips.map { it.route }.toSet())
        assertTrue(msp.feed.trips.all { it.assigned })
    }

    @Test
    fun aCanceledBusIsDropped() {
        val canceled = msp.raw().filter { it.canceled }
        assertTrue(canceled.isNotEmpty())
        assertTrue(msp.feed.trips.none { trip -> canceled.any { it.id == trip.id } })
    }

    @Test
    fun aBoardAtTheCaptureIsWhatTheFeedSays() {
        assertEquals(listOf("B" to 3, "B" to 17), msp.next("Cedar Riverside Station", Direction.NORTH))
        assertEquals(listOf("B" to 13, "B" to 26), msp.next("Cedar Riverside Station", Direction.SOUTH))
        assertEquals(listOf("B" to 12, "G" to 32), msp.next("Nicollet Mall Station", Direction.NORTH))
        assertEquals(listOf("G" to 2, "B" to 4, "G" to 16, "B" to 22), msp.next("Nicollet Mall Station", Direction.SOUTH))
        assertEquals(listOf("G" to 1, "G" to 9, "G" to 22, "G" to 34), msp.next("Western Ave Station", Direction.SOUTH))
        assertEquals(emptyList(), msp.next("Western Ave Station", Direction.NORTH))
    }

    @Test
    fun aTrainInTheMiddleOfItsRunIsNotSaidToHaveNotLeft() {
        // The feed sends a time to leave every stop and none to arrive; that is no train waiting to set out.
        val raw = GtfsRealtime.parse(File("src/test/resources/cities/msp/tripupdates.pb").readBytes()) { trip ->
            GtfsRealtime.Trip(trip.route, trip.stops.map { GtfsRealtime.StopTime(it.stopId, it.time, it.departsOnly) }, true, trip.id)
        }
        val rail = raw.trips.filter { it.route in msp.catalog.feedRoutes }
        assertEquals(14, rail.size)
        assertTrue(rail.all { it.stops.first().departsOnly }, "the feed sends departures only")
        inCity(Minneapolis) {
            msp.feed.trips.forEach { trip ->
                assertTrue(trip.stops.none { it.departsOnly })
                val train = Train.of(msp.slug, msp.feed, trip, msp.catalog)
                assertFalse(train.starting, trip.id)
                val sighting = train.seenFrom(train.stops.last().platform, msp.now)
                assertFalse(sighting is Sighting.Starting, sighting.toString())
            }
        }
    }

    @Test
    fun aDirectTrainIsFound() {
        inCity(Minneapolis) {
            val plan = Planner.plan(msp.station("Nicollet Mall Station"), msp.station("Western Ave Station"), msp.catalog, mapOf(msp.slug to msp.feed), msp.now)
            assertTrue(plan.trains.isNotEmpty())
            assertTrue(plan.trains.all { it.route == "G" && it.arrives > it.leaves })
        }
    }

    @Test
    fun alertsAboutBusesReachNoStationAndOnesAboutTheStationsDo() {
        val (alerts, built) = msp.alerts()
        assertEquals(1, alerts.all.size)
        val elevator = alerts.all.single()
        assertTrue(elevator.notice)
        assertEquals(listOf(elevator.id), alerts.at(msp.station("Franklin Ave Station"), built).map { it.id })
        assertTrue(msp.catalog.stations.filter { it.name != "Franklin Ave Station" }.none { alerts.at(it, built).isNotEmpty() })
    }

    @Test
    fun theLinesCanBeSearchedByColor() {
        val blue = msp.catalog.stations.filter { "B" in it.routes }.map { it.id }.toSet()
        assertEquals(blue, msp.catalog.search.search("blue line").map { it.id }.toSet())
    }
}

/** The picker, in the order riders see it. */
class CityListTest {
    @Test
    fun theCitiesAreInPickerOrder() {
        assertEquals(listOf("nyc", "lirr", "mnr", "path", "boston", "bart", "msp", "phl"), Cities.all.map { it.id })
        assertEquals(
            listOf(
                "New York" to "Subway", "New York" to "LIRR", "New York" to "Metro-North", "New York" to "PATH",
                "Boston" to "The T", "Bay Area" to "BART", "Minneapolis" to "Light rail", "Philadelphia" to "Regional Rail",
            ),
            Cities.all.map { it.place to it.system },
        )
        assertEquals(
            listOf("NYC Subway", "LIRR", "Metro-North", "PATH", "Boston T", "BART", "Minneapolis Metro", "Regional Rail"),
            Cities.all.map { it.title },
        )
        assertEquals(
            listOf("The MTA", "The LIRR", "Metro-North", "The Port Authority", "The MBTA", "BART", "Metro Transit", "SEPTA"),
            Cities.all.map { it.agency },
        )
        assertEquals("Regional Rail only. No live times for the L, B or trolleys.", Cities.byId("phl")?.note)
        assertEquals(listOf("phl"), Cities.all.filter { it.note != null }.map { it.id })
    }

    @Test
    fun everyCitysFeedsAreItsOwn() {
        assertEquals("https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/lirr%2Fgtfs-lirr", LongIsland.url("lirr"))
        assertEquals("https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/camsys%2Flirr-alerts", LongIsland.alertsUrl)
        assertEquals("https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/mnr%2Fgtfs-mnr", MetroNorth.url("mnr"))
        assertEquals("https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/camsys%2Fmnr-alerts", MetroNorth.alertsUrl)
        assertEquals("https://svc.metrotransit.org/mtgtfs/tripupdates.pb", Minneapolis.url("msp"))
        assertEquals("https://svc.metrotransit.org/mtgtfs/alerts.pb", Minneapolis.alertsUrl)
    }
}
