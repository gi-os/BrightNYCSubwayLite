package com.gios.brightnycsubwaylite

import com.gios.brightnycsubwaylite.data.Catalog
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.NewYork
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What every city's station file says, whatever the city. */
class AssetsTest {
    private val others = Cities.all.filter { it != NewYork }

    private fun catalog(file: String) = Catalog.parse(File("src/main/assets/$file").readText())

    @Test
    fun aPlatformIsCalledWhatARiderCallsTheStop() {
        // "Park Street (Red Line)" is a station and its line, not a name: the line has its own bullet.
        others.forEach { city ->
            catalog(city.asset).stations.forEach { st ->
                st.platforms.forEach { assertTrue(!it.name.endsWith(")"), "${city.id}: ${it.name}") }
            }
        }
    }

    @Test
    fun aStationWithTwoPlatformsKeepsItsOwnNameOnBoth() {
        val park = catalog("stations-boston.json").stations.first { it.name == "Park Street" }
        assertEquals(listOf("Park Street", "Park Street"), park.platforms.map { it.name })
    }

    @Test
    fun aLineRunsWhereItRunsInRegularService() {
        val boston = catalog("stations-boston.json")
        fun routes(name: String) = boston.stations.first { it.name == name }.routes
        // The MBTA schedules a dozen Green Line B and C trips a day through these, and none stops there.
        assertEquals(listOf("D", "E"), routes("Science Park/West End"))
        assertEquals(listOf("D", "E"), routes("Lechmere"))
        assertEquals(listOf("E"), routes("Medford/Tufts"))
        assertEquals(listOf("D"), routes("Union Square"))
        // Where they really run they stay: the E leaves the others at Copley.
        assertEquals(listOf("B", "C", "D"), routes("Kenmore"))
        assertEquals(listOf("RL", "B", "C", "D", "E"), routes("Park Street"))
    }
}
