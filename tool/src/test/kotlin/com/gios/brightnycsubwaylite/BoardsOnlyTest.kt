package com.gios.brightnycsubwaylite

import com.gios.brightnycsubwaylite.data.Alerts
import com.gios.brightnycsubwaylite.data.Arrival
import com.gios.brightnycsubwaylite.data.BoardJson
import com.gios.brightnycsubwaylite.data.BoardRow
import com.gios.brightnycsubwaylite.data.ArrivalsRepository
import com.gios.brightnycsubwaylite.data.Bart
import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.City
import com.gios.brightnycsubwaylite.data.Direction
import com.gios.brightnycsubwaylite.data.Directions
import com.gios.brightnycsubwaylite.data.GtfsRealtime
import com.gios.brightnycsubwaylite.data.Minneapolis
import com.gios.brightnycsubwaylite.data.Path
import com.gios.brightnycsubwaylite.data.Philadelphia
import com.gios.brightnycsubwaylite.data.Station
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The saved responses of the three board sources, and what the reference reader gives for them. */
private class BoardCapture(val city: City) {
    val catalog: Catalog = Catalog.parse(File("src/main/assets/${city.asset}").readText())
    private val dir = "src/test/resources/cities/${city.id}"

    fun text(file: String) = File("$dir/$file").readText()

    fun station(name: String): Station = catalog.stations.first { it.name == name }

    /** The rows the reference reader (tool/scripts/boards_json.py) gives for a station, and the time it reads the answer at. */
    fun expected(name: String): Pair<List<String>, Long> {
        val all = Json.parseToJsonElement(File("src/test/resources/cities/boards-expected.json").readText()).jsonObject
        val entry = all.getValue(city.id).jsonObject.getValue(name).jsonObject
        val rows = entry.getValue("rows").jsonArray.map { row ->
            val r = row.jsonArray
            listOf(r[0], r[1], r[2], r[3], r[4], r[5]).joinToString("|") { it.jsonPrimitive.content }
        }
        return rows.sorted() to entry.getValue("now").jsonPrimitive.content.toLong()
    }
}

private fun List<BoardRow>.forPlatforms(station: Station): List<String> {
    val platforms = station.platforms.map { it.stop }.toSet()
    return filter { it.platform in platforms }.map { "${it.platform}|${it.side}|${it.label}|${it.destination}|${it.epoch}|${it.trainId}" }.sorted()
}

class BoardReadersTest {
    private val path = BoardCapture(Path)
    private val phl = BoardCapture(Philadelphia)
    private val bart = BoardCapture(Bart)

    private fun phlReply(station: String): Pair<String, String> {
        val apiName = phl.catalog.feedStops.entries.first { it.value == phl.station(station).platforms.single().stop }.key
        val all = Json.parseToJsonElement(phl.text("arrivals-all.json")).jsonObject
        return apiName to all.getValue(apiName).toString()
    }

    @Test
    fun pathGivesWhatTheReferenceReaderGives() {
        val (rows, at) = BoardJson.path(path.text("ridepath.json"), path.catalog)
        listOf("Journal Square", "Hoboken", "14th Street").forEach { name ->
            val (expected, now) = path.expected(name)
            assertEquals(expected, rows.forPlatforms(path.station(name)), name)
            assertTrue(expected.isNotEmpty(), name)
            // The answer is as old as its newest message.
            assertEquals(now, at, name)
        }
    }

    @Test
    fun theSecondsToGoCountFromTheMessagesOwnTime() {
        val (rows, at) = BoardJson.path(path.text("ridepath.json"), path.catalog)
        // Counted from now they would all be a minute or so later.
        val first = rows.filter { it.platform == "jsq" && it.side == 'N' }.minBy { it.epoch }
        val message = Json.parseToJsonElement(path.text("ridepath.json")).jsonObject.getValue("results").jsonArray
            .first { it.jsonObject.getValue("consideredStation").jsonPrimitive.content == "JSQ" }.jsonObject
            .getValue("destinations").jsonArray.first { it.jsonObject.getValue("label").jsonPrimitive.content == "ToNY" }
            .jsonObject.getValue("messages").jsonArray.first().jsonObject
        val sent = java.time.OffsetDateTime.parse(message.getValue("lastUpdated").jsonPrimitive.content).toEpochSecond()
        assertEquals(sent + message.getValue("secondsToArrival").jsonPrimitive.content.toLong(), first.epoch)
        assertTrue(at!! >= sent)
    }

