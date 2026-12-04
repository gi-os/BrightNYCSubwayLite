package com.gios.brightnycsubwaylite

import com.gios.brightnycsubwaylite.data.Boston
import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.City
import com.gios.brightnycsubwaylite.data.GtfsRealtime
import com.gios.brightnycsubwaylite.data.Station
import java.io.File

/**
 * Boston's stations, and its feeds as captured on Friday 4 December 2026 at 03:47:43 UTC and
 * cut down by tool/scripts/trim_city_feed.py: every rail trip and every rail alert the MBTA
 * had, and some of the buses and commuter rail it also sends, byte for byte.
 */
object BostonData {
    val catalog: Catalog by lazy { Catalog.parse(File("src/main/assets/stations-boston.json").readText()) }

    val tripBytes: ByteArray by lazy { File("src/test/resources/cities/boston/tripupdates.pb").readBytes() }

    val alertBytes: ByteArray by lazy { File("src/test/resources/cities/boston/alerts.pb").readBytes() }

    /** The trains as the engine reads them: the rail trips of the capture, rewritten. */
    val feed: GtfsRealtime.Feed by lazy { GtfsRealtime.parse(tripBytes, Boston.tripRewrite(catalog)) }

    /** When the MBTA built the trip updates. */
    val built: Long get() = feed.timestamp

    /** When the MBTA built the alerts. */
    const val ALERTS_BUILT = 1796355991L

    fun station(name: String): Station = catalog.stations.first { it.name == name }
}

/** Runs [block] with the tool working for [city], and puts New York back after, whatever happens. */
fun <T> inCity(city: City, block: () -> T): T {
    val before = Cities.current
    Cities.current = city
    try {
        return block()
    } finally {
        Cities.current = before
    }
}
