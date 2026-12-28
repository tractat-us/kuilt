package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real-network loopback conformance harness — a TCP socket needs a real IO dispatcher
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.PacedRig
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that the TCP fabric ([TcpLoom]) satisfies every invariant in
 * [SeamConformanceSuite] over a **real localhost socket** — a real Ktor TCP
 * server socket bound on an ephemeral port, a real Ktor TCP client socket, real
 * bytes framed by `:kuilt-stream`'s `framed()`.
 *
 * This is a real-IO test, not a virtual-time test (sockets cannot be driven by a
 * test scheduler), mirroring [us.tractat.kuilt.websocket]'s conformance harness.
 *
 * [newLoomPair] returns distinct host/joiner [TcpLoom]s: the host accepts one
 * connection on the pre-bound [serverSocket]; the joiner connects to [joinTag]'s
 * address. The suite drives `host()`/`join()` concurrently, so the host loom's
 * accept-then-greet satisfies the suspend-until-joiner contract naturally.
 *
 * It runs with [Paced] at both ends, and at each end alone. An end without it sends the bytes of TCP wire version 1, as
 * a kuilt before #4572 does.
 */
abstract class TcpConformance internal constructor(
    private val hostSettings: LinkSettings,
    private val joinerSettings: LinkSettings,
) : SeamConformanceSuite() {

    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)


    private companion object {
        /**
         * A TCP session is ONE connection, so one accepted socket is the whole transport under both
         * seams — unlike the per-side handles the radio fakes sever in pairs (#2637). The count still
         * earns its keep: `0` means the pair never reached `accept()` and the rig severed nothing,
         * and anything `> 1` means a stale socket from an earlier pair leaked into the count.
         */
        const val THE_ONE_LINK = 1
    }

    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var serverSocket: AcceptRecordingServerSocket
    private var port: Int = 0

    @BeforeTest
    fun setUp() = runBlocking {
        // Bind 0 and read the port back off the socket we actually hold. Probing a free port with a
        // throwaway `ServerSocket(0).use { it.localPort }` and re-binding the number is a TOCTOU:
        // the probe closes before the real bind, so on a loaded box another process can take the
        // port in that window (`BindException: Address already in use` — #1590, twice observed on
        // this very line in #1750). Binding 0 has no window.
        serverSocket = AcceptRecordingServerSocket(aSocket(selector).tcp().bind("127.0.0.1", 0))
        port = (serverSocket.localAddress as InetSocketAddress).port
    }

    @AfterTest
    fun tearDown() {
        serverSocket.close()
        selector.close()
    }

    override fun newLoomPair(): Pair<Loom, Loom> {
        // Forget any earlier pair's socket so `injectMidSessionDeath`'s count is about THIS pair.
        serverSocket.forgetAccepted()
        return loom(PeerId("tcp-host"), hostSettings, serverSocket) to loom(PeerId("tcp-joiner"), joinerSettings, serverSocket = null)
    }

    private fun loom(selfId: PeerId, settings: LinkSettings, serverSocket: ServerSocket?): Loom {
        val loom = TcpLoom(
            selfId,
            selector,
            seamDispatcher = Dispatchers.Default.limitedParallelism(1),
            ioDispatcher = Dispatchers.IO,
            DeliveryPolicy.Reliable,
            serverSocket,
            settings,
        )
        return if (settings === PLAIN) PlainLoom(loom) else loom
    }

    /** Says what an end does whose features are switched off. */
    private class PlainLoom(private val loom: Loom) : Loom by loom {
        override fun capability(): TransportCapability =
            loom.capability().copy(features = LinkFeatures.none("switched off"))
    }

    override fun pacedRig(): PacedRig = PacedRig(STALL_BOUND, Dispatchers.IO)

    override fun joinTag(): Tag = TcpAddress(host = "127.0.0.1", port = port)

    override fun flushFixture(): FlushFixture = FlushFixture.CannotHold(
        "a real loopback socket leaves no test-side hook between the seam and the kernel. The burst is " +
            "what runs here, over the real close; HandshakingConformanceTest holds a send on the same seam.",
    )

    /**
     * Kill the transport under both seams with no `close()` anywhere: the harness closes the socket
     * its own listening socket accepted, which is the *whole* TCP connection. The host's read loop
     * fails on a dead channel and the joiner's reads FIN — both reach [SeamState.Torn] through the
     * remote-disconnect path rather than a local [Seam.close], which is the half of the
     * `incoming`-completes contract this fabric had never proven (#1442).
     *
     * ## Why this returns a count rather than a bare `true`
     *
     * [SeamConformanceSuite.incomingCompletesOnInjectedMidSessionDeath] reads only *terminal* state,
     * so it would pass just as happily on a pair that was already dead — crediting a tear this rig
     * did not cause. Two guards make the injection prove it is the thing being observed: the `check`
     * asserts both seams were live *before* the close (the `dropBothEnds` pattern in
     * `:kuilt-conformance`), and [AcceptRecordingServerSocket.severAccepted] reports how many
     * sockets it **actually** severed (the `FakeNwRadio.dropAllLinks` pattern). Anything but
     * [THE_ONE_LINK] leaves this honestly `false`, so the harness reads as unproven and
     * [midSessionDeathDeclarationIsHonest] reds — never falsely green.
     */
    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        check(host.state.value !is SeamState.Torn && joiner.state.value !is SeamState.Torn) {
            "mid-session-death rig precondition: both seams must be live before the socket is " +
                "closed, or the obligation would pass on a tear this rig did not cause; got " +
                "host=${host.state.value}, joiner=${joiner.state.value}"
        }
        return serverSocket.severAccepted() == THE_ONE_LINK
    }

    /** Proven: this harness closes the accepted socket under a live pair, so no gap (#1442). */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** #2591: the joiner starts at `{ selfId }` and grows only through the join path. */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "the greeting's Hello over a real loopback socket: the joiner learns the host's PeerId " +
            "off the wire before its LinkSeam exists. Honest weakness: that exchange is a PRECONDITION of " +
            "weave() returning, so a join path that stopped recording the peer would wedge the weave rather " +
            "than red this arm.",
        )

    /**
     * No gap: TCP is the one in-tree fabric that **publishes** a frame ceiling. `framed()` names its
     * `maxFrameSize`, [TcpConnection] passes it up as `LinkTraits.sends`, and `LinkSeam`
     * surfaces it as `Seam.maxPayloadBytes` — so this harness is held to the number by
     * [payloadOfExactlyTheBudgetIsCarried] and [overBudgetAddressedSendIsRefusedNotLeaked] instead of
     * declaring it away (#2069).
     */
    override fun payloadBudgetGap(): String? = null
}

