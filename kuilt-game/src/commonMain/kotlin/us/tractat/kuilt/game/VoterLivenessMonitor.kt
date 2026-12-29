package us.tractat.kuilt.game

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.VoterNotCaughtUpException
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.game.VoterLivenessMonitor")

/** A request to the eviction loop to free [voter]'s seat. */
internal sealed interface EvictionRequest {
    val voter: NodeId

    /**
     * [detector] lost [voter]. A detector's report about the seat it was watching: it counts only
     * while [detector] is still the one registered for [voter] (#3672).
     */
    class Lost(override val voter: NodeId, val detector: Job) : EvictionRequest

    /**
     * [voter] said it is leaving. Its own statement rather than a detector's report, so no detector
     * is checked: it counts while [voter] is still a voter and the board still shows that it wants no
     * seat (#3684). A vacate it has taken back by the time the eviction loop reaches this does not
     * count. Coming back to watch does not take it back.
     */
    class Vacated(override val voter: NodeId) : EvictionRequest
}

/**
 * Watches over the live voter set for a hosted game and keeps it whole.
 *
 * When a voter drops off the network — a lost connection, or a deliberate "I'm leaving" — this
 * monitor notices, removes that seat from the game's membership, re-opens the door for a
 * replacement, and watches the newcomer in turn, as it does every voter the host seats. It is created
 * and started once, on the host's session scope, by [gameHost] when the caller opts into liveness
 * monitoring; cancelling that scope tears the whole monitor down with it, and so does closing the
 * session.
 *
 * ---
 *
 * Each voter (excluding self) has a [HeartbeatPartitionDetector], from [start] for those already
 * seated and from the moment it joins [HostMembership.voters] for the rest (#3114). All detectors
 * share the [HEARTBEAT_CHANNEL] seam for send (pings), but each subscribes to a per-peer filtered view ([GamePerPeerSeam]) of a single shared
 * [MutableSharedFlow], satisfying the ADR-034 single-collection contract.
 *
 * On [PartitionEvent.PeerLost] (leader only), one loop evicts the dead voter through
 * [HostMembership.evict]. Another watches the voter set, and while it is short of `peerCount` it opens
 * admission and runs [admitVotersUntil], then closes admission once every seat is taken. Graceful
 * leave ([GamePresence.vacaters]) triggers eviction immediately without waiting the reconnect window.
 *
 * A host that is not leading changes no membership on [PartitionEvent.PeerLost], because only the
 * leader can commit the change. It watches the voter again, so that a voter who stays silent is
 * evicted once the host leads.
 *
 * A loss names the detector that reported it, and the eviction loop acts on it only while that
 * detector is still the voter's (#3672). A voter evicted while the host still fills seats
 * ([ReturnPolicy.Quorum]) can be admitted again and get a new detector, and a loss about his earlier
 * seat can still be on its way, from a detector's collector that lost its thread before sending it.
 * Acted on, it would evict a voter whose link is healthy, and then he is kept out of
 * the seat for good. A vacate is the voter's own word, not a detector's, so it is
 * checked against the voter set and against the board: it counts only while
 * [GamePresence.wantsNoSeat] still says so when the eviction loop acts on it (#3684). An eviction ahead of it can take
 * as long as its membership change does, and a vacate queued behind that may have been taken back.
 *
 * **An eviction can fail with nothing wrong with the host.** It needs a majority of the old config,
 * and the voters it needs may be going too: a two-seat table has no majority without the voter that
 * left. The change then fails along with the node's leadership. That ends the one eviction, not the
 * host's scope. Its outcome is unknown, so the voter is watched again (#3027), and once the host leads
 * again the voters are taken from its node ([HostMembership.followWhileLeading]). A seat then ends
 * either held or open (#4636). The host also gives an eviction up when too few of the voters who would stay have answered it
 * since it was elected (#4906), and watches the voter again. Any other failure still fails the scope.
 *
 * All coroutines launch under one job, a child of the injected `scope`. Cancelling the scope or
 * calling [cancel] tears them all down (the #1001-class leak guard).
 *
 * @param scope The session scope that parents every coroutine this monitor launches.
 * @param node The leader [RaftNode] (may or may not currently hold the leader role).
 * @param seam The game seam (used for [PeerId] extraction and [nextVoterPeer]).
 * @param mux The [MuxSeam] wrapping [seam]; the liveness channel ([HEARTBEAT_CHANNEL]) is a view on it.
 * @param membership The host's one membership writer, shared with the admission and spectator loops;
 *   every eviction and replacement goes through it, so neither drops a spectator or another voter.
 * @param peerCount The number of seats, host included. Admission closes only once the roster has this
 *   many voters; below it a seat is still open for a latecomer (#3683).
 * @param latecomerLoop The host's own background loop that first fills the roster, or null if it was
 *   full when the host returned. The monitor refills seats only once this has ended.
 * @param presence The [GamePresence] instance; used to detect vacaters and re-open/re-close admission.
 * @param config [HeartbeatConfig] driving ping interval, timeout, and reconnect window.
 * @param clock Clock for liveness measurements; injected for virtual-time test determinism.
 */
