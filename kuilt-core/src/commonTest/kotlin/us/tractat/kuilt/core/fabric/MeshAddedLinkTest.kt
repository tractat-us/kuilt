@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What [Mesh.addLink] answers, and what a dial to a peer that is still listed does (#4572). */
class MeshAddedLinkTest {
    private val me = PeerId("hub")
    private val a = PeerId("a")
    private val b = PeerId("b")

    @Test
    fun theFirstLinkToAPeerIsLive(): TestResult = test {
        assertEquals(AddedLink.Live(a), Hub(this).dial(a))
    }

    @Test
    fun aSecondLinkThatLosesTheDrawIsADuplicate(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = LOW)
        assertEquals(AddedLink.Duplicate(a), hub.dial(a, nonce = HIGH))
    }

    @Test
    fun aSecondLinkThatWinsTheDrawIsLive(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = HIGH)
        assertEquals(AddedLink.Live(a), hub.dial(a, nonce = LOW))
    }

    @Test
    fun aLinkToThisVeryMeshIsItself(): TestResult = test {
        val hub = Hub(this)
        val (one, other) = connectionPair()
        val back = async { hub.mesh.addLink(other) }
        val answers = listOf(hub.mesh.addLink(one), back.await())
        assertAll(
            { assertEquals(listOf<AddedLink>(AddedLink.Itself, AddedLink.Itself), answers) },
            { assertEquals(setOf(me), hub.mesh.peers.value) },
        )
    }

    /** The mesh let the peer go after this link had said its count. The next dial is good. */
    @Test
    fun aLinkFromBeforeItsPeerWasLetGoIsStale(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a)
        val opening = hub.startDialAndHold(a)
        hub.loseItsLink()
        hub.letGo.complete(Unit)
        val late = opening.await()
        val next = hub.dial(a)
        assertAll(
            { assertEquals(AddedLink.Stale(a), late) },
            { assertEquals(AddedLink.Live(a), next) },
        )
    }

    @Test
    fun aLinkThatIsStillOpeningWhenTheMeshEndsIsToldSo(): TestResult = test {
        val hub = Hub(this)
        val opening = hub.startDialAndHold(a)
        hub.mesh.close()
        hub.letGo.complete(Unit)
        assertEquals(AddedLink.SeamOver, opening.await())
    }

    @Test
    fun aRefusalSaysHowLongIsLeftOfIt(): TestResult = test {
        val hub = Hub(this)
        repeat(2) { hub.stall(a) }
        val atOnce = hub.dial(a)
        advanceTimeBy(4.seconds)
        val later = hub.dial(a)
        assertAll(
            { assertEquals(AddedLink.Refused(a, wait = 10.seconds), atOnce) },
            { assertEquals(AddedLink.Refused(a, wait = 6.seconds), later) },
        )
    }

    /** The time is up and the timer has still to run. A wait of nothing would have the caller dial round and round until it has. */
    @Test
    fun aRefusalNeverSaysToWaitForNothing(): TestResult = test {
        val stalled = StalledPeers(DEFAULT_MESH_STALL_BOUND, testScheduler.timeSource, backgroundScope)
        repeat(2) { Wakeups().also { stalled.add(a, keptUpFor = Duration.ZERO, it) }.run() }
        runCurrent()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        val due = stalled.refusalOf(a)
        runCurrent()
        assertAll(
            { assertEquals(AddedLink.Refused(a, wait = 100.milliseconds), due) },
            { assertEquals(null, stalled.refusalOf(a)) },
        )
    }

    /** The app let it in, and then its peer stalled. To dial again now, as after a [AddedLink.Stale], would be in vain. */
    @Test
    fun aLinkFromBeforeTheStallThatShutItsPeerOutIsRefused(): TestResult = test {
        val hub = Hub(this)
        hub.stall(a)
        hub.dial(a)
        // The greeting has 10 s, as the stall has. So the frame that is not taken goes first.
        hub.stopTaking()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND / 2)
        // Past the admission, which a Hello is enough for. The far end's `Open` is still to come.
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(a, meshNonce(LOW))
        val opening = async { hub.mesh.addLink(mine) }
        theirs.send(hello)
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND / 2)
        runCurrent()
        assertAll(
            { assertEquals(setOf(me), hub.mesh.peers.value, "rig: it was let go") },
            { assertTrue(opening.isActive, "rig: it is still opening") },
        )
        theirs.send(open)
        assertEquals(AddedLink.Refused(a, wait = 10.seconds), opening.await())
    }

    /** The draw is against the new link, and without the parameter it loses ([aSecondLinkThatLosesTheDrawIsADuplicate]). */
    @Test
    fun aRedialOfAListedPeerWinsWhateverTheDraw(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = LOW)
        val changes = mutableListOf<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { hub.mesh.peers.drop(1).collect { changes += it } }
        val answer = hub.dial(a, nonce = HIGH, redialOf = a)
        advanceTimeBy(60.seconds)
        assertAll(
            { assertEquals(AddedLink.Live(a), answer) },
            { assertEquals(1, hub.memory.drops, "counted once") },
            { assertEquals(emptyList(), changes, "the peer stays all the time") },
        )
    }

    /** It has been let go, and that has been counted. */
    @Test
    fun aRedialOfAPeerThatIsNotListedCountsNothing(): TestResult = test {
        val hub = Hub(this)
        val answer = hub.dial(a, redialOf = a)
        assertAll(
            { assertEquals(AddedLink.Live(a), answer) },
            { assertEquals(0, hub.memory.drops) },
        )
    }

    @Test
    fun aRedialThatSomebodyElseAnswersIsALinkToThem(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a)
        val answer = hub.dial(b, redialOf = a)
        assertAll(
            { assertEquals(AddedLink.Live(b), answer) },
            { assertEquals(setOf(me, a, b), hub.mesh.peers.value) },
        )
    }

    private inner class Hub(private val scope: TestScope) {
        val memory = LinkMemory(me)
        val letGo = CompletableDeferred<Unit>()
        private var held = false
        private var last: Link? = null
        val mesh: Mesh = scope.unconnectedMesh()

        private fun TestScope.unconnectedMesh(): Mesh {
            val building = async {
                buildMesh(
                    memory, emptyList(), StandardTestDispatcher(testScheduler), Always(ByteArray(16) { MIDDLE }),
                    DeliveryPolicy.Reliable, { _, _ -> if (held) letGo.await(); true },
                    latchTornWhenDrained = false, DEFAULT_MESH_DRAIN_BOUND, DEFAULT_MESH_ORDERING_HOLD_CAPACITY, onDisplacement = {},
                    DEFAULT_MESH_STALL_BOUND, onLinkNotOpened = { _, _ -> }, testScheduler.timeSource,
                )
            }
            runCurrent()
            return building.getCompleted()
        }

        suspend fun dial(peer: PeerId, nonce: Byte = LOW, redialOf: PeerId? = null): AddedLink =
            mesh.addLink(linkTo(peer, nonce), redialOf).also { scope.runCurrent() }

        /** [peer] dials, and its link stays in the greeting until [letGo] completes. */
        fun startDialAndHold(peer: PeerId): Deferred<AddedLink> {
            held = true
            val link = last
            return scope.async { mesh.addLink(linkTo(peer, LOW)) }.also {
                scope.runCurrent()
                held = false
                last = link
            }
        }

        /** The link that is in use breaks under a frame. */
        suspend fun loseItsLink() {
            checkNotNull(last).onSend = { error("the link is dead") }
            mesh.broadcast(byteArrayOf(1))
            scope.runCurrent()
            assertEquals(setOf(me), mesh.peers.value, "it was let go")
        }

        suspend fun stall(peer: PeerId) {
            dial(peer)
            stopTaking()
            scope.advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
            scope.runCurrent()
            assertEquals(setOf(me), mesh.peers.value, "it was let go")
        }

        /** The link that is in use takes no more, and a frame is waiting for it. */
        suspend fun stopTaking() {
            checkNotNull(last).onSend = { NEVER.await() }
            mesh.broadcast(byteArrayOf(1))
        }

        private fun linkTo(peer: PeerId, nonce: Byte): Link {
            val (mine, theirs) = connectionPair()
            scope.backgroundScope.launch {
                try {
                    greetAndRead(theirs, peer, ByteArray(16) { nonce }, StandardTestDispatcher(scope.testScheduler))
                } catch (_: LinkNotOpenedException) {
                    // It was not let in.
                }
            }
            return Link(mine).also { last = it }
        }
    }

    private class Link(private val delegate: Connection) : Connection by delegate {
        var onSend: suspend () -> Unit = {}

        override suspend fun send(frame: ByteArray) {
            onSend()
            delegate.send(frame)
        }

        override suspend fun abort() = delegate.close()
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val NEVER = CompletableDeferred<Unit>()

        /** The smaller nonce wins. */
        const val LOW: Byte = 1
        const val MIDDLE: Byte = 0x20
        const val HIGH: Byte = 0x10
    }
}
