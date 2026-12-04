package com.gios.brightnycsubwaylite.data

/**
 * One rail system the tool shows. Everything the engine takes for granted about New York
 * (which feed a line rides in, what the feeds' ids look like, how a direction is named) is
 * a question put to the city, and the answers that differ from New York's are written here
 * and nowhere else.
 *
 * The engine is not told which city it is working for. There is one [Cities.current] for
 * the whole process, and the global objects the engine calls ([Feeds], [Routes],
 * [Directions]) answer for it. A city's own feed is rewritten into the shape the engine
 * already reads as it is read: a stop id is a platform of the station file and one letter, N
 * or S, and a trip's route is a label the station file uses. See [tripRewrite].
 */
abstract class City {
    /** What is saved on the phone to say which city this is. It never changes. */
    abstract val id: String

    /** The picker's words: the place, then the system in smaller type beside it. */
    abstract val place: String
    abstract val system: String

    /** An optional line of its own under the place and system. */
    open val note: String? = null

    /** What Home says at the top. */
    abstract val title: String

    /** Who runs it, ready to start a sentence. */
    abstract val agency: String

    /** The station file, in the tool's assets. */
    abstract val asset: String

    /**
     * Every name a feed of this city is fetched by. A name is kept inside a saved ride, so
     * it must be one no other city uses.
     */
    abstract val slugs: List<String>

    /** Every feed that can carry a train for [station]. */
    abstract fun slugsFor(station: Station): List<String>

    /** The feeds a line at one platform rides in, with the platform's [stop] for the lines that need it told apart. */
    abstract fun slugsForRoute(route: String, stop: String): List<String>

    /** Where the feed fetched as [slug] is. */
    abstract fun url(slug: String): String

    /** Where it is, for a city whose address for a feed needs the station file. */
    open fun url(slug: String, catalog: Catalog?): String = url(slug)

    /** True for a name this city fetches a feed by. Where a city has a feed for each station, that is more than [slugs] can list. */
    open fun owns(slug: String): Boolean = slug in slugs

    /** What the feed's server is asked for, and what the alerts' is. */
    open val feedAccept: String get() = PROTOBUF
    open val alertsAccept: String get() = PROTOBUF

    /**
     * True for a city that is station boards only. A station lists the next trains the same
     * way, and Home, Nearby, search, favorites and alerts all work, but there is no trip
     * behind a train on a board: it cannot be opened, there is no ride, and a station's page
     * has no trains from some other station to it.
     */
    open val boardsOnly: Boolean get() = false

    /** True where a train on a board can be opened and a ride followed: everywhere but a city of station boards only. */
    val followsTrains: Boolean get() = !boardsOnly

    /**
     * The feed, read from what the server sent for [slug]. [now] is the phone's clock, for a
     * source that does not date its answer. Most cities send GTFS-realtime, which is read
     * with this city's [tripRewrite]; a city that sends something else reads it here.
     */
    open fun readFeed(slug: String, bytes: ByteArray, catalog: Catalog?, now: Long): GtfsRealtime.Feed {
        val rewrite = catalog?.let { tripRewrite(it) }
        check(rewrite != null || !needsCatalog) { "no station file to read the feed with" }
        return GtfsRealtime.parse(bytes, rewrite)
    }

    /** The alerts, read from what the server sent, as they are held [now]. Most cities send GTFS-realtime alerts. */
    open fun readAlerts(bytes: ByteArray, now: Long, catalog: Catalog): Alerts {
        val feed = GtfsRealtime.alerts(bytes, from = now, until = now + Alerts.KEEP_FOR, standard = standardAlerts)
        return Alerts.from(feed, checkedAt = now, reading = alertReading(catalog))
    }

    /** Where the service alerts are, or null for a city that has none to read. */
    open val alertsUrl: String? get() = null

    /** True when alerts carry the standard GTFS-realtime effect and not the MTA's own words. */
    open val standardAlerts: Boolean get() = false

    /**
     * True when a feed cannot be read before the station file has been, because the
     * rewrite looks things up in it.
     */
    open val needsCatalog: Boolean get() = false

    /** How a trip of this city's feed becomes one the engine reads, or null for a feed that already is. */
    open fun tripRewrite(catalog: Catalog): GtfsRealtime.TripRewrite? = null