    @Test
    fun theTwoColorLineAndTheLineThatChangesAtTheLastStationAreTold() {
        val (rows, _) = BoardJson.path(path.text("ridepath.json"), path.catalog)
        assertTrue(rows.any { it.label == "JH" })
        assertTrue(rows.any { it.label == "NW" })
        // 65C100 is Hoboken-World Trade Center, except when it is bound for 33rd Street.
        assertTrue(rows.filter { it.platform == "hob" && it.side == 'N' }.any { it.label == "HW" })
    }

    @Test
    fun septaGivesWhatTheReferenceReaderGives() {
        listOf("Suburban Station", "Paoli", "Lansdale").forEach { name ->
            val (apiName, reply) = phlReply(name)
            val (rows, at) = BoardJson.septa(reply, apiName, phl.catalog)
            val (expected, now) = phl.expected(name)
            assertEquals(expected, rows.forPlatforms(phl.station(name)), name)
            assertEquals(now, at, name)
        }
    }

    @Test
    fun septaTimesAreEasternWhateverTheZoneOfThePhone() {
        val (apiName, reply) = phlReply("Suburban Station")
        val (expected, _) = phl.expected("Suburban Station")
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Auckland"))
            assertEquals(expected, BoardJson.septa(reply, apiName, phl.catalog).first.forPlatforms(phl.station("Suburban Station")))
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun theMinutesLateAreAddedToTheScheduledTime() {
        val (apiName, _) = phlReply("Paoli")
        fun train(status: String) =
            """{"direction":"S","train_id":"7","destination":"Malvern","line":"Paoli/Thorndale","status":"$status","depart_time":"2026-12-03 23:30:00.000"}"""
        fun epoch(status: String): Long {
            val text = """{"Paoli Departures: December 4, 2026, 4:12 am": [{"Southbound":[${train(status)}]},[]]}"""
            return BoardJson.septa(text, apiName, phl.catalog).first.single().epoch
        }
        assertEquals(1_796_358_600L, epoch("On Time"))
        assertEquals(1_796_358_600L + 7 * 60, epoch("7 min"))
        // What is not a number of minutes is no delay known.
        assertEquals(1_796_358_600L, epoch("Cancelled"))
    }

    @Test
    fun anEmptySideIsNotAnErrorAndAnErrorIsNotAnEmptyBoard() {
        val (apiName, _) = phlReply("Paoli")
        val empty = """{"Paoli Departures: December 4, 2026, 4:12 am": [[], []]}"""
        assertEquals(emptyList(), BoardJson.septa(empty, apiName, phl.catalog).first)
        assertFailsBad { BoardJson.septa("""{"error": "An invalid parameter was used."}""", apiName, phl.catalog) }
        assertFailsBad { BoardJson.septa("<html>sign in</html>", apiName, phl.catalog) }
    }

    @Test
    fun bartGivesWhatTheReferenceReaderGives() {
        val (rows, at) = BoardJson.bart(bart.text("etd-all.json"), bart.catalog)
        listOf("Embarcadero", "MacArthur", "Downtown Berkeley").forEach { name ->
            val (expected, now) = bart.expected(name)
            assertEquals(expected, rows.forPlatforms(bart.station(name)), name)
            assertEquals(now, at, name)
        }
    }

    @Test
    fun bartNamesThePlatformByLineWhereAStationHasTwoAndSouthIsN() {
        val (rows, _) = BoardJson.bart(bart.text("etd-all.json"), bart.catalog)
        val macArthur = rows.filter { it.platform.startsWith("mcar.") }
        assertEquals(setOf("mcar.RO", "mcar.Y"), macArthur.map { it.platform }.toSet())
        assertTrue(macArthur.all { (it.platform == "mcar.Y") == (it.label == "Y") })
        val embarcadero = rows.filter { it.platform == "embr.RYGB" }
        assertTrue(embarcadero.any { it.side == 'N' } && embarcadero.any { it.side == 'S' })
    }

    @Test
    fun aLeavingTrainIsDueNowAndAnAnswerThatIsNoBoardIsRefused() {
        val text = """{"root":{"date":"12/03/2026","time":"08:06:32 PM PST","station":[{"name":"Embarcadero","abbr":"EMBR","etd":[{"destination":"Richmond","abbreviation":"RICH","estimate":[{"minutes":"Leaving","direction":"North","color":"RED"}]}]}]}}"""
        val (rows, at) = BoardJson.bart(text, bart.catalog)
        assertEquals(at, rows.single().epoch)
        assertFailsBad { BoardJson.bart("Invalid key", bart.catalog) }
        assertFailsBad { BoardJson.path("""{"oops": 1}""", path.catalog) }
    }

    private fun assertFailsBad(block: () -> Unit) {
        val failed = runCatching(block).exceptionOrNull()
        assertTrue(failed is GtfsRealtime.BadFeed, failed.toString())
    }
}

/** A train that ends at a station is not listed there, and one that goes on is named for where it ends. */
class BoardRowsTest {
    private val path = BoardCapture(Path)
    private val phl = BoardCapture(Philadelphia)
    private val bart = BoardCapture(Bart)

