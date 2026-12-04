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
import com.gios.brightnycsubwaylite.data.Ride
import com.gios.brightnycsubwaylite.data.SavedStore
import com.gios.brightnycsubwaylite.data.SavedStore.Hint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The ride in progress, kept so it outlives the tool being closed. */
class SavedStoreTest {
    private val phone = MemoryStore()
    private val saved = SavedStore(phone, CoroutineScope(Dispatchers.Unconfined))

    private val toUnionSq = Ride(seen(feed(T0, trip(JEFFERSON, T0 + 30))), MORGAN, UNION_SQ)

    private fun ride(): Ride? = runBlocking { saved.ride.first() }

    @Test
    fun aRideIsKeptAndEnded() {
        assertNull(ride())
        saved.setRide(toUnionSq)
        assertEquals(toUnionSq, ride())
        val later = toUnionSq.on(toUnionSq.train.after(feed(T0 + 60, trip(MORGAN, T0 + 110)), Fixtures.catalog))
        saved.setRide(later)
        assertEquals(later, ride())
        saved.setRide(null)
        assertNull(ride())
    }

    @Test
    fun theLastThingAskedForIsWhatIsLeftWrittenHoweverSlowTheStore() {
        val gate = CompletableDeferred<Unit>()
        phone.hold = gate
        // The screen writes the ride, then the rider backs out before the first write has landed.
        saved.setRide(toUnionSq)
        saved.setRide(toUnionSq.on(toUnionSq.train.copy(asOf = T0 + 30)))
        saved.setRide(null)
        assertEquals(0, phone.writes)
        gate.complete(Unit)
        assertNull(ride())
        // The write in between was never needed, and was not made.
        assertEquals(2, phone.writes)
    }

    @Test
    fun aRideDoesNotDisturbWhatElseIsSaved() {
        runBlocking {
            saved.toggleStation("625")
            saved.toggleRoute("L")
        }
        saved.setRide(toUnionSq)
        saved.setRide(null)
        runBlocking {
            assertEquals(listOf("625"), saved.stationIds.first())
            assertEquals(setOf("L"), saved.favoriteRoutes.first())
        }
    }

    @Test
    fun whatAnotherVersionWroteAndThisOneCannotReadIsNoRide() {
        runBlocking { phone.edit { it[stringPreferencesKey("ride_in_progress")] = "not a ride" } }
        assertNull(ride())
        // It is written over by the next ride like anything else.
        saved.setRide(toUnionSq)
        assertEquals(toUnionSq, ride())
    }

    @Test
    fun openingATrainIsRememberedOnce() {
        runBlocking {
            assertFalse(saved.openedATrain.first())
            saved.noteTrainOpened()
            assertTrue(saved.openedATrain.first())
            saved.noteTrainOpened()
            assertTrue(saved.openedATrain.first())
        }
    }

    @Test
    fun aHowToLineIsLearnedOnce() {
        runBlocking {
            assertEquals(emptySet(), saved.learned.first())
            saved.learn(Hint.SEARCH_FROM)
            assertEquals(setOf(Hint.SEARCH_FROM), saved.learned.first())
            saved.learn(Hint.SEARCH_FROM)
            saved.learn(Hint.OTHER_TRAIN)
            assertEquals(setOf(Hint.SEARCH_FROM, Hint.OTHER_TRAIN), saved.learned.first())
        }
    }

    @Test
    fun learningDoesNotTouchWhatElseIsSaved() {
        runBlocking {
            saved.toggleStation("625")
            saved.learn(Hint.RIDE)
            assertEquals(listOf("625"), saved.stationIds.first())
            assertFalse(saved.openedATrain.first())
        }
    }

    @Test
    fun startingARideLearnsTheRideHintAndEndingItDoesNotForgetIt() {
        runBlocking { assertFalse(Hint.RIDE in saved.learned.first()) }
        saved.setRide(toUnionSq)
        runBlocking { assertTrue(Hint.RIDE in saved.learned.first()) }
        saved.setRide(null)
        runBlocking {
            assertNull(saved.ride.first())
            assertEquals(setOf(Hint.RIDE), saved.learned.first())
        }
    }

    @Test
    fun noHintIsLearnedByEndingARideThatNeverStarted() {
        saved.setRide(null)
        runBlocking { assertEquals(emptySet(), saved.learned.first()) }
    }
}
