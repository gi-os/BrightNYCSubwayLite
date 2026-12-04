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
}

/** Turns one alert of a city's feed into what is shown, or null for one that is not about this city's rail. */
fun interface AlertReading {
    fun read(alert: GtfsRealtime.Alert): ServiceAlert?
}

/** Every city, and the one the tool is working for now. */
object Cities {
    /** The cities in the order the picker lists them. */
    val all: List<City> = listOf(NewYork, Boston)

    /** New York, until the tool is told otherwise. Everything that does not ask is New York's. */
    @Volatile
    var current: City = NewYork

    fun byId(id: String?): City? = all.firstOrNull { it.id == id }

    /** The city that fetches a feed under [slug], or null for a name no city uses. */
    fun owning(slug: String): City? = all.firstOrNull { slug in it.slugs }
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
 * The MBTA's Red, Orange, Blue and Green Lines and the Mattapan trolley. The whole system
 * is one feed with buses, commuter rail and ferries in it, and the rewrite keeps only what
 * the station file lists.
 */
object Boston : City() {
    override val id = "boston"
    override val place = "Boston"
    override val system = "The T"
    override val title = "Boston T"
    override val agency = "The MBTA"
    override val asset = "stations-boston.json"

    override val slugs = listOf("boston")

    override fun url(slug: String) = "https://cdn.mbta.com/realtime/TripUpdates.pb"

    override val alertsUrl get() = "https://cdn.mbta.com/realtime/Alerts.pb"

    override val standardAlerts get() = true

    override fun slugsFor(station: Station): List<String> = slugs

    override fun slugsForRoute(route: String, stop: String): List<String> = if (route.isEmpty()) emptyList() else slugs

    override val needsCatalog get() = true

    override fun tripRewrite(catalog: Catalog): GtfsRealtime.TripRewrite = LookupRewrite(catalog.feedRoutes, catalog.feedStops)

    override fun alertReading(catalog: Catalog): AlertReading = StandardAlerts(catalog.feedRoutes, catalog.feedStops)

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
 */
class LookupRewrite(private val routes: Map<String, String>, private val stops: Map<String, String>) : GtfsRealtime.TripRewrite {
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
            GtfsRealtime.StopTime(platform + side, stop.time, stop.departsOnly)
        }
        return if (kept.isEmpty()) null else GtfsRealtime.Trip(label, kept, assigned = true, id = trip.id)
    }
}

/**
 * Reads alerts that say what they mean the standard GTFS-realtime way, with the station
 * file's two tables. The words are the header. The effect says how much it matters:
 * no service is a suspension, a reduced or delayed or detoured or modified service or a
 * moved stop is an alert, and everything else (extra service, an elevator out, no effect
 * at all) is a notice, which only a station's own page shows. They go suspensions first,
 * then the alerts, then the notices, each by effect, and a feed's own order is kept among
 * those of one effect.
 *
 * What an alert names is turned into what the stations are matched on: a route through
 * [routes], a stop through [stops]. An alert that names no rail route and no rail stop is
 * about something else, and is dropped. Most are about buses.
 */
class StandardAlerts(private val routes: Map<String, String>, private val stops: Map<String, String>) : AlertReading {
    override fun read(alert: GtfsRealtime.Alert): ServiceAlert? {
        val selectors = alert.selectors.mapNotNull { selector ->
            val label = routes[selector.route]
            val platform = stops[selector.stop]
            when {
                // A stop that is not a rail platform is not this city's, whatever line it names.
                selector.stop.isNotEmpty() && platform == null -> null
                selector.stop.isEmpty() && label == null -> null
                else -> GtfsRealtime.Selector(label.orEmpty(), platform.orEmpty(), sort = 0)
            }
        }
        if (selectors.isEmpty()) return null
        val effect = alert.effect
        return Alerts.build(
            alert = alert.copy(selectors = selectors),
            text = Alerts.tidy(alert.header),
            suspended = effect == NO_SERVICE,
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