    private fun arrivals(city: City, capture: BoardCapture, station: String, text: String, now: Long): List<Arrival> = inCity(city) {
        val feed = city.readFeed(city.slugsFor(capture.station(station)).single(), text.toByteArray(), capture.catalog, now)
        Directions.arrivals(capture.station(station), capture.catalog, mapOf(city.slugsFor(capture.station(station)).single() to feed), now)
    }

    @Test
    fun aPathTrainThatEndsHereIsNotListed() {
        val at = 1_796_356_000L
        val ts = "2026-12-04T03:46:40.000000+00:00"
        fun message(target: String, head: String) =
            """{"target":"$target","headSign":"$head","lineColor":"D93A30","secondsToArrival":"300","arrivalTimeMessage":"5 min","lastUpdated":"$ts"}"""
        val text = """{"results":[{"consideredStation":"JSQ","destinations":[{"label":"ToNY","messages":[${message("JSQ", "Journal Square")},${message("WTC", "World Trade Center")}]}]}]}"""
        val shown = arrivals(Path, path, "Journal Square", text, at)
        assertEquals(listOf("World Trade Center"), shown.map { it.destination })
        assertEquals(listOf(Direction.NORTH), shown.map { it.direction })
        // The platform's own sign is the heading where it has one.
        assertEquals("New York", shown.single().heading)
    }

    @Test
    fun aHeadingIsTheSignOrElseTheDestinationWhole() {
        val city = Path
        val catalog = Catalog(emptyList())
        val signed = com.gios.brightnycsubwaylite.data.Platform("a.X", name = "A", n = "New York", s = "")
        val station = Station("a", "A", platforms = listOf(signed))
        val at = 1_796_356_000L
        fun trip(side: Char) = GtfsRealtime.Trip(
            "X", listOf(GtfsRealtime.StopTime("a.X$side", at + 300)), id = "", destination = "Far Away via Somewhere",
        )
        val feed = GtfsRealtime.Feed(at, listOf(trip('N'), trip('S')))
        val shown = inCity(city) { Directions.arrivals(station, catalog, mapOf("path" to feed), at) }
        assertEquals("New York", shown.first { it.direction == Direction.NORTH }.heading)
        assertEquals("Far Away via Somewhere", shown.first { it.direction == Direction.SOUTH }.heading)
        assertTrue(shown.all { it.destination == "Far Away via Somewhere" })
    }

    @Test
    fun aSeptaTrainThatEndsHereIsNotListedAndOneThatGoesOnIsNamedForWhereItEnds() {
        val key = "Paoli Departures: December 4, 2026, 4:12 am"
        fun train(destination: String, id: String) =
            """{"direction":"S","path":"R5","train_id":"$id","origin":"Temple U","destination":"$destination","line":"Paoli/Thorndale","status":"On Time","depart_time":"2026-12-03 23:30:00.000"}"""
        val text = """{"$key": [{"Southbound":[${train("Paoli", "1")},${train("Malvern", "2")}]},[]]}"""
        val shown = arrivals(Philadelphia, phl, "Paoli", text, 1_796_358_000L)
        assertEquals(listOf("Malvern"), shown.map { it.destination })
        assertEquals(phl.station("Paoli").platforms.single().s.ifEmpty { "Malvern" }, shown.single().heading)
    }

    @Test
    fun aBartTrainThatEndsHereIsNotListed() {
        fun etd(destination: String, abbr: String) =
            """{"destination":"$destination","abbreviation":"$abbr","estimate":[{"minutes":"4","platform":"1","direction":"North","color":"RED"}]}"""
        val text = """{"root":{"date":"12/03/2026","time":"08:06:32 PM PST","station":[{"name":"Embarcadero","abbr":"EMBR","etd":[${etd("Embarcadero", "EMBR")},${etd("Richmond", "RICH")}]}]}}"""
        val shown = arrivals(Bart, bart, "Embarcadero", text, 1_796_357_192L)
        assertEquals(listOf("Richmond"), shown.map { it.destination })
    }

