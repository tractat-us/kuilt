package us.tractat.kuilt.session.election

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamCollapsedException
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.raceCollapse
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.session.PerPeerSeam
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomDevice
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.AdoptRole
import us.tractat.kuilt.session.admit.HostAdmission
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.election.SeamElectionLobby")

/**
 * Internal abort signal for the member path: the peer that was hosting left, and [roster] (the peer
 * set at that instant) still holds co-members, so this is a **promotion**, not a collapse. Never
 * escapes [SeamElectionLobby.awaitRoom] — it is converted to [ElectionOutcome.BecameHost] there. It
 * exists only because [SeamElectionLobby.guardElection] aborts its body by completing exceptionally.
 */
private class PromotedToHostSignal(val roster: Set<PeerId>) :
    Exception("promoted to host mid-election: roster=${roster.map { it.value }}")

/**
 * [Seam]-backed [ElectionLobby]. Owns the woven mesh [seam] until a [Room] adopts it.
 *
 * A single collector drains [Seam.incoming], decoding [LobbyMessage]s and republishing them on
 * [lobbyMessages] for [start] to consume, and latching each host's newest round frame in [hostRounds]
 * for [awaitRoom]. At adopt time that collector is cancelled and
 * joined BEFORE [SeamRoomFactory.adopt] starts the room's own collector — preserving the
 * single-collection `incoming` contract (ADR-034).
 *
 * **A peer invites an answer only once the collector that will read it owns the seam.** The frame that
 * opens a room's conversation is the host's `Commit`, which a member answers with the one `Hello` it sends
 * to be admitted, so [start] adopts first and commits after ([commitTo]). A `Hello` the lobby's collector could
 * still take, or could still be holding when it is cancelled, is a member nobody admits (#4331). The
 * member's side is in order for the same reason: it adopts first, and its room says `Hello` after.
 *
 * That collector also answers every heartbeat ping (see [answerPing]), so a peer's detector reads this
 * lobby as alive for as long as it is, whichever role it is in and however long its user takes to act.
 *
 * [actAs] is who this device speaks as, read once from the factory's provider when the lobby is made,
 * before the election decides its role: [start] hosts as it, and [awaitRoom] joins as it.
 *
 * [priority] is this peer's election priority. The lobby tells every peer it sees (see [announce]) and
 * records the first priority each peer tells it in [priorities]; [host] and every role check in here
 * elect over the two with [electHost]. A peer that never announces counts as 0, so a build from before
 * the priority, which elects by peer id alone, agrees with this one whenever every priority is 0. When
 * one is not, the two can name different hosts, and neither can commit: a host needs every member's
 * acknowledgement, and each peer acknowledges only the host it elects. So a nonzero priority in a room
 * with a v9 peer elects nobody until that peer leaves. It never splits the room.
 */
