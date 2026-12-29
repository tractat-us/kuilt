package us.tractat.kuilt.core

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.ConnectionSource
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.acceptPump
import us.tractat.kuilt.core.fabric.hubMesh
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A server-side [Loom] that provides **structural per-room isolation** over a shared
 * [ConnectionSource].
 *
 * Each accepted [Connection] is handshaked into a 2-peer [Seam] and read **exactly once**;
 * inbound frames are demultiplexed by channel name (the [NamedFrame] wire header) and pushed
 * into the matching [RoomHubSeam]. [host] for a given room name returns that [RoomHubSeam] — a
 * server-centred star [Seam] that forwards broadcasts **only** to connections admitted to that
 * room. A connection joins a room when its first frame arrives on that room's channel AND
 * [authorizer] grants admission. A non-member is never in the fanout list — isolation is by
 * construction, not by runtime guard.
 *
 * ## Why single-collection-and-demux
 *
 * Routing per-room registration through a [NamedMux] channel view (a replay-0 `shareIn` plus a
 * per-view pipe) makes registration depend on subscription timing — a frame can arrive before
 * the room's collector subscribes and be lost, leaving a peer permanently unregistered. Reading
 * each connection's seam once and pushing demuxed frames into a bounded [Spool] inside each room
 * removes that race: the buffered spool retains a frame delivered before the room's consumer
 * subscribes, so registration and fanout are deterministic under virtual time.
 *
 * ## Usage
 *
 * ```kotlin
 * val serverLoom = MuxServerLoom(
 *     source = source,
 *     scope = scope,
 *     selfId = PeerId("server"),
 *     authorizer = RoomAuthorizer { peer, tag -> sessionStore.isAdmitted(peer, tag) },
 * )
 * val room7 = serverLoom.host(Pattern("table-7"))
 * val room9 = serverLoom.host(Pattern("table-9"))
 * ```
 *
 * ## Reconnect / resume (server side)
 *
 * Membership is keyed by [PeerId], not by the underlying connection. When a connection with a
 * previously-seen [PeerId] is accepted (a reconnect over a fresh transport with the same
 * identity), its demuxed frames re-register it into whatever room its tags name. Because
 * [RoomHubSeam] keys its registration map by [PeerId] and compares the outbound handle by
 * identity, the returning connection lands back in exactly the rooms it re-announces, and the
 * dropped connection's later teardown does **not** evict the resumed membership, not even if the room has heard
 * from that connection since (#4739). The one exception is a dropped connection whose first frame in the room is read
 * only after the returning one has joined it: the member is then out until its next frame. Client-side
 * resume (re-emitting tags after a drop) lives in a separate concern; this [Loom] handles only
 * the server-side re-association.
 *
 * "Same identity" means the same [PeerId] under the same principal. **An id held under one principal
 * is never taken over under another while its link lives; the same principal may always reconnect**
 * (#3790). The hold is this loom's, across all its rooms, and starts when the link connects: a link
 * announcing an id that a live link holds under a different principal joins no room, not even one the
 * holder has not joined. Nor does it join when it carries no principal at all. It is refused
 * silently: it stays open, its frames for every room are dropped, and [authorizer] is not asked. Each
 * frame is judged afresh, so the first one after the holder's last link ends is let in.
 *
 * A link lives until its teardown. A half-open one keeps the id from other principals until the
 * transport notices it is dead, so the [source] should detect that (WebSocket pings do). See
 * [RoomHubSeam] for what a principal must be for this to serve a returning peer, and why.
 *
 * [join] throws [UnsupportedOperationException] — this is a server-only [Loom].
 *
 * ## A room hosted as a chosen id (protocol 16)
 *
 * [host] honours [Rendezvous.selfId]: the room presents as the id it chose. Every room on a
 * connection shares its link, whose handshake named this loom's [selfId], so the hub tells each
 * client that reads it the room's id before admitting it ([HubControl]): a [MuxClientLoom] at
 * protocol 16 or later. It tells such a client the id of a room hosted as this loom's own id too,
 * which undoes what an earlier room of the same name, hosted as a chosen id, told it. A room hosted
 * as a chosen id refuses a client that has not said it reads one: a client older than 16, or a
 * plain [NamedMux]. A room hosted as this loom's own id admits those exactly as before 16.
 *
 * Whoever chooses the id also chooses what such a client is told ([ChosenHostId.oldClients]). On
 * [ChosenHostId.OldClients.Refuse] the room sends it the refusal's bytes, once per link, on that
 * room's channel only, once every other check has passed; it never closes the link, which carries
 * the client's other rooms. On [ChosenHostId.OldClients.TellNothing] it says nothing, and the client
 * waits out its own deadline.
 *
 * A client says it reads one in a HELLO, its link's first frame, and the hub answers that HELLO with
 * its own, once, before reading the link's next frame. The hub never sends one unprompted, so a link
 * whose client says nothing carries exactly the frames it carried before 16. A HELLO anywhere but
 * first is ignored, and so is a control type this build does not know.
 *
 * ## Lifecycle
 *
 * A [ScopedCloseable]: the accept loop and every per-connection read/watch pump run in an owned
 * child scope whose job is a **child** of [scope]'s job. Cancelling [scope] therefore stops every
 * pump, and [close] tears the loom down explicitly — it halts the accept loop, cancels all
 * per-connection pumps, and (via each read loop's teardown) deregisters the connection from the
 * rooms it joined. [close] is **idempotent**. It does **not** tear the hosted [RoomHubSeam]s or the
 * registered per-connection mesh seams: those have independent lifecycles owned by their consumers
 * and by the [source]/connection provider respectively. A temporary mesh that admission abandons
 * before registration is closed by the loom, including when admission is cancelled.
 * A room's id that waits for room on a link at that moment still goes, since the room's frames behind it do. Neither [close] nor whoever
 * joins [scope] waits for it.
 *
 * A hosted room's own `close` takes it out of this loom, so the next [host] of that name opens a
 * fresh room (#3041). **Caller contract:** finish closing the old room before re-hosting its name.
 * [host] is idempotent per name, so a [host] of a name whose room is still open returns that room,
 * even one about to close; only a [host] arriving after the room's `close` has begun gets a fresh one. A connection whose link outlived the old room carries nothing into the new one:
 * its next frame on the channel is a first frame there, authorized and admitted like any other.
 *
 * ## Thread safety
 *
 * [connRecords], [rooms], and [launchedJobs] are guarded by [lock]. Suspend calls are always
 * outside the lock.
 *
 * @param source accept source for incoming client connections.
 * @param scope parent scope for the loom. The owned pump scope (accept loop + per-connection read
 *   loops + tracking coroutines) is a child of it, so cancelling [scope] — or calling [close] —
 *   stops every pump.
 * @param selfId this server's own [PeerId].
 * @param authorizer required authorization policy for per-room membership. Invoked on the
 *   first inbound frame per (connection, room) pair; a `false` return structurally excludes
 *   the connection from that room. Use [RoomAuthorizer.AllowAll] for open-access servers.
 *   Required (no default) per the "optional ≠ tuning" rule — absent it the gate would be
 *   silently disabled.
 * @param dispatcher coroutine context for mesh-seam link loops. Defaults to the interceptor
 *   from [scope] so virtual-time tests share the test dispatcher automatically.
 * @param random seeded [Random] for mesh-seam nonce generation.
 * @param handshakeTimeout ceiling on a single accepted connection's handshake+admit; a connection
 *   that connects but never completes its greeting is abandoned and closed after this,
 *   so it can never wedge the accept loop. Each accepted connection is admitted concurrently in its
 *   own child coroutine (all shared state is lock-guarded), so a slow handshake never starves later
 *   connections either.
 * @param limits how long this server waits for a client, and how much it holds. **It may hold [MeshLimits.maxQueuedBytes] for each
 *   client,** so a server with many of them may want less than the default 4 MiB.
 */
public class MuxServerLoom(
    private val source: ConnectionSource,
    scope: CoroutineScope,
    public val selfId: PeerId,
    private val authorizer: RoomAuthorizer,
    private val dispatcher: CoroutineContext = requireNotNull(scope.coroutineContext[ContinuationInterceptor]) {
        "MuxServerLoom scope must have a ContinuationInterceptor (dispatcher)"
    },
    private val random: Random = Random.Default,
    private val handshakeTimeout: Duration = 10.seconds,
    private val limits: MeshLimits = MeshLimits(),
) : Loom, ScopedCloseable(scope) {

    private val lock = reentrantLock()

    /**
     * The live links holding each id, oldest first: every link [claimLocked] let in, until it tears. A
     * reconnect adds one, since the link it replaces may still be live and still hold the id. The
     * attested links under one id all carry the same principal. An id with no link has no entry.
     */
    private val connRecords = mutableMapOf<PeerId, List<ConnRecord>>()

    private val _connectedPeers = MutableStateFlow<Set<PeerId>>(emptySet())

    /**
     * The set of remote [PeerId]s with a live connection to this server — every peer whose link has
     * been accepted and handshaked and whose read pump has not yet torn down. A peer appears the
     * moment its connection is admitted and disappears when its link tears (or on [close]).
     *
     * Generic loom-level connection observability, independent of any room membership: a peer is in
     * this set as soon as it connects, before it has announced itself into any room. Kept in step
     * with [connRecords] under [lock], so a peer with several live links (a reconnect whose old link
     * has not ended yet) leaves the set only when the last of them tears. A link refused because its id
     * is held under another principal is not counted, and its teardown removes nobody.
     *
     * A single [MutableStateFlow] read is safe to observe from any collector; per the single-emission
     * contract a downstream that needs to react to appear/disappear collects it once. `:kuilt-cluster`
     * consumes this via `attachConnections` to publish each connected player into the overlay's
     * attachment directory — this loom itself depends on nothing in that layer.
     */
    public val connectedPeers: StateFlow<Set<PeerId>> = _connectedPeers.asStateFlow()

    /**
     * Open rooms: channelName → RoomHubSeam. A hub enters on the first [host] of its name and leaves
     * when it closes ([forget]), so every entry is a live room and a name is free again once its room
     * closes (#3041).
     */
    private val rooms = mutableMapOf<String, RoomHubSeam>()

    /**
     * Every coroutine launched into the owned [scope]: the accept loop plus the per-connection
     * read/watch pumps. Tracked only so lifecycle tests can observe pumps stop on [close] /
     * parent-scope cancellation; guarded by [lock].
     */
    private val launchedJobs = mutableListOf<Job>()

    /**
     * One live connection: the handshaked [rawSeam] to [connPeerId], the host-verified
     * [principal] it was admitted with (`null` when it carried no attestation), plus a cache of per-room
     * [OutboundSender]s
     * so the same handle instance is reused across frames (identity-stable for reconnect-safe
     * deregister).
     *
     * The server does **not** wrap [rawSeam] in a [NamedMux]: a `NamedMux` would collect
     * `rawSeam.incoming` for its own shared upstream, stealing the single collection the
     * [readLoop] needs. Outbound framing is the trivial direction — the sender simply prefixes
     * the [NamedFrame] header and sends on [rawSeam] directly.
     */
    private inner class ConnRecord(val connPeerId: PeerId, val rawSeam: Seam, val principal: Principal?) {
        private val senderLock = reentrantLock()
        private val senders = mutableMapOf<String, OutboundSender>()

        /**
         * Whether this link's client said it reads a room's chosen id: its [HubControl.Hello], the
         * link's first frame, carried [HubCapability.ROOM_IDS]. The [readLoop] reads in order, so it
         * is settled by the time a room first sees a frame from this link.
         */
        private val readsRoomIds = atomic(false)

        /**
         * Take the client's [hello], the link's first frame, and answer it with this hub's, inline on
         * the [readLoop] so the answer is on the link ahead of every [HubControl.RoomId] and room frame.
         *
         * The answer's send is guarded as that of a room's id is ([RoomIds]): a link tearing as it is
         * answered is the loom's to deregister, and a throw here would end the read loop instead, which
         * on Kotlin/Native ends the process. `runCatchingCancellable` rethrows this coroutine's own
         * cancellation, and a link's send is not one that mints one.
         */
        suspend fun greet(hello: HubControl.Hello) {
            if (HubCapability.ROOM_IDS in hello.capabilities) readsRoomIds.value = true
            runCatchingCancellable { rawSeam.broadcast(HubControl.encode(HubControl.Hello.THIS_BUILD)) }
        }

        /**
         * Where an id waits for room in the link's queue. Beside the loom's scope and not in it, as the mesh's own scope is: the link
         * outlives the loom, and so do the room's frames behind the id. If a [close] took the id back, they would come without it. Nothing
         * waits for this scope. What runs in it ends once the id has room or the link has gone.
         */
        private val linkScope = CoroutineScope(SupervisorJob() + dispatcher)

        /**
         * Tells this link the id of one room. Used by the [readLoop] only.
         *
         * The mesh gives a frame its place in the queue before its `broadcast` first suspends, and a sender that finds no room keeps its
         * place too. So starting the send undispatched is enough for the order.
         *
         * A link that tears as it is told is the loom's to deregister, so a failed send ends here.
         */
        private inner class RoomIds : SpokeWire.Announce {
            private var last: HubControl.RoomId? = null
            private var sending: Job? = null

            /** The newest caller's. The room can have closed and been hosted again since the wait began, and a closed room needs no word. */
            private val whenOver = atomic({})

            override fun announce(word: HubControl.RoomId, onOver: () -> Unit): Boolean {
                whenOver.value = onOver
                // The same word still waits for room, ahead of whatever the room sends now. Without this, a client that goes to and fro
                // between two links that it does not read would add one each time. Once the word has room it is told again:
                // what the queue holds bounds those.
                if (word == last && sending?.isActive == true) return true
                val taken = atomic(false)
                val sending = linkScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (runCatchingCancellable { rawSeam.broadcast(HubControl.encode(word)) }.isSuccess) taken.value = true
                    } finally {
                        whenOver.value()
                    }
                }
                last = word
                this.sending = sending
                return sending.isActive || taken.value
            }
        }

        /** Idempotent: the outbound sender for [channelName] on this connection. */
        fun senderFor(channelName: String): OutboundSender = senderLock.withLock {
            senders.getOrPut(channelName) {
                val nameBytes = channelName.encodeToByteArray()
                val headerBytes = NamedFrame.headerBytesFor(nameBytes)
                object : OutboundSender {
                    /**
                     * Addressed, though the link has one peer: a `broadcast` drops a frame that the link refuses, or that
                     * is too large for it, and returns as if it had gone (#4523). A refusal for size counts the
                     * room's payload and not the header, as [maxPayloadBytes] does.
                     */
                    override suspend fun send(payload: ByteArray) {
                        try {
                            rawSeam.sendTo(connPeerId, NamedFrame.encode(nameBytes, payload))
                        } catch (tooLarge: PayloadTooLarge) {
                            throw tooLarge.lessFraming(headerBytes)
                        }
                    }

                    /**
                     * This connection's ceiling, less the room header [send] prepends (#2058) — the
                     * per-connection input to the hub's fold. Read live rather than captured: the
                     * connection's seam publishes a number that can move under it.
                     *
                     * An object expression rather than the SAM lambda this used to be, because a
                     * SAM conversion can only supply the abstract member and would leave the budget
                     * at [OutboundSender]'s `null` default — the hub would then fold nothing, and a
                     * room over a bounded fabric would keep reporting "unknown".
                     */
                    override val maxPayloadBytes: Int?
                        get() = rawSeam.maxPayloadBytes
                            ?.let { (it - headerBytes).coerceAtLeast(0) }

                    private val announcing = RoomIds()

                    override val arrived: Long? get() = rawSeam.arrivedFrom(connPeerId)

                    /** On this link, not the room's channel: a [HubControl.RoomId] naming the room. */
                    override val wire: SpokeWire
                        get() = if (readsRoomIds.value) SpokeWire.ReadsRoomIds(announcing) else SpokeWire.Legacy

                    /** The link's mesh has one link, so a peer it no longer lists does not come back to it. */
                    override val lost: Boolean get() = connPeerId !in rawSeam.peers.value
                }
            }
        }

        /** Snapshot of all per-room senders created so far (for teardown deregistration). */
        fun knownSenders(): Map<String, OutboundSender> = senderLock.withLock { senders.toMap() }
    }

    init {
        startAcceptLoop()
    }

    /**
     * Launch the accept loop into the owned [scope]. Kept in a member function (not the `init`
     * block) so the bare `scope` reference resolves to the inherited owned pump scope — inside an
     * `init` block the constructor parameter `scope` (the *parent*) would shadow it.
     */
    private fun startAcceptLoop() {
        val job = scope.acceptPump(
            source = source,
            handshakeTimeout = handshakeTimeout,
            onFailure = { /* best-effort: accept-source failure or torn/garbled/slow spoke — keep accepting */ },
            handle = { conn -> admit(conn) },
        )
        lock.withLock { launchedJobs += job }
    }

    /** Snapshot of every pump this loom has launched into its owned scope — for lifecycle tests. */
    internal val backgroundJobsForTest: List<Job> get() = lock.withLock { launchedJobs.toList() }

    private val _framesRead = MutableStateFlow(0)

    /**
     * How many frames every [readLoop] has read, control frames and frames for no room included —
     * for tests that must show the hub read the frame they assert it ignored.
     */
    internal val framesReadForTest: StateFlow<Int> = _framesRead.asStateFlow()

    /**
     * Handshake one accepted connection, then read it exactly once: each inbound frame is
     * demuxed by channel name and pushed into the matching live [RoomHubSeam].
     */
    private suspend fun admit(conn: Connection) {
        // The mesh starts empty and takes the conn through `addLink`, which owns it from entry: an
        // exit before adoption closes it, and an adopted link is closed with the seam below. Building
        // the mesh around the conn instead would hand a handshaken link back through `buildMesh`'s
        // `awaitAll`, where a cancellation drops it with nothing left holding it.
        var rawSeam: Mesh? = null
        var registered = false
        try {
            val seam = hubMesh(
                selfId = selfId,
                connections = emptyList(),
                dispatcher = dispatcher,
                random = random,
                limits = limits,
            )
            rawSeam = seam
            // A mesh with this one link takes it, unless it leads back to this server or the loom has closed.
            val connPeerId = (seam.addLink(conn) as? AddedLink.Live)?.peer ?: return
            // The answer can come although the loom was closed meanwhile. Then nobody would close what is registered now.
            currentCoroutineContext().ensureActive()
            // Off the conn and not off the mesh's roster: the link may have ended by now, and a peer that left has no principal there.
            val record = ConnRecord(connPeerId, seam, (conn as? PrincipalAttested)?.principal)
            lock.withLock {
                // A link refused the id is read all the same: it is judged again on every frame, and
                // its Hello, which counts only as its first frame, must not be lost meanwhile.
                claimLocked(connPeerId, record)
                registered = true
            }

            // Enter readLoop's teardown guard even if the loom is cancelled before dispatch.
            // Once registered, the existing provider-owned seam lifecycle applies.
            val readJob = scope.launch(start = CoroutineStart.UNDISPATCHED) { readLoop(connPeerId, record) }
            val watchJob = scope.launch { watchDrop(connPeerId, record) }
            lock.withLock {
                launchedJobs += readJob
                launchedJobs += watchJob
            }
        } finally {
            val built = rawSeam
            if (!registered) withContext(NonCancellable) {
                try {
                    // No mesh means `addLink` was never entered (building the empty mesh was
                    // cancelled), so the conn is still this frame's to close.
                    if (built != null) built.close() else conn.close()
                } catch (_: Throwable) {
                    // Preserve the original admission failure, including cancellation.
                }
            }
        }
    }

    /**
     * Whether [record]'s link holds [connPeerId], taking the hold if no live link has it under a
     * different principal ([holdsAgainst]). A link let in once stays in until its teardown. Caller
     * holds [lock], so of two links racing for a free id exactly one gets it.
     */
    private fun claimLocked(connPeerId: PeerId, record: ConnRecord): Boolean {
        val holders = connRecords[connPeerId].orEmpty()
        if (record in holders) return true
        if (holders.any { it.principal.holdsAgainst(record.principal) }) return false
        connRecords[connPeerId] = holders + record
        _connectedPeers.value = connRecords.keys.toSet()
        return true
    }

    /**
     * The single collection of one connection's inbound stream. Each frame is demuxed by its
     * [NamedFrame] name header and pushed into the matching live room (if any), unless the link's id is
     * held under another principal ([claimLocked]): then the frame is dropped here. When the seam
     * tears, the connection is deregistered from every room it joined.
     */
    private suspend fun readLoop(connPeerId: PeerId, record: ConnRecord) {
        try {
            // Keep the undispatched prefix inside this teardown guard, but yield before reading
            // buffered frames: synchronous authorizer work must not extend the admitting caller's
            // handshake timeout. Cancellation at this dispatch boundary still deregisters the record.
            yield()
            var first = true
            record.rawSeam.incoming.collect { frame ->
                _framesRead.update { it + 1 }
                val isFirst = first
                first = false
                if (HubControl.isControl(frame)) {
                    // A Hello counts only as the link's first frame; every other control frame, a
                    // late Hello included, is skipped with no reply.
                    val hello = HubControl.decode(frame) as? HubControl.Hello
                    if (isFirst && hello != null) record.greet(hello)
                    return@collect
                }
                val name = NamedFrame.decodeName(frame) ?: return@collect
                val room = lock.withLock { if (claimLocked(connPeerId, record)) rooms[name] else null } ?: return@collect
                room.deliver(connPeerId, NamedFrame.strip(frame), record.senderFor(name), record.principal)
            }
        } finally {
            teardownConnection(connPeerId, record)
        }
    }

    /**
     * Detect a dropped connection. A single-peer mesh that loses its only remote peer (the link
     * tore) does not by itself complete [Seam.incoming], so the [readLoop] would linger. Close
     * the seam on peer-loss to complete the read loop and drive [teardownConnection], so the
     * connection's stale membership is deregistered promptly — and a reconnect's re-association
     * is never masked by a lingering dead registration.
     */
    private suspend fun watchDrop(connPeerId: PeerId, record: ConnRecord) {
        record.rawSeam.peers.first { connPeerId !in it }
        runCatchingCancellable { record.rawSeam.close() }
    }

    /**
     * Deregister [record] from every room it joined, then give up its hold on the id. In that order, so
     * the next holder never finds a room still registered to this link.
     */
    private fun teardownConnection(connPeerId: PeerId, record: ConnRecord) {
        val (snapshot, knownSenders) = lock.withLock {
            rooms.toMap() to record.knownSenders()
        }
        knownSenders.forEach { (channelName, sender) ->
            snapshot[channelName]?.deregister(connPeerId, sender)
        }
        lock.withLock {
            val remaining = connRecords[connPeerId].orEmpty() - record
            if (remaining.isEmpty()) connRecords.remove(connPeerId) else connRecords[connPeerId] = remaining
            _connectedPeers.value = connRecords.keys.toSet()
        }
    }

    /**
     * [FabricAvailability.Available] is a **fact** here, not a guess (#1746). An accept-side loom
     * reaches no remote and acquires no OS resource at weave time: [weave] hands back a room hub
     * over the [ConnectionSource] the caller already built and passed in, so "is this fabric
     * attemptable on this runtime" is settled by construction. (`KtorServerLoom` in
     * `:kuilt-websocket` is the same shape.) Roleless because the transport's roles belong to
     * whatever [ConnectionSource] was supplied, which this loom does not inspect.
     */
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = emptySet(),
            availability = FabricAvailability.Available,
            encrypted = Claim.No("a hub does not say for the links its spokes came in on"),
            confirmsFlush = Claim.No("a hub cannot tell what its spokes' links still hold"),
            watchesPath = Claim.No("a hub does not follow its spokes' paths"),
            reach = Reach.ROUTED,
            features = HUB_FEATURES,
        )

    /**
     * Hosts [Rendezvous.New]'s room as its [Rendezvous.New.chosenId], or as this loom's [selfId] when
     * it chooses none. A room hosted as a chosen id admits only a client at protocol 16 or later, and
     * sends an older one the chosen id's [ChosenHostId.oldClients] refusal; see [RoomHubSeam].
     *
     * @throws IllegalArgumentException if the session name does not encode to 1..255 UTF-8 bytes, the
     *   names a [NamedMux] channel can carry. An empty name is the hub link's own control frames'.
     * @throws IllegalStateException if the room is open already as a different id, or as the same
     *   chosen id telling old clients something else. Hosting is idempotent per room, and one room
     *   cannot present two ids or refuse old clients two ways.
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam = when (rendezvous) {
        is Rendezvous.New -> roomFor(
            channelName = rendezvous.pattern.sessionName,
            roomId = rendezvous.chosenId?.id ?: selfId,
            // A room hosted as this loom's own id refuses no client, so it has nothing to tell one.
            oldClients = rendezvous.chosenId?.oldClients ?: ChosenHostId.OldClients.TellNothing,
        )
        is Rendezvous.Existing -> throw UnsupportedOperationException(
            "MuxServerLoom is a server-only Loom — use a client-side Loom to join",
        )
    }

    /**
     * Idempotent while the room is open: the [RoomHubSeam] for [channelName], created on first
     * request and again on the first request after it closes. Connections register lazily — as
     * each demuxed frame for [channelName] arrives, [readLoop] pushes it into this room, which
     * admits the peer on its first frame.
     *
     * A repeat host of an open room must host it as the same id, and a room hosted as a chosen id
     * must also tell old clients the same thing: one room cannot refuse them two ways. A room hosted
     * as this loom's own id refuses no client, so what it would tell one is not compared.
     */
    private fun roomFor(channelName: String, roomId: PeerId, oldClients: ChosenHostId.OldClients): RoomHubSeam {
        // Built before anything else, so a name or id the room could never tell a client fails here,
        // at host, rather than as a silent refusal of every client later.
        val word = HubControl.RoomId(channelName, roomId)
        return lock.withLock {
            val room = rooms.getOrPut(channelName) {
                RoomHubSeam(roomId = word, linkId = selfId, oldClients = oldClients, authorizer = authorizer, onClose = ::forget)
            }
            check(room.selfId == roomId) {
                "room \"$channelName\" is open as ${room.selfId.value}, so it cannot be hosted as ${roomId.value}: " +
                    "close it before hosting it as another id"
            }
            check(roomId == selfId || room.oldClients == oldClients) {
                "room \"$channelName\" is open as ${roomId.value} telling old clients ${room.oldClients}, so it " +
                    "cannot be hosted telling them $oldClients: close it before changing what they are told"
            }
            room
        }
    }

    /**
     * Drop a closing [hub] from [rooms], **by identity**: a newer hub already hosted under the same
     * name is never evicted by its predecessor's close, including a repeat one.
     */
    private fun forget(hub: RoomHubSeam) {
        lock.withLock {
            if (rooms[hub.channelName] === hub) rooms.remove(hub.channelName)
        }
    }
}
