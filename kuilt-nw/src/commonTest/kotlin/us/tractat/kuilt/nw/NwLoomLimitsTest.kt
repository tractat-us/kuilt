@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler lets time pass by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What an app sets on [NwLoom] reaches the mesh that goes by it, and what cannot work is refused at once. */
class NwLoomLimitsTest {

    /** Of the loom made last. */
    private var radio = FakeNwRadio()

    /** A loom's own seam and a peer's, with one link that A dialled. */
    private class Pair(val a: Seam, val b: NwSeam, val link: Link)

    private suspend fun TestScope.met(loom: NwLoom): Pair {
        val a = loom.weave(Rendezvous.New(Pattern("lobby")))
        val b = NwSeam(PeerId("b"), FakeNwApi(radio, deviceId = "b", serviceName = "b"), seamScope(), Random(2))
        val link = radio.connect("a", B)
        check(pumpUntil { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }
        return Pair(a, b, link)
    }

    private fun loom(
        policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        wovenPathGrace: Duration = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
        maxQueuedBytes: Int = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
        stallBound: Duration = NwLoom.DEFAULT_STALL_BOUND,
        replacementBound: Duration = NwLoom.DEFAULT_REPLACEMENT_BOUND,
    ): NwLoom {
        radio = FakeNwRadio()
        return NwLoom(
            FakeNwApi(radio, deviceId = "a", serviceName = "a"), "_kuilt._tcp", selfId = PeerId("a"), policy = policy, random = Random(1),
            wovenPathGrace = wovenPathGrace, weaveReturns = NwWeaveReturn.AtOnce, maxQueuedBytes = maxQueuedBytes, stallBound = stallBound,
            replacementBound = replacementBound,
        )
    }

    /** What a mesh does with a frame that the app's own buffer refuses: it costs the link, and a session goes on without that peer. */
    @Test
    fun aFrameThatAFailingBufferRefusesCostsItsPeerAndNotTheSession() = nwTest {
        val pair = met(loom(policy = DeliveryPolicy(capacity = 4, Overflow.FAIL)))
        val heard = mutableListOf<Int>()

        backgroundScope.launch { repeat(20) { pair.b.broadcast(byteArrayOf(it.toByte())) } }
        testScheduler.advanceTimeBy(1.seconds)
        val peers = pair.a.peers.value
        val state = pair.a.state.value
        backgroundScope.launch { pair.a.incoming.collect { heard += it.toByteArray().single().toInt() } }
        testScheduler.advanceTimeBy(1.seconds)
        pair.a.close()

        assertAll(
            { assertEquals(setOf(PeerId("a")), peers) },
            { assertIs<SeamState.Weaving>(state) },
            { assertEquals(listOf(0, 1, 2, 3), heard, "what fitted is still read") },
        )
    }

    @Test
    fun aSendWaitsOnceMoreThanTheLimitIsQueued() = nwTest {
        val sent = listOf(1_000, NwLoom.DEFAULT_MAX_QUEUED_BYTES).associateWith { limit ->
            val pair = met(loom(maxQueuedBytes = limit))
            radio.holdSends(checkNotNull(pair.link.endOn("a"))) // So nothing leaves its window.
            var through = 0
            val sending = backgroundScope.launch {
                repeat(5) {
                    pair.a.broadcast(ByteArray(100_000))
                    through++
                }
            }
            testScheduler.advanceTimeBy(1.seconds)
            sending.cancel()
            pair.a.close()
            pair.b.close()
            through
        }

        assertAll(
            { assertTrue(sent.getValue(1_000) < 5, "$sent") },
            { assertEquals(5, sent.getValue(NwLoom.DEFAULT_MAX_QUEUED_BYTES), "rig: the default has room for all of them") },
        )
    }

    /** Which of two links stays depends on the random draw, so there are several rounds. In each, the first link has a frame that never arrives. */
    @Test
    fun aReplacedLinkIsCutAfterTheReplacementBound() = nwTest {
        val pair = met(loom(replacementBound = 1.seconds))
        val first = checkNotNull(pair.link.endOn("a"))
        pair.link.let { listOf(it.endOn("a"), it.endOn("b")) }.forEach { radio.holdSends(checkNotNull(it)) }
        pair.a.broadcast(byteArrayOf(1))
        var replaced = false
        for (round in 1..20) {
            val next = checkNotNull(radio.connect("a", B).endOn("a"))
            testScheduler.advanceTimeBy(1.milliseconds)
            replaced = radio.isLive(next)
            if (replaced) break
        }
        check(replaced) { "rig: no second link won in 20 draws" }

        testScheduler.advanceTimeBy(900.milliseconds)
        val before = radio.isLive(first)
        testScheduler.advanceTimeBy(200.milliseconds)
        val after = radio.isLive(first)
        pair.a.close()

        assertAll({ assertTrue(before, "it has time to finish") }, { assertEquals(false, after, "and no more than the limit says") })
    }

    /** The mesh would refuse them too, but only at the weave, far from the call that named them. */
    @Test
    fun aLimitOutOfItsRangeIsRefusedWhenTheLoomIsMade() {
        fun refused(name: String, make: () -> NwLoom) = assertContains(assertFailsWith<IllegalArgumentException> { make() }.message.orEmpty(), name)
        assertAll(
            { refused("wovenPathGrace") { loom(wovenPathGrace = Duration.ZERO) } },
            { refused("wovenPathGrace") { loom(wovenPathGrace = Duration.INFINITE) } },
            { refused("stallBound") { loom(stallBound = Duration.ZERO) } },
            { refused("stallBound") { loom(stallBound = Duration.INFINITE) } },
            { refused("replacementBound") { loom(replacementBound = Duration.ZERO) } },
            { refused("replacementBound") { loom(replacementBound = Duration.INFINITE) } },
            { refused("maxQueuedBytes") { loom(maxQueuedBytes = 0) } },
        )
        loom(wovenPathGrace = 1.minutes, stallBound = 1.milliseconds, replacementBound = 1.milliseconds, maxQueuedBytes = 1)
    }

    private companion object {
        val B = NwEndpoint(id = "ep-b", serviceName = "b")
    }
}