internal class VoterLivenessMonitor(
    scope: CoroutineScope,
    private val node: RaftNode,
    private val seam: Seam,
    private val mux: MuxSeam,
    private val membership: HostMembership,
    private val peerCount: Int,
    private val latecomerLoop: Job?,
    private val presence: GamePresence,
    private val config: HeartbeatConfig,
    private val clock: () -> Instant,
) {
    private val self = NodeId(seam.selfId.value)
    private val heartbeatSeam: Seam = mux.channel(HEARTBEAT_CHANNEL)

    // A plain Job, not a supervisor: a failure nobody here expects still reaches the session scope.
    private val monitorJob = Job(scope.coroutineContext[Job])
    private val monitorScope = scope + monitorJob

    // Fan the liveness channel's incoming stream into a shared flow so multiple per-peer
    // [GamePerPeerSeam] instances can each subscribe independently — satisfying single-collection.
    private val rawLiveness = MutableSharedFlow<Swatch>(extraBufferCapacity = 256)

    // Serialised evictions: detector coroutines and the vacate watcher send requests here; the
    // eviction loop processes them one at a time on this scope. Channel.UNLIMITED so detector jobs
    // never block.
    private val evictions = Channel<EvictionRequest>(Channel.UNLIMITED)

    // Guards [detectorJobs]: the vacate watcher reads it while the eviction loop writes it.
    private val lock = reentrantLock()

    // Active detector job per voter, under [lock]. Only [watch] adds an entry. The eviction loop removes
    // the one it acts on, in the section that checks a request against it, and
    // [matchDetectorsToVoters] removes those of peers that are no longer voters.
    private val detectorJobs = mutableMapOf<NodeId, Job>()

    // The voter being evicted, under [lock]: it has no detector and is still in the voter set.
    private var evicting: NodeId? = null

    // Every voter this monitor has set out to evict, under [lock]. Only [keepSeatsFilled] reads it.
    private val evicted = mutableSetOf<NodeId>()

    /**
     * Starts liveness monitoring: fans the heartbeat channel, launches one detector per initial
     * voter (excluding self), and launches the graceful-leave watcher and the eviction loop. All
     * launches are children of one job, which [cancel] ends.
     */
    fun start() {
        launchLivenessFan()

        // Every voter gets a detector, whichever loop seats it: those already here now, and each
        // latecomer and replacement as it joins the voter set (#3114).
        matchDetectorsToVoters()
        monitorScope.launch { membership.voters.collect { matchDetectorsToVoters() } }
        monitorScope.launch { membership.followWhileLeading() }
        monitorScope.launch { keepSeatsFilled() }

        // Graceful-leave watcher: vacate signals bypass the reconnect window.
        monitorScope.launch { watchVacaters() }

        // Eviction loop: process one PeerLost at a time.
        monitorScope.launch { evictLostVoters() }
    }

    /**
     * Stops watching and evicting, for good. It waits for nothing. [GameSession.close] calls it before
     * it stops the node, because the session's scope is the caller's and outlives the session: a
     * monitor left running would go on evicting through a closed node, and fail that scope (#3027).
     */
    fun cancel() {
        monitorJob.cancel()
    }

    /** **Test-visibility.** The job of the detector registered for [voter], or null. */
    internal fun detectorJobForTest(voter: NodeId): Job? = lock.withLock { detectorJobs[voter] }

    /**
     * **Test-visibility.** Hand [request] to the eviction loop. A test passes a [EvictionRequest.Lost]
     * naming a detector a rejoin has since replaced, to stand in for a loss about the voter's earlier
     * seat that reaches the eviction loop late (#3672). No production caller uses it.
     */
    internal fun requestEvictionForTest(request: EvictionRequest) {
        evictions.trySend(request)
    }

    /**
     * Starts a detector for [voterId] and registers it. It is registered before it starts, so a
     * loss it reports is never judged against the detector it replaced (#3672).
     *
     * Delegates to the [CoroutineScope.launchDetectorFor] free function on [monitorScope] so the job owns
     * *all* of the detector's coroutines (its heartbeat loop and inbound collector), not just the
     * events collector — cancelling the job tears the whole detector down (#1001-class leak guard).
     */
    private fun watch(voterId: NodeId) {
        registered(voterId).start()
    }

    /**
     * [watch] without the start, for a caller that holds [lock]. A detector asks the seam what has arrived as it starts, and the seam
     * takes a lock of its own for that, which may be held by whoever publishes its peers to a caller of this monitor.
     */
    private fun registered(voterId: NodeId): Job {
        val job = monitorScope.launchDetectorFor(
            voterId,
            heartbeatSeam,
            rawLiveness,
            evictions,
            config,
            clock,
            start = CoroutineStart.LAZY,
        )
        lock.withLock { detectorJobs.put(voterId, job) }?.cancel()
        return job
    }

    /**
     * Stops the detectors of peers that are no longer voters, and watches each voter with no detector
     * registered, except the one being evicted. The voters are read inside the lock, so two callers
     * cannot both find the same voter unwatched, and a caller told of an old voter set does not act on
     * it.
     */
    private fun matchDetectorsToVoters() {
        val unwatched = lock.withLock {
            val voters = membership.voters.value
            detectorJobs.keys.filter { it !in voters }.forEach { detectorJobs.remove(it)?.cancel() }
            voters
                .filter { it != self && it != evicting && it !in detectorJobs }
                .map { registered(it) }
        }
        unwatched.forEach { it.start() }
    }

    /** Whether the detector that reported [loss] is still the one registered for its voter. */
    private fun isCurrent(loss: EvictionRequest.Lost): Boolean =
        lock.withLock { detectorJobs[loss.voter] === loss.detector }

    /** Whether the detector registered for [voter] has been cancelled, as the watcher does for a vacate. */
    private fun isStopped(voter: NodeId): Boolean = lock.withLock { detectorJobs[voter]?.isCancelled == true }

    private fun launchLivenessFan() {
        monitorScope.launch { heartbeatSeam.incoming.collect { rawLiveness.emit(it) } }
    }

    /**
     * Asks for the eviction of each voter who leaves, as his leave arrives, so that his seat does not wait
     * for the reconnect window. It stops his detector, which stays registered until the eviction loop acts.
     *
     * It acts on each leave once. A voter who took one back and leaves again is asked for again, and so is
     * one who left before he was seated.
     */
    private suspend fun watchVacaters() {
        var reported = emptyMap<NodeId, Long>()
        combine(presence.vacating, membership.voters) { vacating, voters ->
            vacating.mapKeys { NodeId(it.key.value) }.filterKeys { it in voters && it != self }
        }.collect { leaves ->
            val new = leaves.filter { (voter, leave) -> reported[voter] != leave }.keys
            reported = leaves
            new.forEach { voter ->
                lock.withLock { detectorJobs[voter] }?.cancel()
                evictions.trySend(EvictionRequest.Vacated(voter))
            }
        }
    }

    /**
     * Processes evictions from [evictions], one at a time: removes the dead voter from the membership.
     * [keepSeatsFilled] sees the empty seat and refills it.
     *
     * Only the Raft **leader** changes membership. A host that is not leading skips the eviction and
     * watches the lost voter again, so a voter who is still gone is reported again one window later,
     * and evicted then if this host leads by that time (#3027). A detector stops at the loss it
     * reports, so without that the seat would stay taken however long this host led afterwards. The
     * cost is one detector per lost voter, replaced once a window, for as long as this host does not
     * lead.
     *
     * A loss counts only while the detector that reported it is still the voter's, checked in the
     * section that unregisters it (#3672). This loop is the only one that evicts a voter, and it
     * marks him as being evicted there too, so nothing watches him again until the eviction has ended.
     *
     * A vacate counts only while the board still shows that the voter wants no seat, read in the same
     * section (#3684): he is leaving, or he has come back through [gameSpectate]. One he has taken back is
     * dropped. If the watcher stopped his detector for a vacate that this loop drops, or skips because the
     * host does not lead, a new one watches him.
     */
    private suspend fun evictLostVoters() {
        for (request in evictions) {
            val lostId = request.voter
            // Skip if already evicted (e.g. duplicate signal from detector + vacate).
            if (lostId !in membership.voters.value) continue
            // Skip if not leader — only the leader can commit membership changes. The detector has
            // finished, by reporting the loss or because the watcher stopped it for the vacate. So watch
            // the voter again, or nothing will report him once this host leads. [watch] cancels the one
            // it replaces: a voter never has two.
            if (node.role.value !is RaftRole.Leader) {
                val unwatched = when (request) {
                    is EvictionRequest.Lost -> isCurrent(request)
                    is EvictionRequest.Vacated -> isStopped(lostId)
                }
                if (unwatched) watch(lostId)
                continue
            }

            // Skip a loss about an earlier seat: the detector that reported it has been unregistered.
            var stopped: Job? = null
            var unwatched = false
            val current = lock.withLock {
                val current = when (request) {
                    is EvictionRequest.Lost -> detectorJobs[lostId] === request.detector
                    // Skip a vacate the voter has taken back: read the board now, not when it was queued.
                    is EvictionRequest.Vacated -> presence.wantsNoSeat(ReplicaId(lostId.value))
                }
                if (current) {
                    stopped = detectorJobs.remove(lostId)
                    evicting = lostId
                    evicted += lostId
                } else if (request is EvictionRequest.Vacated) {
                    // Cancelled means the watcher stopped it for this vacate. A detector that is not
                    // cancelled lost him, and its own loss is queued, or watches a later seat of his;
                    // either way it is left as it is.
                    unwatched = isStopped(lostId)
                }
                current
            }
            if (!current) {
                when (request) {
                    is EvictionRequest.Lost ->
                        logger.debug { "eviction.stale-detector voter=${lostId.value}: the detector that lost it no longer watches it" }
                    is EvictionRequest.Vacated ->
                        logger.debug { "eviction.stale-vacate voter=${lostId.value}: he wants his seat again, rewatch=$unwatched" }
                }
                if (unwatched) watch(lostId)
                continue
            }
            // Cancel the detector (if still running — vacate path cancels it first).
            stopped?.cancel()

            try {
                membership.evict(lostId)
                evictionEnded()
            } catch (e: LeadershipLostException) {
                rewatchAfterFailedEviction(lostId, e)
            } catch (e: NotLeaderException) {
                rewatchAfterFailedEviction(lostId, e)
            } catch (e: VoterNotCaughtUpException) {
                rewatchAfterFailedEviction(lostId, e)
            } catch (e: PayloadTooLarge) {
                // The entry that removes a voter names the old config and the new one, so it can be too large
                // although the config it leaves is smaller (#2721). The voter keeps its seat, and is lost
                // again one window later if it is still gone, which asks for the eviction again.
                logger.warn { "eviction.over-budget voter=${lostId.value}: keeps its seat for now. ${e.message}" }
                rewatchAfterFailedEviction(lostId, e)
            }
        }
    }

    /**
     * Keeps the seats filled: each time the roster is short, opens admission and seats newcomers until
     * all [peerCount] seats are taken, then closes it again.
     *
     * It follows the voter set, not the evictions, so a seat that falls empty is refilled however it did,
     * and one whose replacement could not be seated stays open for the next peer (#4636). It runs
     * beside the eviction loop, so an eviction never waits for another's replacement (#3097).
     *
     * An evicted peer is not seated again: one that left gracefully can still be connected, and would
     * take back the seat it had just given up.
     *
     * Under [ReturnPolicy.Quorum] the latecomer loop fills every seat, an evicted voter's included, until
     * the roster is first full, and does not know who was evicted (#3139). This takes over when it ends,
     * so that two loops never seat players at once. That loop closes admission as it ends, and a removal
     * waiting behind its last change can commit before this starts, so a table that is short by then is
     * opened again.
     */
    private suspend fun keepSeatsFilled() {
        latecomerLoop?.join()
        if (membership.voters.value.size < peerCount) presence.declareAdmissionOpen()
        membership.keepAdmitting {
            while (true) {
                admitVotersUntil(seam, membership, target = peerCount, presence, excluded = { lock.withLock { evicted.toSet() } })
                presence.declareAdmissionClosed(membership.voters.value)
                membership.voters.first { it.size < peerCount }
                presence.declareAdmissionOpen()
            }
        }
    }

    /**
     * No voter is being evicted any more. Whoever is unwatched is watched now: the latecomer loop can
     * seat the evicted peer again before this runs, and that is no change to a voter set it is still in.
     */
    private fun evictionEnded() {
        lock.withLock { evicting = null }
        matchDetectorsToVoters()
    }

    /**
     * The change that was to evict [lostId] failed. If the leadership went with it, it may or may not have landed.
     * [lostId] is watched again, and so is any voter whose detector is cancelled. If this host leads
     * again and the removal stood, [HostMembership.followWhileLeading] drops [lostId], and its detector
     * and its seat go with it. If the removal did not stand, losing [lostId] again retries it.
     *
     * A detector that finished by losing its voter is left alone: its loss is already queued, and the
     * eviction loop reads it next.
     */
    private fun rewatchAfterFailedEviction(lostId: NodeId, failure: Exception) {
        logger.info { "eviction.failed voter=${lostId.value}, watching it again: $failure" }
        lock.withLock { detectorJobs.filterValues { it.isCancelled }.keys.forEach { detectorJobs.remove(it) } }
        evictionEnded()
    }
}