    /** How an alert of this city becomes one to show. */
    open fun alertReading(catalog: Catalog): AlertReading = AlertReading { Alerts.fromMta(it) }

    /**
     * Line words for search that the labels do not say: "red" for the RL. By label. Only
     * where a line is called something other than the letters on its bullet.
     */
    open val lineWords: Map<String, List<String>> get() = emptyMap()

    /**
     * True for New York's way of naming where a train is heading: by borough, with
     * "Manhattan" for what goes in, the M turned round where it runs on the J's tracks,
     * and the first half of a name with a dash in it. Anywhere else a heading is the
     * platform's own sign, or the whole name of the train's last stop.
     */
    open val boroughHeadings: Boolean get() = false

    /**
     * True for the MTA's way of spelling lines: three shuttles drawn as one S, the Staten
     * Island Railway's SI and SS drawn as SIR, an X after a line for an express, which is
     * a diamond around the letter.
     */
    open val mtaRouteNames: Boolean get() = false

    /** True when a trip's id opens with the time it sets out ("095750_H..N21R"). See [Planner.setsOut]. */
    open val tripIdsStartAt: Boolean get() = false

    /** The feeds that call every train stopped on every download. See [Train]. */
    open val alwaysStopped: Set<String> get() = emptySet()

    /** The feeds that go on listing a trip no train took. See [Planner]. */
    open val keepsAnEmptyTrip: Set<String> get() = emptySet()

    /** The one feed whose last stop's time is not to be believed, if there is one. See [Train.of]. */
    open val railway: String? get() = null

    companion object {
        const val PROTOBUF = "application/x-protobuf"
        const val JSON = "application/json"

        /** For a server that refuses a request naming a type it does not list. */
        const val ANY = "*/*"
    }
}

/** Turns one alert of a city's feed into what is shown, or null for one that is not about this city's rail. */
fun interface AlertReading {
    fun read(alert: GtfsRealtime.Alert): ServiceAlert?
}

/** Every city, and the one the tool is working for now. */
object Cities {
    /** The cities in the order the picker lists them. */
    val all: List<City> = listOf(NewYork, LongIsland, MetroNorth, Path, Boston, Bart, Minneapolis, Philadelphia)

    /** New York, until the tool is told otherwise. Everything that does not ask is New York's. */
    @Volatile
    var current: City = NewYork

    fun byId(id: String?): City? = all.firstOrNull { it.id == id }

    /** The city that fetches a feed under [slug], or null for a name no city uses. */
    fun owning(slug: String): City? = all.firstOrNull { it.owns(slug) }
}

object NewYork : City() {
    override val id = "nyc"
    override val place = "New York"
    override val system = "Subway"
    override val title = "NYC Subway"
    override val agency = "The MTA"
    override val asset = "stations.json"

    override val slugs = listOf("gtfs", "gtfs-ace", "gtfs-bdfm", "gtfs-g", "gtfs-jz", "gtfs-l", "gtfs-nqrw", "gtfs-si")

    /**
     * The gateway treats "nyct/<slug>" as one path segment, so the slash has to stay
     * percent-encoded or the request is refused.
     */
    override fun url(slug: String) = "https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/nyct%2F$slug"

    override val alertsUrl get() = Feeds.ALERTS

    override fun slugsForRoute(route: String, stop: String): List<String> = when (route.uppercase()) {
        "1", "2", "3", "4", "5", "6", "7" -> listOf("gtfs")
        "A", "C", "E" -> listOf("gtfs-ace")
        "B", "D", "F", "M" -> listOf("gtfs-bdfm")
        "G" -> listOf("gtfs-g")
        "J", "Z" -> listOf("gtfs-jz")
        "N", "Q", "R", "W" -> listOf("gtfs-nqrw")
        "L" -> listOf("gtfs-l")
        "SIR" -> listOf("gtfs-si")
        // The 42 St shuttle rides in the numbered feed, Franklin Av with the B D F M and Rockaway Park with the A C E.
        "S" -> if (stop.firstOrNull()?.isDigit() == true) listOf("gtfs") else listOf("gtfs-ace", "gtfs-bdfm")
        else -> emptyList()
    }