    @Test
    fun newYorksFeedsAreReadAsTheyWere() {
        // A trip has no destination of its own unless a board gave it one.
        assertTrue(Fixtures.lFeed.trips.all { it.destination == null && it.endsAt == null })
    }
}

/** What a station board cannot do, and what it can. */
class BoardsOnlyCitiesTest {
    private val path = BoardCapture(Path)
    private val phl = BoardCapture(Philadelphia)
    private val bart = BoardCapture(Bart)

    @Test
    fun thoseThreeCitiesFollowNoTrains() {
        assertEquals(listOf("path", "bart", "phl"), Cities.all.filter { it.boardsOnly }.map { it.id })
        Cities.all.forEach { assertEquals(!it.boardsOnly, it.followsTrains, it.id) }
    }

    @Test
    fun aRowOnABoardOffersNoTrainPage() {
        val (rows, at) = BoardJson.septa(
            Json.parseToJsonElement(phl.text("arrivals-all.json")).jsonObject.getValue("Suburban Station").toString(),
            "Suburban Station", phl.catalog,
        )
        val feed = BoardJson.feed(rows, at!!)
        val shown = inCity(Philadelphia) {
            Directions.arrivals(phl.station("Suburban Station"), phl.catalog, mapOf("phl-suburban-station" to feed), at)
        }
        assertTrue(shown.isNotEmpty())
        // Each row has its train's number, which a trip would be found by. It is not offered.
        assertTrue(shown.all { it.trip.isNotEmpty() && it.feed.isNotEmpty() })
        assertEquals(emptyList(), com.gios.brightnycsubwaylite.TrainRef.of(shown, Philadelphia))
        // New York's are, from the same rows.
        assertEquals(shown.size, com.gios.brightnycsubwaylite.TrainRef.of(shown, com.gios.brightnycsubwaylite.data.NewYork).size)
    }

    @Test
    fun aPlatformHasItsLinesAndTheStationIsFound() {
        assertTrue(phl.catalog.search.search("paoli").any { it.name == "Paoli" })
        assertTrue(bart.catalog.search.search("embarcadero").any { it.id == "EMBR" })
        assertTrue(path.catalog.search.search("hoboken").any { it.name == "Hoboken" })
    }

    @Test
    fun aPhiladelphiaStationHasItsOwnFeedAndItsAddressKeepsItsSpaces() {
        val market = phl.catalog.stop(phl.catalog.feedStops.getValue("Market East"))!!.first
        val slug = Philadelphia.slugsFor(market).single()
        assertEquals("phl-" + market.platforms.single().stop, slug)
        assertTrue(Philadelphia.owns(slug))
        assertFalse(Philadelphia.owns("boston"))
        assertEquals(Philadelphia, Cities.owning(slug))
        assertEquals("https://www3.septa.org/api/Arrivals/index.php?station=Market%20East&results=10", Philadelphia.url(slug, phl.catalog))
        val thirtieth = phl.catalog.stations.first { it.name == "30th Street Station" }
        assertEquals(
            "https://www3.septa.org/api/Arrivals/index.php?station=30th%20Street%20Station&results=10",
            Philadelphia.url(Philadelphia.slugsFor(thirtieth).single(), phl.catalog),
        )
        // Nothing but a space is spelled differently.
        assertEquals("Chestnut%20H%20East", Philadelphia.encode("Chestnut H East"))
        assertEquals("Fox%20Chase", Philadelphia.encode("Fox Chase"))
    }

    @Test
    fun theSourcesAreAskedForJsonAndTheAlertsForTheirOwnKind() {
        assertEquals("application/json", Path.feedAccept)
        assertEquals("application/json", Path.alertsAccept)
        assertEquals("application/json", Bart.feedAccept)
        assertEquals("application/x-protobuf", Bart.alertsAccept)
        assertEquals("application/json", Philadelphia.feedAccept)
        assertEquals("application/x-protobuf", Philadelphia.alertsAccept)
        // Metro Transit refuses a request that names protobuf (406 on the live server, 2026-12-04).
        assertEquals("*/*", Minneapolis.feedAccept)
        assertEquals("*/*", Minneapolis.alertsAccept)
        assertTrue(Bart.url("bart").startsWith("https://api.bart.gov/api/etd.aspx?cmd=etd&orig=ALL&json=y&key="))
        assertEquals("https://www.panynj.gov/bin/portauthority/ridepath.json", Path.url("path"))
    }

