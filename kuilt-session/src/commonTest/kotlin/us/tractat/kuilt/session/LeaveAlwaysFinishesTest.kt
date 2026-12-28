@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_STALL_BOUND
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A room that starts to leave always finishes, whatever becomes of its `Goodbye`, and no `leave()`
 * returns before it has (#3043).
 *
 * A device joins a real `MuxServerLoom` hub through a `MuxClientLoom`. The `Goodbye` is held up either by
 * the channel, which is where a test can park exactly that frame, or by a link that has stopped sending
 * with everything ahead of it full, which is what a peer that has stopped reading looks like.
 */
class LeaveAlwaysFinishesTest {

    @Test
    fun `a leave cancelled while its goodbye is parked still ends the room`(): TestResult = rig {
        val room = join()
        var readerCompleted = false
        backgroundScope.launch {
            room.incomingFrom(HUB).collect {}
            readerCompleted = true
        }
        runCurrent()
        var returned = false
        parkGoodbyes = true
        val leaving = launch {
            room.leave()
            returned = true
        }
        runCurrent()
        val parked = goodbyesParked
        val listedWhileParked = room.roster.value.isNotEmpty()

        leaving.cancel()
        withTimeoutOrNull(WAIT) { leaving.join() }
        val ended = leaving.isCompleted
        letParkedGoodbyesGo()

        assertAll(
            { assertEquals(1, parked, "rig: the goodbye was parked when the leave was cancelled") },
            { assertTrue(listedWhileParked, "rig: the room had not ended by then") },
            { assertTrue(ended, "the cancelled leave ends") },
            { assertFalse(returned, "and tells its caller of the cancellation rather than returning") },
            { assertEquals(emptySet(), room.roster.value, "the room that left lists nobody") },
            { assertTrue(readerCompleted, "its member readers complete") },
            { assertIs<SeamState.Torn>(channel.state.value, "and its channel is closed") },
        )
    }

    @Test
    fun `a leave cancelled while its channel is closing still closes it`(): TestResult = rig {
        val room = join()
        val closeGate = CompletableDeferred<Unit>()
        var closing = false
        onChannelClose = {
            closing = true
            closeGate.await()
        }
        val leaving = launch { room.leave() }
        runCurrent()
        val cancelledMidClose = closing && leaving.isActive

        leaving.cancel()
        runCurrent()
        closeGate.complete(Unit)
        leaving.join()

        assertAll(
            { assertTrue(cancelledMidClose, "rig: the channel was closing when the leave was cancelled") },
            { assertIs<SeamState.Torn>(channel.state.value, "the channel is closed") },
            { assertTrue(leaving.isCancelled, "and the caller is told of the cancellation") },
        )
    }

    @Test
    fun `a leave whose peer has stopped reading returns and closes the channel`(): TestResult = rig {
        val room = join()
        linkStalled = true
        // Ends with the room: a send into a room that has closed returns at once, and would spin.
        val filling = backgroundScope.launch { while (room.roster.value.isNotEmpty()) room.broadcast(byteArrayOf(1)) }
        runCurrent()
        val full = filling.isActive

        val leaving = launch { room.leave() }
        // Before the mesh cuts the stalled link, so it is the leave that gave up and not the link that was freed.
        delay(DEFAULT_MESH_STALL_BOUND - 1.seconds)
        val returned = leaving.isCompleted
        val channelState = channel.state.value
        // A leave cannot be cancelled, so one that is still stuck is let go this way, to fail and not hang.
        channel.close()

        assertAll(
            { assertTrue(full && sendsStalled > 0, "rig: the link is stalled and everything ahead of it full") },
            { assertTrue(returned, "the leave returns") },
            { assertEquals(emptySet(), room.roster.value, "the room lists nobody") },
            { assertIs<SeamState.Torn>(channelState, "and its channel is closed") },
        )
    }

    /** An app that rarely pings must not wait that long to leave, since the wait cannot be cancelled. */
    @Test
    fun `a long heartbeat interval does not lengthen the wait for a stuck goodbye`(): TestResult =
        rig(HeartbeatConfig(interval = 1.hours, timeout = 3.hours)) {
            val room = join()
            parkGoodbyes = true
            val leaving = launch { room.leave() }
            runCurrent()
            val parked = goodbyesParked

            delay(6.seconds)
            val returned = leaving.isCompleted
            letParkedGoodbyesGo()

            assertAll(
                { assertEquals(1, parked, "rig: the goodbye was stuck") },
                { assertTrue(returned, "the leave gave up on it within seconds") },
            )
        }

    @Test
    fun `a second leave returns only once the first has ended the room`(): TestResult = rig {
        val room = join()
        parkGoodbyes = true
        val first = launch { room.leave() }
        runCurrent()
        var stateAtTheSecondsReturn: SeamState? = null
        val second = launch {
            room.leave()
            stateAtTheSecondsReturn = channel.state.value
        }
        runCurrent()
        val secondWaited = second.isActive
        val stateWhileParked = channel.state.value

        letParkedGoodbyesGo()
        first.join()
        second.join()

        assertAll(
            { assertIsNot<SeamState.Torn>(stateWhileParked, "rig: the first leave had not closed the channel") },
            { assertTrue(secondWaited, "the second waits for the first") },
            { assertIs<SeamState.Torn>(stateAtTheSecondsReturn, "so its return means the room has left") },
        )
    }

    /** The one `finally { room.leave(); other.close() }` depends on: a throw here would skip the other close. */
    @Test
    fun `a caller already cancelled whose leave is the second waits and returns normally`(): TestResult = rig {
        val room = join()
        parkGoodbyes = true
        val first = launch { room.leave() }
        runCurrent()
        var stateAtTheSecondsReturn: SeamState? = null
        val second = launch {
            currentCoroutineContext().cancel()
            room.leave()
            stateAtTheSecondsReturn = channel.state.value
        }
        runCurrent()
        val secondWaited = !second.isCompleted
        val firstStillLeaving = first.isActive

        letParkedGoodbyesGo()
        first.join()
        second.join()

        assertAll(
            { assertTrue(firstStillLeaving, "rig: the first leave was still running") },
            { assertTrue(secondWaited, "the second waits for the first, cancelled as its caller is") },
            { assertIs<SeamState.Torn>(stateAtTheSecondsReturn, "and returns normally once the room has left") },
        )
    }

    @Test
    fun `a second leave cancelled while it waits throws at once and the room still ends`(): TestResult = rig {
        val room = join()
        parkGoodbyes = true
        val first = launch { room.leave() }
        runCurrent()
        var returned = false
        val second = launch {
            room.leave()
            returned = true
        }
        runCurrent()

        second.cancel()
        runCurrent()
        val secondEnded = second.isCompleted
        val firstStillLeaving = first.isActive
        letParkedGoodbyesGo()
        first.join()

        assertAll(
            { assertTrue(secondEnded && firstStillLeaving, "the second ends before the first has") },
            { assertFalse(returned, "by throwing") },
            { assertIs<SeamState.Torn>(channel.state.value, "and the room ends all the same") },
        )
    }

    @Test
    fun `when the channel fails to close the first leave throws and a waiting second returns`(): TestResult = rig {
        val room = join()
        val closeGate = CompletableDeferred<Unit>()
        onChannelClose = {
            closeGate.await()
            throw UnsupportedOperationException("the channel would not close")
        }
        var thrown: Throwable? = null
        val first = launch {
            try {
                room.leave()
            } catch (failure: UnsupportedOperationException) {
                thrown = failure
            }
        }
        runCurrent()
        var secondReturned = false
        val second = launch {
            room.leave()
            secondReturned = true
        }
        runCurrent()
        val secondWaited = second.isActive

        closeGate.complete(Unit)
        first.join()
        second.join()

        assertAll(
            { assertTrue(secondWaited, "rig: the second was waiting when the close failed") },
            { assertEquals("the channel would not close", thrown?.message, "the first is told") },
            { assertTrue(secondReturned, "and the second returns normally") },
        )
    }

    /** What a downstream lobby does: the player's leave is cancelled with its screen, and they come back. */
    @Test
    fun `a device whose leave was cancelled can join the room again`(): TestResult = rig {
        val lobby = join("lobby")
        val first = join()
        val firstChannel = channel
        parkGoodbyes = true
        val leaving = launch { first.leave() }
        runCurrent()
        leaving.cancel()
        withTimeoutOrNull(WAIT) { leaving.join() }
        parkGoodbyes = false

        val second = device.join(InMemoryTag(TABLE))
        val admitted = withTimeoutOrNull(WAIT) { second.roster.first { it.isNotEmpty() } } != null
        val heard = backgroundScope.launch { second.incoming.first { it.payload.toList() == listOf<Byte>(7) } }
        runCurrent()
        tableHost.broadcast(byteArrayOf(7))
        runCurrent()
        letParkedGoodbyesGo()

        assertAll(
            { assertTrue(channel !== firstChannel, "the rejoin is on a channel of its own") },
            { assertTrue(admitted, "and is admitted") },
            { assertEquals(listOf(second.selfId), tableHost.roster.value.map { it.id }, "the host lists the device, once") },
            { assertTrue(heard.isCompleted, "and it hears the host") },
            { assertTrue(lobby.roster.value.isNotEmpty(), "the lobby, on the same link, never noticed") },
        )
    }

    /** A closing channel may call back into the room that is closing it, and must not wait for itself. */
    @Test
    fun `a leave made from inside the room's own close does not wait for it`(): TestResult = rig {
        val room = join()
        var innerReturned = false
        onChannelClose = { innerReturned = withTimeoutOrNull(WAIT) { room.leave() } != null }

        room.leave()

        assertAll(
            { assertTrue(innerReturned, "the inner leave returned") },
            { assertIs<SeamState.Torn>(channel.state.value, "and the outer one closed the channel") },
        )
    }

    /** A teardown path is usually cancelled already. It gets the whole leave, and goes on with its own cleanup. */
    @Test
    fun `a caller already cancelled still gets the whole leave`(): TestResult = rig {
        val room = join()
        var returned = false
        launch {
            currentCoroutineContext().cancel()
            room.leave()
            returned = true
        }.join()
        runCurrent()

        assertAll(
            { assertTrue(returned, "the leave returns to its caller") },
            { assertIs<SeamState.Torn>(channel.state.value, "with the channel closed") },
            { assertEquals(emptySet(), tableHost.roster.value, "and the host told goodbye") },
        )
    }

    private class Rig(private val test: TestScope, heartbeat: HeartbeatConfig) {
        val backgroundScope get() = test.backgroundScope
        private val dispatcher = requireNotNull(test.coroutineContext[ContinuationInterceptor])
        private val source = InMemoryConnectionSource()
        private val hub = MuxServerLoom(source, test.backgroundScope, HUB, RoomAuthorizer.AllowAll, dispatcher, Random(3043L))
        private val clock: () -> Instant = { Instant.fromEpochMilliseconds(test.testScheduler.currentTime) }

        /** While set, a `Goodbye` waits for [goodbyeGate] before it is sent. */
        var parkGoodbyes = false
        var goodbyesParked = 0
            private set
        private val goodbyeGate = CompletableDeferred<Unit>()

        /** Also how a leave still stuck at the end of a test is let go, since it cannot be cancelled. */
        fun letParkedGoodbyesGo() {
            goodbyeGate.complete(Unit)
        }

        /** While set, the device's link takes no frame: each send waits for good, or until the link closes. */
        var linkStalled = false
        var sendsStalled = 0
            private set

        /** Run as a channel closes, on the coroutine closing it. */
        var onChannelClose: suspend () -> Unit = {}

        /** The channel the device wove last. */
        lateinit var channel: Seam
            private set
        lateinit var tableHost: Room
            private set

        private val link = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam {
                val (hubEnd, clientEnd) = connectionPair()
                source.offer(hubEnd)
                return hubMesh(LinkMemory(PeerId("device")), listOf(Stallable(clientEnd)), dispatcher, Random(1L))
            }
        }

        private inner class Stallable(private val inner: Connection) : Connection by inner {
            override suspend fun send(frame: ByteArray) {
                if (linkStalled) {
                    sendsStalled++
                    awaitCancellation()
                }
                inner.send(frame)
            }
        }

        private val mux = MuxClientLoom(link, Rendezvous.Existing(InMemoryTag("hub")), test.backgroundScope) { rendezvous ->
            when (rendezvous) {
                is Rendezvous.New -> rendezvous.pattern.sessionName
                is Rendezvous.Existing -> rendezvous.tag.sessionName
            }
        }

        private val channels = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = Channel(mux.weave(rendezvous)).also { channel = it }
        }

        private inner class Channel(private val inner: Seam) : Seam by inner {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                if (parkGoodbyes && AdmitMessage.decode(payload) is AdmitMessage.Goodbye) {
                    goodbyesParked++
                    goodbyeGate.await()
                }
                inner.sendTo(peer, payload)
            }

            override suspend fun close(reason: CloseReason) {
                onChannelClose()
                inner.close(reason)
            }
        }

        val device = SeamRoomFactory(
            channels,
            test.backgroundScope,
            clock,
            fakeKeyStore(1),
            actAs = { ActAs.Device },
            deviceId = { "phone" },
            heartbeatConfig = heartbeat,
        )

        suspend fun host(name: String): Room =
            SeamHostRoomFactory(hub, test.backgroundScope, clock, fakeKeyStore(0), actAs = { ActAs.Device })
                .host(Pattern(name), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

        suspend fun open() {
            host("lobby")
            tableHost = host(TABLE)
        }

        /** Join [name], and be admitted. */
        suspend fun join(name: String = TABLE): Room =
            device.join(InMemoryTag(name)).also { room -> room.roster.first { it.isNotEmpty() } }

        fun runCurrent() = test.runCurrent()

        fun launch(block: suspend () -> Unit) = test.launch { block() }
    }

    private fun rig(heartbeat: HeartbeatConfig = HeartbeatConfig(), body: suspend Rig.() -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            Rig(this, heartbeat).apply { open() }.body()
        }

    private companion object {
        val HUB = PeerId("hub")
        const val TABLE = "table"
        val WAIT = 60.seconds
    }
}