    /**
     * The A C E and B D F M share so much track, and swap onto each other so often on
     * nights and weekends, that a station on one is always checked in both.
     */
    override fun slugsFor(station: Station): List<String> {
        val slugs = station.platforms
            .flatMap { p -> p.routes.flatMap { slugsForRoute(it, p.stop) } }
            .toMutableSet()
        if ("gtfs-ace" in slugs || "gtfs-bdfm" in slugs) {
            slugs += "gtfs-ace"
            slugs += "gtfs-bdfm"
        }
        return slugs.sorted()
    }

    override val boroughHeadings get() = true
    override val mtaRouteNames get() = true
    override val tripIdsStartAt get() = true

    /**
     * The lettered lines and the G call every train stopped on every download. On them the
     * word says nothing, and where the train is goes by the stop it names.
     */
    override val alwaysStopped = setOf("gtfs-ace", "gtfs-bdfm", "gtfs-g", "gtfs-jz", "gtfs-nqrw")

    /**
     * The numbered lines, the L and the railway keep an unfilled timetable slot, whole,
     * long after it was to set out. The lettered lines' feeds do not.
     */
    override val keepsAnEmptyTrip = setOf("gtfs", "gtfs-l", "gtfs-si")

    override val railway = "gtfs-si"
}

/**
 * A city whose trains are all in one feed, fetched under one name. The feed can hold more
 * than the city's rail (buses, other railroads), and what is kept is up to the rewrite,
 * which looks things up in the station file: so the file is read before any feed.
 */
abstract class OneFeedCity : City() {
    /** The one name the feed is fetched by. */
    abstract val slug: String

    /** Where the feed is. */
    abstract val feedUrl: String

    override val slugs: List<String> get() = listOf(slug)

    override fun url(slug: String) = feedUrl

    override fun slugsFor(station: Station): List<String> = slugs

    override fun slugsForRoute(route: String, stop: String): List<String> = if (route.isEmpty()) emptyList() else slugs

    override val needsCatalog get() = true
}

/**
 * The MBTA's Red, Orange, Blue and Green Lines and the Mattapan trolley. The whole system
 * is one feed with buses, commuter rail and ferries in it, and the rewrite keeps only what
 * the station file lists.
 */
object Boston : OneFeedCity() {
    override val id = "boston"
    override val place = "Boston"
    override val system = "The T"
    override val title = "Boston T"
    override val agency = "The MBTA"
    override val asset = "stations-boston.json"

    override val slug = "boston"
    override val feedUrl = "https://cdn.mbta.com/realtime/TripUpdates.pb"

    override val alertsUrl get() = "https://cdn.mbta.com/realtime/Alerts.pb"

    override val standardAlerts get() = true

    override fun tripRewrite(catalog: Catalog): GtfsRealtime.TripRewrite = LookupRewrite(catalog.feedRoutes, catalog.feedStops)

    override fun alertReading(catalog: Catalog): AlertReading = StandardAlerts(catalog)

    /** The colors riders call the lines by. The three Green Line branches and the E share one. */
    override val lineWords = mapOf(
        "RL" to listOf("red"),
        "OL" to listOf("orange"),
        "BL" to listOf("blue"),
        "B" to listOf("green"),
        "C" to listOf("green"),
        "D" to listOf("green"),
        "E" to listOf("green"),
        "M" to listOf("mattapan"),
    )
}

/** The MTA gateway, which serves the commuter railroads' feeds without a key. */
private const val MTA_GATEWAY = "https://api-endpoint.mta.info/Dataservice/mtagtfsfeeds/"

/**
 * The Long Island Rail Road. Its feed names a route and a direction on every trip, with
 * the schedule's own stop ids, and lists every stop to the terminal. Direction 1 is toward
 * New York. Its alerts are the MTA's own kind, with the ids of the schedule.
 */
object LongIsland : OneFeedCity() {
    override val id = "lirr"
    override val place = "New York"
    override val system = "LIRR"
    override val title = "LIRR"
    override val agency = "The LIRR"
    override val asset = "stations-lirr.json"

    override val slug = "lirr"
    override val feedUrl = MTA_GATEWAY + "lirr%2Fgtfs-lirr"

    override val alertsUrl get() = MTA_GATEWAY + "camsys%2Flirr-alerts"

    override fun tripRewrite(catalog: Catalog): GtfsRealtime.TripRewrite = LookupRewrite(catalog.feedRoutes, catalog.feedStops)

    override fun alertReading(catalog: Catalog): AlertReading = MappedMtaAlerts(catalog.feedRoutes, catalog.feedStops)

