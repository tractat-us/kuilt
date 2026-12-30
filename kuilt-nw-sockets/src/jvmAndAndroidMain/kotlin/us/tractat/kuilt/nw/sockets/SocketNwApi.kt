package us.tractat.kuilt.nw.sockets

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.nw.NwApi
import us.tractat.kuilt.nw.NwBytesReceived
import us.tractat.kuilt.nw.NwConnState
import us.tractat.kuilt.nw.NwConnectionClosed
import us.tractat.kuilt.nw.NwConnectionId
import us.tractat.kuilt.nw.NwConnectionOpened
import us.tractat.kuilt.nw.NwEndpoint
import us.tractat.kuilt.nw.NwListenerState
import us.tractat.kuilt.nw.NwSendFailedException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousServerSocketChannel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.sockets.SocketNwApi")

private const val EVENT_BUFFER = 64

/** How many closed connections stay in [SocketNwApi.connectionStates]. As many as the Apple binding keeps. */
private const val CLOSED_KEPT = 1024

private val FIRST_BROWSE_RETRY = 1.seconds
private val SLOWEST_BROWSE_RETRY = 30.seconds

/** Java gives no error number, so a listener failure carries none. The log line has the reason. */
private val LISTENER_FAILED = NwListenerState.Failed(domain = 0, code = 0)

/**
 * [NwApi] over ordinary sockets, so that an `NwLoom` runs on the JVM and Android and joins the same mesh as
 * an iPhone. [sockets] makes the encrypted links and [discovery] finds the peers.
 *
 * **One collection of [bytesReceived] is one session.** A connection nobody reads is of no use, and its peer
 * would wait on it for ever. So when the collector goes, every connection it had is closed, and none is
 * accepted until there is another. `NwLoom` works this way already: its seam collects before it listens, and
 * stops as it closes.
 *
 * Unlike Network.framework's, this binding suspends where it can wait:
 *  - [connect] returns once the connection is open, and throws if it could not be.
 *  - [send] waits while the peer is not reading. It is not cut short by its caller being cancelled, because
 *    half a frame would end the connection. The rest goes out behind the caller's back.
 *
 * It reports [NwConnState.PathLost] when this machine loses the address a connection is on, as it does by moving
 * to another Wi-Fi: such a connection says nothing by itself and would look healthy for many minutes. It does
 * not notice a *peer* that vanished without closing. Its [pathState] is always unknown.
 *
 * Safe to use from any thread. Its timeouts are real time, whatever clock the caller is on.
 *
 * @param listenAddress where to accept peers; the port is always one the system picks.
 * @param scope what everything here runs in, and on. Cancelling it ends everything as [close] does, but says
 *   no goodbyes. [connectionStates] and [listenerState] may say so only a moment after it has been joined.
 * @param dialHeadStart how long one address of a peer has to answer before the next is tried as well.
 * @param dialTimeout how long [connect] may take, over all of a peer's addresses.
 * @param withdrawalTimeout how long a new listener waits for the last one's name to be given up. Less than the
 *   ten seconds after which `NwLoom` takes a listener that has said nothing for a failed one.
 * @param addressCheck how often each connection's own address is looked for with [isOurs].
 */
