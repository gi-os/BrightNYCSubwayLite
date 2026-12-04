package com.gios.brightnycsubwaylite

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.gios.brightnycsubwaylite.ByHand.JEFFERSON
import com.gios.brightnycsubwaylite.ByHand.MORGAN
import com.gios.brightnycsubwaylite.ByHand.T0
import com.gios.brightnycsubwaylite.ByHand.UNION_SQ
import com.gios.brightnycsubwaylite.ByHand.feed
import com.gios.brightnycsubwaylite.ByHand.seen
import com.gios.brightnycsubwaylite.ByHand.trip
import com.gios.brightnycsubwaylite.data.Boston
import com.gios.brightnycsubwaylite.data.NewYork
import com.gios.brightnycsubwaylite.data.Ride
import com.gios.brightnycsubwaylite.data.SavedStore
import com.gios.brightnycsubwaylite.data.SavedStore.Hint
import com.gios.brightnycsubwaylite.data.Train
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What is saved belongs to a city, and a change of city loses none of it. */
class CitySavedTest {
    private val phone = MemoryStore()
    private val saved = SavedStore(phone, CoroutineScope(Dispatchers.Unconfined))

    private fun raw(key: String): String? = runBlocking { phone.data.first()[stringPreferencesKey(key)] }

    private val inNewYork = Ride(seen(feed(T0, trip(JEFFERSON, T0 + 30))), MORGAN, UNION_SQ)

    private val inBoston: Ride by lazy {
        val train = Train.find("boston", BostonData.feed, "77871253", BostonData.catalog)!!
        Ride(train, "harsq.RL", "pktrm.RL")
    }

    @Test
    fun aCityIsKeptUnderItsOwnKey() {
        runBlocking {
            saved.setCity(Boston)
            assertEquals("boston", raw("city"))
            saved.setCity(NewYork)
            assertEquals("nyc", raw("city"))
        }
    }

    @Test
    fun savedStationsAndFavoritesAreKeptPerCity() {
        runBlocking {
            saved.toggleStation("625")
            saved.toggleRoute("L")
            saved.setCity(Boston)
            // Nothing of New York's shows in Boston.
            assertEquals(emptyList(), saved.stationIds.first())
            assertEquals(emptySet(), saved.favoriteRoutes.first())
            saved.toggleStation("place-pktrm")
            saved.toggleRoute("RL")
            assertEquals(listOf("place-pktrm"), saved.stationIds.first())
            assertEquals(setOf("RL"), saved.favoriteRoutes.first())
            assertEquals("place-pktrm", raw("starred_station_ids@boston"))
            assertEquals("RL", raw("favorite_routes@boston"))
            // New York's keys are as they were, and changing back brings its list back.
            assertEquals("625", raw("starred_station_ids"))
            assertEquals("L", raw("favorite_routes"))
            saved.setCity(NewYork)
            assertEquals(listOf("625"), saved.stationIds.first())
            assertEquals(setOf("L"), saved.favoriteRoutes.first())
            saved.setCity(Boston)
            assertEquals(listOf("place-pktrm"), saved.stationIds.first())
        }
    }

    @Test
    fun aRideIsKeptForTheCityItsTrainIsOn() {
        saved.setRide(inNewYork)
        runBlocking { saved.setCity(Boston) }
        saved.setRide(inBoston)
        assertEquals(inBoston, runBlocking { saved.ride.first() })
        assertEquals(inBoston.encode(), raw("ride_in_progress@boston"))
        assertEquals(inNewYork.encode(), raw("ride_in_progress"))
        runBlocking { saved.setCity(NewYork) }
        assertEquals(inNewYork, runBlocking { saved.ride.first() })
    }

    @Test
    fun aRideEndedIsForgottenForTheCityTheToolIsWorkingFor() {
        saved.setRide(inNewYork)
        saved.setRide(inBoston)
        saved.setRide(null)
        // Ended where the tool is working, which is New York until told otherwise.
        assertNull(raw("ride_in_progress"))
        assertEquals(inBoston.encode(), raw("ride_in_progress@boston"))
    }

    @Test
    fun whatARiderHasLearnedIsTheirsWhateverTheCity() {
        runBlocking {
            saved.noteTrainOpened()
            saved.learn(Hint.SEARCH_FROM)
            saved.setCity(Boston)
            assertEquals(true, saved.openedATrain.first())
            assertEquals(setOf(Hint.SEARCH_FROM), saved.learned.first())
        }
        saved.setRide(inBoston)
        // Starting a ride is learned once, in whichever city it is.
        runBlocking { assertEquals(setOf(Hint.SEARCH_FROM, Hint.RIDE), saved.learned.first()) }
    }

    @Test
    fun aPhoneWithNothingSavedHasToBeAsked() {
        assertNull(runBlocking { saved.startingCity() })
        assertNull(raw("city"))
    }

    @Test
    fun aPhoneFromBeforeCitiesIsNewYorkWithoutAsking() {
        listOf("starred_station_ids", "favorite_routes", "ride_in_progress", "opened_a_train", "started_a_ride").forEach { key ->
            val old = MemoryStore()
            runBlocking { old.edit { it[stringPreferencesKey(key)] = "625" } }
            val store = SavedStore(old, CoroutineScope(Dispatchers.Unconfined))
            assertEquals(NewYork, runBlocking { store.startingCity() }, key)
            // And it is marked, so the next start does not have to work it out.
            assertEquals("nyc", runBlocking { old.data.first()[stringPreferencesKey("city")] }, key)
        }
    }

    @Test
    fun aCityOnceChosenIsTheOneToStartOn() {
        runBlocking {
            saved.toggleStation("place-pktrm")
            saved.setCity(Boston)
            assertEquals(Boston, saved.startingCity())
        }
    }

    @Test
    fun aCityThisVersionDoesNotKnowIsAskedAgain() {
        runBlocking { phone.edit { it[stringPreferencesKey("city")] = "atlantis" } }
        assertNull(runBlocking { saved.startingCity() })
    }

    @Test
    fun favoritingALineInOneCityIsLearnedInEveryCity() {
        runBlocking {
            assertEquals(false, saved.favoritedALine.first())
            saved.setCity(Boston)
            saved.toggleRoute("RL")
            assertEquals(true, saved.favoritedALine.first())
            saved.setCity(NewYork)
            // New York has no favorite of its own, and the hint is still done with.
            assertEquals(emptySet(), saved.favoriteRoutes.first())
            assertEquals(true, saved.favoritedALine.first())
            // Taking the favorite off does not unlearn it.
            saved.setCity(Boston)
            saved.toggleRoute("RL")
            assertEquals(true, saved.favoritedALine.first())
        }
    }

    @Test
    fun aPhoneThatHadNewYorkFavoritesBeforeCitiesHasLearnedItToo() {
        val old = MemoryStore()
        runBlocking { old.edit { it[stringPreferencesKey("favorite_routes")] = "L|6" } }
        assertEquals(true, runBlocking { SavedStore(old, CoroutineScope(Dispatchers.Unconfined)).favoritedALine.first() })
        val blank = MemoryStore()
        runBlocking { blank.edit { it[stringPreferencesKey("favorite_routes")] = "" } }
        assertEquals(false, runBlocking { SavedStore(blank, CoroutineScope(Dispatchers.Unconfined)).favoritedALine.first() })
    }
}