    @Test
    fun theRepositoryFetchesAndBuildsABoard() {
        var asked = ""
        val reply = Json.parseToJsonElement(phl.text("arrivals-all.json")).jsonObject.getValue("Suburban Station").toString()
        val (_, now) = phl.expected("Suburban Station")
        val repo = ArrivalsRepository(
            download = { url -> asked = url; reply.toByteArray() },
            clock = { now + 5 },
            dispatcher = Dispatchers.Unconfined,
            city = Philadelphia,
        )
        val board = inCity(Philadelphia) { runBlocking { repo.board(phl.station("Suburban Station"), phl.catalog) } }
        assertEquals("https://www3.septa.org/api/Arrivals/index.php?station=Suburban%20Station&results=10", asked)
        assertFalse(board.failed)
        assertTrue(board.arrivals.isNotEmpty())
        // How old the board is comes from the reply's own time.
        assertEquals(now, board.asOf)
    }

    @Test
    fun anUnreadableAnswerIsAFailedDownloadAndNotAnEmptyBoard() {
        val repo = ArrivalsRepository(download = { "<html>captive portal</html>".toByteArray() }, clock = { 1_796_358_000L }, dispatcher = Dispatchers.Unconfined, city = Path)
        val board = inCity(Path) { runBlocking { repo.board(path.station("Hoboken"), path.catalog) } }
        assertTrue(board.failed)
    }

    @Test
    fun whenAnAnswerHasNoTimeItIsDatedByWhenItCame() {
        val text = """{"results":[{"consideredStation":"HOB","destinations":[]}]}"""
        val feed = Path.readFeed("path", text.toByteArray(), path.catalog, now = 1_796_358_123L)
        assertEquals(1_796_358_123L, feed.timestamp)
    }
}

/** PATH's and the other boards' alerts. */
class BoardAlertsTest {
    private val path = BoardCapture(Path)
    private val phl = BoardCapture(Philadelphia)
    private val bart = BoardCapture(Bart)
    private val now = 1_796_356_100L

    @Test
    fun pathsClosedAdvisoriesAreNone() {
        val alerts = Path.readAlerts(path.text("alerts.json").toByteArray(), now, path.catalog)
        assertTrue(alerts.all.isEmpty())
    }

    @Test
    fun anOpenAdvisoryIsAboutTheStationsItNamesAndOtherwiseTheWholeSystem() {
        fun advisory(id: Int, subject: String) =
            """{"messageid":$id,"sentdate2":"/Date(1796356000000)/","Subject":"$subject","SentMessage":"","state":"Open"}"""
        val text = "[" + advisory(1, "Delays at Hoboken and Journal Square") + "," + advisory(2, "9 St Station closed overnight") + "," + advisory(3, "PATH is running a weekend schedule") + "]"
        val alerts = Path.readAlerts(text.toByteArray(), now, path.catalog)
        fun at(name: String) = alerts.at(path.station(name), now).map { it.id }.sorted()
        assertEquals(listOf("1", "3"), at("Hoboken"))
        assertEquals(listOf("1", "3"), at("Journal Square"))
        assertEquals(listOf("2", "3"), at("9th Street"))
        assertEquals(listOf("3"), at("Newark"))
    }

    @Test
    fun anAnswerThatIsNotAListGivesNothingNotSomethingWrong() {
        listOf("""{"status":"Success","data":[]}""", "not json", "[1, \"two\", null]", """[{"Subject":"x"}]""").forEach { text ->
            val alerts = Path.readAlerts(text.toByteArray(), now, path.catalog)
            assertTrue(alerts.all.size <= 1, text)
        }
        assertTrue(Path.readAlerts("not json".toByteArray(), now, path.catalog).all.isEmpty())
    }

    @Test
    fun septasAlertsAreAboutTheirLinesAndBartsAreNone() {
        val bytes = File("src/test/resources/cities/phl/alerts.pb").readBytes()
        val feed = GtfsRealtime.alerts(bytes, 0, Long.MAX_VALUE, standard = true)
        val alerts = Alerts.from(feed, feed.timestamp, Philadelphia.alertReading(phl.catalog))
        val delays = alerts.all.first { it.id == "139573" }
        assertEquals(setOf("MED"), delays.lines)
        assertTrue(delays.appliesTo(phl.station("Media")))
        assertFalse(delays.appliesTo(phl.station("Paoli")))
        // A trip cancellation names no line and is about no station.
        assertTrue(alerts.all.none { it.id.startsWith("TU") })

        val bart = Bart.readAlerts(File("src/test/resources/cities/bart/alerts.pb").readBytes(), now, bart.catalog)
        assertTrue(bart.all.isEmpty())
    }
}
