package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: an update that overtakes a tear needs two real threads; a test dispatcher runs them one after the other.
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * No update may outlive a [RosterGate.tear], and only one caller ends a seam. On real threads.
 *
 * It waits on no clock of its own, so a slow machine makes it slower and not red.
 */
class RosterGateConcurrencyTest {
    private val me = PeerId("me")

    @Test
    fun nobodyComesBackAfterATear() = runConcurrencyStress { stage ->
        repeat(ITERATIONS) { iter ->
            val roster = RosterGate(me, EmptyRoster.SaysNothing)
            stage.at("iter=$iter") { "peers=${roster.peers.value}" }
            race(
                List(4) { n -> { repeat(200) { roster.update { others -> others + PeerId("$n") } } } } +
                    { roster.tear(CloseReason.Normal) },
            )
            assertEquals(setOf(me), roster.peers.value, "iter=$iter: a peer came back on a torn seam")
        }
    }

    @Test
    fun oneCallerEndsTheSeam() = runConcurrencyStress { stage ->
        repeat(ITERATIONS) { iter ->
            val peers = List(4) { PeerId("$it") }
            val roster = RosterGate(me, EmptyRoster.Ends(CloseReason.RemoteRequested), peers.toSet())
            stage.at("iter=$iter") { "peers=${roster.peers.value}" }
            val told = race(peers.map { peer -> { roster.update { it - peer } } })
            assertEquals(1, told.count { it == RosterUpdate.ENDED }, "iter=$iter: $told")
        }
    }

    private suspend fun <T> race(racers: List<() -> T>): List<T> = coroutineScope {
        val go = CompletableDeferred<Unit>()
        val running = racers.map { racer -> async(Dispatchers.Default) { go.await(); racer() } }
        go.complete(Unit)
        running.awaitAll()
    }

    private companion object {
        const val ITERATIONS = 5000
    }
}