    /** The branches by the names riders say. */
    override val lineWords = mapOf(
        "BA" to listOf("babylon"),
        "HE" to listOf("hempstead"),
        "OB" to listOf("oyster bay"),
        "RK" to listOf("ronkonkoma"),
        "MK" to listOf("montauk"),
        "LB" to listOf("long beach"),
        "FR" to listOf("far rockaway"),
        "WH" to listOf("west hempstead"),
        "PW" to listOf("port washington"),
        "PJ" to listOf("port jefferson"),
        "BP" to listOf("belmont park"),
        "CT" to listOf("city terminal"),
        "GP" to listOf("greenport"),
    )
}

/**
 * Metro-North. Its feed names a route and no direction, and its trip ids are not the
 * schedule's, so which way a train is going is worked out from the train itself: see
 * [TowardTheHub]. Its alerts are the MTA's own kind.
 */
object MetroNorth : OneFeedCity() {
    override val id = "mnr"
    override val place = "New York"
    override val system = "Metro-North"
    override val title = "Metro-North"
    override val agency = "Metro-North"
    override val asset = "stations-mnr.json"

    override val slug = "mnr"
    override val feedUrl = MTA_GATEWAY + "mnr%2Fgtfs-mnr"

    override val alertsUrl get() = MTA_GATEWAY + "camsys%2Fmnr-alerts"

    /** The schedule's stop 1, which is Grand Central, where every line comes in. */
    private const val HUB_STOP = "1"

    override fun tripRewrite(catalog: Catalog): GtfsRealtime.TripRewrite =
        TowardTheHub(catalog.feedRoutes, catalog.feedStops, catalog, HUB_STOP)

    override fun alertReading(catalog: Catalog): AlertReading = MappedMtaAlerts(catalog.feedRoutes, catalog.feedStops)

    override val lineWords = mapOf(
        "HU" to listOf("hudson"),
        "HA" to listOf("harlem"),
        "NH" to listOf("new haven"),
        "NC" to listOf("new canaan"),
        "DB" to listOf("danbury"),
        "WB" to listOf("waterbury"),
    )
}

/**
 * Metro Transit's Blue and Green Line light rail. The feed is the whole system, buses and
 * all, and sends a time to leave every stop and none to arrive. The rewrite keeps the rail
 * and says so: a stop with no arrival is not a train that has not left. Alerts are the
 * standard kind.
 */
object Minneapolis : OneFeedCity() {
    override val id = "msp"
    override val place = "Minneapolis"
    override val system = "Light rail"
    override val title = "Minneapolis Metro"
    override val agency = "Metro Transit"
    override val asset = "stations-msp.json"

    override val slug = "msp"

    /**
     * Metro Transit answers 406 to a request that asks for protobuf by name, for the trains
     * and for the alerts alike, and sends both to one that asks for anything.
     */
    override val feedAccept get() = ANY
    override val alertsAccept get() = ANY
    override val feedUrl = "https://svc.metrotransit.org/mtgtfs/tripupdates.pb"

    override val alertsUrl get() = "https://svc.metrotransit.org/mtgtfs/alerts.pb"

    override val standardAlerts get() = true

    override fun tripRewrite(catalog: Catalog): GtfsRealtime.TripRewrite =
        LookupRewrite(catalog.feedRoutes, catalog.feedStops, neverArrives = true)

    override fun alertReading(catalog: Catalog): AlertReading = StandardAlerts(catalog)

    override val lineWords = mapOf(
        "B" to listOf("blue"),
        "G" to listOf("green"),
    )
}

/**
 * Rewrites a feed that names a route and a direction on every trip, with the two tables of
 * the station file. [routes] turns the feed's route id into the label the station file
 * uses, and a trip whose route is not in it is dropped. [stops] turns a feed's stop id into
 * a platform id, and the direction becomes the letter the engine reads: N for direction 1
 * and S for 0, which is how the station file's signs were written.
 *
 * Dropped are a trip with no direction, a canceled trip, a stop the train will skip, a
 * stop that is no platform of the station file, and a trip left with no stops. Every trip
 * left counts as a real train: these feeds have no word for a trip with no train.
 *
 * A stop the engine is given with no arrival time reads as the stop a train's run begins
 * at, where it has not yet moved. A feed that sends no arrival times at all ([neverArrives])
 * would have that said of every train, so there each stop is given as an ordinary one.
 */
