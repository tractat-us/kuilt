@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Leaving a channel of a [MuxClientLoom] and weaving its name again (#3046), against a real
 * [MuxServerLoom] hub.
 *
 * A handle its caller closed is finished: the next weave of its name and identity is a new, live
 * [Seam], which nothing the old handle does afterwards can touch. A handle that is open, or torn only
 * because its base tore, is the same [Seam], healed in place.
 *
 * Each property runs as the loom's default identity and as a chosen one, because closing a channel
 * takes a different path for each: only a chosen identity's base goes with its last channel. Every
 * interleaving is forced, by a gate on the dial or by weaving from inside the close, never raced.
 */
class MuxClientLoomRejoinTest {

    // ── After a finished close ──────────────────────────────────────────────────

    @Test
    fun aRejoinAfterAFinishedCloseIsANewLiveSeam() = asEachIdentity { me ->
        val room = room(TABLE)
        room(LOBBY)
        val lobby = join(LOBBY, me)
        val first = join(TABLE, me)
        first.say("first")
        first.close()

        val second = join(TABLE, me)
        second.say("second")
        val heard = async { second.incoming.first().decodeToString() }
        room.seam.broadcast("welcome".encodeToByteArray())
        runCurrent()

        assertAll(
            { assertNotSame(first, second, "a closed handle is finished, so the rejoin is a new seam") },
            { assertIs<SeamState.Woven>(second.state.value, "the new seam is live") },
            { assertIs<SeamState.Torn>(first.state.value, "the old one stays torn") },
            { assertEquals(setOf("first", "second"), room.heard.value, "the hub's room hears the rejoined seam") },
            { assertTrue(heard.isCompleted, "and the rejoined seam hears the room") },
            { assertIs<SeamState.Woven>(lobby.state.value, "the other room is untouched") },
            { assertEquals(1, dials, "and all of it rode one link") },
        )
    }

    @Test
    fun aRejoinWithNoOtherRoomOpenIsANewLiveSeam() = asEachIdentity { me ->
        val room = room(TABLE)
        val first = join(TABLE, me)
        first.say("first")
        first.close()

        val second = join(TABLE, me)
        second.say("second")

        assertAll(
            { assertNotSame(first, second, "a closed handle is finished, so the rejoin is a new seam") },
            { assertIs<SeamState.Woven>(second.state.value, "the new seam is live") },
            { assertEquals(setOf("first", "second"), room.heard.value, "the hub's room hears the rejoined seam") },
        )
    }

    // ── Closing the old handle again ────────────────────────────────────────────

    @Test
    fun closingTheOldHandleAgainLeavesTheNewOneLive() = asEachIdentity { me ->
        val room = room(TABLE)
        val first = join(TABLE, me)
        first.close()
        val second = join(TABLE, me)

        first.close()
        second.say("after")
        val third = join(TABLE, me)

        assertAll(
            { assertIs<SeamState.Woven>(second.state.value, "a repeat close reaches only its own seam") },
            { assertSame(second, third, "and does not take the new one out of the loom") },
            { assertEquals(setOf("after"), room.heard.value, "which still reaches the room") },
        )
    }

    // ── A weave beside a close ──────────────────────────────────────────────────

    /**
     * The weave runs inside the close: a seam publishes its roster's collapse before it reads `Torn`
     * ([Seam.peers]), and an unconfined reader of the roster runs at that instant. So the old handle
     * does not yet read `Torn`, which a loom that went by [Seam.state] would take for an open one.
     */
    @Test
    fun aWeaveInsideACloseIsNotTheSeamThatCloseTears() = asEachIdentity { me ->
        val room = room(TABLE)
        room(LOBBY)
        join(LOBBY, me)
        val first = join(TABLE, me)
        first.say("first")
        var stateAtTheWeave: SeamState? = null
        var second: Seam? = null
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            first.peers.first { HUB !in it }
            stateAtTheWeave = first.state.value
            second = join(TABLE, me)
        }

        first.close()
        runCurrent()
        val rejoined = checkNotNull(second) { "rig: the weave never ran" }
        val rejoinedState = rejoined.state.value
        if (rejoinedState is SeamState.Woven) rejoined.say("second")

        assertAll(
            { assertIsNot<SeamState.Torn>(stateAtTheWeave, "rig: the weave ran before the close had torn the old seam") },
            { assertNotSame(first, rejoined, "a weave that starts once the close has begun is a new seam") },
            { assertIs<SeamState.Woven>(rejoinedState, "and the finishing close does not tear it") },
            { assertEquals(setOf("first", "second"), room.heard.value, "it reaches the room") },
        )
    }

    /** The base is down and the weave is re-dialling it, holding the loom, when the handle is closed. */
    @Test
    fun aHandleClosedWhileAWeaveRedialsIsNotWhatTheWeaveReturns() = asEachIdentity { me ->
        val room = room(TABLE)
        val first = join(TABLE, me)
        first.say("first")
        loom.closeBase()
        val dial = holdTheNextDial()
        val weaving = async { join(TABLE, me) }
        dial.started.await()
        val closing = launch { first.close() }
        runCurrent()
        dial.finish.complete(Unit)

        val second = weaving.await()
        closing.join()
        second.say("second")

        assertAll(
            { assertNotSame(first, second, "the handle was closed before the weave could heal it") },
            { assertIs<SeamState.Torn>(first.state.value, "a closed handle is not healed") },
            { assertIs<SeamState.Woven>(second.state.value, "the late end of the close leaves the new seam live") },
            { assertEquals(setOf("first", "second"), room.heard.value, "it reaches the room") },
        )
    }

    /**
     * A chosen identity's close ends by asking the loom whether that identity has any channel left.
     * Here it asks after the rejoin, which was queued ahead of it, so it must not count itself the last
     * channel, nor take the new handle for its own.
     */
    @Test
    fun aCloseThatEndsAfterTheRejoinKeepsTheRejoinsBase() = hubTest {
        val room = room(TABLE)
        val first = join(TABLE, KP_ADA)
        first.say("first")
        val dial = holdTheNextDial()
        val other = async { join(LOBBY, KP_BOB) }
        dial.started.await()

        val weaving = async { join(TABLE, KP_ADA) }
        runCurrent()
        val closing = launch { first.close() }
        runCurrent()
        val closeWaited = closing.isActive
        dial.finish.complete(Unit)
        val second = weaving.await()
        closing.join()
        other.await()
        second.say("second")

        assertAll(
            { assertTrue(closeWaited, "rig: the close was still under way when the weave ran") },
            { assertNotSame(first, second, "the rejoin is a new seam") },
            { assertIs<SeamState.Woven>(second.state.value, "the old close did not take the base from under it") },
            { assertEquals(setOf("first", "second"), room.heard.value, "it reaches the room") },
            { assertEquals(2, dials, "over the link the identity already had, beside the other identity's") },
        )
    }

    /** The other order: the close asks first, finds no channel left, and the rejoin dials afresh. */
    @Test
    fun aRejoinQueuedBehindTheLastCloseDialsAFreshBase() = hubTest {
        val room = room(TABLE)
        val first = join(TABLE, KP_ADA)
        first.say("first")
        val dial = holdTheNextDial()
        val other = async { join(LOBBY, KP_BOB) }
        dial.started.await()

        val closing = launch { first.close() }
        runCurrent()
        val weaving = async { join(TABLE, KP_ADA) }
        runCurrent()
        dial.finish.complete(Unit)
        val second = weaving.await()
        closing.join()
        other.await()
        second.say("second")

        assertAll(
            { assertIs<SeamState.Woven>(second.state.value, "the rejoin is live") },
            { assertEquals(setOf("first", "second"), room.heard.value, "it reaches the room") },
            { assertEquals(3, dials, "over a link of its own") },
        )
    }

    /**
     * A room that leaves cancels its own resume and then closes its handle. A dial that ignores the
     * cancellation must not let that resume open the channel again: nobody would read it, and an
     * unread channel stalls every other one on the link.
     */
    @Test
    fun aCancelledWeaveDoesNotReopenAChannelItsCallerClosed() = asEachIdentity { me ->
        room(TABLE)
        val first = join(TABLE, me)
        first.say("first")
        loom.closeBase()
        val dial = holdTheNextDial()
        var returned: Seam? = null
        val resume = launch { returned = join(TABLE, me) }
        dial.started.await()

        resume.cancel()
        val closing = launch { first.close() }
        runCurrent()
        dial.finish.complete(Unit)
        resume.join()
        closing.join()

        assertAll(
            { assertNull(returned, "a cancelled weave opens nothing in place of a closed handle") },
            { assertIs<SeamState.Torn>(first.state.value, "and heals nothing its caller closed") },
        )
    }

    // ── A base tear is not a close ──────────────────────────────────────────────

    @Test
    fun aBaseTearHealsTheOpenHandleAndNotTheClosedOne() = asEachIdentity { me ->
        val room = room(TABLE)
        room(LOBBY)
        val open = join(TABLE, me)
        val closed = join(LOBBY, me)
        open.say("before")
        closed.close()
        loom.closeBase()
        runCurrent()
        val torn = open.state.value

        val healed = join(TABLE, me)
        healed.say("after")

        assertAll(
            { assertIs<SeamState.Torn>(torn, "rig: the base tore under the open handle") },
            { assertSame(open, healed, "an open handle heals in place") },
            { assertIs<SeamState.Woven>(open.state.value, "so the holder of it is live again") },
            { assertIs<SeamState.Torn>(closed.state.value, "a handle its caller closed is never healed") },
            { assertEquals(setOf("before", "after"), room.heard.value, "the healed handle reaches the room") },
        )
    }

    /**
     * The handle is closed while it is being healed: the fresh base's first reading of its own state, which
     * the view opened for the heal makes, closes it. That view is then nobody's. Left open it would fill
     * with frames nobody reads and stall the link, so the seam that takes the name hears every one.
     */
    @Test
    fun aHandleClosedAsItIsHealedLeavesNoUnreadChannelBehind() = hubTest {
        lateinit var first: Seam
        val gen1 = ScriptedBase {}
        val gen2 = ScriptedBase {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { first.close() }
        }
        val bases = ArrayDeque(listOf(gen1, gen2))
        val scripted = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = bases.removeFirst()
        }
        val client = MuxClientLoom(scripted, Rendezvous.New(Pattern("base")), backgroundScope) { TABLE }
        first = client.join(InMemoryTag(TABLE))
        gen1.close()

        val second = client.join(InMemoryTag(TABLE))
        var heard = 0
        backgroundScope.launch { second.incoming.collect { heard++ } }
        val sending = launch { repeat(FLOOD) { gen2.frames.emit(Swatch(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)), HUB)) } }
        runCurrent()

        assertAll(
            { assertNotSame(first, second, "rig: the handle was closed before it was healed") },
            { assertIs<SeamState.Torn>(first.state.value, "the closed handle stays torn") },
            { assertTrue(sending.isCompleted, "the link is not stalled") },
            { assertEquals(FLOOD, heard, "and the new seam hears every frame") },
        )
        sending.cancel()
    }

    // ── A room hosted as a chosen id ────────────────────────────────────────────

    /**
     * The hub says a room's chosen id once per link, as it admits the link to the room, and a channel
     * closing tells it nothing. So the loom has to keep the word for the next channel of that name.
     */
    @Test
    fun aRejoinedChannelStillPresentsTheRoomsChosenId() = asEachIdentity { me ->
        val room = room(TABLE, hostedAs = ROOM_ID)
        room(LOBBY)
        join(LOBBY, me)
        val first = join(TABLE, me)
        first.say("first")
        val firstPeers = first.peers.value
        first.close()

        val second = join(TABLE, me)
        second.sendTo(ROOM_ID, "second".encodeToByteArray())
        runCurrent()

        assertAll(
            { assertEquals(setOf(second.selfId, ROOM_ID), firstPeers, "rig: the hub said the room's id") },
            { assertEquals(setOf(second.selfId, ROOM_ID), second.peers.value, "the rejoined channel lists it too") },
            { assertEquals(setOf("first", "second"), room.heard.value, "and reaches the room by it") },
        )
    }

    /** As above, when the hub's word reaches the link while no channel of the name is open. */
    @Test
    fun theRoomsIdIsKeptWhenItArrivesBetweenTheCloseAndTheRejoin() = asEachIdentity { me ->
        room(TABLE, hostedAs = ROOM_ID)
        room(LOBBY)
        join(LOBBY, me).say("hello")
        val first = join(TABLE, me)
        first.broadcast("first".encodeToByteArray())
        val peersAtTheClose = first.peers.value
        first.close()
        runCurrent()

        val second = join(TABLE, me)
        second.say("second")

        assertAll(
            { assertTrue(ROOM_ID !in peersAtTheClose, "rig: the first channel closed before the hub's word arrived") },
            { assertEquals(setOf(second.selfId, ROOM_ID), second.peers.value, "the rejoined channel presents the room's id") },
        )
    }

    // ── Rig ─────────────────────────────────────────────────────────────────────

    /** A base that runs [onFirstStateRead] when its [state] is first read, which a view of it does as it opens. */
    private class ScriptedBase(private val onFirstStateRead: () -> Unit) : Seam {
        val frames = MutableSharedFlow<Swatch>()
        private val lifecycle = MutableStateFlow<SeamState>(SeamState.Woven)
        private var read = false
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
        override val selfId: PeerId = ADA
        override val peers: StateFlow<Set<PeerId>> = MutableStateFlow(setOf(ADA, HUB))
        override val state: StateFlow<SeamState>
            get() {
                if (!read) {
                    read = true
                    onFirstStateRead()
                }
                return lifecycle
            }
        override val incoming: Flow<Swatch> get() = frames
        override suspend fun broadcast(payload: ByteArray) = Unit
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) = Unit
        override suspend fun close(reason: CloseReason) {
            lifecycle.value = SeamState.Torn(reason)
        }

        override fun arrivedFrom(peer: PeerId): Long? = null
        override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
    }

    /** One room at the hub, and every payload it has heard. */
    private class HubRoom(val seam: Seam) {
        val heard = MutableStateFlow(emptySet<String>())
    }

    /** A dial held open: [started] once the loom is dialling, and it returns only after [finish]. */
    private class HeldDial {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
    }

    private class Rig(private val test: TestScope) {
        val backgroundScope get() = test.backgroundScope
        val testScheduler get() = test.testScheduler
        private val dispatcher = requireNotNull(test.coroutineContext[ContinuationInterceptor])
        private val source = InMemoryConnectionSource()
        private val hub = MuxServerLoom(source, test.backgroundScope, HUB, RoomAuthorizer.AllowAll, dispatcher, Random(3046L))
        private var held: HeldDial? = null

        /** How many links the loom has dialled. */
        var dials = 0
            private set

        /** Every dial is a fresh link to the one hub, and it ignores cancellation once under way. */
        private val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = withContext(NonCancellable) {
                dials++
                held?.also { held = null }?.let {
                    it.started.complete(Unit)
                    it.finish.await()
                }
                val (hubEnd, clientEnd) = connectionPair()
                source.offer(hubEnd)
                hubMesh(LinkMemory(rendezvous.selfId ?: ADA), listOf(clientEnd), dispatcher, Random(dials.toLong()))
            }
        }

        val loom = MuxClientLoom(base, Rendezvous.Existing(InMemoryTag("hub")), test.backgroundScope) { rendezvous ->
            when (rendezvous) {
                is Rendezvous.New -> rendezvous.pattern.sessionName
                is Rendezvous.Existing -> rendezvous.tag.sessionName
            }
        }

        fun holdTheNextDial(): HeldDial = HeldDial().also { held = it }

        fun runCurrent() = test.runCurrent()

        fun launch(block: suspend () -> Unit) = test.launch { block() }

        fun <T> async(block: suspend () -> T) = test.async { block() }

        suspend fun room(name: String, hostedAs: PeerId? = null): HubRoom {
            val chosen = hostedAs?.let { ChosenHostId(it, ChosenHostId.OldClients.TellNothing) }
            val room = HubRoom(hub.weave(Rendezvous.New(Pattern(name), chosen)))
            test.backgroundScope.launch {
                room.seam.incoming.collect { frame -> room.heard.update { it + frame.decodeToString() } }
            }
            return room
        }

        suspend fun join(name: String, identity: PeerId?): Seam =
            loom.weave(Rendezvous.Existing(InMemoryTag(name), selfId = identity))

        /** Send [text], and let everything it causes happen. */
        suspend fun Seam.say(text: String) {
            broadcast(text.encodeToByteArray())
            test.runCurrent()
        }
    }

    private fun hubTest(body: suspend Rig.() -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Rig(this).body() }

    /** Runs [body] on a rig of its own as the loom's default identity, then as a chosen one. */
    private fun asEachIdentity(body: suspend Rig.(PeerId?) -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            listOf(null, KP_ADA).forEach { identity -> Rig(this).body(identity) }
        }

    private companion object {
        val HUB = PeerId("hub")
        val ROOM_ID = PeerId("kp-room")
        val ADA = PeerId("ada")
        val KP_ADA = PeerId("kp-ada")
        val KP_BOB = PeerId("kp-bob")
        const val TABLE = "table-7"
        const val LOBBY = "lobby"

        /** More frames than one unread channel and the link's shared buffer hold between them. */
        const val FLOOD = 2_000
    }
}
