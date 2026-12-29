package us.tractat.kuilt.session.test

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamStateGate
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.session.FailureReason
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.session.FramesLost
import us.tractat.kuilt.session.Liveness
import us.tractat.kuilt.session.Member
import us.tractat.kuilt.session.MemberIdentity
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.ReconnectReason
import us.tractat.kuilt.session.ReservedRoomPrefix
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomFrame
import us.tractat.kuilt.session.RoomFramePrefix
import us.tractat.kuilt.session.SessionRole
import us.tractat.kuilt.session.partition.RoomId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The process-wide room counter shared by [FakeRoom]'s host default and [FakeRoomFactory.host].
 *
 * Atomic because a fake is not exempt from the multi-threaded-dispatcher rule, and process-wide (not
 * per-instance) because the collision this prevents is precisely *between* instances.
 */
private val fakeRoomSequence = atomic(0L)

/**
 * [FakeRoom]'s default per-member inbox depth, mirroring the value `SeamRoomFactory` defaults to.
 *
 * Its own constant because that one is internal to `:kuilt-session`: this module cannot read it, and a
 * fake that silently tracked it would drift the day it moved. A test that drives an overflow states the
 * depth it means via `FakeRoom(memberInboxCapacity = …)`.
 */
private const val FAKE_MEMBER_INBOX_CAPACITY = 64

/**
 * Mint a distinct [RoomId] for a host-shaped fake room — readable (it leads with [selfId]) but never
 * repeated, so no two fakes hand out one identity. See [FakeRoom]'s `initialRoomId` for why the
 * obvious `"<selfId>-room"` is the wrong default.
 */
internal fun mintFakeRoomId(selfId: PeerId): RoomId = RoomId("${selfId.value}-room-${fakeRoomSequence.getAndIncrement()}")

/**
 * A test double for [Room] with test-driver helpers for roster manipulation,
 * event delivery, and outgoing-frame inspection.
 *
 * Defaults make `FakeRoom()` a ready-to-use, host-role, empty-roster room
 * in one line:
 *
 * ```kotlin
 * val room = FakeRoom()
 * room.addMember(Member(PeerId("alice"), identity("alice"), DeviceKey.generate().id, Liveness.Connected))
 * room.deliver(PeerId("alice"), byteArrayOf(1, 2, 3))
 * val frame = room.incoming.first()
 * ```
 *
 * For wired two-room scenarios, prefer [fakeRoomPair] which cross-wires
 * broadcast delivery between two rooms.
 *
 * **Send semantics** (matching the [Room] contract):
 * - Before [leave], raw [broadcast] and [sendTo] refuse protocol-classified payloads with
 *   [ReservedRoomPrefix]. Channel views accept arbitrary payload bytes.
 * - [broadcast] and [sendTo] after [leave] are silent no-ops (matching the
 *   contract's behaviour after [MembershipEvent.HostLost]).
 *
 * **Stream semantics — a deliberate divergence from the real [Room].** The real
 * [Room] documents [events] and [incoming] as *hot, no-replay* streams (late
 * collectors miss history). For test ergonomics this double backs them with
 * bounded, backpressured channels instead, so `deliver(...)` followed by
 * `incoming.first()` works without racing a collector (capacity [DeliveryPolicy.DEFAULT_CAPACITY]).
 * [FakeChannelSeam.incoming] is backed by a [Spool] using [channelPolicy].
 * Two consequences a consumer should not encode as [Room] guarantees:
 * - frames/events emitted before collection are **buffered and replayed** here,
 *   whereas the real [Room] would drop them;
 * - [leave] **completes** [events]/[incoming] (channel close), whereas the real
 *   [Room] cancels its backing scope without completing the flows.
 *
 * [incomingFrom] is **not** a divergence: it follows the real room's per-admission contract. An inbox
 * opens when [addMember] admits a member and is fed by [deliver] only while that member is on the
 * roster; [removeMember] and [leave] complete its flow; a member with no current admission reads as an
 * empty, completed stream; an unclaimed overflow followed by a claim, and a claimed overflow, fail it
 * with [FramesLost]; a concurrent second collection throws.
 */
