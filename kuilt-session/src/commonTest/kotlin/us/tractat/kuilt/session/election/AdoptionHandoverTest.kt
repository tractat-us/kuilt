@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext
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
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * No frame sent in answer to a `Commit` is lost while the host's seam passes from its lobby's reader to
 * its room's (#4331).
 *
 * A member adopts the moment it reads `Commit` and says `Hello` once. [Seam.incoming] has one reader at
 * a time, so a `Hello` that reaches the host while the lobby still reads is lost in one of two ways: the
 * lobby takes it and drops it as no lobby frame, or the lobby's reader is cancelled already holding it.
 * Both schedules are forced here rather than raced, in virtual time, through [HandoverSeam].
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
            { assertEquals(listOf(ROOM_READER), rig.host.helloTakenBy, "which reading of the host's seam took the Hello") },
        )
    }

    @Test
    fun `a Hello handed to a reader that is then cancelled is admitted`() = runTest {
        val rig = rig()
        // The host's own coroutines stop being dispatched once the Commit is out, so a lobby reader still
        // parked on the seam is handed the Hello and cancelled before it can run.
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
            { assertEquals(listOf(ROOM_READER), rig.host.helloTakenBy, "which reading of the host's seam took the Hello") },
            { assertEquals(1, rig.hostDispatch.holds, "rig: the host's dispatcher was held once") },
        )
    }

    /**
     * The member's side of the same handover, which was always in order: the member stops its lobby's
     * reader before its room says `Hello`, so the `Challenge` that answers it waits for the room's reader.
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
            { assertEquals(listOf(ROOM_READER), rig.member.challengeTakenBy, "which reading of the member's seam took the Challenge") },
        )
    }

    @Test
    fun `a host whose key cannot be read sends no Commit and can start again`() = runTest {
        val rig = rig(hostKeys = FailsOnce(fakeKeyStore(HOST_DEVICE)))
        val memberOutcome = async { rig.memberLobby.awaitRoom(memberName = "Member") }

        assertFailsWith<KeyStoreDown> { rig.hostLobby.start(memberName = "Host", admission = openHost()) }
        advanceTimeBy(SETTLED)
        val commitsAfterFailure = rig.host.commitsSent
        val readersAfterFailure = rig.host.readers
        val hostRoom = rig.hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val memberSaw = memberRoom.admissionVerdict()

        assertAll(
            { assertEquals(0, commitsAfterFailure, "a Commit invites the members into a room, and there was none") },
            { assertEquals(1, readersAfterFailure, "the lobby reads its seam again after the failure") },
            { assertIs<MembershipEvent.Joined>(memberSaw, "the second start admits the member") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `cancelling start before its room opens leaves a lobby that can start again`() = runTest {
        val rig = rig()
        val memberOutcome = async { rig.memberLobby.awaitRoom(memberName = "Member") }

        rig.cancelStartAsTheLobbyStopsReading()
        val commitsAfterCancel = rig.host.commitsSent
        val readersAfterCancel = rig.host.readers
        val hostRoom = rig.hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val memberSaw = memberRoom.admissionVerdict()

        assertAll(
            { assertEquals(0, commitsAfterCancel, "there was no room to invite the members into") },
            { assertEquals(1, readersAfterCancel, "the lobby reads its seam again") },
            { assertIs<MembershipEvent.Joined>(memberSaw, "the second start admits the member") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `leaving after start was cancelled before its room opened closes the seam`() = runTest {
        val rig = rig()
        val memberOutcome = backgroundScope.async { rig.memberLobby.awaitRoom(memberName = "Member") }
        rig.cancelStartAsTheLobbyStopsReading()

        rig.hostLobby.leave()

        assertIs<SeamState.Torn>(rig.host.state.value, "leave closes a seam no room owns")
        memberOutcome.cancel()
        rig.memberLobby.leave()
    }

    /**
     * The pong's coroutine is cancelled before it first runs, so nothing in it can say it is over. The
     * lobby that reads again must not take that pong for one still on its way.
     */
    @Test
    fun `a pong lost with the stopped reader does not silence the lobby that reads again`() = runTest {
        val rig = rig()
        val memberOutcome = backgroundScope.async { rig.memberLobby.awaitRoom(memberName = "Member") }
        rig.host.afterLastAck = { deliver ->
            rig.hostDispatch.hold()
            deliver(Swatch(PING, sender = rig.member.selfId))
            backgroundScope.launch {
                delay(TURN)
                rig.hostDispatch.release()
            }
        }
        rig.cancelStartAsTheLobbyStopsReading()
        val pongsBefore = rig.host.pongsSent

        rig.member.sendTo(rig.host.selfId, PING)
        advanceTimeBy(SETTLED)

        assertAll(
            { assertEquals(1, rig.hostDispatch.holds, "rig: the first pong was held back once") },
            { assertEquals(pongsBefore + 1, rig.host.pongsSent, "the lobby answers the member's next ping") },
        )
        memberOutcome.cancel()
        rig.memberLobby.leave()
        rig.hostLobby.leave()
    }

    /** With nobody to acknowledge, the second start can reach its room before the first reader has ended. */
    @Test
    fun `a start that follows a cancelled one waits for the stopped reader`() = runTest {
        val loom = InMemoryLoom()
        val seam = HandoverSeam(loom.weave(Rendezvous.New(Pattern(ROOM))))
        val lobby = lobby(seam, loom, backgroundScope, fakeKeyStore(HOST_DEVICE))
        delay(TURN)
        val stopping = CompletableDeferred<Unit>()
        seam.whenReaderStops = { stopping.complete(Unit) }
        val first = launch { lobby.start(memberName = "Host", admission = openHost()) }
        stopping.await()
        first.cancelAndJoin()
        val readersAtSecondStart = seam.readers

        // [HandoverSeam] fails a second reading that begins before the first has ended.
        val room = lobby.start(memberName = "Host", admission = openHost())
        delay(SETTLED)

        assertAll(
            { assertEquals(1, readersAtSecondStart, "rig: the first reader is still ending") },
            { assertEquals(1, seam.readers, "only the room reads") },
        )
        room.leave()
    }

    /** Starts the host and cancels it once its round is agreed and the lobby's reader has been told to stop. */
    private suspend fun Rig.cancelStartAsTheLobbyStopsReading() = coroutineScope {
        val stopping = CompletableDeferred<Unit>()
        host.whenReaderStops = { stopping.complete(Unit) }
        val starting = launch { hostLobby.start(memberName = "Host", admission = openHost()) }
        stopping.await()
        starting.cancelAndJoin()
        host.whenReaderStops = {}
        delay(SETTLED)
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
        advanceTimeBy(SETTLED)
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
        val hostLobby = lobby(hostSeam, loom, backgroundScope + hostDispatch, hostKeys)
        val memberLobby = lobby(memberSeam, loom, backgroundScope, fakeKeyStore(MEMBER_DEVICE))
        hostLobby.peers.first { it.size == 2 }
        memberLobby.peers.first { it.size == 2 }
        assertEquals(hostLobby.selfId, memberLobby.host.value, "rig: both lobbies elect the host's seam")
        return Rig(hostSeam, memberSeam, hostLobby, memberLobby, hostDispatch)
    }

    private fun lobby(seam: Seam, loom: InMemoryLoom, scope: CoroutineScope, keys: DeviceKeyStore): ElectionLobby {
        val epoch = { Instant.fromEpochMilliseconds(0L) }
        return SeamElectionLobby(
            seam = seam,
            factory = SeamRoomFactory(
                loom, scope, clock = epoch, deviceKeyStore = keys, actAs = { ActAs.Device }, deviceId = { "test-device" },
            ),
            scope = scope, clock = epoch, roomKey = null, actAs = ActAs.Device, priority = 0,
        )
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

        /** The second reading of a seam: the lobby's is the first. */
        const val ROOM_READER = 2

        /** Enough virtual time for everything already runnable to run. */
        val TURN = 1.milliseconds

        /** Long enough for a stopped reader to end and for one waiting on it to begin. */
        val SETTLED = STOPPING * 2
    }
}

