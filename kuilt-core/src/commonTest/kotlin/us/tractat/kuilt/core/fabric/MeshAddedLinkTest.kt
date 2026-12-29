@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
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
import us.tractat.kuilt.test.fabric.OneSidedLink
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

    /** The mesh let the peer go after this link had said that it was there. The next dial is good. */
    @Test
    fun aLinkFromBeforeItsPeerWasLetGoIsStale(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = LOW)
        val opening = hub.startDialAndHold(a, nonce = HIGH)
        hub.loseItsLink()
        hub.letGo.complete(Unit)
        val late = opening.await()
        val next = hub.dial(a)
        assertAll(
            { assertEquals(AddedLink.Stale(a), late) },
            { assertEquals(AddedLink.Live(a), next) },
        )
    }

    /** This end has still to say how it stands with the peer, and says that the other link is lost. */
    @Test
    fun aLinkOnWhichTheLossCanStillBeSaidIsLive(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = LOW)
        val opening = hub.startDialAndHold(a, nonce = HIGH, inAdmission = true)
        hub.loseItsLink()
        hub.letGo.complete(Unit)
        assertEquals(AddedLink.Live(a), opening.await())
    }

    /** The far end ranks the two alike, so it moves to the new one as well. */
    @Test
    fun aLinkFromBeforeItsPeerWasLetGoIsKeptIfItOutranksTheLostOne(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = HIGH)
        val opening = hub.startDialAndHold(a, nonce = LOW)
        hub.loseItsLink()
        hub.letGo.complete(Unit)
        assertEquals(AddedLink.Live(a), opening.await())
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
    fun aLinkFromBeforeTheStallThatShutItsPeerOutIsRefused(): TestResult = refusedAfterTheStall(redialOf = null)

    /** A redial would outrank the link that stalled. The peer is kept out all the same. */
    @Test
    fun aRedialFromBeforeTheStallThatShutItsPeerOutIsRefusedToo(): TestResult = refusedAfterTheStall(redialOf = a)

    private fun refusedAfterTheStall(redialOf: PeerId?): TestResult = test {
        val hub = Hub(this)
        hub.stall(a)
        hub.dial(a)
        // The greeting has 10 s, as the stall has. So the frame that is not taken goes first.
        hub.stopTaking()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND / 2)
        // Past the admission, which a Hello is enough for. The far end's `Open` is still to come.
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(a, meshNonce(LOW))
        val opening = async { hub.mesh.addLink(mine, redialOf) }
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
            { assertEquals(emptyList(), changes, "the peer stays all the time") },
        )
    }

    /** An app that comes to the front dials, and just then the system says that the old socket is dead. The far end has heard nothing. */
    @Test
    fun aRedialIsKeptIfTheOldLinkIsFoundDeadMeanwhile(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a, nonce = LOW)
        val opening = hub.startDialAndHold(a, nonce = HIGH, redialOf = a)
        hub.loseItsLink()
        hub.letGo.complete(Unit)
        val answer = opening.await()
        assertAll(
            { assertEquals(AddedLink.Live(a), answer) },
            { assertEquals(setOf(me, a), hub.mesh.peers.value) },
        )
    }

    /** The far end finds out while the redial greets. It has said there that it had the other, and the redial outranks the dead link all the same. */
    @Test
    fun aRedialIsKeptIfTheFarEndFindsTheOldLinkDeadMeanwhile(): TestResult = test {
        val phone = testMesh("a")
        val hub = testMesh("hub")
        val old = connectionPair().let { (near, far) -> OneSidedLink(awake = far, asleep = near) }
        meet(phone to old.asleep, hub to old.awake)
        val (near, far) = connectionPair()
        val opening = async { phone.addLink(near.late(), redialOf = me) }
        val answer = async { hub.addLink(far.late()) }
        advanceTimeBy(LATE * 1.5)
        old.die()
        runCurrent()
        assertEquals(setOf(me), hub.peers.value, "rig: the hub found out while it greeted")
        val answers = listOf(opening.await(), answer.await())
        assertAll(
            { assertEquals(listOf<AddedLink>(AddedLink.Live(me), AddedLink.Live(a)), answers) },
            { assertEquals(setOf(me, a), hub.peers.value) },
        )
    }

    /** The far end remembers nothing of the link that this one still holds. The draw is against each dial. */
    @Test
    fun aFarEndThatStartedAgainIsReachedAtTheFirstRedial(): TestResult = test {
        val phone = testMesh("a", Always(meshNonce(HIGH)))
        val old = connectionPair().let { (near, far) -> OneSidedLink(near, far) }
        meet(phone to old.awake, testMesh("hub", Always(meshNonce(LOW))) to old.asleep)
        old.dieUnnoticed()
        val startedAgain = testMesh("hub", Always(meshNonce(HIGH)))
        val (near, far) = connectionPair()
        backgroundScope.launch { startedAgain.addLink(far) }
        val answer = phone.addLink(near, redialOf = me)
        runCurrent()
        assertAll(
            { assertEquals(AddedLink.Live(me), answer) },
            { assertEquals(setOf(me, a), startedAgain.peers.value) },
        )
    }

    /**
     * The first link opened at this end only, and died. The far end never had it, so it has lost nothing. It dials, and the draw is against
     * that link. The model of the rule has the case (`docs/superpowers/formal/link-rank`).
     */
    @Test
    fun aPeerThatNeverHadTheFirstLinkWinsWithItsOwnDial(): TestResult = test {
        val hub = Hub(this)
        val (mine, theirs) = connectionPair()
        theirs.greetMesh(a, meshNonce(LOW), LinkStanding.NEW)
        hub.mesh.addLink(mine)
        val (second, theirSecond) = connectionPair()
        theirSecond.greetMesh(a, meshNonce(HIGH), LinkStanding.NEW)
        assertEquals(AddedLink.Live(a), hub.mesh.addLink(second))
    }

    /** The mesh has lost one link and then another while this one opened. It had said here that the first was lost, and not the second. */
    @Test
    fun aLinkFromBeforeTheLastLossIsStaleThoughItSaidThatAnEarlierOneWasLost(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a)
        hub.loseItsLink()
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(a, meshNonce(HIGH))
        val opening = async { hub.mesh.addLink(mine) }
        theirs.send(hello)
        runCurrent()
        hub.dial(a, nonce = LOW)
        hub.loseItsLink()
        theirs.send(open)
        assertEquals(AddedLink.Stale(a), opening.await())
    }

    @Test
    fun aRedialOfAPeerThatIsNotListedIsAnOrdinaryDial(): TestResult = test {
        assertEquals(AddedLink.Live(a), Hub(this).dial(a, redialOf = a))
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
        val letGo = CompletableDeferred<Unit>()
        private var held = false
        private var opensLate = false
        private var last: Link? = null
        val mesh: Mesh = scope.unconnectedMesh()

        private fun TestScope.unconnectedMesh(): Mesh {
            val building = async {
                buildMesh(
                    LinkMemory(me), emptyList(), StandardTestDispatcher(testScheduler), Always(ByteArray(16) { MIDDLE }),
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

        /**
         * [peer] dials, and its link stays in the greeting until [letGo] completes: the far end's `Open` is late, so this end has written its
         * own. With [inAdmission] this end has not written it either.
         */
        fun startDialAndHold(peer: PeerId, nonce: Byte = LOW, redialOf: PeerId? = null, inAdmission: Boolean = false): Deferred<AddedLink> {
            held = inAdmission
            opensLate = !inAdmission
            val link = last
            return scope.async { mesh.addLink(linkTo(peer, nonce), redialOf) }.also {
                scope.runCurrent()
                held = false
                opensLate = false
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
            return Link(mine, mayOpen = letGo.takeIf { opensLate }).also { last = it }
        }
    }

    /** The far end's second frame, its `Open`, gets here once [mayOpen] completes. */
    private class Link(private val delegate: Connection, mayOpen: CompletableDeferred<Unit>?) : Connection by delegate {
        var onSend: suspend () -> Unit = {}
        override val incoming: Flow<ByteArray> = if (mayOpen == null) delegate.incoming else flow {
            var frames = 0
            delegate.incoming.collect { frame ->
                if (++frames == 2) mayOpen.await()
                emit(frame)
            }
        }

        override suspend fun send(frame: ByteArray) {
            onSend()
            delegate.send(frame)
        }

        override suspend fun abort() = delegate.close()
    }

    /**
     * Someone names the highest number under the id of [a], and leaves. Then the real one comes, its link dies unnoticed, and its app starts
     * again and dials. With that number still in use the two links would tie, and the draw is against the new one here.
     */
    @Test
    fun aNumberThatNoHonestEndNamesGoesWithItsLink(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x20)))
        val (mine, theirs) = connectionPair()
        theirs.greetMesh(a, meshNonce(LOW), LinkStanding(Long.MAX_VALUE, trustsNoLink = true))
        hub.addLink(mine)
        theirs.close()
        runCurrent()
        assertEquals(setOf(me), hub.peers.value, "rig: it has gone")

        val old = connectionPair().let { (near, far) -> OneSidedLink(near, far) }
        meet(hub to old.awake, testMesh("a", Always(meshNonce(LOW))) to old.asleep)
        advanceTimeBy(60.seconds)
        old.dieUnnoticed()
        val (near, far) = connectionPair()
        val atHub = async { hub.addLink(far) }
        val answers = testMesh("a", Always(meshNonce(HIGH))).addLink(near) to atHub.await()
        assertEquals<Pair<AddedLink, AddedLink>>(AddedLink.Live(me) to AddedLink.Live(a), answers)
    }

    /** The hub has a healthy link to [b], and dials [a], whom it doubts. The one who answers is [b], and that is no doubt about [b]. */
    @Test
    fun aRedialThatAnotherPeerAnswersDoesNotReplaceThatPeersLink(): TestResult = test {
        val hub = Hub(this)
        hub.dial(a)
        hub.dial(b, nonce = LOW)
        assertEquals(AddedLink.Duplicate(b), hub.dial(b, nonce = HIGH, redialOf = a))
    }

    /** The peer was let go while this link opened, and is back on another by now. So nothing refuses this one, and what is on it is read. */
    @Test
    fun aLinkFromBeforeALossIsADuplicateIfThePeerIsBack(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x20)))
        suspend fun dial(standing: LinkStanding): Connection {
            val (mine, theirs) = connectionPair()
            theirs.greetMesh(a, meshNonce(LOW), standing)
            hub.addLink(mine)
            return theirs
        }
        val first = dial(TRUSTING)
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(a, meshNonce(HIGH))
        val opening = async { hub.addLink(mine) }
        theirs.send(hello)
        runCurrent()
        first.close()
        runCurrent()
        assertEquals(setOf(me), hub.peers.value, "rig: it was let go")
        dial(LinkStanding.NEW)
        theirs.send(open)
        assertEquals<AddedLink>(AddedLink.Duplicate(a), opening.await())
    }

    private suspend fun TestScope.meet(vararg ends: Pair<Mesh, Connection>) {
        ends.map { (mesh, link) -> async { mesh.addLink(link) } }.forEach { assertTrue(it.await() is AddedLink.Live, "rig: they met") }
    }

    private fun Connection.late(): Connection = LateLink(this)

    /** What the far end sends takes [LATE] to get here. */
    private class LateLink(private val delegate: Connection) : Connection by delegate {
        override val incoming: Flow<ByteArray> = delegate.incoming.onEach { delay(LATE) }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val NEVER = CompletableDeferred<Unit>()
        val LATE = 100.milliseconds

        /** The smaller nonce wins. */
        const val LOW: Byte = 1
        const val MIDDLE: Byte = 0x20
        const val HIGH: Byte = 0x10
    }
}
