package com.gios.brightnycsubwaylite.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * What the tool remembers: which city it is for, which stations are saved (in the order
 * they were saved), which lines are favorites, the ride in progress if there is one, and
 * whether a train's stops have ever been opened. All of it stays on the phone.
 *
 * The stations, the favorite lines and the ride belong to a city. New York's are under the
 * keys version 1 wrote under, so what was starred there is saved here; another city's are
 * under the same names with "@" and its id on the end. The lists below follow the city
 * that is chosen, so a change of city shows that city's own and changing back brings the
 * first back: nothing is deleted. What a rider has learned is theirs, not a city's.
 */
class SavedStore(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    val stationIds: Flow<List<String>> = dataStore.data.map { it[STATIONS.of(it)].parts() }.distinctUntilChanged()

    val favoriteRoutes: Flow<Set<String>> = dataStore.data.map { it[ROUTES.of(it)].parts().toSet() }.distinctUntilChanged()

    /**
     * The ride in progress, or null. The screens are gone once LightOS closes the tool,
     * and a rider who looks again three stops later should find the ride, not Home. What
     * is kept is the train as last heard of, so there is something to say before the first
     * download is back, or with no signal at all.
     */
    val ride: Flow<Ride?> = dataStore.data.map { prefs -> prefs[RIDE.of(prefs)]?.let(Ride::decode) }.distinctUntilChanged()

    /** The ride to keep, or null to forget, in the city it belongs to. Only the latest matters, and they are written in the order given. */
    private class Write(val city: String, val ride: Ride?)

    private val rides = Channel<Write>(Channel.CONFLATED)

    init {
        scope.launch {
            for (latest in rides) {
                runCatching {
                    dataStore.edit { prefs ->
                        val key = RIDE.of(latest.city)
                        if (latest.ride != null) {
                            prefs[key] = latest.ride.encode()
                            prefs[Hint.RIDE.preferenceKey] = "1"
                        } else {
                            prefs.remove(key)
                        }
                    }
                }
            }
        }
    }

    /**
     * The city to open the tool on, or null when the rider has to be asked. A phone that
     * holds anything this tool saved and no city is one from before there were cities: it
     * is New York's, and is marked so without asking.
     */
    suspend fun startingCity(): City? {
        val prefs = dataStore.data.first()
        Cities.byId(prefs[CITY])?.let { return it }
        if (!(OLDER_KEYS.any { prefs[it] != null } || Hint.entries.any { prefs[it.preferenceKey] != null } || prefs[FAVORITED_A_LINE] != null)) return null
        setCity(NewYork)
        return NewYork
    }

    /** Marks [city] as the one the tool is for. Nothing saved for another city is touched. */
    suspend fun setCity(city: City) {
        dataStore.edit { it[CITY] = city.id }
    }

    /**
     * Keeps [ride] as the ride in progress, or ends it with null. This does not wait and
     * does not belong to the screen that calls it: the last thing a ride's screen does is
     * end the ride, and that write has to outlive the screen.
     */
    fun setRide(ride: Ride?) {
        // A ride is kept for the city its feed is one of. One that is ended is forgotten
        // where the tool is working now.
        val city = ride?.let { Cities.owning(it.train.feed) } ?: Cities.current
        rides.trySend(Write(city.id, ride))
    }

    /**
     * The ride to open the tool on at [now], or null. A ride that looks over is still
     * handed back: its train may only be late, and the ride's own screen asks before it
     * gives up. One that looks over and has heard nothing of its train for an hour is not
     * worth asking about, and is forgotten here.
     */
    suspend fun rideToResume(now: Long): Ride? {
        val kept = runCatching { ride.first() }.getOrNull() ?: return null
        if (!kept.forgotten(now)) return kept
        setRide(null)
        return null
    }

    /** True once a train's stops have been opened, which is when the station page stops saying they can be. */
    val openedATrain: Flow<Boolean> = dataStore.data.map { it[OPENED_A_TRAIN] != null }.distinctUntilChanged()

    suspend fun noteTrainOpened() {
        dataStore.edit { it[OPENED_A_TRAIN] = "1" }
    }

    /** A how-to line the tool says until the rider has done the thing once. */
    enum class Hint(internal val key: String) {
        /** A ride has been started: a stop tapped on a train's page, or a train tapped in a list of ways there. */
        RIDE("started_a_ride"),

        /** A station has been opened from a search that began on another station's page. */
        SEARCH_FROM("searched_from_a_station"),

        /** A train has been picked from the list of other trains. */
        OTHER_TRAIN("picked_another_train"),
        ;

        internal val preferenceKey: Preferences.Key<String> get() = stringPreferencesKey(key)
    }

    /** The how-to lines that have done their work. */
    val learned: Flow<Set<Hint>> = dataStore.data
        .map { prefs -> Hint.entries.filter { prefs[it.preferenceKey] != null }.toSet() }
        .distinctUntilChanged()

    /** Marks [hint] as done. Harmless to call again. */
    suspend fun learn(hint: Hint) {
        dataStore.edit { it[hint.preferenceKey] = "1" }
    }

    /** Rewrites the saved list in today's ids if an older version wrote it. See [Catalog.canonicalIds]. */
    suspend fun bringUpToDate(catalog: Catalog) {
        dataStore.edit { prefs ->
            val key = STATIONS.of(prefs)
            val current = prefs[key].parts()
            val canonical = catalog.canonicalIds(current)
            if (canonical != current) prefs[key] = canonical.joinToString("|")
        }
    }

    suspend fun toggleStation(id: String) = toggle(STATIONS, id)

    suspend fun toggleRoute(route: String) {
        toggle(ROUTES, route)
        // Favoriting a line is learned once, in whichever city it was done.
        dataStore.edit { prefs -> if (prefs[ROUTES.of(prefs)].parts().isNotEmpty()) prefs[FAVORITED_A_LINE] = "1" }
    }

    /**
     * True once a line has been favorited in any city, which is when the page stops saying
     * it can be. Favorites belong to a city; this lesson does not. A phone from before
     * cities that already holds favorites has learned it too.
     */
    val favoritedALine: Flow<Boolean> = dataStore.data
        .map { prefs ->
            prefs[FAVORITED_A_LINE] != null ||
                prefs.asMap().any { (key, value) -> key.name.startsWith(ROUTES) && (value as? String).parts().isNotEmpty() }
        }
        .distinctUntilChanged()

    private suspend fun toggle(name: String, value: String) {
        dataStore.edit { prefs ->
            val key = name.of(prefs)
            val current = prefs[key].parts().toMutableList()
            if (!current.remove(value)) current.add(value)
            prefs[key] = current.joinToString("|")
        }
    }

    /** The key a city's own [this] is kept under: New York's keeps its first name. */
    private fun String.of(city: String): Preferences.Key<String> =
        stringPreferencesKey(if (city == NewYork.id) this else "$this@$city")

    /** [this] for the city [prefs] says is chosen, New York until one is. */
    private fun String.of(prefs: Preferences): Preferences.Key<String> = of(Cities.byId(prefs[CITY])?.id ?: NewYork.id)

    private fun String?.parts(): List<String> = this?.split("|")?.filter { it.isNotBlank() } ?: emptyList()

    private companion object {
        const val STATIONS = "starred_station_ids"
        const val ROUTES = "favorite_routes"
        const val RIDE = "ride_in_progress"
        val CITY = stringPreferencesKey("city")
        val OPENED_A_TRAIN = stringPreferencesKey("opened_a_train")
        val FAVORITED_A_LINE = stringPreferencesKey("favorited_a_line")

        /** What a version from before cities saved, under the names New York still uses. */
        val OLDER_KEYS = listOf(STATIONS, ROUTES, RIDE, OPENED_A_TRAIN.name).map { stringPreferencesKey(it) }
    }
}
