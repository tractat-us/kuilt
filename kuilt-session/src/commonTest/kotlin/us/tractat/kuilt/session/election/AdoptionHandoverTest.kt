@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamReader
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.currentHello
import us.tractat.kuilt.session.virtualClock
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * No frame is lost, and no member given up, while the host's seam passes from its lobby to its room
 * (#4331, #4334).
 *
 * A member adopts the moment it reads `Commit` and says `Hello` once. If the lobby and the room each read
 * the seam for themselves, a `Hello` that lands while the lobby still reads is lost in one of two ways:
 * the lobby takes it and drops it as no lobby frame, or its reader is cancelled already holding it. One
 * reader serves both, and the room is open to it before the frame that invites an answer goes out. The
 * schedules that tell are forced here rather than raced, in virtual time, through [HandoverSeam].
 */
class AdoptionHandoverTest {

    @Test
    fun `a Hello that lands before the Commit broadcast returns is admitted`() = runTest {
        val rig = rig()
        // The host is descheduled inside the broadcast until whoever reads its seam has had the Hello.
        rig.host.afterCommit = {
            rig.helloSent.await()
            delay(TURN)
        }

        val seen = rig.elect()

        assertAll(
            { assertIs<MembershipEvent.Joined>(seen.memberSaw, "the member's one Hello must reach the host's room") },
            { assertEquals(1, seen.hostRoster, "the host's roster") },
        )
    }

    @Test
    fun `a Hello handed to the reader before it can run is admitted`() = runTest {
        val rig = rig()
        // The host's own coroutines stop being dispatched once the Commit is out, so the reader parked on
        // the seam is handed the Hello and cannot run until the handover is over.
        rig.host.afterCommit = {
            rig.hostDispatch.hold()
            rig.helloSent.await()
            backgroundScope.launch {
                delay(TURN)
                rig.hostDispatch.release()
            }
        }

        val seen = rig.elect()

        assertAll(
            { assertIs<MembershipEvent.Joined>(seen.memberSaw, "the member's one Hello must reach the host's room") },
            { assertEquals(1, seen.hostRoster, "the host's roster") },
            { assertEquals(1, rig.hostDispatch.holds, "rig: the host's dispatcher was held once") },
        )
    }

    /**
     * The member's side of the same handover: its room opens before it says `Hello`, so a `Challenge` that
     * lands before that send has returned reaches it.
     */
    @Test
    fun `a Challenge that lands before the member's room reads is answered`() = runTest {
        val rig = rig()
        rig.member.afterHello = {
            rig.challengeSent.await()
            delay(TURN)
        }

        val seen = rig.elect()

        assertAll(
            { assertIs<MembershipEvent.Joined>(seen.memberSaw, "the member must answer the Challenge") },
        )
    }

    @Test
    fun `a host whose key cannot be read sends no Commit and can start again`() = runTest {
        val rig = rig(hostKeys = FailsOnce(fakeKeyStore(HOST_DEVICE)))
        val memberOutcome = async { rig.memberLobby.awaitRoom(memberName = "Member") }

        assertFailsWith<KeyStoreDown> { rig.hostLobby.start(memberName = "Host", admission = openHost()) }
        advanceTimeBy(TURN)
        val commitsAfterFailure = rig.host.commitsSent
        val readersAfterFailure = rig.host.readers
        val hostRoom = rig.hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val memberSaw = memberRoom.admissionVerdict()

        assertAll(
            { assertEquals(0, commitsAfterFailure, "a Commit invites the members into a room, and there was none") },
            { assertEquals(1, readersAfterFailure, "the lobby still reads its seam after the failure") },
            { assertIs<MembershipEvent.Joined>(memberSaw, "the second start admits the member") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `cancelling start before its room opens leaves a lobby that can start again`() = runTest {
        val rig = rig()
        val memberOutcome = async { rig.memberLobby.awaitRoom(memberName = "Member") }

        rig.cancelStartOnceItsRoundIsAgreed()
        val commitsAfterCancel = rig.host.commitsSent
        val readersAfterCancel = rig.host.readers
        val hostRoom = rig.hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val memberSaw = memberRoom.admissionVerdict()

        assertAll(
            { assertEquals(0, commitsAfterCancel, "there was no room to invite the members into") },
            { assertEquals(1, readersAfterCancel, "the lobby still reads its seam") },
            { assertIs<MembershipEvent.Joined>(memberSaw, "the second start admits the member") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `leaving after start was cancelled before its room opened closes the seam`() = runTest {
        val rig = rig()
        val memberOutcome = backgroundScope.async { rig.memberLobby.awaitRoom(memberName = "Member") }
        rig.cancelStartOnceItsRoundIsAgreed()

        rig.hostLobby.leave()

        assertIs<SeamState.Torn>(rig.host.state.value, "leave closes a seam no room owns")
        memberOutcome.cancel()
        rig.memberLobby.leave()
    }

    /** Starts the host and cancels it when its round has just been agreed and its room is not open yet. */
    private suspend fun Rig.cancelStartOnceItsRoundIsAgreed() = coroutineScope {
        val starting = launch { hostLobby.start(memberName = "Host", admission = openHost()) }
        host.afterTaking = { frame -> if (LobbyMessage.decode(frame) is LobbyMessage.FreezeAck) starting.cancel() }
        starting.join()
        host.afterTaking = {}
        delay(TURN)
    }

    @Test
    fun `leaving the lobby during the Commit broadcast closes the room nobody received`() = runTest {
        val rig = rig()
        val inCommit = CompletableDeferred<Unit>()
        rig.host.afterCommit = {
            inCommit.complete(Unit)
            awaitCancellation()
        }
        val memberOutcome = backgroundScope.async { rig.memberLobby.awaitRoom(memberName = "Member") }
        val starting = backgroundScope.async { runCatchingCancellable { rig.hostLobby.start(memberName = "Host", admission = openHost()) } }
        inCommit.await()

        rig.hostLobby.leave()
        val stateAfterLeave = rig.host.state.value
        advanceTimeBy(TURN)
        val endedAtOnce = starting.isCompleted
        val startThrew = starting.await().exceptionOrNull()

        assertAll(
            { assertIs<SeamState.Torn>(stateAfterLeave, "leave closes the seam") },
            { assertEquals(true, endedAtOnce, "start does not wait out the broadcast") },
            { assertIs<LobbyTornException>(startThrew, "start has no room to return") },
        )
        memberOutcome.cancel()
        rig.memberLobby.leave()
    }

    /** Closing the seam ends its stream, but a reader part way through a frame is not waiting on the stream. */
    @Test
    fun `leaving the lobby ends a reader that is busy with a frame`() = runTest {
        val host = hostAlone()
        host.seam.afterTaking = { awaitCancellation() }
        HandPlayedMember(this, host).say(PING)
        delay(TURN)
        val readersBefore = host.seam.readers

        host.lobby.leave()
        delay(TURN)

        assertAll(
            { assertEquals(1, readersBefore, "rig: the reader is busy") },
            { assertEquals(0, host.seam.readers, "nothing reads the seam of a lobby that was left") },
        )
    }

    @Test
    fun `cancelling start during the Commit broadcast closes the room nobody received`() = runTest {
        val rig = rig()
        val inCommit = CompletableDeferred<Unit>()
        rig.host.afterCommit = {
            inCommit.complete(Unit)
            awaitCancellation()
        }
        val memberOutcome = backgroundScope.async { rig.memberLobby.awaitRoom(memberName = "Member") }
        val starting = backgroundScope.async { rig.hostLobby.start(memberName = "Host", admission = openHost()) }
        inCommit.await()

        starting.cancelAndJoin()

        // Without a leave, which would close the seam itself: the cancelled start has to.
        assertIs<SeamState.Torn>(rig.host.state.value, "the seam is closed")
        memberOutcome.cancel()
        rig.memberLobby.leave()
    }

    @Test
    fun `a Commit broadcast that never returns does not keep the host from its room`() = runTest {
        val rig = rig()
        rig.host.afterCommit = { awaitCancellation() }

        val seen = rig.elect()

        assertAll(
            { assertIs<MembershipEvent.Joined>(seen.memberSaw, "the Commit went out before the broadcast stalled") },
            { assertEquals(1, seen.hostRoster, "the host's roster") },
        )
    }

    @Test
    fun `a Commit broadcast that fails does not keep the host from its room`() = runTest {
        val rig = rig()
        rig.host.afterCommit = { throw IllegalStateException("the send failed") }

        val seen = rig.elect()

        assertAll(
            { assertIs<MembershipEvent.Joined>(seen.memberSaw, "the Commit went out before the broadcast failed") },
            { assertEquals(1, seen.hostRoster, "the host's roster") },
        )
    }

    @Test
    fun `a seam that tears during the Commit broadcast ends start`() = runTest {
        val rig = rig()
        rig.host.afterCommit = { rig.host.close() }
        val memberOutcome = backgroundScope.async { rig.memberLobby.awaitRoom(memberName = "Member") }

        assertFailsWith<LobbyTornException> { rig.hostLobby.start(memberName = "Host", admission = openHost()) }

        memberOutcome.cancel()
        rig.memberLobby.leave()
    }

    /** The seam has one reader, whichever of the lobby and the room it is reading for (#4334). */
    @Test
    fun `an elected room's seam is read once from its lobby on`() = runTest {
        val rig = rig()

        rig.elect()

        assertAll(
            { assertEquals(1, rig.host.readings, "readings of the host's seam") },
            { assertEquals(1, rig.member.readings, "readings of the member's seam") },
        )
    }

    @Test
    fun `a Hello the lobby's reader is holding when the room opens reaches the room`() = runTest {
        val host = hostAlone()
        val member = HandPlayedMember(this, host)
        member.onFreeze = { freeze -> member.say(LobbyMessage.encode(LobbyMessage.FreezeAck(freeze.hostId, freeze.epoch))) }
        // Once the reader has passed the ack on it parks again, and stops being dispatched. The Hello is
        // then handed to it before the election, decided by that ack, gets as far as opening the room.
        host.seam.afterTaking = { frame ->
            if (LobbyMessage.decode(frame) is LobbyMessage.FreezeAck) {
                host.dispatch.hold()
                backgroundScope.launch {
                    member.say(AdmitMessage.encode(currentHello("Early")))
                    delay(TURN)
                    host.dispatch.release()
                }
            }
        }

        val room = host.lobby.start(memberName = "Host", admission = openHost())
        advanceTimeBy(TURN * 2) // past the release

        assertAll(
            { assertEquals(1, member.challenges, "the host's room must answer the Hello its lobby's reader held") },
            { assertEquals(1, host.dispatch.holds, "rig: the host's dispatcher was held once") },
        )
        room.leave()
    }

    /** An open room answers only the members it has admitted, and nobody is admitted before the `Commit`. */
    @Test
    fun `a Commit slow to go out keeps its member`() = runTest {
        val rig = rig()
        rig.host.beforeCommit = { delay(LONGER_THAN_A_HEARTBEAT) }

        val seen = rig.elect()

        assertAll(
            { assertIs<MembershipEvent.Joined>(seen.memberSaw, "the member waits for a host that answers its pings") },
            { assertEquals(1, seen.hostRoster, "the host's roster") },
        )
    }

    @Test
    fun `the lobby stops answering pings once the Commit has gone out`() = runTest {
        val host = hostAlone()
        val member = HandPlayedMember(this, host)
        member.onFreeze = { freeze -> member.say(LobbyMessage.encode(LobbyMessage.FreezeAck(freeze.hostId, freeze.epoch))) }
        member.say(PING)
        advanceTimeBy(TURN)
        val answeredInLobby = member.pongs

        val room = host.lobby.start(memberName = "Host", admission = openHost())
        member.say(PING)
        advanceTimeBy(TURN)

        assertAll(
            { assertEquals(1, answeredInLobby, "rig: a lobby answers a ping") },
            { assertEquals(1, member.pongs, "a room answers nobody it has not admitted") },
        )
        room.leave()
    }

    private class Seen(val memberSaw: MembershipEvent, val hostRoster: Int)

    /**
     * Two lobbies on one in-memory mesh, the host's woven first so it holds the lower id. Everything the
     * host's lobby and room launch runs on [hostDispatch], which a test can hold still.
     */
    private class Rig(
        val host: HandoverSeam,
        val member: HandoverSeam,
        val hostLobby: ElectionLobby,
        val memberLobby: ElectionLobby,
        val hostDispatch: HeldDispatcher,
    ) {
        val helloSent = CompletableDeferred<Unit>()
        val challengeSent = CompletableDeferred<Unit>()

        init {
            member.afterHello = { helloSent.complete(Unit) }
            host.afterChallenge = { challengeSent.complete(Unit) }
        }
    }

    private suspend fun TestScope.rig(hostKeys: DeviceKeyStore = fakeKeyStore(HOST_DEVICE)): Rig {
        val loom = InMemoryLoom()
        val hostSeam = HandoverSeam(loom.weave(Rendezvous.New(Pattern(ROOM))))
        val memberSeam = HandoverSeam(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))))
        val hostDispatch = HeldDispatcher(StandardTestDispatcher(testScheduler))
        val hostLobby = lobby(hostSeam, loom, backgroundScope + hostDispatch, hostKeys, virtualClock())
        val memberLobby = lobby(memberSeam, loom, backgroundScope, fakeKeyStore(MEMBER_DEVICE), virtualClock())
        hostLobby.peers.first { it.size == 2 }
        memberLobby.peers.first { it.size == 2 }
        assertEquals(hostLobby.selfId, memberLobby.host.value, "rig: both lobbies elect the host's seam")
        return Rig(hostSeam, memberSeam, hostLobby, memberLobby, hostDispatch)
    }

    /** [clock] must follow virtual time: the lobby's heartbeat detectors read it, and one that stands still never gives up. */
    private fun lobby(seam: Seam, loom: InMemoryLoom, scope: CoroutineScope, keys: DeviceKeyStore, clock: () -> Instant): ElectionLobby =
        SeamElectionLobby(
            reader = SeamReader(seam, scope),
            factory = SeamRoomFactory(
                loom, scope, clock = clock, deviceKeyStore = keys, actAs = { ActAs.Device }, deviceId = { "test-device" },
            ),
            scope = scope, clock = clock, roomKey = null, actAs = ActAs.Device, priority = 0,
        )

    /** A host's lobby on a mesh of its own, for a [HandPlayedMember] to join. */
    private class HostAlone(val loom: InMemoryLoom, val seam: HandoverSeam, val lobby: ElectionLobby, val dispatch: HeldDispatcher)

    private suspend fun TestScope.hostAlone(): HostAlone {
        val loom = InMemoryLoom()
        val seam = HandoverSeam(loom.weave(Rendezvous.New(Pattern(ROOM))))
        val dispatch = HeldDispatcher(StandardTestDispatcher(testScheduler))
        return HostAlone(loom, seam, lobby(seam, loom, backgroundScope + dispatch, fakeKeyStore(HOST_DEVICE), virtualClock()), dispatch)
    }

    /** A peer with no lobby of its own: it says what the test has it say, and counts what it is told. */
    private class HandPlayedMember private constructor(private val seam: Seam) {
        var onFreeze: suspend (LobbyMessage.Freeze) -> Unit = {}
        var challenges = 0
            private set
        var pongs = 0
            private set

        suspend fun say(frame: ByteArray) = seam.broadcast(frame)

        private suspend fun listen() = seam.incoming.collect { swatch ->
            val frame = swatch.toByteArray()
            (LobbyMessage.decode(frame) as? LobbyMessage.Freeze)?.let { onFreeze(it) }
            if (AdmitMessage.decode(frame) is AdmitMessage.Challenge) challenges++
            if (frame.decodeToString().startsWith(HeartbeatPartitionDetector.PONG_PREFIX)) pongs++
        }

        companion object {
            suspend operator fun invoke(scope: TestScope, host: HostAlone): HandPlayedMember {
                val member = HandPlayedMember(host.loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))))
                scope.backgroundScope.launch { member.listen() }
                host.lobby.peers.first { it.size == 2 }
                return member
            }
        }
    }

    private fun openHost() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    /** Runs the election and reports what the member is told, which without its Hello is a timed-out admission. */
    private suspend fun Rig.elect(): Seen = coroutineScope {
        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Member") }
        val hostRoom = hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val memberSaw = memberRoom.admissionVerdict()
        Seen(memberSaw, hostRoom.roster.value.size).also {
            memberRoom.leave()
            hostRoom.leave()
        }
    }

    private suspend fun Room.admissionVerdict(): MembershipEvent =
        events.first { it is MembershipEvent.Joined || it is MembershipEvent.AdmissionFailed }

    private companion object {
        const val ROOM = "g"
        const val HOST_DEVICE = 0
        const val MEMBER_DEVICE = 1

        /** Past the 6 s or so in which a lobby's heartbeat gives a silent host up, inside the 10 s a round waits. */
        val LONGER_THAN_A_HEARTBEAT = 9.seconds

        /** Enough virtual time for everything already runnable to run. */
        val TURN = 1.milliseconds
    }
}

private val PING = HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray()

/**
 * A seam that counts the readings of [incoming], and runs a hook after each handover frame has been
 * accepted and before the send returns.
 */
private class HandoverSeam(private val inner: Seam) : Seam by inner {
    var beforeCommit: suspend () -> Unit = {}
    var afterCommit: suspend () -> Unit = {}
    var afterHello: suspend () -> Unit = {}
    var afterChallenge: suspend () -> Unit = {}

    /** Runs when the reader has finished with a frame and is about to wait for the next. */
    var afterTaking: suspend (ByteArray) -> Unit = {}

    var commitsSent = 0
        private set

    /** How many readings of [incoming] are under way: one at most, by the [Seam] contract. */
    var readers = 0
        private set

    /** How many readings there have ever been. */
    var readings = 0
        private set

    override val incoming: Flow<Swatch> = flow {
        readings++
        readers++
        check(readers == 1) { "two readers of one seam's incoming at once" }
        try {
            inner.incoming.collect { frame ->
                emit(frame)
                afterTaking(frame.toByteArray())
            }
        } finally {
            readers--
        }
    }

    override suspend fun broadcast(payload: ByteArray) {
        val commit = LobbyMessage.decode(payload) is LobbyMessage.Commit
        if (commit) beforeCommit()
        inner.broadcast(payload)
        if (commit) {
            commitsSent++
            afterCommit()
        }
        if (AdmitMessage.decode(payload) is AdmitMessage.Hello) afterHello()
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        inner.sendTo(peer, payload)
        if (AdmitMessage.decode(payload) is AdmitMessage.Challenge) afterChallenge()
    }
}

/**
 * Passes work to [inner], except between [hold] and [release], when it keeps it in order. It is a [Delay]
 * as [inner] is: a dispatcher that is not one sends every `delay` on it to the real clock.
 */
@OptIn(InternalCoroutinesApi::class)
private class HeldDispatcher(private val inner: TestDispatcher) : CoroutineDispatcher(), Delay by inner {
    private var held: MutableList<Pair<CoroutineContext, Runnable>>? = null
    var holds = 0
        private set

    fun hold() {
        holds++
        held = mutableListOf()
    }

    fun release() {
        val waiting = held.orEmpty()
        held = null
        waiting.forEach { (context, block) -> inner.dispatch(context, block) }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        held?.add(context to block) ?: inner.dispatch(context, block)
    }
}

private class KeyStoreDown : Exception("the key store is down")

/** [inner], except that the first read of its device key fails. */
private class FailsOnce(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
    private var failed = false

    override suspend fun deviceKey(): DeviceKey {
        if (!failed) {
            failed = true
            throw KeyStoreDown()
        }
        return inner.deviceKey()
    }
}
