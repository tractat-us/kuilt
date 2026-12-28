@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.reflect.KClass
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
    private val c = PeerId("c")

    // ── several links at the start ──

    /** How one link of three does not open, and what a dial over that link alone is told. */
    private enum class Failing(val toldAlone: KClass<out Exception>) {
        SAYS_NOTHING(HelloAbsentException::class),
        LEAVES_AT_ONCE(HelloAbsentException::class),
        IS_NO_KUILT(HelloBadMagicException::class),
        BREAKS_OUR_HELLO(LinkNotOpenedException::class),
        ENDS_IT(LinkNotOpenedException::class),
        BREAKS_OUR_OPEN(LinkNotOpenedException::class),
        BREAKS_OUR_READ(LinkNotOpenedException::class),
        SAYS_NO_MORE(LinkNotOpenedException::class),
        SAYS_A_BAD_OPEN(LinkNotOpenedException::class),
        HAS_NO_SUCH_FEATURE(LinkNotOpenedException::class),
        OUTLASTS_OUR_ADMISSION(LinkNotOpenedException::class),
    }

    private suspend fun failingLink(how: Failing): Watched {
        val (mine, theirs) = connectionPair()
        val (hello, open) = meshGreeting(b, WINS)
        when (how) {
            Failing.SAYS_NOTHING -> Unit
            Failing.LEAVES_AT_ONCE -> theirs.close()
            Failing.IS_NO_KUILT -> theirs.send("GET / HTTP/1.1".encodeToByteArray())
            Failing.HAS_NO_SUCH_FEATURE -> theirs.send(Hello.encode(LinkHello(b, emptySet())))
            else -> theirs.send(hello)
        }
        when (how) {
            Failing.ENDS_IT -> theirs.close()
            Failing.SAYS_A_BAD_OPEN -> theirs.send(open + 0)
            else -> Unit
        }
        val broken = object : Connection by mine {
            private var sent = 0
            private val breaksAt = mapOf(Failing.BREAKS_OUR_HELLO to 1, Failing.BREAKS_OUR_OPEN to 2)[how]
            override suspend fun send(frame: ByteArray) {
                if (++sent == breaksAt) throw IllegalStateException("reset") else mine.send(frame)
            }
            override val incoming = if (how != Failing.BREAKS_OUR_READ) mine.incoming else flow {
                emit(mine.incoming.first())
                throw IllegalStateException("reset")
            }
        }
        return Watched(broken, emptySet())
    }

    /** Lets everybody in but [b], over whom it runs out of a time limit of its own if [how] says so. */
    private fun admissionFor(how: Failing) = LinkAdmission { _, id ->
        if (id == b && how == Failing.OUTLASTS_OUR_ADMISSION) withTimeout(1.seconds) { awaitCancellation() } else true
    }

    @Test
    fun aLinkThatDoesNotOpenCostsItselfOnly(): TestResult = test {
        Failing.entries.forEach { how ->
            val memory = LinkMemory(me)
            val (toA, a1) = watchedPair()
            val (toC, c1) = watchedPair()
            a1.greetMesh(a, WINS)
            c1.greetMesh(c, WINS)
            val failing = failingLink(how)
            val told = mutableListOf<Pair<Connection, Exception>>()
            val mesh = peerMesh(
                memory, listOf(toA, failing, toC), dispatcher(), admission = admissionFor(how),
                onLinkNotOpened = { link, why -> told += link to why },
            )
            runCurrent()
            assertAll(
                { assertEquals(setOf(me, a, c), mesh.peers.value, "$how: the other two are in") },
                { assertEquals(0 to 0, toA.gone to toC.gone, "$how: and their links are not touched") },
                { assertEquals(1, failing.cuts, "$how") },
                { assertEquals(0, memory.drops, "$how: nobody was in and then let go") },
                { assertEquals(listOf<Connection>(failing), told.map { it.first }, "$how: the caller can write down which") },
                { assertTrue(how.toldAlone.isInstance(told.single().second), "$how: and why, not ${told.single().second}") },
            )
            mesh.close()
        }
    }

    /** A dial that was turned away has to hear it, and so has one that turned the only other peer away itself. */
    @Test
    fun aMeshThatIsLeftWithNoLinkSaysWhy(): TestResult = test {
        Failing.entries.forEach { how ->
            val alone = runCatchingCancellable { peerMesh(LinkMemory(me), listOf(failingLink(how)), dispatcher(), admission = admissionFor(how)) }
            val (mine, theirs) = watchedPair()
            theirs.greetMesh(a, WINS)
            val most = admissionFor(how)
            val both = runCatchingCancellable {
                peerMesh(LinkMemory(me), listOf(mine, failingLink(how)), dispatcher(), admission = { who, id -> id != a && most.admit(who, id) })
            }
            assertAll(
                { assertTrue(how.toldAlone.isInstance(alone.exceptionOrNull()), "$how: ${alone.exceptionOrNull()}") },
                { assertTrue(how.toldAlone.isInstance(both.exceptionOrNull()), "$how, and the other one turned away here: ${both.exceptionOrNull()}") },
            )
        }
    }

    /** That is this end's own code, and likely a bug. A mesh that went on would hide it. */
    @Test
    fun anAdmissionThatBreaksFailsTheWholeCall(): TestResult = test {
        val (toA, a1) = watchedPair()
        val (toB, b1) = watchedPair()
        a1.greetMesh(a, WINS)
        b1.greetMesh(b, WINS)
        val outcome = runCatchingCancellable {
            peerMesh(LinkMemory(me), listOf(toA, toB), dispatcher(), admission = { _, id -> check(id != b) { "a bug" }; true })
        }
        assertAll(
            { assertEquals("a bug", outcome.exceptionOrNull()?.message) },
            { assertEquals(1 to 1, toA.cuts to toB.cuts, "both are cut") },
        )
    }

    /**
     * Two real meshes send as soon as they are linked to this one, which still waits for a third. That one costs this
     * end the whole limit of the greeting, and the two may not take this end for stopped meanwhile.
     */
    @Test
    fun aFarEndThatIsAsleepDoesNotCostUsTheOthers(): TestResult = test {
        val cases = listOf(Failing.SAYS_NOTHING, Failing.SAYS_NO_MORE).flatMap { how -> listOf(DEFAULT_MESH_STALL_BOUND, 2.seconds).map { how to it } }
        cases.forEach { (how, theirBound) ->
            val far = listOf(a, c).map { id ->
                val (mine, theirs) = watchedPair()
                val mesh = async { hubMesh(LinkMemory(id), listOf(theirs), dispatcher(), stallBound = theirBound).also { it.broadcast(frame(id.value.first().code)) } }
                mine to mesh
            }
            val startedAt = currentTime
            val mesh = peerMesh(LinkMemory(me), listOf(far[0].first, failingLink(how), far[1].first), dispatcher())
            val took = currentTime - startedAt
            val heard = mutableListOf<Int>()
            backgroundScope.launch { mesh.incoming.collect { heard += it.toByteArray().single().toInt() } }
            advanceTimeBy(1.seconds)
            runCurrent()
            assertAll(
                { assertEquals(GREETING_BOUND.inWholeMilliseconds, took, "rig: it waited for the third") },
                { assertEquals(setOf(me, a, c), mesh.peers.value, "$how, $theirBound") },
                { assertEquals(listOf(setOf(me, a), setOf(me, c)), far.map { it.second.getCompleted().peers.value }, "$how, $theirBound: nor did they let us go") },
                { assertEquals(listOf(a, c).map { it.value.first().code }, heard.sorted(), "what they sent meanwhile is here") },
            )
            mesh.close()
        }
    }

    /** One comes and goes while another still opens. The mesh has not begun, so it is not over. */
    @Test
    fun aPeerThatLeavesWhileAnotherOpensDoesNotEndTheMesh(): TestResult = test {
        suspend fun build(another: Boolean): Mesh {
            val (toA, a1) = watchedPair()
            val (toC, c1) = watchedPair()
            a1.greetMesh(a, WINS)
            val building = async { peerMesh(LinkMemory(me), listOf(toA, toC), dispatcher()) }
            advanceTimeBy(1.seconds)
            a1.close()
            advanceTimeBy(1.seconds)
            if (another) c1.greetMesh(c, WINS) else c1.close()
            return building.await().also { runCurrent() }
        }
        val withOne = build(another = true)
        val withNobody = build(another = false)
        assertAll(
            { assertEquals(setOf(me, c), withOne.peers.value) },
            { assertEquals<SeamState>(SeamState.Woven, withOne.state.value) },
            { assertEquals<SeamState>(SeamState.Torn(CloseReason.RemoteRequested), withNobody.state.value, "one was here, and nobody is") },
        )
    }

    // ── a loser that cannot be closed at once ──

    /** The end of a link whose transport has a full queue. Whatever is written waits, a close too, until the link is cut. */
    private class Clogged(private val delegate: Connection) : Connection by delegate {
        var full = false
        var cuts = 0
        private val cut = CompletableDeferred<Unit>()

        private suspend fun queue() {
            if (!full) return
            cut.await()
            throw IllegalStateException("cut")
        }

        override suspend fun send(frame: ByteArray) { queue(); delegate.send(frame) }
        override suspend fun close() { queue(); delegate.close() }
        override suspend fun abort() { cuts++; cut.complete(Unit); delegate.abort() }
    }

    /** [a] comes back on a second link. Returns the first, the far ends of both, and what the hub's app hears. */
    private suspend fun TestScope.comesBack(hub: Mesh, fullFirst: Boolean): Triple<Clogged, Connection, MutableList<Int>> {
        val (near, old) = connectionPair()
        val first = Clogged(near)
        old.greetMesh(a, LOSES)
        hub.addLink(first)
        val heard = mutableListOf<Int>()
        backgroundScope.launch { hub.incoming.collect { heard += it.toByteArray().single().toInt() } }
        first.full = fullFirst
        val second = join(hub, a, WINS)
        first.full = true
        second.theirs.send(meshData(frame(7)))
        runCurrent()
        return Triple(first, old, heard)
    }

    /** Its far end is gone, so no goodbye comes and ours cannot be written. The bound cuts it, and the peer is heard. */
    @Test
    fun aDeadLinkThatLosesDoesNotHoldBackItsPeerPastTheBound(): TestResult = test {
        val hub = hub()
        val (first, _, heard) = comesBack(hub, fullFirst = true)
        val before = heard.toList()
        advanceTimeBy(DEFAULT_MESH_DRAIN_BOUND)
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the new link's frame waits for the old one's tail") },
            { assertEquals(listOf(7), heard, "at the bound, and not when the old link's own clock runs out") },
            { assertEquals(1, first.cuts, "a close would wait behind the queue") },
            { assertEquals(setOf(me, a), hub.peers.value) },
        )
    }

    /** Both goodbyes are through, and then the far end reads no more. The close waits, and nobody waits for the close. */
    @Test
    fun aCloseThatWaitsDoesNotHoldBackThePeer(): TestResult = test {
        val hub = hub()
        val (first, old, heard) = comesBack(hub, fullFirst = false)
        val before = heard.toList()
        old.send(meshGoodbye())
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the new link's frame waits for the old one's tail") },
            { assertEquals(listOf(7), heard, "as soon as the tail is through") },
            { assertEquals(0, first.cuts, "rig: it was closed, not cut") },
        )
    }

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
            { assertIs<LinkNotOpenedException>(adding.getCompleted().exceptionOrNull()) },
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
        val closedUnread = first.end.gone
        first.report()
        runCurrent()
        assertAll(
            { assertTrue(waiting, "rig: the frame is longer than the room there is") },
            { assertEquals(0, closedEarly, "not while our frame waits") },
            { assertEquals(1 + big.size + 1, first.pieceBytes, "all of the frame came, then the goodbye") },
            { assertEquals(0, closedUnread, "nor while the far end has still to say that it read the last piece") },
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