class LookupRewrite(
    private val routes: Map<String, String>,
    private val stops: Map<String, String>,
    private val neverArrives: Boolean = false,
) : GtfsRealtime.TripRewrite {
    override fun rewrite(trip: GtfsRealtime.RawTrip): GtfsRealtime.Trip? {
        val label = routes[trip.route] ?: return null
        val side = when (trip.direction) {
            1 -> 'N'
            0 -> 'S'
            else -> return null
        }
        if (trip.canceled) return null
        val kept = trip.stops.mapNotNull { stop ->
            if (stop.skipped) return@mapNotNull null
            val platform = stops[stop.stopId] ?: return@mapNotNull null
            GtfsRealtime.StopTime(platform + side, stop.time, stop.departsOnly && !neverArrives)
        }
        return if (kept.isEmpty()) null else GtfsRealtime.Trip(label, kept, assigned = true, id = trip.id)
    }
}

/**
 * Rewrites a feed that names a route and no direction, for a railroad whose every line runs
 * to one terminal, the hub ([hubStop], a stop id of the feed). A train goes toward the hub
 * (N) when its last stop listed is nearer the hub than its first, by the stations'
 * coordinates, and away from it (S) otherwise. A trip with fewer than two stops in the
 * station file is at its last stop already, and is dropped with the rest of what the
 * station file cannot use: see [LookupRewrite].
 */
class TowardTheHub(
    private val routes: Map<String, String>,
    private val stops: Map<String, String>,
    private val catalog: Catalog,
    hubStop: String,
) : GtfsRealtime.TripRewrite {
    private val hub: Station? = stops[hubStop]?.let { catalog.stop(it)?.first }

    private fun metersToHub(platform: String): Double {
        val at = catalog.stop(platform)?.first
        val to = hub
        return if (at == null || to == null) Double.MAX_VALUE else at.metersTo(to.lat, to.lon)
    }

    override fun rewrite(trip: GtfsRealtime.RawTrip): GtfsRealtime.Trip? {
        val label = routes[trip.route] ?: return null
        if (trip.canceled) return null
        val kept = trip.stops.mapNotNull { stop ->
            if (stop.skipped) null else stops[stop.stopId]?.let { it to stop }
        }
        if (kept.size < 2) return null
        val side = if (metersToHub(kept.last().first) < metersToHub(kept.first().first)) 'N' else 'S'
        return GtfsRealtime.Trip(
            label,
            kept.map { (platform, stop) -> GtfsRealtime.StopTime(platform + side, stop.time, stop.departsOnly) },
            assigned = true,
            id = trip.id,
        )
    }
}

/**
 * Reads alerts that say what they mean the standard GTFS-realtime way, with the station
 * file's tables. The words are the header. The effect says how much it matters:
 * no service is a suspension, a reduced or delayed or detoured or modified service or a
 * moved stop is an alert, and everything else (extra service, an elevator out, no effect
 * at all) is a notice, which only a station's own page shows. They go suspensions first,
 * then the alerts, then the notices, each by effect, and a feed's own order is kept among
 * those of one effect.
 *
 * What an alert names is turned into what the stations are matched on. An alert that names
 * a stop is about the stations that hold one of those stops and nobody else, whatever line
 * it names beside them: a station closed on the Green Line's E Branch is not news at Park
 * Street. A stop is a platform through the stops table, or a station by its own id (an
 * agency names a station as often as a platform). Stops that are none of this city's rail
 * are left out, and an alert left with none is about something else, and is dropped. Most
 * are about buses. Only an alert that names no stop at all is about a whole line, through
 * the routes table, and reaches every station on it.
 */
