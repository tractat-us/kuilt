package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: one test opens, uses and closes connections from several threads at once
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.nw.NwConnState
import us.tractat.kuilt.nw.NwConnectionId
import us.tractat.kuilt.nw.NwEndpoint
import us.tractat.kuilt.nw.NwListenerState
import us.tractat.kuilt.nw.NwSendFailedException
import us.tractat.kuilt.test.assertAll
import java.io.ByteArrayOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [SocketNwApi] on its own, over real loopback sockets, for what `NwLoom` relies on and cannot itself show.
 * [onLoopback] fails any test here that leaves a coroutine, a socket or a thread behind.
 */
class SocketNwApiTest {
    private val key = keyFor(ROOM_KEY)

    private fun Loopback.binding(
        discovery: PeerDiscovery,
        scope: CoroutineScope = this.scope,
        listenAddress: InetAddress = InetAddress.getLoopbackAddress(),
        withdrawalTimeout: Duration = 5.seconds,
    ) = SocketNwApi(sockets(key), discovery, listenAddress, scope, dialHeadStart = 100.milliseconds, withdrawalTimeout = withdrawalTimeout)

    /** A binding with somebody reading it, as a seam would. [reading] held back is a reader that has stalled. */
    private inner class Peer(val api: SocketNwApi, scope: CoroutineScope) {
        val opened = Channel<NwConnectionId>(Channel.UNLIMITED)
        val closed = Channel<String?>(Channel.UNLIMITED)
        val found = Channel<NwEndpoint>(Channel.UNLIMITED)
        val lost = Channel<NwEndpoint>(Channel.UNLIMITED)
        val bytes = Channel<ByteArray>(Channel.UNLIMITED)
        var reading = CompletableDeferred(Unit)

        val session: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) { api.connectionOpened.collect { opened.send(it.connectionId) } }
            launch(start = CoroutineStart.UNDISPATCHED) { api.connectionClosed.collect { closed.send(it.reason) } }
            launch(start = CoroutineStart.UNDISPATCHED) { api.endpointFound.collect { found.send(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { api.endpointLost.collect { lost.send(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) {
                api.bytesReceived.collect {
                    reading.await()
                    bytes.send(it.bytes)
                }
            }
        }

        suspend fun receiveExactly(count: Int): ByteArray {
            val got = ByteArrayOutputStream()
            while (got.size() < count) got.write(bytes.receive())
            return got.toByteArray()
        }

        suspend fun close() {
            api.close()
            session.cancelAndJoin()
        }
    }

    private fun Loopback.peer(discovery: PeerDiscovery): Peer = Peer(binding(discovery), scope)

    /** Two connected peers, the guest having dialled the host. */
    private suspend fun Loopback.withAPair(
        network: InMemoryNetwork = InMemoryNetwork(),
        body: suspend (host: Peer, atHost: NwConnectionId, guest: Peer, atGuest: NwConnectionId) -> Unit,
    ) {
        val host = peer(network)
        val guest = peer(network)
        host.api.startListening("host", SERVICE_TYPE)
        guest.api.startBrowsing(SERVICE_TYPE)
        guest.api.connect(guest.found.receive())
        body(host, host.opened.receive(), guest, guest.opened.receive())
        host.close()
        guest.close()
    }

    private fun SocketNwApi.stateOf(id: NwConnectionId): NwConnState? = connectionStates.value[id]

    private suspend fun SocketNwApi.awaitClosed(id: NwConnectionId): NwConnState.Closed =
        assertIs<NwConnState.Closed>(connectionStates.first { it[id] is NwConnState.Closed }[id])

    /**
     * Waits until every connection there has been is closed, and returns how many that is. Waits even after a
     * join: a job's completion handlers, which record the close, may still be running once `join` has returned.
     */
    private suspend fun SocketNwApi.awaitAllClosed(round: Int): Int {
        val states = withTimeoutOrNull(5.seconds) { connectionStates.first { all -> all.values.all { it is NwConnState.Closed } } }
        return states?.size ?: fail("round $round left ${connectionStates.value.values}")
    }

    // ── connections ──────────────────────────────────────────────────────────

    @Test
    fun aConnectionWhoseAddressThisMachineLostHasLostItsPathUntilItIsBack() = onLoopback {
        val network = InMemoryNetwork()
        val onTheNetwork = AtomicBoolean(true)
        val host = peer(network)
        val guest = Peer(
            SocketNwApi(sockets(key), network, InetAddress.getLoopbackAddress(), scope, addressCheck = 20.milliseconds, isOurs = { onTheNetwork.get() }),
            scope,
        )
        host.api.startListening("host", SERVICE_TYPE)
        guest.api.startBrowsing(SERVICE_TYPE)
        guest.api.connect(guest.found.receive())
        val link = guest.opened.receive()
        withTimeout(10.seconds) {
            onTheNetwork.set(false)
            guest.api.connectionStates.first { it[link] == NwConnState.PathLost }
            onTheNetwork.set(true)
            guest.api.connectionStates.first { it[link] == NwConnState.Viable }
            // Closed for good, whatever becomes of the address.
            guest.api.disconnect(link)
            guest.api.awaitClosed(link)
            onTheNetwork.set(false)
            delay(100.milliseconds)
        }
        assertIs<NwConnState.Closed>(guest.api.stateOf(link))
        host.close()
        guest.close()
    }

    @Test
    fun thisMachineKnowsItsOwnAddresses() {
        assertTrue(isOnThisMachine(InetAddress.getLoopbackAddress()))
        assertFalse(isOnThisMachine(InetAddress.getByName("192.0.2.1"))) // set aside for examples, so nobody has it
    }

    /** A socket and the list of interfaces may name different interfaces for one IPv6 address. */
    @Test
    fun anAddressIsOursWhateverInterfaceItNames() {
        val loopback = InetAddress.getByName("::1").address
        assertTrue(isOnThisMachine(Inet6Address.getByAddress(null, loopback, 4321)))
    }

    @Test
    fun bytesCrossBothWaysAndAHangUpEndsBothSidesWithNoReason() = onLoopback {
        withAPair { host, atHost, guest, atGuest ->
            guest.api.send(atGuest, "ping".encodeToByteArray())
            assertEquals("ping", host.receiveExactly(4).decodeToString())
            host.api.send(atHost, "pong".encodeToByteArray())
            assertEquals("pong", guest.receiveExactly(4).decodeToString())
            assertAll(
                { assertEquals(NwConnState.Viable, host.api.stateOf(atHost)) },
                { assertEquals(NwConnState.Viable, guest.api.stateOf(atGuest)) },
            )

            guest.api.disconnect(atGuest)
            assertNull(host.api.awaitClosed(atHost).reason)
            assertNull(guest.api.awaitClosed(atGuest).reason)
            assertNull(host.closed.receive())
            assertFailsWith<NwSendFailedException> { host.api.send(atHost, byteArrayOf(1)) }
            assertFailsWith<NwSendFailedException> { guest.api.send(atGuest, byteArrayOf(1)) }
        }
    }

    @Test
    fun sendingRightAfterHangingUpIsRefusedAndSoIsAnUnknownConnection() = onLoopback {
        withAPair { _, _, guest, atGuest ->
            assertFailsWith<NwSendFailedException> { guest.api.send(NwConnectionId("nobody"), byteArrayOf(1)) }
            guest.api.disconnect(atGuest)
            assertFailsWith<NwSendFailedException> { guest.api.send(atGuest, byteArrayOf(1)) }
            guest.api.disconnect(atGuest) // again, and it stays closed
            guest.api.disconnect(NwConnectionId("nobody"))
            guest.api.awaitClosed(atGuest)
        }
    }

    /** A peer whose process died says no goodbye, and that must not read as one. */
    @Test
    fun aPeerCutOffClosesWithAReason() = onLoopback {
        val network = InMemoryNetwork()
        val host = peer(network)
        host.api.startListening("host", SERVICE_TYPE)
        val address = network.awaitListed("host").addresses.single()
        val link = sockets(key).dial(address)
        val connection = host.opened.receive()
        link.drop()
        assertEquals("the connection was cut without a TLS goodbye", host.api.awaitClosed(connection).reason)
        host.close()
    }

    @Test
    fun aSlowReaderHoldsTheSenderBackAndLosesNothing() = onLoopback {
        withAPair { host, _, guest, atGuest ->
            host.reading = CompletableDeferred()
            val pieces = List(256) { Random(it).nextBytes(128 * 1024) } // 32 MB, far past what sockets buffer
            var sent = 0
            val sending = scope.launch { pieces.forEach { guest.api.send(atGuest, it); sent += 1 } }

            var before = -1
            while (sent != before) { before = sent; delay(300.milliseconds) }
            assertTrue(sent in 1 until pieces.size, "the sender should be waiting part way, and has sent $sent pieces")

            host.reading.complete(Unit)
            val whole = pieces.fold(ByteArrayOutputStream()) { all, piece -> all.apply { write(piece) } }.toByteArray()
            assertTrue(host.receiveExactly(whole.size).contentEquals(whole), "bytes were lost, or arrived out of order")
            sending.join()
        }
    }

    /** `NwLoom` takes the close as the end of the connection, so bytes reported after it would be lost. */
    @Test
    fun theLastBytesAreTakenBeforeTheCloseIsReported() = onLoopback {
        withAPair { host, atHost, guest, atGuest ->
            host.reading = CompletableDeferred()
            guest.api.send(atGuest, "last words".encodeToByteArray())
            guest.api.disconnect(atGuest)
            guest.api.awaitClosed(atGuest)
            delay(200.milliseconds) // long enough for the goodbye to arrive too
            assertEquals(NwConnState.Viable, host.api.stateOf(atHost), "its last bytes are still being read")

            host.reading.complete(Unit)
            assertNull(host.api.awaitClosed(atHost).reason)
            assertEquals("last words", host.receiveExactly(10).decodeToString())
        }
    }

    /** It may send for as long as it reads, and a reset in answer would cost it our last bytes (#4784). */
    @Test
    fun aPeerThatStillSendsAfterAHangUpGetsTheLastBytes() = onLoopback {
        withAPair { host, atHost, guest, atGuest ->
            host.reading = CompletableDeferred()
            val last = Random(6).nextBytes(200_000)
            guest.api.send(atGuest, last)
            guest.api.disconnect(atGuest)
            guest.api.awaitClosed(atGuest)
            repeat(5) {
                host.api.send(atHost, ByteArray(1_000))
                delay(20.milliseconds) // for a reset to arrive, if there is one
            }

            host.reading.complete(Unit)
            assertTrue(host.receiveExactly(last.size).contentEquals(last), "bytes were lost, or arrived out of order")
            assertNull(host.api.awaitClosed(atHost).reason)
        }
    }

    /** Cancelling a socket write breaks the connection. A caller giving up must not do that to everyone else. */
    @Test
    fun aCancelledSendStillGoesOutWhole() = onLoopback {
        withAPair { host, _, guest, atGuest ->
            host.reading = CompletableDeferred()
            val big = Random(5).nextBytes(16 * 1024 * 1024)
            val sending = scope.launch { guest.api.send(atGuest, big) }
            assertNull(withTimeoutOrNull(300.milliseconds) { sending.join() }, "the send finished, so there was nothing to cancel")
            sending.cancelAndJoin()

            host.reading.complete(Unit)
            guest.api.send(atGuest, "after".encodeToByteArray())
            val got = host.receiveExactly(big.size + 5)
            assertTrue(got.contentEquals(big + "after".encodeToByteArray()), "bytes were lost, or arrived out of order")
        }
    }

    @Test
    fun hangingUpOnAPeerThatHasStoppedReadingDoesNotWait() = onLoopback {
        withAPair { host, _, guest, atGuest ->
            host.reading = CompletableDeferred()
            val sending = scope.launch {
                assertFailsWith<NwSendFailedException> { guest.api.send(atGuest, ByteArray(16 * 1024 * 1024)) }
            }
            delay(300.milliseconds)
            assertTrue(sending.isActive)
            guest.api.disconnect(atGuest)
            guest.api.awaitClosed(atGuest)
            sending.join()
        }
    }

    // ── one collection of bytes is one session ───────────────────────────────

    @Test
    fun whenTheReaderGoesItsConnectionsCloseAndANewOneCanStart() = onLoopback {
        val network = InMemoryNetwork()
        val host = binding(network)
        val first = Peer(host, scope)
        host.startListening("host", SERVICE_TYPE)
        val address = network.awaitListed("host").addresses.single()
        val before = sockets(key).dial(address)
        val old = first.opened.receive()

        first.session.cancelAndJoin()
        assertNull(before.receive(), "the peer must hear that nobody is reading any more")
        assertNull(host.awaitClosed(old).reason)
        assertNull(sockets(key).dial(address).receive(), "nor is anybody let in between sessions")

        val second = Peer(host, scope)
        val after = sockets(key).dial(address)
        after.send("hello".encodeToByteArray())
        assertEquals("hello", second.receiveExactly(5).decodeToString())
        after.close()
        listOf(before, after).forEach { it.close() }
        second.close()
    }

    /**
     * A seam that closes hangs up what it knows of, stops reading, and stops both roles. A connection whose opening it had not read yet is this
     * binding's to hang up (#4367). Here nobody was told of the one, and the other comes after the end.
     */
    @Test
    fun aConnectionTheSeamNeverHeardOfIsHungUpWithItsSession() = onLoopback {
        val network = InMemoryNetwork()
        val host = binding(network)
        val reading = scope.launch(start = CoroutineStart.UNDISPATCHED) { host.bytesReceived.collect {} }
        host.startListening("host", SERVICE_TYPE)
        host.startBrowsing(SERVICE_TYPE)
        val address = network.awaitListed("host").addresses.single()
        val unheard = sockets(key).dial(address)
        val open = host.connectionStates.first { it.isNotEmpty() }

        reading.cancel()
        host.stopListening()
        host.stopBrowsing()

        val farEndHears = withTimeoutOrNull(5.seconds) { unheard.receive() == null }
        assertAll(
            { assertEquals(listOf<NwConnState>(NwConnState.Viable), open.values.toList(), "rig: it was open") },
            { assertEquals(true, farEndHears, "the far end must hear that it is over") },
        )
        assertEquals(1, host.awaitAllClosed(round = 0))
        unheard.close()
        host.close()
    }

    @Test
    fun aSecondReaderIsRefused() = onLoopback {
        val peer = peer(InMemoryNetwork())
        assertFailsWith<IllegalStateException> { peer.api.bytesReceived.collect {} }
        peer.close()
    }

    // ── being found ──────────────────────────────────────────────────────────

    @Test
    fun aListenerReportsTheNameItWasGivenAndStoppingFreesThePort() = onLoopback {
        val network = InMemoryNetwork()
        network.list(SERVICE_TYPE, FoundPeer("host", peerId = null, addresses = emptyList()))
        val peer = peer(network)
        assertEquals(NwListenerState.Unknown, peer.api.listenerState.value)

        peer.api.startListening("host", SERVICE_TYPE)
        peer.api.listenerState.first { it == NwListenerState.Ready }
        assertEquals("host (2)", peer.api.advertisedName.value)
        val address = network.awaitListed("host (2)").addresses.single()
        val link = sockets(key).dial(address)
        peer.opened.receive()

        peer.api.stopListening()
        assertAll(
            { assertEquals(NwListenerState.Unknown, peer.api.listenerState.value) },
            { assertNull(peer.api.advertisedName.value) },
        )
        assertFailsWith<PskSocketException> { sockets(key).dial(address) }
        link.send("still here".encodeToByteArray())
        assertEquals("still here", peer.receiveExactly(10).decodeToString())
        link.close()
        peer.close()
    }

    /** Everything it says to the network, in full, so that nothing made from the room key can be among it. */
    @Test
    fun anAdvertisementSaysOnlyTheNameThePortAndThePeerId() = onLoopback {
        val network = InMemoryNetwork()
        val peer = peer(network)
        peer.api.startListening("peer-7", SERVICE_TYPE)
        val port = network.awaitListed("peer-7").addresses.single().port
        assertEquals(listOf(Advertisement(SERVICE_TYPE, name = "peer-7", port = port, peerId = "peer-7")), network.published)
        peer.close()
    }

    @Test
    fun anAdvertisementThatFailsIsReportedAndFreesThePort() = onLoopback {
        val network = InMemoryNetwork()
        var works = false
        var port = 0
        val fussy = object : PeerDiscovery by network {
            override fun advertise(advertisement: Advertisement): Flow<String> {
                port = advertisement.port
                return if (works) network.advertise(advertisement) else flow { error("no multicast here") }
            }
        }
        val peer = peer(fussy)
        peer.api.startListening("host", SERVICE_TYPE)
        assertEquals(NwListenerState.Failed(domain = 0, code = 0), peer.api.listenerState.first { it is NwListenerState.Failed })
        val abandoned = InetSocketAddress(InetAddress.getLoopbackAddress(), port)
        assertFailsWith<PskSocketException> { sockets(key).dial(abandoned) }

        works = true
        peer.api.startListening("host", SERVICE_TYPE)
        peer.api.listenerState.first { it == NwListenerState.Ready }
        peer.close()
    }

    @Test
    fun anAddressThisMachineDoesNotHaveIsAFailedListenerAndNotAThrow() = onLoopback {
        val elsewhere = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val api = binding(InMemoryNetwork(), listenAddress = elsewhere)
        api.startListening("host", SERVICE_TYPE)
        assertIs<NwListenerState.Failed>(api.listenerState.value)
        api.close()
    }

    /** The old advertisement goes slowly, and a new one that did not wait for it would be renamed. */
    @Test
    fun listeningAgainKeepsTheNameHoweverSlowlyTheOldOneIsWithdrawn() = onLoopback {
        val network = InMemoryNetwork(withdrawal = 200.milliseconds)
        val peer = peer(network)
        suspend fun nameNow(): String? {
            peer.api.listenerState.first { it == NwListenerState.Ready }
            return peer.api.advertisedName.value
        }
        peer.api.startListening("host", SERVICE_TYPE)
        val first = nameNow()
        peer.api.startListening("host", SERVICE_TYPE)
        val whileListening = nameNow()
        peer.api.stopListening()
        peer.api.startListening("host", SERVICE_TYPE)
        val afterStopping = nameNow()
        // Twice at once: the middle one ends before it has advertised, and the last still has the first to wait for.
        peer.api.startListening("host", SERVICE_TYPE)
        peer.api.startListening("host", SERVICE_TYPE)
        val afterTwo = nameNow()
        assertEquals(List(4) { "host" }, listOf(first, whileListening, afterStopping, afterTwo))
        peer.close()
    }

    /** The other test's twin: a name that is never let go must not keep a peer from being found at all. */
    @Test
    fun aNameThatIsNeverWithdrawnIsNotWaitedForForever() = onLoopback {
        val peer = Peer(binding(InMemoryNetwork(withdrawal = 3.seconds), withdrawalTimeout = 100.milliseconds), scope)
        peer.api.startListening("host", SERVICE_TYPE)
        peer.api.listenerState.first { it == NwListenerState.Ready }
        peer.api.startListening("host", SERVICE_TYPE)
        withTimeout(2.seconds) { peer.api.listenerState.first { it == NwListenerState.Ready } }
        assertEquals("host (2)", peer.api.advertisedName.value)
        peer.close()
    }

    /** The port dies while names are still coming in, and none of them may bring the listener back to life. */
    @Test
    fun aNameArrivingAsThePortDiesDoesNotHideTheFailure() = onLoopback {
        val chatty = object : PeerDiscovery by InMemoryNetwork() {
            override fun advertise(advertisement: Advertisement): Flow<String> = flow { while (true) emit(advertisement.name) }
        }
        withContext(Dispatchers.Default) {
            repeat(200) {
                val doomed = AsynchronousChannelGroup.withFixedThreadPool(1, daemons)
                val owner = CoroutineScope(Dispatchers.Default + Job(currentCoroutineContext()[Job]))
                val api = SocketNwApi(PskSockets(key, doomed, SecureRandom(), owner), chatty, InetAddress.getLoopbackAddress(), owner)
                api.startListening("host", SERVICE_TYPE)
                api.listenerState.first { it == NwListenerState.Ready }
                doomed.shutdownNow()
                withTimeoutOrNull(500.milliseconds) { api.listenerState.first { it is NwListenerState.Failed } }
                delay(1.milliseconds)
                val after = api.listenerState.value to api.advertisedName.value
                api.close()
                owner.coroutineContext.job.cancelAndJoin()
                assertEquals(NwListenerState.Failed(domain = 0, code = 0) to null, after)
            }
        }
    }

    // ── finding ──────────────────────────────────────────────────────────────

    /** Bonjour gives the name first, then the address and the TXT record, in either order. */
    @Test
    fun aPeerIsReportedOnceItCanBeDialledAndAgainWhenItsIdArrives() = onLoopback {
        val network = InMemoryNetwork()
        val peer = peer(network)
        val address = listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), 9))
        val byName = NwEndpoint("Kim's laptop", "Kim's laptop", identityResolved = false)
        val byId = NwEndpoint("kim", "Kim's laptop", identityResolved = true)

        peer.api.startBrowsing(SERVICE_TYPE)
        network.list(SERVICE_TYPE, FoundPeer("Kim's laptop", peerId = null, addresses = emptyList()))
        delay(50.milliseconds)
        assertNull(peer.found.tryReceive().getOrNull(), "it cannot be dialled yet")

        network.list(SERVICE_TYPE, FoundPeer("Kim's laptop", peerId = null, addresses = address))
        val first = peer.found.receive()
        network.list(SERVICE_TYPE, FoundPeer("Kim's laptop", peerId = "kim", addresses = address))
        val second = peer.found.receive()
        assertEquals(byName, peer.lost.receive())
        network.unlist("Kim's laptop")
        assertEquals(byId, peer.lost.receive())
        assertAll(
            { assertEquals(listOf(byName, byId), listOf(first, second)) },
            { assertEquals(listOf(false, true), listOf(first, second).map { it.identityResolved }) }, // which equality leaves out
        )
        assertFailsWith<PskSocketException> { peer.api.connect(byId) }
        peer.close()
    }

