package com.gios.brightnycsubwaylite.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

/**
 * One row of a station board: which train is coming to a platform, and when.
 *
 * [side] is N or S, [label] the line as the station file draws it, [epoch] the moment of
 * arrival in unix seconds, [trainId] the agency's train number or "" for none. [endsAt] is
 * the platform of the station the train ends at, when it can be told, so that a train that
 * ends at the station being looked at can be left off its board.
 */
data class BoardRow(
    val platform: String,
    val side: Char,
    val label: String,
    val destination: String,
    val epoch: Long,
    val trainId: String = "",
    val endsAt: String? = null,
)

/**
 * Three agencies publish no trips, only what is coming to each station: PATH, SEPTA's
 * Regional Rail and BART. Each answer is read here into [BoardRow]s, and then into the
 * trips of one stop that the engine reads boards from. The recipes are the ones written
 * down with the station files; the tests hold each reader to a reference one.
 *
 * Times are taken from the answer where it carries one, and never from the phone's clock:
 * PATH counts from each message's own time, SEPTA gives a scheduled local time and the
 * minutes late, BART gives the time of its answer and minutes from then.
 *
 * Every reader is forgiving. A part that is not what was expected is passed over, so a
 * change at the agency's end shows as a board with fewer trains and not as a crash.
 */
object BoardJson {
    private val json = Json { ignoreUnknownKeys = true }

    private val EASTERN = ZoneId.of("America/New_York")
    private val PACIFIC = ZoneId.of("America/Los_Angeles")

    /** The rows of [rows] as a feed the engine reads boards from, built at [timestamp]. */
    fun feed(rows: List<BoardRow>, timestamp: Long): GtfsRealtime.Feed = GtfsRealtime.Feed(
        timestamp = timestamp,
        trips = rows.map { row ->
            GtfsRealtime.Trip(
                route = row.label,
                stops = listOf(GtfsRealtime.StopTime(row.platform + row.side, row.epoch)),
                assigned = true,
                id = row.trainId,
                destination = row.destination,
                endsAt = row.endsAt,
            )
        },
    )

