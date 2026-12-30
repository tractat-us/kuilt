package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * #542 — a ply that tears between the composite's `Torn` filter and the actual send must not
 * fail a [CompositeSeam.broadcast] that another live ply can carry. Modelled by a ply whose
 * `state` reports [SeamState.Woven] (passes the filter) but whose `sendTo` throws (the
 * `Seam` contract: a send while `Torn` throws [IllegalStateException]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeSendToctouTest {
    @Test
    fun broadcastSucceedsWhenOnePlyTearsMidSendAndAnotherCarriesIt() = runTest {
        val good = InMemoryLoom()
        val loom = CompositeLoom(
            listOf(
                PlyId("good") to good,
                PlyId("bad") to TearOnSendLoom(),
            ),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val host = loom.host(Pattern("host"))
        val joiner = loom.join(InMemoryTag("join"))
        host.peers.first { it.size == 2 } // reconciliation over the good ply

        // The bad ply throws on send; the good ply must still carry the frame and broadcast
        // must not propagate the bad ply's failure to the caller.
        host.broadcast(byteArrayOf(7, 8, 9))

        val got = withTimeoutOrNull(2_000) { joiner.incoming.first() }
        assertNotNull(got, "good ply should have delivered the frame despite the bad ply tearing")
        assertTrue(byteArrayOf(7, 8, 9).contentEquals(got.toByteArray()))

        host.close(CloseReason.Normal)
        joiner.close(CloseReason.Normal)
    }

    @Test
    fun sendToArrivesByTheSecondPlyWhenTheFirstTearsMidSend() = runTest {
        val target = PeerId("target-composite")
        val recorder = SendRecorder()
        val preferred = ReachablePlyLoom("preferred", PeerId("t-pref"), target, failOnSend = true, recorder)
        val backup = ReachablePlyLoom("backup", PeerId("t-backup"), target, failOnSend = false, recorder)
        val loom = CompositeLoom(
            listOf(PlyId("preferred") to preferred, PlyId("backup") to backup),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val host = loom.host(Pattern("host"))
        preferred.seam.greetBack()
        backup.seam.greetBack()
        host.peers.first { target in it } // both plies now map `target`

        // The first ply tears on send. The backup ply still carries the frame, and the caller hears of no failure (#542).
        host.sendTo(target, byteArrayOf(1, 2, 3))

        assertEquals(
            listOf("backup"),
            recorder.successes,
            "backup ply should have carried the frame though the first ply tore",
        )
        host.close(CloseReason.Normal)
    }

    /** A peer that has dialled in again is on one ply twice until its old connection goes, and that one may be dead. */
    @Test
    fun aSendToGoesOnEveryLinkThatAPlyHasToItsPeer() = runTest {
        val target = PeerId("target-composite")
        val (old, new) = PeerId("old") to PeerId("new")
        val ply = FakeSeam()
        val loom = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = ply
        }
        val host = CompositeLoom(listOf(PlyId("only") to loom), dispatcher = UnconfinedTestDispatcher(testScheduler)).host(Pattern("host"))
        for (link in listOf(old, new)) {
            ply.addPeer(link)
            ply.greet(link, target)
        }
        host.peers.first { target in it }
        host.sendTo(target, byteArrayOf(1))
        assertEquals(listOf(old, new), ply.directed.filter { PlyFrame.decode(it.second) is PlyFrame.Data }.map { it.first })
        host.close(CloseReason.Normal)
    }

    @Test
    fun sendToThrowsPeerNotConnectedWhenNoPlyReachesPeer() = runTest {
        val target = PeerId("target-composite")
        val recorder = SendRecorder()
        val only = ReachablePlyLoom("only", PeerId("t-only"), target, failOnSend = false, recorder)
        val loom = CompositeLoom(
            listOf(PlyId("only") to only),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val host = loom.host(Pattern("host"))
        only.seam.greetBack()
        host.peers.first { target in it } // the ply maps `target`, but not `stranger`

        // No ply maps `stranger`, so resolution finds no candidate — the contract is to throw.
        assertFailsWith<PeerNotConnected> { host.sendTo(PeerId("stranger"), byteArrayOf(1)) }
        assertTrue(recorder.successes.isEmpty(), "no ply should have been asked to send")
        host.close(CloseReason.Normal)
    }

    /** Records the labels of plies that completed a `sendTo` successfully. */
    private class SendRecorder {
        val successes: MutableList<String> = mutableListOf()
    }

    /** A [Loom] whose woven [Seam] advertises [advertises] reachable via [transportPeer]. */
    private class ReachablePlyLoom(
        private val label: String,
        private val transportPeer: PeerId,
        private val advertises: PeerId,
        private val failOnSend: Boolean,
        private val recorder: SendRecorder,
    ) : Loom {
        lateinit var seam: ReachablePlySeam
            private set

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            ReachablePlySeam(label, transportPeer, advertises, failOnSend, recorder).also { seam = it }

        override fun capability(): TransportCapability =
            testCapability(roles = emptySet(), availability = FabricAvailability.Available)
    }

    /**
     * A [Seam] that reports [SeamState.Woven] and lists [transportPeer] among its `peers`. Calling
     * [greetBack] answers the composite's hello, so that it finds [advertises] at [transportPeer]. When [failOnSend] it
     * throws for a data frame, and otherwise it records [label] for one.
     */
    private class ReachablePlySeam(
        private val label: String,
        private val transportPeer: PeerId,
        private val advertises: PeerId,
        private val failOnSend: Boolean,
        private val recorder: SendRecorder,
    ) : Seam {
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
        override val selfId: PeerId = PeerId("$label-self")
        override val peers: StateFlow<Roster> =
            MutableStateFlow(Roster(selfId, setOf(transportPeer))).asStateFlow()
        override val state: StateFlow<SeamState> =
            MutableStateFlow<SeamState>(SeamState.Woven).asStateFlow()
        private val inbound = MutableSharedFlow<Swatch>(extraBufferCapacity = 4)
        override val incoming: Flow<Swatch> = inbound
        private var heard: PlyFrame.Hello? = null

        fun greetBack() {
            val hello = PlyFrame.Hello(advertises, run = 1, name = 1, echo = checkNotNull(heard) { "no hello yet" }.name)
            check(inbound.tryEmit(Swatch(PlyFrame.encode(hello), transportPeer))) { "buffer full" }
        }

        override suspend fun broadcast(payload: ByteArray) = Unit

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            when (val frame = PlyFrame.decode(payload)) {
                is PlyFrame.Hello -> heard = frame
                is PlyFrame.Start -> Unit
                is PlyFrame.Data -> {
                    check(!failOnSend) { "Seam for $selfId is closed" }
                    recorder.successes += label
                }
            }
        }

        override suspend fun close(reason: CloseReason) = Unit

        override fun arrivedFrom(peer: PeerId): Long? = null
        override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
    }

    /** A [Loom] whose woven [Seam] reports [SeamState.Woven] but throws on every send. */
    private class TearOnSendLoom : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = TearOnSendSeam()
        override fun capability(): TransportCapability =
            testCapability(roles = emptySet(), availability = FabricAvailability.Available)
    }

    private class TearOnSendSeam : Seam {
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
        override val selfId: PeerId = PeerId("bad-self")
        override val peers: StateFlow<Roster> = MutableStateFlow(Roster(selfId, setOf(PeerId("bad-peer")))).asStateFlow()
        override val state: StateFlow<SeamState> = MutableStateFlow<SeamState>(SeamState.Woven).asStateFlow()
        override val incoming: Flow<Swatch> = emptyFlow()

        override suspend fun broadcast(payload: ByteArray): Unit =
            throw IllegalStateException("Seam for $selfId is closed")

        override suspend fun sendTo(peer: PeerId, payload: ByteArray): Unit =
            throw IllegalStateException("Seam for $selfId is closed")

        override suspend fun close(reason: CloseReason) = Unit

        override fun arrivedFrom(peer: PeerId): Long? = null
        override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
    }
}
