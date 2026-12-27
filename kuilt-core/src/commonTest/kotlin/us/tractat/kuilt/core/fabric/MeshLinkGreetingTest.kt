@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** How a mesh opens a link, and how it tells a peer that came back from one that never left. */
class MeshLinkGreetingTest {
    private val me = PeerId("hub")
    private val a = PeerId("a")
    private val b = PeerId("b")

    // ── while a second link opens, the first goes on ──

    /** The second link would win. Its far end says hello and never lets this end in, so there is nothing to move to. */
    @Test
    fun aSecondLinkThatNeverOpensLeavesTheFirstAlone(): TestResult = test {
        val hub = hub()
        val first = join(hub, a, LOSES)
        val (mine, theirs) = watchedPair()
        val adding = async { runCatchingCancellable { hub.addLink(mine) } }
        theirs.send(meshGreeting(a, WINS).first())
        runCurrent()
        hub.broadcast(frame(1))
        runCurrent()
        val before = adding.isCompleted
        advanceTimeBy(GREETING_BOUND)
        runCurrent()
        assertAll(
            { assertEquals(listOf(1), first.heard, "the frame goes to the link that is open") },
            { assertFalse(before, "rig: the second link is still opening") },
            { assertIs<HelloAbsentException>(adding.getCompleted().exceptionOrNull()) },
            { assertEquals(1, mine.cuts, "the second link is cut at the limit") },
            { assertEquals(setOf(me, a), hub.peers.value) },
            { assertEquals(0, first.end.gone, "and the first is not touched") },
        )
    }

    @Test
    fun aCallerWhoGivesUpWhileALinkOpensCutsThatLinkOnly(): TestResult = test {
        val hub = hub()
        val first = join(hub, a, LOSES)
        val (mine, theirs) = watchedPair()
        val adding = launch { hub.addLink(mine) }
        theirs.send(meshGreeting(a, WINS).first())
        runCurrent()
        adding.cancel()
        runCurrent()
        assertAll(
            { assertTrue(adding.isCompleted) },
            { assertEquals(1, mine.cuts) },
            { assertEquals(setOf(me, a) to 0, hub.peers.value to first.end.gone) },
        )
    }

    @Test
    fun aLinkThatDiesBetweenTheTwoOpensLeavesTheFirstAlone(): TestResult = test {
        val hub = hub()
        val first = join(hub, a, LOSES)
        val (mine, theirs) = watchedPair()
        val adding = async { runCatchingCancellable { hub.addLink(mine) } }
        theirs.send(meshGreeting(a, WINS).first())
        runCurrent()
        theirs.close()
        runCurrent()
        assertAll(
            { assertTrue(adding.isCompleted && adding.getCompleted().isFailure, "at once, not at the limit") },
            { assertEquals(setOf(me, a) to 0, hub.peers.value to first.end.gone) },
        )
    }

    /** The far end has both links before this end does, and says goodbye on the one it leaves. That is not a farewell. */
    @Test
    fun aGoodbyeThatComesBeforeOurOwnChoiceEndsNothing(): TestResult = test {
        val hub = hub()
        val first = join(hub, a, LOSES)
        first.theirs.send(meshGoodbye())
        runCurrent()
        val between = hub.peers.value
        val goneBetween = first.end.gone
        val second = join(hub, a, WINS)
        hub.broadcast(frame(1))
        advanceTimeBy(DEFAULT_MESH_DRAIN_BOUND)
        runCurrent()
        assertAll(
            { assertEquals(setOf(me, a) to 0, between to goneBetween, "the peer stays, and so does its only link") },
            { assertEquals(listOf(1) to emptyList<Int>(), second.heard to first.heard, "then the better link has the traffic") },
            { assertEquals(1, first.end.gone, "and the old one goes") },
        )
    }

    /** The far end may send as soon as it has let us in. Nothing of that is lost or overtaken while we take the link in. */
    @Test
    fun whatComesRightBehindTheOpenIsDeliveredInOrder(): TestResult = test {
        val (mine, theirs) = connectionPair()
        theirs.greetMesh(a, WINS)
        repeat(3) { theirs.send(meshData(frame(it))) }
        val hub = hub()
        hub.addLink(mine)
        val heard = mutableListOf<Int>()
        backgroundScope.launch { hub.incoming.collect { heard += it.toByteArray().single().toInt() } }
        runCurrent()
        assertEquals(listOf(0, 1, 2), heard)
    }