/** How long a [HandoverSeam] reading takes to end once it is told to. */
private val STOPPING = 1.milliseconds

private val PING = HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray()
private val PONG = HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray()

/**
 * A seam that says which reading of [incoming], counted from 1, took each `Hello` and `Challenge`, and
 * runs a hook after each handover frame has been accepted and before the send returns.
 */
private class HandoverSeam(private val inner: Seam) : Seam by inner {
    var afterCommit: suspend () -> Unit = {}
    var afterHello: suspend () -> Unit = {}
    var afterChallenge: suspend () -> Unit = {}

    /** Runs as the reader takes a `FreezeAck`, after it has handled it, and can hand it another frame. */
    var afterLastAck: suspend (deliver: suspend (Swatch) -> Unit) -> Unit = {}

    /** Runs when a reading of [incoming] has been told to end and has not ended yet. */
    var whenReaderStops: () -> Unit = {}

    val helloTakenBy = mutableListOf<Int>()
    val challengeTakenBy = mutableListOf<Int>()
    var commitsSent = 0
        private set
    var pongsSent = 0
        private set

    /**
     * How many readings of [incoming] are under way: one at most, by the [Seam] contract. A reading takes
     * [STOPPING] to end, as one busy with a frame does, so a second that does not wait for it is caught.
     */
    var readers = 0
        private set
    private var readings = 0

    override val incoming: Flow<Swatch> = flow {
        val reading = ++readings
        readers++
        check(readers == 1) { "two readers of one seam's incoming at once" }
        try {
            inner.incoming.collect { frame ->
                when (AdmitMessage.decode(frame.toByteArray())) {
                    is AdmitMessage.Hello -> helloTakenBy += reading
                    is AdmitMessage.Challenge -> challengeTakenBy += reading
                    else -> {}
                }
                emit(frame)
                if (LobbyMessage.decode(frame.toByteArray()) is LobbyMessage.FreezeAck) afterLastAck { emit(it) }
            }
        } finally {
            whenReaderStops()
            withContext(NonCancellable) { delay(STOPPING) }
            readers--
        }
    }

    override suspend fun broadcast(payload: ByteArray) {
        inner.broadcast(payload)
        if (LobbyMessage.decode(payload) is LobbyMessage.Commit) {
            commitsSent++
            afterCommit()
        }
        if (AdmitMessage.decode(payload) is AdmitMessage.Hello) afterHello()
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        inner.sendTo(peer, payload)
        if (AdmitMessage.decode(payload) is AdmitMessage.Challenge) afterChallenge()
        if (payload.contentEquals(PONG)) pongsSent++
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
