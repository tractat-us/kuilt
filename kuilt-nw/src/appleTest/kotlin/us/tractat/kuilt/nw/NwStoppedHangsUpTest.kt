@file:OptIn(ExperimentalForeignApi::class)

package us.tractat.kuilt.nw

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Network.framework sockets on loopback, which no virtual clock can drive
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.bind
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [RealNwApi] keeps no connection once it neither listens nor browses, which is how a closing seam leaves it
 * (#4367).
 *
 * The seam hangs up every link it knows of, and cannot name the rest: a dial still in progress, or a link that
 * opened as the seam stopped listening for it. Left alone, either would stay open for as long as the far end did.
 *
 * Real sockets on `127.0.0.1`. The dials that must not finish go to [silentPort], which takes a TCP connection
 * and never answers the TLS handshake, so no timing decides whether they are still in progress.
 */
class NwStoppedHangsUpTest {

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"

        /** What [RealNwApi] calls the one peer that loopback browsing finds. */
        val HOST = NwEndpoint(id = "loopback-peer", serviceName = "loopback-peer")

        /** Passed only by a wait that is failing. */
        val CEILING = 20.seconds
        val POLL = 10.milliseconds
    }

    private val apis = mutableListOf<RealNwApi>()
    private val sockets = mutableListOf<Int>()

    @AfterTest
    fun tearDown() = runBlocking {
        apis.forEach {
            it.stopListening()
            it.stopBrowsing()
            it.cancelPathMonitor()
        }
        sockets.forEach { platform.posix.close(it) }
    }

    private fun api(dial: Boolean, rendezvous: NwLoopbackRendezvous): RealNwApi =
        RealNwApi(NwPsk.derive("room", SERVICE_TYPE), NwLoopbackConfig(dial, rendezvous)).also { apis += it }

    /** A port whose TCP handshake the kernel completes, with nobody behind it. */
    private fun silentPort(): Int = memScoped {
        val listener = socket(AF_INET, SOCK_STREAM, 0).also { sockets += it }
        val address = alloc<sockaddr_in>()
        address.sin_len = sizeOf<sockaddr_in>().toUByte()
        address.sin_family = AF_INET.toUByte()
        address.sin_port = 0u
        address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, in network order on a little-endian machine
        check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().toUInt()) == 0) { "bind failed" }
        check(listen(listener, 16) == 0) { "listen failed" }
        val length = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().toUInt() }
        check(getsockname(listener, address.ptr.reinterpret(), length.ptr) == 0) { "getsockname failed" }
        val port = address.sin_port.toInt()
        ((port and 0xFF) shl 8) or (port shr 8)
    }

    /** A port that nobody listens on: one that was free a moment ago. */
    private fun closedPort(): Int = silentPort().also { platform.posix.close(sockets.removeAt(sockets.lastIndex)) }

    private fun dialsNobodyAnswers() = NwLoopbackRendezvous().apply { hostPort.complete(silentPort()) }

    /** Whether [condition] came true before [CEILING]. */
    private suspend fun eventually(condition: () -> Boolean): Boolean =
        withTimeoutOrNull(CEILING) { while (!condition()) delay(POLL) } != null

    private fun RealNwApi.openConnections(): Int = connectionStates.value.values.count { it is NwConnState.Viable }

    @Test
    fun aDialStillInProgressIsGivenUpWhenTheSeamCloses() = runBlocking(Dispatchers.Default) {
        val api = api(dial = true, dialsNobodyAnswers())
        val loom = NwLoom(api, SERVICE_TYPE, random = Random(1))
        // Backing out of a weave closes its seam, which is the only close a seam that never met anyone gets.
        val weave = launch { loom.join(InMemoryTag(sessionName = "host", peerKey = "joiner")) }
        val dialled = eventually { api.liveConnectionCount() > 0 }

        weave.cancelAndJoin()
        val drained = eventually { api.liveConnectionCount() == 0 }

        assertAll(
            { assertTrue(dialled, "rig: a dial was in progress") },
            { assertEquals(0, api.openConnections(), "rig: and nothing had opened for the seam to know of") },
            { assertTrue(drained, "still dialling after the close: ${api.liveConnectionCount()}") },
        )
    }

    @Test
    fun aLinkNoSeamHasClaimedIsHungUpAtBothEndsOnceBothRolesStop() = runBlocking(Dispatchers.Default) {
        val rendezvous = NwLoopbackRendezvous()
        val host = api(dial = false, rendezvous)
        val dialler = api(dial = true, rendezvous)
        val arrived = CompletableDeferred<String>()
        val reading = launch(start = CoroutineStart.UNDISPATCHED) {
            host.bytesReceived.collect { arrived.complete(it.bytes.decodeToString()) }
        }
        host.startListening("host", SERVICE_TYPE)
        dialler.startListening("dialler", SERVICE_TYPE)
        dialler.startBrowsing(SERVICE_TYPE)
        dialler.connect(HOST)
        val opened = eventually { host.openConnections() == 1 && dialler.openConnections() == 1 }

        dialler.stopListening()
        dialler.connectionStates.value.keys.forEach { dialler.send(it, "still here".encodeToByteArray()) }
        val afterOneStop = withTimeoutOrNull(CEILING) { arrived.await() }
        dialler.stopBrowsing()
        val hungUp = eventually { dialler.liveConnectionCount() == 0 }
        val farEndToldSo = eventually { host.liveConnectionCount() == 0 }
        reading.cancelAndJoin()

        assertAll(
            { assertTrue(opened, "rig: the link was open at both ends") },
            { assertEquals("still here", afterOneStop, "stopping one role must leave the link alone") },
            { assertTrue(hungUp, "stopping both must hang up") },
            { assertTrue(farEndToldSo, "and the far end must see it") },
        )
    }

    @Test
    fun nothingIsDialledBetweenOneSessionAndTheNext() = runBlocking(Dispatchers.Default) {
        val api = api(dial = true, dialsNobodyAnswers())
        api.startBrowsing(SERVICE_TYPE)
        api.stopListening()
        api.stopBrowsing()

        // A redial that was already on its way when the seam closed.
        assertFailsWith<NwConnectFailedException> { api.connect(HOST) }
        val betweenSessions = api.liveConnectionCount()
        api.startBrowsing(SERVICE_TYPE)
        val dial = launch(start = CoroutineStart.UNDISPATCHED) { api.connect(HOST) }
        val inTheNext = api.liveConnectionCount()
        dial.cancelAndJoin()

        assertAll(
            { assertEquals(0, betweenSessions, "nobody is there to take this link") },
            { assertEquals(1, inTheNext, "the next session dials as usual") },
        )
    }

    @Test
    fun aDialThatItsCallerGivesUpIsHungUp() = runBlocking(Dispatchers.Default) {
        val api = api(dial = true, dialsNobodyAnswers())
        api.startBrowsing(SERVICE_TYPE)

        val opened = withTimeoutOrNull(100.milliseconds) { api.connect(HOST) }
        val hungUp = eventually { api.liveConnectionCount() == 0 }

        assertAll(
            { assertEquals(null, opened, "rig: nobody answers, so the dial does not end by itself") },
            { assertTrue(hungUp, "still dialling: ${api.liveConnectionCount()}") },
        )
    }

    @Test
    fun aDialEndsWithTheConnectionOpenOrAFailure() = runBlocking(Dispatchers.Default) {
        val rendezvous = NwLoopbackRendezvous()
        val host = api(dial = false, rendezvous)
        val dialler = api(dial = true, rendezvous)
        host.startListening("host", SERVICE_TYPE)
        dialler.startBrowsing(SERVICE_TYPE)
        val nobodyThere = api(dial = true, NwLoopbackRendezvous().apply { hostPort.complete(closedPort()) })
        nobodyThere.startBrowsing(SERVICE_TYPE)

        dialler.connect(HOST)
        val openOnReturn = dialler.openConnections()
        // Apple's stack may retry a refused port for ever, so what counts is that it does not return as if it had opened.
        val refused = withTimeoutOrNull(1.seconds) { runCatchingCancellable { nobodyThere.connect(HOST) } }
        val unknown = runCatchingCancellable { dialler.connect(NwEndpoint(id = "never seen", serviceName = "never seen")) }

        assertAll(
            { assertEquals(1, openOnReturn, "the dial returns once its connection is open") },
            { assertTrue(refused == null || refused.exceptionOrNull() is NwConnectFailedException, "a closed port: $refused") },
            { assertTrue(unknown.exceptionOrNull() is NwConnectFailedException, "an endpoint nobody sighted: $unknown") },
        )
    }
}