class StandardAlerts(
    private val routes: Map<String, String>,
    private val stops: Map<String, String>,
    private val platformsOf: (String) -> List<String> = { emptyList() },
) : AlertReading {
    constructor(catalog: Catalog) : this(
        catalog.feedRoutes,
        catalog.feedStops,
        { id -> catalog.station(id)?.platforms?.map { it.stop }.orEmpty() },
    )

    override fun read(alert: GtfsRealtime.Alert): ServiceAlert? {
        val selectors = if (alert.selectors.any { it.stop.isNotEmpty() }) {
            alert.selectors.filter { it.stop.isNotEmpty() }
                .flatMap { selector ->
                    val platforms = stops[selector.stop]?.let { listOf(it) } ?: platformsOf(selector.stop)
                    platforms.map { GtfsRealtime.Selector(routes[selector.route].orEmpty(), it, 0) }
                }
                .distinct()
        } else {
            alert.selectors.mapNotNull { selector -> routes[selector.route]?.let { GtfsRealtime.Selector(it, "", 0) } }.distinct()
        }
        if (selectors.isEmpty()) return null
        val effect = alert.effect
        return Alerts.build(
            alert = alert.copy(selectors = selectors),
            text = Alerts.tidy(alert.header),
            // Which stations a suspension reaches is settled by what it names, like any other.
            suspended = false,
            notice = effect != NO_SERVICE && effect !in ALERTS,
            priority = when {
                effect == NO_SERVICE -> 100
                effect in ALERTS -> 50 + LAST_EFFECT + 1 - effect
                effect in 1..LAST_EFFECT -> LAST_EFFECT + 1 - effect
                else -> 0
            },
            lineOf = { it },
            newestFirst = false,
        )
    }

    private companion object {
        const val NO_SERVICE = 1
        const val LAST_EFFECT = 11

        /** REDUCED_SERVICE, SIGNIFICANT_DELAYS, DETOUR, MODIFIED_SERVICE and STOP_MOVED. */
        val ALERTS = setOf(2, 3, 4, 6, 9)
    }
}

/**
 * What an alert names, in the ids this city's stations are matched on: a route through
 * [routes], a stop through [stops]. What names neither a rail route nor a rail stop is left
 * out, and so is a stop that is no platform of the station file, whatever line it names:
 * it would make an alert about one station an alert about a whole line.
 */
internal fun ownSelectors(
    alert: GtfsRealtime.Alert,
    routes: Map<String, String>,
    stops: Map<String, String>,
): List<GtfsRealtime.Selector> = alert.selectors.mapNotNull { selector ->
    val label = routes[selector.route]
    val platform = stops[selector.stop]
    when {
        selector.stop.isNotEmpty() && platform == null -> null
        selector.stop.isEmpty() && label == null -> null
        else -> GtfsRealtime.Selector(label.orEmpty(), platform.orEmpty(), selector.sort)
    }
}

/**
 * Alerts in the MTA's own format, as New York's are, for another railroad of the MTA whose
 * routes and stops are in the schedule's ids. They are read as New York's are ([Alerts.fromMta]),
 * once their routes and stops are put through [routes] and [stops]. An alert about nothing
 * of this city's is dropped.
 */
class MappedMtaAlerts(private val routes: Map<String, String>, private val stops: Map<String, String>) : AlertReading {
    override fun read(alert: GtfsRealtime.Alert): ServiceAlert? {
        val selectors = ownSelectors(alert, routes, stops)
        if (selectors.isEmpty()) return null
        return Alerts.fromMta(alert.copy(selectors = selectors), lineOf = { it })
    }
}

/**
 * A city that is station boards only, whose source says per station which trains are coming
 * and when and nothing more. See [City.boardsOnly].
 */
abstract class BoardsOnlyCity : City() {
    override val boardsOnly get() = true

    override val needsCatalog get() = true

    override val feedAccept get() = JSON

    /** The answer's text, which is JSON. */
    protected fun text(bytes: ByteArray) = String(bytes, Charsets.UTF_8)
}

/**
 * PATH. One small file for every station, with each train's seconds to go counted from the
 * message's own time. The Port Authority does not offer it as an API, and may change it
 * without notice.
 */
object Path : BoardsOnlyCity() {
    override val id = "path"
    override val place = "New York"
    override val system = "PATH"
    override val title = "PATH"
    override val agency = "The Port Authority"
    override val asset = "stations-path.json"

    override val slugs = listOf("path")

    override fun url(slug: String) = "https://www.panynj.gov/bin/portauthority/ridepath.json"

    override fun slugsFor(station: Station): List<String> = slugs

    override fun slugsForRoute(route: String, stop: String): List<String> = if (route.isEmpty()) emptyList() else slugs

    override fun readFeed(slug: String, bytes: ByteArray, catalog: Catalog?, now: Long): GtfsRealtime.Feed {
        val (rows, at) = BoardJson.path(text(bytes), checkNotNull(catalog))
        return BoardJson.feed(rows, at ?: now)
    }

