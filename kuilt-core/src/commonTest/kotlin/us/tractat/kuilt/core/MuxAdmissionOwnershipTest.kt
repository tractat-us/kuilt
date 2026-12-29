@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.awaitCancellation
import us.tractat.kuilt.core.fabric.CloseCountingConnection
import us.tractat.kuilt.core.fabric.meshData
import us.tractat.kuilt.core.fabric.greetMesh
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.ConnectionSource
import us.tractat.kuilt.core.fabric.meshNonce
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class MuxAdmissionOwnershipTest {
    @Test
    fun cancellationAfterRegistrationStillDeregistersTheRecord() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val delegate = StandardTestDispatcher(testScheduler)
        var loom: MuxServerLoom? = null
        var cancellationFired = false
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val current = loom
                if (!cancellationFired && current != null && current.connectedPeers.value.isNotEmpty()) {
                    cancellationFired = true
                    current.close()
                }
                delegate.dispatch(context, block)
            }
        }
        val (raw, remote) = connectionPair()
        val conn = CloseCountingConnection(raw)
        val server = MuxServerLoom(
            InMemoryConnectionSource().also { it.offer(conn) },
            CoroutineScope(backgroundScope.coroutineContext + dispatcher), PeerId("server"),
            RoomAuthorizer.AllowAll, delegate, Random(7),
        )
        loom = server
        remote.greetMesh(PeerId("client"), meshNonce(1))
        runCurrent()
        try {
            assertAll(
                { assertTrue(cancellationFired, "rig: a registered record existed before pump dispatch") },
                { assertTrue(server.backgroundJobsForTest.all { it.isCompleted }, "loom pumps stop") },
                { assertTrue(server.connectedPeers.value.isEmpty(), "registered read-loop teardown must run even before dispatch") },
                { assertEquals(0, conn.closeCalls, "registered seams retain the provider-owned lifecycle") },
                { assertFalse(conn.collectionEnded.isCompleted, "the adopted wrapper remains provider-owned") },
            )
        } finally {
            server.close()
            remote.close()
            runCurrent()
        }
    }

    @Test
    fun cancellingOnlyTheAcceptPumpKeepsRegisteredReadersWorking() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (raw, remote) = connectionPair()
        val conn = CloseCountingConnection(raw)
        val server = MuxServerLoom(
            InMemoryConnectionSource().also { it.offer(conn) }, backgroundScope, PeerId("server"),
            RoomAuthorizer.AllowAll, StandardTestDispatcher(testScheduler), Random(7),
        )
        val room = server.host(Pattern("room"))
        val received = mutableListOf<Swatch>()
        backgroundScope.launch { room.incoming.collect { received += it } }
        remote.greetMesh(PeerId("client"), meshNonce(1))
        runCurrent()
        assertEquals(setOf(PeerId("client")), server.connectedPeers.value, "rig: registration finished")
        server.backgroundJobsForTest.first().cancel()
        remote.send(meshData(NamedFrame.encode("room".encodeToByteArray(), byteArrayOf(7))))
        runCurrent()
        try {
            assertAll(
                { assertEquals(listOf(7), received.map { it.toByteArray().single().toInt() }, "registered readers outlive acceptance") },
                { assertEquals(0, conn.closeCalls, "accept cancellation must not close an adopted connection") },
                { assertTrue(PeerId("client") in room.peers.value, "the room sees the adopted peer") },
            )
            remote.close()
            runCurrent()
            assertAll(
                { assertTrue(server.connectedPeers.value.isEmpty(), "peer loss deregisters the record") },
                { assertFalse(PeerId("client") in room.peers.value, "peer loss deregisters room membership") },
                { assertTrue(conn.collectionEnded.isCompleted, "peer loss stops the wrapper") },
            )
        } finally {
            server.close()
            remote.close()
            room.close()
        }
    }

    @Test
    fun cancellationBeforeRegistrationClosesTheTemporarySeam() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val delegate = StandardTestDispatcher(testScheduler)
        val pumpParents = mutableSetOf<Job>()
        var cancellationFired = false
        lateinit var loom: MuxServerLoom
        // The supplied dispatcher runs the wrapper pump, then the constructed mesh's reader.
        // Cancel admission on that second scope's first dispatch: the mesh exists, but Mux has
        // not received it or registered it yet. No real threads, sleeps, or production hooks.
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val parent = context[Job]?.parent
                if (parent != null && pumpParents.add(parent) && pumpParents.size == 2) {
                    cancellationFired = true
                    loom.close()
                }
                delegate.dispatch(context, block)
            }
        }
        val (raw, remote) = connectionPair()
        val conn = CloseCountingConnection(raw)
        loom = MuxServerLoom(
            InMemoryConnectionSource().also { it.offer(conn) }, backgroundScope, PeerId("server"),
            RoomAuthorizer.AllowAll, dispatcher, Random(7),
        )
        remote.greetMesh(PeerId("client"), meshNonce(1))
        runCurrent()
        try {
            assertAll(
                { assertTrue(cancellationFired, "rig: construction dispatched the mesh reader and cancelled admission") },
                { assertTrue(loom.connectedPeers.value.isEmpty(), "the temporary seam was never registered") },
                { assertEquals(1, conn.closeCalls, "cancelled registration must close the temporary seam") },
                { assertTrue(conn.collectionEnded.isCompleted, "closing the temporary seam stops its wrapper pump") },
                { assertTrue(pumpParents.all { scope -> scope.children.none { it.isActive } }, "nothing of the temporary mesh may still run") },
            )
        } finally {
            loom.close()
            remote.close()
        }
    }

    /** Whoever dials a hub's own address from the hub reaches it. Its admission must not go on waiting for a peer. */
    @Test
    fun aLinkThatLeadsBackToThisServerIsDoneWithAtOnce() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (one, other) = connectionPair()
        val ends = listOf(CloseCountingConnection(one), CloseCountingConnection(other))
        val source = InMemoryConnectionSource()
        val server = MuxServerLoom(
            source, backgroundScope, PeerId("server"), RoomAuthorizer.AllowAll, StandardTestDispatcher(testScheduler), Random(7),
        )
        fun admissions() = server.backgroundJobsForTest.sumOf { pump -> pump.descendants().count { it.isActive } }
        runCurrent()
        val idle = admissions()
        source.offer(ends[0])
        val busy = run { runCurrent(); admissions() }
        source.offer(ends[1])
        runCurrent()
        val after = admissions()
        try {
            assertAll(
                { assertTrue(busy > idle, "rig: an admission under way is seen") },
                { assertEquals(idle, after) },
                { assertEquals(emptySet(), server.connectedPeers.value) },
                { assertTrue(ends.all { it.collectionEnded.isCompleted }, "both ends are over") },
            )
        } finally {
            server.close()
        }
    }

    private fun Job.descendants(): Sequence<Job> = children.flatMap { sequenceOf(it) + it.descendants() }

    /**
     * Cancels admission at each of its dispatches on the loom's own scope in turn, from the client's
     * Hello until the record is registered. One of them resumes the admitting caller after the
     * handshake has produced a link but before any seam owns it. A cancellation there must still
     * close the connection and stop its wrapper pump. Before registration the loom owns the conn, so
     * every cancellation must close it; after registration the provider-owned lifecycle applies.
     */
    @Test
    fun cancellationAtEveryAdmissionDispatchClosesOrRegistersTheConnection() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val delegate = StandardTestDispatcher(testScheduler)
        var unregisteredFires = 0
        var reachedRegistration = false
        var target = 1
        while (!reachedRegistration && target <= MAX_ADMISSION_DISPATCHES) {
            var armed = false
            var seen = 0
            var fired = false
            var registeredAtFire = false
            lateinit var loom: MuxServerLoom
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (armed && !fired && ++seen == target) {
                        fired = true
                        registeredAtFire = loom.connectedPeers.value.isNotEmpty()
                        loom.close()
                    }
                    delegate.dispatch(context, block)
                }
            }
            val (raw, remote) = connectionPair()
            val conn = CloseCountingConnection(raw)
            loom = MuxServerLoom(
                InMemoryConnectionSource().also { it.offer(conn) },
                CoroutineScope(backgroundScope.coroutineContext + dispatcher), PeerId("server"),
                RoomAuthorizer.AllowAll, delegate, Random(7),
            )
            runCurrent()
            armed = true
            remote.greetMesh(PeerId("client"), meshNonce(1))
            runCurrent()
            try {
                assertTrue(fired, "rig: admission made at least $target dispatches")
                if (registeredAtFire) {
                    reachedRegistration = true
                } else {
                    unregisteredFires++
                    assertAll(
                        { assertTrue(loom.connectedPeers.value.isEmpty(), "dispatch $target: never registered") },
                        { assertEquals(1, conn.closeCalls, "dispatch $target: an unregistered connection must be closed") },
                        { assertTrue(conn.collectionEnded.isCompleted, "dispatch $target: its wrapper pump must stop") },
                    )
                }
            } finally {
                loom.close()
                remote.close()
                runCurrent()
            }
            target++
        }
        assertAll(
            { assertTrue(reachedRegistration, "rig: the sweep reached a dispatch after registration") },
            { assertTrue(unregisteredFires >= 1, "rig: the sweep cancelled admission before registration") },
        )
    }

    /**
     * The accept pump hands a conn to admission even when its job is already cancelled. Admission
     * then fails while building its empty mesh, before `addLink` has taken the conn, so it must
     * close the conn itself.
     */
    @Test
    fun admissionEnteredAlreadyCancelledClosesTheConnection() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (raw, remote) = connectionPair()
        val conn = CloseCountingConnection(raw)
        lateinit var loom: MuxServerLoom
        var accepts = 0
        val source = object : ConnectionSource {
            override suspend fun accept(): Connection {
                if (accepts++ > 0) awaitCancellation()
                // Cancel the pump while this accept returns, so admission starts on a cancelled job.
                loom.close()
                return conn
            }
        }
        loom = MuxServerLoom(
            source, backgroundScope, PeerId("server"),
            RoomAuthorizer.AllowAll, StandardTestDispatcher(testScheduler), Random(7),
        )
        runCurrent()
        try {
            assertAll(
                { assertEquals(1, accepts, "rig: the pump accepted exactly one conn") },
                { assertTrue(loom.backgroundJobsForTest.all { it.isCompleted }, "rig: the pump was cancelled") },
                { assertTrue(loom.connectedPeers.value.isEmpty(), "the conn was never registered") },
                { assertEquals(1, conn.closeCalls, "a conn handed to a cancelled admission must be closed") },
            )
        } finally {
            loom.close()
            remote.close()
        }
    }

    @Test
    fun bufferedApplicationWorkCannotExtendTheAdmissionTimeout() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (raw, remote) = connectionPair()
        val conn = CloseCountingConnection(raw)
        var authorizations = 0
        var admissionActiveDuringAuthorization = false
        lateinit var server: MuxServerLoom
        server = MuxServerLoom(
            InMemoryConnectionSource().also { it.offer(conn) }, backgroundScope, PeerId("server"),
            RoomAuthorizer { _, _ ->
                authorizations++
                admissionActiveDuringAuthorization = server.backgroundJobsForTest.first().children.any { it.isActive }
                // Model a timeout firing on another thread during synchronous application work.
                // Advancing the scheduler executes the actual accept-pump timer without suspending
                // this authorizer, blocking a real thread, or relying on CPU starvation.
                testScheduler.advanceTimeBy(2.seconds)
                true
            },
            // Make mesh delivery eager so the first application frame is already in rawSeam's
            // spool when Mux starts its reader. Admission itself uses the standard test dispatcher.
            UnconfinedTestDispatcher(testScheduler), Random(7), handshakeTimeout = 10.seconds,
        )
        val room = server.host(Pattern("room"))
        val received = mutableListOf<Swatch>()
        backgroundScope.launch { room.incoming.collect { received += it } }
        runCurrent()
        assertTrue(server.connectedPeers.value.isEmpty(), "rig: admission is waiting for the handshake")
        advanceTimeBy(9.seconds)
        remote.greetMesh(PeerId("client"), meshNonce(1))
        remote.send(meshData(NamedFrame.encode("room".encodeToByteArray(), byteArrayOf(7))))
        runCurrent()
        runCurrent() // Drain continuations queued at the virtual time advanced inside authorization.
        try {
            assertAll(
                { assertEquals(1, authorizations, "rig: the buffered frame reached the synchronous authorizer") },
                { assertEquals(11_000L, testScheduler.currentTime, "rig: application work crossed the admission deadline") },
                { assertFalse(admissionActiveDuringAuthorization, "admission must finish before buffered application work") },
                { assertEquals(0, conn.closeCalls, "the handshake timer must not close an already-registered connection") },
                { assertEquals(setOf(PeerId("client")), server.connectedPeers.value, "the adopted connection stays registered") },
                { assertEquals(listOf(7), received.map { it.toByteArray().single().toInt() }, "the first frame is delivered") },
            )
            remote.send(meshData(NamedFrame.encode("room".encodeToByteArray(), byteArrayOf(8))))
            runCurrent()
            assertEquals(listOf(7, 8), received.map { it.toByteArray().single().toInt() }, "the adopted reader remains live")
        } finally {
            server.close()
            remote.close()
            room.close()
            runCurrent()
        }
    }

    private companion object {
        /** Ceiling on the sweep; admission takes a handful of dispatches, so reaching it is a rig fault. */
        const val MAX_ADMISSION_DISPATCHES = 20
    }
}
