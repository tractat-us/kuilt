@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.testCapabilityFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the probe parks a consumer's event collector INLINE on the room's deciding thread, which needs Dispatchers.Unconfined (resumed in the emitter's frame) and real threads to run the readmission while that thread is parked; a test dispatcher serialises both.
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.JoinerReconnectController
import us.tractat.kuilt.session.partition.JoinerReconnectEvent
import us.tractat.kuilt.session.partition.ProvenResume
import us.tractat.kuilt.session.partition.ResumeResult
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.StageTracker
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a host says about a member's pause, to a bystander and to its own app, must come in the order in which it was decided (#3625).
 *
 * `SeamRoom.refineWindow`, `SeamRoom.markPartitioned` and the restore of a seat each decide under the room's lock. If one of them told
 * others only after it had let the lock go, a later change to the same member could be decided and told first. A bystander would then
 * receive `Farewell`, `Welcome`, and a late `Paused`, and hold a seated member `Partitioned`, with no `Unpaused` to come. An app would hear
 * `Resumed` and then the `Partitioned` that it ended. So all of it is told in the section that decides.
 *
 * **How that is shown, without a production hook.** The section announces the change on the room's `events`. A consumer collecting it on
 * [Dispatchers.Unconfined] is resumed inline, on the thread that is deciding, and this probe's collector parks that thread on a latch.
 * Parking it holds the section open. From there the probe asks the room to flush, which waits for whatever is on the lanes at that moment.
 * A frame that was enqueued in the section is not signed until the section ends, so the flush cannot end while the thread is parked. If the
 * frame is to be enqueued after, the lanes are idle and the flush ends at once. So an arm reds when the enqueue leaves the section, and
 * also when it moves after the announcement within it. That would still be correct. The second red is the price of having no later point in
 * the section to park on.
 *
 * The host's seam is a hand-written fake, as in [AdmissionRosterConcurrencyTest]. The bystander is a
 * recipient whose admit frames are recorded off `sendTo`, so the assertion reads the wire it would
 * have received. Every admission is the whole exchange since #3211: a Hello, the host's `Challenge`
 * (taken off `sendTo` too), and a `Proof` signed with the key the Hello named. The bystander, the
 * member and the latecomer each prove a different key, so no admission takes another's seat over. The bystander is not in
 * `Seam.peers`, so no heartbeat runs to it. The member is, and answers no heartbeat, so its detector declares it unresponsive.
 *
 * A `*ConcurrencyTest`: excluded from the normal `jvmTest`, runs under `-Pconcurrency.stress.tests=true`.
 */
class PausedFanOutOrderConcurrencyTest {

    @Test
    fun aRefinedPauseIsEnqueuedInTheSectionThatRefinedIt() = runConcurrencyStress(cap = 60.seconds) { stage ->
        withRig { rig ->
            rig.admitBystanderAndMember(stage)
            val detectedAt = rig.awaitDetection(stage)
            rig.awaitPausedOnTheBystandersWire(stage)
            rig.awaitIdleLanes(stage)
            rig.parkOn(inSection = { rig.flushFromHere() }) {
                it is MembershipEvent.WindowOpened && it.peerId == MEMBER && it.expiresAt.toEpochMilliseconds() == REFINED
            }
            // From its own coroutine: the room's reconnect loop takes it and parks inside refineWindow.
            rig.scope.launch { rig.policy.announce(MEMBER, detectedAt = detectedAt, expiresAt = REFINED) }
            rig.assertPausedWasEnqueuedBeforeTheParkingPoint(stage, times = 2)
        }
    }

    @Test
    fun aFirstDetectionsPauseIsEnqueuedInTheSectionThatDetectedIt() = runConcurrencyStress(cap = 60.seconds) { stage ->
        withRig { rig ->
            rig.parkOn(inSection = { rig.flushFromHere() }) { it is MembershipEvent.Partitioned && it.peerId == MEMBER }
            rig.admitBystanderAndMember(stage)
            // Before the detection, which is a second away.
            rig.awaitIdleLanes(stage)
            rig.assertPausedWasEnqueuedBeforeTheParkingPoint(stage, times = 1)
        }
    }

    /**
     * What an app sees of the same thing. The member proves its key again while the host still announces that its link dropped, and the
     * end of the pause has to come after its beginning. The other way round an app shows a countdown for a member that is there.
     */
    @Test
    fun aPauseIsAnnouncedBeforeTheReturnThatEndsIt() = runConcurrencyStress(cap = 60.seconds) { stage ->
        withRig { rig ->
            rig.parkOn { it is MembershipEvent.Partitioned && it.peerId == MEMBER }
            rig.admitBystanderAndMember(stage)
            rig.assertWindowIsAnnouncedBeforeTheReturn(stage)
        }
    }

    /**
     * The member proves its key again while its seat is held partitioned, and the hold policy
     * answers `WindowNotYetOpen`, so the Proof restores the seat. That restore ends the pause, and its
     * `Unpaused` must be enqueued inside the section that decided the restore, as `markRecovered`'s
     * is. Enqueued after it, a re-detection deciding in between would enqueue its `Paused` first, and
     * this `Unpaused` would then release, on every bystander, a member the host holds `Partitioned`.
     *
     * The rig's heartbeat polls once a second and holds a peer healthy only on a frame
     * from the last 100 ms, so the member's Hello and Proof, sent straight after its detection, are
     * more than a timeout old at the next poll: no heal by the detector ends the pause first. The
     * rig asserts that, since a heal would leave the restore with no pause to end.
     */
    @Test
    fun aRestoredSeatsUnpausedIsEnqueuedInTheSectionThatRestoredIt() = runConcurrencyStress(cap = 60.seconds) { stage ->
        withRig { rig ->
            rig.admitBystanderAndMember(stage)
            rig.awaitDetection(stage)
            rig.awaitPausedOnTheBystandersWire(stage)
            rig.awaitIdleLanes(stage)
            rig.parkOn(inSection = { rig.flushFromHere() }) { it is MembershipEvent.Resumed && it.peerId == MEMBER }
            // From its own coroutine: the Proof's coroutine parks inside the restore's section.
            rig.scope.launch { rig.exchange(MEMBER) }
            rig.assertUnpausedWasEnqueuedBeforeTheParkingPoint(stage)
        }
    }

    private suspend fun withRig(body: suspend (Rig) -> Unit) {
        val rig = Rig(RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device))
        try {
            body(rig)
            rig.scope.assertNoneEscaped()
        } finally {
            rig.shutdown()
        }
    }

    private class Rig(device: RoomDevice) {
        private val executor = Executors.newFixedThreadPool(4)
        val scope = RealThreadTestScope(executor.asCoroutineDispatcher())
        // Bounded: at most a few admit frames are ever in flight here.
        private val inbound = Channel<Swatch>(capacity = 8)
        private val peers = MutableStateFlow(Roster(HOST, setOf(MEMBER)))
        private val bystanderFrames = MutableStateFlow<List<AdmitMessage>>(emptyList())

        /** Each joiner's challenges, in the order the host sent them. */
        private val challenges = listOf(BYSTANDER, MEMBER, LATECOMER).associateWith { Channel<AdmitMessage.Challenge>(Channel.UNLIMITED) }
        val policy = HoldPolicy()
        private val seam = object : Seam {
            override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
            override val selfId = HOST
            override val peers = this@Rig.peers
            override val state = MutableStateFlow<SeamState>(SeamState.Woven)
            override val incoming = inbound.receiveAsFlow()
            override suspend fun broadcast(payload: ByteArray) = Unit
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                val message = AdmitMessage.decode(payload) ?: return
                if (message is AdmitMessage.Challenge) {
                    challenges[peer]?.send(message)
                    return
                }
                if (peer != BYSTANDER) return
                bystanderFrames.update { it + message }
            }
            override suspend fun close(reason: CloseReason) = Unit

            override fun arrivedFrom(peer: PeerId): Long? = null
            override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
        }
        val room = SeamRoom(
            seam = seam,
            role = SessionRole.Host,
            memberName = "host",
            scope = scope,
            clock = { Clock.System.now() },
            device = device,
            heartbeatConfig = HEARTBEAT,
            roomId = RoomId("room-3625"),
            reconnectControllerFactory = { _, _, _ -> policy },
            admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
        )
        private val release = CountDownLatch(1)
        private val parked = CompletableDeferred<Unit>()
        @Volatile
        private var releasedInTime = true

        /**
         * Park the thread that announces the first event matching [match], until [release] opens.
         * It runs [inSection] first, with whatever lock it holds.
         */
        fun parkOn(inSection: () -> Unit = {}, match: (MembershipEvent) -> Boolean) {
            scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                room.events.first(match)
                inSection()
                parked.complete(Unit)
                // Blocking on purpose: this IS the deciding thread, resumed inline by tryEmit.
                releasedInTime = release.await(30, TimeUnit.SECONDS)
            }
        }

        /** Every membership event the host emitted, in order. */
        private val events = MutableStateFlow<List<MembershipEvent>>(emptyList())

        suspend fun admitBystanderAndMember(stage: StageTracker) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { room.events.collect { event -> events.update { it + event } } }
            room.start()
            stage.at("bystander admitted", ::snapshot)
            admit(BYSTANDER) { room.roster.value.any { it.id == BYSTANDER } }
            stage.at("member's Welcome reaches the bystander", ::snapshot)
            admit(MEMBER) { bystanderFrames.value.any { it.isWelcomeOf(MEMBER) } }
            stage.at("host's reconnect loop subscribed", ::snapshot)
            policy.subscribed.first { it == 1 }
        }

        /**
         * Admit [peer] the way a current joiner is admitted: a Hello, the host's challenge, and a
         * Proof signed with [peer]'s key. Returns once [admitted] holds, read off the bystander's wire
         * or the roster. An exchange that draws nothing in [EXCHANGE_GRACE] is sent again.
         */
        suspend fun admit(peer: PeerId, admitted: () -> Boolean) {
            while (true) {
                exchange(peer)
                val done = withTimeoutOrNull(EXCHANGE_GRACE) { merge(bystanderFrames, room.roster).first { admitted() } }
                if (done != null) return
            }
        }

        /** One admission exchange for [peer]: its Hello, the host's challenge, and the Proof answering it. */
        suspend fun exchange(peer: PeerId) {
            val (device, key) = credentialsOf(peer)
            val hello = currentHello(peer.value, sessionId = peer.value, key = key)
            inbound.send(Swatch(AdmitMessage.encode(hello), sender = peer))
            val challenge = challenges.getValue(peer).receive()
            inbound.send(Swatch(AdmitMessage.encode(handProof(challenge, HOST, device)), sender = peer))
        }

        suspend fun awaitPausedOnTheBystandersWire(stage: StageTracker) {
            stage.at("member's Paused reaches the bystander", ::snapshot)
            bystanderFrames.first { frames -> frames.any { it.saysAway(MEMBER) } }
        }

        /** What a flush the parked thread asked for came to, which waits for what was on the lanes just then. */
        private val flushFromSection = CompletableDeferred<FlushOutcome>()

        /**
         * Undispatched, so the lanes are read on this thread, inside the section it is in. The wait goes on
         * the pool, since this thread is about to park.
         */
        fun flushFromHere() {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { flushFromSection.complete(room.flush(PARKED_GRACE)) }
        }

        /** The control of [flushFromHere]: with nothing on the lanes a flush does end. */
        suspend fun awaitIdleLanes(stage: StageTracker) {
            stage.at("lanes idle before the decision", ::snapshot)
            assertEquals<FlushOutcome>(FlushOutcome.Unsupported, room.flush(EXCHANGE_GRACE), "rig: the lanes were idle before the decision")
        }

        /** [times] counts the `Paused` that the bystander has been sent by the end, this one included. */
        suspend fun assertPausedWasEnqueuedBeforeTheParkingPoint(stage: StageTracker, times: Int) {
            stage.at("pausing thread parked in its section", ::snapshot)
            parked.await()
            stage.at("flush asked for in the section ends", ::snapshot)
            val flushed = flushFromSection.await()
            release.countDown()
            stage.at("the Paused reaches the bystander", ::snapshot)
            bystanderFrames.first { frames -> frames.count { it.saysAway(MEMBER) } == times }
            assertAll(
                { assertTrue(releasedInTime, "rig: the parked thread must have been released by the probe, not by its timeout") },
                { assertEquals<FlushOutcome>(FlushOutcome.TimedOut, flushed, "#3625: the Paused must be enqueued inside the section that decided it") },
            )
        }

        /** The restore arm's verdict: see [aRestoredSeatsUnpausedIsEnqueuedInTheSectionThatRestoredIt]. */
        suspend fun assertUnpausedWasEnqueuedBeforeTheParkingPoint(stage: StageTracker) {
            stage.at("restoring thread parked in its section", ::snapshot)
            parked.await()
            stage.at("flush asked for in the section ends", ::snapshot)
            val flushed = flushFromSection.await()
            release.countDown()
            stage.at("latecomer's Welcome reaches the bystander (lane drained)", ::snapshot)
            admit(LATECOMER) { bystanderFrames.value.any { it.isWelcomeOf(LATECOMER) } }
            // The admission above was read off the wire, and [events] is filled by a collector on the
            // pool that can lag it (#4052). The collector takes events in order, so once the
            // latecomer's Joined is in, so is every edge of the member's the room emitted before it.
            stage.at("latecomer's Joined reaches the events collector", ::snapshot)
            withTimeoutOrNull(EXCHANGE_GRACE) {
                events.first { events -> events.any { it is MembershipEvent.Joined && it.member.id == LATECOMER } }
            }
            val naming = bystanderFrames.value.filter { it.names(MEMBER) }
            val edges = events.value.filter { it.peerId() == MEMBER }.map { it::class.simpleName }
            println("paused-fanout-order restore: flushed=$flushed asked=${policy.asked.get()} edges=$edges frames naming member=$naming")
            assertAll(
                { assertTrue(releasedInTime, "rig: the parked thread must have been released by the probe, not by its timeout") },
                { assertTrue(policy.asked.get() >= 1, "rig: the Proof must have asked the hold policy about the partitioned seat") },
                {
                    assertTrue(
                        "Recovered" !in edges && "Resumed" in edges,
                        "rig: the Proof's restore must be what ended the pause, not a heal by the detector — edges: $edges",
                    )
                },
                {
                    assertIs<Liveness.Connected>(
                        room.roster.value.single { it.id == MEMBER }.liveness,
                        "rig: the host must hold the restored member Connected",
                    )
                },
                {
                    assertEquals(
                        1,
                        naming.count { it.saysBack() },
                        "rig: the restore must send the bystander exactly one Unpaused — frames naming the member: $naming",
                    )
                },
                {
                    assertEquals<FlushOutcome>(
                        FlushOutcome.TimedOut,
                        flushed,
                        "#3625: the restore's Unpaused must be enqueued inside the section that restored the seat; " +
                            "enqueued after it, a re-detection's Paused can reach the bystander first. Frames naming the member: $naming",
                    )
                },
            )
        }

        /** Lets the member prove its key again while the thread that announces the pause is parked, and then lets that go on. */
        suspend fun assertWindowIsAnnouncedBeforeTheReturn(stage: StageTracker) {
            stage.at("announcing thread parked", ::snapshot)
            parked.await()
            scope.launch { exchange(MEMBER) }
            withTimeoutOrNull(PARKED_GRACE) { room.roster.first { roster -> roster.any { it.id == MEMBER && it.liveness is Liveness.Connected } } }
            release.countDown()
            stage.at("the member's window and its return are announced", ::snapshot)
            val seen = events.first { events -> events.any { it is MembershipEvent.WindowOpened } && events.any { it is MembershipEvent.Resumed } }
            val edges = seen.mapNotNull { event -> event::class.simpleName.takeIf { event is MembershipEvent.WindowOpened || event.peerId() == MEMBER } }
            assertAll(
                { assertTrue(releasedInTime, "rig: the parked thread must have been released by the probe, not by its timeout") },
                { assertEquals(listOf("Joined", "Partitioned", "WindowOpened", "Resumed"), edges) },
            )
        }

        suspend fun awaitDetection(stage: StageTracker): Long {
            stage.at("member detected unresponsive", ::snapshot)
            return policy.detections.receive()
        }

        private fun snapshot(): String =
            "roster=${room.roster.value.map { "${it.id.value}:${it.liveness::class.simpleName}" }} " +
                "bystanderFrames=${bystanderFrames.value}"

        suspend fun shutdown() {
            release.countDown()
            room.leave()
            scope.cancel()
            executor.shutdownNow()
        }
    }

    /**
     * A hold policy that reports each drop and announces windows only when the probe says so.
     * `events` is a rendezvous flow, so [announce] returns only once the room's loop has taken it.
     */
    private class HoldPolicy : JoinerReconnectController {
        private val _events = MutableSharedFlow<JoinerReconnectEvent>()
        override val events: SharedFlow<JoinerReconnectEvent> = _events.asSharedFlow()
        val subscribed = _events.subscriptionCount
        val detections = Channel<Long>(Channel.UNLIMITED)

        override fun onPeerUnresponsive(peerId: PeerId, at: Long) {
            if (peerId == MEMBER) detections.trySend(at)
        }

        suspend fun announce(peerId: PeerId, detectedAt: Long, expiresAt: Long) {
            _events.emit(JoinerReconnectEvent.WindowOpened(peerId, expiresAt = expiresAt, detectedAt = detectedAt))
        }

        /** How many times a Proof asked about a partitioned seat. */
        val asked = AtomicInteger(0)

        override suspend fun tryResume(resume: ProvenResume, at: Long): ResumeResult.HostVerdict {
            asked.incrementAndGet()
            return ResumeResult.WindowNotYetOpen
        }

        override fun onPeerRecovered(peerId: PeerId, at: Long) = Unit

        override fun expire(peerId: PeerId, at: Long) = Unit
    }

    private companion object {
        val HOST = PeerId("host")
        val MEMBER = PeerId("member")
        val BYSTANDER = PeerId("bystander")
        val LATECOMER = PeerId("latecomer")

        /** A deadline no HeartbeatConfig estimate can equal, so the refinement is Applied. */
        const val REFINED = 4_000_000_000_000L

        /**
         * A member that stops answering is paused at the next poll, up to a second later. A detector holds a partitioned peer healthy
         * again only on a frame from the last [HeartbeatConfig.timeout] at one of its polls: frames sent straight after a detection are
         * 900 ms stale at the next one, so they heal nothing.
         */
        val HEARTBEAT = HeartbeatConfig(
            interval = 1.seconds,
            timeout = 100.milliseconds,
            // Far past the probe: no PeerLost or expiry may enter it.
            reconnectWindow = 600.seconds,
        )

        /** How long a flush waits for the lanes while the deciding thread is parked. */
        val PARKED_GRACE = 3.seconds

        fun MembershipEvent.peerId(): PeerId? = when (this) {
            is MembershipEvent.Joined -> member.id
            is MembershipEvent.Resumed -> peerId
            is MembershipEvent.Recovered -> peerId
            is MembershipEvent.Partitioned -> peerId
            is MembershipEvent.Left -> peerId
            else -> null
        }

        /** How long one admission exchange may take before the rig sends it again. */
        val EXCHANGE_GRACE = 3.seconds

        /** The latecomer's key: a third one, so its admission takes nobody's seat over. */
        val LATECOMER_KEY: DidKey = fakeDidKey(102)
        val LATECOMER_DEVICE: DeviceKey = fakeDeviceKey(102)

        fun credentialsOf(peer: PeerId): Pair<DeviceKey, DidKey> = when (peer) {
            MEMBER -> TEST_DEVICE_A to TEST_KEY_A
            BYSTANDER -> TEST_DEVICE_B to TEST_KEY_B
            LATECOMER -> LATECOMER_DEVICE to LATECOMER_KEY
            else -> error("no key for ${peer.value}")
        }

        fun AdmitMessage.isWelcomeOf(peer: PeerId) = this is AdmitMessage.Welcome && assignedPeerId == peer.value

        fun AdmitMessage.names(peer: PeerId) = when (this) {
            is AdmitMessage.Welcome -> assignedPeerId == peer.value
            is AdmitMessage.Notice -> said()?.peerId == peer.value
            else -> false
        }
    }
}