/**
 * Launches a [HeartbeatPartitionDetector] for [voterId] and returns its [Job].
 *
 * On [PartitionEvent.PeerLost], sends [evictions] an [EvictionRequest.Lost] naming the returned
 * [Job] as the detector that lost [voterId], and stops.
 * [PartitionEvent.PeerUnresponsive] and [PartitionEvent.PeerRecovered] are no-ops at this layer
 * (Raft's own replication tracks liveness; the eviction gate is [PeerLost] only).
 *
 * `internal` (not `private`) so the per-voter teardown contract is unit-testable: cancelling the
 * returned [Job] must tear down *all* of the detector's coroutines, not just the events collector.
 */
internal fun CoroutineScope.launchDetectorFor(
    voterId: NodeId,
    heartbeatSeam: Seam,
    rawLiveness: MutableSharedFlow<Swatch>,
    evictions: Channel<EvictionRequest>,
    config: HeartbeatConfig,
    clock: () -> Instant,
    start: CoroutineStart = CoroutineStart.DEFAULT,
): Job {
    val peerId = PeerId(voterId.value)
    val perPeerSeam = GamePerPeerSeam(heartbeatSeam, peerId, rawLiveness)
    val detector = HeartbeatPartitionDetector(perPeerSeam, peerId, config, clock)
    // Own all of the detector's coroutines under one umbrella job: `detector.start(this)` makes
    // the heartbeat loop and the inbound collector (which subscribes to the never-completing
    // [rawLiveness]) children of this launch, so cancelling the returned job tears the whole
    // detector down. Storing only the events-collector would orphan the other two past the
    // voter's eviction, on the long-lived session scope (#1001-class leak).
    return launch(start = start) {
        val self = coroutineContext.job
        detector.start(this)
        detector.events.collect { event ->
            if (event is PartitionEvent.PeerLost) {
                evictions.trySend(EvictionRequest.Lost(voterId, self))
            }
        }
    }
}