    override val alertsUrl get() = "https://www.panynj.gov/bin/portauthority/alerts?agency=PATH&hours=8"

    override val alertsAccept get() = JSON

    override fun alertReading(catalog: Catalog): AlertReading = AlertReading { null }

    override fun readAlerts(bytes: ByteArray, now: Long, catalog: Catalog): Alerts = BoardJson.pathAlerts(text(bytes), now, catalog)
}

/**
 * BART. One call for every station, with the minutes to each train counted from the time of
 * the answer. Its GTFS-realtime feed cannot name a train's line or last stop, so it is not used.
 */
object Bart : BoardsOnlyCity() {
    override val id = "bart"
    override val place = "Bay Area"
    override val system = "BART"
    override val title = "BART"
    override val agency = "BART"
    override val asset = "stations-bart.json"

    /**
     * The key BART prints for everyone on its developer page, www.bart.gov/schedules/developers/api,
     * under "No strings attached". It is not a secret. BART asks that it be used to give customers
     * good information and not to hog community resources, and says it may refresh the key.
     */
    private const val PUBLIC_KEY = "MW9S-E7SL-26DU-VV8V"

    override val slugs = listOf("bart")

    override fun url(slug: String) = "https://api.bart.gov/api/etd.aspx?cmd=etd&orig=ALL&json=y&key=$PUBLIC_KEY"

    override fun slugsFor(station: Station): List<String> = slugs

    override fun slugsForRoute(route: String, stop: String): List<String> = if (route.isEmpty()) emptyList() else slugs

    override fun readFeed(slug: String, bytes: ByteArray, catalog: Catalog?, now: Long): GtfsRealtime.Feed {
        val (rows, at) = BoardJson.bart(text(bytes), checkNotNull(catalog))
        return BoardJson.feed(rows, at ?: now)
    }

    override val alertsUrl get() = "https://api.bart.gov/gtfsrt/alerts.aspx"

    override val standardAlerts get() = true

    override fun alertReading(catalog: Catalog): AlertReading = StandardAlerts(catalog)
}

/**
 * SEPTA's Regional Rail, and only that. There is one request for each station, named by
 * the station's own name in SEPTA's table, so there is a feed for each, named for its platform.
 */
object Philadelphia : BoardsOnlyCity() {
    override val id = "phl"
    override val place = "Philadelphia"
    override val system = "Regional Rail"
    override val note: String = "Regional Rail only. No live times for the L, B or trolleys."
    override val title = "Regional Rail"
    override val agency = "SEPTA"
    override val asset = "stations-phl.json"

    private const val PREFIX = "phl-"

    /** There is a feed for each station and the names are made from the station file: see [owns]. */
    override val slugs: List<String> get() = emptyList()

    override fun owns(slug: String) = slug.startsWith(PREFIX)

    override fun slugsFor(station: Station): List<String> = station.platforms.map { PREFIX + it.stop }

    override fun slugsForRoute(route: String, stop: String): List<String> = if (route.isEmpty()) emptyList() else listOf(PREFIX + stop)

    override fun url(slug: String): String = error("a station's address is made from the station file")

    /** The station's name as SEPTA's table has it: the one the station file maps to this feed's platform. */
    private fun apiName(slug: String, catalog: Catalog): String =
        catalog.feedStops.entries.first { it.value == slug.removePrefix(PREFIX) }.key

    override fun url(slug: String, catalog: Catalog?): String =
        "https://www3.septa.org/api/Arrivals/index.php?station=${encode(apiName(slug, checkNotNull(catalog)))}&results=10"

    /** Spaces are %20, not the + of a form, and nothing else is left bare. */
    internal fun encode(name: String): String = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    override fun readFeed(slug: String, bytes: ByteArray, catalog: Catalog?, now: Long): GtfsRealtime.Feed {
        val station = checkNotNull(catalog)
        val (rows, at) = BoardJson.septa(text(bytes), apiName(slug, station), station)
        return BoardJson.feed(rows, at ?: now)
    }

    override val alertsUrl get() = "https://www3.septa.org/gtfsrt/septarail-pa-us/Service/rtServiceAlerts.pb"

    override val standardAlerts get() = true

    override fun alertReading(catalog: Catalog): AlertReading = StandardAlerts(catalog)
}