/** Shorter than the fabric's own 10 s, to keep the test quick. */
private val STALL_BOUND = 2.seconds

@OptIn(CoreInternalApi::class)
private val PACES = LinkSettings().withStallBound(STALL_BOUND)

@OptIn(CoreInternalApi::class)
private val PLAIN = PACES.without(Paced)

class TcpConformanceTest : TcpConformance(PACES, PACES)
class TcpOnlyTheHostPacesConformanceTest : TcpConformance(PACES, PLAIN)
class TcpOnlyTheJoinerPacesConformanceTest : TcpConformance(PLAIN, PACES)

/**
 * The harness's bound listening socket, decorated to keep a handle on the [Socket] it accepts.
 *
 * This is the whole answer to #1442's "`TcpLoom.weave` accepts the socket internally and exposes it
 * nowhere". Ktor's [ServerSocket] is an *interface* and [TcpLoom.host] takes one, so the harness can
 * hand the loom a decorator and keep the accepted connection — **no production API change**. The
 * joiner's dialled socket stays out of reach (`TcpLoom.join` calls `connect()` itself), and it does
 * not need to be reachable: TCP is one connection, so closing the accepted end tears the host's read
 * loop and delivers FIN to the joiner's.
 */
private class AcceptRecordingServerSocket(
    private val delegate: ServerSocket,
) : ServerSocket by delegate {

    /** Concurrent because `accept()` runs on the host loom's coroutine, not the test's. */
    private val accepted = CopyOnWriteArrayList<Socket>()

    override suspend fun accept(): Socket = delegate.accept().also { accepted += it }

    /** Drop the current pair's socket from the record, so a later count is about the next pair. */
    fun forgetAccepted() {
        accepted.clear()
    }

    /**
     * Close every socket accepted since [forgetAccepted], returning how many were **actually**
     * severed — a socket already dead when this runs is not counted, so a caller comparing against
     * an expected count cannot credit a tear it did not cause.
     */
    fun severAccepted(): Int = accepted.count { socket ->
        val live = socket.socketContext.isActive
        if (live) socket.close()
        live
    }
}