    /**
     * A frame that is under way still waits for room when the far end's goodbye comes. Closing on that goodbye alone
     * would lose it, and nobody would be told.
     */
    @Test
    fun aDrainedLinkIsClosedOnlyOnceOurOwnTailIsThrough(): TestResult = test {
        val hub = hub()
        val first = join(hub, a, LOSES, reports = false)
        val big = ByteArray(LinkWindow.DEFAULT.bytes) { 7 }
        val sending = async { hub.broadcast(big) }
        runCurrent()
        val waiting = sending.isActive
        join(hub, a, WINS)
        first.theirs.send(meshGoodbye())
        runCurrent()
        val closedEarly = first.end.gone
        first.report()
        runCurrent()
        assertAll(
            { assertTrue(waiting, "rig: the frame is longer than the room there is") },
            { assertEquals(0, closedEarly, "not while our frame waits") },
            { assertEquals(1 + big.size + 1, first.pieceBytes, "all of the frame came, then the goodbye") },
            { assertEquals(1, first.end.gone, "and then it is closed, well before the drain's own limit") },
        )
    }

    // ── what is counted as a drop ──

    @Test
    fun aSeamCountsEachPeerItLetsGoAndItsOwnEndOnce(): TestResult = test {
        val memory = LinkMemory(me)
        val counts = mutableListOf<Pair<String, Long>>()
        fun note(what: String) { runCurrent(); counts += what to memory.drops }

        val hub = hub(memory)
        note("a hub with nobody")
        val first = join(hub, a, LOSES)
        join(hub, a, WINS)
        advanceTimeBy(DEFAULT_MESH_DRAIN_BOUND)
        note("a double dial settled")
        assertEquals(1, first.end.gone, "rig: it was settled")
        val other = join(hub, b, WINS)
        other.theirs.close()
        note("one peer lost")
        join(hub, b, WINS)
        hub.close()
        note("closed with two peers")
        hub.close()
        note("closed again")
        hub(memory).close()
        note("closed with nobody")

        val (mine, theirs) = connectionPair()
        val dialled = async { peerMesh(memory, listOf(mine), dispatcher()) }
        theirs.greetMesh(a, WINS)
        val peer = dialled.await()
        note("a peer mesh")
        theirs.close()
        note("which lost its last peer")
        assertIs<SeamState.Torn>(peer.state.value)

        assertEquals(
            listOf(
                "a hub with nobody" to 0L, "a double dial settled" to 0L, "one peer lost" to 1L, "closed with two peers" to 2L,
                "closed again" to 2L, "closed with nobody" to 2L, "a peer mesh" to 2L, "which lost its last peer" to 3L,
            ),
            counts,
        )
    }

    /**
     * This end told the far end its older count on that link, so the far end may rank it below the dead one. The next
     * dial says the new count.
     */
    @Test
    fun aLinkOpenedBeforeThePeerWasLetGoIsRefused(): TestResult = test {
        val hub = hub()
        val first = join(hub, a, LOSES)
        val (mine, theirs) = watchedPair()
        val (hello, open) = meshGreeting(a, WINS)
        val adding = launch { hub.addLink(mine) }
        theirs.send(hello)
        runCurrent()
        first.theirs.close()
        runCurrent()
        val between = hub.peers.value
        theirs.send(open)
        runCurrent()
        val after = hub.peers.value
        join(hub, a, WINS)
        assertAll(
            { assertEquals(setOf(me), between, "rig: the peer was let go while the link opened") },
            { assertTrue(adding.isCompleted && !adding.isCancelled, "a refusal is not a failure") },
            { assertEquals(setOf(me) to 1, after to mine.gone) },
            { assertEquals(setOf(me, a), hub.peers.value, "the next dial is let in") },
        )
    }

    // ── who is let in ──