    private fun parse(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject

    /** A list, or the one thing a source writes as itself where there is only one. */
    private fun JsonElement?.list(): List<JsonElement> = when (this) {
        is JsonArray -> this
        is JsonObject -> listOf(this)
        else -> emptyList()
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.text(key: String): String? = this[key].text()

    // ------------------------------------------------------------------ PATH

    /**
     * Every station's board from PATH's one answer. A message's arrival is its own time
     * plus its seconds to go, not now plus them. A line is its color or colors through the
     * station file's table, the pair with the terminal first. The last time in the answer
     * is the answer's own time.
     */
    fun path(text: String, catalog: Catalog): Pair<List<BoardRow>, Long?> {
        val rows = ArrayList<BoardRow>()
        var newest: Long? = null
        val results = parse(text).obj()?.get("results") as? JsonArray ?: throw GtfsRealtime.BadFeed("not PATH's answer")
        for (result in results) {
            val code = result.obj()?.text("consideredStation") ?: continue
            val platform = catalog.feedStops[code] ?: continue
            for (destination in result.obj()?.get("destinations").list()) {
                val side = when (destination.obj()?.text("label")) {
                    "ToNY" -> 'N'
                    "ToNJ" -> 'S'
                    else -> continue
                }
                for (message in destination.obj()?.get("messages").list()) {
                    val m = message.obj() ?: continue
                    val color = m.text("lineColor")?.uppercase() ?: continue
                    val target = m.text("target").orEmpty()
                    val label = catalog.colors["$color|$target"] ?: catalog.colors[color] ?: continue
                    val at = runCatching { OffsetDateTime.parse(m.text("lastUpdated")!!).toEpochSecond() }.getOrNull() ?: continue
                    val seconds = m.text("secondsToArrival")?.toLongOrNull() ?: continue
                    newest = maxOf(newest ?: at, at)
                    rows += BoardRow(platform, side, label, m.text("headSign").orEmpty(), at + seconds, endsAt = catalog.feedStops[target])
                }
            }
        }
        return rows to newest
    }

    // ----------------------------------------------------------------- SEPTA

    private val LATE = Regex("^(\\d+) min")

    private val SEPTA_TIME = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("MMMM d, yyyy, h:mm a")
        .toFormatter(Locale.US)

    private val SEPTA_LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    /**
     * One station's board from SEPTA's answer for [apiName], the name the station was asked
     * for by. A train's time is its scheduled local time, which is Eastern whatever the
     * phone's zone, and the minutes its status says it is late. The answer's own time is in
     * the key of the reply, in UTC.
     */
    fun septa(text: String, apiName: String, catalog: Catalog): Pair<List<BoardRow>, Long?> {
        val reply = parse(text).obj() ?: throw GtfsRealtime.BadFeed("not SEPTA's answer")
        // An error is an object with one key too, whose value is the words.
        val key = reply.keys.firstOrNull { "Departures:" in it } ?: throw GtfsRealtime.BadFeed("not SEPTA's answer")
        val platform = catalog.feedStops[apiName] ?: throw GtfsRealtime.BadFeed("no such station")
        val at = runCatching {
            LocalDateTime.parse(key.substringAfter("Departures:").trim(), SEPTA_TIME).toEpochSecond(ZoneOffset.UTC)
        }.getOrNull()
        val rows = ArrayList<BoardRow>()
        for (block in reply.getValue(key).list()) {
            // An empty side is written as an empty list, not an object.
            val sides = block as? JsonObject ?: continue
            for ((name, trains) in sides) {
                val side = if (name == "Northbound") 'N' else 'S'
                for (train in trains.list()) {
                    val t = train.obj() ?: continue
                    val late = LATE.find(t.text("status").orEmpty())?.groupValues?.get(1)?.toLong() ?: 0L
                    val scheduled = runCatching {
                        LocalDateTime.parse(t.text("depart_time")!!.take(19), SEPTA_LOCAL).atZone(EASTERN).toEpochSecond()
                    }.getOrNull() ?: continue
                    val line = t.text("line").orEmpty()
                    val destination = t.text("destination").orEmpty()
                    rows += BoardRow(
                        platform, side, catalog.lines[line] ?: line, destination, scheduled + late * 60,
                        trainId = t.text("train_id").orEmpty(), endsAt = catalog.feedStops[destination],
                    )
                }
            }
        }
        return rows to at
    }

    // ------------------------------------------------------------------ BART

    private val BART_TIME = DateTimeFormatter.ofPattern("MM/dd/yyyy hh:mm:ss a", Locale.US)

    /**
     * Every station's board from BART's one answer. A train is its minutes from the answer's
     * own time, where "Leaving" is none. The side is BART's own word turned round: its
     * South is the station file's N. A line is the estimate's color through the station
     * file's table, and a station with two platform records picks the one by that line.
     */
    fun bart(text: String, catalog: Catalog): Pair<List<BoardRow>, Long?> {
        val root = parse(text).obj()?.get("root").obj() ?: throw GtfsRealtime.BadFeed("not BART's answer")
        val now = runCatching {
            LocalDateTime.parse(root.text("date") + " " + root.text("time")!!.take(11), BART_TIME).atZone(PACIFIC).toEpochSecond()
        }.getOrNull()
        val rows = ArrayList<BoardRow>()
        for (station in root["station"].list()) {
            val abbr = station.obj()?.text("abbr") ?: continue
            val table = catalog.etdStops[abbr] ?: continue
            for (etd in station.obj()?.get("etd").list()) {
                val destination = etd.obj()?.text("destination").orEmpty()
                val endsAt = etd.obj()?.text("abbreviation")?.let { catalog.etdStops[it] }?.let { platformOf(it, null) }
                for (estimate in etd.obj()?.get("estimate").list()) {
                    val e = estimate.obj() ?: continue
                    val label = catalog.etdColors[e.text("color")] ?: continue
                    val platform = platformOf(table, label) ?: continue
                    val side = if (e.text("direction") == "South") 'N' else 'S'
                    val minutes = when (val m = e.text("minutes")) {
                        "Leaving" -> 0L
                        else -> m?.toLongOrNull() ?: continue
                    }
                    rows += BoardRow(platform, side, label, destination, (now ?: continue) + minutes * 60, endsAt = endsAt)
                }
            }
        }
        return rows to now
    }

    /** A station's platform: its one platform, or the one a line is on where it has several. Without a line, the first. */
    private fun platformOf(table: JsonElement, label: String?): String? = when (table) {
        is JsonPrimitive -> table.contentOrNull
        is JsonObject -> if (label != null) table[label].text() else table.values.firstOrNull().text()
        else -> null
    }

    // ------------------------------------------------------------ PATH alerts

    private val SENT = Regex("""/Date\((-?\d+)\)/""")

    /**
     * PATH's advisories, from the one source the Port Authority has, which it does not
     * document. What is read is a list of objects with a subject, a state and a send time; an
     * answer of any other shape gives no alerts, not wrong ones. A closed advisory is left out.
     * The words say which stations it is about, by name, and one that names none of them is
     * taken as about the whole system.
     */
    fun pathAlerts(text: String, now: Long, catalog: Catalog): Alerts {
        val list = parse(text) as? JsonArray ?: return Alerts(now, emptyList())
        val alerts = list.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val subject = Alerts.tidy(o.text("Subject").orEmpty())
            if (subject.isEmpty() || o.text("state").equals("Closed", ignoreCase = true)) return@mapNotNull null
            val sent = SENT.find(o.text("sentdate2").orEmpty())?.groupValues?.get(1)?.toLongOrNull()?.div(1000) ?: 0L
            val said = StationSearch.words(subject + " " + o.text("SentMessage").orEmpty())
            val named = catalog.stations.filter { named(it.name, said) }
            ServiceAlert(
                id = o.text("messageid").orEmpty().ifEmpty { subject },
                text = subject,
                notice = false,
                priority = 0,
                lines = if (named.isEmpty()) catalog.feedRoutes.values.toSet() else emptySet(),
                stops = named.flatMapTo(HashSet()) { st -> st.platforms.map { it.stop } },
                periods = listOf(GtfsRealtime.Period(sent, 0)),
            )
        }
        return Alerts(now, alerts)
    }

    /** True when [name]'s words come in a row among [said]. */
    private fun named(name: String, said: List<String>): Boolean {
        val words = StationSearch.words(name)
        return words.isNotEmpty() && (0..said.size - words.size).any { at -> said.subList(at, at + words.size) == words }
    }
}