    /** The first address found is often a dead one: another network, or a sleeping interface. */
    @Test
    fun everyKnownAddressOfAPeerIsTried() = onLoopback {
        val network = InMemoryNetwork()
        val host = peer(network)
        val guest = peer(network)
        host.api.startListening("host", SERVICE_TYPE)
        val real = network.awaitListed("host").addresses.single()
        val mute = boundServer()
        network.list("_elsewhere._tcp", FoundPeer("host", "host", listOf(mute.localAddress as InetSocketAddress, real)))
        guest.api.startBrowsing("_elsewhere._tcp")
        guest.api.connect(guest.found.receive())
        host.opened.receive()
        mute.close()
        host.close()
        guest.close()
    }

    /** One link-local address on two interfaces is two places, though Java calls the two equal. */
    @Test
    fun addressesThatDifferOnlyByInterfaceAreBothTried() = onLoopback {
        val network = InMemoryNetwork()
        val peer = peer(network)
        val linkLocal = InetAddress.getByName("fe80::1").address
        // No machine has these interfaces, so both fail at once, and the failure says how many were tried.
        val addresses = listOf(9_998, 9_999, 9_999).map { InetSocketAddress(Inet6Address.getByAddress(null, linkLocal, it), 9) }
        assertEquals(1, addresses.distinct().size, "Java now tells them apart, so this proves nothing")
        network.list(SERVICE_TYPE, FoundPeer("host", "host", addresses))
        peer.api.startBrowsing(SERVICE_TYPE)
        val failure = assertFailsWith<PskSocketException> { peer.api.connect(peer.found.receive()) }
        assertTrue("none of 2 addresses answered" in failure.message.orEmpty(), failure.allMessages())
        peer.close()
    }