public class FakeRoom(
    override val selfId: PeerId = PeerId("self"),
    initialRole: SessionRole = SessionRole.Host,
    initialRoster: Set<Member> = emptySet(),
    public val channelPolicy: DeliveryPolicy = DeliveryPolicy.Reliable,
    /**
     * The [RoomId] this room reports, mirroring the shape a real room has: a host is born knowing
     * its room, a joiner is null until the host's `Welcome` admits it (#1594).
     *
     * Defaulted from [initialRole] so `FakeRoom()` and `FakeRoom(initialRole = Joiner)` both start
     * in the state their role really starts in. Pass an explicit value — or move it later with
     * [setRoomId] — whenever the test asserts on the id itself. It is **not** a constant: a fake
     * that could not express "no room id yet", or "this specific room id", would make every test
     * written against it pass without checking anything.
     *
     * The host default is **minted**, not derived from [selfId] alone. `"${'$'}{selfId.value}-room"`
     * is character-for-character the expression #1594 removed from production, and it collides on
     * exactly the same axis: two `FakeRoom(selfId = PeerId("host"))` — or two [fakeRoomPair] calls,
     * which default to that very id — would share one [RoomId] and quietly reproduce the bug inside
     * the double built to test around it.
     */
    initialRoomId: RoomId? = if (initialRole == SessionRole.Host) mintFakeRoomId(selfId) else null,
    /**
     * How many unread frames this fake holds per member for [incomingFrom], mirroring
     * `SeamRoomFactory(memberInboxCapacity = …)`. Its own default rather than the factory's, which is
     * internal to `:kuilt-session`; a test that drives an overflow should state the depth it means.
     *
     * **`0` holds nothing**, exactly as the real room: no inbox is opened for an admitted member, and
     * [incomingFrom] throws [IllegalStateException] instead of returning a stream. A fake that answered
     * that configuration with frames — or with a completion — is how a consumer's test goes green against
     * a room that would have refused it.
     */
    private val memberInboxCapacity: Int = FAKE_MEMBER_INBOX_CAPACITY,
) : Room {
    init {
        require(memberInboxCapacity >= 0) {
            "memberInboxCapacity must be >= 0, was $memberInboxCapacity: 0 holds nothing and any " +
                "positive depth is how many unread frames this fake holds per member"
        }
    }

    private val _role = MutableStateFlow(initialRole)
    override val role: StateFlow<SessionRole> = _role.asStateFlow()

    private val _roster = MutableStateFlow(initialRoster)
    override val roster: StateFlow<Set<Member>> = _roster.asStateFlow()

    private val _attestedPrincipals = MutableStateFlow<Map<PeerId, Principal>>(emptyMap())
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>> = _attestedPrincipals.asStateFlow()

    /** Test hook: set the attested-principals roster this fake room reports. */
    public fun setAttestedPrincipals(principals: Map<PeerId, Principal>) {
        _attestedPrincipals.value = principals
    }

    private val _localFabric = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)
    override val localFabric: StateFlow<FabricAvailability> = _localFabric.asStateFlow()

    /** [localFabric], as the room's channels say it. Written with it. */
    private val channelCapability = MutableStateFlow(
        TransportCapability(
            roles = emptySet(),
            availability = _localFabric.value,
            encrypted = Claim.No("a fake room carries nothing"),
            confirmsFlush = Claim.Yes,
            watchesPath = Claim.No("a fake room carries nothing"),
            reach = Reach.DIRECT,
            features = LinkFeatures.none("a fake room carries nothing"),
        ),
    )

    /**
     * The last [FabricAvailability] that *decided* something — [FabricAvailability.Available] or
     * [FabricAvailability.Unavailable], never [FabricAvailability.Unknown]. What
     * [setLocalFabric] measures an edge against, so a recovery that passes through `Unknown` still
     * emits [MembershipEvent.LocalFabricRestored], exactly as the real room does.
     */
    private var lastDecidedFabric: FabricAvailability = FabricAvailability.Available

    /**
     * Admitted roster as peer ids including self. Kept in sync with [_roster] by
     * [addMember] and [removeMember]. Used by [FakeChannelSeam.peers].
     */
    private val _rosterPeers = MutableStateFlow(Roster(selfId, initialRoster.mapTo(mutableSetOf()) { it.id }))

    /**
     * Seam state forwarded to channel views. [tearSeam] tears it to simulate a transport closure, and
     * [leave] tears it because a room that has left reads `Torn` on every view (#3129).
     *
     * A [SeamStateGate] because there are two writers, and whichever tears first must win: a leave
     * after a transport tear must not overwrite the reason the tear published.
     */
    private val seamGate = SeamStateGate(SeamState.Woven)

    private val eventsChannel = Channel<MembershipEvent>(
        capacity = DeliveryPolicy.DEFAULT_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val events: Flow<MembershipEvent> = eventsChannel.receiveAsFlow()

    private val incomingChannel = Channel<RoomFrame>(
        capacity = DeliveryPolicy.DEFAULT_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val incoming: Flow<RoomFrame> = incomingChannel.receiveAsFlow()

    /**
     * Per-member inboxes behind [incomingFrom], with the real room's contract rather than a buffered
     * stand-in (#2802): an inbox is opened when [addMember] admits a member, fed by [deliver] only for a
     * member on the roster, and closed — its collector completes — by [removeMember] and [leave]. A claim
     * after an unclaimed overflow and a claimed overflow both fail the flow with a
     * [FramesLost]; a second concurrent collection throws; a peer with no inbox reads as an empty,
     * completed stream.
     *
     * [FakeMemberInbox] is a copy of `:kuilt-session`'s internal `MemberInbox`, which this module cannot
     * see. Keep the two in step: a fake that is more forgiving than the room is how a consumer's test
     * goes green on a stream production would have failed.
     */
    private val memberInboxes = mutableMapOf<PeerId, FakeMemberInbox>()
    private val inboxLock = reentrantLock()

    override fun incomingFrom(member: PeerId): Flow<RoomFrame> {
        // The real room's refusal, not a fake-friendly empty stream: a room built to hold nothing has no
        // stream to hand back, and completion would read as "that admission ended".
        check(memberInboxCapacity > 0) {
            "incomingFrom(${member.value}) on a room built with memberInboxCapacity = 0, which holds no " +
                "per-member frames; read `incoming`, or build the room with a capacity"
        }
        // No current admission reads the same as one that has just ended: an empty, completed stream.
        return inboxLock.withLock { memberInboxes[member] }?.claim() ?: emptyFlow()
    }

    private class FakeMemberInbox(
        private val member: PeerId,
        private val capacity: Int,
    ) {
        private enum class State { Holding, Released, Claimed, Ended }

        private val lock = reentrantLock()

        // All guarded by [lock]; [wakeup] is only ever touched outside it.
        private val held = ArrayDeque<RoomFrame>()
        private var state = State.Holding
        private var dropped = 0L
        private var collecting = false
        // Whether the stream ends in loss rather than completion, and on which side of the claim — the
        // two fields FramesLost carries besides `dropped`, which is read when the reader reaches the end.
        private var endInLoss = false
        private var lostWhileClaimed = false
        private val wakeup = Channel<Unit>(Channel.CONFLATED)

        fun offer(frame: RoomFrame) {
            val wake = lock.withLock {
                when {
                    state == State.Released || state == State.Ended -> {
                        dropped++
                        false
                    }
                    held.size < capacity -> {
                        held.addLast(frame)
                        true
                    }
                    state == State.Claimed -> {
                        dropped++
                        state = State.Ended
                        endInLoss = true
                        lostWhileClaimed = true
                        true
                    }
                    else -> {
                        dropped += held.size + 1L
                        held.clear()
                        state = State.Released
                        endInLoss = true
                        lostWhileClaimed = false
                        false
                    }
                }
            }
            if (wake) wakeup.trySend(Unit)
        }

        fun claim(): Flow<RoomFrame> {
            lock.withLock {
                when (state) {
                    State.Holding -> state = State.Claimed
                    // Released: nothing is held and nothing will be, so the claimant reads the ended
                    // stream every other claim of this admission reads.
                    State.Released -> state = State.Ended
                    State.Claimed, State.Ended -> Unit
                }
            }
            return object : Flow<RoomFrame> {
                override suspend fun collect(collector: FlowCollector<RoomFrame>) {
                    lock.withLock {
                        check(!collecting) { "incomingFrom(${member.value}) is already being collected — it is single-collection" }
                        collecting = true
                    }
                    try {
                        while (true) {
                            // Before taking a frame, never between taking and handing it over.
                            currentCoroutineContext().ensureActive()
                            // One step under one lock, as MemberInbox.nextStep: taking the frame and deciding the
                            // stream has ended must see the same state, or a frame held between the two is lost.
                            var ended = false
                            var failure: FramesLost? = null
                            val frame = lock.withLock {
                                held.removeFirstOrNull().also {
                                    if (it == null && state == State.Ended) {
                                        ended = true
                                        // Built here, so `dropped` counts every frame lost by the time
                                        // the reader arrives — as MemberInbox.nextStep does.
                                        failure = if (endInLoss) FramesLost(member, dropped, lostWhileClaimed) else null
                                    }
                                }
                            }
                            when {
                                frame != null -> collector.emit(frame)
                                ended -> {
                                    failure?.let { throw it }
                                    return
                                }
                                else -> wakeup.receive()
                            }
                        }
                    } finally {
                        lock.withLock { collecting = false }
                    }
                }
            }
        }

        fun close() {
            // An admission that already lost frames keeps that verdict: ending it here does not turn a
            // loss into a clean completion, because `endInLoss` is what the collect loop reads.
            lock.withLock { state = State.Ended }
            wakeup.trySend(Unit)
        }
    }

    private val _roomId = MutableStateFlow(initialRoomId)
    override val roomId: StateFlow<RoomId?> = _roomId.asStateFlow()

    /**
     * Test hook: set (or clear) the [RoomId] this room reports.
     *
     * The driver for the one transition a real room makes — a joiner learning the host's room id on
     * admission. `null` puts it back in the not-yet-admitted state.
     */
    public fun setRoomId(roomId: RoomId?) {
        _roomId.value = roomId
    }

    private val _hostId = MutableStateFlow(selfId.takeIf { initialRole == SessionRole.Host })
    override val hostId: StateFlow<PeerId?> = _hostId.asStateFlow()

    /**
     * Test hook: set (or clear) the host this room reports.
     *
     * A host-role fake starts out naming itself, and a joiner-role fake naming nobody, as real rooms do. This drives
     * the one move a real joiner's room makes, on admission; `null` puts it back before that.
     */
    public fun setHostId(hostId: PeerId?) {
        _hostId.value = hostId
    }

    private val _broadcasts = mutableListOf<ByteArray>()
    private val _directed = mutableListOf<Pair<PeerId, ByteArray>>()
    /**
     * The leave-once latch. Atomic rather than a plain `var` (#2328): a fake is what a consumer's
     * own concurrency is measured against, so a permissive one is how a defect stops being visible
     * to every suite built on it. `compareAndSet` in [leave] also stops two callers both closing
     * the channels and both running the body.
     */
    private val left = atomic(false)

    /** Channel views keyed by channel id. Created on demand and cached via [channel]. */
    private val channelViews = mutableMapOf<String, Seam>()

    /** Accepted raw and channel broadcast payloads, in call order, each copied as it was sent. */
    public val broadcasts: List<ByteArray> get() = _broadcasts.toList()

    /** Accepted raw and channel (peer, payload) pairs, in call order, each payload copied as it was sent. */
    public val directed: List<Pair<PeerId, ByteArray>> get() = _directed.toList()

    /**
     * Optional hook invoked after [broadcast] is recorded (and the left-check passes).
     * Used internally by [fakeRoomPair] to cross-wire delivery. Not part of the public API.
     */
    internal var onBroadcast: (suspend (ByteArray) -> Unit)? = null

    // ── Room interface ────────────────────────────────────────────────────────

    override suspend fun broadcast(bytes: ByteArray) {
        if (left.value) return
        refuseReservedPrefix(bytes)
        recordBroadcast(bytes)
    }

    override suspend fun sendTo(peer: PeerId, bytes: ByteArray) {
        if (left.value) return
        refuseReservedPrefix(bytes)
        recordSendTo(peer, bytes)
    }

    private fun refuseReservedPrefix(bytes: ByteArray) {
        val prefix = RoomFramePrefix.entries.firstOrNull { it.classifies(bytes) } ?: return
        throw ReservedRoomPrefix(prefix)
    }

    // Channels do not add framing in this fake, so record their arbitrary bytes without applying
    // the raw Room prefix guard. Keep the terminal no-op and delivery hook shared with raw sends.
    private suspend fun recordBroadcast(bytes: ByteArray) {
        if (left.value) return
        val sent = bytes.copyOf()
        _broadcasts.add(sent)
        onBroadcast?.invoke(sent)
    }

    private fun recordSendTo(peer: PeerId, bytes: ByteArray) {
        if (left.value) return
        _directed.add(peer to bytes.copyOf())
    }

    /**
     * What [flush] answers while this room is live. Defaults to [FlushOutcome.Drained], since this fake
     * records a send before returning and holds no queue. Set it to drive a consumer's other paths, in
     * particular the [FlushOutcome.TimedOut] and [FlushOutcome.Unsupported] arms a real fabric reaches.
     */
    public var flushOutcome: FlushOutcome = FlushOutcome.Drained

    /** A room that has left answers [FlushOutcome.Failed], as the real room does. */
    override suspend fun flush(timeout: Duration): FlushOutcome =
        if (left.value) FlushOutcome.Failed(IllegalStateException("this room has left")) else flushOutcome

    override suspend fun leave(reason: LeaveReason) {
        if (!left.compareAndSet(expect = false, update = true)) return
        eventsChannel.close()
        incomingChannel.close()
        // A terminal room lists nobody, and says so before its readers complete, as the real room does.
        _roster.value = emptySet()
        _rosterPeers.value = Roster(selfId)
        inboxLock.withLock { memberInboxes.values.toList().also { memberInboxes.clear() } }.forEach { it.close() }
        // Last, as the real room closes its seam last: a reader woken by the Torn already reads the
        // empty roster. The reason maps as the real room maps it.
        seamGate.tear(
            when (reason) {
                is LeaveReason.Error -> CloseReason.Error(RuntimeException(reason.message))
                is LeaveReason.Normal, is LeaveReason.PartitionExpired, is LeaveReason.Superseded, is LeaveReason.Unobserved,
                -> CloseReason.Normal
            },
        )
    }

    // ── Test-driver helpers ───────────────────────────────────────────────────

    /**
     * Add [member] to the roster and emit [MembershipEvent.Joined].
     *
     * ```kotlin
     * room.addMember(Member(PeerId("alice"), identity("alice"), DeviceKey.generate().id, Liveness.Connected))
     * ```
     */
    public suspend fun addMember(member: Member) {
        require(member.id != selfId) { "roster must not include selfId ($selfId); see Room.roster" }
        // A room that has left admits nobody — the real room's addToRoster refuses once it is terminal —
        // so a late addMember changes nothing: no roster entry, no inbox, no Joined.
        if (left.value) return
        // No inbox at all when this fake holds nothing, as the real room's addToRoster does.
        if (memberInboxCapacity > 0) {
            inboxLock.withLock { memberInboxes.getOrPut(member.id) { FakeMemberInbox(member.id, memberInboxCapacity) } }
        }
        _roster.update { it + member }
        _rosterPeers.update { Roster(selfId, it.others + member.id) }
        eventsChannel.send(MembershipEvent.Joined(member))
    }

    /**
     * Remove the member with [peerId] from the roster and emit [MembershipEvent.Left].
     * No-op if the peer is not in the roster.
     */
    public suspend fun removeMember(peerId: PeerId, reason: LeaveReason = LeaveReason.Normal) {
        val endedInbox = inboxLock.withLock { memberInboxes.remove(peerId) }
        _roster.update { roster -> roster.filterNot { it.id == peerId }.toSet() }
        _rosterPeers.update { Roster(selfId, it.others - peerId) }
        // After the roster, as the real room does, so a reader that sees its flow complete already sees
        // the member gone. Before the Left send, unlike the real room: that send suspends once a test has
        // left `events` undrained past its capacity, and closing after it would leave the reader waiting on
        // that test. So a reader of this fake can complete before its Left is received on `events`.
        endedInbox?.close()
        eventsChannel.send(MembershipEvent.Left(peerId, reason))
    }

    /**
     * Flip the named member's [Liveness] to [Liveness.Partitioned] and emit
     * [MembershipEvent.Partitioned].
     *
     * [windowExpiresAt] defaults to one minute past [at] — an arbitrary but non-null stand-in,
     * since [Liveness.Partitioned] carries a real deadline in production. Pass an explicit value
     * when a test asserts on the countdown. It is the **last** parameter so existing positional
     * `partition(peerId, at, reason)` call sites keep compiling.
     *
     * The event's [MembershipEvent.Partitioned.localFabric] tag is this fake's **current** level, so
     * a test that drives [setLocalFabric] first gets the same precedence signal a real room would
     * (#1712): drop our own fabric, then partition a peer, and the event says the silence is not
     * evidence about that peer.
     */
    public suspend fun partition(
        peerId: PeerId,
        at: Instant,
        reason: ReconnectReason = ReconnectReason.LinkTimeout,
        windowExpiresAt: Instant = at + 1.minutes,
    ) {
        updateLiveness(peerId, Liveness.Partitioned(since = at, windowExpiresAt = windowExpiresAt))
        eventsChannel.send(MembershipEvent.Partitioned(peerId, at, reason, localFabric = _localFabric.value))
    }

    /**
     * Flip the named member's [Liveness] back to [Liveness.Connected] and emit
     * [MembershipEvent.Recovered].
     */
    public suspend fun recover(peerId: PeerId, at: Instant) {
        updateLiveness(peerId, Liveness.Connected)
        eventsChannel.send(MembershipEvent.Recovered(peerId, at))
    }

    /**
     * Emit [MembershipEvent.WindowOpened] (host-side signal that a joiner's
     * reconnect window has opened, expiring at [expiresAt]).
     */
    public suspend fun openWindow(peerId: PeerId, expiresAt: Instant) {
        eventsChannel.send(MembershipEvent.WindowOpened(peerId, expiresAt))
    }

    /**
     * Emit [MembershipEvent.Resumed] for [peerId] (a partitioned joiner has
     * reconnected within the window).
     */
    public suspend fun emitResumed(peerId: PeerId) {
        eventsChannel.send(MembershipEvent.Resumed(peerId))
    }

    /**
     * Emit [MembershipEvent.HostLost] (terminal event on a joiner's room), then [leave], as the real
     * room does. After this, [broadcast] and [sendTo] become silent no-ops per the contract, the roster
     * is empty and every [incomingFrom] flow has completed. A no-op on a room that has already left.
     *
     * Tagged with this fake's **current** [Room.localFabric], as [partition] is — so a test can
     * reproduce #1712's headline case (our own radio died, so "the host is gone" is not a claim
     * about the host) by calling [setLocalFabric] with [FabricAvailability.Unavailable] first.
     */
    public suspend fun hostLost(at: Instant, reason: FailureReason = FailureReason.WindowExpired) {
        if (left.value) return
        eventsChannel.send(MembershipEvent.HostLost(at, reason, localFabric = _localFabric.value))
        leave(LeaveReason.Error("host lost"))
    }

    /**
     * Drive this fake's own self-reachability ([Room.localFabric]), emitting the matching edge.
     *
     * Starts at [FabricAvailability.Available] so existing tests are unaffected — a fake is exactly
     * the thing that *can* tell, so it does not sit at [FabricAvailability.Unknown] the way a real
     * fabric with no path observer does.
     *
     * Mirrors the real room's rule: an edge only on a transition into [FabricAvailability.Available]
     * or [FabricAvailability.Unavailable]; [FabricAvailability.Unknown] is level-only, because
     * "we stopped being able to tell" is neither a loss nor a recovery. Recovery **through**
     * `Unknown` still restores — the last *decided* level is what a `Restored` is measured against,
     * not the immediately preceding one.
     *
     * No-op when [availability] already equals the current level.
     */
    public suspend fun setLocalFabric(availability: FabricAvailability, at: Instant) {
        val previous = _localFabric.value
        if (previous == availability) return
        _localFabric.value = availability
        channelCapability.update { it.copy(availability = availability) }
        when (availability) {
            is FabricAvailability.Unavailable -> {
                if (lastDecidedFabric !is FabricAvailability.Unavailable) {
                    lastDecidedFabric = availability
                    eventsChannel.send(MembershipEvent.LocalFabricLost(at, availability.reason))
                }
            }

            is FabricAvailability.Available -> {
                val restored = lastDecidedFabric is FabricAvailability.Unavailable
                lastDecidedFabric = availability
                if (restored) eventsChannel.send(MembershipEvent.LocalFabricRestored(at))
            }

            is FabricAvailability.Unknown -> Unit
        }
    }

    /**
     * Push [payload] from [from] into [incoming] as a [RoomFrame].
     * [payload] is copied, so a later change to the caller's array does not reach the frame.
     *
     * ```kotlin
     * room.deliver(PeerId("alice"), byteArrayOf(1, 2, 3))
     * val frame = room.incoming.first()   // RoomFrame(sender=PeerId("alice"), payload=[1,2,3])
     * ```
     */
    public suspend fun deliver(from: PeerId, payload: ByteArray) {
        val frame = RoomFrame(sender = from, payload = payload.copyOf())
        incomingChannel.send(frame)
        inboxLock.withLock { memberInboxes[from] }?.offer(frame)
    }

    /**
     * Push a raw [MembershipEvent] onto the events channel.
     * Useful for events not covered by the named helpers.
     */
    public suspend fun emit(event: MembershipEvent) {
        eventsChannel.send(event)
    }

    /** Transition [role] to [newRole]. */
    public fun setRole(newRole: SessionRole) {
        _role.value = newRole
    }

    // ── channel ───────────────────────────────────────────────────────────────

    /**
     * Returns a [Seam] view scoped to channel [id], backed by [_rosterPeers] for
     * admit-gated peer visibility and a bounded [Spool] for test-driver frame
     * delivery via [FakeChannelSeam.deliver].
     *
     * Idempotent: the same [Seam] instance is returned for each distinct [id].
     */
    override fun channel(id: String): Seam = channelViews.getOrPut(id) { FakeChannelSeam(id) }

    /**
     * Transition the seam state to [SeamState.Torn]. Channel views forward their state from this
     * room's seam, so tearing the seam winds down any [us.tractat.kuilt.crdt.replicator.Quilter]
     * subscribed to the channel. A no-op once the seam is torn, by this or by [leave]: the first
     * reason stands.
     */
    public fun tearSeam(reason: CloseReason = CloseReason.Normal) {
        seamGate.tear(reason)
    }

    /**
     * Returns the [FakeChannelSeam] for [id] if it has been created, or null otherwise.
     *
     * Useful in tests that need to deliver frames into a channel before the production
     * code under test calls [channel].
     */
    public fun channelOrNull(id: String): FakeChannelSeam? = channelViews[id] as? FakeChannelSeam

    // ── Internal helpers ──────────────────────────────────────────────────────

    private fun updateLiveness(peerId: PeerId, liveness: Liveness) {
        _roster.update { roster ->
            roster.map { member ->
                if (member.id == peerId) member.copy(liveness = liveness) else member
            }.toSet()
        }
    }

    /**
     * A [Seam] view returned by [FakeRoom.channel].
     *
     * - `peers` reflects the admitted roster (+ self) via [_rosterPeers].
     * - `incoming` is driven by test-driver [deliver] calls, buffered via a
     *   bounded [Spool] (policy from [FakeRoom.channelPolicy]).
     * - `broadcast`/`sendTo` record arbitrary payloads through the room's private recording helpers,
     *   bypassing raw-send prefix refusal (no channel framing added — the fake is not a protocol layer).
     * - `state` forwards the room's seam state, which [tearSeam] and [leave] tear. After that a send throws [SeamTorn],
     *   and is not recorded.
     * - `close` is a no-op — the [FakeRoom] owns the lifecycle.
     */
    public inner class FakeChannelSeam(public val id: String) : Seam {
        override val selfId: PeerId get() = this@FakeRoom.selfId
        override val peers: StateFlow<Roster> get() = _rosterPeers.asStateFlow()
        override val state: StateFlow<SeamState> get() = seamGate.state
        override val capability: StateFlow<TransportCapability> get() = channelCapability.asStateFlow()

        private val spool = Spool<Swatch>(channelPolicy)
        override val incoming: Flow<Swatch> = spool.incoming

        override suspend fun broadcast(payload: ByteArray) {
            refuseIfTorn()
            recordBroadcast(payload)
        }

        /**
         * Refused for `selfId` (#2428), then recorded. The raw `Room.sendTo` contract
         * carries no such refusal — the real [us.tractat.kuilt.session.RoomChannel] is guarded at
         * exactly this position for exactly that reason, and a fake that accepts what the real
         * channel refuses is how a consumer test goes green on a call production would reject.
         */
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            refuseIfTorn()
            require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
            recordSendTo(peer, payload)
        }

        private fun refuseIfTorn() {
            if (state.value is SeamState.Torn) throw SeamTorn("the seam under the room of $selfId is torn")
        }

        /** Cannot tell: the test hands each frame over whole, so there is never a part of one that has come. */
        override fun arrivedFrom(peer: PeerId): Long? = null

        /** The room's answer ([FakeRoom.flushOutcome]), as with a real room's channel. */
        override suspend fun flush(timeout: Duration): FlushOutcome = this@FakeRoom.flush(timeout)

        /** No-op — [FakeRoom] owns the lifecycle. */
        override suspend fun close(reason: CloseReason): Unit = Unit

        /** Push a copy of [payload] from [sender] into this channel's [incoming]. */
        public suspend fun deliver(sender: PeerId, payload: ByteArray) {
            spool.deliver(Swatch(payload = payload.copyOf(), sender = sender, sequence = 0L))
        }
    }
}