internal class SeamElectionLobby(
    private val seam: Seam,
    private val factory: SeamRoomFactory,
    private val scope: CoroutineScope,
    private val clock: () -> Instant,
    private val roomKey: String?,
    private val actAs: ActAs,
    private val priority: Int,
    private val freezeTimeout: Duration = 10.seconds,
    private val commitTimeout: Duration = 10.seconds,
) : ElectionLobby {

    override val selfId: PeerId = seam.selfId

    // Seam.peers already includes selfId (documented invariant) — no ∪ {self} needed.
    override val peers: StateFlow<Set<PeerId>> = seam.peers

    // Lobby-scoped history, not per-call: recorded from lobby construction, which is strictly before
    // the app reads `host.value` and picks start() vs awaitRoom(). A host that leaves inside that
    // window is therefore still counted, and awaitRoom can still report BecameHost.
    private val everHadCoMembers = MutableStateFlow(false)
    private val everSawAnotherHost = MutableStateFlow(false)

    init {
        require(priority >= 0) { "an election priority is never negative, got $priority" }
    }

    // Each present peer's first announced priority, this peer's own from the start. First wins while a
    // peer stays, so a value only ever replaces the 0 a silent peer counted as, and is never lowered;
    // [onRosterChange] forgets a peer that leaves. Written with `update`, an atomic compare-and-set,
    // and read from anywhere.
    private val _priorities = MutableStateFlow(mapOf(selfId to priority))
    override val priorities: StateFlow<Map<PeerId, Int>> = _priorities.asStateFlow()

    /** The host over [roster] and the priorities heard so far. Every role check elects through this. */
    private fun elect(roster: Set<PeerId>): PeerId = electHost(roster, _priorities.value)

    /** Latch the two history bits [hostLeftSignal] needs. Monotone; safe to call from any emission. */
    private fun recordLobbyHistory(roster: Set<PeerId>, heard: Map<PeerId, Int>) {
        if (roster.size > 1) everHadCoMembers.value = true
        if (electHost(roster, heard) != selfId) everSawAnotherHost.value = true
    }

    override val host: StateFlow<PeerId> =
        combine(seam.peers, _priorities) { roster, heard -> roster to heard }
            // Piggyback on the eager collector `stateIn` already runs for the lobby's whole life,
            // rather than adding a second one with its own teardown.
            .onEach { (roster, heard) -> recordLobbyHistory(roster, heard) }
            .map { (roster, heard) -> electHost(roster, heard) }
            .stateIn(scope, SharingStarted.Eagerly, electHost(seam.peers.value, _priorities.value))

    override val state: StateFlow<SeamState> = seam.state

    private val _lobbyMessages = MutableSharedFlow<Pair<PeerId, LobbyMessage>>(extraBufferCapacity = 64)
    private val lobbyMessages: SharedFlow<Pair<PeerId, LobbyMessage>> = _lobbyMessages.asSharedFlow()

    // Every inbound swatch is re-emitted here so per-co-elector [HeartbeatPartitionDetector]s (via
    // [PerPeerSeam]) can observe ping/pong + application traffic without contending for the
    // single-consumer [Seam.incoming] channel. Mirrors [SeamRoom]'s rawIncoming fan-out; the single
    // collector below preserves single-collection (ADR-034). Heartbeat frames fall out of
    // [_lobbyMessages] for free — [LobbyMessage.decode] returns null for them.
    private val rawIncoming = MutableSharedFlow<Swatch>(extraBufferCapacity = 256)

    private val adoptMutex = Mutex()
    private var adopted = false

    // True from the host's room opening until [start] is about to return it. [leave] still closes the seam
    // then, because nobody else can reach the room. Read and written under [adoptMutex].
    private var roomUnreturned = false
    private var epoch: Long = 0L

    // Peers with a pong on its way, and whether this lobby still answers at all. Declared above
    // [collectorJob], whose launch can run on a real dispatcher before this class finishes initializing.
    private val pongsInFlight = MutableStateFlow<Set<PeerId>>(emptySet())
    private val answersPings = MutableStateFlow(true)

    // The peers this lobby has told its priority on sight, and those whose first announcement it has
    // answered. Declared above [collectorJob] for the same reason as [pongsInFlight].
    private val announcedTo = MutableStateFlow<Set<PeerId>>(emptySet())
    private val answered = MutableStateFlow<Set<PeerId>>(emptySet())

    // Each peer's newest round frame (`Freeze`, `Commit` or `Reopen`), keyed by sender. Its invariant:
    // an entry is the last round frame its sender sent this lobby, so it IS that host's current round,
    // because a seam delivers one sender's frames in send order. Newest by arrival rather than by
    // highest epoch: epochs count per host lobby, and a peer that relaunches under the same id restarts
    // at 1, and its first round frame then replaces its old one. The member path reads this instead of
    // the replay-0 [lobbyMessages], so a `Freeze` that landed before `awaitRoom` (#4252) or a
    // `Reopen`/`Commit` that landed before it looked is still there. Written by the collector alone,
    // with `update`, an atomic compare-and-set.
    //
    // Never forgotten on leave, unlike [_priorities]. A `Commit` latched just before its host drops
    // out of `peers` for a moment must still be there when the member's commit wait reads it, and a
    // frame that arrives before its sender is in `peers` must not be erased by the roster catching up.
    // A gone host's `Freeze` is never acked while it is gone: the member takes a `Freeze` only from the
    // elected host, who comes from the live roster. It reads a gone host's entry only for the `Commit`
    // of the round it acked, which that host sent only once every member of the round, this one
    // included, had acked. A host that returns under the same id is elected again with its old entry
    // until its next round frame replaces it, so a member can ack that old `Freeze` once; the ack
    // names the old epoch. Whether the host has gone for good is [hostLeftSignal]'s and
    // [hostLostSignal]'s call, not this map's.
    // Declared above [collectorJob] for the same reason as [pongsInFlight].
    private val hostRounds = MutableStateFlow<Map<PeerId, LobbyMessage>>(emptyMap())

    // Held by whoever may read [Seam.incoming]: the lobby while it reads, [adoptRoom] while the room opens.
    // Declared above [collectorJob] for the same reason as [pongsInFlight].
    private val reading = Mutex()

    // Replaced only by [adoptRoom], when no room opened. Read and written under [adoptMutex].
    private var collectorJob: Job = scope.launch { collectLobby() }

    /**
     * Read the seam as a lobby until cancelled, once the last reading has ended: [Seam.incoming] has one
     * collector.
     *
     * A reading marks its sends before it launches them, and it may have been cancelled between the two,
     * so a mark can stand for a pong or an announcement that never went out. Each reading starts with
     * none: a mark that stayed would leave that peer's pings unanswered for good.
     */
    private suspend fun collectLobby() = reading.withLock {
        pongsInFlight.value = emptySet()
        announcedTo.value = emptySet()
        answered.value = emptySet()
        readSeam()
    }

    private suspend fun readSeam() = coroutineScope {
        // A child of the collector, so it ends with it at adoption and at [leave].
        launch { seam.peers.collect { onRosterChange() } }
        seam.incoming.collect { swatch ->
            rawIncoming.emit(swatch)
            val sender = swatch.sender ?: return@collect
            if (swatch.decodeToString().startsWith(HeartbeatPartitionDetector.PING_PREFIX)) {
                answerPing(sender)
                return@collect
            }
            val msg = LobbyMessage.decode(swatch.toByteArray()) ?: return@collect
            if (msg is LobbyMessage.Priority) {
                hearPriority(sender, msg.priority)
                return@collect
            }
            latchRound(sender, msg)
            _lobbyMessages.emit(sender to msg)
        }
    }

    /**
     * Forget every peer that has left, then tell each peer present and not yet told this lobby's
     * priority. A peer that leaves and comes back under the same id, as a relaunched app does once its
     * peer id is derived, is a new lobby with a priority of its own: forgetting it on the way out is
     * what lets this lobby record that priority, answer its first announcement, and tell it this
     * lobby's again on the way back in.
     *
     * Reads the live roster rather than the emitted one, so an emission handled late cannot forget a
     * peer that is already back. A leave and a return between two emissions are conflated into none,
     * and nothing is forgotten; a peer gone that briefly keeps the priority it had.
     */
    private fun CoroutineScope.onRosterChange() {
        val present = seam.peers.value
        answered.update { it intersect present }
        _priorities.update { heard -> heard.filterKeys { it == selfId || it in present } }
        val told = announcedTo.getAndUpdate { present - selfId }
        (present - selfId - told).sortedBy { it.value }.forEach { announce(it) }
    }

    /**
     * Record [sender]'s first priority, and answer that first one with this lobby's own: an
     * announcement sent on sight can reach a peer whose lobby is not listening yet, and the answer
     * covers it. Later announcements from the same peer change nothing and get no answer while it
     * stays, so two lobbies exchange at most two frames each way per stay ([onRosterChange] forgets a
     * peer that leaves), and as many again when a lobby reads its seam again ([collectLobby]).
     */
    private fun CoroutineScope.hearPriority(sender: PeerId, heard: Int) {
        if (sender == selfId) return
        _priorities.update { if (sender in it) it else it + (sender to heard) }
        if (sender in answered.getAndUpdate { it + sender }) return
        announce(sender)
    }

    /**
     * Record [msg] as [sender]'s current round in [hostRounds] if it is a round frame. A `Freeze` or
     * `Commit` naming a host other than its sender is not that sender's round and is skipped, as the
     * member path has always skipped it. Runs before the frame is republished on [lobbyMessages].
     */
    private fun latchRound(sender: PeerId, msg: LobbyMessage) {
        val round = when (msg) {
            is LobbyMessage.Freeze -> msg.takeIf { it.hostId == sender.value }
            is LobbyMessage.Commit -> msg.takeIf { it.hostId == sender.value }
            is LobbyMessage.Reopen -> msg
            is LobbyMessage.FreezeAck, is LobbyMessage.Priority -> null
        } ?: return
        hostRounds.update { it + (sender to round) }
    }

    /**
     * Send this lobby's priority to [peer], off the collector's path for the reason [answerPing] gives:
     * a send can stall on a wedged link, and the collector carries `Freeze` and `Commit`.
     */
    private fun CoroutineScope.announce(peer: PeerId) {
        launch {
            runCatchingCancellable { seam.sendTo(peer, LobbyMessage.encode(LobbyMessage.Priority(priority))) }
                .onFailure { logger.debug { "lobby.priority.failed self=${selfId.value} to=${peer.value}: $it" } }
        }
    }

    /**
     * Answers a heartbeat ping whatever this lobby is doing. Without this only a running detector
     * answers, and a host creates its detectors inside [start], so a host waiting for its user's Start
     * tap read as dead to every member waiting on it (#2995). The answer comes from the lobby itself,
     * so a host that really is gone still reads as gone.
     *
     * An answer proves this lobby is open, not that anyone is taking part. So a lobby whose election
     * collapsed stops answering (see [stopAnsweringPings]), and a peer that collapsed with it is released
     * rather than kept waiting. An app that walks away by any other route has to call [leave].
     *
     * Launched as a child of the collector so it ends with the lobby's collector at adoption, and off
     * the collector's own path because [Seam.sendTo] can stall on a wedged link, and that collector is
     * what carries `Freeze` and `Commit`. One send per peer at a time: a pong is only evidence of life,
     * so one already on its way is as good as a second, and a wedged peer cannot grow a queue of them.
     *
     * A peer with a detector running here also gets that detector's own pong. That is harmless, since a
     * detector counts inbound frames rather than pongs, and tracking it would cost more than the frame.
     * That detector sends its pong inline, though, so a wedged link can still park its collection, and
     * [rawIncoming] can then back up into the collector. This path is only clear of that for a peer
     * with no detector running here.
     */
    private fun CoroutineScope.answerPing(sender: PeerId) {
        if (!answersPings.value) return
        if (sender in pongsInFlight.getAndUpdate { it + sender }) return
        launch {
            try {
                runCatchingCancellable { seam.sendTo(sender, PONG) }
                    .onFailure { logger.debug { "lobby.pong.failed self=${selfId.value} to=${sender.value}: $it" } }
            } finally {
                pongsInFlight.update { it - sender }
            }
        }
    }

    override suspend fun start(memberName: String?, admission: HostAdmission): Room {
        // Host collapse (the transport-tear watcher in guardElection handles a fabric that latches Torn;
        // this function itself handles the membership-drain case where the seam stays Woven).
        answersPings.value = true
        val role = AdoptRole.Host(admission)
        return try {
            // The freeze round runs INSIDE guardElection (collapse-abortable); adoption runs OUTSIDE it
            // (finding #1) so a collapse signal cannot cancel adoptRoom mid-commit and wedge the lobby.
            // Host monitors the current members (roster - self) for the silent-but-present collapse (#1480).
            val agreed = guardElection(collapseSignals = listOf(membersLostSignal())) {
                runHostElection(role)
            }
            adoptOnceDecided { reweave ->
                factory.adoptHost(seam, role, memberName = memberName, roomKey = roomKey, reweave = reweave, device = agreed.device)
                    .also { roomUnreturned = true }
            }.also { room -> commitTo(room, agreed.epoch) }
        } catch (e: LobbyTornException) {
            stopAnsweringPings()
            throw e
        } catch (e: Throwable) {
            logger.debug { "lobby.start.exit self=${selfId.value} threw=${e::class.simpleName}: ${e.message}" }
            throw e
        }
    }

    /**
     * This lobby's election collapsed, so it has stopped taking part: answering would keep a peer that
     * is still watching it waiting on nobody. The KDoc on [ElectionOutcome.Torn] sends the app to a fresh
     * lobby, and this covers one that does not [leave] this one first. Calling [start] or [awaitRoom]
     * here again answers again.
     */
    private fun stopAnsweringPings() {
        answersPings.value = false
    }

    /**
     * Run the host freeze round until every member has acknowledged one, and return that round and the
     * device its room will speak as. Adoption, and the `Commit` that follows it, are the caller's job.
     */
    private suspend fun runHostElection(role: AdoptRole.Host): AgreedRound {
        // Read elect(peers.value) rather than `host.value`: `host` is a stateIn-derived view of
        // the same roster and is at least one collector hop behind it, so a peer that has just been
        // told it was promoted (hostLeftSignal decides from `peers`) would otherwise race its own
        // documented BecameHost recovery and get NotElectedHostException.
        if (elect(peers.value) != selfId) {
            throw NotElectedHostException("not the elected host: host=${elect(peers.value)}, self=$selfId")
        }
        var everHadMembers = (peers.value - selfId).isNotEmpty()
        // Read before the round, not at adoption: the members watch this lobby's heartbeat until `Commit`,
        // and a slow key store would leave their pings unanswered once the lobby's reader has stopped.
        // The round below then agrees on whoever is still here.
        val device = factory.hostingDevice(role, actAs)
        while (true) {
            // Re-check role each attempt: a lower-id peer, or a higher priority, may have appeared
            // between retries.
            if (elect(peers.value) != selfId) {
                throw NotElectedHostException(
                    "lost host election mid-start: host=${elect(peers.value)}, self=$selfId",
                )
            }
            val roster = peers.value
            val members = roster - selfId
            // Membership-drain abort (#1466 host path): if we were electing with members and the roster
            // has since collapsed to just us, surface a retryable signal instead of silently committing a
            // solo room. A host that started alone (never had members) still commits immediately below.
            if (members.isEmpty() && everHadMembers) {
                throw LobbyTornException(collapseReason())
            }
            if (members.isNotEmpty()) everHadMembers = true
            val myEpoch = ++epoch

            // awaitUnanimousAck subscribes to lobbyMessages BEFORE it broadcasts the Freeze, so a
            // FreezeAck landing in the replay-0 gap between broadcast and subscribe is never lost.
            val committed = withTimeoutOrNull(freezeTimeout) { awaitUnanimousAck(roster, members, myEpoch) } ?: false
            logger.info { "lobby.freeze-round self=${selfId.value} epoch=$myEpoch members=${members.map { it.value }} committed=$committed" }
            if (committed) return AgreedRound(myEpoch, device)
            // Aborted (membership changed, lost host, or timed out): reopen and retry.
            runCatchingCancellable { seam.broadcast(LobbyMessage.encode(LobbyMessage.Reopen(myEpoch))) }
        }
    }

    /** The round every member acknowledged, and the [device] the host read before it. */
    private class AgreedRound(val epoch: Long, val device: RoomDevice)

    /**
     * Tell the members of round [agreed] to adopt, now that [room] owns the seam and will read what they
     * answer. Every member has acknowledged, so a broadcast that fails or stalls past [commitTimeout]
     * does not undo the room. It can leave the room without the members it missed: a room answers pings
     * only from members it admitted, so each of them hears nothing and ends as [ElectionOutcome.Torn]
     * within its heartbeat's limit. #4334 covers that.
     *
     * [start] has not returned [room] yet, so if this does not complete nobody else can close it: it is
     * left here, which closes the seam. A [leave] meanwhile tears the seam, which ends this.
     */
    private suspend fun commitTo(room: Room, agreed: Long) {
        var handedOver = false
        try {
            withTimeoutOrNull(commitTimeout) {
                guardElection(collapseSignals = emptyList()) {
                    runCatchingCancellable { seam.broadcast(LobbyMessage.encode(LobbyMessage.Commit(selfId.value, agreed))) }
                        .onFailure { logger.info { "lobby.commit.failed self=${selfId.value} epoch=$agreed: $it" } }
                }
            } ?: logger.info { "lobby.commit.stalled self=${selfId.value} epoch=$agreed after $commitTimeout" }
            adoptMutex.withLock {
                (seam.state.value as? SeamState.Torn)?.let { throw LobbyTornException(it.reason) }
                roomUnreturned = false
                handedOver = true
            }
        } finally {
            if (!handedOver) closeUnreturned(room)
        }
    }

    /** Leave a [room] the caller of [start] never received. Shielded, because that caller may be cancelled. */
    private suspend fun closeUnreturned(room: Room) = withContext(NonCancellable) {
        try {
            room.leave()
        } catch (failure: Throwable) {
            logger.info { "lobby.unreturned-room.close-failed self=${selfId.value}: $failure" }
        }
    }

    /**
     * Broadcast the [LobbyMessage.Freeze] for [ackEpoch] and await a [LobbyMessage.FreezeAck] from
     * every peer in [members]. Returns true on unanimous ack; false (abort) if the peer set drifts
     * from [roster] (the set the Freeze advertised) or this peer stops being the elected host.
     *
     * **Subscribe-before-broadcast.** The ack/abort collectors are launched [CoroutineStart.UNDISPATCHED]
     * so each runs up to its `collect` subscription *before* control returns to broadcast the Freeze —
     * closing the window where an ack emitted on the replay-0 [lobbyMessages] would be dropped. The
     * membership baseline is [roster] (captured with [members] at Freeze time), not a later
     * `peers.value` re-read, so a peer that leaves between capture and here is detected rather than
     * silently awaited forever.
     */
    private suspend fun awaitUnanimousAck(roster: Set<PeerId>, members: Set<PeerId>, ackEpoch: Long): Boolean =
        coroutineScope {
            val outcome = CompletableDeferred<Boolean>()
            val needed = members.toMutableSet()
            val ackJob = launch(start = CoroutineStart.UNDISPATCHED) {
                lobbyMessages.collect { (sender, msg) ->
                    if (msg is LobbyMessage.FreezeAck && msg.hostId == selfId.value && msg.epoch == ackEpoch) {
                        needed.remove(sender)
                        if (needed.isEmpty()) outcome.complete(true)
                    }
                }
            }
            val membershipJob = launch(start = CoroutineStart.UNDISPATCHED) {
                peers.collect { if (it != roster) outcome.complete(false) }
            }
            val hostJob = launch(start = CoroutineStart.UNDISPATCHED) {
                host.collect { if (it != selfId) outcome.complete(false) }
            }
            // Subscriptions are now live (UNDISPATCHED ran each collector to its first suspend) — only
            // now broadcast the Freeze, so no FreezeAck can land in the replay-0 gap before we listen.
            runCatchingCancellable {
                seam.broadcast(
                    LobbyMessage.encode(
                        LobbyMessage.Freeze(selfId.value, roster.map { it.value }.toSet(), ackEpoch),
                    ),
                )
            }
            if (needed.isEmpty()) outcome.complete(true) // no members → immediate commit
            val result = outcome.await()
            ackJob.cancel(); membershipJob.cancel(); hostJob.cancel()
            result
        }

    override suspend fun awaitRoom(memberName: String?): ElectionOutcome {
        // Read once, before the election, so an id no proof could sign is refused here rather than
        // after the freeze round (#3211), and the room adopts with the id and the key read together
        // now (#3868): a wipe while this waits cannot pair the old id with the new key.
        val joining = factory.joiningDevice(actAs)
        answersPings.value = true
        return try {
            guardElection(
                collapseSignals = listOf(
                    hostLeftSignal(),
                    // Silent-but-present collapse (#1480/#1478): the elected host stops answering
                    // heartbeat pings while `seam.peers` still lists it and `state` stays Woven — the
                    // host→self signal above never fires. The lobby heartbeat is the only detector.
                    hostLostSignal(),
                ),
            ) {
                runMemberElection()
            }
            // Adoption OUTSIDE guardElection (finding #1): once the Commit is received the race is over,
            // so the became-host/tear collapse signals can no longer cancel adoptRoom mid-commit.
            ElectionOutcome.Adopted(
                adoptOnceDecided { reweave ->
                    factory.adoptJoiner(seam, memberName = memberName, roomKey = roomKey, reweave = reweave, joining = joining)
                },
            )
        } catch (e: PromotedToHostSignal) {
            logger.info { "lobby.awaitRoom.promoted self=${selfId.value} roster=${e.roster.map { it.value }} → BecameHost (recovery: start() on this lobby)" }
            ElectionOutcome.BecameHost
        } catch (e: LobbyTornException) {
            logger.debug { "lobby.awaitRoom.exit self=${selfId.value} collapsed: ${e.reason}" }
            stopAnsweringPings()
            ElectionOutcome.Torn(e.reason)
        } catch (e: Throwable) {
            logger.debug { "lobby.awaitRoom.exit self=${selfId.value} threw=${e::class.simpleName}: ${e.message}" }
            throw e
        }
    }

    /**
     * The member-path abort for "the peer that was hosting is gone" (#1466), split by what is *left*
     * (#1483). Either way this member can never receive a `Freeze` from a host that is now itself, so
     * the wait must end — but the two endings are not the same event:
     *
     * - **co-members still present** → [PromotedToHostSignal] → [ElectionOutcome.BecameHost]. Nothing
     *   collapsed; this peer simply inherited the host role and should call [start] on this lobby.
     * - **roster drained to `{self}`** → [LobbyTornException] → [ElectionOutcome.Torn]. The #1466
     *   membership drain: there is nobody left to host for.
     *
     * ## The weave-in discriminator
     *
     * `host` is `electHost(peers)`, and `peers` **grows** as the mesh weaves in — so `host == self` is
     * *also* the state of a peer that is merely the lowest id it has seen **so far**. A bare
     * `host.first { it == selfId }` (what shipped before #1483) fires on that transient, at the very
     * first emission, before any lower peer has propagated. Every member that entered `awaitRoom`
     * while transiently lowest was told the lobby had collapsed.
     *
     * A roster-size test cannot separate the two: `{self, higher-peer}` is a non-trivial roster in
     * both. What separates them is **history**, the same shape the host path's `everHadMembers` latch
     * uses: a promotion means some *other* peer was the elected host and then left. So the promotion
     * arm gates on [everSawAnotherHost], and only then treats `host == self` as terminal. A peer that
     * has never seen another host has not been promoted — it keeps waiting, and a lower peer weaving
     * in later just moves `host` away again.
     *
     * ## Two latches, and why history is lobby-scoped
     *
     * [everSawAnotherHost] arms the **promotion** arm; [everHadCoMembers] arms the **drain** arm
     * independently. They are not the same bit, and collapsing them regresses #1466: a peer that was
     * *always* the lowest id it could see (roster `{self, higher-peer}`) has never seen another host,
     * so a single latch would leave it with no abort at all — it would suspend forever when that peer
     * then left, where the pre-#1483 code at least terminated. [everHadCoMembers] is what ends that
     * wait, as [ElectionOutcome.Torn].
     *
     * Both are recorded from **lobby construction**, not from the [awaitRoom] call. The app reads
     * `host.value` and *then* decides between [start] and [awaitRoom]; a host that leaves inside that
     * window is invisible to a per-call latch, which would report neither outcome and strand the
     * co-member waiting on this peer. The lobby saw that host, so the lobby remembers it.
     *
     * What remains undecidable from local state: a lobby **constructed after** the host had already
     * gone looks exactly like weave-in, and waits. That is the caller's `host == selfId` check to
     * make, reactively — see [ElectionLobby.host].
     */
    private fun hostLeftSignal(): suspend () -> Throwable = {
        // Keyed on `peers` alone: an announcement can only raise another peer, so it never makes this
        // peer the host, and only a peer leaving can promote it.
        val roster = peers.first { current ->
            recordLobbyHistory(current, _priorities.value)
            when {
                // Membership drain (#1466): the roster held co-electors and now holds none. Gated on
                // the history latch so a lobby nobody has joined YET keeps waiting rather than
                // aborting — an empty lobby is a lobby doing its job.
                (current - selfId).isEmpty() -> everHadCoMembers.value
                // Promotion (#1483): some other peer was the elected host, and now this peer is.
                elect(current) == selfId -> everSawAnotherHost.value
                else -> false
            }
        }
        if ((roster - selfId).isEmpty()) {
            logger.info { "lobby.awaitRoom.collapse-signal self=${selfId.value} roster drained to {self} → Torn" }
            LobbyTornException(collapseReason())
        } else {
            PromotedToHostSignal(roster)
        }
    }

    /**
     * Await a Freeze from the elected host and ack it until a `Commit` arrives; adoption is the caller's job.
     *
     * Reads the host's round from [hostRounds], never from the replay-0 [lobbyMessages]: a StateFlow
     * collection starts from the current value, so a frame that landed before this ran, or between the
     * ack and the wait, is still seen (#4252). Its conflation keeps only a host's newest round, which is
     * the only one this member can still take part in.
     *
     * The Commit for the round this member last acked ends the election wherever it is read: in the
     * commit wait, or in [awaitRound] after that wait gave up, when it landed just after [commitTimeout].
     */
    private suspend fun runMemberElection() {
        var acked: LobbyMessage.Freeze? = null
        while (true) {
            val freeze = when (val round = awaitRound(acked)) {
                is LobbyMessage.Freeze -> round
                else -> {
                    logger.info { "lobby.resolution self=${selfId.value} epoch=${acked?.epoch} → Commit, read after the commit wait" }
                    return
                }
            }
            logger.info { "lobby.freeze-matched self=${selfId.value} from-host=${freeze.hostId} epoch=${freeze.epoch} → ack + await Commit" }
            runCatchingCancellable {
                seam.broadcast(LobbyMessage.encode(LobbyMessage.FreezeAck(freeze.hostId, freeze.epoch)))
            }
            acked = freeze
            // The host's next round frame after this Freeze: its Commit, its Reopen or a newer Freeze.
            // Only the matching Commit ends the election. The host leaving does not end this wait: the
            // collapse signals [guardElection] races it against do, and a host that stays silent
            // leaves it to [commitTimeout].
            val host = PeerId(freeze.hostId)
            val resolution = withTimeoutOrNull(commitTimeout) { hostRounds.first { it[host] != freeze }[host] }
            logger.info { "lobby.resolution self=${selfId.value} epoch=${freeze.epoch} → ${resolution?.let { it::class.simpleName } ?: "TIMEOUT (await the host's next round, or re-ack this one)"}" }
            if (resolution.commits(freeze)) return
            // Reopen, a newer Freeze, or timeout: await the host's next round, which after a timeout
            // with the round unchanged is this Freeze again, acked again.
        }
    }

    /** Whether this round frame is the `Commit` of [freeze]'s round. */
    private fun LobbyMessage?.commits(freeze: LobbyMessage.Freeze): Boolean =
        this is LobbyMessage.Commit && hostId == freeze.hostId && epoch == freeze.epoch

    /**
     * The round frame the member acts on next: the `Commit` of the round it last [acked], once that is
     * its host's latched round, or else the elected host's current `Freeze` once it names this peer.
     * Ignores a Freeze whose host is this peer (a member never joins itself) or a host other than the
     * elected one. The election is re-run on every roster and priority change as well as every round
     * frame, so a host's `Freeze` that overtook its `Priority` frame (announce sends that from a
     * coroutine of its own) is taken as soon as the priority lands, rather than after the host's round
     * times out.
     */
    private suspend fun awaitRound(acked: LobbyMessage.Freeze?): LobbyMessage =
        combine(hostRounds, peers, _priorities) { rounds, roster, heard ->
            val lateCommit = acked?.let { freeze -> rounds[PeerId(freeze.hostId)]?.takeIf { it.commits(freeze) } }
            val elected = electHost(roster, heard)
            lateCommit ?: (rounds[elected] as? LobbyMessage.Freeze)
                ?.takeIf { elected != selfId && it.hostId == elected.value && selfId.value in it.roster }
        }.filterNotNull().first()

    /**
     * Run [body] (an election handshake) but abort it with [LobbyTornException] the instant the
     * election becomes impossible to complete. Two mid-2PC peer-set collapses (#1466), surfacing
     * differently at the seam layer, must both fire:
     *
     * - **Transport tear** — the underlying [seam] latches [SeamState.Torn] (e.g. a peerMesh losing its
     *   last link). Owned by [Seam.raceCollapse]'s always-present torn watcher (+ eager torn check).
     * - **Membership drain** — the observed hardware failure: `Seam.peers` drops to `{self}` (and [host]
     *   recomputes to `self`) but `state` never becomes `Torn`. A torn watcher alone never fires; the
     *   role-specific [collapseSignals] key on [host] instead.
     *
     * The torn dimension is delegated to the core [Seam.raceCollapse] primitive; its [SeamCollapsedException]
     * is re-thrown as the lobby's [LobbyTornException]. The membership dimension is **not** a bare
     * peers-size predicate — a lone host legitimately runs solo (`start` from an empty roster commits
     * immediately) — so `abortWhen` is disabled and the lobby composes its own [collapseSignals] on top
     * (member: [hostLeftSignal] and [hostLostSignal]; the host path handles drain inside [start]'s `everHadMembers`
     * re-check). Each signal and [body] run as [CoroutineStart.UNDISPATCHED] siblings so a collapse already
     * true at entry, or racing the body, is never missed.
     *
     * Without this, [runMemberElection]'s waits on [hostRounds] and [awaitUnanimousAck]'s wait on
     * [lobbyMessages] suspend forever: neither flow completes when [Seam.incoming] does, so nothing
     * else wakes the waiter. The retryable throw lets the caller re-run `electLobby` to rejoin / re-elect.
     *
     * @param collapseSignals each suspends until its abort condition holds, then returns the [Throwable]
     *   to abort with — [LobbyTornException] for a genuine collapse, or (member path only)
     *   [PromotedToHostSignal] when the host merely handed the role over by leaving. Role-specific
     *   (member: [hostLeftSignal]; host: lost all members).
     */
    private suspend fun <T> guardElection(
        collapseSignals: List<suspend () -> Throwable>,
        body: suspend () -> T,
    ): T =
        try {
            seam.raceCollapse(abortWhen = { false }) {
                if (collapseSignals.isEmpty()) body() else raceCollapseSignals(collapseSignals, body)
            }
        } catch (e: SeamCollapsedException) {
            throw LobbyTornException(e.reason)
        }

    /** Race [body] against the lobby's role-specific [collapseSignals]; the first to resolve wins. */
    private suspend fun <T> raceCollapseSignals(
        collapseSignals: List<suspend () -> Throwable>,
        body: suspend () -> T,
    ): T =
        coroutineScope {
            val outcome = CompletableDeferred<T>()
            val work = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    outcome.complete(body())
                } catch (e: CancellationException) {
                    // A cancellation of the body's own, such as a key store's `withTimeout`, cancels only
                    // this job: without this the await below would never end.
                    outcome.completeExceptionally(e)
                    throw e
                } catch (e: Throwable) {
                    outcome.completeExceptionally(e)
                }
            }
            val signalJobs = collapseSignals.map { signal ->
                launch(start = CoroutineStart.UNDISPATCHED) { outcome.completeExceptionally(signal()) }
            }
            try {
                outcome.await()
            } finally {
                work.cancel()
                signalJobs.forEach { it.cancel() }
            }
        }

    /**
     * Follow the elected host for the whole member wait. Each host change cancels and joins the
     * previous signal, including its detector children, before monitoring the replacement. While
     * self is host the inner signal suspends, but the host subscription remains live for weave-in.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun hostLostSignal(): suspend () -> LobbyTornException = {
        host.mapLatest { elected -> coElectorLostSignal(setOf(elected))() }.first()
    }

    /**
     * Follow the host's members for the whole of [start]. Each roster change cancels and joins the
     * previous signal before watching the new set, so a member that joined late is pinged and watched
     * (#2995), and one that left is not reported lost while the rest can still complete the election.
     *
     * A change restarts every member's silence clock, so roster churn delays detection, and churn faster
     * than the detector's roughly 6 s to [PartitionEvent.PeerLost] holds it off for as long as it lasts.
     * Each change also aborts the freeze round, so [start] does not end during that churn.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun membersLostSignal(): suspend () -> LobbyTornException = {
        peers.mapLatest { roster -> coElectorLostSignal(roster - selfId)() }.first()
    }

    /**
     * A [guardElection] collapse-signal that catches the **present-but-silent** co-elector — the
     * #1478 root condition (a path-lost `waiting` connection that never fires a close): `seam.peers`
     * still lists the peer and `state` stays [SeamState.Woven], so no set-based abort (the Torn
     * watcher, the `host → self` / membership-drain signals) can see it. The blind spot only silence
     * detection covers.
     *
     * Runs one [HeartbeatPartitionDetector] per [monitored] peer over a [PerPeerSeam] fed from
     * [rawIncoming] (the same mechanism [SeamRoom] uses post-adopt), and suspends until the first
     * **[PartitionEvent.PeerLost]** — the terminal event *after* the reconnect window, NOT the earlier
     * [PartitionEvent.PeerUnresponsive] (aborting on a transient blip would force a needless full 2PC
     * re-elect). On loss it returns the existing [LobbyTornException]; no new abort path is invented.
     *
     * The detectors are owned by a child [Job] cancelled when the signal resolves or is cancelled by
     * [raceCollapseSignals] (whichever collapse fires first wins). [selfId] is filtered out; an empty
     * monitored set (a lone host) yields a signal that simply never fires.
     */
    private fun coElectorLostSignal(monitored: Set<PeerId>): suspend () -> LobbyTornException = {
        val watched = monitored - selfId
        coroutineScope {
            if (watched.isEmpty()) {
                awaitCancellation()
            }
            val detectorJob = Job(coroutineContext[Job])
            val detectorScope = CoroutineScope(coroutineContext + detectorJob)
            val detectors = watched.map { peer ->
                HeartbeatPartitionDetector(
                    link = PerPeerSeam(seam, peer, rawIncoming),
                    peerId = peer,
                    config = LOBBY_HEARTBEAT,
                    clock = clock,
                ).also { it.start(detectorScope) }
            }
            try {
                detectors.map { it.events }.merge()
                    .first { it is PartitionEvent.PeerLost }
                logger.info { "lobby.heartbeat.collapse-signal self=${selfId.value} PeerLost among ${watched.map { it.value }} → LobbyTornException" }
                LobbyTornException(collapseReason())
            } finally {
                detectorJob.cancel()
            }
        }
    }

    /** [CloseReason] to report for a membership-drain collapse: the seam's own if torn, else [CloseReason.Unreachable]. */
    private fun collapseReason(): CloseReason = (seam.state.value as? SeamState.Torn)?.reason ?: CloseReason.Unreachable

    override suspend fun leave() {
        adoptMutex.withLock {
            // The seam is the Room's once its caller holds it: do not close it then.
            if (adopted && !roomUnreturned) return
            collectorJob.cancel()
            seam.close(CloseReason.Normal)
        }
    }

    /**
     * Adopt the seam through [adopt] once the election is decided: for the host when every member has
     * acknowledged, for a member when it has read the `Commit`. Run OUTSIDE [guardElection], whose
     * watchers are cancelled by now, so no collapse signal can cancel an adoption half way (finding #1).
     * A tear that latched *before* we adopt is surfaced as a clean retryable [LobbyTornException]; a tear
     * *during* the adoption is handled by the room's own `runTornWatcher` (a born-dead room).
     */
    private suspend fun adoptOnceDecided(adopt: suspend (reweave: suspend () -> Seam) -> Room): Room {
        (seam.state.value as? SeamState.Torn)?.let { throw LobbyTornException(it.reason) }
        return adoptRoom(adopt)
    }

    /**
     * Stop the lobby's `incoming` collector, then adopt the seam through [adopt], in the role the
     * caller chose (the host with its admission, a member with the device id it read). Cancel-and-join guarantees
     * the lobby collector has fully stopped before the room starts its own collector (single-collection).
     * Adopts at most once.
     *
     * If the caller is cancelled first, or [adopt] throws, no room owns the seam, so the lobby takes it
     * back: its collector starts again, [leave] still closes the seam, and [start] can be called again.
     */
    private suspend fun adoptRoom(adopt: suspend (reweave: suspend () -> Seam) -> Room): Room =
        adoptMutex.withLock {
            check(!adopted) { "lobby already adopted a room" }
            try {
                collectorJob.cancelAndJoin()
                // An earlier, cancelled adoption may have left a reading that is still ending.
                reading.withLock { openRoom(adopt) }.also { adopted = true }
            } finally {
                // Waits in turn for the stopped reading to end (see [collectLobby]).
                if (!adopted) collectorJob = scope.launch { collectLobby() }
            }
        }

    private suspend fun openRoom(adopt: suspend (reweave: suspend () -> Seam) -> Room): Room =
        // reweave = { seam }: the adopted mesh seam self-heals in place — a fabric that re-forms
        // Woven→Weaving→Woven on a peer drop (and redials) rather than latching Torn. Returning the
        // SAME seam lets a joiner's host-link tear run the resume path (wait for Woven, re-present
        // the token) instead of dying on the immediate-terminal branch (#1618).
        //
        // This is the recovery half of #1618 Track A. On the phone that LOST its path, Track A
        // drives every live connection to PathLost, the #1478 grace expires, NwSeam evicts the host
        // from `peers`, and the detector reports TransportClosed — the one reason SeamRoom routes to
        // attemptReconnect. Without a reweave that lane ends at HostLost(Unrecoverable) with no
        // WindowOpened; with it, a path that returns inside the window resumes the same room instead
        // of collapsing it and forcing a re-election. A tear past the window still ends terminal.
        adopt { seam }

    private companion object {
        private val PONG = HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray()

        /**
         * Lobby-tuned heartbeat profile. The default [HeartbeatConfig] (5s/15s/60s) targets a
         * long-lived [Room]; its 60s reconnect window outlives the entire lobby, so a dead co-elector
         * would only surface long after the 10s freeze/commit timeouts. This aggressive profile
         * surfaces [PartitionEvent.PeerLost] in ~5-6s (timeout + one reconnect window) — inside the
         * freeze/commit timeouts, yet past a transient Wi-Fi-roam/tunnel blip so a brief hiccup does
         * not force a full 2PC re-elect.
         */
        private val LOBBY_HEARTBEAT = HeartbeatConfig(
            interval = 1.seconds,
            timeout = 3.seconds,
            reconnectWindow = 3.seconds,
        )
    }
}