    /** The time limit is a cancellation by type, and the caller was not cancelled. */
    @Test
    fun anAdmissionThatRunsOutOfItsOwnTimeDoesNotCancelTheCaller(): TestResult = test {
        val hub = hubMesh(LinkMemory(me), emptyList(), dispatcher(), admission = { _, _ -> withTimeout(1.seconds) { awaitCancellation() } })
        val (mine, theirs) = watchedPair()
        theirs.greetMesh(a, WINS)
        var failure: Throwable? = null
        val caller = launch {
            try {
                hub.addLink(mine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = e
            }
        }
        advanceTimeBy(1.seconds)
        runCurrent()
        assertAll(
            { assertIs<LinkGreetingException>(failure) },
            { assertTrue(caller.isCompleted && !caller.isCancelled) },
            { assertEquals(setOf(me) to 1, hub.peers.value to mine.cuts) },
        )
    }

    /** One transport tells slow from dead by itself and the other is told by the greeting. Both carry the mesh. */
    @Test
    fun oneMeshRunsLinksThatAgreedOnDifferentThings(): TestResult = test {
        val hub = hub()
        val shared = join(hub, a, WINS)
        val (mine, theirs) = watchedPair(native = setOf(Paced))
        val settings = LinkSettings(offers = setOf(Replaceable), needs = emptySet())
        val hello = LinkHello(b, settings.offers)
        theirs.send(Hello.encode(hello))
        theirs.send(requireNotNull(AgreedFeatures(hello, hello).open(OwnEnd(settings.window, DEFAULT_PACED_FRAME_BYTES, ReplaceableSettings(WINS, 0, 0)))))
        hub.addLink(mine)
        val raw = mutableListOf<String>()
        backgroundScope.launch { theirs.incoming.collect { raw += it.toHexString() } }
        hub.broadcast(frame(5))
        runCurrent()
        val both = hub.capability.value.features[Paced]
        shared.theirs.close()
        runCurrent()
        assertAll(
            { assertEquals(listOf(5), shared.heard, "paced: in pieces, and reported") },
            { assertEquals("0205", raw.last(), "native: the mesh's frame as it is") },
            { assertEquals(FeatureSupport.Shared, both, "what holds of every link") },
            { assertEquals(FeatureSupport.Native, hub.capability.value.features[Paced], "once only that link is left") },
        )
    }

    /** That one is a rule about two links. A transport that says it has it by itself says nothing a mesh can use. */
    @Test
    fun aTransportThatClaimsTheRuleBetweenLinksIsRefused(): TestResult = test {
        val hub = hub()
        val (mine, theirs) = watchedPair(native = setOf(Replaceable))
        val hello = LinkHello(a, setOf(Paced))
        theirs.send(Hello.encode(hello))
        theirs.send(requireNotNull(AgreedFeatures(hello, hello).open(OwnEnd(LinkWindow.DEFAULT, DEFAULT_PACED_FRAME_BYTES, ReplaceableSettings(WINS, 0, 0)))))
        val failure = runCatchingCancellable { hub.addLink(mine) }.exceptionOrNull()
        assertAll(
            { assertIs<LinkFeatureException>(failure) },
            { assertEquals(1, mine.cuts) },
            { assertEquals(setOf(me), hub.peers.value) },
        )
    }

    // ── slow is not dead ──

    /** Its app takes a minute over what the window holds. It is never quiet for a whole limit, so it stays. */
    @Test
    fun aMemberThatReadsSlowlyIsKept(): TestResult = test {
        val (near, far) = steppedConnectionPair(roomBytes = 32 * 1024)
        val small = DeliveryPolicy(capacity = 1)
        val dialling = async { peerMesh(LinkMemory(a), listOf(far), dispatcher(), policy = small) }
        val hub = hub()
        hub.addLink(near)
        val slow = dialling.await()
        val heard = mutableListOf<Int>()
        backgroundScope.launch { slow.incoming.collect { delay(DEFAULT_MESH_STALL_BOUND / 2); heard += it.toByteArray().first().toInt() } }
        val sending = launch { repeat(20) { hub.broadcast(ByteArray(MAX_PIECE_BYTES / 2) { _ -> it.toByte() }) } }
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        val waited = sending.isActive
        sending.join()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND * 20)
        assertAll(
            { assertTrue(waited, "rig: the sender had to wait for it") },
            { assertEquals(List(20) { it }, heard) },
            { assertEquals(setOf(me, a), hub.peers.value) },
        )
    }

    // ── what an app gets that forgets its count ──

    /** It keeps its loom from then on. The first dial can lose. It teaches the new memory the old count, or ends a seam. */
    @Test
    fun anAppThatStartsAgainIsBackAtTheSecondDialAtTheLatest(): TestResult = test {
        val dials = listOf(0, 1, 5).associateWith { earlier ->
            val hub = hub()
            val before = LinkMemory(a).also { memory -> repeat(earlier) { memory.dropped() } }
            dial(hub, before, WINS).vanish()
            val after = LinkMemory(a)
            (1..5).first { dial(hub, after, LOSES).isIn() }
        }
        assertEquals(mapOf(0 to 2, 1 to 2, 5 to 2), dials, "with the draw against every dial")
    }

    /** With a memory for each dial and nothing counted before, every dial ties, and the draw decides each one anew. */
    @Test
    fun aNewMemoryForEachDialLeavesItToTheDraw(): TestResult = test {
        val hub = hub()
        dial(hub, LinkMemory(a), MIDDLING).vanish()
        val lost = List(10) { dial(hub, LinkMemory(a), LOSES).isIn() }
        val won = dial(hub, LinkMemory(a), WINS).isIn()
        assertAll(
            { assertEquals(List(10) { false }, lost, "a worse draw loses however often") },
            { assertTrue(won, "a better one wins") },
        )
    }