    /** [NwApi][us.tractat.kuilt.nw.NwApi] has no way to say that browsing failed, so it has to recover by itself. */
    @Test
    fun aBrowseThatFailsLosesEveryoneAndIsTriedAgain() = onLoopback {
        val network = InMemoryNetwork()
        val breaks = Channel<Unit>()
        val attempts = AtomicInteger()
        val flaky = object : PeerDiscovery by network {
            override fun browse(serviceType: String): Flow<PeerSighting> =
                if (attempts.incrementAndGet() > 1) network.browse(serviceType) else flow {
                    emit(PeerSighting.Found(FoundPeer("host", "host", listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), 9)))))
                    breaks.receive()
                    throw CancellationException("the library gave up") // which must not pass for our own cancellation
                }
        }
        val peer = peer(flaky)
        network.list(SERVICE_TYPE, FoundPeer("other", "other", listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), 9))))
        peer.api.startBrowsing(SERVICE_TYPE)
        assertEquals("host", peer.found.receive().id)
        breaks.send(Unit)
        assertEquals("host", peer.lost.receive().id)
        assertEquals("other", peer.found.receive().id)
        peer.close()
    }

    // ── closing ──────────────────────────────────────────────────────────────

    /** With one of everything under way. [onLoopback] then finds any socket or coroutine that outlived it. */
    @Test
    fun closingEndsEverythingAtWhateverStageItIs() = onLoopback {
        val network = InMemoryNetwork()
        withAPair(network) { host, _, guest, _ ->
            val port = network.awaitListed("host").addresses.single()
            val unfinished = rawConnection(port)
            val mute = boundServer()
            val elsewhere = InMemoryNetwork()
            elsewhere.list(SERVICE_TYPE, FoundPeer("mute", "mute", listOf(mute.localAddress as InetSocketAddress)))
            val dialler = peer(elsewhere)
            dialler.api.startBrowsing(SERVICE_TYPE)
            val endpoint = dialler.found.receive()
            val dialling = scope.launch { assertFailsWith<PskSocketException> { dialler.api.connect(endpoint) } }
            delay(100.milliseconds)
            assertTrue(dialling.isActive)

            listOf(host, guest, dialler).forEach { it.close() }
            dialling.join()
            assertTrue(unfinished.isHungUpOn())
            assertFailsWith<PskSocketException> { sockets(key).dial(port) }
            unfinished.close()
            mute.close()
            assertFailsWith<PskSocketException> { dialler.api.connect(endpoint) }
            assertFailsWith<IllegalStateException> { host.api.startListening("host", SERVICE_TYPE) }
            assertFailsWith<IllegalStateException> { host.api.startBrowsing(SERVICE_TYPE) }
        }
    }

    /** An app that ends its scope without closing the loom must not leave a port open. */
    @Test
    fun cancellingTheScopeEndsEverythingToo() = onLoopback {
        val network = InMemoryNetwork()
        val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext[Job]))
        val host = Peer(binding(network, scope = owner), scope)
        host.api.startListening("host", SERVICE_TYPE)
        host.api.startBrowsing(SERVICE_TYPE)
        val port = network.awaitListed("host").addresses.single()
        val link = sockets(key).dial(port)
        val connection = host.opened.receive()
        host.api.listenerState.first { it == NwListenerState.Ready }

        owner.cancel()
        assertFailsWith<PskSocketException> { link.receive() } // cut off, with no goodbye
        host.api.awaitClosed(connection)
        assertFailsWith<PskSocketException> { sockets(key).dial(port) }
        host.api.listenerState.first { it == NwListenerState.Unknown }

        assertFailsWith<IllegalStateException> { host.api.startListening("host", SERVICE_TYPE) }
        assertFailsWith<IllegalStateException> { host.api.startBrowsing(SERVICE_TYPE) }
        assertEquals(NwListenerState.Unknown, host.api.listenerState.value)
        host.session.cancelAndJoin()
    }

    /** Its last bytes wait for a reader, so nothing is at the socket for the cancellation to close it by. */
    @Test
    fun cancellingTheScopeCutsOffAConnectionThatIsWaitingToBeRead() = onLoopback {
        val network = InMemoryNetwork()
        val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext[Job]))
        val host = Peer(binding(network, scope = owner), scope)
        host.reading = CompletableDeferred()
        host.api.startListening("host", SERVICE_TYPE)
        val link = sockets(key).dial(network.awaitListed("host").addresses.single())
        val connection = host.opened.receive()
        link.send("not taken".encodeToByteArray())
        delay(200.milliseconds)

        owner.cancel()
        val cut = assertFailsWith<PskSocketException> { withTimeoutOrNull(5.seconds) { link.receive() } }
        assertEquals("the connection was cut without a TLS goodbye", cut.message)
        host.api.awaitClosed(connection)
        host.session.cancelAndJoin()
    }

    /** A handshake that finishes just as the scope goes must not be recorded as open, since nothing will close it. */
    @Test
    fun nothingIsLeftOpenWhenTheScopeIsCancelledDuringAHandshake() = onLoopback {
        val opened = AtomicInteger()
        withContext(Dispatchers.Default) {
            repeat(300) { round ->
                val network = InMemoryNetwork()
                val owner = CoroutineScope(Dispatchers.Default + Job(currentCoroutineContext()[Job]))
                val host = Peer(binding(network, scope = owner), scope = this)
                host.api.startListening("host", SERVICE_TYPE)
                val port = network.awaitListed("host").addresses.single()
                val dialling = List(4) {
                    launch {
                        try {
                            sockets(key).dial(port).drop()
                        } catch (_: PskSocketException) {
                            // The scope went first.
                        }
                    }
                }
                LockSupport.parkNanos(Random(round).nextLong(2_500_000))
                owner.coroutineContext.job.cancelAndJoin()
                dialling.joinAll()
                opened.addAndGet(host.api.awaitAllClosed(round))
                host.session.cancelAndJoin()
            }
        }
        assertTrue(opened.get() > 0, "no connection ever opened")
    }

    /** Closing straight after hanging up is what a loom does. The goodbye must still go out. */
    @Test
    fun closingRightAfterSendingStillDeliversAndSaysGoodbye() = onLoopback {
        repeat(20) {
            withAPair { host, atHost, guest, atGuest ->
                guest.api.send(atGuest, "bye".encodeToByteArray())
                guest.api.close()
                assertEquals("bye", host.receiveExactly(3).decodeToString())
                assertNull(host.api.awaitClosed(atHost).reason)
            }
        }
    }

    /** Both sides dialling, accepting and closing at once, on several threads. What opened must end up closed. */
    @Test
    fun nothingIsLeftOpenWhenClosingRacesConnecting() = onLoopback {
        val opened = AtomicInteger()
        val closedMidDial = AtomicInteger()
        withContext(Dispatchers.Default) {
            repeat(100) { round ->
                val network = InMemoryNetwork()
                val random = Random(round)
                val peers = List(2) { Peer(binding(network, scope = this), scope = this) }
                peers.forEachIndexed { index, peer ->
                    peer.api.startListening("peer-$index", SERVICE_TYPE)
                    peer.api.startBrowsing(SERVICE_TYPE)
                }
                peers.map { peer ->
                    val pause = random.nextLong(3_000_000)
                    launch {
                        val endpoint = withTimeoutOrNull(20.milliseconds) { peer.found.receive() } // or the other has closed already
                        val dialling = endpoint?.let {
                            launch {
                                try {
                                    peer.api.connect(it)
                                } catch (failure: PskSocketException) {
                                    // Not when the other side closed first, which fails in another way.
                                    if (failure.message == "this binding closed while dialling") closedMidDial.incrementAndGet()
                                }
                            }
                        }
                        LockSupport.parkNanos(pause) // a dial here takes about a millisecond, and `delay` counts in whole ones
                        peer.api.close()
                        dialling?.join()
                    }
                }.joinAll()
                for (peer in peers) {
                    opened.addAndGet(peer.api.awaitAllClosed(round))
                    peer.session.cancelAndJoin()
                }
            }
        }
        assertAll(
            { assertTrue(opened.get() > 0, "no connection ever opened") },
            { assertTrue(closedMidDial.get() > 0, "closing never landed on a dial") },
        )
    }
}