internal class SocketNwApi(
    private val sockets: PskSockets,
    private val discovery: PeerDiscovery,
    private val listenAddress: InetAddress,
    scope: CoroutineScope,
    private val dialHeadStart: Duration = 250.milliseconds,
    private val dialTimeout: Duration = 10.seconds,
    private val withdrawalTimeout: Duration = 5.seconds,
    private val addressCheck: Duration = 3.seconds,
    private val isOurs: (InetAddress) -> Boolean = ::isOnThisMachine,
) : NwApi, AutoCloseable {

    private val work = SupervisorJob(scope.coroutineContext.job)
    private val scope: CoroutineScope = scope + work

    /** Cancelled by [close], unlike the rest of [work], which it lets finish. */
    private val dialling: CoroutineScope = this.scope + SupervisorJob(work)
    private val lock = reentrantLock()
    private val connectionCount = atomic(0L)

    // ── guarded by [lock], under which nothing suspends ──────────────────────
    private var closed = false
    private var isRead = false
    private var listener: Listener? = null

    /** Listeners that were replaced or stopped and are still withdrawing their advertisement. */
    private val retired = mutableSetOf<Job>()
    private var browser: Job? = null
    private val connections = LinkedHashMap<NwConnectionId, Connection>()
    private val closedIds = ArrayDeque<NwConnectionId>()

    /** Everyone in sight, by advertised name. Kept when browsing stops, so that they can still be dialled. */
    private val inSight = LinkedHashMap<String, FoundPeer>()

    private val _connectionStates = MutableStateFlow<Map<NwConnectionId, NwConnState>>(emptyMap())
    private val _listenerState = MutableStateFlow<NwListenerState>(NwListenerState.Unknown)
    private val _advertisedName = MutableStateFlow<String?>(null)
    // ─────────────────────────────────────────────────────────────────────────

    private val _endpointFound = MutableSharedFlow<NwEndpoint>(extraBufferCapacity = EVENT_BUFFER)
    private val _endpointLost = MutableSharedFlow<NwEndpoint>(extraBufferCapacity = EVENT_BUFFER)
    private val _connectionOpened = MutableSharedFlow<NwConnectionOpened>(extraBufferCapacity = EVENT_BUFFER)
    private val _connectionClosed = MutableSharedFlow<NwConnectionClosed>(extraBufferCapacity = EVENT_BUFFER)

    /** No buffer: a connection reads on only once its last bytes have been taken, and so its peer has to wait. */
    private val arrivals = Channel<Arrival>(Channel.RENDEZVOUS)

    override val endpointFound: Flow<NwEndpoint> = _endpointFound.asSharedFlow()
    override val endpointLost: Flow<NwEndpoint> = _endpointLost.asSharedFlow()
    override val connectionOpened: Flow<NwConnectionOpened> = _connectionOpened.asSharedFlow()
    override val connectionClosed: Flow<NwConnectionClosed> = _connectionClosed.asSharedFlow()
    override val connectionStates: StateFlow<Map<NwConnectionId, NwConnState>> = _connectionStates.asStateFlow()
    override val listenerState: StateFlow<NwListenerState> = _listenerState.asStateFlow()
    override val advertisedName: StateFlow<String?> = _advertisedName.asStateFlow()

    override val bytesReceived: Flow<NwBytesReceived> = flow {
        lock.withLock {
            check(!isRead) { "bytesReceived already has a collector: a second would take some of the first one's bytes" }
            isRead = true
        }
        try {
            for (arrival in arrivals) {
                // Left over from the session before, if its connection has not quite finished closing.
                if (!arrival.from.isHangingUp) emit(NwBytesReceived(arrival.from.id, arrival.bytes))
                arrival.taken.complete(Unit)
            }
        } finally {
            val unread = lock.withLock {
                isRead = false
                connections.values.toList()
            }
            unread.forEach { it.hangUp() }
        }
    }

    /** Sockets work anywhere. Finding somebody to connect to is what may not. */
    override fun availability(): FabricAvailability = discovery.availability

    /**
     * Frees the port, says goodbye on every connection and stops. Everything afterwards is refused. Returns
     * before the last goodbye has gone out: the children of the scope given at construction can be waited on,
     * and take as long as a goodbye may, or as withdrawing the advertisement does if that is longer. The sockets
     * wait for the peers to close too, in the scope of [sockets] and for as long as [Lateness] lets them.
     */
    override fun close() {
        val open = lock.withLock {
            closed = true
            retireListener()?.stop()
            browser?.cancel()
            connections.values.toList()
        }
        dialling.cancel()
        open.forEach { it.hangUp() }
        work.complete()
    }

    /** Call under [lock]. Cancelling the scope from outside closes this as surely as [close] does. */
    private val isClosed: Boolean get() = closed || !work.isActive

    private fun checkOpen(): Unit = check(!isClosed) { "this binding is closed" }

    // ── being found ──────────────────────────────────────────────────────────

    /** Binds a new port and advertises it. How that went is [listenerState]'s to say, never a throw. */
    override suspend fun startListening(serviceName: String, serviceType: String) {
        val next = try {
            Listener(sockets.listenOn(listenAddress), serviceName, serviceType)
        } catch (failure: IOException) {
            log.warn(failure) { "nw.sockets.listen-failed name=$serviceName" }
            null
        }
        val previous = lock.withLock {
            if (isClosed) next?.stop()
            checkOpen()
            retireListener().also {
                listener = next
                _listenerState.value = if (next == null) LISTENER_FAILED else NwListenerState.Starting
            }
        }
        previous?.stop()
        next?.work?.start()
    }

    override suspend fun stopListening() {
        lock.withLock { retireListener() }?.stop()
    }

    /** Call under [lock]. The caller stops what this returns. */
    private fun retireListener(): Listener? = listener.also { old ->
        if (old != null && !old.work.isCompleted) retired += old.work
        listener = null
        _listenerState.value = NwListenerState.Unknown
        _advertisedName.value = null
    }

    /** One bound port and its advertisement. Either failing ends both. */
    private inner class Listener(
        private val server: AsynchronousServerSocketChannel,
        private val name: String,
        private val serviceType: String,
    ) {
        // Read now, because it cannot be once the server is closed, and stopping may do that at any time. If the
        // channel group has closed it already, this throws, and there is nothing to release.
        private val port = (server.localAddress as InetSocketAddress).port

        val work: Job

        /** Set under [lock] once either part has ended, since the other may still have something to say. */
        private var isOver = false

        /** Frees the port before returning. The advertisement is withdrawn soon after. */
        fun stop() {
            work.cancel()
            server.closeQuietly()
        }

        private suspend fun run() = coroutineScope {
            val parts = listOf(launch { serve() }, launch { advertise() })
            select { parts.forEach { part -> part.onJoin {} } }
            // At once, and not after the advertisement is withdrawn, which can take as long as it likes.
            lock.withLock {
                publish(LISTENER_FAILED, published = null)
                isOver = true
            }
            parts.forEach { it.cancel() }
        }

        private suspend fun serve() {
            sockets.serve(
                server,
                onAccepted = { admit(it, dialled = null) },
                onRefused = { log.debug { "nw.sockets.refused: ${it.message}" } },
            )
            log.warn { "nw.sockets.port-closed name=$name" }
        }

        private suspend fun advertise() {
            // The name may still be taken by the last listener here, and then this one would be renamed.
            withTimeoutOrNull(withdrawalTimeout) { lock.withLock { retired.toList() }.joinAll() }
                ?: log.warn { "nw.sockets.withdraw-slow name=$name waited=$withdrawalTimeout" }
            // ADR-005: the loom advertises its peer id as the name, so the name as asked for is the id.
            val advertisement = Advertisement(serviceType, name, port, peerId = name)
            val failure = endOf({ discovery.advertise(advertisement) }) { published ->
                if (published != name) log.warn { "nw.sockets.renamed requested=$name advertised=$published" }
                publish(NwListenerState.Ready, published)
            }
            log.warn(failure) { "nw.sockets.advertise-failed name=$name" }
        }

        /** Says nothing once this listener is over or another has taken its place. */
        private fun publish(state: NwListenerState, published: String?): Unit = lock.withLock {
            if (isOver || listener !== this) return
            _advertisedName.value = published
            _listenerState.value = state
        }

        init {
            work = scope.launch(start = CoroutineStart.LAZY) { run() }
            // Whichever way it ends, even if it never started. Cancelled from outside, nobody else says so.
            work.invokeOnCompletion { cancelled ->
                server.closeQuietly()
                lock.withLock {
                    if (cancelled != null && listener === this) retireListener()
                    retired -= work
                }
            }
        }
    }

    // ── finding ──────────────────────────────────────────────────────────────

    override suspend fun startBrowsing(serviceType: String) {
        lock.withLock {
            checkOpen()
            browser?.cancel()
            inSight.clear()
            scope.launch(start = CoroutineStart.LAZY) { browse(serviceType) }.also { browser = it }
        }.start()
    }

    override suspend fun stopBrowsing() {
        lock.withLock { browser.also { browser = null } }?.cancel()
    }

    /** Browses until cancelled. [NwApi] has no way to report that browsing failed, so trying again is ours to do. */
    private suspend fun browse(serviceType: String) {
        val browsing = currentCoroutineContext().job
        var pause = FIRST_BROWSE_RETRY
        while (true) {
            val failure = endOf({ discovery.browse(serviceType) }) { sighting ->
                pause = FIRST_BROWSE_RETRY
                when (sighting) {
                    is PeerSighting.Found -> update(browsing, sighting.peer.name, sighting.peer)
                    is PeerSighting.Lost -> update(browsing, sighting.name, null)
                }
            }
            log.warn(failure) { "nw.sockets.browse-failed type=$serviceType retryIn=$pause" }
            // Nobody will say when these leave, so they are gone until seen again.
            lock.withLock { inSight.keys.toList() }.forEach { update(browsing, it, null) }
            delay(pause)
            pause = (pause * 2).coerceAtMost(SLOWEST_BROWSE_RETRY)
        }
    }

    /**
     * Takes in what is now known of the peer advertised as [name], and reports what that changes. [browsing]
     * says which browse this is from, since one that has been replaced has no more to say. The coroutine
     * running this cannot tell: a `callbackFlow` reports from one of its own.
     */
    private suspend fun update(browsing: Job, name: String, now: FoundPeer?) {
        val before = lock.withLock {
            if (browser !== browsing) return
            if (now == null) inSight.remove(name) else inSight.put(name, now)
        }?.endpoint()
        val after = now?.endpoint()
        if (before != null && before != after) _endpointLost.emit(before)
        if (after != null) _endpointFound.emit(after)
    }

    /** How the loom sees this peer, or `null` while it has no address and so cannot be dialled. */
    private fun FoundPeer.endpoint(): NwEndpoint? =
        if (addresses.isEmpty()) null else NwEndpoint(id = peerId ?: name, serviceName = name, identityResolved = peerId != null)

    /**
     * Collects what [start] gives until it ends, which means that discovery stopped working, and returns why,
     * or `null` if it ended without a word. The implementation is somebody else's library, so it may fail with anything.
     */
    private suspend fun <T> endOf(start: () -> Flow<T>, onReport: suspend (T) -> Unit): Exception? = try {
        start().collect { onReport(it) }
        null
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        failure
    }

    // ── connections ──────────────────────────────────────────────────────────

    /**
     * Dials every address known for [endpoint] and returns once one has connected.
     *
     * @throws PskSocketException if none did, or none is known, or this binding is closed.
     */
    override suspend fun connect(endpoint: NwEndpoint) {
        val addresses = lock.withLock {
            if (isClosed) throw PskSocketException("this binding is closed")
            inSight.values.filter { it.endpoint()?.id == endpoint.id }.flatMap { it.addresses }.distinctBy { it.place() }
        }
        if (addresses.isEmpty()) throw PskSocketException("no address is known for ${endpoint.id}")
        val attempt = dialling.async {
            sockets.dialAny(addresses, dialHeadStart, dialTimeout) { admit(it, dialled = endpoint) }
        }
        try {
            attempt.awaitOr { throw PskSocketException("this binding closed while dialling") }
        } finally {
            attempt.cancel()
        }
    }

    /**
     * Returns at once. A send that waits for a peer which has stopped reading ends up to 2 s later, since the goodbye is given that long to go out
     * behind it (`closeTimeout` of [PskSockets]).
     */
    override suspend fun disconnect(connectionId: NwConnectionId) {
        lock.withLock { connections[connectionId] }?.hangUp()
    }

    override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) {
        val connection = lock.withLock { connections[connectionId] }?.takeUnless { it.isHangingUp }
            ?: throw NwSendFailedException("no open connection ${connectionId.value}")
        // UNDISPATCHED, so that it takes its place in the order of sends before this returns or suspends.
        val sending = scope.async(start = CoroutineStart.UNDISPATCHED) { connection.link.send(bytes) }
        try {
            sending.awaitOr { throw NwSendFailedException("connection ${connectionId.value} closed during a send") }
        } catch (failure: PskSocketException) {
            throw NwSendFailedException("connection ${connectionId.value}: ${failure.message}")
        }
    }

    /** Waits for our own work. If that was cancelled and the caller was not, the caller gets [ifCancelled]. */
    private suspend fun <T> Deferred<T>.awaitOr(ifCancelled: () -> Nothing): T = try {
        await()
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        ifCancelled()
    }

    /** Takes over [link], to run it as a connection or, if nobody is there to read it, to close it. */
    private fun admit(link: PskSocketLink, dialled: NwEndpoint?) {
        val connection = Connection(NwConnectionId("socket-${connectionCount.incrementAndGet()}"), link, dialled)
        val wanted = lock.withLock {
            if (isClosed || !isRead) return@withLock false
            connections[connection.id] = connection
            _connectionStates.value += connection.id to NwConnState.Viable
            true
        }
        if (wanted) connection.work.start() else connection.hangUp()
    }

    private class Arrival(val from: Connection, val bytes: ByteArray) {
        val taken = CompletableDeferred<Unit>()
    }

    private inner class Connection(val id: NwConnectionId, val link: PskSocketLink, private val dialled: NwEndpoint?) {
        private val hangingUp = atomic(false)

        /** This side has chosen to close it, so nothing more is sent on it and what arrives is not wanted. */
        val isHangingUp: Boolean get() = hangingUp.value

        /** Why it broke, if it broke. Written by [work] and read once that has completed. */
        private var failure: String? = null

        val work: Job

        /** Says goodbye and closes, without making the caller wait for a peer that has stopped reading. */
        fun hangUp() {
            if (!hangingUp.compareAndSet(expect = false, update = true)) return
            // UNDISPATCHED, so that it begins, and so closes the link, even if the scope has been cancelled.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    link.close()
                } finally {
                    work.cancel()
                }
            }
        }

        private suspend fun run() {
            try {
                _connectionOpened.emit(NwConnectionOpened(id, dialled))
                coroutineScope {
                    val watching = launch { watchOwnAddress() }
                    handOverEverything()
                    watching.cancel()
                }
            } catch (broken: PskSocketException) {
                failure = broken.message
            }
            if (isHangingUp) awaitCancellation() // ending now would cut our own goodbye off
        }

        private suspend fun watchOwnAddress() {
            val address = link.ownAddress ?: return // closed already
            while (true) {
                delay(addressCheck)
                val state = if (isOurs(address)) NwConnState.Viable else NwConnState.PathLost
                lock.withLock {
                    if (id !in connections || _connectionStates.value[id] == state) return@withLock
                    _connectionStates.value += id to state
                    log.info { "nw.sockets.path id=${id.value} address=${address.hostAddress} state=$state" }
                }
            }
        }

        /** Returns once the link has closed **and** its last bytes have been taken: a close reported sooner loses them. */
        private suspend fun handOverEverything() {
            while (true) {
                val bytes = link.receive() ?: return
                if (isHangingUp) continue
                val arrival = Arrival(this, bytes)
                arrivals.send(arrival)
                arrival.taken.await()
            }
        }

        /** The state first, since the event may be lost. */
        private fun reportClosed(reason: String?) {
            lock.withLock {
                if (connections.remove(id) == null) return // it was turned away, so nobody has heard of it
                closedIds.addLast(id)
                val forgotten = if (closedIds.size > CLOSED_KEPT) closedIds.removeFirst() else null
                _connectionStates.value = _connectionStates.value - listOfNotNull(forgotten).toSet() + (id to NwConnState.Closed(reason))
            }
            log.debug { "nw.sockets.closed id=${id.value} reason=$reason" }
            _connectionClosed.tryEmit(NwConnectionClosed(id, reason))
        }

        init {
            work = scope.launch(start = CoroutineStart.LAZY) { run() }
            // Whichever way it ends, even if it never started.
            work.invokeOnCompletion {
                if (link.isOpen) link.drop() // a link that has said its goodbye waits for its peer, and then closes itself
                reportClosed(failure.takeUnless { isHangingUp })
            }
        }
    }
}