    /**
     * With a memory for each dial and a dead link that had counted, the best draw loses too. What ends it is the hub: it
     * lets others go, or it writes to the dead link and hears nothing.
     */
    @Test
    fun aNewMemoryForEachDialIsKeptOutUntilTheHubMovesOn(): TestResult = test {
        suspend fun keptOut(): Mesh {
            val hub = hub()
            dial(hub, LinkMemory(a).also { memory -> repeat(2) { memory.dropped() } }, LOSES).vanish()
            assertEquals(List(10) { false }, List(10) { dial(hub, LinkMemory(a), WINS).isIn() }, "the best draw loses however often")
            return hub
        }
        val counting = keptOut()
        val afterDrops = List(3) {
            join(counting, b, WINS).theirs.close()
            runCurrent()
            dial(counting, LinkMemory(a), LOSES).isIn()
        }
        val writing = keptOut()
        writing.broadcast(frame(1))
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        val afterTheWrite = dial(writing, LinkMemory(a), LOSES).isIn()
        assertAll(
            { assertEquals(listOf(false, false, true), afterDrops, "once the hub's count is past the dead link's") },
            { assertTrue(afterTheWrite, "or once its write went unanswered for the limit") },
        )
    }

    // ── the rig ──

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }
    private fun TestScope.dispatcher() = StandardTestDispatcher(testScheduler)
    private fun frame(n: Int) = byteArrayOf(n.toByte())

    private suspend fun TestScope.hub(memory: LinkMemory = LinkMemory(me)): Mesh = hubMesh(memory, emptyList(), dispatcher(), Always(HUBS))
    /** This end of a link, which counts how it was let go of. */
    private class Watched(private val delegate: Connection, native: Set<LinkFeature>) : Connection by delegate {
        override val traits: LinkTraits = testLinkTraits(native = native)
        var cuts = 0
        var closes = 0
        val gone get() = cuts + closes

        /** From here on, nothing this end does reaches the far one, not even its close. */
        var vanished = false

        override suspend fun send(frame: ByteArray) { if (!vanished) delegate.send(frame) }
        override suspend fun close() { closes++; if (!vanished) delegate.close() }
        override suspend fun abort() { cuts++; if (!vanished) delegate.abort() }
    }

    private fun watchedPair(native: Set<LinkFeature> = emptySet()): Pair<Watched, Connection> {
        val (mine, theirs) = connectionPair()
        return Watched(mine, native) to theirs
    }

    /** A far end played by hand, with what it has heard. */
    private class FarEnd(val end: Watched, val theirs: Connection, val reports: Boolean) {
        val heard = mutableListOf<Int>()
        var pieceBytes = 0
        private var pieces = 0L

        suspend fun report() = theirs.send(PacedFrame.report(pieces))

        suspend fun read() = theirs.incoming.collect { raw ->
            val piece = runCatchingCancellable { PacedFrame.decode(raw) }.getOrNull() as? PacedFrame.Piece ?: return@collect // the greeting is no paced frame
            pieces++
            pieceBytes += piece.payload.size
            // Only a [frame], which is one piece: the later pieces of a long one do not start with the mesh's byte.
            if (piece.payload.size == MeshWire.TYPE_BYTES + 1) meshPayloadOrNull(raw)?.let { heard += it.single().toInt() }
            if (reports) report()
        }
    }

    /** Links [peer] to [hub] with a far end played by hand, which draws [nonce]. */
    private suspend fun TestScope.join(hub: Mesh, peer: PeerId, nonce: ByteArray, reports: Boolean = true): FarEnd {
        val (mine, theirs) = watchedPair()
        val far = FarEnd(mine, theirs, reports)
        theirs.greetMesh(peer, nonce)
        backgroundScope.launch { far.read() }
        hub.addLink(mine)
        runCurrent()
        return far
    }

    /** A seam that dialled [hub], and whether the hub took it. */
    private inner class Dialled(private val scope: TestScope, private val seam: Mesh, private val end: Watched) {
        /** This end lets go, and the hub hears nothing of it. */
        suspend fun vanish() {
            end.vanished = true
            seam.close()
            scope.runCurrent()
        }

        /** After any choice has settled: whether the hub hears this end, and has not turned it away. */
        fun isIn(): Boolean {
            scope.advanceTimeBy(DEFAULT_MESH_DRAIN_BOUND * 2)
            scope.runCurrent()
            return seam.state.value !is SeamState.Torn
        }
    }

    /** One dial of a loom: a new seam of [a] with the count that [memory] has. */
    private suspend fun TestScope.dial(hub: Mesh, memory: LinkMemory, nonce: ByteArray): Dialled {
        val (mine, theirs) = watchedPair()
        val opening = async { peerMesh(memory, listOf(mine), dispatcher(), Always(nonce)) }
        hub.addLink(theirs)
        return Dialled(this, opening.await(), mine).also { runCurrent() }
    }

    private companion object {
        val WINS = meshNonce(0)
        val MIDDLING = meshNonce(0x40)
        val HUBS = meshNonce(0x60)
        val LOSES = meshNonce(0x50)
        val GREETING_BOUND = 10.seconds
    }
}
